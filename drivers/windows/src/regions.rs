//! Visible UIA changes in physical screen coordinates. Paths are deliberately
//! absent: inserting a dialog can renumber every following sibling.

use std::collections::BTreeMap;

use crate::model::Node;

pub type Rect = [i32; 4];

/// Inset in physical pixels before clipping so a clipped edge doesn't
/// discard more of the control. Keep at least one pixel on each axis.
pub fn inset(
    [x, y, w, h]: Rect,
    origin: [i32; 2],
    width: u32,
    height: u32,
) -> [usize; 4] {
    let span = |p: i32, size: i32, origin: i32, limit: u32| {
        let inset = 3.min((i64::from(size) - 1) / 2);
        let lo = i64::from(p) - i64::from(origin);
        let clip = |v: i64| v.clamp(0, i64::from(limit)) as usize;
        (clip(lo + inset), clip(lo + i64::from(size) - inset))
    };
    let (l, r) = span(x, w, origin[0], width);
    let (t, b) = span(y, h, origin[1], height);
    [l, t, r, b]
}

pub fn has_dialog(root: &Node) -> bool {
    root.children
        .iter()
        .any(|n| (!n.offscreen && n.control_type == "Window") || has_dialog(n))
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Change {
    Appeared,
    DialogOpened,
    Disappeared,
    Changed,
    ButtonAppeared,
    ButtonDisappeared,
}

#[derive(PartialEq, Eq, PartialOrd, Ord)]
struct Visible<'a> {
    identity: (&'a str, &'a str, &'a str, &'a str, Rect),
    properties: (
        bool,
        bool,
        Option<bool>,
        Option<bool>,
        Option<&'a str>,
        Option<&'a str>,
    ),
    region: Rect,
}

fn collect<'a>(
    node: &'a Node,
    dialog: Option<Rect>,
    out: &mut Vec<Visible<'a>>,
) {
    let mut dialog = dialog;
    if !node.offscreen
        && let Some(r) = node.bounds
        && r[2] > 0
        && r[3] > 0
    {
        if node.control_type == "Window" {
            dialog = Some(r);
        }
        out.push(Visible {
            identity: (
                &node.control_type,
                &node.automation_id,
                &node.name,
                &node.class_name,
                r,
            ),
            properties: (
                node.enabled,
                node.focused,
                node.selected,
                node.expanded,
                node.toggle_state.as_deref(),
                node.value.as_deref(),
            ),
            region: dialog.unwrap_or(r),
        });
    }
    for child in &node.children {
        collect(child, dialog, out);
    }
}

pub fn changes(old: Option<&Node>, new: &Node) -> BTreeMap<Rect, Change> {
    // Compare multisets so coincident controls don't overwrite each other.
    let mut counts = BTreeMap::<_, i32>::new();
    for (root, delta) in [(old, -1), (Some(new), 1)] {
        let mut nodes = Vec::new();
        for child in root.into_iter().flat_map(|r| &r.children) {
            collect(child, None, &mut nodes);
        }
        for node in nodes {
            *counts.entry(node).or_default() += delta;
        }
    }
    let mut regions = BTreeMap::new();
    for (node, count) in counts {
        if count == 0 {
            continue;
        }
        let change = match (node.identity.0, count > 0) {
            ("Window", true) => Change::DialogOpened,
            ("Button", true) if node.region == node.identity.4 => {
                Change::ButtonAppeared
            }
            ("Button", false) if node.region == node.identity.4 => {
                Change::ButtonDisappeared
            }
            (_, true) => Change::Appeared,
            (_, false) => Change::Disappeared,
        };
        regions
            .entry(node.region)
            .and_modify(|existing| {
                use Change::*;
                *existing = match (*existing, change) {
                    (DialogOpened, _) | (_, DialogOpened) => DialogOpened,
                    (Appeared | ButtonAppeared, Appeared | ButtonAppeared) => {
                        Appeared
                    }
                    (
                        Disappeared | ButtonDisappeared,
                        Disappeared | ButtonDisappeared,
                    ) => Disappeared,
                    _ => Changed,
                };
            })
            .or_insert(change);
    }
    regions
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn shifting_sibling_indices_does_not_invalidate_existing_nodes() {
        let mut old = Node::default();
        old.children.push(Node {
            path: "windows/0/0".into(),
            bounds: Some([1, 2, 60, 80]),
            ..Node::default()
        });
        let mut new = old.clone();
        new.children[0].path = "windows/0/1".into();
        let inserted = [71, 2, 60, 80];
        new.children.insert(
            0,
            Node {
                bounds: Some(inserted),
                ..old.children[0].clone()
            },
        );
        assert_eq!(
            changes(Some(&old), &new),
            BTreeMap::from([(inserted, Change::Appeared)])
        );
    }

    #[test]
    fn classifies_replacements_and_removals_by_bounds() {
        let a = [0, 10, 48, 20];
        let b = [0, 42, 48, 20];
        let mut old = Node::default();
        for rect in [a, b] {
            old.children.push(Node {
                bounds: Some(rect),
                ..Node::default()
            });
        }
        let mut new = old.clone();
        new.children[0].value = Some("edited".into());
        new.children[1].offscreen = true;
        assert_eq!(
            changes(Some(&old), &new),
            BTreeMap::from([(a, Change::Changed), (b, Change::Disappeared)])
        );
    }

    #[test]
    fn dpi_inset_clips_to_the_capture_and_preserves_tiny_controls() {
        assert_eq!(
            inset([-16, 20, 40, 30], [-10, 10], 100, 32),
            [0, 13, 31, 32]
        );
        assert_eq!(inset([11, 20, 3, 1], [0, 0], 100, 32), [12, 20, 13, 21]);
    }

    #[test]
    fn dialog_and_children_share_one_rectangle() {
        let old = Node::default();
        let mut new = old.clone();
        let r = [10, 20, 300, 200];
        new.children.insert(
            0,
            Node {
                control_type: "Window".into(),
                bounds: Some(r),
                children: vec![
                    Node {
                        bounds: Some([12, 24, 16, 12]),
                        ..Node::default()
                    },
                    Node {
                        bounds: Some([80, 92, 40, 16]),
                        ..Node::default()
                    },
                ],
                ..Node::default()
            },
        );
        assert_eq!(
            changes(Some(&old), &new),
            BTreeMap::from([(r, Change::DialogOpened)])
        );
        assert_eq!(
            changes(Some(&new), &old),
            BTreeMap::from([(r, Change::Disappeared)])
        );
    }
}
