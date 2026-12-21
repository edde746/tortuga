// The Android engine for app-android: mpv-build's mpv-engine-android (MpvPlayerEngine, its Surfaces and views, the
// subtitle fonts, and mpv-build's mpv-android runtime: libmpv, FFmpeg and the JNI glue), and the player's bundled
// shaders in the APK's assets (src/main/assets/shaders/), which the desktop and Apple apps ship too.
plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.edde746.tortuga.mpv"
    compileSdk { version = release(37) { minorApiLevel = 2 } }

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    api(project(":shared"))
    api(libs.mpv.engine.android)
}
