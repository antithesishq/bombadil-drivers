use std::{
    fs::File,
    io::{BufReader, Read},
    os::fd::RawFd,
    path::PathBuf,
    sync::atomic::{AtomicI32, Ordering},
    time::Duration,
};

use anyhow::{Result, ensure};
use bombadil_linux::{
    accessibility::Accessibility,
    agent::{self, RemoteBackend},
    backend::{Backend, DEFAULT_SETTLE_MS, DesktopBackend, DesktopConfig},
    compositor::{CompositorConfig, DEFAULT_HEIGHT, DEFAULT_WIDTH, parse_size},
    journal::LogOptions,
    machine::VmBackend,
    processes::{self, ProcessTarget},
    screenshot::DEFAULT_JPEG_QUALITY,
    session,
};
use clap::{Parser, Subcommand};
use serde::de::DeserializeOwned;

#[derive(Parser)]
#[command(
    about = "Pure black-box Linux desktop driver (Smithay Wayland / AT-SPI2)"
)]
struct Cli {
    #[command(subcommand)]
    command: Command,
}

#[derive(Subcommand)]
enum Command {
    /// Restricted helper installed in a disposable guest's sudo policy.
    Signal {
        #[arg(long)]
        pid: u32,
        #[arg(long)]
        start_time_ticks: String,
        #[arg(long)]
        vm_uuid: String,
    },
    /// Guest transport endpoint; runs apps inside the embedded headless Smithay compositor.
    Agent {
        /// Virtual output size (WxH, e.g. 1280x720).
        #[arg(long, value_parser = parse_size, default_value = "1280x720")]
        size: (u32, u32),
        /// Share host XDG_{CONFIG,DATA,CACHE,STATE}_HOME instead of isolating per run.
        #[arg(long)]
        share_xdg: bool,
    },
    Inspect {
        #[arg(long)]
        pid: u32,
    },
    /// Host-side version-0 JSONL driver for `bombadil external`.
    Run {
        /// Run headlessly without opening a preview window on the host Wayland display.
        #[arg(long, conflicts_with_all = ["agent_command", "vm_config"])]
        headless: bool,
        /// Virtual output size (WxH, e.g. 1280x720).
        #[arg(
            long,
            conflicts_with_all = ["agent_command", "vm_config"],
            value_parser = parse_size,
            default_value = "1280x720"
        )]
        size: (u32, u32),
        /// Share host XDG_{CONFIG,DATA,CACHE,STATE}_HOME instead of isolating per run.
        #[arg(long, conflicts_with_all = ["agent_command", "vm_config"])]
        share_xdg: bool,
        #[arg(long)]
        agent_command: Option<PathBuf>,
        #[arg(long, requires = "enable_lifecycle", requires = "agent_command")]
        vm_config: Option<PathBuf>,
        #[arg(long, requires = "vm_config")]
        enable_lifecycle: bool,
        #[arg(long)]
        log_options: Option<PathBuf>,
        #[arg(long)]
        processes: bool,
        #[arg(long)]
        no_screenshots: bool,
        #[arg(long, default_value_t = DEFAULT_JPEG_QUALITY, value_parser = clap::value_parser!(u8).range(1..=100))]
        screenshot_quality: u8,
        #[arg(long, value_parser = clap::value_parser!(u64).range(0..=5_000))]
        settle_ms: Option<u64>,
        #[arg(long, default_value_t = 3, value_parser = clap::value_parser!(u64).range(1..=10))]
        outcome_seconds: u64,
        /// Emit startup, per-step, and end-of-session timing/RSS diagnostics to stderr.
        #[arg(long)]
        profile: bool,
        #[arg(required = true, last = true)]
        command: Vec<String>,
    },
}

fn read_json<T: DeserializeOwned>(p: PathBuf) -> Result<T> {
    Ok(serde_json::from_reader(File::open(p)?)?)
}

fn preview_title(command: &[String]) -> String {
    let name = command
        .first()
        .and_then(|s| std::path::Path::new(s).file_name())
        .and_then(|s| s.to_str())
        .filter(|s| !s.is_empty());
    match name {
        Some(n) => format!("Bombadil — {n}"),
        None => "Bombadil".into(),
    }
}

static STOP_SIGNAL: AtomicI32 = AtomicI32::new(0);

extern "C" fn on_stop_signal(sig: libc::c_int) {
    STOP_SIGNAL.store(sig, Ordering::SeqCst);
}

fn install_signal_handlers() {
    unsafe {
        let mut sa: libc::sigaction = std::mem::zeroed();
        sa.sa_sigaction = on_stop_signal as *const () as usize;
        // Omit SA_RESTART so blocking stdin poll/read wakes with EINTR.
        sa.sa_flags = 0;
        libc::sigemptyset(&mut sa.sa_mask);
        libc::sigaction(libc::SIGTERM, &sa, std::ptr::null_mut());
        libc::sigaction(libc::SIGINT, &sa, std::ptr::null_mut());
    }
}

struct SignalStdin {
    fd: RawFd,
}

