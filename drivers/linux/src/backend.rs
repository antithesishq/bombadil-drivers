use std::{
    collections::HashSet,
    process::{Child, Command, Stdio},
    thread::sleep,
    time::{Duration, Instant},
};

use anyhow::{Context, Result, bail, ensure};

use crate::{
    accessibility::Accessibility,
    compositor::{Compositor, Monitor},
    input::WaylandInput,
    journal::{Journal, LogBatch, LogOptions},
    model::{
        Action, Input, LifecycleAction, MachineState, MouseButton, Node,
        WindowAction, WindowInfo, resolve,
    },
    processes::{self, ProcessInfo, SignalAction},
    screenshot::{ScreenshotBlob, WaylandScreencast},
};

const IO_TO: Duration = Duration::from_secs(3);
pub const DEFAULT_DAMAGE_SETTLE_MS: u64 = 40;
pub const DEFAULT_FIXED_SETTLE_MS: u64 = 16;

pub struct DesktopConfig {
    pub screenshots: bool,
    pub screenshot_quality: u8,
    pub include_processes: bool,
    pub window_settle: Duration,
    pub logs: Vec<LogOptions>,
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

pub struct DesktopBackend {
    a11y: Option<Accessibility>,
    has_a11y: bool,
    a11y_retry: Instant,
    last_a11y_err: Option<String>,
    comp: Compositor,
    input: WaylandInput,
    shots: Option<WaylandScreencast>,
    journal: Option<Journal>,
    mon: Monitor,
    settle: Duration,
    procs: bool,
    nodes: Vec<Node>,
    wins: Vec<WindowInfo>,
    last_win: Option<String>,
    last_bounds: Option<[i32; 4]>,
    seen: HashSet<String>,
    pid: u32,
    child: Child,
}

impl DesktopBackend {
    pub fn launch(args: &[String], cfg: DesktopConfig) -> Result<Self> {
        ensure!(!args.is_empty(), "missing application command");
        let journal = Journal::start(cfg.logs)?;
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
        let fd = std::os::fd::AsFd::as_fd(&std::io::stderr())
            .try_clone_to_owned()?;
        let child = Command::new(&args[0])
            .args(&args[1..])
            .stdin(Stdio::null())
            .stdout(Stdio::from(fd))
            .spawn()
            .context("launch application")?;
        let a11y = Accessibility::connect()
            .inspect_err(|e| eprintln!("[bombadil-linux] AT-SPI off ({e:#})"))
            .ok();
        let mut this = Self {
            a11y,
            has_a11y: false,
            a11y_retry: Instant::now(),
            last_a11y_err: None,
            comp,
            input,
            shots,
            journal,
            mon,
            settle: cfg.window_settle,
            procs: cfg.include_processes,
            nodes: Vec::new(),
            wins: Vec::new(),
            last_win: None,
            last_bounds: None,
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
            .comp
            .windows()?
            .into_iter()
            .filter(|w| {
                processes::belongs_to_tree(w.pid, pid)
                    && (!vis || w.is_visible())
            })
            .collect())
    }

