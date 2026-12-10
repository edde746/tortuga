package com.edde746.tortuga.ui.detail

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.edde746.tortuga.model.FormFactor
import com.edde746.tortuga.ui.adaptive.AdaptiveLayout
import com.edde746.tortuga.ui.theme.TortugaTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** An episode row on a phone in an Arabic interface: Detail's and the Calendar's, whose titles are the addon's. */
@OptIn(ExperimentalTestApi::class)
class EpisodeListRowTextTest {
    private val title = "The Printing Press Runs All Night"
    private val infoLine = "Wednesday, 14 January 2026 · 58 min · Season finale, extended edition"

    /**
     * An English title over two lines reads left to right with its lines against the interface's start edge (the
     * right), level with the overview under it.
     */
    @Test
    fun anEnglishTitleKeepsToTheInterfacesStartEdge() = runComposeUiTest {
        setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                TortugaTheme {
                    Box(Modifier.size(360.dp, 400.dp)) {
                        AdaptiveLayout(FormFactor.HANDHELD) {
                            EpisodeListRow(title, infoLine, overview = null, hiddenOverviewLabel = null, onClick = {}) {
                                EpisodeThumbnail(null, blurred = false, Modifier.width(128.dp))
                            }
                        }
                    }
                }
            }
        }
        val name = layout(title)
        assertEquals(2, name.lineCount, "the title isn't over two lines")
        assertEquals(ResolvedTextDirection.Ltr, name.getParagraphDirection(0))
        val last = name.lineCount - 1
        assertTrue(name.size.width - name.getLineRight(last) < name.getLineLeft(last), "the title's last line runs ${name.getLineLeft(last)}–${name.getLineRight(last)} in a box ${name.size.width} wide, off the start edge")
    }

    private fun ComposeUiTest.layout(text: String): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        onNode(hasText(text), useUnmergedTree = true).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.single()
    }
}
