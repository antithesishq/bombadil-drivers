use anyhow::{Result, ensure};
use clap::{Parser, ValueEnum};

#[derive(Clone, Copy, ValueEnum)]
enum FormatArg {
    Jpeg,
    Png,
}

/// Black-box Bombadil driver for Windows apps (UI Automation and SendInput).
///
/// Speaks Bombadil's external protocol on stdin and stdout; run it as the
/// command after `--` in `bombadil external test` or `fuzz`.
#[derive(Parser)]
struct Cli {
    /// Allow real mouse and keyboard input. Input goes to the signed-in
    /// desktop, so only pass this in a disposable VM.
    #[arg(long)]
    enable_input: bool,
    /// Also track processes with this executable name, such as
    /// `CalculatorApp.exe` for an app the command only activates. They are
    /// stopped before the app starts and when the session ends.
    #[arg(long)]
    process_name: Option<String>,
    /// Send a screenshot of the app's first window with each state.
    #[arg(long)]
    screenshots: bool,
    /// Screenshot format (`jpeg` or `png`).
    #[arg(long, value_enum, default_value_t = FormatArg::Jpeg)]
    screenshot_format: FormatArg,
    /// JPEG screenshot quality (1-100).
    #[arg(long, default_value_t = 50, value_parser = clap::value_parser!(u8).range(1..=100))]
    screenshot_quality: u8,
    /// Maximum ms to wait for compositor/UIA quiescence after an action
    /// (0 skips the post-action wait).
    #[arg(long, default_value_t = 40)]
    settle_timeout_ms: u64,
    /// Log per-step phase timings to stderr.
    #[arg(long)]
    profile: bool,
    /// The app to launch, and its arguments.
    #[arg(required = true, last = true)]
    command: Vec<String>,
}

fn main() -> Result<()> {
    let cli = Cli::parse();
    ensure!(
        cli.enable_input,
        "input is disabled; pass --enable-input only in a disposable VM"
    );
    run(cli)
}

#[cfg(windows)]
fn run(cli: Cli) -> Result<()> {
    use bombadil_windows::{platform, protocol, screenshot::ScreenshotFormat};
    use std::time::Duration;

    let screenshot_format = match cli.screenshot_format {
        FormatArg::Jpeg => ScreenshotFormat::Jpeg,
        FormatArg::Png => ScreenshotFormat::Png,
    };

    protocol::serve(
        "bombadil-windows",
        std::io::stdin().lock(),
        std::io::stdout().lock(),
        cli.profile,
        || {
            Ok(Box::new(platform::Desktop::launch(platform::Config {
                command: cli.command,
                process_name: cli.process_name,
                screenshots: cli.screenshots,
                screenshot_format,
                screenshot_quality: cli.screenshot_quality,
                settle_timeout: Duration::from_millis(cli.settle_timeout_ms),
                profile: cli.profile,
            })?))
        },
    )
}

#[cfg(not(windows))]
fn run(_: Cli) -> Result<()> {
    anyhow::bail!("bombadil-windows only runs on Windows")
}
