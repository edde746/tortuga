package com.edde746.tortuga.presentation.guide

import android.icu.text.DateFormat
import android.icu.util.TimeZone
import android.icu.util.ULocale
import com.edde746.tortuga.strings.TimeFormat
import java.util.Date

internal actual fun localizedTime(epochMillis: Long, offsetSeconds: Int, format: TimeFormat): String =
    DateFormat.getInstanceForSkeleton(format.skeleton, ULocale.forLanguageTag(format.locale))
        .apply { timeZone = TimeZone.GMT_ZONE }
        .format(Date(epochMillis + offsetSeconds * 1000L))
