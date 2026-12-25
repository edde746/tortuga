package com.edde746.tortuga.presentation.guide

import java.time.DayOfWeek
import java.time.format.TextStyle
import java.util.Locale

internal actual fun localizedWeekday(isoDayOfWeek: Int, locale: String): String =
    DayOfWeek.of(isoDayOfWeek).getDisplayName(TextStyle.SHORT, Locale.forLanguageTag(locale))
