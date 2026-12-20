use std::{
    fs,
    io::{BufRead, BufReader},
    os::unix::process::CommandExt,
    path::{Path, PathBuf},
    process::{Child, Command, Stdio},
    sync::mpsc,
    thread::{self, JoinHandle},
    time::{Duration, Instant},
};

use anyhow::{Context, Result, bail, ensure};
use tokio::sync::oneshot;
use zbus::interface;

const STARTUP_TIMEOUT: Duration = Duration::from_secs(8);

/// Minimal isolated D-Bus daemon config: no host service activation, local user only.
fn dbus_conf(addr: &str) -> String {
    format!(
        r#"<!DOCTYPE busconfig PUBLIC "-//freedesktop//DTD D-Bus Bus Configuration 1.0//EN"
 "http://www.freedesktop.org/standards/dbus/1.0/busconfig.dtd">
<busconfig>
  <type>session</type>
  <listen>{addr}</listen>
  <auth>EXTERNAL</auth>
  <policy context="default">
    <allow send_destination="*" eavesdrop="true"/>
    <allow eavesdrop="true"/>
    <allow own="*"/>
  </policy>
</busconfig>
"#
    )
}

/// Isolated per-run D-Bus session bus + AT-SPI2 accessibility bus.
///
/// Each run gets its own private `dbus-daemon` pair, an in-process
/// `org.a11y.Bus` responder on the session bus, and its own `at-spi2-registryd`,
/// so parallel Bombadil runs (`--parallelism N`) never contend on a shared bus.
pub(crate) struct PrivateBus {
    session_addr: String,
    atspi_addr: String,
    session_daemon: Child,
    atspi_daemon: Child,
    registry: Child,
    bridge_stop: Option<oneshot::Sender<()>>,
    bridge_thread: Option<JoinHandle<()>>,
}

struct A11yBusService {
    atspi_addr: String,
}

#[interface(name = "org.a11y.Bus")]
impl A11yBusService {
    fn get_address(&self) -> String {
        self.atspi_addr.clone()
    }
}

struct A11yStatusService;

#[interface(name = "org.a11y.Status")]
impl A11yStatusService {
    #[zbus(property)]
    fn is_enabled(&self) -> bool {
        true
    }

    #[zbus(property)]
    fn screen_reader_enabled(&self) -> bool {
        false
    }
}

impl PrivateBus {
    pub(crate) fn start(runtime_dir: &Path) -> Result<Self> {
        let dbus_bin = find_binary("dbus-daemon", &["/usr/bin/dbus-daemon"])
            .context("dbus-daemon not found")?;
        let registryd_bin = find_registryd().context(
            "at-spi2-registryd not found (set BOMBADIL_ATSPI_REGISTRYD)",
        )?;

        let session_sock = runtime_dir.join("session.bus");
        let atspi_sock = runtime_dir.join("atspi.bus");
        let session_addr = format!("unix:path={}", session_sock.display());
        let atspi_addr = format!("unix:path={}", atspi_sock.display());

        let session_conf = runtime_dir.join("session.conf");
        let atspi_conf = runtime_dir.join("atspi.conf");
        fs::write(&session_conf, dbus_conf(&session_addr))
            .context("write private session.conf")?;
        fs::write(&atspi_conf, dbus_conf(&atspi_addr))
            .context("write private atspi.conf")?;

        // Launch both daemons concurrently and wait via `--print-address=1`
        // (zero polling sleep).
        let mut session_daemon = spawn_dbus(&dbus_bin, &session_conf)?;
        let mut atspi_daemon = match spawn_dbus(&dbus_bin, &atspi_conf) {
            Ok(c) => c,
            Err(e) => {
                reap(&mut session_daemon);
                return Err(e);
            }
        };

        if let Err(e) = wait_dbus_ready(&mut session_daemon)
            .and_then(|()| wait_dbus_ready(&mut atspi_daemon))
        {
            reap(&mut atspi_daemon);
            reap(&mut session_daemon);
            return Err(e);
        }

        // Single background tokio runtime hosts `org.a11y.Bus`, launches
        // `at-spi2-registryd`, and confirms `org.a11y.atspi.Registry` is owned.
        let (ready_tx, ready_rx) = mpsc::sync_channel::<Result<Child>>(1);
        let (stop_tx, stop_rx) = oneshot::channel::<()>();
        let s_addr = session_addr.clone();
        let a_addr = atspi_addr.clone();
        let bridge_thread = match thread::Builder::new()
            .name("a11y-bus-bridge".into())
            .spawn(move || {
                run_bridge_and_registry(
                    s_addr,
                    a_addr,
                    registryd_bin,
                    ready_tx,
                    stop_rx,
                );
            }) {
            Ok(t) => t,
            Err(e) => {
                reap(&mut atspi_daemon);
                reap(&mut session_daemon);
                return Err(e).context("spawn a11y bus bridge thread");
            }
        };

        let registry = match ready_rx.recv_timeout(STARTUP_TIMEOUT) {
            Ok(Ok(child)) => child,
            Ok(Err(e)) => {
                drop(stop_tx);
                reap(&mut atspi_daemon);
                reap(&mut session_daemon);
                let _ = bridge_thread.join();
                return Err(e);
            }
            Err(_) => {
                drop(stop_tx);
                reap(&mut atspi_daemon);
                reap(&mut session_daemon);
                let _ = bridge_thread.join();
                bail!("private AT-SPI bus startup timeout");
            }
        };

        Ok(Self {
            session_addr,
            atspi_addr,
            session_daemon,
            atspi_daemon,
            registry,
            bridge_stop: Some(stop_tx),
            bridge_thread: Some(bridge_thread),
        })
    }

