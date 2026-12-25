package com.edde746.tortuga

import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.view.Window
import android.view.WindowManager
import com.edde746.tortuga.presentation.player.DeviceLevels
import kotlin.math.roundToInt

/**
 * The player's swipes on a phone or tablet. The brightness is the activity [window]'s own (`screenBrightness`), which
 * the system applies in place of its own while the window shows, in picture-in-picture too, and which
 * [restoreBrightness] drops as the player closes or goes to picture-in-picture, leaving the system's. The volume is the
 * system's media volume, set without the system's volume panel: the player shows its own level, 0 at the stream's least
 * step (above 0 on some devices, Android 9 on) and 1 at its most. It moves in the system's steps (15 to 25 of them), so
 * a swipe's small moves add up here, and a step taken elsewhere meanwhile (the volume keys) starts it over from the
 * system's.
 */
internal class AndroidDeviceLevels(context: Context, private val window: () -> Window?) : DeviceLevels {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val resolver = context.contentResolver

    /** The volume the swipes left, finer than the system's steps, and the step it set. */
    private var volume = 0.0
    private var volumeStep = -1

    override fun adjustBrightness(delta: Double): Double {
        val window = window() ?: return systemBrightness()
        val attributes = window.attributes
        val current = attributes.screenBrightness.takeIf { it >= 0f }?.toDouble() ?: systemBrightness()
        val level = (current + delta).coerceIn(MIN_BRIGHTNESS, 1.0)
        attributes.screenBrightness = level.toFloat()
        window.attributes = attributes
        return level
    }

    override fun adjustVolume(delta: Double): Double {
        val min = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) audio.getStreamMinVolume(AudioManager.STREAM_MUSIC) else 0
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val step = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        if (step != volumeStep) volume = levelOfStep(step, min, max)
        volume = (volume + delta).coerceIn(0.0, 1.0)
        volumeStep = stepOfLevel(volume, min, max)
        if (volumeStep != step) audio.setStreamVolume(AudioManager.STREAM_MUSIC, volumeStep, 0)
        return volume
    }

    override fun restoreBrightness() {
        val window = window() ?: return
        val attributes = window.attributes
        if (attributes.screenBrightness == WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE) return
        attributes.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = attributes
    }

    /** The system's brightness setting, where a swipe starts before the window has one of its own. */
    private fun systemBrightness(): Double =
        levelOfBrightness(Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS, MAX_SYSTEM_BRIGHTNESS / 2), maxSystemBrightness)

    internal companion object {
        /** The most the system's brightness setting goes to on every device but MIUI's on Android 9 to 12. */
        const val MAX_SYSTEM_BRIGHTNESS = 255

        /**
         * The most this device's brightness setting goes to. MIUI on Android 9 to 12 counts it to 1023 or more on some
         * screens and says so in a hidden field, which Xiaomi's developer guide has apps read; from Android 13 it counts
         * to 255 again, whatever the field says.
         */
        private val maxSystemBrightness: Int by lazy {
            if (Build.VERSION.SDK_INT !in Build.VERSION_CODES.P..Build.VERSION_CODES.S_V2) return@lazy MAX_SYSTEM_BRIGHTNESS
            try {
                PowerManager::class.java.getDeclaredField("BRIGHTNESS_ON").getInt(null)
            } catch (e: ReflectiveOperationException) {
                MAX_SYSTEM_BRIGHTNESS
            }
        }

        /** The brightness [setting] on a scale to [max] as a level, 0 to 1; the middle for one past its scale, which says nothing. */
        fun levelOfBrightness(setting: Int, max: Int): Double = if (setting > max) 0.5 else setting.toDouble() / max

        /** The dimmest a swipe goes: 0 would ask for the backlight's lowest, darker than the system's own slider goes. */
        const val MIN_BRIGHTNESS = 0.01

        /** The media volume's [step] as a level, 0 at the stream's [min] step and 1 at its [max]; 0 when it has no range. */
        fun levelOfStep(step: Int, min: Int, max: Int): Double = if (max <= min) 0.0 else ((step - min).toDouble() / (max - min)).coerceIn(0.0, 1.0)

        /** The step nearest the 0-to-1 [level] between the stream's [min] and [max] steps. */
        fun stepOfLevel(level: Double, min: Int, max: Int): Int = (min + level * (max - min)).roundToInt().coerceIn(min, maxOf(min, max))
    }
}