    fn wait_ready(&mut self) -> Result<()> {
        let (start, mut mapped) = (Instant::now(), None);
        loop {
            if let Some(st) = self.child.try_wait()? {
                bail!("app exited: {st}");
            }
            let wins = self.app_wins(true).unwrap_or_default();
            if !wins.is_empty() {
                let first = *mapped.get_or_insert_with(Instant::now);
                self.wins = wins;
                if let Some(a) = &mut self.a11y {
                    match a.nodes(self.wins[0].pid) {
                        Ok(ns) if ns.iter().any(Node::interactable) => {
                            self.nodes = ns;
                            self.has_a11y = true;
                        }
                        Ok(_)
                            if first.elapsed() < Duration::from_millis(250) =>
                        {
                            sleep(Duration::from_millis(25));
                            continue;
                        }
                        Err(e)
                            if first.elapsed() < Duration::from_millis(250) =>
                        {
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
                            self.a11y_retry =
                                Instant::now() + Duration::from_millis(500);
                        }
                        Ok(_) => {
                            self.a11y_retry =
                                Instant::now() + Duration::from_millis(500);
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
        let pid = self.wins.first().map_or(self.pid, |w| w.pid);
        let ns = self.a11y.as_mut().context("no AT-SPI")?.nodes(pid)?;
        self.nodes = ns.clone();
        Ok(ns)
    }

    fn find_win(&mut self, title: Option<&str>) -> Result<WindowInfo> {
        if title.is_none()
            && let Some(w) =
                self.wins.iter().find(|w| w.focused && w.is_visible())
        {
            return Ok(w.clone());
        }
        let dl = Instant::now() + Duration::from_millis(500);
        loop {
            let ws = self.app_wins(true)?;
            let win = match title {
                Some(t) => {
                    let mut m: Vec<_> =
                        ws.into_iter().filter(|w| w.title == t).collect();
                    ensure!(m.len() <= 1, "ambiguous windows for {t:?}");
                    m.pop()
                }
                None => ws
                    .iter()
                    .find(|w| w.focused)
                    .or_else(|| ws.first())
                    .cloned(),
            };
            if let Some(w) = win {
                if self.last_bounds.is_some_and(|p| p != w.bounds)
                    && let Some(a) = &mut self.a11y
                {
                    a.invalidate_bounds();
                }
                self.last_bounds = Some(w.bounds);
                return Ok(w);
            }
            ensure!(title.is_some() && Instant::now() < dl, "no window");
            sleep(Duration::from_millis(5));
        }
    }

    fn focus(&mut self, id: &str) -> Result<()> {
        self.comp.focus_window(id)?;
        let dl = Instant::now() + IO_TO;
        while self.comp.active_window()?.as_deref() != Some(id) {
            ensure!(Instant::now() < dl, "window did not acquire focus");
            sleep(Duration::from_millis(5));
        }
        Ok(())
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
        ensure!(lx >= 0 && ly >= 0 && lx < ww && ly < wh, "outside window");
        let (ax, ay) = (wx + lx, wy + ly);
        let fits = |m: &Monitor| {
            (0..i64::from(m.width)).contains(&ax)
                && (0..i64::from(m.height)).contains(&ay)
        };
        if !fits(&self.mon) {
            self.mon = Monitor::validate_single(&self.comp.monitors()?)?;
            ensure!(fits(&self.mon), "target outside monitor");
        }
        Ok((ax, ay))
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
        self.shots
            .as_ref()
            .map(WaylandScreencast::latest_blob)
            .transpose()
    }
    fn wait_for_change(&mut self, d: Duration) -> Result<()> {
        self.a11y
            .as_ref()
            .map_or_else(|| sleep(d), |a| a.wait_for_event(d));
        Ok(())
    }

    fn observe(&mut self) -> Result<(bool, Vec<Node>)> {
        if self.child.try_wait()?.is_some() {
            self.nodes.clear();
            self.wins.clear();
            return Ok((false, Vec::new()));
        }
        self.wins = self.app_wins(false)?;
        if self.a11y.is_none() {
            return Ok((true, Vec::new()));
        }
        if self.has_a11y {
            return Ok((true, self.snapshot()?));
        }
        if Instant::now() >= self.a11y_retry {
            match self.snapshot() {
                Ok(ns) if !ns.is_empty() => {
                    self.has_a11y = true;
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
            self.a11y_retry = Instant::now() + Duration::from_millis(500);
        }
        Ok((true, Vec::new()))
    }

    fn apply(&mut self, action: &Action) -> Result<()> {
        action.validate()?;
        if let Some(a) = &mut self.a11y {
            a.drain_events();
        }
        let mut node = match action.resolve(&self.nodes) {
            Ok(n) => n.clone(),
            Err(_) => action.resolve(&self.snapshot()?)?.clone(),
        };
        let pos = action
            .target
            .iter()
            .position(|s| matches!(s.role.as_str(), "Frame" | "Dialog"))
            .context("target has no window ancestor")?;
        let name = action.target[pos].name.as_str();
        let mut win = self.find_win(Some(name))?;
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
            node = action.resolve(&self.snapshot()?)?.clone();
        }
        if let Input::Chord { keys } = &action.input {
            return self.input.press_chord(keys);
        }
        let kbd = matches!(
            action.input,
            Input::Key { .. } | Input::ReplaceText { .. }
        );
        if matches!(action.input, Input::ReplaceText { .. }) {
            ensure!(node.editable && node.text.is_some(), "not editable");
        }
        if !kbd || !node.focused {
            let [x, y, w, h] = node.window_bounds.context("no bounds")?;
            let (cx, cy) = (f64::from(x + w / 2), f64::from(y + h / 2));
            let (ax, ay) = self.coords(&win, cx, cy, false)?;
            let dbl = matches!(action.input, Input::DoubleClick);
            self.input
                .click(ax, ay, &self.mon, MouseButton::Left, dbl)?;
            if kbd {
                let (dl, mut d) =
                    (Instant::now() + IO_TO, Duration::from_millis(2));
                while !resolve(&self.snapshot()?, &action.target)?.focused {
                    let act = self.comp.active_window()?;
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
            Input::ReplaceText { text } => self.input.replace_text(text),
            Input::Key { key } => self.input.press_chord(&[*key]),
            _ => Ok(()),
        }
    }

    fn apply_window(&mut self, action: &WindowAction) -> Result<()> {
        action.validate()?;
        let seq = self.shots.as_ref().map_or(0, WaylandScreencast::visual_seq);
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
                    self.input.click(ax, ay, &self.mon, b, d)?;
                }
                W::Scroll {
                    x,
                    y,
                    normalized: n,
                    delta_x: dx,
                    delta_y: dy,
                } => {
                    let (ax, ay) = self.coords(&win, x, y, n)?;
                    self.input.scroll(ax, ay, &self.mon, dx, dy)?;
                }
                W::Hover {
                    x,
                    y,
                    normalized: n,
                } => {
                    let (ax, ay) = self.coords(&win, x, y, n)?;
                    self.input.hover(ax, ay, &self.mon)?;
                }
                W::Key { key } => self.input.press_chord(&[key])?,
                W::Chord { ref keys } => self.input.press_chord(keys)?,
                W::TypeText { ref text } => self.input.type_text(text)?,
                W::Wait => {}
            }
        }
        if !self.settle.is_zero() {
            if let Some(sc) = &self.shots {
                sc.wait_for_frame(seq, self.settle);
            } else {
                sleep(self.settle);
            }
        }
        Ok(())
    }

    fn terminate(&mut self) -> Result<()> {
        if self.child.try_wait()?.is_none() {
            let _ = self.child.kill();
        }
        let _ = self.child.wait();
        Ok(())
    }
}
