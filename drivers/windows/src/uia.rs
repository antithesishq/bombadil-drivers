//! UI Automation COM client: cached subtree reads, semantic event
//! subscriptions, and pattern execution.

use std::collections::{HashMap, HashSet};
use std::sync::Arc;
use std::time::Instant;

use anyhow::{Context, Result};
use windows::Win32::Foundation::{HWND, POINT};
use windows::Win32::System::Com::{
    CLSCTX_INPROC_SERVER, CoCreateInstance, SAFEARRAY,
};
use windows::Win32::System::Variant::{VARIANT, VT_BOOL, VT_BSTR, VT_I4};
use windows::Win32::UI::Accessibility::*;
use windows::core::{BOOL, BSTR, Ref, implement};

use crate::model::{Action, Node};
use crate::platform::EventSignal;

/// Bounds on what one state holds, so a huge tree can't stall a run.
const MAX_NODES: usize = 3000;
const MAX_DEPTH: usize = 64;
const MAX_TEXT: usize = 1000;

const WATCHED_UIA_PROPS: &[UIA_PROPERTY_ID] = &[
    UIA_NamePropertyId,
    UIA_ValueValuePropertyId,
    UIA_ToggleToggleStatePropertyId,
    UIA_ExpandCollapseExpandCollapseStatePropertyId,
    UIA_SelectionItemIsSelectedPropertyId,
    UIA_IsEnabledPropertyId,
    UIA_HasKeyboardFocusPropertyId,
];

const PATTERN_AVAILABILITY: &[(UIA_PROPERTY_ID, &str)] = &[
    (UIA_IsInvokePatternAvailablePropertyId, "Invoke"),
    (UIA_IsValuePatternAvailablePropertyId, "Value"),
    (UIA_IsTogglePatternAvailablePropertyId, "Toggle"),
    (
        UIA_IsExpandCollapsePatternAvailablePropertyId,
        "ExpandCollapse",
    ),
    (
        UIA_IsSelectionItemPatternAvailablePropertyId,
        "SelectionItem",
    ),
];

const CONTROL_TYPES: &[&str] = &[
    "Button",
    "Calendar",
    "CheckBox",
    "ComboBox",
    "Edit",
    "Hyperlink",
    "Image",
    "ListItem",
    "List",
    "Menu",
    "MenuBar",
    "MenuItem",
    "ProgressBar",
    "RadioButton",
    "ScrollBar",
    "Slider",
    "Spinner",
    "StatusBar",
    "Tab",
    "TabItem",
    "Text",
    "ToolBar",
    "ToolTip",
    "Tree",
    "TreeItem",
    "Custom",
    "Group",
    "Thumb",
    "DataGrid",
    "DataItem",
    "Document",
    "SplitButton",
    "Window",
    "Pane",
    "Header",
    "HeaderItem",
    "Table",
    "TitleBar",
    "Separator",
    "SemanticZoom",
    "AppBar",
];

/// UIA COM event handler subscribed to semantic mutations (intentionally
/// excluding `BoundingRectangle` so WinUI ease-out animations don't stall
/// settling).
#[implement(
    IUIAutomationStructureChangedEventHandler,
    IUIAutomationPropertyChangedEventHandler
)]
struct UiaHandler {
    signal: Arc<EventSignal>,
}

impl IUIAutomationStructureChangedEventHandler_Impl for UiaHandler_Impl {
    fn HandleStructureChangedEvent(
        &self,
        _sender: Ref<IUIAutomationElement>,
        _changetype: StructureChangeType,
        _runtimeid: *const SAFEARRAY,
    ) -> windows::core::Result<()> {
        self.signal.notify_uia();
        Ok(())
    }
}

impl IUIAutomationPropertyChangedEventHandler_Impl for UiaHandler_Impl {
    fn HandlePropertyChangedEvent(
        &self,
        _sender: Ref<IUIAutomationElement>,
        _propertyid: UIA_PROPERTY_ID,
        _newvalue: &VARIANT,
    ) -> windows::core::Result<()> {
        self.signal.notify_uia();
        Ok(())
    }
}

pub(crate) struct UiaTreeRead {
    pub(crate) nodes: Vec<Node>,
    pub(crate) windows: Vec<HWND>,
    pub(crate) elements: HashMap<String, IUIAutomationElement>,
    pub(crate) cache_us: u128,
    pub(crate) walk_us: u128,
    pub(crate) node_count: usize,
}

