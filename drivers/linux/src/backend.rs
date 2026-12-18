use std::{
    collections::HashSet,
    os::unix::process::CommandExt,
    process::{Child, Command, Stdio},
    thread::sleep,
    time::{Duration, Instant},
};

use anyhow::{Context, Result, bail, ensure};

use crate::{
    accessibility::Accessibility,
    compositor::Monitor,
    headless::HeadlessConfig,
    host::WaylandHost,
    journal::{Journal, LogBatch, LogOptions},
    model::{
        Action, Expectation, Input, LifecycleAction, MachineState, MouseButton,
        Node, NotApplied, Segment, WindowAction, WindowInfo, resolve,
    },
    processes::{self, ProcessInfo, SignalAction},
    profile::{Profiler, StartupProfile, StepProfile, ms},
    screenshot::ScreenshotBlob,
};

const IO_TO: Duration = Duration::from_secs(3);
const A11Y_STARTUP_MS: u64 = 1_500;
const A11Y_RETRY_MS: u64 = 200;
const MAX_A11Y_FAIL_STREAK: u8 = 5;
pub const DEFAULT_DAMAGE_SETTLE_MS: u64 = 40;
pub const DEFAULT_FIXED_SETTLE_MS: u64 = 16;

fn not_applied(msg: impl Into<String>) -> anyhow::Error {
    NotApplied(msg.into()).into()
}

pub struct DesktopConfig {
    pub screenshots: bool,
    pub screenshot_quality: u8,
    pub include_processes: bool,
    pub window_settle: Duration,
    pub logs: Vec<LogOptions>,
    pub headless: Option<HeadlessConfig>,
    pub profile: bool,
}

pub trait Backend {
    fn observe(&mut self) -> Result<(bool, Vec<Node>)>;
    fn windows(&mut self) -> Result<Vec<WindowInfo>> {
        Ok(Vec::new())
    }
    fn logs(&mut self) -> Result<Vec<LogBatch>>;
    fn apply(&mut self, action: &Action) -> Result<()>;
    fn apply_window(&mut self, _: &WindowAction) -> Result<()> {
        bail!("unsupported")
    }
    fn terminate(&mut self) -> Result<()>;
    fn machine(&mut self) -> Result<Option<MachineState>> {
        Ok(None)
    }
    fn commit_observation(&mut self) {}
    fn lifecycle(&mut self, _: &LifecycleAction) -> Result<()> {
        bail!("requires VM")
    }
    fn processes(&mut self) -> Result<Option<Vec<ProcessInfo>>> {
        Ok(None)
    }
    fn signal(&mut self, _: &SignalAction) -> Result<()> {
        bail!("requires VM")
    }
    fn screenshot(&mut self) -> Result<Option<ScreenshotBlob>> {
        Ok(None)
    }
    fn wait_for_change(&mut self, d: Duration) -> Result<()> {
        sleep(d);
        Ok(())
    }
    fn sync_after_action(
        &mut self,
        _action: &Action,
        _nodes: &[Node],
    ) -> Result<()> {
        Ok(())
    }
}

pub struct DesktopBackend {
    a11y: Option<Accessibility>,
    has_a11y: bool,
    a11y_retry: Instant,
    a11y_fail_streak: u8,
    last_a11y_err: Option<String>,
    host: WaylandHost,
    journal: Option<Journal>,
    mon: Monitor,
    settle: Duration,
    procs: bool,
    nodes: Vec<Node>,
    wins: Vec<WindowInfo>,
    win_ids: HashSet<String>,
    last_win: Option<String>,
    seen: HashSet<String>,
    pid: u32,
    child: Child,
    profiler: Profiler,
    cur_step: Option<(Instant, StepProfile)>,
    terminated: bool,
}

impl DesktopBackend {
    pub fn launch(args: &[String], cfg: DesktopConfig) -> Result<Self> {
        ensure!(!args.is_empty(), "missing application command");
        let t_all = Instant::now();
        let profiler = Profiler::new(cfg.profile);
        let journal = Journal::start(cfg.logs)?;
        let init = WaylandHost::connect(
            cfg.headless,
            cfg.screenshots,
            cfg.screenshot_quality,
        )?;
        let fd = std::os::fd::AsFd::as_fd(&std::io::stderr())
            .try_clone_to_owned()?;
        let mut cmd = Command::new(&args[0]);
        cmd.args(&args[1..])
            .stdin(Stdio::null())
            .stdout(Stdio::from(fd));
        init.host.configure_child(&mut cmd);
        // Isolate the target app in its own process group so terminate() reaps
        // spawned renderers/WebContent/wrapper children cleanly, and arm
        // PR_SET_PDEATHSIG so a SIGKILL of bombadil-linux cannot orphan it.
        let parent_pid = unsafe { libc::getpid() };
        unsafe {
            cmd.pre_exec(move || {
                if libc::setpgid(0, 0) != 0 {
                    return Err(std::io::Error::last_os_error());
                }
                if libc::prctl(libc::PR_SET_PDEATHSIG, libc::SIGKILL) != 0 {
                    return Err(std::io::Error::last_os_error());
                }
                if libc::getppid() != parent_pid {
                    libc::_exit(1);
                }
                Ok(())
            });
        }
        let t_spawn = Instant::now();
        let child = cmd.spawn().context("launch application")?;
        let spawn_ms = ms(t_spawn.elapsed());

        let t_a11y = Instant::now();
        let a11y = match init.a11y_bus {
            Some(Some(addr)) => Accessibility::connect_to(&addr)
                .inspect_err(|e| {
                    eprintln!("[bombadil-linux] private AT-SPI off ({e:#})")
                })
                .ok(),
            Some(None) => None,
            None => Accessibility::connect()
                .inspect_err(|e| {
                    eprintln!("[bombadil-linux] AT-SPI off ({e:#})")
                })
                .ok(),
        };
        let a11y_connect_ms = ms(t_a11y.elapsed());

        let mut this = Self {
            a11y,
            has_a11y: false,
            a11y_retry: Instant::now(),
            a11y_fail_streak: 0,
            last_a11y_err: None,
            host: init.host,
            journal,
            mon: init.monitor,
            settle: cfg.window_settle,
            procs: cfg.include_processes,
            nodes: Vec::new(),
            wins: Vec::new(),
            win_ids: HashSet::new(),
            last_win: None,
            seen: HashSet::new(),
            pid: child.id(),
            child,
            profiler,
            cur_step: None,
            terminated: false,
        };
        let (first_window_ms, a11y_ready_ms) = this.wait_ready()?;
        this.profiler.log_startup(&StartupProfile {
            mode: init.mode,
            private_bus_ms: init.private_bus_ms,
            compositor_ms: init.compositor_ms,
            spawn_ms,
            a11y_connect_ms,
            first_window_ms,
            a11y_ready_ms,
            total_ms: ms(t_all.elapsed()),
        });
        Ok(this)
    }

    fn app_wins(&mut self, vis: bool) -> Result<Vec<WindowInfo>> {
        let pid = self.pid;
        Ok(self
            .host
            .windows()?
            .into_iter()
            .filter(|w| {
                processes::belongs_to_tree(w.pid, pid)
                    && (!vis || w.is_visible())
            })
            .collect())
    }

    fn sync_wins(&mut self, wins: Vec<WindowInfo>) {
        let ids: HashSet<String> = wins.iter().map(|w| w.id.clone()).collect();
        if ids != self.win_ids {
            self.win_ids = ids;
            if let Some(a) = &mut self.a11y {
                a.invalidate_roots();
            }
        }
        self.wins = wins;
    }

    fn app_pids(&self) -> Vec<u32> {
        let mut pids: Vec<u32> = self
            .wins
            .iter()
            .filter(|w| w.is_visible())
            .map(|w| w.pid)
            .collect();
        for w in &self.wins {
            if !pids.contains(&w.pid) {
                pids.push(w.pid);
            }
        }
        if !pids.contains(&self.pid) {
            pids.push(self.pid);
        }
        pids
    }