    pub fn session_address(&self) -> &str {
        &self.session_addr
    }

    pub fn atspi_address(&self) -> &str {
        &self.atspi_addr
    }
}

impl Drop for PrivateBus {
    fn drop(&mut self) {
        let _ = self.bridge_stop.take();
        reap(&mut self.registry);
        reap(&mut self.atspi_daemon);
        reap(&mut self.session_daemon);
        if let Some(t) = self.bridge_thread.take() {
            let _ = t.join();
        }
    }
}

struct ChildGuard(Option<Child>);

impl ChildGuard {
    fn into_inner(mut self) -> Option<Child> {
        self.0.take()
    }
}

impl Drop for ChildGuard {
    fn drop(&mut self) {
        if let Some(mut c) = self.0.take() {
            reap(&mut c);
        }
    }
}

fn install_pdeathsig(cmd: &mut Command) {
    // SAFETY: `getpid` is always safe; `prctl` and `getppid` are
    // async-signal-safe syscalls safe to invoke in `pre_exec`.
    let parent_pid = unsafe { libc::getpid() };
    unsafe {
        cmd.pre_exec(move || {
            if libc::prctl(libc::PR_SET_PDEATHSIG, libc::SIGKILL) != 0 {
                return Err(std::io::Error::last_os_error());
            }
            if libc::getppid() != parent_pid {
                libc::_exit(1);
            }
            Ok(())
        });
    }
}

fn spawn_dbus(bin: &Path, conf: &Path) -> Result<Child> {
    let mut cmd = Command::new(bin);
    cmd.arg(format!("--config-file={}", conf.display()))
        .arg("--nofork")
        .arg("--nopidfile")
        .arg("--print-address=1")
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null());
    install_pdeathsig(&mut cmd);
    cmd.spawn()
        .with_context(|| format!("spawn dbus-daemon ({})", conf.display()))
}

fn wait_dbus_ready(child: &mut Child) -> Result<()> {
    let stdout = child
        .stdout
        .take()
        .context("dbus-daemon stdout pipe missing")?;
    let (tx, rx) = mpsc::sync_channel::<Result<String>>(1);
    thread::spawn(move || {
        let mut line = String::new();
        let res = BufReader::new(stdout)
            .read_line(&mut line)
            .map(|_| line)
            .map_err(anyhow::Error::from);
        let _ = tx.send(res);
    });
    match rx.recv_timeout(STARTUP_TIMEOUT) {
        Ok(Ok(line)) if !line.trim().is_empty() => Ok(()),
        Ok(Ok(_)) => {
            let st = child.try_wait().ok().flatten();
            bail!("dbus-daemon exited early: {st:?}")
        }
        Ok(Err(e)) => Err(e).context("read dbus-daemon address"),
        Err(_) => bail!("timed out waiting for dbus-daemon startup"),
    }
}

