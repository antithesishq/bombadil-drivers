# bombadil-macos

Black-box driver for macOS applications, using Accessibility for state and
input, ScreenCaptureKit for optional window screenshots, and host oracles
(`.ips` DiagnosticReports, app stdout/stderr, unified `os_log`, and `/usr/bin/sample`
hang stacks) for bug detection. The target app does not link Bombadil or need
to use SwiftUI.

Support targets macOS releases receiving regular Apple security updates;
older releases are best-effort. Follow [Apple's security releases](https://support.apple.com/en-us/100100)
rather than a fixed latest-OS requirement. A deployment target is a technical
minimum, not a guarantee that every later OS version has been tested.

Requires Xcode, a logged-in GUI session, and Accessibility permission.
Screenshots also need macOS 14+ and Screen Recording permission.
Build with `/usr/bin/swift build -c release`, then run
`.build/release/bombadil-macos [options] -- <app executable> [arguments...]`.

Use `--check-access` to verify both Accessibility and Screen Recording
permissions. Use `--profile` to log tree-read, settling, action, and screenshot
timings to stderr. Protocol JSON lines and their raw image payloads go to
stdout. The shared Swift SDK declares the screenshot in `blobs` (`image/jpeg`
by default via persistent `SCStream` or cached-filter ScreenCaptureKit capture,
or `image/png` via `--screenshot-format png`) and sends the raw image bytes
immediately after the state line, without a separator before the next message.
Pass `--no-screenshots` to disable capture.

Key options:
- `--max-nodes N` / `--max-depth N`: bound reported tree size (defaults: `3000` / `40`)
- `--hang-threshold-ms N` / `--ax-timeout-ms N`: configure hang detection & AX IPC timeout (defaults: `3000`)
- `--enable-web-accessibility`: set `AXManualAccessibility = true` for Electron / Chromium / WebView apps
- `--include-main-menu`: include the app's main menu bar in `menuBar`
- `--cgevent-clicks`: dispatch `Press` via bounds-checked `CGEvent` mouse clicks
- `--no-ax-observer`: disable `AXObserver` event-driven settling (falls back to two equal responsive reads)
- `--no-os-log`: disable unified `os_log` fault/error streaming

State JSON includes `running`, `pid`, `exit` (with `status`, `signaled`, and
symbolic `signal`), `responsive`, `actionError`, `truncated`, `depthTruncated`,
`statusItems`, `windows`, `menuBar`, `crashes`, `hangs`, `logErrors`,
`foregroundApp`, `alert`, and `systemAlerts`.

See the [action model](Sources/BombadilMacOS/MacAppAction.swift) and
[GUI session launcher](scripts/run-in-gui-session.sh).
