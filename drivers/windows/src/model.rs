//! The driver's state and actions, as specifications see them.

use serde::{Deserialize, Serialize};

/// One UI Automation element, from the control view of the tree.
#[derive(Clone, Debug, Default, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Node {
    /// `windows/<window>/<child>/...`, valid until the tree changes.
    pub path: String,
    /// UIA control type without its prefix, such as `Button` or `Edit`.
    pub control_type: String,
    pub name: String,
    pub automation_id: String,
    pub class_name: String,
    pub enabled: bool,
    pub focused: bool,
    pub offscreen: bool,
    /// `[x, y, width, height]` in physical screen pixels.
    pub bounds: Option<[i32; 4]>,
    /// Available patterns: Invoke, Value, Toggle, ExpandCollapse, and
    /// SelectionItem.
    pub patterns: Vec<String>,
    pub value: Option<String>,
    pub read_only: Option<bool>,
    /// `on`, `off` or `indeterminate`.
    pub toggle_state: Option<String>,
    pub selected: Option<bool>,
    pub expanded: Option<bool>,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    pub children: Vec<Node>,
}

#[derive(Clone, Debug, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct State {
    /// The launched process, or one named by `--process-name`, is alive.
    pub running: bool,
    /// The launched process's exit code, once it has exited.
    pub exit_code: Option<i64>,
    /// The exit code is an NTSTATUS error, such as an access violation.
    pub crashed: bool,
    /// Every app window answered a message within 500 ms.
    pub responsive: bool,
    /// One of the app's windows is the foreground window.
    pub foreground: bool,
    /// Why the last action was not applied, if it wasn't.
    pub action_error: Option<String>,
    /// The screenshot could not be confirmed before the capture deadline.
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    pub screenshot_possibly_stale: bool,
    pub windows: Vec<Node>,
}

/// Picks out one element. `path` is the element's path in the last state.
/// When `controlType`, `name` or `automationId` are given too, the element
/// at `path` must match them; if it doesn't (the tree moved), the driver
/// accepts a fallback only if exactly one element matches.
#[derive(Clone, Debug, Default, PartialEq, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Query {
    pub path: Option<String>,
    pub control_type: Option<String>,
    pub name: Option<String>,
    pub automation_id: Option<String>,
}

impl Query {
    pub fn is_empty(&self) -> bool {
        self.path.is_none() && !self.has_attributes()
    }

    fn has_attributes(&self) -> bool {
        self.control_type.is_some()
            || self.name.is_some()
            || self.automation_id.is_some()
    }

    fn matches(&self, node: &Node) -> bool {
        let same = |want: &Option<String>, have: &str| {
            want.as_deref().is_none_or(|want| want == have)
        };
        same(&self.control_type, &node.control_type)
            && same(&self.name, &node.name)
            && same(&self.automation_id, &node.automation_id)
    }
}

