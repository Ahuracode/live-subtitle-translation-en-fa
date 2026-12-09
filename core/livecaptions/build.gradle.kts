import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.androidLibrary)
    alias(libs.plugins.koin.compiler)
}

// The JNI bridges link tinyasr/tinylid static libraries built from Rust by
// native/build-rust-libs.sh. Without them (no Rust/NDK toolchain) the module still builds and
// live captions report that the recognizer is unavailable on this build.
val tinyLibsDir = layout.projectDirectory.dir("native/out").asFile
val nativeAbis = listOf("arm64-v8a", "x86_64").filter { abi ->
    File(tinyLibsDir, "$abi/libtinyasr.a").isFile && File(tinyLibsDir, "$abi/libtinylid.a").isFile
}
val buildNative = nativeAbis.isNotEmpty() &&
    providers.gradleProperty("livecaptions.native").orNull != "false"

android {
    namespace = "dev.anilbeesetti.nextplayer.core.livecaptions"
    compileSdk = libs.versions.android.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.android.minSdk.get().toInt()
        consumerProguardFiles("consumer-rules.pro")
        if (buildNative) {
            ndk { abiFilters += nativeAbis }
            externalNativeBuild {
                cmake {
                    arguments += listOf(
                        "-DTINY_LIBS_DIR=${tinyLibsDir.absolutePath}",
                        "-DTINY_INCLUDE_DIR=${File(tinyLibsDir, "include").absolutePath}",
                        "-DANDROID_STL=c++_static",
                    )
                }
            }
        }
    }

    if (buildNative) {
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