pub(crate) struct UiaClient {
    automation: IUIAutomation,
    request: IUIAutomationCacheRequest,
    watched_hwnds: HashSet<isize>,
    watching: bool,
}

impl UiaClient {
    pub(crate) fn new() -> Result<Self> {
        let automation: IUIAutomation = unsafe {
            CoCreateInstance(&CUIAutomation, None, CLSCTX_INPROC_SERVER)
        }
        .context("failed to start UI Automation")?;
        let request = cache_request(&automation)?;
        Ok(Self {
            automation,
            request,
            watched_hwnds: HashSet::new(),
            watching: false,
        })
    }

    pub(crate) fn is_watching(&self) -> bool {
        self.watching
    }

    pub(crate) fn verify_hit(
        &self,
        target: &IUIAutomationElement,
        x: i32,
        y: i32,
    ) -> Result<()> {
        unsafe {
            let hit = self.automation.ElementFromPoint(POINT { x, y })?;
            anyhow::ensure!(
                self.automation.CompareElements(target, &hit)?.as_bool(),
                "({x}, {y}) does not hit the requested element"
            );
        }
        Ok(())
    }

    pub(crate) fn focus_for_typing(
        &self,
        target: &IUIAutomationElement,
    ) -> Result<()> {
        unsafe {
            target.SetFocus().context("could not focus text target")?;
            let focused = self.automation.GetFocusedElement()?;
            anyhow::ensure!(
                self.automation.CompareElements(target, &focused)?.as_bool(),
                "text target does not have keyboard focus"
            );
        }
        Ok(())
    }

    /// Attaches UIA semantic event handlers to every visible app window so
    /// post-action settling wakes on structural/value/name changes in popups,
    /// dialogs, and floating panes as well as the main window. Compares the
    /// set of HWNDs rather than z-order so focus swaps don't thrash COM
    /// registrations.
    pub(crate) fn ensure_watch(
        &mut self,
        hwnds: &[HWND],
        signal: &Arc<EventSignal>,
    ) {
        let hwnd_set: HashSet<isize> =
            hwnds.iter().map(|h| h.0 as isize).collect();
        if self.watching && self.watched_hwnds == hwnd_set {
            return;
        }
        self.remove_all_handlers();
        self.watched_hwnds = hwnd_set;
        if hwnds.is_empty() {
            return;
        }

        let handler = UiaHandler {
            signal: signal.clone(),
        };
        let unk: windows::core::IUnknown = handler.into();
        let Ok(struct_handler): Result<
            IUIAutomationStructureChangedEventHandler,
            _,
        > = windows::core::Interface::cast(&unk) else {
            return;
        };
        let Ok(prop_handler): Result<
            IUIAutomationPropertyChangedEventHandler,
            _,
        > = windows::core::Interface::cast(&unk) else {
            return;
        };

        let mut any_ok = false;
        for &hwnd in hwnds {
            let Ok(root) = (unsafe { self.automation.ElementFromHandle(hwnd) })
            else {
                continue;
            };
            let s_ok = unsafe {
                self.automation.AddStructureChangedEventHandler(
                    &root,
                    TreeScope_Subtree,
                    None,
                    &struct_handler,
                )
            }
            .is_ok();
            let p_ok = unsafe {
                self.automation.AddPropertyChangedEventHandlerNativeArray(
                    &root,
                    TreeScope_Subtree,
                    None,
                    &prop_handler,
                    WATCHED_UIA_PROPS,
                )
            }
            .is_ok();
            any_ok |= s_ok || p_ok;
        }
        self.watching = any_ok;
    }

    pub(crate) fn remove_all_handlers(&mut self) {
        unsafe {
            let _ = self.automation.RemoveAllEventHandlers();
        }
        self.watching = false;
        self.watched_hwnds.clear();
    }

    pub(crate) fn read_windows(&self, hwnds: Vec<HWND>) -> UiaTreeRead {
        let mut elements = HashMap::new();
        let mut budget = MAX_NODES;
        let mut nodes = Vec::new();
        let mut kept = Vec::new();
        let mut cache_us = 0u128;
        let mut walk_us = 0u128;

        for hwnd in hwnds {
            let path = format!("windows/{}", nodes.len());
            let t = Instant::now();
            let Ok(element) = (unsafe {
                self.automation
                    .ElementFromHandleBuildCache(hwnd, &self.request)
            }) else {
                // The window closed while we read it.
                cache_us += t.elapsed().as_micros();
                continue;
            };
            cache_us += t.elapsed().as_micros();
            let t = Instant::now();
            nodes.push(node(&element, path, 0, &mut budget, &mut elements));
            walk_us += t.elapsed().as_micros();
            kept.push(hwnd);
        }

        UiaTreeRead {
            nodes,
            windows: kept,
            elements,
            cache_us,
            walk_us,
            node_count: MAX_NODES - budget,
        }
    }
}

