package com.edde746.tortuga.desktop

import com.edde746.tortuga.log.Log
import dev.edde746.desktop.DesktopLog

/** The platform library's log lines, in the app's log through its redaction: the `log` each of its classes takes. */
internal val PlatformLog = DesktopLog { level, tag, message, error ->
    val appLevel = when (level) {
        DesktopLog.Level.DEBUG -> Log.Level.DEBUG
        DesktopLog.Level.INFO -> Log.Level.INFO
        DesktopLog.Level.WARN -> Log.Level.WARN
        DesktopLog.Level.ERROR -> Log.Level.ERROR
    }
    Log.log(appLevel, tag, error) { message }
}
