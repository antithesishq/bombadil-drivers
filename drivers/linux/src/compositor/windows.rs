use std::{cell::Cell, sync::atomic::Ordering};

use smithay::{
    backend::renderer::utils::RendererSurfaceStateUserData,
    desktop::{PopupKind, PopupManager, Window, utils::bbox_from_surface_tree},
    input::pointer::MotionEvent,
    reexports::{
        wayland_protocols::xdg::shell::server::xdg_toplevel,
        wayland_server::{
            DisplayHandle, Resource, backend::ObjectId,
            protocol::wl_surface::WlSurface,
        },
    },
    utils::{IsAlive, Logical, Point, SERIAL_COUNTER},
    wayland::{
        compositor::{
            TraversalAction, get_parent, with_states, with_surface_tree_upward,
        },
        shell::xdg::{ToplevelSurface, XdgToplevelSurfaceData},
    },
};

use super::state::State;
use crate::model::WindowInfo;

struct RawPopup {
    surface: WlSurface,
    pid: u32,
    bounds: [i32; 4],
    parent_focused: bool,
    is_subsurface: bool,
}

impl State {
    pub(crate) fn find_mapped_window(
        &self,
        surface: &WlSurface,
    ) -> Option<Window> {
        self.space
            .elements()
            .find(|w| w.toplevel().is_some_and(|t| t.wl_surface() == surface))
            .cloned()
    }

    fn popup_id_for(
        &mut self,
        surf: &WlSurface,
        is_subsurface: bool,
    ) -> String {
        let oid = surf.id();
        if let Some(id) = self.popup_ids.get(&oid) {
            return id.clone();
        }
        self.next_popup_id += 1;
        let id = if is_subsurface {
            format!("popup-sub-{}", self.next_popup_id)
        } else {
            format!("popup-{}", self.next_popup_id)
        };
        self.popup_ids.insert(oid, id.clone());
        id
    }

    fn collect_mapped_subsurfaces(
        root: &WlSurface,
        root_origin: Point<i32, Logical>,
        fallback_pid: u32,
        dh: &DisplayHandle,
        parent_focused: bool,
        out: &mut Vec<RawPopup>,
    ) {
        with_surface_tree_upward(
            root,
            root_origin,
            |_surf, states, loc| {
                let Some(sv) = states
                    .data_map
                    .get::<RendererSurfaceStateUserData>()
                    .and_then(|d| d.lock().unwrap().view())
                else {
                    return TraversalAction::SkipChildren;
                };
                TraversalAction::DoChildren(*loc + sv.offset)
            },
            |surf, states, parent_loc| {
                if surf == root {
                    return;
                }
                let Some(sv) = states
                    .data_map
                    .get::<RendererSurfaceStateUserData>()
                    .and_then(|d| d.lock().unwrap().view())
                else {
                    return;
                };
                if sv.dst.w <= 0 || sv.dst.h <= 0 {
                    return;
                }
                let origin = *parent_loc + sv.offset;
                let pid = surf
                    .client()
                    .and_then(|c| c.get_credentials(dh).ok())
                    .map_or(fallback_pid, |cred| cred.pid as u32);
                out.push(RawPopup {
                    surface: surf.clone(),
                    pid,
                    bounds: [origin.x, origin.y, sv.dst.w, sv.dst.h],
                    parent_focused,
                    is_subsurface: true,
                });
            },
            |_, _, _| true,
        );
    }

    fn surface_tree_contains(root: &WlSurface, target: &ObjectId) -> bool {
        let found = Cell::new(false);
        with_surface_tree_upward(
            root,
            (),
            |_, _, _| {
                if found.get() {
                    TraversalAction::SkipChildren
                } else {
                    TraversalAction::DoChildren(())
                }
            },
            |surf, _, _| {
                if surf.id() == *target {
                    found.set(true);
                }
            },
            |_, _, _| !found.get(),
        );
        found.get()
    }

    fn count_live_popups(&self) -> usize {
        self.space
            .elements()
            .filter_map(|w| w.toplevel())
            .map(|t| PopupManager::popups_for_surface(t.wl_surface()).count())
            .sum()
    }

    pub(crate) fn sync_pointer_focus(&mut self) {
        let loc = self.pointer_loc;
        let under = self.surface_under(loc);
        let ptr = self.pointer.clone();
        let cur_focus = ptr.current_focus();
        let cur_alive = cur_focus.as_ref().is_some_and(IsAlive::alive);
        let target_surf = under.as_ref().map(|(s, _)| s);
        if cur_focus.as_ref() != target_surf
            || (cur_focus.is_some() && !cur_alive)
            || ptr.current_location() != loc
        {
            let serial = SERIAL_COUNTER.next_serial();
            let time = self.ts();
            ptr.motion(
                self,
                under,
                &MotionEvent {
                    location: loc,
                    serial,
                    time,
                },
            );
            ptr.frame(self);
        }
    }

