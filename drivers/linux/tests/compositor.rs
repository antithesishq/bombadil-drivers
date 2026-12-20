use std::{
    fs::File,
    io::{Seek, SeekFrom, Write},
    os::fd::AsFd,
    os::unix::net::UnixStream,
    path::Path,
    thread,
    time::{Duration, Instant},
};

use bombadil_linux::{
    accessibility::Accessibility,
    compositor::{Compositor, CompositorConfig, parse_size},
    model::{Key, MouseButton},
};
use wayland_client::{
    Connection, Dispatch, EventQueue, Proxy, QueueHandle,
    backend::ObjectId,
    protocol::{
        wl_buffer::WlBuffer,
        wl_compositor::WlCompositor,
        wl_keyboard::{self, WlKeyboard},
        wl_pointer::{self, WlPointer},
        wl_registry::{self, WlRegistry},
        wl_seat::{self, WlSeat},
        wl_shm::{Format as ShmFormat, WlShm},
        wl_shm_pool::WlShmPool,
        wl_subcompositor::WlSubcompositor,
        wl_subsurface::WlSubsurface,
        wl_surface::WlSurface,
    },
};
use wayland_protocols::xdg::{
    decoration::zv1::client::{
        zxdg_decoration_manager_v1::ZxdgDecorationManagerV1,
        zxdg_toplevel_decoration_v1::{self, ZxdgToplevelDecorationV1},
    },
    shell::client::{
        xdg_popup::{self, XdgPopup},
        xdg_positioner::{self, XdgPositioner},
        xdg_surface::{self, XdgSurface},
        xdg_toplevel::{self, XdgToplevel},
        xdg_wm_base::{self, XdgWmBase},
    },
};

#[derive(Debug)]
struct PointerButtonLog {
    surface: Option<ObjectId>,
    button: u32,
    state: u32,
    time: u32,
    pos: (f64, f64),
}

#[derive(Default)]
struct ClientApp {
    compositor: Option<WlCompositor>,
    subcompositor: Option<WlSubcompositor>,
    shm: Option<WlShm>,
    wm_base: Option<XdgWmBase>,
    decoration_mgr: Option<ZxdgDecorationManagerV1>,
    seat: Option<WlSeat>,
    pointer: Option<WlPointer>,
    keyboard: Option<WlKeyboard>,
    configured_sizes: Vec<(i32, i32)>,
    configured_states: Vec<Vec<u8>>,
    toplevel_activated_log: Vec<(ObjectId, bool)>,
    decoration_modes: Vec<u32>,
    configure_count: usize,
    popup_configs: Vec<(i32, i32, i32, i32)>,
    popup_repositioned: Vec<u32>,
    popup_done_count: usize,
    pointer_entered: bool,
    pointer_focus: Option<ObjectId>,
    last_pointer_pos: (f64, f64),
    pointer_motions: Vec<(f64, f64)>,
    pointer_motion_events: Vec<(Option<ObjectId>, u32, (f64, f64))>,
    pointer_buttons: Vec<(u32, u32)>,
    pointer_buttons_with_pos: Vec<PointerButtonLog>,
    pointer_axes: Vec<(u32, f64)>,
    pointer_axis_v120: Vec<(u32, i32)>,
    last_button_serial: u32,
    keymaps_received: usize,
    keyboard_focus: Option<ObjectId>,
    keys_received: Vec<(u32, u32)>,
    keys_with_focus: Vec<(Option<ObjectId>, u32, u32)>,
    modifiers_received: Vec<u32>,
}

impl Dispatch<WlRegistry, ()> for ClientApp {
    fn event(
        st: &mut Self,
        reg: &WlRegistry,
        ev: wl_registry::Event,
        _: &(),
        _: &Connection,
        qh: &QueueHandle<Self>,
    ) {
        if let wl_registry::Event::Global {
            name,
            interface,
            version,
        } = ev
        {
            match interface.as_str() {
                "wl_compositor" if st.compositor.is_none() => {
                    st.compositor =
                        Some(reg.bind(name, version.min(5), qh, ()));
                }
                "wl_subcompositor" if st.subcompositor.is_none() => {
                    st.subcompositor =
                        Some(reg.bind(name, version.min(1), qh, ()));
                }
                "wl_shm" if st.shm.is_none() => {
                    st.shm = Some(reg.bind(name, version.min(1), qh, ()));
                }
                "xdg_wm_base" if st.wm_base.is_none() => {
                    st.wm_base = Some(reg.bind(name, version.min(5), qh, ()));
                }
                "zxdg_decoration_manager_v1" if st.decoration_mgr.is_none() => {
                    st.decoration_mgr =
                        Some(reg.bind(name, version.min(1), qh, ()));
                }
                "wl_seat" if st.seat.is_none() => {
                    st.seat = Some(reg.bind(name, version.min(8), qh, ()));
                }
                _ => {}
            }
        }
    }
}

impl Dispatch<XdgWmBase, ()> for ClientApp {
    fn event(
        _: &mut Self,
        wm: &XdgWmBase,
        ev: xdg_wm_base::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        if let xdg_wm_base::Event::Ping { serial } = ev {
            wm.pong(serial);
        }
    }
}

impl Dispatch<XdgSurface, ()> for ClientApp {
    fn event(
        st: &mut Self,
        surf: &XdgSurface,
        ev: xdg_surface::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        if let xdg_surface::Event::Configure { serial } = ev {
            surf.ack_configure(serial);
            st.configure_count += 1;
        }
    }
}

impl Dispatch<XdgToplevel, ()> for ClientApp {
    fn event(
        st: &mut Self,
        tl: &XdgToplevel,
        ev: xdg_toplevel::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        if let xdg_toplevel::Event::Configure {
            width,
            height,
            states,
        } = ev
        {
            let activated = states.as_chunks::<4>().0.iter().any(|&b| {
                u32::from_ne_bytes(b) == xdg_toplevel::State::Activated as u32
            });
            st.toplevel_activated_log.push((tl.id(), activated));
            st.configured_sizes.push((width, height));
            st.configured_states.push(states);
        }
    }
}

impl Dispatch<XdgPopup, ()> for ClientApp {
    fn event(
        st: &mut Self,
        _: &XdgPopup,
        ev: xdg_popup::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        match ev {
            xdg_popup::Event::Configure {
                x,
                y,
                width,
                height,
            } => {
                st.popup_configs.push((x, y, width, height));
            }
            xdg_popup::Event::Repositioned { token } => {
                st.popup_repositioned.push(token);
            }
            xdg_popup::Event::PopupDone => {
                st.popup_done_count += 1;
            }
            _ => {}
        }
    }
}

impl Dispatch<ZxdgToplevelDecorationV1, ()> for ClientApp {
    fn event(
        st: &mut Self,
        _: &ZxdgToplevelDecorationV1,
        ev: zxdg_toplevel_decoration_v1::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        if let zxdg_toplevel_decoration_v1::Event::Configure { mode } = ev {
            st.decoration_modes.push(u32::from(mode));
        }
    }
}

impl Dispatch<WlSeat, ()> for ClientApp {
    fn event(
        st: &mut Self,
        seat: &WlSeat,
        ev: wl_seat::Event,
        _: &(),
        _: &Connection,
        qh: &QueueHandle<Self>,
    ) {
        if let wl_seat::Event::Capabilities { capabilities } = ev {
            let caps = wl_seat::Capability::from_bits_truncate(u32::from(
                capabilities,
            ));
            if caps.contains(wl_seat::Capability::Pointer)
                && st.pointer.is_none()
            {
                st.pointer = Some(seat.get_pointer(qh, ()));
            }
            if caps.contains(wl_seat::Capability::Keyboard)
                && st.keyboard.is_none()
            {
                st.keyboard = Some(seat.get_keyboard(qh, ()));
            }
        }
    }
}

impl Dispatch<WlPointer, ()> for ClientApp {
    fn event(
        st: &mut Self,
        _: &WlPointer,
        ev: wl_pointer::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        match ev {
            wl_pointer::Event::Enter {
                surface,
                surface_x,
                surface_y,
                ..
            } => {
                st.pointer_entered = true;
                st.pointer_focus = Some(surface.id());
                st.last_pointer_pos = (surface_x, surface_y);
                st.pointer_motions.push((surface_x, surface_y));
            }
            wl_pointer::Event::Leave { .. } => {
                st.pointer_focus = None;
            }
            wl_pointer::Event::Motion {
                time,
                surface_x,
                surface_y,
                ..
            } => {
                st.last_pointer_pos = (surface_x, surface_y);
                st.pointer_motions.push((surface_x, surface_y));
                st.pointer_motion_events.push((
                    st.pointer_focus.clone(),
                    time,
                    (surface_x, surface_y),
                ));
            }
            wl_pointer::Event::Button {
                serial,
                time,
                button,
                state,
                ..
            } => {
                st.last_button_serial = serial;
                st.pointer_buttons.push((button, u32::from(state)));
                st.pointer_buttons_with_pos.push(PointerButtonLog {
                    surface: st.pointer_focus.clone(),
                    button,
                    state: u32::from(state),
                    time,
                    pos: st.last_pointer_pos,
                });
            }
            wl_pointer::Event::Axis { axis, value, .. } => {
                st.pointer_axes.push((u32::from(axis), value));
            }
            wl_pointer::Event::AxisValue120 { axis, value120 } => {
                st.pointer_axis_v120.push((u32::from(axis), value120));
            }
            _ => {}
        }
    }
}

impl Dispatch<WlKeyboard, ()> for ClientApp {
    fn event(
        st: &mut Self,
        _: &WlKeyboard,
        ev: wl_keyboard::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        match ev {
            wl_keyboard::Event::Keymap { .. } => {
                st.keymaps_received += 1;
            }
            wl_keyboard::Event::Enter { surface, .. } => {
                st.keyboard_focus = Some(surface.id());
            }
            wl_keyboard::Event::Leave { .. } => {
                st.keyboard_focus = None;
            }
            wl_keyboard::Event::Key { key, state, .. } => {
                st.keys_received.push((key, u32::from(state)));
                st.keys_with_focus.push((
                    st.keyboard_focus.clone(),
                    key,
                    u32::from(state),
                ));
            }
            wl_keyboard::Event::Modifiers { mods_depressed, .. } => {
                st.modifiers_received.push(mods_depressed);
            }
            _ => {}
        }
    }
}

macro_rules! noop_dispatch {
    ($($ty:ty),*) => {$(
        impl Dispatch<$ty, ()> for ClientApp {
            fn event(
                _: &mut Self,
                _: &$ty,
                _: <$ty as wayland_client::Proxy>::Event,
                _: &(),
                _: &Connection,
                _: &QueueHandle<Self>,
            ) {}
        }
    )*};
}

