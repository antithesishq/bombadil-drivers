use std::{
    io::Cursor,
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    },
    time::Duration,
};

use anyhow::Result;
use bombadil_linux::{
    backend::Backend,
    journal::LogBatch,
    model::{
        Action, Lifecycle, LifecycleAction, MachineState, Node, NotApplied,
        Operation, PowerState, Segment, resolve,
    },
    session::{self, Session},
};
use serde_json::{Value, json};

struct Fixture {
    nodes: Vec<Node>,
    pending: Option<String>,
    delay: Duration,
    broken: bool,
    uncertain: bool,
    refuse_pre_input: bool,
    machine: Option<MachineState>,
    terminated: Arc<AtomicBool>,
}

impl Fixture {
    fn new() -> Self {
        Self {
            nodes: vec![Node {
                selector: vec![Segment {
                    role: "Entry".into(),
                    name: "Test input".into(),
                    index: None,
                }],
                enabled: true,
                showing: true,
                focused: true,
                selected: false,
                editable: true,
                checked: None,
                expanded: None,
                pressed: None,
                actions: vec![],
                window_bounds: Some([40, 70, 180, 30]),
                text: Some(String::new()),
                value: None,
                active: true,
            }],
            pending: None,
            delay: Duration::ZERO,
            broken: false,
            uncertain: false,
            refuse_pre_input: false,
            machine: None,
            terminated: Arc::new(AtomicBool::new(false)),
        }
    }
}

impl Backend for Fixture {
    fn observe(&mut self) -> Result<(bool, Vec<Node>)> {
        if let Some(text) = self.pending.take() {
            std::thread::sleep(self.delay);
            if !self.broken {
                self.nodes[0].text = Some(text);
            }
        }
        Ok((true, self.nodes.clone()))
    }
    fn logs(&mut self) -> Result<Vec<LogBatch>> {
        Ok(vec![])
    }
    fn machine(&mut self) -> Result<Option<MachineState>> {
        Ok(self.machine.clone())
    }
    fn apply(&mut self, action: &Action) -> Result<()> {
        if self.refuse_pre_input {
            return Err(NotApplied("target disappeared".into()).into());
        }
        action.resolve(&self.nodes)?;
        if self.uncertain {
            anyhow::bail!("input may have been delivered");
        }
        if let bombadil_linux::model::Input::ReplaceText { text } =
            &action.input
        {
            self.pending = Some(text.clone());
        }
        Ok(())
    }
    fn lifecycle(&mut self, action: &LifecycleAction) -> Result<()> {
        let machine = self.machine.as_mut().unwrap();
        match action.lifecycle {
            Lifecycle::Suspend => {
                machine.power = PowerState::Suspended;
                machine.agent_connected = false;
            }
            Lifecycle::Wake => {
                machine.power = PowerState::Running;
                machine.agent_connected = true;
            }
            Lifecycle::Reboot => {
                machine.boot_id = Some("second".into());
                machine.application_generation += 1;
            }
            _ => unreachable!(),
        }
        Ok(())
    }
    fn terminate(&mut self) -> Result<()> {
        self.terminated.store(true, Ordering::SeqCst);
        Ok(())
    }
}

fn text(value: &str) -> Value {
    let target = json!([{"role":"Entry", "name":"Test input"}]);
    json!({"target":target, "input":{"kind":"replaceText", "text":value}, "expect":{"kind":"text", "target":target, "value":value}})
}

fn exchange(
    fixture: Fixture,
    requests: &[Value],
    timeout: Duration,
) -> (Result<()>, Vec<Value>) {
    let terminated = fixture.terminated.clone();
    let input = requests
        .iter()
        .map(|r| format!("{r}\n"))
        .collect::<String>();
    let mut output = Vec::new();
    let result = session::serve(
        Cursor::new(input),
        &mut output,
        || Ok(fixture),
        timeout,
    );
    assert!(terminated.load(Ordering::SeqCst));
    let rows = std::str::from_utf8(&output)
        .unwrap()
        .lines()
        .map(|line| serde_json::from_str(line).unwrap())
        .collect();
    (result, rows)
}

