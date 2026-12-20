use std::{
    io::{BufRead, BufWriter, Read, Write},
    time::{Duration, Instant, SystemTime, UNIX_EPOCH},
};

use anyhow::{Result, ensure};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

use crate::{
    backend::Backend,
    model::{DesktopState, MachineState, Node, NotApplied, Operation},
    processes::ProcessInfo,
    screenshot::ScreenshotBlob,
};

const MAX_MSG: u64 = 32 * 1024 * 1024;
pub const DEFAULT_STALL_TIMEOUT_MS: u64 = 330_000;

pub struct Session<B: Backend> {
    backend: B,
    pending: Option<(Operation, Instant, Option<String>, bool)>,
    timeout: Duration,
}

fn fault(
    m: &mut Option<MachineState>,
    p: &str,
    e: anyhow::Error,
) -> Result<()> {
    let Some(m) = m else { return Err(e) };
    m.fault = Some(format!("{p}: {e:#}"));
    m.agent_connected = false;
    Ok(())
}

impl<B: Backend> Session<B> {
    pub fn new(backend: B, timeout: Duration) -> Result<Self> {
        ensure!(!timeout.is_zero(), "outcome timeout must be > 0");
        Ok(Self {
            backend,
            pending: None,
            timeout,
        })
    }

    fn timeout_for(&self, op: &Operation) -> Duration {
        match op {
            Operation::Desktop(_) | Operation::Window(_) => self.timeout,
            Operation::Lifecycle(a) => Duration::from_secs(a.timeout_seconds),
            Operation::Signal(a) => Duration::from_secs(a.timeout_seconds),
        }
    }

    fn read_procs(
        &mut self,
        m: &mut Option<MachineState>,
        alive: &mut Option<bool>,
        nodes: &mut Vec<Node>,
    ) -> Result<Option<Vec<ProcessInfo>>> {
        match self.backend.processes() {
            Ok(p) => Ok(p),
            Err(e) => {
                fault(m, "guest observation failed", e)?;
                *alive = None;
                nodes.clear();
                Ok(None)
            }
        }
    }

    pub fn apply(
        &mut self,
        action: Operation,
        state: &DesktopState,
    ) -> Result<()> {
        action.validate()?;
        ensure!(self.pending.is_none(), "an action is already pending");
        let started = Instant::now();
        match &action {
            Operation::Desktop(a) => self.backend.apply(a)?,
            Operation::Window(a) => self.backend.apply_window(a)?,
            Operation::Lifecycle(a) => self.backend.lifecycle(a)?,
            Operation::Signal(a) => self.backend.signal(a)?,
        }
        let boot = state.machine.as_ref().and_then(|m| m.boot_id.clone());
        let sat = matches!(&action, Operation::Desktop(a) if a.expect.satisfied(&state.nodes).unwrap_or(false));
        self.pending = Some((action, started, boot, sat));
        Ok(())
    }

    pub fn observe(&mut self) -> Result<DesktopState> {
        Ok(self.observe_with_screenshot()?.0)
    }

    pub fn observe_with_screenshot(
        &mut self,
    ) -> Result<(DesktopState, Option<ScreenshotBlob>)> {
        if matches!(self.pending, Some((Operation::Desktop(_), _, _, false))) {
            self.backend.wait_for_change(Duration::from_millis(2))?;
        }
        let (mut ms, max_ms) = match self.pending.as_ref().map(|(o, ..)| o) {
            Some(Operation::Desktop(_)) => (2, 32),
            Some(Operation::Window(_)) => (2, 50),
            Some(Operation::Lifecycle(_)) => (25, 50),
            Some(Operation::Signal(_)) | None => (10, 50),
        };
        loop {
            if let Some(res) = self.poll()? {
                return Ok(res);
            }
            let wait = self.pending.as_ref().map_or(
                Duration::from_millis(ms),
                |(op, t, ..)| {
                    Duration::from_millis(ms)
                        .min(self.timeout_for(op).saturating_sub(t.elapsed()))
                },
            );
            if !wait.is_zero() {
                self.backend.wait_for_change(wait)?;
            }
            ms = (ms * 2).min(max_ms);
        }
    }

