//! Bombadil's external driver protocol, version 0: newline-delimited JSON on
//! stdin and stdout, with screenshot bytes written right after a `state`.

use std::io::{BufRead, BufWriter, Write};
use std::sync::Arc;
use std::time::{Instant, SystemTime, UNIX_EPOCH};

use anyhow::{Context, Result, bail};
use serde::Serialize;
use serde_json::{Value, json};

use crate::model::{Action, State};

/// How long Bombadil waits for a state, including the first one, which
/// waits for the app to start.
pub const STALL_TIMEOUT_MS: u64 = 60_000;

#[derive(Clone, Debug)]
pub struct ScreenshotBlob {
    pub media_type: &'static str,
    pub bytes: Arc<Vec<u8>>,
}

pub struct Observation {
    pub state: State,
    pub settled: bool,
    pub screenshot: Option<ScreenshotBlob>,
    pub profile: Option<String>,
}

pub trait Backend {
    /// Reads the app's state. When `action_applied` is `true`, waits for
    /// bounded quiescence after the action; when `false` (initial state or
    /// `not_applied`), skips post-action settling.
    fn observe(&mut self, action_applied: bool) -> Result<Observation>;
    /// Performs an action on the last observed state. An error means the
    /// action wasn't applied, and why; the run goes on.
    fn apply(&mut self, action: &Action) -> Result<(), String>;
}

/// Runs one session: `initialized`, the first state, then one state per
/// `apply_action` until `terminate` or the end of input.
pub fn serve(
    name: &str,
    input: impl BufRead,
    output: impl Write,
    profile: bool,
    start: impl FnOnce() -> Result<Box<dyn Backend>>,
) -> Result<()> {
    let mut output = BufWriter::with_capacity(64 * 1024, output);
    send_value(
        &mut output,
        &json!({
            "type": "initialized",
            "protocol": 0,
            "name": name,
            "stall_timeout_ms": STALL_TIMEOUT_MS,
        }),
    )?;
    let result = run(input, &mut output, profile, start);
    if let Err(error) = &result {
        let message = format!("{error:#}");
        let _ = send_value(
            &mut output,
            &json!({"type": "error", "message": message}),
        );
    }
    result
}

fn run(
    mut input: impl BufRead,
    output: &mut BufWriter<impl Write>,
    profile: bool,
    start: impl FnOnce() -> Result<Box<dyn Backend>>,
) -> Result<()> {
    let mut last_timestamp_us: u64 = 0;

    let start_t = Instant::now();
    let mut backend = start()?;
    let start_us = start_t.elapsed().as_micros();

    let obs_t = Instant::now();
    let obs = backend.observe(false)?;
    let obs_us = obs_t.elapsed().as_micros();
    let obs_profile = obs.profile.clone();
    let blob_bytes = obs.screenshot.as_ref().map_or(0, |b| b.bytes.len());
    let send_t = Instant::now();
    send_state(output, obs, None, &mut last_timestamp_us)?;
    let send_us = send_t.elapsed().as_micros();
    if profile {
        let extra = obs_profile.as_deref().unwrap_or("");
        eprintln!(
            "profile phase=win_step step=0 initial=true start_us={start_us} \
             wait_cmd_us=0 apply_us=0 observe_us={obs_us} send_us={send_us} \
             blob_bytes={blob_bytes} not_applied=false {extra}"
        );
    }

    let mut step: u64 = 0;
    let mut line = String::new();
    loop {
        line.clear();
        let wait_t = Instant::now();
        let n = input
            .read_line(&mut line)
            .context("failed to read from Bombadil")?;
        let wait_cmd_us = wait_t.elapsed().as_micros();
        if n == 0 {
            break;
        }
        if line.trim().is_empty() {
            continue;
        }
        let message: Value =
            serde_json::from_str(&line).context("invalid message")?;
        match message["type"].as_str() {
            Some("apply_action") => {
                step += 1;
                let apply_t = Instant::now();
                let not_applied =
                    serde_json::from_value::<Action>(message["action"].clone())
                        .map_err(|error| format!("invalid action: {error}"))
                        .and_then(|action| {
                            action.validate()?;
                            backend.apply(&action)
                        })
                        .err();
                let apply_us = apply_t.elapsed().as_micros();
                let applied = not_applied.is_none();

                let obs_t = Instant::now();
                let obs = backend.observe(applied)?;
                let obs_us = obs_t.elapsed().as_micros();
                let obs_profile = obs.profile.clone();
                let blob_bytes =
                    obs.screenshot.as_ref().map_or(0, |b| b.bytes.len());

                let send_t = Instant::now();
                send_state(output, obs, not_applied, &mut last_timestamp_us)?;
                let send_us = send_t.elapsed().as_micros();
                if profile {
                    let extra = obs_profile.as_deref().unwrap_or("");
                    eprintln!(
                        "profile phase=win_step step={step} initial=false \
                         wait_cmd_us={wait_cmd_us} apply_us={apply_us} \
                         observe_us={obs_us} send_us={send_us} \
                         blob_bytes={blob_bytes} not_applied={} {extra}",
                        !applied
                    );
                }
            }
            Some("terminate") => break,
            _ => bail!("unexpected message: {line}"),
        }
    }
    Ok(())
}

#[derive(Serialize)]
struct BlobHeader<'a> {
    name: &'static str,
    media_type: &'a str,
    bytes: usize,
}

#[derive(Serialize)]
struct StateMessage<'a> {
    #[serde(rename = "type")]
    kind: &'static str,
    state: &'a State,
    settled: bool,
    timestamp_us: u64,
    #[serde(skip_serializing_if = "Option::is_none")]
    not_applied: Option<&'a str>,
    #[serde(skip_serializing_if = "Option::is_none")]
    blobs: Option<[BlobHeader<'a>; 1]>,
}