    fn wait_ready(&mut self) -> Result<(f64, f64)> {
        let (start, mut mapped) = (Instant::now(), None);
        let a11y_budget = Duration::from_millis(A11Y_STARTUP_MS);
        let mut win_delay = Duration::from_millis(2);
        let mut a11y_delay = Duration::from_millis(4);
        loop {
            if let Some(st) = self.child.try_wait()? {
                bail!("app exited: {st}");
            }
            let wins = self.app_wins(true).unwrap_or_default();
            if !wins.is_empty() {
                let first = *mapped.get_or_insert_with(Instant::now);
                let first_win_ms = ms(first.duration_since(start));
                self.sync_wins(wins);
                let pids = self.app_pids();
                if let Some(a) = &mut self.a11y {
                    match a.nodes_for_pids(&pids) {
                        Ok(ns) if ns.iter().any(Node::interactable) => {
                            self.nodes = ns;
                            self.has_a11y = true;
                        }
                        Ok(_) if first.elapsed() < a11y_budget => {
                            a.wait_for_event(a11y_delay);
                            a11y_delay =
                                (a11y_delay * 2).min(Duration::from_millis(20));
                            continue;
                        }
                        Err(e) if first.elapsed() < a11y_budget => {
                            self.last_a11y_err = Some(format!("{e:#}"));
                            a.wait_for_event(a11y_delay);
                            a11y_delay =
                                (a11y_delay * 2).min(Duration::from_millis(20));
                            continue;
                        }
                        Err(e) => {
                            let msg = format!("{e:#}");
                            eprintln!(
                                "[bombadil-linux] AT-SPI not ready ({msg})"
                            );
                            self.last_a11y_err = Some(msg);
                            self.a11y_retry = Instant::now()
                                + Duration::from_millis(A11Y_RETRY_MS);
                        }
                        Ok(ns) => {
                            self.nodes = ns;
                            self.a11y_retry = Instant::now()
                                + Duration::from_millis(A11Y_RETRY_MS);
                        }
                    }
                }
                self.seen.extend(self.wins.iter().map(|w| w.id.clone()));
                return Ok((first_win_ms, ms(first.elapsed())));
            }
            ensure!(
                start.elapsed() < Duration::from_secs(15),
                "startup timeout"
            );
            let seq = self.host.visual_seq();
            if self.host.has_visual_settling() {
                self.host.wait_for_frame(seq, win_delay);
            } else {
                sleep(win_delay);
            }
            win_delay = (win_delay * 2).min(Duration::from_millis(20));
        }
    }

    fn snapshot(&mut self) -> Result<Vec<Node>> {
        let pids = self.app_pids();
        let ns = self
            .a11y
            .as_mut()
            .context("no AT-SPI")?
            .nodes_for_pids(&pids)?;
        self.nodes = ns.clone();
        Ok(ns)
    }

    fn find_win_none(&mut self) -> Result<WindowInfo> {
        let ws = self.app_wins(true)?;
        self.sync_wins(ws.clone());
        resolve_window_none(&ws).ok_or_else(|| not_applied("no window"))
    }

    fn find_win_for_target(
        &mut self,
        target: &[Segment],
        win_pos: usize,
        node: Option<&Node>,
    ) -> Result<(WindowInfo, usize)> {
        let started = Instant::now();
        let fallback_after = Duration::from_millis(250);
        let dl = started + Duration::from_millis(500);
        loop {
            let seq = self.host.visual_seq();
            let ws = self.app_wins(true)?;
            self.sync_wins(ws.clone());
            if let Some(found) = resolve_window_for_target(
                &ws,
                target,
                win_pos,
                node,
                &self.nodes,
                started.elapsed() >= fallback_after,
            )? {
                return Ok(found);
            }
            if Instant::now() >= dl {
                return Err(not_applied("no window"));
            }
            if self.host.has_visual_settling() {
                self.host.wait_for_frame(seq, Duration::from_millis(5));
            } else {
                sleep(Duration::from_millis(5));
            }
        }
    }

    fn focus(&mut self, id: &str) -> Result<()> {
        if !self.host.focus_window(id)? {
            return Err(not_applied("window vanished before focus"));
        }
        let dl = Instant::now() + IO_TO;
        while self.host.active_window()?.as_deref() != Some(id) {
            if Instant::now() >= dl {
                return Err(not_applied("window did not acquire focus"));
            }
            sleep(Duration::from_millis(5));
        }
        Ok(())
    }

    fn node_click_point(
        node: &Node,
        win: &WindowInfo,
        nodes: &[Node],
        min_clip_depth: usize,
    ) -> Result<(f64, f64)> {
        let [x, y, w, h] =
            node.window_bounds.ok_or_else(|| not_applied("no bounds"))?;
        let [_, _, ww, wh] = win.bounds;
        // Clamp partially-clipped or GTK4 CSD negative-origin widgets to
        // their visible intersection within the window before clicking.
        let mut x0 = x.max(0);
        let mut y0 = y.max(0);
        let mut x1 = x.saturating_add(w).min(ww);
        let mut y1 = y.saturating_add(h).min(wh);
        if x1 <= x0 || y1 <= y0 {
            return Err(not_applied("outside window"));
        }
        // Clip against any ancestor ScrollPane/Viewport within the same
        // surface coordinate space so partially scrolled widgets are clicked
        // at the center of their visible slice and fully clipped ones fail.
        for anc in nodes {
            let len = anc.selector.len();
            if len <= min_clip_depth || len >= node.selector.len() {
                continue;
            }
            if !node.selector.starts_with(&anc.selector) {
                continue;
            }
            let is_clipper = anc.selector.last().is_some_and(|s| {
                matches!(s.role.as_str(), "ScrollPane" | "Viewport")
            });
            if !is_clipper {
                continue;
            }
            let Some([ax, ay, aw, ah]) = anc.window_bounds else {
                continue;
            };
            if aw <= 0 || ah <= 0 {
                continue;
            }
            x0 = x0.max(ax);
            y0 = y0.max(ay);
            x1 = x1.min(ax.saturating_add(aw));
            y1 = y1.min(ay.saturating_add(ah));
            if x1 <= x0 || y1 <= y0 {
                return Err(not_applied("outside viewport"));
            }
        }
        Ok((f64::from(x0 + (x1 - x0) / 2), f64::from(y0 + (y1 - y0) / 2)))
    }

    fn coords(
        &mut self,
        w: &WindowInfo,
        x: f64,
        y: f64,
        norm: bool,
        allow_outside_window: bool,
    ) -> Result<(i64, i64)> {
        let [wx, wy, ww, wh] = w.bounds.map(i64::from);
        let (lx, ly) = if norm {
            (
                (x * (ww - 1).max(0) as f64).round() as i64,
                (y * (wh - 1).max(0) as f64).round() as i64,
            )
        } else {
            (x.round() as i64, y.round() as i64)
        };
        let (ax, ay) = (wx + lx, wy + ly);
        let in_win = lx >= 0 && ly >= 0 && lx < ww && ly < wh;
        if !in_win {
            let in_any_app_win = self.wins.iter().any(|u| {
                u.is_visible()
                    && ax >= i64::from(u.bounds[0])
                    && ay >= i64::from(u.bounds[1])
                    && ax
                        < i64::from(u.bounds[0])
                            .saturating_add(i64::from(u.bounds[2]))
                    && ay
                        < i64::from(u.bounds[1])
                            .saturating_add(i64::from(u.bounds[3]))
            });
            let has_popup = self.wins.iter().any(is_popup_win);
            if !(allow_outside_window
                && (in_any_app_win || has_popup || self.host.is_headless()))
            {
                return Err(not_applied("outside window"));
            }
        }
        let fits = |m: &Monitor| {
            (0..i64::from(m.width)).contains(&ax)
                && (0..i64::from(m.height)).contains(&ay)
        };
        if !fits(&self.mon) {
            self.mon = Monitor::validate_single(&self.host.monitors()?)?;
            if !fits(&self.mon) {
                return Err(not_applied("target outside monitor"));
            }
        }
        Ok((ax, ay))
    }

    fn settle_after_window_input(&mut self, action: &WindowAction, seq: u64) {
        if self.settle.is_zero() {
            return;
        }
        let started = Instant::now();
        let has_watch = self.has_a11y
            && self.a11y.as_ref().is_some_and(Accessibility::has_watcher);
        let has_visual = self.host.has_visual_settling();
        match action {
            WindowAction::Wait => {
                if has_visual {
                    self.host.wait_for_frame(seq, self.settle);
                } else {
                    sleep(self.settle);
                }
            }
            WindowAction::Scroll { .. } => {
                // Smooth scroll animations span multiple frames; wait for
                // visual quiescence so AT-SPI extents are not cached mid-scroll.
                let budget = self.settle.max(Duration::from_millis(80));
                if has_visual {
                    let mut cur = seq;
                    let mut quiet = Duration::from_millis(25);
                    while started.elapsed() < budget {
                        let rem = budget.saturating_sub(started.elapsed());
                        let wait = rem.min(quiet);
                        if !self.host.wait_for_frame(cur, wait) {
                            break;
                        }
                        cur = self.host.visual_seq();
                        quiet = Duration::from_millis(25);
                    }
                } else if has_watch {
                    if let Some(a) = &self.a11y {
                        a.wait_for_event(budget);
                    }
                } else {
                    sleep(budget);
                }
            }
            WindowAction::Click { double: true, .. }
            | WindowAction::Hover { .. } => {
                let budget = (self.settle * 2).min(Duration::from_millis(120));
                if has_watch {
                    if let Some(a) = &self.a11y {
                        a.wait_for_event(budget);
                    }
                } else if has_visual {
                    self.host.wait_for_frame(seq, self.settle);
                } else {
                    sleep(self.settle);
                }
            }
            WindowAction::Click { .. } => {
                if has_visual {
                    self.host.wait_for_frame(seq, self.settle);
                    // Avoid snapping AT-SPI immediately on a ~14ms hover/ripple
                    // damage frame before Electron/Qt commits DOM/a11y updates.
                    if has_watch {
                        let rem = self
                            .settle
                            .saturating_sub(started.elapsed())
                            .min(Duration::from_millis(16));
                        if !rem.is_zero()
                            && let Some(a) = &self.a11y
                        {
                            a.wait_for_event(rem);
                        }
                    }
                } else if has_watch {
                    if let Some(a) = &self.a11y {
                        a.wait_for_event(self.settle);
                    }
                } else {
                    sleep(self.settle);
                }
            }
            _ => {
                if has_visual {
                    self.host.wait_for_frame(seq, self.settle);
                } else if has_watch {
                    if let Some(a) = &self.a11y {
                        a.wait_for_event(self.settle);
                    }
                } else {
                    sleep(self.settle);
                }
            }
        }
    }
}

