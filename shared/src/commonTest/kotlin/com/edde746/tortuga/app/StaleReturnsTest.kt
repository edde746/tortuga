package com.edde746.tortuga.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes

class StaleReturnsTest {
    @Test
    fun onlyAReturnAfterFiveMinutesOrMoreAwayIsStale() = runTest {
        val visible = MutableStateFlow(true)
        var now = 1_000_000L
        var returns = 0
        backgroundScope.launch { visible.returnsAfter(STALE_AFTER) { now }.collect { returns++ } }
        runCurrent()
        assertEquals(0, returns, "the first sight isn't a return")

        fun away(millis: Long) {
            visible.value = false
            runCurrent()
            now += millis
            visible.value = true
            runCurrent()
        }
        away(4.minutes.inWholeMilliseconds)
        assertEquals(0, returns, "four minutes away")
        away(5.minutes.inWholeMilliseconds)
        assertEquals(1, returns, "five minutes away")
        // The device slept overnight: the wall clock counts it.
        away(14 * 60.minutes.inWholeMilliseconds)
        assertEquals(2, returns)
        away(-60_000)
        assertEquals(3, returns, "a clock set back while away counts as long")
    }
}
