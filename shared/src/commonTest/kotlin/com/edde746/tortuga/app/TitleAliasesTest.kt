package com.edde746.tortuga.app

import com.edde746.tortuga.data.library.LibraryItem
import com.edde746.tortuga.data.library.MetaSnapshot
import com.edde746.tortuga.data.sync.RecordKey
import com.edde746.tortuga.model.MetaItem
import com.edde746.tortuga.model.MetaItemPreview
import com.edde746.tortuga.model.SeriesInfo
import com.edde746.tortuga.model.Video
import com.edde746.tortuga.playback.session.PlayRequest
import com.edde746.tortuga.playback.session.ScriptedEngine
import com.edde746.tortuga.playback.session.choice
import com.edde746.tortuga.playback.session.urlStream
import com.edde746.tortuga.presentation.calendar.newEpisodesUpNext
import com.edde746.tortuga.presentation.detail.DetailHost
import com.edde746.tortuga.presentation.detail.DetailStore
import com.edde746.tortuga.presentation.detail.detailStore
import com.edde746.tortuga.presentation.menu.MediaAction
import com.edde746.tortuga.trackers.firstMeta
import dev.edde746.mpv.engine.HardwareDecoder
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

private const val SHOW_TT = "tt2000001"
private const val SHOW_TMDB = "tmdb:200"
private const val FILM_TT = "tt2000002"
private const val FILM_TMDB = "tmdb:300"

private fun episode(number: Int) = "$SHOW_TT:1:$number"

private fun videos(title: String = SHOW_TT) = (1..4).joinToString(",", "[", "]") {
    """{"id":"$title:1:$it","name":"Part $it","season":1,"episode":$it,"released":"2020-01-0${it}T00:00:00.000Z"}"""
}

/**
 * A user who goes from one metadata addon to another and back. Both know a title by either id and name its episodes and
 * a movie's video by IMDb's; the one answers with TMDB's id, the other with IMDb's and nothing of TMDB's.
 */
class TitleAliasesTest {
    private enum class Addon(val host: String, val show: String, val film: String) {
        TMDB("tmdb.example", SHOW_TMDB, FILM_TMDB),
        IMDB("imdb.example", SHOW_TT, FILM_TT);

        val other: Addon get() = if (this == TMDB) IMDB else TMDB
    }

    private class Pages : DetailHost by NoHosts {
        val lists = mutableListOf<Pair<MetaItem, String>>()

        override fun openStreams(meta: MetaItem, videoId: String, notice: String?, fromStart: Boolean) {
            lists += meta to videoId
        }

        override fun openMeta(type: String, id: String, preview: MetaItemPreview?) = Unit
    }

    private class World(private val scope: TestScope) {
        val w = AddonWorld(scope)
        val library = w.data.library
        private val pages = Pages()
        lateinit var profile: String

        suspend fun start(addon: Addon): World {
            for (it in Addon.entries) {
                w.manifests[it.host] =
                    """{"id":"org.${it.host}","version":"1.0.0","name":"${it.name}","types":["movie","series"],"resources":["meta"]}"""
                for (id in listOf(SHOW_TT, SHOW_TMDB)) answer(it, "series", id, """{"id":"${it.show}","type":"series","name":"Show","imdb_id":"$SHOW_TT","videos":${videos()}}""")
                for (id in listOf(FILM_TT, FILM_TMDB)) {
                    answer(it, "movie", id, """{"id":"${it.film}","type":"movie","name":"Film","imdb_id":"$FILM_TT","behaviorHints":{"defaultVideoId":"$FILM_TT"}}""")
                }
            }
            profile = w.data.profiles.create("Ann", null, kids = false).id
            use(addon)
            scope.backgroundScope.launch { library.settleContinueWatching(profile) { type, id -> w.graph.firstMeta(profile, type, id) } }
            w.graph.setForeground(true)
            scope.runCurrent()
            return this
        }

        fun answer(addon: Addon, type: String, id: String, meta: String) {
            w.answers["${addon.host} /meta/$type/${id.replace(":", "%3A")}.json"] = """{"meta":$meta}"""
        }

