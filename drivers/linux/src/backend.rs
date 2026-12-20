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
    compositor::{Compositor, CompositorConfig},
    journal::{Journal, LogBatch, LogOptions},
    model::{
        Action, Input, LifecycleAction, MachineState, MouseButton, Node,
        NotApplied, Segment, WindowAction, WindowInfo,
    },
    processes::{self, ProcessInfo, SignalAction},
    profile::{Profiler, StartupProfile, StepProfile, ms},
    screenshot::ScreenshotBlob,
    targeting::{
        is_popup_win, is_target_focused, node_click_point,
        resolve_window_for_target, resolve_window_none, window_sync_satisfied,
    },
};

const IO_TO: Duration = Duration::from_secs(3);
const A11Y_STARTUP_MS: u64 = 1_500;
const A11Y_RETRY_MS: u64 = 200;
const MAX_A11Y_FAIL_STREAK: u8 = 5;
pub const DEFAULT_SETTLE_MS: u64 = 40;

fn not_applied(msg: impl Into<String>) -> anyhow::Error {
    NotApplied(msg.into()).into()
}

pub struct DesktopConfig {
    pub compositor: CompositorConfig,
    pub include_processes: bool,
    pub window_settle: Duration,
    pub logs: Vec<LogOptions>,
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
    compositor: Compositor,
    journal: Option<Journal>,
    output_size: (u32, u32),
    settle: Duration,
    procs: bool,
    nodes: Vec<Node>,
    wins: Vec<WindowInfo>,
    win_ids: HashSet<String>,
    last_win: Option<String>,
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
        let mode = if cfg.compositor.headless {
            "headless"
        } else {
            "visible"
        };
        let compositor = Compositor::start(cfg.compositor)?;
        let output_size = compositor.size();
        let timings = compositor.startup_timings();
        let fd = std::os::fd::AsFd::as_fd(&std::io::stderr())
            .try_clone_to_owned()?;
        let mut cmd = Command::new(&args[0]);
        cmd.args(&args[1..])
            .stdin(Stdio::null())
            .stdout(Stdio::from(fd));
        compositor.configure_child(&mut cmd);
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
        let a11y = compositor.atspi_address().and_then(|addr| {
            Accessibility::connect_to(addr)
                .inspect_err(|e| {
                    eprintln!("[bombadil-linux] private AT-SPI off ({e:#})")
                })
                .ok()
        });
        let a11y_connect_ms = ms(t_a11y.elapsed());

