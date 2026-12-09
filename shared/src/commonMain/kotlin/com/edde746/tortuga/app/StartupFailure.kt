package com.edde746.tortuga.app

import com.edde746.tortuga.data.DataFault
import com.edde746.tortuga.log.Redactor

/**
 * Why the app couldn't start, as the startup failure screen shows it: the database couldn't be opened
 * ([AppBootstrap.product] on Apple platforms and desktop, the account gate's start on Android).
 *
 * @property fault what is wrong with the saved data, when that is what failed: the screen offers to reset it
 *   ([AppBootstrap.resetData]). Null for any other failure (a full disk, a file SQLite can't open), where Retry is the
 *   way out.
 * @property error the type and message of the error at the root of it (SQLite's or the driver's, which keeps its name in
 *   a minified build, where the app's own classes don't) on one line, secrets redacted.
 * @property details what Copy details puts on the clipboard for a bug report: the app's version and the error's stack
 *   trace, secrets redacted.
 */
class StartupFailure internal constructor(val fault: DataFault?, val error: String, val details: String) {
    internal companion object {
        fun of(error: Throwable, appVersion: String): StartupFailure {
            val root = generateSequence(error) { it.cause }.take(16).last()
            return StartupFailure(
                fault = DataFault.of(error),
                error = Redactor.redact("${root::class.simpleName}: ${root.message}"),
                details = "Tortuga $appVersion\n" + Redactor.redact(error.stackTraceToString()),
            )
        }
    }
}

/** The app's start failed: [failure] is what the startup failure screen shows. */
class StartupFailedException internal constructor(val failure: StartupFailure, cause: Throwable) : Exception(failure.error, cause)