    pub(crate) fn refresh_and_windows(&mut self) -> Vec<WindowInfo> {
        self.prune_dead();
        let mut out = Vec::new();
        let mut raw_popups = Vec::new();

        for w in self.space.elements() {
            let Some(toplevel) = w.toplevel() else {
                continue;
            };
            let surf = toplevel.wl_surface();
            let Some(id) = self.window_ids.get(&surf.id()) else {
                continue;
            };
            let pid = surf
                .client()
                .and_then(|c| c.get_credentials(&self.display_handle).ok())
                .map_or(0, |cred| cred.pid as u32);
            let title = with_states(surf, |states| {
                states
                    .data_map
                    .get::<XdgToplevelSurfaceData>()
                    .and_then(|d| d.lock().unwrap().title.clone())
                    .unwrap_or_default()
            });
            let loc = self.space.element_location(w).unwrap_or_default();
            let geom = w.geometry();
            let bbox = w.bbox();
            // Report the surface origin (`loc - geom.loc`) and full surface
            // extent (`bbox.size`) so AT-SPI2 surface-relative `windowBounds`
            // (including GTK3/4 CSD margins) map 1:1 to output pointer coords.
            let render_loc = loc - geom.loc;
            let focused = self.focused_surface.as_ref() == Some(surf);
            out.push(WindowInfo {
                id: id.clone(),
                pid,
                title,
                mapped: true,
                focused,
                bounds: [render_loc.x, render_loc.y, bbox.size.w, bbox.size.h],
            });

            // Expose mapped `wl_subsurface`s (e.g. GTK3 `GtkPopover`) as
            // `popup-sub-*` in back-to-front order.
            Self::collect_mapped_subsurfaces(
                surf,
                render_loc,
                pid,
                &self.display_handle,
                focused,
                &mut raw_popups,
            );

            // Collect live mapped xdg_popups for this toplevel in back-to-front
            // z-order (`PopupManager::popups_for_surface` yields child-first).
            let mut w_popups: Vec<_> =
                PopupManager::popups_for_surface(surf).collect();
            w_popups.reverse();
            for (popup, popup_offset) in w_popups {
                let PopupKind::Xdg(ref xdg) = popup else {
                    continue;
                };
                let psurf = xdg.wl_surface();
                let pbbox = bbox_from_surface_tree(psurf, (0, 0));
                if pbbox.size.w <= 0 || pbbox.size.h <= 0 {
                    continue;
                }
                let ppid = psurf
                    .client()
                    .and_then(|c| c.get_credentials(&self.display_handle).ok())
                    .map_or(pid, |cred| cred.pid as u32);
                let origin =
                    render_loc + geom.loc + popup_offset - popup.geometry().loc;
                raw_popups.push(RawPopup {
                    surface: psurf.clone(),
                    pid: ppid,
                    bounds: [origin.x, origin.y, pbbox.size.w, pbbox.size.h],
                    parent_focused: focused,
                    is_subsurface: false,
                });
                Self::collect_mapped_subsurfaces(
                    psurf,
                    origin,
                    ppid,
                    &self.display_handle,
                    focused,
                    &mut raw_popups,
                );
            }
        }

        let grabbed_surf = self
            .active_popup_grab
            .as_ref()
            .filter(|g| Self::grab_has_active_popup(g))
            .and_then(|g| g.current_grab());
        let focused_popup_idx = grabbed_surf
            .as_ref()
            .and_then(|gs| raw_popups.iter().rposition(|p| &p.surface == gs))
            .or_else(|| raw_popups.iter().rposition(|p| p.parent_focused))
            .or_else(|| raw_popups.len().checked_sub(1));

        for (idx, p) in raw_popups.into_iter().enumerate() {
            let id = self.popup_id_for(&p.surface, p.is_subsurface);
            out.push(WindowInfo {
                id,
                pid: p.pid,
                title: String::new(),
                mapped: true,
                focused: focused_popup_idx == Some(idx),
                bounds: p.bounds,
            });
        }
        out
    }

    pub(crate) fn active_window(&mut self) -> Option<String> {
        self.prune_dead();
        let surf = self.focused_surface.as_ref()?;
        self.window_ids.get(&surf.id()).cloned()
    }

    pub(crate) fn focus_window(&mut self, id: &str) -> bool {
        self.prune_dead();
        let target = self
            .space
            .elements()
            .find(|w| {
                w.toplevel()
                    .and_then(|t| self.window_ids.get(&t.wl_surface().id()))
                    .is_some_and(|wid| wid == id)
            })
            .cloned();
        let Some(win) = target else {
            return false;
        };
        self.activate_window(&win);
        true
    }

