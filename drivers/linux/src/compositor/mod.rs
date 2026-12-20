pub mod bus;
mod input;
mod keymap;
mod preview;
mod render;
mod state;

use std::{
    env, fs,
    path::{Path, PathBuf},
    process::Command,
    sync::{
        Arc, Condvar, Mutex,
        atomic::{AtomicBool, Ordering},
        mpsc,
    },
    thread::{self, JoinHandle},
    time::{Duration, Instant},
};

use anyhow::{Context, Result, anyhow, bail, ensure};
use serde::Deserialize;
use smithay::reexports::{
    calloop::{
        EventLoop, Interest, LoopSignal, Mode, PostAction,
        channel::{self, Sender},
        generic::Generic,
        timer::{TimeoutAction, Timer},
    },
    wayland_server::{Display, ListeningSocket},
};
use tempfile::TempDir;

use self::{
    bus::{PrivateBus, ensure_private_dir_mode},
    preview::PreviewWindow,
    render::CaptureResult,
    state::{ClientState, HeadlessState, VisualState},
};
use crate::{
    model::{Key, MouseButton, WindowInfo},
    screenshot::ScreenshotBlob,
};

pub const DEFAULT_WIDTH: u32 = 1280;
pub const DEFAULT_HEIGHT: u32 = 720;
const WAYLAND_SOCKET_NAME: &str = "wayland-0";
const CMD_TIMEOUT: Duration = Duration::from_secs(10);

#[derive(Clone, Copy, Debug, PartialEq, Deserialize)]
pub struct Monitor {
    pub x: i32,
    pub y: i32,
    pub scale: f64,
    pub transform: i32,
    pub width: i32,
    pub height: i32,
}

#[derive(Clone, Debug)]
pub struct CompositorConfig {
    pub width: u32,
    pub height: u32,
    /// When `false`, opens a passive host Wayland preview window showing the
    /// live framebuffer (requires `WAYLAND_DISPLAY` unless `host_wayland_socket`
    /// is set). When `true`, runs completely offscreen.
    pub headless: bool,
    pub screenshots: bool,
    pub screenshot_quality: u8,
    pub private_bus: bool,
    pub isolate_xdg: bool,
    pub title: String,
    /// Optional explicit host Wayland socket path for the preview window (used
    /// by tests to avoid mutating process-global environment variables).
    pub host_wayland_socket: Option<PathBuf>,
}

impl Default for CompositorConfig {
    fn default() -> Self {
        Self {
            width: DEFAULT_WIDTH,
            height: DEFAULT_HEIGHT,
            headless: true,
            screenshots: true,
            screenshot_quality: crate::screenshot::DEFAULT_JPEG_QUALITY,
            private_bus: true,
            isolate_xdg: true,
            title: "Bombadil".into(),
            host_wayland_socket: None,
        }
    }
}

#[derive(Clone, Copy, Debug, Default)]
pub struct CompositorStartupTimings {
    pub private_bus_ms: f64,
    pub compositor_ms: f64,
}

pub fn parse_size(raw: &str) -> Result<(u32, u32)> {
    let (w, h) = raw.split_once(['x', 'X']).with_context(|| {
        format!("expected WxH (e.g. 1280x720), got {raw:?}")
    })?;
    let w: u32 = w.parse().context("invalid width")?;
    let h: u32 = h.parse().context("invalid height")?;
    ensure!(
        (64..=7680).contains(&w) && (64..=4320).contains(&h),
        "size {w}x{h} out of range (64..=7680 x 64..=4320)"
    );
    Ok((w, h))
}

enum Cmd {
    Windows,
    ActiveWindow,
    FocusWindow(String),
    Hover(i64, i64),
    Click(i64, i64, MouseButton, bool),
    Scroll(i64, i64, f64, f64),
    PressChord([Key; 5], u8),
    TypeText(String),
    ReplaceText(String),
    Screenshot,
    Shutdown,
}

enum Reply {
    Windows(Vec<WindowInfo>),
    ActiveWindow(Option<String>),
    Bool(bool),
    Unit(Result<()>),
    Screenshot(Result<(CaptureResult, u64)>),
}

struct RpcChannel {
    tx: Option<Sender<(u64, Cmd)>>,
    rx: mpsc::Receiver<(u64, Reply)>,
    next_id: u64,
}

