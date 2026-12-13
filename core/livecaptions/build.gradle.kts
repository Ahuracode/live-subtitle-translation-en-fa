import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.androidLibrary)
    alias(libs.plugins.koin.compiler)
}

// The JNI bridge links the tinyasr static library built from Rust by
// native/build-rust-libs.sh. Only arm64-v8a is built and shipped: the APK is arm64-only, so
// there is no emulator (x86_64) variant to keep native code for.
//
// A build without the Rust libraries would ship an APK whose captions can never work, so it
// fails unless that is asked for explicitly with -Plivecaptions.native=false (CI jobs that do
// not build Rust, quick UI work); then live captions say they are unavailable on this build.
val tinyLibsDir = layout.projectDirectory.dir("native/out").asFile
val engineAbis = listOf(
    "arm64-v8a",
)
val buildNative = providers.gradleProperty("livecaptions.native").orNull != "false"
val requiredNativeFiles = engineAbis.map { abi -> "$abi/libtinyasr.a" } + "include/tinyasr.h"
val missingNativeLibs = requiredNativeFiles.filterNot {
    File(
        tinyLibsDir,
        it,
    ).isFile
}

val checkLiveCaptionsNativeLibs by tasks.registering {
    description = "Fails with a clear message when the live captions Rust libraries are missing."
    val missing = missingNativeLibs.map { "core/livecaptions/native/out/$it" }
    val enabled = buildNative
    doLast {
        if (enabled && missing.isNotEmpty()) {
            val message = buildString {
                appendLine("Live captions native libraries are missing:")
                missing.forEach { appendLine("  $it") }
                append("Build them with core/livecaptions/native/build-rust-libs.sh ")
                append("(needs Rust with the aarch64-linux-android target), or build without ")
                append("the captions engine with -Plivecaptions.native=false.")
            }
            throw GradleException(message)
        }
    }
}
tasks.named("preBuild") { dependsOn(checkLiveCaptionsNativeLibs) }

// CMake is set up only when the libraries are there; otherwise the check above stops the build
val configureNative = buildNative && missingNativeLibs.isEmpty()

// The faster streaming recognizers (prebuilt, pinned by SHA-256, fetched by
// native/fetch-prebuilt-asr.sh into native/prebuilt/): sherpa-onnx (Zipformer-20M) and
// VoxNexus-sherpa-mnn (VoxNexus-ASR-en-24M, MNN). Only runtimes: no model weights are packaged.
// A native build needs them unless -Plivecaptions.fastasr=false (then tinyasr only).
val prebuiltDir = layout.projectDirectory.dir("native/prebuilt").asFile
val prebuiltJniLibs = File(prebuiltDir, "jniLibs")
val voxSdkDir = File(prebuiltDir, "voxnexus")
val buildFastAsr = buildNative && providers.gradleProperty("livecaptions.fastasr").orNull != "false"
val requiredPrebuilt = listOf(
    "jniLibs/arm64-v8a/libsherpa-onnx-jni.so",
    "jniLibs/arm64-v8a/libMNN.so",
    "jniLibs/arm64-v8a/libsherpa-mnn-c-api.so",
    "voxnexus/include/sherpa-mnn/c-api/c-api.h",
)
val missingPrebuilt = requiredPrebuilt.filterNot { File(prebuiltDir, it).isFile }
val checkFastAsrLibs by tasks.registering {
    description = "Fails with a clear message when the prebuilt recognizer runtimes are missing."
    val missing = missingPrebuilt.map { "core/livecaptions/native/prebuilt/$it" }
    val enabled = buildFastAsr
    doLast {
        if (enabled && missing.isNotEmpty()) {
            throw GradleException(
                "Prebuilt speech recognizer runtimes are missing:\n  " + missing.joinToString("\n  ") +
                    "\nFetch them with core/livecaptions/native/fetch-prebuilt-asr.sh, or build with " +
                    "-Plivecaptions.fastasr=false (tinyasr only).",
            )
        }
    }
}
tasks.named("preBuild") { dependsOn(checkFastAsrLibs) }
val configureFastAsr = configureNative && buildFastAsr && missingPrebuilt.isEmpty()

