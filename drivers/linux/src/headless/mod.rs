pub mod bus;
mod input;
mod render;
mod state;

use std::{
    fs,
    path::{Path, PathBuf},
    process::Command,
    sync::{Arc, Condvar, Mutex, mpsc},
    thread::{self, JoinHandle},
    time::{Duration, Instant},
};

use anyhow::{Context, Result, anyhow, bail, ensure};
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
    render::CaptureResult,
    state::{ClientState, HeadlessState, VisualState},
};
use crate::{
    compositor::Monitor,
    model::{Key, MouseButton, WindowInfo},
    screenshot::ScreenshotBlob,
};

pub const DEFAULT_HEADLESS_WIDTH: u32 = 1280;
pub const DEFAULT_HEADLESS_HEIGHT: u32 = 720;
const WAYLAND_SOCKET_NAME: &str = "wayland-0";
const CMD_TIMEOUT: Duration = Duration::from_secs(10);

#[derive(Clone, Debug)]
pub struct HeadlessConfig {
    pub width: u32,
    pub height: u32,
    pub screenshots: bool,
    pub screenshot_quality: u8,
    pub private_bus: bool,
    pub isolate_xdg: bool,
}

impl Default for HeadlessConfig {
    fn default() -> Self {
        Self {
            width: DEFAULT_HEADLESS_WIDTH,
            height: DEFAULT_HEADLESS_HEIGHT,
            screenshots: true,
            screenshot_quality: crate::screenshot::DEFAULT_JPEG_QUALITY,
            private_bus: true,
            isolate_xdg: true,
        }
    }
}

#[derive(Clone, Copy, Debug, Default)]
pub struct HeadlessStartupTimings {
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
        "headless size {w}x{h} out of range (64..=7680 x 64..=4320)"
    );
    Ok((w, h))
}

enum Cmd {
    Windows(mpsc::SyncSender<Vec<WindowInfo>>),
    ActiveWindow(mpsc::SyncSender<Option<String>>),
    FocusWindow(String, mpsc::SyncSender<bool>),
    Hover(i64, i64, mpsc::SyncSender<Result<()>>),
    Click(i64, i64, MouseButton, bool, mpsc::SyncSender<Result<()>>),
    Scroll(i64, i64, f64, f64, mpsc::SyncSender<Result<()>>),
    PressChord(Vec<Key>, mpsc::SyncSender<Result<()>>),
    TypeText(String, mpsc::SyncSender<Result<()>>),
    ReplaceText(String, mpsc::SyncSender<Result<()>>),
    Screenshot(mpsc::SyncSender<Result<CaptureResult>>),
    Shutdown,
}

/// Embedded in-process Smithay headless Wayland compositor.
///
/// Each instance owns a private `XDG_RUNTIME_DIR`, a private `WAYLAND_DISPLAY`
/// socket, and (optionally) a private D-Bus + AT-SPI2 bus, allowing arbitrary
/// parallel Bombadil runs (`--parallelism N`) on any Linux host without an
/// external Wayland compositor.
pub struct HeadlessCompositor {
    runtime_dir: TempDir,
    socket_name: String,
    monitor: Monitor,
    isolate_xdg: bool,
    timings: HeadlessStartupTimings,
    tx: Option<Sender<Cmd>>,
    loop_signal: LoopSignal,
    visual: Arc<(Mutex<VisualState>, Condvar)>,
    bus: Option<PrivateBus>,
    thread: Option<JoinHandle<()>>,
}

struct LoopData {
    display: Display<HeadlessState>,
    state: HeadlessState,
    signal: LoopSignal,
}

