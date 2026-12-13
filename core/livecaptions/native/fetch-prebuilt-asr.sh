#!/usr/bin/env bash
# Downloads the prebuilt streaming-recognizer runtimes for arm64-v8a, pinned by SHA-256, into
# native/prebuilt/ (git-ignored):
#   - sherpa-onnx v2.0.4, static ONNX Runtime (Apache-2.0, k2-fsa): libsherpa-onnx-jni.so
#     (only JNI symbols exported, so it cannot clash with the app's ONNX Runtime 1.32 for Marian)
#   - VoxNexus-sherpa-mnn v0.1.1 (Apache-2.0, VoxNexusAI; MNN is Apache-2.0): libMNN.so,
#     libsherpa-mnn-c-api.so and the C headers, for our bridge liblivecaptions_vox.so
# No model weights: those are downloaded by the app at run time (see ModelCatalog).
# All three .so are linked with 16 KB page alignment upstream (checked: LOAD align 0x4000).
set -euo pipefail
cd "$(dirname "$0")"
OUT=prebuilt
JNI=$OUT/jniLibs/arm64-v8a
mkdir -p "$JNI" "$OUT/voxnexus" "$OUT/dl"

fetch() { # url sha256 file
  local f="$OUT/dl/$3"
  if [ ! -f "$f" ] || ! echo "$2  $f" | sha256sum -c --quiet - 2>/dev/null; then
    curl -fsSL --retry 3 -o "$f.part" "$1"
    echo "$2  $f.part" | sha256sum -c --quiet - || { echo "SHA-256 mismatch for $1" >&2; rm -f "$f.part"; exit 1; }
    mv "$f.part" "$f"
  fi
}

SHERPA=sherpa-onnx-v2.0.4-android-static-link-onnxruntime.tar.bz2
fetch "https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.4/$SHERPA" \
  f2959b88ede92654116c19da10b0acc25022bbe399c289c257e080be3b15d77b "$SHERPA"
# python's tarfile: bzip2 is not installed everywhere
python3 -c 'import sys, tarfile; tarfile.open(sys.argv[1], "r:bz2").extract("./jniLibs/arm64-v8a/libsherpa-onnx-jni.so", sys.argv[2])' \
  "$OUT/dl/$SHERPA" "$OUT/dl"
cp "$OUT/dl/jniLibs/arm64-v8a/libsherpa-onnx-jni.so" "$JNI/"

VOX=VoxNexus-sherpa-mnn-v0.1.1-android-arm64-v8a
fetch "https://github.com/VoxNexusAI/VoxNexus-sherpa-mnn/releases/download/v0.1.1/$VOX.tar.gz" \
  125bb4b3c1d2213192bee5a82746f82489bc3300709b6ab752a311c36f93f7d6 "$VOX.tar.gz"
tar -xzf "$OUT/dl/$VOX.tar.gz" -C "$OUT/dl"
cp "$OUT/dl/$VOX/lib/libMNN.so" "$OUT/dl/$VOX/lib/libsherpa-mnn-c-api.so" "$JNI/"
rm -rf "$OUT/voxnexus/include"
cp -r "$OUT/dl/$VOX/include" "$OUT/voxnexus/include"
cp "$OUT/dl/$VOX/LICENSE" "$OUT/voxnexus/LICENSE"
cp "$OUT/dl/$VOX/NOTICE" "$OUT/voxnexus/NOTICE"
ls -l "$JNI"
