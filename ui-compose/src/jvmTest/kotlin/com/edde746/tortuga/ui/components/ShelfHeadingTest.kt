package com.edde746.tortuga.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.edde746.tortuga.model.FormFactor
import com.edde746.tortuga.ui.adaptive.AdaptiveLayout
import com.edde746.tortuga.ui.theme.TortugaTheme
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A shelf's heading on a phone, at the default font scale and at Android's largest (2.0). */
@OptIn(ExperimentalTestApi::class)
class ShelfHeadingTest {
    /** The heading and its See all are whole at either scale, and screen readers can jump to the heading. */
    @Test
    fun aShelfsHeadingIsWholeAtTheLargestFontScaleAndAHeading() {
        for (fontScale in listOf(1f, 2f)) runComposeUiTest {
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                    TortugaTheme {
                        Box(Modifier.size(412.dp, 800.dp)) {
                            AdaptiveLayout(FormFactor.HANDHELD) {
                                ShelfRow("Movies", listOf(1, 2), key = { it }, action = { HeaderAction("See all", onClick = {}) }) { _, _ ->
                                    Box(Modifier.size(100.dp))
                                }
                            }
                        }
                    }
                }
            }
            assertFalse(layout("Movies").didOverflowHeight, "the heading is cut at $fontScale")
            assertFalse(layout("See all").didOverflowHeight, "See all is cut at $fontScale")
            val heading = onNode(hasText("Movies"), useUnmergedTree = true).fetchSemanticsNode()
            assertTrue(SemanticsProperties.Heading in heading.config, "the shelf's title isn't a heading")
        }
    }

    private fun ComposeUiTest.layout(text: String): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        onNode(hasText(text), useUnmergedTree = true).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.single()
    }
}