impl Drop for DesktopBackend {
    fn drop(&mut self) {
        let _ = self.terminate();
    }
}

impl Backend for DesktopBackend {
    fn logs(&mut self) -> Result<Vec<LogBatch>> {
        self.journal
            .as_mut()
            .map_or_else(|| Ok(Vec::new()), Journal::poll)
    }
    fn windows(&mut self) -> Result<Vec<WindowInfo>> {
        Ok(self.wins.clone())
    }
    fn processes(&mut self) -> Result<Option<Vec<ProcessInfo>>> {
        self.procs.then(processes::snapshot).transpose()
    }
    fn screenshot(&mut self) -> Result<Option<ScreenshotBlob>> {
        let t0 = self.profiler.enabled().then(Instant::now);
        let (blob, cached) = self.host.latest_screenshot()?;
        if let (Some(t0), Some((_, step))) = (t0, self.cur_step.as_mut()) {
            step.screenshot_ms = ms(t0.elapsed());
            step.screenshot_cached = cached;
            step.screenshot_bytes = blob.as_ref().map_or(0, |b| b.bytes.len());
        }
        Ok(blob)
    }
    fn commit_observation(&mut self) {
        if let Some((started, mut step)) = self.cur_step.take() {
            step.total_ms = ms(started.elapsed());
            self.profiler.record_step(step);
        }
    }
    fn wait_for_change(&mut self, d: Duration) -> Result<()> {
        if let Some(a) = &self.a11y {
            a.wait_for_event(d);
        } else {
            sleep(d);
        }
        Ok(())
    }

    fn sync_after_action(
        &mut self,
        action: &Action,
        nodes: &[Node],
    ) -> Result<()> {
        let dl = Instant::now() + Duration::from_millis(60);
        let headless = self.host.is_headless();
        loop {
            let seq = self.host.visual_seq();
            let ws = self.app_wins(false)?;
            if window_sync_satisfied(action, nodes, &ws, headless) {
                self.sync_wins(ws);
                return Ok(());
            }
            let rem = dl.saturating_duration_since(Instant::now());
            if rem.is_zero() {
                self.sync_wins(ws);
                return Ok(());
            }
            let step = rem.min(Duration::from_millis(10));
            if self.host.has_visual_settling() {
                self.host.wait_for_frame(seq, step);
            } else {
                sleep(step);
            }
        }
    }

    fn observe(&mut self) -> Result<(bool, Vec<Node>)> {
        let t0 = self.profiler.enabled().then(Instant::now);
        let res = self.observe_inner();
        if let Some(t0) = t0 {
            let dt = ms(t0.elapsed());
            let (_, step) = self.cur_step.get_or_insert_with(|| {
                (
                    t0,
                    StepProfile {
                        kind: "init",
                        ..StepProfile::default()
                    },
                )
            });
            step.observe_ms += dt;
        }
        res
    }

    fn apply(&mut self, action: &Action) -> Result<()> {
        let t0 = self.profiler.enabled().then(Instant::now);
        let res = self.apply_inner(action);
        if let Some(t0) = t0
            && res.is_ok()
        {
            self.cur_step = Some((
                t0,
                StepProfile {
                    kind: "desktop",
                    apply_ms: ms(t0.elapsed()),
                    ..StepProfile::default()
                },
            ));
        }
        res
    }

    fn apply_window(&mut self, action: &WindowAction) -> Result<()> {
        let t0 = self.profiler.enabled().then(Instant::now);
        let res = self.apply_window_inner(action);
        if let Some(t0) = t0
            && let Ok((apply_ms, settle_ms)) = res
        {
            self.cur_step = Some((
                t0,
                StepProfile {
                    kind: "window",
                    apply_ms,
                    settle_ms,
                    ..StepProfile::default()
                },
            ));
        }
        res.map(|_| ())
    }

    fn terminate(&mut self) -> Result<()> {
        terminate_once(&mut self.terminated, self.pid, &mut self.child, || {
            self.profiler.log_summary();
        })
    }
}

impl DesktopBackend {
    fn observe_inner(&mut self) -> Result<(bool, Vec<Node>)> {
        if self.child.try_wait()?.is_some() {
            self.nodes.clear();
            self.wins.clear();
            self.win_ids.clear();
            return Ok((false, Vec::new()));
        }
        let ws = self.app_wins(false)?;
        self.sync_wins(ws);
        if self.a11y.is_none() {
            return Ok((true, Vec::new()));
        }
        if self.has_a11y {
            match self.snapshot() {
                Ok(ns) => {
                    self.a11y_fail_streak = 0;
                    return Ok((true, ns));
                }
                Err(e) => {
                    if self.child.try_wait()?.is_some() {
                        self.nodes.clear();
                        self.wins.clear();
                        self.win_ids.clear();
                        return Ok((false, Vec::new()));
                    }
                    self.a11y_fail_streak =
                        self.a11y_fail_streak.saturating_add(1);
                    let msg = format!("{e:#}");
                    if self.last_a11y_err.as_deref() != Some(&msg) {
                        eprintln!("[bombadil-linux] AT-SPI glitch ({msg})");
                        self.last_a11y_err = Some(msg);
                    }
                    if let Some(a) = &mut self.a11y {
                        a.invalidate_all();
                    }
                    if self.a11y_fail_streak >= MAX_A11Y_FAIL_STREAK {
                        return Err(e);
                    }
                    return Ok((true, Vec::new()));
                }
            }
        }
        if Instant::now() >= self.a11y_retry {
            match self.snapshot() {
                Ok(ns) if !ns.is_empty() => {
                    self.has_a11y = true;
                    self.a11y_fail_streak = 0;
                    return Ok((true, ns));
                }
                Err(e) => {
                    let msg = format!("{e:#}");
                    if self.last_a11y_err.as_deref() != Some(&msg) {
                        eprintln!("[bombadil-linux] AT-SPI probe ({msg})");
                        self.last_a11y_err = Some(msg);
                    }
                }
                Ok(_) => {}
            }
            self.a11y_retry =
                Instant::now() + Duration::from_millis(A11Y_RETRY_MS);
        }
        Ok((true, Vec::new()))
    }

