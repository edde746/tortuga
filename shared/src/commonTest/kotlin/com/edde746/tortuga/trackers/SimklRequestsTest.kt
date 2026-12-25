package com.edde746.tortuga.trackers

import dev.edde746.trackers.ExternalIds
import dev.edde746.trackers.TrackerService.SIMKL
import dev.edde746.trackers.catalog.TrackerCatalogSource
import dev.edde746.trackers.ratings.RatingTitle
import dev.edde746.trackers.simkl.SimklProvider
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes

/** What the app asks of Simkl, which throttles and blocks apps that fetch again what hasn't changed. */
class SimklRequestsTest {
    private val fixtures = mutableListOf<TrackerFixture>()

    @AfterTest
    fun close() = fixtures.forEach { it.close() }

    /** A Simkl with one film on plan-to-watch; [requests] is every path it was asked. */
    private class Simkl(scope: TestScope) {
        val requests = mutableListOf<String>()
        var listedAt = "2026-01-01T00:00:00Z"
        var titles = listOf("The Shawshank Redemption" to "tt0111161")

        val client = HttpClient(
            MockEngine.create {
                dispatcher = StandardTestDispatcher(scope.testScheduler)
                addHandler { request ->
                    val path = request.url.encodedPath
                    requests += path
                    if (path == "/redirect") {
                        return@addHandler respond("", HttpStatusCode.MovedPermanently, headersOf(HttpHeaders.Location, "https://simkl.com/movies/53536/the-shawshank-redemption"))
                    }
                    val body = when (path) {
                        "/sync/activities" -> """{"movies":{"plantowatch":"$listedAt","removed_from_list":null},"tv_shows":{"plantowatch":null},"anime":{}}"""
                        "/sync/all-items/movies/plantowatch" ->
                            titles.joinToString(",", """{"movies":[""", "]}") { (name, imdb) -> """{"movie":{"title":"$name","year":1994,"ids":{"simkl":53536,"imdb":"$imdb"}}}""" }
                        "/movies/53536" -> """{"ratings":{"simkl":{"rating":9.1,"votes":4000}}}"""
                        else -> "{}"
                    }
                    respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
                }
            },
        )

        /** The paths asked since the last call. */
        fun asked(): List<String> = requests.toList().also { requests.clear() }
    }

    private suspend fun TestScope.connected(simkl: Simkl): TrackerFixture {
        val f = TrackerFixture(this, services = emptyList(), realProviders = listOf(SimklProvider(trackerSetup(simkl.client), "client-id"))).also { fixtures += it }
        f.connect(SIMKL)
        simkl.asked()
        return f
    }

    /** What the Board's two Simkl rows show. */
    private suspend fun rows(hub: TrackerHub, profileId: String): List<List<String>> {
        val source: TrackerCatalogSource = hub.accounts.catalogSources(profileId).first().single()
        return source.catalogs().map { catalog -> source.page(catalog, cursor = null).items.map { "${it.name} ${it.year} ${it.ids.imdb} ${it.anime?.simkl}" } }
    }

    @Test
    fun theListsAreFetchedAgainOnlyOnceTheyChanged() = runTest {
        val simkl = Simkl(this)
        val f = connected(simkl)
        val shawshank = "The Shawshank Redemption 1994 tt0111161 53536"
        assertEquals(listOf(listOf(shawshank), emptyList()), rows(f.hub, f.profileId))
        val lists = simkl.asked()
        assertEquals("/sync/activities", lists.first())
        assertEquals(1, lists.count { it == "/sync/activities" }, "one answer serves both rows")

        // The next launch.
        assertEquals(listOf(listOf(shawshank), emptyList()), rows(f.newHub(), f.profileId))
        assertEquals(listOf("/sync/activities"), simkl.asked())

        // A film put on the list elsewhere: its row alone is fetched.
        simkl.listedAt = "2026-01-02T00:00:00Z"
        simkl.titles += "Dune" to "tt1160419"
        f.advance(1.minutes)
        assertEquals(listOf(shawshank, "Dune 1994 tt1160419 53536"), rows(f.hub, f.profileId).first())
        assertEquals(emptyList(), simkl.asked().filter { "shows" in it })
    }

    @Test
    fun aCollectionsFilmsAndSeriesOfOneListIdAreKeptApart() = runTest {
        val simkl = Simkl(this)
        val f = connected(simkl)
        suspend fun titles(hub: TrackerHub) = hub.accounts.catalogSources(f.profileId).first().single().let { source ->
            source.catalogs().map { catalog -> source.page(catalog.copy(id = "plantowatch"), cursor = null).items.map { it.name } }
        }
        val expected = listOf(listOf("The Shawshank Redemption"), emptyList())
        assertEquals(expected, titles(f.hub))
        simkl.asked()

        assertEquals(expected, titles(f.newHub()))
        assertEquals(listOf("/sync/activities"), simkl.asked())
    }

    @Test
    fun anotherAccountsListIsNotShown() = runTest {
        val simkl = Simkl(this)
        val f = connected(simkl)
        rows(f.hub, f.profileId)
        f.hub.accounts.disconnect(f.profileId, SIMKL)
        simkl.titles = listOf("Dune" to "tt1160419")
        f.connect(SIMKL)
        assertEquals(listOf("Dune 1994 tt1160419 53536"), rows(f.hub, f.profileId).first())
    }

    @Test
    fun aTitlesSimklPageIsLookedUpOnce() = runTest {
        val simkl = Simkl(this)
        val f = connected(simkl)
        val title = RatingTitle(movie = true, ids = ExternalIds(imdb = "tt0111161"))
        val scores = f.hub.accounts.ratingsSources(f.profileId).first().single().ratings(title)
        assertEquals(listOf(9.1), scores.map { it.value })
        assertEquals(listOf("/redirect", "/movies/53536"), simkl.asked())

        assertEquals(scores, f.newHub().accounts.ratingsSources(f.profileId).first().single().ratings(title))
        assertEquals(listOf("/movies/53536"), simkl.asked())
    }
}
