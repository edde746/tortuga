package com.edde746.tortuga.presentation.detail

import com.edde746.tortuga.addons.AddonAggregator
import com.edde746.tortuga.addons.AddonTransport
import com.edde746.tortuga.addons.json
import com.edde746.tortuga.app.BuildFlavor
import com.edde746.tortuga.data.LocalData
import com.edde746.tortuga.data.inMemoryDatabase
import com.edde746.tortuga.data.library.MetaSnapshot
import com.edde746.tortuga.data.settings.AutoPlayMode
import com.edde746.tortuga.data.settings.ProfileSetting
import com.edde746.tortuga.data.sync.HybridClock
import com.edde746.tortuga.model.DeepLink
import com.edde746.tortuga.model.Descriptor
import com.edde746.tortuga.model.Manifest
import com.edde746.tortuga.model.MetaItem
import com.edde746.tortuga.model.MetaItemPreview
import com.edde746.tortuga.model.StreamSource
import com.edde746.tortuga.model.transportUrl
import com.edde746.tortuga.net.NetworkState
import com.edde746.tortuga.playback.resolve.FakeHttp
import com.edde746.tortuga.playback.session.PlayPurpose
import com.edde746.tortuga.playback.session.PlayRequest
import com.edde746.tortuga.playback.session.StreamAutoPicker
import com.edde746.tortuga.presentation.menu.MediaAction
import com.edde746.tortuga.presentation.navigation.DetailVideoAction
import com.edde746.tortuga.presentation.navigation.Route
import com.edde746.tortuga.presentation.profiles.ParentCheck
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

/** The Detail store over what a meta addon may send beyond Cinemeta's fields: default videos, live titles, carried streams, old names. */
class DetailStoreMetaFieldsTest {
    private fun metaAddon(name: String) = Descriptor(
        Manifest.decode(
            """{"id":"org.example.$name","version":"1.0.0","name":"$name","types":["channel","tv","movie"],"resources":["meta"],"idPrefixes":["ch","tv","tt"]}""",
        ),
        "https://$name.example.com/manifest.json".transportUrl(),
    )

    private val meta = metaAddon("meta")
    private val broken = metaAddon("broken")

    private class Host : DetailHost {
        val streams = mutableListOf<String>()
        val played = mutableListOf<PlayRequest>()
        val urls = mutableListOf<String>()
        val links = mutableListOf<DeepLink>()

        override fun openStreams(meta: MetaItem, videoId: String, notice: String?, fromStart: Boolean) {
            streams += "${meta.id}/$videoId"
        }

        override fun openDownloadStreams(meta: MetaItem, videoId: String) = Unit

        override fun openKeepSynced() = Unit

        override fun play(request: PlayRequest) {
            played += request
        }

        override fun openUrl(url: String) {
            urls += url
        }

        override fun openDeepLink(link: DeepLink) {
            links += link
        }

        override fun showTitle(entryId: String, title: Route.Detail, preview: MetaItemPreview?) = true

        override fun openMeta(type: String, id: String, preview: MetaItemPreview?) = Unit

        override fun openDetail(type: String, id: String, videoId: String?, action: DetailVideoAction) = Unit

        override fun askParent(check: ParentCheck, onUnlocked: suspend () -> Unit) = Unit
    }

    private class Fixture(private val scope: TestScope, private val addons: List<Descriptor>) {
        val data = LocalData(inMemoryDatabase(), { NOW }, StandardTestDispatcher(scope.testScheduler), HybridClock.DEFAULT_MAX_DRIFT_MILLIS)
        val http = FakeHttp(scope) { request ->
            val path = request.url.encodedPath
            when (request.url.host) {
                "meta.example.com" -> METAS.entries.firstOrNull { path.endsWith("/${it.key}.json") }?.let { json(it.value) }
                    ?: respond("", HttpStatusCode.NotFound)
                else -> respond("", HttpStatusCode.InternalServerError)
            }
        }
        val host = Host()
        val aggregator = AddonAggregator(AddonTransport(http.client, parseDispatcher = StandardTestDispatcher(scope.testScheduler)))