    fn apply_inner(&mut self, action: &Action) -> Result<()> {
        action
            .validate()
            .map_err(|e| not_applied(format!("{e:#}")))?;
        if let Some(a) = &mut self.a11y {
            a.drain_events();
        }
        let mut node = match action.resolve(&self.nodes) {
            Ok(n) => n.clone(),
            Err(_) => {
                let snap = self
                    .snapshot()
                    .map_err(|e| not_applied(format!("{e:#}")))?;
                action
                    .resolve(&snap)
                    .map_err(|e| not_applied(format!("{e:#}")))?
                    .clone()
            }
        };
        let pos = action
            .target
            .iter()
            .position(|s| {
                matches!(
                    s.role.as_str(),
                    "Frame" | "Dialog" | "Alert" | "Window"
                )
            })
            .ok_or_else(|| not_applied("target has no window ancestor"))?;
        let (mut win, mut clip_depth) =
            self.find_win_for_target(&action.target, pos, Some(&node))?;
        let mut popup_win = is_popup_win(&win);
        let kbd = matches!(
            action.input,
            Input::Key { .. } | Input::ReplaceText { .. }
        );
        // Validate pre-input preconditions before mutating compositor focus.
        if matches!(action.input, Input::ReplaceText { .. }) && !node.editable {
            return Err(not_applied("not editable"));
        }
        if !matches!(action.input, Input::Chord { .. })
            && (!kbd || !node.focused)
        {
            let (cx, cy) =
                Self::node_click_point(&node, &win, &self.nodes, clip_depth)?;
            self.coords(&win, cx, cy, false, false)?;
        }
        // Never call focus_window on a mapped xdg_popup — activating a toplevel
        // or focusing a popup dismisses the active popup grab.
        if !popup_win {
            let switched = self.last_win.as_deref() != Some(win.id.as_str());
            let had_focus = win.focused;
            if !had_focus {
                self.focus(&win.id)?;
            }
            let mut waited_active = false;
            if switched {
                let (sel, dl) = (
                    &action.target[..=pos],
                    Instant::now() + Duration::from_millis(250),
                );
                while !self.nodes.iter().any(|n| n.selector == sel && n.active)
                    && Instant::now() < dl
                {
                    waited_active = true;
                    self.wait_for_change(Duration::from_millis(5))?;
                    let _ = self.snapshot();
                }
                if self.seen.insert(win.id.clone()) && !self.host.is_headless()
                {
                    sleep(Duration::from_millis(20));
                }
                self.last_win = Some(win.id.clone());
            }
            if !had_focus || waited_active {
                let snap = self
                    .snapshot()
                    .map_err(|e| not_applied(format!("{e:#}")))?;
                node = action
                    .resolve(&snap)
                    .map_err(|e| not_applied(format!("{e:#}")))?
                    .clone();
                (win, clip_depth) =
                    self.find_win_for_target(&action.target, pos, Some(&node))?;
                popup_win = is_popup_win(&win);
            }
        }
        if let Input::Chord { keys } = &action.input {
            return self.host.press_chord(keys);
        }
        if matches!(action.input, Input::ReplaceText { .. }) && !node.editable {
            return Err(not_applied("not editable"));
        }
        if !kbd || !node.focused {
            let (cx, cy) =
                Self::node_click_point(&node, &win, &self.nodes, clip_depth)?;
            let (ax, ay) = self.coords(&win, cx, cy, false, false)?;
            let prev_focused = self
                .nodes
                .iter()
                .find(|n| n.focused)
                .map(|n| n.selector.clone());
            let dbl = matches!(action.input, Input::DoubleClick);
            self.host.click(ax, ay, &self.mon, MouseButton::Left, dbl)?;
            if kbd {
                let (dl, mut d) =
                    (Instant::now() + IO_TO, Duration::from_millis(2));
                loop {
                    let snap = self
                        .snapshot()
                        .map_err(|e| not_applied(format!("{e:#}")))?;
                    if is_target_focused(
                        &snap,
                        action,
                        pos,
                        (cx, cy),
                        prev_focused.as_deref(),
                    ) {
                        break;
                    }
                    if popup_win {
                        let still_open =
                            self.app_wins(true)?.iter().any(|w| w.id == win.id);
                        if !still_open {
                            return Err(not_applied("unfocused"));
                        }
                    } else {
                        let act = self.host.active_window()?;
                        if act.as_deref() != Some(win.id.as_str()) {
                            return Err(not_applied("unfocused"));
                        }
                    }
                    if Instant::now() >= dl {
                        return Err(not_applied("target did not focus"));
                    }
                    self.wait_for_change(d)?;
                    d = (d * 2).min(Duration::from_millis(25));
                }
            }
        }
        match &action.input {
            Input::ReplaceText { text } => self.host.replace_text(text),
            Input::Key { key } => self.host.press_chord(&[*key]),
            _ => Ok(()),
        }
    }

    fn apply_window_inner(
        &mut self,
        action: &WindowAction,
    ) -> Result<(f64, f64)> {
        let t_apply = self.profiler.enabled().then(Instant::now);
        action
            .validate()
            .map_err(|e| not_applied(format!("{e:#}")))?;
        let seq = if matches!(action, WindowAction::Wait) {
            if let Some(a) = &mut self.a11y {
                a.drain_events();
            }
            self.host.visual_seq()
        } else {
            let win = self.find_win_none()?;
            use WindowAction as W;
            // Pre-validate coordinates before changing compositor focus.
            let target_pt = match *action {
                W::Click {
                    x,
                    y,
                    normalized: n,
                    ..
                }
                | W::Scroll {
                    x,
                    y,
                    normalized: n,
                    ..
                }
                | W::Hover {
                    x,
                    y,
                    normalized: n,
                } => Some(self.coords(&win, x, y, n, true)?),
                _ => None,
            };
            if !win.focused && !is_popup_win(&win) {
                self.focus(&win.id)?;
            }
            // Capture visual_seq and drain AT-SPI events AFTER focus so a focus
            // frame does not prematurely satisfy settle_after_window_input.
            if let Some(a) = &mut self.a11y {
                a.drain_events();
            }
            let seq = self.host.visual_seq();
            match *action {
                W::Click {
                    double: d,
                    button: b,
                    ..
                } => {
                    let (ax, ay) = target_pt.unwrap();
                    self.host.click(ax, ay, &self.mon, b, d)?;
                }
                W::Scroll {
                    delta_x: dx,
                    delta_y: dy,
                    ..
                } => {
                    let (ax, ay) = target_pt.unwrap();
                    self.host.scroll(ax, ay, &self.mon, dx, dy)?;
                }
                W::Hover { .. } => {
                    let (ax, ay) = target_pt.unwrap();
                    self.host.hover(ax, ay, &self.mon)?;
                }
                W::Key { key } => self.host.press_chord(&[key])?,
                W::Chord { ref keys } => self.host.press_chord(keys)?,
                W::TypeText { ref text } => self.host.type_text(text)?,
                W::Wait => {}
            }
            seq
        };
        let apply_ms = t_apply.map_or(0.0, |t| ms(t.elapsed()));
        let t_settle = self.profiler.enabled().then(Instant::now);
        self.settle_after_window_input(action, seq);
        let settle_ms = t_settle.map_or(0.0, |t| ms(t.elapsed()));
        Ok((apply_ms, settle_ms))
    }
}

fn terminate_once(
    terminated: &mut bool,
    pid: u32,
    child: &mut Child,
    on_first: impl FnOnce(),
) -> Result<()> {
    if *terminated {
        return Ok(());
    }
    *terminated = true;
    on_first();
    unsafe {
        libc::kill(-(pid as libc::pid_t), libc::SIGKILL);
    }
    if child.try_wait()?.is_none() {
        let _ = child.kill();
    }
    let _ = child.wait();
    Ok(())
}

fn is_popup_win(w: &WindowInfo) -> bool {
    w.id.starts_with("popup-")
}

fn is_subsurface_popup(w: &WindowInfo) -> bool {
    w.id.starts_with("popup-sub-")
}

fn is_toplevel_window_selector(target: &[Segment]) -> bool {
    let Some(last) = target.last() else {
        return false;
    };
    let is_win =
        matches!(last.role.as_str(), "Dialog" | "Alert" | "Frame" | "Window");
    let has_outer_win = target[..target.len() - 1].iter().any(|s| {
        matches!(s.role.as_str(), "Dialog" | "Alert" | "Frame" | "Window")
    });
    is_win && !has_outer_win
}

fn is_popup_item_selector(target: &[Segment]) -> bool {
    if target.len() < 2 {
        return false;
    }
    if target[..target.len() - 1]
        .iter()
        .any(|s| matches!(s.role.as_str(), "Menu" | "PopupMenu" | "Popover"))
    {
        return true;
    }
    let last_role = target.last().map(|s| s.role.as_str());
    let parent_role = target[target.len() - 2].role.as_str();
    matches!(
        last_role,
        Some("MenuItem" | "CheckMenuItem" | "RadioMenuItem")
    ) && parent_role != "MenuBar"
}

fn resolve_window_none(ws: &[WindowInfo]) -> Option<WindowInfo> {
    // Prefer topmost focused non-popup toplevel, then topmost non-popup
    // toplevel, then topmost focused popup, then topmost window overall.
    ws.iter()
        .rev()
        .find(|w| !is_popup_win(w) && w.focused)
        .or_else(|| ws.iter().rev().find(|w| !is_popup_win(w)))
        .or_else(|| ws.iter().rev().find(|w| w.focused))
        .or_else(|| ws.last())
        .cloned()
}

fn bounds_fit_popup(bounds: [i32; 4], popup: &WindowInfo) -> bool {
    let [nx, ny, nw, nh] = bounds;
    let [_, _, pw, ph] = popup.bounds;
    nx >= -4
        && ny >= -4
        && nw > 0
        && nh > 0
        && nx.saturating_add(nw) <= pw.saturating_add(4)
        && ny.saturating_add(nh) <= ph.saturating_add(4)
}

fn pick_popup(
    popups: &[&WindowInfo],
    node: Option<&Node>,
) -> Option<WindowInfo> {
    let fits = |p: &&WindowInfo| {
        node.and_then(|n| n.window_bounds)
            .is_some_and(|b| bounds_fit_popup(b, p))
    };
    popups
        .iter()
        .rev()
        .find(|p| p.focused && fits(p))
        .or_else(|| popups.iter().rev().find(|p| fits(p)))
        .or_else(|| popups.iter().rev().find(|p| p.focused))
        .or_else(|| popups.last())
        .map(|p| (*p).clone())
}

