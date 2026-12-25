package com.edde746.tortuga.desktop.linux

import com.edde746.tortuga.desktop.linux.WaylandOutputs.Announced
import kotlin.test.Test
import kotlin.test.assertEquals

/** The window's first size on an output, from what the compositor announces of it. */
class WaylandOutputsTest {
    private fun fit(output: Announced, pixelsPerDp: Float? = null) = WaylandOutputs.fit(1280, 720, pixelsPerDp, listOfNotNull(output.output()))

    /** A fractional scale: the compositor sends `wl_output.scale` rounded up, 2 for each of these. */
    @Test
    fun aFractionalScaleTakesTheOutputsLogicalSize() {
        fun laptop(logicalWidth: Int, logicalHeight: Int) = Announced().apply {
            width = 1920
            height = 1080
            scale = 2
            this.logicalWidth = logicalWidth
            this.logicalHeight = logicalHeight
        }
        assertEquals(1280 to 720, fit(laptop(1536, 864)), "125 %")
        assertEquals(1138 to 640, fit(laptop(1280, 720)), "150 %")
        // A test launch's own scale, 1.25 pixels a dp, is the display's here.
        assertEquals(1280 to 720, fit(laptop(1536, 864), pixelsPerDp = 1.25f))
    }

    @Test
    fun anOutputOnItsSideIsAsWideAsItsLogicalSizeSays() {
        val turned = Announced().apply {
            width = 1920
            height = 1080
            scale = 2
            transform = 1
            logicalWidth = 864
            logicalHeight = 1536
        }
        assertEquals(864 to 486, fit(turned))
        assertEquals(1.25f, turned.output()?.scale)
    }

    /** Without xdg-output, the mode over the whole scale. */
    @Test
    fun aCompositorWithoutXdgOutputGivesTheModeOverItsScale() {
        val hidpi = Announced().apply {
            width = 3840
            height = 2160
            scale = 2
        }
        assertEquals(1280 to 720, fit(hidpi))
        assertEquals(1920 to 1080, hidpi.output()?.let { it.width to it.height })
    }
}
