package com.edde746.tortuga.app

import com.edde746.tortuga.data.library.LibraryItem
import com.edde746.tortuga.data.library.MetaSnapshot
import com.edde746.tortuga.data.library.WatchedBitField
import com.edde746.tortuga.data.library.librarySnapshot
import com.edde746.tortuga.model.AddonResponse
import com.edde746.tortuga.model.MetaItem
import com.edde746.tortuga.model.MetaItemPreview
import com.edde746.tortuga.model.ResourceContent
import com.edde746.tortuga.playback.session.PlayRequest
import com.edde746.tortuga.playback.session.ScriptedEngine
import com.edde746.tortuga.playback.session.choice
import com.edde746.tortuga.playback.session.urlStream
import com.edde746.tortuga.presentation.board.boardStore
import com.edde746.tortuga.presentation.detail.DetailBody
import com.edde746.tortuga.presentation.detail.DetailHost
import com.edde746.tortuga.presentation.detail.DetailSourceStatus
import com.edde746.tortuga.presentation.detail.DetailStore
import com.edde746.tortuga.presentation.detail.detailStore
import com.edde746.tortuga.presentation.library.LibraryBody
import com.edde746.tortuga.presentation.library.LibraryHost
import com.edde746.tortuga.presentation.library.LibraryStore
import com.edde746.tortuga.presentation.library.continueWatchingStore
import com.edde746.tortuga.presentation.library.libraryStore
import com.edde746.tortuga.presentation.menu.MediaAction
import com.edde746.tortuga.presentation.menu.mediaActions
import com.edde746.tortuga.presentation.navigation.DetailVideoAction
import com.edde746.tortuga.strings.T
import com.edde746.tortuga.trackers.firstMeta
import dev.edde746.mpv.engine.HardwareDecoder
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private const val IMDB = "tt1000001"
private const val TMDB = "tmdb:100"

/** An episode as both addons name it, whatever id they give the title. */
private fun episode(season: Int, episode: Int) = "$IMDB:$season:$episode"

/** Two seasons of three episodes, all out, under the title id [id]. */
private fun metaBody(id: String, name: String) = buildString {
    append("""{"meta":{"id":"$id","imdb_id":"$IMDB","type":"series","name":"$name","behaviorHints":{"defaultVideoId":null},"videos":[""")
    append(
        (1..2).flatMap { season -> (1..3).map { season to it } }.joinToString(",") { (season, number) ->
            """{"id":"${episode(season, number)}","name":"Part $number","season":$season,"number":$number,"episode":$number,"released":"2020-0$season-0${number}T00:00:00.000Z"}"""
        },
    )
    append("]}}")
}

/**
 * A title whose first addon answers with another id than the one asked for, as an addon that keeps TMDB's ids does for
 * an IMDb id (and, set the other way, for its own), before one that answers with the id asked for: what the user does on
 * the title shows on its page, in Continue Watching and in the library, whichever id the page was opened by.
 */
class TitleIdsTest {
    /** The page's id and the one the first addon answers with. */
    private class Ids(val asked: String, val answered: String) {
        override fun toString() = "asked $asked, answered $answered"
    }

    private val bothWays = listOf(Ids(IMDB, TMDB), Ids(TMDB, IMDB))

    private class Pages : DetailHost by NoHosts, LibraryHost {
        val lists = mutableListOf<Pair<MetaItem, String>>()

        override fun openStreams(meta: MetaItem, videoId: String, notice: String?, fromStart: Boolean) {
            lists += meta to videoId
        }

        override fun openMeta(type: String, id: String, preview: MetaItemPreview?) = Unit
        override fun openDetail(type: String, id: String, videoId: String?, action: DetailVideoAction) = Unit
        override fun openVideo(type: String, id: String, videoId: String) = Unit
        override fun openCalendar() = Unit
    }