fn pick_popup_preferring(
    popups: &[&WindowInfo],
    node: Option<&Node>,
    prefer_subsurface: Option<bool>,
) -> Option<WindowInfo> {
    if let Some(want_sub) = prefer_subsurface {
        let filtered: Vec<&WindowInfo> = popups
            .iter()
            .copied()
            .filter(|p| is_subsurface_popup(p) == want_sub)
            .collect();
        if let Some(found) = pick_popup(&filtered, node) {
            return Some(found);
        }
    }
    pick_popup(popups, node)
}

fn bounds_contained_in(inner: [i32; 4], outer: [i32; 4]) -> bool {
    let [ix, iy, iw, ih] = inner;
    let [ox, oy, ow, oh] = outer;
    ix >= ox.saturating_sub(4)
        && iy >= oy.saturating_sub(4)
        && ix.saturating_add(iw) <= ox.saturating_add(ow).saturating_add(4)
        && iy.saturating_add(ih) <= oy.saturating_add(oh).saturating_add(4)
}

fn match_popup_window(
    target: &[Segment],
    win_pos: usize,
    node: Option<&Node>,
    nodes: &[Node],
    toplevels: &[&WindowInfo],
    popups: &[&WindowInfo],
) -> Option<(WindowInfo, usize)> {
    if popups.is_empty() {
        return None;
    }
    let win_seg = &target[win_pos];
    if win_seg.role == "Window" && win_seg.name.is_empty() {
        return pick_popup_preferring(popups, node, Some(false))
            .map(|p| (p, win_pos));
    }
    if let Some(d) =
        target[..target.len().saturating_sub(1)]
            .iter()
            .rposition(|s| {
                matches!(s.role.as_str(), "Menu" | "PopupMenu" | "Popover")
            })
    {
        let prefer_sub = target[d].role == "Popover";
        return pick_popup_preferring(popups, node, Some(prefer_sub))
            .map(|p| (p, d));
    }
    let last_role = target.last().map(|s| s.role.as_str());
    let parent_role =
        target.len().checked_sub(2).map(|i| target[i].role.as_str());
    if matches!(
        last_role,
        Some("MenuItem" | "CheckMenuItem" | "RadioMenuItem")
    ) && parent_role != Some("MenuBar")
    {
        return pick_popup_preferring(popups, node, Some(false))
            .map(|p| (p, win_pos));
    }
    if last_role == Some("ListItem")
        && let Some(d) = target[..target.len().saturating_sub(1)]
            .iter()
            .rposition(|s| s.role == "ComboBox")
    {
        return pick_popup_preferring(popups, node, Some(false))
            .map(|p| (p, d));
    }
    // GTK3 GtkPopover is created as a wl_subsurface (`popup-sub-*`) and exposed
    // in AT-SPI as a `Panel` either directly under the Frame (`len == win_pos + 2`)
    // or under its `relative_to` widget with a coordinate-space reset to `(0, 0)`
    // of the subsurface. Never apply this heuristic to `xdg_popup`s or normal
    // layout Panels contained inside a Frame ancestor so main-window clicks
    // cannot be hijacked while a popup is open.
    let subsurfaces: Vec<&WindowInfo> = popups
        .iter()
        .copied()
        .filter(|p| is_subsurface_popup(p))
        .collect();
    if subsurfaces.is_empty() {
        return None;
    }
    let node_bounds = node.and_then(|n| n.window_bounds)?;
    let frame_size = toplevels
        .iter()
        .find(|w| w.title == win_seg.name)
        .or_else(|| toplevels.last())
        .map(|w| (w.bounds[2], w.bounds[3]));
    let mut ordered: Vec<&WindowInfo> = subsurfaces
        .iter()
        .rev()
        .copied()
        .filter(|p| p.focused)
        .collect();
    ordered.extend(subsurfaces.iter().rev().copied().filter(|p| !p.focused));
    for p in ordered {
        if !bounds_fit_popup(node_bounds, p) {
            continue;
        }
        let [_, _, pw, ph] = p.bounds;
        for anc in nodes {
            let len = anc.selector.len();
            if len <= win_pos + 1 || len >= target.len() {
                continue;
            }
            if !target.starts_with(&anc.selector) {
                continue;
            }
            if anc.selector.last().map(|s| s.role.as_str()) != Some("Panel") {
                continue;
            }
            let Some([ax, ay, aw, ah]) = anc.window_bounds else {
                continue;
            };
            if frame_size == Some((aw, ah)) {
                continue;
            }
            let fits_subsurface = (-4..=32).contains(&ax)
                && (-4..=32).contains(&ay)
                && aw > 0
                && ah > 0
                && ax.saturating_add(aw) <= pw.saturating_add(4)
                && ay.saturating_add(ah) <= ph.saturating_add(4)
                && pw.saturating_sub(aw) <= 64
                && ph.saturating_sub(ah) <= 64
                && aw.saturating_mul(2) >= pw
                && ah.saturating_mul(2) >= ph;
            if !fits_subsurface {
                continue;
            }
            // Either a direct Panel child of Frame (GtkWindowAccessible popover
            // attachment) with no intermediate layout containers, or a Panel
            // whose bounds reset outside its direct parent's windowBounds
            // (separate GdkWindow subsurface attached to a relative_to widget).
            let direct_frame_child = len == win_pos + 2;
            let coord_reset = !direct_frame_child
                && nodes.iter().any(|par| {
                    par.selector == anc.selector[..len - 1]
                        && par.window_bounds.is_some_and(|pb| {
                            !bounds_contained_in([ax, ay, aw, ah], pb)
                        })
                });
            if direct_frame_child || coord_reset {
                return Some((p.clone(), len - 1));
            }
        }
    }
    None
}

fn resolve_window_for_target(
    ws: &[WindowInfo],
    target: &[Segment],
    win_pos: usize,
    node: Option<&Node>,
    nodes: &[Node],
    allow_single_fallback: bool,
) -> Result<Option<(WindowInfo, usize)>> {
    let popups: Vec<&WindowInfo> =
        ws.iter().filter(|w| is_popup_win(w)).collect();
    let toplevels: Vec<&WindowInfo> =
        ws.iter().filter(|w| !is_popup_win(w)).collect();

    if let Some(found) =
        match_popup_window(target, win_pos, node, nodes, &toplevels, &popups)
    {
        return Ok(Some(found));
    }

    let win_seg = &target[win_pos];
    let role = win_seg.role.as_str();
    let name = win_seg.name.as_str();

    let exact: Vec<&WindowInfo> = toplevels
        .iter()
        .copied()
        .filter(|w| w.title == name)
        .collect();
    if exact.len() == 1 {
        return Ok(Some((exact[0].clone(), win_pos)));
    }
    if exact.len() > 1 {
        let foc: Vec<_> = exact.iter().copied().filter(|w| w.focused).collect();
        if foc.len() == 1 {
            return Ok(Some((foc[0].clone(), win_pos)));
        }
        return Err(not_applied(format!("ambiguous windows for {name:?}")));
    }

    // Untitled dialogs (`Dialog ""`) and stock alerts (`Alert "Information"`
    // where Wayland `xdg_toplevel.title == ""`): match a focused untitled
    // non-popup dialog (or unique untitled alert/dialog) immediately instead of
    // spinning 500ms.
    let focused_untitled: Vec<&WindowInfo> = toplevels
        .iter()
        .copied()
        .filter(|w| w.title.is_empty() && w.focused)
        .collect();
    if focused_untitled.len() == 1
        && matches!(role, "Dialog" | "Alert" | "Window")
    {
        let other_untitled_node = !name.is_empty()
            && role != "Alert"
            && nodes.iter().any(|n| {
                n.showing
                    && is_toplevel_window_selector(&n.selector)
                    && n.selector != target[..=win_pos]
                    && n.selector.last().is_some_and(|s| {
                        matches!(s.role.as_str(), "Dialog" | "Alert")
                            && s.name.is_empty()
                    })
            });
        if !other_untitled_node || allow_single_fallback {
            return Ok(Some((focused_untitled[0].clone(), win_pos)));
        }
    }
    if role == "Alert" || name.is_empty() {
        let untitled: Vec<&WindowInfo> = toplevels
            .iter()
            .copied()
            .filter(|w| w.title.is_empty())
            .collect();
        if untitled.len() == 1 {
            return Ok(Some((untitled[0].clone(), win_pos)));
        }
    }

    // Focused non-popup dialog stacked above main whose Wayland title differs
    // from its AT-SPI accessible name (e.g. stock Alert or external compositor
    // app_id fallback), provided no other AT-SPI toplevel claims that title.
    if toplevels.len() > 1
        && matches!(role, "Dialog" | "Alert")
        && let Some(top) = toplevels.last().copied().filter(|w| w.focused)
    {
        let claimed_by_other = nodes.iter().any(|n| {
            n.showing
                && is_toplevel_window_selector(&n.selector)
                && n.selector != target[..=win_pos]
                && n.selector.last().is_some_and(|s| s.name == top.title)
        });
        if !claimed_by_other
            && (name.is_empty() || role == "Alert" || allow_single_fallback)
        {
            return Ok(Some((top.clone(), win_pos)));
        }
    }

    if toplevels.len() == 1
        && (allow_single_fallback
            || (toplevels[0].focused && (name.is_empty() || role == "Alert")))
    {
        return Ok(Some((toplevels[0].clone(), win_pos)));
    }

    Ok(None)
}

