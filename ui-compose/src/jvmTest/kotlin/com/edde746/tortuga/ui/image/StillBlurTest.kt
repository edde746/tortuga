package com.edde746.tortuga.ui.image

import coil3.size.Size
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.IRect
import org.jetbrains.skia.ImageInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StillBlurTest {
    /**
     * A 1280 × 720 still (its rows read in strips, the last one short) becomes a 24 × 14 grid of its colours: a single
     * colour stays that colour in every cell, unpremultiplied alpha included; two halves keep their sides, mixed only
     * near the middle.
     */
    @Test
    fun aStillBecomesAGridOfItsColours() = runBlocking {
        val flat = StillBlur.transform(still { erase(0xFF336699.toInt()) }, Size.ORIGINAL)
        assertEquals(24 to 14, flat.width to flat.height)
        for (y in 0 until 14) for (x in 0 until 24) assertEquals(0xFF336699.toInt(), flat.getColor(x, y), "cell ($x, $y)")

        val halves = StillBlur.transform(
            still {
                erase(0xFFFF0000.toInt(), IRect.makeXYWH(0, 0, 640, 720))
                erase(0xFF0000FF.toInt(), IRect.makeXYWH(640, 0, 640, 720))
            },
            Size.ORIGINAL,
        )
        for (y in 0 until 14) {
            assertEquals(0xFFFF0000.toInt(), halves.getColor(0, y), "the left edge at row $y")
            assertEquals(0xFF0000FF.toInt(), halves.getColor(23, y), "the right edge at row $y")
            val middle = halves.getColor(11, y)
            assertTrue(middle shr 16 and 0xFF in 1..254 && middle and 0xFF in 1..254, "the middle mixes the halves at row $y: ${middle.toUInt().toString(16)}")
        }
    }

    private fun still(paint: Bitmap.() -> Unit) = Bitmap().apply {
        allocPixels(ImageInfo.makeN32(1280, 720, ColorAlphaType.UNPREMUL))
        paint()
    }
}
