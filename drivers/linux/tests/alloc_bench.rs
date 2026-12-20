//! Allocation & stage-latency profiler for `bombadil-linux` headless mode.
//!
//! Run with:
//! `cargo test --release --manifest-path drivers/linux/Cargo.toml --test alloc_bench -- --ignored --nocapture`

use std::{
    alloc::{GlobalAlloc, Layout, System},
    fs::File,
    io::{Seek, SeekFrom, Write},
    os::fd::AsFd,
    os::unix::net::UnixStream,
    sync::atomic::{AtomicU64, Ordering},
    time::Instant,
};

use bombadil_linux::{
    compositor::{Compositor, CompositorConfig},
    model::{Key, MouseButton},
};
use wayland_client::{
    Connection, Dispatch, EventQueue, QueueHandle,
    protocol::{
        wl_buffer::WlBuffer,
        wl_compositor::WlCompositor,
        wl_keyboard::WlKeyboard,
        wl_pointer::WlPointer,
        wl_registry::{self, WlRegistry},
        wl_seat::{self, WlSeat},
        wl_shm::{Format as ShmFormat, WlShm},
        wl_shm_pool::WlShmPool,
        wl_surface::WlSurface,
    },
};
use wayland_protocols::xdg::shell::client::{
    xdg_surface::{self, XdgSurface},
    xdg_toplevel::XdgToplevel,
    xdg_wm_base::{self, XdgWmBase},
};

struct CountingAlloc;

static ALLOC_COUNT: AtomicU64 = AtomicU64::new(0);
static ALLOC_BYTES: AtomicU64 = AtomicU64::new(0);
static REALLOC_COUNT: AtomicU64 = AtomicU64::new(0);

unsafe impl GlobalAlloc for CountingAlloc {
    unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
        ALLOC_COUNT.fetch_add(1, Ordering::Relaxed);
        ALLOC_BYTES.fetch_add(layout.size() as u64, Ordering::Relaxed);
        unsafe { System.alloc(layout) }
    }

    unsafe fn dealloc(&self, ptr: *mut u8, layout: Layout) {
        unsafe { System.dealloc(ptr, layout) }
    }

    unsafe fn alloc_zeroed(&self, layout: Layout) -> *mut u8 {
        ALLOC_COUNT.fetch_add(1, Ordering::Relaxed);
        ALLOC_BYTES.fetch_add(layout.size() as u64, Ordering::Relaxed);
        unsafe { System.alloc_zeroed(layout) }
    }

    unsafe fn realloc(
        &self,
        ptr: *mut u8,
        layout: Layout,
        new_size: usize,
    ) -> *mut u8 {
        REALLOC_COUNT.fetch_add(1, Ordering::Relaxed);
        ALLOC_BYTES.fetch_add(new_size as u64, Ordering::Relaxed);
        unsafe { System.realloc(ptr, layout, new_size) }
    }
}

#[global_allocator]
static GLOBAL: CountingAlloc = CountingAlloc;

fn snap() -> (u64, u64, u64) {
    (
        ALLOC_COUNT.load(Ordering::Relaxed),
        REALLOC_COUNT.load(Ordering::Relaxed),
        ALLOC_BYTES.load(Ordering::Relaxed),
    )
}

fn measure_alloc(label: &str, iters: usize, mut f: impl FnMut()) {
    // Warm up 1 iteration outside measurement.
    f();
    let (a0, r0, b0) = snap();
    let t0 = Instant::now();
    for _ in 0..iters {
        f();
    }
    let dt_us = t0.elapsed().as_secs_f64() * 1_000_000.0 / iters as f64;
    let (a1, r1, b1) = snap();
    let allocs = (a1 - a0) as f64 / iters as f64;
    let reallocs = (r1 - r0) as f64 / iters as f64;
    let bytes = (b1 - b0) as f64 / iters as f64;
    eprintln!(
        "{label:32} | {dt_us:9.1} µs/op | allocs={allocs:7.1} reallocs={reallocs:5.1} | bytes={bytes:10.1} B/op"
    );
}

#[derive(Default)]
struct MiniClient {
    compositor: Option<WlCompositor>,
    shm: Option<WlShm>,
    wm_base: Option<XdgWmBase>,
    seat: Option<WlSeat>,
    pointer: Option<WlPointer>,
    keyboard: Option<WlKeyboard>,
    configured: bool,
}

