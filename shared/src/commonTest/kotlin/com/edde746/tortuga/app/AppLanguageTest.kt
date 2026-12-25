@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.edde746.tortuga.app

import com.edde746.tortuga.data.movie
import com.edde746.tortuga.data.settings.DeviceSetting
import com.edde746.tortuga.data.settings.ProfileSetting
import com.edde746.tortuga.presentation.navigation.Route
import com.edde746.tortuga.presentation.settings.AppearanceSettingsStore
import com.edde746.tortuga.strings.InterfaceLocale
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The profile's Interface language and the system's own setting of the app's language (Android 13+'s per-app
 * language): a change the user made in the system settings, while the app ran or while it was closed, becomes the
 * profile's; a pick in the app's settings is written there; and the system's setting, unchanged since the app wrote it,
 * doesn't undo a language the profile took from another device meanwhile.
 */
class AppLanguageTest {
    @AfterTest
    fun restoreLanguage() {
        InterfaceLocale.setAppLanguage(null)
        InterfaceLocale.setSystemLanguages(listOf("en"))
        InterfaceLocale.setChosen(null)
    }

    @Test
    fun aChangeInTheSystemSettingsBecomesTheProfilesLanguage() = runTest {
        val system = FakeAppLanguage()
        val graph = testGraph()
        val app = app(graph, system)
        runCurrent()
        assertNull(language(graph), "the system's setting as the app found it, never written, changes nothing")

        system.picked.value = "de"
        runCurrent()
        assertEquals("de", language(graph))
        system.picked.value = "pt-BR"
        runCurrent()
        assertEquals("pt-BR", language(graph))
        system.picked.value = null
        runCurrent()
        assertNull(language(graph), "the system's languages again")
        assertEquals(emptyList(), system.picks, "the app writes nothing back")
        app.close()
    }

    @Test
    fun aChangeMadeWhileTheAppWasClosedIsFollowedAtItsStart() = runTest {
        val graph = testGraph()
        graph.data.addProfile("profile-1")
        graph.data.deviceSettings.set(DeviceSetting.SystemAppLanguageWritten, "de")
        graph.data.settings.set("profile-1", ProfileSetting.InterfaceLanguage, "de")
        val app = app(graph, FakeAppLanguage("ja"))
        runCurrent()
        assertEquals("ja", language(graph))
        app.close()
    }

    @Test
    fun aLanguageSyncedFromAnotherDeviceStandsOverTheSystemsSettingTheAppWrote() = runTest {
        val graph = testGraph()
        graph.data.addProfile("profile-1")
        // The app wrote German there; then, the app closed, a sync brought the profile's French from another device.
        graph.data.deviceSettings.set(DeviceSetting.SystemAppLanguageWritten, "de")
        graph.data.settings.set("profile-1", ProfileSetting.InterfaceLanguage, "fr")
        val app = app(graph, FakeAppLanguage("de"))
        runCurrent()
        assertEquals("fr", language(graph))
        assertEquals("fr", InterfaceLocale.tag.value.substringBefore('-'), "the interface shows French")
        app.close()
    }

    @Test
    fun aPickInTheAppsSettingsIsWrittenToTheSystemsAndNotTakenForTheUsersChange() = runTest {
        val system = FakeAppLanguage()
        val graph = testGraph()
        val app = app(graph, system)
        app.navigator.navigate(Route.Settings)
        val appearance = assertNotNull(app.settingsSession()?.appearance)
        appearance.choose("interfaceLanguage", "ja")
        runCurrent()
        assertEquals(listOf<String?>("ja"), system.picks)
        assertEquals("ja", language(graph))

        // Another device's French arrives; the system's setting stays the app's own Japanese.
        graph.data.settings.set("profile-1", ProfileSetting.InterfaceLanguage, "fr")
        runCurrent()
        assertEquals("fr", language(graph))

        appearance.choose("interfaceLanguage", AppearanceSettingsStore.SYSTEM_LANGUAGE)
        runCurrent()
        assertEquals(listOf("ja", null), system.picks)
        assertNull(language(graph))
        app.close()
    }

    /** Another profile picked German, which the app wrote to the system's setting too: this profile follows the system. */
    @Test
    fun aProfileOnTheSystemsLanguageDoesntTakeAnotherProfilesPick() = runTest {
        InterfaceLocale.profileRan = false
        InterfaceLocale.setSystemLanguages(listOf("en-GB"))
        InterfaceLocale.setAppLanguage("de")
        assertEquals("de-GB", InterfaceLocale.tag.value, "the app's own language until a profile runs")
        val graph = testGraph()
        graph.data.deviceSettings.set(DeviceSetting.SystemAppLanguageWritten, "de")
        val app = app(graph, FakeAppLanguage("de"))
        runCurrent()
        assertNull(language(graph))
        assertEquals("en-GB", InterfaceLocale.tag.value)
        app.close()
    }

    /** The TV's home screen keeps texts in the interface's language: it gets the same titles again in a new one. */
    @Test
    fun aNewLanguagePublishesTheTvHomeScreenAgain() = runTest {
        val graph = testGraph()
        val home = FakeHomeScreen()
        val profile = graph.data.addProfile("profile-1")
        val app = AppSession(graph, "profile-1", FakeAppPlatform(homeScreen = home), null, profileAccount = null, startProfile = profile)
        graph.data.library.upsertFromMeta("profile-1", movie())
        graph.data.library.recordProgress("profile-1", "tt0111161", "tt0111161", 60_000, 8_520_000)
        runCurrent()
        val shown = home.published.toList()
        assertEquals(1, shown.last().size)

        graph.data.settings.set("profile-1", ProfileSetting.InterfaceLanguage, "de")
        runCurrent()
        assertEquals(shown + listOf(shown.last()), home.published)
        app.close()
    }

    private suspend fun TestScope.app(graph: AppGraph, system: FakeAppLanguage): AppSession =
        AppSession(graph, "profile-1", FakeAppPlatform(appLanguage = system), null, profileAccount = null, startProfile = graph.data.addProfile("profile-1"))

    private suspend fun language(graph: AppGraph): String? = graph.data.settings.settings("profile-1").interfaceLanguage
}
