use std::{
    collections::HashMap,
    sync::{
        Arc, Condvar, Mutex,
        atomic::{AtomicBool, Ordering},
    },
    time::{Duration, Instant},
};

use anyhow::{Context, Result};
use smithay::{
    backend::renderer::utils::{
        RendererSurfaceStateUserData, on_commit_buffer_handler,
    },
    delegate_compositor, delegate_data_device, delegate_fractional_scale,
    delegate_output, delegate_primary_selection, delegate_seat, delegate_shm,
    delegate_viewporter, delegate_xdg_decoration, delegate_xdg_shell,
    desktop::{
        PopupGrab, PopupKeyboardGrab, PopupKind, PopupManager,
        PopupPointerGrab, PopupUngrabStrategy, Space, Window,
        find_popup_root_surface,
        utils::{bbox_from_surface_tree, send_frames_surface_tree},
    },
    input::{
        Seat, SeatHandler, SeatState,
        keyboard::{KeyboardHandle, XkbConfig},
        pointer::{Focus, MotionEvent, PointerHandle},
    },
    output::{Mode as OutputMode, Output, PhysicalProperties, Subpixel},
    reexports::{
        wayland_protocols::xdg::{
            decoration::zv1::server::zxdg_toplevel_decoration_v1::Mode as DecorationMode,
            shell::server::xdg_toplevel,
        },
        wayland_server::{
            Client, DisplayHandle, Resource,
            backend::{ClientData, ClientId, DisconnectReason, ObjectId},
            protocol::{
                wl_buffer::WlBuffer, wl_output::WlOutput, wl_seat::WlSeat,
                wl_surface::WlSurface,
            },
        },
    },
    utils::{IsAlive, Logical, Point, Rectangle, SERIAL_COUNTER, Transform},
    wayland::{
        buffer::BufferHandler,
        compositor::{
            BufferAssignment, CompositorClientState, CompositorHandler,
            CompositorState, SurfaceAttributes, TraversalAction, get_parent,
            get_role, is_sync_subsurface, with_states,
            with_surface_tree_upward,
        },
        fractional_scale::{
            FractionalScaleHandler, FractionalScaleManagerState,
        },
        output::{OutputHandler, OutputManagerState},
        selection::{
            SelectionHandler,
            data_device::{
                ClientDndGrabHandler, DataDeviceHandler, DataDeviceState,
                ServerDndGrabHandler, set_data_device_focus,
            },
            primary_selection::{
                PrimarySelectionHandler, PrimarySelectionState,
                set_primary_focus,
            },
        },
        shell::xdg::{
            PopupSurface, PositionerState, ToplevelSurface, XDG_POPUP_ROLE,
            XDG_TOPLEVEL_ROLE, XdgPopupSurfaceData, XdgShellHandler,
            XdgShellState, XdgToplevelSurfaceData,
            decoration::{XdgDecorationHandler, XdgDecorationState},
        },
        shm::{ShmHandler, ShmState},
        viewporter::ViewporterState,
    },
};

use super::{
    Monitor,
    preview::PreviewWindow,
    render::{CaptureResult, PixmanCapture},
};
use crate::model::WindowInfo;

pub(crate) struct ClientState {
    pub(crate) compositor_state: CompositorClientState,
    pub(crate) dirty: Arc<AtomicBool>,
}

impl ClientState {
    pub(crate) fn new(dirty: Arc<AtomicBool>) -> Self {
        Self {
            compositor_state: CompositorClientState::default(),
            dirty,
        }
    }
}

impl ClientData for ClientState {
    fn initialized(&self, _client_id: ClientId) {}
    fn disconnected(&self, _client_id: ClientId, _reason: DisconnectReason) {
        self.dirty.store(true, Ordering::Release);
    }
}

pub(crate) struct VisualState {
    pub(crate) seq: u64,
    pub(crate) alive: bool,
}

