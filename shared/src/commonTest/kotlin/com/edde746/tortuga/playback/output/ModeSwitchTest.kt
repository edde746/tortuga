@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.edde746.tortuga.playback.output

import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The player's way out waits for the display to leave the content's mode and hold its next one, 3 s at most. */
class ModeSwitchTest {
    private val content = 2
    private val own = 1

    @Test
    fun anExitWaitsForTheDisplayToLeaveTheContentModeAndHoldItsNewOne() = runTest {
        val display = MutableStateFlow<Int?>(content)
        val left = async { ModeSwitch.awaitLeft(display, content) }
        advanceTimeBy(500)
        assertFalse(left.isCompleted)
        display.value = own
        advanceTimeBy(ModeSwitch.EXIT_SETTLE_MS - 1)
        assertFalse(left.isCompleted)
        advanceTimeBy(2)
        assertTrue(left.await())
    }

    @Test
    fun anotherModeChangeStartsTheSettleAgain() = runTest {
        val display = MutableStateFlow<Int?>(content)
        val left = async { ModeSwitch.awaitLeft(display, content) }
        runCurrent()
        display.value = 3
        advanceTimeBy(200)
        display.value = own
        advanceTimeBy(ModeSwitch.EXIT_SETTLE_MS - 1)
        assertFalse(left.isCompleted)
        advanceTimeBy(2)
        assertTrue(left.await())
    }

    @Test
    fun aReturnToTheContentModeKeepsTheExitWaitingUntilTheWatchdog() = runTest {
        val display = MutableStateFlow<Int?>(content)
        val left = async { ModeSwitch.awaitLeft(display, content) }
        runCurrent()
        display.value = own
        advanceTimeBy(100)
        display.value = content
        advanceTimeBy(ModeSwitch.EXIT_SETTLE_MS)
        assertFalse(left.isCompleted)
        advanceTimeBy(ModeSwitch.EXIT_WATCHDOG_MS)
        assertFalse(left.await())
    }
}
