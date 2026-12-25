package com.edde746.tortuga.ui.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.edde746.tortuga.model.FormFactor
import com.edde746.tortuga.presentation.settings.NoticePage
import com.edde746.tortuga.presentation.settings.NoticeText
import com.edde746.tortuga.ui.adaptive.AdaptiveLayout
import com.edde746.tortuga.ui.theme.TortugaTheme
import dev.edde746.focus.arrowKeyFocus
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
class NoticePaneTest {
    /** A kids profile's page has no link to focus: a remote's Down scrolls its text all the same. */
    @Test
    fun aRemoteScrollsAPageWithoutALink() = runComposeUiTest {
        val page = NoticePage(0, "Skiko", "Apache-2.0", linkLabel = null, texts = listOf(NoticeText("LICENSE", List(60) { "Paragraph $it" })))
        setContent {
            TortugaTheme {
                Box(Modifier.size(960.dp, 540.dp)) {
                    AdaptiveLayout(FormFactor.TV, Modifier.arrowKeyFocus()) { NoticePane(page, onLink = {}) }
                }
            }
        }
        waitForIdle()
        onNodeWithText("Paragraph 0").assertIsDisplayed()
        repeat(4) {
            onRoot().performKeyInput { pressKey(Key.DirectionDown) }
            waitForIdle()
        }
        onNodeWithText("Paragraph 0").assertDoesNotExist()
    }
}