pub(crate) struct HeadlessState {
    pub(crate) display_handle: DisplayHandle,
    compositor_state: CompositorState,
    shm_state: ShmState,
    xdg_shell_state: XdgShellState,
    _xdg_decoration_state: XdgDecorationState,
    _output_manager_state: OutputManagerState,
    seat_state: SeatState<Self>,
    data_device_state: DataDeviceState,
    primary_selection_state: PrimarySelectionState,
    _viewporter_state: ViewporterState,
    _fractional_scale_manager_state: FractionalScaleManagerState,
    _seat: Seat<Self>,
    pub(crate) pointer: PointerHandle<Self>,
    pub(crate) keyboard: KeyboardHandle<Self>,
    output: Output,
    pub(crate) space: Space<Window>,
    pending_windows: Vec<Window>,
    popups: PopupManager,
    capture: PixmanCapture,
    window_ids: HashMap<ObjectId, String>,
    next_window_id: u64,
    popup_ids: HashMap<ObjectId, String>,
    next_popup_id: u64,
    pub(crate) active_popup_grab: Option<PopupGrab<Self>>,
    pub(crate) focused_surface: Option<WlSurface>,
    pub(crate) pointer_loc: Point<f64, Logical>,
    pub(crate) extra_chars: Vec<char>,
    epoch: Instant,
    pub(crate) ts_offset_ms: u32,
    pub(crate) monitor: Monitor,
    visual: Arc<(Mutex<VisualState>, Condvar)>,
    dirty: Arc<AtomicBool>,
}

impl HeadlessState {
    pub(crate) fn new(
        dh: DisplayHandle,
        width: u32,
        height: u32,
        screenshots_enabled: bool,
        screenshot_quality: u8,
        visual: Arc<(Mutex<VisualState>, Condvar)>,
        dirty: Arc<AtomicBool>,
    ) -> Result<Self> {
        let compositor_state = CompositorState::new::<Self>(&dh);
        let shm_state = ShmState::new::<Self>(&dh, vec![]);
        let xdg_shell_state = XdgShellState::new::<Self>(&dh);
        let xdg_decoration_state = XdgDecorationState::new::<Self>(&dh);
        let output_manager_state =
            OutputManagerState::new_with_xdg_output::<Self>(&dh);
        let mut seat_state = SeatState::new();
        let data_device_state = DataDeviceState::new::<Self>(&dh);
        let primary_selection_state = PrimarySelectionState::new::<Self>(&dh);
        let viewporter_state = ViewporterState::new::<Self>(&dh);
        let fractional_scale_manager_state =
            FractionalScaleManagerState::new::<Self>(&dh);

        let mut seat = seat_state.new_wl_seat(&dh, "bombadil-headless");
        let pointer = seat.add_pointer();
        let keyboard = seat
            .add_keyboard(XkbConfig::default(), 200, 25)
            .context("initialize Smithay XKB keyboard")?;

        let output = Output::new(
            "HEADLESS-1".into(),
            PhysicalProperties {
                size: (0, 0).into(),
                subpixel: Subpixel::None,
                make: "Bombadil".into(),
                model: "Headless".into(),
            },
        );
        let mode = OutputMode {
            size: (width as i32, height as i32).into(),
            refresh: 60_000,
        };
        output.change_current_state(
            Some(mode),
            Some(Transform::Normal),
            Some(smithay::output::Scale::Integer(1)),
            Some((0, 0).into()),
        );
        output.set_preferred(mode);
        let _output_global = output.create_global::<Self>(&dh);

        let mut space = Space::default();
        space.map_output(&output, (0, 0));

        let capture = PixmanCapture::new(
            &output,
            width,
            height,
            screenshots_enabled,
            screenshot_quality,
        )?;

        let monitor = Monitor {
            x: 0,
            y: 0,
            scale: 1.0,
            transform: 0,
            width: width as i32,
            height: height as i32,
        };

        let mut this = Self {
            display_handle: dh,
            compositor_state,
            shm_state,
            xdg_shell_state,
            _xdg_decoration_state: xdg_decoration_state,
            _output_manager_state: output_manager_state,
            seat_state,
            data_device_state,
            primary_selection_state,
            _viewporter_state: viewporter_state,
            _fractional_scale_manager_state: fractional_scale_manager_state,
            _seat: seat,
            pointer,
            keyboard,
            output,
            space,
            pending_windows: Vec::new(),
            popups: PopupManager::default(),
            capture,
            window_ids: HashMap::new(),
            next_window_id: 0,
            popup_ids: HashMap::new(),
            next_popup_id: 0,
            active_popup_grab: None,
            focused_surface: None,
            pointer_loc: (0.0, 0.0).into(),
            extra_chars: Vec::new(),
            epoch: Instant::now(),
            ts_offset_ms: 0,
            monitor,
            visual,
            dirty,
        };
        this.upload_keymap(&[])?;
        Ok(this)
    }

