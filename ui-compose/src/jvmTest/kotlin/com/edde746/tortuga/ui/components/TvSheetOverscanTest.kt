package com.edde746.tortuga.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.edde746.tortuga.model.FormFactor
import com.edde746.tortuga.ui.adaptive.AdaptiveLayout
import com.edde746.tortuga.ui.theme.TortugaTheme
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * On a TV (960 × 540 dp) a sheet's last entry, scrolled into view, ends above the screen's overscan band, 27 dp (5 %)
 * from its bottom edge, which a TV that overscans cuts off: the side panel's and the media item menu's (the bottom
 * sheet's) alike.
 */
@OptIn(ExperimentalTestApi::class)
class TvSheetOverscanTest {
    @Test
    fun theSidePanelsLastEntryEndsAboveTheOverscanBand() = runComposeUiTest {
        sheet(bottom = false)
        assertAboveOverscan()
    }

    @Test
    fun theMediaMenusLastEntryEndsAboveTheOverscanBand() = runComposeUiTest {
        sheet(bottom = true)
        assertAboveOverscan()
    }

    private fun ComposeUiTest.assertAboveOverscan() {
        onNodeWithText("Last").performScrollTo()
        waitForIdle()
        val last = onNodeWithText("Last").getUnclippedBoundsInRoot()
        assertTrue(last.bottom <= 540.dp - 27.dp, "the last entry ends at ${last.bottom} of 540 dp")
    }

    private fun ComposeUiTest.sheet(bottom: Boolean) = setContent {
        TortugaTheme {
            Box(Modifier.size(960.dp, 540.dp)) {
                AdaptiveLayout(FormFactor.TV) {
                    OverlayHostBox(Modifier.fillMaxSize()) {
                        TortugaSheet(onDismiss = {}, title = "Options", bottom = bottom) {
                            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                                repeat(20) { SheetOption("Option $it", onClick = {}) }
                                SheetOption("Last", onClick = {})
                            }
                        }
                    }
                }
            }
        }
    }
}