impl Read for SignalStdin {
    fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        loop {
            if STOP_SIGNAL.load(Ordering::SeqCst) != 0 {
                return Ok(0);
            }
            let mut pfd = libc::pollfd {
                fd: self.fd,
                events: libc::POLLIN,
                revents: 0,
            };
            let rc = unsafe { libc::poll(&mut pfd, 1, 100) };
            if rc == 0 {
                continue;
            }
            if rc < 0 {
                let err = std::io::Error::last_os_error();
                if err.kind() == std::io::ErrorKind::Interrupted {
                    continue;
                }
                return Err(err);
            }
            if STOP_SIGNAL.load(Ordering::SeqCst) != 0 {
                return Ok(0);
            }
            let n = unsafe {
                libc::read(
                    self.fd,
                    buf.as_mut_ptr().cast::<libc::c_void>(),
                    buf.len(),
                )
            };
            if n < 0 {
                let err = std::io::Error::last_os_error();
                if err.kind() == std::io::ErrorKind::Interrupted {
                    continue;
                }
                return Err(err);
            }
            return Ok(n as usize);
        }
    }
}

fn serve<B: Backend>(
    to: Duration,
    stall: u64,
    f: impl FnOnce() -> Result<B>,
) -> Result<()> {
    install_signal_handlers();
    let res = session::serve_with_timeout(
        BufReader::new(SignalStdin {
            fd: libc::STDIN_FILENO,
        }),
        std::io::stdout().lock(),
        f,
        to,
        stall,
    );
    let sig = STOP_SIGNAL.load(Ordering::SeqCst);
    if res.is_ok() && sig != 0 {
        std::process::exit(128 + sig);
    }
    res
}

fn main() -> Result<()> {
    match Cli::parse().command {
        Command::Signal {
            pid,
            start_time_ticks,
            vm_uuid,
        } => {
            ensure!(
                std::path::Path::new("/etc/sudoers.d/bombadil-vm").is_file(),
                "requires disposable Bombadil guest"
            );
            let actual =
                std::fs::read_to_string("/sys/class/dmi/id/product_uuid")?;
            ensure!(actual.trim().eq_ignore_ascii_case(&vm_uuid), "UUID");
            processes::kill(&ProcessTarget {
                pid,
                start_time_ticks,
            })
        }
        Command::Agent { size, share_xdg } => {
            let (w, h) = size;
            agent::serve(|args, logs| {
                DesktopBackend::launch(
                    args,
                    DesktopConfig {
                        compositor: CompositorConfig {
                            width: if w > 0 { w } else { DEFAULT_WIDTH },
                            height: if h > 0 { h } else { DEFAULT_HEIGHT },
                            headless: true,
                            screenshots: false,
                            screenshot_quality: DEFAULT_JPEG_QUALITY,
                            private_bus: true,
                            isolate_xdg: !share_xdg,
                            title: preview_title(args),
                            host_wayland_socket: None,
                        },
                        include_processes: true,
                        window_settle: Duration::from_millis(DEFAULT_SETTLE_MS),
                        logs,
                        profile: false,
                    },
                )
            })
        }
        Command::Inspect { pid } => {
            let ns = Accessibility::connect()?.nodes(pid)?;
            println!("{}", serde_json::to_string_pretty(&ns)?);
            Ok(())
        }
        Command::Run {
            headless,
            size,
            share_xdg,
            agent_command,
            vm_config,
            enable_lifecycle: _,
            log_options,
            processes,
            no_screenshots,
            screenshot_quality,
            settle_ms,
            outcome_seconds,
            profile,
            command,
        } => {
            let to = Duration::from_secs(outcome_seconds);
            let stall = if vm_config.is_some() {
                session::DEFAULT_STALL_TIMEOUT_MS
            } else {
                60_000
            };
            let logs = move || -> Result<Vec<LogOptions>> {
                Ok(log_options.map(read_json).transpose()?.unwrap_or_default())
            };
            match (agent_command, vm_config) {
                (Some(ap), Some(vp)) => serve(to, stall, || {
                    VmBackend::new(
                        read_json(vp)?,
                        read_json(ap)?,
                        command,
                        logs()?,
                    )
                }),
                (Some(ap), None) => serve(to, stall, || {
                    let a: Vec<String> = read_json(ap)?;
                    RemoteBackend::launch(&a, command, logs()?, processes)
                }),
                (None, _) => {
                    if !headless {
                        let has_display = std::env::var_os("WAYLAND_DISPLAY")
                            .is_some_and(|v| !v.is_empty());
                        ensure!(
                            has_display,
                            "no Wayland display available (WAYLAND_DISPLAY is unset); pass --headless to run without a visible window"
                        );
                    }
                    let shots = !no_screenshots;
                    let (w, h) = size;
                    let compositor = CompositorConfig {
                        width: if w > 0 { w } else { DEFAULT_WIDTH },
                        height: if h > 0 { h } else { DEFAULT_HEIGHT },
                        headless,
                        screenshots: shots,
                        screenshot_quality,
                        private_bus: true,
                        isolate_xdg: !share_xdg,
                        title: preview_title(&command),
                        host_wayland_socket: None,
                    };
                    serve(to, stall, || {
                        DesktopBackend::launch(
                            &command,
                            DesktopConfig {
                                compositor,
                                include_processes: processes,
                                window_settle: Duration::from_millis(
                                    settle_ms.unwrap_or(DEFAULT_SETTLE_MS),
                                ),
                                logs: logs()?,
                                profile,
                            },
                        )
                    })
                }
            }
        }
    }
}
