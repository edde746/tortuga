package com.edde746.tortuga.ui.app

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.edde746.focus.FocusHostBox
import dev.edde746.focus.ScreenFocus
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
class ScreenFocusTest {
    /**
     * The lobby's code field goes as its room opens the player: the player keeps the focus it takes, also while the
     * lobby fades out under it and once it is gone.
     */
    @Test
    fun aScreenOnItsWayOutLeavesFocusToTheOneOverIt() = runComposeUiTest {
        var joined by mutableStateOf(false)
        var gone by mutableStateOf(false)
        setContent {
            FocusHostBox {
                if (!gone) {
                    val lobby = remember { ScreenFocus { !joined } }
                    Box(Modifier.size(100.dp).screenFocus(lobby)) {
                        if (!joined) Box(Modifier.size(10.dp).testTag("field").focusable())
                    }
                }
                if (joined) {
                    val player = remember { FocusRequester() }
                    Box(Modifier.size(100.dp).testTag("player").focusRequester(player).focusable())
                    LaunchedEffect(Unit) { player.requestFocus() }
                }
            }
        }
        onNodeWithTag("field").requestFocus().assertIsFocused()

        joined = true
        waitForIdle()
        onNodeWithTag("player").assertIsFocused()
        gone = true
        waitForIdle()
        onNodeWithTag("player").assertIsFocused()
    }
}