/// Where a pointer action goes: a point in physical screen pixels, or the
/// center of an element.
#[derive(Clone, Debug, PartialEq, Deserialize)]
#[serde(untagged)]
pub enum Target {
    Point { x: f64, y: f64 },
    Element(Query),
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Modifier {
    #[serde(alias = "control")]
    Ctrl,
    Shift,
    Alt,
}

impl Modifier {
    pub fn virtual_key(self) -> u16 {
        match self {
            Self::Ctrl => 0x11,
            Self::Shift => 0x10,
            Self::Alt => 0x12,
        }
    }
}

/// The actions the driver performs, as externally tagged JSON, such as
/// `{"Click":{"path":"windows/0/3"}}` or `"Escape"`.
#[derive(Clone, Debug, PartialEq, Deserialize)]
pub enum Action {
    /// Real left click, at a point or an element's center.
    Click(Target),
    DoubleClick(Target),
    RightClick(Target),
    Hover(Target),
    /// UIA patterns, without moving the pointer.
    Invoke(Query),
    Toggle(Query),
    Expand(Query),
    Collapse(Query),
    Select(Query),
    Focus(Query),
    SetValue {
        value: String,
        #[serde(flatten)]
        query: Query,
    },
    /// Types text as Unicode key events, into the element if one is given.
    TypeText {
        text: String,
        #[serde(flatten)]
        query: Query,
    },
    /// Presses a named key, such as `enter`, `f5` or `a`, with modifiers.
    Key {
        key: String,
        #[serde(default)]
        modifiers: Vec<Modifier>,
    },
    /// Turns the wheel at a point, an element, or the first window's
    /// center. A positive `deltaY` scrolls down, in notches.
    #[serde(rename_all = "camelCase")]
    Scroll {
        delta_y: i32,
        x: Option<f64>,
        y: Option<f64>,
        #[serde(flatten)]
        query: Query,
    },
    /// Asks the window that holds the element to close.
    CloseWindow(Query),
    Escape,
    Wait {
        ms: u64,
    },
}

impl Action {
    pub fn validate(&self) -> Result<(), String> {
        let query = match self {
            Self::Click(Target::Element(query))
            | Self::DoubleClick(Target::Element(query))
            | Self::RightClick(Target::Element(query))
            | Self::Hover(Target::Element(query))
            | Self::Invoke(query)
            | Self::Toggle(query)
            | Self::Expand(query)
            | Self::Collapse(query)
            | Self::Select(query)
            | Self::Focus(query)
            | Self::SetValue { query, .. }
            | Self::CloseWindow(query) => Some(query),
            _ => None,
        };
        if query.is_some_and(Query::is_empty) {
            return Err(
                "needs a `path`, `controlType`, `name` or `automationId`"
                    .into(),
            );
        }
        match self {
            Self::Click(Target::Point { x, y })
            | Self::DoubleClick(Target::Point { x, y })
            | Self::RightClick(Target::Point { x, y })
            | Self::Hover(Target::Point { x, y })
                if !x.is_finite() || !y.is_finite() =>
            {
                Err("`x` and `y` must be finite numbers".into())
            }
            Self::TypeText { text, .. } if text.chars().count() > 1000 => {
                Err("`text` is longer than 1000 characters".into())
            }
            Self::Key { key, .. } if virtual_key(key).is_none() => {
                Err(format!("unknown key `{key}`"))
            }
            Self::Scroll { delta_y: 0, .. } => {
                Err("`deltaY` must not be 0".into())
            }
            Self::Scroll { delta_y, .. }
                if delta_y.checked_mul(-120).is_none() =>
            {
                Err("`deltaY` is out of range".into())
            }
            Self::Scroll { x, y, .. } if x.is_some() != y.is_some() => {
                Err("`Scroll` needs both `x` and `y`, or neither".into())
            }
            Self::Scroll {
                x: Some(x),
                y: Some(y),
                ..
            } if !x.is_finite() || !y.is_finite() => {
                Err("`x` and `y` must be finite numbers".into())
            }
            Self::Wait { ms } if *ms > 10_000 => {
                Err("`Wait` is limited to 10000 ms".into())
            }
            _ => Ok(()),
        }
    }
}

/// The virtual-key code for a key name: a named key, `f1` to `f12`, or one
/// letter or digit. The Windows key is left out on purpose: Win+L locks the
/// session.
pub fn virtual_key(name: &str) -> Option<u16> {
    let name = name.to_ascii_lowercase();
    let code = match name.as_str() {
        "enter" | "return" => 0x0D,
        "tab" => 0x09,
        "escape" | "esc" => 0x1B,
        "backspace" => 0x08,
        "delete" => 0x2E,
        "insert" => 0x2D,
        "space" => 0x20,
        "left" => 0x25,
        "up" => 0x26,
        "right" => 0x27,
        "down" => 0x28,
        "home" => 0x24,
        "end" => 0x23,
        "pageup" => 0x21,
        "pagedown" => 0x22,
        _ => {
            if let Some(n) = name.strip_prefix('f')
                && let Ok(n @ 1..=12) = n.parse::<u16>()
            {
                return Some(0x70 + n - 1);
            }
            let mut chars = name.chars();
            return match (chars.next(), chars.next()) {
                (Some(c), None) if c.is_ascii_alphanumeric() => {
                    Some(c.to_ascii_uppercase() as u16)
                }
                _ => None,
            };
        }
    };
    Some(code)
}

/// Keys Windows reports as extended, which need `KEYEVENTF_EXTENDEDKEY`.
pub fn is_extended(virtual_key: u16) -> bool {
    matches!(virtual_key, 0x21..=0x28 | 0x2D | 0x2E)
}

/// The element a query picks out of the last state.
pub fn resolve<'a>(windows: &'a [Node], query: &Query) -> Option<&'a Node> {
    if let Some(path) = &query.path
        && let Some(node) = find(windows, &|node| node.path == *path)
        && query.matches(node)
    {
        return Some(node);
    }
    if !query.has_attributes() {
        return None;
    }
    let first = find(windows, &|node| query.matches(node))?;
    if query.path.is_some()
        && find(windows, &|node| {
            node.path != first.path && query.matches(node)
        })
        .is_some()
    {
        return None;
    }
    Some(first)
}

fn find<'a>(
    nodes: &'a [Node],
    predicate: &dyn Fn(&Node) -> bool,
) -> Option<&'a Node> {
    nodes.iter().find_map(|node| {
        if predicate(node) {
            Some(node)
        } else {
            find(&node.children, predicate)
        }
    })
}

