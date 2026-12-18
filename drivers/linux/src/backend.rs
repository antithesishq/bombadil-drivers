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
    compositor::{Compositor, Monitor},
    headless::{HeadlessCompositor, HeadlessConfig},
    input::WaylandInput,
    journal::{Journal, LogBatch, LogOptions},
    model::{
        Action, Input, LifecycleAction, MachineState, MouseButton, Node,
        NotApplied, Segment, WindowAction, WindowInfo, resolve,
    },
    processes::{self, ProcessInfo, SignalAction},
    screenshot::{ScreenshotBlob, WaylandScreencast},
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
}

enum WaylandHost {
    External {
        comp: Compositor,
        input: WaylandInput,
        shots: Option<WaylandScreencast>,
    },
    Headless(HeadlessCompositor),
}

impl WaylandHost {
    fn monitors(&mut self) -> Result<Vec<Monitor>> {
        match self {
            Self::External { comp, .. } => comp.monitors(),
            Self::Headless(hc) => Ok(vec![hc.monitor()]),
        }
    }

    fn windows(&mut self) -> Result<Vec<WindowInfo>> {
        match self {
            Self::External { comp, .. } => comp.windows(),
            Self::Headless(hc) => hc.windows(),
        }
    }

    fn active_window(&mut self) -> Result<Option<String>> {
        match self {
            Self::External { comp, .. } => comp.active_window(),
            Self::Headless(hc) => hc.active_window(),
        }
    }

    fn focus_window(&mut self, id: &str) -> Result<bool> {
        match self {
            Self::External { comp, .. } => comp.focus_window(id),
            Self::Headless(hc) => hc.focus_window(id),
        }
    }

    fn click(
        &mut self,
        x: i64,
        y: i64,
        mon: &Monitor,
        btn: MouseButton,
        dbl: bool,
    ) -> Result<()> {
        match self {
            Self::External { input, .. } => input.click(x, y, mon, btn, dbl),
            Self::Headless(hc) => hc.click(x, y, btn, dbl),
        }
    }

    fn scroll(
        &mut self,
        x: i64,
        y: i64,
        mon: &Monitor,
        dx: f64,
        dy: f64,
    ) -> Result<()> {
        match self {
            Self::External { input, .. } => input.scroll(x, y, mon, dx, dy),
            Self::Headless(hc) => hc.scroll(x, y, dx, dy),
        }
    }

    fn hover(&mut self, x: i64, y: i64, mon: &Monitor) -> Result<()> {
        match self {
            Self::External { input, .. } => input.hover(x, y, mon),
            Self::Headless(hc) => hc.hover(x, y),
        }
    }

    fn press_chord(&mut self, keys: &[crate::model::Key]) -> Result<()> {
        match self {
            Self::External { input, .. } => input.press_chord(keys),
            Self::Headless(hc) => hc.press_chord(keys),
        }
    }

    fn type_text(&mut self, text: &str) -> Result<()> {
        match self {
            Self::External { input, .. } => input.type_text(text),
            Self::Headless(hc) => hc.type_text(text),
        }
    }

    fn replace_text(&mut self, text: &str) -> Result<()> {
        match self {
            Self::External { input, .. } => input.replace_text(text),
            Self::Headless(hc) => hc.replace_text(text),
        }
    }

    fn has_visual_settling(&self) -> bool {
        match self {
            Self::External { shots, .. } => shots.is_some(),
            Self::Headless(_) => true,
        }
    }

    fn visual_seq(&self) -> u64 {
        match self {
            Self::External { shots, .. } => {
                shots.as_ref().map_or(0, WaylandScreencast::visual_seq)
            }
            Self::Headless(hc) => hc.visual_seq(),
        }
    }

    fn wait_for_frame(&self, since: u64, timeout: Duration) -> bool {
        match self {
            Self::External { shots, .. } => shots
                .as_ref()
                .is_some_and(|sc| sc.wait_for_frame(since, timeout)),
            Self::Headless(hc) => hc.wait_for_frame(since, timeout),
        }
    }

