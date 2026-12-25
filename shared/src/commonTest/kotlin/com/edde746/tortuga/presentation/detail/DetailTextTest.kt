package com.edde746.tortuga.presentation.detail

import com.edde746.tortuga.model.AddonResponse
import com.edde746.tortuga.model.ResourceContent
import com.edde746.tortuga.strings.InterfaceLocale
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Instant

/** What addons send of a title's length and dates, as Detail words it. */
class DetailTextTest {
    @AfterTest
    fun reset() = InterfaceLocale.setSystemLanguages(listOf("en"))

    @Test
    fun everyFormOfALengthReads() {
        val forms = mapOf(
            "142 min" to 142, "120m" to 120, "2h22min" to 142, "2h 22m" to 142, "2 h 22 min" to 142, "2h" to 120, "95.5" to null,
            "Unknown" to null, "" to null,
        )
        for ((text, minutes) in forms) if (minutes != null) assertEquals(minutes, DetailText.runtimeMinutes(text), text) else assertNull(DetailText.runtimeMinutes(text), text)
    }

    /** An episode's own length, text or a number of minutes, before its series' usual one. */
    @Test
    fun anEpisodesOwnLengthComesBeforeItsSeries() {
        val meta = (
            AddonResponse.decode(
                """{"meta":{"id":"tt1","type":"series","name":"Show","runtime":"24 min","videos":[{"id":"tt1:1:1","season":1,"episode":1,"runtime":48},
                    {"id":"tt1:1:2","season":1,"episode":2,"runtime":"1h5min"},{"id":"tt1:1:3","season":1,"episode":3}]}}""",
            ).content as ResourceContent.Meta
            ).item
        assertEquals(listOf(48, 65, 24), meta.videos.map { DetailText.runtimeMinutes(meta, it.id) })
    }

    /** A plain date, midnight in UTC or in New York, is that date everywhere; a moment is on the viewer's own day. */
    @Test
    fun aReleaseIsOnItsDateOrOnTheViewersDayWithATimeOfItsOwn() {
        InterfaceLocale.setSystemLanguages(listOf("en-US"))
        fun date(at: String, hours: Int) = DetailText.date(Instant.parse(at)) { hours * 3600 }
        assertEquals("Jan 5, 2026", date("2026-01-05T00:00:00Z", hours = -8))
        assertEquals("Jan 5, 2026", date("2026-01-05T05:00:00Z", hours = -8), "midnight in New York")
        assertEquals("Jul 5, 2026", date("2026-07-05T04:00:00Z", hours = -8), "midnight in New York in summer")
        assertEquals("Jan 6, 2026", date("2026-01-05T15:30:00Z", hours = 9))
        assertEquals("Jan 4, 2026", date("2026-01-05T02:00:00Z", hours = -8))
    }
}
