use std::time::{Duration, Instant};

/// Startup phase timings (in milliseconds) for `--profile` diagnostics.
#[derive(Clone, Debug, Default)]
pub struct StartupProfile {
    pub mode: &'static str,
    pub private_bus_ms: f64,
    pub compositor_ms: f64,
    pub spawn_ms: f64,
    pub a11y_connect_ms: f64,
    pub first_window_ms: f64,
    pub a11y_ready_ms: f64,
    pub total_ms: f64,
}

/// Per-step phase timings for `--profile` diagnostics.
#[derive(Clone, Debug, Default)]
pub struct StepProfile {
    pub kind: &'static str,
    pub apply_ms: f64,
    pub settle_ms: f64,
    pub observe_ms: f64,
    pub screenshot_ms: f64,
    pub screenshot_cached: bool,
    pub screenshot_bytes: usize,
    pub total_ms: f64,
}

/// Lightweight, zero-overhead-when-disabled session profiler (`--profile`).
pub struct Profiler {
    enabled: bool,
    started: Instant,
    steps: Vec<StepProfile>,
}

impl Profiler {
    pub fn new(enabled: bool) -> Self {
        Self {
            enabled,
            started: Instant::now(),
            steps: Vec::new(),
        }
    }

    pub fn enabled(&self) -> bool {
        self.enabled
    }

    pub fn log_startup(&self, s: &StartupProfile) {
        if !self.enabled {
            return;
        }
        eprintln!(
            "[profile] startup mode={} total={:.2}ms (bus={:.2}ms comp={:.2}ms spawn={:.2}ms a11y_conn={:.2}ms first_win={:.2}ms a11y_ready={:.2}ms)",
            s.mode,
            s.total_ms,
            s.private_bus_ms,
            s.compositor_ms,
            s.spawn_ms,
            s.a11y_connect_ms,
            s.first_window_ms,
            s.a11y_ready_ms,
        );
    }

    pub fn record_step(&mut self, step: StepProfile) {
        if !self.enabled {
            return;
        }
        let idx = self.steps.len();
        eprintln!(
            "[profile] step={idx} kind={} total={:.2}ms apply={:.2}ms settle={:.2}ms observe={:.2}ms shot={:.2}ms(cached={},{}B)",
            step.kind,
            step.total_ms,
            step.apply_ms,
            step.settle_ms,
            step.observe_ms,
            step.screenshot_ms,
            step.screenshot_cached,
            step.screenshot_bytes,
        );
        self.steps.push(step);
    }

    pub fn log_summary(&self) {
        if !self.enabled {
            return;
        }
        let wall_s = self.started.elapsed().as_secs_f64().max(1e-6);
        let n = self.steps.len();
        let hwm_mb = read_vm_hwm_kb() as f64 / 1024.0;
        if n == 0 {
            eprintln!(
                "[profile] summary steps=0 wall={wall_s:.2}s peak_rss={hwm_mb:.1}MB"
            );
            return;
        }
        let mut totals: Vec<f64> =
            self.steps.iter().map(|s| s.total_ms).collect();
        let mut shots: Vec<f64> =
            self.steps.iter().map(|s| s.screenshot_ms).collect();
        let mut applies: Vec<f64> =
            self.steps.iter().map(|s| s.apply_ms).collect();
        let mut observes: Vec<f64> =
            self.steps.iter().map(|s| s.observe_ms).collect();
        let cached = self.steps.iter().filter(|s| s.screenshot_cached).count();
        eprintln!(
            "[profile] summary steps={n} rate={:.1}/s wall={wall_s:.2}s peak_rss={hwm_mb:.1}MB | total p50={:.2}ms p95={:.2}ms max={:.2}ms | apply p50={:.2}ms | observe p50={:.2}ms | shot p50={:.2}ms p95={:.2}ms cache_hit={}/{}",
            n as f64 / wall_s,
            percentile(&mut totals, 0.50),
            percentile(&mut totals, 0.95),
            totals.last().copied().unwrap_or(0.0),
            percentile(&mut applies, 0.50),
            percentile(&mut observes, 0.50),
            percentile(&mut shots, 0.50),
            percentile(&mut shots, 0.95),
            cached,
            n,
        );
    }
}

pub fn ms(d: Duration) -> f64 {
    d.as_secs_f64() * 1000.0
}

fn percentile(vals: &mut [f64], q: f64) -> f64 {
    if vals.is_empty() {
        return 0.0;
    }
    vals.sort_by(f64::total_cmp);
    let idx = ((vals.len() - 1) as f64 * q).round() as usize;
    vals[idx.min(vals.len() - 1)]
}

fn read_vm_hwm_kb() -> u64 {
    std::fs::read_to_string("/proc/self/status")
        .ok()
        .and_then(|s| {
            s.lines()
                .find(|l| l.starts_with("VmHWM:"))
                .and_then(|l| l.split_whitespace().nth(1))
                .and_then(|n| n.parse().ok())
        })
        .unwrap_or(0)
}
