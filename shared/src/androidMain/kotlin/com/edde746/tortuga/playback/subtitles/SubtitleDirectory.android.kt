package com.edde746.tortuga.playback.subtitles

import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory

/** The app's cache directory (Android's `java.io.tmpdir`), which only the app may open. */
internal actual fun subtitleDirectory(): Path = Path(SystemTemporaryDirectory, "subtitles")
