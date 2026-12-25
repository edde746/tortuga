package com.edde746.tortuga.desktop

import com.edde746.tortuga.presentation.player.MediaCommand
import com.edde746.tortuga.presentation.player.MediaCommandHandler
import com.edde746.tortuga.presentation.player.NowPlaying
import com.edde746.tortuga.presentation.player.NowPlayingStatus
import dev.edde746.desktop.MediaSession
import dev.edde746.desktop.MediaState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import dev.edde746.desktop.MediaCommand as OsCommand

class DesktopMediaControlsTest {
    @Test
    fun aLiveWindowsPlaceStandsStillAtTheRealSpeed() {
        val window = shown(live = true, durationSeconds = 120.0)
        assertFalse(window.positionAdvances, "the OS would move the place in the window on")
        assertEquals(1.0, window.rate)
        assertTrue(shown(live = true, durationSeconds = 0.0).positionAdvances, "a channel without a window has no place to hold")
        assertTrue(shown(live = false, durationSeconds = 120.0).positionAdvances)
    }

    /** What the OS gets for a playback that plays at 80 s. */
    private fun shown(live: Boolean, durationSeconds: Double): MediaState {
        val session = object : MediaSession {
            lateinit var state: MediaState

            override fun show(state: MediaState, onCommand: (OsCommand) -> Unit) {
                this.state = state
            }

            override fun hide() = Unit

            override fun close() = Unit
        }
        val commands = object : MediaCommandHandler {
            override fun perform(command: MediaCommand) = Unit
        }
        DesktopMediaControls(session, observe = {}).show(
            NowPlaying(
                title = "Channel",
                subtitle = null,
                artworkUrl = null,
                durationSeconds = durationSeconds,
                positionSeconds = 80.0,
                rate = 1.0,
                status = NowPlayingStatus.PLAYING,
                canPlayPause = true,
                canSeek = false,
                canSkipNext = false,
                canSkipPrevious = false,
                live = live,
            ),
            commands,
        )
        return session.state
    }
}
