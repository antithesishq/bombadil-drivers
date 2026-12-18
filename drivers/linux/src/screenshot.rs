use std::{
    ffi::CString,
    fs::File,
    hash::{DefaultHasher, Hasher},
    os::fd::{AsFd, AsRawFd, FromRawFd, OwnedFd},
    ptr, slice,
    sync::{
        Arc, Condvar, Mutex,
        atomic::{AtomicBool, Ordering},
    },
    thread::{self, JoinHandle},
    time::Duration,
};

use anyhow::{Context, Result, bail, ensure};
use jpeg_encoder::{ColorType, Encoder, SamplingFactor};
use wayland_client::{
    Connection, Dispatch, EventQueue, QueueHandle, WEnum,
    protocol::{
        wl_buffer::WlBuffer,
        wl_output::WlOutput,
        wl_registry::{self, WlRegistry},
        wl_shm::{Format as Fmt, WlShm},
        wl_shm_pool::WlShmPool,
    },
};
use wayland_protocols_wlr::screencopy::v1::client::{
    zwlr_screencopy_frame_v1::{self as frame, ZwlrScreencopyFrameV1 as Frame},
    zwlr_screencopy_manager_v1::ZwlrScreencopyManagerV1 as Mgr,
};

pub const DEFAULT_JPEG_QUALITY: u8 = 50;

#[derive(Clone, Debug)]
pub struct ScreenshotBlob {
    pub media_type: &'static str,
    pub bytes: Arc<Vec<u8>>,
}

#[macro_export]
#[doc(hidden)]
macro_rules! wl_noop {
    ($s:ty; $($t:ty),*) => {$(
        impl wayland_client::Dispatch<$t, ()> for $s {
            fn event(_: &mut Self, _: &$t, _: <$t as wayland_client::Proxy>::Event, _: &(), _: &wayland_client::Connection, _: &wayland_client::QueueHandle<Self>) {}
        }
    )*};
}

pub(crate) fn create_memfd(name: &str) -> Result<File> {
    let c = CString::new(name)?;
    let fd = unsafe {
        libc::syscall(libc::SYS_memfd_create, c.as_ptr(), libc::MFD_CLOEXEC)
    };
    ensure!(fd >= 0, std::io::Error::last_os_error());
    Ok(File::from(unsafe { OwnedFd::from_raw_fd(fd as i32) }))
}

struct Shm {
    dims: (u32, u32, u32, Fmt),
    size: usize,
    ptr: *mut u8,
    buf: WlBuffer,
}
unsafe impl Send for Shm {}
impl Drop for Shm {
    fn drop(&mut self) {
        self.buf.destroy();
        unsafe { libc::munmap(self.ptr as *mut libc::c_void, self.size) };
    }
}

#[derive(Default)]
struct Wl {
    shm: Option<WlShm>,
    out: Option<WlOutput>,
    mgr: Option<(Mgr, u32)>,
    info: Option<(Fmt, u32, u32, u32)>,
    buf_done: bool,
    flags: u32,
    ready: bool,
    failed: bool,
}

impl Dispatch<WlRegistry, ()> for Wl {
    fn event(
        s: &mut Self,
        r: &WlRegistry,
        ev: wl_registry::Event,
        _: &(),
        _: &Connection,
        qh: &QueueHandle<Self>,
    ) {
        if let wl_registry::Event::Global {
            name: n,
            interface: i,
            version: v,
        } = ev
        {
            match i.as_str() {
                "wl_shm" if s.shm.is_none() => {
                    s.shm = Some(r.bind(n, v.min(1), qh, ()))
                }
                "wl_output" if s.out.is_none() => {
                    s.out = Some(r.bind(n, v.min(4), qh, ()))
                }
                "zwlr_screencopy_manager_v1" if s.mgr.is_none() => {
                    s.mgr = Some((r.bind(n, v.min(3), qh, ()), v.min(3)));
                }
                _ => {}
            }
        }
    }
}

wl_noop!(Wl; WlShm, WlShmPool, WlBuffer, WlOutput, Mgr);

impl Dispatch<Frame, ()> for Wl {
    fn event(
        s: &mut Self,
        _: &Frame,
        ev: frame::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        match ev {
            frame::Event::Buffer {
                format: WEnum::Value(f),
                width,
                height,
                stride,
            } => {
                let supported = matches!(
                    f,
                    Fmt::Argb8888
                        | Fmt::Xrgb8888
                        | Fmt::Abgr8888
                        | Fmt::Xbgr8888
                );
                if s.info.is_none() || supported {
                    s.info = Some((f, width, height, stride));
                }
            }
            frame::Event::BufferDone => s.buf_done = true,
            frame::Event::Flags { flags } => {
                s.flags = match flags {
                    WEnum::Value(f) => f.bits(),
                    WEnum::Unknown(v) => v,
                };
            }
            frame::Event::Ready { .. } => s.ready = true,
            frame::Event::Failed => s.failed = true,
            _ => {}
        }
    }
}

struct Capturer {
    conn: Connection,
    q: EventQueue<Wl>,
    st: Wl,
    shm: Option<Shm>,
    last_hash: Option<u64>,
    qual: u8,
    stop: Arc<AtomicBool>,
}

