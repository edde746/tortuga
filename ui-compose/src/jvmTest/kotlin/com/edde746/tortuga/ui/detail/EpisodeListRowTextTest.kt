package com.edde746.tortuga.ui.detail

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onRoot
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

/** An episode row's texts, Detail's and the Calendar's, whose titles are the addon's: in an Arabic interface, and not out yet. */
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

    /** An episode not out yet: its air date is as bright as another episode's, its title dimmer. */
    @Test
    fun anUpcomingEpisodesDateIsAsBrightAsAnothers() = runComposeUiTest {
        setContent {
            TortugaTheme {
                AdaptiveLayout(FormFactor.HANDHELD) {
                    Column(Modifier.size(500.dp, 400.dp).background(Color.Black)) {
                        for ((name, upcoming) in listOf("Out" to false, "Later" to true)) {
                            EpisodeListRow("$name title", "$name 14 January", overview = null, hiddenOverviewLabel = null, onClick = {}, dimmed = upcoming) {
                                EpisodeThumbnail(null, blurred = false, Modifier.width(128.dp))
                            }
                        }
                    }
                }
            }
        }
        val pixels = onRoot().captureToImage().toPixelMap()
        fun brightest(text: String): Float {
            val box = onNode(hasText(text), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            return (box.top.toInt() until box.bottom.toInt()).maxOf { y -> (box.left.toInt() until box.right.toInt()).maxOf { x -> pixels[x, y].red } }
        }
        assertEquals(brightest("Out 14 January"), brightest("Later 14 January"), 0.03f)
        assertTrue(brightest("Later title") < brightest("Out title") - 0.2f)
    }

    private fun ComposeUiTest.layout(text: String): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        onNode(hasText(text), useUnmergedTree = true).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.single()
    }
}