    fn latest_screenshot(&mut self) -> Result<Option<ScreenshotBlob>> {
        match self {
            Self::External { shots, .. } => {
                let Some(sc) = shots else {
                    return Ok(None);
                };
                match sc.latest_blob() {
                    Ok(b) => Ok(Some(b)),
                    Err(e) => {
                        eprintln!(
                            "[bombadil-linux] screencast stopped ({e:#})"
                        );
                        *shots = None;
                        Ok(None)
                    }
                }
            }
            Self::Headless(hc) => hc.screenshot(),
        }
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
}

impl DesktopBackend {
    pub fn launch(args: &[String], cfg: DesktopConfig) -> Result<Self> {
        ensure!(!args.is_empty(), "missing application command");
        let journal = Journal::start(cfg.logs)?;
        let (host, mon, a11y_bus) = if let Some(hcfg) = cfg.headless {
            let hc = HeadlessCompositor::start(hcfg)?;
            let mon = hc.monitor();
            let a11y_bus = hc.atspi_address().map(str::to_owned);
            (WaylandHost::Headless(hc), mon, Some(a11y_bus))
        } else {
            let mut comp = Compositor::connect()?;
            let mon = Monitor::validate_single(&comp.monitors()?)?;
            let input = WaylandInput::connect()?;
            let shots = cfg
                .screenshots
                .then(|| {
                    WaylandScreencast::start(cfg.screenshot_quality)
                        .inspect_err(|e| {
                            eprintln!("[bombadil-linux] shots off ({e:#})")
                        })
                        .ok()
                })
                .flatten();
            (WaylandHost::External { comp, input, shots }, mon, None)
        };
        let fd = std::os::fd::AsFd::as_fd(&std::io::stderr())
            .try_clone_to_owned()?;
        let mut cmd = Command::new(&args[0]);
        cmd.args(&args[1..])
            .stdin(Stdio::null())
            .stdout(Stdio::from(fd));
        if let WaylandHost::Headless(hc) = &host {
            hc.configure_child(&mut cmd);
        }
        // Isolate the target app in its own process group so terminate() reaps
        // spawned renderers/WebContent/wrapper children cleanly.
        unsafe {
            cmd.pre_exec(|| {
                if libc::setpgid(0, 0) != 0 {
                    return Err(std::io::Error::last_os_error());
                }
                Ok(())
            });
        }
        let child = cmd.spawn().context("launch application")?;
        let a11y = match a11y_bus {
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
        let mut this = Self {
            a11y,
            has_a11y: false,
            a11y_retry: Instant::now(),
            a11y_fail_streak: 0,
            last_a11y_err: None,
            host,
            journal,
            mon,
            settle: cfg.window_settle,
            procs: cfg.include_processes,
            nodes: Vec::new(),
            wins: Vec::new(),
            win_ids: HashSet::new(),
            last_win: None,
            seen: HashSet::new(),
            pid: child.id(),
            child,
        };
        this.wait_ready()?;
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

    fn wait_ready(&mut self) -> Result<()> {
        let (start, mut mapped) = (Instant::now(), None);
        let a11y_budget = Duration::from_millis(A11Y_STARTUP_MS);
        loop {
            if let Some(st) = self.child.try_wait()? {
                bail!("app exited: {st}");
            }
            let wins = self.app_wins(true).unwrap_or_default();
            if !wins.is_empty() {
                let first = *mapped.get_or_insert_with(Instant::now);
                self.sync_wins(wins);
                let pids = self.app_pids();
                if let Some(a) = &mut self.a11y {
                    match a.nodes_for_pids(&pids) {
                        Ok(ns) if ns.iter().any(Node::interactable) => {
                            self.nodes = ns;
                            self.has_a11y = true;
                        }
                        Ok(_) if first.elapsed() < a11y_budget => {
                            sleep(Duration::from_millis(25));
                            continue;
                        }
                        Err(e) if first.elapsed() < a11y_budget => {
                            self.last_a11y_err = Some(format!("{e:#}"));
                            sleep(Duration::from_millis(25));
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
                return Ok(());
            }
            ensure!(
                start.elapsed() < Duration::from_secs(15),
                "startup timeout"
            );
            sleep(Duration::from_millis(25));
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

    fn find_win(&mut self, title: Option<&str>) -> Result<WindowInfo> {
        let dl = Instant::now() + Duration::from_millis(500);
        loop {
            let ws = self.app_wins(true)?;
            self.sync_wins(ws.clone());
            let win = match title {
                Some(t) => {
                    let mut m: Vec<_> =
                        ws.iter().filter(|w| w.title == t).cloned().collect();
                    if m.is_empty() && ws.len() == 1 {
                        ws.into_iter().next()
                    } else if m.len() > 1 {
                        let foc: Vec<_> =
                            m.into_iter().filter(|w| w.focused).collect();
                        if foc.len() == 1 {
                            foc.into_iter().next()
                        } else {
                            return Err(not_applied(format!(
                                "ambiguous windows for {t:?}"
                            )));
                        }
                    } else {
                        m.pop()
                    }
                }
                None => ws
                    .iter()
                    .find(|w| w.focused)
                    .or_else(|| ws.first())
                    .cloned(),
            };
            if let Some(w) = win {
                return Ok(w);
            }
            if title.is_none() || Instant::now() >= dl {
                return Err(not_applied("no window"));
            }
            sleep(Duration::from_millis(5));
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

    fn node_click_point(node: &Node, win: &WindowInfo) -> Result<(f64, f64)> {
        let [x, y, w, h] =
            node.window_bounds.ok_or_else(|| not_applied("no bounds"))?;
        let [_, _, ww, wh] = win.bounds;
        // Clamp partially-clipped or GTK4 CSD negative-origin widgets to
        // their visible intersection within the window before clicking.
        let x0 = x.max(0);
        let y0 = y.max(0);
        let x1 = x.saturating_add(w).min(ww);
        let y1 = y.saturating_add(h).min(wh);
        if x1 <= x0 || y1 <= y0 {
            return Err(not_applied("outside window"));
        }
        Ok((f64::from(x0 + (x1 - x0) / 2), f64::from(y0 + (y1 - y0) / 2)))
    }

    fn coords(
        &mut self,
        w: &WindowInfo,
        x: f64,
        y: f64,
        norm: bool,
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
        if !(lx >= 0 && ly >= 0 && lx < ww && ly < wh) {
            return Err(not_applied("outside window"));
        }
        let (ax, ay) = (wx + lx, wy + ly);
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
        self.host.latest_screenshot()
    }
    fn wait_for_change(&mut self, d: Duration) -> Result<()> {
        if let Some(a) = &self.a11y {
            a.wait_for_event(d);
        } else {
            sleep(d);
        }
        Ok(())
    }

    fn observe(&mut self) -> Result<(bool, Vec<Node>)> {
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

    fn apply(&mut self, action: &Action) -> Result<()> {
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
        let name = action.target[pos].name.as_str();
        let mut win = self.find_win(Some(name))?;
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
            let (cx, cy) = Self::node_click_point(&node, &win)?;
            self.coords(&win, cx, cy, false)?;
        }
        let switched = self.last_win.as_deref() != Some(win.id.as_str());
        if !win.focused {
            self.focus(&win.id)?;
        }
        if switched {
            let (sel, dl) = (
                &action.target[..=pos],
                Instant::now() + Duration::from_millis(250),
            );
            while !self.nodes.iter().any(|n| n.selector == sel && n.active)
                && Instant::now() < dl
            {
                self.wait_for_change(Duration::from_millis(5))?;
                let _ = self.snapshot();
            }
            if self.seen.insert(win.id.clone()) {
                sleep(Duration::from_millis(20));
            }
            self.last_win = Some(win.id.clone());
        }
        if !win.focused || switched {
            win = self.find_win(Some(name))?;
            let snap =
                self.snapshot().map_err(|e| not_applied(format!("{e:#}")))?;
            node = action
                .resolve(&snap)
                .map_err(|e| not_applied(format!("{e:#}")))?
                .clone();
        }
        if let Input::Chord { keys } = &action.input {
            return self.host.press_chord(keys);
        }
        if matches!(action.input, Input::ReplaceText { .. }) && !node.editable {
            return Err(not_applied("not editable"));
        }
        if !kbd || !node.focused {
            let (cx, cy) = Self::node_click_point(&node, &win)?;
            let (ax, ay) = self.coords(&win, cx, cy, false)?;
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
                    let snap = self.snapshot()?;
                    if is_target_focused(
                        &snap,
                        action,
                        pos,
                        (cx, cy),
                        prev_focused.as_deref(),
                    ) {
                        break;
                    }
                    let act = self.host.active_window()?;
                    ensure!(
                        act.as_deref() == Some(win.id.as_str()),
                        "unfocused"
                    );
                    ensure!(Instant::now() < dl, "target did not focus");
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

    fn apply_window(&mut self, action: &WindowAction) -> Result<()> {
        action
            .validate()
            .map_err(|e| not_applied(format!("{e:#}")))?;
        if let Some(a) = &mut self.a11y {
            a.drain_events();
        }
        let seq = self.host.visual_seq();
        if !matches!(action, WindowAction::Wait) {
            let win = self.find_win(None)?;
            if !win.focused {
                self.focus(&win.id)?;
            }
            use WindowAction as W;
            match *action {
                W::Click {
                    x,
                    y,
                    normalized: n,
                    double: d,
                    button: b,
                } => {
                    let (ax, ay) = self.coords(&win, x, y, n)?;
                    self.host.click(ax, ay, &self.mon, b, d)?;
                }
                W::Scroll {
                    x,
                    y,
                    normalized: n,
                    delta_x: dx,
                    delta_y: dy,
                } => {
                    let (ax, ay) = self.coords(&win, x, y, n)?;
                    self.host.scroll(ax, ay, &self.mon, dx, dy)?;
                }
                W::Hover {
                    x,
                    y,
                    normalized: n,
                } => {
                    let (ax, ay) = self.coords(&win, x, y, n)?;
                    self.host.hover(ax, ay, &self.mon)?;
                }
                W::Key { key } => self.host.press_chord(&[key])?,
                W::Chord { ref keys } => self.host.press_chord(keys)?,
                W::TypeText { ref text } => self.host.type_text(text)?,
                W::Wait => {}
            }
        }
        self.settle_after_window_input(action, seq);
        Ok(())
    }

    fn terminate(&mut self) -> Result<()> {
        unsafe {
            libc::kill(-(self.pid as libc::pid_t), libc::SIGKILL);
        }
        if self.child.try_wait()?.is_none() {
            let _ = self.child.kill();
        }
        let _ = self.child.wait();
        Ok(())
    }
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
}
