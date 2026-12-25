package com.edde746.tortuga.presentation.settings

import com.edde746.tortuga.log.Log
import com.edde746.tortuga.strings.T
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException

/**
 * Runs the user's change [write] (a setting, a mark, the library) in this scope. One that fails (a database error, a
 * full disk) is logged, [notice] says the change wasn't saved, and [failed] puts back the stored value where the page
 * showed the change ahead of it: without them the page would go back to the stored value with no word why, or keep
 * showing what wasn't stored.
 */
internal fun CoroutineScope.save(notice: (String) -> Unit, failed: suspend () -> Unit = {}, write: suspend () -> Unit): Job = launch {
    try {
        write()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e(TAG, e) { "a change wasn't saved (${e::class.simpleName})" }
        notice(T.settings.saveFailed)
        failed()
    }
}

private const val TAG = "changes"
