use std::{
    io::{BufReader, ErrorKind},
    os::unix::net::UnixStream,
    path::{Path, PathBuf},
    process::{Child, Command, Stdio},
    time::Duration,
};

use anyhow::{Context, Result, bail, ensure};
use serde::Deserialize;
use serde_json::{Value, json};

use crate::{
    agent::{Identity, RemoteBackend, Req},
    backend::Backend,
    journal::{LogBatch, LogOptions},
    model::{
        Action, Lifecycle as Lc, LifecycleAction, MachineState, Node,
        PowerState as Ps, WindowAction, WindowInfo,
    },
    processes::{ProcessInfo, SignalAction},
    session::{read_jsonl, write_line},
};

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct VmConfig {
    pub uuid: String,
    pub qmp_socket: PathBuf,
    pub start_command: Vec<String>,
}

struct Qmp {
    stream: BufReader<UnixStream>,
    events: Vec<Value>,
}

impl Qmp {
    fn connect(path: &Path) -> Result<Option<Self>> {
        let s = match UnixStream::connect(path) {
            Ok(s) => s,
            Err(e)
                if matches!(
                    e.kind(),
                    ErrorKind::NotFound | ErrorKind::ConnectionRefused
                ) =>
            {
                return Ok(None);
            }
            Err(e) => return Err(e.into()),
        };
        let to = Some(Duration::from_secs(3));
        s.set_read_timeout(to)?;
        s.set_write_timeout(to)?;
        let mut q = Self {
            stream: BufReader::new(s),
            events: Vec::new(),
        };
        ensure!(q.read()?.get("QMP").is_some(), "invalid QMP greeting");
        q.cmd("qmp_capabilities")?;
        Ok(Some(q))
    }

    fn read(&mut self) -> Result<Value> {
        let mut line = Vec::new();
        ensure!(read_jsonl(&mut self.stream, 1 << 20, &mut line)?, "QMP EOF");
        Ok(serde_json::from_slice(&line)?)
    }

    fn cmd(&mut self, cmd: &str) -> Result<Value> {
        write_line(self.stream.get_mut(), &json!({"execute": cmd}), true)?;
        loop {
            let m = self.read()?;
            if m.get("event").is_some() {
                if self.events.len() >= 256 {
                    self.events.remove(0);
                }
                self.events.push(m);
            } else if let Some(e) = m.get("error") {
                bail!("QMP {cmd}: {e}");
            } else if let Some(r) = m.get("return") {
                return Ok(r.clone());
            }
        }
    }
}

pub struct VmBackend {
    cfg: VmConfig,
    agent_cmd: Vec<String>,
    app: Vec<String>,
    logs: Vec<LogOptions>,
    agent: Option<RemoteBackend>,
    qmp: Option<Qmp>,
    child: Option<Child>,
    st: MachineState,
    reconnect: bool,
    prev_boot: Option<String>,
}

impl VmBackend {
    pub fn new(
        cfg: VmConfig,
        agent_cmd: Vec<String>,
        app: Vec<String>,
        logs: Vec<LogOptions>,
    ) -> Result<Self> {
        ensure!(
            !cfg.uuid.is_empty()
                && !cfg.start_command.is_empty()
                && !agent_cmd.is_empty()
                && !app.is_empty(),
            "invalid VM/agent/app config"
        );
        let mut b = Self {
            cfg,
            agent_cmd,
            app,
            logs,
            agent: None,
            qmp: None,
            child: None,
            st: MachineState::default(),
            reconnect: true,
            prev_boot: None,
        };
        b.refresh()?;
        Ok(b)
    }

    fn agent_mut(&mut self) -> Result<&mut RemoteBackend> {
        self.agent.as_mut().context("guest agent unavailable")
    }

    fn live(&mut self) -> Result<&mut RemoteBackend> {
        ensure!(
            self.st.agent_connected && self.st.fault.is_none(),
            "offline"
        );
        self.agent_mut()
    }

