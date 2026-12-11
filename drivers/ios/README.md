# bombadil-ios

Black-box driver for iOS applications through a separate
[WebDriverAgent](https://github.com/appium/appium-ios/tree/main/packages/webdriveragent)
XCUITest runner. The target app needs no Bombadil, SwiftUI, or React Native
instrumentation. The runner needs Xcode and a simulator, or a provisioned
device; the Bombadil bridge can connect over HTTP from another machine.

Support targets iOS releases receiving regular [Apple security updates](https://support.apple.com/en-us/100100);
older releases are best-effort. Use a WDA/Xcode combination compatible with
the target OS and device. The bridge's macOS deployment target applies only
to its host, not to the iOS device. Compatibility with an OS release does not
mean that release has been tested.

Use a dedicated runner/device: creating a session restarts the installed
target app and replaces any existing WDA session. Build with `swift build
-c release`, then run `.build/release/bombadil-ios --bundle-id com.example.app
--wda-url http://127.0.0.1:8100 --profile` against the running WDA endpoint.
Pass repeatable `--arg VALUE` and `--env KEY=VALUE` options to forward launch
arguments and environment variables to the app under test.
Keep WDA on a trusted network or behind a tunnel; it controls the device.

## Actions

- `{"Tap":{"name":"save"}}` or `{"Tap":{"x":100,"y":200}}`
- `{"LongPress":{"name":"qr"}}` or `{"LongPress":{"x":100,"y":200,"durationMs":1000}}` (`durationMs` optional, default `1000`)
- `{"TypeText":{"name":"email","text":"user@example.com"}}` (or omit selector to type into the focused element)
- `{"Swipe":{"direction":"up"}}` (`up`, `down`, `left`, `right`)
- `{"Drag":{"fromX":100,"fromY":400,"toX":100,"toY":100,"duration":0.1}}`
- `{"PressButton":{"name":"home"}}` (`home`, `volumeUp`, `volumeDown`)
- `{"Wait":{"ms":100}}`
- `{"Activate":{}}`, which brings the app to the foreground and launches it if it isn't running.

Selectors accept exact `name`, `label`, and short `type` (e.g. `Button`)
and must match exactly one element. WDA's `name` is the accessibility identifier,
falling back to the label when the identifier is empty.
Coordinates are screen points, not pixels.

## State & Oracles

State contains:
- `tree`: UI hierarchy parsed into WDA's JSON tree shape (or `null` if the app is hung/unresponsive).
- `actionError`: optional error string for rejected/malformed actions.
- `appState`: the target app's `XCUIApplication` state (`notRunning`, `runningBackgroundSuspended`, `runningBackground`, `runningForeground`, or `unknown`).
- `responsive`: boolean indicating whether the app's main thread answered within `--hang-threshold-ms` (default `5000`; `0` disables WDA `accessibilityDeadline`). When a main-thread stall occurs while WDA is alive and the app stays `runningForeground`, the driver emits `responsive: false` and an entry in `hangs` (with a `sample` stack excerpt on local macOS Simulators) instead of aborting the run as a driver error.
- `crashes`: array of new crash events collected on demand (e.g., on `notRunning`, PID change, fatal log signal, or WDA crash exception) from `.ips` DiagnosticReports on local macOS Simulators.
- `hangs`: array of main-thread hang events observed during the step.
- `logErrors`: bounded per-step array of fault/fatal/exception/Main-Thread-Checker lines streamed from `xcrun simctl spawn <udid> log stream` when running against a local macOS Simulator.
- `foregroundBundleId` and `pid`: tracked via WDA's `/wda/activeAppInfo` (detects unexpected switches to SpringBoard/other apps and silent crash-and-relaunch PID changes).
- `alert`: optional `{text, buttons}` object populated when SpringBoard is in front or a system alert blocks an action.

## Hierarchy Formats, `isHittable`, and Performance

WDA supports two hierarchy formats via `--source-format json|xml` (default `json`):
- **`--source-format json`**: Uses WDA's `GET /source?format=json`. Note that upstream WDA's JSON `/source` (`fb_tree:`) **never emits `isHittable`** and ignores `includeHittableInPageSource`; filtering on `isHittable` in JSON mode produces zero matches. Furthermore, requesting `visible` and `accessible` in JSON mode triggers per-node XPC queries inside WDA that can dominate step latency (~700–900 ms/step on deep SwiftUI trees); exclude them (`--exclude-attributes visible,accessible,...`) and tune `--max-depth` (default `50`) if your spec does not need them.
- **`--source-format xml`**: Uses WDA's `GET /source?format=xml` and parses it into the identical Bombadil JSON node shape, **including `isHittable`** (unless `hittable` is in `--exclude-attributes`) and root `bundleId`. Use `--source-format xml` whenever your spec needs accurate `isHittable` filtering.

`customActions` is excluded by default (pass `--include-custom-actions` to
restore it) because querying it adds ~80 ms per snapshot. `--exclude-attributes`
accepts comma-separated `visible`, `accessible`, `nativeAccessibilityElement`,
`customActions`, `hittable`, `focused`, `traits`, `nativeFrame`, `frame`,
`enabled`, `placeholderValue`, `minValue`, and `maxValue`. Excluded attributes
are omitted from nodes and stability comparisons. Use `--profile` to measure
capture costs before reducing attribute coverage.

## Settling, Screenshots, and Simulator HID

WDA idle/cool-off waits are disabled. When `--settle-timeout-ms` is positive and
WDA's MJPEG stream (`--mjpeg-url`, default port `9100`) is healthy, settling
waits for visual quietness over the MJPEG stream (default `--settle-interval-ms 30`)
and takes a single `GET /source` snapshot even when `--screenshots` is off;
otherwise Bombadil compares snapshots. `--settle-timeout-ms 0` takes one
snapshot and reports `settled: false`. To avoid starving `testmanagerd`, WDA's
MJPEG server is capped at 15 FPS when settling (5 FPS when `--settle-timeout-ms 0`)
and 50% scale.

Screenshots are opt-in (`--screenshots`), stream JPEG frames from WDA's MJPEG
server with HTTP PNG fallback, show the device screen, and are not atomic with
the hierarchy. Timeouts end the session (except bounded main-thread hangs, which
are reported as `responsive: false`); potentially applied actions are never retried.

By default, all actions go strictly over WDA HTTP. For local booted iOS
Simulators, `--simulator-hid` (opt-in, default off, optional
`--simulator-udid`) accelerates coordinate gestures (`Tap(x,y)`, `LongPress(x,y)`,
`Drag`, `Swipe`) via `SimulatorKit` `IndigoHID` input with automatic WDA HTTP
fallback on initialization or runtime send failure; selector taps, selector
long presses, and `TypeText` always use WDA HTTP. Pass
`--auto-dismiss-alerts [accept|dismiss]` to configure WDA's
`defaultAlertAction` for blocking system alerts.
