import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.androidLibrary)
    alias(libs.plugins.koin.compiler)
}

// The JNI bridges link tinyasr/tinylid static libraries built from Rust by
// native/build-rust-libs.sh. Only arm64-v8a and x86_64 carry the engine (tinyasr does not
// support armeabi-v7a/x86): on other ABIs the libraries are absent and live captions report
// that they are not available on this device.
//
// A build without the Rust libraries would ship an APK whose captions can never work, so it
// fails unless that is asked for explicitly with -Plivecaptions.native=false (CI jobs that do
// not build Rust, quick UI work); then live captions say they are unavailable on this build.
val tinyLibsDir = layout.projectDirectory.dir("native/out").asFile
val engineAbis = listOf(
    "arm64-v8a",
    "x86_64",
)
val buildNative = providers.gradleProperty("livecaptions.native").orNull != "false"
val requiredNativeFiles = engineAbis.flatMap { abi ->
    listOf(
        "$abi/libtinyasr.a",
        "$abi/libtinylid.a",
    )
} + listOf(
    "include/tinyasr.h",
    "include/tinylid.h",
)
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
                append("(needs Rust with the aarch64-linux-android and x86_64-linux-android ")
                append("targets), or build without the captions engine with ")
                append("-Plivecaptions.native=false.")
            }
            throw GradleException(message)
        }
    }
}
tasks.named("preBuild") { dependsOn(checkLiveCaptionsNativeLibs) }

// CMake is set up only when the libraries are there; otherwise the check above stops the build
val configureNative = buildNative && missingNativeLibs.isEmpty()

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
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.media3.common)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.onnxruntime.android)

    // Koin
    implementation(libs.koin.core)
    implementation(libs.koin.annotations)

    testImplementation(libs.junit4)
    testImplementation(libs.kotlinx.coroutines.test)
}
