//! Pure AT-SPI2 / Wayland window matching, popup/subsurface resolution,
//! scroll-viewport click clipping, focus detection, and post-action window
//! synchronization predicates.

use anyhow::Result;

use crate::model::{
    Action, Expectation, Input, Node, NotApplied, Segment, WindowInfo, resolve,
};

fn not_applied(msg: impl Into<String>) -> anyhow::Error {
    NotApplied(msg.into()).into()
}

pub(crate) fn is_popup_win(w: &WindowInfo) -> bool {
    w.id.starts_with("popup-")
}

fn is_subsurface_popup(w: &WindowInfo) -> bool {
    w.id.starts_with("popup-sub-")
}

pub(crate) fn node_click_point(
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

pub(crate) fn resolve_window_none(ws: &[WindowInfo]) -> Option<WindowInfo> {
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

pub(crate) fn resolve_window_for_target(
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
    // from its AT-SPI accessible name, provided no other AT-SPI toplevel claims
    // that title.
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

pub(crate) fn window_sync_satisfied(
    action: &Action,
    nodes: &[Node],
    ws: &[WindowInfo],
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
                ws.iter().any(|w| w.is_visible() && is_popup_win(w))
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
                !ws.iter().any(|w| w.is_visible() && is_popup_win(w))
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
            if is_popup_item_selector(target)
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

pub(crate) fn is_target_focused(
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

        let (cx, cy) =
            node_click_point(&row_top_clipped, &win, &nodes, 1).unwrap();
        assert_eq!((cx, cy), (312.0, 79.0));

        let (cx, cy) =
            node_click_point(&row_bottom_clipped, &win, &nodes, 1).unwrap();
        assert_eq!((cx, cy), (312.0, 342.0));

        let err =
            node_click_point(&row_fully_outside, &win, &nodes, 1).unwrap_err();
        assert!(err.is::<NotApplied>());
        assert!(err.to_string().contains("outside viewport"));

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
            node_click_point(&popup_item, &popup, &nodes, 4).unwrap();
        assert_eq!((px, py), (71.0, 20.0));
    }

    #[test]
    fn find_win_resolves_untitled_dialogs_alerts_and_popups() {
        let main = win_info("1", "MainWin", false, [0, 0, 800, 600]);
        let untitled = win_info("2", "", true, [200, 180, 360, 180]);
        let ws_alert = vec![main.clone(), untitled.clone()];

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
        assert_eq!(
            resolve_window_none(&[bottom.clone(), top.clone()])
                .unwrap()
                .id,
            "2"
        );

        let main_foc = win_info("1", "Main", true, [0, 0, 800, 600]);
        let popup_foc = win_info("popup-3", "", true, [12, 105, 137, 100]);
        assert_eq!(
            resolve_window_none(&[main_foc, popup_foc.clone()])
                .unwrap()
                .id,
            "1"
        );

        assert_eq!(resolve_window_none(&[popup_foc]).unwrap().id, "popup-3");
        assert!(resolve_window_none(&[]).is_none());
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
        ));
        assert!(window_sync_satisfied(
            &open_action,
            &[main_node.clone(), dlg_node],
            &[main_w.clone(), dlg_w.clone()],
        ));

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
        ));
        assert!(window_sync_satisfied(
            &close_action,
            std::slice::from_ref(&main_node),
            std::slice::from_ref(&main_w),
        ));
    }
}
