package com.edde746.tortuga.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.v2.runComposeUiTest
import com.edde746.tortuga.model.FormFactor
import com.edde746.tortuga.presentation.player.PlaybackStatus
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The engine keeps the last item's last frame until the next item's first: the player shows black in its place until
 * the playing item's first frame ([com.edde746.tortuga.presentation.player.PlayerUiState.hasFirstFrame]), then the
 * picture.
 */
@OptIn(ExperimentalTestApi::class)
class PlayerPictureTest {
    @Test
    fun thePictureStaysBlackUntilTheItemsFirstFrame() = runComposeUiTest {
        var firstFrame by mutableStateOf(false)
        // The next episode resolving: its title is up, the engine still holds the last one's frame (red here).
        player(FormFactor.HANDHELD, video = { Box(Modifier.fillMaxSize().background(Color.Red)) }) {
            testPlayerState().copy(status = PlaybackStatus.RESOLVING, controlsVisible = false, hasFirstFrame = firstFrame)
        }
        assertEquals(Color.Black, picture(), "the picture before the first frame")
        firstFrame = true
        assertEquals(Color.Red, picture(), "the picture from the first frame")
    }

    /** The colour of the picture a quarter in from the left, halfway down: clear of the controls and the spinner. */
    private fun ComposeUiTest.picture(): Color {
        waitForIdle()
        val pixels = onRoot().captureToImage().toPixelMap()
        return pixels[pixels.width / 4, pixels.height / 2]
    }
}
