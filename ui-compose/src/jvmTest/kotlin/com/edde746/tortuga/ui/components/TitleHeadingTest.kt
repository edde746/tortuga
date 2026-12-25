package com.edde746.tortuga.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.edde746.tortuga.model.FormFactor
import com.edde746.tortuga.ui.adaptive.AdaptiveLayout
import com.edde746.tortuga.ui.theme.TortugaTheme
import kotlin.test.Test

/** The title of a screen, a dialog, a sheet and TV's side panel is a heading, which a screen reader can move to. */
@OptIn(ExperimentalTestApi::class)
class TitleHeadingTest {
    @Test
    fun aScreensTitleIsAHeading() = assertHeading { ScreenHeader("Title") }

    @Test
    fun aDialogsTitleIsAHeading() = assertHeading { ModalOverlay(title = "Title", onDismiss = {}) {} }

    @Test
    fun aSheetsTitleIsAHeading() = assertHeading { TortugaSheet(onDismiss = {}, title = "Title") {} }

    @Test
    fun theSidePanelsTitleIsAHeading() = assertHeading(FormFactor.TV) { TortugaSheet(onDismiss = {}, title = "Title") {} }

    private fun assertHeading(formFactor: FormFactor = FormFactor.HANDHELD, content: @Composable () -> Unit) = runComposeUiTest {
        setContent {
            TortugaTheme {
                Box(Modifier.size(960.dp, 540.dp)) {
                    AdaptiveLayout(formFactor) { OverlayHostBox(Modifier.fillMaxSize()) { content() } }
                }
            }
        }
        onNodeWithText("Title").assert(isHeading())
    }
}
