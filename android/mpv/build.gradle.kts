// The Android engine for app-android: mpv-build's mpv-engine-android (MpvPlayerEngine, its Surfaces and views) on the
// mpv-android AAR pinned in mpv-build.lock.json, which settings.gradle.kts declares where Gradle fetches it and names
// `mpv.aar`; and the files the engine reads from the APK's assets (src/main/assets): the subtitle fonts
// (`subtitle-fonts/`) and the player's bundled shaders (`shaders/`), which the desktop and Apple apps ship too.
plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.edde746.tortuga.mpv"
    compileSdk = 37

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
    implementation(project.extra["mpv.aar"] as String)
}
