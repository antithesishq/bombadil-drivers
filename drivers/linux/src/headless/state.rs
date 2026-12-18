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
    backend::renderer::utils::on_commit_buffer_handler,
    delegate_compositor, delegate_data_device, delegate_fractional_scale,
    delegate_output, delegate_primary_selection, delegate_seat, delegate_shm,
    delegate_viewporter, delegate_xdg_decoration, delegate_xdg_shell,
    desktop::{
        PopupKeyboardGrab, PopupKind, PopupManager, PopupPointerGrab,
        PopupUngrabStrategy, Space, Window, find_popup_root_surface,
        space::SpaceElement,
    },
    input::{
        Seat, SeatHandler, SeatState,
        keyboard::{KeyboardHandle, XkbConfig},
        pointer::{Focus, PointerHandle},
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
            CompositorState, SurfaceAttributes, get_role, with_states,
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

use super::render::{CaptureResult, PixmanCapture};
use crate::{compositor::Monitor, model::WindowInfo};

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
    pub(crate) focused_surface: Option<WlSurface>,
    pub(crate) pointer_loc: Point<f64, Logical>,
    pub(crate) extra_chars: Vec<char>,
    epoch: Instant,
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
            focused_surface: None,
            pointer_loc: (0.0, 0.0).into(),
            extra_chars: Vec::new(),
            epoch: Instant::now(),
            monitor,
            visual,
            dirty,
        };
        this.upload_keymap(&[])?;
        Ok(this)
    }

    pub(crate) fn ts(&self) -> u32 {
        self.epoch.elapsed().as_millis() as u32
    }

    fn current_visual_seq(&self) -> u64 {
        self.visual.0.lock().unwrap_or_else(|e| e.into_inner()).seq
    }

    fn notify_visual(&self) {
        let (mu, cv) = &*self.visual;
        let mut g = mu.lock().unwrap_or_else(|e| e.into_inner());
        g.seq = g.seq.wrapping_add(1);
        cv.notify_all();
    }

    pub(crate) fn send_all_frames(&mut self) {
        let elapsed = self.epoch.elapsed();
        for w in self.space.elements() {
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

    pub(crate) fn refresh_and_windows(&mut self) -> Vec<WindowInfo> {
        self.prune_dead();
        let mut out = Vec::new();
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
                    .map(|d| {
                        let g = d.lock().unwrap();
                        g.title
                            .clone()
                            .filter(|t| !t.is_empty())
                            .or_else(|| g.app_id.clone())
                            .unwrap_or_default()
                    })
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

    pub(crate) fn activate_window(&mut self, win: &Window) {
        let Some(toplevel) = win.toplevel() else {
            return;
        };
        let target_surf = toplevel.wl_surface().clone();
        self.space.raise_element(win, true);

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
                    tl.send_pending_configure();
                }
            }
        }

        let serial = SERIAL_COUNTER.next_serial();
        self.focused_surface = Some(target_surf.clone());
        let kbd = self.keyboard.clone();
        kbd.set_focus(self, Some(target_surf), serial);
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

    fn prune_dead(&mut self) {
        if !self.dirty.swap(false, Ordering::AcqRel) {
            return;
        }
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
        if self.focused_surface.as_ref().is_some_and(|s| !s.is_alive()) {
            self.focused_surface = None;
        }
        self.restore_focus();
    }

    fn initial_toplevel_configure(&self, toplevel: &ToplevelSurface) {
        let is_primary = toplevel.parent().is_none()
            && self.space.elements().next().is_none();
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
        if is_primary {
            return (geom.loc.x.max(0), geom.loc.y.max(0)).into();
        }
        // Keep `loc - geom.loc >= (0, 0)` so CSD shadow margins stay on-screen.
        let x = ((self.monitor.width - geom.size.w) / 2).max(geom.loc.x.max(0));
        let y =
            ((self.monitor.height - geom.size.h) / 2).max(geom.loc.y.max(0));
        (x, y).into()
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

    fn commit(&mut self, surface: &WlSurface) {
        let (has_buffer, removed_buffer) = with_states(surface, |states| {
            let mut guard = states.cached_state.get::<SurfaceAttributes>();
            let cur = guard.current();
            (
                matches!(cur.buffer, Some(BufferAssignment::NewBuffer(_))),
                matches!(cur.buffer, Some(BufferAssignment::Removed)),
            )
        });

        on_commit_buffer_handler::<Self>(surface);
        self.popups.commit(surface);

        match get_role(surface) {
            Some(XDG_TOPLEVEL_ROLE) => {
                let initial_sent = with_states(surface, |states| {
                    states.data_map.get::<XdgToplevelSurfaceData>().is_some_and(
                        |d| d.lock().unwrap().initial_configure_sent,
                    )
                });
                if !initial_sent {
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
                    win.on_commit();
                    if removed_buffer {
                        self.space.unmap_elem(&win);
                        self.pending_windows.push(win);
                        self.dirty.store(true, Ordering::Release);
                        self.restore_focus();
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
                        self.space.map_element(win.clone(), loc, true);
                        win.output_enter(
                            &self.output,
                            Rectangle::from_size(
                                (self.monitor.width, self.monitor.height)
                                    .into(),
                            ),
                        );
                        self.activate_window(&win);
                        win.send_frame(
                            &self.output,
                            self.epoch.elapsed(),
                            Some(Duration::ZERO),
                            |_, _| Some(self.output.clone()),
                        );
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
                }
            }
            _ => {}
        }

        if has_buffer {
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
        let mut target = Rectangle::from_size(
            (self.monitor.width, self.monitor.height).into(),
        );
        if let Some(parent) = surface.get_parent_surface()
            && let Some(win) = self.space.elements().find(|w| {
                w.toplevel().is_some_and(|t| t.wl_surface() == &parent)
            })
            && let Some(loc) = self.space.element_location(win)
        {
            target.loc -= loc;
        }
        surface.with_pending_state(|state| {
            state.geometry = positioner.get_unconstrained_geometry(target);
        });
        let _ = self.popups.track_popup(PopupKind::Xdg(surface));
    }

    fn reposition_request(
        &mut self,
        surface: PopupSurface,
        positioner: PositionerState,
        token: u32,
    ) {
        let target = Rectangle::from_size(
            (self.monitor.width, self.monitor.height).into(),
        );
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
        if let Ok(mut grab) = self.popups.grab_popup(root, kind, &seat, serial)
        {
            if let Some(kbd) = seat.get_keyboard() {
                if kbd.is_grabbed()
                    && !(kbd.has_grab(serial)
                        || kbd
                            .has_grab(grab.previous_serial().unwrap_or(serial)))
                {
                    grab.ungrab(PopupUngrabStrategy::All);
                    return;
                }
                kbd.set_focus(self, grab.current_grab(), serial);
                kbd.set_grab(self, PopupKeyboardGrab::new(&grab), serial);
            }
            if let Some(ptr) = seat.get_pointer() {
                ptr.set_grab(
                    self,
                    PopupPointerGrab::new(&grab),
                    serial,
                    Focus::Keep,
                );
            }
        }
    }

    fn maximize_request(&mut self, surface: ToplevelSurface) {
        surface.with_pending_state(|state| {
            state.states.set(xdg_toplevel::State::Maximized);
            state.size = Some((self.monitor.width, self.monitor.height).into());
        });
        surface.send_pending_configure();
    }

    fn unmaximize_request(&mut self, surface: ToplevelSurface) {
        surface.with_pending_state(|state| {
            state.states.unset(xdg_toplevel::State::Maximized);
            state.size = None;
        });
        surface.send_pending_configure();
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
        surface.send_pending_configure();
    }

    fn unfullscreen_request(&mut self, surface: ToplevelSurface) {
        surface.with_pending_state(|state| {
            state.states.unset(xdg_toplevel::State::Fullscreen);
            state.size = None;
        });
        surface.send_pending_configure();
    }

    fn toplevel_destroyed(&mut self, surface: ToplevelSurface) {
        let wl = surface.wl_surface();
        self.window_ids.remove(&wl.id());
        self.pending_windows
            .retain(|w| w.toplevel().is_none_or(|t| t.wl_surface() != wl));
        let unmap = self
            .space
            .elements()
            .find(|w| w.toplevel().is_some_and(|t| t.wl_surface() == wl))
            .cloned();
        if let Some(win) = unmap {
            self.space.unmap_elem(&win);
        }
        if self.focused_surface.as_ref() == Some(wl) {
            self.focused_surface = None;
        }
        self.dirty.store(true, Ordering::Release);
        self.restore_focus();
        self.notify_visual();
    }

    fn popup_destroyed(&mut self, _surface: PopupSurface) {
        self.dirty.store(true, Ordering::Release);
        self.popups.cleanup();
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
        toplevel.send_pending_configure();
    }

    fn unset_mode(&mut self, toplevel: ToplevelSurface) {
        toplevel.with_pending_state(|state| {
            state.decoration_mode = Some(DecorationMode::ServerSide);
        });
        toplevel.send_pending_configure();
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
