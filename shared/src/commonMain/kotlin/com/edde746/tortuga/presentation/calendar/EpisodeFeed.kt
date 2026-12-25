package com.edde746.tortuga.presentation.calendar

import com.edde746.tortuga.addons.AddonAggregator
import com.edde746.tortuga.addons.AddonError
import com.edde746.tortuga.addons.AggrRequest
import com.edde746.tortuga.addons.ContentKind
import com.edde746.tortuga.addons.Loadable
import com.edde746.tortuga.addons.PlannedRequest
import com.edde746.tortuga.data.library.LibraryItem
import com.edde746.tortuga.model.Descriptor
import com.edde746.tortuga.model.MetaItem
import com.edde746.tortuga.model.ResourceRequest
import com.edde746.tortuga.net.asTimeSource
import com.edde746.tortuga.net.delayWhileLeft
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * What the installed addons answer for the profile's library titles by id, as stremio-core asks: the calendar's
 * episodes ([com.edde746.tortuga.model.Extras.CALENDAR_VIDEOS_IDS], `models/calendar.rs`) or the newest episodes for the
 * new-episode badges ([com.edde746.tortuga.model.Extras.LAST_VIDEOS_IDS], `models/ctx/update_notifications.rs`), for
 * the [LIMIT] most recently changed library items it [follows] ([AggrRequest.CatalogsFiltered]), or for up to [parts]
 * times as many, in as many requests.
 *
 * It asks only while something collects [state] and the app is in the foreground: at once, then every [REFRESH]
 * (stremio-core's interval for the last videos), and again as soon as the request changes (a series added or removed, an
 * addon installed or removed). The answers outlive their collectors for [REFRESH], so a screen opened again asks
 * nothing; an addon whose new answer is on its way or fails keeps its last one, of the titles still asked for
 * ([known]). What failed is no answer: it is asked again, alone, as the device is [online] again, as the app returns or a
 * screen opens, and after [RETRY], twice as long each time it fails again, up to [RETRY_AT_MOST]. Nothing runs in the
 * background.
 *
 * @param library the profile's library, most recently changed first.
 * @param timeSource counts the answers' age, the time the device sleeps included ([asTimeSource]).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class EpisodeFeed internal constructor(
    private val extraName: String,
    private val follows: (LibraryItem) -> Boolean,
    library: Flow<List<LibraryItem>>,
    addons: Flow<List<Descriptor>>,
    foreground: Flow<Boolean>,
    private val aggregator: AddonAggregator,
    scope: CoroutineScope,
    private val timeSource: TimeSource,
    private val online: Flow<Boolean> = MutableStateFlow(true),
    private val parts: Int = 1,
) {
    /** The answers to [plan] of [at], and why the requests that [failed] did: their metas are the answers before. */
    private class Answers(
        val plan: List<PlannedRequest>,
        val at: TimeMark,
        val metas: Map<ResourceRequest, List<MetaItem>>,
        val failed: Map<ResourceRequest, AddonError>,
    ) {
        /** How long they hold still; none from after now (the clock was set back). */
        fun left(): Duration = at.elapsedNow().let { age -> if (age.isNegative()) Duration.ZERO else REFRESH - age }

        fun state(loading: Boolean) = EpisodeFeedState(
            plan.flatMap { metas[it.request].orEmpty() },
            asked = true,
            loading = loading,
            failed = if (loading) null else failed.entries.firstOrNull { it.key !in metas }?.value,
        )
    }

    /** The last answers; read and written only by [state]'s one upstream collector. */
    private var last: Answers? = null

    val state: SharedFlow<EpisodeFeedState> = combine(library, addons) { items, installed ->
        AggrRequest.CatalogsFiltered(extraName, items.filter(follows).map { it.id to it.type }, LIMIT, parts).plan(installed)
    }
        .distinctUntilChanged()
        .combine(foreground) { plan, shown -> plan.takeIf { shown } }
        .flatMapLatest { plan -> if (plan == null) emptyFlow() else answers(plan) }
        .distinctUntilChanged()
        .shareIn(scope, SharingStarted.WhileSubscribed(), replay = 1)

    private fun answers(plan: List<PlannedRequest>): Flow<EpisodeFeedState> = flow {
        if (plan.isEmpty()) {
            emit(EpisodeFeedState(emptyList(), asked = false, loading = false))
            return@flow
        }
        var failures = 0
        while (true) {
            val kept = last?.takeIf { it.plan == plan }
            if (kept != null) {
                emit(kept.state(loading = false))
                if (kept.failed.isEmpty()) delayWhileLeft(kept::left) else if (failures > 0) awaitRetry(failures)
            }
            // While the other answers hold, only what failed is asked again.
            val holding = kept?.takeIf { it.failed.isNotEmpty() && it.left().isPositive() }
            val asked = if (holding != null) plan.filter { it.request in holding.failed } else plan
            val previous = known(plan)
            var answers = Answers(plan, holding?.at ?: timeSource.markNow(), emptyMap(), emptyMap())
            aggregator.load(asked, ContentKind.METAS_DETAILED).collect { states ->
                val metas = states.mapNotNull { answer ->
                    val content = (answer.state as? Loadable.Ready)?.content ?: previous[answer.request]
                    content?.let { answer.request to it }
                }
                val failed = states.mapNotNull { answer ->
                    (answer.state as? Loadable.Error)?.error?.takeIf { it != AddonError.EmptyContent }?.let { answer.request to it }
                }
                answers = Answers(plan, holding?.at ?: timeSource.markNow(), holding?.metas.orEmpty() + metas, failed.toMap())
                emit(answers.state(loading = states.any { it.state == Loadable.Loading }))
            }
            last = answers
            failures = if (answers.failed.isEmpty()) 0 else failures + 1
        }
    }

    /**
     * What the last answers hold for [plan]'s requests: the request's own answer, else, a title having come or gone since
     * (all of a catalog's go into one request), what the catalog answered of the titles asked for now.
     */
    private fun known(plan: List<PlannedRequest>): Map<ResourceRequest, List<MetaItem>> {
        val last = last ?: return emptyMap()
        if (last.plan == plan) return last.metas
        fun ResourceRequest.catalog() = copy(path = path.copy(extra = emptyList()))
        val byCatalog = HashMap<ResourceRequest, HashMap<String, MetaItem>>()
        for ((request, metas) in last.metas) {
            val ofCatalog = byCatalog.getOrPut(request.catalog()) { HashMap() }
            metas.forEach { ofCatalog.getOrPut(it.id) { it } }
        }
        return plan.mapNotNull { (_, request) ->
            val metas = last.metas[request] ?: request.path.extra.first { it.name == extraName }.value.split(',')
                .mapNotNull { byCatalog[request.catalog()]?.get(it) }.ifEmpty { return@mapNotNull null }
            request to metas
        }.toMap()
    }

    /** Waits until what failed, [failures] times in a row now, is worth another try: the device back online, or a while. */
    private suspend fun awaitRetry(failures: Int) {
        val wait = minOf(RETRY * (1 shl minOf(failures - 1, 10)), RETRY_AT_MOST)
        withTimeoutOrNull(wait) { online.dropWhile { it }.first { it } }
    }

    companion object {
        /** stremio-core's `CALENDAR_ITEMS_COUNT` and `NOTIFICATION_ITEMS_COUNT`. */
        const val LIMIT = 100

        /** stremio-core's `REQUEST_LAST_VIDEOS_EVERY`. */
        val REFRESH: Duration = 6.hours

        /** The first wait before what failed is asked again, and the longest. */
        val RETRY: Duration = 30.seconds
        val RETRY_AT_MOST: Duration = 1.hours
    }
}

/**
 * @param metas every answer's metas, in the installed order of the addons that sent them.
 * @param asked an addon was asked: false when no installed addon takes the extra for the library's titles, or the
 *   library has none it follows.
 * @param loading an addon has still to answer.
 * @param failed why an addon that never answered didn't, once none has still to: [metas] may lack episodes.
 */
data class EpisodeFeedState(val metas: List<MetaItem>, val asked: Boolean, val loading: Boolean, val failed: AddonError? = null)
