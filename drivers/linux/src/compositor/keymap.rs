use std::fmt::Write as _;

use anyhow::{Context, Result, bail};

pub(crate) const ALTGR_KEYCODE: u32 = 100;
pub(crate) const MAX_EXTRA_CHARS: usize = 94;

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

const SPECIALS: &str = "1:Escape 14:BackSpace 15:Tab,ISO_Left_Tab 28:Return 29:Control_L 42:Shift_L \
56:Alt_L 59:F1 60:F2 61:F3 62:F4 63:F5 64:F6 65:F7 66:F8 67:F9 68:F10 87:F11 88:F12 \
100:ISO_Level3_Shift 102:Home 103:Up 104:Prior 105:Left 106:Right 107:End 108:Down 109:Next 111:Delete 125:Super_L";

const EXTRA_KEYCODES: [u32; 47] = {
    let mut out = [0u32; 47];
    let mut k = 0usize;
    let mut r = 0usize;
    while r < ASCII_ROWS.len() {
        let (base, lo, _) = ASCII_ROWS[r];
        if base != 57 {
            let mut i = 0usize;
            while i < lo.len() {
                out[k] = base + i as u32;
                k += 1;
                i += 1;
            }
        }
        r += 1;
    }
    out
};

pub(crate) fn extra_slot_to_evdev(idx: usize) -> Result<(u32, bool)> {
    let key_idx = idx / 2;
    let &code = EXTRA_KEYCODES
        .get(key_idx)
        .context("too many distinct non-ASCII chars")?;
    Ok((code, idx % 2 == 1))
}

fn write_unicode_sym(out: &mut String, ch: char) {
    let cp = ch as u32;
    if cp <= 0xFFFF {
        let _ = write!(out, "U{cp:04X}");
    } else {
        let _ = write!(out, "U{cp:06X}");
    }
}

pub(crate) fn ascii_to_evdev(byte: u8) -> Result<(u32, bool)> {
    if byte == b'\n' {
        return Ok((28, false));
    }
    if byte == b'\t' {
        return Ok((15, false));
    }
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

fn xkb_sym_str(b: u8) -> Option<&'static str> {
    if b == b' ' {
        return Some("space");
    }
    PUNCT
        .split(' ')
        .find(|t| t.as_bytes()[0] == b)
        .map(|t| &t[1..])
}

fn write_xkb_sym(out: &mut String, b: u8) {
    if let Some(s) = xkb_sym_str(b) {
        out.push_str(s);
    } else {
        out.push(b as char);
    }
}

