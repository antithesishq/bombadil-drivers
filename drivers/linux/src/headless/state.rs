use std::{
    collections::HashMap,
    sync::{Arc, Condvar, Mutex},
    time::{Duration, Instant},
};

use anyhow::{Context, Result, bail, ensure};
use jpeg_encoder::ColorType;
use smithay::{
    backend::{
        allocator::Fourcc,
        input::{Axis, AxisSource, ButtonState, KeyState},
        renderer::{
            Bind, ExportMem, Offscreen, damage::OutputDamageTracker,
            element::surface::WaylandSurfaceRenderElement,
            pixman::PixmanRenderer, utils::on_commit_buffer_handler,
        },
    },
    delegate_compositor, delegate_data_device, delegate_fractional_scale,
    delegate_output, delegate_primary_selection, delegate_seat, delegate_shm,
    delegate_viewporter, delegate_xdg_decoration, delegate_xdg_shell,
    desktop::{
        PopupKeyboardGrab, PopupKind, PopupManager, PopupPointerGrab,
        PopupUngrabStrategy, Space, Window, WindowSurfaceType,
        find_popup_root_surface,
        space::{SpaceElement, render_output},
    },
    input::{
        Seat, SeatHandler, SeatState,
        keyboard::{FilterResult, KeyboardHandle, Keycode, XkbConfig},
        pointer::{AxisFrame, ButtonEvent, Focus, MotionEvent, PointerHandle},
    },
    output::{Mode as OutputMode, Output, PhysicalProperties, Subpixel},
    reexports::{
        pixman,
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
    utils::{
        IsAlive, Logical, Point, Rectangle, SERIAL_COUNTER, Size, Transform,
    },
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

use crate::{
    compositor::Monitor,
    input::{
        ALTGR_KEYCODE, MAX_EXTRA_CHARS, ascii_to_evdev, build_xkb_keymap,
        extra_slot_to_evdev,
    },
    model::{Key, MouseButton, WindowInfo},
    screenshot::{ScreenshotBlob, encode_jpeg, frame_hash},
};

#[derive(Default)]
pub(crate) struct ClientState {
    pub(crate) compositor_state: CompositorClientState,
}

impl ClientData for ClientState {
    fn initialized(&self, _client_id: ClientId) {}
    fn disconnected(&self, _client_id: ClientId, _reason: DisconnectReason) {}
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
    pointer: PointerHandle<Self>,
    keyboard: KeyboardHandle<Self>,
    output: Output,
    space: Space<Window>,
    pending_windows: Vec<Window>,
    popups: PopupManager,
    renderer: PixmanRenderer,
    offscreen: Option<pixman::Image<'static, 'static>>,
    damage_tracker: OutputDamageTracker,
    window_ids: HashMap<ObjectId, String>,
    next_window_id: u64,
    focused_surface: Option<WlSurface>,
    pointer_loc: Point<f64, Logical>,
    extra_chars: Vec<char>,
    epoch: Instant,
    monitor: Monitor,
    screenshots_enabled: bool,
    screenshot_quality: u8,
    last_shot_hash: Option<u64>,
    last_shot_blob: Option<ScreenshotBlob>,
    visual: Arc<(Mutex<VisualState>, Condvar)>,
}

impl HeadlessState {
    pub(crate) fn new(
        dh: DisplayHandle,
        width: u32,
        height: u32,
        screenshots_enabled: bool,
        screenshot_quality: u8,
        visual: Arc<(Mutex<VisualState>, Condvar)>,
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

        let renderer = PixmanRenderer::new()
            .map_err(|e| anyhow::anyhow!("PixmanRenderer::new failed: {e}"))?;
        let damage_tracker = OutputDamageTracker::from_output(&output);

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
            renderer,
            offscreen: None,
            damage_tracker,
            window_ids: HashMap::new(),
            next_window_id: 0,
            focused_surface: None,
            pointer_loc: (0.0, 0.0).into(),
            extra_chars: Vec::new(),
            epoch: Instant::now(),
            monitor,
            screenshots_enabled,
            screenshot_quality,
            last_shot_hash: None,
            last_shot_blob: None,
            visual,
        };
        this.upload_keymap(&[])?;
        Ok(this)
    }

    fn ts(&self) -> u32 {
        self.epoch.elapsed().as_millis() as u32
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
            let focused = self.focused_surface.as_ref() == Some(surf);
            out.push(WindowInfo {
                id: id.clone(),
                pid,
                title,
                mapped: true,
                focused,
                bounds: [loc.x, loc.y, geom.size.w, geom.size.h],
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

    fn activate_window(&mut self, win: &Window) {
        let Some(toplevel) = win.toplevel() else {
            return;
        };
        let target_surf = toplevel.wl_surface().clone();
        self.space.raise_element(win, true);

        // Update Activated xdg_toplevel state across all mapped windows.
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

    fn surface_under(
        &self,
        point: Point<f64, Logical>,
    ) -> Option<(WlSurface, Point<f64, Logical>)> {
        // Check popups first (topmost window's popups first).
        for win in self.space.elements().rev() {
            let Some(toplevel) = win.toplevel() else {
                continue;
            };
            let Some(win_loc) = self.space.element_location(win) else {
                continue;
            };
            let popups: Vec<_> =
                PopupManager::popups_for_surface(toplevel.wl_surface())
                    .collect();
            for (popup, popup_offset) in popups.into_iter().rev() {
                let geom = popup.geometry();
                let origin = win_loc + popup_offset - geom.loc;
                let rect = Rectangle::new(win_loc + popup_offset, geom.size);
                if rect.to_f64().contains(point) {
                    let rel = point - origin.to_f64();
                    if let Some((surf, sub_loc)) =
                        smithay::desktop::utils::under_from_surface_tree(
                            popup.wl_surface(),
                            rel,
                            (0, 0),
                            WindowSurfaceType::ALL,
                        )
                    {
                        return Some((surf, (origin + sub_loc).to_f64()));
                    }
                    return Some((popup.wl_surface().clone(), origin.to_f64()));
                }
            }
        }
        // Then check regular windows + subsurfaces in Space.
        let (win, win_loc) = self.space.element_under(point)?;
        let rel = point - win_loc.to_f64();
        let (surf, sub_loc) = win.surface_under(rel, WindowSurfaceType::ALL)?;
        Some((surf, (win_loc + sub_loc).to_f64()))
    }

    fn move_pointer(&mut self, x: i64, y: i64) -> Result<()> {
        let (w, h) = (
            i64::from(self.monitor.width),
            i64::from(self.monitor.height),
        );
        ensure!(
            w > 0 && h > 0 && x >= 0 && y >= 0 && x < w && y < h,
            "coords out of bounds"
        );
        let loc: Point<f64, Logical> = (x as f64, y as f64).into();
        self.pointer_loc = loc;
        let under = self.surface_under(loc);
        let serial = SERIAL_COUNTER.next_serial();
        let time = self.ts();
        let ptr = self.pointer.clone();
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
        Ok(())
    }

    pub(crate) fn hover(&mut self, x: i64, y: i64) -> Result<()> {
        self.move_pointer(x, y)
    }

    pub(crate) fn click(
        &mut self,
        x: i64,
        y: i64,
        btn: MouseButton,
        dbl: bool,
    ) -> Result<()> {
        self.move_pointer(x, y)?;
        let code = btn as u32;
        let count = if dbl { 2 } else { 1 };
        let ptr = self.pointer.clone();
        for i in 0..count {
            if i > 0 {
                let _ = self.display_handle.flush_clients();
                std::thread::sleep(Duration::from_millis(5));
            }
            // If clicking a non-focused toplevel (and no active popup grab), focus it.
            if !ptr.is_grabbed()
                && let Some((win, _)) =
                    self.space.element_under(self.pointer_loc)
            {
                let win = win.clone();
                if win.toplevel().map(|t| t.wl_surface())
                    != self.focused_surface.as_ref()
                {
                    self.activate_window(&win);
                }
            }
            let serial_down = SERIAL_COUNTER.next_serial();
            ptr.button(
                self,
                &ButtonEvent {
                    serial: serial_down,
                    time: self.ts(),
                    button: code,
                    state: ButtonState::Pressed,
                },
            );
            ptr.frame(self);
            let serial_up = SERIAL_COUNTER.next_serial();
            ptr.button(
                self,
                &ButtonEvent {
                    serial: serial_up,
                    time: self.ts(),
                    button: code,
                    state: ButtonState::Released,
                },
            );
            ptr.frame(self);
        }
        Ok(())
    }

    pub(crate) fn scroll(
        &mut self,
        x: i64,
        y: i64,
        dx: f64,
        dy: f64,
    ) -> Result<()> {
        self.move_pointer(x, y)?;
        let steps = |d: f64| -> i32 {
            let s = (d / 15.0).round() as i32;
            if s != 0 {
                s
            } else if d > 0.0 {
                1
            } else {
                -1
            }
        };
        let mut frame = AxisFrame::new(self.ts()).source(AxisSource::Wheel);
        if dy.abs() > f64::EPSILON {
            frame = frame
                .value(Axis::Vertical, dy)
                .v120(Axis::Vertical, steps(dy) * 120);
        }
        if dx.abs() > f64::EPSILON {
            frame = frame
                .value(Axis::Horizontal, dx)
                .v120(Axis::Horizontal, steps(dx) * 120);
        }
        let ptr = self.pointer.clone();
        ptr.axis(self, frame);
        ptr.frame(self);
        Ok(())
    }

    fn upload_keymap(&mut self, extra: &[char]) -> Result<()> {
        let km = build_xkb_keymap(extra);
        let kbd = self.keyboard.clone();
        kbd.set_keymap_from_string(self, km)
            .map_err(|e| anyhow::anyhow!("set_keymap_from_string: {e:?}"))?;
        self.extra_chars = extra.to_vec();
        Ok(())
    }

    fn send_key(&mut self, evdev: u32, pressed: bool) {
        let state = if pressed {
            KeyState::Pressed
        } else {
            KeyState::Released
        };
        let serial = SERIAL_COUNTER.next_serial();
        let time = self.ts();
        let kbd = self.keyboard.clone();
        kbd.input::<(), _>(
            self,
            Keycode::new(evdev + 8),
            state,
            serial,
            time,
            |_, _, _| FilterResult::Forward,
        );
    }

    fn emit_chord(&mut self, keys: &[Key]) {
        for &k in keys {
            self.send_key(u32::from(k.code()), true);
        }
        for &k in keys.iter().rev() {
            self.send_key(u32::from(k.code()), false);
        }
    }

    fn encode_text(&mut self, text: &str) -> Result<Vec<(u32, bool, bool)>> {
        let mut extra = Vec::new();
        for c in text.chars() {
            if !c.is_ascii() {
                ensure!(!c.is_control(), "unsupported control char");
                if !extra.contains(&c) {
                    ensure!(
                        extra.len() < MAX_EXTRA_CHARS,
                        "too many distinct non-ASCII chars"
                    );
                    extra.push(c);
                }
            }
        }
        if !extra.is_empty() && extra != self.extra_chars {
            self.upload_keymap(&extra)?;
        }
        let mut seq = Vec::with_capacity(text.len());
        for c in text.chars() {
            if c.is_ascii() {
                let (code, shift) = ascii_to_evdev(c as u8)?;
                seq.push((code, shift, false));
            } else {
                let idx = extra.iter().position(|&x| x == c).unwrap();
                let (code, shift) = extra_slot_to_evdev(idx)?;
                seq.push((code, shift, true));
            }
        }
        Ok(seq)
    }

    fn emit_seq(&mut self, seq: &[(u32, bool, bool)]) {
        let (mut shifted, mut altgr) = (false, false);
        for &(c, need_shift, need_altgr) in seq {
            if need_altgr != altgr {
                self.send_key(ALTGR_KEYCODE, need_altgr);
                altgr = need_altgr;
            }
            if need_shift != shifted {
                self.send_key(42, need_shift);
                shifted = need_shift;
            }
            self.send_key(c, true);
            self.send_key(c, false);
        }
        if shifted {
            self.send_key(42, false);
        }
        if altgr {
            self.send_key(ALTGR_KEYCODE, false);
        }
    }

    pub(crate) fn press_chord(&mut self, keys: &[Key]) -> Result<()> {
        self.emit_chord(keys);
        Ok(())
    }

    pub(crate) fn type_text(&mut self, text: &str) -> Result<()> {
        let seq = self.encode_text(text)?;
        self.emit_seq(&seq);
        Ok(())
    }

    pub(crate) fn replace_text(&mut self, text: &str) -> Result<()> {
        let seq = self.encode_text(text)?;
        self.emit_chord(&[Key::Ctrl, Key::A]);
        if seq.is_empty() {
            self.emit_chord(&[Key::Backspace]);
        } else {
            self.emit_seq(&seq);
        }
        Ok(())
    }

    pub(crate) fn capture_screenshot(
        &mut self,
    ) -> Result<Option<ScreenshotBlob>> {
        if !self.screenshots_enabled {
            return Ok(None);
        }
        self.prune_dead();
        let w = self.monitor.width as u32;
        let h = self.monitor.height as u32;
        let size: Size<i32, _> =
            (self.monitor.width, self.monitor.height).into();
        if self.offscreen.is_none() {
            let img = self
                .renderer
                .create_buffer(Fourcc::Abgr8888, size)
                .map_err(|e| anyhow::anyhow!("pixman create_buffer: {e}"))?;
            self.offscreen = Some(img);
        }
        let img = self.offscreen.as_mut().unwrap();
        let mut fb = self
            .renderer
            .bind(img)
            .map_err(|e| anyhow::anyhow!("pixman bind: {e}"))?;
        let empty: [WaylandSurfaceRenderElement<PixmanRenderer>; 0] = [];
        render_output(
            &self.output,
            &mut self.renderer,
            &mut fb,
            1.0,
            0,
            [&self.space],
            &empty,
            &mut self.damage_tracker,
            [0.12, 0.12, 0.12, 1.0],
        )
        .map_err(|e| anyhow::anyhow!("pixman render_output: {e}"))?;

        let region = Rectangle::from_size(size);
        let mapping = self
            .renderer
            .copy_framebuffer(&fb, region, Fourcc::Abgr8888)
            .map_err(|e| anyhow::anyhow!("pixman copy_framebuffer: {e}"))?;
        let raw = self
            .renderer
            .map_texture(&mapping)
            .map_err(|e| anyhow::anyhow!("pixman map_texture: {e}"))?;

        let expected = (w as usize) * (h as usize) * 4;
        if raw.len() < expected {
            bail!(
                "short pixman framebuffer: got {} bytes, expected {}",
                raw.len(),
                expected
            );
        }
        let pixels = &raw[..expected];
        let hash = frame_hash(pixels, w, h);
        if self.last_shot_hash == Some(hash)
            && let Some(cached) = &self.last_shot_blob
        {
            return Ok(Some(cached.clone()));
        }
        let blob = encode_jpeg(
            pixels,
            w,
            h,
            ColorType::Rgba,
            self.screenshot_quality,
        )?;
        self.last_shot_hash = Some(hash);
        self.last_shot_blob = Some(blob.clone());
        Ok(Some(blob))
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
            return (0, 0).into();
        }
        let x = ((self.monitor.width - geom.size.w) / 2).max(0);
        let y = ((self.monitor.height - geom.size.h) / 2).max(0);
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

                // Update mapped window or promote pending window once it has a buffer.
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
                        self.restore_focus();
                    } else {
                        win.send_frame(
                            &self.output,
                            self.epoch.elapsed(),
                            Some(Duration::ZERO),
                            |_, _| Some(self.output.clone()),
                        );
                    }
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
        let win = Window::new_wayland_window(surface);
        self.pending_windows.push(win);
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
        self.restore_focus();
        self.notify_visual();
    }

    fn popup_destroyed(&mut self, _surface: PopupSurface) {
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
