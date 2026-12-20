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
    delegate_compositor, delegate_data_device, delegate_fractional_scale,
    delegate_output, delegate_primary_selection, delegate_seat, delegate_shm,
    delegate_viewporter, delegate_xdg_decoration, delegate_xdg_shell,
    desktop::{PopupGrab, PopupManager, Space, Window},
    input::{
        Seat, SeatHandler, SeatState,
        keyboard::{KeyboardHandle, XkbConfig},
        pointer::PointerHandle,
    },
    output::{Mode as OutputMode, Output, PhysicalProperties, Subpixel},
    reexports::{
        wayland_protocols::xdg::decoration::zv1::server::zxdg_toplevel_decoration_v1::Mode as DecorationMode,
        wayland_server::{
            DisplayHandle, Resource,
            backend::{ClientData, ClientId, DisconnectReason, ObjectId},
            protocol::{wl_buffer::WlBuffer, wl_surface::WlSurface},
        },
    },
    utils::{Logical, Point, Transform},
    wayland::{
        buffer::BufferHandler,
        compositor::{CompositorClientState, CompositorState},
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
            ToplevelSurface, XdgShellState,
            decoration::{XdgDecorationHandler, XdgDecorationState},
        },
        shm::{ShmHandler, ShmState},
        viewporter::ViewporterState,
    },
};

use super::{
    preview::PreviewWindow,
    render::{CaptureResult, PixmanCapture},
};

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

pub(crate) struct State {
    pub(crate) display_handle: DisplayHandle,
    pub(crate) compositor_state: CompositorState,
    shm_state: ShmState,
    pub(crate) xdg_shell_state: XdgShellState,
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
    pub(crate) output: Output,
    pub(crate) space: Space<Window>,
    pub(crate) pending_windows: Vec<Window>,
    pub(crate) popups: PopupManager,
    capture: PixmanCapture,
    pub(crate) window_ids: HashMap<ObjectId, String>,
    pub(crate) next_window_id: u64,
    pub(crate) popup_ids: HashMap<ObjectId, String>,
    pub(crate) next_popup_id: u64,
    pub(crate) active_popup_grab: Option<PopupGrab<Self>>,
    pub(crate) focused_surface: Option<WlSurface>,
    pub(crate) pointer_loc: Point<f64, Logical>,
    pub(crate) extra_chars: Vec<char>,
    pub(crate) epoch: Instant,
    ts_offset_ms: u32,
    pub(crate) output_size: (i32, i32),
    visual: Arc<(Mutex<VisualState>, Condvar)>,
    pub(crate) dirty: Arc<AtomicBool>,
}

impl State {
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

        let mut seat = seat_state.new_wl_seat(&dh, "bombadil");
        let pointer = seat.add_pointer();
        let keyboard = seat
            .add_keyboard(XkbConfig::default(), 200, 25)
            .context("initialize Smithay XKB keyboard")?;

        let output = Output::new(
            "BOMBADIL-1".into(),
            PhysicalProperties {
                size: (0, 0).into(),
                subpixel: Subpixel::None,
                make: "Bombadil".into(),
                model: "Virtual".into(),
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
            output_size: (width as i32, height as i32),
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
}

impl BufferHandler for State {
    fn buffer_destroyed(&mut self, _buffer: &WlBuffer) {}
}

impl ShmHandler for State {
    fn shm_state(&self) -> &ShmState {
        &self.shm_state
    }
}

impl OutputHandler for State {}
impl FractionalScaleHandler for State {}

impl XdgDecorationHandler for State {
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

impl SeatHandler for State {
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

impl SelectionHandler for State {
    type SelectionUserData = ();
}

impl ClientDndGrabHandler for State {}
impl ServerDndGrabHandler for State {}

impl DataDeviceHandler for State {
    fn data_device_state(&self) -> &DataDeviceState {
        &self.data_device_state
    }
}

impl PrimarySelectionHandler for State {
    fn primary_selection_state(&self) -> &PrimarySelectionState {
        &self.primary_selection_state
    }
}

delegate_compositor!(State);
delegate_shm!(State);
delegate_xdg_shell!(State);
delegate_xdg_decoration!(State);
delegate_output!(State);
delegate_seat!(State);
delegate_data_device!(State);
delegate_primary_selection!(State);
delegate_viewporter!(State);
delegate_fractional_scale!(State);
