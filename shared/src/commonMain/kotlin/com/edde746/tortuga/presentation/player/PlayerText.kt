package com.edde746.tortuga.presentation.player

import com.edde746.tortuga.format.formatTimecode
import com.edde746.tortuga.strings.InterfaceLocale
import com.edde746.tortuga.strings.T
import kotlin.math.abs

/** The player's number and time formatting, in the language `T` is set to. */
internal object PlayerText {
    /** [value] with [minFractionDigits] to [maxFractionDigits] decimals, in the system's notation. */
    fun decimal(value: Double, minFractionDigits: Int = 0, maxFractionDigits: Int = 2): String =
        localizedDecimal(value, minFractionDigits, maxFractionDigits, InterfaceLocale.formats)

    /** "Normal" at 1×, otherwise "1.5×". */
    fun speed(speed: Double): String =
        if (abs(speed - 1.0) < SPEED_EPSILON) T.player.speed.normal else T.player.speed.value(decimal(speed))

    /**
     * "0.3 s later", "1.25 s earlier", "0.0 s": which way a delay moves its track, in words, so it reads without knowing
     * what a sign means. Under half a millisecond (below the two decimals shown) it is the plain magnitude.
     */
    fun delay(seconds: Double): String {
        val magnitude = T.player.format.seconds(decimal(abs(seconds), 1, 2))
        return when {
            seconds >= DELAY_THRESHOLD -> T.player.format.later(magnitude)
            seconds <= -DELAY_THRESHOLD -> T.player.format.earlier(magnitude)
            else -> magnitude
        }
    }

    /**
     * "+1:20", "−0:30": a scrub preview's distance from where it started, always signed, so it never reads as a second
     * time beside the preview's ("+0:00" within a second of the start). Timecodes count whole seconds.
     */
    fun offset(seconds: Double): String =
        if (seconds <= -1.0) T.player.format.negative(formatTimecode(-seconds)) else T.player.format.positive(formatTimecode(abs(seconds)))

    /** "−49:29": the time left. */
    fun remaining(seconds: Double): String = T.player.remaining(formatTimecode(seconds))

    /** "80%". */
    fun volume(percent: Int): String = T.player.volume.level(decimal(percent.toDouble(), 0, 0))

    const val SPEED_EPSILON = 1e-6

    private const val DELAY_THRESHOLD = 0.0005
}
