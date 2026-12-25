package com.edde746.tortuga.trackers.ids

import com.edde746.tortuga.log.Log
import com.edde746.tortuga.model.MetaItem
import com.edde746.tortuga.model.SeriesInfo
import com.edde746.tortuga.net.readText
import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Where an anime's episode is on Trakt, whose seasons are TMDB's, as MDBList's are: they can be split, joined or numbered
 * differently from the addon's (One Piece counts on from season to season). Read from Trakt's own list of the show's
 * seasons, which needs the app's [clientId] and no account. A show's list is kept for [TTL], the [CAPACITY] most recently
 * used; after a request that failed none goes out for [HOLD]. Main-thread confined, as the coordinators that ask.
 */
internal class TraktEpisodes(
    private val http: HttpClient,
    private val clientId: String,
    private val timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
    private val parseDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private class Show(val seasons: Map<Int, List<TraktEpisode>>, val at: ComparableTimeMark)

    /** Least recently used first. */
    private val shows = LinkedHashMap<String, Show>()
    private var failedAt: ComparableTimeMark? = null
    private var matcher: Matcher? = null

    /**
     * Trakt's number of [videoId], an episode of the show [imdb]. [own]: its place as the addon or the datasets number it;
     * [mapped]: its place on TMDB by the datasets, counted from 1 in each season. In turn: [own] where Trakt has the
     * addon's season with as many episodes; the one episode of the same title; the same position in the whole show where
     * both have as many episodes; [mapped]; else [own]. Of a show Trakt doesn't know: [mapped], else [own]. Null when
     * Trakt's list can't be had: the datasets' place alone is often not how Trakt splits the show.
     */
    suspend fun place(imdb: String, meta: MetaItem?, videoId: String, own: SeriesInfo, mapped: SeriesInfo?): SeriesInfo? {
        val seasons = seasons(imdb) ?: return null
        if (seasons.isEmpty()) return mapped ?: own
        val current = matcher?.takeIf { it.meta === meta && it.seasons === seasons } ?: Matcher(meta, seasons).also { matcher = it }
        return current.place(videoId, own, mapped)
    }

    /** Whether Trakt's list of the show [imdb] is at hand, asking for it where it isn't yet. */
    suspend fun has(imdb: String): Boolean = seasons(imdb) != null

    /** Lets the next request out at once: what made the last one fail may be over (the network is back). */
    fun retry() {
        failedAt = null
    }

    /** The regular episodes of [meta] against Trakt's [seasons]; made once for a season or show marked whole. */
    private class Matcher(val meta: MetaItem?, val seasons: Map<Int, List<TraktEpisode>>) {
        private val regular = meta?.videos.orEmpty().filter { it.seriesInfo?.season != 0 }
        private val ownTitles = regular.mapNotNull { titleKey(it.title) }.groupingBy { it }.eachCount()
        private val traktTitles = seasons.values.flatten().filter { it.season > 0 }.groupBy { titleKey(it.title.orEmpty()) }
        private val byPosition: Map<SeriesInfo, TraktEpisode> = run {
            val order = compareBy<SeriesInfo>({ it.season }, { it.episode })
            val own = regular.mapNotNull { it.seriesInfo }.distinct().sortedWith(order)
            val trakt = seasons.keys.filter { it > 0 }.sorted().flatMap { seasons.getValue(it) }
            if (own.size == trakt.size) own.zip(trakt).toMap() else emptyMap()
        }

        fun place(videoId: String, own: SeriesInfo, mapped: SeriesInfo?): SeriesInfo {
            val video = meta?.video(videoId)
            // An anime addon's list holds the entry's episodes alone, by numbers of its own.
            val numbered = video?.seriesInfo == own
            val season = seasons[own.season].orEmpty()
            if (numbered && season.size == meta.episodesPerSeason[own.season] && season.any { it.number == own.episode }) return own
            val title = video?.title?.let(::titleKey)
            if (title != null && ownTitles[title] == 1) traktTitles[title]?.singleOrNull()?.let { return it.place }
            if (numbered) byPosition[own]?.let { return it.place }
            if (mapped != null) onSeason(mapped)?.let { return it.place }
            return own
        }

        /** [mapped] by its number, or by its position in a season that counts on from the one before. */
        private fun onSeason(mapped: SeriesInfo): TraktEpisode? {
            val season = seasons[mapped.season].orEmpty()
            season.firstOrNull { it.number == mapped.episode }?.let { return it }
            return if ((season.firstOrNull()?.number ?: 1) > 1) season.getOrNull(mapped.episode - 1) else null
        }
    }

    /** The show's seasons by number, each in its episodes' order; empty for a show Trakt doesn't know, null when not had. */
    private suspend fun seasons(imdb: String): Map<Int, List<TraktEpisode>>? {
        shows.remove(imdb)?.takeIf { it.at.elapsedNow() < TTL }?.let {
            shows[imdb] = it
            return it.seasons
        }
        if (failedAt?.let { it.elapsedNow() < HOLD } == true) return null
        val seasons = try {
            fetch(imdb)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, e) { "trakt's seasons of $imdb not read" }
            failedAt = timeSource.markNow()
            return null
        }
        shows[imdb] = Show(seasons, timeSource.markNow())
        while (shows.size > CAPACITY) shows.remove(shows.keys.first())
        return seasons
    }

    private suspend fun fetch(imdb: String): Map<Int, List<TraktEpisode>> =
        http.prepareGet("https://api.trakt.tv/shows/$imdb/seasons?extended=episodes") {
            header("trakt-api-version", "2")
            header("trakt-api-key", clientId)
            timeout { requestTimeoutMillis = REQUEST_TIMEOUT.inWholeMilliseconds }
        }.execute { response ->
            if (response.status == HttpStatusCode.NotFound) return@execute emptyMap()
            check(response.status == HttpStatusCode.OK) { "HTTP ${response.status.value}" }
            val text = checkNotNull(response.readText(MAX_BYTES)) { "more than $MAX_BYTES bytes" }
            withContext(parseDispatcher) {
                json.decodeFromString(ListSerializer(TraktSeason.serializer()), text)
                    .associate { season -> season.number to season.episodes.sortedBy { it.number } }
            }
        }

    @Serializable
    private class TraktSeason(val number: Int, val episodes: List<TraktEpisode> = emptyList())

    @Serializable
    private class TraktEpisode(val season: Int, val number: Int, val title: String? = null) {
        val place: SeriesInfo get() = SeriesInfo(season, number)
    }

    companion object {
        val TTL: Duration = 12.hours
        val HOLD: Duration = 1.minutes
        val REQUEST_TIMEOUT: Duration = 5.seconds
        const val CAPACITY = 50

        /** The longest list, One Piece's, is about 0.3 MB. */
        private const val MAX_BYTES = 8L * 1024 * 1024
        private const val TAG = "TrackerIds"
        private val json = Json { ignoreUnknownKeys = true }
        private val NUMBER_ONLY = Regex("(?:episode|ep)?[0-9]+")

        /** [title] by its letters and digits; null for one that says nothing but a number. */
        private fun titleKey(title: String): String? =
            title.lowercase().filter { it.isLetterOrDigit() }.takeUnless { it.isEmpty() || NUMBER_ONLY.matches(it) }
    }
}
