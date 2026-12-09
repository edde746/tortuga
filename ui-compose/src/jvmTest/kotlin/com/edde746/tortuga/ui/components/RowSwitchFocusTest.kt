package com.edde746.tortuga.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.edde746.tortuga.model.FormFactor
import com.edde746.tortuga.ui.adaptive.AdaptiveLayout
import com.edde746.tortuga.ui.theme.TortugaColors
import com.edde746.tortuga.ui.theme.TortugaTheme
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * An on switch reads as on whether its toggle row has focus or not: its track stays the primary fill it has at rest,
 * never the dark of a resting off switch, as the remote passes over it.
 */
@OptIn(ExperimentalTestApi::class)
class RowSwitchFocusTest {
    private val focused = FocusRequester()

    @Test
    fun aFocusedOnSwitchKeepsItsLightTrack() = runComposeUiTest {
        setContent {
            TortugaTheme {
                Box(Modifier.size(600.dp, 400.dp).background(Color.Black)) {
                    AdaptiveLayout(FormFactor.TV) {
                        Column(Modifier.padding(40.dp), verticalArrangement = Arrangement.spacedBy(40.dp)) {
                            SwitchRow("resting", Modifier)
                            SwitchRow("focused", Modifier.focusRequester(focused))
                        }
                    }
                }
            }
        }
        runOnIdle { focused.requestFocus() }
        waitForIdle()
        assertEquals(TortugaColors.Primary, trackStart("resting"), "the resting on switch's track")
        assertEquals(TortugaColors.Primary, trackStart("focused"), "the focused on switch's track")
    }

    /** The track 12 dp in from the switch's start, at its middle: clear of an on switch's thumb, inside its outline. */
    private fun ComposeUiTest.trackStart(tag: String): Color {
        val bounds = onNodeWithTag(tag, useUnmergedTree = true).getBoundsInRoot()
        val pixels = onRoot().captureToImage().toPixelMap()
        return with(density) { pixels[(bounds.left + 12.dp).toPx().roundToInt(), ((bounds.top + bounds.bottom) / 2).toPx().roundToInt()] }
    }

    @Composable
    private fun SwitchRow(tag: String, modifier: Modifier) {
        TortugaToggleSurface(checked = true, onCheckedChange = {}, modifier = modifier.size(300.dp, 64.dp)) {
            Box(Modifier.padding(16.dp).testTag(tag)) { RowSwitch(checked = true) }
        }
    }
}
