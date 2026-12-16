//! Real mouse and keyboard input via `SendInput`, foreground activation, and
//! target hit-testing against the app's windows.

use std::thread::sleep;
use std::time::{Duration, Instant};

use windows::Win32::Foundation::{HWND, POINT, RECT};
use windows::Win32::UI::Input::KeyboardAndMouse::{
    INPUT, INPUT_0, INPUT_KEYBOARD, INPUT_MOUSE, KEYBD_EVENT_FLAGS, KEYBDINPUT,
    KEYEVENTF_EXTENDEDKEY, KEYEVENTF_KEYUP, KEYEVENTF_UNICODE,
    MOUSE_EVENT_FLAGS, MOUSEEVENTF_ABSOLUTE, MOUSEEVENTF_MOVE,
    MOUSEEVENTF_VIRTUALDESK, MOUSEINPUT, SendInput, VIRTUAL_KEY,
};
use windows::Win32::UI::WindowsAndMessaging::{
    BringWindowToTop, GA_ROOT, GetAncestor, GetForegroundWindow,
    GetSystemMetrics, GetWindowRect, SM_CXVIRTUALSCREEN, SM_CYVIRTUALSCREEN,
    SM_XVIRTUALSCREEN, SM_YVIRTUALSCREEN, SetForegroundWindow, WindowFromPoint,
};

use crate::model::{Modifier, State, Target, is_extended, resolve};

/// Resolves `target` to a physical screen point inside one of the app's
/// windows, bringing that window to the front if another window covers the
/// point. Keep the resolved path for live hit testing after activation.
pub(crate) fn resolve_point<'a>(
    state: Option<&'a State>,
    windows: &[HWND],
    target: &Target,
    point_us: &mut u128,
    fg_us: &mut u128,
) -> Result<(i32, i32, Option<&'a str>), String> {
    let t = Instant::now();
    let state = state.ok_or("no state yet")?;
    let (x, y, path) = match target {
        Target::Point { x, y } => {
            if !x.is_finite() || !y.is_finite() {
                return Err("`x` and `y` must be finite numbers".into());
            }
            (x.round() as i32, y.round() as i32, None)
        }
        Target::Element(query) => {
            let node =
                resolve(&state.windows, query).ok_or("no element matches")?;
            if node.offscreen {
                return Err("element is offscreen".into());
            }
            let [x, y, w, h] = node.bounds.ok_or("element has no bounds")?;
            (x + w / 2, y + h / 2, Some(node.path.as_str()))
        }
    };
    let window = windows
        .iter()
        .position(|&hwnd| {
            let mut rect = RECT::default();
            unsafe { GetWindowRect(hwnd, &mut rect) }.is_ok()
                && (rect.left..rect.right).contains(&x)
                && (rect.top..rect.bottom).contains(&y)
        })
        .ok_or_else(|| format!("({x}, {y}) is outside the app's windows"))?;

    // Real input goes to whatever window is on top at the point, so it must
    // be the app's.
    let on_top = || unsafe {
        let hwnd = WindowFromPoint(POINT { x, y });
        windows.contains(&GetAncestor(hwnd, GA_ROOT))
    };
    if !on_top() {
        let _ = bring_to_front(windows, Some(window), fg_us);
        if !on_top() {
            *point_us += t.elapsed().as_micros();
            return Err(format!("({x}, {y}) is covered by another window"));
        }
    }
    *point_us += t.elapsed().as_micros();
    Ok((x, y, path))
}

/// Brings a window to the front, for keyboard input. Windows lets the process
/// that sent the last input take the foreground, so a zero-delta mouse move
/// comes first.
pub(crate) fn bring_to_front(
    windows: &[HWND],
    window: Option<usize>,
    fg_us: &mut u128,
) -> Result<(), String> {
    let t = Instant::now();
    let hwnd = *windows
        .get(window.unwrap_or(0))
        .ok_or("the app has no window")?;
    unsafe {
        if GetForegroundWindow() != hwnd {
            let _ = send(&[mouse(MOUSEEVENTF_MOVE, 0)]);
            let _ = SetForegroundWindow(hwnd);
            let _ = BringWindowToTop(hwnd);
            sleep(Duration::from_millis(20));
        }
        if !windows.contains(&GetForegroundWindow()) {
            *fg_us += t.elapsed().as_micros();
            return Err("the app's window is not in the foreground".into());
        }
    }
    *fg_us += t.elapsed().as_micros();
    Ok(())
}

pub(crate) fn mouse(flags: MOUSE_EVENT_FLAGS, data: u32) -> INPUT {
    INPUT {
        r#type: INPUT_MOUSE,
        Anonymous: INPUT_0 {
            mi: MOUSEINPUT {
                dwFlags: flags,
                mouseData: data,
                ..Default::default()
            },
        },
    }
}

