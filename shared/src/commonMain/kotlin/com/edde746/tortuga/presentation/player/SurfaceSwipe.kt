package com.edde746.tortuga.presentation.player

import com.edde746.tortuga.input.InputKey
import kotlin.math.abs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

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

/**
 * The left and right of the first Siri Remote, whose touch surface has no ring around it: a click anywhere on it comes
 * as Select, and a touch on its edge without a click as that edge's arrow. A click on the left or right edge is that
 * arrow here ([select]), and an arrow from a touch alone is none ([tapped]), so only a click skips. Fed by where the
 * finger is ([touched]), the surface's clicks ([clicked]) and the swipes that scrub ([swiped]).
 */
class SurfaceClicks internal constructor(private val timeSource: TimeSource) {
    constructor() : this(TimeSource.Monotonic)

    /** The edge the finger rests on. */
    private var edge: InputKey? = null
    private var touching = false
    private var lifted: TimeMark? = null

    /** The edge the click under way went down on. */
    private var click: InputKey? = null

    /** The scrub under way was moved last by a click on an edge, which the next one moves on. */
    private var stepping = false

    /** The finger is at [x], [y] of the surface: -1 to 1 from its left and its bottom, both 0 once it lifted. */
    fun touched(x: Float, y: Float) {
        val on = x != 0f || y != 0f
        if (touching && !on) lifted = timeSource.markNow()
        touching = on
        edge = when {
            abs(x) < EDGE || abs(x) <= abs(y) -> null
            x > 0 -> InputKey.RIGHT
            else -> InputKey.LEFT
        }
    }

    /** The surface went down. */
    fun clicked() {
        click = edge
    }

    /** A swipe moved the scrub's preview: the next click commits it, wherever the finger ended up. */
    fun swiped() {
        stepping = false
    }

    /** What the Select that came of the last click is: the arrow of the edge clicked, else Select. */
    fun select(scrubbing: Boolean): InputKey {
        val edge = click ?: return InputKey.SELECT
        click = null
        if (scrubbing && !stepping) return InputKey.SELECT
        stepping = true
        return edge
    }

    /** An arrow that comes now is a touch's on the surface, without a click. */
    fun tapped(): Boolean = touching || lifted?.let { it.elapsedNow() < TAP } == true

    private companion object {
        /** How far from the centre, of the way to the side, a finger rests on an edge. */
        const val EDGE = 0.5f

        /** How long after the finger lifted its tap's arrow may come. */
        val TAP = 300.milliseconds
    }
}
