#!/usr/bin/env bash
# Compiles Bombadil's standalone Tier 1 JVMTI native agent for both
# x86_64 and arm64-v8a using the Android NDK LLVM toolchain.
#
#   build-native.sh <output resource root>
#
# Produces:
#   <output resource root>/me/uzaaft/bombadil/android/jvmti/x86_64/libbombadil_jvmti.so
#   <output resource root>/me/uzaaft/bombadil/android/jvmti/arm64-v8a/libbombadil_jvmti.so
set -euo pipefail

out_root=$1
here=$(cd "$(dirname "$0")" && pwd)

find_ndk() {
  if [[ -n ${ANDROID_NDK_HOME:-} && -d $ANDROID_NDK_HOME/toolchains/llvm/prebuilt ]]; then
    echo "$ANDROID_NDK_HOME"
    return 0
  fi
  if [[ -n ${ANDROID_NDK_ROOT:-} && -d $ANDROID_NDK_ROOT/toolchains/llvm/prebuilt ]]; then
    echo "$ANDROID_NDK_ROOT"
    return 0
  fi
  if [[ -n ${ANDROID_HOME:-} ]]; then
    if [[ -d $ANDROID_HOME/ndk-bundle/toolchains/llvm/prebuilt ]]; then
      echo "$ANDROID_HOME/ndk-bundle"
      return 0
    fi
    if [[ -d $ANDROID_HOME/ndk ]]; then
      local latest
      latest=$(ls -1 "$ANDROID_HOME/ndk" | sort -V | tail -n 1 || true)
      if [[ -n $latest && -d $ANDROID_HOME/ndk/$latest/toolchains/llvm/prebuilt ]]; then
        echo "$ANDROID_HOME/ndk/$latest"
        return 0
      fi
    fi
  fi
  return 1
}

ndk=$(find_ndk) || {
  echo "error: Android NDK not found (set ANDROID_NDK_HOME or install NDK under ANDROID_HOME/ndk)" >&2
  exit 1
}

if [[ -z ${JAVA_HOME:-} || ! -f $JAVA_HOME/include/jvmti.h ]]; then
  echo "error: JAVA_HOME/include/jvmti.h not found (JAVA_HOME=${JAVA_HOME:-<unset>})" >&2
  exit 1
fi

case "$(uname -s)" in
  Linux)  host_tag=linux-x86_64 ;;
  Darwin) host_tag=darwin-x86_64 ;;
  *)
    echo "error: unsupported host OS $(uname -s)" >&2
    exit 1
    ;;
esac

toolchain_bin="$ndk/toolchains/llvm/prebuilt/$host_tag/bin"
if [[ ! -d $toolchain_bin ]]; then
  toolchain_bin=$(echo "$ndk"/toolchains/llvm/prebuilt/*/bin | awk '{print $1}')
fi

# -idirafter ensures NDK sysroot's Android <jni.h> wins over host JDK's jni.h,
# while pulling <jvmti.h> cleanly from $JAVA_HOME/include.
common_flags=(
  -std=c++17
  -shared
  -fPIC
  -O2
  -fvisibility=hidden
  -fno-exceptions
  -fno-rtti
  -Wall
  -Wextra
  -Werror
  -nostdlib++
  -idirafter "$JAVA_HOME/include"
  -Wl,--as-needed
  -Wl,-z,max-page-size=16384
  -Wl,--build-id=sha1
  -Wl,-soname,libbombadil_jvmti.so
)

build_abi() {
  local abi=$1
  local target=$2
  local cxx="$toolchain_bin/${target}34-clang++"
  if [[ ! -x $cxx ]]; then
    echo "error: NDK compiler not found: $cxx" >&2
    exit 1
  fi

  local abi_dir="$out_root/me/uzaaft/bombadil/android/jvmti/$abi"
  mkdir -p "$abi_dir"

  "$cxx" "${common_flags[@]}" \
    "$here/jvmti_agent.cpp" \
    -lc -llog \
    -o "$abi_dir/libbombadil_jvmti.so"
}

rm -rf "$out_root"
build_abi x86_64 x86_64-linux-android
build_abi arm64-v8a aarch64-linux-android
