package com.edde746.tortuga.ui.player

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.LayoutDirection
import com.edde746.tortuga.model.FormFactor
import com.edde746.tortuga.presentation.player.LevelIndicator
import com.edde746.tortuga.presentation.player.LevelKind
import kotlin.test.Test
import kotlin.test.assertEquals

/** A swipe's level shows on the side it is swiped on, brightness left and volume right, whatever the layout's direction. */
@OptIn(ExperimentalTestApi::class)
class PlayerLevelSideTest {
    @Test
    fun theLevelsKeepTheirSidesRightToLeft() {
        for (direction in LayoutDirection.entries) for (kind in LevelKind.entries) runComposeUiTest {
            val probe = PlayerProbe()
            player(FormFactor.HANDHELD, probe = probe, direction = direction) {
                testPlayerState().copy(controlsVisible = false, level = LevelIndicator(kind, 0.5f, "50%", "50%"))
            }
            waitForIdle()
            val left = probe.bounds.getValue("player.level").center.x < 480 * density.density
            assertEquals(kind == LevelKind.BRIGHTNESS, left, "$kind on the left, $direction")
        }
    }
}
