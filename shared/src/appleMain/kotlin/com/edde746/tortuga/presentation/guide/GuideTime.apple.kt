package com.edde746.tortuga.presentation.guide

import com.edde746.tortuga.strings.TimeFormat
import platform.Foundation.NSDate
import platform.Foundation.NSDateFormatter
import platform.Foundation.NSLocale
import platform.Foundation.NSTimeZone
import platform.Foundation.dateWithTimeIntervalSince1970
import platform.Foundation.timeZoneForSecondsFromGMT

internal actual fun localizedTimes(format: TimeFormat): (epochMillis: Long, offsetSeconds: Int) -> String {
    val formatter = NSDateFormatter().apply {
        locale = NSLocale(localeIdentifier = format.locale)
        timeZone = NSTimeZone.timeZoneForSecondsFromGMT(0)
        setLocalizedDateFormatFromTemplate(format.skeleton)
    }
    return { epochMillis, offsetSeconds -> formatter.stringFromDate(NSDate.dateWithTimeIntervalSince1970(epochMillis / 1000.0 + offsetSeconds)) }
}

internal actual fun localizedWeekday(isoDayOfWeek: Int, locale: String): String {
    val formatter = NSDateFormatter().apply { this.locale = NSLocale(localeIdentifier = locale) }
    // The symbols start on Sunday.
    return checkNotNull(formatter.shortWeekdaySymbols?.get(isoDayOfWeek % 7) as? String) { "no weekday names in $locale" }
}
