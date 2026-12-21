package com.edde746.tortuga.presentation.player

import kotlin.math.abs

/**
 * One finger's horizontal swipe on a remote's touch surface (the Siri Remote's) as a drag along the timeline, from
 * where the bar stood as it [began]. It scrubs only once it has travelled [DEAD_ZONE] of the surface's width, so the
 * few points a finger rolls as it clicks never move the preview; a click while the finger is down ([click]) makes the
 * rest of the touch the click's, so a click that commits a scrub (Select) doesn't start another as the finger lifts.
 * Past the dead zone the preview follows the finger from the bar's place, without a jump.
 */
class SurfaceSwipe {
    private var start = 0.0

    /** The travel already spent when the swipe began scrubbing; null before it scrubs. */
    private var offset: Double? = null
    private var armed = false

    /** A finger began a horizontal swipe with the bar at [progress] (0–1). */
    fun began(progress: Double) {
        start = progress
        offset = null
        armed = true
    }

    /** The surface was clicked while the finger was down: this touch scrubs no more. */
    fun click() {
        armed = false
    }

    /**
     * The finger has travelled [travel] of the surface's width since it began (negative to the left): where the
     * preview goes (0–1), or null while the touch doesn't scrub.
     */
    fun moved(travel: Double): Double? {
        if (!armed) return null
        val spent = offset ?: if (abs(travel) < DEAD_ZONE) {
            return null
        } else {
            (if (travel > 0) DEAD_ZONE else -DEAD_ZONE).also { offset = it }
        }
        return (start + travel - spent).coerceIn(0.0, 1.0)
    }

    /** The finger lifted, or the swipe was cancelled. */
    fun ended() {
        armed = false
        offset = null
    }

    companion object {
        /** How much of the surface's width a finger travels before its swipe scrubs. */
        const val DEAD_ZONE = 0.08
    }
}