/// The index of the window a path is in, as in `windows/2/0/1` → 2.
pub fn window_index(path: &str) -> Option<usize> {
    path.strip_prefix("windows/")?
        .split('/')
        .next()?
        .parse()
        .ok()
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn parse(action: serde_json::Value) -> Action {
        serde_json::from_value(action).unwrap()
    }

    fn node(path: &str, control_type: &str, name: &str) -> Node {
        Node {
            path: path.into(),
            control_type: control_type.into(),
            name: name.into(),
            ..Node::default()
        }
    }

    #[test]
    fn parses_actions_in_their_json_forms() {
        assert_eq!(
            parse(json!({"Click": {"x": 10, "y": 20.5}})),
            Action::Click(Target::Point { x: 10.0, y: 20.5 })
        );
        assert_eq!(
            parse(json!({"Click": {"path": "windows/0/1"}})),
            Action::Click(Target::Element(Query {
                path: Some("windows/0/1".into()),
                ..Query::default()
            }))
        );
        assert_eq!(
            parse(json!({"TypeText": {"text": "hi", "automationId": "q"}})),
            Action::TypeText {
                text: "hi".into(),
                query: Query {
                    automation_id: Some("q".into()),
                    ..Query::default()
                },
            }
        );
        assert_eq!(
            parse(json!({"Key": {"key": "s", "modifiers": ["control"]}})),
            Action::Key {
                key: "s".into(),
                modifiers: vec![Modifier::Ctrl],
            }
        );
        assert_eq!(
            parse(json!({"Scroll": {"deltaY": -2, "x": 1, "y": 2}})),
            Action::Scroll {
                delta_y: -2,
                x: Some(1.0),
                y: Some(2.0),
                query: Query::default(),
            }
        );
        assert_eq!(parse(json!("Escape")), Action::Escape);
    }

    #[test]
    fn rejects_actions_it_cannot_perform() {
        let invalid = [
            json!({"Click": {}}),
            json!({"Click": {"x": 1}}),
            json!({"Key": {"key": "lwin"}}),
            json!({"Scroll": {"deltaY": 0}}),
            json!({"Scroll": {"deltaY": 1, "x": 3}}),
            json!({"Wait": {"ms": 10_001}}),
        ];
        for action in invalid {
            assert!(parse(action.clone()).validate().is_err(), "{action}");
        }
        let windows_key: Result<Action, _> = serde_json::from_value(
            json!({"Key": {"key": "l", "modifiers": ["win"]}}),
        );
        assert!(windows_key.is_err());
    }

    #[test]
    fn maps_key_names_to_virtual_keys() {
        assert_eq!(virtual_key("Enter"), Some(0x0D));
        assert_eq!(virtual_key("f12"), Some(0x7B));
        assert_eq!(virtual_key("f13"), None);
        assert_eq!(virtual_key("a"), Some(0x41));
        assert_eq!(virtual_key("7"), Some(0x37));
        assert_eq!(virtual_key("é"), None);
        assert!(is_extended(virtual_key("delete").unwrap()));
        assert!(!is_extended(virtual_key("enter").unwrap()));
    }

    #[test]
    fn stale_paths_cannot_redirect_to_another_pane() {
        let mut window = node("windows/0", "Window", "App");
        window.children = vec![
            node("windows/0/0", "Button", "Close Pane"),
            node("windows/0/1", "Button", "Minimize Floating Window"),
            node("windows/0/2", "Button", "Close Pane"),
        ];
        let windows = [window];
        let mut query = Query {
            name: Some("Close Pane".into()),
            ..Query::default()
        };
        assert_eq!(resolve(&windows, &query).unwrap().path, "windows/0/0");
        query.path = Some("windows/0/1".into());
        assert!(resolve(&windows, &query).is_none());
        query.path = Some("windows/0/3".into());
        assert!(resolve(&windows, &query).is_none());
        query.path = Some("windows/0/2".into());
        assert_eq!(resolve(&windows, &query).unwrap().path, "windows/0/2");
    }

    #[test]
    fn resolves_by_path_and_falls_back_to_attributes_when_the_tree_moved() {
        let mut window = node("windows/0", "Window", "App");
        window.children = vec![
            node("windows/0/0", "Button", "Cancel"),
            node("windows/0/1", "Button", "OK"),
        ];
        let windows = [window];
        let at = |query: Query| resolve(&windows, &query).map(|n| &*n.path);

        let path = |p: &str| Some(p.to_string());
        assert_eq!(
            at(Query {
                path: path("windows/0/1"),
                ..Query::default()
            }),
            Some("windows/0/1")
        );
        // "OK" moved from index 0 to index 1.
        assert_eq!(
            at(Query {
                path: path("windows/0/0"),
                name: Some("OK".into()),
                ..Query::default()
            }),
            Some("windows/0/1")
        );
        assert_eq!(
            at(Query {
                path: path("windows/0/9"),
                ..Query::default()
            }),
            None
        );
        assert_eq!(window_index("windows/3/0/2"), Some(3));
    }
}
