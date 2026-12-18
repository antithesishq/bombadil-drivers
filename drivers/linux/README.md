# bombadil-linux

Pure black-box Linux Wayland driver using AT-SPI2 over D-Bus and standard
Wayland protocols, with an **opt-in embedded headless Wayland compositor
(`--headless`)** powered by Smithay for compositor-agnostic parallel fuzzing
(`--parallelism N`) on any Linux host or CI runner. The target app requires
zero instrumentation, zero in-process hooks, and zero `LD_PRELOAD` or injected
agents.

Build from the repository root with `nix build .#linux`, or enter
`nix develop .#linux` and run `cargo test --manifest-path drivers/linux/Cargo.toml`.

## Architecture (Pure Black-Box OS Boundaries)

- **Embedded Headless Wayland Compositor (`headless/`, opt-in `--headless`)**:
  In-process [Smithay](https://github.com/Smithay/smithay) Wayland compositor
  with `PixmanRenderer` offscreen screenshots, `xdg-shell` toplevel/popup
  management, `xdg-decoration`, `wl_shm`, `wl_seat` pointer/keyboard (sharing
  the dynamic XKB `FOUR_LEVEL` Unicode keymap), `wl_data_device`,
  `wp_viewporter`, and commit-driven visual settling. Each run gets its own
  private `XDG_RUNTIME_DIR`, `WAYLAND_DISPLAY` socket, isolated
  `XDG_{CONFIG,DATA,CACHE,STATE}_HOME` (disable with `--share-xdg`), and
  private `dbus-daemon` + `at-spi2-registryd` bus (`headless/bus.rs`), enabling
  safe concurrent `--parallelism N` fuzzing without an external compositor.

- **Accessibility & Settling (`accessibility.rs`)**: Reads the target app's
  AT-SPI2 tree over `org.a11y.Bus` via single-RTT `org.a11y.atspi.Cache.GetItems`
  (supporting both modern and Qt 6 legacy cache signatures, with automatic
  pipelined BFS fallback for Chromium/Electron or apps without a populated
  cache), hydrates fresh `Component.GetExtents`, `Text`, and `Value` plus cached
  `Action` names concurrently, and watches coalesced
  `org.a11y.atspi.Event.{Object,Window}` signals on a dedicated bus thread for
  sub-millisecond settling. Apps that do not
  expose an AT-SPI2 tree (such as native Wayland / GPUI / wgpu / SDL apps)
  automatically operate in window-only mode using live compositor window
  metadata (`state.windows`) and `WindowAction` inputs. Use
  `bombadil-linux inspect --pid <PID>` to dump a process's AT-SPI2 nodes.
- **Compositor IPC (`compositor.rs`)**: Auto-detects Hyprland
  (`$XDG_RUNTIME_DIR/hypr/$HYPRLAND_INSTANCE_SIGNATURE/.socket.sock`) or Sway
  (`$SWAYSOCK`, i3-IPC binary protocol) over direct Unix sockets. Single
  unrotated scale-1 monitor at `(0, 0)` is supported.
- **Input (`input.rs`)**: Persistent pure-Rust Wayland
  `zwlr_virtual_pointer_manager_v1` and `zwp_virtual_keyboard_manager_v1`
  client (works unprivileged on headless Sway / wlroots / Hyprland without
  `/dev/uinput`), supporting left/right/middle click, double-click, scroll,
  hover, full keyboard keys, modifier chords, multiline ASCII, and Unicode text
  typing via dynamic XKB `FOUR_LEVEL` keymaps.
- **Screenshots & Damage Settling (`screenshot.rs`)**: Enabled by default in
  local mode (matching `bombadil-browser`: JPEG Q=50, graceful fallback if
  screencopy is absent, `--no-screenshots` to disable). Runs an asynchronous
  background `WaylandScreencast` thread over `zwlr-screencopy-v1`
  (`copy_with_damage`) with a reused `memfd` SHM buffer, frame-hash
  deduplication, and damage-driven quiescence (`wait_for_frame` wakes
  immediately on compositor damage up to `--settle-ms`, default `40ms` matching
  `bombadil-browser`).
- **Journals, Processes & VM Control**: Scoped `journalctl` collection
  (`journal.rs`), `/proc` process snapshots and `pidfd` SIGKILL
  (`processes.rs`), and host-side QEMU QMP + guest transport (`machine.rs`,
  `agent.rs`).

## Run

### Headless Mode (Embedded Smithay Compositor — Parallel-Safe)

Run any Wayland app without an external compositor, on GNOME/KDE/X11/SSH/CI,
with full `--parallelism N` isolation:

```sh
bombadil external fuzz --specification drivers/linux/examples/fixture.spec.ts \
  --parallelism 4 --time-limit-fuzz 2m --time-limit-run 30s -- \
  ./result/bin/bombadil-linux run --headless \
  -- python3 drivers/linux/examples/fixture.py
```

Headless flags on `bombadil-linux run`:
- `--headless` (starts an embedded Smithay Wayland compositor + private per-run D-Bus/AT-SPI2 bus; does not require `--enable-input`)
- `--headless-size <WxH>` (virtual output dimensions, default `1280x720`)
- `--share-xdg` (keep host `XDG_{CONFIG,DATA,CACHE,STATE}_HOME` instead of isolating per run)

### Existing Wayland Session (Sway / Hyprland)

Run directly inside a disposable Sway or Hyprland session with
`at-spi-bus-launcher` running:

```sh
bombadil external test --specification drivers/linux/examples/fixture.spec.ts \
  --time-limit 30s -- \
  ./result/bin/bombadil-linux run --enable-input \
  -- python3 drivers/linux/examples/fixture.py
```

Common flags on `bombadil-linux run`:
- `--processes` (`/proc` snapshots are opt-in for local runs and enabled automatically with `--vm-config`)
- `--no-screenshots`, `--screenshot-quality <1..=100>` (default: enabled in local/headless mode at JPEG Q=50, matching `bombadil-browser`)
- `--settle-ms <0..=5000>` (max damage/commit-wait budget for `WindowAction` inputs, default `40ms` with screenshots or `--headless`, `16ms` fixed otherwise)
- `--outcome-seconds <1..=10>` (deadline for action expectations, default `3`)
- `--profile` (log startup breakdown, per-step latencies, screenshot cache hits, and peak RSS to `stderr`)

### Remote / Disposable VM Agent Mode

Run `bombadil-linux agent --enable-input` inside the disposable desktop guest.
Supply its transport as a JSON argv array, for example
`["ssh","-T","guest","/path/to/bombadil-linux","agent","--enable-input"]`.
The transport must preserve stdin/stdout; diagnostics go to stderr. Then:

```sh
bombadil external fuzz --specification drivers/linux/examples/fixture.spec.ts \
  --time-limit-fuzz 2m --time-limit-run 30s -- \
  ./result/bin/bombadil-linux run --enable-input \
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
