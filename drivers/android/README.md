# Android

Android driver for [Bombadil](https://github.com/antithesishq/bombadil), using
ADB, UiAutomation, `IActivityController`, and an automatic framework-independent
JVMTI fast path on debuggable APKs.

Requires the Android SDK, NDK, and ADB. The Now in Android example also requires
x86_64 Linux, KVM, JDK 21, Gradle, and a Bombadil build with `external` support.
See [Get started](../../docs/GET_STARTED.md#kotlin-android) for native setup
or the optional Nix shell.

## CLI Options (`bombadil-android`)

- `--package <package>` (required): Target Android application package name.
- `--apk <file>`: Install APK (`adb install -r -g`) before launching.
- `--grant <permission>` (repeatable): Explicitly grant a runtime permission via `pm grant`.
- `--grant-all` / `--no-grant-all`: Auto-re-grant requested runtime permissions parsed from `dumpsys package` after `pm clear` (defaults to `true` when `--apk` is provided).
- `--no-clear`: Skip `pm clear <package>` on startup (preserves existing app state/data).
- `--launch-uri <uri>`: Launch via `ACTION_VIEW` deep link URI instead of default launcher activity.
- `--launch-extra <key=value>` (repeatable): Pass string intent extras (`--es`) to `am start`.
- `--allow-external-activities`: Disable `IActivityController` intent containment.
- `--allow-package <csv>`: Override allowed external packages for `IActivityController` (pass `""` for an empty package allowlist).
- `--allow-intent-action <csv>`: Override allowed intent actions for `IActivityController` (defaults include document/photo pickers and app settings).
- `--no-controller`: Disable `IActivityController` daemon.
- `--no-jvmti`: Disable in-process JVMTI acceleration on debuggable APKs.
- `--min-idle-ms <ms>`: Minimum idle grace window (ms) for JVMTI settling when `frames == 0` (default `35`).
- `--no-screenshots`: Disable screenshot capture.
- `--screenshot-format jpeg|png`: Screenshot encoding format (default `jpeg`).
- `--snapshot <name>` / `--save-snapshot`: Restore/save emulator AVD snapshots.
- `--http-proxy` / `--mitm-root`: Enable host HTTP/HTTPS proxy oracle (with root Conscrypt CA + dedicated `BOMBADIL_MITM` iptables NAT/QUIC chains).
- `--proxy-ports <csv>`: TCP ports redirected through root MITM proxy (default `80,443`).
- `--allowed-hosts <csv>` / `--blocked-hosts <csv>` / `--http-timeout-ms <ms>`: Proxy host allow/deny policy and upstream timeout.

## Supported Actions

- `{"Tap": {"node": "<id>"}}` / `{"Tap": {"x": 100, "y": 200}}` / selector (`resourceId`, `text`, `desc`, `label`, `class`, `index`)
- `{"LongPress": {"node": "<id>"}}` / `{"LongPress": {"x": 100, "y": 200}}` / selector
- `{"TypeText": {"text": "hello", "into": {...}, "replace": true}}` (`replace` defaults to `true`)
- `"ClearText"` / `{"ClearText": {"into": {...}}}` (sets text to `""` with `replace: true`)
- `{"Scroll": {"node": "<id>", "direction": "down|up|left|right", "percent": 50, "durationMs": 300, "holdMs": 0}}`
- `{"Swipe": {"from": [x1, y1], "to": [x2, y2], "durationMs": 300, "holdMs": 0}}`
- `{"Key": {"code": 66, "metaState": 0}}`
- `"ImeAction"` / `{"ImeAction": {"node": "<id>"}}` (invokes `ACTION_IME_ENTER`, falling back to `KEYCODE_ENTER`)
- `{"SetProgress": {"node": "<id>", "value": 0.5}}` (sliders / `SeekBar`)
- `"LaunchApp"` (brings target app back to foreground / relaunches main activity)
- `{"OpenDeepLink": {"uri": "myapp://path"}}` (opens URI via `am start -a android.intent.action.VIEW -d ...`)
- `"Back"`, `"Home"`, `"Enter"`

See the [build configuration](build.gradle.kts),
[setup script](examples/nowinandroid/setup.sh), and
[specification](examples/nowinandroid/spec.ts).