/// Embedded in-process Smithay Wayland compositor.
///
/// Each instance owns a private `XDG_RUNTIME_DIR`, a private `WAYLAND_DISPLAY`
/// socket, and (optionally) a private D-Bus + AT-SPI2 bus, allowing arbitrary
/// parallel Bombadil runs (`--parallelism N`) on any Linux host. When
/// `headless` is `false`, frames are also presented to a passive host Wayland
/// preview window without hijacking host input.
pub struct Compositor {
    runtime_dir: TempDir,
    socket_name: String,
    monitor: Monitor,
    headless: bool,
    screenshots_enabled: bool,
    isolate_xdg: bool,
    timings: CompositorStartupTimings,
    rpc: Mutex<RpcChannel>,
    shot_cache: Mutex<Option<(u64, ScreenshotBlob)>>,
    loop_signal: LoopSignal,
    visual: Arc<(Mutex<VisualState>, Condvar)>,
    bus: Option<PrivateBus>,
    thread: Option<JoinHandle<()>>,
}

struct LoopData {
    display: Display<HeadlessState>,
    state: HeadlessState,
    preview: Option<PreviewWindow>,
    signal: LoopSignal,
    reply_tx: mpsc::Sender<(u64, Reply)>,
    dirty: Arc<AtomicBool>,
}

struct LoopConfig {
    socket_path: PathBuf,
    width: u32,
    height: u32,
    headless: bool,
    title: String,
    host_wayland_socket: Option<PathBuf>,
    screenshots: bool,
    screenshot_quality: u8,
}

fn create_runtime_dir() -> Result<TempDir> {
    let dir = tempfile::Builder::new()
        .prefix("bombadil-wl-")
        .tempdir()
        .context("create compositor runtime dir")?;
    // Linux `sockaddr_un::sun_path` is 108 bytes including NUL; leave room for
    // `/session.bus` / `/wayland-0`. Fall back to `/tmp` if `$TMPDIR` is long.
    if dir.path().join("session.bus").as_os_str().len() >= 100 {
        return tempfile::Builder::new()
            .prefix("bwl-")
            .tempdir_in("/tmp")
            .context("create short compositor runtime dir in /tmp");
    }
    Ok(dir)
}

impl Compositor {
    pub fn start(cfg: CompositorConfig) -> Result<Self> {
        ensure!(
            (64..=7680).contains(&cfg.width)
                && (64..=4320).contains(&cfg.height),
            "invalid size {}x{}",
            cfg.width,
            cfg.height
        );

        // Fail fast with a clear message before spawning private daemons if a
        // visible preview window was requested without a host Wayland display.
        if !cfg.headless && cfg.host_wayland_socket.is_none() {
            let has_display =
                env::var_os("WAYLAND_DISPLAY").is_some_and(|v| !v.is_empty());
            ensure!(
                has_display,
                "no Wayland display available (WAYLAND_DISPLAY is unset); pass --headless to run without a visible window"
            );
        }

        let runtime_dir = create_runtime_dir()?;
        ensure_private_dir_mode(runtime_dir.path())?;

        if cfg.isolate_xdg {
            for sub in ["config", "data", "cache", "state"] {
                fs::create_dir_all(runtime_dir.path().join(sub))?;
            }
        }

        let socket_path = runtime_dir.path().join(WAYLAND_SOCKET_NAME);
        let visual = Arc::new((
            Mutex::new(VisualState {
                seq: 0,
                alive: true,
            }),
            Condvar::new(),
        ));

        // Spawn the Smithay compositor thread FIRST so its XKB + socket +
        // optional preview setup overlaps concurrently with PrivateBus startup.
        let (tx, rx) = channel::channel::<(u64, Cmd)>();
        let (reply_tx, reply_rx) = mpsc::channel::<(u64, Reply)>();
        let (ready_tx, ready_rx) =
            mpsc::sync_channel::<Result<(Monitor, LoopSignal, f64)>>(1);
        let vis_bg = visual.clone();
        let loop_cfg = LoopConfig {
            socket_path,
            width: cfg.width,
            height: cfg.height,
            headless: cfg.headless,
            title: cfg.title,
            host_wayland_socket: cfg.host_wayland_socket,
            screenshots: cfg.screenshots,
            screenshot_quality: cfg.screenshot_quality,
        };

        let thread = thread::Builder::new()
            .name("smithay-compositor".into())
            .spawn(move || {
                let res = run_compositor_loop(
                    loop_cfg,
                    rx,
                    reply_tx,
                    vis_bg.clone(),
                    ready_tx,
                );
                if let Err(e) = res {
                    eprintln!("[bombadil-linux] compositor error: {e:#}");
                }
                let (mu, cv) = &*vis_bg;
                mu.lock().unwrap_or_else(|e| e.into_inner()).alive = false;
                cv.notify_all();
            })
            .context("spawn smithay compositor thread")?;

        let t_bus = Instant::now();
        let bus = if cfg.private_bus {
            match PrivateBus::start(runtime_dir.path()) {
                Ok(b) => Some(b),
                Err(e) => {
                    eprintln!(
                        "[bombadil-linux] private AT-SPI bus unavailable ({e:#}); running window-only"
                    );
                    None
                }
            }
        } else {
            None
        };
        let private_bus_ms = t_bus.elapsed().as_secs_f64() * 1000.0;

        let (monitor, loop_signal, compositor_ms) =
            match ready_rx.recv_timeout(CMD_TIMEOUT) {
                Ok(Ok(triple)) => triple,
                Ok(Err(e)) => {
                    drop(tx);
                    drop(reply_rx);
                    let _ = thread.join();
                    return Err(e);
                }
                Err(_) => {
                    drop(tx);
                    drop(reply_rx);
                    let _ = thread.join();
                    bail!("compositor startup timeout");
                }
            };

        Ok(Self {
            runtime_dir,
            socket_name: WAYLAND_SOCKET_NAME.into(),
            monitor,
            headless: cfg.headless,
            screenshots_enabled: cfg.screenshots,
            isolate_xdg: cfg.isolate_xdg,
            timings: CompositorStartupTimings {
                private_bus_ms,
                compositor_ms,
            },
            rpc: Mutex::new(RpcChannel {
                tx: Some(tx),
                rx: reply_rx,
                next_id: 1,
            }),
            shot_cache: Mutex::new(None),
            loop_signal,
            visual,
            bus,
            thread: Some(thread),
        })
    }

