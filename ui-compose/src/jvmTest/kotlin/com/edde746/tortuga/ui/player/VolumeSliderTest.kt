package com.edde746.tortuga.ui.player

import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import com.edde746.tortuga.input.InputContext
import com.edde746.tortuga.input.InputEvent
import com.edde746.tortuga.input.InputProfile
import com.edde746.tortuga.input.Keymap
import com.edde746.tortuga.input.PlayerCommand
import com.edde746.tortuga.model.FormFactor
import com.edde746.tortuga.presentation.player.VolumeState
import com.edde746.tortuga.strings.T
import com.edde746.tortuga.ui.theme.TortugaColors
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The desktop control bar's volume slider: a small round thumb on a thin track, set by the pointer and the keys; the
 * wheel over it, as over the rest of the bars, sets the player's volume as over the video.
 */
@OptIn(ExperimentalTestApi::class)
class VolumeSliderTest {
    private val commands = mutableListOf<PlayerCommand>()

    /** The thumb is a dot in proportion to the bar, not Material's 44 dp tall handle: 12 dp, 16 dp under the pointer. */
    @Test
    fun theThumbIsASmallDotThatGrowsUnderThePointer() = runComposeUiTest {
        player(FormFactor.DESKTOP) { testPlayerState().copy(volume = sixtyPercent) }
        val slider = slider()
        val resting = thumbHeight(slider)
        assertTrue(resting in 10..12, "the resting thumb is $resting dp tall")
        slider.performMouseInput { moveTo(center) }
        val hovered = thumbHeight(slider)
        assertTrue(hovered in 14..16, "the hovered thumb is $hovered dp tall")
    }

    /**
     * It says the volume to screen readers, and with keyboard focus (the thumb grows a step for it) the arrow keys step
     * it up and down: the player's keymap, which seeks with Right and Left over the video, leaves them to it.
     */
    @Test
    fun theArrowKeysStepTheVolume() = runComposeUiTest {
        player(FormFactor.DESKTOP, onCommand = { commands += it }, onInput = desktopKeymap()) { testPlayerState().copy(volume = sixtyPercent) }
        val slider = slider().assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "60%"))
        val sixty = 60.0
        slider.requestFocus().performKeyInput { pressKey(Key.DirectionRight) }
        runOnIdle { assertTrue(lastVolume() > sixty, "Right set ${lastVolume()}") }
        slider.performKeyInput { pressKey(Key.DirectionLeft) }
        runOnIdle { assertTrue(lastVolume() < sixty, "Left set ${lastVolume()}") }
        slider.assertIsFocused()
        val focused = thumbHeight(slider)
        assertTrue(focused in 14..16, "the focused thumb is $focused dp tall")
        runOnIdle { assertEquals(emptyList(), commands.filterIsInstance<PlayerCommand.SeekBy>(), "seeks while the slider had focus") }
    }

    /**
     * A wheel notch up over the slider, and over the top bar's Back, reaches the player once each; the slider moves only
     * as the player sets it.
     */
    @Test
    fun theWheelOverTheBarsGoesToThePlayerOnce() = runComposeUiTest {
        val wheels = mutableListOf<Double>()
        val onInput = { event: InputEvent ->
            if (event is InputEvent.Wheel) wheels += event.steps
            event is InputEvent.Wheel
        }
        player(FormFactor.DESKTOP, onCommand = { commands += it }, onInput = onInput) { testPlayerState().copy(volume = sixtyPercent) }
        slider().performMouseInput { moveTo(center); scroll(-1f) }
        onNodeWithContentDescription(T.nav.player.close).performMouseInput { moveTo(center); scroll(-1f) }
        runOnIdle {
            assertEquals(2, wheels.size, "wheel events the player got: $wheels")
            assertTrue(wheels.all { it > 0.0 }, "notches up: $wheels")
            assertEquals(emptyList(), commands.filterIsInstance<PlayerCommand.SetVolume>(), "the slider's own volume changes")
        }
    }

    /**
     * The player's keys as the desktop keymap takes them with the controls up and the focus the player reports
     * ([InputEvent.ControlFocus]); what it takes goes to [commands].
     */
    private fun desktopKeymap(): (InputEvent) -> Boolean {
        val keymap = Keymap.forProfile(InputProfile.DESKTOP)
        var onControl = false
        return { event ->
            when (event) {
                is InputEvent.ControlFocus -> {
                    onControl = event.onControl
                    true
                }
                is InputEvent.KeyDown -> keymap.key(event.key, event.modifiers, InputContext(controlsVisible = true, controlFocused = onControl))?.also { commands += it } != null
                else -> false
            }
        }
    }

    private val sixtyPercent = VolumeState(60, 0.6f, muted = false, label = "60%")

    // The timeline sets its progress too.
    private fun ComposeUiTest.slider() = onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress) and hasContentDescription(T.player.volume.title))

    private fun lastVolume() = commands.filterIsInstance<PlayerCommand.SetVolume>().last().percent

    /** The tallest run of the thumb's colour down any column of [slider]: the thumb's drawn height, in dp. */
    private fun ComposeUiTest.thumbHeight(slider: SemanticsNodeInteraction): Int {
        waitForIdle()
        val pixels = slider.captureToImage().toPixelMap()
        var tallest = 0
        for (x in 0 until pixels.width) {
            var run = 0
            for (y in 0 until pixels.height) {
                run = if (pixels[x, y] == TortugaColors.OnVideo) run + 1 else 0
                tallest = maxOf(tallest, run)
            }
        }
        return (tallest / density.density).roundToInt()
    }
}
