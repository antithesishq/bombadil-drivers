//! The Windows backend orchestrator: lifecycle, event/frame-driven quiescence,
//! observation and action dispatch.

use std::collections::HashMap;
use std::sync::{Arc, Condvar, Mutex, MutexGuard};
use std::thread::sleep;
use std::time::{Duration, Instant};

use anyhow::{Context, Result};
use windows::Win32::Foundation::{HWND, LPARAM, RECT, WPARAM};
use windows::Win32::Media::{timeBeginPeriod, timeEndPeriod};
use windows::Win32::System::Com::{
    COINIT_MULTITHREADED, CoInitializeEx, CoUninitialize,
};
use windows::Win32::UI::Accessibility::IUIAutomationElement;
use windows::Win32::UI::HiDpi::{
    DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2, SetProcessDpiAwarenessContext,
};
use windows::Win32::UI::Input::KeyboardAndMouse::{
    MOUSE_EVENT_FLAGS, MOUSEEVENTF_LEFTDOWN, MOUSEEVENTF_LEFTUP,
    MOUSEEVENTF_RIGHTDOWN, MOUSEEVENTF_RIGHTUP, MOUSEEVENTF_WHEEL,
};
use windows::Win32::UI::WindowsAndMessaging::{
    GetForegroundWindow, GetWindowRect, IsHungAppWindow, PostMessageW,
    SetCursorPos, WM_CLOSE,
};

use crate::input;
use crate::model::{
    Action, Node, Query, State, Target, resolve, virtual_key, window_index,
};
use crate::process::{ProcessTracker, app_windows};
use crate::protocol::{Backend, Observation};
use crate::screenshot::{DesktopScreencast, ScreenshotFormat, ShotProfile};
use crate::uia::{self, UiaClient, UiaTreeRead};

pub struct Config {
    pub command: Vec<String>,
    pub process_name: Option<String>,
    pub screenshots: bool,
    pub screenshot_format: ScreenshotFormat,
    pub screenshot_quality: u8,
    pub settle_timeout: Duration,
    pub profile: bool,
}

/// How long the app may take to show its first window.
const LAUNCH_TIMEOUT: Duration = Duration::from_secs(45);

struct ReadSnapshot {
    state: State,
    windows: Vec<HWND>,
    elements: HashMap<String, IUIAutomationElement>,
    prof: ReadProfile,
}

#[derive(Default)]
struct ReadProfile {
    processes_us: u128,
    app_windows_us: u128,
    uia_cache_us: u128,
    uia_walk_us: u128,
    responsive_us: u128,
    nodes: usize,
}

#[derive(Default)]
struct ApplyProfile {
    point_us: u128,
    fg_us: u128,
    input_us: u128,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum ActionKind {
    None,
    Wait,
    Scroll,
    Hover,
    Click,
    Keyboard,
    Pattern,
}

#[derive(Default)]
struct SignalCounts {
    uia_seq: u64,
    visual_seq: u64,
    /// True when a UIA event fired and no compositor present has followed yet.
    uia_pending_frame: bool,
}

/// Shared wake signal driven by both UIA semantic events and DXGI compositor
/// presents so `observe()` wakes immediately instead of polling on a fixed
/// timer.
pub(crate) struct EventSignal {
    counts: Mutex<SignalCounts>,
    cv: Condvar,
}

impl EventSignal {
    fn new() -> Arc<Self> {
        Arc::new(Self {
            counts: Mutex::new(SignalCounts::default()),
            cv: Condvar::new(),
        })
    }

    fn lock(&self) -> MutexGuard<'_, SignalCounts> {
        self.counts.lock().unwrap_or_else(|e| e.into_inner())
    }

    fn snapshot(&self) -> (u64, u64) {
        let g = self.lock();
        (g.uia_seq, g.visual_seq)
    }

    fn uia_pending_frame(&self) -> bool {
        self.lock().uia_pending_frame
    }

    pub(crate) fn notify_uia(&self) {
        let mut g = self.lock();
        g.uia_seq = g.uia_seq.wrapping_add(1);
        g.uia_pending_frame = true;
        self.cv.notify_all();
    }

    fn notify_visual(&self) {
        let mut g = self.lock();
        g.visual_seq = g.visual_seq.wrapping_add(1);
        g.uia_pending_frame = false;
        self.cv.notify_all();
    }