    pub fn is_headless(&self) -> bool {
        self.headless
    }

    pub fn runtime_dir(&self) -> &Path {
        self.runtime_dir.path()
    }

    pub fn wayland_display(&self) -> &str {
        &self.socket_name
    }

    pub fn socket_path(&self) -> PathBuf {
        self.runtime_dir.path().join(&self.socket_name)
    }

    pub fn atspi_address(&self) -> Option<&str> {
        self.bus.as_ref().map(PrivateBus::atspi_address)
    }

    pub fn session_bus_address(&self) -> Option<&str> {
        self.bus.as_ref().map(PrivateBus::session_address)
    }

    pub fn monitor(&self) -> Monitor {
        self.monitor
    }

    pub fn startup_timings(&self) -> CompositorStartupTimings {
        self.timings
    }

    /// Configures a child process to attach exclusively to this embedded
    /// Wayland compositor and its isolated runtime/D-Bus environment.
    pub fn configure_child(&self, cmd: &mut Command) {
        let dir = self.runtime_dir.path();
        cmd.env("XDG_RUNTIME_DIR", dir)
            .env("WAYLAND_DISPLAY", &self.socket_name)
            .env("GDK_BACKEND", "wayland")
            .env("QT_QPA_PLATFORM", "wayland")
            .env("SDL_VIDEODRIVER", "wayland")
            .env("MOZ_ENABLE_WAYLAND", "1")
            .env("ELECTRON_OZONE_PLATFORM_HINT", "wayland")
            .env_remove("DISPLAY")
            .env_remove("SWAYSOCK")
            .env_remove("HYPRLAND_INSTANCE_SIGNATURE")
            .env_remove("WAYLAND_SOCKET")
            .env_remove("GDK_SCALE")
            .env_remove("GDK_DPI_SCALE")
            .env_remove("QT_SCALE_FACTOR")
            .env_remove("QT_AUTO_SCREEN_SCALE_FACTOR")
            .env_remove("QT_SCREEN_SCALE_FACTORS");

        if self.isolate_xdg {
            cmd.env("XDG_CONFIG_HOME", dir.join("config"))
                .env("XDG_DATA_HOME", dir.join("data"))
                .env("XDG_CACHE_HOME", dir.join("cache"))
                .env("XDG_STATE_HOME", dir.join("state"));
        }

        if let Some(bus) = &self.bus {
            cmd.env("DBUS_SESSION_BUS_ADDRESS", bus.session_address())
                .env("AT_SPI_BUS_ADDRESS", bus.atspi_address())
                .env("NO_AT_BRIDGE", "0")
                .env("GTK_A11Y", "atspi")
                .env("QT_ACCESSIBILITY", "1")
                .env("ACCESSIBILITY_ENABLED", "1");
        } else {
            cmd.env_remove("DBUS_SESSION_BUS_ADDRESS")
                .env_remove("AT_SPI_BUS_ADDRESS");
        }
    }

