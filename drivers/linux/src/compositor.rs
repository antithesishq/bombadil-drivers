use std::{
    env::var_os,
    io::{Read, Write},
    os::unix::net::UnixStream,
    path::{Path, PathBuf},
    time::Duration,
};

use anyhow::{Context, Result, ensure};
use serde::{Deserialize, de::DeserializeOwned};
use serde_json::Value;

use crate::model::WindowInfo;

const TIMEOUT: Duration = Duration::from_secs(3);
const I3_MAGIC: &[u8; 6] = b"i3-ipc";

#[derive(Clone, Copy, Debug, PartialEq, Deserialize)]
pub struct Monitor {
    pub x: i32,
    pub y: i32,
    pub scale: f64,
    pub transform: i32,
    pub width: i32,
    pub height: i32,
}

impl Monitor {
    pub fn validate_single(ms: &[Monitor]) -> Result<Monitor> {
        ensure!(
            ms.len() == 1,
            "requires 1 active monitor (found {})",
            ms.len()
        );
        let m = ms[0];
        let ok = m.x == 0
            && m.y == 0
            && (m.scale - 1.0).abs() < f64::EPSILON
            && m.transform == 0;
        ensure!(ok, "requires unrotated scale-1 monitor at (0, 0)");
        Ok(m)
    }
}

/// Pure black-box Wayland compositor IPC (Hyprland socket / Sway i3-IPC).
pub enum Compositor {
    Sway(PathBuf, Option<UnixStream>),
    Hyprland(PathBuf),
}

fn i32_at(v: &Value, k: &str) -> i32 {
    v[k].as_i64().unwrap_or(0) as i32
}

fn jparse<T: DeserializeOwned>(b: &[u8]) -> Result<T> {
    Ok(serde_json::from_slice(b)?)
}

fn connect_unix(p: &Path) -> Result<UnixStream> {
    let s = UnixStream::connect(p)?;
    s.set_read_timeout(Some(TIMEOUT))?;
    s.set_write_timeout(Some(TIMEOUT))?;
    Ok(s)
}

impl Compositor {
    pub fn connect() -> Result<Self> {
        if let Some(sig) = var_os("HYPRLAND_INSTANCE_SIGNATURE") {
            let rt = var_os("XDG_RUNTIME_DIR")
                .map_or_else(|| PathBuf::from("/tmp"), PathBuf::from);
            let p = [
                rt.join("hypr").join(&sig),
                PathBuf::from("/tmp/hypr").join(sig),
            ]
            .into_iter()
            .map(|d| d.join(".socket.sock"))
            .find(|p| p.exists())
            .context("Hyprland IPC socket not found")?;
            return Ok(Self::Hyprland(p));
        }
        let p =
            PathBuf::from(var_os("SWAYSOCK").context(
                "neither HYPRLAND_INSTANCE_SIGNATURE nor SWAYSOCK set",
            )?);
        let mut c = Self::Sway(p, None);
        c.sway(3, b"")?;
        Ok(c)
    }

    fn sway(&mut self, ty: u32, body: &[u8]) -> Result<Vec<u8>> {
        let Self::Sway(path, stream) = self else {
            unreachable!()
        };
        for attempt in 0..2 {
            let res = (|| -> Result<Vec<u8>> {
                let st = match stream {
                    Some(c) => c,
                    None => stream.insert(connect_unix(path)?),
                };
                let mut h = [0u8; 14];
                h[..6].copy_from_slice(I3_MAGIC);
                h[6..10].copy_from_slice(&(body.len() as u32).to_le_bytes());
                h[10..14].copy_from_slice(&ty.to_le_bytes());
                st.write_all(&h)?;
                st.write_all(body)?;
                st.flush()?;
                st.read_exact(&mut h)?;
                ensure!(&h[..6] == I3_MAGIC, "invalid Sway IPC magic");
                let n =
                    u32::from_le_bytes(h[6..10].try_into().unwrap()) as usize;
                ensure!(n <= 16 << 20, "Sway IPC payload too large");
                let mut out = vec![0u8; n];
                st.read_exact(&mut out)?;
                Ok(out)
            })();
            if res.is_ok() || attempt == 1 {
                return res;
            }
            *stream = None;
        }
        unreachable!()
    }

    fn hypr(&self, cmd: &str) -> Result<Vec<u8>> {
        const MAX_HYPR: u64 = 16 << 20;
        let Self::Hyprland(p) = self else {
            unreachable!()
        };
        let mut s = connect_unix(p)?;
        s.write_all(cmd.as_bytes())?;
        s.flush()?;
        let mut out = Vec::with_capacity(16 * 1024);
        s.take(MAX_HYPR + 1).read_to_end(&mut out)?;
        ensure!(
            out.len() as u64 <= MAX_HYPR,
            "Hyprland IPC payload too large"
        );
        Ok(out)
    }

    pub fn monitors(&mut self) -> Result<Vec<Monitor>> {
        if matches!(self, Self::Hyprland(_)) {
            return jparse(&self.hypr("j/monitors")?);
        }
        let outs: Vec<Value> = jparse(&self.sway(3, b"")?)?;
        Ok(outs
            .into_iter()
            .filter(|o| o["active"] == true)
            .map(|o| {
                let r = &o["rect"];
                Monitor {
                    x: i32_at(r, "x"),
                    y: i32_at(r, "y"),
                    width: i32_at(r, "width"),
                    height: i32_at(r, "height"),
                    scale: o["scale"].as_f64().unwrap_or(1.0),
                    transform: i32::from(
                        !o["transform"].as_str().is_none_or(|t| t == "normal"),
                    ),
                }
            })
            .collect())
    }