noop_dispatch!(
    WlCompositor,
    WlSubcompositor,
    WlSubsurface,
    WlSurface,
    WlShm,
    WlShmPool,
    WlBuffer,
    XdgPositioner,
    ZxdgDecorationManagerV1
);

struct TestWindow {
    surface: WlSurface,
    xdg_surface: XdgSurface,
    toplevel: XdgToplevel,
    _file: File,
    _pool: WlShmPool,
    buffer: WlBuffer,
}

fn connect_client(
    sock: &Path,
) -> (Connection, EventQueue<ClientApp>, ClientApp) {
    let stream = UnixStream::connect(sock).expect("connect to headless socket");
    let conn = Connection::from_socket(stream).expect("wayland connection");
    let mut queue = conn.new_event_queue::<ClientApp>();
    let qh = queue.handle();
    let _reg = conn.display().get_registry(&qh, ());
    let mut st = ClientApp::default();
    queue.roundtrip(&mut st).expect("initial roundtrip");
    // Second roundtrip to receive wl_seat capabilities and keymap.
    queue.roundtrip(&mut st).expect("seat roundtrip");
    (conn, queue, st)
}

fn create_solid_buffer(
    shm: &WlShm,
    qh: &QueueHandle<ClientApp>,
    w: i32,
    h: i32,
    xrgb: u32,
) -> (File, WlShmPool, WlBuffer) {
    let stride = w * 4;
    let size = (stride * h) as usize;
    let mut file = tempfile::tempfile().expect("shm tempfile");
    let pixel = xrgb.to_ne_bytes();
    let mut row = Vec::with_capacity(stride as usize);
    for _ in 0..w {
        row.extend_from_slice(&pixel);
    }
    for _ in 0..h {
        file.write_all(&row).expect("write shm pixels");
    }
    file.flush().expect("flush shm");
    file.seek(SeekFrom::Start(0)).expect("seek shm");
    let pool = shm.create_pool(file.as_fd(), size as i32, qh, ());
    let buf = pool.create_buffer(0, w, h, stride, ShmFormat::Xrgb8888, qh, ());
    (file, pool, buf)
}

fn map_window(
    queue: &mut EventQueue<ClientApp>,
    st: &mut ClientApp,
    title: &str,
    w: i32,
    h: i32,
    xrgb: u32,
    parent: Option<&XdgToplevel>,
) -> TestWindow {
    let qh = queue.handle();
    let surface = st.compositor.as_ref().unwrap().create_surface(&qh, ());
    let xdg_surface =
        st.wm_base
            .as_ref()
            .unwrap()
            .get_xdg_surface(&surface, &qh, ());
    let toplevel = xdg_surface.get_toplevel(&qh, ());
    toplevel.set_title(title.into());
    if let Some(p) = parent {
        toplevel.set_parent(Some(p));
    }
    surface.commit();
    let before = st.configure_count;
    let dl = Instant::now() + Duration::from_secs(2);
    while st.configure_count == before && Instant::now() < dl {
        queue.roundtrip(st).expect("wait configure");
    }
    assert!(
        st.configure_count > before,
        "did not receive xdg_surface.configure for {title}"
    );
    let (file, pool, buffer) =
        create_solid_buffer(st.shm.as_ref().unwrap(), &qh, w, h, xrgb);
    surface.attach(Some(&buffer), 0, 0);
    surface.damage_buffer(0, 0, w, h);
    surface.commit();
    queue.roundtrip(st).expect("commit buffer roundtrip");
    TestWindow {
        surface,
        xdg_surface,
        toplevel,
        _file: file,
        _pool: pool,
        buffer,
    }
}

#[test]
fn parse_size_accepts_valid_and_rejects_invalid() {
    assert_eq!(parse_size("1280x720").unwrap(), (1280, 720));
    assert_eq!(parse_size("1920X1080").unwrap(), (1920, 1080));
    assert!(parse_size("10x10").is_err());
    assert!(parse_size("1280").is_err());
    assert!(parse_size("abcx720").is_err());
}

#[test]
fn headless_window_lifecycle_input_and_screenshots() {
    let hc = Compositor::start(CompositorConfig {
        width: 640,
        height: 480,
        screenshots: true,
        screenshot_quality: 90,
        private_bus: false,
        isolate_xdg: true,
        ..Default::default()
    })
    .expect("start headless compositor");

    let (_conn, mut queue, mut st) = connect_client(&hc.socket_path());
    let seq0 = hc.visual_seq();
    let win =
        map_window(&mut queue, &mut st, "TestApp", 640, 480, 0x00FF0000, None);

    assert!(
        hc.visual_seq() > seq0,
        "buffer commit should bump visual_seq"
    );
    assert!(
        st.configured_sizes.contains(&(640, 480)),
        "primary window should be configured to output size 640x480, got {:?}",
        st.configured_sizes
    );

    let wins = hc.windows().expect("query windows");
    assert_eq!(wins.len(), 1);
    assert_eq!(wins[0].title, "TestApp");
    assert_eq!(wins[0].pid, std::process::id());
    assert!(wins[0].mapped);
    assert!(wins[0].focused);
    assert_eq!(wins[0].bounds, [0, 0, 640, 480]);

    // Capture red screenshot and verify JPEG signature.
    let shot_red = hc
        .screenshot()
        .expect("capture red screenshot")
        .expect("screenshot enabled");
    assert_eq!(shot_red.media_type, "image/jpeg");
    assert!(shot_red.bytes.starts_with(&[0xFF, 0xD8]));
    assert!(shot_red.bytes.ends_with(&[0xFF, 0xD9]));

    // Repaint blue and confirm screenshot updates.
    let qh = queue.handle();
    let (_f2, _p2, blue_buf) = create_solid_buffer(
        st.shm.as_ref().unwrap(),
        &qh,
        640,
        480,
        0x000000FF,
    );
    win.surface.attach(Some(&blue_buf), 0, 0);
    win.surface.damage_buffer(0, 0, 640, 480);
    win.surface.commit();
    queue.roundtrip(&mut st).expect("commit blue");
    let shot_blue = hc
        .screenshot()
        .expect("capture blue screenshot")
        .expect("screenshot enabled");
    assert_ne!(shot_red.bytes.as_ref(), shot_blue.bytes.as_ref());

    // Pointer click & scroll.
    hc.click(120, 80, MouseButton::Left, false).expect("click");
    hc.scroll(120, 80, 0.0, 30.0).expect("scroll");
    queue.roundtrip(&mut st).expect("drain pointer events");
    assert!(st.pointer_entered);
    assert!(
        st.pointer_motions
            .iter()
            .any(|&(x, y)| (x - 120.0).abs() < 0.5 && (y - 80.0).abs() < 0.5),
        "expected pointer motion to (120, 80), got {:?}",
        st.pointer_motions
    );
    assert_eq!(
        st.pointer_buttons,
        vec![(0x110, 1), (0x110, 0)],
        "expected left button press + release"
    );
    assert!(
        st.pointer_axes
            .iter()
            .any(|&(axis, val)| axis == 0 && (val - 30.0).abs() < 0.1),
        "expected vertical scroll 30.0, got {:?}",
        st.pointer_axes
    );

    // Keyboard chord + ASCII + Unicode typing.
    hc.press_chord(&[Key::Ctrl, Key::A]).expect("press chord");
    queue.roundtrip(&mut st).expect("drain chord events");
    assert_eq!(
        st.keys_received,
        vec![(29, 1), (30, 1), (30, 0), (29, 0)],
        "expected Ctrl+A key sequence"
    );

    let km_before = st.keymaps_received;
    st.keys_received.clear();
    hc.type_text("Hi \u{00E9}").expect("type unicode text");
    queue.roundtrip(&mut st).expect("drain typing events");
    assert!(
        st.keymaps_received > km_before,
        "typing non-ASCII should push updated XKB keymap"
    );
    assert!(
        st.keys_received.len() >= 8,
        "expected press+release key events for typed text, got {:?}",
        st.keys_received
    );

    drop(win);
}

#[test]
fn headless_multi_window_focus_and_close_restores_focus() {
    let hc = Compositor::start(CompositorConfig {
        width: 640,
        height: 480,
        screenshots: false,
        private_bus: false,
        ..CompositorConfig::default()
    })
    .expect("start headless");

    let (_conn, mut queue, mut st) = connect_client(&hc.socket_path());
    let main =
        map_window(&mut queue, &mut st, "Main", 640, 480, 0x00112233, None);
    let dlg = map_window(
        &mut queue,
        &mut st,
        "Dialog",
        300,
        200,
        0x00445566,
        Some(&main.toplevel),
    );

    let wins = hc.windows().expect("windows");
    assert_eq!(wins.len(), 2);
    let main_w = wins.iter().find(|w| w.title == "Main").unwrap();
    let dlg_w = wins.iter().find(|w| w.title == "Dialog").unwrap();
    assert_eq!(dlg_w.bounds, [170, 140, 300, 200]);
    assert!(dlg_w.focused, "newly mapped dialog should take focus");
    assert!(!main_w.focused);

    assert!(hc.focus_window(&main_w.id).expect("focus main"));
    assert_eq!(
        hc.active_window().expect("active").as_deref(),
        Some(main_w.id.as_str())
    );

    // Focus back to dialog, then close dialog -> focus must restore to Main.
    assert!(hc.focus_window(&dlg_w.id).expect("focus dialog"));
    dlg.toplevel.destroy();
    dlg.xdg_surface.destroy();
    dlg.surface.destroy();
    dlg.buffer.destroy();
    queue.roundtrip(&mut st).expect("destroy dialog");

    let wins = hc.windows().expect("windows after close");
    assert_eq!(wins.len(), 1);
    assert_eq!(wins[0].title, "Main");
    assert!(wins[0].focused, "closing dialog must restore focus to Main");

    main.toplevel.destroy();
    main.xdg_surface.destroy();
    main.surface.destroy();
    main.buffer.destroy();
    queue.roundtrip(&mut st).expect("destroy main");
    assert!(hc.windows().expect("empty").is_empty());
}

