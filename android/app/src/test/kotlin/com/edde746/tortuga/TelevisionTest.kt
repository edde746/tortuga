package com.edde746.tortuga

import kotlin.test.Test
import kotlin.test.assertEquals

/** Which devices get the TV's D-pad UI: the television UI mode or a TV's own system feature, never a car. */
class TelevisionTest {
    @Test
    fun aBoxInTheNormalUiModeIsATvByItsTvFeature() {
        val boxes = listOf(
            setOf("android.software.leanback"),
            setOf("android.hardware.type.television"),
            setOf("amazon.hardware.fire_tv"),
        )
        assertEquals(listOf(true, true, true), boxes.map { isTelevision(televisionUiMode = false, features = it) })
    }

    @Test
    fun theTelevisionUiModeIsATvAndAPhoneOrAMissingTouchscreenIsNot() {
        assertEquals(true, isTelevision(televisionUiMode = true, features = emptySet()))
        assertEquals(false, isTelevision(televisionUiMode = false, features = setOf("android.hardware.touchscreen")))
        assertEquals(false, isTelevision(televisionUiMode = false, features = emptySet()))
    }

    @Test
    fun aCarIsNeverATv() {
        val car = setOf("android.hardware.type.automotive", "android.software.leanback")
        assertEquals(false, isTelevision(televisionUiMode = false, features = car))
        assertEquals(false, isTelevision(televisionUiMode = true, features = car))
    }
}
