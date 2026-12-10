#!/usr/bin/env bash
# Compiles Bombadil's standalone GLES and Vulkan GPU debug layers for both
# x86_64 and arm64-v8a using the Android NDK LLVM toolchain.
#
#   build.sh <output lib dir>
#
# Produces:
#   <output lib dir>/x86_64/libGLES_bombadil.so
#   <output lib dir>/x86_64/libVkLayer_bombadil.so
#   <output lib dir>/arm64-v8a/libGLES_bombadil.so
#   <output lib dir>/arm64-v8a/libVkLayer_bombadil.so
#
# Uses ANDROID_NDK_HOME, ANDROID_NDK_ROOT, or discovers the NDK under
# ANDROID_HOME/{ndk-bundle,ndk/*}.
set -euo pipefail

out_dir=$1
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
  -Wl,--as-needed
  -Wl,-z,max-page-size=16384
  -Wl,--build-id=sha1
)

build_abi() {
  local abi=$1
  local target=$2
  local cxx="$toolchain_bin/${target}34-clang++"
  if [[ ! -x $cxx ]]; then
    echo "error: NDK compiler not found: $cxx" >&2
    exit 1
  fi

  local abi_dir="$out_dir/$abi"
  mkdir -p "$abi_dir"

  "$cxx" "${common_flags[@]}" \
    -Wl,-soname,libGLES_bombadil.so \
    "$here/gles_layer.cpp" \
    -lc -llog \
    -o "$abi_dir/libGLES_bombadil.so"

  "$cxx" "${common_flags[@]}" \
    -Wl,-soname,libVkLayer_bombadil.so \
    "$here/vk_layer.cpp" \
    -lc -llog \
    -o "$abi_dir/libVkLayer_bombadil.so"
}

rm -rf "$out_dir"
build_abi x86_64 x86_64-linux-android
build_abi arm64-v8a aarch64-linux-android
