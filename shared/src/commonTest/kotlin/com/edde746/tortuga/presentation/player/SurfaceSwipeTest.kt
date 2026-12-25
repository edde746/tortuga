package com.edde746.tortuga.presentation.player

import com.edde746.tortuga.input.InputKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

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

class SurfaceClicksTest {
    private val time = TestTimeSource()
    private val clicks = SurfaceClicks(time)

    private fun click(x: Float, y: Float, scrubbing: Boolean = false): InputKey {
        clicks.touched(x, y)
        clicks.clicked()
        clicks.touched(0f, 0f)
        return clicks.select(scrubbing)
    }

    @Test
    fun onlyAClickOnTheLeftOrRightEdgeIsAnArrow() {
        assertEquals(InputKey.RIGHT, click(0.8f, 0.1f))
        assertEquals(InputKey.LEFT, click(-0.6f, 0.4f))
        assertEquals(InputKey.SELECT, click(0.3f, -0.2f))
        assertEquals(InputKey.SELECT, click(0.1f, 0.9f))
        assertEquals(InputKey.SELECT, click(-0.7f, -0.8f))
        // Another remote's Select, no finger on this one.
        assertEquals(InputKey.SELECT, clicks.select(scrubbing = false))
    }

    @Test
    fun aClickOnAnEdgeMovesItsOwnScrubOnAndCommitsASwipes() {
        assertEquals(InputKey.RIGHT, click(0.8f, 0f))
        assertEquals(InputKey.RIGHT, click(0.8f, 0f, scrubbing = true))
        clicks.swiped()
        assertEquals(InputKey.SELECT, click(0.8f, 0f, scrubbing = true))
    }

    @Test
    fun anArrowThatComesWithATouchIsATapsAndLaterOnesAreNot() {
        assertFalse(clicks.tapped())
        clicks.touched(0.9f, 0f)
        assertTrue(clicks.tapped())
        clicks.touched(0f, 0f)
        assertTrue(clicks.tapped())
        time += 1.seconds
        assertFalse(clicks.tapped())
    }
}
