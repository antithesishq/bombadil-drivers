use std::{
    fmt::Write as _,
    io::{Seek, SeekFrom, Write},
    os::fd::AsFd,
    time::Instant,
};

use anyhow::{Context, Result, bail, ensure};
use wayland_client::{
    Connection, Dispatch, EventQueue, QueueHandle,
    protocol::{
        wl_keyboard::KeymapFormat,
        wl_pointer::{Axis, AxisSource, ButtonState as Bs},
        wl_registry::{self, WlRegistry},
        wl_seat::WlSeat,
    },
};
use wayland_protocols_misc::zwp_virtual_keyboard_v1::client::{
    zwp_virtual_keyboard_manager_v1::ZwpVirtualKeyboardManagerV1 as KbdMgr,
    zwp_virtual_keyboard_v1::ZwpVirtualKeyboardV1 as VirtKbd,
};
use wayland_protocols_wlr::virtual_pointer::v1::client::{
    zwlr_virtual_pointer_manager_v1::ZwlrVirtualPointerManagerV1 as PtrMgr,
    zwlr_virtual_pointer_v1::ZwlrVirtualPointerV1 as VirtPtr,
};

use crate::{
    compositor::Monitor,
    model::{Key, MouseButton},
    screenshot::create_memfd,
    wl_noop,
};

/// Pure black-box virtual pointer & keyboard over Wayland protocols.
pub struct WaylandInput {
    conn: Connection,
    queue: EventQueue<WlState>,
    state: WlState,
    ptr: VirtPtr,
    kbd: VirtKbd,
    epoch: Instant,
    mods: u32,
}

#[derive(Default)]
struct WlState {
    seat: Option<WlSeat>,
    ptr: Option<PtrMgr>,
    kbd: Option<KbdMgr>,
}

impl Dispatch<WlRegistry, ()> for WlState {
    fn event(
        s: &mut Self,
        r: &WlRegistry,
        ev: wl_registry::Event,
        _: &(),
        _: &Connection,
        qh: &QueueHandle<Self>,
    ) {
        if let wl_registry::Event::Global {
            name: n,
            interface: i,
            version: v,
        } = ev
        {
            match i.as_str() {
                "wl_seat" if s.seat.is_none() => {
                    s.seat = Some(r.bind(n, v.min(7), qh, ()))
                }
                "zwlr_virtual_pointer_manager_v1" if s.ptr.is_none() => {
                    s.ptr = Some(r.bind(n, v.min(2), qh, ()))
                }
                "zwp_virtual_keyboard_manager_v1" if s.kbd.is_none() => {
                    s.kbd = Some(r.bind(n, v.min(1), qh, ()))
                }
                _ => {}
            }
        }
    }
}

wl_noop!(WlState; WlSeat, PtrMgr, VirtPtr, KbdMgr, VirtKbd);

impl WaylandInput {
    pub fn connect() -> Result<Self> {
        let conn = Connection::connect_to_env().context("Wayland input")?;
        let mut queue = conn.new_event_queue::<WlState>();
        let qh = queue.handle();
        let _reg = conn.display().get_registry(&qh, ());
        let mut state = WlState::default();
        queue.roundtrip(&mut state)?;
        let seat = state.seat.as_ref().context("no wl_seat")?;
        let pm = state.ptr.as_ref().context("no virtual pointer")?;
        let km_mgr = state.kbd.as_ref().context("no virtual keyboard")?;
        let ptr = pm.create_virtual_pointer(Some(seat), &qh, ());
        let kbd = km_mgr.create_virtual_keyboard(seat, &qh, ());
        let km = build_xkb_keymap();
        let mut f = create_memfd("bombadil-keymap")?;
        f.write_all(km.as_bytes())?;
        f.seek(SeekFrom::Start(0))?;
        kbd.keymap(KeymapFormat::XkbV1 as u32, f.as_fd(), km.len() as u32);
        queue.roundtrip(&mut state)?;
        Ok(Self {
            conn,
            queue,
            state,
            ptr,
            kbd,
            epoch: Instant::now(),
            mods: 0,
        })
    }

    fn ts(&self) -> u32 {
        self.epoch.elapsed().as_millis() as u32
    }

