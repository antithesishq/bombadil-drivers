use std::{fs::File, path::PathBuf, time::Duration};

use anyhow::{Result, ensure};
use bombadil_linux::{
    accessibility::Accessibility,
    agent::{self, RemoteBackend},
    backend::{
        Backend, DEFAULT_DAMAGE_SETTLE_MS, DEFAULT_FIXED_SETTLE_MS,
        DesktopBackend, DesktopConfig,
    },
    headless::{
        DEFAULT_HEADLESS_HEIGHT, DEFAULT_HEADLESS_WIDTH, HeadlessConfig,
        parse_size,
    },
    journal::LogOptions,
    machine::VmBackend,
    processes::{self, ProcessTarget},
    screenshot::DEFAULT_JPEG_QUALITY,
    session,
};
use clap::{Parser, Subcommand};
use serde::de::DeserializeOwned;

#[derive(Parser)]
#[command(about = "Pure black-box Linux desktop driver (Wayland / AT-SPI2)")]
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
    /// Guest transport endpoint; keep this inside a disposable desktop VM.
    Agent {
        #[arg(long)]
        enable_input: bool,
    },
    Inspect {
        #[arg(long)]
        pid: u32,
    },
    /// Host-side version-0 JSONL driver for `bombadil external`.
    Run {
        #[arg(long)]
        enable_input: bool,
        /// Run the app inside an embedded Smithay headless Wayland compositor
        /// with an isolated Wayland socket and private D-Bus/AT-SPI bus (safe
        /// for `--parallelism N`).
        #[arg(long, conflicts_with_all = ["agent_command", "vm_config"])]
        headless: bool,
        /// Virtual output size for `--headless` (WxH, e.g. 1280x720).
        #[arg(
            long,
            requires = "headless",
            value_parser = parse_size,
            default_value = "1280x720"
        )]
        headless_size: (u32, u32),
        /// Share host XDG_{CONFIG,DATA,CACHE,STATE}_HOME in `--headless` mode
        /// instead of isolating per run.
        #[arg(long, requires = "headless")]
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

fn serve<B: Backend>(
    to: Duration,
    stall: u64,
    f: impl FnOnce() -> Result<B>,
) -> Result<()> {
    session::serve_with_timeout(
        std::io::stdin().lock(),
        std::io::stdout().lock(),
        f,
        to,
        stall,
    )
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
        Command::Agent { enable_input } => {
            ensure!(enable_input, "input is disabled; pass --enable-input");
            agent::serve(|args, logs| {
                DesktopBackend::launch(
                    args,
                    DesktopConfig {
                        screenshots: false,
                        screenshot_quality: DEFAULT_JPEG_QUALITY,
                        include_processes: true,
                        window_settle: Duration::from_millis(
                            DEFAULT_FIXED_SETTLE_MS,
                        ),
                        logs,
                        headless: None,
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
            enable_input,
            headless,
            headless_size,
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
            ensure!(
                enable_input || headless,
                "input is disabled; pass --enable-input (or --headless)"
            );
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
                    let shots = !no_screenshots;
                    let def = if shots || headless {
                        DEFAULT_DAMAGE_SETTLE_MS
                    } else {
                        DEFAULT_FIXED_SETTLE_MS
                    };
                    let headless_cfg = headless.then(|| {
                        let (w, h) = headless_size;
                        HeadlessConfig {
                            width: if w > 0 {
                                w
                            } else {
                                DEFAULT_HEADLESS_WIDTH
                            },
                            height: if h > 0 {
                                h
                            } else {
                                DEFAULT_HEADLESS_HEIGHT
                            },
                            screenshots: shots,
                            screenshot_quality,
                            private_bus: true,
                            isolate_xdg: !share_xdg,
                        }
                    });
                    serve(to, stall, || {
                        DesktopBackend::launch(
                            &command,
                            DesktopConfig {
                                screenshots: shots,
                                screenshot_quality,
                                include_processes: processes,
                                window_settle: Duration::from_millis(
                                    settle_ms.unwrap_or(def),
                                ),
                                logs: logs()?,
                                headless: headless_cfg,
                                profile,
                            },
                        )
                    })
                }
            }
        }
    }
}