/// Converts a physical screen coordinate along one axis to Windows' normalized
/// `0..=65535` `MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK` coordinate,
/// targeting the pixel center `(rel + 0.5) / size` so both `floor(n * size /
/// 65536)` and `round(n * (size - 1) / 65535)` land on the exact target pixel.
fn absolute_mouse_coord(pos: i32, origin: i32, size: i32) -> i32 {
    if size <= 1 {
        return 0;
    }
    let rel = i64::from(pos - origin).clamp(0, i64::from(size - 1));
    let sz = i64::from(size);
    ((rel * 65_536 + 32_768) / sz).clamp(0, 65_535) as i32
}

pub(crate) fn mouse_move_abs(x: i32, y: i32) -> Option<INPUT> {
    let (vx, vy, vw, vh) = unsafe {
        (
            GetSystemMetrics(SM_XVIRTUALSCREEN),
            GetSystemMetrics(SM_YVIRTUALSCREEN),
            GetSystemMetrics(SM_CXVIRTUALSCREEN),
            GetSystemMetrics(SM_CYVIRTUALSCREEN),
        )
    };
    if vw <= 0 || vh <= 0 {
        return None;
    }
    Some(INPUT {
        r#type: INPUT_MOUSE,
        Anonymous: INPUT_0 {
            mi: MOUSEINPUT {
                dx: absolute_mouse_coord(x, vx, vw),
                dy: absolute_mouse_coord(y, vy, vh),
                dwFlags: MOUSEEVENTF_MOVE
                    | MOUSEEVENTF_ABSOLUTE
                    | MOUSEEVENTF_VIRTUALDESK,
                ..Default::default()
            },
        },
    })
}

pub(crate) fn key(
    code: VIRTUAL_KEY,
    scan: u16,
    flags: KEYBD_EVENT_FLAGS,
) -> INPUT {
    INPUT {
        r#type: INPUT_KEYBOARD,
        Anonymous: INPUT_0 {
            ki: KEYBDINPUT {
                wVk: code,
                wScan: scan,
                dwFlags: flags,
                ..Default::default()
            },
        },
    }
}

pub(crate) fn type_text(text: &str) -> Result<(), String> {
    if text.is_empty() {
        return Ok(());
    }
    let inputs: Vec<INPUT> = text
        .encode_utf16()
        .flat_map(|unit| {
            [
                key(VIRTUAL_KEY(0), unit, KEYEVENTF_UNICODE),
                key(VIRTUAL_KEY(0), unit, KEYEVENTF_UNICODE | KEYEVENTF_KEYUP),
            ]
        })
        .collect();
    send(&inputs)
}

pub(crate) fn press(code: u16, modifiers: &[Modifier]) -> Result<(), String> {
    let extended = if is_extended(code) {
        KEYEVENTF_EXTENDEDKEY
    } else {
        KEYBD_EVENT_FLAGS(0)
    };
    let mut inputs: Vec<INPUT> = modifiers
        .iter()
        .map(|m| key(VIRTUAL_KEY(m.virtual_key()), 0, KEYBD_EVENT_FLAGS(0)))
        .collect();
    inputs.push(key(VIRTUAL_KEY(code), 0, extended));
    inputs.push(key(VIRTUAL_KEY(code), 0, extended | KEYEVENTF_KEYUP));
    inputs.extend(
        modifiers
            .iter()
            .rev()
            .map(|m| key(VIRTUAL_KEY(m.virtual_key()), 0, KEYEVENTF_KEYUP)),
    );
    send(&inputs)
}

pub(crate) fn send(inputs: &[INPUT]) -> Result<(), String> {
    if inputs.is_empty() {
        return Ok(());
    }
    let sent = unsafe { SendInput(inputs, size_of::<INPUT>() as i32) };
    if sent as usize == inputs.len() {
        Ok(())
    } else {
        // Typically a locked screen, or a window of higher integrity.
        Err(format!(
            "input was blocked: {}",
            windows::core::Error::from_thread().message()
        ))
    }
}

#[cfg(test)]
mod tests {
    use super::absolute_mouse_coord;

    #[test]
    fn absolute_mouse_coord_roundtrips_every_pixel() {
        for (origin, size) in [(0, 2048), (0, 1496), (-1920, 3840), (0, 1366)] {
            for rel in 0..size {
                let pos = origin + rel;
                let n = i64::from(absolute_mouse_coord(pos, origin, size));
                assert!((0..=65_535).contains(&n));
                let decoded = origin + ((n * i64::from(size)) / 65_536) as i32;
                assert_eq!(
                    decoded, pos,
                    "origin={origin} size={size} pos={pos} n={n}"
                );
            }
        }
    }
}