pub(crate) fn build_xkb_keymap(extra: &[char]) -> String {
    let mut codes = String::with_capacity(1536);
    let mut syms = String::with_capacity(3072);
    let mut slot = 0usize;
    for &(base, lo, hi) in ASCII_ROWS {
        for i in 0..lo.len() {
            let code = base + i as u32;
            let _ = writeln!(codes, "<K{code:03}> = {};", code + 8);
            let _ = write!(syms, "key <K{code:03}> {{ ");
            if base != 57 && slot < extra.len() {
                let c3 = extra[slot];
                let c4 = extra.get(slot + 1).copied();
                slot += 2;
                syms.push_str("type=\"FOUR_LEVEL\", [ ");
                write_xkb_sym(&mut syms, lo[i]);
                syms.push_str(", ");
                write_xkb_sym(&mut syms, hi[i]);
                syms.push_str(", ");
                write_unicode_sym(&mut syms, c3);
                syms.push_str(", ");
                match c4 {
                    Some(c) => write_unicode_sym(&mut syms, c),
                    None => syms.push_str("NoSymbol"),
                }
                syms.push_str(" ] };\n");
            } else if lo[i] == hi[i] {
                syms.push_str("[ ");
                write_xkb_sym(&mut syms, lo[i]);
                syms.push_str(" ] };\n");
            } else {
                syms.push_str("[ ");
                write_xkb_sym(&mut syms, lo[i]);
                syms.push_str(", ");
                write_xkb_sym(&mut syms, hi[i]);
                syms.push_str(" ] };\n");
            }
        }
    }
    for tok in SPECIALS.split(' ') {
        let (c, n) = tok.split_once(':').unwrap();
        let code: u32 = c.parse().unwrap();
        let _ = writeln!(codes, "<K{code:03}> = {};", code + 8);
        let _ = write!(syms, "key <K{code:03}> {{ [ ");
        let mut first = true;
        for part in n.split(',') {
            if !first {
                syms.push_str(", ");
            }
            syms.push_str(part);
            first = false;
        }
        syms.push_str(" ] };\n");
    }
    let mut out = String::with_capacity(codes.len() + syms.len() + 768);
    let _ = write!(
        out,
        "xkb_keymap {{\nxkb_keycodes \"evdev_us\" {{ minimum = 8; maximum = 255;\n{codes}}};\n\
         xkb_types \"minimal\" {{ virtual_modifiers NumLock, Alt, LevelThree;\n\
         type \"ONE_LEVEL\" {{ modifiers = none; level_name[Level1] = \"Any\"; }};\n\
         type \"TWO_LEVEL\" {{ modifiers = Shift; map[Shift] = Level2; level_name[Level1] = \"Base\"; level_name[Level2] = \"Shift\"; }};\n\
         type \"ALPHABETIC\" {{ modifiers = Shift + Lock; map[Shift] = Level2; map[Lock] = Level2; level_name[Level1] = \"Base\"; level_name[Level2] = \"Caps\"; }};\n\
         type \"FOUR_LEVEL\" {{ modifiers = Shift + Mod5; map[Shift] = Level2; map[Mod5] = Level3; map[Shift+Mod5] = Level4; level_name[Level1] = \"Base\"; level_name[Level2] = \"Shift\"; level_name[Level3] = \"Alt Base\"; level_name[Level4] = \"Shift Alt\"; }}; }};\n\
         xkb_compatibility \"minimal\" {{ interpret Any + AnyOf(all) {{ action = SetMods(modifiers=modMapMods, clearLocks); }}; }};\n\
         xkb_symbols \"us_minimal\" {{\n{syms}modifier_map Shift {{<K042>}}; modifier_map Control {{<K029>}}; modifier_map Mod1 {{<K056>}}; modifier_map Mod4 {{<K125>}}; modifier_map Mod5 {{<K100>}}; }}; }};\n"
    );
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::model::Key;

    #[test]
    fn ascii_to_evdev_covers_all_printable_ascii() {
        let km = build_xkb_keymap(&['é', '🚀']);
        for b in 0x20_u8..=0x7E {
            assert!(
                km.contains(&format!(
                    "= {};",
                    ascii_to_evdev(b).unwrap().0 + 8
                ))
            );
        }
        assert_eq!(ascii_to_evdev(b'\n').unwrap(), (28, false));
        assert_eq!(ascii_to_evdev(b'\t').unwrap(), (15, false));
        assert!(km.contains("Tab, ISO_Left_Tab"));
        assert!(km.contains("U00E9") && km.contains("U01F680"));
        assert!(ascii_to_evdev(0x07).is_err() && ascii_to_evdev(0x7F).is_err());
    }

    #[test]
    fn every_model_key_is_present_in_xkb_keymap() {
        let km = build_xkb_keymap(&[]);
        for &k in Key::ALL {
            assert!(km.contains(&format!("= {};", u32::from(k.code()) + 8)));
        }
    }

    #[test]
    fn unicode_slots_stay_on_standard_printable_evdev_keys() {
        let extras: Vec<char> = (0..MAX_EXTRA_CHARS)
            .map(|i| char::from_u32(0x00E0 + i as u32).unwrap())
            .collect();
        let km = build_xkb_keymap(&extras);
        assert!(km.contains("type=\"FOUR_LEVEL\""));
        assert!(km.contains("ISO_Level3_Shift"));
        assert!(km.contains("modifier_map Mod5 {<K100>};"));
        for idx in 0..MAX_EXTRA_CHARS {
            let (code, shift) = extra_slot_to_evdev(idx).unwrap();
            assert!(code <= 53, "unexpected high evdev code {code}");
            assert_eq!(shift, idx % 2 == 1);
        }
        assert!(extra_slot_to_evdev(MAX_EXTRA_CHARS).is_err());
        assert!(!km.contains("<K190>"));
        assert!(km.contains("U00E0"));
    }
}
