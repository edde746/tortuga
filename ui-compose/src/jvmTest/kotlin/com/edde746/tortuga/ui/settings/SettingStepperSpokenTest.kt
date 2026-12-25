package com.edde746.tortuga.ui.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import com.edde746.tortuga.model.FormFactor
import com.edde746.tortuga.presentation.settings.SettingStepperRow
import com.edde746.tortuga.strings.T
import com.edde746.tortuga.ui.adaptive.AdaptiveLayout
import com.edde746.tortuga.ui.theme.TortugaTheme
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
class SettingStepperSpokenTest {
    /** TalkBack speaks a stepper's new value as + changes it, its focus still on the +. */
    @Test
    fun theNewValueIsSpokenAsThePlusChangesIt() = runComposeUiTest {
        var value by mutableStateOf(10)
        val title = "Seek forward"
        setContent {
            TortugaTheme {
                AdaptiveLayout(FormFactor.HANDHELD) {
                    val row = SettingStepperRow(
                        title, null, 0, "$value", min = 5, max = 30, step = 5, canDecrease = true, canIncrease = true,
                        decreaseLabel = T.settings.decreaseNamed(title), increaseLabel = T.settings.increaseNamed(title),
                    )
                    SettingStepperItem(row, { up -> value += if (up) 5 else -5 }, "stepper", RectangleShape)
                }
            }
        }
        onNodeWithContentDescription(T.settings.increaseNamed(title)).performClick()
        onNode(hasStateDescription("15")).assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
    }
}
