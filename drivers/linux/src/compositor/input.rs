use std::time::Duration;

use anyhow::{Result, anyhow, ensure};
use smithay::{
    backend::input::{Axis, AxisSource, ButtonState, KeyState},
    desktop::WindowSurfaceType,
    input::{
        keyboard::{FilterResult, Keycode},
        pointer::{AxisFrame, ButtonEvent, MotionEvent},
    },
    reexports::wayland_server::protocol::wl_surface::WlSurface,
    utils::{Logical, Point, SERIAL_COUNTER},
    wayland::{compositor::get_role, shell::xdg::XDG_POPUP_ROLE},
};

use super::{
    keymap::{
        ALTGR_KEYCODE, MAX_EXTRA_CHARS, ascii_to_evdev, build_xkb_keymap,
        extra_slot_to_evdev,
    },
    state::HeadlessState,
};
use crate::model::{Key, MouseButton};

impl HeadlessState {
    pub(crate) fn surface_under(
        &self,
        point: Point<f64, Logical>,
    ) -> Option<(WlSurface, Point<f64, Logical>)> {
        // Space::element_under handles z-order, popups, and CSD geometry
        // offsets (returning `render_loc = loc - geom.loc`), and
        // Window::surface_under resolves popups and subsurfaces.
        let (win, render_loc) = self.space.element_under(point)?;
        let rel = point - render_loc.to_f64();
        let (surf, sub_loc) = win.surface_under(rel, WindowSurfaceType::ALL)?;
        Some((surf, (render_loc + sub_loc).to_f64()))
    }

    fn activate_window_under_pointer(&mut self) {
        if let Some((win, _)) = self.space.element_under(self.pointer_loc) {
            let win = win.clone();
            if win.toplevel().map(|t| t.wl_surface())
                != self.focused_surface.as_ref()
            {
                self.activate_window(&win);
            }
        }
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
        self.sync_popup_grabs();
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
        let prev_focus = self.pointer.current_focus();
        self.move_pointer(x, y)?;
        let cur_focus = self.pointer.current_focus();
        let on_popup = self.pointer.is_grabbed()
            || cur_focus
                .as_ref()
                .is_some_and(|s| get_role(s) == Some(XDG_POPUP_ROLE));
        // GTK3 `GtkMenuShell` (`GtkMenu` / `ComboBox`) ignores a popup item's
        // `button_release` within `MENU_SHELL_TIMEOUT` (500 ms) of popup
        // activation and ignores the first `enter_notify` (`ignore_enter`).
        // Advancing the synthetic Wayland event timestamp past 500 ms and
        // emitting a `wl_pointer.motion` on newly-entered popups activates
        // menu items reliably with zero wall-clock sleep.
        if on_popup {
            self.advance_ts(600);
            if prev_focus != cur_focus {
                self.move_pointer(x, y)?;
                self.advance_ts(1);
            }
        }
        let code = btn as u32;
        let count = if dbl { 2 } else { 1 };
        let ptr = self.pointer.clone();
        for i in 0..count {
            if i > 0 {
                let _ = self.display_handle.flush_clients();
                std::thread::sleep(Duration::from_millis(5));
            }
            let was_grabbed = ptr.is_grabbed();
            if !was_grabbed {
                self.activate_window_under_pointer();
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
            if was_grabbed && !ptr.is_grabbed() {
                self.on_pointer_grab_released();
                self.activate_window_under_pointer();
            }
            if on_popup {
                self.advance_ts(1);
            }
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
        const MIN_STEPS: f64 = (i32::MIN / 120) as f64;
        const MAX_STEPS: f64 = (i32::MAX / 120) as f64;
        let steps = |d: f64| -> i32 {
            let s = (d / 15.0).round().clamp(MIN_STEPS, MAX_STEPS) as i32;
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

    pub(crate) fn upload_keymap(&mut self, extra: &[char]) -> Result<()> {
        let km = build_xkb_keymap(extra);
        let kbd = self.keyboard.clone();
        kbd.set_keymap_from_string(self, km)
            .map_err(|e| anyhow!("set_keymap_from_string: {e:?}"))?;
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
        if !extra.is_empty() && extra != self.extra_chars {
            self.upload_keymap(&extra)?;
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
}
