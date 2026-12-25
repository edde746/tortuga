package com.edde746.tortuga.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.edde746.tortuga.model.FormFactor
import com.edde746.tortuga.presentation.board.OfflineState
import com.edde746.tortuga.ui.adaptive.AdaptiveLayout
import com.edde746.tortuga.ui.probe.FocusedProbe
import com.edde746.tortuga.ui.probe.LocalLayoutProbe
import com.edde746.tortuga.ui.theme.TortugaTheme
import dev.edde746.focus.arrowKeyFocus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The states a screen shows in place of its content, with one action under a title and a line. */
@OptIn(ExperimentalTestApi::class)
class MessageStatesTest {
    /**
     * On TV a remote's focus on the action (Ask a parent, which takes it as the blocked state shows; Go to Downloads)
     * reaches the harness under the action's name, not under the name of the state around it: a remote walked to the
     * action finds it there.
     */
    @Test
    fun onTvTheFocusedActionIsReportedUnderItsOwnName() {
        runComposeUiTest {
            val probe = tv { BlockedMessage("Not available on this profile", "Suggested 16+", "Ask a parent", {}, "detail.kidsBlock") }
            runOnIdle { assertEquals("detail.kidsBlock.action", probe.focused) }
        }
        runComposeUiTest {
            val probe = tv { OfflineMessage(OfflineState("You're offline", "Downloads still play.", "Go to Downloads"), {}) }
            onNode(hasClickAction()).requestFocus()
            runOnIdle { assertEquals("offline.openDownloads", probe.focused) }
        }
    }

    /**
     * On a phone's side at Android's largest font size a message is taller than the screen: it scrolls to its action,
     * which shows whole there. In a list, which has no height for it to fill, it lays out as tall as it needs.
     */
    @Test
    fun aMessageTallerThanTheScreenScrollsToItsAction() {
        val message = "Sign in to Tortuga to keep your library, your progress and your addons the same on every device you watch on."
        for (inList in listOf(false, true)) runComposeUiTest {
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f, fontScale = 2f)) {
                    TortugaTheme {
                        Box(Modifier.size(800.dp, 330.dp).testTag("screen")) {
                            AdaptiveLayout(FormFactor.HANDHELD) {
                                val state = @Composable { EmptyState(message, action = { TortugaButton("Sign in", {}) }) }
                                if (inList) LazyColumn { item { state() } } else state()
                            }
                        }
                    }
                }
            }
            val action = onNode(hasClickAction())
            val whole = action.fetchSemanticsNode().size.height
            assertTrue(whole > 0)
            // There the list scrolls, not the message.
            if (inList) return@runComposeUiTest
            action.performScrollTo()
            val shown = action.fetchSemanticsNode().boundsInRoot
            val screen = onNodeWithTag("screen").fetchSemanticsNode().boundsInRoot
            assertEquals(whole.toFloat(), shown.height, "the action is cut")
            assertTrue(shown.bottom <= screen.bottom, "the action is under the screen's edge")
        }
    }

    /** [content] on a 1080p TV (960 × 540 dp), the arrow keys as the D-pad; returns the probe its focus goes to. */
    private fun ComposeUiTest.tv(content: @Composable () -> Unit): FocusedProbe {
        val probe = FocusedProbe()
        setContent {
            CompositionLocalProvider(LocalLayoutProbe provides probe) {
                TortugaTheme {
                    Box(Modifier.size(960.dp, 540.dp)) { AdaptiveLayout(FormFactor.TV, Modifier.arrowKeyFocus()) { content() } }
                }
            }
        }
        waitForIdle()
        return probe
    }
}