    pub(crate) fn ts(&self) -> u32 {
        (self.epoch.elapsed().as_millis() as u32)
            .wrapping_add(self.ts_offset_ms)
    }

    pub(crate) fn advance_ts(&mut self, delta_ms: u32) {
        self.ts_offset_ms = self.ts_offset_ms.wrapping_add(delta_ms);
    }

    fn current_visual_seq(&self) -> u64 {
        self.visual.0.lock().unwrap_or_else(|e| e.into_inner()).seq
    }

    pub(crate) fn notify_visual(&self) {
        let (mu, cv) = &*self.visual;
        let mut g = mu.lock().unwrap_or_else(|e| e.into_inner());
        g.seq = g.seq.wrapping_add(1);
        cv.notify_all();
    }

    pub(crate) fn send_all_frames(&mut self) {
        let elapsed = self.epoch.elapsed();
        for w in self.space.elements().chain(self.pending_windows.iter()) {
            w.send_frame(
                &self.output,
                elapsed,
                Some(Duration::ZERO),
                |_, _| Some(self.output.clone()),
            );
        }
    }

    pub(crate) fn monitor(&self) -> Monitor {
        self.monitor
    }

    pub(crate) fn capture_screenshot(
        &mut self,
    ) -> Result<(CaptureResult, u64)> {
        self.prune_dead();
        let seq = self.current_visual_seq();
        let res = self.capture.capture(&self.output, &self.space, seq)?;
        Ok((res, seq))
    }

