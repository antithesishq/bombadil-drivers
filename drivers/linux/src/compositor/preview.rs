use std::{
    os::{
        fd::{AsFd, AsRawFd, OwnedFd},
        unix::net::UnixStream,
    },
    path::Path,
    ptr, slice,
    time::{Duration, Instant},
};

use anyhow::{Context, Result, bail, ensure};
use wayland_client::{
    Connection, Dispatch, EventQueue, QueueHandle,
    protocol::{
        wl_buffer::{self, WlBuffer},
        wl_compositor::WlCompositor,
        wl_registry::{self, WlRegistry},
        wl_shm::{Format, WlShm},
        wl_shm_pool::WlShmPool,
        wl_surface::WlSurface,
    },
};
use wayland_protocols::{
    wp::viewporter::client::{
        wp_viewport::WpViewport, wp_viewporter::WpViewporter,
    },
    xdg::{
        decoration::zv1::client::{
            zxdg_decoration_manager_v1::ZxdgDecorationManagerV1,
            zxdg_toplevel_decoration_v1::{self, ZxdgToplevelDecorationV1},
        },
        shell::client::{
            xdg_surface::{self, XdgSurface},
            xdg_toplevel::{self, XdgToplevel},
            xdg_wm_base::{self, XdgWmBase},
        },
    },
};

use crate::screenshot::create_memfd;

const CONFIGURE_TIMEOUT: Duration = Duration::from_secs(2);

struct ShmBacking {
    ptr: *mut u8,
    total_size: usize,
    frame_bytes: usize,
    buffers: [WlBuffer; 2],
}

impl Drop for ShmBacking {
    fn drop(&mut self) {
        for b in &self.buffers {
            b.destroy();
        }
        unsafe {
            libc::munmap(self.ptr as *mut libc::c_void, self.total_size);
        }
    }
}

#[derive(Default)]
struct HostState {
    compositor: Option<WlCompositor>,
    shm: Option<WlShm>,
    wm_base: Option<XdgWmBase>,
    viewporter: Option<WpViewporter>,
    decoration_mgr: Option<ZxdgDecorationManagerV1>,
    configured: bool,
    pending_size: (i32, i32),
    configured_size: (i32, i32),
    closed: bool,
    busy: [bool; 2],
}

impl Dispatch<WlRegistry, ()> for HostState {
    fn event(
        s: &mut Self,
        reg: &WlRegistry,
        ev: wl_registry::Event,
        _: &(),
        _: &Connection,
        qh: &QueueHandle<Self>,
    ) {
        if let wl_registry::Event::Global {
            name,
            interface,
            version,
        } = ev
        {
            match interface.as_str() {
                "wl_compositor" if s.compositor.is_none() => {
                    s.compositor = Some(reg.bind(name, version.min(4), qh, ()));
                }
                "wl_shm" if s.shm.is_none() => {
                    s.shm = Some(reg.bind(name, version.min(1), qh, ()));
                }
                "xdg_wm_base" if s.wm_base.is_none() => {
                    s.wm_base = Some(reg.bind(name, version.min(2), qh, ()));
                }
                "wp_viewporter" if s.viewporter.is_none() => {
                    s.viewporter = Some(reg.bind(name, version.min(1), qh, ()));
                }
                "zxdg_decoration_manager_v1" if s.decoration_mgr.is_none() => {
                    s.decoration_mgr =
                        Some(reg.bind(name, version.min(1), qh, ()));
                }
                _ => {}
            }
        }
    }
}

impl Dispatch<XdgWmBase, ()> for HostState {
    fn event(
        _: &mut Self,
        wm: &XdgWmBase,
        ev: xdg_wm_base::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        if let xdg_wm_base::Event::Ping { serial } = ev {
            wm.pong(serial);
        }
    }
}

impl Dispatch<XdgSurface, ()> for HostState {
    fn event(
        s: &mut Self,
        xdg: &XdgSurface,
        ev: xdg_surface::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        if let xdg_surface::Event::Configure { serial } = ev {
            xdg.ack_configure(serial);
            s.configured_size = s.pending_size;
            s.configured = true;
        }
    }
}