        fun store(
            type: String,
            id: String,
            sharing: Boolean = true,
            videoAction: DetailVideoAction = DetailVideoAction.STREAMS,
            opensVideoInOtherApps: Boolean = true,
        ) = DetailStore(
            profileId = "p",
            type = type,
            id = id,
            videoId = null,
            shownVideoId = null,
            aggregator = aggregator,
            installedAddons = { addons },
            library = data.library,
            streamHistory = data.streamHistory,
            settings = data.settings.observe("p"),
            autoPicker = StreamAutoPicker(aggregator, data.streamHistory),
            host = host,
            clock = object : Clock {
                override fun now() = Instant.fromEpochMilliseconds(NOW)
            },
            parentScope = scope.backgroundScope,
            network = MutableStateFlow(NetworkState.ONLINE),
            sharing = sharing,
            videoAction = videoAction,
            opensVideoInOtherApps = opensVideoInOtherApps,
        )
    }

    private val PlayRequest.url get() = (stream.stream.source as StreamSource.Url).url

    @Test
    fun aDefaultVideoIsWhatPlayPlaysEvenWhenTheTitleListsVideos() = runTest {
        val store = Fixture(this, listOf(meta)).store("channel", "ch1")
        runCurrent()
        val action = store.state.value.primaryAction
        assertEquals(Triple("Play", "ch1:v2", false), action?.let { Triple(it.label, it.videoId, it.resume) })
    }

    @Test
    fun aLiveChannelPlaysItsOwnIdWhateverProgrammesItLists() = runTest {
        val store = Fixture(this, listOf(meta)).store("tv", "tv1")
        runCurrent()
        // The fixture's one addon serves no streams: nothing can be found.
        assertEquals(DetailPrimaryAction("Play", "tv1", resume = false, episodeTitle = null, progress = null, noStreams = "No streams found"), store.state.value.primaryAction)
    }

    @Test
    fun aLiveTitlesVideoNeverResumesSoItsPressOpensItsListAndItsMenuOffersNoOther() = runTest {
        val f = Fixture(this, listOf(meta))
        f.data.settings.set("p", ProfileSetting.StreamAutoPlay, AutoPlayMode.OFF)
        f.data.library.upsertFromMeta("p", MetaSnapshot("tv1", "tv", "A station", null, "poster"))
        f.data.library.recordProgress("p", "tv1", "tv1:news", 754_000, 3_900_000)
        val store = f.store("tv", "tv1")
        runCurrent()
        assertEquals(listOf(MediaAction.MARK_WATCHED), store.state.value.episodes.single { it.videoId == "tv1:news" }.menu.map { it.action })
        store.openEpisode("tv1:news")
        runCurrent()
        assertEquals(listOf("tv1/tv1:news"), f.host.streams)
    }

    @Test
    fun aChannelsVideosOfferTheirStreamsWithAutoPlayOnThoughTheTitleHasNothingToPlay() = runTest {
        val f = Fixture(this, listOf(meta))
        f.data.settings.set("p", ProfileSetting.StreamAutoPlay, AutoPlayMode.FIRST_MATCH)
        val store = f.store("channel", "ch2")
        runCurrent()
        assertNull(store.state.value.primaryAction)
        assertEquals(listOf(MediaAction.MARK_WATCHED, MediaAction.CHOOSE_STREAM), store.state.value.episodes.single().menu.map { it.action })
    }

    @Test
    fun aFilmListingItselfIsAFilmNotASeries() = runTest {
        val f = Fixture(this, listOf(meta))
        val store = f.store("movie", "chfilm")
        runCurrent()
        val state = store.state.value
        assertFalse(state.hasEpisodes)
        assertEquals("Play" to "chfilm", state.primaryAction?.let { it.label to it.videoId })
        store.markWatched(true)
        runCurrent()
        assertTrue(store.state.value.watched)
    }

