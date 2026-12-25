package com.edde746.tortuga.presentation.calendar

import com.edde746.tortuga.format.FormatterCache
import platform.Foundation.NSDate
import platform.Foundation.NSDateFormatter
import platform.Foundation.NSLocale
import platform.Foundation.NSTimeZone
import platform.Foundation.dateWithTimeIntervalSince1970
import platform.Foundation.localTimeZone
import platform.Foundation.timeZoneForSecondsFromGMT
import platform.Foundation.timeZoneWithName

internal actual fun localUtcOffsetSeconds(epochMillis: Long): Int = utcOffsetSeconds(NSTimeZone.localTimeZone, epochMillis)

internal actual fun utcOffsetSeconds(zone: String, epochMillis: Long): Int =
    utcOffsetSeconds(checkNotNull(NSTimeZone.timeZoneWithName(zone)) { "no time zone $zone" }, epochMillis)

private fun utcOffsetSeconds(zone: NSTimeZone, epochMillis: Long): Int =
    zone.secondsFromGMTForDate(NSDate.dateWithTimeIntervalSince1970(epochMillis / 1000.0)).toInt()

internal actual fun localizedDate(epochDay: Long, skeleton: String, locale: String): String =
    dateFormatters[DateFormatKey(skeleton, locale)].stringFromDate(NSDate.dateWithTimeIntervalSince1970(epochDay * 86_400.0))

// An NSDateFormatter left as it was made is safe on any thread.
private val dateFormatters = FormatterCache<DateFormatKey, NSDateFormatter> { key ->
    NSDateFormatter().apply {
        locale = NSLocale(localeIdentifier = gregorian(key.locale))
        timeZone = NSTimeZone.timeZoneForSecondsFromGMT(0)
        setLocalizedDateFormatFromTemplate(key.skeleton)
    }
}
