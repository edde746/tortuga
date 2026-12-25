package com.edde746.tortuga.desktop

import com.edde746.tortuga.presentation.player.MediaCommand
import com.edde746.tortuga.presentation.player.MediaCommandHandler
import com.edde746.tortuga.presentation.player.NowPlaying
import com.edde746.tortuga.presentation.player.NowPlayingStatus
import dev.edde746.desktop.MediaSession
import dev.edde746.desktop.MediaState
import kotlin.test.Test
import kotlin.test.assertEquals
import dev.edde746.desktop.MediaCommand as OsCommand

class DesktopMediaControlsTest {
    @Test
    fun aLiveWindowStandsStillBehindTheEdgeAndKeepsItsSpeedAtIt() {
        assertEquals(0.0, shownRate(positionSeconds = 80.0), "behind the edge the OS would move the position on")
        assertEquals(1.0, shownRate(positionSeconds = 120.0), "at the edge the length holds it, and MPRIS allows no rate of 0")
    }

    /** The rate the OS gets for a channel that plays at [positionSeconds] in a rewind window of 120 s. */
    private fun shownRate(positionSeconds: Double): Double {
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
                durationSeconds = 120.0,
                positionSeconds = positionSeconds,
                rate = 1.0,
                status = NowPlayingStatus.PLAYING,
                canPlayPause = true,
                canSeek = false,
                canSkipNext = false,
                canSkipPrevious = false,
                live = true,
            ),
            commands,
        )
        return session.state.rate
    }
}