    fn sync(&mut self) -> Result<()> {
        self.conn.flush()?;
        self.queue.roundtrip(&mut self.state)?;
        Ok(())
    }

    fn mov(&mut self, x: i64, y: i64, m: &Monitor) -> Result<()> {
        let (w, h) = (i64::from(m.width), i64::from(m.height));
        ensure!(
            w > 0 && h > 0 && x >= 0 && y >= 0 && x < w && y < h,
            "coords"
        );
        self.ptr.motion_absolute(
            self.ts(),
            x as u32,
            y as u32,
            w as u32,
            h as u32,
        );
        self.ptr.frame();
        Ok(())
    }

    fn key(&mut self, c: u32, down: bool) {
        self.kbd.key(self.ts(), c, u32::from(down));
        let bit = match c {
            42 => 1,
            29 => 4,
            56 => 8,
            125 => 64,
            _ => 0,
        };
        if bit != 0 {
            if down {
                self.mods |= bit;
            } else {
                self.mods &= !bit;
            }
            self.kbd.modifiers(self.mods, 0, 0, 0);
        }
    }

    pub fn click(
        &mut self,
        x: i64,
        y: i64,
        m: &Monitor,
        btn: MouseButton,
        dbl: bool,
    ) -> Result<()> {
        self.mov(x, y, m)?;
        let (code, t) = (btn as u32, self.ts());
        for i in 0..u32::from(dbl) + 1 {
            let b = t.wrapping_add(i * 2);
            self.ptr.button(b, code, Bs::Pressed);
            self.ptr.frame();
            self.ptr.button(b.wrapping_add(1), code, Bs::Released);
            self.ptr.frame();
        }
        self.sync()
    }

    pub fn scroll(
        &mut self,
        x: i64,
        y: i64,
        m: &Monitor,
        dx: f64,
        dy: f64,
    ) -> Result<()> {
        self.mov(x, y, m)?;
        let t = self.ts();
        self.ptr.axis_source(AxisSource::Wheel);
        if dy.abs() > f64::EPSILON {
            self.ptr.axis(t, Axis::VerticalScroll, dy);
        }
        if dx.abs() > f64::EPSILON {
            self.ptr.axis(t, Axis::HorizontalScroll, dx);
        }
        self.ptr.frame();
        self.sync()
    }

    pub fn hover(&mut self, x: i64, y: i64, m: &Monitor) -> Result<()> {
        self.mov(x, y, m)?;
        self.sync()
    }

    pub fn press_chord(&mut self, keys: &[Key]) -> Result<()> {
        keys.iter()
            .for_each(|k| self.key(u32::from(k.code()), true));
        keys.iter()
            .rev()
            .for_each(|k| self.key(u32::from(k.code()), false));
        self.sync()
    }

    pub fn type_text(&mut self, text: &str) -> Result<()> {
        let mut shifted = false;
        for b in text.bytes() {
            let (c, need) = ascii_to_evdev(b)?;
            if need != shifted {
                self.key(42, need);
                shifted = need;
            }
            self.key(c, true);
            self.key(c, false);
        }
        if shifted {
            self.key(42, false);
        }
        self.sync()
    }

    pub fn replace_text(&mut self, text: &str) -> Result<()> {
        self.press_chord(&[Key::Ctrl, Key::A])?;
        if text.is_empty() {
            self.press_chord(&[Key::Backspace])
        } else {
            self.type_text(text)
        }
    }
}

impl Drop for WaylandInput {
    fn drop(&mut self) {
        self.ptr.destroy();
        self.kbd.destroy();
        let _ = self.conn.flush();
    }
}

const ASCII_ROWS: &[(u32, &[u8], &[u8])] = &[
    (2, b"1234567890-=", b"!@#$%^&*()_+"),
    (16, b"qwertyuiop[]", b"QWERTYUIOP{}"),
    (30, b"asdfghjkl;'`", b"ASDFGHJKL:\"~"),
    (43, b"\\zxcvbnm,./", b"|ZXCVBNM<>?"),
    (57, b" ", b" "),
];