fn window_sync_satisfied(
    action: &Action,
    nodes: &[Node],
    ws: &[WindowInfo],
    is_headless: bool,
) -> bool {
    let toplevels: Vec<&WindowInfo> = ws
        .iter()
        .filter(|w| w.is_visible() && !is_popup_win(w))
        .collect();

    match &action.expect {
        Expectation::Present { target }
            if is_toplevel_window_selector(target) =>
        {
            let seg = target.last().unwrap();
            let ok = if seg.role == "Window" && seg.name.is_empty() {
                !is_headless
                    || ws.iter().any(|w| w.is_visible() && is_popup_win(w))
            } else if !seg.name.is_empty() && seg.role != "Alert" {
                toplevels.iter().any(|w| w.title == seg.name)
            } else {
                toplevels
                    .iter()
                    .any(|w| w.title == seg.name || w.title.is_empty())
            };
            if !ok {
                return false;
            }
        }
        Expectation::Absent { target }
            if is_toplevel_window_selector(target) =>
        {
            let seg = target.last().unwrap();
            let ok = if seg.role == "Window" && seg.name.is_empty() {
                !is_headless
                    || !ws.iter().any(|w| w.is_visible() && is_popup_win(w))
            } else if !seg.name.is_empty() && seg.role != "Alert" {
                !toplevels.iter().any(|w| w.title == seg.name)
            } else {
                true
            };
            if !ok {
                return false;
            }
        }
        Expectation::Present { target }
            if is_headless
                && is_popup_item_selector(target)
                && !ws.iter().any(|w| w.is_visible() && is_popup_win(w)) =>
        {
            return false;
        }
        _ => {}
    }

    let atspi_toplevels = nodes
        .iter()
        .filter(|n| {
            n.showing
                && is_toplevel_window_selector(&n.selector)
                && n.selector.last().is_some_and(|s| {
                    matches!(s.role.as_str(), "Frame" | "Dialog" | "Alert")
                })
        })
        .count();
    if atspi_toplevels > 0 && toplevels.len() != atspi_toplevels {
        return false;
    }

    true
}

fn focus_scope(target: &[Segment], win_pos: usize) -> &[Segment] {
    let pos = target
        .iter()
        .rposition(|s| {
            matches!(s.role.as_str(), "Dialog" | "Alert" | "Frame" | "Window")
        })
        .unwrap_or(win_pos);
    &target[..=pos]
}

