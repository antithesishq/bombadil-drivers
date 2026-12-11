use std::time::SystemTime;

use anyhow::{Result, bail, ensure};
use serde::{Deserialize, Serialize};

#[derive(Debug)]
pub struct NotApplied(pub String);

impl std::fmt::Display for NotApplied {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&self.0)
    }
}

impl std::error::Error for NotApplied {}

#[derive(Clone, Debug, PartialEq, Eq, Hash, Serialize, Deserialize)]
pub struct Segment {
    pub role: String,
    pub name: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub index: Option<u32>,
}

pub type Selector = Vec<Segment>;

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WindowInfo {
    pub id: String,
    pub pid: u32,
    pub title: String,
    pub mapped: bool,
    pub focused: bool,
    pub bounds: [i32; 4],
}

impl WindowInfo {
    pub fn is_visible(&self) -> bool {
        self.mapped && self.bounds[2] > 0 && self.bounds[3] > 0
    }
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Node {
    pub selector: Selector,
    pub enabled: bool,
    pub showing: bool,
    pub focused: bool,
    pub selected: bool,
    pub editable: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub checked: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub expanded: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub pressed: Option<bool>,
    pub actions: Vec<String>,
    pub window_bounds: Option<[i32; 4]>,
    pub text: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub value: Option<f64>,
    #[serde(skip)]
    pub active: bool,
}

impl Node {
    pub fn interactable(&self) -> bool {
        self.enabled
            && self.showing
            && self
                .window_bounds
                .is_some_and(|[_, _, w, h]| w > 0 && h > 0)
            && (self.editable || !self.actions.is_empty())
    }
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "camelCase", deny_unknown_fields)]
pub enum Input {
    Click,
    DoubleClick,
    ReplaceText { text: String },
    Key { key: Key },
    Chord { keys: Vec<Key> },
}

#[repr(u32)]
#[derive(
    Clone, Copy, Debug, Default, PartialEq, Eq, Serialize, Deserialize,
)]
#[serde(rename_all = "camelCase")]
pub enum MouseButton {
    #[default]
    Left = 0x110,
    Right = 0x111,
    Middle = 0x112,
}

macro_rules! define_keys {
    ($($name:ident => $code:expr);* $(;)?) => {
        #[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
        pub enum Key { $($name),* }
        impl Key {
            pub const fn code(self) -> u16 { match self { $(Self::$name => $code),* } }
            #[cfg(test)]
            pub(crate) const ALL: &'static [Self] = &[$(Self::$name),*];
        }
    };
}

define_keys! {
    Escape => 1; Digit1 => 2; Digit2 => 3; Digit3 => 4; Digit4 => 5;
    Digit5 => 6; Digit6 => 7; Digit7 => 8; Digit8 => 9; Digit9 => 10;
    Digit0 => 11; Minus => 12; Equal => 13; Backspace => 14; Tab => 15;
    Q => 16; W => 17; E => 18; R => 19; T => 20; Y => 21; U => 22; I => 23;
    O => 24; P => 25; LeftBracket => 26; RightBracket => 27; Enter => 28;
    Ctrl => 29; A => 30; S => 31; D => 32; F => 33; G => 34; H => 35; J => 36;
    K => 37; L => 38; Semicolon => 39; Apostrophe => 40; Grave => 41;
    Shift => 42; Backslash => 43; Z => 44; X => 45; C => 46; V => 47; B => 48;
    N => 49; M => 50; Comma => 51; Period => 52; Slash => 53; Alt => 56;
    Space => 57; F1 => 59; F2 => 60; F3 => 61; F4 => 62; F5 => 63; F6 => 64;
    F7 => 65; F8 => 66; F9 => 67; F10 => 68; F11 => 87; F12 => 88; Home => 102;
    Up => 103; PageUp => 104; Left => 105; Right => 106; End => 107;
    Down => 108; PageDown => 109; Delete => 111; Super => 125;
}

