package com.edde746.tortuga.desktop

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TimeRegionTest {
    @Test
    fun linuxDatesFollowTheTimeLocaleBeforeTheLanguages() {
        assertEquals("SE", Bootstrap.timeRegion(mapOf("LANG" to "en_US.UTF-8", "LC_TIME" to "sv_SE.UTF-8")))
        assertEquals("DE", Bootstrap.timeRegion(mapOf("LANG" to "en_US.UTF-8", "LC_TIME" to "sv_SE.UTF-8", "LC_ALL" to "de_DE@euro")))
        assertEquals("US", Bootstrap.timeRegion(mapOf("LANG" to "en_US.UTF-8", "LC_TIME" to "")))
        assertNull(Bootstrap.timeRegion(mapOf("LANG" to "C.UTF-8")))
    }
}