impl Capturer {
    fn wait(&mut self, done: fn(&Wl) -> bool) -> Result<bool> {
        loop {
            self.q.dispatch_pending(&mut self.st)?;
            if done(&self.st) {
                return Ok(true);
            }
            if self.stop.load(Ordering::Acquire) {
                return Ok(false);
            }
            self.conn.flush()?;
            if let Some(g) = self.q.prepare_read() {
                let fd = g.connection_fd().as_raw_fd();
                let mut p = libc::pollfd {
                    fd,
                    events: libc::POLLIN,
                    revents: 0,
                };
                if unsafe { libc::poll(&mut p, 1, 50) } > 0 {
                    if (p.revents & (libc::POLLERR | libc::POLLNVAL)) != 0 {
                        bail!("Wayland screencopy connection closed");
                    }
                    if let Err(e) = g.read() {
                        let would_block = matches!(
                            &e,
                            wayland_client::backend::WaylandError::Io(io)
                                if io.kind() == std::io::ErrorKind::WouldBlock
                        );
                        if !would_block {
                            return Err(e.into());
                        }
                    }
                }
            }
        }
    }

    fn capture(&mut self, dmg: bool) -> Result<Option<ScreenshotBlob>> {
        (
            self.st.info,
            self.st.buf_done,
            self.st.flags,
            self.st.ready,
            self.st.failed,
        ) = (None, false, 0, false, false);
        let qh = self.q.handle();
        let (mgr, ver) = self.st.mgr.as_ref().unwrap();
        let (ver, out) = (*ver, self.st.out.as_ref().unwrap());
        let fr = mgr.capture_output(0, out, &qh, ());
        let mut ok = if ver >= 3 {
            self.wait(|s| s.buf_done || s.failed)?
        } else {
            self.wait(|s| s.info.is_some() || s.failed)?
        };
        if ok && !self.st.failed {
            let Some((fmt, w, h, st)) = self.st.info else {
                fr.destroy();
                let _ = self.conn.flush();
                bail!("Wayland screencopy reported no shm buffer");
            };
            let dims = (w, h, st, fmt);
            let reused = self.shm.as_ref().is_some_and(|b| b.dims == dims);
            if !reused {
                self.shm = None;
                let row_bytes =
                    w.checked_mul(4).context("row size overflow")?;
                ensure!(
                    w > 0
                        && h > 0
                        && w <= u32::from(u16::MAX)
                        && h <= u32::from(u16::MAX)
                        && st >= row_bytes,
                    "invalid screencopy geometry {w}x{h} stride {st}"
                );
                let sz =
                    (st as usize).checked_mul(h as usize).context("size")?;
                let f = create_memfd("bombadil-screencopy")?;
                f.set_len(sz as u64)?;
                let rw = libc::PROT_READ | libc::PROT_WRITE;
                let fd = f.as_raw_fd();
                let p = unsafe {
                    libc::mmap(ptr::null_mut(), sz, rw, libc::MAP_SHARED, fd, 0)
                };
                if p == libc::MAP_FAILED {
                    fr.destroy();
                    bail!("{}", std::io::Error::last_os_error());
                }
                let shm = self.st.shm.as_ref().unwrap();
                let pool = shm.create_pool(f.as_fd(), sz as i32, &qh, ());
                let buf = pool.create_buffer(
                    0,
                    w as i32,
                    h as i32,
                    st as i32,
                    fmt,
                    &qh,
                    (),
                );
                pool.destroy();
                self.shm = Some(Shm {
                    dims,
                    size: sz,
                    ptr: p as *mut u8,
                    buf,
                });
            }
            let buf = &self.shm.as_ref().unwrap().buf;
            if dmg && ver >= 2 && reused {
                fr.copy_with_damage(buf)
            } else {
                fr.copy(buf)
            }
            self.conn.flush()?;
            ok = self.wait(|s| s.ready || s.failed)?;
        }
        fr.destroy();
        let _ = self.conn.flush();
        ensure!(!self.st.failed, "Wayland screencopy failed");
        if !ok {
            return Ok(None);
        }
        let (fmt, w, h, st) = self.st.info.unwrap();
        let b = self.shm.as_ref().unwrap();
        let raw = unsafe { slice::from_raw_parts(b.ptr, b.size) };
        let ct = match fmt {
            Fmt::Argb8888 | Fmt::Xrgb8888 => ColorType::Bgra,
            Fmt::Abgr8888 | Fmt::Xbgr8888 => ColorType::Rgba,
            _ => bail!("unsupported format {fmt:?}"),
        };
        let hash = frame_hash(raw, w, h);
        if self.last_hash == Some(hash) {
            return Ok(None);
        }
        let (y_inv, mut flat) = ((self.st.flags & 1) != 0, Vec::new());
        let pixels = if !y_inv && st == w * 4 {
            raw
        } else {
            let (rb, hu, su) = ((w * 4) as usize, h as usize, st as usize);
            flat.reserve(rb * hu);
            for r in 0..hu {
                let sr = if y_inv { hu - 1 - r } else { r };
                flat.extend_from_slice(&raw[sr * su..sr * su + rb]);
            }
            &flat
        };
        let blob = encode_jpeg(pixels, w, h, ct, self.qual)?;
        self.last_hash = Some(hash);
        Ok(Some(blob))
    }
}

