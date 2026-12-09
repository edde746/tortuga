package com.edde746.tortuga.playback.subtitles

import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory

/** The app's temporary directory (`NSTemporaryDirectory`), in its own container. */
internal actual fun subtitleDirectory(): Path = Path(SystemTemporaryDirectory, "subtitles")