    fn poll(
        &mut self,
    ) -> Result<Option<(DesktopState, Option<ScreenshotBlob>)>> {
        let mut m = self.backend.machine()?;
        let ok = |m: &Option<MachineState>| {
            m.as_ref().is_none_or(|x| x.agent_connected)
        };
        let (mut alive, mut nodes, mut procs) = (None, Vec::new(), None);
        if ok(&m) {
            match self.backend.observe() {
                Ok((a, n)) => (alive, nodes) = (Some(a), n),
                Err(e) => fault(&mut m, "guest observation failed", e)?,
            }
        }
        let eager = self.pending.is_none()
            || matches!(self.pending, Some((Operation::Signal(_), ..)));
        if eager && ok(&m) {
            procs = self.read_procs(&mut m, &mut alive, &mut nodes)?;
        }
        let mut outcome = match &self.pending {
            Some((op, started, boot, _)) => {
                let sat = match op {
                    Operation::Desktop(a) => {
                        alive == Some(true) && a.expect.satisfied(&nodes)?
                    }
                    Operation::Window(_) => alive == Some(true),
                    Operation::Lifecycle(a) => {
                        m.as_ref().is_some_and(|x| {
                            a.expect.satisfied(x, boot.as_deref())
                        }) && started.elapsed()
                            >= Duration::from_secs(a.settle_seconds)
                    }
                    Operation::Signal(a) => procs.as_ref().is_some_and(|ps| {
                        !ps.iter().any(|p| {
                            p.pid == a.process.pid
                                && p.start_time_ticks
                                    == a.process.start_time_ticks
                                && p.state != "Z"
                        })
                    }),
                };
                let dead =
                    matches!(op, Operation::Desktop(_) | Operation::Window(_))
                        && alive != Some(true);
                if m.as_ref().is_some_and(|x| x.fault.is_some())
                    || started.elapsed() >= self.timeout_for(op)
                    || dead
                {
                    Some(false)
                } else if sat {
                    Some(true)
                } else {
                    return Ok(None);
                }
            }
            None => None,
        };
        if !eager && ok(&m) {
            procs = self.read_procs(&mut m, &mut alive, &mut nodes)?;
        }
        if outcome == Some(true)
            && ok(&m)
            && alive == Some(true)
            && let Some((Operation::Desktop(a), ..)) = &self.pending
            && let Err(e) = self.backend.sync_after_action(a, &nodes)
        {
            fault(&mut m, "guest window sync failed", e)?;
        }
        let journals = if ok(&m) {
            match self.backend.logs() {
                Ok(l) => Some(l),
                Err(e) => {
                    fault(&mut m, "guest journal failed", e)?;
                    None
                }
            }
        } else {
            None
        };
        let windows = if ok(&m) && alive == Some(true) {
            match self.backend.windows() {
                Ok(ws) => ws,
                Err(e) => {
                    fault(&mut m, "guest windows failed", e)?;
                    Vec::new()
                }
            }
        } else {
            Vec::new()
        };
        if m.as_ref().is_some_and(|x| x.fault.is_some())
            && self.pending.is_some()
        {
            outcome = Some(false);
        }
        let up = ok(&m) && alive == Some(true);
        let shot = if up { self.backend.screenshot()? } else { None };
        self.backend.commit_observation();
        Ok(Some((
            DesktopState {
                timestamp: SystemTime::now(),
                app_alive: alive,
                windows,
                nodes,
                last_action: self.pending.take().map(|(a, ..)| a),
                outcome,
                journals,
                machine: m,
                processes: procs,
            },
            shot,
        )))
    }
}

impl<B: Backend> Drop for Session<B> {
    fn drop(&mut self) {
        let _ = self.backend.terminate();
    }
}

#[derive(Deserialize)]
#[serde(tag = "type", rename_all = "snake_case", deny_unknown_fields)]
enum Request {
    #[serde(rename = "apply_action")]
    Apply {
        action: Value,
    },
    Terminate {},
}