        let mut this = Self {
            a11y,
            has_a11y: false,
            a11y_retry: Instant::now(),
            a11y_fail_streak: 0,
            last_a11y_err: None,
            compositor,
            journal,
            output_size,
            settle: cfg.window_settle,
            procs: cfg.include_processes,
            nodes: Vec::new(),
            wins: Vec::new(),
            win_ids: HashSet::new(),
            last_win: None,
            pid: child.id(),
            child,
            profiler,
            cur_step: None,
            terminated: false,
        };
        let (first_window_ms, a11y_ready_ms) = this.wait_ready()?;
        this.profiler.log_startup(&StartupProfile {
            mode,
            private_bus_ms: timings.private_bus_ms,
            compositor_ms: timings.compositor_ms,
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
            .compositor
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
                return Ok((first_win_ms, ms(first.elapsed())));
            }
            ensure!(
                start.elapsed() < Duration::from_secs(15),
                "startup timeout"
            );
            let seq = self.compositor.visual_seq();
            self.compositor.wait_for_frame(seq, win_delay);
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
            let seq = self.compositor.visual_seq();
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
            self.compositor
                .wait_for_frame(seq, Duration::from_millis(5));
        }
    }

    fn focus(&mut self, id: &str) -> Result<()> {
        if !self.compositor.focus_window(id)? {
            return Err(not_applied("window vanished before focus"));
        }
        let dl = Instant::now() + IO_TO;
        while self.compositor.active_window()?.as_deref() != Some(id) {
            if Instant::now() >= dl {
                return Err(not_applied("window did not acquire focus"));
            }
            sleep(Duration::from_millis(5));
        }
        Ok(())
    }

    fn coords(
        &self,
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
        if !in_win && !allow_outside_window {
            return Err(not_applied("outside window"));
        }
        let (ow, oh) = self.output_size;
        let fits = (0..i64::from(ow)).contains(&ax)
            && (0..i64::from(oh)).contains(&ay);
        if !fits {
            return Err(not_applied("target outside output"));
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
        match action {
            WindowAction::Wait => {
                self.compositor.wait_for_frame(seq, self.settle);
            }
            WindowAction::Scroll { .. } => {
                // Smooth scroll animations span multiple frames; wait for
                // visual quiescence so AT-SPI extents are not cached mid-scroll.
                let budget = self.settle.max(Duration::from_millis(80));
                let mut cur = seq;
                let quiet = Duration::from_millis(25);
                while started.elapsed() < budget {
                    let rem = budget.saturating_sub(started.elapsed());
                    let wait = rem.min(quiet);
                    if !self.compositor.wait_for_frame(cur, wait) {
                        break;
                    }
                    cur = self.compositor.visual_seq();
                }
            }
            WindowAction::Click { double: true, .. }
            | WindowAction::Hover { .. } => {
                let budget = (self.settle * 2).min(Duration::from_millis(120));
                if has_watch {
                    if let Some(a) = &self.a11y {
                        a.wait_for_event(budget);
                    }
                } else {
                    self.compositor.wait_for_frame(seq, self.settle);
                }
            }
            WindowAction::Click { .. } => {
                self.compositor.wait_for_frame(seq, self.settle);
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
            }
            _ => {
                self.compositor.wait_for_frame(seq, self.settle);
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
        let (blob, cached) = self.compositor.screenshot_with_meta()?;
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
        loop {
            let seq = self.compositor.visual_seq();
            let ws = self.app_wins(false)?;
            if window_sync_satisfied(action, nodes, &ws) {
                self.sync_wins(ws);
                return Ok(());
            }
            let rem = dl.saturating_duration_since(Instant::now());
            if rem.is_zero() {
                self.sync_wins(ws);
                return Ok(());
            }
            let step = rem.min(Duration::from_millis(10));
            self.compositor.wait_for_frame(seq, step);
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
                node_click_point(&node, &win, &self.nodes, clip_depth)?;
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
            return self.compositor.press_chord(keys);
        }
        if matches!(action.input, Input::ReplaceText { .. }) && !node.editable {
            return Err(not_applied("not editable"));
        }
        if !kbd || !node.focused {
            let (cx, cy) =
                node_click_point(&node, &win, &self.nodes, clip_depth)?;
            let (ax, ay) = self.coords(&win, cx, cy, false, false)?;
            let prev_focused = self
                .nodes
                .iter()
                .find(|n| n.focused)
                .map(|n| n.selector.clone());
            let dbl = matches!(action.input, Input::DoubleClick);
            self.compositor.click(ax, ay, MouseButton::Left, dbl)?;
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
                        let act = self.compositor.active_window()?;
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
            Input::ReplaceText { text } => self.compositor.replace_text(text),
            Input::Key { key } => self.compositor.press_chord(&[*key]),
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
            self.compositor.visual_seq()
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
            let seq = self.compositor.visual_seq();
            match *action {
                W::Click {
                    double: d,
                    button: b,
                    ..
                } => {
                    let (ax, ay) = target_pt.unwrap();
                    self.compositor.click(ax, ay, b, d)?;
                }
                W::Scroll {
                    delta_x: dx,
                    delta_y: dy,
                    ..
                } => {
                    let (ax, ay) = target_pt.unwrap();
                    self.compositor.scroll(ax, ay, dx, dy)?;
                }
                W::Hover { .. } => {
                    let (ax, ay) = target_pt.unwrap();
                    self.compositor.hover(ax, ay)?;
                }
                W::Key { key } => self.compositor.press_chord(&[key])?,
                W::Chord { ref keys } => self.compositor.press_chord(keys)?,
                W::TypeText { ref text } => self.compositor.type_text(text)?,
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

#[cfg(test)]
mod tests {
    use super::*;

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
}