    fn refresh(&mut self) -> Result<()> {
        if let Some(c) = &mut self.child
            && let Some(rc) = c.try_wait()?
        {
            self.child = None;
            if !rc.success()
                && !matches!(
                    self.st.transition,
                    Some(Lc::PowerOff | Lc::Shutdown)
                )
            {
                self.st.fault = Some(format!("VM exited: {rc}"));
            }
        }
        if self.qmp.is_none()
            && let Some(mut q) = Qmp::connect(&self.cfg.qmp_socket)?
        {
            let ok = q.cmd("query-uuid")?["UUID"]
                .as_str()
                .is_some_and(|s| s.eq_ignore_ascii_case(&self.cfg.uuid));
            ensure!(ok, "QMP UUID mismatch");
            self.qmp = Some(q);
        }
        let prev = self.st.power.clone();
        self.st.power = match &mut self.qmp {
            Some(q) => match q.cmd("query-status") {
                Ok(v) => {
                    self.st.events.append(&mut q.events);
                    if self.st.events.len() > 256 {
                        let drop_n = self.st.events.len() - 256;
                        self.st.events.drain(..drop_n);
                    }
                    match v["status"].as_str() {
                        Some("running") => Ps::Running,
                        Some("suspended") => Ps::Suspended,
                        Some("shutdown") => Ps::Off,
                        Some(
                            "paused" | "prelaunch" | "inmigrate"
                            | "postmigrate",
                        ) => Ps::Paused,
                        o => bail!("unsupported QMP state: {o:?}"),
                    }
                }
                Err(e) => {
                    self.st.events.append(&mut q.events);
                    self.qmp = None;
                    if Qmp::connect(&self.cfg.qmp_socket)?.is_some() {
                        return Err(e);
                    }
                    Ps::Off
                }
            },
            None => Ps::Off,
        };
        if self.st.events.iter().any(|e| e["event"] == "WATCHDOG") {
            self.st.fault = Some("VM watchdog fired".into());
        }
        if self.st.power == Ps::Off {
            self.agent = None;
            if prev != Ps::Off
                && !matches!(
                    self.st.transition,
                    Some(Lc::Shutdown | Lc::PowerOff | Lc::Reboot | Lc::Reset)
                )
            {
                self.st.fault = Some("VM powered off unexpectedly".into());
            }
        }
        self.refresh_agent()?;
        let done = match self.st.transition {
            Some(Lc::Suspend) => self.st.power == Ps::Suspended,
            Some(Lc::Shutdown | Lc::PowerOff) => self.st.power == Ps::Off,
            Some(Lc::Wake | Lc::PowerOn | Lc::Reboot | Lc::Reset) => {
                self.st.agent_connected
            }
            Some(Lc::Wait) => true,
            None => false,
        };
        if done {
            self.st.transition = None;
        }
        Ok(())
    }

    fn refresh_agent(&mut self) -> Result<()> {
        self.st.agent_connected = false;
        let busy =
            matches!(self.st.transition, Some(Lc::Suspend | Lc::Shutdown));
        if self.st.power != Ps::Running || self.st.fault.is_some() || busy {
            return Ok(());
        }
        if let Some(a) = &mut self.agent {
            match a.call::<Identity>(Req::Identity) {
                Ok(id) => {
                    ensure!(
                        id.vm_uuid.eq_ignore_ascii_case(&self.cfg.uuid),
                        "UUID"
                    );
                    if self
                        .st
                        .boot_id
                        .as_ref()
                        .is_some_and(|b| b != &id.boot_id)
                    {
                        self.st.fault =
                            Some("guest rebooted unexpectedly".into());
                    } else {
                        self.st.boot_id = Some(id.boot_id);
                        self.st.agent_connected = true;
                    }
                }
                Err(e) => {
                    self.agent = None;
                    if !self.reconnect {
                        self.st.fault = Some(format!("agent lost: {e:#}"));
                    }
                }
            }
        }
        if self.agent.is_none()
            && self.reconnect
            && let Ok(mut a) = RemoteBackend::connect(&self.agent_cmd, true)
            && let Ok(id) = a.call::<Identity>(Req::Identity)
        {
            ensure!(id.vm_uuid.eq_ignore_ascii_case(&self.cfg.uuid), "UUID");
            let req = Req::Launch(self.app.clone(), self.logs.clone());
            if self.prev_boot.as_ref().is_none_or(|b| b != &id.boot_id) {
                match a.call::<()>(req) {
                    Ok(()) => {
                        self.st.boot_id = Some(id.boot_id);
                        self.st.application_generation += 1;
                        self.st.agent_connected = true;
                        (self.agent, self.reconnect) = (Some(a), false);
                    }
                    Err(e) => {
                        eprintln!(
                            "[bombadil-linux] guest launch failed ({e:#})"
                        );
                        if self.st.transition.is_none() {
                            self.st.fault =
                                Some(format!("guest launch failed: {e:#}"));
                        }
                    }
                }
            }
        }
        Ok(())
    }

