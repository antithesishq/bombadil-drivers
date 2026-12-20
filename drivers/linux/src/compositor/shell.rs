use std::{sync::atomic::Ordering, time::Duration};

use smithay::{
    backend::renderer::utils::on_commit_buffer_handler,
    desktop::{
        PopupGrab, PopupKeyboardGrab, PopupKind, PopupManager,
        PopupPointerGrab, PopupUngrabStrategy, Window, find_popup_root_surface,
        utils::send_frames_surface_tree,
    },
    input::{Seat, pointer::Focus},
    reexports::{
        wayland_protocols::xdg::shell::server::xdg_toplevel,
        wayland_server::{
            Client, Resource,
            protocol::{
                wl_output::WlOutput, wl_seat::WlSeat, wl_surface::WlSurface,
            },
        },
    },
    utils::{Logical, Point, Rectangle, SERIAL_COUNTER},
    wayland::{
        compositor::{
            BufferAssignment, CompositorClientState, CompositorHandler,
            CompositorState, SurfaceAttributes, get_role, is_sync_subsurface,
            with_states,
        },
        shell::xdg::{
            PopupSurface, PositionerState, ToplevelSurface, XDG_POPUP_ROLE,
            XDG_TOPLEVEL_ROLE, XdgPopupSurfaceData, XdgShellHandler,
            XdgShellState,
        },
    },
};

use super::state::{ClientState, State};

impl State {
    pub(crate) fn grab_has_active_popup(grab: &PopupGrab<Self>) -> bool {
        !grab.has_ended()
            && grab.current_grab().as_ref()
                != grab.keyboard_grab_start_data().focus.as_ref()
    }

    fn unset_seat_grabs(&mut self) {
        let kbd = self.keyboard.clone();
        let ptr = self.pointer.clone();
        // Unset keyboard grab before pointer grab so `PopupPointerGrab::unset`
        // cannot overwrite keyboard focus back to a stale popup root.
        if kbd.is_grabbed() {
            kbd.unset_grab(self);
        }
        if ptr.is_grabbed() {
            let serial = SERIAL_COUNTER.next_serial();
            let time = self.ts();
            ptr.unset_grab(self, serial, time);
        }
        let serial = SERIAL_COUNTER.next_serial();
        let target = self
            .focused_surface
            .as_ref()
            .filter(|s| s.is_alive())
            .cloned();
        kbd.set_focus(self, target, serial);
    }

    pub(crate) fn sync_popup_grabs(&mut self) -> bool {
        self.popups.cleanup();
        let Some(grab) = self.active_popup_grab.as_ref() else {
            return false;
        };

        if Self::grab_has_active_popup(grab) {
            let ptr = self.pointer.clone();
            let kbd = self.keyboard.clone();
            if !ptr.is_grabbed() && !kbd.is_grabbed() {
                self.active_popup_grab = None;
                return true;
            }
            if let Some(cur) = grab.current_grab() {
                let serial = SERIAL_COUNTER.next_serial();
                kbd.set_focus(self, Some(cur), serial);
            }
            return false;
        }

        self.active_popup_grab = None;
        self.unset_seat_grabs();
        true
    }

    fn dismiss_active_popup_grab(&mut self) {
        if let Some(mut grab) = self.active_popup_grab.take() {
            let _ = grab.ungrab(PopupUngrabStrategy::All);
            self.popups.cleanup();
            self.unset_seat_grabs();
            self.notify_visual();
        }
    }

    pub(crate) fn dismiss_grab_if_other_root(&mut self, root: &WlSurface) {
        let other = self.active_popup_grab.as_ref().is_some_and(|g| {
            g.keyboard_grab_start_data().focus.as_ref() != Some(root)
        });
        if other {
            self.dismiss_active_popup_grab();
        }
    }

    fn dismiss_popups_for_root(&mut self, root: &WlSurface) {
        let same_root = self.active_popup_grab.as_ref().is_some_and(|g| {
            g.keyboard_grab_start_data().focus.as_ref() == Some(root)
        });
        if same_root {
            self.dismiss_active_popup_grab();
        }
        let popups: Vec<PopupKind> = PopupManager::popups_for_surface(root)
            .map(|(p, _)| p)
            .collect();
        let had_popups = !popups.is_empty();
        for p in popups {
            let _ = PopupManager::dismiss_popup(root, &p);
        }
        self.popups.cleanup();
        if had_popups {
            self.notify_visual();
        }
    }