impl HeadlessCompositor {
    pub fn start(cfg: HeadlessConfig) -> Result<Self> {
        ensure!(
            (64..=7680).contains(&cfg.width)
                && (64..=4320).contains(&cfg.height),
            "invalid headless size {}x{}",
            cfg.width,
            cfg.height
        );

        let runtime_dir = tempfile::Builder::new()
            .prefix("bombadil-wl-")
            .tempdir()
            .context("create headless runtime dir")?;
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

        // Spawn the Smithay compositor thread FIRST so its XKB + socket setup
        // overlaps concurrently with PrivateBus startup.
        let (tx, rx) = channel::channel::<Cmd>();
        let (ready_tx, ready_rx) =
            mpsc::sync_channel::<Result<(Monitor, LoopSignal, f64)>>(1);
        let vis_bg = visual.clone();
        let w = cfg.width;
        let h = cfg.height;
        let shots = cfg.screenshots;
        let qual = cfg.screenshot_quality;

        let thread = thread::Builder::new()
            .name("smithay-headless".into())
            .spawn(move || {
                let res = run_compositor_loop(
                    socket_path,
                    w,
                    h,
                    shots,
                    qual,
                    rx,
                    vis_bg.clone(),
                    ready_tx,
                );
                if let Err(e) = res {
                    eprintln!(
                        "[bombadil-linux] headless compositor error: {e:#}"
                    );
                }
                let (mu, cv) = &*vis_bg;
                mu.lock().unwrap_or_else(|e| e.into_inner()).alive = false;
                cv.notify_all();
            })
            .context("spawn smithay headless thread")?;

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
                    let _ = thread.join();
                    return Err(e);
                }
                Err(_) => {
                    let _ = thread.join();
                    bail!("headless compositor startup timeout");
                }
            };

        Ok(Self {
            runtime_dir,
            socket_name: WAYLAND_SOCKET_NAME.into(),
            monitor,
            isolate_xdg: cfg.isolate_xdg,
            timings: HeadlessStartupTimings {
                private_bus_ms,
                compositor_ms,
            },
            tx: Some(tx),
            loop_signal,
            visual,
            bus,
            thread: Some(thread),
        })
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

    pub fn startup_timings(&self) -> HeadlessStartupTimings {
        self.timings
    }

    /// Configures a child process to attach exclusively to this headless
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
            .env_remove("WAYLAND_SOCKET");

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

    fn call<T>(
        &self,
        build: impl FnOnce(mpsc::SyncSender<T>) -> Cmd,
    ) -> Result<T> {
        let tx = self
            .tx
            .as_ref()
            .ok_or_else(|| anyhow!("headless compositor shut down"))?;
        let (reply_tx, reply_rx) = mpsc::sync_channel(1);
        tx.send(build(reply_tx))
            .map_err(|_| anyhow!("headless compositor stopped"))?;
        reply_rx
            .recv_timeout(CMD_TIMEOUT)
            .map_err(|_| anyhow!("headless compositor request timed out"))
    }

    pub fn windows(&self) -> Result<Vec<WindowInfo>> {
        self.call(Cmd::Windows)
    }

    pub fn active_window(&self) -> Result<Option<String>> {
        self.call(Cmd::ActiveWindow)
    }

    pub fn focus_window(&self, id: &str) -> Result<bool> {
        self.call(|tx| Cmd::FocusWindow(id.to_owned(), tx))
    }

    pub fn hover(&self, x: i64, y: i64) -> Result<()> {
        self.call(|tx| Cmd::Hover(x, y, tx))?
    }

    pub fn click(
        &self,
        x: i64,
        y: i64,
        btn: MouseButton,
        dbl: bool,
    ) -> Result<()> {
        self.call(|tx| Cmd::Click(x, y, btn, dbl, tx))?
    }

    pub fn scroll(&self, x: i64, y: i64, dx: f64, dy: f64) -> Result<()> {
        self.call(|tx| Cmd::Scroll(x, y, dx, dy, tx))?
    }

    pub fn press_chord(&self, keys: &[Key]) -> Result<()> {
        self.call(|tx| Cmd::PressChord(keys.to_vec(), tx))?
    }

    pub fn type_text(&self, text: &str) -> Result<()> {
        self.call(|tx| Cmd::TypeText(text.to_owned(), tx))?
    }

    pub fn replace_text(&self, text: &str) -> Result<()> {
        self.call(|tx| Cmd::ReplaceText(text.to_owned(), tx))?
    }

    pub fn screenshot(&self) -> Result<Option<ScreenshotBlob>> {
        Ok(self.screenshot_with_meta()?.0)
    }

    /// Returns `(blob, cache_hit)`.
    pub fn screenshot_with_meta(
        &self,
    ) -> Result<(Option<ScreenshotBlob>, bool)> {
        let res = self.call(Cmd::Screenshot)??;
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

impl Drop for HeadlessCompositor {
    fn drop(&mut self) {
        if let Some(tx) = self.tx.take() {
            let _ = tx.send(Cmd::Shutdown);
        }
        self.loop_signal.stop();
        if let Some(t) = self.thread.take() {
            let _ = t.join();
        }
    }
}

#[allow(clippy::too_many_arguments)]
fn run_compositor_loop(
    socket_path: PathBuf,
    width: u32,
    height: u32,
    screenshots: bool,
    screenshot_quality: u8,
    rx: channel::Channel<Cmd>,
    visual: Arc<(Mutex<VisualState>, Condvar)>,
    ready_tx: mpsc::SyncSender<Result<(Monitor, LoopSignal, f64)>>,
) -> Result<()> {
    let t0 = Instant::now();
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

    let dh = display.handle();
    let state = match HeadlessState::new(
        dh.clone(),
        width,
        height,
        screenshots,
        screenshot_quality,
        visual,
    ) {
        Ok(s) => s,
        Err(e) => {
            let _ = ready_tx.send(Err(anyhow!("{e:#}")));
            return Err(e);
        }
    };

    let listener = match ListeningSocket::bind_absolute(socket_path.clone()) {
        Ok(s) => s,
        Err(e) => {
            let err =
                anyhow!("bind Wayland socket {}: {e}", socket_path.display());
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
                let _ = data
                    .display
                    .handle()
                    .insert_client(stream, Arc::new(ClientState::default()));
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
            Ok(PostAction::Continue)
        })
        .map_err(|e| anyhow!("insert display source: {e}"))?;

    handle
        .insert_source(rx, |event, _, data: &mut LoopData| match event {
            channel::Event::Msg(cmd) => {
                let _ = data.display.dispatch_clients(&mut data.state);
                handle_cmd(cmd, data);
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
            let _ = data.display.flush_clients();
            TimeoutAction::ToDuration(Duration::from_millis(16))
        })
        .map_err(|e| anyhow!("insert frame timer: {e}"))?;

    let mon = state.monitor();
    let init_ms = t0.elapsed().as_secs_f64() * 1000.0;
    let mut data = LoopData {
        display,
        state,
        signal: signal.clone(),
    };
    let _ = ready_tx.send(Ok((mon, signal, init_ms)));

    event_loop
        .run(None, &mut data, |data| {
            let _ = data.display.dispatch_clients(&mut data.state);
            let _ = data.display.flush_clients();
        })
        .map_err(|e| anyhow!("headless event loop error: {e}"))?;
    Ok(())
}

fn handle_cmd(cmd: Cmd, data: &mut LoopData) {
    let st = &mut data.state;
    match cmd {
        Cmd::Windows(tx) => {
            let _ = tx.send(st.refresh_and_windows());
        }
        Cmd::ActiveWindow(tx) => {
            let _ = tx.send(st.active_window());
        }
        Cmd::FocusWindow(id, tx) => {
            let _ = tx.send(st.focus_window(&id));
        }
        Cmd::Hover(x, y, tx) => {
            let _ = tx.send(st.hover(x, y));
        }
        Cmd::Click(x, y, btn, dbl, tx) => {
            let _ = tx.send(st.click(x, y, btn, dbl));
        }
        Cmd::Scroll(x, y, dx, dy, tx) => {
            let _ = tx.send(st.scroll(x, y, dx, dy));
        }
        Cmd::PressChord(keys, tx) => {
            let _ = tx.send(st.press_chord(&keys));
        }
        Cmd::TypeText(text, tx) => {
            let _ = tx.send(st.type_text(&text));
        }
        Cmd::ReplaceText(text, tx) => {
            let _ = tx.send(st.replace_text(&text));
        }
        Cmd::Screenshot(tx) => {
            let _ = tx.send(st.capture_screenshot());
        }
        Cmd::Shutdown => {
            data.signal.stop();
        }
    }
}