    private class World(private val scope: TestScope, val ids: Ids) {
        val w = AddonWorld(scope)
        val library = w.data.library
        val pages = Pages()
        lateinit var profile: String

        suspend fun start(): World {
            w.manifests["tmdb.example"] =
                """{"id":"org.example.tmdb","version":"1.0.0","name":"TMDB","types":["movie","series"],"resources":["meta"],"idPrefixes":["tmdb:","tt"]}"""
            w.answers["tmdb.example /meta/series/${ids.asked.replace(":", "%3A")}.json"] = metaBody(ids.answered, "Show (TMDB)")
            w.answers["tmdb.example /meta/series/${ids.answered.replace(":", "%3A")}.json"] = metaBody(ids.answered, "Show (TMDB)")
            w.answers["meta.example /meta/series/$IMDB.json"] = metaBody(IMDB, "Show")
            profile = w.data.profiles.create("Ann", null, kids = false).id
            w.pullAddons(
                profile,
                SyncedAddon("https://tmdb.example/manifest.json", w.manifests.getValue("tmdb.example")),
                SyncedAddon(META_URL, META_MANIFEST),
            )
            // As the running app does for the profile it opened.
            scope.backgroundScope.launch { library.settleContinueWatching(profile) { type, id -> w.graph.firstMeta(profile, type, id) } }
            w.graph.setForeground(true)
            scope.runCurrent()
            return this
        }

        fun page(id: String = ids.asked): DetailStore = w.graph.detailStore(profile, "series", id, null, pages).also { scope.runCurrent() }

        /** Presses [videoId] on [page], plays the stream picked to [seconds] of 100 and leaves the player; where it started. */
        fun play(page: DetailStore, videoId: String, seconds: Double): Double? {
            page.openEpisode(videoId)
            scope.runCurrent()
            val (meta, video) = pages.lists.last()
            val engine = ScriptedEngine()
            val session = w.graph.playbackSession(profile, engine, HardwareDecoder.APPLE)
            session.start(PlayRequest(meta, video, choice(urlStream("https://cdn.example/episode.mkv"))))
            scope.runCurrent()
            engine.open(duration = 100.0)
            scope.runCurrent()
            engine.play(seconds)
            scope.runCurrent()
            engine.setPaused(true)
            scope.runCurrent()
            session.close()
            scope.runCurrent()
            return engine.loads.last().startSeconds
        }

        /** Home's Continue Watching cards as "id video: detail", which the screen must list too. */
        fun continueWatching(): List<String> {
            val board = w.graph.boardStore(profile, NoHosts, remote = false, watchingTogether = flowOf(0), kidsProfile = flowOf(false))
            scope.runCurrent()
            val cards = board.state.value.continueWatching
            board.release()
            assertEquals(cards.map { it.id }, listed(w.graph.continueWatchingStore(profile, pages)), "the screen lists what Home's row does")
            return cards.map { "${it.id} ${it.videoId}: ${it.detail}" }
        }

        fun libraryIds(): List<String> = listed(w.graph.libraryStore(profile, pages))

        private fun listed(store: LibraryStore): List<String> {
            scope.runCurrent()
            val ids = (store.state.value.body as? LibraryBody.Grid)?.items.orEmpty().map { it.id }
            store.release()
            return ids
        }

        suspend fun item(id: String): LibraryItem? = library.item(profile, id)

        /** The title as an addon that keeps to the id asked for gives it. */
        val asked: MetaItem = meta(ids.asked)

        fun meta(id: String): MetaItem = assertIs<ResourceContent.Meta>(AddonResponse.decode(metaBody(id, "Show")).content).item
    }

    private fun DetailStore.watched() = state.value.episodes.filter { it.watched }.map { it.videoId }

    private fun forBothWays(test: suspend TestScope.(World) -> Unit) = runTest {
        for (ids in bothWays) test(World(this, ids).start())
    }