        /** Switches the profile to [addon] alone. */
        suspend fun use(addon: Addon) {
            w.clock.now += 60_000
            w.pullAddons(profile, SyncedAddon("https://${addon.host}/manifest.json", w.manifests.getValue(addon.host)))
            scope.runCurrent()
        }

        fun page(id: String, type: String = "series"): DetailStore =
            w.graph.detailStore(profile, type, id, null, pages).also { scope.runCurrent() }

        fun DetailStore.act(action: DetailStore.() -> Unit) {
            w.clock.now += 1_000
            action()
            scope.runCurrent()
        }

        fun mark(page: DetailStore, videoId: String) = page.act { episodeMenuAction(videoId, MediaAction.MARK_WATCHED) }

        /** Plays [videoId] from [page] to [seconds] of 100, [during] once it plays; where it started. */
        suspend fun play(page: DetailStore, videoId: String, seconds: Double, during: suspend () -> Unit = {}): Double? {
            page.act { openEpisode(videoId) }
            val (meta, video) = pages.lists.last()
            val engine = ScriptedEngine()
            val session = w.graph.playbackSession(profile, engine, HardwareDecoder.APPLE)
            session.start(PlayRequest(meta, video, choice(urlStream("https://cdn.example/video.mkv"))))
            scope.runCurrent()
            engine.open(duration = 100.0)
            scope.runCurrent()
            during()
            engine.play(seconds)
            scope.runCurrent()
            engine.setPaused(true)
            scope.runCurrent()
            session.close()
            scope.runCurrent()
            return engine.loads.last().startSeconds
        }

        suspend fun item(id: String): LibraryItem? = library.item(profile, id)

        /** The items kept of the show and the film. */
        suspend fun kept(): List<String> = listOf(SHOW_TT, SHOW_TMDB, FILM_TT, FILM_TMDB).filter { item(it) != null }

        /** An item as a build that keeps one per id left it: resting on [resting], with the marks of [watched]. */
        suspend fun older(id: String, watched: List<Int>, resting: Int) {
            val own = MetaItem(MetaItemPreview(id = "own", type = "series", name = "Show"), assertNotNull(w.graph.firstMeta(profile, "series", SHOW_TT)).videos)
            watched.forEach { library.markVideoWatched(profile, own, episode(it), watched = true) }
            val marks = item("own")?.state?.watchedVideos
            library.delete(profile, "own")
            w.clock.now += 1_000
            library.addToLibrary(profile, MetaSnapshot(id, "series", "Show", null, "poster"))
            library.recordProgress(profile, id, episode(resting), 40_000, 100_000)
            library.setWatchedVideos(profile, id, marks)
            scope.runCurrent()
        }
    }

    private fun DetailStore.watched() = state.value.episodes.filter { it.watched }.map { it.videoId }

    /** Every way there and back: [kept] with the one addon, then [seen] by each card's id with the other. */
    private fun switching(cards: List<String>, kept: suspend World.(Addon) -> Unit, seen: suspend World.(from: Addon, card: String) -> Unit) = runTest {
        for (from in Addon.entries) for (card in cards) {
            val t = World(this).start(from)
            t.kept(from)
            t.use(from.other)
            t.seen(from, card)
        }
    }

    @Test
    fun aPartWatchedSeriesGoesOnWithTheOtherAddon() = switching(
        listOf(SHOW_TT, SHOW_TMDB),
        kept = { from ->
            val page = page(from.show)
            page.act { addToLibrary() }
            mark(page, episode(1))
            play(page, episode(2), 40.0)
        },
    ) { from, card ->
        val page = page(card)
        assertEquals(true, page.state.value.inLibrary, "kept with $from, opened by $card")
        assertEquals(listOf(episode(1)), page.watched(), "kept with $from, opened by $card")
        assertEquals(40.0, play(page, episode(2), 60.0), "kept with $from, opened by $card")
        mark(page, episode(4))
        use(from)
        val back = page(card)
        assertEquals(listOf(episode(1), episode(4)), back.watched(), "back with $from, opened by $card")
        assertEquals(60.0, play(back, episode(2), 95.0), "back with $from, opened by $card")
        assertEquals(episode(3), item(from.show)?.state?.videoId)
        assertEquals(listOf(from.show), kept())
    }

