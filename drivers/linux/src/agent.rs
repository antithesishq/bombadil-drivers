use std::{
    io::{BufRead, BufReader, Write},
    os::fd::AsRawFd,
    process::{Child, ChildStdin, ChildStdout, Command, Stdio},
    time::{Duration, Instant},
};

use anyhow::{Context, Result, bail, ensure};
use serde::{Deserialize, Serialize, de::DeserializeOwned};
use serde_json::{Value, to_value};

use crate::{
    backend::{Backend, DesktopBackend},
    journal::{LogBatch, LogOptions},
    model::{Action, Lifecycle, Node, NotApplied, WindowAction, WindowInfo},
    processes::{ProcessInfo, SignalAction},
    session::read_jsonl,
};

const MAX_MSG: u64 = 32 * 1024 * 1024;
const AGENT_TIMEOUT: Duration = Duration::from_secs(30);

#[derive(Serialize, Deserialize)]
pub(crate) enum Req {
    Identity,
    Power(Lifecycle),
    Launch(Vec<String>, Vec<LogOptions>),
    Observe,
    Windows,
    Processes,
    Signal(SignalAction),
    Logs,
    Apply(Action),
    ApplyWindow(WindowAction),
    Terminate,
}

#[derive(Serialize, Deserialize)]
enum Resp {
    Ok(Value),
    NotApplied(String),
    Err(String),
}

#[derive(Serialize, Deserialize)]
pub struct Identity {
    pub boot_id: String,
    pub vm_uuid: String,
}

fn sudo(args: &[&str]) -> Result<Vec<u8>> {
    let out = Command::new("sudo").arg("-n").args(args).output()?;
    ensure!(
        out.status.success(),
        "sudo: {}",
        String::from_utf8_lossy(&out.stderr)
    );
    Ok(out.stdout)
}

fn guest_uuid() -> Result<String> {
    let out =
        sudo(&["cat", "/sys/class/dmi/id/product_uuid"]).context("UUID")?;
    Ok(String::from_utf8(out)?.trim().into())
}

pub fn serve(
    launch: impl FnOnce(&[String], Vec<LogOptions>) -> Result<DesktopBackend>,
) -> Result<()> {
    let (mut inp, mut out) =
        (std::io::stdin().lock(), std::io::stdout().lock());
    let (mut f, mut b, mut line) =
        (Some(launch), None::<DesktopBackend>, Vec::new());
    let res = (|| -> Result<()> {
        while read_jsonl(&mut inp, MAX_MSG, &mut line)? {
            let req: Req = serde_json::from_slice(&line)?;
            let done = matches!(req, Req::Terminate);
            let resp = match handle(req, &mut f, &mut b) {
                Ok(v) => Resp::Ok(v),
                Err(e) if e.is::<NotApplied>() => {
                    Resp::NotApplied(e.to_string())
                }
                Err(e) => Resp::Err(format!("{e:#}")),
            };
            let mut bytes = serde_json::to_vec(&resp)?;
            bytes.push(b'\n');
            ensure!((bytes.len() as u64) <= MAX_MSG, "response too large");
            out.write_all(&bytes)?;
            out.flush()?;
            if done {
                return Ok(());
            }
        }
        Ok(())
    })();
    res.and(b.map_or(Ok(()), |mut b| b.terminate()))
}

fn handle<B: Backend>(
    req: Req,
    launch: &mut Option<impl FnOnce(&[String], Vec<LogOptions>) -> Result<B>>,
    backend: &mut Option<B>,
) -> Result<Value> {
    const POWER: &[&str] = &[
        "systemd-run",
        "--quiet",
        "--collect",
        "--on-active=1s",
        "--timer-property=AccuracySec=100ms",
        "/usr/bin/systemctl",
        "--no-block",
    ];
    Ok(match req {
        Req::Identity => to_value(Identity {
            boot_id: std::fs::read_to_string(
                "/proc/sys/kernel/random/boot_id",
            )?
            .trim()
            .into(),
            vm_uuid: guest_uuid()?,
        })?,
        Req::Power(op) => {
            let _ = guest_uuid()?;
            let verb = match op {
                Lifecycle::Suspend => "suspend",
                Lifecycle::Shutdown => "poweroff",
                Lifecycle::Reboot => "reboot",
                _ => bail!("not guest-controlled"),
            };
            let mut a = POWER.to_vec();
            a.push(verb);
            sudo(&a)?;
            Value::Null
        }
        Req::Launch(cmd, logs) => {
            *backend =
                Some(launch.take().context("already launched")?(&cmd, logs)?);
            Value::Null
        }
        Req::Terminate => {
            backend.take().context("not launched")?.terminate()?;
            Value::Null
        }
        other => {
            let b = backend.as_mut().context("not launched")?;
            match other {
                Req::Observe => to_value(b.observe()?)?,
                Req::Windows => to_value(b.windows()?)?,
                Req::Logs => to_value(b.logs()?)?,
                Req::Processes => to_value(b.processes()?)?,
                Req::Signal(a) => {
                    a.validate()?;
                    let (uuid, exe) = (guest_uuid()?, std::env::current_exe()?);
                    let pid = a.process.pid.to_string();
                    let args = [
                        exe.to_str().context("non-UTF8 exe")?,
                        "signal",
                        "--pid",
                        &pid,
                        "--start-time-ticks",
                        &a.process.start_time_ticks,
                        "--vm-uuid",
                        &uuid,
                    ];
                    sudo(&args)?;
                    Value::Null
                }
                Req::Apply(a) => {
                    a.validate()?;
                    b.apply(&a)?;
                    Value::Null
                }
                Req::ApplyWindow(a) => {
                    a.validate()?;
                    b.apply_window(&a)?;
                    Value::Null
                }
                _ => unreachable!(),
            }
        }
    })
}

