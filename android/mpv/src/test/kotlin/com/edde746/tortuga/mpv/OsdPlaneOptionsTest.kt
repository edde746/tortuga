package com.edde746.tortuga.mpv

import kotlin.test.Test
import kotlin.test.assertEquals

class OsdPlaneOptionsTest {
    private val delay = mapOf("vo-mediacodec-osd-vsync-delay" to "1")

    @Test
    fun amlogicAndMediatekTvBoxesPresentTheSubtitlePlaneARefreshLate() {
        // A Chromecast with Google TV and a SEI box (Amlogic), a Google TV Streamer (MediaTek MT8696).
        assertEquals(delay, osdPlaneOptions("Amlogic", tv = true))
        assertEquals(delay, osdPlaneOptions("amlogic", tv = true))
        assertEquals(delay, osdPlaneOptions("Mediatek", tv = true))
        assertEquals(delay, osdPlaneOptions("MediaTek", tv = true))
    }

    @Test
    fun phonesOtherSocsAndUnreportedVendorsKeepThePlaneOnTheVideoTimestamp() {
        // The Shield (Tegra, API 28) reports no vendor and shows both planes on one refresh.
        assertEquals(emptyMap(), osdPlaneOptions(null, tv = true))
        assertEquals(emptyMap(), osdPlaneOptions("NVIDIA", tv = true))
        assertEquals(emptyMap(), osdPlaneOptions("Realtek", tv = true))
        assertEquals(emptyMap(), osdPlaneOptions("Mediatek", tv = false))
        assertEquals(emptyMap(), osdPlaneOptions("Amlogic", tv = false))
    }
}
