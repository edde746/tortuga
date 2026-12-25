package com.edde746.tortuga.trackers

import com.edde746.tortuga.model.MetaItem
import com.edde746.tortuga.model.MetaItemPreview
import com.edde746.tortuga.model.SeriesInfo
import com.edde746.tortuga.model.Video
import com.edde746.tortuga.trackers.ids.AnimeListEntry
import com.edde746.tortuga.trackers.ids.AnimeListsIndex
import com.edde746.tortuga.trackers.ids.AnimeMappingSource
import com.edde746.tortuga.trackers.ids.FixtureMappings
import com.edde746.tortuga.trackers.ids.FribbIndex
import com.edde746.tortuga.trackers.ids.FribbRow
import com.edde746.tortuga.trackers.ids.StremioTrackerIdResolver
import dev.edde746.trackers.TrackerService.MYANIMELIST
import dev.edde746.trackers.mal.MalProvider
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.parseQueryString
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * A season or show unmarked in Detail, as MyAnimeList's list gets it: through the
 * coordinator, the id resolver on the dataset excerpts (`fixtures/trackers/`) and MyAnimeList's client, to a fake of
 * the user's list. An entry spanning several seasons keeps the progress before the season unmarked, an entry that is
 * the season goes back to 0, and an entry the mappings can't number is left as it is. A mark whose entry can't be
 * read is queued, never written blind or counted done.
 */
class AnimeListUnmarkTest {
    private val fixtures = mutableListOf<TrackerFixture>()

    @AfterTest
    fun close() = fixtures.forEach { it.close() }

    /** Hunter x Hunter (2011) on Cinemeta: one list entry of 148 episodes over three seasons. */
    private val hunterXHunter = show("tt2098220", 58, 78, 12)

    /** My Hero Academia on Cinemeta: a list entry per season. */
    private val heroAcademia = show("tt5626028", 13, 25, 25)

    private suspend fun TestScope.connected(list: MalList, mappings: AnimeMappingSource = FixtureMappings()): TrackerFixture {
        val f = TrackerFixture(
            this,
            services = emptyList(),
            realProviders = listOf(MalProvider(trackerSetup(list.client), "client-id")),
            idResolver = StremioTrackerIdResolver(mappings),
        ).also { fixtures += it }
        list.now = f.clock::now
        f.connect(MYANIMELIST)
        return f
    }

    private fun TrackerFixture.unmark(meta: MetaItem, season: Int) {
        coordinator.marks.onMarked(WatchedMark.Season(meta, season, watched = false))
        drain()
    }

    @Test
    fun anEntrySpanningSeveralSeasonsKeepsTheProgressBeforeTheSeasonUnmarked() = runTest {
        val list = MalList(this, mutableMapOf(HUNTER_X_HUNTER to 100))
        val f = connected(list)
        // Season 3 is the entry's episodes 137-148, which it hasn't reached: nothing to undo.
        f.unmark(hunterXHunter, 3)
        assertEquals(emptyList(), list.writes)
        // Season 2 is 59-136: season 1's 58 stay.
        f.unmark(hunterXHunter, 2)
        assertEquals(listOf("$HUNTER_X_HUNTER=58"), list.writes)
    }

    @Test
    fun anEntryWithoutSeasonMappingIsNumberedByTheMetasEarlierSeasons() = runTest {
        // Without Anime-Lists, Fribb's row (no season) is all there is: the meta counts season 1's episodes.
        val list = MalList(this, mutableMapOf(HUNTER_X_HUNTER to 100))
        val f = connected(list, FixtureMappings().apply { animeListsAvailable = false })
        f.unmark(hunterXHunter, 2)
        assertEquals(listOf("$HUNTER_X_HUNTER=58"), list.writes)
    }

    @Test
    fun anEntryThatIsTheSeasonGoesBackToZeroAndNoOtherEntryMoves() = runTest {
        val list = MalList(this, mutableMapOf(HERO_ACADEMIA_1 to 13, HERO_ACADEMIA_2 to 10, HERO_ACADEMIA_3 to 3))
        val f = connected(list)
        f.unmark(heroAcademia, 2)
        assertEquals(listOf("$HERO_ACADEMIA_2=0"), list.writes)
    }