#[test]
fn headless_private_dbus_and_atspi_isolation() {
    let hc1 = Compositor::start(CompositorConfig {
        screenshots: false,
        private_bus: true,
        ..CompositorConfig::default()
    })
    .expect("start hc1");
    let hc2 = Compositor::start(CompositorConfig {
        screenshots: false,
        private_bus: true,
        ..CompositorConfig::default()
    })
    .expect("start hc2");

    let dir1 = hc1.runtime_dir().to_path_buf();
    let dir2 = hc2.runtime_dir().to_path_buf();
    assert_ne!(dir1, dir2);
    assert_ne!(hc1.socket_path(), hc2.socket_path());

    // When BOMBADIL_ATSPI_REGISTRYD is configured (e.g. Nix shell), private
    // buses must always start cleanly.
    if std::env::var_os("BOMBADIL_ATSPI_REGISTRYD").is_some() {
        assert!(
            hc1.atspi_address().is_some(),
            "expected private AT-SPI bus 1"
        );
        assert!(
            hc2.atspi_address().is_some(),
            "expected private AT-SPI bus 2"
        );
    }
    if let (Some(a1), Some(a2)) = (hc1.atspi_address(), hc2.atspi_address()) {
        assert_ne!(a1, a2);
        assert_ne!(hc1.session_bus_address(), hc2.session_bus_address());
        let mut acc1 = Accessibility::connect_to(a1).expect("connect a1");
        let mut acc2 = Accessibility::connect_to(a2).expect("connect a2");
        assert!(acc1.has_watcher());
        assert!(acc2.has_watcher());
        // Fail-closed: querying a PID with no AT-SPI app returns an error,
        // proving the private registry answered cleanly without host bleed.
        let err1 = acc1.nodes(u32::MAX - 1).unwrap_err().to_string();
        let err2 = acc2.nodes(u32::MAX - 1).unwrap_err().to_string();
        assert!(err1.contains("expected >= 1 AT-SPI app"), "err1={err1}");
        assert!(err2.contains("expected >= 1 AT-SPI app"), "err2={err2}");
    }

    drop(hc1);
    drop(hc2);
    assert!(!dir1.exists(), "runtime dir1 should be cleaned up on drop");
    assert!(!dir2.exists(), "runtime dir2 should be cleaned up on drop");
}

#[test]
fn headless_parallel_sessions_do_not_interfere() {
    let handles: Vec<_> = (0..4)
        .map(|idx| {
            thread::spawn(move || {
                let hc = Compositor::start(CompositorConfig {
                    width: 320,
                    height: 240,
                    screenshots: true,
                    screenshot_quality: 60,
                    private_bus: true,
                    isolate_xdg: true,
                    ..Default::default()
                })
                .expect("start parallel compositor");

                let title = format!("Worker-{idx}");
                let color = 0x0010_2030u32 + (idx as u32) * 0x0033_2211;
                let (_conn, mut queue, mut st) =
                    connect_client(&hc.socket_path());
                let _win = map_window(
                    &mut queue, &mut st, &title, 320, 240, color, None,
                );

                let wins = hc.windows().expect("windows");
                assert_eq!(wins.len(), 1);
                assert_eq!(wins[0].title, title);

                let x = 20 + idx as i64 * 30;
                let y = 20 + idx as i64 * 20;
                hc.click(x, y, MouseButton::Left, false).expect("click");
                queue.roundtrip(&mut st).expect("drain click");
                assert!(
                    st.pointer_motions.iter().any(|&(mx, my)| {
                        (mx - x as f64).abs() < 0.5
                            && (my - y as f64).abs() < 0.5
                    }),
                    "worker {idx} missed click at ({x}, {y})"
                );

                let shot =
                    hc.screenshot().expect("shot").expect("screenshot enabled");
                assert!(shot.bytes.starts_with(&[0xFF, 0xD8]));
            })
        })
        .collect();

    for h in handles {
        h.join().expect("parallel worker panicked");
    }
}

#[test]
fn headless_csd_dialog_geometry_maps_surface_coords_1_to_1() {
    let hc = Compositor::start(CompositorConfig {
        width: 1280,
        height: 720,
        screenshots: false,
        private_bus: false,
        ..CompositorConfig::default()
    })
    .expect("start headless");

    let (_conn, mut queue, mut st) = connect_client(&hc.socket_path());
    let main =
        map_window(&mut queue, &mut st, "Main", 1280, 720, 0x00112233, None);

    // Create a floating CSD dialog (261x144 surface with 26,23 shadow margins
    // and 209x92 content geometry, mirroring GTK3's Test dialog).
    let qh = queue.handle();
    let surface = st.compositor.as_ref().unwrap().create_surface(&qh, ());
    let xdg_surface =
        st.wm_base
            .as_ref()
            .unwrap()
            .get_xdg_surface(&surface, &qh, ());
    let toplevel = xdg_surface.get_toplevel(&qh, ());
    toplevel.set_title("CSD Dialog".into());
    toplevel.set_parent(Some(&main.toplevel));
    surface.commit();
    let before = st.configure_count;
    while st.configure_count == before {
        queue.roundtrip(&mut st).expect("wait dialog configure");
    }
    xdg_surface.set_window_geometry(26, 23, 209, 92);
    let (_f, _p, buf) = create_solid_buffer(
        st.shm.as_ref().unwrap(),
        &qh,
        261,
        144,
        0x00556677,
    );
    surface.attach(Some(&buf), 0, 0);
    surface.damage_buffer(0, 0, 261, 144);
    surface.commit();
    queue.roundtrip(&mut st).expect("commit csd dialog");

    let wins = hc.windows().expect("windows");
    let dlg = wins.iter().find(|w| w.title == "CSD Dialog").unwrap();
    assert_eq!(dlg.bounds[2], 261);
    assert_eq!(dlg.bounds[3], 144);
    assert!(dlg.bounds[0] >= 0 && dlg.bounds[1] >= 0);

    // Clicking at `bounds.origin + (190, 96)` must land on exact surface
    // coordinates `(190.0, 96.0)` inside the GTK3 dialog.
    st.pointer_motions.clear();
    hc.click(
        i64::from(dlg.bounds[0]) + 190,
        i64::from(dlg.bounds[1]) + 96,
        MouseButton::Left,
        false,
    )
    .expect("click inside CSD dialog");
    queue.roundtrip(&mut st).expect("drain pointer");
    assert!(
        st.pointer_motions
            .iter()
            .any(|&(x, y)| (x - 190.0).abs() < 0.5 && (y - 96.0).abs() < 0.5),
        "expected surface-local (190, 96), got {:?}",
        st.pointer_motions
    );
    drop(main);
}

#[test]
fn headless_screenshot_cache_hits_when_unchanged() {
    let hc = Compositor::start(CompositorConfig {
        width: 320,
        height: 240,
        screenshots: true,
        screenshot_quality: 75,
        private_bus: false,
        isolate_xdg: true,
        ..Default::default()
    })
    .expect("start headless");

    let (_conn, mut queue, mut st) = connect_client(&hc.socket_path());
    let win = map_window(
        &mut queue,
        &mut st,
        "CacheTest",
        320,
        240,
        0x00FF0000,
        None,
    );

    let (b1, hit1) = hc.screenshot_with_meta().expect("shot 1");
    assert!(b1.is_some());
    assert!(!hit1, "first screenshot should be a fresh render");

    let (b2, hit2) = hc.screenshot_with_meta().expect("shot 2");
    assert!(b2.is_some());
    assert!(hit2, "unchanged screenshot must hit visual_seq cache");

    // Repaint a new color -> cache miss.
    let qh = queue.handle();
    let (_f2, _p2, buf2) = create_solid_buffer(
        st.shm.as_ref().unwrap(),
        &qh,
        320,
        240,
        0x0000FF00,
    );
    win.surface.attach(Some(&buf2), 0, 0);
    win.surface.damage_buffer(0, 0, 320, 240);
    win.surface.commit();
    queue.roundtrip(&mut st).expect("commit green");

    let (b3, hit3) = hc.screenshot_with_meta().expect("shot 3");
    assert!(b3.is_some());
    assert!(!hit3, "new color commit must re-render");
    assert_ne!(b1.unwrap().bytes.as_ref(), b3.unwrap().bytes.as_ref());
}

