package com.edde746.tortuga

import com.edde746.tortuga.AndroidDeviceLevels.Companion.levelOfBrightness
import kotlin.test.Test
import kotlin.test.assertEquals

/** Where the player's brightness swipe starts from: the system's setting, on the device's own scale. */
class BrightnessTest {
    @Test
    fun aSettingReadsOnItsDevicesScale() {
        assertEquals(0.2, levelOfBrightness(51, max = 255))
        assertEquals(0.2, levelOfBrightness(819, max = 4095))
        assertEquals(1.0, levelOfBrightness(255, max = 255))
    }

    /** Taken as full brightness, a swipe down would first light the whole screen up. */
    @Test
    fun aSettingPastItsScaleReadsAsTheMiddle() {
        assertEquals(0.5, levelOfBrightness(819, max = 255))
    }
}