#[test]
fn rpc_reports_observed_outcomes_and_cleans_up_on_eof() {
    let (result, rows) = exchange(
        Fixture::new(),
        &[
            json!({"type":"apply_action", "action":text("Different 42")}),
            json!({"type":"apply_action", "action":text("")}),
        ],
        Duration::from_secs(1),
    );
    result.unwrap();
    assert_eq!(rows.len(), 4);
    assert_eq!(rows[0]["type"], "initialized");
    assert_eq!(rows[0]["protocol"], 0);
    assert_eq!(rows[0]["name"], "bombadil-linux");
    assert!(rows[1]["state"].get("timestamp").is_none());
    assert_eq!(rows[1]["state"]["outcome"], Value::Null);
    assert_eq!(rows[2]["state"]["nodes"][0]["text"], "Different 42");
    assert_eq!(rows[3]["state"]["nodes"][0]["text"], "");
    for row in &rows[2..] {
        assert_eq!(row["state"]["outcome"], true);
        assert!(row.get("not_applied").is_none());
    }
    for row in &rows[1..] {
        assert_eq!(row["settled"], false);
        assert!(row["timestamp_us"].as_u64().unwrap() > 0);
    }
    assert!(rows[1..].windows(2).all(
        |p| p[0]["timestamp_us"].as_u64() <= p[1]["timestamp_us"].as_u64()
    ));
}

#[test]
fn rejection_does_not_mutate_and_is_not_reused_for_the_next_action() {
    let (result, rows) = exchange(
        Fixture::new(),
        &[
            json!({"type":"apply_action", "action":text("not\x07printable")}),
            json!({"type":"apply_action", "action":text("valid\nline 2 café")}),
            json!({"type":"terminate"}),
        ],
        Duration::from_secs(1),
    );
    result.unwrap();
    assert!(rows[1].get("not_applied").is_none());
    assert!(
        rows[2]["not_applied"]
            .as_str()
            .unwrap()
            .contains("invalid text")
    );
    assert_eq!(rows[2]["state"]["nodes"][0]["text"], "");
    assert_eq!(rows[3]["state"]["nodes"][0]["text"], "valid\nline 2 café");
    assert!(rows[3].get("not_applied").is_none());
}

#[test]
fn pre_input_not_applied_does_not_kill_session() {
    let mut fixture = Fixture::new();
    fixture.refuse_pre_input = true;
    let (result, rows) = exchange(
        fixture,
        &[
            json!({"type":"apply_action", "action":text("first")}),
            json!({"type":"terminate"}),
        ],
        Duration::from_secs(1),
    );
    result.unwrap();
    assert_eq!(rows.len(), 3);
    assert_eq!(rows[2]["type"], "state");
    assert_eq!(rows[2]["not_applied"], "target disappeared");
}

#[test]
fn uncertain_input_is_fatal_not_rejected_or_retried() {
    let mut fixture = Fixture::new();
    fixture.uncertain = true;
    let (result, rows) = exchange(
        fixture,
        &[
            json!({"type":"apply_action", "action":text("first")}),
            json!({"type":"apply_action", "action":text("second")}),
        ],
        Duration::from_secs(1),
    );
    assert!(result.is_err());
    assert_eq!(rows.len(), 3);
    assert_eq!(rows[2]["type"], "error");
    assert!(
        rows[2]["message"]
            .as_str()
            .unwrap()
            .contains("may have been delivered")
    );
    assert!(rows[2].get("not_applied").is_none());
}

#[test]
fn wrong_or_late_observations_are_not_success() {
    for late in [false, true] {
        let mut fixture = Fixture::new();
        fixture.broken = !late;
        fixture.delay = if late {
            Duration::from_millis(30)
        } else {
            Duration::ZERO
        };
        let (result, rows) = exchange(
            fixture,
            &[json!({"type":"apply_action", "action":text("42")})],
            Duration::from_millis(10),
        );
        result.unwrap();
        assert_eq!(rows[2]["state"]["outcome"], false);
        assert_eq!(rows[2]["state"]["lastAction"], text("42"));
        if late {
            assert_eq!(rows[2]["state"]["nodes"][0]["text"], "42");
        }
    }
}