    @Test
    fun aSeriesWithMarksAloneShowsThemWithTheOtherAddon() = switching(
        listOf(SHOW_TT, SHOW_TMDB),
        kept = { from -> mark(page(from.show), episode(1)) },
    ) { from, card ->
        val page = page(card)
        assertEquals(listOf(episode(1)), page.watched(), "kept with $from, opened by $card")
        mark(page, episode(2))
        use(from)
        val back = page(card)
        assertEquals(listOf(episode(1), episode(2)), back.watched(), "back with $from, opened by $card")
        back.act { markSeasonWatched(1, watched = false) }
        assertEquals(emptyList(), back.watched())
        use(from.other)
        assertEquals(emptyList(), page(card).watched(), "unmarked with $from, opened by $card")
        assertEquals(listOf(from.show), kept())
    }

    @Test
    fun aMovieGoesOnWithTheOtherAddon() = switching(
        listOf(FILM_TT, FILM_TMDB),
        kept = { from -> play(page(from.film, "movie"), FILM_TT, 40.0) },
    ) { from, card ->
        val page = page(card, "movie")
        assertEquals(40.0, play(page, FILM_TT, 60.0), "kept with $from, opened by $card")
        page.act { addToLibrary() }
        use(from)
        val back = page(card, "movie")
        assertEquals(true, back.state.value.inLibrary, "back with $from, opened by $card")
        assertEquals(60.0, play(back, FILM_TT, 70.0), "back with $from, opened by $card")
        assertEquals(listOf(from.film), kept())
    }

    /** Nothing was played, so the item says nothing of its title: its card's id is what finds it, or the IMDb id it is kept under. */
    @Test
    fun aTitleOnlyInTheLibraryIsThereWithTheOtherAddon() = runTest {
        for ((from, card) in listOf(Addon.TMDB to SHOW_TMDB, Addon.IMDB to SHOW_TT, Addon.IMDB to SHOW_TMDB)) {
            val t = World(this).start(from)
            with(t) { page(from.show).act { addToLibrary() } }
            t.use(from.other)
            val page = t.page(card)
            assertEquals(true, page.state.value.inLibrary, "added with $from, opened by $card")
            t.mark(page, episode(1))
            t.use(from)
            assertEquals(listOf(episode(1)), t.page(card).watched(), "back with $from, opened by $card")
            with(t) { t.page(card).act { removeFromLibrary() } }
            t.use(from.other)
            assertEquals(false, t.page(card).state.value.inLibrary)
            assertEquals(listOf(from.show), t.kept())
        }
    }

    /** Each addon's own item, from before they were one title's: the page shows the same one whichever addon answers. */
    @Test
    fun twoItemsOfATitleGoOnAsTheOneLastWatched() = runTest {
        for ((stale, current) in listOf(SHOW_TMDB to SHOW_TT, SHOW_TT to SHOW_TMDB)) {
            val t = World(this).start(Addon.TMDB)
            t.older(stale, watched = listOf(1), resting = 1)
            t.older(current, watched = listOf(1, 2), resting = 3)
            suspend fun shows(watched: List<Int>, why: String) {
                for (addon in Addon.entries) for (card in listOf(SHOW_TT, SHOW_TMDB)) {
                    t.use(addon)
                    assertEquals(watched.map(::episode), t.page(card).watched(), "$why: $current last watched, $addon, opened by $card")
                }
            }
            assertEquals(episode(2), t.item(stale)?.state?.videoId, "Continue Watching settled the other, the last one changed")
            shows(listOf(1, 2), "settled")
            t.library.upsertFromMeta(t.profile, MetaSnapshot(stale, "series", "Renamed", null, "poster"))
            shows(listOf(1, 2), "renamed")
            t.library.rewind(t.profile, stale)
            assertEquals(0L, t.item(stale)?.state?.timeOffset)
            shows(listOf(1, 2), "the other taken out of Continue Watching")
            val left = t.item(stale)
            t.mark(t.page(SHOW_TT), episode(4))
            shows(listOf(1, 2, 4), "marked")
            t.play(t.page(SHOW_TMDB), episode(3), 95.0)
            shows(listOf(1, 2, 3, 4), "played")
            assertEquals(left, t.item(stale), "the other is as it was")
        }
    }

