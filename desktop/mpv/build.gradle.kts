// The desktop engine for app-desktop: mpv-build's mpv-engine-desktop (libmpv over the JDK 25 FFM API, the Win32 video
// host and Linux's Wayland video plane) with the libmpv it plays through, the pinned mpv-build artifact of this host's
// desktop.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.mpv.artifacts)
}

kotlin { jvmToolchain(25) }

// Natives for the machine this build runs on: Windows hosts fetch the windows group, everything else linux (the Mac
// only compiles).
val mpvGroup = if (System.getProperty("os.name").startsWith("Windows")) "windows" else "linux"
val mpvVariant = when (val arch = System.getProperty("os.arch")) {
    "amd64", "x86_64" -> "x86_64"
    "aarch64", "arm64" -> "aarch64"
    else -> throw GradleException("No libmpv artifact for os.arch=$arch")
}
mpvArtifacts {
    group.set(mpvGroup)
    // apple/project.yml's MPVKit revision must equal the lock's apple commit: Xcode reads only the first.
    applePinFile.set(layout.settingsDirectory.file("apple/project.yml"))
}
val fetchNatives = "fetchMpv" + mpvVariant.split('_').joinToString("") { it.replaceFirstChar(Char::uppercase) }
val mpvDir = layout.buildDirectory.dir("mpv/$mpvVariant")

// The extracted artifact (build/mpv/<variant>/) as an outgoing artifact, so app-desktop can hand its path to the JVM
// as -Ddev.edde746.mpv.dir without reaching into this project.
val mpvNatives = configurations.consumable("mpvNatives") {
    attributes { attribute(Usage.USAGE_ATTRIBUTE, objects.named("tortuga-mpv-natives")) }
}
artifacts.add(mpvNatives.name, mpvDir) { builtBy(fetchNatives) }

dependencies {
    api(project(":shared"))
    api(libs.mpv.engine.desktop)
}
