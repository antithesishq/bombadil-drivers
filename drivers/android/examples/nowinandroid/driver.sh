#!/usr/bin/env bash
# The driver Bombadil runs for each test run: the adb driver for Now in
# Android, on the first running emulator that no other driver is using.
# Run setup.sh first, and Bombadil inside `nix develop ../..#android`
# from drivers/android.
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)
source "$here/env.sh"

if [[ -z ${BOMBADIL_ANDROID_SERIALS:-} ]]; then
  BOMBADIL_ANDROID_SERIALS=$(adb devices | awk '/^emulator-.*\tdevice$/ {print $1}' | paste -sd, -)
  export BOMBADIL_ANDROID_SERIALS
fi

# NIA_NO_AGENT=1: drive the app from outside only, through the helper.
agent=(--agent "$NIA_AGENT")
if [[ -n ${NIA_NO_AGENT:-} ]]; then agent=(); fi
# NIA_ALLOW_EXTERNAL=1: let the app open other apps (the browser for an
# article) instead of the agent blocking them.
if [[ -n ${NIA_ALLOW_EXTERNAL:-} ]]; then agent+=(--allow-external-activities); fi
# NIA_VIRTUAL_CLOCK=1: run Compose frames on the agent's virtual clock while it
# settles, instead of at vsync (faster; see the README for what it costs).
if [[ -n ${NIA_VIRTUAL_CLOCK:-} ]]; then agent+=(--virtual-frame-clock); fi
# NIA_NO_SCREENSHOTS=1: omit screenshots for higher fuzzing throughput.
if [[ -n ${NIA_NO_SCREENSHOTS:-} ]]; then agent+=(--no-screenshots); fi
# NIA_SCREENSHOT_FORMAT=jpeg|png: screenshot format (default jpeg).
if [[ -n ${NIA_SCREENSHOT_FORMAT:-} ]]; then agent+=(--screenshot-format "$NIA_SCREENSHOT_FORMAT"); fi

exec "$repo/build/install/bombadil-compose/bin/bombadil-android" \
  --package "$NIA_PACKAGE" \
  --apk "$NIA_APK" \
  "${agent[@]}" \
  --grant android.permission.POST_NOTIFICATIONS