    /// Waits up to `max_wait` for either `uia_seq` or `visual_seq` to advance.
    fn wait_any(
        &self,
        since_uia: u64,
        since_visual: u64,
        max_wait: Duration,
    ) -> (bool, bool) {
        if max_wait.is_zero() {
            let (u, v) = self.snapshot();
            return (u != since_uia, v != since_visual);
        }
        let g = self.lock();
        let (g, _) = self
            .cv
            .wait_timeout_while(g, max_wait, |c| {
                c.uia_seq == since_uia && c.visual_seq == since_visual
            })
            .unwrap_or_else(|e| e.into_inner());
        (g.uia_seq != since_uia, g.visual_seq != since_visual)
    }

    /// Waits up to `max_wait` specifically for a UIA semantic event.
    fn wait_uia(&self, since_uia: u64, max_wait: Duration) -> bool {
        if max_wait.is_zero() {
            return self.snapshot().0 != since_uia;
        }
        let g = self.lock();
        let (g, _) = self
            .cv
            .wait_timeout_while(g, max_wait, |c| c.uia_seq == since_uia)
            .unwrap_or_else(|e| e.into_inner());
        g.uia_seq != since_uia
    }
}

/// Ensures `CoUninitialize()` and `timeEndPeriod(1)` run on both early
/// `launch()` failure and normal shutdown. Stored as the last field on
/// `Desktop` so all COM interfaces drop before `CoUninitialize()`.
struct RuntimeGuards {
    timer_period_set: bool,
    com_initialized: bool,
}

impl RuntimeGuards {
    fn initialize() -> Result<Self> {
        let mut guards = Self {
            timer_period_set: false,
            com_initialized: false,
        };
        unsafe {
            // 1 ms timer resolution so short sleeps don't quantize to 15.6 ms.
            if timeBeginPeriod(1) == 0 {
                guards.timer_period_set = true;
            }
            // Physical pixels everywhere: UIA bounds, the cursor and capture.
            let _ = SetProcessDpiAwarenessContext(
                DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2,
            );
            CoInitializeEx(None, COINIT_MULTITHREADED)
                .ok()
                .context("failed to initialize COM")?;
            guards.com_initialized = true;
        }
        Ok(guards)
    }
}

impl Drop for RuntimeGuards {
    fn drop(&mut self) {
        unsafe {
            if self.com_initialized {
                CoUninitialize();
            }
            if self.timer_period_set {
                timeEndPeriod(1);
            }
        }
    }
}

pub struct Desktop {
    config: Config,
    processes: ProcessTracker,
    uia: UiaClient,
    signal: Arc<EventSignal>,
    screencast: DesktopScreencast,
    /// Pre-action event counters for bounded post-action quiescence and
    /// screenshot freshness matching.
    pre_uia_seq: u64,
    pre_visual_seq: u64,
    last_action_kind: ActionKind,
    /// From the last observation: its state, its top-level windows in the
    /// order of `state.windows`, and its elements by path.
    state: Option<State>,
    windows: Vec<HWND>,
    elements: HashMap<String, IUIAutomationElement>,
    started: bool,
    last_apply: ApplyProfile,
    /// Must remain the last field so all COM objects release before
    /// `CoUninitialize()`.
    _guards: RuntimeGuards,
}

impl Desktop {
    pub fn launch(config: Config) -> Result<Desktop> {
        let guards = RuntimeGuards::initialize()?;
        let uia = UiaClient::new()?;

        let signal = EventSignal::new();
        let vis_sig = signal.clone();
        let screencast = DesktopScreencast::start(
            config.screenshots,
            config.screenshot_format,
            config.screenshot_quality,
            Some(Arc::new(move || vis_sig.notify_visual())),
        );

        let (processes, stop_existing_us, spawn_us) = ProcessTracker::spawn(
            &config.command,
            config.process_name.clone(),
        )?;
        if config.profile {
            eprintln!(
                "profile phase=win_launch stop_existing_us={stop_existing_us} \
                 spawn_us={spawn_us} dxgi={}",
                screencast.has_damage_watch()
            );
        }

        Ok(Desktop {
            config,
            processes,
            uia,
            signal,
            screencast,
            pre_uia_seq: 0,
            pre_visual_seq: 0,
            last_action_kind: ActionKind::None,
            state: None,
            windows: Vec::new(),
            elements: HashMap::new(),
            started: false,
            last_apply: ApplyProfile::default(),
            _guards: guards,
        })
    }

