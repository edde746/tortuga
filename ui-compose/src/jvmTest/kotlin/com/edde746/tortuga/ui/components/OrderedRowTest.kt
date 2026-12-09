package com.edde746.tortuga.ui.components

import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.edde746.tortuga.model.FormFactor
import com.edde746.tortuga.ui.adaptive.AdaptiveLayout
import com.edde746.tortuga.ui.focus.arrowKeyFocus
import com.edde746.tortuga.ui.theme.TortugaTheme
import kotlin.test.Test

/**
 * Off TV an ordered row's own control (an addon's switch) and its ⋮ sit inside the row: the arrow keys still reach
 * them, Right from the row to the first of them and Left from it back to the row.
 */
@OptIn(ExperimentalTestApi::class)
class OrderedRowTest {
    @Test
    fun rightFromTheRowReachesItsControlAndLeftComesBack() = runComposeUiTest {
        row(withControl = true)
        row().requestFocus()
        onRoot().performKeyInput { pressKey(Key.DirectionRight) }
        onNodeWithText("Switch").assertIsFocused()

        onRoot().performKeyInput { pressKey(Key.DirectionLeft) }
        row().assertIsFocused()
    }

    @Test
    fun rightFromARowWithoutAControlReachesItsMenuButton() = runComposeUiTest {
        row(withControl = false)
        row().requestFocus()
        onRoot().performKeyInput { pressKey(Key.DirectionRight) }
        onNode(hasContentDescription("More actions")).assertIsFocused()

        onRoot().performKeyInput { pressKey(Key.DirectionLeft) }
        row().assertIsFocused()
    }

    private fun ComposeUiTest.row() = onNode(hasClickAction() and hasText("Addon"))

    private fun ComposeUiTest.row(withControl: Boolean) = setContent {
        TortugaTheme {
            AdaptiveLayout(FormFactor.DESKTOP, Modifier.arrowKeyFocus()) {
                val up = ItemMenuEntry("Move up", "up") {}
                val down = ItemMenuEntry("Move down", "down") {}
                OrderedRow(
                    actions = OrderedRowActions(up, down, "Move Addon up", "Move Addon down", canMoveUp = false, canMoveDown = true, remove = null),
                    title = "Addon",
                    moreLabel = "More actions",
                    probe = "row",
                    index = 0,
                    shape = RoundedCornerShape(12.dp),
                    onClick = {},
                    modifier = Modifier.width(600.dp),
                    control = if (withControl) ({ TortugaButton("Switch", {}) }) else null,
                ) { Text("Addon", Modifier.weight(1f)) }
            }
        }
    }
}