pub struct RemoteBackend {
    child: Child,
    inp: ChildStdin,
    out: BufReader<ChildStdout>,
    procs: bool,
    failed: bool,
}

impl RemoteBackend {
    pub fn connect(agent: &[String], procs: bool) -> Result<Self> {
        let (prog, args) = agent.split_first().context("empty agent")?;
        let mut child = Command::new(prog)
            .args(args)
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::inherit())
            .spawn()
            .context("start guest agent")?;
        let inp = child.stdin.take().unwrap();
        let out = BufReader::new(child.stdout.take().unwrap());
        Ok(Self {
            child,
            inp,
            out,
            procs,
            failed: false,
        })
    }

    pub fn launch(
        agent: &[String],
        cmd: Vec<String>,
        logs: Vec<LogOptions>,
        procs: bool,
    ) -> Result<Self> {
        let mut r = Self::connect(agent, procs)?;
        r.call::<()>(Req::Launch(cmd, logs))?;
        Ok(r)
    }

    fn read_line_timeout(&mut self, buf: &mut Vec<u8>) -> Result<bool> {
        buf.clear();
        let deadline = Instant::now() + AGENT_TIMEOUT;
        let fd = self.out.get_ref().as_raw_fd();
        loop {
            if !self.out.buffer().is_empty() {
                let avail = self.out.fill_buf()?;
                if let Some(pos) = avail.iter().position(|&b| b == b'\n') {
                    let take = pos + 1;
                    ensure!(
                        (buf.len() + take) as u64 <= MAX_MSG,
                        "invalid line"
                    );
                    buf.extend_from_slice(&avail[..take]);
                    self.out.consume(take);
                    return Ok(true);
                }
                let n = avail.len();
                ensure!((buf.len() + n) as u64 <= MAX_MSG, "invalid line");
                buf.extend_from_slice(avail);
                self.out.consume(n);
            }
            let rem = deadline.saturating_duration_since(Instant::now());
            ensure!(!rem.is_zero(), "agent timeout");
            let mut pfd = libc::pollfd {
                fd,
                events: libc::POLLIN,
                revents: 0,
            };
            let rc = unsafe {
                libc::poll(
                    &mut pfd,
                    1,
                    rem.as_millis().min(i32::MAX as u128) as i32,
                )
            };
            if rc < 0
                && std::io::Error::last_os_error().raw_os_error()
                    == Some(libc::EINTR)
            {
                continue;
            }
            ensure!(rc > 0, "agent timeout");
            let avail = self.out.fill_buf()?;
            if avail.is_empty() {
                return Ok(false);
            }
        }
    }

    pub(crate) fn call<T: DeserializeOwned>(&mut self, req: Req) -> Result<T> {
        ensure!(!self.failed, "guest agent failed earlier");
        let raw = (|| -> Result<Resp> {
            let mut bytes = serde_json::to_vec(&req)?;
            bytes.push(b'\n');
            ensure!(bytes.len() as u64 <= MAX_MSG, "request too large");
            self.inp.write_all(&bytes)?;
            self.inp.flush()?;
            let mut line = Vec::new();
            ensure!(self.read_line_timeout(&mut line)?, "agent EOF");
            Ok(serde_json::from_slice::<Resp>(&line)?)
        })();
        let resp = match raw {
            Ok(r) => r,
            Err(e) => {
                self.failed = true;
                return Err(e);
            }
        };
        match resp {
            Resp::Ok(v) => Ok(serde_json::from_value(v)?),
            Resp::NotApplied(m) => Err(NotApplied(m).into()),
            Resp::Err(m) => bail!("guest agent: {m}"),
        }
    }
}

impl Backend for RemoteBackend {
    fn processes(&mut self) -> Result<Option<Vec<ProcessInfo>>> {
        if self.procs {
            self.call(Req::Processes)
        } else {
            Ok(None)
        }
    }
    fn observe(&mut self) -> Result<(bool, Vec<Node>)> {
        self.call(Req::Observe)
    }
    fn windows(&mut self) -> Result<Vec<WindowInfo>> {
        self.call(Req::Windows)
    }
    fn logs(&mut self) -> Result<Vec<LogBatch>> {
        self.call(Req::Logs)
    }
    fn apply(&mut self, a: &Action) -> Result<()> {
        self.call(Req::Apply(a.clone()))
    }
    fn apply_window(&mut self, a: &WindowAction) -> Result<()> {
        self.call(Req::ApplyWindow(a.clone()))
    }
    fn terminate(&mut self) -> Result<()> {
        let res = if self.failed {
            Ok(())
        } else {
            self.call::<()>(Req::Terminate)
        };
        let dl = Instant::now() + Duration::from_secs(3);
        while self.child.try_wait().ok().flatten().is_none()
            && Instant::now() < dl
        {
            std::thread::sleep(Duration::from_millis(20));
        }
        let _ = self.child.kill();
        let _ = self.child.wait();
        res
    }
}

impl Drop for RemoteBackend {
    fn drop(&mut self) {
        let _ = self.child.kill();
        let _ = self.child.wait();
    }
}
