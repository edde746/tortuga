pluginManagement {
    repositories {
        // dev.edde746's plugins (kmp-kit, mpv-build) come only from their Maven repository, markers dev.edde746.<id>.
        exclusiveContent {
            forRepository { maven("https://maven.edde746.dev/") }
            filter { includeGroupByRegex("""dev\.edde746(\..+)?""") }
        }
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
        // dev.edde746's libraries (kmp-kit, mpv-build) come only from their Maven repository.
        exclusiveContent {
            forRepository { maven("https://maven.edde746.dev/") }
            filter { includeGroup("dev.edde746") }
        }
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
