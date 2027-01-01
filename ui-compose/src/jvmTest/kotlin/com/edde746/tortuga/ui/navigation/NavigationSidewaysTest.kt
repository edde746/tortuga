package com.edde746.tortuga.ui.navigation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.edde746.tortuga.model.FormFactor
import com.edde746.tortuga.presentation.navigation.TopLevelDestination
import com.edde746.tortuga.presentation.probeName
import com.edde746.tortuga.ui.adaptive.AdaptiveLayout
import com.edde746.tortuga.ui.components.TortugaButton
import com.edde746.tortuga.ui.probe.FocusedProbe
import com.edde746.tortuga.ui.probe.LocalLayoutProbe
import com.edde746.tortuga.ui.probe.layoutProbe
import com.edde746.tortuga.ui.theme.TortugaTheme
import dev.edde746.focus.arrowKeyFocus
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The rail and the TV column lie beside the screen: Up and Down past the screen's last control stay on it, wherever in
 * the window it sits, and Left goes into the navigation.
 */
@OptIn(ExperimentalTestApi::class)
class NavigationSidewaysTest {
    private val probe = FocusedProbe()

    @Test
    fun upFromTheFootOfTheWindowStaysInTheScreenBesideTheTvColumn() = staysFrom(FormFactor.TV, Alignment.BottomStart, Key.DirectionUp)

    @Test
    fun downFromTheTopOfTheWindowStaysInTheScreenBesideTheTvColumn() = staysFrom(FormFactor.TV, Alignment.TopStart, Key.DirectionDown)

    @Test
    fun upFromTheFootOfTheWindowStaysInTheScreenBesideTheRail() = staysFrom(FormFactor.DESKTOP, Alignment.BottomStart, Key.DirectionUp)

    @Test
    fun downFromTheTopOfTheWindowStaysInTheScreenBesideTheRail() = staysFrom(FormFactor.DESKTOP, Alignment.TopStart, Key.DirectionDown)

    /** A screen whose one control sits [at] an edge, focused: [key] leaves focus on it, Left goes to the destination shown. */
    private fun staysFrom(formFactor: FormFactor, at: Alignment, key: Key) = runComposeUiTest {
        setContent {
            CompositionLocalProvider(LocalLayoutProbe provides probe) {
                TortugaTheme {
                    Box(Modifier.size(960.dp, 540.dp)) {
                        AdaptiveLayout(formFactor, Modifier.arrowKeyFocus()) {
                            NavigationScaffold(TopLevelDestination.entries, selected = TopLevelDestination.LIBRARY, onSelect = {}, showNavigation = true) {
                                Box(Modifier.fillMaxSize()) {
                                    TortugaButton(CONTENT, {}, Modifier.align(at).padding(start = 48.dp).layoutProbe("screen.content"))
                                }
                            }
                        }
                    }
                }
            }
        }
        onNodeWithText(CONTENT).requestFocus()
        waitForIdle()
        press(key)
        assertEquals("screen.content", probe.focused, "after $key")
        press(Key.DirectionLeft)
        // The rail is entered on the destination nearest the control, the TV column on the one shown.
        if (formFactor == FormFactor.TV) {
            assertEquals("nav.${TopLevelDestination.LIBRARY.probeName}", probe.focused, "after Left")
        } else {
            assertEquals(true, probe.focused?.startsWith("nav."), "Left went to ${probe.focused}")
        }
    }

    private fun ComposeUiTest.press(key: Key) {
        onRoot().performKeyInput { pressKey(key) }
        waitForIdle()
    }

    private companion object {
        const val CONTENT = "Content"
    }
}