/// Pure black-box Wayland window-level input action for any desktop app.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(tag = "windowInput", rename_all = "camelCase", deny_unknown_fields)]
pub enum WindowAction {
    Click {
        x: f64,
        y: f64,
        #[serde(default)]
        normalized: bool,
        #[serde(default)]
        double: bool,
        #[serde(default)]
        button: MouseButton,
    },
    #[serde(rename_all = "camelCase")]
    Scroll {
        x: f64,
        y: f64,
        #[serde(default)]
        normalized: bool,
        #[serde(default)]
        delta_x: f64,
        #[serde(default)]
        delta_y: f64,
    },
    Hover {
        x: f64,
        y: f64,
        #[serde(default)]
        normalized: bool,
    },
    Wait,
    Key {
        key: Key,
    },
    Chord {
        keys: Vec<Key>,
    },
    TypeText {
        text: String,
    },
}

fn check_coords(x: f64, y: f64, norm: bool) -> Result<()> {
    let ok = x.is_finite()
        && y.is_finite()
        && if norm {
            (0.0..=1.0).contains(&x) && (0.0..=1.0).contains(&y)
        } else {
            x >= 0.0 && y >= 0.0
        };
    ensure!(ok, "coordinates out of range");
    Ok(())
}

fn check_chord(ks: &[Key]) -> Result<()> {
    ensure!(
        !ks.is_empty()
            && ks.len() <= 5
            && ks.iter().enumerate().all(|(i, k)| !ks[..i].contains(k)),
        "invalid chord"
    );
    Ok(())
}

fn check_text(s: &str) -> Result<()> {
    ensure!(s.len() <= 4096, "text too long");
    let mut non_ascii = Vec::new();
    for c in s.chars() {
        let ok = if c.is_ascii() {
            c.is_ascii_graphic() || matches!(c, ' ' | '\n' | '\t')
        } else {
            !c.is_control()
        };
        ensure!(ok, "invalid text");
        if !c.is_ascii() && !non_ascii.contains(&c) {
            non_ascii.push(c);
            ensure!(non_ascii.len() <= 64, "too many distinct non-ASCII chars");
        }
    }
    Ok(())
}

impl WindowAction {
    pub fn validate(&self) -> Result<()> {
        match *self {
            Self::Click {
                x,
                y,
                normalized: n,
                ..
            }
            | Self::Hover {
                x,
                y,
                normalized: n,
            } => check_coords(x, y, n),
            Self::Scroll {
                x,
                y,
                normalized: n,
                delta_x: dx,
                delta_y: dy,
            } => {
                ensure!(
                    dx.is_finite()
                        && dy.is_finite()
                        && (dx.abs() > f64::EPSILON || dy.abs() > f64::EPSILON),
                    "non-zero finite deltas required"
                );
                check_coords(x, y, n)
            }
            Self::Wait | Self::Key { .. } => Ok(()),
            Self::Chord { ref keys } => check_chord(keys),
            Self::TypeText { ref text } => check_text(text),
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "camelCase", deny_unknown_fields)]
pub enum Expectation {
    Present { target: Selector },
    Absent { target: Selector },
    Text { target: Selector, value: String },
    ContainsText { target: Selector, value: String },
    Focused { target: Selector },
    Selected { target: Selector },
    Enabled { target: Selector, value: bool },
}

fn find_unique<'a>(
    nodes: &'a [Node],
    target: &Selector,
) -> Result<Option<&'a Node>> {
    let mut m = nodes.iter().filter(|n| n.selector == *target);
    let node = m.next();
    ensure!(m.next().is_none(), "ambiguous target");
    Ok(node)
}

impl Expectation {
    pub fn satisfied(&self, nodes: &[Node]) -> Result<bool> {
        let (Self::Present { target }
        | Self::Absent { target }
        | Self::Text { target, .. }
        | Self::ContainsText { target, .. }
        | Self::Focused { target }
        | Self::Selected { target }
        | Self::Enabled { target, .. }) = self;
        Ok(match (self, find_unique(nodes, target)?) {
            (Self::Absent { .. }, n) => n.is_none(),
            (Self::Present { .. }, Some(n)) => n.showing,
            (Self::Focused { .. }, Some(n)) => n.focused,
            (Self::Selected { .. }, Some(n)) => n.selected,
            (Self::Enabled { value, .. }, Some(n)) => n.enabled == *value,
            (Self::Text { value, .. }, Some(n)) => {
                n.text.as_ref() == Some(value)
            }
            (Self::ContainsText { target, value }, Some(n)) => {
                n.showing
                    && nodes.iter().any(|c| {
                        c.showing
                            && c.selector.starts_with(target)
                            && c.text.as_ref() == Some(value)
                    })
            }
            _ => false,
        })
    }
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Action {
    pub target: Selector,
    pub input: Input,
    pub expect: Expectation,
}

impl Action {
    pub fn validate(&self) -> Result<()> {
        ensure!(!self.target.is_empty(), "empty input target");
        match &self.input {
            Input::Chord { keys } => {
                check_chord(keys)?;
                let r = self.target.last().unwrap().role.as_str();
                ensure!(
                    matches!(r, "Frame" | "Dialog" | "Alert" | "Window"),
                    "chords need window"
                );
            }
            Input::ReplaceText { text } => check_text(text)?,
            _ => {}
        }
        Ok(())
    }