#[test]
#[ignore]
fn bench_headless_micro() {
    fn measure(iters: usize, mut f: impl FnMut()) -> f64 {
        let t0 = Instant::now();
        for _ in 0..iters {
            f();
        }
        t0.elapsed().as_secs_f64() * 1_000_000.0 / iters as f64
    }

    // 1. Startup overhead (with and without PrivateBus).
    let mut start_nobus = Vec::new();
    let mut start_bus = Vec::new();
    for _ in 0..5 {
        let t0 = Instant::now();
        let hc = Compositor::start(CompositorConfig {
            private_bus: false,
            ..CompositorConfig::default()
        })
        .unwrap();
        start_nobus
            .push((t0.elapsed().as_secs_f64() * 1000.0, hc.startup_timings()));
    }
    for _ in 0..5 {
        let t0 = Instant::now();
        let hc = Compositor::start(CompositorConfig {
            private_bus: true,
            ..CompositorConfig::default()
        })
        .unwrap();
        start_bus
            .push((t0.elapsed().as_secs_f64() * 1000.0, hc.startup_timings()));
    }
    eprintln!(
        "[micro] startup (no-bus):   med={:.2}ms (comp={:.2}ms)",
        start_nobus[2].0, start_nobus[2].1.compositor_ms
    );
    eprintln!(
        "[micro] startup (with-bus): med={:.2}ms (bus={:.2}ms comp={:.2}ms)",
        start_bus[2].0,
        start_bus[2].1.private_bus_ms,
        start_bus[2].1.compositor_ms
    );

    // 2. Per-primitive latencies at 1280x720.
    let hc = Compositor::start(CompositorConfig {
        width: 1280,
        height: 720,
        screenshots: true,
        screenshot_quality: 50,
        private_bus: false,
        isolate_xdg: true,
        ..Default::default()
    })
    .unwrap();
    let (_conn, mut queue, mut st) = connect_client(&hc.socket_path());
    let win =
        map_window(&mut queue, &mut st, "Bench", 1280, 720, 0x0022_4466, None);

    let win_us = measure(500, || {
        let _ = hc.windows().unwrap();
    });
    let hover_us = measure(200, || {
        hc.hover(400, 300).unwrap();
    });
    queue.roundtrip(&mut st).unwrap();
    let click_us = measure(200, || {
        hc.click(400, 300, MouseButton::Left, false).unwrap();
    });
    queue.roundtrip(&mut st).unwrap();
    let scroll_us = measure(200, || {
        hc.scroll(400, 300, 0.0, 30.0).unwrap();
    });
    queue.roundtrip(&mut st).unwrap();
    let chord_us = measure(200, || {
        hc.press_chord(&[Key::Ctrl, Key::A]).unwrap();
    });
    queue.roundtrip(&mut st).unwrap();
    let ascii_us = measure(100, || {
        hc.type_text("hello world 12345").unwrap();
        queue.roundtrip(&mut st).unwrap();
    });
    let unicode_new_us = measure(20, || {
        // Alternates distinct non-ASCII chars to force XKB keymap recompile.
        hc.type_text("café").unwrap();
        queue.roundtrip(&mut st).unwrap();
        hc.type_text("über").unwrap();
        queue.roundtrip(&mut st).unwrap();
    }) / 2.0;
    let unicode_cached_us = measure(100, || {
        hc.type_text("über").unwrap();
        queue.roundtrip(&mut st).unwrap();
    });

    // 3. Screenshot latencies at 1280x720: cold, cached (no commit),
    //    partial damage (100x30 dirty rect), full repaint.
    let t_cold = Instant::now();
    let (b_cold, hit_cold) = hc.screenshot_with_meta().unwrap();
    let cold_ms = t_cold.elapsed().as_secs_f64() * 1000.0;
    assert!(!hit_cold);

    let cached_us = measure(500, || {
        let (_, hit) = hc.screenshot_with_meta().unwrap();
        assert!(hit);
    });

    let qh = queue.handle();
    let (_f1, _p1, buf_a) = create_solid_buffer(
        st.shm.as_ref().unwrap(),
        &qh,
        1280,
        720,
        0x00AA_3344,
    );
    let (_f2, _p2, buf_b) = create_solid_buffer(
        st.shm.as_ref().unwrap(),
        &qh,
        1280,
        720,
        0x0033_AA44,
    );
    let mut flip = false;
    let full_render_ms = measure(30, || {
        flip = !flip;
        let b = if flip { &buf_a } else { &buf_b };
        win.surface.attach(Some(b), 0, 0);
        win.surface.damage_buffer(0, 0, 1280, 720);
        win.surface.commit();
        queue.roundtrip(&mut st).unwrap();
        let (_, hit) = hc.screenshot_with_meta().unwrap();
        assert!(!hit);
    }) / 1000.0;

    let partial_render_ms = measure(30, || {
        flip = !flip;
        let b = if flip { &buf_a } else { &buf_b };
        win.surface.attach(Some(b), 0, 0);
        win.surface.damage_buffer(100, 100, 100, 30);
        win.surface.commit();
        queue.roundtrip(&mut st).unwrap();
        let (_, hit) = hc.screenshot_with_meta().unwrap();
        assert!(!hit);
    }) / 1000.0;

    eprintln!(
        "[micro] 1280x720 primitives:\n\
         \x20 windows()        = {win_us:7.1} µs\n\
         \x20 hover()          = {hover_us:7.1} µs\n\
         \x20 click()          = {click_us:7.1} µs\n\
         \x20 scroll()         = {scroll_us:7.1} µs\n\
         \x20 press_chord()    = {chord_us:7.1} µs\n\
         \x20 type_text(ASCII) = {ascii_us:7.1} µs\n\
         \x20 type_text(UTF8c) = {unicode_cached_us:7.1} µs (cached XKB)\n\
         \x20 type_text(UTF8!) = {unicode_new_us:7.1} µs (XKB recompile)\n\
         \x20 shot cold        = {cold_ms:7.2} ms ({} B)\n\
         \x20 shot cached      = {cached_us:7.1} µs (visual_seq hit)\n\
         \x20 shot partial dmg = {partial_render_ms:7.2} ms (100x30 damage + JPEG Q50)\n\
         \x20 shot full dmg    = {full_render_ms:7.2} ms (1280x720 damage + JPEG Q50)",
        b_cold.unwrap().bytes.len()
    );
}

struct TestPopup {
    surface: WlSurface,
    xdg_surface: XdgSurface,
    popup: XdgPopup,
    _file: File,
    _pool: WlShmPool,
    buffer: WlBuffer,
}

#[allow(clippy::too_many_arguments)]
fn map_popup(
    queue: &mut EventQueue<ClientApp>,
    st: &mut ClientApp,
    parent: &XdgSurface,
    anchor_x: i32,
    anchor_y: i32,
    w: i32,
    h: i32,
    xrgb: u32,
    grab_serial: Option<u32>,
    constraints: Option<xdg_positioner::ConstraintAdjustment>,
) -> TestPopup {
    let qh = queue.handle();
    let wm = st.wm_base.clone().unwrap();
    let pos = wm.create_positioner(&qh, ());
    pos.set_size(w, h);
    pos.set_anchor_rect(anchor_x, anchor_y, 1, 1);
    pos.set_anchor(xdg_positioner::Anchor::TopLeft);
    pos.set_gravity(xdg_positioner::Gravity::BottomRight);
    if let Some(c) = constraints {
        pos.set_constraint_adjustment(c);
    }

    let surface = st.compositor.as_ref().unwrap().create_surface(&qh, ());
    let xdg_surface = wm.get_xdg_surface(&surface, &qh, ());
    let popup = xdg_surface.get_popup(Some(parent), &pos, &qh, ());
    pos.destroy();
    if let Some(serial) = grab_serial {
        popup.grab(st.seat.as_ref().unwrap(), serial);
    }
    surface.commit();

    let before = st.configure_count;
    let dl = Instant::now() + Duration::from_secs(2);
    while st.configure_count == before && Instant::now() < dl {
        queue.roundtrip(st).expect("wait popup configure");
    }
    assert!(st.configure_count > before, "no xdg_popup configure");

    let (file, pool, buffer) =
        create_solid_buffer(st.shm.as_ref().unwrap(), &qh, w, h, xrgb);
    surface.attach(Some(&buffer), 0, 0);
    surface.damage_buffer(0, 0, w, h);
    surface.commit();
    queue.roundtrip(st).expect("commit popup buffer");

    TestPopup {
        surface,
        xdg_surface,
        popup,
        _file: file,
        _pool: pool,
        buffer,
    }
}

#[test]
fn headless_first_click_after_grabbed_popup_close_hits_new_location() {
    let hc = Compositor::start(CompositorConfig {
        width: 640,
        height: 480,
        screenshots: false,
        private_bus: false,
        ..CompositorConfig::default()
    })
    .expect("start headless");

    let (_conn, mut queue, mut st) = connect_client(&hc.socket_path());
    let main =
        map_window(&mut queue, &mut st, "Main", 640, 480, 0x00112233, None);

    // Click at (50, 50) to obtain a valid button press serial.
    hc.click(50, 50, MouseButton::Left, false)
        .expect("initial click");
    queue.roundtrip(&mut st).expect("drain initial click");
    let serial = st.last_button_serial;
    assert_ne!(serial, 0);

    // Open a grabbed popup, then destroy it.
    let popup = map_popup(
        &mut queue,
        &mut st,
        &main.xdg_surface,
        60,
        60,
        120,
        80,
        0x00AA5500,
        Some(serial),
        None,
    );
    popup.popup.destroy();
    popup.xdg_surface.destroy();
    popup.surface.destroy();
    popup.buffer.destroy();
    queue.roundtrip(&mut st).expect("destroy popup");

    // The very first click after closing the grabbed popup MUST land at
    // (400, 300), NOT the stale pre-popup location (50, 50).
    st.pointer_motions.clear();
    st.pointer_buttons_with_pos.clear();
    hc.click(400, 300, MouseButton::Left, false)
        .expect("post-popup click");
    queue.roundtrip(&mut st).expect("drain post-popup click");

    assert!(
        st.pointer_motions
            .iter()
            .any(|&(x, y)| (x - 400.0).abs() < 0.5 && (y - 300.0).abs() < 0.5),
        "expected motion to (400, 300), got {:?}",
        st.pointer_motions
    );
    assert!(
        st.pointer_buttons_with_pos.iter().any(|ev| {
            ev.button == 0x110
                && ev.state == 1
                && (ev.pos.0 - 400.0).abs() < 0.5
                && (ev.pos.1 - 300.0).abs() < 0.5
        }),
        "expected press at (400, 300), got {:?}",
        st.pointer_buttons_with_pos
    );

    // Also verify hover & scroll immediately after closing another grabbed popup.
    let serial2 = st.last_button_serial;
    let popup2 = map_popup(
        &mut queue,
        &mut st,
        &main.xdg_surface,
        100,
        100,
        100,
        60,
        0x0055AA00,
        Some(serial2),
        None,
    );
    popup2.popup.destroy();
    popup2.xdg_surface.destroy();
    popup2.surface.destroy();
    popup2.buffer.destroy();
    queue.roundtrip(&mut st).expect("destroy popup2");

    st.pointer_motions.clear();
    hc.hover(250, 180).expect("post-popup hover");
    queue.roundtrip(&mut st).expect("drain hover");
    assert!(
        st.pointer_motions
            .iter()
            .any(|&(x, y)| (x - 250.0).abs() < 0.5 && (y - 180.0).abs() < 0.5),
        "expected hover motion to (250, 180), got {:?}",
        st.pointer_motions
    );
    drop(main);
}