// Optional CTranslate2 translator bridge (off by default): -Plivecaptions.ct2=true together with
// -Plivecaptions.ct2.dir=<dir with <abi>/include and <abi>/lib of CTranslate2 + SentencePiece>, as
// built by native/build-ctranslate2-android.sh. Only arm64-v8a is supported; see
// docs/LIVE_CAPTIONS_LATENCY.md. A default build never needs CTranslate2.
val buildCt2 = providers.gradleProperty("livecaptions.ct2").orNull == "true"
val ct2Dir = providers.gradleProperty("livecaptions.ct2.dir").orNull
    ?.let { File(it).absoluteFile }
    ?: layout.projectDirectory.dir("native/ct2-out").asFile
val ct2Abis = listOf("arm64-v8a")
// false when CTranslate2 was built with CT2_OPENMP=NONE
val ct2OpenMp = providers.gradleProperty("livecaptions.ct2.openmp").orNull != "false"
if (buildCt2) {
    check(configureNative) {
        "-Plivecaptions.ct2=true needs the live captions native build (tinyasr libraries)"
    }
    val missing = ct2Abis.filterNot {
        File(
            ct2Dir,
            "$it/include/ctranslate2/translator.h",
        ).isFile
    }
    check(missing.isEmpty()) {
        "CTranslate2 for $missing not found in $ct2Dir: run native/build-ctranslate2-android.sh"
    }
}

android {
    namespace = "dev.anilbeesetti.nextplayer.core.livecaptions"
    compileSdk = libs.versions.android.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.android.minSdk.get().toInt()
        consumerProguardFiles("consumer-rules.pro")
        if (configureNative) {
            ndk { abiFilters += engineAbis }
            externalNativeBuild {
                cmake {
                    abiFilters += engineAbis
                    arguments += listOf(
                        "-DTINY_LIBS_DIR=${tinyLibsDir.absolutePath}",
                        "-DTINY_INCLUDE_DIR=${File(
                            tinyLibsDir,
                            "include",
                        ).absolutePath}",
                        "-DANDROID_STL=c++_static",
                    )
                    if (configureFastAsr) {
                        arguments += listOf(
                            "-DVOX_SDK_DIR=${voxSdkDir.absolutePath}",
                            "-DVOX_LIBS_DIR=${File(prebuiltJniLibs, "arm64-v8a").absolutePath}",
                        )
                    }
                    if (buildCt2) {
                        // CT2_DIR depends on the ABI: CMake gets the parent and appends it
                        arguments += listOf(
                            "-DLIVECAPTIONS_CT2=ON",
                            "-DCT2_ROOT=${ct2Dir.absolutePath}",
                            "-DCT2_OPENMP=${if (ct2OpenMp) "ON" else "OFF"}",
                        )
                    }
                }
            }
        }
    }

    if (configureNative) {
        externalNativeBuild {
            cmake {
                path = file("src/main/cpp/CMakeLists.txt")
                version = "3.22.1"
            }
        }
    }

    if (configureFastAsr) {
        sourceSets["main"].jniLibs.srcDir(prebuiltJniLibs)
    }

    compileOptions {
        sourceCompatibility = JavaVersion.toVersion(libs.versions.android.jvm.get().toInt())
        targetCompatibility = JavaVersion.toVersion(libs.versions.android.jvm.get().toInt())
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.fromTarget(libs.versions.android.jvm.get()))
    }
}

dependencies {
    implementation(project(":core:common"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.media3.common)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.onnxruntime.android)
    // Google ML Kit on-device translation (EN -> FA), the default translator. Proprietary
    // (Google APIs Terms); its model is downloaded from Google by RemoteModelManager.
    implementation(libs.mlkit.translate)

    // Koin
    implementation(libs.koin.core)
    implementation(libs.koin.annotations)

    testImplementation(libs.junit4)
    testImplementation(libs.kotlinx.coroutines.test)
}
