package com.edde746.tortuga.ui.navigation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.navigationevent.NavigationEventDispatcher
import androidx.navigationevent.NavigationEventDispatcherOwner
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import com.edde746.tortuga.model.FormFactor
import com.edde746.tortuga.presentation.navigation.TopLevelDestination
import com.edde746.tortuga.ui.adaptive.AdaptiveLayout
import com.edde746.tortuga.ui.components.OverlayHostBox
import com.edde746.tortuga.ui.components.TortugaButton
import com.edde746.tortuga.ui.theme.TortugaTheme
import dev.edde746.focus.LocalScreenFocus
import dev.edde746.focus.RestoreFocus
import dev.edde746.focus.ScreenFocus
import dev.edde746.focus.arrowKeyFocus
import dev.edde746.focus.focusGate
import dev.edde746.focus.rememberFocus
import dev.edde746.focus.rememberFocusMemory
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * On TV, Right from the navigation column goes back to the element focus left the screen from, not to the one level
 * with the focused destination; after a destination picked in the column showed another screen, one Right enters that
 * screen.
 */
@OptIn(ExperimentalTestApi::class)
class TvColumnReturnTest {
    private var screens by mutableStateOf(listOf(PAGE))

    @Test
    fun rightFromTheColumnGoesBackToTheElementFocusLeftFrom() = runComposeUiTest {
        app()
        waitForIdle()
        onNodeWithText(TOP).assertIsFocused()
        press(Key.DirectionDown)
        onNodeWithText(BOTTOM).assertIsFocused()

        press(Key.DirectionLeft)
        onNodeWithText(BOTTOM).assertIsNotFocused()
        press(Key.DirectionRight)
        onNodeWithText(BOTTOM).assertIsFocused()
    }

    @Test
    fun oneRightFromTheColumnEntersTheScreenADestinationPickedThereShows() = runComposeUiTest {
        app()
        waitForIdle()
        press(Key.DirectionDown)
        press(Key.DirectionLeft)
        onNodeWithText(BOTTOM).assertIsNotFocused()
        press(Key.Enter)
        assertEquals(listOf(EDITOR), screens)
        press(Key.DirectionRight)
        val focused = listOf(NAME, SAVE).filter { onNodeWithText(it).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Focused) == true }
        assertEquals(1, focused.size, "focus in the screen shown: $focused")
    }

    private fun ComposeUiTest.press(key: Key) {
        onRoot().performKeyInput { pressKey(key) }
        waitForIdle()
    }

    /** The TV column on Home beside [screens], the last one on view, each with its own focus home and gate. */
    private fun ComposeUiTest.app() = setContent {
        val owner = remember {
            object : NavigationEventDispatcherOwner {
                override val navigationEventDispatcher = NavigationEventDispatcher()
            }
        }
        CompositionLocalProvider(LocalNavigationEventDispatcherOwner provides owner) {
            TortugaTheme {
                Box(Modifier.size(960.dp, 540.dp)) {
                    AdaptiveLayout(FormFactor.TV, Modifier.arrowKeyFocus()) {
                        OverlayHostBox {
                            NavigationScaffold(
                                destinations = TopLevelDestination.entries,
                                selected = TopLevelDestination.BOARD,
                                onSelect = { screens = listOf(EDITOR) },
                                showNavigation = true,
                            ) {
                                Box(Modifier.fillMaxSize()) {
                                    for (name in screens) key(name) { Screen(name, onView = { screens.last() == name }) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * [PAGE]: two buttons in the screen's focus memory, one level with the column's destinations and one far below them;
     * [EDITOR]: two buttons at its top.
     */
    @Composable
    private fun Screen(name: String, onView: () -> Boolean) {
        val screen = remember { ScreenFocus(onView) }
        Box(Modifier.fillMaxSize().then(screen.modifier).focusGate(onView)) {
            CompositionLocalProvider(LocalScreenFocus provides screen) {
                if (name == PAGE) {
                    val memory = rememberFocusMemory()
                    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.SpaceBetween) {
                        TortugaButton(TOP, {}, Modifier.rememberFocus(memory, "top"))
                        TortugaButton(BOTTOM, {}, Modifier.rememberFocus(memory, "bottom"))
                    }
                    RestoreFocus(memory, ready = true, fallback = "top")
                } else {
                    val memory = rememberFocusMemory()
                    Column {
                        TortugaButton(NAME, {}, Modifier.rememberFocus(memory, "name"))
                        TortugaButton(SAVE, {}, Modifier.rememberFocus(memory, "save"))
                    }
                    RestoreFocus(memory, ready = true, fallback = "name")
                }
            }
        }
    }

    private companion object {
        const val PAGE = "page"
        const val EDITOR = "editor"
        const val TOP = "Top"
        const val BOTTOM = "Bottom"
        const val NAME = "Name"
        const val SAVE = "Save"
    }
}
