use std::{
    fs,
    os::unix::net::UnixStream,
    path::{Path, PathBuf},
    process::{Child, Command, Stdio},
    sync::mpsc,
    thread::{self, JoinHandle},
    time::{Duration, Instant},
};

use anyhow::{Context, Result, bail, ensure};
use tokio::sync::oneshot;
use zbus::interface;

const STARTUP_TIMEOUT: Duration = Duration::from_secs(3);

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
/// Each headless run gets its own private `dbus-daemon` pair, an in-process
/// `org.a11y.Bus` responder on the session bus, and its own `at-spi2-registryd`,
/// so parallel Bombadil runs (`--parallelism N`) never contend on a shared bus.
pub struct PrivateBus {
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
    pub fn start(runtime_dir: &Path) -> Result<Self> {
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

        let mut session_daemon = spawn_dbus(&dbus_bin, &session_conf)?;
        let mut atspi_daemon = match spawn_dbus(&dbus_bin, &atspi_conf) {
            Ok(c) => c,
            Err(e) => {
                reap(&mut session_daemon);
                return Err(e);
            }
        };

        if let Err(e) = wait_unix_socket(&session_sock, &mut session_daemon)
            .and_then(|()| wait_unix_socket(&atspi_sock, &mut atspi_daemon))
        {
            reap(&mut atspi_daemon);
            reap(&mut session_daemon);
            return Err(e);
        }

        let (bridge_stop, bridge_thread) =
            match spawn_a11y_bus_bridge(&session_addr, &atspi_addr) {
                Ok(pair) => pair,
                Err(e) => {
                    reap(&mut atspi_daemon);
                    reap(&mut session_daemon);
                    return Err(e);
                }
            };

        let mut registry = match Command::new(&registryd_bin)
            .arg("--dbus-name=org.a11y.atspi.Registry")
            .env_remove("DISPLAY")
            .env_remove("WAYLAND_DISPLAY")
            .env_remove("WAYLAND_SOCKET")
            .env("DBUS_SESSION_BUS_ADDRESS", &session_addr)
            .env("AT_SPI_BUS_ADDRESS", &atspi_addr)
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn()
        {
            Ok(c) => c,
            Err(e) => {
                drop(bridge_stop);
                let _ = bridge_thread.join();
                reap(&mut atspi_daemon);
                reap(&mut session_daemon);
                return Err(e).context("spawn at-spi2-registryd");
            }
        };

        if let Err(e) = wait_registry_ready(&atspi_addr, &mut registry) {
            reap(&mut registry);
            drop(bridge_stop);
            let _ = bridge_thread.join();
            reap(&mut atspi_daemon);
            reap(&mut session_daemon);
            return Err(e);
        }

        Ok(Self {
            session_addr,
            atspi_addr,
            session_daemon,
            atspi_daemon,
            registry,
            bridge_stop: Some(bridge_stop),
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
        if let Some(t) = self.bridge_thread.take() {
            let _ = t.join();
        }
        reap(&mut self.registry);
        reap(&mut self.atspi_daemon);
        reap(&mut self.session_daemon);
    }
}

fn spawn_dbus(bin: &Path, conf: &Path) -> Result<Child> {
    Command::new(bin)
        .arg(format!("--config-file={}", conf.display()))
        .arg("--nofork")
        .arg("--nopidfile")
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
        .with_context(|| format!("spawn dbus-daemon ({})", conf.display()))
}

fn wait_unix_socket(sock: &Path, child: &mut Child) -> Result<()> {
    let dl = Instant::now() + STARTUP_TIMEOUT;
    while Instant::now() < dl {
        if let Some(st) = child.try_wait()? {
            bail!("dbus-daemon exited early: {st}");
        }
        if sock.exists() && UnixStream::connect(sock).is_ok() {
            return Ok(());
        }
        thread::sleep(Duration::from_millis(5));
    }
    bail!("timed out waiting for {}", sock.display())
}

fn spawn_a11y_bus_bridge(
    session_addr: &str,
    atspi_addr: &str,
) -> Result<(oneshot::Sender<()>, JoinHandle<()>)> {
    let (ready_tx, ready_rx) = mpsc::sync_channel::<Result<()>>(1);
    let (stop_tx, stop_rx) = oneshot::channel::<()>();
    let s_addr = session_addr.to_owned();
    let a_addr = atspi_addr.to_owned();
    let thread = thread::Builder::new()
        .name("a11y-bus-bridge".into())
        .spawn(move || {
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
                let res: Result<zbus::Connection> = async {
                    let addr: zbus::Address = s_addr.parse()?;
                    let conn = zbus::connection::Builder::address(addr)?
                        .name("org.a11y.Bus")?
                        .serve_at(
                            "/org/a11y/bus",
                            A11yBusService { atspi_addr: a_addr },
                        )?
                        .serve_at("/org/a11y/bus", A11yStatusService)?
                        .build()
                        .await?;
                    Ok(conn)
                }
                .await;
                match res {
                    Ok(_conn) => {
                        let _ = ready_tx.send(Ok(()));
                        let _ = stop_rx.await;
                    }
                    Err(e) => {
                        let _ = ready_tx.send(Err(e));
                    }
                }
            });
        })
        .context("spawn org.a11y.Bus bridge thread")?;

    match ready_rx.recv_timeout(STARTUP_TIMEOUT) {
        Ok(Ok(())) => Ok((stop_tx, thread)),
        Ok(Err(e)) => {
            drop(stop_tx);
            let _ = thread.join();
            Err(e)
        }
        Err(_) => {
            drop(stop_tx);
            bail!("org.a11y.Bus bridge startup timeout")
        }
    }
}

fn wait_registry_ready(atspi_addr: &str, registry: &mut Child) -> Result<()> {
    let rt = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()?;
    let addr: zbus::Address = atspi_addr.parse()?;
    let dl = Instant::now() + STARTUP_TIMEOUT;
    rt.block_on(async {
        let conn = zbus::connection::Builder::address(addr)?.build().await?;
        while Instant::now() < dl {
            if let Some(st) = registry.try_wait()? {
                bail!("at-spi2-registryd exited early: {st}");
            }
            let has_owner: bool = conn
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
                return Ok(());
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        bail!("timed out waiting for org.a11y.atspi.Registry")
    })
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
    let perm = fs::Permissions::from_mode(0o700);
    fs::set_permissions(dir, perm)?;
    ensure!(dir.is_dir(), "runtime dir missing");
    Ok(())
}