    fn call(&self, cmd: Cmd) -> Result<Reply> {
        let mut rpc = self.rpc.lock().unwrap_or_else(|e| e.into_inner());
        let id = rpc.next_id;
        rpc.next_id = rpc.next_id.wrapping_add(1);
        let tx = rpc
            .tx
            .as_ref()
            .ok_or_else(|| anyhow!("compositor shut down"))?;
        tx.send((id, cmd))
            .map_err(|_| anyhow!("compositor stopped"))?;
        let dl = Instant::now() + CMD_TIMEOUT;
        loop {
            let rem = dl.saturating_duration_since(Instant::now());
            if rem.is_zero() {
                bail!("compositor request timed out");
            }
            match rpc.rx.recv_timeout(rem) {
                Ok((rid, reply)) if rid == id => return Ok(reply),
                Ok(_) => continue,
                Err(mpsc::RecvTimeoutError::Timeout) => {
                    bail!("compositor request timed out");
                }
                Err(mpsc::RecvTimeoutError::Disconnected) => {
                    bail!("compositor stopped");
                }
            }
        }
    }

    pub fn windows(&self) -> Result<Vec<WindowInfo>> {
        match self.call(Cmd::Windows)? {
            Reply::Windows(ws) => Ok(ws),
            _ => bail!("unexpected compositor reply"),
        }
    }

    pub fn active_window(&self) -> Result<Option<String>> {
        match self.call(Cmd::ActiveWindow)? {
            Reply::ActiveWindow(w) => Ok(w),
            _ => bail!("unexpected compositor reply"),
        }
    }

    pub fn focus_window(&self, id: &str) -> Result<bool> {
        match self.call(Cmd::FocusWindow(id.to_owned()))? {
            Reply::Bool(b) => Ok(b),
            _ => bail!("unexpected compositor reply"),
        }
    }

    pub fn hover(&self, x: i64, y: i64) -> Result<()> {
        match self.call(Cmd::Hover(x, y))? {
            Reply::Unit(r) => r,
            _ => bail!("unexpected compositor reply"),
        }
    }

    pub fn click(
        &self,
        x: i64,
        y: i64,
        btn: MouseButton,
        dbl: bool,
    ) -> Result<()> {
        match self.call(Cmd::Click(x, y, btn, dbl))? {
            Reply::Unit(r) => r,
            _ => bail!("unexpected compositor reply"),
        }
    }

    pub fn scroll(&self, x: i64, y: i64, dx: f64, dy: f64) -> Result<()> {
        match self.call(Cmd::Scroll(x, y, dx, dy))? {
            Reply::Unit(r) => r,
            _ => bail!("unexpected compositor reply"),
        }
    }

    pub fn press_chord(&self, keys: &[Key]) -> Result<()> {
        ensure!(keys.len() <= 5, "chord too long");
        let mut buf = [Key::Escape; 5];
        buf[..keys.len()].copy_from_slice(keys);
        match self.call(Cmd::PressChord(buf, keys.len() as u8))? {
            Reply::Unit(r) => r,
            _ => bail!("unexpected compositor reply"),
        }
    }

    pub fn type_text(&self, text: &str) -> Result<()> {
        match self.call(Cmd::TypeText(text.to_owned()))? {
            Reply::Unit(r) => r,
            _ => bail!("unexpected compositor reply"),
        }
    }

    pub fn replace_text(&self, text: &str) -> Result<()> {
        match self.call(Cmd::ReplaceText(text.to_owned()))? {
            Reply::Unit(r) => r,
            _ => bail!("unexpected compositor reply"),
        }
    }

    pub fn screenshot(&self) -> Result<Option<ScreenshotBlob>> {
        Ok(self.screenshot_with_meta()?.0)
    }