    pub(crate) fn present_preview(
        &mut self,
        preview: &mut PreviewWindow,
    ) -> Result<()> {
        let seq = self.current_visual_seq();
        self.capture
            .present_preview(&self.output, &self.space, seq, preview)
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
        out: &mut Vec<(WlSurface, u32, [i32; 4], bool, bool)>,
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
                let spid = surf
                    .client()
                    .and_then(|c| c.get_credentials(dh).ok())
                    .map_or(fallback_pid, |cred| cred.pid as u32);
                out.push((
                    surf.clone(),
                    spid,
                    [origin.x, origin.y, sv.dst.w, sv.dst.h],
                    parent_focused,
                    true,
                ));
            },
            |_, _, _| true,
        );
    }

    fn surface_tree_contains(root: &WlSurface, target: &ObjectId) -> bool {
        let found = std::cell::Cell::new(false);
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

    fn grab_has_active_popup(grab: &PopupGrab<Self>) -> bool {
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
        let mut raw_popups: Vec<(WlSurface, u32, [i32; 4], bool, bool)> =
            Vec::new();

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

            // Expose mapped `wl_subsurface`s (e.g. GTK3 `GtkPopover` /
            // `GDK_WINDOW_SUBSURFACE`) as `popup-sub-*` in back-to-front order.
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
                raw_popups.push((
                    psurf.clone(),
                    ppid,
                    [origin.x, origin.y, pbbox.size.w, pbbox.size.h],
                    focused,
                    false,
                ));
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
            .and_then(|gs| raw_popups.iter().rposition(|(s, ..)| s == gs))
            .or_else(|| {
                raw_popups
                    .iter()
                    .rposition(|(_, _, _, parent_focused, _)| *parent_focused)
            })
            .or_else(|| raw_popups.len().checked_sub(1));

        for (idx, (psurf, ppid, bounds, _, is_subsurface)) in
            raw_popups.into_iter().enumerate()
        {
            let id = self.popup_id_for(&psurf, is_subsurface);
            out.push(WindowInfo {
                id,
                pid: ppid,
                title: String::new(),
                mapped: true,
                focused: focused_popup_idx == Some(idx),
                bounds,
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
        let mut depth = 0;
        while let Some(parent_surf) = cur {
            if &parent_surf == ancestor_surf {
                return true;
            }
            depth += 1;
            if depth > 16 {
                break;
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
        let other_root_grab =
            self.active_popup_grab.as_ref().is_some_and(|g| {
                g.keyboard_grab_start_data().focus.as_ref()
                    != Some(&target_surf)
            });
        if other_root_grab {
            self.dismiss_active_popup_grab();
        }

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

    fn restore_focus(&mut self) {
        if let Some(surf) = &self.focused_surface
            && self
                .space
                .elements()
                .any(|w| w.toplevel().is_some_and(|t| t.wl_surface() == surf))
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

    fn is_initial_configure_sent(surface: &WlSurface) -> bool {
        with_states(surface, |states| {
            states
                .data_map
                .get::<XdgToplevelSurfaceData>()
                .is_some_and(|d| d.lock().unwrap().initial_configure_sent)
        })
    }

    fn send_pending_configure_if_initialized(toplevel: &ToplevelSurface) {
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
        let max_x = (self.monitor.width - bbox.size.w).max(0) + min_x;
        let max_y = (self.monitor.height - bbox.size.h).max(0) + min_y;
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

    fn reclamp_window_placement(&mut self, win: &Window) -> bool {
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

    fn initial_toplevel_configure(&self, toplevel: &ToplevelSurface) {
        let has_other_configured = self.pending_windows.iter().any(|w| {
            w.toplevel().is_some_and(|t| {
                t.wl_surface() != toplevel.wl_surface()
                    && Self::is_initial_configure_sent(t.wl_surface())
            })
        });
        let is_primary = toplevel.parent().is_none()
            && self.space.elements().next().is_none()
            && !has_other_configured;
        toplevel.with_pending_state(|state| {
            state.states.set(xdg_toplevel::State::Activated);
            if is_primary {
                state.states.set(xdg_toplevel::State::Maximized);
                state.size =
                    Some((self.monitor.width, self.monitor.height).into());
            } else {
                state.bounds =
                    Some((self.monitor.width, self.monitor.height).into());
            }
        });
        toplevel.send_configure();
    }

    fn placement_for(&self, win: &Window) -> Point<i32, Logical> {
        let geom = win.geometry();
        let is_primary = win.toplevel().is_some_and(|t| t.parent().is_none())
            && self.space.elements().next().is_none();
        let raw: Point<i32, Logical> = if is_primary {
            (geom.loc.x.max(0), geom.loc.y.max(0)).into()
        } else {
            // Keep `loc - geom.loc >= (0, 0)` so CSD shadow margins stay on-screen.
            let x =
                ((self.monitor.width - geom.size.w) / 2).max(geom.loc.x.max(0));
            let y = ((self.monitor.height - geom.size.h) / 2)
                .max(geom.loc.y.max(0));
            (x, y).into()
        };
        self.clamp_window_loc(win, raw)
    }

    fn root_surface_for(surface: &WlSurface) -> WlSurface {
        let mut root = surface.clone();
        while let Some(parent) = get_parent(&root) {
            root = parent;
        }
        root
    }

    fn popup_constraint_target(
        &self,
        surface: &PopupSurface,
    ) -> Rectangle<i32, Logical> {
        let mut target = Rectangle::from_size(
            (self.monitor.width, self.monitor.height).into(),
        );
        let mut parent_offset = Point::<i32, Logical>::from((0, 0));
        let mut cur = surface.get_parent_surface();
        let mut depth = 0;
        while let Some(parent) = cur {
            depth += 1;
            if depth > 32 {
                break;
            }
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
                if let Some(win) = self.space.elements().find(|w| {
                    w.toplevel().is_some_and(|t| t.wl_surface() == &parent)
                }) && let Some(loc) = self.space.element_location(win)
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

impl BufferHandler for HeadlessState {
    fn buffer_destroyed(&mut self, _buffer: &WlBuffer) {}
}

impl ShmHandler for HeadlessState {
    fn shm_state(&self) -> &ShmState {
        &self.shm_state
    }
}

impl OutputHandler for HeadlessState {}
impl FractionalScaleHandler for HeadlessState {}

impl CompositorHandler for HeadlessState {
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

                let mapped_win = self
                    .space
                    .elements()
                    .find(|w| {
                        w.toplevel().is_some_and(|t| t.wl_surface() == surface)
                    })
                    .cloned();
                if let Some(win) = mapped_win {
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
                    let mapped_win = self
                        .space
                        .elements()
                        .find(|w| {
                            w.toplevel()
                                .is_some_and(|t| t.wl_surface() == &root)
                        })
                        .cloned();
                    if let Some(win) = mapped_win {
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

impl XdgShellHandler for HeadlessState {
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
        let other_root_grab =
            self.active_popup_grab.as_ref().is_some_and(|g| {
                g.keyboard_grab_start_data().focus.as_ref() != Some(&root)
            });
        if other_root_grab {
            self.dismiss_active_popup_grab();
        }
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
            state.size = Some((self.monitor.width, self.monitor.height).into());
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
            state.size = Some((self.monitor.width, self.monitor.height).into());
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
        let unmap = self
            .space
            .elements()
            .find(|w| w.toplevel().is_some_and(|t| t.wl_surface() == &wl))
            .cloned();
        if let Some(win) = unmap {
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

impl XdgDecorationHandler for HeadlessState {
    fn new_decoration(&mut self, toplevel: ToplevelSurface) {
        toplevel.with_pending_state(|state| {
            state.decoration_mode = Some(DecorationMode::ServerSide);
        });
    }

    fn request_mode(
        &mut self,
        toplevel: ToplevelSurface,
        _mode: DecorationMode,
    ) {
        toplevel.with_pending_state(|state| {
            state.decoration_mode = Some(DecorationMode::ServerSide);
        });
        Self::send_pending_configure_if_initialized(&toplevel);
    }

    fn unset_mode(&mut self, toplevel: ToplevelSurface) {
        toplevel.with_pending_state(|state| {
            state.decoration_mode = Some(DecorationMode::ServerSide);
        });
        Self::send_pending_configure_if_initialized(&toplevel);
    }
}

impl SeatHandler for HeadlessState {
    type KeyboardFocus = WlSurface;
    type PointerFocus = WlSurface;
    type TouchFocus = WlSurface;

    fn seat_state(&mut self) -> &mut SeatState<Self> {
        &mut self.seat_state
    }

    fn focus_changed(
        &mut self,
        seat: &Seat<Self>,
        focused: Option<&WlSurface>,
    ) {
        let client =
            focused.and_then(|s| self.display_handle.get_client(s.id()).ok());
        set_data_device_focus(&self.display_handle, seat, client.clone());
        set_primary_focus(&self.display_handle, seat, client);
    }
}

impl SelectionHandler for HeadlessState {
    type SelectionUserData = ();
}

impl ClientDndGrabHandler for HeadlessState {}
impl ServerDndGrabHandler for HeadlessState {}

impl DataDeviceHandler for HeadlessState {
    fn data_device_state(&self) -> &DataDeviceState {
        &self.data_device_state
    }
}

impl PrimarySelectionHandler for HeadlessState {
    fn primary_selection_state(&self) -> &PrimarySelectionState {
        &self.primary_selection_state
    }
}

delegate_compositor!(HeadlessState);
delegate_shm!(HeadlessState);
delegate_xdg_shell!(HeadlessState);
delegate_xdg_decoration!(HeadlessState);
delegate_output!(HeadlessState);
delegate_seat!(HeadlessState);
delegate_data_device!(HeadlessState);
delegate_primary_selection!(HeadlessState);
delegate_viewporter!(HeadlessState);
delegate_fractional_scale!(HeadlessState);
