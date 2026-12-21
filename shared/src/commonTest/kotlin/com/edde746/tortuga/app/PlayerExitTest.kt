@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.edde746.tortuga.app

import com.edde746.tortuga.input.PlayerCommand
import com.edde746.tortuga.model.FormFactor
import com.edde746.tortuga.presentation.navigation.Route
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Leaving the player on a TV whose display the playback switched to another mode: the player stays up, paused and
 * black, until the display is back in its own mode (6 s at most), then leaves; the release restores nothing more.
 */
class PlayerExitTest {
    @Test
    fun thePlayerStaysUpPausedAndBlackUntilTheSwitchedModeIsRestored() = runTest {
        val restored = CompletableDeferred<Unit>()
        val (app, platform, active) = tvPlaying(restored)
        active.store.dispatch(PlayerCommand.Close)
        runCurrent()
        assertEquals(listOf(Route.Board, Route.Player), app.navigator.backStack.value, "the player stays up")
        assertTrue(platform.playbacks.single().scripted.state.paused)
        assertTrue(active.exiting.value)
        assertEquals(1, platform.log.count { it == "1: display restored before the exit" })

        active.store.dispatch(PlayerCommand.Close)
        restored.complete(Unit)
        runCurrent()
        assertEquals(listOf(Route.Board), app.navigator.backStack.value)
        assertEquals(1, platform.log.count { it == "1: display restored before the exit" }, "a second close waits with the first")
        assertEquals(0, platform.log.count { it == "1: display restored" }, "the release restores nothing more")
        assertTrue(platform.playbacks.single().scripted.released)
        app.close()
    }

    @Test
    fun aDisplayThatNeverSettlesLetsThePlayerGoAfterSixSeconds() = runTest {
        val (app, _, active) = tvPlaying(CompletableDeferred())
        active.store.dispatch(PlayerCommand.Close)
        advanceTimeBy(5_999)
        assertEquals(listOf(Route.Board, Route.Player), app.navigator.backStack.value)
        advanceTimeBy(2)
        assertEquals(listOf(Route.Board), app.navigator.backStack.value)
        app.close()
    }

    /** A movie playing on a TV whose display its playback switched; [restored] ends the display's way back. */
    private suspend fun TestScope.tvPlaying(restored: CompletableDeferred<Unit>): Triple<AppSession, FakeAppPlatform, ActivePlayback> {
        val platform = FakeAppPlatform(formFactor = FormFactor.TV, exitRestore = restored)
        val graph = testGraph()
        val app = AppSession(graph, "profile-1", platform, null, profileAccount = null, startProfile = graph.data.addProfile("profile-1"))
        app.playback.play(MOVIE_REQUEST)
        runCurrent()
        return Triple(app, platform, assertNotNull(app.state.value.playback))
    }
}