    pub(crate) fn on_pointer_grab_released(&mut self) {
        self.active_popup_grab = None;
        self.popups.cleanup();
        self.notify_visual();
    }

    fn popup_constraint_target(
        &self,
        surface: &PopupSurface,
    ) -> Rectangle<i32, Logical> {
        let mut target = Rectangle::from_size(self.output_size.into());
        let mut parent_offset = Point::<i32, Logical>::from((0, 0));
        let mut cur = surface.get_parent_surface();
        for _ in 0..32 {
            let Some(parent) = cur else {
                break;
            };
            if get_role(&parent) == Some(XDG_POPUP_ROLE) {
                let (loc, next_parent) = with_states(&parent, |states| {
                    states
                        .data_map
                        .get::<XdgPopupSurfaceData>()
                        .map(|d| {
                            let g = d.lock().unwrap();
                            (
                                g.current_server_state().geometry.loc,
                                g.parent.clone(),
                            )
                        })
                        .unwrap_or_default()
                });
                parent_offset += loc;
                cur = next_parent;
            } else {
                if let Some(win) = self.find_mapped_window(&parent)
                    && let Some(loc) = self.space.element_location(&win)
                {
                    parent_offset += loc;
                }
                break;
            }
        }
        target.loc -= parent_offset;
        target
    }
}

impl CompositorHandler for State {
    fn compositor_state(&mut self) -> &mut CompositorState {
        &mut self.compositor_state
    }

