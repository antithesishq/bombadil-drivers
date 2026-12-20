# bombadil-linux

Pure black-box Linux desktop driver using an embedded
[Smithay](https://github.com/Smithay/smithay) Wayland compositor and AT-SPI2
over D-Bus. Works on any Linux desktop (GNOME, KDE, Sway, Hyprland, Niri) and
in headless CI/SSH runners with full `--parallelism N` isolation. Target apps
require zero instrumentation, zero in-process hooks, and zero `LD_PRELOAD`.

Build from the repository root with `nix build .#linux`, or enter
`nix develop .#linux` and run `cargo test --manifest-path drivers/linux/Cargo.toml`.

## Architecture

- **Embedded Wayland Compositor (`compositor/`)**: In-process Smithay Wayland
  compositor (`PixmanRenderer`, `xdg-shell` toplevel/popup management,
  `xdg-decoration`, `wl_shm`, `wl_seat` pointer/keyboard with dynamic XKB
  `FOUR_LEVEL` Unicode keymaps, `wl_data_device`, `wp_viewporter`, and
  commit-driven visual settling). Every run gets a private `XDG_RUNTIME_DIR`,
  private `WAYLAND_DISPLAY` socket, isolated `XDG_{CONFIG,DATA,CACHE,STATE}_HOME`
  (disable with `--share-xdg`), and private `dbus-daemon` + `at-spi2-registryd`
  bus (`compositor/bus.rs`).
- **Visible Preview & Headless Mode (`compositor/preview.rs`)**: Like
  `bombadil` for browsers, `bombadil-linux run` opens a passive host Wayland
  preview window by default so you can watch the session without hijacking your
  host mouse or keyboard. Pass `--headless` to skip the preview window for
  parallel fuzzing or headless CI/SSH environments (if `WAYLAND_DISPLAY` is
  unset without `--headless`, `bombadil-linux` fails with a clear error).
- **Accessibility & Settling (`accessibility.rs`)**: Reads the target app's
  AT-SPI2 tree over its private `org.a11y.Bus` via single-RTT
  `org.a11y.atspi.Cache.GetItems` (with pipelined BFS fallback for apps without
  a populated cache), hydrates `Component.GetExtents`, `Text`, `Value`, and
  cached `Action` names concurrently, and watches coalesced AT-SPI2 signals on
  a dedicated bus thread. Apps without AT-SPI2 automatically run in window-only
  mode using compositor window metadata (`state.windows`) and `WindowAction`.
  Use `bombadil-linux inspect --pid <PID>` to dump a process's AT-SPI2 nodes.
- **Screenshots (`compositor/render.rs`, `screenshot.rs`)**: Enabled by default
  (JPEG Q=50 matching `bombadil-browser`, `--no-screenshots` to disable) with
  incremental Pixman damage tracking and `visual_seq` + content-hash caching.
- **Journals, Processes & VM Control**: Scoped `journalctl` collection
  (`journal.rs`), `/proc` process snapshots and `pidfd` SIGKILL
  (`processes.rs`), and host-side QEMU QMP + guest transport (`machine.rs`,
  `agent.rs`).

## Run

### Local Run (Visible Preview Window)

Opens a single isolated Wayland window showing the target app without touching
your host cursor or keyboard:

```sh
bombadil external test --specification drivers/linux/examples/fixture.spec.ts \
  --time-limit 30s -- \
  ./result/bin/bombadil-linux run -- python3 drivers/linux/examples/fixture.py
```

### Headless & Parallel Fuzzing

Pass `--headless` for CI, SSH, or concurrent `--parallelism N` fuzzing:

```sh
bombadil external fuzz --specification drivers/linux/examples/fixture.spec.ts \
  --parallelism 4 --time-limit-fuzz 2m --time-limit-run 30s -- \
  ./result/bin/bombadil-linux run --headless \
  -- python3 drivers/linux/examples/fixture.py
```

Common flags on `bombadil-linux run`:
- `--headless` (run without opening a preview window on the host Wayland display)
- `--size <WxH>` (virtual output dimensions, default `1280x720`)
- `--share-xdg` (keep host `XDG_{CONFIG,DATA,CACHE,STATE}_HOME` instead of isolating per run)
- `--processes` (`/proc` snapshots; opt-in locally, automatic with `--vm-config`)
- `--no-screenshots`, `--screenshot-quality <1..=100>` (default JPEG Q=50)
- `--settle-ms <0..=5000>` (max commit-wait budget for `WindowAction`, default `40ms`)
- `--outcome-seconds <1..=10>` (deadline for action expectations, default `3`)
- `--profile` (log startup breakdown, per-step latencies, screenshot cache hits, and peak RSS to `stderr`)

### Remote / Disposable VM Agent Mode

Run `bombadil-linux agent` inside the disposable guest (uses the same embedded
headless Smithay compositor; no desktop session required in the VM). Supply its
transport as a JSON argv array, for example
`["ssh","-T","guest","/path/to/bombadil-linux","agent"]`:

```sh
bombadil external fuzz --specification drivers/linux/examples/fixture.spec.ts \
  --time-limit-fuzz 2m --time-limit-run 30s -- \
  ./result/bin/bombadil-linux run \
  --agent-command /path/to/agent.json -- python3 /guest/path/fixture.py
```

The [fixture](examples/fixture.py) needs GTK 3 and PyGObject.
Specifications import the driver-owned [TypeScript API](index.ts) by relative
path. Bombadil owns generation, verification, traces, shrinking and replay;
the driver speaks the version-0 external JSONL protocol (`initialized`,
`state` with optional binary `blobs`, `error`, `apply_action`, `terminate`).

`DesktopAction`s include an AT-SPI selector, input, and observable expectation.
Input submission is not success: `outcome` becomes true only when the
expectation is observed before its deadline, and an expired outcome is false.
`WindowAction`s (`click`, `scroll`, `hover`, `wait`, `key`, `chord`, `typeText`)
target the focused Wayland window directly (using normalized `0..=1` or pixel
coordinates) for non-AT-SPI apps and wait up to `--settle-ms` before observing
`state.windows` and liveness (`appAlive`). Observations always report
`settled:false`; an expectation is not proof that background work is finished.
Ambiguous or unavailable targets fail closed. Uncertain input is never retried.
Invalid action data or pre-input target preconditions return `not_applied`; backend failures end the session.

## Journals and VM control

`--log-options` reads a JSON array of scoped journal queries. The user chooses
the service/identifier, optional structured module field, severity and optional
exact-level match. See [journal.json](examples/journal.json) and
[journal.spec.ts](examples/journal.spec.ts); `extractLogs(0)` selects the first
query. Collection starts before application launch. Missing access, lost
cursors, overflow and malformed logs are errors, not healthy empty batches. Log
arrival is asynchronous; no causal link to the preceding action is assumed.

Lifecycle actions require `--enable-lifecycle`, `--vm-config`, and
`--agent-command`:
`{"uuid":"DISPOSABLE-VM-UUID","qmpSocket":"/path/to/qmp.sock",
"startCommand":["/path/to/start-disposable-vm"]}`. The controller checks QMP
and guest UUIDs. Guest policy must separately authorize UUID reads, delayed
systemd power requests and the restricted `bombadil-linux signal` helper in
`/etc/sudoers.d/bombadil-vm`. Do not grant these capabilities on a real desktop.
The VM image and privilege policy belong in the Zoo harness, not this driver.

[Lifecycle](examples/lifecycle.spec.ts) and [process](examples/processes.spec.ts)
examples cover power state, boot identity and PID/start-time-qualified SIGKILL.
Unavailable guest observations are null, not healthy empty results. Process
replay requires the same identity; it does not retarget a new process by name.
Stable resume remains platform-dependent and is not guaranteed by the driver.
