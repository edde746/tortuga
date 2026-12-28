package com.edde746.tortuga.presentation.player

import dev.edde746.mpv.engine.DynamicRange
import dev.edde746.mpv.engine.Track
import dev.edde746.mpv.engine.TrackKind
import dev.edde746.mpv.engine.VideoInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Whether the player shows the engine's picture ([PlayerUiState.hasFirstFrame]): the engine keeps the last item's last
 * frame until the next item's first, so the picture shows from the playing item's first frame on, not before.
 */
class FirstFrameTest {
    @Test
    fun theNextItemsPictureShowsFromItsFirstFrame() = playerTest {
        playing()
        engineState { it.copy(video = WIDE) }
        assertFalse(state.hasFirstFrame, "loaded, before its first frame")
        engineState { it.copy(playbackRestarts = 1) }
        assertTrue(state.hasFirstFrame, "playing")
        // The next episode: its stream resolves while the engine still holds the last one's frame.
        sessionInfo { it.copy(resolving = true) }
        assertFalse(state.hasFirstFrame, "resolving the next episode")
        sessionInfo { it.copy(resolving = false) }
        // Its file opens: the engine counts its frames from none.
        engineState { it.copy(loaded = false, playbackRestarts = 0) }
        assertFalse(state.hasFirstFrame, "opening the next episode")
        engineState { it.copy(loaded = true) }
        assertFalse(state.hasFirstFrame, "loaded, before its first frame")
        engineState { it.copy(playbackRestarts = 1) }
        assertTrue(state.hasFirstFrame, "its first frame")
        engineState { it.copy(playbackRestarts = 2) }
        assertTrue(state.hasFirstFrame, "after a seek")
    }

    /** mpv can report the first frame before the picture's size: until then the views would lay it out as the last file's. */
    @Test
    fun thePictureShowsOnceItsSizeIsKnownAndStays() = playerTest {
        engineState { it.copy(loadId = 1, loaded = true, playbackRestarts = 1, tracks = listOf(VIDEO, AUDIO)) }
        assertFalse(state.hasFirstFrame, "its size isn't known")
        engineState { it.copy(video = WIDE) }
        assertTrue(state.hasFirstFrame)
        engineState { it.copy(video = null) }
        assertTrue(state.hasFirstFrame, "the video output is set up again")
        engineState { it.copy(loadId = 2, loaded = true, playbackRestarts = 1) }
        assertFalse(state.hasFirstFrame, "another file")
    }

    @Test
    fun aFileThatPlaysNoVideoNeverShowsTheLastFilesPicture() = playerTest {
        engineState { it.copy(loadId = 1, loaded = true, playbackRestarts = 1, tracks = listOf(VIDEO, AUDIO), video = WIDE) }
        assertTrue(state.hasFirstFrame)
        engineState { it.copy(loadId = 2, playbackRestarts = 1, tracks = listOf(AUDIO), video = null) }
        assertEquals(PlaybackStatus.PLAYING, state.status)
        assertFalse(state.hasFirstFrame)
    }

    private companion object {
        val WIDE = VideoInfo(width = 1920, height = 800, codec = "h264", fps = 24.0, dynamicRange = DynamicRange.SDR)
        val VIDEO = track(TrackKind.VIDEO)
        val AUDIO = track(TrackKind.AUDIO)

        fun track(kind: TrackKind) = Track(id = 1, kind = kind, title = null, language = null, codec = null, selected = true, external = false)
    }
}
