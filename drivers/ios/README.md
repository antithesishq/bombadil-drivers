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
Keep WDA on a trusted network or behind a tunnel; it controls the device.

Actions are `{"Tap":{"name":"save"}}`, `{"Tap":{"x":100,"y":200}}`,
`{"TypeText":{"name":"email","text":"user@example.com"}}`,
`{"Swipe":{"direction":"up"}}`, `{"Drag":{"fromX":100,"fromY":400,
"toX":100,"toY":100,"duration":0.1}}`, `{"Wait":{"ms":100}}`, and
`{"Activate":{}}`, which brings the app to the foreground and launches it if
it isn't running.
Selectors accept exact `name`, `label`, and short `type` (e.g. `Button`)
and must match exactly one element. WDA's `name` is the accessibility identifier,
falling back to the label when the identifier is empty.
Coordinates are screen points, not pixels.
State contains WDA's JSON `tree`, an optional `actionError`, and `appState`:
the app's XCUIApplication state (`notRunning`, `runningBackgroundSuspended`,
`runningBackground`, `runningForeground`, or `unknown`). A crash shows as
`notRunning`; switching to another app shows as a background state.

WDA idle/cool-off waits are disabled. When `--screenshots` is enabled and WDA's
MJPEG stream is healthy, settling waits for visual quietness over the MJPEG
stream (default `--settle-interval-ms 30`) and takes a single `GET /source`
snapshot; otherwise Bombadil compares snapshots. `--settle-timeout-ms 0` takes
one snapshot and reports `settled: false`. No per-node HTTP reads or XPath are
used. `--profile` separates HTTP, HID, settle, screenshot, and full-action
costs. Screenshots are opt-in (`--screenshots`), stream JPEG frames from WDA's
MJPEG server (`--mjpeg-url`, default port 9100) with HTTP PNG fallback, show
the device screen, and are not atomic with the hierarchy. Timeouts end the
session; potentially applied actions are never retried.

By default, all actions go strictly over WDA HTTP. For local booted iOS
Simulators, `--simulator-hid` (opt-in, default off, optional
`--simulator-udid`) accelerates coordinate gestures (`Tap(x,y)`, `Drag`, `Swipe`)
via `SimulatorKit` `IndigoHID` input with automatic WDA fallback; selector taps
and `TypeText` always use WDA HTTP. Pass
`--auto-dismiss-alerts [accept|dismiss]` to configure WDA's
`defaultAlertAction` for blocking system alerts.

`customActions` is excluded by default (pass `--include-custom-actions` to
restore it) because querying it adds ~80 ms per snapshot. If a specification
does not need other attributes, `--exclude-attributes` additionally omits
comma-separated `visible`, `accessible`, `nativeAccessibilityElement`,
`customActions`, `hittable`, `focused`, `traits`, and `nativeFrame` from every
node. This also excludes them from stability comparisons; properties cannot
check those fields. Use `--profile` to measure the capture cost for your app
before reducing attribute coverage.