    pub fn windows(&mut self) -> Result<Vec<WindowInfo>> {
        if matches!(self, Self::Sway(..)) {
            let mut wins = Vec::new();
            walk_sway(&jparse(&self.sway(4, b"")?)?, &mut wins);
            return Ok(wins);
        }
        let raw: Vec<Value> = jparse(&self.hypr("j/clients")?)?;
        let act = if raw.is_empty() {
            None
        } else {
            self.active_window()?
        };
        let i = |v: &Value| v.as_i64().unwrap_or(0) as i32;
        Ok(raw
            .into_iter()
            .map(|c| {
                let id = c["address"].as_str().unwrap_or("").to_owned();
                let (a, s) = (&c["at"], &c["size"]);
                WindowInfo {
                    focused: act.as_deref() == Some(id.as_str()),
                    id,
                    pid: c["pid"].as_u64().unwrap_or(0) as u32,
                    title: c["title"].as_str().unwrap_or("").to_owned(),
                    mapped: c["mapped"] == true && c["hidden"] != true,
                    bounds: [i(&a[0]), i(&a[1]), i(&s[0]), i(&s[1])],
                }
            })
            .collect())
    }

    pub fn active_window(&mut self) -> Result<Option<String>> {
        if matches!(self, Self::Sway(..)) {
            return Ok(self
                .windows()?
                .into_iter()
                .find(|w| w.focused)
                .map(|w| w.id));
        }
        let v: Value = jparse(&self.hypr("j/activewindow")?)?;
        Ok(v["address"]
            .as_str()
            .filter(|s| !s.is_empty())
            .map(str::to_owned))
    }

    pub fn focus_window(&mut self, id: &str) -> Result<()> {
        if matches!(self, Self::Sway(..)) {
            ensure!(
                !id.is_empty() && id.bytes().all(|b| b.is_ascii_digit()),
                "bad id"
            );
            let res: Vec<Value> = jparse(
                &self.sway(0, format!("[con_id={id}] focus").as_bytes())?,
            )?;
            ensure!(
                !res.is_empty() && res.iter().all(|r| r["success"] == true),
                "focus failed"
            );
            return Ok(());
        }
        let hex = id
            .strip_prefix("0x")
            .is_some_and(|s| s.chars().all(|c| c.is_ascii_hexdigit()));
        ensure!(hex, "bad addr");
        let r = self.hypr(&format!("dispatch focuswindow address:{id}"))?;
        ensure!(
            matches!(String::from_utf8_lossy(&r).trim(), "" | "ok"),
            "focus failed"
        );
        Ok(())
    }
}

fn walk_sway(n: &Value, wins: &mut Vec<WindowInfo>) {
    if let Some(pid) = n["pid"].as_u64() {
        let name = n["name"].as_str().unwrap_or("");
        let (r, w) = (&n["rect"], &n["window_rect"]);
        let (rx, ry) = (i32_at(r, "x"), i32_at(r, "y"));
        let (dx, dy, b) = if w.is_object() {
            (i32_at(w, "x"), i32_at(w, "y"), w)
        } else {
            (0, 0, r)
        };
        let bounds =
            [rx + dx, ry + dy, i32_at(b, "width"), i32_at(b, "height")];
        wins.push(WindowInfo {
            id: n["id"].as_u64().unwrap_or(0).to_string(),
            pid: pid as u32,
            title: name.into(),
            mapped: n["visible"] == true,
            focused: n["focused"] == true,
            bounds,
        });
    }
    for k in ["nodes", "floating_nodes"] {
        if let Some(arr) = n[k].as_array() {
            arr.iter().for_each(|c| walk_sway(c, wins));
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn validates_single_scale1_monitor() {
        let ok = Monitor {
            x: 0,
            y: 0,
            scale: 1.0,
            transform: 0,
            width: 1280,
            height: 720,
        };
        assert_eq!(Monitor::validate_single(&[ok]).unwrap(), ok);
        for bad in [
            vec![],
            vec![ok, ok],
            vec![Monitor { scale: 2.0, ..ok }],
            vec![Monitor { x: 100, ..ok }],
        ] {
            assert!(Monitor::validate_single(&bad).is_err());
        }
    }

    #[test]
    fn walks_sway_tree_including_floating_windows() {
        let tree = serde_json::json!({
            "id": 1, "rect": {"x": 0, "y": 0, "width": 1280, "height": 720},
            "nodes": [{"id": 5, "pid": 1234, "name": "Main", "focused": false, "visible": true,
                "rect": {"x": 0, "y": 25, "width": 1280, "height": 695},
                "window_rect": {"x": 2, "y": 0, "width": 1276, "height": 693}}],
            "floating_nodes": [
                {"id": 9, "pid": 1234, "name": "Dialog", "focused": true, "visible": true,
                 "rect": {"x": 400, "y": 200, "width": 300, "height": 150},
                 "window_rect": {"x": 2, "y": 2, "width": 296, "height": 146}},
                {"id": 10, "pid": 1234, "name": null, "focused": false, "visible": true,
                 "rect": {"x": 10, "y": 10, "width": 100, "height": 50}}
            ]
        });
        let mut wins = Vec::new();
        walk_sway(&tree, &mut wins);
        let act = wins.iter().find(|w| w.focused).map(|w| w.id.as_str());
        assert_eq!(
            (
                act,
                wins.len(),
                wins[0].bounds,
                wins[1].bounds,
                wins[2].title.as_str()
            ),
            (Some("9"), 3, [2, 25, 1276, 693], [402, 202, 296, 146], "")
        );
    }
}
