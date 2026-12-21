package com.edde746.tortuga.presentation.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SurfaceSwipeTest {
    @Test
    fun aFingerRollingAsItClicksNeverScrubs() {
        val swipe = SurfaceSwipe()
        swipe.began(0.4)
        assertNull(swipe.moved(0.03))
        assertNull(swipe.moved(-0.07))
        // The click lands: the rest of the touch, however far it then rolls, is the click's.
        swipe.click()
        assertNull(swipe.moved(0.2))
        assertNull(swipe.moved(-0.3))
    }

    @Test
    fun aSwipePastTheDeadZoneScrubsFromWhereTheBarStoodWithoutAJump() {
        val swipe = SurfaceSwipe()
        swipe.began(0.4)
        assertNull(swipe.moved(0.05))
        assertEquals(0.4, swipe.moved(SurfaceSwipe.DEAD_ZONE)!!, 1e-9)
        assertEquals(0.5, swipe.moved(SurfaceSwipe.DEAD_ZONE + 0.1)!!, 1e-9)
        // Back towards where it began, and past it: the preview follows without a jump at the dead zone.
        assertEquals(0.37, swipe.moved(0.05)!!, 1e-9)
        assertEquals(0.22, swipe.moved(-0.1)!!, 1e-9)
    }

    @Test
    fun aSwipeLeftScrubsBackAndStopsAtTheStart() {
        val swipe = SurfaceSwipe()
        swipe.began(0.1)
        assertEquals(0.05, swipe.moved(-SurfaceSwipe.DEAD_ZONE - 0.05)!!, 1e-9)
        assertEquals(0.0, swipe.moved(-0.9)!!, 1e-9)
    }

    @Test
    fun aClickThatCommitsTheScrubEndsItForTheRestOfTheTouch() {
        val swipe = SurfaceSwipe()
        swipe.began(0.5)
        assertEquals(0.6, swipe.moved(SurfaceSwipe.DEAD_ZONE + 0.1)!!, 1e-9)
        swipe.click()
        assertNull(swipe.moved(0.5))
    }

    @Test
    fun aLiftedFingerScrubsNoMoreUntilTheNextSwipe() {
        val swipe = SurfaceSwipe()
        assertNull(swipe.moved(0.5))
        swipe.began(0.5)
        swipe.moved(0.3)
        swipe.ended()
        assertNull(swipe.moved(0.4))
        swipe.began(0.2)
        assertNull(swipe.moved(0.02))
        assertEquals(0.3, swipe.moved(SurfaceSwipe.DEAD_ZONE + 0.1)!!, 1e-9)
    }
}