impl Dispatch<WlRegistry, ()> for MiniClient {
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
                "wl_compositor" => {
                    st.compositor = Some(reg.bind(name, version.min(5), qh, ()))
                }
                "wl_shm" => {
                    st.shm = Some(reg.bind(name, version.min(1), qh, ()))
                }
                "xdg_wm_base" => {
                    st.wm_base = Some(reg.bind(name, version.min(4), qh, ()))
                }
                "wl_seat" => {
                    st.seat = Some(reg.bind(name, version.min(7), qh, ()))
                }
                _ => {}
            }
        }
    }
}

impl Dispatch<XdgWmBase, ()> for MiniClient {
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

impl Dispatch<XdgSurface, ()> for MiniClient {
    fn event(
        st: &mut Self,
        s: &XdgSurface,
        ev: xdg_surface::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        if let xdg_surface::Event::Configure { serial } = ev {
            s.ack_configure(serial);
            st.configured = true;
        }
    }
}

impl Dispatch<WlSeat, ()> for MiniClient {
    fn event(
        st: &mut Self,
        seat: &WlSeat,
        ev: wl_seat::Event,
        _: &(),
        _: &Connection,
        qh: &QueueHandle<Self>,
    ) {
        if let wl_seat::Event::Capabilities { capabilities } = ev {
            let c = wl_seat::Capability::from_bits_truncate(u32::from(
                capabilities,
            ));
            if c.contains(wl_seat::Capability::Pointer) && st.pointer.is_none()
            {
                st.pointer = Some(seat.get_pointer(qh, ()));
            }
            if c.contains(wl_seat::Capability::Keyboard)
                && st.keyboard.is_none()
            {
                st.keyboard = Some(seat.get_keyboard(qh, ()));
            }
        }
    }
}

macro_rules! noop {
    ($($t:ty),*) => {$(
        impl Dispatch<$t, ()> for MiniClient {
            fn event(_: &mut Self, _: &$t, _: <$t as wayland_client::Proxy>::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {}
        }
    )*};
}
noop!(
    WlCompositor,
    WlSurface,
    WlShm,
    WlShmPool,
    WlBuffer,
    XdgToplevel,
    WlPointer,
    WlKeyboard
);

fn make_buf(
    shm: &WlShm,
    qh: &QueueHandle<MiniClient>,
    w: i32,
    h: i32,
    xrgb: u32,
) -> (File, WlShmPool, WlBuffer) {
    let stride = w * 4;
    let size = (stride * h) as usize;
    let mut f = tempfile::tempfile().unwrap();
    let px = xrgb.to_ne_bytes();
    let row: Vec<u8> = (0..w).flat_map(|_| px).collect();
    for _ in 0..h {
        f.write_all(&row).unwrap();
    }
    f.flush().unwrap();
    f.seek(SeekFrom::Start(0)).unwrap();
    let pool = shm.create_pool(f.as_fd(), size as i32, qh, ());
    let buf = pool.create_buffer(0, w, h, stride, ShmFormat::Xrgb8888, qh, ());
    (f, pool, buf)
}

#[test]
#[ignore]
fn profile_allocations_and_hotpaths() {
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

    let stream = UnixStream::connect(hc.socket_path()).unwrap();
    let conn = Connection::from_socket(stream).unwrap();
    let mut q: EventQueue<MiniClient> = conn.new_event_queue();
    let qh = q.handle();
    let _reg = conn.display().get_registry(&qh, ());
    let mut st = MiniClient::default();
    q.roundtrip(&mut st).unwrap();
    q.roundtrip(&mut st).unwrap();

    let surf = st.compositor.as_ref().unwrap().create_surface(&qh, ());
    let xs = st.wm_base.as_ref().unwrap().get_xdg_surface(&surf, &qh, ());
    let tl = xs.get_toplevel(&qh, ());
    tl.set_title("AllocBench".into());
    surf.commit();
    while !st.configured {
        q.roundtrip(&mut st).unwrap();
    }
    let (_fa, _pa, ba) =
        make_buf(st.shm.as_ref().unwrap(), &qh, 1280, 720, 0x00CC_4422);
    let (_fb, _pb, bb) =
        make_buf(st.shm.as_ref().unwrap(), &qh, 1280, 720, 0x0022_88CC);
    surf.attach(Some(&ba), 0, 0);
    surf.damage_buffer(0, 0, 1280, 720);
    surf.commit();
    q.roundtrip(&mut st).unwrap();

    // Measure startup allocations too.
    measure_alloc("Compositor::start(nobus)", 5, || {
        let _c = Compositor::start(CompositorConfig {
            width: 1280,
            height: 720,
            screenshots: true,
            screenshot_quality: 50,
            private_bus: false,
            isolate_xdg: true,
            ..Default::default()
        })
        .unwrap();
    });

    measure_alloc("windows()", 200, || {
        let _ = hc.windows().unwrap();
    });
    measure_alloc("active_window()", 200, || {
        let _ = hc.active_window().unwrap();
    });
    measure_alloc("hover()", 100, || {
        hc.hover(400, 300).unwrap();
    });
    q.roundtrip(&mut st).unwrap();
    measure_alloc("click()", 100, || {
        hc.click(400, 300, MouseButton::Left, false).unwrap();
    });
    q.roundtrip(&mut st).unwrap();
    measure_alloc("scroll()", 100, || {
        hc.scroll(400, 300, 0.0, 30.0).unwrap();
    });
    q.roundtrip(&mut st).unwrap();
    measure_alloc("press_chord(Ctrl+A)", 100, || {
        hc.press_chord(&[Key::Ctrl, Key::A]).unwrap();
    });
    q.roundtrip(&mut st).unwrap();
    measure_alloc("type_text(ASCII 17ch)", 50, || {
        hc.type_text("hello world 12345").unwrap();
        q.roundtrip(&mut st).unwrap();
    });
    measure_alloc("type_text(UTF8 cached)", 50, || {
        hc.type_text("café").unwrap();
        q.roundtrip(&mut st).unwrap();
    });
    measure_alloc("type_text(UTF8 new keymap)", 20, || {
        hc.type_text("café").unwrap();
        q.roundtrip(&mut st).unwrap();
        hc.type_text("über").unwrap();
        q.roundtrip(&mut st).unwrap();
    });

    // Warm up screenshot offscreen buffer.
    let _ = hc.screenshot_with_meta().unwrap();
    measure_alloc("screenshot (cached hit)", 200, || {
        let (_, hit) = hc.screenshot_with_meta().unwrap();
        assert!(hit);
    });

    let mut flip = true;
    measure_alloc("screenshot (100x30 dmg+JPEG)", 25, || {
        flip = !flip;
        let b = if flip { &ba } else { &bb };
        surf.attach(Some(b), 0, 0);
        surf.damage_buffer(100, 100, 100, 30);
        surf.commit();
        q.roundtrip(&mut st).unwrap();
        let (_, hit) = hc.screenshot_with_meta().unwrap();
        assert!(!hit);
    });

    measure_alloc("screenshot (full dmg+JPEG)", 25, || {
        flip = !flip;
        let b = if flip { &ba } else { &bb };
        surf.attach(Some(b), 0, 0);
        surf.damage_buffer(0, 0, 1280, 720);
        surf.commit();
        q.roundtrip(&mut st).unwrap();
        let (_, hit) = hc.screenshot_with_meta().unwrap();
        assert!(!hit);
    });

    // Measure standalone frame_hash vs jpeg_encoder on a 1280x720 RGBA buffer!
    let dummy_rgba = vec![0x7Au8; 1280 * 720 * 4];
    measure_alloc("standalone SipHash 3.68MB", 50, || {
        use std::hash::{DefaultHasher, Hasher};
        let mut h = DefaultHasher::new();
        h.write(&dummy_rgba);
        std::hint::black_box(h.finish());
    });
    measure_alloc("standalone FxHash64 3.68MB", 50, || {
        let mut h = 0u64;
        for &chunk in dummy_rgba.as_chunks::<8>().0 {
            let w = u64::from_ne_bytes(chunk);
            h = (h.rotate_left(5) ^ w).wrapping_mul(0x517cc1b727220a95);
        }
        std::hint::black_box(h);
    });
    measure_alloc("standalone JPEG Q50 1280x720", 30, || {
        let mut out = Vec::with_capacity(32 * 1024);
        let mut enc = jpeg_encoder::Encoder::new(&mut out, 50);
        enc.set_sampling_factor(jpeg_encoder::SamplingFactor::F_2_2);
        enc.encode(&dummy_rgba, 1280, 720, jpeg_encoder::ColorType::Rgba)
            .unwrap();
        std::hint::black_box(out);
    });
}
