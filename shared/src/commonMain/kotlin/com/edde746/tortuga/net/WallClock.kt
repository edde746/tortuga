package com.edde746.tortuga.net

import kotlinx.coroutines.delay
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Marks taken by this clock. Their age counts the time a device sleeps, which a monotonic clock leaves out on Android and
 * Linux; it is negative once the clock has been set back past them, which what goes by their age takes as too old.
 */
internal fun Clock.asTimeSource(): TimeSource = object : TimeSource {
    override fun markNow(): TimeMark {
        val at = now()
        return object : TimeMark {
            override fun elapsedNow(): Duration = now() - at
        }
    }
}

/**
 * Waits until [left] says none is left, asking it again at least every [LOOK]: a delay alone doesn't count the time a
 * device sleeps meanwhile.
 */
internal suspend fun delayWhileLeft(left: () -> Duration) {
    while (true) {
        val rest = left()
        if (!rest.isPositive()) return
        delay(minOf(rest, LOOK))
    }
}

private val LOOK = 1.minutes
