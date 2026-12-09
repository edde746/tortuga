package com.edde746.tortuga.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.edde746.tortuga.model.FormFactor
import com.edde746.tortuga.ui.adaptive.AdaptiveLayout
import com.edde746.tortuga.ui.theme.TortugaColors
import com.edde746.tortuga.ui.theme.TortugaTheme
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * As focus moves from one control to the next, each fades its fill between its rest and the primary fill, and on every
 * frame of the fade the content of both reads on its fill (at least 3:1): neither takes its new colour while its fill
 * still has the old one, nor fades through the fill's colour on its way.
 */
@OptIn(ExperimentalTestApi::class)
class FocusFadeContrastTest {
    private val first = FocusRequester()
    private val second = FocusRequester()

    @Test
    fun contentReadsOnItsFillOnEveryFrameOfAFocusMove() = runComposeUiTest {
        setContent {
            TortugaTheme {
                Box(Modifier.size(400.dp, 300.dp).background(Color.Black)) {
                    AdaptiveLayout(FormFactor.TV) {
                        Column(Modifier.padding(40.dp), verticalArrangement = Arrangement.spacedBy(40.dp)) {
                            Control("first", first)
                            Control("second", second)
                        }
                    }
                }
            }
        }
        runOnIdle { first.requestFocus() }
        waitForIdle()
        mainClock.autoAdvance = false
        runOnUiThread { second.requestFocus() }
        repeat(12) { frame ->
            mainClock.advanceTimeByFrame()
            val pixels = onRoot().captureToImage().toPixelMap()
            for (tag in listOf("first", "second")) {
                val bounds = onNodeWithTag(tag).getBoundsInRoot()
                val (fill, content) = with(density) {
                    pixels[(bounds.left + 4.dp).toPx().roundToInt(), (bounds.top + 4.dp).toPx().roundToInt()] to
                        pixels[((bounds.left + bounds.right) / 2).toPx().roundToInt(), ((bounds.top + bounds.bottom) / 2).toPx().roundToInt()]
                }
                val ratio = contrast(content, fill)
                assertTrue(ratio >= 3f, "frame ${frame + 1}: $tag's content $content on its fill $fill reads at $ratio:1")
            }
        }
        val pixels = onRoot().captureToImage().toPixelMap()
        val bounds = onNodeWithTag("second").getBoundsInRoot()
        val centre = with(density) { pixels[((bounds.left + bounds.right) / 2).toPx().roundToInt(), ((bounds.top + bounds.bottom) / 2).toPx().roundToInt()] }
        assertEquals(TortugaColors.OnPrimary, centre, "the focused control's content once the fade is over")
    }

    /** The contrast ratio of two opaque colours (WCAG's). */
    private fun contrast(a: Color, b: Color): Float {
        val (light, dark) = a.luminance().let { la -> b.luminance().let { lb -> maxOf(la, lb) to minOf(la, lb) } }
        return (light + 0.05f) / (dark + 0.05f)
    }

    /** A control drawing its content colour as a block inside its fill's edge. */
    @Composable
    private fun Control(tag: String, focus: FocusRequester) {
        TortugaSurface(onClick = {}, modifier = Modifier.size(160.dp, 60.dp).focusRequester(focus).testTag(tag), shape = RectangleShape, grows = false) {
            Box(Modifier.fillMaxSize().padding(16.dp).background(LocalContentColor.current))
        }
    }
}
