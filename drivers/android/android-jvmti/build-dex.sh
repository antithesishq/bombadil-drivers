#!/usr/bin/env bash
# Shrinks JvmtiHelper and the Kotlin standard library into a single
# self-contained DEX file loaded via DexClassLoader inside the target app.
#
#   build-dex.sh <work dir> <output dex> <classes dir or jar>...
#
# Called by Gradle's `jvmtiHelperDex` task; needs ANDROID_HOME.
set -euo pipefail

work=$1 out_dex=$2
shift 2
here=$(cd "$(dirname "$0")" && pwd)
tools=$ANDROID_HOME/build-tools/36.0.0
android_jar=$ANDROID_HOME/platforms/android-35/android.jar

inputs=()
for input in "$@"; do
  if [[ -d $input ]]; then
    while IFS= read -r -d '' class; do inputs+=("$class"); done < <(find "$input" -name '*.class' -print0)
  elif [[ -f $input ]]; then
    inputs+=("$input")
  fi
done

rm -rf "$work/dex"
mkdir -p "$work/dex" "$(dirname "$out_dex")"
java -cp "$tools/lib/d8.jar" com.android.tools.r8.R8 --release --min-api 34 --lib "$android_jar" \
  --pg-conf "$here/rules.pro" --output "$work/dex" "${inputs[@]}"

if [[ -f "$work/dex/classes2.dex" ]]; then
  echo "error: bombadil-jvmti-helper exceeded single-dex limit" >&2
  exit 1
fi

cp "$work/dex/classes.dex" "$out_dex"
