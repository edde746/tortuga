package com.edde746.tortuga.playback.subtitles

import com.edde746.tortuga.data.DatabaseFactory
import kotlinx.io.files.Path

/** The cache directory beside the app's data (the desktop app's), in the user's own folder. */
internal actual fun subtitleDirectory(): Path = Path(DatabaseFactory.defaultDirectory().resolve("cache").resolve("subtitles").toString())