#[test]
fn headless_untitled_dialog_title_and_popup_window_info() {
    let hc = Compositor::start(CompositorConfig {
        width: 800,
        height: 600,
        screenshots: false,
        private_bus: false,
        ..CompositorConfig::default()
    })
    .expect("start headless");

    let (_conn, mut queue, mut st) = connect_client(&hc.socket_path());
    let main =
        map_window(&mut queue, &mut st, "Main", 800, 600, 0x00112233, None);

    // Map an untitled dialog with app_id="python3" and NO title: title must
    // be "" (must NOT fall back to app_id).
    let qh = queue.handle();
    let dlg_surf = st.compositor.as_ref().unwrap().create_surface(&qh, ());
    let dlg_xdg =
        st.wm_base
            .as_ref()
            .unwrap()
            .get_xdg_surface(&dlg_surf, &qh, ());
    let dlg_tl = dlg_xdg.get_toplevel(&qh, ());
    dlg_tl.set_app_id("python3".into());
    dlg_tl.set_parent(Some(&main.toplevel));
    dlg_surf.commit();
    let before = st.configure_count;
    while st.configure_count == before {
        queue.roundtrip(&mut st).expect("wait untitled configure");
    }
    dlg_xdg.set_window_geometry(20, 15, 260, 170);
    let (_f, _p, dlg_buf) = create_solid_buffer(
        st.shm.as_ref().unwrap(),
        &qh,
        300,
        200,
        0x00445566,
    );
    dlg_surf.attach(Some(&dlg_buf), 0, 0);
    dlg_surf.damage_buffer(0, 0, 300, 200);
    dlg_surf.commit();
    queue.roundtrip(&mut st).expect("commit untitled dialog");

    let wins = hc.windows().expect("windows");
    assert_eq!(wins.len(), 2);
    let dlg_info = wins.iter().find(|w| w.title.is_empty()).expect("untitled");
    assert_eq!(dlg_info.title, "");
    assert!(dlg_info.focused);

    // Open a grabbed popup on the CSD dialog, then a nested child popup.
    hc.click(
        i64::from(dlg_info.bounds[0]) + 40,
        i64::from(dlg_info.bounds[1]) + 40,
        MouseButton::Left,
        false,
    )
    .expect("click dialog");
    queue.roundtrip(&mut st).expect("drain click");
    let serial = st.last_button_serial;

    let p1 = map_popup(
        &mut queue,
        &mut st,
        &dlg_xdg,
        10,
        20,
        120,
        80,
        0x00AA0000,
        Some(serial),
        None,
    );
    let p2 = map_popup(
        &mut queue,
        &mut st,
        &p1.xdg_surface,
        50,
        10,
        100,
        60,
        0x0000AA00,
        Some(serial),
        None,
    );

    let wins = hc.windows().expect("windows with popups");
    assert_eq!(wins.len(), 4, "2 toplevels + 2 popups: {wins:?}");
    assert!(!wins[0].id.starts_with("popup-"));
    assert!(!wins[1].id.starts_with("popup-"));
    assert!(wins[2].id.starts_with("popup-"));
    assert!(wins[3].id.starts_with("popup-"));
    assert_eq!(wins[2].pid, std::process::id());
    assert_eq!(wins[3].pid, std::process::id());
    assert_eq!(wins[2].title, "");
    assert_eq!(wins[3].title, "");
    assert!(wins[2].mapped && wins[3].mapped);
    assert!(
        !wins[2].focused,
        "parent popup should not be topmost focused"
    );
    assert!(wins[3].focused, "topmost grabbed popup should be focused");

    // Verify exact output coordinates:
    // dlg render_loc = dlg_info.bounds[0..2], dlg geom.loc = (20, 15).
    // p1 offset = (10, 20) -> output origin = render_loc + (20, 15) + (10, 20).
    // p2 offset = (10 + 50, 20 + 10) -> output origin = render_loc + (20, 15) + (60, 30).
    let expected_p1_x = dlg_info.bounds[0] + 20 + 10;
    let expected_p1_y = dlg_info.bounds[1] + 15 + 20;
    let expected_p2_x = dlg_info.bounds[0] + 20 + 60;
    let expected_p2_y = dlg_info.bounds[1] + 15 + 30;
    assert_eq!(wins[2].bounds, [expected_p1_x, expected_p1_y, 120, 80]);
    assert_eq!(wins[3].bounds, [expected_p2_x, expected_p2_y, 100, 60]);

    drop((p2, p1, dlg_tl, dlg_xdg, dlg_surf, dlg_buf, main));
}

#[test]
fn headless_popup_grab_focus_on_window_switch_and_same_serial_nested_grab() {
    let hc = Compositor::start(CompositorConfig {
        width: 640,
        height: 480,
        screenshots: false,
        private_bus: false,
        ..CompositorConfig::default()
    })
    .expect("start headless");

    let (_conn, mut queue, mut st) = connect_client(&hc.socket_path());
    let main =
        map_window(&mut queue, &mut st, "Main", 640, 480, 0x00112233, None);

    hc.click(50, 50, MouseButton::Left, false).expect("click");
    queue.roundtrip(&mut st).expect("drain click");
    let serial = st.last_button_serial;

    // (a) Same-serial nested popup grab: p2 must keep keyboard grab/focus!
    let p1 = map_popup(
        &mut queue,
        &mut st,
        &main.xdg_surface,
        50,
        50,
        120,
        80,
        0x00AA0000,
        Some(serial),
        None,
    );
    let p2 = map_popup(
        &mut queue,
        &mut st,
        &p1.xdg_surface,
        100,
        10,
        100,
        60,
        0x0000AA00,
        Some(serial),
        None,
    );

    st.keys_with_focus.clear();
    hc.press_chord(&[Key::A]).expect("key on nested popup");
    queue.roundtrip(&mut st).expect("drain key");
    assert!(
        st.keys_with_focus
            .iter()
            .any(|(f, k, s)| f.as_ref() == Some(&p2.surface.id())
                && *k == 30
                && *s == 1),
        "expected key routed to nested popup p2, got {:?}",
        st.keys_with_focus
    );

    // Destroy p2 -> focus returns to p1.
    p2.popup.destroy();
    p2.xdg_surface.destroy();
    p2.surface.destroy();
    p2.buffer.destroy();
    queue.roundtrip(&mut st).expect("destroy p2");

    st.keys_with_focus.clear();
    hc.press_chord(&[Key::B]).expect("key on p1");
    queue.roundtrip(&mut st).expect("drain key p1");
    assert!(
        st.keys_with_focus
            .iter()
            .any(|(f, k, s)| f.as_ref() == Some(&p1.surface.id())
                && *k == 48
                && *s == 1),
        "expected key routed back to p1, got {:?}",
        st.keys_with_focus
    );

    // (b) Map a new Dialog BEFORE destroying p1: Dialog must take keyboard
    // focus and keep it even after p1 is destroyed!
    let dlg = map_window(
        &mut queue,
        &mut st,
        "Dialog",
        300,
        200,
        0x00445566,
        Some(&main.toplevel),
    );
    st.keys_with_focus.clear();
    hc.press_chord(&[Key::C]).expect("key on dialog");
    queue.roundtrip(&mut st).expect("drain key dlg");
    assert!(
        st.keys_with_focus
            .iter()
            .any(|(f, k, s)| f.as_ref() == Some(&dlg.surface.id())
                && *k == 46
                && *s == 1),
        "expected key routed to Dialog, got {:?}",
        st.keys_with_focus
    );

    p1.popup.destroy();
    p1.xdg_surface.destroy();
    p1.surface.destroy();
    p1.buffer.destroy();
    queue
        .roundtrip(&mut st)
        .expect("destroy p1 after dialog map");

    st.keys_with_focus.clear();
    hc.press_chord(&[Key::D])
        .expect("key on dialog after p1 close");
    queue.roundtrip(&mut st).expect("drain key dlg 2");
    assert!(
        st.keys_with_focus
            .iter()
            .any(|(f, k, s)| f.as_ref() == Some(&dlg.surface.id())
                && *k == 32
                && *s == 1),
        "Dialog must retain keyboard focus after old popup closes, got {:?}",
        st.keys_with_focus
    );
    drop((dlg, main));
}

#[test]
fn headless_shot_cache_invalidates_on_unmap_and_z_order_raise() {
    let hc = Compositor::start(CompositorConfig {
        width: 320,
        height: 240,
        screenshots: true,
        screenshot_quality: 80,
        private_bus: false,
        isolate_xdg: true,
        ..Default::default()
    })
    .expect("start headless");

    let (_conn, mut queue, mut st) = connect_client(&hc.socket_path());
    let win_a =
        map_window(&mut queue, &mut st, "WinA", 320, 240, 0x00FF0000, None);

    let (shot_red, hit0) = hc.screenshot_with_meta().expect("shot red");
    assert!(!hit0);
    let (_, hit_cached) = hc.screenshot_with_meta().expect("shot cached");
    assert!(hit_cached);

    // Null-buffer unmap must bump visual_seq and bust shot_cache.
    let seq_before_unmap = hc.visual_seq();
    win_a.surface.attach(None, 0, 0);
    win_a.surface.commit();
    queue.roundtrip(&mut st).expect("unmap win_a");
    assert!(hc.windows().expect("wins").is_empty());
    assert!(
        hc.visual_seq() > seq_before_unmap,
        "null-buffer unmap must advance visual_seq"
    );
    let (shot_empty, hit_empty) =
        hc.screenshot_with_meta().expect("shot empty");
    assert!(
        !hit_empty,
        "shot_cache must not return stale unmapped window"
    );
    assert_ne!(
        shot_red.as_ref().unwrap().bytes.as_ref(),
        shot_empty.as_ref().unwrap().bytes.as_ref()
    );

    // Z-order raise without repaint must bump visual_seq and bust shot_cache.
    let w1 = map_window(&mut queue, &mut st, "Red", 320, 240, 0x00FF0000, None);
    let w2 =
        map_window(&mut queue, &mut st, "Blue", 320, 240, 0x000000FF, None);
    let (shot_blue_top, _) = hc.screenshot_with_meta().expect("shot blue top");
    let wins = hc.windows().expect("wins");
    let red_id = wins.iter().find(|w| w.title == "Red").unwrap().id.clone();

    let seq_before_raise = hc.visual_seq();
    assert!(hc.focus_window(&red_id).expect("focus red"));
    assert!(
        hc.visual_seq() > seq_before_raise,
        "z-order raise must advance visual_seq"
    );
    let (shot_red_top, hit_raise) =
        hc.screenshot_with_meta().expect("shot red top");
    assert!(!hit_raise, "shot_cache must not serve stale z-order frame");
    assert_ne!(
        shot_blue_top.as_ref().unwrap().bytes.as_ref(),
        shot_red_top.as_ref().unwrap().bytes.as_ref()
    );

    // Popup null-buffer unmap must also invalidate shot_cache.
    let p = map_popup(
        &mut queue,
        &mut st,
        &w1.xdg_surface,
        20,
        20,
        120,
        100,
        0x0000FF00,
        None,
        None,
    );
    let (shot_with_popup, _) =
        hc.screenshot_with_meta().expect("shot with popup");
    let seq_before_punmap = hc.visual_seq();
    p.surface.attach(None, 0, 0);
    p.surface.commit();
    queue.roundtrip(&mut st).expect("unmap popup");
    assert!(hc.visual_seq() > seq_before_punmap);
    let (shot_after_punmap, hit_punmap) =
        hc.screenshot_with_meta().expect("shot after popup unmap");
    assert!(!hit_punmap);
    assert_ne!(
        shot_with_popup.as_ref().unwrap().bytes.as_ref(),
        shot_after_punmap.as_ref().unwrap().bytes.as_ref()
    );
    drop((p, w2, w1, win_a));
}