impl Dispatch<XdgToplevel, ()> for HostState {
    fn event(
        s: &mut Self,
        _: &XdgToplevel,
        ev: xdg_toplevel::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        match ev {
            xdg_toplevel::Event::Configure { width, height, .. } => {
                s.pending_size = (width, height);
            }
            xdg_toplevel::Event::Close => {
                s.closed = true;
            }
            _ => {}
        }
    }
}

impl Dispatch<WlBuffer, usize> for HostState {
    fn event(
        s: &mut Self,
        _: &WlBuffer,
        ev: wl_buffer::Event,
        &idx: &usize,
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        if matches!(ev, wl_buffer::Event::Release)
            && let Some(slot) = s.busy.get_mut(idx)
        {
            *slot = false;
        }
    }
}

impl Dispatch<ZxdgToplevelDecorationV1, ()> for HostState {
    fn event(
        _: &mut Self,
        _: &ZxdgToplevelDecorationV1,
        _: zxdg_toplevel_decoration_v1::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
    }
}

macro_rules! preview_noop {
    ($($t:ty),* $(,)?) => {$(
        impl Dispatch<$t, ()> for HostState {
            fn event(
                _: &mut Self,
                _: &$t,
                _: <$t as wayland_client::Proxy>::Event,
                _: &(),
                _: &Connection,
                _: &QueueHandle<Self>,
            ) {}
        }
    )*};
}

preview_noop!(
    WlCompositor,
    WlShm,
    WlShmPool,
    WlSurface,
    WpViewporter,
    WpViewport,
    ZxdgDecorationManagerV1,
);

/// Passive host Wayland window that displays the embedded Smithay compositor's
/// framebuffer without capturing host input or altering fuzzing behavior.
pub(crate) struct PreviewWindow {
    conn: Connection,
    queue: EventQueue<HostState>,
    state: HostState,
    width: u32,
    height: u32,
    surface: WlSurface,
    xdg_surface: XdgSurface,
    toplevel: XdgToplevel,
    viewport: Option<WpViewport>,
    decoration: Option<ZxdgToplevelDecorationV1>,
    shm: ShmBacking,
    last_presented_seq: Option<u64>,
    last_viewport_dst: Option<(i32, i32)>,
}

