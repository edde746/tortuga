package com.edde746.tortuga.ui.components

import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import com.edde746.tortuga.model.FormFactor
import com.edde746.tortuga.ui.adaptive.AdaptiveLayout
import com.edde746.tortuga.ui.settings.PatternOverlay
import com.edde746.tortuga.ui.theme.TortugaTheme
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * A dialog in a window too short for it (a phone in landscape, the keyboard up) scrolls as a whole: its field, focused,
 * shows whole, and its title and buttons are reached by scrolling, each whole at its own height, the card within the
 * window. In a tall window the card is as tall as its content.
 */
@OptIn(ExperimentalTestApi::class)
class ModalOverlayFitTest {
    private val card = SemanticsMatcher.keyIsDefined(SemanticsProperties.PaneTitle)

    @Test
    fun aFieldDialogInAShortWindowScrollsAsAWhole() = runComposeUiTest {
        dialog(700.dp, 140.dp)
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasSetTextAction() and isFocused()).fetchSemanticsNodes().isNotEmpty() }
        assertWhole(onNode(hasSetTextAction()), "the focused field")
        scrollCard(by = -10_000f)
        assertWhole(onNode(hasText("Poster template") and SemanticsMatcher.keyNotDefined(SemanticsProperties.PaneTitle)), "the title at the top")
        scrollCard(by = 10_000f)
        assertWhole(onNode(hasText("Cancel") and hasClickAction()), "Cancel at the bottom")
        assertWhole(onNode(hasText("Save") and hasClickAction()), "Save at the bottom")
        val shown = onNode(card).getUnclippedBoundsInRoot()
        assertTrue(shown.bottom <= 140.dp && shown.top >= 0.dp, "the card leaves the window: $shown")
    }

    /** Scrolls the card [by] px, as a swipe or a screen reader does (to its end past either end). */
    private fun ComposeUiTest.scrollCard(by: Float) {
        onNode(card).performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, by) }
        waitForIdle()
    }

    @Test
    fun aDialogInATallWindowIsAsTallAsItsContent() = runComposeUiTest {
        dialog(700.dp, 900.dp)
        waitForIdle()
        val shown = onNode(card).getUnclippedBoundsInRoot()
        val save = onNode(hasText("Save") and hasClickAction()).getUnclippedBoundsInRoot()
        // The card ends its 24 dp padding under its buttons, whose touch target reaches 4 dp past their fill.
        assertTrue(shown.bottom - save.bottom in 19.dp..25.dp, "card ends at ${shown.bottom}, Save at ${save.bottom}")
    }

    private fun assertWhole(node: SemanticsNodeInteraction, what: String) {
        val whole = node.getUnclippedBoundsInRoot()
        val shown = node.getBoundsInRoot()
        assertTrue(whole.height >= 16.dp, "$what is ${whole.height} high")
        assertTrue(shown.height >= whole.height, "$what shows ${shown.height} of ${whole.height}")
    }

    /** A text setting's dialog (the poster template's) in a phone's window of [width] by [height]. */
    private fun ComposeUiTest.dialog(width: Dp, height: Dp) = setContent {
        TortugaTheme {
            AdaptiveLayout(FormFactor.HANDHELD) {
                OverlayHostBox(Modifier.size(width, height)) {
                    PatternOverlay(
                        title = "Poster template",
                        subtitle = "What the posters show.",
                        value = "{title}",
                        placeholder = "{title}",
                        probe = "dialog",
                        errorFor = { null },
                        onSave = {},
                        onClose = {},
                    )
                }
            }
        }
    }
}