#[test]
fn headless_decoration_and_state_requests_before_initial_commit() {
    let hc = Compositor::start(CompositorConfig {
        width: 640,
        height: 480,
        screenshots: false,
        private_bus: false,
        ..CompositorConfig::default()
    })
    .expect("start headless");

    let (_conn, mut queue, mut st) = connect_client(&hc.socket_path());
    let qh = queue.handle();
    let surface = st.compositor.as_ref().unwrap().create_surface(&qh, ());
    let xdg_surface =
        st.wm_base
            .as_ref()
            .unwrap()
            .get_xdg_surface(&surface, &qh, ());
    let toplevel = xdg_surface.get_toplevel(&qh, ());
    let deco = st
        .decoration_mgr
        .as_ref()
        .expect("zxdg_decoration_manager_v1 global")
        .get_toplevel_decoration(&toplevel, &qh, ());

    // Request decoration mode & state BEFORE the initial empty commit.
    deco.set_mode(zxdg_toplevel_decoration_v1::Mode::ClientSide);
    toplevel.set_maximized();
    queue.roundtrip(&mut st).expect("pre-commit roundtrip");
    assert_eq!(
        st.configure_count, 0,
        "compositor must not send configure before initial empty commit"
    );

    // Now perform initial empty commit -> must receive Maximized 640x480 + SSD.
    surface.commit();
    queue.roundtrip(&mut st).expect("initial commit roundtrip");
    assert_eq!(st.configure_count, 1);
    assert_eq!(st.configured_sizes, vec![(640, 480)]);
    assert!(
        st.decoration_modes
            .contains(&(zxdg_toplevel_decoration_v1::Mode::ServerSide as u32)),
        "expected ServerSide decoration mode, got {:?}",
        st.decoration_modes
    );
    drop((deco, toplevel, xdg_surface, surface));
}

#[test]
fn headless_popup_reposition_and_nested_constraint_offsets() {
    let hc = Compositor::start(CompositorConfig {
        width: 640,
        height: 480,
        screenshots: false,
        private_bus: false,
        ..CompositorConfig::default()
    })
    .expect("start headless");

    let (_conn, mut queue, mut st) = connect_client(&hc.socket_path());
    let main =
        map_window(&mut queue, &mut st, "Main", 640, 480, 0x00112233, None);
    // Floating dialog 300x200 -> centered at (170, 140) on 640x480.
    let dlg = map_window(
        &mut queue,
        &mut st,
        "Dialog",
        300,
        200,
        0x00445566,
        Some(&main.toplevel),
    );
    let dlg_bounds = hc
        .windows()
        .expect("wins")
        .into_iter()
        .find(|w| w.title == "Dialog")
        .unwrap()
        .bounds;
    assert_eq!(dlg_bounds, [170, 140, 300, 200]);

    let p1 = map_popup(
        &mut queue,
        &mut st,
        &dlg.xdg_surface,
        200,
        50,
        100,
        50,
        0x00AA0000,
        None,
        Some(xdg_positioner::ConstraintAdjustment::SlideX),
    );

    // Reposition p1 to anchor_x=450 (output x=620, right=720 > 640) with SlideX.
    st.popup_configs.clear();
    let qh = queue.handle();
    let pos = st.wm_base.as_ref().unwrap().create_positioner(&qh, ());
    pos.set_size(100, 50);
    pos.set_anchor_rect(450, 50, 1, 1);
    pos.set_anchor(xdg_positioner::Anchor::TopLeft);
    pos.set_gravity(xdg_positioner::Gravity::BottomRight);
    pos.set_constraint_adjustment(xdg_positioner::ConstraintAdjustment::SlideX);
    p1.popup.reposition(&pos, 42);
    pos.destroy();
    queue.roundtrip(&mut st).expect("reposition roundtrip");

    assert!(st.popup_repositioned.contains(&42));
    let &(rx, _, rw, _) = st.popup_configs.last().expect("reposition config");
    assert!(
        170 + rx + rw <= 640 && 170 + rx >= 0,
        "repositioned popup exceeded monitor bounds: dlg_x=170 rx={rx} rw={rw}"
    );

    // Nested popup on p1 (after committing p1's geometry at x=200 -> reset first).
    let p_parent = map_popup(
        &mut queue,
        &mut st,
        &dlg.xdg_surface,
        200,
        50,
        100,
        50,
        0x0000AA00,
        None,
        None,
    );
    st.popup_configs.clear();
    let p_nested = map_popup(
        &mut queue,
        &mut st,
        &p_parent.xdg_surface,
        220,
        10,
        120,
        50,
        0x000000AA,
        None,
        Some(xdg_positioner::ConstraintAdjustment::SlideX),
    );
    let &(nx, _, nw, _) = st.popup_configs.last().expect("nested config");
    // Output x = dlg(170) + p_parent(200) + nx; must fit within 640!
    assert!(
        170 + 200 + nx + nw <= 640 && 170 + 200 + nx >= 0,
        "nested popup exceeded monitor bounds: nx={nx} nw={nw}"
    );
    drop((p_nested, p_parent, p1, dlg, main));
}

#[test]
fn headless_scroll_large_delta_does_not_overflow() {
    let hc = Compositor::start(CompositorConfig {
        width: 640,
        height: 480,
        screenshots: false,
        private_bus: false,
        ..CompositorConfig::default()
    })
    .expect("start headless");

    let (_conn, mut queue, mut st) = connect_client(&hc.socket_path());
    let _win =
        map_window(&mut queue, &mut st, "Scroll", 640, 480, 0x00112233, None);

    hc.scroll(100, 100, 1e12, 2.68e8)
        .expect("large positive scroll must not overflow");
    hc.scroll(100, 100, -1e12, -2.68e8)
        .expect("large negative scroll must not overflow");
    queue.roundtrip(&mut st).expect("drain scroll");

    assert!(
        st.pointer_axis_v120
            .iter()
            .any(|&(axis, v)| axis == 0 && v > 0),
        "positive scroll should preserve positive v120 sign: {:?}",
        st.pointer_axis_v120
    );
    assert!(
        st.pointer_axis_v120
            .iter()
            .any(|&(axis, v)| axis == 0 && v < 0),
        "negative scroll should preserve negative v120 sign: {:?}",
        st.pointer_axis_v120
    );
}

#[test]
fn headless_csd_dynamic_resize_and_maximize_reclamps_placement() {
    let hc = Compositor::start(CompositorConfig {
        width: 640,
        height: 480,
        screenshots: false,
        private_bus: false,
        ..CompositorConfig::default()
    })
    .expect("start headless");

    let (_conn, mut queue, mut st) = connect_client(&hc.socket_path());
    let qh = queue.handle();

    // Primary window initially maps with CSD margins (26, 23) and smaller size.
    let surface = st.compositor.as_ref().unwrap().create_surface(&qh, ());
    let xdg_surface =
        st.wm_base
            .as_ref()
            .unwrap()
            .get_xdg_surface(&surface, &qh, ());
    let toplevel = xdg_surface.get_toplevel(&qh, ());
    toplevel.set_title("CSDMain".into());
    surface.commit();
    let before = st.configure_count;
    while st.configure_count == before {
        queue.roundtrip(&mut st).expect("wait config");
    }
    xdg_surface.set_window_geometry(26, 23, 400, 300);
    let (_f1, _p1, b1) = create_solid_buffer(
        st.shm.as_ref().unwrap(),
        &qh,
        452,
        346,
        0x00112233,
    );
    surface.attach(Some(&b1), 0, 0);
    surface.damage_buffer(0, 0, 452, 346);
    surface.commit();
    queue.roundtrip(&mut st).expect("map csd main");

    let w_before = hc.windows().expect("wins")[0].clone();
    assert_eq!(w_before.bounds, [0, 0, 452, 346]);

    // Now transition to maximized geometry (0, 0, 640, 480): Space placement
    // must re-clamp from (26, 23) back to (0, 0) so no pixels fall offscreen.
    xdg_surface.set_window_geometry(0, 0, 640, 480);
    let (_f2, _p2, b2) = create_solid_buffer(
        st.shm.as_ref().unwrap(),
        &qh,
        640,
        480,
        0x00223344,
    );
    surface.attach(Some(&b2), 0, 0);
    surface.damage_buffer(0, 0, 640, 480);
    surface.commit();
    queue.roundtrip(&mut st).expect("maximize csd main");

    let w_after = hc.windows().expect("wins after max")[0].clone();
    assert_eq!(
        w_after.bounds,
        [0, 0, 640, 480],
        "maximized CSD window must snap back to (0, 0)"
    );

    // Floating dialog that dynamically grows must stay within monitor bounds.
    let dlg = map_window(
        &mut queue,
        &mut st,
        "GrowDlg",
        200,
        150,
        0x00556677,
        Some(&toplevel),
    );
    let (_f3, _p3, b3) = create_solid_buffer(
        st.shm.as_ref().unwrap(),
        &qh,
        560,
        420,
        0x00667788,
    );
    dlg.surface.attach(Some(&b3), 0, 0);
    dlg.surface.damage_buffer(0, 0, 560, 420);
    dlg.surface.commit();
    queue.roundtrip(&mut st).expect("grow dialog");

    let wins = hc.windows().expect("wins after grow");
    let gd = wins.iter().find(|w| w.title == "GrowDlg").unwrap();
    assert!(gd.bounds[0] >= 0 && gd.bounds[1] >= 0);
    assert!(
        gd.bounds[0] + gd.bounds[2] <= 640
            && gd.bounds[1] + gd.bounds[3] <= 480,
        "grown dialog escaped monitor bounds: {:?}",
        gd.bounds
    );
    drop((dlg, toplevel, xdg_surface, surface));
}

#[test]
fn headless_modal_stacking_and_unsync_subsurface_commit() {
    let hc = Compositor::start(CompositorConfig {
        width: 640,
        height: 480,
        screenshots: false,
        private_bus: false,
        ..CompositorConfig::default()
    })
    .expect("start headless");

    let (_conn, mut queue, mut st) = connect_client(&hc.socket_path());
    let main =
        map_window(&mut queue, &mut st, "Main", 640, 480, 0x00112233, None);
    let dlg = map_window(
        &mut queue,
        &mut st,
        "ModalChild",
        300,
        200,
        0x00445566,
        Some(&main.toplevel),
    );

    let wins = hc.windows().expect("wins");
    let main_id = wins.iter().find(|w| w.title == "Main").unwrap().id.clone();
    assert!(hc.focus_window(&main_id).expect("focus main"));
    assert_eq!(
        hc.active_window().expect("active").as_deref(),
        Some(main_id.as_str())
    );
    // Transient child must remain stacked AFTER (above) its parent in z-order.
    let wins = hc.windows().expect("wins after focus main");
    let main_pos = wins.iter().position(|w| w.title == "Main").unwrap();
    let child_pos = wins.iter().position(|w| w.title == "ModalChild").unwrap();
    assert!(
        child_pos > main_pos,
        "transient child must stay above parent: {wins:?}"
    );

    // Unsynchronized subsurface extending beyond dialog bbox must update
    // Window::bbox(), visual_seq, and pointer hit-testing without parent commit.
    let qh = queue.handle();
    let sub_surf = st.compositor.as_ref().unwrap().create_surface(&qh, ());
    let sub = st
        .subcompositor
        .as_ref()
        .expect("wl_subcompositor")
        .get_subsurface(&sub_surf, &dlg.surface, &qh, ());
    sub.set_desync();
    sub.set_position(300, 0);
    // Commit position on parent once (per wl_subsurface spec, set_position is
    // double-buffered on parent), then attach & commit buffer ONLY on desync subsurface.
    dlg.surface.commit();
    queue
        .roundtrip(&mut st)
        .expect("commit subsurface position");

    let seq_before = hc.visual_seq();
    let (_fs, _ps, sub_buf) =
        create_solid_buffer(st.shm.as_ref().unwrap(), &qh, 80, 80, 0x00FFAA00);
    sub_surf.attach(Some(&sub_buf), 0, 0);
    sub_surf.damage_buffer(0, 0, 80, 80);
    sub_surf.commit();
    queue.roundtrip(&mut st).expect("commit desync subsurface");

    assert!(hc.visual_seq() > seq_before);
    let wins = hc.windows().expect("wins after sub");
    let dlg_w = wins.iter().find(|w| w.title == "ModalChild").unwrap();
    assert_eq!(
        dlg_w.bounds[2], 380,
        "bbox must expand to include subsurface"
    );

    // Click inside the extending subsurface region must hit sub_surf.
    st.pointer_buttons_with_pos.clear();
    hc.click(
        i64::from(dlg_w.bounds[0]) + 340,
        i64::from(dlg_w.bounds[1]) + 40,
        MouseButton::Left,
        false,
    )
    .expect("click subsurface");
    queue.roundtrip(&mut st).expect("drain sub click");
    assert!(
        st.pointer_buttons_with_pos.iter().any(|ev| {
            ev.surface.as_ref() == Some(&sub_surf.id())
                && ev.button == 0x110
                && ev.state == 1
        }),
        "expected click on extending subsurface, got {:?}",
        st.pointer_buttons_with_pos
    );
    drop((sub, sub_surf, sub_buf, dlg, main));
}