pub(crate) fn apply_pattern(
    element: &IUIAutomationElement,
    action: &Action,
) -> Result<(), String> {
    let error = |e: windows::core::Error| e.message();
    unsafe {
        match action {
            Action::Invoke(_) => element
                .GetCurrentPatternAs::<IUIAutomationInvokePattern>(
                    UIA_InvokePatternId,
                )
                .and_then(|p| p.Invoke()),
            Action::Toggle(_) => element
                .GetCurrentPatternAs::<IUIAutomationTogglePattern>(
                    UIA_TogglePatternId,
                )
                .and_then(|p| p.Toggle()),
            Action::Expand(_) => element
                .GetCurrentPatternAs::<IUIAutomationExpandCollapsePattern>(
                    UIA_ExpandCollapsePatternId,
                )
                .and_then(|p| p.Expand()),
            Action::Collapse(_) => element
                .GetCurrentPatternAs::<IUIAutomationExpandCollapsePattern>(
                    UIA_ExpandCollapsePatternId,
                )
                .and_then(|p| p.Collapse()),
            Action::Select(_) => element
                .GetCurrentPatternAs::<IUIAutomationSelectionItemPattern>(
                    UIA_SelectionItemPatternId,
                )
                .and_then(|p| p.Select()),
            Action::Focus(_) => element.SetFocus(),
            Action::SetValue { value, .. } => element
                .GetCurrentPatternAs::<IUIAutomationValuePattern>(
                    UIA_ValuePatternId,
                )
                .and_then(|p| p.SetValue(&BSTR::from(value.as_str()))),
            _ => unreachable!(),
        }
    }
    .map_err(error)
}

/// Builds one cached UIA request per window using plain properties (including
/// `Is*PatternAvailable`) instead of `AddPattern`, avoiding cross-process COM
/// pattern proxy marshaling on every node while preventing UIA default property
/// values from falsely claiming unsupported patterns.
fn cache_request(
    automation: &IUIAutomation,
) -> Result<IUIAutomationCacheRequest> {
    unsafe {
        let request = automation.CreateCacheRequest()?;
        for property in [
            UIA_ControlTypePropertyId,
            UIA_NamePropertyId,
            UIA_AutomationIdPropertyId,
            UIA_ClassNamePropertyId,
            UIA_IsEnabledPropertyId,
            UIA_HasKeyboardFocusPropertyId,
            UIA_IsOffscreenPropertyId,
            UIA_BoundingRectanglePropertyId,
            UIA_ValueValuePropertyId,
            UIA_ValueIsReadOnlyPropertyId,
            UIA_ToggleToggleStatePropertyId,
            UIA_ExpandCollapseExpandCollapseStatePropertyId,
            UIA_SelectionItemIsSelectedPropertyId,
        ] {
            request.AddProperty(property)?;
        }
        for &(prop, _) in PATTERN_AVAILABILITY {
            request.AddProperty(prop)?;
        }
        request.SetTreeScope(TreeScope_Subtree)?;
        request.SetTreeFilter(&automation.ControlViewCondition()?)?;
        Ok(request)
    }
}

fn truncate_text(text: String) -> String {
    match text.char_indices().nth(MAX_TEXT) {
        Some((end, _)) => text[..end].to_string(),
        None => text,
    }
}

fn text(value: windows::core::Result<BSTR>) -> String {
    truncate_text(value.map(|s| s.to_string()).unwrap_or_default())
}

fn flag(value: windows::core::Result<BOOL>) -> bool {
    value.is_ok_and(|b| b.as_bool())
}

unsafe fn cached_bool(
    element: &IUIAutomationElement,
    prop: UIA_PROPERTY_ID,
) -> Option<bool> {
    let v = unsafe { element.GetCachedPropertyValue(prop) }.ok()?;
    let inner = unsafe { &v.Anonymous.Anonymous };
    (inner.vt == VT_BOOL).then(|| unsafe { inner.Anonymous.boolVal }.as_bool())
}

unsafe fn cached_i32(
    element: &IUIAutomationElement,
    prop: UIA_PROPERTY_ID,
) -> Option<i32> {
    let v = unsafe { element.GetCachedPropertyValue(prop) }.ok()?;
    let inner = unsafe { &v.Anonymous.Anonymous };
    (inner.vt == VT_I4).then(|| unsafe { inner.Anonymous.lVal })
}

