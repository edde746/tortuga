package com.edde746.tortuga.app

import com.edde746.tortuga.data.settings.DeviceSetting
import com.edde746.tortuga.downloads.FILM
import com.edde746.tortuga.downloads.cdnChoice
import com.edde746.tortuga.downloads.downloadsTest
import com.edde746.tortuga.playback.resolve.lcgBytes
import com.edde746.tortuga.playback.session.MOVIE
import com.edde746.tortuga.presentation.downloads.downloaded
import com.edde746.tortuga.presentation.navigation.Route
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Player apps by where the build is distributed: a build that opens no video in other apps offers none anywhere. */
class PlayerAppsFlavorTest {
    /**
     * A device with player apps, Settings → Player on VLC: each flavor that opens video in other apps offers them in the
     * stream list and Settings, and a play goes to VLC; the one that doesn't never looks for them and plays in Tortuga,
     * also when VLC is asked for by name.
     */
    @Test
    fun onlyABuildThatOpensVideoInOtherAppsOffersPlayerApps() = runTest {
        for (flavor in BuildFlavor.entries) {
            val w = PlayerAppsWorld(this, flavor = flavor)
            w.serveHostedLinks()
            w.data.deviceSettings.set(DeviceSetting.Player, VLC.id)
            val app = AppSession(w.graph, w.profileId, w.platform, start = null, profileAccount = null, startProfile = w.data.addProfile(w.profileId))
            w.settle()
            val offers = flavor.opensVideoInOtherApps

            app.navigator.openStreams(MOVIE, MOVIE.id)
            val streams = app.streamsStore(Route.Streams("movie", MOVIE.id, MOVIE.id))
            w.settle()
            assertEquals(offers, streams.state.value.playWith != null, "$flavor: the stream list's Play with…")
            streams.release()
            app.navigator.navigate(Route.Settings)
            assertEquals(offers, assertNotNull(app.settingsSession()).player != null, "$flavor: Settings → Player")

            app.playback.play(w.movie())
            w.settle()
            app.playback.play(w.movie(), VLC.id)
            w.settle()
            assertEquals(if (offers) listOf(VLC, VLC) else emptyList(), w.launcher.launches.map { it.first }, "$flavor: the plays")
            assertEquals(if (offers) 0 else 2, w.platform.playbacks.size, "$flavor: Tortuga's player")
            if (!offers) assertEquals(0, w.launcher.detections, "$flavor: player apps looked for")
            app.close()
        }
    }

    @Test
    fun aBuildThatOpensNoVideoInOtherAppsPlaysNoDownloadInAPlayerApp() = downloadsTest(flavor = BuildFlavor.AMAZON) { h ->
        h.serveCdn(lcgBytes(100_000, seed = 23))
        h.install()
        val movie = h.downloaded(FILM, FILM.id, cdnChoice())
        val launcher = FakePlayerLauncher()
        val profile = h.data.profiles.profile(h.profileId)
        val app = AppSession(h.graph, h.profileId, FakeAppPlatform(playerApps = launcher), start = null, profileAccount = null, startProfile = profile)
        val downloads = assertNotNull(app.downloadsStore())
        h.settle()
        assertNull(downloads.state.value.playWith)

        downloads.playWith(movie.id, VLC.id)
        h.settle()
        assertEquals(emptyList(), launcher.launches)
        downloads.release()
        app.close()
    }
}
