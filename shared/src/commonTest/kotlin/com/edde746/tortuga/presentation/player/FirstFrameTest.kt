package com.edde746.tortuga.presentation.player

import kotlin.test.Test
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
}
