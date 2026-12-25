package com.edde746.tortuga.log

import dev.edde746.mpv.engine.EngineLog
import dev.edde746.mpv.engine.EngineLogger
import dev.edde746.mpv.engine.MpvRedactor

/** The mpv engine's lines into [Log]: every engine's, the shared state machine's and the platforms' own. */
object AppEngineLogger : EngineLogger {
    override fun log(level: EngineLogger.Level, tag: String, message: String, error: Throwable?) {
        val logLevel = when (level) {
            EngineLogger.Level.DEBUG -> Log.Level.DEBUG
            EngineLogger.Level.INFO -> Log.Level.INFO
            EngineLogger.Level.WARN -> Log.Level.WARN
            EngineLogger.Level.ERROR -> Log.Level.ERROR
        }
        Log.log(logLevel, tag, error) { message }
    }
}

/**
 * The log every engine takes ([EngineLog]): its lines go to [AppEngineLogger], the text it keeps from mpv (log lines,
 * error strings, URLs) redacted by the engine's own redactor, which knows the credential headers mpv logs with a stream
 * (`Cookie`, `Authorization`), then by the app's [Redactor].
 */
val appEngineLog: EngineLog = EngineLog(AppEngineLogger) { Redactor.redact(MpvRedactor.DEFAULT.redact(it)) }
