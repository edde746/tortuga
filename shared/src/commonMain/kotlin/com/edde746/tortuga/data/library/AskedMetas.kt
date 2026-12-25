package com.edde746.tortuga.data.library

import com.edde746.tortuga.model.MetaItem
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * Library titles' metas, each asked for once with [ask], one at a time, and then kept, for what follows the library and so
 * looks for them again with every change of it (a playback saves its progress every few seconds). A title no addon
 * answered for isn't asked for again before [RETRY] has passed, unless what it is asked for has changed since or
 * [answersAsOf] says that the addons may answer now.
 *
 * @param now the wall clock, in epoch milliseconds.
 */
internal class AskedMetas(private val now: () -> Long, private val ask: suspend (type: String, id: String) -> MetaItem?) {
    /** [meta] is the last answer; the last ask was at [at], for [state], or null once [answersAsOf] changed since. */
    private class Asked(val meta: MetaItem?, var state: Any?, val at: Long)

    private val asked = HashMap<String, Asked>()
    private val asking = Mutex()
    private var answers: Any? = null

    /**
     * The meta of [type]/[id], wanted for [state]; null when no addon has answered. One kept that no longer [serves] is
     * asked for again as one that failed is, and is the answer until a newer one comes.
     */
    suspend fun meta(type: String, id: String, state: Any, serves: (MetaItem) -> Boolean = { true }): MetaItem? = asking.withLock {
        val last = asked[id]
        if (last != null) {
            if (last.meta != null && serves(last.meta)) return last.meta
            // A negative age: the clock was set back.
            if (last.state == state && now() - last.at in 0 until RETRY.inWholeMilliseconds) return last.meta
        }
        val meta = ask(type, id) ?: last?.meta
        asked[id] = Asked(meta, state, now())
        meta
    }

    /**
     * The addons answer as of [answers], such as the network and the addons installed: with another value than the last
     * one, the titles without an answer that serves are asked for again when they are wanted next.
     */
    suspend fun answersAsOf(answers: Any?) {
        asking.withLock {
            if (answers != this.answers) asked.values.forEach { it.state = null }
            this.answers = answers
        }
    }

    companion object {
        /** How long a title no addon answered for is left alone. */
        val RETRY: Duration = 10.minutes
    }
}