#[test]
fn headless_configure_child_unsets_hidpi_and_invalid_text_skips_keymap_upload()
{
    let hc = Compositor::start(CompositorConfig {
        width: 320,
        height: 240,
        screenshots: false,
        private_bus: false,
        ..CompositorConfig::default()
    })
    .expect("start headless");

    let mut cmd = std::process::Command::new("true");
    hc.configure_child(&mut cmd);
    let removed: Vec<_> = cmd
        .get_envs()
        .filter_map(|(k, v)| v.is_none().then_some(k.to_string_lossy()))
        .collect();
    for var in [
        "GDK_SCALE",
        "GDK_DPI_SCALE",
        "QT_SCALE_FACTOR",
        "QT_AUTO_SCREEN_SCALE_FACTOR",
        "QT_SCREEN_SCALE_FACTORS",
    ] {
        assert!(
            removed.iter().any(|k| k == var),
            "configure_child must unset {var}, removed={removed:?}"
        );
    }

    let (_conn, mut queue, mut st) = connect_client(&hc.socket_path());
    let _win =
        map_window(&mut queue, &mut st, "Keys", 320, 240, 0x00112233, None);
    let km_before = st.keymaps_received;
    let err = hc.type_text("\u{00E9}\x07").unwrap_err();
    assert!(err.to_string().contains("unsupported byte"), "err={err}");
    queue.roundtrip(&mut st).expect("roundtrip after bad text");
    assert_eq!(
        st.keymaps_received, km_before,
        "invalid ASCII byte must fail before uploading a new XKB keymap"
    );
}

#[test]
fn headless_activate_window_sends_activated_configure_to_both_windows() {
    let hc = Compositor::start(CompositorConfig {
        width: 640,
        height: 480,
        screenshots: false,
        private_bus: false,
        ..CompositorConfig::default()
    })
    .expect("start headless");

    let (_conn, mut queue, mut st) = connect_client(&hc.socket_path());
    let win_a =
        map_window(&mut queue, &mut st, "WinA", 640, 480, 0x00112233, None);
    st.toplevel_activated_log.clear();

    // Mapping WinB must deactivate WinA with an explicit configure.
    let win_b =
        map_window(&mut queue, &mut st, "WinB", 300, 200, 0x00445566, None);
    assert!(
        st.toplevel_activated_log
            .iter()
            .any(|(id, act)| id == &win_a.toplevel.id() && !*act),
        "WinA must receive !Activated configure when WinB maps: {:?}",
        st.toplevel_activated_log
    );

    let wins = hc.windows().expect("wins");
    let id_a = wins.iter().find(|w| w.title == "WinA").unwrap().id.clone();
    let id_b = wins.iter().find(|w| w.title == "WinB").unwrap().id.clone();

    // Focus WinA -> WinA gets Activated, WinB gets !Activated.
    st.toplevel_activated_log.clear();
    assert!(hc.focus_window(&id_a).expect("focus WinA"));
    queue.roundtrip(&mut st).expect("drain focus WinA");
    assert!(
        st.toplevel_activated_log
            .iter()
            .any(|(id, act)| id == &win_a.toplevel.id() && *act),
        "WinA must receive Activated configure: {:?}",
        st.toplevel_activated_log
    );
    assert!(
        st.toplevel_activated_log
            .iter()
            .any(|(id, act)| id == &win_b.toplevel.id() && !*act),
        "WinB must receive !Activated configure: {:?}",
        st.toplevel_activated_log
    );

    // Focus WinB -> WinB gets Activated, WinA gets !Activated.
    st.toplevel_activated_log.clear();
    assert!(hc.focus_window(&id_b).expect("focus WinB"));
    queue.roundtrip(&mut st).expect("drain focus WinB");
    assert!(
        st.toplevel_activated_log
            .iter()
            .any(|(id, act)| id == &win_b.toplevel.id() && *act),
        "WinB must receive Activated configure: {:?}",
        st.toplevel_activated_log
    );
    assert!(
        st.toplevel_activated_log
            .iter()
            .any(|(id, act)| id == &win_a.toplevel.id() && !*act),
        "WinA must receive !Activated configure: {:?}",
        st.toplevel_activated_log
    );
    drop((win_b, win_a));
}

#[test]
fn headless_popup_click_advances_timestamp_and_emits_motion() {
    let hc = Compositor::start(CompositorConfig {
        width: 640,
        height: 480,
        screenshots: false,
        private_bus: false,
        ..CompositorConfig::default()
    })
    .expect("start headless");

    let (_conn, mut queue, mut st) = connect_client(&hc.socket_path());
    let main =
        map_window(&mut queue, &mut st, "Main", 640, 480, 0x00112233, None);

    hc.click(50, 50, MouseButton::Left, false)
        .expect("open click");
    queue.roundtrip(&mut st).expect("drain open click");
    let open_serial = st.last_button_serial;
    let open_time = st.pointer_buttons_with_pos.last().unwrap().time;

    let popup = map_popup(
        &mut queue,
        &mut st,
        &main.xdg_surface,
        60,
        60,
        120,
        80,
        0x00AA5500,
        Some(open_serial),
        None,
    );

    st.pointer_motion_events.clear();
    st.pointer_buttons_with_pos.clear();
    hc.click(90, 90, MouseButton::Left, false)
        .expect("click popup item");
    queue.roundtrip(&mut st).expect("drain popup click");

    // Newly entered popup must receive a motion event on the popup surface and
    // button press/release timestamps past GTK3's 500ms MENU_SHELL_TIMEOUT.
    assert!(
        st.pointer_motion_events
            .iter()
            .any(|(f, _, _)| f.as_ref() == Some(&popup.surface.id())),
        "expected wl_pointer.motion on popup surface: {:?}",
        st.pointer_motion_events
    );
    let press = st
        .pointer_buttons_with_pos
        .iter()
        .find(|e| {
            e.surface.as_ref() == Some(&popup.surface.id()) && e.state == 1
        })
        .expect("popup button press");
    let release = st
        .pointer_buttons_with_pos
        .iter()
        .find(|e| {
            e.surface.as_ref() == Some(&popup.surface.id()) && e.state == 0
        })
        .expect("popup button release");
    assert!(
        press.time.wrapping_sub(open_time) >= 500,
        "popup click timestamp must exceed 500ms MENU_SHELL_TIMEOUT: open={open_time} press={}",
        press.time
    );
    assert!(
        release.time > press.time,
        "popup release timestamp must be strictly after press: press={} release={}",
        press.time,
        release.time
    );
    drop((popup, main));
}

