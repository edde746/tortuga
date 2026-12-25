package com.edde746.tortuga.addons

import com.edde746.tortuga.model.Descriptor
import com.edde746.tortuga.model.Manifest
import com.edde746.tortuga.model.MetaItem
import com.edde746.tortuga.model.MetaItemPreview
import com.edde746.tortuga.model.Stream
import com.edde746.tortuga.model.StreamSource
import com.edde746.tortuga.model.Video
import com.edde746.tortuga.model.transportUrl
import com.edde746.tortuga.net.AddonResponseCache
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class AddonAggregatorTest {
    private val movie = "tt0111161"

    @Test
    fun statesKeepInstalledOrderAndFailuresStayPerAddon() = runTest {
        val client = mockClient { request ->
            when (request.url.host) {
                "slow.example.com" -> {
                    delay(3_000)
                    json(streamsBody("https://cdn.example.com/a.mkv", "https://cdn.example.com/b.mkv"))
                }
                "broken.example.com" -> json("{}", HttpStatusCode.InternalServerError)
                "garbage.example.com" -> json("<html>")
                "confused.example.com" -> json("""{"meta":{"id":"$movie","type":"movie","name":"x"}}""")
                "empty.example.com" -> json("""{"streams":[]}""")
                else -> {
                    delay(60_000)
                    json(streamsBody("https://cdn.example.com/late.mkv"))
                }
            }
        }
        val addons = listOf("slow", "broken", "garbage", "confused", "empty", "hanging").map { streamAddon(it) }
        val aggregator = AddonAggregator(AddonTransport(client, parseDispatcher = StandardTestDispatcher(testScheduler)), perAddonTimeout = 10.seconds)

        val emissions = aggregator.streams(addons, "movie", movie).toList()

        assertEquals(1 + addons.size, emissions.size)
        assertTrue(emissions.first().all { it.state == Loadable.Loading })
        val last = emissions.last()
        assertEquals(addons, last.map { it.addon })
        val ready = last[0].state as Loadable.Ready
        assertEquals(2, ready.content.size)
        assertEquals(
            listOf(
                AddonError.Http(500).toString(),
                "InvalidResponse",
                AddonError.UnexpectedResponse("streams", "meta").toString(),
                AddonError.EmptyContent.toString(),
                AddonError.Timeout.toString(),
            ),
            last.drop(1).map { it.state.describe() },
        )
        // Partial results: the slow addon's streams arrived before the hanging one gave up.
        val slowReadyAt = emissions.indexOfFirst { it[0].state is Loadable.Ready }
        assertTrue(emissions[slowReadyAt][5].state == Loadable.Loading)
        assertEquals(10_000, currentTime)
    }

    /** Cinemeta's answer for a title it hasn't is `{}`; for anything but a title that says nothing, and fails. */
    @Test
    fun anEmptyObjectIsNoTitleAndAnUnreadableAnswerToTheRest() = runTest {
        var body = "{}"
        val aggregator = AddonAggregator(AddonTransport(mockClient { json(body) }, parseDispatcher = StandardTestDispatcher(testScheduler)))
        val addon = Descriptor(
            Manifest.decode("""{"id":"org.example.all","version":"1.0.0","name":"All","types":["movie"],"resources":["meta","stream","subtitles"],"idPrefixes":["tt"]}"""),
            "https://all.example.com/manifest.json".transportUrl(),
        )
        suspend fun meta() = aggregator.meta(listOf(addon), "movie", movie).last().single().state.describe()

        assertEquals(AddonError.EmptyContent.toString(), meta())
        assertEquals("InvalidResponse", aggregator.streams(listOf(addon), "movie", movie).last().single().state.describe())
        assertEquals("InvalidResponse", aggregator.subtitles(listOf(addon), "movie", movie).last().single().state.describe())
        for (unreadable in listOf("""{"error":"down"}""", "[]", "<html>", "")) {
            body = unreadable
            assertEquals("InvalidResponse", meta(), unreadable)
        }
    }

    @Test
    fun concurrencyIsCappedAndTimeoutStartsWithTheRequest() = runTest {
        var running = 0
        var maxRunning = 0
        val client = mockClient {
            running++
            maxRunning = maxOf(maxRunning, running)
            delay(1_000)
            running--
            json(streamsBody("https://cdn.example.com/a.mkv"))
        }
        val addons = (1..6).map { streamAddon("addon$it") }
        // Each request takes 1 s, under the 1.5 s timeout, though the last pair waits 2 s for a permit.
        val aggregator = AddonAggregator(
            AddonTransport(client, parseDispatcher = StandardTestDispatcher(testScheduler)),
            concurrency = 2,
            perAddonTimeout = 1.5.seconds,
        )

        val last = aggregator.streams(addons, "movie", movie).toList().last()

        assertEquals(2, maxRunning)
        assertEquals(3_000, currentTime)
        assertTrue(last.all { it.state is Loadable.Ready })
    }

    /** An addon whose every search list hangs leaves room for the addons after it. */
    @Test
    fun oneAddonsRequestsLeaveRoomForTheOthers() = runTest {
        val client = mockClient { request ->
            if (request.url.host == "many.example.com") delay(60_000)
            json("""{"metas":[{"id":"tt1","type":"movie","name":"One"}]}""")
        }
        fun catalogs(name: String, count: Int) = Descriptor(
            Manifest.decode(
                """{"id":"org.example.$name","version":"1.0.0","name":"$name","types":["movie"],"resources":["catalog"],"catalogs":[""" +
                    (1..count).joinToString(",") { """{"type":"movie","id":"c$it"}""" } + "]}",
            ),
            "https://$name.example.com/manifest.json".transportUrl(),
        )
        val plan = AggrRequest.board().plan(listOf(catalogs("many", 9), catalogs("one", 1)))
        val aggregator = AddonAggregator(AddonTransport(client, parseDispatcher = StandardTestDispatcher(testScheduler)))
        aggregator.load(plan, ContentKind.METAS).first { states -> states.last().state is Loadable.Ready }
        assertEquals(0, currentTime)
    }

    /** The Streams list waits a minute for a slow addon; everything else, automatic play included, half that. */
    @Test
    fun onlyTheStreamsListWaitsAMinuteForAnAddon() = runTest {
        val client = mockClient {
            delay(45_000)
            json(streamsBody("https://cdn.example.com/a.mkv"))
        }
        val aggregator = AddonAggregator(AddonTransport(client, parseDispatcher = StandardTestDispatcher(testScheduler)))
        val addons = listOf(streamAddon("a"))
        assertEquals(Loadable.Error(AddonError.Timeout), aggregator.streams(addons, "movie", movie).last().single().state)
        assertEquals(30_000, currentTime)
        assertEquals(Loadable.Ready(1, sent = 1), aggregator.streams(addons, "movie", movie) { _, streams -> streams.size }.last().single().state)
    }

    /** `staleError` covers an addon that hangs as it does one that fails. */
    @Test
    fun anAddonThatHangsGivesTheEarlierAnswerItAllows() = runTest {
        var hanging = false
        val client = mockClient {
            if (hanging) delay(120_000)
            json(streamsBody("https://cdn.example.com/a.mkv", extra = ""","cacheMaxAge":0,"staleError":3600"""))
        }
        val aggregator = AddonAggregator(AddonTransport(client, AddonResponseCache(), backgroundScope, StandardTestDispatcher(testScheduler)))
        val addons = listOf(streamAddon("a"))
        val answer = aggregator.streams(addons, "movie", movie).last()
        hanging = true
        assertEquals(answer, aggregator.streams(addons, "movie", movie).last())
        assertEquals(30_000, currentTime)
    }

    @Test
    fun droppedItemsAreReported() = runTest {
        val client = mockClient { json("""{"streams":[{"url":"https://cdn.example.com/a.mkv"},{"name":"no source"},42]}""") }
        val transport = AddonTransport(client, parseDispatcher = StandardTestDispatcher(testScheduler))
        val last = AddonAggregator(transport).streams(listOf(streamAddon("a")), "movie", movie).toList().last()
        val ready = last.single().state as Loadable.Ready
        assertEquals(1, ready.content.size)
        assertEquals(2, ready.dropped)
    }

    @Test
    fun anAnswerWhoseEveryItemIsMalformedIsAFailureNotNothingAndIsntKept() = runTest {
        var requests = 0
        val client = mockClient {
            requests++
            json("""{"streams":[{"name":"no source"},42],"cacheMaxAge":3600}""")
        }
        val transport = AddonTransport(client, AddonResponseCache(), parseDispatcher = StandardTestDispatcher(testScheduler))
        val aggregator = AddonAggregator(transport)
        repeat(2) { ask ->
            val state = aggregator.streams(listOf(streamAddon("a")), "movie", movie).toList().last().single().state
            val error = assertIs<AddonError.InvalidResponse>((state as? Loadable.Error)?.error, "ask ${ask + 1}: $state")
            assertEquals("all 2 elements malformed, the first: stream has no valid source", error.detail)
        }
        assertEquals(2, requests, "the failure isn't kept: asking again asks the addon")
    }

    @Test
    fun noApplicableAddonEmitsAnEmptyList() = runTest {
        val client = mockClient { error("no request expected") }
        val transport = AddonTransport(client, parseDispatcher = StandardTestDispatcher(testScheduler))
        val emissions = AddonAggregator(transport).streams(listOf(streamAddon("a", """["movie"]""")), "series", "tt1:1:1").toList()
        assertEquals(listOf(emptyList()), emissions)
    }

    /** A title still open once its addon is switched off: the streams it came with go with the addon. */
    @Test
    fun aTitlesOwnStreamsAreOfferedOnlyWhileItsAddonIsOn() = runTest {
        val sender = streamAddon("sender", """["channel"]""")
        val other = streamAddon("other")
        val video = Video(id = "ch1:v1", title = "A video", streams = listOf(Stream(StreamSource.Url("https://cdn.example.com/v1.mp4"))))
        val title = MetaItem(MetaItemPreview(id = "ch1", type = "movie", name = "A channel"), listOf(video), addon = sender)
        val client = mockClient { json(streamsBody("https://cdn.example.com/a.mkv")) }
        val aggregator = AddonAggregator(AddonTransport(client, parseDispatcher = StandardTestDispatcher(testScheduler)))
        suspend fun plain(addons: List<Descriptor>) = aggregator.streams(addons, title, video.id).last().map { it.addon }
        suspend fun prepared(addons: List<Descriptor>) = aggregator.streams(addons, title, video.id) { _, streams -> streams.size }.last().map { it.addon }

        assertEquals(listOf(sender, other), plain(listOf(sender, other)))
        assertEquals(listOf(sender, other), prepared(listOf(sender, other)))
        assertEquals(listOf(other), plain(listOf(other)))
        assertEquals(listOf(other), prepared(listOf(other)))
    }

    @Test
    fun aCachedAnswerIsPreparedWhereItIsCollected() = runTest {
        val client = mockClient { json(streamsBody("https://cdn.example.com/a.mkv", extra = ""","cacheMaxAge":60""")) }
        val parse = CountingDispatcher(StandardTestDispatcher(testScheduler))
        val aggregator = AddonAggregator(AddonTransport(client, AddonResponseCache(), parseDispatcher = parse))
        val addons = listOf(streamAddon("a"))
        val plan = AggrRequest.streams("movie", movie).plan(addons)
        fun counts() = aggregator.load(plan, ContentKind.STREAMS) { _, streams -> streams.size }

        assertEquals(Loadable.Ready(1, sent = 1), counts().toList().last().single().state)
        assertTrue(parse.dispatches > 0, "a fetched answer is read and decoded on the parse dispatcher")
        parse.dispatches = 0
        // The cached answer comes in the first emission, prepared where the flow is collected.
        assertEquals(listOf(listOf<Loadable<Int>>(Loadable.Ready(1, sent = 1))), counts().toList().map { states -> states.map { it.state } })
        assertEquals(0, parse.dispatches)
        // Streams with a prepare (their badges) prepare a cached answer on the parse dispatcher all the same.
        aggregator.streams(addons, "movie", movie) { _, streams -> streams.size }.toList()
        assertTrue(parse.dispatches > 0)
    }

    private class CountingDispatcher(private val inner: CoroutineDispatcher) : CoroutineDispatcher() {
        var dispatches = 0

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            dispatches++
            inner.dispatch(context, block)
        }
    }

    /** Error variants compared by kind where the detail is free text. */
    private fun Loadable<*>.describe(): String = when (this) {
        is Loadable.Error -> when (val e = error) {
            is AddonError.InvalidResponse -> "InvalidResponse"
            else -> e.toString()
        }
        else -> toString()
    }
}
