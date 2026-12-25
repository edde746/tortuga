package com.edde746.tortuga.trackers

import com.edde746.tortuga.trackers.ids.AnimeListEntry
import com.edde746.tortuga.trackers.ids.FribbRow
import com.edde746.tortuga.trackers.ids.SeasonRef
import com.edde746.tortuga.trackers.ids.StremioTrackerIdResolver
import com.edde746.tortuga.trackers.ids.TraktEpisodes
import dev.edde746.trackers.TrackerException
import dev.edde746.trackers.TrackerService
import dev.edde746.trackers.TrackerService.SIMKL
import dev.edde746.trackers.TrackerService.TRAKT
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * An anime's episode while Trakt's list of the show can't be had: Sailor Moon Crystal, whose second season the datasets
 * place on TMDB's first and Trakt has as its second, as the addon does.
 */
class UnplacedEpisodeTest {
    private lateinit var f: TrackerFixture
    private var listAnswers = false

    @AfterTest
    fun close() = f.close()

    private val show = seriesMeta(SHOW, 12, season = 2)

    private suspend fun TestScope.connected(vararg services: TrackerService) {
        val mappings = InlineMappings(
            FribbRow(type = "ONA", anidb = 10141, mal = 14751, imdb = SHOW, tmdbTv = 61460, tvdb = 280318, tvdbSeason = 1, tmdbSeason = 1),
            FribbRow(
                type = "TV", anidb = 11665, mal = 31733, imdb = SHOW, tmdbTv = 61460, tvdb = 280318, tvdbSeason = 2, tmdbSeason = 1,
                tmdbEpisodeOffset = 14,
            ),
            lists = listOf(
                AnimeListEntry(10141, 280318, SeasonRef.of(1), tmdbTvId = 61460, tmdbSeason = SeasonRef.of(1)),
                AnimeListEntry(11665, 280318, SeasonRef.of(2), tmdbTvId = 61460, tmdbSeason = SeasonRef.of(1), tmdbOffset = 14),
            ),
        )
        val seasons = listOf(1 to 14, 2 to 12).joinToString(",", "[", "]") { (season, count) ->
            """{"number":$season,"episodes":[${(1..count).joinToString(",") { """{"season":$season,"number":$it}""" }}]}"""
        }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val engine = MockEngine.create {
            this.dispatcher = dispatcher
            addHandler { if (listAnswers) respond(seasons) else throw IOException("offline") }
        }
        val episodes = TraktEpisodes(HttpClient(engine) { install(HttpTimeout) }, "client-id", testScheduler.timeSource, dispatcher)
        f = TrackerFixture(this, idResolver = StremioTrackerIdResolver(mappings), traktEpisodes = episodes)
        f.metas[SHOW] = show
        for (service in services) f.connect(service)
    }

    private fun mark(episode: Int, watched: Boolean) {
        f.coordinator.marks.onMarked(WatchedMark.Video(show, "$SHOW:2:$episode", watched))
        f.drain()
    }

    private fun replay() {
        f.coordinator.replayQueuedWrites()
        f.drain()
    }

    /** What [service] was sent, with the place it was sent as. */
    private fun sent(service: TrackerService) = f.log.filter { it.service == service }
        .map { "${it.op.substringBefore(' ')} s${it.context?.season}e${it.context?.episode}" }

    @Test
    fun aMarkMadeWithoutTheListWaitsAndGoesOutWithItsRightNumber() = runTest {
        connected(TRAKT, SIMKL)
        mark(1, watched = true)
        replay()
        assertEquals(emptyList(), sent(TRAKT))
        assertEquals(1, f.queued().size, "still waiting for the list")
        assertEquals(listOf("watched s2e1"), sent(SIMKL), "Simkl counts as the addon does")

        // At once, not only after the minute a failed request holds the next one.
        listAnswers = true
        replay()
        assertEquals(listOf("watched s2e1"), sent(TRAKT))
        assertEquals(emptyList(), f.queued())
    }

    @Test
    fun theLatestMarkOfAnEpisodeCountsWhicheverOfThemWasPlaced() = runTest {
        connected(TRAKT)
        // The watch waits under its place, the undo made once the list was forgotten without one.
        listAnswers = true
        f.tracker(TRAKT).failNext("watched", TrackerException.Api(TRAKT, 503))
        mark(1, watched = true)
        listAnswers = false
        f.advance(TraktEpisodes.TTL)
        f.tracker(TRAKT).failNext("unwatched", TrackerException.Api(TRAKT, 503))
        mark(1, watched = false)
        assertEquals(2, f.queued().size)
        f.log.clear()
        listAnswers = true
        replay()
        assertEquals(listOf("unwatched s2e1"), sent(TRAKT))
        assertEquals(1, f.queued().size, "Trakt was out of reach once more")
        f.log.clear()

        // The other way round: an undo that goes through leaves nothing of the mark that waited.
        listAnswers = false
        f.advance(TraktEpisodes.TTL)
        mark(2, watched = true)
        listAnswers = true
        f.advance(TraktEpisodes.HOLD)
        mark(2, watched = false)
        assertEquals(listOf("unwatched s2e2"), sent(TRAKT))
        replay()
        assertEquals(listOf("unwatched s2e2", "unwatched s2e1"), sent(TRAKT))
        assertEquals(emptyList(), f.queued())
    }

    @Test
    fun aPlaybackStartedWithoutTheListIsRecordedWithItsRightNumber() = runTest {
        connected(TRAKT, SIMKL)
        val observer = f.observer
        observer.onVideoStarted(show, "$SHOW:2:1", at(0), playing = true, watched = false)
        f.drain()
        assertEquals(emptyList(), sent(TRAKT), "a report could record another episode")
        assertEquals(listOf("scrobble s2e1"), sent(SIMKL))
        observer.onPosition(at(950))
        f.drain()
        assertEquals(1, f.queued().count { it.startsWith("trakt ") }, "it waits, should the app end here")

        listAnswers = true
        f.advance(TraktEpisodes.HOLD)
        observer.onVideoStopped(at(990))
        f.drain()
        assertEquals(listOf("watched s2e1"), sent(TRAKT))
        assertEquals(emptyList(), f.queued())
    }

    private companion object {
        const val SHOW = "tt3124992"
    }
}
