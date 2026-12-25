package com.edde746.tortuga.presentation.player

import com.edde746.tortuga.input.InputProfile
import com.edde746.tortuga.input.PlayerCommand
import com.edde746.tortuga.playback.ErrorVideoSign
import com.edde746.tortuga.playback.PlaybackFailure
import com.edde746.tortuga.playback.session.NextEpisode
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Stops of the playback on this device rather than the viewer's: the system's (Android's audio focus and noisy audio
 * through the OS media controls' [MediaCommand.SystemPause] and [MediaCommand.SystemResume], Apple's audio session's
 * [PlayerCommand.SystemPause]) and the sleep timer's. In a watch-together room one who controls playback pauses the
 * room, as Pause does; anyone else, or a player the room plays on without, pauses this device alone, its player out of
 * the room's playback, which plays on, until the system's resume, the viewer's Play or a file the viewer opens (the
 * host's other episode, a retry) joins it again and the room catches it up. A guest's own Pause from the lock screen, a
 * remote or a media key stays refused. Outside a room they are Pause and Play.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RoomStopTest {
    private object NoControls : MediaControlsHost {
        override fun show(nowPlaying: NowPlaying, commands: MediaCommandHandler) = Unit

        override fun hide() = Unit
    }

    /**
     * A playback playing at 1:40 with the OS media controls, in a room ([watch]) when given: attached to it, the room
     * playing, so the room plays the player whenever it joins the room's playback again.
     */
    private class Fixture(private val scope: TestScope, val watch: FakeWatch?) {
        val player = PlayerHarness(scope, PlayerConfig.defaults(InputProfile.TOUCH, doubleClickIntervalMillis = 300))
        private val controls = MediaControls(player.store, player.session, NoControls, scope.backgroundScope, scope.testScheduler.timeSource)

        init {
            player.playing(position = 100.0, duration = 600.0)
            if (watch != null) {
                player.store.attachWatch(watch)
                watch.routesControls = true
                watch.onResume = { scope.backgroundScope.launch { player.store.watchPlayer.play() } }
            }
            player.advance(Duration.ZERO)
        }

        /** A command of the OS's, and whatever it sets off. */
        fun os(command: MediaCommand) {
            controls.perform(command)
            scope.runCurrent()
        }

        /** The sleep timer set for a minute, past its question's countdown. */
        fun sleepTimerRunsOut() {
            player.dispatch(PlayerCommand.SetSleepTimer(1))
            player.advance(1.minutes + SleepTimer.STILL_WATCHING_SECONDS.seconds + 1.seconds)
        }
    }

    private fun guest(body: Fixture.(FakeWatch) -> Unit) = runTest {
        val watch = FakeWatch(canControl = false, canChangeEpisode = false)
        Fixture(this, watch).body(watch)
    }

    @Test
    fun aGuestsFocusLossPausesItsEngineAloneAndLeavesTheRoomsPlayback() = guest { watch ->
        os(MediaCommand.SystemPause)
        assertEquals(listOf(true), player.engine.paused, "the engine paused")
        assertEquals(listOf("stop"), watch.here, "the player out of the room's playback")
        assertEquals(emptyList(), watch.presses, "the room plays on")
        assertNull(player.state.osd, "nothing refused")
        assertTrue(player.state.canPlayPause, "Play is the way back")
    }

    /** Apple TV's app leaving the screen, say, while the host has the room paused: the guest still follows the host's Play. */
    @Test
    fun theSystemsPauseOfAPausedPlayerLeavesTheRoomAsItIs() {
        guest { watch ->
            player.engineState { it.copy(paused = true) }
            os(MediaCommand.SystemPause)
            assertEquals(emptyList(), watch.here, "the guest stays in the room's playback")
        }
        runTest {
            val watch = FakeWatch(canControl = true, canChangeEpisode = false)
            Fixture(this, watch).run {
                player.engineState { it.copy(paused = true) }
                os(MediaCommand.SystemPause)
            }
            assertEquals(emptyList(), watch.presses, "the room is asked nothing")
        }
    }

    /** A call while the room waits for someone, its players paused: the room, ready, doesn't play this device over the call. */
    @Test
    fun theSystemsPauseWhileTheRoomWaitsKeepsThePlayerPaused() {
        guest { watch ->
            watch.plays = true
            player.engineState { it.copy(paused = true) }
            os(MediaCommand.SystemPause)
            assertEquals(listOf("stop"), watch.here)
        }
        runTest {
            val watch = FakeWatch(canControl = true, canChangeEpisode = false)
            watch.plays = true
            watch.routesControls = true
            Fixture(this, watch).run {
                player.engineState { it.copy(paused = true) }
                os(MediaCommand.SystemPause)
            }
            assertEquals(listOf("pause"), watch.presses)
        }
    }

    /** Android's engine pauses by itself for its lost Surface; the headphones gone by the time the app is back keep it so. */
    @Test
    fun theSystemsPauseReachesAnEngineThatPausedByItself() = runTest {
        Fixture(this, watch = null).run {
            player.engineState { it.copy(paused = true) }
            os(MediaCommand.SystemPause)
            assertEquals(listOf(true), player.engine.paused)
        }
    }

    @Test
    fun aTransientLossRegainedJoinsTheRoomAgainAndPlays() = guest { watch ->
        os(MediaCommand.SystemPause)
        os(MediaCommand.SystemResume)
        assertEquals(listOf("stop", "resume"), watch.here)
        assertEquals(listOf(true, false), player.engine.paused, "the room played it again")
        assertEquals(PlaybackStatus.PLAYING, player.state.status)
        assertEquals(emptyList(), watch.presses, "the room was asked nothing")
        assertNull(player.state.osd)
    }

    @Test
    fun aPermanentLossStaysPausedUntilTheViewersPlay() = guest { watch ->
        os(MediaCommand.SystemPause)
        player.advance(10.minutes)
        assertEquals(listOf(true), player.engine.paused)
        assertEquals(listOf("stop"), watch.here)
        player.dispatch(PlayerCommand.TogglePause)
        assertEquals(listOf("stop", "resume"), watch.here)
        assertEquals(listOf(true, false), player.engine.paused, "the room played it again")
        assertNull(player.state.osd, "nothing refused")
        assertEquals(emptyList(), watch.presses)
    }

    @Test
    fun theSleepTimerPausesAGuestAlone() {
        guest { watch ->
            sleepTimerRunsOut()
            assertEquals(listOf(true), player.engine.paused, "unanswered")
            assertEquals(listOf("stop"), watch.here)
            assertEquals(emptyList(), watch.presses)
        }
        guest { watch ->
            player.dispatch(PlayerCommand.SetSleepTimer(1))
            player.advance(1.minutes)
            assertNotNull(player.state.stillWatching)
            player.dispatch(PlayerCommand.Pause)
            assertEquals(listOf(true), player.engine.paused, "the question's Pause")
            assertEquals(listOf("stop"), watch.here)
            assertNull(player.state.stillWatching, "the timer is off")
            assertNull(player.state.osd, "nothing refused")
            assertEquals(emptyList(), watch.presses)
        }
    }

    @Test
    fun aGuestsOwnPauseFromTheSystemsControlsStaysRefused() = guest { watch ->
        os(MediaCommand.Pause)
        assertEquals("Only the host controls playback", player.state.osd)
        os(MediaCommand.TogglePause)
        os(MediaCommand.Play)
        // Nothing of this device's to resume.
        os(MediaCommand.SystemResume)
        assertEquals(emptyList(), player.engine.paused)
        assertEquals(emptyList(), watch.here)
        assertEquals(emptyList(), watch.presses)
    }

    @Test
    fun forOneWhoControlsTheRoomTheseStopsPauseTheRoom() = runTest {
        val watch = FakeWatch(canControl = true, canChangeEpisode = false)
        Fixture(this, watch).run {
            os(MediaCommand.SystemPause)
            os(MediaCommand.SystemResume)
            sleepTimerRunsOut()
        }
        assertEquals(listOf("pause", "play", "pause"), watch.presses)
        assertEquals(emptyList(), watch.here)
    }

    /** With the connection down no command reaches the room: Pause is this device's alone, and nothing else moves the player. */
    @Test
    fun whileTheRoomReconnectsAPauseIsThisDevicesAloneAndSeeksAreRefused() = runTest {
        val watch = FakeWatch(canControl = false, canChangeEpisode = true)
        watch.state.update { it?.copy(pausesHere = true, controlsLocked = "Reconnecting…") }
        Fixture(this, watch).run {
            assertTrue(player.state.canPlayPause)
            player.dispatch(PlayerCommand.SeekTo(300.0))
            assertEquals("Reconnecting…", player.state.osd)
            assertEquals(emptyList(), player.engine.seeks)
            player.dispatch(PlayerCommand.TogglePause)
            assertEquals(listOf(true), player.engine.paused)
            player.dispatch(PlayerCommand.TogglePause)
            assertEquals(listOf(true, false), player.engine.paused)
            player.dispatch(PlayerCommand.Pause)
            assertEquals(listOf(true, false, true), player.engine.paused)
        }
        assertEquals(listOf("stop", "resume", "stop"), watch.here)
        assertEquals(emptyList(), watch.presses)
        assertEquals(emptyList(), watch.seeks)
    }

    /** The connection back, a player still paused here alone takes no seek or speed: its Play goes to the room's place. */
    @Test
    fun pausedHereAloneOneWhoControlsTheRoomCantMoveUntilItsPlay() = runTest {
        val watch = FakeWatch(canControl = true, canChangeEpisode = true)
        watch.state.update { it?.copy(controlsLocked = null) }
        Fixture(this, watch).run {
            watch.stopHere()
            player.advance(Duration.ZERO)
            assertFalse(player.state.canSeek)
            assertTrue(player.state.canPlayPause)
            player.dispatch(PlayerCommand.SeekTo(300.0))
            assertEquals("Paused on this device", player.state.osd)
            player.dispatch(PlayerCommand.SetSpeed(1.5))
            assertEquals(emptyList(), player.engine.seeks)
            assertEquals(emptyList(), watch.rates)
            player.dispatch(PlayerCommand.Play)
            player.advance(Duration.ZERO)
            assertTrue(player.state.canSeek)
            player.dispatch(PlayerCommand.SeekTo(300.0))
        }
        assertEquals(listOf("stop", "resume"), watch.here)
        assertEquals(listOf(300.0), watch.seeks)
    }

    @Test
    fun outOfSightTheseStopsAreThisDevicesAloneWhoeverControlsTheRoom() = runTest {
        val stops = listOf<Fixture.() -> Unit>({ os(MediaCommand.SystemPause) }, { sleepTimerRunsOut() })
        for (stop in stops) {
            val watch = FakeWatch(canControl = true, canChangeEpisode = false)
            Fixture(this, watch).run {
                watch.outOfSight = true
                watch.routesControls = false
                stop()
                assertEquals(listOf(true), player.engine.paused)
            }
            assertEquals(listOf("stop"), watch.here, "back in sight, the room doesn't play it")
            assertEquals(emptyList(), watch.presses, "the room plays on")
        }
    }

    @Test
    fun outOfSightTheResumePlaysTheDeviceOfOneWhoControlsTheRoom() = runTest {
        for (resume in listOf(MediaCommand.SystemResume, MediaCommand.Play, MediaCommand.TogglePause)) {
            val watch = FakeWatch(canControl = true, canChangeEpisode = false)
            Fixture(this, watch).run {
                watch.outOfSight = true
                watch.routesControls = false
                os(MediaCommand.SystemPause)
                os(resume)
                assertEquals(listOf(true, false), player.engine.paused, "$resume")
            }
            assertEquals(listOf("stop", "resume"), watch.here, "$resume")
            assertEquals(emptyList(), watch.presses, "the room hears nothing")
        }
    }

    /** An iPhone locked, its sound going on, whose connection to the room drops: a call's end still plays it again. */
    @Test
    fun outOfSightTheResumePlaysTheDeviceAlsoWhileTheRoomReconnects() = runTest {
        val watch = FakeWatch(canControl = false, canChangeEpisode = false)
        watch.state.update { it?.copy(pausesHere = true, controlsLocked = "Reconnecting…") }
        Fixture(this, watch).run {
            watch.outOfSight = true
            watch.routesControls = false
            os(MediaCommand.SystemPause)
            os(MediaCommand.SystemResume)
            assertEquals(listOf(true, false), player.engine.paused)
        }
        assertEquals(listOf("stop", "resume"), watch.here)
    }

    /**
     * The room is paused already as the connection drops: a Pause then leaves the player in it, which follows its next
     * Play. The OS media controls still hear the viewer's pause, so the end of the call that paused the room plays nothing.
     */
    @Test
    fun aPauseOfAPausedPlayerWhileTheRoomReconnectsLeavesTheRoomAsItIs() = runTest {
        val watch = FakeWatch(canControl = false, canChangeEpisode = false)
        watch.state.update { it?.copy(pausesHere = true, controlsLocked = "Reconnecting…") }
        Fixture(this, watch).run {
            var userPauses = 0
            backgroundScope.launch { player.store.userPauses.collect { userPauses++ } }
            player.engineState { it.copy(paused = true) }
            runCurrent()
            player.dispatch(PlayerCommand.Pause)
            runCurrent()
            assertEquals(1, userPauses)
        }
        assertEquals(emptyList(), watch.here)
        assertEquals(emptyList(), watch.presses)
    }

    @Test
    fun outOfSightTheResumeLeavesAGuestWaitingForTheRoom() = guest { watch ->
        watch.outOfSight = true
        watch.routesControls = false
        os(MediaCommand.SystemPause)
        os(MediaCommand.SystemResume)
        assertEquals(listOf(true), player.engine.paused)
        assertEquals(listOf("stop", "resume"), watch.here)
    }

    @Test
    fun theHostsNextEpisodeEndsItsStop() = runTest {
        val watch = FakeWatch(canControl = true, canChangeEpisode = true)
        Fixture(this, watch).run {
            watch.stopHere()
            player.dispatch(PlayerCommand.NextEpisode)
            assertEquals(listOf("stop"), watch.here, "there is no next episode")
            player.sessionInfo { it.copy(episode = true, nextEpisode = NextEpisode(title = "Chapter Three", subtitle = "S1E3")) }
            player.dispatch(PlayerCommand.NextEpisode)
            assertEquals(listOf("stop", "resume"), watch.here, "the next one plays here with the room")
            assertEquals(1, player.session.nextEpisodes)
        }
    }

    @Test
    fun aFileOpenedAgainAfterAFailureEndsTheStop() {
        val sign = ErrorVideoSign.Url
        for (open in listOf(PlayerCommand.Retry, PlayerCommand.NextStream, PlayerCommand.WatchErrorVideo)) guest { watch ->
            player.sessionInfo {
                it.copy(failure = PlaybackFailure.ErrorVideo(sign, isEpisode = false, isMovie = true), errorVideo = sign, alternativeStreams = 1)
            }
            os(MediaCommand.SystemPause)
            assertEquals(listOf("stop"), watch.here)
            player.dispatch(open)
            assertEquals(listOf("stop", "resume"), watch.here, "$open")
        }
    }

    @Test
    fun outsideARoomTheSystemsPauseAndResumeArePauseAndPlay() = runTest {
        Fixture(this, watch = null).run {
            os(MediaCommand.SystemPause)
            assertEquals(listOf(true), player.engine.paused)
            os(MediaCommand.SystemResume)
            assertEquals(listOf(true, false), player.engine.paused)
            sleepTimerRunsOut()
            assertEquals(listOf(true, false, true), player.engine.paused)
        }
    }
}