    fn is_transient_descendant(
        candidate: &Window,
        ancestor_surf: &WlSurface,
    ) -> bool {
        let mut cur = candidate.toplevel().and_then(|t| t.parent());
        for _ in 0..16 {
            let Some(parent_surf) = cur else {
                break;
            };
            if &parent_surf == ancestor_surf {
                return true;
            }
            cur = with_states(&parent_surf, |states| {
                states
                    .data_map
                    .get::<XdgToplevelSurfaceData>()
                    .and_then(|d| d.lock().unwrap().parent.clone())
            });
        }
        false
    }

    pub(crate) fn activate_window(&mut self, win: &Window) {
        let Some(toplevel) = win.toplevel() else {
            return;
        };
        let target_surf = toplevel.wl_surface().clone();

        // Dismiss any active popup grab belonging to another root window before
        // updating keyboard focus so `PopupKeyboardGrab` cannot ignore or later
        // clobber focus on the newly activated window.
        self.dismiss_grab_if_other_root(&target_surf);

        let order_before: Vec<ObjectId> = self
            .space
            .elements()
            .filter_map(|w| w.toplevel().map(|t| t.wl_surface().id()))
            .collect();

        // Keep transient/modal child toplevels stacked above their parent.
        let descendants: Vec<Window> = self
            .space
            .elements()
            .filter(|w| {
                *w != win && Self::is_transient_descendant(w, &target_surf)
            })
            .cloned()
            .collect();
        // Pass `activate = false` so `Space::raise_element` does not pre-mutate
        // `server_pending.states` before the configure loop diffs `Activated`.
        self.space.raise_element(win, false);
        for desc in &descendants {
            self.space.raise_element(desc, false);
        }

        let order_after: Vec<ObjectId> = self
            .space
            .elements()
            .filter_map(|w| w.toplevel().map(|t| t.wl_surface().id()))
            .collect();

        let windows: Vec<Window> = self.space.elements().cloned().collect();
        for w in &windows {
            if let Some(tl) = w.toplevel() {
                let is_active = tl.wl_surface() == &target_surf;
                let changed = tl.with_pending_state(|s| {
                    let had = s.states.contains(xdg_toplevel::State::Activated);
                    if is_active {
                        s.states.set(xdg_toplevel::State::Activated);
                    } else {
                        s.states.unset(xdg_toplevel::State::Activated);
                    }
                    had != is_active
                });
                if changed {
                    Self::send_pending_configure_if_initialized(tl);
                }
            }
        }

        let serial = SERIAL_COUNTER.next_serial();
        self.focused_surface = Some(target_surf.clone());
        let kbd = self.keyboard.clone();
        kbd.set_focus(self, Some(target_surf), serial);

        if order_before != order_after {
            self.sync_pointer_focus();
            self.notify_visual();
        }
    }

    pub(crate) fn restore_focus(&mut self) {
        if let Some(surf) = &self.focused_surface
            && self.find_mapped_window(surf).is_some()
        {
            return;
        }
        let top = self.space.elements().last().cloned();
        if let Some(win) = top {
            self.activate_window(&win);
        } else {
            self.focused_surface = None;
            let kbd = self.keyboard.clone();
            kbd.set_focus(self, None, SERIAL_COUNTER.next_serial());
        }
    }

    pub(crate) fn prune_dead(&mut self) {
        let was_dirty = self.dirty.swap(false, Ordering::AcqRel);
        let win_count_before = self.space.elements().len();
        let popup_count_before = self.count_live_popups();

        self.space.refresh();
        self.popups.cleanup();
        self.pending_windows.retain(Window::alive);
        self.window_ids.retain(|id, _| {
            self.space
                .elements()
                .chain(self.pending_windows.iter())
                .any(|w| {
                    w.toplevel().is_some_and(|t| t.wl_surface().id() == *id)
                })
        });
        self.popup_ids.retain(|id, _| {
            self.space.elements().any(|w| {
                w.toplevel().is_some_and(|t| {
                    let root = t.wl_surface();
                    Self::surface_tree_contains(root, id)
                        || PopupManager::popups_for_surface(root).any(
                            |(p, _)| {
                                p.wl_surface().id() == *id
                                    || Self::surface_tree_contains(
                                        p.wl_surface(),
                                        id,
                                    )
                            },
                        )
                })
            })
        });
        if self.focused_surface.as_ref().is_some_and(|s| !s.is_alive()) {
            self.focused_surface = None;
        }
        let grab_ended = self.sync_popup_grabs();
        self.restore_focus();

        let win_count_after = self.space.elements().len();
        let popup_count_after = self.count_live_popups();
        if was_dirty
            || grab_ended
            || win_count_before != win_count_after
            || popup_count_before != popup_count_after
        {
            self.sync_pointer_focus();
        }
        if win_count_before != win_count_after
            || popup_count_before != popup_count_after
            || grab_ended
        {
            self.notify_visual();
        }
    }