    fn client_compositor_state<'a>(
        &self,
        client: &'a Client,
    ) -> &'a CompositorClientState {
        &client.get_data::<ClientState>().unwrap().compositor_state
    }

    fn destroyed(&mut self, _surface: &WlSurface) {
        self.dirty.store(true, Ordering::Release);
        for w in self.space.elements() {
            w.on_commit();
        }
        self.prune_dead();
    }

    fn commit(&mut self, surface: &WlSurface) {
        let (has_buffer, removed_buffer) = with_states(surface, |states| {
            let mut guard = states.cached_state.get::<SurfaceAttributes>();
            let cur = guard.current();
            (
                matches!(cur.buffer, Some(BufferAssignment::NewBuffer(_))),
                matches!(cur.buffer, Some(BufferAssignment::Removed)),
            )
        });
        let mut visual_changed = has_buffer;

        on_commit_buffer_handler::<Self>(surface);
        self.popups.commit(surface);

        match get_role(surface) {
            Some(XDG_TOPLEVEL_ROLE) => {
                if !Self::is_initial_configure_sent(surface) {
                    if let Some(win) = self
                        .pending_windows
                        .iter()
                        .chain(self.space.elements())
                        .find(|w| {
                            w.toplevel()
                                .is_some_and(|t| t.wl_surface() == surface)
                        })
                        && let Some(tl) = win.toplevel()
                    {
                        self.initial_toplevel_configure(tl);
                    }
                    return;
                }

                if let Some(win) = self.find_mapped_window(surface) {
                    let old_geom = win.geometry();
                    let old_bbox = win.bbox();
                    win.on_commit();
                    if removed_buffer {
                        self.dismiss_popups_for_root(surface);
                        self.space.unmap_elem(&win);
                        if let Some(tl) = win.toplevel() {
                            tl.with_pending_state(|state| {
                                state
                                    .states
                                    .unset(xdg_toplevel::State::Maximized);
                                state
                                    .states
                                    .unset(xdg_toplevel::State::Fullscreen);
                                state
                                    .states
                                    .unset(xdg_toplevel::State::Activated);
                                state.size = None;
                            });
                        }
                        self.pending_windows.push(win);
                        self.dirty.store(true, Ordering::Release);
                        self.restore_focus();
                        self.sync_pointer_focus();
                        visual_changed = true;
                    } else {
                        let new_geom = win.geometry();
                        let new_bbox = win.bbox();
                        let moved = self.reclamp_window_placement(&win);
                        if moved || old_geom != new_geom || old_bbox != new_bbox
                        {
                            self.space.refresh();
                            self.sync_pointer_focus();
                            visual_changed = true;
                        }
                    }
                    // Frame callbacks are paced by the 60 Hz timer in `mod.rs`
                    // rather than fired immediately on commit, preventing CSS
                    // animations (GTK/Qt/Electron) from spinning at 600+ FPS
                    // and starving the toolkit's D-Bus/AT-SPI event loop.
                } else if let Some(idx) =
                    self.pending_windows.iter().position(|w| {
                        w.toplevel().is_some_and(|t| t.wl_surface() == surface)
                    })
                {
                    let win = self.pending_windows[idx].clone();
                    win.on_commit();
                    let geom = win.geometry();
                    if geom.size.w > 0 && geom.size.h > 0 {
                        let win = self.pending_windows.swap_remove(idx);
                        let loc = self.placement_for(&win);
                        self.space.map_element(win.clone(), loc, false);
                        self.space.refresh();
                        self.activate_window(&win);
                        self.sync_pointer_focus();
                        win.send_frame(
                            &self.output,
                            self.epoch.elapsed(),
                            Some(Duration::ZERO),
                            |_, _| Some(self.output.clone()),
                        );
                        visual_changed = true;
                    }
                }
            }
            Some(XDG_POPUP_ROLE) => {
                let initial_sent = with_states(surface, |states| {
                    states.data_map.get::<XdgPopupSurfaceData>().is_some_and(
                        |d| d.lock().unwrap().initial_configure_sent,
                    )
                });
                if !initial_sent
                    && let Some(PopupKind::Xdg(popup)) =
                        self.popups.find_popup(surface)
                {
                    let _ = popup.send_configure();
                    send_frames_surface_tree(
                        surface,
                        &self.output,
                        self.epoch.elapsed(),
                        Some(Duration::ZERO),
                        |_, _| Some(self.output.clone()),
                    );
                } else if removed_buffer {
                    let is_grabbed = self
                        .active_popup_grab
                        .as_ref()
                        .and_then(|g| g.current_grab())
                        .as_ref()
                        == Some(surface);
                    if is_grabbed
                        && let Some(grab) = self.active_popup_grab.as_mut()
                    {
                        let _ = grab.ungrab(PopupUngrabStrategy::Topmost);
                    } else if let Some(popup) = self.popups.find_popup(surface)
                        && let Ok(root) = find_popup_root_surface(&popup)
                    {
                        let _ = PopupManager::dismiss_popup(&root, &popup);
                    }
                    self.sync_popup_grabs();
                    self.sync_pointer_focus();
                    visual_changed = true;
                } else {
                    self.space.refresh();
                    self.sync_pointer_focus();
                    visual_changed = true;
                }
            }
            _ => {
                let root = Self::root_surface_for(surface);
                if root != *surface {
                    let unsync = !is_sync_subsurface(surface);
                    if let Some(win) = self.find_mapped_window(&root) {
                        let old_bbox = win.bbox();
                        let old_geom = win.geometry();
                        win.on_commit();
                        let new_bbox = win.bbox();
                        let new_geom = win.geometry();
                        let moved = self.reclamp_window_placement(&win);
                        if moved
                            || old_bbox != new_bbox
                            || old_geom != new_geom
                            || removed_buffer
                            || unsync
                        {
                            self.space.refresh();
                            self.sync_pointer_focus();
                            visual_changed = true;
                        }
                    } else if let Some(win) =
                        self.pending_windows.iter().find(|w| {
                            w.toplevel()
                                .is_some_and(|t| t.wl_surface() == &root)
                        })
                    {
                        win.on_commit();
                    } else if get_role(&root) == Some(XDG_POPUP_ROLE)
                        && (removed_buffer || unsync)
                    {
                        self.space.refresh();
                        self.sync_pointer_focus();
                        visual_changed = true;
                    }
                }
            }
        }

        if visual_changed {
            self.notify_visual();
        }
    }
}

impl XdgShellHandler for State {
    fn xdg_shell_state(&mut self) -> &mut XdgShellState {
        &mut self.xdg_shell_state
    }

    fn new_toplevel(&mut self, surface: ToplevelSurface) {
        self.next_window_id += 1;
        let id = self.next_window_id.to_string();
        self.window_ids.insert(surface.wl_surface().id(), id);
        self.pending_windows
            .push(Window::new_wayland_window(surface));
    }

