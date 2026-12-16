# bombadil-windows

Black-box driver for Windows desktop apps. It reads the app's UI Automation
tree, tracks compositor frames via DXGI Desktop Duplication (falling back to
GDI), and sends real mouse and keyboard input with `SendInput`, so the app
needs no instrumentation. Win32, WPF, WinForms, WinUI and packaged (UWP)
apps all expose UI Automation.

Requires a Bombadil build with external drivers that runs on Windows (the
RPC branch with Windows support), Rust with the MSVC toolchain, and a
signed-in, unlocked desktop. Input goes to that desktop, so run campaigns in
a disposable VM: the driver refuses to start without `--enable-input`.

## Run

```powershell
cargo build --release
bombadil external fuzz --specification examples\calculator.spec.ts `
  --parallelism 1 --time-limit-fuzz 5m --time-limit-run 40s `
  --output-path runs\calc.bin -- `
  target\release\bombadil-windows.exe --enable-input --screenshots `
  --process-name CalculatorApp.exe -- calc.exe
```

Useful driver flags:

- `--screenshots`: attach a window screenshot to each state. The driver
  selects a raw DXGI frame before encoding it, with GDI as a fallback.
- `--screenshot-format jpeg|png` (default `jpeg`) and `--screenshot-quality`
  (default `50`, matching `bombadil-browser`).
- `--settle-timeout-ms` (default `40`; `0` skips the post-action wait).
- `--profile`: log per-step phase timings to stderr.

The [Calculator specification](examples/calculator.spec.ts) clicks keypad
buttons and fails on purpose when a run divides by zero. Keep
`--parallelism 1`: every session shares one desktop, pointer and keyboard.

Everything after the second `--` is the app to launch. The driver tracks
that process and its children. Some commands only activate another process
and exit, as `calc.exe` starts `CalculatorApp.exe`; name it with
`--process-name`. The driver stops processes with that name before the app
starts and when the session ends, so each run starts from a fresh app.

To see the tree a specification works with, run the driver with no input.
It prints `initialized` and the first state, then stops the app:

```powershell
cmd /c "target\release\bombadil-windows.exe --enable-input --process-name CalculatorApp.exe -- calc.exe < NUL"
```

## State

```ts
type WindowsState = {
  running: boolean;          // the app, or a --process-name process, is alive
  exitCode: number | null;   // once the launched process has exited
  crashed: boolean;          // its exit code is an NTSTATUS error
  responsive: boolean;       // every window answered within 500 ms
  foreground: boolean;       // one of its windows is in the foreground
  actionError: string | null; // why the last action was not applied
  screenshotPossiblyStale?: true; // screenshot freshness could not be confirmed
  windows: Node[];           // visible top-level windows, in z-order
};
```

Each `Node` comes from the control view of the tree and has `path`
(`windows/0/3/1`), `controlType` (`Button`, `Edit`, ...), `name`,
`automationId`, `className`, `enabled`, `focused`, `offscreen`, `bounds`
(`[x, y, width, height]` in physical screen pixels), `patterns`, `children`,
and, where the element has the pattern, `value`, `readOnly`, `toggleState`,
`selected` and `expanded`. A state holds at most 3000 nodes.

After each applied action the driver waits up to `--settle-timeout-ms` (40 ms
by default) for UI Automation events and DXGI presents to go quiet. A semantic
change during the tree read triggers one retry if time remains. Semantic
subscriptions intentionally ignore `BoundingRectangle` so WinUI ease-out
animations don't stall fuzzing. If events are still arriving at the deadline,
the state is sent with `settled: false`. When an action is `not_applied`, the
post-action wait is skipped.

With `--screenshots`, the driver compares changed controls in the front
window with the last screenshot. It checks physical pixels inside each
rectangle, grouping dialog children together. New controls must repaint
and stay unchanged for 17 ms, new dialogs for 30 ms and removed controls
for 34 ms. New dialogs require a frame acquired after the tree read. At
least one eighth of the samples in a large new dialog must change. An
existing control changing in place only needs a repaint. Added or removed
buttons that stay uniformly blank don't block another control's repaint,
but can't confirm a screenshot on their own.

Unchanged trees have no extra quiet period. The driver allows 90 ms for
capture, or 200 ms if the previous tree contained a dialog. Only a pending
local quiet interval and its frame copy can extend that wait, by up to
34 ms, or 100 ms when opening a dialog. Repaints elsewhere don't restart
the interval. The driver rereads UIA if a frame or UIA event arrives
during capture.

`screenshotPossiblyStale: true` means the driver could not confirm the
frame before the deadline, the tree raced capture, or it used GDI. The
image may still be correct. The flag is omitted on success. This checks
observed changes, not whether the app will paint again after a pause.
If the front window changes during capture, the driver retries within the
budget or omits the screenshot.

## Actions

A query is an object with `path`, `controlType`, `name` or `automationId`.
When `path` is missing from the tree or no longer matches, the other fields
must identify exactly one element. Queries without a path use the first match.
Element targets must pass a live UI Automation hit test before pointer input.
A target is a query or `{x, y}` in physical screen pixels, which must fall
inside one of the app's windows. Targeted `TypeText` verifies keyboard focus
before sending text.

| Action | Does |
| --- | --- |
| `{"Click": target}`, `DoubleClick`, `RightClick`, `Hover` | Real pointer input at the target's center |
| `{"Invoke": query}`, `Toggle`, `Expand`, `Collapse`, `Select`, `Focus` | The UI Automation pattern, without input |
| `{"SetValue": {"value": "...", ...query}}` | Sets the Value pattern |
| `{"TypeText": {"text": "...", ...query?}}` | Focuses the element, if given, and types Unicode text |
| `{"Key": {"key": "s", "modifiers": ["ctrl"]}}` | A named key, `f1`–`f12`, a letter or a digit, with `ctrl`, `shift` or `alt` |
| `{"Scroll": {"deltaY": n, ...target?}}` | Wheel notches; positive scrolls down |
| `{"CloseWindow": query}` | Asks the element's window to close |
| `"Escape"`, `{"Wait": {"ms": n}}` | Escape key; a pause of up to 10 s |

Keyboard actions bring the app to the foreground first. An action that
can't be performed (a missing element, a point outside the app, input
Windows blocked) comes back as `not_applied` and in `actionError`; the run
continues. The Windows key is not available, since Win+L locks the session.

## Limits

Input fails while the session is locked, and can't reach windows of higher
integrity, such as elevated apps. Screenshots copy the first window's area of
the screen, so they include anything over it. The driver does not observe
crashes of processes it doesn't track, or Windows Error Reporting dialogs.