    /// Snapshots UIA and compositor frame counters right before dispatching
    /// the real input/pattern so pre-action focus or hover repaints never
    /// falsely wake `settle_after_action`.
    fn mark_action_start(&mut self) {
        (self.pre_uia_seq, self.pre_visual_seq) = self.signal.snapshot();
    }

    /// Updates DXGI dirty-rect filtering with all visible app top-level window
    /// rects so popups, dialogs, and floating panes wake visual settling while
    /// unrelated desktop repaints are ignored.
    fn update_watch_rects(&self, hwnds: &[HWND]) {
        let mut rects = Vec::with_capacity(hwnds.len());
        for &hwnd in hwnds {
            let mut rect = RECT::default();
            if unsafe { GetWindowRect(hwnd, &mut rect) }.is_ok()
                && rect.right > rect.left
                && rect.bottom > rect.top
            {
                rects.push([
                    rect.left,
                    rect.top,
                    rect.right - rect.left,
                    rect.bottom - rect.top,
                ]);
            }
        }
        if let Some(&first) = rects.first() {
            self.screencast.set_crop(Some(first));
        }
        self.screencast.set_watch_rects(rects);
    }

    /// Reads the state once, without waiting for it to settle.
    fn read(&mut self, force_proc_scan: bool) -> Result<ReadSnapshot> {
        let mut prof = ReadProfile::default();
        let t = Instant::now();
        let (processes, named_alive) = self.processes.refresh(force_proc_scan);
        let exit_code = self.processes.child_exit_code()?;
        let running = exit_code.is_none() || named_alive;
        prof.processes_us = t.elapsed().as_micros();

        let t = Instant::now();
        let hwnds = app_windows(&processes);
        prof.app_windows_us = t.elapsed().as_micros();

        let UiaTreeRead {
            nodes: windows,
            windows: kept,
            elements,
            cache_us,
            walk_us,
            node_count,
        } = self.uia.read_windows(hwnds);
        prof.uia_cache_us = cache_us;
        prof.uia_walk_us = walk_us;
        prof.nodes = node_count;

        let t = Instant::now();
        let responsive = kept
            .iter()
            .all(|&hwnd| !unsafe { IsHungAppWindow(hwnd) }.as_bool());
        let foreground = {
            let window = unsafe { GetForegroundWindow() };
            kept.contains(&window)
        };
        prof.responsive_us = t.elapsed().as_micros();

        let state = State {
            running,
            exit_code: if running {
                None
            } else {
                exit_code.map(i64::from)
            },
            crashed: !running
                && exit_code.is_some_and(|code| (code as u32) >= 0xC000_0000),
            responsive,
            foreground,
            action_error: None,
            windows,
        };
        Ok(ReadSnapshot {
            state,
            windows: kept,
            elements,
            prof,
        })
    }

