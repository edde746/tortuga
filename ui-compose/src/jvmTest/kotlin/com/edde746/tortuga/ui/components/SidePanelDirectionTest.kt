package com.edde746.tortuga.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.edde746.tortuga.model.FormFactor
import com.edde746.tortuga.ui.adaptive.AdaptiveLayout
import com.edde746.tortuga.ui.theme.TortugaTheme
import kotlin.test.Test
import kotlin.test.assertTrue

/** TV's side panel slides in from the edge it stands at: the right one, and the left one in a right-to-left layout. */
@OptIn(ExperimentalTestApi::class)
class SidePanelDirectionTest {
    @Test
    fun thePanelComesFromTheRightEdge() = runComposeUiTest {
        val (sliding, settled) = opening(LayoutDirection.Ltr)
        assertTrue(sliding > settled, "the title at $sliding while the panel slides, $settled at rest")
    }

    @Test
    fun rightToLeftThePanelComesFromTheLeftEdge() = runComposeUiTest {
        val (sliding, settled) = opening(LayoutDirection.Rtl)
        assertTrue(sliding < settled, "the title at $sliding while the panel slides, $settled at rest")
    }

    /** The title's left edge while the panel slides in, then at rest. */
    private fun ComposeUiTest.opening(direction: LayoutDirection): Pair<Dp, Dp> {
        mainClock.autoAdvance = false
        setContent {
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
                TortugaTheme {
                    Box(Modifier.size(960.dp, 540.dp)) {
                        AdaptiveLayout(FormFactor.TV) {
                            OverlayHostBox(Modifier.fillMaxSize()) { TortugaSheet(onDismiss = {}, title = "Options") {} }
                        }
                    }
                }
            }
        }
        mainClock.advanceTimeBy(100)
        val sliding = onNodeWithText("Options").getUnclippedBoundsInRoot().left
        mainClock.advanceTimeBy(1000)
        return sliding to onNodeWithText("Options").getUnclippedBoundsInRoot().left
    }
}