#[test]
fn lifecycle_preserves_unknown_guest_state_and_checks_boot_identity() {
    let mut fixture = Fixture::new();
    fixture.machine = Some(serde_json::from_value(json!({
        "power":"running", "agentConnected":true, "bootId":"first",
        "applicationGeneration":1, "transition":null, "events":[], "fault":null,
    })).unwrap());
    let mut session = Session::new(fixture, Duration::from_secs(1)).unwrap();
    let initial = session.observe().unwrap();
    fn lifecycle(name: &str, power: &str, connected: bool) -> Operation {
        serde_json::from_value(json!({"lifecycle":name, "timeoutSeconds":1,
            "expect":{"power":power,"agentConnected":connected,"boot":"same"}}))
        .unwrap()
    }
    session
        .apply(lifecycle("suspend", "suspended", false), &initial)
        .unwrap();
    let suspended = session.observe().unwrap();
    assert_eq!(suspended.outcome, Some(true));
    assert!(
        suspended.app_alive.is_none()
            && suspended.journals.is_none()
            && suspended.processes.is_none()
    );
    session
        .apply(lifecycle("wake", "running", true), &suspended)
        .unwrap();
    let awake = session.observe().unwrap();
    assert_eq!(awake.outcome, Some(true));
    assert_eq!(awake.app_alive, Some(true));
    session
        .apply(lifecycle("reboot", "running", true), &awake)
        .unwrap();
    let wrong_boot = session.observe().unwrap();
    assert_eq!(wrong_boot.outcome, Some(false));
    assert_eq!(
        wrong_boot.machine.unwrap().boot_id.as_deref(),
        Some("second")
    );
}

#[test]
fn target_and_expectation_ambiguity_fail_closed() {
    let fixture = Fixture::new();
    let nodes = fixture.nodes;
    let target = nodes[0].selector.clone();
    let duplicate = [nodes[0].clone(), nodes[0].clone()];
    assert!(resolve(&duplicate, &target).is_err());
    let action: Action = serde_json::from_value(text("")).unwrap();
    assert!(action.expect.satisfied(&duplicate).is_err());
    let mut hidden = nodes;
    hidden[0].showing = false;
    assert!(resolve(&hidden, &target).is_err());
    let mut ambiguous = json!({"lifecycle":"powerOff", "timeoutSeconds":1,
        "expect":{"power":"off", "agentConnected":false}});
    ambiguous["process"] = json!({"pid":1,"startTimeTicks":"1"});
    ambiguous["signal"] = "SIGKILL".into();
    assert!(serde_json::from_value::<Operation>(ambiguous).is_err());
}

#[test]
fn invalid_envelopes_and_failed_launches_emit_errors() {
    for input in [
        "not-json\n",
        "{\"type\":\"unknown\"}\n",
        "{\"type\":\"terminate\",\"extra\":true}\n",
        "{\"type\":\"terminate\"}",
    ] {
        let fixture = Fixture::new();
        let terminated = fixture.terminated.clone();
        let mut output = Vec::new();
        assert!(
            session::serve(
                Cursor::new(input),
                &mut output,
                || Ok(fixture),
                Duration::from_secs(1)
            )
            .is_err()
        );
        let last: Value = serde_json::from_str(
            std::str::from_utf8(&output)
                .unwrap()
                .lines()
                .last()
                .unwrap(),
        )
        .unwrap();
        assert_eq!(last["type"], "error");
        assert!(terminated.load(Ordering::SeqCst));
    }
    let mut output = Vec::new();
    assert!(
        session::serve::<Fixture>(
            Cursor::new(""),
            &mut output,
            || anyhow::bail!("launch failed"),
            Duration::from_secs(1)
        )
        .is_err()
    );
    let rows: Vec<Value> = std::str::from_utf8(&output)
        .unwrap()
        .lines()
        .map(|line| serde_json::from_str(line).unwrap())
        .collect();
    // Protocol v0: launch runs before `initialized`, so a failed launch emits only `error`.
    assert_eq!(rows.len(), 1);
    assert_eq!(rows[0]["type"], "error");
    assert_eq!(rows[0]["message"], "launch failed");
}

