#!/usr/bin/env bash
# Cross-compiles CTranslate2 (CPU only: INT8 GEMM through ruy, no MKL/oneDNN/CUDA) and
# SentencePiece as static libraries for Android, for the OPTIONAL CTranslate2 translator of live
# captions. The default app build does not need any of this.
#
# Output (what core/livecaptions/build.gradle.kts reads with -Plivecaptions.ct2=true):
#   native/ct2-out/<abi>/include/{ctranslate2/,sentencepiece_processor.h,...}
#   native/ct2-out/<abi>/lib/libctranslate2.a, libsentencepiece.a, libruy*.a, libcpu_features.a, ...
#
# Needs: git, cmake >= 3.22, ninja or make, and the Android NDK (r26 or newer) in
# ANDROID_NDK_HOME (or ANDROID_NDK_ROOT). Only arm64-v8a is supported.
#
# Usage: core/livecaptions/native/build-ctranslate2-android.sh [arm64-v8a]
#   env: CT2_TAG (default v4.6.0), SPM_TAG (default v0.2.0), ANDROID_API (default 24),
#        CT2_OPENMP (COMP: OpenMP from the NDK, default; NONE: no OpenMP, then build the app with
#        -Plivecaptions.ct2.openmp=false), JOBS (default: nproc)
# Then: ./gradlew assembleDebug -Plivecaptions.ct2=true
set -euo pipefail

CT2_TAG="${CT2_TAG:-v4.6.0}"
SPM_TAG="${SPM_TAG:-v0.2.0}"
API="${ANDROID_API:-24}"
OPENMP="${CT2_OPENMP:-COMP}"
JOBS="${JOBS:-$(nproc 2>/dev/null || echo 4)}"
ABI="${1:-arm64-v8a}"
[ "$ABI" = "arm64-v8a" ] || { echo "only arm64-v8a is supported, got $ABI" >&2; exit 1; }
NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
[ -n "$NDK" ] && [ -f "$NDK/build/cmake/android.toolchain.cmake" ] || {
  echo "set ANDROID_NDK_HOME to an Android NDK (r26+)" >&2
  exit 1
}

here="$(cd "$(dirname "$0")" && pwd)"
src="$here/third_party"
build="$here/ct2-build/$ABI"
out="$here/ct2-out/$ABI"
mkdir -p "$src" "$build" "$out/lib" "$out/include"

clone() { # repo tag dir
  if [ ! -d "$3/.git" ]; then
    git clone --depth 1 --branch "$2" --recurse-submodules --shallow-submodules "$1" "$3"
  fi
}
clone https://github.com/OpenNMT/CTranslate2.git "$CT2_TAG" "$src/CTranslate2"
clone https://github.com/google/sentencepiece.git "$SPM_TAG" "$src/sentencepiece"

android_args=(
  -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake"
  -DANDROID_ABI="$ABI"
  -DANDROID_PLATFORM="android-$API"
  -DANDROID_STL=c++_static
  -DCMAKE_BUILD_TYPE=Release
  -DBUILD_SHARED_LIBS=OFF
  -DCMAKE_POSITION_INDEPENDENT_CODE=ON
)

# --- SentencePiece (tokenizer; protobuf-lite is built in) ---
cmake -S "$src/sentencepiece" -B "$build/sentencepiece" "${android_args[@]}" \
  -DCMAKE_INSTALL_PREFIX="$out" \
  -DSPM_ENABLE_SHARED=OFF -DSPM_ENABLE_TCMALLOC=OFF -DSPM_BUILD_TEST=OFF
cmake --build "$build/sentencepiece" -j "$JOBS" --target sentencepiece-static
cp "$src/sentencepiece/src/sentencepiece_processor.h" "$out/include/"
find "$build/sentencepiece" -name 'libsentencepiece.a' -exec cp {} "$out/lib/" \;

# --- CTranslate2 (CPU, INT8 through ruy) ---
cmake -S "$src/CTranslate2" -B "$build/ctranslate2" "${android_args[@]}" \
  -DCMAKE_INSTALL_PREFIX="$out" \
  -DWITH_MKL=OFF -DWITH_DNNL=OFF -DWITH_OPENBLAS=OFF -DWITH_ACCELERATE=OFF \
  -DWITH_RUY=ON -DWITH_CUDA=OFF -DWITH_CUDNN=OFF \
  -DENABLE_CPU_DISPATCH=OFF -DOPENMP_RUNTIME="$OPENMP" \
  -DBUILD_CLI=OFF -DBUILD_TESTS=OFF
cmake --build "$build/ctranslate2" -j "$JOBS"
cmake --install "$build/ctranslate2"
# a static CTranslate2 needs its third-party static libraries (ruy, cpu_features, ...) too
find "$build/ctranslate2" -name '*.a' ! -name 'libctranslate2.a' -exec cp {} "$out/lib/" \;
[ -f "$out/lib/libctranslate2.a" ] || cp "$build/ctranslate2/libctranslate2.a" "$out/lib/"

echo "CTranslate2 $CT2_TAG + SentencePiece $SPM_TAG for $ABI in $out"
ls -la "$out/lib"