    pub(crate) fn is_initial_configure_sent(surface: &WlSurface) -> bool {
        with_states(surface, |states| {
            states
                .data_map
                .get::<XdgToplevelSurfaceData>()
                .is_some_and(|d| d.lock().unwrap().initial_configure_sent)
        })
    }

    pub(crate) fn send_pending_configure_if_initialized(
        toplevel: &ToplevelSurface,
    ) {
        if Self::is_initial_configure_sent(toplevel.wl_surface()) {
            toplevel.send_pending_configure();
        }
    }

    fn is_maximized_or_fullscreen(win: &Window) -> bool {
        let Some(tl) = win.toplevel() else {
            return false;
        };
        with_states(tl.wl_surface(), |states| {
            states
                .data_map
                .get::<XdgToplevelSurfaceData>()
                .is_some_and(|d| {
                    let g = d.lock().unwrap();
                    g.current.states.contains(xdg_toplevel::State::Maximized)
                        || g.current
                            .states
                            .contains(xdg_toplevel::State::Fullscreen)
                })
        })
    }

    fn clamp_window_loc(
        &self,
        win: &Window,
        loc: Point<i32, Logical>,
    ) -> Point<i32, Logical> {
        let geom = win.geometry();
        let bbox = win.bbox();
        let min_x = geom.loc.x.max(0);
        let min_y = geom.loc.y.max(0);
        if Self::is_maximized_or_fullscreen(win) {
            return (min_x, min_y).into();
        }
        let (out_w, out_h) = self.output_size;
        let max_x = (out_w - bbox.size.w).max(0) + min_x;
        let max_y = (out_h - bbox.size.h).max(0) + min_y;
        (loc.x.clamp(min_x, max_x), loc.y.clamp(min_y, max_y)).into()
    }

    fn reposition_window_preserving_z(
        &mut self,
        win: &Window,
        new_loc: Point<i32, Logical>,
    ) {
        let above: Vec<Window> = self
            .space
            .elements()
            .skip_while(|w| *w != win)
            .skip(1)
            .cloned()
            .collect();
        self.space.map_element(win.clone(), new_loc, false);
        for w in above {
            self.space.raise_element(&w, false);
        }
    }

    pub(crate) fn reclamp_window_placement(&mut self, win: &Window) -> bool {
        let Some(cur_loc) = self.space.element_location(win) else {
            return false;
        };
        let clamped = self.clamp_window_loc(win, cur_loc);
        if clamped != cur_loc {
            self.reposition_window_preserving_z(win, clamped);
            true
        } else {
            false
        }
    }

    pub(crate) fn initial_toplevel_configure(
        &self,
        toplevel: &ToplevelSurface,
    ) {
        let has_other_configured = self.pending_windows.iter().any(|w| {
            w.toplevel().is_some_and(|t| {
                t.wl_surface() != toplevel.wl_surface()
                    && Self::is_initial_configure_sent(t.wl_surface())
            })
        });
        let is_primary = toplevel.parent().is_none()
            && self.space.elements().next().is_none()
            && !has_other_configured;
        let (out_w, out_h) = self.output_size;
        toplevel.with_pending_state(|state| {
            state.states.set(xdg_toplevel::State::Activated);
            if is_primary {
                state.states.set(xdg_toplevel::State::Maximized);
                state.size = Some((out_w, out_h).into());
            } else {
                state.bounds = Some((out_w, out_h).into());
            }
        });
        toplevel.send_configure();
    }

    pub(crate) fn placement_for(&self, win: &Window) -> Point<i32, Logical> {
        let geom = win.geometry();
        let is_primary = win.toplevel().is_some_and(|t| t.parent().is_none())
            && self.space.elements().next().is_none();
        let (out_w, out_h) = self.output_size;
        let raw: Point<i32, Logical> = if is_primary {
            (geom.loc.x.max(0), geom.loc.y.max(0)).into()
        } else {
            // Keep `loc - geom.loc >= (0, 0)` so CSD shadow margins stay on-screen.
            let x = ((out_w - geom.size.w) / 2).max(geom.loc.x.max(0));
            let y = ((out_h - geom.size.h) / 2).max(geom.loc.y.max(0));
            (x, y).into()
        };
        self.clamp_window_loc(win, raw)
    }

    pub(crate) fn root_surface_for(surface: &WlSurface) -> WlSurface {
        let mut root = surface.clone();
        while let Some(parent) = get_parent(&root) {
            root = parent;
        }
        root
    }
}
