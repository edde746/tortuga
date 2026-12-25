package com.edde746.tortuga.strings

import com.edde746.tortuga.presentation.calendar.localizedDate
import com.edde746.tortuga.presentation.guide.localizedTimes
import com.edde746.tortuga.presentation.player.localizedDecimal
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class InterfaceLocaleTest {
    @AfterTest
    fun reset() {
        InterfaceLocale.setChosen(null)
        InterfaceLocale.setSystemLanguages(listOf("en"))
        InterfaceLocale.setSystemFormats(null, null)
    }

    @Test
    fun datesTimesAndNumbersTakeTheSystemsFormatsAndTheWordsKeepTheirLanguage() {
        fun time() = localizedTimes(InterfaceLocale.timeFormat)(18 * 3_600_000L, 0).replace('\u202F', ' ')
        InterfaceLocale.setSystemLanguages(listOf("en-US"))
        assertEquals("6:00 PM", time())
        InterfaceLocale.setSystemFormats("SE", null)
        assertEquals("18:00", time())
        assertEquals("en-US", InterfaceLocale.tag.value, "the strings' language stays")
        InterfaceLocale.setSystemFormats("US", hours24 = true)
        assertEquals("18:00", time(), "a 24-hour clock on an American system")
        InterfaceLocale.setSystemFormats("CH", null)
        InterfaceLocale.setChosen("de")
        assertEquals("1.5", localizedDecimal(1.5, 1, 1, InterfaceLocale.formats))
        InterfaceLocale.setChosen("pt-BR")
        InterfaceLocale.setSystemFormats("PT", null)
        assertEquals("pt-PT", InterfaceLocale.formats)
    }

    @Test
    fun theDigitsChosenInTheSystemsSettingsStay() {
        InterfaceLocale.setSystemLanguages(listOf("ar-EG-u-fw-sat-nu-latn"))
        assertEquals("1.5", localizedDecimal(1.5, 1, 1, InterfaceLocale.formats))
        InterfaceLocale.setSystemFormats("SA", null)
        assertEquals("1.5", localizedDecimal(1.5, 1, 1, InterfaceLocale.formats), "in another region's formats too")
    }

    @Test
    fun monthsAreGregorianWhereTheRegionsOwnCalendarIsnt() {
        for (locale in listOf("en-SA", "en-IR", "th-TH", "ar-SA-u-nu-latn")) {
            assertTrue("2026" in localizedDate(20_752, "yMMMM", locale), "$locale: ${localizedDate(20_752, "yMMMM", locale)}")
        }
    }

    @Test
    fun theSystemsFirstLanguageWithStringsIsUsed() {
        InterfaceLocale.setSystemLanguages(listOf("xx-YY", "de-AT", "fr"))
        assertEquals("de-AT", T.locale)
        assertEquals("de-AT", InterfaceLocale.tag.value)
    }

    @Test
    fun anEnglishFirstListShowsEnglish() {
        InterfaceLocale.setSystemLanguages(listOf("en-US", "es-US"))
        assertEquals("en-US", InterfaceLocale.tag.value)
        assertEquals("Play", T.player.play)
    }

    @Test
    fun aFirstLanguageWithoutStringsGivesWayToTheNextEvenEnglish() {
        InterfaceLocale.setSystemLanguages(listOf("fi-FI", "en-US", "de-DE"))
        assertEquals("en-US", InterfaceLocale.tag.value)
        assertEquals("Play", T.player.play)
    }

    @Test
    fun englishOfAnyRegionIsEnglish() {
        InterfaceLocale.setSystemLanguages(listOf("en-GB", "es-ES"))
        assertEquals("en-GB", InterfaceLocale.tag.value)
        assertEquals("Play", T.player.play)
    }

    @Test
    fun aChosenLanguageOverridesTheSystemUntilItIsCleared() {
        InterfaceLocale.setSystemLanguages(listOf("de"))
        InterfaceLocale.setChosen("ja")
        assertEquals("ja", InterfaceLocale.tag.value)
        InterfaceLocale.setChosen(null)
        assertEquals("de", InterfaceLocale.tag.value)
    }

    /** A picked language formats under the system's region: English picked on a British system keeps British dates. */
    @Test
    fun aChosenLanguageTakesTheSystemsRegion() {
        InterfaceLocale.setSystemLanguages(listOf("en-GB"))
        InterfaceLocale.setChosen("en")
        assertEquals("en-GB", T.locale)
        InterfaceLocale.setSystemLanguages(listOf("de-CH", "fr-CH"))
        InterfaceLocale.setChosen("de")
        assertEquals("de-CH", InterfaceLocale.tag.value)
        assertEquals("1.5", localizedDecimal(1.5, 1, 1, T.locale), "Swiss German numbers, not Germany's 1,5")
        assertEquals("Abspielen", T.player.play)
        InterfaceLocale.setSystemLanguages(listOf("nl-NL", "en-US"))
        InterfaceLocale.setChosen("en")
        assertEquals("en-NL", InterfaceLocale.tag.value)
        InterfaceLocale.setChosen("pt-BR")
        assertEquals("pt-BR", InterfaceLocale.tag.value, "a language with its own region keeps it")
        InterfaceLocale.setSystemLanguages(listOf("fr", "en-AU"))
        InterfaceLocale.setChosen(null)
        assertEquals("fr-AU", InterfaceLocale.tag.value, "the system's own first language too, by the first region named")
    }

    @Test
    fun noSystemLanguageWithStringsKeepsTheFirstTag() {
        InterfaceLocale.setSystemLanguages(listOf("xx-YY"))
        assertEquals("xx-YY", T.locale)
        assertEquals("Play", T.player.play)
    }

    /**
     * The strings' language shown as it stands (as the tests that go through every language do, Arabic first, then
     * back to English) is the tag the UI lays out by, both ways: a UI drawn after them is in English, left to right.
     */
    @Test
    fun theStringsLanguageShownAsItStandsIsTheTag() {
        InterfaceLocale.showStrings("ar")
        assertEquals("ar", T.locale)
        assertEquals("ar", InterfaceLocale.tag.value)
        InterfaceLocale.showStrings("en")
        assertEquals("en", InterfaceLocale.tag.value)
        assertFalse(InterfaceLocale.isRightToLeft(InterfaceLocale.tag.value))
    }

    @Test
    fun onlyArabicStringsLayOutRightToLeft() {
        assertTrue(InterfaceLocale.isRightToLeft("ar"))
        assertTrue(InterfaceLocale.isRightToLeft("ar-EG"))
        assertFalse(InterfaceLocale.isRightToLeft("de"))
        assertFalse(InterfaceLocale.isRightToLeft("en"))
        // Hebrew has no strings here: the interface is English, left to right.
        assertFalse(InterfaceLocale.isRightToLeft("he"))
    }

    @Test
    fun brazilianPortugueseServesEveryPortugueseRegion() {
        for (tag in listOf("pt-BR", "pt-PT", "pt")) {
            InterfaceLocale.setChosen(tag)
            assertEquals(T.player.play, "Reproduzir", tag)
        }
    }
}
