#!/bin/sh
# Runs a Bombadil external driver in the user's GUI (Aqua) session, as a
# one-off LaunchAgent whose stdin and stdout are FIFOs that this script
# connects to its own stdin and stdout. Its stderr is copied to ours.
#
#   run-in-gui-session.sh <driver> [arguments...]
#
# Use it when Bombadil runs outside the GUI session, for example over ssh,
# and the driver needs the Accessibility permission: macOS only grants
# that to processes in the GUI session, and holds the process macOS deems
# responsible for the driver (for a LaunchAgent, the driver itself) to
# it, rather than sshd or the terminal Bombadil runs in.
set -eu

if [ $# -lt 1 ]; then
  echo "usage: $0 <driver> [arguments...]" >&2
  exit 2
fi

dir=$(mktemp -d "${TMPDIR:-/tmp}/bombadil-gui.XXXXXX")
label="dev.bombadil.gui-session.${dir##*.}"
domain="gui/$(id -u)"
mkfifo "$dir/in" "$dir/out"
: >"$dir/err"

xml() {
  printf '%s' "$1" | sed \
    -e 's/&/\&amp;/g' \
    -e 's/</\&lt;/g' \
    -e 's/>/\&gt;/g' \
    -e 's/"/\&quot;/g' \
    -e "s/'/\&apos;/g"
}

emit_env_var() {
  key=$1
  val=$2
  if [ -n "$val" ]; then
    printf '<key>%s</key><string>%s</string>\n' "$(xml "$key")" "$(xml "$val")"
  fi
}

{
  cat <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
<key>Label</key><string>$label</string>
<key>RunAtLoad</key><true/>
<key>ProcessType</key><string>Interactive</string>
<key>StandardInPath</key><string>$(xml "$dir/in")</string>
<key>StandardOutPath</key><string>$(xml "$dir/out")</string>
<key>StandardErrorPath</key><string>$(xml "$dir/err")</string>
<key>EnvironmentVariables</key><dict>
<key>BOMBADIL_RUN_ID</key><string>$(xml "${BOMBADIL_RUN_ID:-}")</string>
<key>PATH</key><string>$(xml "$PATH")</string>
EOF
  emit_env_var "HOME" "${HOME:-}"
  emit_env_var "TMPDIR" "${TMPDIR:-}"
  emit_env_var "USER" "${USER:-}"
  emit_env_var "LANG" "${LANG:-}"
  emit_env_var "LC_ALL" "${LC_ALL:-}"
  cat <<EOF
</dict>
<key>ProgramArguments</key><array>
EOF
  for argument in "$@"; do
    printf '<string>%s</string>\n' "$(xml "$argument")"
  done
  echo '</array></dict></plist>'
} >"$dir/agent.plist"

pids=""
cleanup() {
  # Booting the agent out kills the driver's process group, so the app it
  # launched too.
  launchctl bootout "$domain/$label" 2>/dev/null || true
  sleep 0.2
  # shellcheck disable=SC2086
  kill $pids 2>/dev/null || true
  rm -rf "$dir"
}
trap cleanup EXIT
trap 'exit 143' TERM INT HUP

query_exit_code() {
  launchctl print "$domain/$label" 2>/dev/null | awk '
    /last exit code = [0-9]+: [0-9]+/ { sub(/.*last exit code = [0-9]+: /, ""); sub(/[^0-9].*/, ""); print; exit }
    /last exit code = [0-9]+/ { sub(/.*last exit code = /, ""); sub(/[^0-9].*/, ""); print; exit }
  '
}

launchctl bootstrap "$domain" "$dir/agent.plist"
tail -f "$dir/err" >&2 &
pids="$pids $!"
# Without job control, background jobs read /dev/null unless told otherwise.
exec 3<&0
cat <&3 >"$dir/in" &
pids="$pids $!"
cat "$dir/out" &
out=$!
pids="$pids $out"

# Guard against FIFO deadlock when launchd fails to exec the driver so `$dir/out`
# is never opened for writing by the LaunchAgent.
(
  # Give launchd a moment to start the job before polling state.
  sleep 0.5
  while kill -0 "$out" 2>/dev/null; do
    info=$(launchctl print "$domain/$label" 2>/dev/null || true)
    case "$info" in
      *"state = not running"*)
        # Unblock `cat "$dir/out"` if the job exited without opening stdout.
        : >"$dir/out"
        exit 0
        ;;
      "")
        : >"$dir/out"
        exit 0
        ;;
    esac
    sleep 0.25
  done
) &
pids="$pids $!"

# `wait` returns early for signals, so the traps above run promptly. The
# driver's stdout closes when it exits.
wait "$out" || true

# Read the LaunchAgent's exit code before `cleanup` boots it out so non-zero
# driver failures are propagated rather than swallowed by `cat` exiting 0.
driver_rc=""
for _ in 1 2 3 4 5; do
  driver_rc=$(query_exit_code || true)
  if [ -n "$driver_rc" ]; then
    break
  fi
  sleep 0.1
done

if [ -n "$driver_rc" ]; then
  exit "$driver_rc"
fi
exit 0