    @Test
    fun aLiveChannelsProgrammesAreNotItsEpisodes() = runTest {
        val store = Fixture(this, listOf(meta)).store("tv", "tvlive")
        runCurrent()
        assertFalse(store.state.value.hasEpisodes)
        assertEquals("tvlive", store.state.value.primaryAction?.videoId)
    }

    /** IMDb's score is one linked to IMDb, which opens the title there by whichever IMDb id the addon gives. */
    @Test
    fun onlyAnImdbLinkIsImdbsScoreAndItOpensTheTitleThere() = runTest {
        val f = Fixture(this, listOf(meta))
        val other = f.store("movie", "chfilm")
        val dice = f.store("movie", "chdice")
        runCurrent()
        assertEquals(emptyList(), (other.state.value.body as DetailBody.Page).header.ratings)
        dice.openLink(assertNotNull((dice.state.value.body as DetailBody.Page).header.ratings.single().linkId))
        assertEquals(listOf("https://www.imdb.com/title/tt0111161/"), f.host.urls)
    }

    /** Cinemeta has no catalog of the type: the genre's name shows, opening nothing. */
    @Test
    fun aGenreWithoutACatalogIsNoLink() = runTest {
        val store = Fixture(this, listOf(meta)).store("tv", "tvlive")
        runCurrent()
        val header = (store.state.value.body as DetailBody.Page).header
        assertEquals(emptyList(), header.linkGroups)
        assertEquals("\u2068News\u2069", header.infoLine)
        assertEquals(DetailFact("Genres", "\u2068News\u2069", linked = false), header.facts.single { it.label == "Genres" })
    }

    @Test
    fun autoPlayPlaysTheStreamTheTitleCarriesForItsVideoWithNoStreamAddon() = runTest {
        val f = Fixture(this, listOf(meta))
        f.data.settings.set("p", ProfileSetting.StreamAutoPlay, AutoPlayMode.FIRST_MATCH)
        val store = f.store("channel", "ch1")
        runCurrent()
        store.play()
        runCurrent()
        val played = f.host.played.single()
        assertEquals(listOf("ch1:v2", "https://cdn.example/v2.mp4", "meta"), listOf(played.videoId, played.url, played.stream.addonName))
        assertEquals(emptyList(), f.host.streams, "no list: the carried stream settles it")
    }

    @Test
    fun oldCastAndDirectorNamesAndActorLinksAreCast() = runTest {
        val f = Fixture(this, listOf(meta))
        val old = f.store("movie", "tt5")
        runCurrent()
        val header = (old.state.value.body as DetailBody.Page).header
        assertEquals(
            listOf("Cast" to listOf("Ann Actor", "Bo Actor"), "Directors" to listOf("Di Rector")),
            header.linkGroups.map { group -> group.title to group.links.map { it.label } },
        )
        assertEquals(
            listOf("Cast" to "\u2068Ann Actor\u2069, \u2068Bo Actor\u2069", "Directors" to "\u2068Di Rector\u2069"),
            header.facts.filter { it.linked }.map { it.label to it.value },
            "each name isolated",
        )
        old.openLink(header.linkGroups[0].links[1].id)
        assertEquals(listOf<DeepLink>(DeepLink.Search("Bo Actor")), f.host.links)

        val channel = f.store("channel", "ch1")
        runCurrent()
        val cast = (channel.state.value.body as DetailBody.Page).header.linkGroups.single { it.title == "Cast" }
        assertEquals(listOf("Ann Actor"), cast.links.map { it.label }, "an `actors` link")
    }

    @Test
    fun anEmptyOrNullMetaMeansTheAddonHasntTheTitle() = runTest {
        val f = Fixture(this, listOf(meta))
        for (id in listOf("tt6", "tt7")) {
            val store = f.store("movie", id)
            runCurrent()
            assertEquals("No addon has details for this title.", (store.state.value.body as? DetailBody.Failed)?.text, id)
            assertNull((store.state.value.body as? DetailBody.Failed)?.detail, id)
        }
    }