    fn transition(&mut self, op: Lc) -> Result<()> {
        match op {
            Lc::PowerOn => {
                ensure!(
                    self.st.power == Ps::Off && self.qmp.is_none(),
                    "not off"
                );
                let (p, args) = self.cfg.start_command.split_first().unwrap();
                self.child = Some(
                    Command::new(p)
                        .args(args)
                        .stdin(Stdio::null())
                        .stdout(Stdio::null())
                        .stderr(Stdio::inherit())
                        .spawn()
                        .context("start VM")?,
                );
            }
            Lc::PowerOff | Lc::Reset | Lc::Wake => {
                ensure!(self.st.power != Ps::Off, "VM must be on");
                ensure!(
                    op != Lc::Wake || self.st.power == Ps::Suspended,
                    "state"
                );
                ensure!(
                    op != Lc::Reset || self.st.power == Ps::Running,
                    "state"
                );
                let cmd = match op {
                    Lc::PowerOff => "quit",
                    Lc::Reset => "system_reset",
                    _ => "system_wakeup",
                };
                self.qmp.as_mut().context("QMP unavailable")?.cmd(cmd)?;
            }
            Lc::Suspend | Lc::Shutdown | Lc::Reboot => {
                ensure!(self.st.agent_connected, "guest offline");
                self.agent_mut()?.call::<()>(Req::Power(op))?;
            }
            Lc::Wait => {}
        }
        if matches!(op, Lc::PowerOff | Lc::Shutdown | Lc::Reset | Lc::Reboot) {
            self.agent = None;
        }
        if matches!(op, Lc::PowerOn | Lc::Reset | Lc::Reboot | Lc::PowerOff) {
            self.st.events.clear();
            if let Some(q) = &mut self.qmp {
                q.events.clear();
            }
        }
        if matches!(op, Lc::PowerOn | Lc::Reset | Lc::Reboot) {
            (self.reconnect, self.prev_boot) = (true, self.st.boot_id.clone());
        }
        Ok(())
    }
}

impl Backend for VmBackend {
    fn processes(&mut self) -> Result<Option<Vec<ProcessInfo>>> {
        self.agent_mut()?.processes()
    }
    fn observe(&mut self) -> Result<(bool, Vec<Node>)> {
        self.agent_mut()?.observe()
    }
    fn windows(&mut self) -> Result<Vec<WindowInfo>> {
        self.agent_mut()?.windows()
    }
    fn logs(&mut self) -> Result<Vec<LogBatch>> {
        self.agent_mut()?.logs()
    }
    fn apply(&mut self, a: &Action) -> Result<()> {
        self.live()?.apply(a)
    }
    fn apply_window(&mut self, a: &WindowAction) -> Result<()> {
        self.live()?.apply_window(a)
    }
    fn signal(&mut self, a: &SignalAction) -> Result<()> {
        a.validate()?;
        if let Err(e) = self.live()?.call::<()>(Req::Signal(a.clone())) {
            self.st.fault = Some(format!("{e:#}"));
            (self.st.agent_connected, self.agent) = (false, None);
        }
        Ok(())
    }
    fn machine(&mut self) -> Result<Option<MachineState>> {
        if let Err(e) = self.refresh() {
            self.st.fault = Some(format!("{e:#}"));
            self.st.agent_connected = false;
        }
        Ok(Some(self.st.clone()))
    }
    fn commit_observation(&mut self) {
        self.st.events.clear();
    }
    fn lifecycle(&mut self, a: &LifecycleAction) -> Result<()> {
        a.validate()?;
        ensure!(self.st.fault.is_none(), "machine has a fault");
        self.st.transition = Some(a.lifecycle);
        if let Err(e) = self.transition(a.lifecycle) {
            self.st.fault = Some(format!("{e:#}"));
        }
        Ok(())
    }
    fn terminate(&mut self) -> Result<()> {
        if self.st.agent_connected
            && let Some(a) = &mut self.agent
        {
            a.terminate()?;
        }
        self.agent = None;
        Ok(())
    }
}
