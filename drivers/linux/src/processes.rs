use std::{
    fs::{self, File},
    io::{self, Read},
    os::fd::{AsRawFd, FromRawFd, OwnedFd},
    path::Path,
};

use anyhow::{Context, Result, ensure};
use serde::{Deserialize, Serialize};

const MAX_CMD: usize = 64 * 1024;

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct ProcessTarget {
    pub pid: u32,
    pub start_time_ticks: String,
}

impl ProcessTarget {
    pub fn validate(&self) -> Result<()> {
        ensure!(self.pid > 0 && self.pid <= i32::MAX as u32, "invalid PID");
        let t: u64 = self.start_time_ticks.parse().context("invalid ticks")?;
        ensure!(
            t.to_string() == self.start_time_ticks,
            "non-canonical ticks"
        );
        Ok(())
    }
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct ProcessInfo {
    pub pid: u32,
    pub ppid: u32,
    pub uid: u32,
    pub name: String,
    pub command: Option<String>,
    pub start_time_ticks: String,
    pub state: String,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub enum Signal {
    #[serde(rename = "SIGKILL")]
    Sigkill,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct SignalAction {
    pub process: ProcessTarget,
    pub signal: Signal,
    pub timeout_seconds: u64,
}

impl SignalAction {
    pub fn validate(&self) -> Result<()> {
        self.process.validate()?;
        ensure!((1..=60).contains(&self.timeout_seconds), "timeout 1..=60s");
        Ok(())
    }
}

fn parse_stat(s: &str) -> Result<(u32, u32, String, u64, String)> {
    let (o, c) = (s.find('(').context("no (")?, s.rfind(')').context("no )")?);
    ensure!(c > o, "invalid stat name");
    let f: Vec<_> = s[c + 1..].split_whitespace().collect();
    ensure!(f.len() >= 20 && f[0].len() == 1, "invalid stat");
    Ok((
        s[..o].trim().parse()?,
        f[1].parse()?,
        s[o + 1..c].into(),
        f[19].parse()?,
        f[0].into(),
    ))
}

fn read_stat(
    p: &Path,
    buf: &mut [u8; 1024],
) -> Result<(u32, u32, String, u64, String)> {
    let n = File::open(p).and_then(|mut f| f.read(buf))?;
    if n == 0 {
        return Err(io::Error::from(io::ErrorKind::NotFound).into());
    }
    parse_stat(&String::from_utf8_lossy(&buf[..n]))
}

fn read_cmd(p: &Path, buf: &mut Vec<u8>) -> Result<Option<String>> {
    buf.clear();
    match File::open(p)
        .and_then(|f| f.take(MAX_CMD as u64 + 1).read_to_end(buf))
    {
        Ok(_) => {}
        Err(e) if e.kind() == io::ErrorKind::PermissionDenied => {
            return Ok(None);
        }
        Err(e) => return Err(e.into()),
    }
    if buf.len() > MAX_CMD {
        buf.truncate(MAX_CMD);
    }
    if buf.last() == Some(&0) {
        buf.pop();
    }
    buf.iter_mut().filter(|b| **b == 0).for_each(|b| *b = b' ');
    let mut cmd = String::from_utf8_lossy(buf).into_owned();
    if cmd.len() > MAX_CMD {
        let mut end = MAX_CMD;
        while end > 0 && !cmd.is_char_boundary(end) {
            end -= 1;
        }
        cmd.truncate(end);
    }
    Ok(Some(cmd))
}

pub fn snapshot() -> Result<Vec<ProcessInfo>> {
    let (mut procs, mut total) = (Vec::with_capacity(512), 0usize);
    let (mut small, mut cmd) = ([0u8; 1024], Vec::with_capacity(4096));
    for entry in fs::read_dir("/proc")? {
        let Ok(e) = entry else { continue };
        let Ok(pid) = e.file_name().to_str().unwrap_or("").parse::<u32>()
        else {
            continue;
        };
        let p = e.path();
        let read = (|| -> Result<ProcessInfo> {
            let (sp, ppid, name, ticks, state) =
                read_stat(&p.join("stat"), &mut small)?;
            ensure!(sp == pid, "stat PID mismatch");
            let n = File::open(p.join("status"))?.read(&mut small)?;
            if n == 0 {
                return Err(io::Error::from(io::ErrorKind::NotFound).into());
            }
            let uid = String::from_utf8_lossy(&small[..n])
                .lines()
                .find_map(|l| l.strip_prefix("Uid:"))
                .and_then(|l| l.split_whitespace().next())
                .context("missing UID")?
                .parse()?;
            Ok(ProcessInfo {
                pid,
                ppid,
                uid,
                name,
                command: read_cmd(&p.join("cmdline"), &mut cmd)?,
                start_time_ticks: ticks.to_string(),
                state,
            })
        })();
        let info = match read {
            Ok(i) => i,
            Err(e)
                if e.downcast_ref::<io::Error>().is_some_and(|io| {
                    io.kind() == io::ErrorKind::NotFound
                        || io.raw_os_error() == Some(libc::ESRCH)
                }) =>
            {
                continue;
            }
            Err(e) => return Err(e).with_context(|| format!("process {pid}")),
        };
        total += info.command.as_ref().map_or(0, String::len);
        ensure!(total <= 8 << 20 && procs.len() < 32_768, "proc limit");
        procs.push(info);
    }
    procs.sort_unstable_by_key(|i| i.pid);
    Ok(procs)
}

pub fn belongs_to_tree(mut cur: u32, root: u32) -> bool {
    let mut buf = [0u8; 1024];
    for _ in 0..32 {
        if cur == root {
            return true;
        }
        let Ok((_, ppid, ..)) =
            read_stat(Path::new(&format!("/proc/{cur}/stat")), &mut buf)
        else {
            return false;
        };
        if ppid <= 1 || ppid == cur {
            return ppid == root;
        }
        cur = ppid;
    }
    false
}

pub fn kill(t: &ProcessTarget) -> Result<()> {
    t.validate()?;
    let fd =
        unsafe { libc::syscall(libc::SYS_pidfd_open, t.pid as libc::pid_t, 0) };
    ensure!(fd >= 0, io::Error::last_os_error());
    let fd = unsafe { OwnedFd::from_raw_fd(fd as i32) };
    let (pid, _, _, ticks, _) =
        read_stat(Path::new(&format!("/proc/{}/stat", t.pid)), &mut [0; 1024])?;
    ensure!(
        pid == t.pid && ticks.to_string() == t.start_time_ticks,
        "process identity mismatch"
    );
    let rc = unsafe {
        let null = std::ptr::null::<libc::siginfo_t>();
        libc::syscall(
            libc::SYS_pidfd_send_signal,
            fd.as_raw_fd(),
            libc::SIGKILL,
            null,
            0,
        )
    };
    ensure!(rc >= 0, io::Error::last_os_error());
    Ok(())
}

#[cfg(test)]
mod tests {
    use std::{os::unix::process::ExitStatusExt, process::Command};

    use super::*;

    #[test]
    fn stat_names_and_fields() {
        for name in ["simple", "space in name", "a (nested) name)", ") ("] {
            let mut f = vec!["0"; 20];
            (f[0], f[1], f[19]) = ("S", "42", "987654");
            let s = format!("123 ({name}) {}", f.join(" "));
            assert_eq!(
                parse_stat(&s).unwrap(),
                (123, 42, name.into(), 987654, "S".into())
            );
        }
        assert!(parse_stat("123 (bad) S 42").is_err());
    }

    #[test]
    fn command_encoding_and_bounds() {
        let dir = tempfile::tempdir().unwrap();
        let (p, mut buf) = (dir.path().join("cmdline"), Vec::new());
        for (raw, exp) in [
            (b"".as_slice(), Some("")),
            (b"sleep\0arg with spaces\0", Some("sleep arg with spaces")),
        ] {
            fs::write(&p, raw).unwrap();
            assert_eq!(read_cmd(&p, &mut buf).unwrap().as_deref(), exp);
        }
        fs::write(&p, vec![b'a'; MAX_CMD]).unwrap();
        assert_eq!(read_cmd(&p, &mut buf).unwrap().unwrap().len(), MAX_CMD);
        for big in [vec![b'a'; MAX_CMD + 1], vec![0xff; MAX_CMD]] {
            fs::write(&p, big).unwrap();
            let got = read_cmd(&p, &mut buf).unwrap().unwrap();
            assert!(got.len() <= MAX_CMD);
        }
    }

    #[test]
    fn validates_and_serializes_actions() {
        let mut a = SignalAction {
            process: ProcessTarget {
                pid: 1,
                start_time_ticks: "0".into(),
            },
            signal: Signal::Sigkill,
            timeout_seconds: 1,
        };
        assert!(a.validate().is_ok());
        for t in ["", "01", "+1", "-1", " 1", "18446744073709551616"] {
            a.process.start_time_ticks = t.into();
            assert!(a.validate().is_err());
        }
        a.process.start_time_ticks = u64::MAX.to_string();
        for pid in [0, i32::MAX as u32 + 1, u32::MAX] {
            a.process.pid = pid;
            assert!(a.validate().is_err());
        }
        a.process.pid = i32::MAX as u32;
        for to in [0, 61, u64::MAX] {
            a.timeout_seconds = to;
            assert!(a.validate().is_err());
        }
        a.timeout_seconds = 60;
        let mut v = serde_json::to_value(&a).unwrap();
        assert_eq!(
            (&v["signal"], &v["timeoutSeconds"]),
            (&serde_json::json!("SIGKILL"), &serde_json::json!(60))
        );
        v["extra"] = true.into();
        assert!(serde_json::from_value::<SignalAction>(v).is_err());
    }

    #[test]
    fn child_identity_and_pidfd_kill() {
        let mut ch = Command::new("sleep").arg("60").spawn().unwrap();
        let mut ctrl = Command::new("sleep").arg("60").spawn().unwrap();
        let pid = ch.id();
        let (_, _, _, ticks, _) =
            read_stat(Path::new(&format!("/proc/{pid}/stat")), &mut [0; 1024])
                .unwrap();
        let t = ProcessTarget {
            pid,
            start_time_ticks: ticks.to_string(),
        };
        let bad = ProcessTarget {
            pid,
            start_time_ticks: (ticks + 1).to_string(),
        };
        assert!(kill(&bad).unwrap_err().to_string().contains("mismatch"));
        let procs = snapshot().unwrap();
        assert!(procs.windows(2).all(|p| p[0].pid < p[1].pid));
        let info = procs.iter().find(|p| p.pid == pid).unwrap();
        assert_eq!(
            (info.start_time_ticks.as_str(), info.ppid, info.uid),
            (t.start_time_ticks.as_str(), std::process::id(), unsafe {
                libc::getuid()
            })
        );
        kill(&t).unwrap();
        assert_eq!(ch.wait().unwrap().signal(), Some(libc::SIGKILL));
        assert!(ctrl.try_wait().unwrap().is_none());
        let _ = (ctrl.kill(), ctrl.wait());
    }

    #[test]
    fn process_tree_membership() {
        let mut c = Command::new("sleep").arg("60").spawn().unwrap();
        let me = std::process::id();
        assert!(
            belongs_to_tree(me, me)
                && belongs_to_tree(c.id(), me)
                && !belongs_to_tree(1, me)
        );
        let _ = (c.kill(), c.wait());
    }
}
