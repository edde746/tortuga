package com.edde746.tortuga.trackers.catalog

import com.edde746.tortuga.data.tracker.SimklCache
import dev.edde746.trackers.TrackerApiClient
import dev.edde746.trackers.catalog.CatalogType
import dev.edde746.trackers.catalog.TrackerCatalog
import dev.edde746.trackers.catalog.TrackerCatalogPage
import dev.edde746.trackers.catalog.TrackerCatalogSource
import dev.edde746.trackers.catalog.TrackerWatchlist
import dev.edde746.trackers.catalog.WatchlistOutcome
import dev.edde746.trackers.catalog.WatchlistTarget
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * [source], Simkl's plan-to-watch lists, read the way Simkl asks for (api.simkl.org/guides/sync): `/sync/activities`
 * first, and a list only when none is kept or a title was put on it, taken off it or removed since the kept one was
 * read. Simkl sends a list whole each time and suspends apps that fetch without that check. The lists are kept in
 * [cache] for [profileId]'s sign-in of [connectedAt], so an app start reads none that hasn't changed; a write made
 * here drops them.
 */
internal class SimklLists(
    private val source: TrackerCatalogSource,
    private val client: TrackerApiClient,
    private val cache: SimklCache,
    private val profileId: String,
    private val connectedAt: Long,
    private val timeSource: TimeSource.WithComparableMarks,
) : TrackerCatalogSource by source, TrackerWatchlist {
    private val watchlist = source as TrackerWatchlist

    /** One list at a time, so the rows loading together ask for the activities once. */
    private val reading = Mutex()
    private var asked: Pair<JsonObject, ComparableTimeMark>? = null

    override suspend fun page(catalog: TrackerCatalog, cursor: String?): TrackerCatalogPage = reading.withLock {
        // Before the list, as a change made while the list is on its way must show as one next time.
        val activity = activity(catalog.type)
        // The type picks the titles: a collection's sources can name one id with either.
        val list = "${catalog.id} ${catalog.type?.stremioType}"
        cache.list(profileId, list, activity)?.let { return@withLock TrackerCatalogPage(it, next = null) }
        source.page(catalog, cursor).also { cache.keepList(profileId, connectedAt, list, activity, it.items) }
    }

    override suspend fun addToWatchlist(target: WatchlistTarget) = writing { watchlist.addToWatchlist(target) }

    override suspend fun removeFromWatchlist(target: WatchlistTarget) = writing { watchlist.removeFromWatchlist(target) }

    private suspend fun writing(write: suspend () -> WatchlistOutcome): WatchlistOutcome {
        // Whatever comes of the write: a failed one may have reached Simkl.
        asked = null
        cache.dropLists(profileId)
        return write()
    }

    /** When titles last came to or left the lists a row of [type] is read from; anime films are filed under anime. */
    private suspend fun activity(type: CatalogType?): String {
        val times = asked?.takeIf { (_, at) -> at.elapsedNow() < ASKED_TOGETHER }?.first ?: ask()
        return listOf(if (type == CatalogType.MOVIE) "movies" else "tv_shows", "anime").joinToString(" ") { kind ->
            val lists = times[kind] as? JsonObject
            CHANGES.joinToString(" ") { (lists?.get(it) as? JsonPrimitive)?.contentOrNull ?: "-" }
        }
    }

    private suspend fun ask(): JsonObject {
        val at = timeSource.markNow()
        val times = client.get("/sync/activities").json as? JsonObject ?: JsonObject(emptyMap())
        asked = times to at
        return times
    }

    private companion object {
        /** The rows that load together share one answer. */
        val ASKED_TOGETHER = 30.seconds

        /** A title moved to or from plan-to-watch, or out of the library. */
        val CHANGES = listOf("plantowatch", "removed_from_list")
    }
}
