package com.edde746.tortuga.ui.theme

import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlin.math.max
import kotlin.math.min
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Error text and icons ([errorColor]) read at least 4.5:1 on every surface they are drawn on: the page, a sheet, a row
 * and a menu, each as hovered, pressed, selected or focused draw them, and a focused row's light fill, where the row's
 * content turns black.
 */
@OptIn(ExperimentalTestApi::class)
class ErrorContrastTest {
    /** Material's state layer over a menu's entry, in the content colour, while it is focused or pressed. */
    private val menuStateLayer = TortugaColors.Text.copy(alpha = 0.10f)

    private val dark = mapOf(
        "the page" to TortugaColors.Background,
        "a sheet" to TortugaColors.Surface,
        "a row" to TortugaColors.SurfaceHigh,
        "a hovered, pressed or selected row, a menu" to TortugaColors.SurfaceHighest,
        "a sheet's option hovered" to TortugaColors.HoverTint.compositeOver(TortugaColors.Surface),
        "a menu's entry focused or pressed" to menuStateLayer.compositeOver(TortugaColors.SurfaceHighest),
    )

    private val light = mapOf(
        "a focused row" to TortugaColors.Primary,
        "a focused row over the video" to TortugaColors.OnVideo,
    )

    @Test
    fun errorTextReadsOnEverySurface() = runComposeUiTest {
        var onDark = Color.Unspecified
        var onLight = Color.Unspecified
        setContent {
            TortugaTheme {
                onDark = errorColor
                CompositionLocalProvider(LocalContentColor provides TortugaColors.OnPrimary) { onLight = errorColor }
            }
        }
        waitForIdle()
        val readings = dark.map { (where, fill) -> Triple(where, fill, onDark) } + light.map { (where, fill) -> Triple(where, fill, onLight) }
        val low = readings.filter { (_, fill, error) -> contrast(error, fill) < 4.5 }
        assertTrue(low.isEmpty(), "error text under 4.5:1: " + low.joinToString { (where, fill, error) -> "$where ${"%.2f".format(contrast(error, fill))}:1" })
    }

    private fun contrast(a: Color, b: Color): Double {
        val la = a.luminance().toDouble()
        val lb = b.luminance().toDouble()
        return (max(la, lb) + 0.05) / (min(la, lb) + 0.05)
    }
}
