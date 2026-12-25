package com.edde746.tortuga.presentation.guide

import com.edde746.tortuga.strings.TimeFormat

/**
 * Writes the time of day of `epochMillis` at `offsetSeconds` from UTC in [format], from its locale's CLDR data (JDK/ICU,
 * `NSDateFormatter`): `6:00 PM` in American English, `18:00` in German, or in either on a 24-hour clock. Making it is
 * slow (a quarter of a millisecond on a TV stick), so make one for many times; use it on one thread.
 */
internal expect fun localizedTimes(format: TimeFormat): (epochMillis: Long, offsetSeconds: Int) -> String

/** The CLDR skeleton of a time of day: with 24 hours, 12, or as the locale's region has it. */
internal val TimeFormat.skeleton: String
    get() = when (hours24) {
        true -> "Hm"
        false -> "hm"
        null -> "jm"
    }

/** [isoDayOfWeek]'s (1 Monday … 7 Sunday) short name in [locale]: `Thu`, `Do.`, `木`. */
internal expect fun localizedWeekday(isoDayOfWeek: Int, locale: String): String