    @Test
    fun anEntryTheMappingsCanNotNumberIsLeftAsItIs() = runTest {
        // Two entries Fribb maps to one IMDb title and neither to a season: which part of an entry a season is, is unknown.
        val mappings = InlineMappings(
            FribbRow(type = "TV", anidb = 90001, anilist = 90001, imdb = "tt9000001", mal = 90001, tmdbTv = 900001, tvdb = 900001),
            FribbRow(type = "TV", anidb = 90002, anilist = 90002, imdb = "tt9000001", mal = 90002, tmdbTv = 900001, tvdb = 900001),
        )
        val twoEntries = show("tt9000001", 12, 12)
        val list = MalList(this, mutableMapOf(90001 to 20, 90002 to 5))
        val f = connected(list, mappings)
        f.unmark(twoEntries, 2)
        assertEquals(emptyList(), list.writes)

        // The whole show unmarked covers every episode it has on the entry, wherever they lie.
        f.coordinator.marks.onMarked(WatchedMark.Title(twoEntries.id, twoEntries.type, twoEntries, watched = false))
        f.drain()
        assertEquals(listOf("90001=0"), list.writes)
    }

    @Test
    fun aQueuedSeasonUnmarkIsReplayedFromTheSameEpisode() = runTest {
        val list = MalList(this, mutableMapOf(HUNTER_X_HUNTER to 100))
        val f = connected(list)
        list.failNextWrite = true
        f.unmark(hunterXHunter, 2)
        assertEquals(1, f.queued().size)
        f.coordinator.replayQueuedWrites()
        f.drain()
        assertEquals(listOf("$HUNTER_X_HUNTER=58"), list.writes)
        assertEquals(emptyList(), f.queued())
    }

    @Test
    fun aSeasonUnmarkWhoseTokenTheSecretStoreCanNotReadIsQueuedNotDropped() = runTest {
        val list = MalList(this, mutableMapOf(HUNTER_X_HUNTER to 100))
        val f = connected(list)
        f.store.failReads = true
        f.unmark(hunterXHunter, 2)
        assertEquals(1, f.queued().size)

        f.store.failReads = false
        f.coordinator.replayQueuedWrites()
        f.drain()
        assertEquals(listOf("$HUNTER_X_HUNTER=58"), list.writes)
        assertEquals(emptyList(), f.queued())
    }

    @Test
    fun aSeasonUnmarkDuringARateLimitIsQueuedAndWaitsTheLimitOut() = runTest {
        val list = MalList(this, mutableMapOf(HUNTER_X_HUNTER to 100))
        val f = connected(list)
        list.failNextRead = { Answer(429, headers = mapOf("Retry-After" to "30")) }
        f.unmark(hunterXHunter, 2)
        assertEquals(emptyList(), list.writes)
        assertEquals(listOf("mal mal|series|$HUNTER_X_HUNTER watched=false attempts=0"), f.queued())

        // Within the 30 s MyAnimeList asked for, a replay sends nothing.
        val asked = list.requests
        f.coordinator.replayQueuedWrites()
        f.drain()
        assertEquals(asked, list.requests)

        f.advance(30.seconds)
        f.coordinator.replayQueuedWrites()
        f.drain()
        assertEquals(listOf("$HUNTER_X_HUNTER=58"), list.writes)
        assertEquals(emptyList(), f.queued())
    }

    @Test
    fun aSeasonUnmarkWhoseEntryAnswersAServerErrorOrNothingIsQueued() = runTest {
        val failures = listOf<() -> Answer>({ Answer(503) }, { throw IOException("connection reset") })
        for (failure in failures) {
            val list = MalList(this, mutableMapOf(HUNTER_X_HUNTER to 100))
            val f = connected(list)
            list.failNextRead = failure
            f.unmark(hunterXHunter, 2)
            assertEquals(emptyList(), list.writes)
            // Neither says anything about the write: it keeps its attempts.
            assertEquals(listOf("mal mal|series|$HUNTER_X_HUNTER watched=false attempts=0"), f.queued())

            f.coordinator.replayQueuedWrites()
            f.drain()
            assertEquals(listOf("$HUNTER_X_HUNTER=58"), list.writes)
            assertEquals(emptyList(), f.queued())
        }
    }

    /** A series started over while the service is out of reach, then watched: the entry goes back first, then forward. */
    @Test
    fun aSetBackThatWaitsGoesOutBeforeTheEpisodeWatchedAfterIt() = runTest {
        for (episodeFailsToo in listOf(false, true)) {
            val list = MalList(this, mutableMapOf(HUNTER_X_HUNTER to 100))
            val f = connected(list)
            list.failNextRead = { throw IOException("offline") }
            f.coordinator.marks.onMarked(WatchedMark.Title(hunterXHunter.id, "series", hunterXHunter, watched = false))
            f.drain()
            if (episodeFailsToo) list.failNextRead = { throw IOException("offline") }
            f.coordinator.marks.onMarked(WatchedMark.Video(hunterXHunter, "tt2098220:1:1", watched = true))
            f.drain()
            f.coordinator.replayQueuedWrites()
            f.drain()
            assertEquals(listOf("$HUNTER_X_HUNTER=0", "$HUNTER_X_HUNTER=1"), list.writes)
            assertEquals(emptyList(), f.queued())
        }
    }