    /// Returns `(blob, cache_hit)`.
    pub fn screenshot_with_meta(
        &self,
    ) -> Result<(Option<ScreenshotBlob>, bool)> {
        if !self.screenshots_enabled {
            return Ok((None, false));
        }
        // Zero-alloc caller-side fast path: if no Wayland commit happened
        // since our last screenshot, skip the compositor roundtrip entirely.
        let seq = self.visual_seq();
        if let Some((cached_seq, blob)) = self
            .shot_cache
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .as_ref()
            && *cached_seq == seq
        {
            return Ok((Some(blob.clone()), true));
        }
        let (res, rendered_seq) = match self.call(Cmd::Screenshot)? {
            Reply::Screenshot(r) => r?,
            _ => bail!("unexpected compositor reply"),
        };
        if let Some(blob) = &res.blob {
            *self.shot_cache.lock().unwrap_or_else(|e| e.into_inner()) =
                Some((rendered_seq, blob.clone()));
        }
        Ok((res.blob, res.cached))
    }

    pub fn visual_seq(&self) -> u64 {
        self.visual.0.lock().unwrap_or_else(|e| e.into_inner()).seq
    }

    pub fn wait_for_frame(&self, since: u64, max_wait: Duration) -> bool {
        let (mu, cv) = &*self.visual;
        let mut g = mu.lock().unwrap_or_else(|e| e.into_inner());
        let dl = Instant::now() + max_wait;
        while g.seq == since && g.alive {
            let rem = dl.saturating_duration_since(Instant::now());
            if rem.is_zero() {
                return false;
            }
            let (ng, res) =
                cv.wait_timeout(g, rem).unwrap_or_else(|e| e.into_inner());
            g = ng;
            if res.timed_out() && g.seq == since {
                return false;
            }
        }
        g.seq != since
    }
}

impl Drop for Compositor {
    fn drop(&mut self) {
        if let Some(tx) =
            self.rpc.lock().unwrap_or_else(|e| e.into_inner()).tx.take()
        {
            let _ = tx.send((u64::MAX, Cmd::Shutdown));
        }
        self.loop_signal.stop();
        if let Some(t) = self.thread.take() {
            let _ = t.join();
        }
    }
}