const PUNCT: &str = "!exclam \"quotedbl #numbersign $dollar %percent &ampersand \
'apostrophe (parenleft )parenright *asterisk +plus ,comma -minus .period /slash \
:colon ;semicolon <less =equal >greater ?question @at [bracketleft \\backslash \
]bracketright ^asciicircum _underscore `grave {braceleft |bar }braceright ~asciitilde";

const SPECIALS: &str = "1:Escape 14:BackSpace 15:Tab 28:Return 29:Control_L 42:Shift_L \
56:Alt_L 59:F1 60:F2 61:F3 62:F4 63:F5 64:F6 65:F7 66:F8 67:F9 68:F10 87:F11 88:F12 \
102:Home 103:Up 104:Prior 105:Left 106:Right 107:End 108:Down 109:Next 111:Delete 125:Super_L";

pub(crate) fn ascii_to_evdev(byte: u8) -> Result<(u32, bool)> {
    for &(base, lo, hi) in ASCII_ROWS {
        if let Some(i) = lo.iter().position(|&c| c == byte) {
            return Ok((base + i as u32, false));
        }
        if let Some(i) = hi.iter().position(|&c| c == byte) {
            return Ok((base + i as u32, true));
        }
    }
    bail!("unsupported byte 0x{byte:02x}")
}

fn xkb_sym(b: u8) -> String {
    if b == b' ' {
        return "space".into();
    }
    PUNCT
        .split(' ')
        .find(|t| t.as_bytes()[0] == b)
        .map_or_else(|| (b as char).into(), |t| t[1..].into())
}

fn build_xkb_keymap() -> String {
    let (mut codes, mut syms) = (String::new(), String::new());
    let mut push = |c: u32, s: &str| {
        let _ = writeln!(codes, "<K{c:03}> = {};", c + 8);
        let _ = writeln!(syms, "key <K{c:03}> {{ [ {s} ] }};");
    };
    for &(base, lo, hi) in ASCII_ROWS {
        for i in 0..lo.len() {
            let (a, b) = (xkb_sym(lo[i]), xkb_sym(hi[i]));
            let s = if a == b { a } else { format!("{a}, {b}") };
            push(base + i as u32, &s);
        }
    }
    for tok in SPECIALS.split(' ') {
        let (c, n) = tok.split_once(':').unwrap();
        push(c.parse().unwrap(), n);
    }
    format!(
        "xkb_keymap {{\nxkb_keycodes \"evdev_us\" {{ minimum = 8; maximum = 255;\n{codes}}};\n\
         xkb_types \"minimal\" {{ virtual_modifiers NumLock, Alt, LevelThree;\n\
         type \"ONE_LEVEL\" {{ modifiers = none; level_name[Level1] = \"Any\"; }};\n\
         type \"TWO_LEVEL\" {{ modifiers = Shift; map[Shift] = Level2; level_name[Level1] = \"Base\"; level_name[Level2] = \"Shift\"; }};\n\
         type \"ALPHABETIC\" {{ modifiers = Shift + Lock; map[Shift] = Level2; map[Lock] = Level2; level_name[Level1] = \"Base\"; level_name[Level2] = \"Caps\"; }}; }};\n\
         xkb_compatibility \"minimal\" {{ interpret Any + AnyOf(all) {{ action = SetMods(modifiers=modMapMods, clearLocks); }}; }};\n\
         xkb_symbols \"us_minimal\" {{\n{syms}modifier_map Shift {{<K042>}}; modifier_map Control {{<K029>}}; modifier_map Mod1 {{<K056>}}; modifier_map Mod4 {{<K125>}}; }}; }};\n"
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ascii_to_evdev_covers_all_printable_ascii() {
        let km = build_xkb_keymap();
        for b in 0x20_u8..=0x7E {
            assert!(
                km.contains(&format!(
                    "= {};",
                    ascii_to_evdev(b).unwrap().0 + 8
                ))
            );
        }
        assert!(
            ascii_to_evdev(b'\n').is_err() && ascii_to_evdev(0x7F).is_err()
        );
    }

    #[test]
    fn every_model_key_is_present_in_xkb_keymap() {
        let km = build_xkb_keymap();
        for &k in Key::ALL {
            assert!(km.contains(&format!("= {};", u32::from(k.code()) + 8)));
        }
    }
}