#[test]
fn screenshot_blob_framing_matches_protocol_v0() {
    struct ShotFixture {
        inner: Fixture,
        shots: usize,
    }
    impl Backend for ShotFixture {
        fn observe(&mut self) -> Result<(bool, Vec<Node>)> {
            self.inner.observe()
        }
        fn logs(&mut self) -> Result<Vec<LogBatch>> {
            self.inner.logs()
        }
        fn apply(&mut self, action: &Action) -> Result<()> {
            self.inner.apply(action)
        }
        fn terminate(&mut self) -> Result<()> {
            self.inner.terminate()
        }
        fn screenshot(
            &mut self,
        ) -> Result<Option<bombadil_linux::screenshot::ScreenshotBlob>>
        {
            self.shots += 1;
            let mut png = b"\x89PNG\r\n\x1a\n".to_vec();
            png.extend_from_slice(&[self.shots as u8, 0x00, 0x0a, 0xff]);
            Ok(Some(bombadil_linux::screenshot::ScreenshotBlob {
                media_type: "image/png",
                bytes: Arc::new(png),
            }))
        }
    }

    let req = format!(
        "{}\n{}\n",
        json!({"type":"apply_action", "action":text("hi")}),
        json!({"type":"terminate"})
    );
    let mut output = Vec::new();
    session::serve(
        Cursor::new(req),
        &mut output,
        || {
            Ok(ShotFixture {
                inner: Fixture::new(),
                shots: 0,
            })
        },
        Duration::from_secs(1),
    )
    .unwrap();

    // Parse protocol stream byte-by-byte: initialized\n, state\n<12 bytes>state\n<12 bytes>.
    let mut pos = 0usize;
    let next_line = |buf: &[u8], pos: &mut usize| -> Value {
        let end = buf[*pos..].iter().position(|&b| b == b'\n').unwrap();
        let val: Value =
            serde_json::from_slice(&buf[*pos..*pos + end]).unwrap();
        *pos += end + 1;
        val
    };
    let init = next_line(&output, &mut pos);
    assert_eq!(init["type"], "initialized");
    for expected_idx in [1u8, 2u8] {
        let state = next_line(&output, &mut pos);
        assert_eq!(state["type"], "state");
        let blobs = state["blobs"].as_array().unwrap();
        assert_eq!(blobs.len(), 1);
        assert_eq!(blobs[0]["name"], "screenshot");
        assert_eq!(blobs[0]["media_type"], "image/png");
        let len = blobs[0]["bytes"].as_u64().unwrap() as usize;
        assert_eq!(len, 12);
        let raw = &output[pos..pos + len];
        assert!(raw.starts_with(b"\x89PNG\r\n\x1a\n"));
        assert_eq!(raw[8], expected_idx);
        pos += len;
    }
    assert_eq!(pos, output.len());
}

#[test]
fn window_actions_deserialize_and_validate_camel_case() {
    for raw in [
        json!({"windowInput":"click","x":0.5,"y":0.5,"normalized":true,"button":"right"}),
        json!({"windowInput":"scroll","x":0.5,"y":0.5,"normalized":true,"deltaX":0,"deltaY":-30}),
        json!({"windowInput":"hover","x":0.25,"y":0.75,"normalized":true}),
        json!({"windowInput":"wait"}),
        json!({"windowInput":"key","key":"Escape"}),
        json!({"windowInput":"chord","keys":["Ctrl","Shift","P"]}),
        json!({"windowInput":"typeText","text":"echo hi"}),
    ] {
        let op: Operation = serde_json::from_value(raw).unwrap();
        op.validate().unwrap();
    }
    for invalid in [
        json!({"windowInput":"scroll","x":1.5,"y":0.5,"normalized":true,"deltaX":0,"deltaY":10}),
        json!({"windowInput":"scroll","x":0.5,"y":0.5,"normalized":true,"deltaX":0,"deltaY":0}),
    ] {
        let op: Operation = serde_json::from_value(invalid).unwrap();
        assert!(op.validate().is_err());
    }
}