impl PreviewWindow {
    pub(crate) fn connect(
        width: u32,
        height: u32,
        title: &str,
        socket_override: Option<&Path>,
    ) -> Result<Self> {
        let conn = match socket_override {
            Some(path) => {
                let stream = UnixStream::connect(path).with_context(|| {
                    format!(
                        "connect to host Wayland display at {}",
                        path.display()
                    )
                })?;
                Connection::from_socket(stream)
                    .context("init host Wayland connection")?
            }
            None => Connection::connect_to_env().map_err(|e| {
                anyhow::anyhow!(
                    "no Wayland display available (WAYLAND_DISPLAY is unset or unreachable: {e}); pass --headless to run without a visible window"
                )
            })?,
        };

        let mut queue = conn.new_event_queue::<HostState>();
        let qh = queue.handle();
        let _reg = conn.display().get_registry(&qh, ());
        let mut state = HostState::default();
        queue
            .roundtrip(&mut state)
            .context("host Wayland registry roundtrip")?;

        let comp = state
            .compositor
            .as_ref()
            .context("host Wayland compositor missing wl_compositor")?;
        let shm_global = state
            .shm
            .as_ref()
            .context("host Wayland compositor missing wl_shm")?;
        let wm_base = state
            .wm_base
            .as_ref()
            .context("host Wayland compositor missing xdg_wm_base")?;

        let surface = comp.create_surface(&qh, ());
        let xdg_surface = wm_base.get_xdg_surface(&surface, &qh, ());
        let toplevel = xdg_surface.get_toplevel(&qh, ());
        toplevel.set_title(title.to_owned());
        toplevel.set_app_id("bombadil-linux".to_owned());

        let viewport = state
            .viewporter
            .as_ref()
            .map(|vp| vp.get_viewport(&surface, &qh, ()));
        if viewport.is_none() {
            toplevel.set_min_size(width as i32, height as i32);
            toplevel.set_max_size(width as i32, height as i32);
        }

        let decoration = state.decoration_mgr.as_ref().map(|mgr| {
            let dec = mgr.get_toplevel_decoration(&toplevel, &qh, ());
            dec.set_mode(zxdg_toplevel_decoration_v1::Mode::ServerSide);
            dec
        });

        // Allocate double-buffered wl_shm pool (Xrgb8888).
        let stride = width.checked_mul(4).context("preview width overflow")?;
        let frame_bytes = (stride as usize)
            .checked_mul(height as usize)
            .context("preview frame size overflow")?;
        let total_size = frame_bytes
            .checked_mul(2)
            .context("preview shm pool overflow")?;
        let pool_size = i32::try_from(total_size)
            .context("preview shm pool exceeds i32")?;

        let file = create_memfd("bombadil-preview")?;
        file.set_len(total_size as u64)?;
        let ptr = unsafe {
            libc::mmap(
                ptr::null_mut(),
                total_size,
                libc::PROT_READ | libc::PROT_WRITE,
                libc::MAP_SHARED,
                file.as_raw_fd(),
                0,
            )
        };
        if ptr == libc::MAP_FAILED {
            bail!(
                "mmap preview shm buffer: {}",
                std::io::Error::last_os_error()
            );
        }

        let pool = shm_global.create_pool(file.as_fd(), pool_size, &qh, ());
        let b0 = pool.create_buffer(
            0,
            width as i32,
            height as i32,
            stride as i32,
            Format::Xrgb8888,
            &qh,
            0usize,
        );
        let b1 = pool.create_buffer(
            frame_bytes as i32,
            width as i32,
            height as i32,
            stride as i32,
            Format::Xrgb8888,
            &qh,
            1usize,
        );
        pool.destroy();

        let shm = ShmBacking {
            ptr: ptr as *mut u8,
            total_size,
            frame_bytes,
            buffers: [b0, b1],
        };

        // Initial empty commit triggers xdg_surface.configure.
        surface.commit();
        conn.flush().context("flush initial preview commit")?;

        let deadline = Instant::now() + CONFIGURE_TIMEOUT;
        while !state.configured && !state.closed {
            queue.dispatch_pending(&mut state)?;
            if state.configured || state.closed {
                break;
            }
            let rem = deadline.saturating_duration_since(Instant::now());
            if rem.is_zero() {
                break;
            }
            if let Some(guard) = conn.prepare_read() {
                let mut pfd = libc::pollfd {
                    fd: conn.as_fd().as_raw_fd(),
                    events: libc::POLLIN,
                    revents: 0,
                };
                let ms = rem.as_millis().min(200) as libc::c_int;
                let rc = unsafe { libc::poll(&mut pfd, 1, ms) };
                if rc > 0 {
                    let _ = guard.read();
                }
            }
            queue.dispatch_pending(&mut state)?;
        }

        let mut this = Self {
            conn,
            queue,
            state,
            width,
            height,
            surface,
            xdg_surface,
            toplevel,
            viewport,
            decoration,
            shm,
            last_presented_seq: None,
            last_viewport_dst: None,
        };

        // Present an immediate initial background frame so the window maps right away.
        this.present_solid(0x1F, 0x1F, 0x1F)?;
        Ok(this)
    }

    pub(crate) fn poll_fd(&self) -> Result<OwnedFd> {
        self.conn
            .as_fd()
            .try_clone_to_owned()
            .context("clone host Wayland fd")
    }

    pub(crate) fn dispatch_nonblocking(&mut self) -> bool {
        let _ = self.queue.dispatch_pending(&mut self.state);
        if let Some(guard) = self.conn.prepare_read() {
            let mut pfd = libc::pollfd {
                fd: self.conn.as_fd().as_raw_fd(),
                events: libc::POLLIN,
                revents: 0,
            };
            let rc = unsafe { libc::poll(&mut pfd, 1, 0) };
            if rc > 0 {
                let _ = guard.read();
            }
        }
        let _ = self.queue.dispatch_pending(&mut self.state);
        let _ = self.conn.flush();
        !self.state.closed
    }