    @Test
    fun theInformationEndsWithTheAddonTheDetailsCameFromAndTheOnesThatFailed() = runTest {
        val shown = Fixture(this, listOf(broken, meta)).store("movie", "tt5")
        runCurrent()
        assertEquals(
            listOf(DetailFact("Details from", "meta", linked = false), DetailFact("Couldn't load from", "broken", linked = false)),
            (shown.state.value.body as DetailBody.Page).header.facts.takeLast(2),
        )

        val failed = Fixture(this, listOf(broken)).store("movie", "tt5")
        runCurrent()
        assertEquals("Couldn't load the details.", (failed.state.value.body as? DetailBody.Failed)?.text)
        assertEquals("\u2068broken\u2069: The addon returned an error (HTTP 500).", (failed.state.value.body as? DetailBody.Failed)?.detail, "the addon's name isolated")
    }

    @Test
    fun httpTrailersPlayInThePlayerAndYouTubeOnesOutside() = runTest {
        val f = Fixture(this, listOf(meta))
        val store = f.store("channel", "ch1")
        runCurrent()
        val state = store.state.value
        assertEquals(listOf("Trailer 1", "Trailer 2"), state.trailers.map { it.label })
        store.openTrailer(state.trailers[0].id)
        store.openTrailer(state.trailers[1].id)
        assertEquals(listOf("ch1" to "https://cdn.example/trailer.mp4"), f.host.played.map { it.videoId to it.url })
        assertTrue(f.host.played.all { it.purpose == PlayPurpose.TRAILER })
        assertEquals(listOf("https://www.youtube.com/watch?v=t1"), f.host.urls)
    }

    @Test
    fun amazonBuildsOfferOnlyTheTrailersThatPlayInThePlayer() = runTest {
        val f = Fixture(this, listOf(meta))
        val everywhere = f.store("channel", "ch1")
        val amazon = f.store("channel", "ch1", opensVideoInOtherApps = BuildFlavor.AMAZON.opensVideoInOtherApps)
        runCurrent()
        assertEquals(listOf("Trailer"), amazon.state.value.trailers.map { it.label })
        // Each trailer the other builds offer, the YouTube one too: the HTTP one plays, nothing opens outside.
        everywhere.state.value.trailers.forEach { amazon.openTrailer(it.id) }
        assertEquals(listOf("ch1" to "https://cdn.example/trailer.mp4"), f.host.played.map { it.videoId to it.url })
        assertEquals(emptyList(), f.host.urls)
    }

    @Test
    fun aCardsTrailerEntryPlaysTheTitlesFirstTrailerAndAnEpisodesMenuItsOwn() = runTest {
        val f = Fixture(this, listOf(meta))
        val store = f.store("channel", "ch1", videoAction = DetailVideoAction.TRAILER)
        runCurrent()
        assertEquals(listOf("ch1" to "https://cdn.example/trailer.mp4"), f.host.played.map { it.videoId to it.url })
        assertTrue(f.host.played.single().purpose == PlayPurpose.TRAILER)

        val episodes = store.state.value.episodes
        assertTrue(MediaAction.TRAILER in episodes.single { it.videoId == "ch1:v2" }.menu.map { it.action })
        assertFalse(MediaAction.TRAILER in episodes.single { it.videoId == "ch1:v1" }.menu.map { it.action }, "a video without trailers offers none")
        store.episodeMenuAction("ch1:v2", MediaAction.TRAILER)
        assertEquals("ch1:v2" to "https://cdn.example/v2-trailer.mp4", f.host.played.last().let { it.videoId to it.url })
        assertEquals(2, f.host.played.size)
        assertEquals(emptyList(), f.host.urls)
    }

