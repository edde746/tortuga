package com.edde746.tortuga.format

import com.edde746.tortuga.presentation.player.localizedDecimal
import com.edde746.tortuga.strings.InterfaceLocale
import com.edde746.tortuga.strings.T
import kotlin.math.roundToLong

/**
 * A byte count for display, 1024-based with the B/KB/MB/GB/TB labels the stream addons use (an addon's
 * "💾 2.35 GB" is 2.35 × 1024³ bytes), so a size parsed from an addon's text reads back as the addon wrote it.
 * One decimal below 100 of a unit ("12.3 GB", "4 GB", "1.5 KB"), none from 100 ("850 MB"). Negative counts render as
 * zero. [keepZero] keeps a zero decimal below 100 ("4.0 GB"), for a count that changes as it shows (a cache, a speed):
 * its text then keeps its length as it moves. The number is in the system's notation, as the player's are.
 */
fun formatByteSize(bytes: Long, keepZero: Boolean = false): String {
    if (bytes < 1024) return T.format.size.bytes(decimal(bytes.coerceAtLeast(0).toDouble(), 0))
    var unit = 0
    var value = bytes.toDouble()
    while (value >= 1024 && unit < UNITS - 1) {
        value /= 1024
        unit++
    }
    var tenths = roundToTenths(value)
    // 1023.96 MB rounds to 1024: that is 1 GB.
    if (tenths >= 10240 && unit < UNITS - 1) {
        unit++
        tenths = roundToTenths(value / 1024)
    }
    val number = decimal(tenths / 10.0, if (tenths % 10 == 0L && (!keepZero || tenths >= 1000)) 0 else 1)
    return when (unit) {
        1 -> T.format.size.kilobytes(number)
        2 -> T.format.size.megabytes(number)
        3 -> T.format.size.gigabytes(number)
        else -> T.format.size.terabytes(number)
    }
}

/** [value] with [fractionDigits] decimals, its thousands not grouped: 1023 MB as "1.023 MB" (German) would read as 1. */
private fun decimal(value: Double, fractionDigits: Int): String =
    localizedDecimal(value, fractionDigits, fractionDigits, InterfaceLocale.formats, grouping = false)

private const val UNITS = 5 // B, KB, MB, GB, TB

/** Tenths of [value]: one decimal below 100, whole numbers (in tenths) from 100. */
private fun roundToTenths(value: Double): Long =
    if (value < 99.95) (value * 10).roundToLong() else value.roundToLong() * 10
