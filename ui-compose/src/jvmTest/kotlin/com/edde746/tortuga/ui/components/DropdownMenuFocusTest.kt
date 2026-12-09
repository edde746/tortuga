package com.edde746.tortuga.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performKeyPress
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.navigationevent.DirectNavigationEventInput
import androidx.navigationevent.NavigationEventDispatcher
import androidx.navigationevent.NavigationEventDispatcherOwner
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import com.edde746.tortuga.model.FormFactor
import com.edde746.tortuga.ui.adaptive.AdaptiveLayout
import com.edde746.tortuga.ui.focus.LocalScreenFocus
import com.edde746.tortuga.ui.focus.RestoreFocus
import com.edde746.tortuga.ui.focus.ScreenFocus
import com.edde746.tortuga.ui.focus.rememberFocus
import com.edde746.tortuga.ui.focus.rememberFocusMemory
import com.edde746.tortuga.ui.theme.TortugaTheme
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * An item menu closed with the keyboard (an entry picked, Esc) gives focus back to the control that opened it, on the
 * desktop too, where the menu leaves at once. On TV an entry that opens an overlay (the list picker) opens it from that
 * control, so the overlay gives focus back there too, not to the screen's first element. The control is no element of
 * the screen's focus memory, which would find its way back to it on its own.
 */
@OptIn(ExperimentalTestApi::class, InternalComposeUiApi::class)
class DropdownMenuFocusTest {
    private var open by mutableStateOf(false)
    private var overlay by mutableStateOf(false)
    private var picked = 0
    private var screenBacks = 0

    /** Whether the entry opens the list picker ([overlay]). */
    private var opens = false
    private val dispatcher = NavigationEventDispatcher()

    /** The window's Back: Compose's desktop window turns an Escape going down that no control took into the system's back. */
    private val windowBack = DirectNavigationEventInput().also(dispatcher::addInput)

    @Test
    fun pickingAnEntryClosesTheMenuWithFocusBackOnItsControl() = runComposeUiTest {
        screen(FormFactor.DESKTOP)
        openWithEnter()

        onNode(hasClickAction() and hasText("Entry")).performKeyInput { pressKey(Key.Enter) }
        runOnIdle { assertEquals(1, picked) }
        onNodeWithText("Entry").assertDoesNotExist()
        onNodeWithText("Anchor").assertIsFocused()
    }

    /**
     * Escape closes the menu: no entry takes the key, so the window makes it the system's back, which the menu's popup
     * takes before the screen under it (whose own Back would leave it).
     */
    @Test
    fun escapeClosesTheMenuWithFocusBackOnItsControl() = runComposeUiTest {
        screen(FormFactor.DESKTOP)
        openWithEnter()

        pressEscapeAsTheWindowDoes(hasClickAction() and hasText("Entry"))
        onNodeWithText("Entry").assertDoesNotExist()
        onNodeWithText("Anchor").assertIsFocused()
        runOnIdle {
            assertEquals(0, picked)
            assertEquals(0, screenBacks)
        }
    }

    /**
     * TV: the entry opens a picker (Watchlists') once the menu's panel has given focus back; the picker closed, focus is
     * back on the menu's control, not on the panel's entry that was gone.
     */
    @Test
    fun onTvAPickerAnEntryOpensGivesFocusBackToTheMenusControl() = runComposeUiTest {
        opens = true
        screen(FormFactor.TV)
        openWithEnter()

        onNode(hasClickAction() and hasText("Entry")).performKeyInput { pressKey(Key.Enter) }
        onNode(hasClickAction() and hasText("Done")).assertIsFocused().performKeyInput { pressKey(Key.Enter) }
        onNodeWithText("Done").assertDoesNotExist()
        onNodeWithText("Anchor").assertIsFocused()
    }

    /** Focus on the anchor, Enter opens its menu; the menu's first entry takes focus. */
    private fun ComposeUiTest.openWithEnter() {
        waitForIdle()
        onNodeWithText("Anchor").requestFocus().performKeyInput { pressKey(Key.Enter) }
        onNode(hasClickAction() and hasText("Entry")).assertIsFocused()
    }

    /**
     * Escape's press and release as the desktop window delivers them: the press to the control that has focus
     * ([focused]), where, taken by nothing, it becomes the window's Back ([windowBack]); the release to the one that has
     * focus then.
     */
    private fun ComposeUiTest.pressEscapeAsTheWindowDoes(focused: SemanticsMatcher) {
        if (!onNode(focused).performKeyPress(KeyEvent(Key.Escape, KeyEventType.KeyDown))) windowBack.backCompleted()
        onNode(isFocused()).performKeyPress(KeyEvent(Key.Escape, KeyEventType.KeyUp))
    }

    /**
     * A screen whose focus memory holds its first button (its fallback), then the menu's control with its menu; the
     * entry opens the list picker, a sheet ([overlay]).
     */
    private fun ComposeUiTest.screen(formFactor: FormFactor) = setContent {
        val owner = object : NavigationEventDispatcherOwner {
            override val navigationEventDispatcher = dispatcher
        }
        CompositionLocalProvider(LocalNavigationEventDispatcherOwner provides owner) {
            TortugaTheme {
                AdaptiveLayout(formFactor) {
                    OverlayHostBox(Modifier.fillMaxSize()) {
                        NavigationBackHandler(rememberNavigationEventState(NavigationEventInfo.None), isBackEnabled = true, onBackCompleted = { screenBacks++ })
                        val screen = remember { ScreenFocus { true } }
                        Box(screen.modifier) {
                            CompositionLocalProvider(LocalScreenFocus provides screen) {
                                val memory = rememberFocusMemory()
                                Column {
                                    TortugaButton("First", {}, Modifier.rememberFocus(memory, "first"))
                                    Box {
                                        TortugaButton("Anchor", { open = true })
                                        val entry = ItemMenuEntry("Entry") {
                                            picked++
                                            overlay = opens
                                        }
                                        ItemMenu(open, { open = false }, listOf(entry), probe = "menu")
                                    }
                                }
                                RestoreFocus(memory, ready = true, fallback = "first")
                                if (overlay) TortugaSheet(onDismiss = { overlay = false }) { TortugaButton("Done", { overlay = false }) }
                            }
                        }
                    }
                }
            }
        }
    }
}
