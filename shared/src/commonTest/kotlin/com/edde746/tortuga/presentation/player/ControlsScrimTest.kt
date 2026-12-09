package com.edde746.tortuga.presentation.player

import com.edde746.tortuga.playback.DynamicRange
import com.edde746.tortuga.playback.VideoInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.math.pow

/** What the controls draw behind themselves over an SDR and an HDR picture ([ControlsScrim], [PlayerUiState.hdrPicture]). */
class ControlsScrimTest {
    @Test
    fun thePictureCountsAsHdrOnlyWhileAnHdrVideoGoesOutAsHdr() = playerTest {
        playing()
        assertFalse(state.hdrPicture, "nothing known yet")
        val hdrVideo = VideoInfo(3840, 2160, "hevc", 23.976, DynamicRange.HDR10)
        engineState { it.copy(video = hdrVideo, outputDynamicRange = DynamicRange.SDR) }
        assertFalse(state.hdrPicture, "an HDR video tone-mapped to SDR")
        for (range in listOf(DynamicRange.HDR10, DynamicRange.HLG, DynamicRange.DOLBY_VISION)) {
            engineState { it.copy(video = hdrVideo.copy(dynamicRange = range), outputDynamicRange = DynamicRange.HDR10) }
            assertTrue(state.hdrPicture, "$range out in PQ")
        }
        engineState { it.copy(video = hdrVideo.copy(dynamicRange = DynamicRange.SDR)) }
        assertFalse(state.hdrPicture, "the next file, SDR, in the same PQ output: its white is SDR white")
    }

    @Test
    fun overSdrEveryAlphaAndMutedTextStayAsTheUiDrawsThem() {
        assertEquals(0.45f, ControlsScrim.alpha(0.45f, hdr = false))
        assertTrue(ControlsScrim.textMuted(hdr = false))
    }

    @Test
    fun overHdrMutedTextDrawsAtTheFullTextColour() {
        assertFalse(ControlsScrim.textMuted(hdr = true))
    }

    @Test
    fun overHdrTheScrimKeepsItsClearMiddleAndWhereHalfGetsThroughOverSdrAThirtySecondOfThatDoes() {
        val reach = ControlsScrim.reach(0f, 1f)
        val sdr = ControlsScrim.stops(hdr = false, top = reach, bottom = reach)
        val hdr = ControlsScrim.stops(hdr = true, top = reach, bottom = reach)
        assertEquals(ScrimStop(0f, ControlsScrim.alpha(sdr.first().alpha, hdr = true)), hdr.first())
        assertEquals(ScrimStop(1f, ControlsScrim.alpha(sdr.last().alpha, hdr = true)), hdr.last())
        for (stop in hdr) {
            val sdrThrough = 1f - sdrAlpha(sdr, stop.position)
            val hdrThrough = 1f - stop.alpha
            assertTrue(hdrThrough <= sdrThrough + 1e-6f, "never lighter than over SDR, at ${stop.position}")
            if (sdrThrough == 1f) assertEquals(0f, stop.alpha, "clear where SDR's is, at ${stop.position}: no edge where the scrim starts")
            if (sdrThrough <= 0.5f) assertTrue(hdrThrough <= sdrThrough / 32 + 1e-6f, "at ${stop.position}")
        }
    }

    /**
     * White title lines whose far side is anywhere from 6 % to 30 % of the player's height in from their edge (a
     * landscape phone's episode line sits about 13 % down) read at 4.5:1 or more over a white frame: the scrim's black
     * there, composited in sRGB as the UIs draw it.
     */
    @Test
    fun theTitleLinesReadAt4Point5To1OverAWhiteFrameWhereverTheyEnd() {
        for (depth in listOf(0.06f, 0.13f, 0.2f, 0.3f)) {
            val top = ControlsScrim.reach(depth * 360f, 360f)
            val stops = ControlsScrim.stops(hdr = false, top = top, bottom = ControlsScrim.reach(0f, 360f))
            val background = 1f - sdrAlpha(stops, depth)
            val contrast = 1.05 / (linear(background) + 0.05)
            assertTrue(contrast >= 4.5, "title lines ending ${depth * 100} % down: $contrast:1")
        }
    }

    @Test
    fun withoutTextTheScrimReachesAFifthOfTheHeightAndClearsTheMiddle() {
        val reach = ControlsScrim.reach(0f, 1000f)
        assertEquals(0.2f, reach)
        val stops = ControlsScrim.stops(hdr = false, top = reach, bottom = reach)
        assertEquals(0f, sdrAlpha(stops, 0.5f))
        assertEquals(stops.first().alpha, stops.last().alpha, "both edges alike")
    }

    /** An sRGB channel [value] (0–1) as linear light, for WCAG's relative luminance. */
    private fun linear(value: Float): Double =
        if (value <= 0.04045f) value / 12.92 else ((value + 0.055) / 1.055).pow(2.4)

    /** The SDR scrim's alpha at [position], straight between its stops. */
    private fun sdrAlpha(stops: List<ScrimStop>, position: Float): Float {
        val after = stops.indexOfFirst { it.position >= position }
        if (after <= 0) return stops.first().alpha
        val (a, b) = stops[after - 1] to stops[after]
        return a.alpha + (b.alpha - a.alpha) * (position - a.position) / (b.position - a.position)
    }
}