    /** An IMDb id answered with TMDB's: the answer carries the id asked for, which the other way round it doesn't. */
    private fun forACarriedId(test: suspend TestScope.(World) -> Unit) = runTest { test(World(this, bothWays.first()).start()) }

    @Test
    fun whatIsMarkedOnThePageShowsOnIt() = forBothWays { t ->
        val page = t.page()
        page.episodeMenuAction(episode(1, 1), MediaAction.MARK_WATCHED)
        runCurrent()
        assertEquals(listOf(episode(1, 1)), page.watched(), "${t.ids}: the episode")
        page.markSeasonWatched(1, watched = true)
        runCurrent()
        assertTrue(page.state.value.seasons.first { it.season == 1 }.watched, "${t.ids}: the season")
        page.markSeasonWatched(1, watched = false)
        runCurrent()
        assertEquals(emptyList(), page.watched(), "${t.ids}: unmarked")
        page.markWatched(true)
        runCurrent()
        assertTrue(page.state.value.watched, "${t.ids}: the title")
    }

    @Test
    fun aTitleAddedOnItsPageIsInTheLibraryThere() = forBothWays { t ->
        val page = t.page()
        page.addToLibrary()
        runCurrent()
        assertTrue(page.state.value.inLibrary, "${t.ids}: the page")
        assertEquals(listOf(t.ids.answered), t.libraryIds())
        page.removeFromLibrary()
        runCurrent()
        assertEquals(false, page.state.value.inLibrary, "${t.ids}: taken out")
        assertEquals(emptyList(), t.libraryIds())
    }

    @Test
    fun anEpisodePlayedPartWayResumesOnThePage() = forBothWays { t ->
        val page = t.page()
        t.play(page, episode(1, 2), 40.0)
        val action = assertNotNull(page.state.value.primaryAction)
        assertEquals(episode(1, 2) to true, action.videoId to action.resume, "${t.ids}")
        assertNotNull(page.state.value.episodes[1].progress)
    }

    @Test
    fun anEpisodePlayedPartWayIsInContinueWatching() = forBothWays { t ->
        t.play(t.page(), episode(1, 2), 40.0)
        assertEquals(listOf("${t.ids.answered} ${episode(1, 2)}: S1E2 · 1 min left"), t.continueWatching(), "${t.ids}")
    }

    @Test
    fun anEpisodePlayedToItsEndPutsTheNextInContinueWatching() = forBothWays { t ->
        val page = t.page()
        t.play(page, episode(1, 2), 95.0)
        assertEquals(listOf("${t.ids.answered} ${episode(1, 3)}: S1E3 · Up next"), t.continueWatching(), "${t.ids}")
    }

    @Test
    fun aTitleInTheLibraryIsInContinueWatchingOncePlayed() = forBothWays { t ->
        val page = t.page()
        page.addToLibrary()
        runCurrent()
        t.play(page, episode(1, 1), 40.0)
        assertEquals(1, t.continueWatching().size, "${t.ids}")
    }

    @Test
    fun anEpisodeMarkedBeforeItIsPlayedPutsTheNextInContinueWatching() = forBothWays { t ->
        val page = t.page()
        page.episodeMenuAction(episode(1, 1), MediaAction.MARK_WATCHED)
        runCurrent()
        t.play(page, episode(1, 1), 40.0)
        assertEquals(1, t.continueWatching().size, "${t.ids}")
        assertEquals(episode(1, 2), t.item(t.ids.answered)?.state?.videoId)
    }

    @Test
    fun aTitleTakenOutOfTheLibraryIsInContinueWatchingOncePlayed() = forBothWays { t ->
        val page = t.page()
        page.addToLibrary()
        runCurrent()
        t.library.removeFromLibrary(t.profile, t.ids.answered)
        t.play(page, episode(1, 1), 40.0)
        assertEquals(1, t.continueWatching().size, "${t.ids}")
    }