    @Test
    fun shareSendsTheTitlesTortugaLinkNotTheAddonsAndTheWebsiteOpens() = runTest {
        val f = Fixture(this, listOf(meta))
        val store = f.store("channel", "ch1")
        runCurrent()
        val state = store.state.value
        // The addon's own `share` link (Stremio's page, for Cinemeta) is not what Share sends.
        assertEquals(DetailShare("https://usetortuga.app/t/channel/ch1?name=A%20channel", "Share", "Link copied."), state.share)
        val website = (state.body as DetailBody.Page).header.linkGroups.single { it.title == "Website" }.links.single()
        assertEquals("example.com/channel", website.label)
        store.openLink(website.id)
        assertEquals(listOf("https://www.example.com/channel/"), f.host.urls)

        val tv = f.store("channel", "ch1", sharing = false)
        runCurrent()
        assertNull(tv.state.value.share, "a TV doesn't share")

        // A title whose addon gives no `share` link has one all the same.
        val plain = f.store("movie", "tt5")
        runCurrent()
        assertEquals("https://usetortuga.app/t/movie/tt5?name=Old", plain.state.value.share?.url)
    }

    private companion object {
        /** 2026-09-21. */
        const val NOW = 1_790_000_000_000L

        val METAS = mapOf(
            "ch1" to """{"meta":{"id":"ch1","type":"channel","name":"A channel","behaviorHints":{"defaultVideoId":"ch1:v2"},
                "website":"https://www.example.com/channel/",
                "links":[{"name":"A channel","category":"share","url":"https://example.com/share/ch1"},
                    {"name":"Ann Actor","category":"actors","url":"stremio:///search?search=Ann%20Actor"}],
                "trailerStreams":[{"url":"https://cdn.example/trailer.mp4"},{"ytId":"t1"}],
                "videos":[{"id":"ch1:v1","title":"First","released":"2026-01-01T00:00:00.000Z"},
                    {"id":"ch1:v2","title":"Second","released":"2026-02-01T00:00:00.000Z",
                     "streams":[{"name":"Direct","url":"https://cdn.example/v2.mp4"}],
                     "trailers":[{"url":"https://cdn.example/v2-trailer.mp4"},{"ytId":"abc"}]}]}}""",
            "ch2" to """{"meta":{"id":"ch2","type":"channel","name":"Another channel","videos":[{"id":"ch2:v1","title":"First","released":"2026-01-01T00:00:00.000Z"}]}}""",
            "tv1" to """{"meta":{"id":"tv1","type":"tv","name":"A station","videos":[{"id":"tv1:news","title":"News"},{"id":"tv1:weather","title":"Weather"}]}}""",
            "tt5" to """{"meta":{"id":"tt5","type":"movie","name":"Old","cast":["Ann Actor"," Bo Actor "],"director":["Di Rector"]}}""",
            "tt6" to """{"meta":{}}""",
            // As Anime Kitsu sends a film: itself as its one episode, and its own site's score under IMDb's category.
            "chfilm" to """{"meta":{"id":"chfilm","type":"movie","name":"A film","videos":[{"id":"chfilm","title":"A film","season":1,"episode":1}],
                "links":[{"name":"8.1","category":"imdb","url":"https://kitsu.io/anime/1"}]}}""",
            // As TMDB Dice sends one: the IMDb id its default video's alone.
            "chdice" to """{"meta":{"id":"chdice","type":"movie","name":"A film","imdbRating":"9.3","behaviorHints":{"defaultVideoId":"tt0111161"}}}""",
            "tvlive" to """{"meta":{"id":"tvlive","type":"tv","name":"A station","behaviorHints":{"isLive":true,"hasScheduledVideos":true},
                "links":[{"name":"News","category":"Genres","url":"stremio:///discover/https%3A%2F%2Fv3-cinemeta.strem.io%2Fmanifest.json/tv/top?genre=News"}],
                "videos":[{"id":"tvlive:1","title":"Evening News","startTime":"2026-09-21T18:00:00.000Z","endTime":"2026-09-21T18:45:00.000Z"},
                    {"id":"tvlive:2","title":"Morning News","startTime":"2026-09-22T06:00:00.000Z","endTime":"2026-09-22T06:45:00.000Z"}]}}""",
            "tt7" to """{"meta":null}""",
        )
    }
}
