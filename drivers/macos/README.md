# bombadil-macos

Black-box driver for macOS applications, using Accessibility for state and
input, and ScreenCaptureKit for optional window screenshots. The target app
does not link Bombadil or need to use SwiftUI.

Support targets macOS releases receiving regular Apple security updates;
older releases are best-effort. Follow [Apple's security releases](https://support.apple.com/en-us/100100)
rather than a fixed latest-OS requirement. A deployment target is a technical
minimum, not a guarantee that every later OS version has been tested.

Requires Xcode, a logged-in GUI session, and Accessibility permission.
Screenshots also need macOS 14+ and Screen Recording permission.
Build with `/usr/bin/swift build -c release`, then run
`.build/release/bombadil-macos -- <app executable> [arguments...]`.
Use `--profile` to log tree-read, settling, action, and screenshot timings
to stderr. Protocol JSON lines and their raw image payloads go to stdout.
The shared Swift SDK declares the screenshot in `blobs` (`image/jpeg` by
default via cached-filter ScreenCaptureKit capture, or `image/png`) and sends
the raw image bytes immediately after the state line, without a separator
before the next message. Pass `--no-screenshots` to disable capture.

See the [action model](Sources/BombadilMacOS/MacAppAction.swift) and
[GUI session launcher](scripts/run-in-gui-session.sh). By default, settling uses
`AXObserver` mutation notifications for single-read post-action settling (or two
equal responsive trees 16 ms apart with `--no-ax-observer`; `--settle-timeout-ms 0`
takes one snapshot). Window screenshots stream via a persistent `SCStream`
(falling back to cached-filter `SCScreenshotManager`). Pass `--cgevent-clicks`
to dispatch `Press` via real `CGEvent` mouse clicks.