    /// Bounded event/frame quiescence after an applied action (following
    /// `bombadil-browser` and `bombadil-linux`). Returns `(settled, wake_reason)`.
    fn settle_after_action(&self) -> (bool, &'static str) {
        let budget = self.config.settle_timeout;
        if budget.is_zero() || self.last_action_kind == ActionKind::Wait {
            return (true, "skip");
        }
        let has_dxgi = self.screencast.has_damage_watch();
        let has_uia = self.uia.is_watching();
        if !has_dxgi && !has_uia {
            sleep(budget.min(Duration::from_millis(16)));
            return (true, "fixed");
        }

        let started = Instant::now();
        if self.last_action_kind == ActionKind::Scroll {
            let scroll_budget = budget.max(Duration::from_millis(60));
            let quiet = Duration::from_millis(16);
            let mut cur_u = self.pre_uia_seq;
            let mut cur_v = self.pre_visual_seq;
            while started.elapsed() < scroll_budget {
                let rem = scroll_budget.saturating_sub(started.elapsed());
                let (u, v) = self.signal.wait_any(cur_u, cur_v, rem.min(quiet));
                if !u && !v {
                    return (true, "scroll_quiet");
                }
                (cur_u, cur_v) = self.signal.snapshot();
            }
            return (false, "scroll_cap");
        }

        // Wait for the first UIA semantic event or dirty-rect-verified DWM
        // present strictly after the action was dispatched.
        let (uia_hit, vis_hit) =
            self.signal
                .wait_any(self.pre_uia_seq, self.pre_visual_seq, budget);
        if !uia_hit && !vis_hit {
            // No event within budget — either a no-op action or already quiet.
            return (true, "timeout_quiet");
        }

        // If a compositor frame fired before any UIA callback arrived, give
        // cross-process UIA COM delivery a brief action-appropriate grace
        // window. If no UIA event arrives during that grace window, return
        // immediately without entering the UIA burst-coalesce loop.
        let mut got_uia = uia_hit;
        if !got_uia && has_uia {
            let grace = match self.last_action_kind {
                ActionKind::Hover => Duration::ZERO,
                ActionKind::Keyboard => Duration::from_millis(2),
                ActionKind::Click | ActionKind::Pattern | ActionKind::None => {
                    Duration::from_millis(4)
                }
                ActionKind::Wait | ActionKind::Scroll => Duration::ZERO,
            };
            let rem = budget.saturating_sub(started.elapsed()).min(grace);
            if !rem.is_zero() {
                got_uia = self.signal.wait_uia(self.pre_uia_seq, rem);
            }
        }
        if !got_uia {
            return (true, "frame");
        }

        // Coalesce back-to-back UIA updates raised inside the same input
        // handler (e.g. dialog open, tab insert, display+expression update)
        // before reading the tree once.
        let mut cur_u = self.signal.snapshot().0;
        let coalesce = Duration::from_millis(1);
        while started.elapsed() < budget {
            let rem = budget.saturating_sub(started.elapsed()).min(coalesce);
            if rem.is_zero() {
                return (false, "cap");
            }
            if !self.signal.wait_uia(cur_u, rem) {
                return (true, if uia_hit { "uia" } else { "frame_uia" });
            }
            cur_u = self.signal.snapshot().0;
        }
        (false, "cap")
    }

    fn element(
        &self,
        query: &Query,
    ) -> Result<(&Node, IUIAutomationElement), String> {
        let state = self.state.as_ref().ok_or("no state yet")?;
        let node =
            resolve(&state.windows, query).ok_or("no element matches")?;
        let element = self.elements.get(&node.path).ok_or("element is gone")?;
        Ok((node, element.clone()))
    }

    fn point(&mut self, target: &Target) -> Result<(i32, i32, usize), String> {
        input::resolve_point(
            self.state.as_ref(),
            &self.windows,
            target,
            &mut self.last_apply.point_us,
            &mut self.last_apply.fg_us,
        )
    }

    fn bring_to_front(&mut self, window: Option<usize>) -> Result<(), String> {
        input::bring_to_front(&self.windows, window, &mut self.last_apply.fg_us)
    }

    fn click(
        &mut self,
        target: &Target,
        down: MOUSE_EVENT_FLAGS,
        up: MOUSE_EVENT_FLAGS,
        times: usize,
    ) -> Result<(), String> {
        let (x, y, _) = self.point(target)?;
        let t = Instant::now();
        // Snapshot right before sending the atomic move+click so pre-action
        // focus/hover repaints never falsely wake post-click settling.
        self.mark_action_start();
        let move_abs = input::mouse_move_abs(x, y);
        if move_abs.is_none() {
            unsafe { SetCursorPos(x, y) }.map_err(|e| e.to_string())?;
        }
        for i in 0..times {
            if i > 0 {
                sleep(Duration::from_millis(40));
            }
            if i == 0
                && let Some(mv) = move_abs
            {
                input::send(&[mv, input::mouse(down, 0), input::mouse(up, 0)])?;
            } else {
                input::send(&[input::mouse(down, 0), input::mouse(up, 0)])?;
            }
        }
        self.last_apply.input_us += t.elapsed().as_micros();
        Ok(())
    }

    fn apply_pattern(&self, action: &Action) -> Result<(), String> {
        let query = match action {
            Action::Invoke(q)
            | Action::Toggle(q)
            | Action::Expand(q)
            | Action::Collapse(q)
            | Action::Select(q)
            | Action::Focus(q)
            | Action::SetValue { query: q, .. } => q,
            _ => unreachable!(),
        };
        let (_, element) = self.element(query)?;
        uia::apply_pattern(&element, action)
    }
}

