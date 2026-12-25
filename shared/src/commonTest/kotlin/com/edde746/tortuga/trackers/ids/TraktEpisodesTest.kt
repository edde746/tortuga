package com.edde746.tortuga.trackers.ids

import com.edde746.tortuga.model.MetaItem
import com.edde746.tortuga.model.MetaItemPreview
import com.edde746.tortuga.model.SeriesInfo
import com.edde746.tortuga.model.Video
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.TestTimeSource

/** An addon's episodes found in Trakt's list of the show's seasons. */
class TraktEpisodesTest {
    private val time = TestTimeSource()
    private var requests = 0
    private var status = HttpStatusCode.OK

    /** [trakt]: each season's episode numbers; every episode is titled by its place in the show. */
    private fun TestScope.episodes(trakt: Map<Int, IntRange>, titled: Boolean = true): TraktEpisodes {
        var place = 0
        val body = trakt.entries.joinToString(",", "[", "]") { (season, numbers) ->
            val list = numbers.joinToString(",") {
                place++
                """{"season":$season,"number":$it,"title":"${if (titled) "The ${place}th Tale" else "Episode $it"}","ids":{"trakt":$place}}"""
            }
            """{"number":$season,"ids":{"trakt":1},"episodes":[$list]}"""
        }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val engine = MockEngine.create {
            this.dispatcher = dispatcher
            addHandler {
                requests++
                respond(body, status)
            }
        }
        return TraktEpisodes(HttpClient(engine) { install(HttpTimeout) }, "client-id", time, dispatcher)
    }

    private fun show(vararg seasons: Int, titled: Boolean = true): MetaItem {
        var place = 0
        val videos = seasons.withIndex().flatMap { (i, count) ->
            (1..count).map { episode ->
                place++
                Video("tt1:${i + 1}:$episode", title = if (titled) "The ${place}th tale!" else "Episode $episode", seriesInfo = SeriesInfo(i + 1, episode))
            }
        }
        return MetaItem(MetaItemPreview(id = "tt1", type = "series"), videos)
    }

    private suspend fun TraktEpisodes.at(meta: MetaItem, season: Int, episode: Int, mapped: SeriesInfo? = null) =
        place("tt1", meta, "tt1:$season:$episode", SeriesInfo(season, episode), mapped)

    @Test
    fun aSeasonTraktSplitsAlikeKeepsItsNumbers() = runTest {
        // Even where the datasets say otherwise.
        assertEquals(SeriesInfo(2, 3), episodes(mapOf(1 to 1..12, 2 to 1..13)).at(show(12, 13), 2, 3, mapped = SeriesInfo(1, 15)))
    }

    @Test
    fun aSeasonSplitOtherwiseIsMatchedByTitleThenPositionThenTheDatasets() = runTest {
        // Trakt's seasons count on, as One Piece's do.
        val trakt = mapOf(1 to 1..6, 2 to 7..10)
        assertEquals(SeriesInfo(2, 7), episodes(trakt).at(show(3, 7, 2), 2, 4))
        assertEquals(SeriesInfo(2, 7), episodes(trakt, titled = false).at(show(3, 7, titled = false), 2, 4), "as many episodes in all")
        val longer = show(3, 9, titled = false)
        assertEquals(SeriesInfo(2, 7), episodes(trakt, titled = false).at(longer, 2, 4, mapped = SeriesInfo(2, 1)))
        assertEquals(SeriesInfo(2, 4), episodes(trakt, titled = false).at(longer, 2, 4), "nothing places it: as it is")
    }

    @Test
    fun aShowsListIsAskedForOnceAndAFailureHoldsTheNextRequests() = runTest {
        val known = episodes(mapOf(1 to 1..3))
        repeat(3) { known.at(show(3), 1, it + 1) }
        assertEquals(1, requests)

        val failing = episodes(mapOf(1 to 1..3))
        status = HttpStatusCode.ServiceUnavailable
        repeat(3) { assertNull(failing.at(show(3), 1, 1)) }
        assertEquals(2, requests)
        status = HttpStatusCode.OK
        time += TraktEpisodes.HOLD
        assertEquals(SeriesInfo(1, 1), failing.at(show(3), 1, 1))
    }

    @Test
    fun aShowTraktDoesntKnowGoesByTheDatasetsNotAsAFailure() = runTest {
        status = HttpStatusCode.NotFound
        assertEquals(SeriesInfo(1, 15), episodes(emptyMap()).at(show(12, 13), 2, 3, mapped = SeriesInfo(1, 15)))
    }
}