    @Test
    fun marksStoredBeforeShowOnThePage() = forBothWays { t ->
        t.library.markVideoWatched(t.profile, t.meta(t.ids.answered), episode(1, 3), watched = true)
        assertEquals(listOf(episode(1, 3)), t.page().watched(), "${t.ids}")
    }

    /** A state written without the meta (another device's older build, an import): resting on a watched episode. */
    @Test
    fun continueWatchingMovesOnAnItemItsAddonAnswersForWithAnotherId() = forBothWays { t ->
        t.library.markVideoWatched(t.profile, t.asked, episode(1, 1), watched = true)
        val marks = t.item(t.ids.asked)!!.state.watchedVideos
        t.library.setWatchedVideos(t.profile, t.ids.asked, null)
        t.library.recordProgress(t.profile, t.ids.asked, episode(1, 1), 40_000, 100_000)
        t.library.setWatchedVideos(t.profile, t.ids.asked, marks)
        runCurrent()
        assertEquals(episode(1, 2), t.library.observeContinueWatching(t.profile, 10).first().single().state.videoId, "${t.ids}")
        assertTrue(WatchedBitField.of(t.item(t.ids.asked)!!.state.watchedVideos, t.asked).isWatched(episode(1, 1)))
    }

    @Test
    fun aSeriesMarkedWatchedStaysOutOfContinueWatchingWhenAnEpisodeIsPlayedAgain() = forBothWays { t ->
        val page = t.page()
        page.markWatched(true)
        runCurrent()
        t.play(page, episode(1, 1), 40.0)
        assertEquals(emptyList(), t.continueWatching(), "${t.ids}: nothing is left to watch")
    }

    // An item kept under the id asked for: added from a card, or from when another addon answered.

    @Test
    fun anItemKeptUnderTheIdAskedForIsTheOneThePageAndThePlayerChange() = forACarriedId { t ->
        t.library.addToLibrary(t.profile, t.asked.librarySnapshot())
        t.library.markVideoWatched(t.profile, t.asked, episode(1, 1), watched = true)
        t.library.recordProgress(t.profile, t.ids.asked, episode(1, 2), 40_000, 100_000, t.asked)
        val before = t.item(t.ids.asked)
        val page = t.page()
        assertTrue(page.state.value.inLibrary, "${t.ids}")
        assertEquals(listOf(episode(1, 1)), page.watched())
        assertEquals(true, page.state.value.primaryAction?.resume)
        page.openEpisode(episode(1, 2))
        runCurrent()
        assertEquals(before, t.item(t.ids.asked), "${t.ids}: opening the page and a stream list writes nothing")

        assertEquals(40.0, t.play(page, episode(1, 2), 60.0), "${t.ids}: it resumes")
        assertEquals(60_000, t.item(t.ids.asked)?.state?.timeOffset, "${t.ids}: the progress")
        assertEquals(listOf("${t.ids.asked} ${episode(1, 2)}: S1E2 · 1 min left"), t.continueWatching(), "${t.ids}: one card")
        page.episodeMenuAction(episode(1, 3), MediaAction.MARK_WATCHED)
        runCurrent()
        assertEquals(listOf(episode(1, 1), episode(1, 3)), page.watched(), "${t.ids}: the marks")
        t.play(page, episode(1, 2), 95.0)
        assertEquals(episode(2, 1), t.item(t.ids.asked)?.state?.videoId, "${t.ids}: it moves on past the marked one")
        page.removeFromLibrary()
        runCurrent()
        assertEquals(false, page.state.value.inLibrary, "${t.ids}")
        page.addToLibrary()
        runCurrent()
        assertEquals(listOf(t.ids.asked), t.libraryIds(), "${t.ids}")
        assertNull(t.item(t.ids.answered), "${t.ids}: no second item")
    }