#[test]
fn cli_requires_wayland_display_or_headless_before_starting_session() {
    let refused =
        std::process::Command::new(env!("CARGO_BIN_EXE_bombadil-linux"))
            .args(["run", "--", "fixture"])
            .env_remove("WAYLAND_DISPLAY")
            .output()
            .unwrap();
    assert!(!refused.status.success());
    assert!(refused.stdout.is_empty());
    let stderr = String::from_utf8_lossy(&refused.stderr);
    assert!(
        stderr.contains("WAYLAND_DISPLAY") && stderr.contains("--headless"),
        "expected clear Wayland/--headless error, got: {stderr}"
    );
}

#[test]
fn vm_events_survive_intermediate_polls_and_windows_error_faults_cleanly() {
    struct VmPollFixture {
        inner: Fixture,
        polls: usize,
        events: Vec<Value>,
        fail_windows: bool,
    }
    impl Backend for VmPollFixture {
        fn observe(&mut self) -> Result<(bool, Vec<Node>)> {
            self.polls += 1;
            if self.polls == 2 {
                self.events.push(json!({"event":"RESET"}));
            }
            if self.polls >= 4 {
                self.inner.nodes[0].text = Some("done".into());
            }
            self.inner.observe()
        }
        fn windows(
            &mut self,
        ) -> Result<Vec<bombadil_linux::model::WindowInfo>> {
            if self.fail_windows {
                anyhow::bail!("guest windows disconnected");
            }
            Ok(Vec::new())
        }
        fn logs(&mut self) -> Result<Vec<LogBatch>> {
            self.inner.logs()
        }
        fn apply(&mut self, _: &Action) -> Result<()> {
            Ok(())
        }
        fn terminate(&mut self) -> Result<()> {
            self.inner.terminate()
        }
        fn machine(&mut self) -> Result<Option<MachineState>> {
            let mut m = self.inner.machine.clone().unwrap();
            m.events = self.events.clone();
            Ok(Some(m))
        }
        fn commit_observation(&mut self) {
            self.events.clear();
        }
    }

    let mut base = Fixture::new();
    base.machine = Some(
        serde_json::from_value(json!({
            "power":"running", "agentConnected":true, "bootId":"b1",
            "applicationGeneration":1, "transition":null, "events":[], "fault":null,
        }))
        .unwrap(),
    );
    let mut sess = Session::new(
        VmPollFixture {
            inner: base,
            polls: 0,
            events: Vec::new(),
            fail_windows: false,
        },
        Duration::from_secs(1),
    )
    .unwrap();
    let initial = sess.observe().unwrap();
    let op: Operation = serde_json::from_value(text("done")).unwrap();
    sess.apply(op, &initial).unwrap();
    let observed = sess.observe().unwrap();
    assert_eq!(observed.outcome, Some(true));
    assert_eq!(
        observed.machine.as_ref().unwrap().events,
        vec![json!({"event":"RESET"})]
    );
    // Committed events were drained so the next observation sees no duplicates.
    let next = sess.observe().unwrap();
    assert!(next.machine.as_ref().unwrap().events.is_empty());

    // Now test windows() failure in VM mode turns into a fault + outcome=false.
    let mut base2 = Fixture::new();
    base2.machine = Some(
        serde_json::from_value(json!({
            "power":"running", "agentConnected":true, "bootId":"b1",
            "applicationGeneration":1, "transition":null, "events":[], "fault":null,
        }))
        .unwrap(),
    );
    let mut sess2 = Session::new(
        VmPollFixture {
            inner: base2,
            polls: 10,
            events: Vec::new(),
            fail_windows: true,
        },
        Duration::from_secs(1),
    )
    .unwrap();
    let init2 = sess2.observe().unwrap();
    assert!(
        init2
            .machine
            .as_ref()
            .unwrap()
            .fault
            .as_deref()
            .is_some_and(|f| f.contains("guest windows failed"))
    );
}