pub(crate) fn encode_jpeg(
    pixels: &[u8],
    w: u32,
    h: u32,
    ct: ColorType,
    quality: u8,
) -> Result<ScreenshotBlob> {
    encode_jpeg_with_cap(pixels, w, h, ct, quality, 32 * 1024)
}

pub(crate) fn encode_jpeg_with_cap(
    pixels: &[u8],
    w: u32,
    h: u32,
    ct: ColorType,
    quality: u8,
    initial_cap: usize,
) -> Result<ScreenshotBlob> {
    let mut out = Vec::with_capacity(initial_cap);
    let mut enc = Encoder::new(&mut out, quality);
    enc.set_sampling_factor(SamplingFactor::F_2_2);
    enc.encode(pixels, w as u16, h as u16, ct)?;
    Ok(ScreenshotBlob {
        media_type: "image/jpeg",
        bytes: Arc::new(out),
    })
}

pub(crate) fn frame_hash(bytes: &[u8], w: u32, h: u32) -> u64 {
    let mut h_ = DefaultHasher::new();
    h_.write_u32(w);
    h_.write_u32(h);
    h_.write(bytes);
    h_.finish()
}

type FrameSlot = (ScreenshotBlob, u64, Option<String>);
struct Shared(Mutex<FrameSlot>, Condvar);

/// Async damage-driven Wayland screencast worker (`bombadil-browser` model).
pub struct WaylandScreencast {
    shared: Arc<Shared>,
    stop: Arc<AtomicBool>,
    worker: Option<JoinHandle<()>>,
}

impl WaylandScreencast {
    pub fn start(quality: u8) -> Result<Self> {
        let conn = Connection::connect_to_env().context("Wayland")?;
        let mut q = conn.new_event_queue::<Wl>();
        let _reg = conn.display().get_registry(&q.handle(), ());
        let mut st = Wl::default();
        q.roundtrip(&mut st)?;
        ensure!(
            st.shm.is_some() && st.out.is_some() && st.mgr.is_some(),
            "no screencopy"
        );
        let stop = Arc::new(AtomicBool::new(false));
        let mut cap = Capturer {
            conn,
            q,
            st,
            shm: None,
            last_hash: None,
            qual: quality.clamp(1, 100),
            stop: stop.clone(),
        };
        let first = cap.capture(false)?.context("interrupted")?;
        let shared =
            Arc::new(Shared(Mutex::new((first, 1, None)), Condvar::new()));
        let sh = shared.clone();
        let worker = thread::spawn(move || {
            let mut errs = 0u8;
            while !cap.stop.load(Ordering::Acquire) {
                match cap.capture(true) {
                    Ok(None) if !cap.stop.load(Ordering::Acquire) => {
                        errs = 0;
                        thread::sleep(Duration::from_millis(4));
                    }
                    Ok(None) => break,
                    Ok(Some(b)) => {
                        errs = 0;
                        if let Ok(mut g) = sh.0.lock() {
                            (g.0, g.1) = (b, g.1.wrapping_add(1));
                            sh.1.notify_all();
                        }
                    }
                    Err(e) => {
                        errs = errs.saturating_add(1);
                        cap.shm = None;
                        if errs < 5 && !cap.stop.load(Ordering::Acquire) {
                            thread::sleep(Duration::from_millis(50));
                            continue;
                        }
                        if let Ok(mut g) = sh.0.lock() {
                            g.2 = Some(format!("{e:#}"));
                            sh.1.notify_all();
                        }
                        break;
                    }
                }
            }
        });
        Ok(Self {
            shared,
            stop,
            worker: Some(worker),
        })
    }

    pub fn visual_seq(&self) -> u64 {
        self.shared.0.lock().map_or(0, |g| g.1)
    }

    pub fn wait_for_frame(&self, since: u64, max_wait: Duration) -> bool {
        let Ok(g) = self.shared.0.lock() else {
            return false;
        };
        self.shared
            .1
            .wait_timeout_while(g, max_wait, |s| s.1 == since && s.2.is_none())
            .is_ok_and(|(g, _)| g.1 != since)
    }

    pub fn latest_blob(&self) -> Result<ScreenshotBlob> {
        let g = self.shared.0.lock().ok().context("poisoned")?;
        ensure!(
            g.2.is_none(),
            "Wayland screencast: {}",
            g.2.as_deref().unwrap_or("")
        );
        Ok(g.0.clone())
    }
}

impl Drop for WaylandScreencast {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Release);
        if let Some(h) = self.worker.take() {
            let _ = h.join();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn fast_frame_hash_detects_single_byte_change() {
        let mut f = vec![0xAB_u8; 4099];
        let h1 = frame_hash(&f, 1, 1);
        assert_eq!(h1, frame_hash(&f, 1, 1));
        f[4098] ^= 1;
        assert_ne!(h1, frame_hash(&f, 1, 1));
    }
}