    /** Another device, an older build among them, goes on writing the item under the id it knows. */
    @Test
    fun whatIsStillChangedUnderTheIdAskedForShowsOnThePage() = forACarriedId { t ->
        t.library.markVideoWatched(t.profile, t.asked, episode(1, 1), watched = true)
        val page = t.page()
        page.episodeMenuAction(episode(1, 2), MediaAction.MARK_WATCHED)
        runCurrent()
        t.library.markVideoWatched(t.profile, t.asked, episode(1, 1), watched = false)
        runCurrent()
        assertEquals(listOf(episode(1, 2)), page.watched(), "${t.ids}: both changes")
        t.library.delete(t.profile, t.ids.asked)
        runCurrent()
        assertEquals(emptyList(), page.watched(), "${t.ids}: deleted there")
    }

    /** Two items an older build left, each addon's own. */
    @Test
    fun ofTwoItemsTheOneLastWatchedIsTheOneShownAndChanged() = forACarriedId { t ->
        t.library.markVideoWatched(t.profile, t.asked, episode(1, 3), watched = true)
        val third = t.item(t.ids.asked)!!.state.watchedVideos
        t.library.markVideoWatched(t.profile, t.asked, episode(1, 3), watched = false)
        t.library.markVideoWatched(t.profile, t.asked, episode(1, 1), watched = true)
        t.library.addToLibrary(t.profile, t.asked.librarySnapshot())
        t.w.clock.now += 1_000
        t.library.addToLibrary(t.profile, t.meta(t.ids.answered).librarySnapshot())
        t.library.setWatchedVideos(t.profile, t.ids.answered, third)
        val other = t.item(t.ids.asked)
        val page = t.page()
        assertEquals(listOf(episode(1, 3)), page.watched(), "${t.ids}")
        page.episodeMenuAction(episode(1, 2), MediaAction.MARK_WATCHED)
        runCurrent()
        assertEquals(listOf(episode(1, 2), episode(1, 3)), page.watched(), "${t.ids}")
        t.play(page, episode(2, 1), 40.0)
        page.removeFromLibrary()
        runCurrent()
        assertEquals(false, page.state.value.inLibrary, "${t.ids}")
        assertEquals(other, t.item(t.ids.asked), "${t.ids}: the other item is as it was")

        t.library.delete(t.profile, t.ids.answered)
        runCurrent()
        page.selectSeason(1)
        assertEquals(listOf(episode(1, 1)), page.watched(), "${t.ids}: with it gone, the other is the title's")
        assertTrue(page.state.value.inLibrary)
    }

    /** An addon's wrong answer: the item under the id asked for is of other videos than the answer lists. */
    @Test
    fun anItemOfOtherVideosIsLeftAsItIs() = forBothWays { t ->
        val other = t.asked.copy(videos = t.asked.videos.map { it.copy(id = "other:${it.id}") })
        t.library.addToLibrary(t.profile, other.librarySnapshot())
        t.library.markVideoWatched(t.profile, other, other.videos[0].id, watched = true)
        t.library.recordProgress(t.profile, other.id, other.videos[1].id, 40_000, 100_000, other)
        val before = t.item(t.ids.asked)
        val page = t.page()
        assertEquals(false, page.state.value.inLibrary, "${t.ids}")
        assertEquals(emptyList(), page.watched())
        page.episodeMenuAction(episode(1, 1), MediaAction.MARK_WATCHED)
        runCurrent()
        t.play(page, episode(1, 2), 40.0)
        assertEquals(listOf(episode(1, 1)), page.watched(), "${t.ids}: the title has an item of its own")
        assertEquals(before, t.item(t.ids.asked), "${t.ids}")
        assertEquals(episode(1, 2), t.item(t.ids.answered)?.state?.videoId)
    }

    /** [asked]'s page, a [type] kept in the profile's library under that id ([kept]) and answered with [answer]. */
    private suspend fun World.answered(type: String, asked: String, answer: String, kept: suspend (MetaSnapshot) -> Unit): DetailStore {
        w.answers["tmdb.example /meta/$type/$asked.json"] = """{"meta":$answer}"""
        kept(MetaSnapshot(asked, type, "Asked for", null, "poster"))
        return w.graph.detailStore(profile, type, asked, null, pages)
    }

