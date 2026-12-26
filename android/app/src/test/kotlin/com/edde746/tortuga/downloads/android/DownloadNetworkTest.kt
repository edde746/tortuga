package com.edde746.tortuga.downloads.android

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Which worker an update or a VPN coming and going leaves in place. */
class DownloadNetworkTest {
    /** 1.0.0's worker for Wi-Fi only waited behind a VPN: an update replaces it, with a VPN and without. */
    @Test
    fun aWorkerLeftBy100ForWifiOnlyIsReplaced() {
        val left = setOf("com.edde746.tortuga.downloads.android.DownloadWorker", "downloads:wifi")
        assertFalse(DownloadNetwork.WIFI_UNDER_VPN.servedBy(left))
        assertFalse(DownloadNetwork.UNMETERED_WIFI.servedBy(left))
        assertTrue(DownloadNetwork.ANY.servedBy(setOf("downloads:connected")), "one for any network stays")
    }

    @Test
    fun aVpnComingUpReplacesTheWifisAndOneGoneLeavesTheVpns() {
        assertFalse(DownloadNetwork.WIFI_UNDER_VPN.servedBy(setOf(DownloadNetwork.UNMETERED_WIFI.tag)))
        assertTrue(DownloadNetwork.UNMETERED_WIFI.servedBy(setOf(DownloadNetwork.WIFI_UNDER_VPN.tag)))
    }
}
