import java.io.ByteArrayOutputStream

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}

// Version from git: versionName = `git describe` (rolling release tags excluded), versionCode = number of commits.
fun git(vararg args: String): String? =
    try {
        val out = ByteArrayOutputStream()
        val p = ProcessBuilder("git", *args).directory(rootDir).redirectErrorStream(true).start()
        p.inputStream.copyTo(out)
        if (p.waitFor() == 0) out.toString().trim() else null
    } catch (_: Exception) {
        null
    }

// "-<branch>" at the end of versionName: the branch (edition) the APK was built from (GITHUB_REF_NAME in the CI).
fun branchName(): String = System.getenv("GITHUB_REF_NAME")?.takeIf { it.isNotBlank() } ?: git("rev-parse", "--abbrev-ref", "HEAD") ?: "local"

android {
    namespace = "org.librehu.fm"
    compileSdk = 37

    defaultConfig {
        applicationId = "org.librehu.fm"
        // The UJC201 runs Android 9.
        minSdk = 28
        targetSdk = 35
        versionCode = git("rev-list", "--count", "HEAD")?.toIntOrNull() ?: 1
        versionName = (git("describe", "--tags", "--always", "--dirty", "--exclude", "latest-*", "--exclude", "build-*") ?: "dev") + "-" + branchName()

        ndk {
            // Same ABI as Jancar's radio app, whose libfmjni drives /dev/fm through the 32-bit ioctl path.
            abiFilters += "armeabi-v7a"
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }
    // No signing key here: the CI signs the release APK with the LibreHU apps key 2026
    // (tools/ci/sign_apps_key_2026.sh, APK Signature Scheme v3). Debug builds use the Android debug key.

    buildTypes {
        // What the CI publishes: not debuggable, so that ART compiles it fully, and optimised by R8 (code and
        // resources shrunk, without renaming: proguard-rules.pro).
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        // LibreHU-service API (app/src/main/aidl, copied from LibreHU/LibreHU-service).
        aidl = true
    }

    lint {
        // Lint runs on its own; it must not block the release APK.
        checkReleaseBuilds = false
        // CAPTURE_AUDIO_OUTPUT / ACCESS_BROADCAST_RADIO are granted to privileged installs only, as intended.
        disable += setOf("ProtectedPermissions", "OldTargetApi")
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    val composeBom = platform(libs.compose.bom)
    implementation(composeBom)
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons)
    implementation(libs.core.ktx)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.coroutines.android)
    // Internet radio: streams (MP3, AAC, Opus, FLAC, HLS) and their song titles (ICY).
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.exoplayer.hls)
    // DAB+ USB dongles: engine, USB transport and audio output from DABplay+ (dab/).
    implementation(project(":engine"))
    implementation(project(":usb-android"))
    implementation(project(":audio"))
    // Broadcastradio tuner (FYT UIS7862 with the open TEF668x HAL, and any unit with a radio HAL): the framework's
    // android.hardware.radio classes at runtime; these stand-ins only to compile.
    compileOnly(project(":radio-stubs"))
    testImplementation(libs.junit)
    testImplementation(libs.json)
}
