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
    headless::{HeadlessCompositor, HeadlessConfig, parse_size},
    model::{Key, MouseButton},
};
use wayland_client::{
    Connection, Dispatch, EventQueue, QueueHandle,
    protocol::{
        wl_buffer::WlBuffer,
        wl_compositor::WlCompositor,
        wl_keyboard::{self, WlKeyboard},
        wl_pointer::{self, WlPointer},
        wl_registry::{self, WlRegistry},
        wl_seat::{self, WlSeat},
        wl_shm::{Format as ShmFormat, WlShm},
        wl_shm_pool::WlShmPool,
        wl_surface::WlSurface,
    },
};
use wayland_protocols::xdg::shell::client::{
    xdg_surface::{self, XdgSurface},
    xdg_toplevel::{self, XdgToplevel},
    xdg_wm_base::{self, XdgWmBase},
};

#[derive(Default)]
struct ClientApp {
    compositor: Option<WlCompositor>,
    shm: Option<WlShm>,
    wm_base: Option<XdgWmBase>,
    seat: Option<WlSeat>,
    pointer: Option<WlPointer>,
    keyboard: Option<WlKeyboard>,
    configured_sizes: Vec<(i32, i32)>,
    configure_count: usize,
    pointer_entered: bool,
    pointer_motions: Vec<(f64, f64)>,
    pointer_buttons: Vec<(u32, u32)>,
    pointer_axes: Vec<(u32, f64)>,
    keymaps_received: usize,
    keys_received: Vec<(u32, u32)>,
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
                "wl_shm" if st.shm.is_none() => {
                    st.shm = Some(reg.bind(name, version.min(1), qh, ()));
                }
                "xdg_wm_base" if st.wm_base.is_none() => {
                    st.wm_base = Some(reg.bind(name, version.min(4), qh, ()));
                }
                "wl_seat" if st.seat.is_none() => {
                    st.seat = Some(reg.bind(name, version.min(7), qh, ()));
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
        _: &XdgToplevel,
        ev: xdg_toplevel::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        if let xdg_toplevel::Event::Configure { width, height, .. } = ev {
            st.configured_sizes.push((width, height));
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
                surface_x,
                surface_y,
                ..
            } => {
                st.pointer_entered = true;
                st.pointer_motions.push((surface_x, surface_y));
            }
            wl_pointer::Event::Motion {
                surface_x,
                surface_y,
                ..
            } => {
                st.pointer_motions.push((surface_x, surface_y));
            }
            wl_pointer::Event::Button { button, state, .. } => {
                st.pointer_buttons.push((button, u32::from(state)));
            }
            wl_pointer::Event::Axis { axis, value, .. } => {
                st.pointer_axes.push((u32::from(axis), value));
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
            wl_keyboard::Event::Key { key, state, .. } => {
                st.keys_received.push((key, u32::from(state)));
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

noop_dispatch!(WlCompositor, WlSurface, WlShm, WlShmPool, WlBuffer);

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
    let hc = HeadlessCompositor::start(HeadlessConfig {
        width: 640,
        height: 480,
        screenshots: true,
        screenshot_quality: 90,
        private_bus: false,
        isolate_xdg: true,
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
    let hc = HeadlessCompositor::start(HeadlessConfig {
        width: 640,
        height: 480,
        screenshots: false,
        private_bus: false,
        ..HeadlessConfig::default()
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
    let hc1 = HeadlessCompositor::start(HeadlessConfig {
        screenshots: false,
        private_bus: true,
        ..HeadlessConfig::default()
    })
    .expect("start hc1");
    let hc2 = HeadlessCompositor::start(HeadlessConfig {
        screenshots: false,
        private_bus: true,
        ..HeadlessConfig::default()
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
                let hc = HeadlessCompositor::start(HeadlessConfig {
                    width: 320,
                    height: 240,
                    screenshots: true,
                    screenshot_quality: 60,
                    private_bus: true,
                    isolate_xdg: true,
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
    let hc = HeadlessCompositor::start(HeadlessConfig {
        width: 1280,
        height: 720,
        screenshots: false,
        private_bus: false,
        ..HeadlessConfig::default()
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
    let hc = HeadlessCompositor::start(HeadlessConfig {
        width: 320,
        height: 240,
        screenshots: true,
        screenshot_quality: 75,
        private_bus: false,
        isolate_xdg: true,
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
        let hc = HeadlessCompositor::start(HeadlessConfig {
            private_bus: false,
            ..HeadlessConfig::default()
        })
        .unwrap();
        start_nobus
            .push((t0.elapsed().as_secs_f64() * 1000.0, hc.startup_timings()));
    }
    for _ in 0..5 {
        let t0 = Instant::now();
        let hc = HeadlessCompositor::start(HeadlessConfig {
            private_bus: true,
            ..HeadlessConfig::default()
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
    let hc = HeadlessCompositor::start(HeadlessConfig {
        width: 1280,
        height: 720,
        screenshots: true,
        screenshot_quality: 50,
        private_bus: false,
        isolate_xdg: true,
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
