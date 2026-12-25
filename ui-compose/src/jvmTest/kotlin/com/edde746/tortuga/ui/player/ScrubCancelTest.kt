package com.edde746.tortuga.ui.player

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import com.edde746.tortuga.input.PlayerCommand
import com.edde746.tortuga.model.FormFactor
import kotlin.test.Test
import kotlin.test.assertEquals

/** A press on the timeline: where it lands after the player's size changed, and a drag that ends without a release. */
@OptIn(ExperimentalTestApi::class)
class ScrubCancelTest {
    private fun List<PlayerCommand>.scrubs() = filter { it is PlayerCommand.ScrubTo || it == PlayerCommand.CommitScrub || it == PlayerCommand.CancelScrub }

    /** The player goes full screen with the controls up, the pointer already over the bar. */
    @Test
    fun aClickAfterAResizeLandsWhereItIs() = runComposeUiTest {
        val probe = PlayerProbe()
        val commands = mutableListOf<PlayerCommand>()
        var size by mutableStateOf(DpSize(640.dp, 360.dp))
        player(FormFactor.DESKTOP, probe = probe, onCommand = { commands += it }, frame = { Modifier.size(size) }) { testPlayerState(episodes = null) }
        waitForIdle()
        onRoot().performMouseInput { moveTo(probe.bounds.getValue("player.scrub").center) }
        waitForIdle()

        size = DpSize(960.dp, 540.dp)
        waitForIdle()
        onRoot().performMouseInput { click(probe.bounds.getValue("player.scrub").center) }
        runOnIdle {
            val scrubs = commands.scrubs()
            assertEquals(0.5, (scrubs.first() as PlayerCommand.ScrubTo).fraction, 0.01)
            assertEquals(PlayerCommand.CommitScrub, scrubs.last())
        }
    }

    /**
     * The system takes the touch mid-drag (its own swipe). Compose says so with an end that is consumed already, which
     * the frame stands in for: the desktop's test input has no cancel.
     */
    @Test
    fun aDragTheSystemTakesEndsItsScrubUnseeked() = runComposeUiTest {
        val probe = PlayerProbe()
        val commands = mutableListOf<PlayerCommand>()
        val takesEnds = Modifier.size(960.dp, 540.dp).pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { if (!it.pressed) it.consume() }
            }
        }
        player(FormFactor.HANDHELD, probe = probe, onCommand = { commands += it }, frame = { takesEnds }) { testPlayerState(episodes = null) }
        waitForIdle()
        val bar = probe.bounds.getValue("player.scrub")
        onRoot().performTouchInput {
            down(bar.center)
            moveTo(bar.center + Offset(bar.width / 4, 0f))
            up()
        }
        runOnIdle { assertEquals(PlayerCommand.CancelScrub, commands.scrubs().last(), "of $commands") }
    }

    /**
     * The timeline stops seeking mid-drag (a watch-together host takes control back), which starts the bar's pointer
     * input over.
     */
    @Test
    fun aDragWhoseGestureIsCancelledEndsItsScrub() = runComposeUiTest {
        val probe = PlayerProbe()
        val commands = mutableListOf<PlayerCommand>()
        var state by mutableStateOf(testPlayerState(episodes = null))
        player(FormFactor.DESKTOP, probe = probe, onCommand = { commands += it }) { state }
        waitForIdle()
        val bar = probe.bounds.getValue("player.scrub")
        onRoot().performMouseInput { moveTo(bar.center); press(); moveTo(bar.center + Offset(bar.width / 4, 0f)) }
        waitForIdle()

        state = state.copy(seekable = false)
        runOnIdle {
            assertEquals(PlayerCommand.CancelScrub, commands.scrubs().last(), "of $commands")
        }
    }
}