    pub(crate) fn needs_present(&self, visual_seq: u64) -> bool {
        if self.state.closed || !self.state.configured {
            return false;
        }
        if self.last_presented_seq != Some(visual_seq) {
            return true;
        }
        self.viewport.is_some()
            && self.desired_viewport_dst() != self.last_viewport_dst
    }

    fn desired_viewport_dst(&self) -> Option<(i32, i32)> {
        let (cw, ch) = self.state.configured_size;
        Some(if cw > 0 && ch > 0 { (cw, ch) } else { (-1, -1) })
    }

    /// Presents packed RGBA8888 pixels (`width * height * 4`) to the host
    /// Wayland window as `Xrgb8888`. Returns `Ok(true)` if submitted.
    pub(crate) fn present_rgba(
        &mut self,
        rgba: &[u8],
        visual_seq: u64,
    ) -> Result<bool> {
        self.dispatch_nonblocking();
        if self.state.closed || !self.state.configured {
            return Ok(false);
        }
        ensure!(
            rgba.len() == self.shm.frame_bytes,
            "preview buffer size mismatch: got {}, expected {}",
            rgba.len(),
            self.shm.frame_bytes
        );
        let Some(slot) = self.state.busy.iter().position(|&b| !b) else {
            // Host compositor still holds both buffers; retry next tick.
            return Ok(false);
        };
        let dst = unsafe {
            slice::from_raw_parts_mut(
                self.shm.ptr.add(slot * self.shm.frame_bytes),
                self.shm.frame_bytes,
            )
        };
        rgba_to_xrgb8888(rgba, dst);
        self.commit_slot(slot)?;
        self.last_presented_seq = Some(visual_seq);
        Ok(true)
    }

    fn present_solid(&mut self, r: u8, g: u8, b: u8) -> Result<()> {
        if self.state.closed || !self.state.configured {
            return Ok(());
        }
        let Some(slot) = self.state.busy.iter().position(|&busy| !busy) else {
            return Ok(());
        };
        let dst = unsafe {
            slice::from_raw_parts_mut(
                self.shm.ptr.add(slot * self.shm.frame_bytes),
                self.shm.frame_bytes,
            )
        };
        let px = [b, g, r, 0xFF];
        for chunk in dst.as_chunks_mut::<4>().0 {
            *chunk = px;
        }
        self.commit_slot(slot)
    }

    fn commit_slot(&mut self, slot: usize) -> Result<()> {
        if let Some(vp) = &self.viewport {
            let (cw, ch) = self.state.configured_size;
            let dst = if cw > 0 && ch > 0 { (cw, ch) } else { (-1, -1) };
            if self.last_viewport_dst != Some(dst) {
                vp.set_destination(dst.0, dst.1);
                self.last_viewport_dst = Some(dst);
            }
        }
        self.state.busy[slot] = true;
        self.surface.attach(Some(&self.shm.buffers[slot]), 0, 0);
        self.surface
            .damage_buffer(0, 0, self.width as i32, self.height as i32);
        self.surface.commit();
        let _ = self.conn.flush();
        Ok(())
    }
}

impl Drop for PreviewWindow {
    fn drop(&mut self) {
        if let Some(dec) = self.decoration.take() {
            dec.destroy();
        }
        if let Some(vp) = self.viewport.take() {
            vp.destroy();
        }
        self.toplevel.destroy();
        self.xdg_surface.destroy();
        self.surface.destroy();
        let _ = self.conn.flush();
    }
}

fn rgba_to_xrgb8888(src: &[u8], dst: &mut [u8]) {
    for (s, d) in src
        .as_chunks::<4>()
        .0
        .iter()
        .zip(dst.as_chunks_mut::<4>().0)
    {
        d[0] = s[2];
        d[1] = s[1];
        d[2] = s[0];
        d[3] = 0xFF;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rgba_to_xrgb8888_swizzles_red_and_blue() {
        let src = [0xAA, 0xBB, 0xCC, 0x11, 0x10, 0x20, 0x30, 0x00];
        let mut dst = [0u8; 8];
        rgba_to_xrgb8888(&src, &mut dst);
        assert_eq!(dst, [0xCC, 0xBB, 0xAA, 0xFF, 0x30, 0x20, 0x10, 0xFF]);
    }
}
