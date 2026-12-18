use std::{
    process::Command,
    time::{Duration, Instant},
};

use anyhow::Result;

use crate::{
    compositor::{Compositor, Monitor},
    headless::{HeadlessCompositor, HeadlessConfig},
    input::WaylandInput,
    model::{Key, MouseButton, WindowInfo},
    profile::ms,
    screenshot::{ScreenshotBlob, WaylandScreencast},
};

/// Encapsulates the Wayland display/input/capture host behind one uniform API,
/// supporting either an external Sway/Hyprland session or the embedded Smithay
/// headless compositor.
pub(crate) enum WaylandHost {
    External {
        comp: Compositor,
        input: WaylandInput,
        shots: Option<WaylandScreencast>,
    },
    Headless(HeadlessCompositor),
}

pub(crate) struct HostInit {
    pub(crate) host: WaylandHost,
    pub(crate) monitor: Monitor,
    pub(crate) a11y_bus: Option<Option<String>>,
    pub(crate) mode: &'static str,
    pub(crate) private_bus_ms: f64,
    pub(crate) compositor_ms: f64,
}

impl WaylandHost {
    pub(crate) fn connect(
        headless: Option<HeadlessConfig>,
        screenshots: bool,
        screenshot_quality: u8,
    ) -> Result<HostInit> {
        if let Some(hcfg) = headless {
            let hc = HeadlessCompositor::start(hcfg)?;
            let monitor = hc.monitor();
            let a11y_bus = hc.atspi_address().map(str::to_owned);
            let t = hc.startup_timings();
            return Ok(HostInit {
                host: Self::Headless(hc),
                monitor,
                a11y_bus: Some(a11y_bus),
                mode: "headless",
                private_bus_ms: t.private_bus_ms,
                compositor_ms: t.compositor_ms,
            });
        }
        let t0 = Instant::now();
        let mut comp = Compositor::connect()?;
        let monitor = Monitor::validate_single(&comp.monitors()?)?;
        let input = WaylandInput::connect()?;
        let shots = screenshots
            .then(|| {
                WaylandScreencast::start(screenshot_quality)
                    .inspect_err(|e| {
                        eprintln!("[bombadil-linux] shots off ({e:#})")
                    })
                    .ok()
            })
            .flatten();
        Ok(HostInit {
            host: Self::External { comp, input, shots },
            monitor,
            a11y_bus: None,
            mode: "external",
            private_bus_ms: 0.0,
            compositor_ms: ms(t0.elapsed()),
        })
    }

    pub(crate) fn is_headless(&self) -> bool {
        matches!(self, Self::Headless(_))
    }

    pub(crate) fn configure_child(&self, cmd: &mut Command) {
        if let Self::Headless(hc) = self {
            hc.configure_child(cmd);
        }
    }

    pub(crate) fn monitors(&mut self) -> Result<Vec<Monitor>> {
        match self {
            Self::External { comp, .. } => comp.monitors(),
            Self::Headless(hc) => Ok(vec![hc.monitor()]),
        }
    }

    pub(crate) fn windows(&mut self) -> Result<Vec<WindowInfo>> {
        match self {
            Self::External { comp, .. } => comp.windows(),
            Self::Headless(hc) => hc.windows(),
        }
    }

    pub(crate) fn active_window(&mut self) -> Result<Option<String>> {
        match self {
            Self::External { comp, .. } => comp.active_window(),
            Self::Headless(hc) => hc.active_window(),
        }
    }

    pub(crate) fn focus_window(&mut self, id: &str) -> Result<bool> {
        match self {
            Self::External { comp, .. } => comp.focus_window(id),
            Self::Headless(hc) => hc.focus_window(id),
        }
    }

    pub(crate) fn click(
        &mut self,
        x: i64,
        y: i64,
        mon: &Monitor,
        btn: MouseButton,
        dbl: bool,
    ) -> Result<()> {
        match self {
            Self::External { input, .. } => input.click(x, y, mon, btn, dbl),
            Self::Headless(hc) => hc.click(x, y, btn, dbl),
        }
    }

    pub(crate) fn scroll(
        &mut self,
        x: i64,
        y: i64,
        mon: &Monitor,
        dx: f64,
        dy: f64,
    ) -> Result<()> {
        match self {
            Self::External { input, .. } => input.scroll(x, y, mon, dx, dy),
            Self::Headless(hc) => hc.scroll(x, y, dx, dy),
        }
    }

    pub(crate) fn hover(
        &mut self,
        x: i64,
        y: i64,
        mon: &Monitor,
    ) -> Result<()> {
        match self {
            Self::External { input, .. } => input.hover(x, y, mon),
            Self::Headless(hc) => hc.hover(x, y),
        }
    }

    pub(crate) fn press_chord(&mut self, keys: &[Key]) -> Result<()> {
        match self {
            Self::External { input, .. } => input.press_chord(keys),
            Self::Headless(hc) => hc.press_chord(keys),
        }
    }

    pub(crate) fn type_text(&mut self, text: &str) -> Result<()> {
        match self {
            Self::External { input, .. } => input.type_text(text),
            Self::Headless(hc) => hc.type_text(text),
        }
    }

    pub(crate) fn replace_text(&mut self, text: &str) -> Result<()> {
        match self {
            Self::External { input, .. } => input.replace_text(text),
            Self::Headless(hc) => hc.replace_text(text),
        }
    }

    pub(crate) fn has_visual_settling(&self) -> bool {
        match self {
            Self::External { shots, .. } => shots.is_some(),
            Self::Headless(_) => true,
        }
    }

    pub(crate) fn visual_seq(&self) -> u64 {
        match self {
            Self::External { shots, .. } => {
                shots.as_ref().map_or(0, WaylandScreencast::visual_seq)
            }
            Self::Headless(hc) => hc.visual_seq(),
        }
    }

    pub(crate) fn wait_for_frame(&self, since: u64, timeout: Duration) -> bool {
        match self {
            Self::External { shots, .. } => shots
                .as_ref()
                .is_some_and(|sc| sc.wait_for_frame(since, timeout)),
            Self::Headless(hc) => hc.wait_for_frame(since, timeout),
        }
    }

    /// Returns `(blob, cache_hit)`.
    pub(crate) fn latest_screenshot(
        &mut self,
    ) -> Result<(Option<ScreenshotBlob>, bool)> {
        match self {
            Self::External { shots, .. } => {
                let Some(sc) = shots else {
                    return Ok((None, false));
                };
                match sc.latest_blob() {
                    Ok(b) => Ok((Some(b), false)),
                    Err(e) => {
                        eprintln!(
                            "[bombadil-linux] screencast stopped ({e:#})"
                        );
                        *shots = None;
                        Ok((None, false))
                    }
                }
            }
            Self::Headless(hc) => hc.screenshot_with_meta(),
        }
    }
}
