package com.edde746.tortuga.presentation.guide

import com.edde746.tortuga.strings.TimeFormat
import java.time.Instant
import java.time.ZoneOffset
import java.time.chrono.IsoChronology
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.util.Locale

internal actual fun localizedTimes(format: TimeFormat): (epochMillis: Long, offsetSeconds: Int) -> String {
    val locale = Locale.forLanguageTag(format.locale)
    val pattern = DateTimeFormatterBuilder.getLocalizedDateTimePattern(format.skeleton, IsoChronology.INSTANCE, locale)
    val formatter = DateTimeFormatter.ofPattern(pattern, locale)
    return { epochMillis, offsetSeconds ->
        formatter.format(Instant.ofEpochMilli(epochMillis).atOffset(ZoneOffset.ofTotalSeconds(offsetSeconds)))
    }
}