    fn new_popup(
        &mut self,
        surface: PopupSurface,
        positioner: PositionerState,
    ) {
        let target = self.popup_constraint_target(&surface);
        surface.with_pending_state(|state| {
            state.geometry = positioner.get_unconstrained_geometry(target);
        });
        let _ = self.popups.track_popup(PopupKind::Xdg(surface));
        self.space.refresh();
    }

    fn reposition_request(
        &mut self,
        surface: PopupSurface,
        positioner: PositionerState,
        token: u32,
    ) {
        let target = self.popup_constraint_target(&surface);
        surface.with_pending_state(|state| {
            state.geometry = positioner.get_unconstrained_geometry(target);
        });
        surface.send_repositioned(token);
    }

    fn grab(
        &mut self,
        surface: PopupSurface,
        seat: WlSeat,
        serial: smithay::utils::Serial,
    ) {
        let Some(seat) = Seat::from_resource(&seat) else {
            return;
        };
        let kind = PopupKind::Xdg(surface);
        let Ok(root) = find_popup_root_surface(&kind) else {
            return;
        };
        self.dismiss_grab_if_other_root(&root);
        if let Ok(mut grab) = self.popups.grab_popup(root, kind, &seat, serial)
        {
            if let Some(kbd) = seat.get_keyboard()
                && kbd.is_grabbed()
                && !(kbd.has_grab(serial)
                    || kbd.has_grab(grab.previous_serial().unwrap_or(serial)))
            {
                grab.ungrab(PopupUngrabStrategy::All);
                return;
            }
            // Install pointer grab BEFORE keyboard grab so the previous
            // `PopupPointerGrab::unset()` cannot unset a same-serial nested
            // popup's newly installed `PopupKeyboardGrab`.
            if let Some(ptr) = seat.get_pointer() {
                ptr.set_grab(
                    self,
                    PopupPointerGrab::new(&grab),
                    serial,
                    Focus::Keep,
                );
            }
            if let Some(kbd) = seat.get_keyboard() {
                kbd.set_focus(self, grab.current_grab(), serial);
                kbd.set_grab(self, PopupKeyboardGrab::new(&grab), serial);
            }
            self.active_popup_grab = Some(grab);
        }
    }

    fn maximize_request(&mut self, surface: ToplevelSurface) {
        surface.with_pending_state(|state| {
            state.states.set(xdg_toplevel::State::Maximized);
            state.size = Some(self.output_size.into());
        });
        Self::send_pending_configure_if_initialized(&surface);
    }

    fn unmaximize_request(&mut self, surface: ToplevelSurface) {
        surface.with_pending_state(|state| {
            state.states.unset(xdg_toplevel::State::Maximized);
            state.size = None;
        });
        Self::send_pending_configure_if_initialized(&surface);
    }

    fn fullscreen_request(
        &mut self,
        surface: ToplevelSurface,
        _output: Option<WlOutput>,
    ) {
        surface.with_pending_state(|state| {
            state.states.set(xdg_toplevel::State::Fullscreen);
            state.size = Some(self.output_size.into());
        });
        Self::send_pending_configure_if_initialized(&surface);
    }

    fn unfullscreen_request(&mut self, surface: ToplevelSurface) {
        surface.with_pending_state(|state| {
            state.states.unset(xdg_toplevel::State::Fullscreen);
            state.size = None;
        });
        Self::send_pending_configure_if_initialized(&surface);
    }

    fn toplevel_destroyed(&mut self, surface: ToplevelSurface) {
        let wl = surface.wl_surface().clone();
        self.dismiss_popups_for_root(&wl);
        self.window_ids.remove(&wl.id());
        self.pending_windows
            .retain(|w| w.toplevel().is_none_or(|t| t.wl_surface() != &wl));
        if let Some(win) = self.find_mapped_window(&wl) {
            self.space.unmap_elem(&win);
        }
        if self.focused_surface.as_ref() == Some(&wl) {
            self.focused_surface = None;
        }
        self.dirty.store(true, Ordering::Release);
        self.restore_focus();
        self.sync_pointer_focus();
        self.notify_visual();
    }

    fn popup_destroyed(&mut self, surface: PopupSurface) {
        self.popup_ids.remove(&surface.wl_surface().id());
        self.dirty.store(true, Ordering::Release);
        self.sync_popup_grabs();
        self.sync_pointer_focus();
        self.notify_visual();
    }
}
