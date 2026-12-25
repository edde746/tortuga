package com.edde746.tortuga.presentation.calendar

import android.icu.text.DateFormat
import android.icu.util.TimeZone
import android.icu.util.ULocale
import com.edde746.tortuga.format.FormatterCache
import java.util.Date

internal actual fun localizedDate(epochDay: Long, skeleton: String, locale: String): String {
    val format = dateFormats[DateFormatKey(skeleton, locale)]
    // A DateFormat is one thread's at a time.
    return synchronized(format) { format.format(Date(epochDay * MILLIS_PER_DAY)) }
}

private val dateFormats = FormatterCache<DateFormatKey, DateFormat> { (skeleton, locale) ->
    DateFormat.getInstanceForSkeleton(skeleton, ULocale.forLanguageTag(gregorian(locale))).apply { timeZone = TimeZone.GMT_ZONE }
}