fn run_bridge_and_registry(
    session_addr: String,
    atspi_addr: String,
    registryd_bin: PathBuf,
    ready_tx: mpsc::SyncSender<Result<Child>>,
    stop_rx: oneshot::Receiver<()>,
) {
    let rt = match tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
    {
        Ok(rt) => rt,
        Err(e) => {
            let _ = ready_tx.send(Err(e.into()));
            return;
        }
    };
    rt.block_on(async move {
        let mut stop_rx = stop_rx;
        let init_fut = async {
            let s_addr: zbus::Address = session_addr.parse()?;
            let a_addr: zbus::Address = atspi_addr.parse()?;
            let session_conn = zbus::connection::Builder::address(s_addr)?
                .name("org.a11y.Bus")?
                .serve_at(
                    "/org/a11y/bus",
                    A11yBusService {
                        atspi_addr: atspi_addr.clone(),
                    },
                )?
                .serve_at("/org/a11y/bus", A11yStatusService)?
                .build()
                .await?;

            let atspi_conn =
                zbus::connection::Builder::address(a_addr)?.build().await?;

            let mut cmd = Command::new(&registryd_bin);
            cmd.arg("--dbus-name=org.a11y.atspi.Registry")
                .env_remove("DISPLAY")
                .env_remove("WAYLAND_DISPLAY")
                .env_remove("WAYLAND_SOCKET")
                .env("DBUS_SESSION_BUS_ADDRESS", &session_addr)
                .env("AT_SPI_BUS_ADDRESS", &atspi_addr)
                .stdin(Stdio::null())
                .stdout(Stdio::null())
                .stderr(Stdio::null());
            install_pdeathsig(&mut cmd);
            let mut registry = ChildGuard(Some(
                cmd.spawn().context("spawn at-spi2-registryd")?,
            ));

            let dl = Instant::now() + STARTUP_TIMEOUT;
            let mut delay = Duration::from_millis(2);
            loop {
                if let Some(st) = registry.0.as_mut().unwrap().try_wait()? {
                    bail!("at-spi2-registryd exited early: {st}");
                }
                let has_owner: bool = atspi_conn
                    .call_method(
                        Some("org.freedesktop.DBus"),
                        "/org/freedesktop/DBus",
                        Some("org.freedesktop.DBus"),
                        "NameHasOwner",
                        &("org.a11y.atspi.Registry",),
                    )
                    .await?
                    .body()
                    .deserialize()?;
                if has_owner {
                    break;
                }
                if Instant::now() >= dl {
                    bail!("timed out waiting for org.a11y.atspi.Registry");
                }
                tokio::time::sleep(delay).await;
                delay = (delay * 2).min(Duration::from_millis(16));
            }
            let child =
                registry.into_inner().context("at-spi2-registryd missing")?;
            Ok((session_conn, child))
        };

        let init: Result<(zbus::Connection, Child)> = tokio::select! {
            _ = &mut stop_rx => return,
            res = init_fut => res,
        };

        match init {
            Ok((_session_conn, registry)) => {
                if let Err(mpsc::SendError(Ok(mut child))) =
                    ready_tx.send(Ok(registry))
                {
                    reap(&mut child);
                    return;
                }
                let _ = (&mut stop_rx).await;
            }
            Err(e) => {
                let _ = ready_tx.send(Err(e));
            }
        }
    });
}

fn find_registryd() -> Option<PathBuf> {
    if let Some(p) = std::env::var_os("BOMBADIL_ATSPI_REGISTRYD") {
        let pb = PathBuf::from(p);
        if pb.is_file() {
            return Some(pb);
        }
    }
    find_binary(
        "at-spi2-registryd",
        &[
            "/usr/libexec/at-spi2-registryd",
            "/usr/lib/at-spi2-core/at-spi2-registryd",
            "/usr/lib64/at-spi2-core/at-spi2-registryd",
            "/usr/lib/at-spi2-registryd",
            "/run/current-system/sw/libexec/at-spi2-registryd",
        ],
    )
}

fn find_binary(name: &str, fallbacks: &[&str]) -> Option<PathBuf> {
    if let Some(path) = std::env::var_os("PATH") {
        for dir in std::env::split_paths(&path) {
            let cand = dir.join(name);
            if cand.is_file() {
                return Some(cand);
            }
        }
    }
    fallbacks.iter().map(PathBuf::from).find(|p| p.is_file())
}

fn reap(child: &mut Child) {
    let _ = child.kill();
    let _ = child.wait();
}

pub(crate) fn ensure_private_dir_mode(dir: &Path) -> Result<()> {
    use std::os::unix::fs::PermissionsExt;
    fs::set_permissions(dir, fs::Permissions::from_mode(0o700))?;
    ensure!(dir.is_dir(), "runtime dir missing");
    Ok(())
}