    /**
     * Two seasons of one entry unmarked, the first while the service is out of reach, the second then too or not: the
     * entry ends where both sent at once would leave it.
     */
    @Test
    fun aSetBackThatWaitsIsNotReplacedByOneThatTakesTheEntryLessFarBack() = runTest {
        for (secondFailsToo in listOf(false, true)) {
            val list = MalList(this, mutableMapOf(HUNTER_X_HUNTER to 100))
            val f = connected(list)
            list.failNextRead = { throw IOException("offline") }
            f.unmark(hunterXHunter, 1)
            if (secondFailsToo) list.failNextRead = { throw IOException("offline") }
            f.unmark(hunterXHunter, 2)
            f.coordinator.replayQueuedWrites()
            f.drain()
            assertEquals(listOf("$HUNTER_X_HUNTER=0"), list.writes)
            assertEquals(emptyList(), f.queued())
        }
    }

    @Test
    fun anEpisodeMarkedOnACompletedEntryThatCanNotBeReadIsReplayedAsARewatch() = runTest {
        val list = MalList(this, mutableMapOf(HERO_ACADEMIA_2 to 25), completed = setOf(HERO_ACADEMIA_2))
        val f = connected(list)
        list.failNextRead = { Answer(503) }
        f.coordinator.marks.onMarked(WatchedMark.Video(heroAcademia, "tt5626028:2:3", watched = true))
        f.drain()
        // Written blind it would be "watching", taking the show off the completed list.
        assertEquals(emptyList(), list.writes)
        assertEquals(1, f.queued().size)

        f.coordinator.replayQueuedWrites()
        f.drain()
        assertEquals(listOf("$HERO_ACADEMIA_2=3 rewatching"), list.writes)
        assertEquals(emptyList(), f.queued())
    }

    /** A score changes the entry too, but it is this device's, given beside the mark: before it or after it. */
    @Test
    fun aScoreGivenWhileAMarkWaitsDoesNotOutdateIt() = runTest {
        for (scoreFirst in listOf(true, false)) {
            val list = MalList(this, mutableMapOf(HUNTER_X_HUNTER to 148), completed = setOf(HUNTER_X_HUNTER))
            val f = connected(list)
            if (scoreFirst) {
                list.failNextRead = { Answer(503) }
                f.coordinator.rate(hunterXHunter, 8)
                f.drain()
            }
            list.failNextRead = { Answer(503) }
            f.coordinator.marks.onMarked(WatchedMark.Video(hunterXHunter, "tt2098220:1:3", watched = true))
            f.drain()
            if (!scoreFirst) f.coordinator.rate(hunterXHunter, 8)
            f.coordinator.replayQueuedWrites()
            f.drain()
            assertEquals(listOf("$HUNTER_X_HUNTER=3 rewatching", "$HUNTER_X_HUNTER score=8"), list.writes, "score first: $scoreFirst")
            assertEquals(emptyList(), f.queued())
        }
    }

    /** An episode watched, or a film unmarked, out of reach of the service, and the title finished on another device since. */
    @Test
    fun aLateMarkLeavesATitleFinishedSinceAsItIs() = runTest {
        val film = movieMeta("tt5311514")
        val marks = listOf(
            HUNTER_X_HUNTER to WatchedMark.Video(hunterXHunter, "tt2098220:1:3", watched = true),
            YOUR_NAME to WatchedMark.Title(film.id, film.type, film, watched = false),
        )
        for ((entry, mark) in marks) {
            for (finishedSince in listOf(true, false)) {
                val list = MalList(this, mutableMapOf(HUNTER_X_HUNTER to 148, YOUR_NAME to 1), completed = setOf(HUNTER_X_HUNTER, YOUR_NAME))
                val f = connected(list)
                list.changedAt = f.clock.now()
                f.advance(10.seconds)
                list.failNextRead = { Answer(503) }
                f.coordinator.marks.onMarked(mark)
                f.drain()
                assertEquals(1, f.queued().size)
                if (finishedSince) list.changedAt = f.clock.now()
                f.coordinator.replayQueuedWrites()
                f.drain()
                val written = if (entry == YOUR_NAME) "$entry=0" else "$entry=3 rewatching"
                assertEquals(if (finishedSince) emptyList() else listOf(written), list.writes)
                assertEquals(emptyList(), f.queued())
            }
        }
    }