fn run_compositor_loop(
    cfg: LoopConfig,
    rx: channel::Channel<(u64, Cmd)>,
    reply_tx: mpsc::Sender<(u64, Reply)>,
    visual: Arc<(Mutex<VisualState>, Condvar)>,
    ready_tx: mpsc::SyncSender<Result<(Monitor, LoopSignal, f64)>>,
) -> Result<()> {
    let t0 = Instant::now();
    let preview = if cfg.headless {
        None
    } else {
        match PreviewWindow::connect(
            cfg.width,
            cfg.height,
            &cfg.title,
            cfg.host_wayland_socket.as_deref(),
        ) {
            Ok(p) => Some(p),
            Err(e) => {
                let _ = ready_tx.send(Err(anyhow!("{e:#}")));
                return Err(e);
            }
        }
    };

    let mut event_loop: EventLoop<'static, LoopData> =
        match EventLoop::try_new() {
            Ok(el) => el,
            Err(e) => {
                let err = anyhow!("create calloop EventLoop: {e}");
                let _ = ready_tx.send(Err(anyhow!("{err:#}")));
                return Err(err);
            }
        };

    let mut display: Display<HeadlessState> = match Display::new() {
        Ok(d) => d,
        Err(e) => {
            let err = anyhow!("create Wayland Display: {e}");
            let _ = ready_tx.send(Err(anyhow!("{err:#}")));
            return Err(err);
        }
    };

    let dirty = Arc::new(AtomicBool::new(false));
    let dh = display.handle();
    let state = match HeadlessState::new(
        dh.clone(),
        cfg.width,
        cfg.height,
        cfg.screenshots,
        cfg.screenshot_quality,
        visual,
        dirty.clone(),
    ) {
        Ok(s) => s,
        Err(e) => {
            let _ = ready_tx.send(Err(anyhow!("{e:#}")));
            return Err(e);
        }
    };

    let listener = match ListeningSocket::bind_absolute(cfg.socket_path.clone())
    {
        Ok(s) => s,
        Err(e) => {
            let err = anyhow!(
                "bind Wayland socket {}: {e}",
                cfg.socket_path.display()
            );
            let _ = ready_tx.send(Err(anyhow!("{err:#}")));
            return Err(err);
        }
    };

    let handle = event_loop.handle();
    let signal = event_loop.get_signal();

    let sock_source = Generic::new(listener, Interest::READ, Mode::Level);
    handle
        .insert_source(sock_source, |_, sock, data: &mut LoopData| {
            while let Some(stream) = sock.accept()? {
                data.dirty.store(true, Ordering::Release);
                let _ = data.display.handle().insert_client(
                    stream,
                    Arc::new(ClientState::new(data.dirty.clone())),
                );
            }
            Ok(PostAction::Continue)
        })
        .map_err(|e| anyhow!("insert socket source: {e}"))?;

    let poll_fd = display
        .backend()
        .poll_fd()
        .try_clone_to_owned()
        .context("clone Wayland poll fd")?;
    let wl_source = Generic::new(poll_fd, Interest::READ, Mode::Level);
    handle
        .insert_source(wl_source, |_, _, data: &mut LoopData| {
            let _ = data.display.dispatch_clients(&mut data.state);
            if data.dirty.load(Ordering::Acquire) {
                data.state.prune_dead();
            }
            Ok(PostAction::Continue)
        })
        .map_err(|e| anyhow!("insert display source: {e}"))?;

    if let Some(p) = &preview {
        let preview_fd = p.poll_fd()?;
        let preview_source =
            Generic::new(preview_fd, Interest::READ, Mode::Level);
        handle
            .insert_source(preview_source, |_, _, data: &mut LoopData| {
                let Some(p) = data.preview.as_mut() else {
                    return Ok(PostAction::Remove);
                };
                if !p.dispatch_nonblocking() {
                    data.preview = None;
                    return Ok(PostAction::Remove);
                }
                let _ = data.state.present_preview(p);
                Ok(PostAction::Continue)
            })
            .map_err(|e| anyhow!("insert preview source: {e}"))?;
    }

    handle
        .insert_source(rx, |event, _, data: &mut LoopData| match event {
            channel::Event::Msg((id, cmd)) => {
                let _ = data.display.dispatch_clients(&mut data.state);
                handle_cmd(id, cmd, data);
                let _ = data.display.flush_clients();
            }
            channel::Event::Closed => {
                data.signal.stop();
            }
        })
        .map_err(|e| anyhow!("insert command channel: {e}"))?;

    let timer = Timer::from_duration(Duration::from_millis(16));
    handle
        .insert_source(timer, |_, _, data: &mut LoopData| {
            data.state.send_all_frames();
            if let Some(p) = data.preview.as_mut() {
                let _ = data.state.present_preview(p);
            }
            let _ = data.display.flush_clients();
            TimeoutAction::ToDuration(Duration::from_millis(16))
        })
        .map_err(|e| anyhow!("insert frame timer: {e}"))?;

    let mon = state.monitor();
    let init_ms = t0.elapsed().as_secs_f64() * 1000.0;
    let mut data = LoopData {
        display,
        state,
        preview,
        signal: signal.clone(),
        reply_tx,
        dirty,
    };
    let _ = ready_tx.send(Ok((mon, signal, init_ms)));

    event_loop
        .run(None, &mut data, |data| {
            let _ = data.display.dispatch_clients(&mut data.state);
            if data.dirty.load(Ordering::Acquire) {
                data.state.prune_dead();
            }
            if let Some(p) = data.preview.as_mut() {
                let _ = data.state.present_preview(p);
            }
            let _ = data.display.flush_clients();
        })
        .map_err(|e| anyhow!("compositor event loop error: {e}"))?;
    Ok(())
}

fn handle_cmd(id: u64, cmd: Cmd, data: &mut LoopData) {
    let st = &mut data.state;
    let reply = match cmd {
        Cmd::Windows => Reply::Windows(st.refresh_and_windows()),
        Cmd::ActiveWindow => Reply::ActiveWindow(st.active_window()),
        Cmd::FocusWindow(wid) => Reply::Bool(st.focus_window(&wid)),
        Cmd::Hover(x, y) => Reply::Unit(st.hover(x, y)),
        Cmd::Click(x, y, btn, dbl) => Reply::Unit(st.click(x, y, btn, dbl)),
        Cmd::Scroll(x, y, dx, dy) => Reply::Unit(st.scroll(x, y, dx, dy)),
        Cmd::PressChord(buf, len) => {
            Reply::Unit(st.press_chord(&buf[..usize::from(len)]))
        }
        Cmd::TypeText(text) => Reply::Unit(st.type_text(&text)),
        Cmd::ReplaceText(text) => Reply::Unit(st.replace_text(&text)),
        Cmd::Screenshot => Reply::Screenshot(st.capture_screenshot()),
        Cmd::Shutdown => {
            data.signal.stop();
            return;
        }
    };
    let _ = data.reply_tx.send((id, reply));
}