    pub fn resolve<'a>(&self, nodes: &'a [Node]) -> Result<&'a Node> {
        if !matches!(self.input, Input::Chord { .. }) {
            return resolve(nodes, &self.target);
        }
        self.validate()?;
        let Some(n) = find_unique(nodes, &self.target)? else {
            bail!("chord window missing")
        };
        ensure!(n.enabled && n.showing, "chord window unavailable");
        Ok(n)
    }
}

#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum PowerState {
    #[default]
    Off,
    Running,
    Suspended,
    Paused,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum Lifecycle {
    Suspend,
    Wake,
    Shutdown,
    PowerOff,
    PowerOn,
    Reboot,
    Reset,
    Wait,
}

#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum BootExpectation {
    #[default]
    Any,
    Same,
    Changed,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct MachineExpectation {
    pub power: PowerState,
    #[serde(default)]
    pub boot: BootExpectation,
    pub agent_connected: bool,
}

impl MachineExpectation {
    pub fn satisfied(&self, s: &MachineState, before: Option<&str>) -> bool {
        let boot_ok = match self.boot {
            BootExpectation::Any => true,
            BootExpectation::Same => {
                before.is_some() && before == s.boot_id.as_deref()
            }
            BootExpectation::Changed => {
                s.boot_id.is_some() && before != s.boot_id.as_deref()
            }
        };
        self.power == s.power
            && self.agent_connected == s.agent_connected
            && boot_ok
    }
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct LifecycleAction {
    pub lifecycle: Lifecycle,
    pub timeout_seconds: u64,
    #[serde(default)]
    pub settle_seconds: u64,
    pub expect: MachineExpectation,
}

impl LifecycleAction {
    pub fn validate(&self) -> Result<()> {
        ensure!(
            (1..=300).contains(&self.timeout_seconds)
                && self.settle_seconds < self.timeout_seconds
                && (!self.expect.agent_connected
                    || self.expect.power == PowerState::Running),
            "invalid lifecycle action"
        );
        Ok(())
    }
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MachineState {
    pub power: PowerState,
    pub agent_connected: bool,
    pub boot_id: Option<String>,
    pub application_generation: u64,
    pub transition: Option<Lifecycle>,
    pub events: Vec<serde_json::Value>,
    pub fault: Option<String>,
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(untagged)]
pub enum Operation {
    Desktop(Action),
    Window(WindowAction),
    Lifecycle(LifecycleAction),
    Signal(crate::processes::SignalAction),
}

impl Operation {
    pub fn validate(&self) -> Result<()> {
        match self {
            Self::Desktop(a) => a.validate(),
            Self::Window(a) => a.validate(),
            Self::Lifecycle(a) => a.validate(),
            Self::Signal(a) => a.validate(),
        }
    }
}

pub fn resolve<'a>(nodes: &'a [Node], target: &Selector) -> Result<&'a Node> {
    let Some(node) = find_unique(nodes, target)? else {
        bail!("target disappeared")
    };
    ensure!(node.interactable(), "target is not interactable");
    Ok(node)
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DesktopState {
    #[serde(skip, default = "SystemTime::now")]
    pub timestamp: SystemTime,
    pub app_alive: Option<bool>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub windows: Vec<WindowInfo>,
    pub nodes: Vec<Node>,
    pub last_action: Option<Operation>,
    pub outcome: Option<bool>,
    pub journals: Option<Vec<crate::journal::LogBatch>>,
    pub machine: Option<MachineState>,
    pub processes: Option<Vec<crate::processes::ProcessInfo>>,
}
