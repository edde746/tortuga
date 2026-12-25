package com.edde746.tortuga.app

import com.edde746.tortuga.data.library.MetaSnapshot
import com.edde746.tortuga.input.InputProfile
import com.edde746.tortuga.model.FormFactor
import com.edde746.tortuga.model.transportUrl
import com.edde746.tortuga.presentation.addons.addonsStore
import com.edde746.tortuga.presentation.board.boardStore
import com.edde746.tortuga.presentation.calendar.CalendarHost
import com.edde746.tortuga.presentation.calendar.calendarStore
import com.edde746.tortuga.presentation.detail.detailStore
import com.edde746.tortuga.presentation.discover.discoverStore
import com.edde746.tortuga.presentation.library.LibraryHost
import com.edde746.tortuga.presentation.library.continueWatchingStore
import com.edde746.tortuga.presentation.library.libraryStore
import com.edde746.tortuga.presentation.menu.MediaMenuHost
import com.edde746.tortuga.presentation.search.searchStore
import com.edde746.tortuga.presentation.settings.AppearanceSettingsHost
import com.edde746.tortuga.presentation.settings.DeviceFeatures
import com.edde746.tortuga.presentation.settings.appearanceSettingsStore
import com.edde746.tortuga.presentation.settings.dataSettingsStore
import com.edde746.tortuga.presentation.settings.deviceSettingsStore
import com.edde746.tortuga.presentation.settings.homeSettingsStore
import com.edde746.tortuga.presentation.settings.playbackSettingsStore
import com.edde746.tortuga.presentation.settings.subtitleSettingsStore
import com.edde746.tortuga.strings.InterfaceLocale
import com.edde746.tortuga.strings.T
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull

/** A screen kept behind another (a tab, the page under Settings) while the interface language changes. */
class LanguageChangeTest {
    private object Hosts : LibraryHost, CalendarHost, AppearanceSettingsHost, MediaMenuHost by NoHosts {
        override fun openVideo(type: String, id: String, videoId: String) = Unit
        override fun openCalendar() = Unit
        override fun openEpisode(type: String, id: String, videoId: String) = Unit
        override fun interfaceLanguageChanged(tag: String?) = Unit
    }

    @AfterTest
    fun backToEnglish() = InterfaceLocale.showStrings("en")

    /** Every screen's state, by name, from stores made now; they stay open. */
    private fun open(graph: AppGraph, p: String): Map<String, StateFlow<Any>> {
        val features = DeviceFeatures(hardwareDecoding = true, hdr = true, matchFrameRate = true, audioPassthrough = true, hdrSubtitleBrightness = true)
        return mapOf(
            "home" to graph.boardStore(p, NoHosts, remote = false, watchingTogether = flowOf(0), kidsProfile = flowOf(false)).state,
            "discover" to graph.discoverStore(p, null, NoHosts).state,
            "search" to graph.searchStore(p, "film", NoHosts).state,
            "detail" to graph.detailStore(p, "series", SHOW_ID, null, NoHosts).state,
            "library" to graph.libraryStore(p, Hosts).state,
            "continue watching" to graph.continueWatchingStore(p, Hosts).state,
            "calendar" to graph.calendarStore(p, Hosts).state,
            "addons" to graph.addonsStore(p, NoHosts).state,
            "home settings" to graph.homeSettingsStore(p, offersFiles = true).state,
            "playback settings" to graph.playbackSettingsStore(p, InputProfile.DESKTOP, playerChoice = false).state,
            "appearance settings" to graph.appearanceSettingsStore(p, kids = false, Hosts).state,
            "device settings" to graph.deviceSettingsStore(p, { features }, FormFactor.DESKTOP).state,
            "subtitle settings" to graph.subtitleSettingsStore(p, features).state,
            "data settings" to graph.dataSettingsStore(p).state,
        )
    }

    @Test
    fun everyOpenScreenReadsAsOneOpenedInTheNewLanguage() = runTest {
        val w = AddonWorld(this)
        // A catalog that answers, one that fails, and two of a type for Search to name apart.
        w.manifests["lists.example"] =
            """{"id":"org.example.lists","version":"1.0.0","name":"Lists","types":["movie"],"resources":["catalog"],"catalogs":[""" +
                """{"type":"movie","id":"top","name":"Top"},{"type":"movie","id":"down","name":"Down"},""" +
                """{"type":"movie","id":"a","name":"A","extra":[{"name":"search","isRequired":true}]},{"type":"movie","id":"b","name":"B","extra":[{"name":"search","isRequired":true}]}]}"""
        val film = """{"metas":[{"id":"$FILM_ID","type":"movie","name":"Film","releaseInfo":"2020"}]}"""
        w.answers["lists.example /catalog/movie/top.json"] = film
        w.answers["lists.example /catalog/movie/down.json"] = "not an answer"
        w.answers["lists.example /catalog/movie/a/search=film.json"] = film
        w.answers["lists.example /catalog/movie/b/search=film.json"] = film
        val p = w.data.profiles.create("Ann", null, kids = false).id
        listOf("lists.example", "meta.example").forEach { w.graph.addonRegistry(p).install("https://$it/manifest.json".transportUrl()) }
        w.data.library.addToLibrary(p, MetaSnapshot(FILM_ID, "movie", "Film", null, "poster"))
        w.data.library.recordProgress(p, FILM_ID, FILM_ID, 600_000, 6_000_000)

        val opened = open(w.graph, p)
        runCurrent()
        val english = opened.mapValues { it.value.value.toString() }

        InterfaceLocale.showStrings("de")
        runCurrent()
        val changed = opened.mapValues { it.value.value.toString() }
        val fresh = open(w.graph, p)
        runCurrent()
        for ((screen, state) in fresh) {
            val german = state.value.toString()
            assertNotEquals(english.getValue(screen), german, "$screen has words of the language")
            assertEquals(german, changed.getValue(screen), screen)
        }
    }

    @Test
    fun thePlayersWatchTogetherReadsInTheNewLanguage() = runTest {
        val graph = testGraph()
        val app = AppSession(graph, "profile-1", FakeAppPlatform(), null, profileAccount = null, startProfile = graph.data.addProfile("profile-1"))
        app.playback.play(MOVIE_REQUEST)
        runCurrent()
        val player = assertNotNull(app.state.value.playback).store.state
        val english = assertNotNull(player.value.watch).startTitle

        InterfaceLocale.showStrings("de")
        runCurrent()
        assertNotEquals(english, T.watch.player.startTitle)
        assertEquals(T.watch.player.startTitle, player.value.watch?.startTitle)
        app.close()
    }
}
