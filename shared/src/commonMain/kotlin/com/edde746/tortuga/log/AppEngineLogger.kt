package com.edde746.tortuga.log

import com.edde746.mpv.engine.EngineLogger

/**
 * The mpv engine's lines into [Log], the text it keeps from mpv redacted by [Redactor]: every engine's, the shared state
 * machine's and the platforms' own. The app graph installs it (`EngineLog.logger`) as it is built, before any engine.
 */
internal object AppEngineLogger : EngineLogger {
    override fun log(level: EngineLogger.Level, tag: String, error: Throwable?, message: () -> String) {
        val logLevel = when (level) {
            EngineLogger.Level.DEBUG -> Log.Level.DEBUG
            EngineLogger.Level.INFO -> Log.Level.INFO
            EngineLogger.Level.WARN -> Log.Level.WARN
            EngineLogger.Level.ERROR -> Log.Level.ERROR
        }
        Log.log(logLevel, tag, error, message)
    }

    override fun redact(text: String): String = Redactor.redact(text)
}
