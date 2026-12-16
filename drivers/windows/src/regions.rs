//! Visible UIA changes in physical screen coordinates. Paths are deliberately
//! absent: inserting a dialog can renumber every following sibling.

use std::collections::BTreeMap;

use crate::model::Node;

type Rect = [i32; 4];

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
        if count > 0 {
            // A replacement in the same bounds only needs to paint once.
            if node.identity.0 == "Window" {
                regions.insert(node.region, Change::DialogOpened);
            } else if regions.get(&node.region) != Some(&Change::DialogOpened) {
                regions.insert(node.region, Change::Appeared);
            }
        } else if count < 0 {
            regions.entry(node.region).or_insert(Change::Disappeared);
        }
    }
    regions
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn dialog_shifts_paths_and_groups_children() {
        let mut old = Node::default();
        old.children.push(Node {
            bounds: Some([1, 2, 60, 80]),
            ..Node::default()
        });
        let mut new = old.clone();
        new.children[0].path = "windows/0/1".into();
        assert!(changes(Some(&old), &new).is_empty());
        let r = [10, 20, 300, 200];
        new.children.insert(
            0,
            Node {
                control_type: "Window".into(),
                bounds: Some(r),
                children: vec![Node {
                    bounds: Some([12, 24, 16, 12]),
                    ..Node::default()
                }],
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