    @Test
    fun anAnswerOfAnotherIdIsTheTitleAskedForWhereItCarriesThatId() = runTest {
        val t = World(this, bothWays.first()).start()
        suspend fun known(number: Int, answer: (asked: String) -> String): Boolean {
            val asked = "tt000002$number"
            val page = t.answered("series", asked, """{"id":"tmdb:$number","type":"series","name":"Answer",${answer(asked)}}""") {
                t.library.addToLibrary(t.profile, it)
            }
            runCurrent()
            assertIs<DetailBody.Loaded>(page.state.value.body)
            return page.state.value.inLibrary
        }
        assertTrue(known(1) { """"imdb_id":"$it"""" }, "its IMDb id")
        assertTrue(known(2) { """"links":[{"name":"7.1","category":"imdb","url":"https://www.imdb.com/title/$it/"}]""" }, "its IMDb page")
        assertTrue(known(3) { """"behaviorHints":{"defaultVideoId":"$it"}""" }, "its default video")
        assertTrue(known(4) { """"videos":[{"id":"$it:1:1","title":"One","season":1,"episode":1}]""" }, "its episodes")
        assertEquals(false, known(5) { """"description":"$it"""" }, "nothing that says which title it is")
        assertEquals(false, known(6) { """"imdb_id":"tt0000009","videos":[{"id":"${it}1:1:1","title":"One","season":1,"episode":1}]""" }, "another title's")
        assertEquals(false, known(7) { """"imdb_id":"tt0000009","videos":[{"id":"$it:1:1","title":"One","season":1,"episode":1}]""" }, "its episodes, but another IMDb id")
        assertEquals(
            false,
            known(8) { """"links":[{"name":"7.1","category":"imdb","url":"https://www.imdb.com/title/tt0000009"}],"behaviorHints":{"defaultVideoId":"$it"}""" },
            "its default video, but another IMDb page",
        )
    }

    /** The answer lists the asked title's episode and names another IMDb title as its own. */
    @Test
    fun anAnswerThatNamesAnotherTitleChangesNothingOfTheOneAskedFor() = runTest {
        val t = World(this, bothWays.first()).start()
        val page = t.answered("series", "tt0000001", """{"id":"tmdb:2","type":"series","name":"Other","imdb_id":"tt0000002","videos":[{"id":"tt0000001:1:1","title":"One","season":1,"episode":1}]}""") {
            t.library.addToLibrary(t.profile, it)
        }
        runCurrent()
        val before = t.item("tt0000001")
        assertEquals(false, page.state.value.inLibrary)
        page.episodeMenuAction("tt0000001:1:1", MediaAction.MARK_WATCHED)
        runCurrent()
        assertEquals(listOf("tt0000001:1:1"), page.watched())
        page.addToLibrary()
        runCurrent()
        page.removeFromLibrary()
        runCurrent()
        assertEquals(before, t.item("tt0000001"))
    }

    @Test
    fun aWrongAnswerChangesNothingOfTheTitleAskedFor() = runTest {
        val t = World(this, bothWays.first()).start()
        val series = t.answered("series", "tt0000030", """{"id":"tmdb:30","type":"series","name":"Wrong","videos":[{"id":"own:1","title":"One","season":1,"episode":1},{"id":"own:2","title":"Two","season":1,"episode":2}]}""") {
            t.library.addToLibrary(t.profile, it)
        }
        val movie = t.answered("movie", "tt0000031", """{"id":"tmdb:31","type":"movie","name":"Wrong"}""") {
            t.library.upsertFromMeta(t.profile, it)
            t.library.recordProgress(t.profile, it.id, it.id, 40_000, 100_000)
        }
        runCurrent()
        val before = listOf(t.item("tt0000030"), t.item("tt0000031"))
        for ((page, video) in listOf(series to "own:1", movie to "tmdb:31")) {
            assertEquals(false, page.state.value.inLibrary)
            assertEquals(video to false, page.state.value.primaryAction?.let { it.videoId to it.resume })
            page.addToLibrary()
            runCurrent()
            assertEquals(true, page.state.value.inLibrary)
            t.play(page, video, 40.0)
            page.markWatched(true)
            runCurrent()
            page.removeFromLibrary()
            runCurrent()
            assertEquals(false, page.state.value.inLibrary)
        }
        assertEquals(before, listOf(t.item("tt0000030"), t.item("tt0000031")))
        assertEquals(listOf(1L, 1L), listOf(t.item("tmdb:30"), t.item("tmdb:31")).map { it?.state?.timesWatched })
    }

    /** The one answer plays the movie by the id its item rests on; the other by its own, which the item's devices don't. */
    @Test
    fun aMovieKeptUnderTheIdAskedForKeepsTheVideoItRestsOn() = runTest {
        val t = World(this, bothWays.first()).start()
        suspend fun kept(title: MetaSnapshot) {
            t.library.upsertFromMeta(t.profile, title)
            t.library.recordProgress(t.profile, title.id, title.id, 40_000, 100_000)
        }
        val same = t.answered("movie", "tt0000007", """{"id":"tmdb:7","type":"movie","name":"Film","behaviorHints":{"defaultVideoId":"tt0000007"}}""", ::kept)
        val other = t.answered("movie", "tt0000008", """{"id":"tmdb:8","type":"movie","name":"Film","imdb_id":"tt0000008"}""", ::kept)
        runCurrent()
        val before = t.item("tt0000008")
        for ((page, video) in listOf(same to "tt0000007", other to "tmdb:8")) {
            page.openEpisode(video)
            runCurrent()
            val (meta, videoId) = t.pages.lists.last()
            val engine = ScriptedEngine()
            val session = t.w.graph.playbackSession(t.profile, engine, HardwareDecoder.APPLE)
            session.start(PlayRequest(meta, videoId, choice(urlStream("https://cdn.example/film.mkv"))))
            runCurrent()
            engine.fail("no picture")
            runCurrent()
            session.close()
            runCurrent()
        }
        assertEquals("tt0000007" to 40_000L, t.item("tt0000007")?.state?.let { it.videoId to it.timeOffset }, "the stream failed")
        assertNull(t.item("tmdb:7"))
        assertEquals(before, t.item("tt0000008"))

        assertEquals(40.0, t.play(same, "tt0000007", 60.0), "it resumes")
        assertEquals("tt0000007" to 60_000L, t.item("tt0000007")?.state?.let { it.videoId to it.timeOffset })
    }

    @Test
    fun anEpisodeWatchedUnderTheIdAskedForIsUnmarkedOnThePage() = forACarriedId { t ->
        t.library.markSeasonWatched(t.profile, t.asked, 1, watched = true)
        val page = t.page()
        // It opens on season 2, the next one to watch.
        page.selectSeason(1)
        page.episodeMenuAction(episode(1, 2), MediaAction.MARK_UNWATCHED)
        runCurrent()
        assertEquals(listOf(episode(1, 1), episode(1, 3)), page.watched(), "${t.ids}: the episode")
        page.markSeasonWatched(1, watched = false)
        runCurrent()
        assertEquals(emptyList(), page.watched(), "${t.ids}: the season")
        assertNull(t.item(t.ids.answered), "${t.ids}")
    }

    @Test
    fun aSeasonOrTitleWatchedUnderTheIdAskedForIsUnmarkedAtOnce() = forACarriedId { t ->
        t.library.markAllWatched(t.profile, t.asked, watched = true)
        val page = t.page()
        assertTrue(page.state.value.watched, "${t.ids}")
        page.markWatched(false)
        runCurrent()
        assertEquals(emptyList(), page.watched(), "${t.ids}")
        assertEquals(0L, t.item(t.ids.asked)?.state?.timesWatched)
    }

    @Test
    fun aContinueWatchingCardsMarkMovesThatCard() = forACarriedId { t ->
        t.library.upsertFromMeta(t.profile, t.asked.librarySnapshot())
        t.library.recordProgress(t.profile, t.ids.asked, episode(1, 1), 40_000, 100_000, t.asked)
        assertNull(t.w.graph.mediaActions(t.profile).carryOut(t.asked.librarySnapshot(), episode(1, 1), MediaAction.MARK_WATCHED))
        assertEquals(listOf("${t.ids.asked} ${episode(1, 2)}: S1E2 · Up next"), t.continueWatching(), "${t.ids}")
    }

    /** The addon asked after the first answers sooner: its title shows, then the first one's, with the title's one item. */
    @Test
    fun aLaterAnswerWithAnotherIdShowsWithTheSameItem() = runTest {
        val t = World(this, bothWays.first()).start()
        t.library.markVideoWatched(t.profile, t.meta(TMDB), episode(1, 1), watched = true)
        t.library.markVideoWatched(t.profile, t.meta(IMDB), episode(1, 3), watched = true)
        t.w.latency["tmdb.example"] = 5.seconds
        val page = t.w.graph.detailStore(t.profile, "series", IMDB, null, t.pages)
        val seen = mutableListOf<Pair<String?, List<String>>>()
        backgroundScope.launch {
            page.state.collect { state ->
                assertTrue(state.body !is DetailBody.Failed, "no error on the way")
                val shown = state.sources.firstOrNull { it.shown && it.status == DetailSourceStatus.READY }?.addonName
                if (state.primaryAction != null) seen += shown to state.episodes.filter { it.watched }.map { it.videoId }
            }
        }
        runCurrent()
        advanceTimeBy(6.seconds)
        runCurrent()
        val both = listOf(episode(1, 1), episode(1, 3))
        assertEquals(listOf("Meta" to both, "TMDB" to both), seen.distinct())
    }

    /** Both addons list the episode, and only the later answer brings a stream for it. */
    @Test
    fun theStreamsAskedForOneAnswerAreNotTheOtherAnswers() = runTest {
        val t = World(this, bothWays.first()).start()
        val path = "tmdb.example /meta/series/$IMDB.json"
        t.w.answers[path] = t.w.answers.getValue(path)
            .replaceFirst(""""name":"Part 1"""", """"name":"Part 1","streams":[{"url":"https://cdn.example/episode.mkv"}]""")
        t.w.latency["tmdb.example"] = 5.seconds
        val page = t.page()
        assertEquals(T.streams.empty, page.state.value.primaryAction?.noStreams)
        advanceTimeBy(6.seconds)
        runCurrent()
        val action = assertNotNull(page.state.value.primaryAction)
        assertEquals(episode(1, 1) to null, action.videoId to action.noStreams)
    }

    /** A movie whose addon keeps TMDB's id for it and IMDb's for its video. */
    @Test
    fun aMoviePlayedByAnotherIdThanItsOwnIsMarkedFromItsCard() = runTest {
        val t = World(this, bothWays.first()).start()
        val film = MetaSnapshot("tmdb:7", "movie", "Film", null, "poster")
        t.library.upsertFromMeta(t.profile, film)
        t.library.recordProgress(t.profile, film.id, "tt0000007", 40_000, 100_000)
        assertEquals(listOf("tmdb:7 tt0000007: ${T.browse.continueWatching.minutesLeft("1")}"), t.continueWatching())
        t.w.graph.mediaActions(t.profile).carryOut(film, "tt0000007", MediaAction.MARK_WATCHED)
        assertEquals(true, t.item(film.id)?.isWatched)
        assertEquals(emptyList(), t.continueWatching())
    }
}