unsafe fn cached_string(
    element: &IUIAutomationElement,
    prop: UIA_PROPERTY_ID,
) -> Option<String> {
    let v = unsafe { element.GetCachedPropertyValue(prop) }.ok()?;
    let inner = unsafe { &v.Anonymous.Anonymous };
    (inner.vt == VT_BSTR).then(|| {
        truncate_text(unsafe { &*inner.Anonymous.bstrVal }.to_string())
    })
}

/// Converts a cached element and its cached subtree.
fn node(
    element: &IUIAutomationElement,
    path: String,
    depth: usize,
    budget: &mut usize,
    elements: &mut HashMap<String, IUIAutomationElement>,
) -> Node {
    *budget = budget.saturating_sub(1);
    let mut node = unsafe {
        let control_type = element
            .CachedControlType()
            .ok()
            .and_then(|id| id.0.checked_sub(50000))
            .and_then(|idx| usize::try_from(idx).ok())
            .and_then(|idx| CONTROL_TYPES.get(idx))
            .unwrap_or(&"Unknown");
        let bounds = element
            .CachedBoundingRectangle()
            .ok()
            .filter(|r| r.right > r.left && r.bottom > r.top)
            .map(|r| [r.left, r.top, r.right - r.left, r.bottom - r.top]);
        let mut node = Node {
            path: path.clone(),
            control_type: control_type.to_string(),
            name: text(element.CachedName()),
            automation_id: text(element.CachedAutomationId()),
            class_name: text(element.CachedClassName()),
            enabled: flag(element.CachedIsEnabled()),
            focused: flag(element.CachedHasKeyboardFocus()),
            offscreen: flag(element.CachedIsOffscreen()),
            bounds,
            ..Node::default()
        };
        let mut has_value = false;
        let mut has_toggle = false;
        let mut has_expand = false;
        let mut has_select = false;
        for &(prop, name) in PATTERN_AVAILABILITY {
            if cached_bool(element, prop) == Some(true) {
                node.patterns.push(name.to_string());
                if prop == UIA_IsValuePatternAvailablePropertyId {
                    has_value = true;
                } else if prop == UIA_IsTogglePatternAvailablePropertyId {
                    has_toggle = true;
                } else if prop == UIA_IsExpandCollapsePatternAvailablePropertyId
                {
                    has_expand = true;
                } else if prop == UIA_IsSelectionItemPatternAvailablePropertyId
                {
                    has_select = true;
                }
            }
        }
        if has_value {
            node.value = cached_string(element, UIA_ValueValuePropertyId);
            node.read_only =
                cached_bool(element, UIA_ValueIsReadOnlyPropertyId);
        }
        if has_toggle
            && let Some(raw) =
                cached_i32(element, UIA_ToggleToggleStatePropertyId)
        {
            let s = ToggleState(raw);
            node.toggle_state = Some(
                if s == ToggleState_On {
                    "on"
                } else if s == ToggleState_Off {
                    "off"
                } else {
                    "indeterminate"
                }
                .to_string(),
            );
        }
        if has_expand
            && let Some(raw) = cached_i32(
                element,
                UIA_ExpandCollapseExpandCollapseStatePropertyId,
            )
        {
            let s = ExpandCollapseState(raw);
            node.expanded = (s != ExpandCollapseState_LeafNode)
                .then_some(s != ExpandCollapseState_Collapsed);
        }
        if has_select {
            node.selected =
                cached_bool(element, UIA_SelectionItemIsSelectedPropertyId);
        }
        node
    };
    elements.insert(path.clone(), element.clone());
    if depth < MAX_DEPTH
        && let Ok(children) = unsafe { element.GetCachedChildren() }
    {
        let count = unsafe { children.Length() }.unwrap_or(0);
        for i in 0..count {
            if *budget == 0 {
                break;
            }
            if let Ok(child) = unsafe { children.GetElement(i) } {
                let child_path = format!("{path}/{}", node.children.len());
                node.children.push(node_recursive(
                    &child,
                    child_path,
                    depth + 1,
                    budget,
                    elements,
                ));
            }
        }
    }
    node
}

fn node_recursive(
    element: &IUIAutomationElement,
    path: String,
    depth: usize,
    budget: &mut usize,
    elements: &mut HashMap<String, IUIAutomationElement>,
) -> Node {
    node(element, path, depth, budget, elements)
}
