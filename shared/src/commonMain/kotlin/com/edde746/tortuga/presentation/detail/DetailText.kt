package com.edde746.tortuga.presentation.detail

import com.edde746.tortuga.model.MetaItem
import com.edde746.tortuga.presentation.calendar.MILLIS_PER_DAY
import com.edde746.tortuga.presentation.calendar.localDay
import com.edde746.tortuga.presentation.calendar.localUtcOffsetSeconds
import com.edde746.tortuga.presentation.calendar.localizedDate
import com.edde746.tortuga.presentation.calendar.utcOffsetSeconds
import com.edde746.tortuga.strings.InterfaceLocale
import com.edde746.tortuga.strings.T
import com.edde746.tortuga.strings.isolate
import kotlin.time.Instant

/** The Detail screen's formatting of addon values. */
internal object DetailText {
    private val RUNTIME = Regex("""^\s*(?:(\d{1,3})\s*h)?\s*(?:(\d{1,5})\s*m(?:in\.?)?)?\s*$""", RegexOption.IGNORE_CASE)

    /** A length ([runtimeMinutes]) as `2 h 22 min`; any other text as the addon wrote it. */
    fun runtime(text: String?): String? = runtime(text) { it }

    /** [runtime] as a part of an info line ([join]): the addon's own text isolated, this app's `2 h 22 min` as it is. */
    fun runtimePart(text: String?): String? = runtime(text, ::isolate)

    private inline fun runtime(text: String?, addonText: (String) -> String): String? {
        val trimmed = text?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val minutes = runtimeMinutes(trimmed) ?: return addonText(trimmed)
        return minutes(minutes)
    }

    /** The minutes of a runtime: `142 min` (Cinemeta's form), `120m`, `2h22min`, `2h 22m`, `2h`; null for any other text. */
    fun runtimeMinutes(text: String?): Int? {
        val (hours, minutes) = text?.let { RUNTIME.matchEntire(it) }?.destructured ?: return null
        return if (hours.isEmpty() && minutes.isEmpty()) null else (hours.toIntOrNull() ?: 0) * 60 + (minutes.toIntOrNull() ?: 0)
    }

    /** The minutes of [videoId] of [meta]: the video's own, else the title's. */
    fun runtimeMinutes(meta: MetaItem, videoId: String): Int? = runtimeMinutes(meta.video(videoId)?.runtime) ?: runtimeMinutes(meta.preview.runtime)

    /** [minutes] as `2 h 22 min`, `2 h` or `22 min`. */
    fun minutes(minutes: Int): String {
        val hours = minutes / 60
        val rest = minutes % 60
        return when {
            hours == 0 -> T.detail.runtime.minutes(rest.toString())
            rest == 0 -> T.detail.runtime.hours(hours.toString())
            else -> T.detail.runtime.hoursMinutes(hours.toString(), rest.toString())
        }
    }

    /** `May 6, 2019`, in the order of the system's region: the calendar date [epochDay] (days since 1970-01-01). */
    fun date(epochDay: Long): String = localizedDate(epochDay, "yMMMd", InterfaceLocale.formats)

    /**
     * The [date] of a release at [instant]. Addons send a plain date as midnight in UTC or in New York (Cinemeta), which
     * is the date in UTC whatever the viewer's zone; any other time is a moment, on the viewer's own day.
     */
    fun date(instant: Instant, offsetSeconds: (Long) -> Int = ::localUtcOffsetSeconds): String {
        val millis = instant.toEpochMilliseconds()
        fun midnight(offset: Int) = (millis + offset * 1000L).mod(MILLIS_PER_DAY) < 1000
        val plain = midnight(0) || midnight(utcOffsetSeconds("America/New_York", millis))
        return date(if (plain) millis.floorDiv(MILLIS_PER_DAY) else localDay(millis, offsetSeconds))
    }

    /**
     * `1994 · 2 h 22 min`; null for no parts. Callers isolate the parts that are content (an addon's release info or
     * runtime text, genres): each pair is joined again, so isolating here would nest.
     */
    fun join(parts: List<String>): String? = parts.reduceOrNull { first, second -> T.detail.infoJoin(first, second) }
}