    /** The other item can be behind what another device watched: a dismissal here doesn't write it, so sync keeps that. */
    @Test
    fun takingAnotherItemOutOfContinueWatchingWritesThatItemAlone() = runTest {
        val t = World(this).start(Addon.IMDB)
        t.older(SHOW_TMDB, watched = listOf(1), resting = 2)
        t.older(SHOW_TT, watched = listOf(1, 2), resting = 3)
        val key = RecordKey.LibraryItem(t.profile, SHOW_TT).recordId()
        suspend fun row() = t.w.data.sync.dirtyRecords(null, 100).single { it.recordId == key }.let { it.hlc to it.payload }
        val before = row()
        t.w.clock.now += 1_000
        t.library.rewind(t.profile, SHOW_TMDB)
        assertEquals(before, row())
        assertEquals(0L, t.item(SHOW_TMDB)?.state?.timeOffset)

        // A fifth episode comes out: the one taken out stays out.
        val released = Instant.fromEpochMilliseconds(t.w.clock.now) + 1.days
        val show = assertNotNull(t.w.graph.firstMeta(t.profile, "series", SHOW_TT))
        val fifth = Video(episode(5), released = released, seriesInfo = SeriesInfo(1, 5))
        val metas = listOf(SHOW_TT, SHOW_TMDB).map { MetaItem(MetaItemPreview(id = it, type = "series", name = "Show"), show.videos + fifth) }
        val back = newEpisodesUpNext(t.library.observeLibrary(t.profile).first(), metas, released + 1.days)
        assertEquals(emptyList(), back.map { it.id })

        // The title's own, taken out, comes back with it.
        t.library.rewind(t.profile, SHOW_TT)
        val own = newEpisodesUpNext(t.library.observeLibrary(t.profile).first(), metas, released + 1.days)
        assertEquals(listOf(SHOW_TT), own.map { it.id })
    }

    /** Another device watches the title's other item while an episode plays here: this playback stays on its item. */
    @Test
    fun aPlaybackKeepsItsItemAsAnotherOneIsWatchedElsewhere() = runTest {
        for (seconds in listOf(60.0, 95.0)) {
            val t = World(this).start(Addon.IMDB)
            t.older(SHOW_TMDB, watched = listOf(1), resting = 4)
            t.older(SHOW_TT, watched = listOf(1), resting = 2)
            var synced: LibraryItem? = null
            t.play(t.page(SHOW_TT), episode(2), seconds) {
                t.w.clock.now += 1_000
                t.library.recordProgress(t.profile, SHOW_TMDB, episode(4), 50_000, 100_000)
                synced = t.item(SHOW_TMDB)
            }
            assertEquals(assertNotNull(synced), t.item(SHOW_TMDB), "played to $seconds")
            val expected = if (seconds < 90) episode(2) to 60_000L else episode(3) to 1L
            assertEquals(expected, t.item(SHOW_TT)?.state?.let { it.videoId to it.timeOffset }, "played to $seconds")
        }
    }

    /** Marked by each addon's own card, before the two were one title's. */
    @Test
    fun unmarkingAMovieUnmarksEveryItemOfIt() = runTest {
        val t = World(this).start(Addon.TMDB)
        for (id in listOf(FILM_TT, FILM_TMDB)) {
            t.w.clock.now += 1_000
            t.library.markWatched(t.profile, MetaSnapshot(id, "movie", "Film", null, "poster"), watched = true)
        }
        val page = t.page(FILM_TMDB, "movie")
        assertEquals(true, page.state.value.watched)
        with(t) { page.act { markWatched(false) } }
        assertEquals(false, page.state.value.watched)
        assertEquals(listOf(0L, 0L), listOf(FILM_TT, FILM_TMDB).map { t.item(it)?.state?.timesWatched })
    }

