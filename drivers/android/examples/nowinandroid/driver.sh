#!/usr/bin/env bash
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)
source "$here/env.sh"

if [[ -z ${BOMBADIL_ANDROID_SERIALS:-} ]]; then
  detected=$(adb devices | awk '/^emulator-.*\tdevice$/ {print $1}' | paste -sd, -)
  if [[ -n $detected ]]; then
    export BOMBADIL_ANDROID_SERIALS=$detected
  fi
fi

extra=()
[[ -n ${NIA_ALLOW_EXTERNAL:-} ]] && extra+=(--allow-external-activities)
[[ -n ${NIA_NO_SCREENSHOTS:-} ]] && extra+=(--no-screenshots)
[[ -n ${NIA_SCREENSHOT_FORMAT:-} ]] && extra+=(--screenshot-format "$NIA_SCREENSHOT_FORMAT")

exec "$repo/build/install/bombadil-compose/bin/bombadil-android" \
  --package "$NIA_PACKAGE" \
  --apk "$NIA_APK" \
  "${extra[@]}" \
  --grant android.permission.POST_NOTIFICATIONS \
  "$@"
