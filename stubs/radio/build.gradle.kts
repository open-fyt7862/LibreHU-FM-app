// Compile-time stand-ins for the @SystemApi classes of android.hardware.radio (RadioManager, RadioTuner,
// ProgramSelector, RadioMetadata), which the public android.jar does not contain. The app depends on this module with
// compileOnly: nothing here is packaged, and on the device the framework's own classes are used. Only the members
// the app calls are declared, with the framework's signatures and constant values (AOSP android14-release).
plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "org.librehu.fm.radiostubs"
    compileSdk = 37
    defaultConfig { minSdk = 28 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
