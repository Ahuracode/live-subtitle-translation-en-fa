#!/usr/bin/env bash
# Compiles the platform-independent part of :core:livecaptions with kotlinc and runs its JUnit
# tests on the host JVM, without Gradle/Android SDK. Used where Android builds are not possible
# (e.g. an arm64 Linux machine: the NDK and aapt2 are x86_64-only).
#
# Env: KOTLINC (kotlinc 2.4.x), JARS_DIR (junit, hamcrest, kotlinx-serialization-json/core-jvm,
#      kotlinx-coroutines-core-jvm, onnxruntime), OUT_DIR,
#      optional: NATIVE_DIR (host liblivecaptions_asr.so), MODELS_DIR (en-fa.tzf,
#      silero_vad.onnx, marian/), AUDIO_DIR (test wav files).
set -euo pipefail
here="$(cd "$(dirname "$0")/.." && pwd)"
: "${KOTLINC:?}" "${JARS_DIR:?}" "${OUT_DIR:?}"
cp_jars="$(ls "$JARS_DIR"/*.jar | tr '\n' ':')"
mkdir -p "$OUT_DIR"
mapfile -t main_src < <(find "$here/src/main/java" -name '*.kt' \
  ! -name LiveCaptionsAudioTap.kt ! -name LiveCaptionsController.kt ! -name LiveCaptionsModule.kt \
  ! -name MlKitTranslator.kt)
"$KOTLINC" -jvm-target 17 -cp "$cp_jars" -d "$OUT_DIR/main.jar" "${main_src[@]}"
# AudioTapPipelineTest drives the Media3 audio tap, which needs the Android classpath (Gradle only)
mapfile -t test_src < <(find "$here/src/test/java" -name '*.kt' ! -name AudioTapPipelineTest.kt)
"$KOTLINC" -jvm-target 17 -cp "$cp_jars:$OUT_DIR/main.jar" -d "$OUT_DIR/test.jar" "${test_src[@]}"
classes=$(cd "$here/src/test/java" && find . -name '*Test.kt' ! -name AudioTapPipelineTest.kt | sed 's|^\./||; s|\.kt$||; s|/|.|g' | sort)
kotlin_lib="$(dirname "$(dirname "$KOTLINC")")/lib/kotlin-stdlib.jar"
props=()
[ -n "${NATIVE_DIR:-}" ] && props+=("-Dlivecaptions.native.dir=$NATIVE_DIR")
[ -n "${MODELS_DIR:-}" ] && props+=("-Dlivecaptions.models.dir=$MODELS_DIR" "-Dlivecaptions.marian.dir=$MODELS_DIR/marian")
[ -n "${AUDIO_DIR:-}" ] && props+=("-Dlivecaptions.audio.dir=$AUDIO_DIR")
java -Xmx3g "${props[@]}" -cp "$cp_jars:$kotlin_lib:$OUT_DIR/main.jar:$OUT_DIR/test.jar:$here/src/test/resources" \
  org.junit.runner.JUnitCore $classes
