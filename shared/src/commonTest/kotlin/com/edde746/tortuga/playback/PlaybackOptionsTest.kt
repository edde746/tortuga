package com.edde746.tortuga.playback

import com.edde746.tortuga.data.settings.DeviceSettings
import kotlin.test.Test
import kotlin.test.assertEquals

class PlaybackOptionsTest {
    private val mib = 1024L * 1024

    @Test
    fun hardwareDecodingOffIsSoftwareOnEveryPlatform() {
        val off = DeviceSettings.DEFAULT.copy(hardwareDecoding = false)
        for (decoder in HardwareDecoder.entries) {
            assertEquals(decoder.hwdec, PlaybackOptions.of(DeviceSettings.DEFAULT, decoder).hwdec, "on: $decoder's own")
            assertEquals("no", PlaybackOptions.of(off, decoder).hwdec, "off: software on $decoder")
        }
        assertEquals("no", PlaybackOptions.of(DeviceSettings.DEFAULT, HardwareDecoder.APPLE_SIMULATOR).hwdec, "a simulator has no hardware decoder")
    }

    @Test
    fun theCacheIsTheSettingAheadAndAThirdOfItBehindWithMpvsOwnWhileAutomatic() {
        val automatic = PlaybackOptions.of(DeviceSettings.DEFAULT, HardwareDecoder.WINDOWS)
        assertEquals(150 * mib, automatic.demuxerMaxBytes, "mpv's default demuxer-max-bytes")
        assertEquals(50 * mib, automatic.demuxerMaxBackBytes, "mpv's default demuxer-max-back-bytes")
        assertEquals(true, automatic.cacheAutomatic, "an engine may hold less where the device's memory calls for it")

        val large = PlaybackOptions.of(DeviceSettings.DEFAULT.copy(cacheSizeMegabytes = 4096), HardwareDecoder.WINDOWS)
        assertEquals(4096 * mib, large.demuxerMaxBytes, "the largest size doesn't overflow")
        assertEquals(4096 * mib / 3, large.demuxerMaxBackBytes)
        assertEquals(false, large.cacheAutomatic, "the setting's own size")

        val small = PlaybackOptions.of(DeviceSettings.DEFAULT.copy(cacheSizeMegabytes = 16), HardwareDecoder.WINDOWS)
        assertEquals(16 * mib, small.demuxerMaxBytes)
        assertEquals(16 * mib / 3, small.demuxerMaxBackBytes)
    }
}