impl Backend for Desktop {
    fn observe(&mut self, action_applied: bool) -> Result<Observation> {
        let mut launch_wait_us = 0u128;
        let mut launch_polls = 0usize;
        if !self.started {
            // Wait for a first window, unless the app exits first.
            let t = Instant::now();
            let deadline = Instant::now() + LAUNCH_TIMEOUT;
            loop {
                launch_polls += 1;
                let snap = self.read(true)?;
                if !snap.state.windows.is_empty() || !snap.state.running {
                    if !snap.windows.is_empty() {
                        self.uia.ensure_watch(&snap.windows, &self.signal);
                        self.update_watch_rects(&snap.windows);
                    }
                    break;
                }
                anyhow::ensure!(
                    Instant::now() < deadline,
                    "the app showed no window within {LAUNCH_TIMEOUT:?}"
                );
                sleep(Duration::from_millis(25));
            }
            // Brief initial settle so the app finishes populating its controls.
            let init_dl = Instant::now() + Duration::from_millis(400);
            let mut cur_u = self.signal.snapshot().0;
            while Instant::now() < init_dl {
                let rem = init_dl
                    .saturating_duration_since(Instant::now())
                    .min(Duration::from_millis(40));
                if !self.signal.wait_uia(cur_u, rem) {
                    break;
                }
                cur_u = self.signal.snapshot().0;
            }
            launch_wait_us = t.elapsed().as_micros();
            self.started = true;
        }

        let settle_t = Instant::now();
        let (settled, wake) = if action_applied {
            self.settle_after_action()
        } else {
            (true, "fast")
        };
        let settle_us = settle_t.elapsed().as_micros();

        // Single UIA read after quiescence.
        let ReadSnapshot {
            state,
            windows,
            elements,
            prof: read_prof,
        } = self.read(false)?;
        self.uia.ensure_watch(&windows, &self.signal);
        self.update_watch_rects(&windows);

        let cur_shot_seq = self.screencast.visual_seq();
        let (min_shot_seq, await_present) =
            if action_applied && self.signal.uia_pending_frame() {
                // A UIA mutation fired (during settle or during the UIA read)
                // and no DWM frame has presented since. Wait briefly for the
                // post-UIA vsync present so the screenshot matches UIA.
                (cur_shot_seq.wrapping_add(1), true)
            } else {
                (cur_shot_seq, false)
            };

        let mut shot_prof = ShotProfile {
            mode: "off",
            ..ShotProfile::default()
        };
        let screenshot = match (self.config.screenshots, windows.first()) {
            (true, Some(&hwnd)) => self
                .screencast
                .capture_window(
                    hwnd,
                    min_shot_seq,
                    await_present,
                    &mut shot_prof,
                )
                .inspect_err(|e| {
                    eprintln!("bombadil-windows: screenshot: {e:#}")
                })
                .ok(),
            _ => None,
        };

        let apply = std::mem::take(&mut self.last_apply);
        let profile = self.config.profile.then(|| {
            format!(
                "settled={settled} wake={wake} reads=1 nodes={} \
                 launch_wait_us={launch_wait_us} launch_polls={launch_polls} \
                 apply_point_us={} apply_fg_us={} apply_input_us={} \
                 settle_us={settle_us} processes_us={} app_windows_us={} \
                 uia_cache_us={} uia_walk_us={} responsive_us={} \
                 shot_mode={} shot_cap_us={} shot_enc_us={} shot_dim={}x{}",
                read_prof.nodes,
                apply.point_us,
                apply.fg_us,
                apply.input_us,
                read_prof.processes_us,
                read_prof.app_windows_us,
                read_prof.uia_cache_us,
                read_prof.uia_walk_us,
                read_prof.responsive_us,
                shot_prof.mode,
                shot_prof.capture_us,
                shot_prof.encode_us,
                shot_prof.width,
                shot_prof.height,
            )
        });
        self.state = Some(state.clone());
        self.windows = windows;
        self.elements = elements;
        Ok(Observation {
            state,
            settled,
            screenshot,
            profile,
        })
    }