fn send_state(
    output: &mut BufWriter<impl Write>,
    mut observation: Observation,
    not_applied: Option<String>,
    last_timestamp_us: &mut u64,
) -> Result<()> {
    observation.state.action_error = not_applied.clone();
    let now_us = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_micros() as u64;
    let timestamp_us = now_us.max(*last_timestamp_us);
    *last_timestamp_us = timestamp_us;
    let blobs = observation.screenshot.as_ref().map(|b| {
        [BlobHeader {
            name: "screenshot",
            media_type: b.media_type,
            bytes: b.bytes.len(),
        }]
    });
    let message = StateMessage {
        kind: "state",
        state: &observation.state,
        settled: observation.settled,
        timestamp_us,
        not_applied: not_applied.as_deref(),
        blobs,
    };
    serde_json::to_writer(&mut *output, &message)?;
    output.write_all(b"\n")?;
    if let Some(blob) = &observation.screenshot {
        output.write_all(&blob.bytes)?;
    }
    output.flush()?;
    Ok(())
}

fn send_value(
    output: &mut BufWriter<impl Write>,
    message: &Value,
) -> Result<()> {
    serde_json::to_writer(&mut *output, message)?;
    output.write_all(b"\n")?;
    output.flush()?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::model::Node;

    /// Counts the actions it applies, and refuses `Escape`.
    struct Fake {
        applied: usize,
        last_action_applied: Option<bool>,
    }

    impl Backend for Fake {
        fn observe(&mut self, action_applied: bool) -> Result<Observation> {
            self.last_action_applied = Some(action_applied);
            Ok(Observation {
                state: State {
                    running: true,
                    exit_code: None,
                    crashed: false,
                    responsive: true,
                    foreground: true,
                    action_error: None,
                    screenshot_possibly_stale: false,
                    windows: vec![Node {
                        path: "windows/0".into(),
                        name: self.applied.to_string(),
                        ..Node::default()
                    }],
                },
                settled: true,
                screenshot: Some(ScreenshotBlob {
                    media_type: "image/jpeg",
                    bytes: Arc::new(
                        b"\xff\xd8\xff\xe0{\"not\":\"json\"}\n".to_vec(),
                    ),
                }),
                profile: None,
            })
        }

        fn apply(&mut self, action: &Action) -> Result<(), String> {
            if *action == Action::Escape {
                return Err("refused".into());
            }
            self.applied += 1;
            Ok(())
        }
    }

    fn session(input: &str) -> Vec<u8> {
        let mut output = Vec::new();
        serve("test", input.as_bytes(), &mut output, false, || {
            Ok(Box::new(Fake {
                applied: 0,
                last_action_applied: None,
            }))
        })
        .unwrap();
        output
    }

    /// Splits output into messages, skipping each declared blob.
    fn messages(mut output: &[u8]) -> Vec<(Value, Vec<u8>)> {
        let mut messages = Vec::new();
        while let Some(end) = output.iter().position(|&b| b == b'\n') {
            let message: Value =
                serde_json::from_slice(&output[..end]).unwrap();
            output = &output[end + 1..];
            let bytes =
                message["blobs"][0]["bytes"].as_u64().unwrap_or(0) as usize;
            messages.push((message, output[..bytes].to_vec()));
            output = &output[bytes..];
        }
        assert!(output.is_empty(), "trailing output");
        messages
    }

    #[test]
    fn sends_a_state_with_its_screenshot_after_each_action() {
        let output = session(
            "{\"type\":\"apply_action\",\"action\":{\"Wait\":{\"ms\":1}}}\n\
             {\"type\":\"apply_action\",\"action\":\"Escape\"}\n\
             {\"type\":\"apply_action\",\"action\":{\"Jump\":{}}}\n\
             {\"type\":\"terminate\"}\n\
             {\"type\":\"apply_action\",\"action\":\"Escape\"}\n",
        );
        let messages = messages(&output);
        let types: Vec<_> = messages
            .iter()
            .map(|(m, _)| m["type"].as_str().unwrap())
            .collect();
        assert_eq!(types, ["initialized", "state", "state", "state", "state"]);
        assert_eq!(messages[0].0["protocol"], 0);

        let (first, jpeg) = &messages[1];
        assert!(first.get("not_applied").is_none());
        assert_eq!(first["blobs"][0]["media_type"], "image/jpeg");
        assert!(jpeg.starts_with(b"\xff\xd8\xff"));

        // Applied, so the state changed and nothing is reported.
        assert_eq!(messages[2].0["state"]["windows"][0]["name"], "1");
        assert!(messages[2].0.get("not_applied").is_none());
        // Refused by the backend, and unknown: both reported, also to specs.
        assert_eq!(messages[3].0["not_applied"], "refused");
        assert_eq!(messages[3].0["state"]["actionError"], "refused");
        let unknown = messages[4].0["not_applied"].as_str().unwrap();
        assert!(unknown.starts_with("invalid action"), "{unknown}");
        assert_eq!(messages[4].0["state"]["windows"][0]["name"], "1");
    }

    #[test]
    fn reports_a_failed_start_as_an_error_message() {
        let mut output = Vec::new();
        let result = serve("test", &b""[..], &mut output, false, || {
            bail!("no such program")
        });
        assert!(result.is_err());
        let messages = messages(&output);
        assert_eq!(messages[1].0["type"], "error");
        assert_eq!(messages[1].0["message"], "no such program");
    }
}
