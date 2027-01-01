package com.edde746.tortuga.ui.navigation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalPlatformWindowInsets
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runSkikoComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.edde746.tortuga.model.FormFactor
import com.edde746.tortuga.presentation.navigation.TopLevelDestination
import com.edde746.tortuga.ui.KeyboardInsets
import com.edde746.tortuga.ui.adaptive.AdaptiveLayout
import com.edde746.tortuga.ui.theme.TortugaTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * On a phone the keyboard slides over the bottom bar: at each height on its way up and down the screen ends at the bar
 * or at the keyboard, whichever is higher, and the bar stays where it is, gone with its focus once the keyboard covers it.
 */
@OptIn(ExperimentalTestApi::class, InternalComposeUiApi::class)
class NavigationBarKeyboardTest {
    @Test
    fun theKeyboardSlidesOverAPhonesBottomBar() = slides(navigationBar = 24, cutout = 0)

    /** A phone held upside down: its cutout reaches further than the system's navigation bar. */
    @Test
    fun theKeyboardSlidesOverABottomBarAboveACutout() = slides(navigationBar = 24, cutout = 40)

    private fun slides(navigationBar: Int, cutout: Int) = runSkikoComposeUiTest(Size(412f, 700f), Density(1f)) {
        val foot = maxOf(navigationBar, cutout)
        val picked = mutableListOf<TopLevelDestination>()
        var keyboard by mutableIntStateOf(0)
        setContent {
            CompositionLocalProvider(LocalPlatformWindowInsets provides remember { KeyboardInsets(navigationBar, cutout) { keyboard } }) {
                TortugaTheme {
                    // The app lies above the system's navigation bar, the cutout and the keyboard, as its window pads it.
                    Box(
                        Modifier.fillMaxSize().layout { measurable, constraints ->
                            val app = measurable.measure(constraints.copy(minHeight = 0, maxHeight = constraints.maxHeight - maxOf(keyboard, foot)))
                            layout(constraints.maxWidth, constraints.maxHeight) { app.place(0, 0) }
                        },
                    ) {
                        AdaptiveLayout(FormFactor.HANDHELD) {
                            NavigationScaffold(TopLevelDestination.entries, TopLevelDestination.SEARCH, onSelect = { picked += it }, showNavigation = true) {
                                Box(Modifier.fillMaxSize().testTag("screen"))
                            }
                        }
                    }
                }
            }
        }
        val home = hasText(TopLevelDestination.BOARD.shortLabel)
        val barTop = onNodeWithTag("screen").getBoundsInRoot().bottom
        val label = onNode(home).getBoundsInRoot().top
        assertTrue(barTop < (700 - foot).dp, "no room for the bar: the screen ends at $barTop")
        onNode(home and hasClickAction()).requestFocus()
        for (height in listOf(10, 24, 40, 80, 200, 350, 200, 80, 40, 24, 10, 0)) {
            keyboard = height
            waitForIdle()
            val end = minOf(barTop, (700 - height).dp)
            assertEquals(end.value, onNodeWithTag("screen").getBoundsInRoot().bottom.value, 0.5f, "the screen's foot with the keyboard $height px high")
            if (end < barTop) {
                onNode(home).assertDoesNotExist()
                onRoot().performKeyInput { pressKey(Key.Enter) }
                assertEquals(emptyList(), picked, "Enter reached the covered bar")
            } else {
                assertEquals(label.value, onNode(home).getBoundsInRoot().top.value, 0.5f, "the bar with the keyboard $height px high")
            }
        }
    }
}