    /** An anime list's entry can be one season of the title that answers for it. */
    @Test
    fun anAnimeListsEntryIsNotTheTitleAnsweredForIt() = runTest {
        for (asked in listOf("kitsu:9", "mal:9", "anilist:9", "anidb:9")) {
            val t = World(this).start(Addon.IMDB)
            t.answer(Addon.IMDB, "series", asked, """{"id":"$SHOW_TT","type":"series","name":"Show","imdb_id":"$SHOW_TT","videos":${videos()}}""")
            t.library.addToLibrary(t.profile, MetaSnapshot(asked, "series", "Show", null, "poster"))
            val before = t.item(asked)
            val page = t.page(asked)
            assertEquals(false, page.state.value.inLibrary, asked)
            t.mark(page, episode(1))
            assertEquals(before, t.item(asked), asked)
            assertEquals(listOf(SHOW_TT), t.kept(), asked)
        }
    }

    /** Added from a card with another id than the title's history is kept under. */
    @Test
    fun aTitleAddedUnderAnotherIdKeepsItsHistory() = runTest {
        val t = World(this).start(Addon.TMDB)
        t.older(SHOW_TT, watched = listOf(1, 2), resting = 3)
        t.w.clock.now += 1_000
        t.library.addToLibrary(t.profile, MetaSnapshot(SHOW_TMDB, "series", "Show", null, "poster"))
        for (addon in Addon.entries) {
            t.use(addon)
            assertEquals(listOf(episode(1), episode(2)), t.page(SHOW_TMDB).watched(), "$addon")
        }
    }

    /** An answer of another id of the same kind is another title's, whatever it plays. */
    @Test
    fun anAnswerOfAnotherIdOfTheSameKindTouchesNothing() = runTest {
        val t = World(this).start(Addon.TMDB)
        t.answer(Addon.TMDB, "series", "tmdb:1", """{"id":"tmdb:2","type":"series","name":"Other","behaviorHints":{"defaultVideoId":"tmdb:1"},"videos":${videos("tmdb:1")}}""")
        t.library.addToLibrary(t.profile, MetaSnapshot("tmdb:1", "series", "Asked for", null, "poster"))
        val before = t.item("tmdb:1")
        val page = t.page("tmdb:1")
        assertEquals(false, page.state.value.inLibrary)
        t.mark(page, "tmdb:1:1:1")
        t.play(page, "tmdb:1:1:2", 40.0)
        with(t) {
            page.act { addToLibrary() }
            page.act { removeFromLibrary() }
        }
        assertEquals(before, t.item("tmdb:1"))
        assertEquals("tmdb:1:1:2", t.item("tmdb:2")?.state?.videoId)
    }

    /** What rests on a like id, on a season's list entry or on a collection's movie isn't the title's; its own item is. */
    @Test
    fun onlyTheTitlesOwnItemIsPicked() = runTest {
        val t = World(this).start(Addon.IMDB)
        suspend fun kept(id: String, type: String, videoId: String) {
            t.w.clock.now += 1_000
            t.library.upsertFromMeta(t.profile, MetaSnapshot(id, type, id, null, "poster"))
            t.library.recordProgress(t.profile, id, videoId, 30_000, 100_000)
        }
        kept(SHOW_TMDB, "series", episode(2))
        kept(FILM_TMDB, "movie", FILM_TT)
        val others = listOf(
            Triple("tmdb:201", "series", "${SHOW_TT}0:1:2"),
            Triple("tmdb:202", "series", "tt200000:1:2"),
            Triple("kitsu:9", "series", episode(2)),
            Triple("ctmdb:301", "movie", FILM_TT),
            Triple("tmdb:302", "movie", "${FILM_TT}0"),
        )
        others.forEach { (id, type, videoId) -> kept(id, type, videoId) }
        val before = others.map { t.item(it.first) }
        assertEquals(30.0, t.play(t.page(SHOW_TT), episode(2), 50.0))
        assertEquals(30.0, t.play(t.page(FILM_TT, "movie"), FILM_TT, 50.0))
        assertEquals(before, others.map { t.item(it.first) })
        assertEquals(listOf(50_000L, 50_000L), listOf(SHOW_TMDB, FILM_TMDB).map { t.item(it)?.state?.timeOffset })
        assertEquals(listOf(SHOW_TMDB, FILM_TMDB), t.kept())
    }
}