fn is_target_focused(
    snap: &[Node],
    action: &Action,
    win_pos: usize,
    (cx, cy): (f64, f64),
    prev_focused: Option<&[Segment]>,
) -> bool {
    if resolve(snap, &action.target).is_ok_and(|n| n.focused) {
        return true;
    }
    let hit_bounds = |n: &Node| {
        n.window_bounds.is_some_and(|[bx, by, bw, bh]| {
            let (x0, y0) = (f64::from(bx), f64::from(by));
            let (x1, y1) = (
                f64::from(bx.saturating_add(bw)),
                f64::from(by.saturating_add(bh)),
            );
            cx >= x0 && cx <= x1 && cy >= y0 && cy <= y1
        })
    };
    if snap.iter().any(|n| {
        n.focused
            && (n.selector.starts_with(&action.target)
                || (matches!(action.input, Input::ReplaceText { .. })
                    && n.editable
                    && prev_focused != Some(n.selector.as_slice())
                    && hit_bounds(n)))
    }) {
        return true;
    }
    // WAI-ARIA comboboxes with aria-activedescendant (e.g. Electron/Chromium
    // command palettes) expose AT-SPI STATE_FOCUSED on the active popup option
    // while DOM keyboard focus stays on the expanded editable ComboBox input.
    let aria_combobox = resolve(snap, &action.target).is_ok_and(|t| {
        t.editable
            && t.expanded == Some(true)
            && t.selector.last().is_some_and(|s| s.role == "ComboBox")
    });
    if aria_combobox {
        let scope = focus_scope(&action.target, win_pos);
        return snap.iter().any(|n| {
            n.focused
                && n.selector.starts_with(scope)
                && n.selector.last().is_some_and(|s| {
                    matches!(
                        s.role.as_str(),
                        "ListItem" | "MenuItem" | "TreeItem" | "TableCell"
                    )
                })
        });
    }
    false
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::model::Expectation;

    fn seg(role: &str, name: &str) -> Segment {
        Segment {
            role: role.into(),
            name: name.into(),
            index: None,
        }
    }

    fn node(
        selector: Vec<Segment>,
        focused: bool,
        editable: bool,
        expanded: Option<bool>,
        window_bounds: Option<[i32; 4]>,
    ) -> Node {
        Node {
            selector,
            enabled: true,
            showing: true,
            focused,
            selected: false,
            editable,
            checked: None,
            expanded,
            pressed: None,
            actions: Vec::new(),
            window_bounds,
            text: Some(String::new()),
            value: None,
            active: false,
        }
    }

    #[test]
    fn aria_combobox_activedescendant_focus_is_scoped_and_requires_expanded() {
        let combo_sel = vec![
            seg("Application", "electron"),
            seg("Frame", "T3 Code"),
            seg("Dialog", "Command palette"),
            seg("ComboBox", "Search..."),
        ];
        let item_in_dlg = vec![
            seg("Application", "electron"),
            seg("Frame", "T3 Code"),
            seg("Dialog", "Command palette"),
            seg("ListBox", ""),
            seg("ListItem", "New project"),
        ];
        let item_outside_dlg = vec![
            seg("Application", "electron"),
            seg("Frame", "T3 Code"),
            seg("ListItem", "Sidebar item"),
        ];
        let action = Action {
            target: combo_sel.clone(),
            input: Input::ReplaceText {
                text: "hello".into(),
            },
            expect: Expectation::Text {
                target: combo_sel.clone(),
                value: "hello".into(),
            },
        };

        // Expanded editable ComboBox + focused ListItem inside same Dialog => focused.
        let snap_ok = vec![
            node(
                combo_sel.clone(),
                false,
                true,
                Some(true),
                Some([345, 76, 556, 35]),
            ),
            node(
                item_in_dlg.clone(),
                true,
                false,
                None,
                Some([345, 150, 552, 48]),
            ),
        ];
        assert!(is_target_focused(
            &snap_ok,
            &action,
            1,
            (623.0, 93.0),
            Some(&item_in_dlg)
        ));

        // Collapsed ComboBox must NOT match.
        let snap_collapsed = vec![
            node(
                combo_sel.clone(),
                false,
                true,
                Some(false),
                Some([345, 76, 556, 35]),
            ),
            node(item_in_dlg, true, false, None, Some([345, 150, 552, 48])),
        ];
        assert!(!is_target_focused(
            &snap_collapsed,
            &action,
            1,
            (623.0, 93.0),
            None
        ));

        // Focused ListItem outside the ComboBox's Dialog must NOT match.
        let snap_outside = vec![
            node(combo_sel, false, true, Some(true), Some([345, 76, 556, 35])),
            node(
                item_outside_dlg,
                true,
                false,
                None,
                Some([10, 100, 200, 30]),
            ),
        ];
        assert!(!is_target_focused(
            &snap_outside,
            &action,
            1,
            (623.0, 93.0),
            None
        ));
    }

    fn win_info(
        id: &str,
        title: &str,
        focused: bool,
        bounds: [i32; 4],
    ) -> WindowInfo {
        WindowInfo {
            id: id.into(),
            pid: 100,
            title: title.into(),
            mapped: true,
            focused,
            bounds,
        }
    }

    #[test]
    fn scroll_pane_and_viewport_clipping_centers_visible_slice_and_rejects_hidden()
     {
        let win = win_info("1", "ScrollApp", true, [0, 0, 640, 400]);
        let sc_sel = vec![
            seg("Application", "app"),
            seg("Frame", "ScrollApp"),
            seg("ScrollPane", "Items scroller"),
        ];
        let vp_sel = vec![
            seg("Application", "app"),
            seg("Frame", "ScrollApp"),
            seg("ScrollPane", "Items scroller"),
            seg("Viewport", ""),
        ];
        let row_top_clipped = node(
            vec![
                seg("Application", "app"),
                seg("Frame", "ScrollApp"),
                seg("ScrollPane", "Items scroller"),
                seg("Viewport", ""),
                seg("Button", "Row 01"),
            ],
            false,
            false,
            None,
            Some([12, 50, 616, 34]),
        );
        let row_bottom_clipped = node(
            vec![
                seg("Application", "app"),
                seg("Frame", "ScrollApp"),
                seg("ScrollPane", "Items scroller"),
                seg("Viewport", ""),
                seg("Button", "Row 08"),
            ],
            false,
            false,
            None,
            Some([12, 338, 616, 34]),
        );
        let row_fully_outside = node(
            vec![
                seg("Application", "app"),
                seg("Frame", "ScrollApp"),
                seg("ScrollPane", "Items scroller"),
                seg("Viewport", ""),
                seg("Button", "Row 00"),
            ],
            false,
            false,
            None,
            Some([12, 10, 616, 34]),
        );
        let nodes = vec![
            node(sc_sel, false, false, None, Some([12, 74, 616, 272])),
            node(vp_sel, false, false, None, Some([12, 74, 600, 272])),
            row_top_clipped.clone(),
            row_bottom_clipped.clone(),
            row_fully_outside.clone(),
        ];

        // Visible slice of Row 01: x=[12..612], y=[74..84] -> center (312, 79).
        let (cx, cy) =
            DesktopBackend::node_click_point(&row_top_clipped, &win, &nodes, 1)
                .unwrap();
        assert_eq!((cx, cy), (312.0, 79.0));

        // Visible slice of Row 08: x=[12..612], y=[338..346] -> center (312, 342).
        let (cx, cy) = DesktopBackend::node_click_point(
            &row_bottom_clipped,
            &win,
            &nodes,
            1,
        )
        .unwrap();
        assert_eq!((cx, cy), (312.0, 342.0));

        // Row 00 is completely above ScrollPane [74..346] -> NotApplied("outside viewport").
        let err = DesktopBackend::node_click_point(
            &row_fully_outside,
            &win,
            &nodes,
            1,
        )
        .unwrap_err();
        assert!(err.is::<NotApplied>());
        assert!(err.to_string().contains("outside viewport"));

        // Popup item under a Frame ScrollPane must NOT be clipped by the Frame's ScrollPane
        // when min_clip_depth is the popup container depth.
        let popup = win_info("popup-7", "", true, [20, 200, 150, 120]);
        let popup_item = node(
            vec![
                seg("Application", "app"),
                seg("Frame", "ScrollApp"),
                seg("ScrollPane", "Items scroller"),
                seg("ComboBox", "Picker"),
                seg("Menu", ""),
                seg("MenuItem", "Option 1"),
            ],
            false,
            false,
            None,
            Some([6, 8, 130, 24]),
        );
        let (px, py) =
            DesktopBackend::node_click_point(&popup_item, &popup, &nodes, 4)
                .unwrap();
        assert_eq!((px, py), (71.0, 20.0));
    }

    #[test]
    fn find_win_resolves_untitled_dialogs_alerts_and_popups() {
        let main = win_info("1", "MainWin", false, [0, 0, 800, 600]);
        let untitled = win_info("2", "", true, [200, 180, 360, 180]);
        let ws_alert = vec![main.clone(), untitled.clone()];

        // 1. Untitled Dialog "" matches focused untitled toplevel immediately.
        let dlg_target = vec![
            seg("Application", "app"),
            seg("Dialog", ""),
            seg("Button", "OK"),
        ];
        let (w, depth) = resolve_window_for_target(
            &ws_alert,
            &dlg_target,
            1,
            None,
            &[],
            false,
        )
        .unwrap()
        .unwrap();
        assert_eq!(w.id, "2");
        assert_eq!(depth, 1);

        // 2. Stock GTK3 Alert "Information" (Wayland title == "") matches focused untitled dialog.
        let alert_target = vec![
            seg("Application", "app"),
            seg("Alert", "Information"),
            seg("Button", "OK"),
        ];
        let (w, _) = resolve_window_for_target(
            &ws_alert,
            &alert_target,
            1,
            None,
            &[],
            false,
        )
        .unwrap()
        .unwrap();
        assert_eq!(w.id, "2");

        // 3. Named Dialog "Dialog Two" must NOT mismatch Dialog "Dialog One" while still mapping.
        let dlg1 = win_info("2", "Dialog One", true, [150, 150, 360, 220]);
        let dlg1_node = node(
            vec![seg("Application", "app"), seg("Dialog", "Dialog One")],
            false,
            false,
            None,
            Some([0, 0, 360, 220]),
        );
        let dlg2_target = vec![
            seg("Application", "app"),
            seg("Dialog", "Dialog Two"),
            seg("Button", "Apply"),
        ];
        let pending = resolve_window_for_target(
            &[main.clone(), dlg1],
            &dlg2_target,
            1,
            None,
            &[dlg1_node],
            false,
        )
        .unwrap();
        assert!(pending.is_none());

        // 4. GTK3 ComboBox/Menu popup resolves to popup-* window, not Frame.
        let main_foc = win_info("1", "DeepStateApp", true, [0, 0, 800, 600]);
        let popup_menu = win_info("popup-42", "", true, [12, 139, 137, 150]);
        let ws_popup = vec![main_foc.clone(), popup_menu.clone()];
        let menu_item_sel = vec![
            seg("Application", "app"),
            seg("Frame", "DeepStateApp"),
            seg("ComboBox", "Color combo"),
            seg("Menu", ""),
            seg("MenuItem", "Choice Three"),
        ];
        let menu_item_node = node(
            menu_item_sel.clone(),
            false,
            false,
            None,
            Some([6, 67, 125, 29]),
        );
        let (w, depth) = resolve_window_for_target(
            &ws_popup,
            &menu_item_sel,
            1,
            Some(&menu_item_node),
            std::slice::from_ref(&menu_item_node),
            false,
        )
        .unwrap()
        .unwrap();
        assert_eq!(w.id, "popup-42");
        assert_eq!(depth, 3);

        // 5. GTK3 Window "" popup resolves to popup-* window.
        let win_popup_sel = vec![
            seg("Application", "app"),
            seg("Window", ""),
            seg("MenuItem", "Action Alpha"),
        ];
        let (w, _) = resolve_window_for_target(
            &ws_popup,
            &win_popup_sel,
            1,
            None,
            &[],
            false,
        )
        .unwrap()
        .unwrap();
        assert_eq!(w.id, "popup-42");

        // 6. GTK3 GtkPopover (Panel child under Frame) resolves to popup-sub-*,
        // while Outside Target on Frame still resolves to Frame.
        let popup_pop =
            win_info("popup-sub-99", "", true, [145, 139, 218, 124]);
        let ws_pop = vec![main_foc, popup_pop];
        let panel_sel = vec![
            seg("Application", "app"),
            seg("Frame", "DeepStateApp"),
            seg("Panel", ""),
        ];
        let apply_sel = vec![
            seg("Application", "app"),
            seg("Frame", "DeepStateApp"),
            seg("Panel", ""),
            seg("Button", "Popover Apply"),
        ];
        let outside_sel = vec![
            seg("Application", "app"),
            seg("Frame", "DeepStateApp"),
            seg("Filler", ""),
            seg("Button", "Outside Target"),
        ];
        let apply_node = node(
            apply_sel.clone(),
            false,
            false,
            None,
            Some([25, 65, 168, 34]),
        );
        let outside_node = node(
            outside_sel.clone(),
            false,
            false,
            None,
            Some([278, 105, 110, 34]),
        );
        let pop_nodes = vec![
            node(panel_sel, false, false, None, Some([12, 12, 194, 100])),
            apply_node.clone(),
            outside_node.clone(),
        ];
        let (w, _) = resolve_window_for_target(
            &ws_pop,
            &apply_sel,
            1,
            Some(&apply_node),
            &pop_nodes,
            false,
        )
        .unwrap()
        .unwrap();
        assert_eq!(w.id, "popup-sub-99");

        let (w, _) = resolve_window_for_target(
            &ws_pop,
            &outside_sel,
            1,
            Some(&outside_node),
            &pop_nodes,
            false,
        )
        .unwrap()
        .unwrap();
        assert_eq!(w.id, "1");
    }

    #[test]
    fn main_window_top_left_panel_is_not_hijacked_while_popup_is_open() {
        let main = win_info("1", "DeepStateApp", true, [0, 0, 800, 600]);
        let xdg_popup = win_info("popup-42", "", true, [300, 200, 218, 124]);
        let sub_popup = win_info("popup-sub-1", "", true, [145, 139, 218, 124]);

        // (a) Main-window widget inside a layout Filler -> top-left Panel whose
        // bounds match an open popup's exact size MUST resolve to Frame, whether
        // the open popup is an xdg_popup (`popup-*`) or a subsurface (`popup-sub-*`).
        let root_filler_sel = vec![
            seg("Application", "app"),
            seg("Frame", "DeepStateApp"),
            seg("Filler", ""),
        ];
        let top_left_panel_sel = vec![
            seg("Application", "app"),
            seg("Frame", "DeepStateApp"),
            seg("Filler", ""),
            seg("Panel", ""),
        ];
        let main_btn_sel = vec![
            seg("Application", "app"),
            seg("Frame", "DeepStateApp"),
            seg("Filler", ""),
            seg("Panel", ""),
            seg("Button", "Main Action"),
        ];
        let main_btn_node = node(
            main_btn_sel.clone(),
            false,
            false,
            None,
            Some([25, 65, 168, 34]),
        );
        let main_layout_nodes = vec![
            node(root_filler_sel, false, false, None, Some([0, 0, 800, 600])),
            node(
                top_left_panel_sel,
                false,
                false,
                None,
                Some([12, 12, 194, 100]),
            ),
            main_btn_node.clone(),
        ];

        for popup in [&xdg_popup, &sub_popup] {
            let ws = vec![main.clone(), popup.clone()];
            let (w, _) = resolve_window_for_target(
                &ws,
                &main_btn_sel,
                1,
                Some(&main_btn_node),
                &main_layout_nodes,
                false,
            )
            .unwrap()
            .unwrap();
            assert_eq!(
                w.id, "1",
                "main-window Panel widget must not be hijacked by {}",
                popup.id
            );
        }

        // (b) Even a direct-child Panel of Frame is NOT hijacked by an xdg_popup.
        let direct_panel_sel = vec![
            seg("Application", "app"),
            seg("Frame", "DeepStateApp"),
            seg("Panel", ""),
        ];
        let direct_btn_sel = vec![
            seg("Application", "app"),
            seg("Frame", "DeepStateApp"),
            seg("Panel", ""),
            seg("Button", "Main Action"),
        ];
        let direct_btn = node(
            direct_btn_sel.clone(),
            false,
            false,
            None,
            Some([25, 65, 168, 34]),
        );
        let direct_nodes = vec![
            node(
                direct_panel_sel,
                false,
                false,
                None,
                Some([12, 12, 194, 100]),
            ),
            direct_btn.clone(),
        ];
        let (w, _) = resolve_window_for_target(
            &[main.clone(), xdg_popup.clone()],
            &direct_btn_sel,
            1,
            Some(&direct_btn),
            &direct_nodes,
            false,
        )
        .unwrap()
        .unwrap();
        assert_eq!(w.id, "1");

        // (c) Real GtkPopover attached to relative_to ToggleButton with a
        // coordinate-space reset to (0, 0) of its wl_subsurface IS matched to popup-sub-*.
        let toggle_sel = vec![
            seg("Application", "app"),
            seg("Frame", "DeepStateApp"),
            seg("Filler", ""),
            seg("ToggleButton", "Open Popover"),
        ];
        let rel_panel_sel = vec![
            seg("Application", "app"),
            seg("Frame", "DeepStateApp"),
            seg("Filler", ""),
            seg("ToggleButton", "Open Popover"),
            seg("Panel", ""),
        ];
        let rel_apply_sel = vec![
            seg("Application", "app"),
            seg("Frame", "DeepStateApp"),
            seg("Filler", ""),
            seg("ToggleButton", "Open Popover"),
            seg("Panel", ""),
            seg("Button", "Popover Apply"),
        ];
        let rel_apply = node(
            rel_apply_sel.clone(),
            false,
            false,
            None,
            Some([25, 65, 168, 34]),
        );
        let rel_nodes = vec![
            node(toggle_sel, false, false, None, Some([145, 105, 125, 34])),
            node(rel_panel_sel, false, false, None, Some([12, 12, 194, 100])),
            rel_apply.clone(),
        ];
        let (w, depth) = resolve_window_for_target(
            &[main.clone(), xdg_popup.clone(), sub_popup.clone()],
            &rel_apply_sel,
            1,
            Some(&rel_apply),
            &rel_nodes,
            false,
        )
        .unwrap()
        .unwrap();
        assert_eq!(w.id, "popup-sub-1");
        assert_eq!(depth, 4);

        // (d) When both xdg_popup and subsurface exist, MenuItem still prefers xdg_popup.
        let mi_sel = vec![
            seg("Application", "app"),
            seg("Frame", "DeepStateApp"),
            seg("MenuBar", ""),
            seg("Menu", "File"),
            seg("MenuItem", "Action Alpha"),
        ];
        let mi_node =
            node(mi_sel.clone(), false, false, None, Some([6, 5, 144, 25]));
        let (w, _) = resolve_window_for_target(
            &[main, xdg_popup, sub_popup],
            &mi_sel,
            1,
            Some(&mi_node),
            std::slice::from_ref(&mi_node),
            false,
        )
        .unwrap()
        .unwrap();
        assert_eq!(w.id, "popup-42");
    }

    #[test]
    fn find_win_none_prefers_topmost_non_popup() {
        let bottom = win_info("1", "Main", false, [0, 0, 800, 600]);
        let top = win_info("2", "Dialog", false, [100, 100, 400, 300]);
        // Neither focused -> picks topmost (ws.last()), NOT bottommost (ws.first()).
        assert_eq!(
            resolve_window_none(&[bottom.clone(), top.clone()])
                .unwrap()
                .id,
            "2"
        );

        // Focused toplevel + focused popup -> prefers toplevel so WindowAction stays in toplevel coords.
        let main_foc = win_info("1", "Main", true, [0, 0, 800, 600]);
        let popup_foc = win_info("popup-3", "", true, [12, 105, 137, 100]);
        assert_eq!(
            resolve_window_none(&[main_foc, popup_foc.clone()])
                .unwrap()
                .id,
            "1"
        );

        // Popup-only list falls back to popup.
        assert_eq!(resolve_window_none(&[popup_foc]).unwrap().id, "popup-3");
        assert!(resolve_window_none(&[]).is_none());
    }

    #[test]
    fn terminate_once_is_idempotent() {
        let mut cmd = Command::new("sleep");
        cmd.arg("30")
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null());
        unsafe {
            cmd.pre_exec(|| {
                if libc::setpgid(0, 0) != 0 {
                    return Err(std::io::Error::last_os_error());
                }
                Ok(())
            });
        }
        let mut child = cmd.spawn().unwrap();
        let pid = child.id();
        let mut terminated = false;
        let mut calls = 0u32;

        terminate_once(&mut terminated, pid, &mut child, || calls += 1)
            .unwrap();
        assert!(terminated);
        assert_eq!(calls, 1);

        // Second call (e.g. DesktopBackend::drop after Session::drop) is a pure no-op
        // and must NOT re-signal the reaped PGID.
        terminate_once(&mut terminated, pid, &mut child, || calls += 1)
            .unwrap();
        assert_eq!(calls, 1);
    }

    #[test]
    fn window_sync_detects_lagging_dialog_open_and_close() {
        let main_w = win_info("1", "Main", true, [0, 0, 800, 600]);
        let dlg_w = win_info("2", "Dialog One", true, [200, 150, 360, 220]);
        let main_node = node(
            vec![seg("Application", "app"), seg("Frame", "Main")],
            false,
            false,
            None,
            Some([0, 0, 800, 600]),
        );
        let dlg_node = node(
            vec![seg("Application", "app"), seg("Dialog", "Dialog One")],
            false,
            false,
            None,
            Some([0, 0, 360, 220]),
        );

        // Opening Dialog One: AT-SPI sees both, Wayland only has Main -> not synced yet.
        let open_action = Action {
            target: vec![
                seg("Application", "app"),
                seg("Frame", "Main"),
                seg("Button", "Open"),
            ],
            input: Input::Click,
            expect: Expectation::Present {
                target: vec![
                    seg("Application", "app"),
                    seg("Dialog", "Dialog One"),
                ],
            },
        };
        assert!(!window_sync_satisfied(
            &open_action,
            &[main_node.clone(), dlg_node.clone()],
            std::slice::from_ref(&main_w),
            true,
        ));
        assert!(window_sync_satisfied(
            &open_action,
            &[main_node.clone(), dlg_node],
            &[main_w.clone(), dlg_w.clone()],
            true,
        ));

        // Closing Dialog One via a Text expectation: AT-SPI has 1 toplevel, Wayland still has 2.
        let close_action = Action {
            target: vec![
                seg("Application", "app"),
                seg("Dialog", "Dialog One"),
                seg("Button", "OK"),
            ],
            input: Input::Click,
            expect: Expectation::Text {
                target: vec![
                    seg("Application", "app"),
                    seg("Frame", "Main"),
                    seg("Label", "Status"),
                ],
                value: "done".into(),
            },
        };
        assert!(!window_sync_satisfied(
            &close_action,
            std::slice::from_ref(&main_node),
            &[main_w.clone(), dlg_w],
            true,
        ));
        assert!(window_sync_satisfied(
            &close_action,
            std::slice::from_ref(&main_node),
            std::slice::from_ref(&main_w),
            true,
        ));
    }
}
