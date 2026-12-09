package com.edde746.tortuga.ui.player

import androidx.compose.ui.semantics.AccessibilityAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.v2.runComposeUiTest
import com.edde746.tortuga.format.formatTimecode
import com.edde746.tortuga.input.PlayerCommand
import com.edde746.tortuga.model.FormFactor
import com.edde746.tortuga.presentation.player.TimelineState
import com.edde746.tortuga.strings.T
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * What screen readers get of a video's timeline: the position in steps of a seek (10 s), so the store's report four
 * times a second changes nothing they hear until the position reaches the next step; their step forward or back (as
 * Android turns TalkBack's swipe or volume key into a value) seeks 10 s, and a value further away seeks there.
 */
@OptIn(ExperimentalTestApi::class)
class TimelineSemanticsTest {
    @Test
    fun theTimelineIsHeardInTenSecondSteps() = runComposeUiTest {
        val timeline = MutableStateFlow(at(120.0))
        player(FormFactor.HANDHELD, timeline = timeline) { testPlayerState() }
        val heard = semantics()
        for (seconds in listOf(120.25, 120.5, 121.0, 125.75, 129.75)) {
            timeline.value = at(seconds)
            assertEquals(heard, semantics(), "what screen readers get at $seconds s, against 120 s")
        }
        timeline.value = at(130.0)
        assertNotEquals(heard, semantics(), "what screen readers get at 130 s")
        onNodeWithContentDescription(T.player.timeline).assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "2:10 / 1:00:00"))
    }

    @Test
    fun aScreenReadersStepSeeksTenSecondsAndAValueSeeksThere() = runComposeUiTest {
        val commands = mutableListOf<PlayerCommand>()
        player(FormFactor.HANDHELD, onCommand = { commands += it }, timeline = MutableStateFlow(at(125.0))) { testPlayerState() }
        val bar = onNodeWithContentDescription(T.player.timeline)
        val range = bar.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo]
        // Android's accessibility delegate: a scroll forward or back sets the value a step of the range on.
        val step = (range.range.endInclusive - range.range.start) / (range.steps + 1)
        bar.performSemanticsAction(SemanticsActions.SetProgress) { it(range.current + step) }
        bar.performSemanticsAction(SemanticsActions.SetProgress) { it(range.current - step) }
        bar.performSemanticsAction(SemanticsActions.SetProgress) { it(0.5f) }
        runOnIdle { assertEquals(listOf(PlayerCommand.SeekBy(10.0), PlayerCommand.SeekBy(-10.0), PlayerCommand.SeekToFraction(0.5)), commands) }
    }

    /** An hour-long video's timeline at [seconds], as the store reports it. */
    private fun at(seconds: Double) = TimelineState(
        position = formatTimecode(seconds),
        duration = "1:00:00",
        remaining = "−" + formatTimecode(3600 - seconds),
        positionLabel = "${formatTimecode(seconds)} / 1:00:00",
        progress = (seconds / 3600).toFloat(),
        buffered = 1f,
        chapters = emptyList(),
        positionSeconds = seconds,
        durationSeconds = 3600.0,
        liveLabel = "",
    )

    /**
     * Every node's semantics as screen readers get them (the merged tree, without what a node clears below it): an
     * action by its label (Android tells them of an action's change only when its label does), not the function behind
     * it.
     */
    private fun ComposeUiTest.semantics(): List<String> {
        waitForIdle()
        val nodes = mutableListOf<String>()
        fun walk(node: SemanticsNode) {
            nodes += node.config.joinToString { (key, value) -> "${key.name}=${if (value is AccessibilityAction<*>) "action ${value.label}" else value}" }
            node.children.forEach(::walk)
        }
        walk(onRoot().fetchSemanticsNode())
        return nodes
    }
}
