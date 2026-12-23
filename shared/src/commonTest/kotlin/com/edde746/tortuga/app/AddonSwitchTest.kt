package com.edde746.tortuga.app

import com.edde746.tortuga.addons.DefaultAddons
import com.edde746.tortuga.data.library.MetaSnapshot
import com.edde746.tortuga.model.DeepLink
import com.edde746.tortuga.model.ExtraValue
import com.edde746.tortuga.model.transportUrl
import com.edde746.tortuga.presentation.board.BoardBody
import com.edde746.tortuga.presentation.board.boardStore
import com.edde746.tortuga.presentation.calendar.CalendarBody
import com.edde746.tortuga.presentation.calendar.CalendarHost
import com.edde746.tortuga.presentation.calendar.calendarStore
import com.edde746.tortuga.presentation.calendar.newEpisodeCounts
import com.edde746.tortuga.presentation.detail.DetailBody
import com.edde746.tortuga.presentation.detail.detailStore
import com.edde746.tortuga.presentation.discover.DiscoverBody
import com.edde746.tortuga.presentation.discover.discoverStore
import com.edde746.tortuga.presentation.search.SearchBody
import com.edde746.tortuga.presentation.search.searchStore
import com.edde746.tortuga.strings.T
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** An installed addon's switch, across the app graph's real screens, player and library actions. */
class AddonSwitchTest {
    @Test
    fun anAddonTurnedOffIsAskedForNothingAndTurnedBackOnItIsAskedEverywhereAgain() = runTest {
        val w = everythingWorld()
        val p = w.data.profiles.create("Ann", null).id
        val registry = w.graph.addonRegistry(p)
        registry.install(EVERYTHING_URL.transportUrl(), watchActivity = true)
        registry.setEnabled(EVERYTHING_URL, false)
        runCurrent()

        val off = askedOfEverything(w, p)
        assertEquals(ASKED_OF_EVERYTHING.keys.associateWith { emptySet<String>() }, off, "turned off, nothing asks it anything")

        registry.setEnabled(EVERYTHING_URL, true)
        runCurrent()
        assertEquals(ASKED_OF_EVERYTHING, askedOfEverything(w, p))
    }

    @Test
    fun withoutTheBuiltInAddonsEveryScreenSettlesOnWhatIsMissing() = runTest {
        val w = AddonWorld(this)
        w.graph.setForeground(true)
        val p = w.graph.createProfile("Ann", null).id
        w.data.library.addToLibrary(p, MetaSnapshot(SHOW_ID, "series", "Show", poster = null, posterShape = "poster"))
        val genre = DeepLink.Discover(DefaultAddons.CINEMETA_URL, "movie", "top", listOf(ExtraValue("genre", "Drama")))
        val calendarHost = object : CalendarHost {
            override fun openEpisode(type: String, id: String, videoId: String) = Unit
        }
        // Cinemeta alone, then every addon.
        for (url in listOf(DefaultAddons.CINEMETA_URL, DefaultAddons.OPENSUBTITLES_URL)) {
            w.graph.addonRegistry(p).setEnabled(url, false)
            val board = w.graph.boardStore(p, NoHosts, remote = false, watchingTogether = flowOf(0), kidsProfile = flowOf(false))
            val discover = w.graph.discoverStore(p, genre, NoHosts)
            val search = w.graph.searchStore(p, "film", NoHosts)
            val film = w.graph.detailStore(p, "movie", FILM_ID, null, NoHosts)
            val calendar = w.graph.calendarStore(p, calendarHost)
            runCurrent()
            assertEquals(BoardBody.Empty(T.browse.board.empty), board.state.value.body)
            assertEquals(DiscoverBody.Empty(T.browse.discover.noCatalogs), discover.state.value.body, "from a genre link to Cinemeta's catalog")
            assertEquals(SearchBody.Empty(T.browse.search.noCatalogs), search.state.value.body)
            assertEquals(DetailBody.Failed(T.detail.noAddons, detail = null), film.state.value.body)
            assertEquals(CalendarBody.Empty(T.calendar.noAddon), calendar.state.value.body)
            assertEquals(emptyMap(), w.graph.newEpisodeCounts(p).first())
            board.release()
            discover.release()
            search.release()
            film.release()
            calendar.release()
        }
        assertEquals(emptyList(), w.requests)
    }
}
