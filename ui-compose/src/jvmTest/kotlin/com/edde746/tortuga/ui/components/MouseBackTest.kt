package com.edde746.tortuga.ui.components

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.MouseButton
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.navigationevent.NavigationEventDispatcher
import androidx.navigationevent.NavigationEventDispatcherOwner
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import com.edde746.tortuga.model.FormFactor
import com.edde746.tortuga.ui.adaptive.AdaptiveLayout
import com.edde746.tortuga.ui.theme.TortugaTheme
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * On the desktop the mouse's back button goes back, once per press, wherever the pointer is: over an open sheet it
 * closes the sheet and leaves the screen under it, and with nothing open it is the screen's Back. Elsewhere (TV,
 * phones: Android makes its own Back of it) it does nothing of its own.
 */
@OptIn(ExperimentalTestApi::class)
class MouseBackTest {
    private val dispatcher = NavigationEventDispatcher()
    private var sheet by mutableStateOf(true)
    private var screenBacks = 0

    @Test
    fun onTheDesktopTheMouseBackButtonClosesTheSheetThenGoesBack() = runComposeUiTest {
        app(FormFactor.DESKTOP)
        pressBack()
        assertEquals(false, sheet, "the sheet after a back button press over it")
        assertEquals(0, screenBacks, "the screen's Backs while the sheet was open")
        pressBack()
        assertEquals(1, screenBacks, "the screen's Backs after a second press")
    }

    @Test
    fun onAPhoneTheMouseBackButtonIsLeftToTheSystem() = runComposeUiTest {
        app(FormFactor.HANDHELD)
        pressBack()
        assertEquals(true, sheet, "the sheet after a back button press over it")
    }

    private fun ComposeUiTest.pressBack() {
        onRoot().performMouseInput {
            press(MouseButton(BACK_BUTTON))
            release(MouseButton(BACK_BUTTON))
        }
        waitForIdle()
    }

    private fun ComposeUiTest.app(formFactor: FormFactor) = setContent {
        val owner = object : NavigationEventDispatcherOwner {
            override val navigationEventDispatcher = dispatcher
        }
        CompositionLocalProvider(LocalNavigationEventDispatcherOwner provides owner) {
            TortugaTheme {
                AdaptiveLayout(formFactor) {
                    OverlayHostBox(Modifier.fillMaxSize()) {
                        NavigationBackHandler(rememberNavigationEventState(NavigationEventInfo.None), isBackEnabled = true, onBackCompleted = { screenBacks++ })
                        if (sheet) {
                            TortugaSheet(onDismiss = { sheet = false }, title = "Options") {
                                TortugaButton("First", {})
                            }
                        }
                    }
                }
            }
        }
    }

    private companion object {
        /** The mouse's back button, the fourth (after primary, secondary and middle). */
        const val BACK_BUTTON = 3
    }
}