    fn apply(&mut self, action: &Action) -> Result<(), String> {
        self.last_apply = ApplyProfile::default();
        self.mark_action_start();
        self.last_action_kind = match action {
            Action::Wait { .. } => ActionKind::Wait,
            Action::Scroll { .. } => ActionKind::Scroll,
            Action::Hover(_) => ActionKind::Hover,
            Action::Click(_)
            | Action::DoubleClick(_)
            | Action::RightClick(_)
            | Action::CloseWindow(_) => ActionKind::Click,
            Action::TypeText { .. } | Action::Key { .. } | Action::Escape => {
                ActionKind::Keyboard
            }
            Action::Invoke(_)
            | Action::Toggle(_)
            | Action::Expand(_)
            | Action::Collapse(_)
            | Action::Select(_)
            | Action::Focus(_)
            | Action::SetValue { .. } => ActionKind::Pattern,
        };
        if self.state.as_ref().is_some_and(|state| !state.running) {
            return Err("the app is not running".into());
        }
        match action {
            Action::Click(target) => {
                self.click(target, MOUSEEVENTF_LEFTDOWN, MOUSEEVENTF_LEFTUP, 1)
            }
            Action::DoubleClick(target) => {
                self.click(target, MOUSEEVENTF_LEFTDOWN, MOUSEEVENTF_LEFTUP, 2)
            }
            Action::RightClick(target) => self.click(
                target,
                MOUSEEVENTF_RIGHTDOWN,
                MOUSEEVENTF_RIGHTUP,
                1,
            ),
            Action::Hover(target) => {
                let (x, y, _) = self.point(target)?;
                self.mark_action_start();
                unsafe { SetCursorPos(x, y) }.map_err(|e| e.to_string())
            }
            Action::Invoke(_)
            | Action::Toggle(_)
            | Action::Expand(_)
            | Action::Collapse(_)
            | Action::Select(_)
            | Action::Focus(_)
            | Action::SetValue { .. } => {
                self.mark_action_start();
                self.apply_pattern(action)
            }
            Action::TypeText { text, query } => {
                if query.is_empty() {
                    self.bring_to_front(None)?;
                } else {
                    let (node, element) = self.element(query)?;
                    let win = window_index(&node.path);
                    self.bring_to_front(win)?;
                    unsafe { element.SetFocus() }.map_err(|e| e.message())?;
                }
                self.mark_action_start();
                input::type_text(text)
            }
            Action::Key {
                key: name,
                modifiers,
            } => {
                self.bring_to_front(None)?;
                let vk = virtual_key(name).ok_or("unknown key")?;
                self.mark_action_start();
                input::press(vk, modifiers)
            }
            Action::Escape => {
                self.bring_to_front(None)?;
                self.mark_action_start();
                input::press(0x1B, &[])
            }
            Action::Scroll {
                delta_y,
                x,
                y,
                query,
            } => {
                let target = match (x, y) {
                    (Some(x), Some(y)) => Target::Point { x: *x, y: *y },
                    _ if !query.is_empty() => Target::Element(query.clone()),
                    _ => {
                        let window = self
                            .windows
                            .first()
                            .ok_or("the app has no window")?;
                        let mut rect = RECT::default();
                        unsafe { GetWindowRect(*window, &mut rect) }
                            .map_err(|e| e.to_string())?;
                        Target::Point {
                            x: f64::from(rect.left + rect.right) / 2.0,
                            y: f64::from(rect.top + rect.bottom) / 2.0,
                        }
                    }
                };
                let wheel = delta_y
                    .checked_mul(-120)
                    .ok_or("`deltaY` is out of range")?
                    as u32;
                let (x, y, _) = self.point(&target)?;
                unsafe { SetCursorPos(x, y) }.map_err(|e| e.to_string())?;
                self.mark_action_start();
                // A positive mouseData turns the wheel away from the user.
                input::send(&[input::mouse(MOUSEEVENTF_WHEEL, wheel)])
            }
            Action::CloseWindow(query) => {
                let (node, _) = self.element(query)?;
                let hwnd = window_index(&node.path)
                    .and_then(|i| self.windows.get(i).copied())
                    .ok_or("element is in no window")?;
                self.mark_action_start();
                unsafe {
                    PostMessageW(Some(hwnd), WM_CLOSE, WPARAM(0), LPARAM(0))
                }
                .map_err(|e| e.to_string())
            }
            Action::Wait { ms } => {
                sleep(Duration::from_millis(*ms));
                Ok(())
            }
        }
    }
}

impl Drop for Desktop {
    fn drop(&mut self) {
        let t = Instant::now();
        self.uia.remove_all_handlers();
        self.processes.stop_all();
        if self.config.profile {
            eprintln!(
                "profile phase=win_drop drop_us={}",
                t.elapsed().as_micros()
            );
        }
    }
}
