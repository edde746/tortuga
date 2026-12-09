package com.edde746.tortuga.ui.player

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runSkikoComposeUiTest
import androidx.compose.ui.unit.Density
import com.edde746.tortuga.model.FormFactor
import com.edde746.tortuga.presentation.player.ScrubState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The scrub's preview bubble takes its own height, not the timeline's: the time and the chapter's line show whole, in
 * the system's large font too, and the bubble sits above the bar.
 */
@OptIn(ExperimentalTestApi::class)
class ScrubBubbleTest {
    @Test
    fun theTimeAndTheChapterShowWholeAboveTheBarInALargeFont() = runSkikoComposeUiTest(size = Size(960f, 540f), density = Density(1f, fontScale = 1.5f)) {
        val probe = PlayerProbe()
        val preview = ScrubState(10.0, 0.5f, "0:10", "−0:05", chapter = "Opening Credits")
        player(FormFactor.DESKTOP, probe = probe, timeline = MutableStateFlow(testTimeline.copy(scrub = preview))) {
            testPlayerState().copy(scrubbing = true)
        }
        waitForIdle()
        val bar = probe.bounds.getValue("player.scrub")
        val time = onNodeWithText("0:10  −0:05").fetchSemanticsNode().boundsInRoot
        val chapter = onNodeWithText("Opening Credits").fetchSemanticsNode().boundsInRoot
        // labelLarge's line is 20 sp and labelMedium's 16 sp, here at 1.5×.
        assertTrue(time.height >= 29f, "the time is $time, cut to ${time.height} px")
        assertTrue(chapter.height >= 23f, "the chapter is $chapter, cut to ${chapter.height} px")
        assertTrue(time.bottom <= chapter.top + 1f, "the chapter $chapter under the time $time")
        assertTrue(chapter.bottom <= bar.top, "the bubble's chapter $chapter above the bar $bar")
    }
}
