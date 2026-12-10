pluginManagement {
    repositories {
        // Until kmp-kit's and mpv-build's 0.1.0 reach Maven Central: their plugins as published into a folder of their
        // own under the user's home (`./gradlew publishToMavenLocal -Dmaven.repo.local=<folder>`) by their
        // integrations. Delete at the release, with its twin below.
        maven {
            url = uri(System.getProperty("user.home") + "/Documents/tortuga-libs/m2-integration") // temporary-maven-local
            content { // temporary-maven-local
                includeGroup("dev.edde746.strings") // temporary-maven-local
                includeGroup("dev.edde746.mpv-artifacts") // temporary-maven-local
                includeModuleByRegex("dev\\.edde746", "(strings|mpv-artifacts)-gradle-plugin") // temporary-maven-local
            } // temporary-maven-local
        } // temporary-maven-local
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

plugins {
    // Provisions the JDK toolchains a host lacks: 27 (shared, dev, ui-compose, the server) and 25 (the
    // desktop modules; JetBrains Runtime on Linux).
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositories {
        // Until kmp-kit's and mpv-build's 0.1.0 reach Maven Central: their libraries from the folder above. Delete at
        // the release, with its twin above.
        maven {
            url = uri(System.getProperty("user.home") + "/Documents/tortuga-libs/m2-integration") // temporary-maven-local
            content { // temporary-maven-local
                includeModuleByRegex("dev\\.edde746", "(compose-focus|desktop-platform|trackers|mpv-engine|mpv-android)(-.+)?") // temporary-maven-local
            } // temporary-maven-local
        } // temporary-maven-local
        google()
        mavenCentral()
    }
}

rootProject.name = "tortuga"

// Android modules need an Android SDK. Hosts without one (the Windows/Linux desktop test machines) build with
// -Ptortuga.android=false or TORTUGA_ANDROID=false; shared and ui-compose then drop their Android target too.
val androidEnabled = providers.gradleProperty("tortuga.android").orElse(providers.environmentVariable("TORTUGA_ANDROID"))
    .map { it.toBoolean() }.getOrElse(true)

// The app's version, shared with the Apple project (version.xcconfig): `tortuga.version` is MARKETING_VERSION
// (major.minor.patch), `tortuga.build` CURRENT_PROJECT_VERSION (the build number that grows with every release).
val appVersion = providers.fileContents(layout.rootDirectory.file("version.xcconfig")).asText.get().lineSequence()
    .mapNotNull { Regex("""^(\w+)\s*=\s*(\S+)$""").matchEntire(it.trim())?.destructured?.let { (key, value) -> key to value } }
    .toMap()
val marketingVersion = checkNotNull(appVersion["MARKETING_VERSION"]) { "version.xcconfig: no MARKETING_VERSION" }
val buildNumber = checkNotNull(appVersion["CURRENT_PROJECT_VERSION"]) { "version.xcconfig: no CURRENT_PROJECT_VERSION" }

// Where the Android and desktop builds are distributed (the shared BuildFlavor): store for Google Play and the Microsoft
// Store, amazon for the Amazon Appstore (no addon browsing and no instant badges, as in the App Store build, and no video
// opened in other apps: no player apps, no streams or trailers that open outside the app), sideloaded (the default) for
// the GitHub release's APKs and Flatpaks. Set with
// -Ptortuga.flavor=store or TORTUGA_FLAVOR=store; `tortuga.flavor` is the BuildFlavor constant's name. The Apple apps
// are always APPLE (apple/Tortuga/Shared/App/AppLaunch.swift).
val flavor = providers.gradleProperty("tortuga.flavor").orElse(providers.environmentVariable("TORTUGA_FLAVOR"))
    .getOrElse("sideloaded")
check(flavor in setOf("store", "amazon", "sideloaded")) { "tortuga.flavor must be store, amazon or sideloaded, not '$flavor'" }

gradle.beforeProject {
    extensions.extraProperties["tortuga.android"] = androidEnabled
    extensions.extraProperties["tortuga.version"] = marketingVersion
    extensions.extraProperties["tortuga.build"] = buildNumber.toInt()
    extensions.extraProperties["tortuga.flavor"] = flavor.uppercase()
}

// The Android and desktop modules live in android/ and desktop/ under project names of their own, which name their
// outputs (app-android-debug.apk, ...).
include(":shared", ":dev", ":ui-compose", ":mpv-jvm", ":app-desktop", ":server")
project(":mpv-jvm").projectDir = file("desktop/mpv")
project(":app-desktop").projectDir = file("desktop/app")
if (androidEnabled) {
    include(":mpv-android", ":app-android", ":baselineprofile")
    project(":mpv-android").projectDir = file("android/mpv")
    project(":app-android").projectDir = file("android/app")
    project(":baselineprofile").projectDir = file("android/baselineprofile")
}
