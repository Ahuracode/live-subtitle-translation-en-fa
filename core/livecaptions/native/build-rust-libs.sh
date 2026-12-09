#!/usr/bin/env bash
# Builds the tinyasr and tinylid static libraries (Rust, GPL-3.0-or-later) for Android and puts
# them, with their C headers, where core/livecaptions/build.gradle.kts looks for them:
#   native/out/<abi>/libtinyasr.a, native/out/<abi>/libtinylid.a, native/out/include/*.h
#
# Needs: git, a Rust toolchain (rustup) with the Android targets:
#   rustup target add aarch64-linux-android x86_64-linux-android
# Static libraries need no linker, so the NDK is only needed later by Gradle's CMake build.
#
# Usage: core/livecaptions/native/build-rust-libs.sh [abi ...]   (default: arm64-v8a x86_64)
#   abi "host" builds for the machine itself into native/out/host (for the JVM host tests:
#   then build the JNI bridges with CMake, -DTINY_ABI=host, see .github/workflows).
set -euo pipefail

TINYASR_REPO=https://github.com/dkaraush/tinyasr.git
TINYASR_COMMIT=529f4b15dcef77c7f05787aa0f056b9a29fc5dc5
TINYLID_REPO=https://github.com/dkaraush/tinylid.git
TINYLID_COMMIT=64739ceb84a49d2b57bf2b017ac5a70cb6659a4f

here="$(cd "$(dirname "$0")" && pwd)"
third_party="$here/third_party"
out="$here/out"
abis=("$@")
[ ${#abis[@]} -eq 0 ] && abis=(arm64-v8a x86_64)

fetch() { # repo commit dir
  if [ ! -d "$3/.git" ]; then
    git init -q "$3"
    git -C "$3" remote add origin "$1"
  fi
  git -C "$3" fetch -q --depth 1 origin "$2"
  git -C "$3" checkout -q --force FETCH_HEAD
}

triple() {
  case "$1" in
    arm64-v8a) echo aarch64-linux-android ;;
    x86_64) echo x86_64-linux-android ;;
    host) echo "" ;;
    *) echo "unsupported ABI: $1 (tinyasr supports arm64-v8a and x86_64)" >&2; exit 1 ;;
  esac
}

mkdir -p "$third_party" "$out/include"
fetch "$TINYASR_REPO" "$TINYASR_COMMIT" "$third_party/tinyasr"
fetch "$TINYLID_REPO" "$TINYLID_COMMIT" "$third_party/tinylid"
cp "$third_party/tinyasr/include/tinyasr.h" "$third_party/tinylid/include/tinylid.h" "$out/include/"

for abi in "${abis[@]}"; do
  t="$(triple "$abi")"
  target=()
  rel="release"
  if [ -n "$t" ]; then
    target=(--target "$t")
    rel="$t/release"
  fi
  mkdir -p "$out/$abi"
  (cd "$third_party/tinyasr" && cargo build --release --features c-api "${target[@]}")
  cp "$third_party/tinyasr/target/$rel/libtinyasr.a" "$out/$abi/"
  (cd "$third_party/tinylid" && cargo rustc --release --no-default-features --features c-api --lib \
      --crate-type staticlib "${target[@]}")
  cp "$third_party/tinylid/target/$rel/libtinylid.a" "$out/$abi/"
  echo "built $abi"
done
