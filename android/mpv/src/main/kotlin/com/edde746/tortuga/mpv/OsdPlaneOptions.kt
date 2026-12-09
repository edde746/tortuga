package com.edde746.tortuga.mpv

/**
 * The `vo=mediacodec` subtitle/OSD plane's mpv options for a device whose SoC vendor is [socManufacturer]
 * (`Build.SOC_MANUFACTURER`, which Android reports from API 31; null before), a TV box when [tv].
 *
 * `vo-mediacodec-osd-vsync-delay=1` on Amlogic and MediaTek TV boxes: their hardware video plane reaches the screen a
 * refresh after a graphics layer given the same presentation timestamp, so the subtitles led their picture by a
 * refresh. HDMI captures showed it on an Amlogic S905X4 and a MediaTek MT8696, while a Tegra X1 shows both on the same
 * refresh, and nothing on the device reports the lag. With the delay the plane is presented on every video frame,
 * which also keeps Amlogic video from juddering.
 */
internal fun osdPlaneOptions(socManufacturer: String?, tv: Boolean): Map<String, String> {
    val delayed = tv && (socManufacturer.equals("Amlogic", ignoreCase = true) || socManufacturer.equals("Mediatek", ignoreCase = true))
    return if (delayed) mapOf("vo-mediacodec-osd-vsync-delay" to "1") else emptyMap()
}