#[test]
fn headless_mapped_subsurfaces_exposed_as_popup_sub_and_removed_on_unmap() {
    let hc = Compositor::start(CompositorConfig {
        width: 800,
        height: 600,
        screenshots: false,
        private_bus: false,
        ..CompositorConfig::default()
    })
    .expect("start headless");

    let (_conn, mut queue, mut st) = connect_client(&hc.socket_path());
    let main =
        map_window(&mut queue, &mut st, "Main", 800, 600, 0x00112233, None);

    // Floating CSD dialog with shadow margins (20, 15).
    let qh = queue.handle();
    let dlg_surf = st.compositor.as_ref().unwrap().create_surface(&qh, ());
    let dlg_xdg =
        st.wm_base
            .as_ref()
            .unwrap()
            .get_xdg_surface(&dlg_surf, &qh, ());
    let dlg_tl = dlg_xdg.get_toplevel(&qh, ());
    dlg_tl.set_title("PopoverHost".into());
    dlg_tl.set_parent(Some(&main.toplevel));
    dlg_surf.commit();
    let before = st.configure_count;
    while st.configure_count == before {
        queue.roundtrip(&mut st).expect("wait dialog configure");
    }
    dlg_xdg.set_window_geometry(20, 15, 260, 170);
    let (_fd, _pd, dlg_buf) = create_solid_buffer(
        st.shm.as_ref().unwrap(),
        &qh,
        300,
        200,
        0x00445566,
    );
    dlg_surf.attach(Some(&dlg_buf), 0, 0);
    dlg_surf.damage_buffer(0, 0, 300, 200);
    dlg_surf.commit();
    queue.roundtrip(&mut st).expect("commit dialog");

    let dlg_bounds = hc
        .windows()
        .expect("wins")
        .into_iter()
        .find(|w| w.title == "PopoverHost")
        .unwrap()
        .bounds;

    // Create a mapped subsurface (mirroring GTK3 GtkPopover) and a nested child
    // subsurface, plus an unmapped subsurface (must NOT appear).
    let sub1_surf = st.compositor.as_ref().unwrap().create_surface(&qh, ());
    let sub1 = st.subcompositor.as_ref().unwrap().get_subsurface(
        &sub1_surf,
        &dlg_surf,
        &qh,
        (),
    );
    sub1.set_desync();
    sub1.set_position(30, 40);

    let sub2_surf = st.compositor.as_ref().unwrap().create_surface(&qh, ());
    let sub2 = st.subcompositor.as_ref().unwrap().get_subsurface(
        &sub2_surf,
        &sub1_surf,
        &qh,
        (),
    );
    sub2.set_desync();
    sub2.set_position(10, 12);

    let unmapped_surf = st.compositor.as_ref().unwrap().create_surface(&qh, ());
    let unmapped_sub = st.subcompositor.as_ref().unwrap().get_subsurface(
        &unmapped_surf,
        &dlg_surf,
        &qh,
        (),
    );
    unmapped_sub.set_desync();
    unmapped_sub.set_position(5, 5);

    dlg_surf.commit();
    let (_f1, _p1, b1) =
        create_solid_buffer(st.shm.as_ref().unwrap(), &qh, 100, 80, 0x00AA0000);
    sub1_surf.attach(Some(&b1), 0, 0);
    sub1_surf.damage_buffer(0, 0, 100, 80);
    sub1_surf.commit();
    let (_f2, _p2, b2) =
        create_solid_buffer(st.shm.as_ref().unwrap(), &qh, 40, 30, 0x0000AA00);
    sub2_surf.attach(Some(&b2), 0, 0);
    sub2_surf.damage_buffer(0, 0, 40, 30);
    sub2_surf.commit();
    queue.roundtrip(&mut st).expect("commit subsurfaces");

    let wins = hc.windows().expect("wins with subsurfaces");
    let subs: Vec<_> = wins
        .iter()
        .filter(|w| w.id.starts_with("popup-sub-"))
        .collect();
    assert_eq!(
        subs.len(),
        2,
        "only mapped subsurfaces should be exposed: {wins:?}"
    );
    assert_eq!(
        subs[0].bounds,
        [dlg_bounds[0] + 30, dlg_bounds[1] + 40, 100, 80]
    );
    assert_eq!(
        subs[1].bounds,
        [dlg_bounds[0] + 40, dlg_bounds[1] + 52, 40, 30]
    );
    assert_eq!(subs[0].pid, std::process::id());
    assert_eq!(subs[1].pid, std::process::id());
    assert_eq!(subs[0].title, "");
    assert_eq!(subs[1].title, "");
    assert!(!subs[0].focused);
    assert!(subs[1].focused);

    // Unmap child subsurface -> only parent subsurface remains.
    sub2_surf.attach(None, 0, 0);
    sub2_surf.commit();
    queue.roundtrip(&mut st).expect("unmap sub2");
    let subs_after_1: Vec<_> = hc
        .windows()
        .expect("wins after unmap sub2")
        .into_iter()
        .filter(|w| w.id.starts_with("popup-sub-"))
        .collect();
    assert_eq!(subs_after_1.len(), 1);
    assert_eq!(
        subs_after_1[0].bounds,
        [dlg_bounds[0] + 30, dlg_bounds[1] + 40, 100, 80]
    );
    assert!(subs_after_1[0].focused);

    // Unmap parent subsurface -> no popup-sub-* entries remain.
    sub1_surf.attach(None, 0, 0);
    sub1_surf.commit();
    queue.roundtrip(&mut st).expect("unmap sub1");
    let subs_after_2: Vec<_> = hc
        .windows()
        .expect("wins after unmap sub1")
        .into_iter()
        .filter(|w| w.id.starts_with("popup-sub-"))
        .collect();
    assert!(
        subs_after_2.is_empty(),
        "expected 0 subsurfaces: {subs_after_2:?}"
    );

    drop((
        unmapped_sub,
        unmapped_surf,
        sub2,
        sub2_surf,
        b2,
        sub1,
        sub1_surf,
        b1,
        dlg_tl,
        dlg_xdg,
        dlg_surf,
        dlg_buf,
        main,
    ));
}

#[test]
fn headless_nested_popup_before_parent_commit_uses_server_state_offset() {
    let hc = Compositor::start(CompositorConfig {
        width: 640,
        height: 480,
        screenshots: false,
        private_bus: false,
        ..CompositorConfig::default()
    })
    .expect("start headless");

    let (_conn, mut queue, mut st) = connect_client(&hc.socket_path());
    let main =
        map_window(&mut queue, &mut st, "Main", 640, 480, 0x00112233, None);
    let dlg = map_window(
        &mut queue,
        &mut st,
        "Dialog",
        300,
        200,
        0x00445566,
        Some(&main.toplevel),
    );

    // Create parent popup at x=200 on Dialog (loc_x=170), configure it, but DO
    // NOT commit its acked buffer before creating the nested child popup.
    let qh = queue.handle();
    let wm = st.wm_base.clone().unwrap();
    let pos1 = wm.create_positioner(&qh, ());
    pos1.set_size(100, 50);
    pos1.set_anchor_rect(200, 50, 1, 1);
    pos1.set_anchor(xdg_positioner::Anchor::TopLeft);
    pos1.set_gravity(xdg_positioner::Gravity::BottomRight);
    let p1_surf = st.compositor.as_ref().unwrap().create_surface(&qh, ());
    let p1_xdg = wm.get_xdg_surface(&p1_surf, &qh, ());
    let p1 = p1_xdg.get_popup(Some(&dlg.xdg_surface), &pos1, &qh, ());
    pos1.destroy();
    p1_surf.commit();
    queue
        .roundtrip(&mut st)
        .expect("configure p1 without buffer commit");

    st.popup_configs.clear();
    let pos2 = wm.create_positioner(&qh, ());
    pos2.set_size(120, 50);
    pos2.set_anchor_rect(220, 10, 1, 1);
    pos2.set_anchor(xdg_positioner::Anchor::TopLeft);
    pos2.set_gravity(xdg_positioner::Gravity::BottomRight);
    pos2.set_constraint_adjustment(
        xdg_positioner::ConstraintAdjustment::SlideX,
    );
    let p2_surf = st.compositor.as_ref().unwrap().create_surface(&qh, ());
    let p2_xdg = wm.get_xdg_surface(&p2_surf, &qh, ());
    let p2 = p2_xdg.get_popup(Some(&p1_xdg), &pos2, &qh, ());
    pos2.destroy();
    p2_surf.commit();
    queue.roundtrip(&mut st).expect("configure p2");

    let &(nx, _, nw, _) = st.popup_configs.last().expect("p2 config");
    assert!(
        170 + 200 + nx + nw <= 640 && 170 + 200 + nx >= 0,
        "nested popup before parent commit must still respect server-state parent offset: nx={nx} nw={nw}"
    );
    drop((p2, p2_xdg, p2_surf, p1, p1_xdg, p1_surf, dlg, main));
}

#[test]
fn visible_preview_window_maps_and_renders_to_host_compositor() {
    let outer = Compositor::start(CompositorConfig {
        width: 400,
        height: 300,
        headless: true,
        screenshots: true,
        private_bus: false,
        ..Default::default()
    })
    .expect("start outer host compositor");

    let inner = Compositor::start(CompositorConfig {
        width: 320,
        height: 240,
        headless: false,
        screenshots: true,
        private_bus: false,
        title: "Bombadil — PreviewTest".into(),
        host_wayland_socket: Some(outer.socket_path()),
        ..Default::default()
    })
    .expect("start inner visible compositor");

    // Outer host compositor should immediately see the mapped preview toplevel.
    let deadline = Instant::now() + Duration::from_secs(3);
    let mut found_preview = None;
    while Instant::now() < deadline {
        let ws = outer.windows().expect("outer windows");
        if let Some(w) = ws
            .into_iter()
            .find(|w| w.title == "Bombadil — PreviewTest" && w.is_visible())
        {
            found_preview = Some(w);
            break;
        }
        outer.wait_for_frame(outer.visual_seq(), Duration::from_millis(20));
    }
    let preview_win = found_preview.expect("preview window mapped on host");
    // Outer compositor configures the first toplevel to its output size (400x300),
    // and PreviewWindow scales its 320x240 buffer cleanly via wp_viewporter.
    assert_eq!(preview_win.bounds[2], 400);
    assert_eq!(preview_win.bounds[3], 300);

    let outer_before = outer
        .screenshot()
        .expect("outer screenshot before")
        .expect("outer blob before");

    // Launch a client inside the inner compositor drawing a solid red frame.
    let (_conn, mut queue, mut st) = connect_client(&inner.socket_path());
    let seq_outer_before = outer.visual_seq();
    let app_win =
        map_window(&mut queue, &mut st, "RedApp", 200, 150, 0x00FF_0000, None);

    // Wait for the inner frame to be presented to the outer host compositor.
    assert!(
        outer.wait_for_frame(seq_outer_before, Duration::from_secs(3)),
        "outer host compositor did not receive preview frame update"
    );

    let outer_after = outer
        .screenshot()
        .expect("outer screenshot after")
        .expect("outer blob after");
    assert_ne!(
        outer_before.bytes.as_slice(),
        outer_after.bytes.as_slice(),
        "outer host screenshot must change after inner app renders"
    );

    drop(app_win);
    drop(inner);

    // Dropping the inner compositor should cleanly unmap its preview window.
    let dl = Instant::now() + Duration::from_secs(3);
    while Instant::now() < dl {
        if outer.windows().expect("outer windows").is_empty() {
            break;
        }
        thread::sleep(Duration::from_millis(10));
    }
    assert!(
        outer.windows().expect("outer windows").is_empty(),
        "preview window should disappear when inner compositor drops"
    );
}

#[test]
fn visible_mode_errors_clearly_when_host_socket_unreachable() {
    let dir = tempfile::tempdir().expect("tempdir");
    let missing = dir.path().join("no-such-wayland-socket");
    let err = Compositor::start(CompositorConfig {
        width: 320,
        height: 240,
        headless: false,
        private_bus: false,
        host_wayland_socket: Some(missing),
        ..Default::default()
    })
    .err()
    .expect("visible mode with unreachable socket must fail");
    let msg = format!("{err:#}");
    assert!(
        msg.contains("host Wayland display") || msg.contains("WAYLAND_DISPLAY"),
        "expected clear Wayland error, got: {msg}"
    );
}

#[test]
fn cli_run_without_headless_errors_clearly_when_wayland_display_unset() {
    let out = std::process::Command::new(env!("CARGO_BIN_EXE_bombadil-linux"))
        .args(["run", "--", "true"])
        .env_remove("WAYLAND_DISPLAY")
        .output()
        .expect("run bombadil-linux");
    assert!(
        !out.status.success(),
        "expected non-zero exit without WAYLAND_DISPLAY"
    );
    let stderr = String::from_utf8_lossy(&out.stderr);
    assert!(
        stderr.contains("WAYLAND_DISPLAY") && stderr.contains("--headless"),
        "expected clear error mentioning WAYLAND_DISPLAY and --headless, got: {stderr}"
    );
}