#[derive(Serialize)]
struct StateMsg<'a> {
    #[serde(rename = "type")]
    kind: &'static str,
    state: &'a DesktopState,
    timestamp_us: u64,
    settled: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    not_applied: Option<&'a str>,
    #[serde(skip_serializing_if = "Option::is_none")]
    blobs: Option<[Value; 1]>,
}

pub(crate) fn read_jsonl(
    r: &mut impl BufRead,
    max: u64,
    buf: &mut Vec<u8>,
) -> Result<bool> {
    buf.clear();
    let n = Read::take(r, max + 1).read_until(b'\n', buf)?;
    if n == 0 {
        return Ok(false);
    }
    ensure!(
        n as u64 <= max && buf.last() == Some(&b'\n'),
        "invalid line"
    );
    Ok(true)
}

pub(crate) fn write_line(
    w: &mut impl Write,
    v: &impl Serialize,
    flush: bool,
) -> Result<()> {
    serde_json::to_writer(&mut *w, v)?;
    w.write_all(b"\n")?;
    if flush {
        w.flush()?;
    }
    Ok(())
}

/// Serve Bombadil's version-0 JSONL protocol. Never retry uncertain input.
pub fn serve<B: Backend>(
    input: impl BufRead,
    output: impl Write,
    launch: impl FnOnce() -> Result<B>,
    timeout: Duration,
) -> Result<()> {
    serve_with_timeout(input, output, launch, timeout, DEFAULT_STALL_TIMEOUT_MS)
}

pub fn serve_with_timeout<B: Backend>(
    mut input: impl BufRead,
    output: impl Write,
    launch: impl FnOnce() -> Result<B>,
    timeout: Duration,
    stall_ms: u64,
) -> Result<()> {
    let mut w = BufWriter::with_capacity(64 * 1024, output);
    let res = (|| -> Result<()> {
        let mut sess = Session::new(launch()?, timeout)?;
        let init = json!({"type":"initialized","protocol":0,"name":"bombadil-linux","stall_timeout_ms":stall_ms});
        write_line(&mut w, &init, true)?;
        let (mut state, mut shot) = sess.observe_with_screenshot()?;
        let (mut ts, mut not_applied, mut line) =
            (0_u128, None::<String>, Vec::with_capacity(4096));
        loop {
            ts =
                ts.max(state.timestamp.duration_since(UNIX_EPOCH)?.as_micros());
            let (reason, blob) = (not_applied.take(), shot.take());
            let blobs = blob.as_ref().map(|b| {
                [json!({"name":"screenshot","media_type":b.media_type,"bytes":b.bytes.len()})]
            });
            let msg = StateMsg {
                kind: "state",
                state: &state,
                timestamp_us: ts as u64,
                settled: false,
                not_applied: reason.as_deref(),
                blobs,
            };
            write_line(&mut w, &msg, blob.is_none())?;
            if let Some(b) = blob {
                w.write_all(&b.bytes)?;
                w.flush()?;
            }
            if !read_jsonl(&mut input, MAX_MSG, &mut line)? {
                break;
            }
            match serde_json::from_slice::<Request>(&line)? {
                Request::Terminate {} => break,
                Request::Apply { action } => {
                    let parsed = serde_json::from_value::<Operation>(action)
                        .and_then(|a| {
                            a.validate().map_err(serde::de::Error::custom)?;
                            Ok(a)
                        });
                    match parsed {
                        Ok(a) => match sess.apply(a, &state) {
                            Ok(()) => {}
                            Err(e) if e.is::<NotApplied>() => {
                                not_applied = Some(e.to_string());
                            }
                            Err(e) => return Err(e),
                        },
                        Err(e) => not_applied = Some(e.to_string()),
                    }
                    (state, shot) = sess.observe_with_screenshot()?;
                }
            }
        }
        Ok(())
    })();
    if let Err(err) = &res {
        let _ = write_line(
            &mut w,
            &json!({"type":"error","message":format!("{err:#}")}),
            true,
        );
    }
    res
}
