#!/usr/bin/env bash
set -euo pipefail
out_root=$1
here=$(cd "$(dirname "$0")" && pwd)

ndk=""
latest_ndk=""
if [[ -n ${ANDROID_HOME:-} && -d $ANDROID_HOME/ndk ]]; then
  latest_ndk="$ANDROID_HOME/ndk/$(ls -1 "$ANDROID_HOME/ndk" | sort -V | tail -n 1 || true)"
fi
for cand in "${ANDROID_NDK_HOME:-}" "${ANDROID_NDK_ROOT:-}" "${ANDROID_HOME:+$ANDROID_HOME/ndk-bundle}" "$latest_ndk"; do
  if [[ -n $cand && -d "$cand/toolchains/llvm/prebuilt" ]]; then ndk=$cand; break; fi
done
[[ -n $ndk ]] || { echo "error: Android NDK not found" >&2; exit 1; }

host_tag=$([[ $(uname -s) == Darwin ]] && echo darwin-x86_64 || echo linux-x86_64)
toolchain_bin="$ndk/toolchains/llvm/prebuilt/$host_tag/bin"
if [[ ! -d $toolchain_bin ]]; then
  bins=("$ndk"/toolchains/llvm/prebuilt/*/bin)
  toolchain_bin=${bins[0]}
fi
flags=(-std=c++17 -shared -fPIC -O2 -fvisibility=hidden -fno-exceptions -fno-rtti -Wall -Wextra -Werror -nostdlib++ -Wl,--as-needed -Wl,-z,max-page-size=16384 -Wl,--build-id=sha1 -Wl,-soname,libbombadil_jvmti.so)

rm -rf "$out_root"
for pair in "x86_64:x86_64-linux-android" "arm64-v8a:aarch64-linux-android"; do
  abi=${pair%%:*} target=${pair#*:}
  abi_dir="$out_root/me/uzaaft/bombadil/android/jvmti/$abi"
  mkdir -p "$abi_dir"
  "$toolchain_bin/${target}34-clang++" "${flags[@]}" "$here/jvmti_agent.cpp" -lc -llog -o "$abi_dir/libbombadil_jvmti.so"
done
