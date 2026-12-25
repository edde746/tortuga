package com.edde746.tortuga.ui.player

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performMultiModalInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.v2.runComposeUiTest
import com.edde746.tortuga.input.InputEvent
import com.edde746.tortuga.input.PlayerCommand
import com.edde746.tortuga.model.FormFactor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * One finger on the video on a phone, the controls down: a tap stays a tap, a finger held still is a hold and no tap,
 * a drag up or down is a swipe from where it went down, and a drag sideways is nothing.
 */
@OptIn(ExperimentalTestApi::class)
class PlayerTouchTest {
    private fun touches(takeHolds: Boolean = true, gesture: TouchInjectionScope.() -> Unit): List<InputEvent> {
        val events = mutableListOf<InputEvent>()
        runComposeUiTest {
            player(FormFactor.HANDHELD, onInput = { events += it; it !is InputEvent.Hold || takeHolds }) {
                testPlayerState().copy(controlsVisible = false)
            }
            onRoot().performTouchInput(gesture)
            waitForIdle()
        }
        return events
    }

    @Test
    fun aTapIsAClick() {
        val events = touches { click(Offset(width * 0.8f, height * 0.5f)) }
        assertEquals(listOf<InputEvent>(InputEvent.Click(0.8f, touch = true)), events)
    }

    @Test
    fun aFingerHeldStillIsAHoldUntilItLiftsAndNoTap() {
        val events = touches {
            down(Offset(width * 0.5f, height * 0.5f))
            advanceEventTime(1500)
            up()
        }
        assertEquals(listOf<InputEvent>(InputEvent.Hold(true), InputEvent.Hold(false)), events)
    }

    @Test
    fun aHoldTheStoreLeavesAloneIsTheTapItWas() {
        val events = touches(takeHolds = false) {
            down(Offset(width * 0.5f, height * 0.5f))
            advanceEventTime(1500)
            up()
        }
        assertEquals(listOf(InputEvent.Hold(true), InputEvent.Click(0.5f, touch = true)), events)
    }

    @Test
    fun aDragUpIsASwipeFromWhereItWentDown() {
        val events = touches { swipeUp(startY = height * 0.8f, endY = height * 0.3f, durationMillis = 300) }
        val swipes = events.filterIsInstance<InputEvent.Swipe>()
        assertTrue(swipes.isNotEmpty() && swipes.size == events.size, "only swipes: $events")
        assertTrue(swipes.all { it.x == 0.5f && it.y == 0.8f }, "from where it went down: $swipes")
        assertEquals(0.5, swipes.sumOf { it.distance }, 0.01, "up by half the player's height")
    }

    @Test
    fun aDragSidewaysIsNothing() {
        val events = touches { swipeLeft(startX = width * 0.8f, endX = width * 0.2f, durationMillis = 300) }
        assertEquals(emptyList(), events)
    }

    /** On a desktop's touch screen the finger takes the hover from a mouse resting in the window and gives it back. */
    @Test
    fun aTapWithAMouseRestingInTheWindowIsOnlyAClick() {
        val events = mutableListOf<InputEvent>()
        runComposeUiTest {
            player(FormFactor.DESKTOP, onInput = { events += it; true }) { testPlayerState().copy(controlsVisible = false) }
            onRoot().performMouseInput { moveTo(center) }
            waitForIdle()
            events.clear()
            onRoot().performMultiModalInput {
                mouse { exit() }
                touch { click(Offset(width * 0.8f, height * 0.5f)) }
                mouse { enter() }
            }
            waitForIdle()
            assertEquals(listOf<InputEvent>(InputEvent.Click(0.8f, touch = true)), events)
            events.clear()
            onRoot().performMouseInput { exit() }
            mainClock.advanceTimeBy(100)
            assertEquals(listOf<InputEvent>(InputEvent.PointerExit), events, "the mouse leaving the window")
        }
    }

    /** A mouse left resting on the controls lets them go as a finger taps the video, so that the tap can hide them. */
    @Test
    fun aTapWithAMouseRestingOnTheControlsLetsThemGo() {
        val events = mutableListOf<InputEvent>()
        runComposeUiTest {
            player(FormFactor.DESKTOP, onInput = { events += it; true }) { testPlayerState() }
            val button = onNodeWithContentDescription("Pause").fetchSemanticsNode().boundsInRoot.center
            onRoot().performMouseInput { moveTo(button) }
            waitForIdle()
            assertEquals(InputEvent.PointerMove(overControls = true), events.last())
            events.clear()
            onRoot().performMultiModalInput {
                mouse { exit() }
                touch { click(Offset(width * 0.8f, height * 0.5f)) }
                mouse { enter() }
            }
            waitForIdle()
            assertEquals(listOf(InputEvent.PointerOffControls, InputEvent.Click(0.8f, touch = true)), events)
        }
    }

    /**
     * A finger on Play/Pause holds the controls (`PointerDown`) from the moment it goes down, so their timer can't take
     * the button away under it, and lets them go as it lifts, the tap pausing.
     */
    @Test
    fun aFingerOnAControlHoldsTheControlsUntilItLiftsAndTheTapActs() {
        val events = mutableListOf<InputEvent>()
        val commands = mutableListOf<PlayerCommand>()
        val presses = { events.filter { it is InputEvent.PointerDown || it is InputEvent.PointerUp }.map { it::class } }
        runComposeUiTest {
            player(FormFactor.HANDHELD, onCommand = { commands += it }, onInput = { events += it; false }) { testPlayerState() }
            val button = onNodeWithContentDescription("Pause")
            button.performTouchInput { down(center) }
            waitForIdle()
            assertEquals(listOf(InputEvent.PointerDown::class), presses(), "held as the finger goes down")
            assertEquals(emptyList(), commands, "nothing acts before the finger lifts")
            button.performTouchInput { up() }
            waitForIdle()
        }
        assertEquals(listOf(InputEvent.PointerDown::class, InputEvent.PointerUp::class), presses(), "let go as it lifts")
        assertEquals(listOf<PlayerCommand>(PlayerCommand.TogglePause), commands)
    }

    /**
     * A finger on the controls that the system takes away (a back swipe, a screenshot) lets them go as a lift does, and
     * presses nothing: held for good they would neither hide nor let Back do anything but close the video.
     */
    @Test
    fun aFingerTheSystemTakesAwayLetsTheControlsGo() {
        val events = mutableListOf<InputEvent>()
        val commands = mutableListOf<PlayerCommand>()
        runComposeUiTest {
            player(FormFactor.HANDHELD, onCommand = { commands += it }, onInput = { events += it; false }) { testPlayerState() }
            onNodeWithContentDescription("Pause").performTouchInput {
                down(center)
                cancel()
            }
            waitForIdle()
        }
        val down = events.filterIsInstance<InputEvent.PointerDown>().map { it.pointer }
        assertEquals(1, down.size, "the finger holds the controls")
        assertEquals(down, events.filterIsInstance<InputEvent.PointerUp>().map { it.pointer }, "let go as the system takes it")
        assertEquals(emptyList(), commands)
    }
}
