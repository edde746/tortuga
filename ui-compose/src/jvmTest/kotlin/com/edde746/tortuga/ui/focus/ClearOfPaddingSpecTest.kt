package com.edde746.tortuga.ui.focus

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.edde746.tortuga.model.FormFactor
import com.edde746.tortuga.ui.adaptive.AdaptiveLayout
import com.edde746.tortuga.ui.components.ShelfRow
import com.edde746.tortuga.ui.theme.TortugaTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A focused element in a sideways row lands where the platform brings it (Android TV's pivot) while that is clear of
 * the row's padding; one the platform would leave in the padding stops at the padding's edge, so a shelf walked back to
 * its first card is back at rest, the card clear of the TV column.
 */
@OptIn(ExperimentalTestApi::class)
class ClearOfPaddingSpecTest {
    /** Android TV's pivot: the element's leading edge to 30 % of the row. */
    private val pivot = object : BringIntoViewSpec {
        override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float = offset - 0.3f * containerSize
    }

    /** Elsewhere: an element wholly in view stays, one past an edge comes just inside it. */
    private val nearest = object : BringIntoViewSpec {
        override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float = when {
            offset < 0f -> offset
            offset + size > containerSize -> offset + size - containerSize
            else -> 0f
        }
    }

    @Test
    fun aPivotClearOfThePaddingStaysWhereThePlatformPutsIt() {
        assertEquals(500f - 300f, ClearOfPaddingSpec(pivot, before = 120f, after = 48f).calculateScrollDistance(offset = 500f, size = 100f, containerSize = 1000f))
    }

    @Test
    fun anElementThePlatformLeavesInThePaddingStopsAtItsEdge() {
        val spec = ClearOfPaddingSpec(nearest, before = 120f, after = 48f)
        assertEquals(-130f, spec.calculateScrollDistance(offset = -10f, size = 100f, containerSize = 1000f), "past the start")
        assertEquals(-60f, spec.calculateScrollDistance(offset = 60f, size = 100f, containerSize = 1000f), "within the start padding")
        assertEquals(48f, spec.calculateScrollDistance(offset = 900f, size = 100f, containerSize = 1000f), "within the end padding")
        assertEquals(0f, spec.calculateScrollDistance(offset = 400f, size = 100f, containerSize = 1000f), "clear of both")
    }

    /** On a TV layout off Android TV (the desktop's), a shelf walked along and back to its first card is at rest. */
    @Test
    fun aShelfWalkedBackToItsFirstCardIsBackAtRest() = runComposeUiTest {
        val state = LazyListState()
        val first = FocusRequester()
        lateinit var focus: FocusManager
        setContent {
            focus = LocalFocusManager.current
            TortugaTheme {
                AdaptiveLayout(FormFactor.TV) {
                    Box(Modifier.width(600.dp)) {
                        ShelfRow("Movies", (0 until CARDS).toList(), key = { it }, state = state) { _, card ->
                            Box(Modifier.size(100.dp, 120.dp).then(if (card == 0) Modifier.focusRequester(first) else Modifier).focusable().testTag("card$card"))
                        }
                    }
                }
            }
        }
        runOnIdle { first.requestFocus() }
        // As a remote's Right and Left move it.
        repeat(6) { runOnIdle { focus.moveFocus(FocusDirection.Right) } }
        onNodeWithTag("card6").assertIsFocused()
        assertTrue(state.firstVisibleItemIndex > 0 || state.firstVisibleItemScrollOffset > 0, "the row scrolled along")
        repeat(6) { runOnIdle { focus.moveFocus(FocusDirection.Left) } }
        onNodeWithTag("card0").assertIsFocused()
        assertEquals(0 to 0, state.firstVisibleItemIndex to state.firstVisibleItemScrollOffset, "the row is back at its start")
    }

    private companion object {
        const val CARDS = 20
    }
}
