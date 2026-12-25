package com.edde746.tortuga.presentation.guide

import android.icu.text.DateFormat
import android.icu.util.TimeZone
import android.icu.util.ULocale
import com.edde746.tortuga.strings.TimeFormat
import java.util.Date

internal actual fun localizedTimes(format: TimeFormat): (epochMillis: Long, offsetSeconds: Int) -> String {
    val formatter = DateFormat.getInstanceForSkeleton(format.skeleton, ULocale.forLanguageTag(format.locale))
        .apply { timeZone = TimeZone.GMT_ZONE }
    return { epochMillis, offsetSeconds -> formatter.format(Date(epochMillis + offsetSeconds * 1000L)) }
}