    private fun show(id: String, vararg episodesPerSeason: Int) = MetaItem(
        MetaItemPreview(id = id, type = "series", name = "A show"),
        videos = episodesPerSeason.withIndex().flatMap { (index, count) ->
            (1..count).map { episode -> Video(id = "$id:${index + 1}:$episode", seriesInfo = SeriesInfo(index + 1, episode)) }
        },
    )

    private companion object {
        /** MyAnimeList ids of the fixtures' entries. */
        const val HUNTER_X_HUNTER = 11061
        const val HERO_ACADEMIA_1 = 31964
        const val HERO_ACADEMIA_2 = 33486
        const val HERO_ACADEMIA_3 = 36456
        const val YOUR_NAME = 32281
    }
}

/**
 * The user's MyAnimeList list as its API answers it (`GET /anime/{id}?fields=…`, `PUT /anime/{id}/my_list_status`):
 * [progress] per entry on it, the [completed] entries answering as completed, each write it took in [writes] as
 * `id=episodes` (` rewatching` added for a rewatch's) or `id score=n`. An entry last changed at [changedAt], which each
 * write moves to [now]. [failNextRead] answers the next read in the entry's place, or throws for a transport failure;
 * [failNextWrite] answers the next write 503.
 */
private class MalList(scope: TestScope, private val progress: MutableMap<Int, Int>, private val completed: Set<Int> = emptySet()) {
    val writes = mutableListOf<String>()
    var failNextRead: (() -> Answer)? = null
    var failNextWrite = false
    var now: () -> Instant? = { null }
    var changedAt: Instant? = null

    /** How many requests the list was sent. */
    var requests = 0
        private set

    val client = HttpClient(
        MockEngine(
            MockEngineConfig().apply {
                dispatcher = StandardTestDispatcher(scope.testScheduler)
                addHandler { request ->
                    requests++
                    val body = (request.body as? OutgoingContent.ByteArrayContent)?.bytes()?.decodeToString().orEmpty()
                    val reply = answer(request.method, request.url.encodedPath, body)
                    val headers = Headers.build {
                        append(HttpHeaders.ContentType, "application/json")
                        reply.headers.forEach { (k, v) -> append(k, v) }
                    }
                    respond(reply.body, HttpStatusCode.fromValue(reply.status), headers)
                }
            },
        ),
    )

    private fun answer(method: HttpMethod, path: String, body: String): Answer {
        val id = path.removePrefix("/v2/anime/").substringBefore('/').toInt()
        val episodes = progress[id] ?: return Answer(404)
        return when (method) {
            HttpMethod.Get -> failNextRead?.let { failure ->
                failNextRead = null
                failure()
            } ?: run {
                val status = if (id in completed) "completed" else "watching"
                val updated = changedAt?.let { ""","updated_at":"$it"""" }.orEmpty()
                Answer(200, """{"id":$id,"my_list_status":{"status":"$status","num_episodes_watched":$episodes,"is_rewatching":false$updated}}""")
            }
            HttpMethod.Put -> if (failNextWrite) {
                failNextWrite = false
                Answer(503)
            } else {
                val form = parseQueryString(body)
                changedAt = now()
                val score = form["score"]
                val written = if (score != null) episodes else checkNotNull(form["num_watched_episodes"]).toInt()
                progress[id] = written
                writes += if (score != null) "$id score=$score" else "$id=$written" + if (form["is_rewatching"] == "true") " rewatching" else ""
                Answer(200, """{"status":"watching","num_episodes_watched":$written,"is_rewatching":false}""")
            }
            else -> error("unexpected $method $path")
        }
    }
}

/** What the list answers a request. */
private class Answer(val status: Int, val body: String = "", val headers: Map<String, String> = emptyMap())

/** Fribb rows given inline, with Anime-Lists' [lists] entries for them, if any. */
internal class InlineMappings(vararg rows: FribbRow, private val lists: List<AnimeListEntry>? = null) : AnimeMappingSource {
    private val fribb = FribbIndex.Builder().apply { rows.forEach { add(it) } }.build()

    override suspend fun fribb(): FribbIndex = fribb

    override suspend fun animeLists(): AnimeListsIndex? = lists?.let(::AnimeListsIndex)
}