#[test]
fn desktop_action_syncs_windows_before_snapshot_and_screenshot() {
    struct TransitionFixture {
        inner: Fixture,
        dialog_open: bool,
        synced: bool,
        sync_calls: usize,
    }
    impl Backend for TransitionFixture {
        fn observe(&mut self) -> Result<(bool, Vec<Node>)> {
            let (_, mut nodes) = self.inner.observe()?;
            if self.dialog_open {
                nodes.push(Node {
                    selector: vec![
                        Segment {
                            role: "Application".into(),
                            name: "app".into(),
                            index: None,
                        },
                        Segment {
                            role: "Dialog".into(),
                            name: "Dialog One".into(),
                            index: None,
                        },
                    ],
                    enabled: true,
                    showing: true,
                    focused: false,
                    selected: false,
                    editable: false,
                    checked: None,
                    expanded: None,
                    pressed: None,
                    actions: vec![],
                    window_bounds: Some([0, 0, 300, 200]),
                    text: None,
                    value: None,
                    active: true,
                });
            }
            Ok((true, nodes))
        }
        fn sync_after_action(
            &mut self,
            _action: &Action,
            _nodes: &[Node],
        ) -> Result<()> {
            self.sync_calls += 1;
            self.synced = self.dialog_open;
            Ok(())
        }
        fn windows(
            &mut self,
        ) -> Result<Vec<bombadil_linux::model::WindowInfo>> {
            let mut ws = vec![bombadil_linux::model::WindowInfo {
                id: "1".into(),
                pid: 1,
                title: "Main".into(),
                mapped: true,
                focused: !self.synced,
                bounds: [0, 0, 800, 600],
            }];
            if self.synced {
                ws.push(bombadil_linux::model::WindowInfo {
                    id: "2".into(),
                    pid: 1,
                    title: "Dialog One".into(),
                    mapped: true,
                    focused: true,
                    bounds: [200, 150, 300, 200],
                });
            }
            Ok(ws)
        }
        fn screenshot(
            &mut self,
        ) -> Result<Option<bombadil_linux::screenshot::ScreenshotBlob>>
        {
            Ok(Some(bombadil_linux::screenshot::ScreenshotBlob {
                media_type: "image/png",
                bytes: Arc::new(vec![u8::from(self.synced)]),
            }))
        }
        fn logs(&mut self) -> Result<Vec<LogBatch>> {
            self.inner.logs()
        }
        fn apply(&mut self, _: &Action) -> Result<()> {
            self.dialog_open = true;
            Ok(())
        }
        fn terminate(&mut self) -> Result<()> {
            self.inner.terminate()
        }
    }

    let mut sess = Session::new(
        TransitionFixture {
            inner: Fixture::new(),
            dialog_open: false,
            synced: false,
            sync_calls: 0,
        },
        Duration::from_secs(1),
    )
    .unwrap();
    let (init, init_shot) = sess.observe_with_screenshot().unwrap();
    assert_eq!(init.windows.len(), 1);
    assert_eq!(init_shot.unwrap().bytes.as_slice(), &[0]);

    let op: Operation = serde_json::from_value(json!({
        "target": [{"role":"Entry", "name":"Test input"}],
        "input": {"kind":"click"},
        "expect": {
            "kind":"present",
            "target": [
                {"role":"Application", "name":"app"},
                {"role":"Dialog", "name":"Dialog One"}
            ]
        }
    }))
    .unwrap();
    sess.apply(op, &init).unwrap();
    let (after, after_shot) = sess.observe_with_screenshot().unwrap();
    assert_eq!(after.outcome, Some(true));
    assert_eq!(after.windows.len(), 2);
    assert_eq!(after.windows[1].title, "Dialog One");
    assert!(after.windows[1].focused);
    // Screenshot was taken AFTER sync_after_action updated compositor state.
    assert_eq!(after_shot.unwrap().bytes.as_slice(), &[1]);
}
