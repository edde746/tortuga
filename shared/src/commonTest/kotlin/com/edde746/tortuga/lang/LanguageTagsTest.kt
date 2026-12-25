package com.edde746.tortuga.lang

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LanguageTagsTest {
    @Test
    fun codesReduceToTheirShortestTag() {
        assertEquals("de", LanguageTags.canonical("ger"))
        assertEquals("de", LanguageTags.canonical("deu"))
        assertEquals("de", LanguageTags.canonical("GER"))
        assertEquals("en", LanguageTags.canonical(" eng "))
        assertEquals("pt-BR", LanguageTags.canonical("pt_br"))
        assertEquals("zh-Hant-TW", LanguageTags.canonical("chi-hant-tw"))
        assertEquals("es-419", LanguageTags.canonical("spa-419"))
        // Three-letter codes without a two-letter one stay as they are.
        assertEquals("fil", LanguageTags.canonical("fil"))
        for (none in listOf(null, "", " ", "und", "mul", "zxx", "e", "english", "en-", "e1")) {
            assertNull(LanguageTags.canonical(none), "$none")
        }
    }

    @Test
    fun subtitleAddonCodesMapToTags() {
        // The codes the OpenSubtitles v3 fixture uses, B and T forms mixed, plus its variant codes.
        val codes = mapOf(
            "eng" to "en", "cze" to "cs", "ell" to "el", "fre" to "fr", "mac" to "mk", "ron" to "ro", "nld" to "nl",
            "pob" to "pt-BR", "zht" to "zh-Hant", "zho" to "zh", "ea" to "es-419", "scc" to "sr",
            "spl" to "es-419", "spn" to "es", "zhc" to "zh-HK", "pom" to "pt-MZ",
        )
        for ((code, tag) in codes) assertEquals(tag, LanguageTags.canonical(code), code)
    }

    /** Best first: each matches the wish, and better than the one after it. */
    private fun assertRanked(wanted: String, vararg candidates: String) {
        val scores = candidates.map { LanguageTags.match(wanted, it) }
        assertEquals(scores.sortedDescending().distinct(), scores, "$wanted: ${candidates.zip(scores)}")
        assertTrue(scores.last() > 0, wanted)
    }

    @Test
    fun aWishPrefersItsVarietyButTakesTheLanguage() {
        assertRanked("pt-BR", "pt-BR", "pt", "pt-PT")
        assertRanked("pt", "pt", "pt-PT", "pt-BR")
        assertRanked("es", "es", "es-ES", "es-419")
        assertRanked("es-419", "es-419", "es-MX", "es", "es-ES")
        assertRanked("fr", "fr", "fr-FR", "fr-CA")
        assertRanked("zh-Hant", "zh-Hant", "zh-TW", "zh", "zh-CN")
        assertRanked("zh-Hant", "zh-Hant", "zh-Hant-HK", "zh", "zh-Hans-SG")
        assertRanked("zh-Hant", "zh-Hant", "zh-HK", "zh", "zh-Hans-HK")
        assertRanked("zh", "zh", "zh-Hans", "zh-HK")
        assertEquals(0, LanguageTags.match("pt-BR", "es"))
        assertEquals(0, LanguageTags.match("zh", "yue"))
    }

    @Test
    fun aLanguageUnderAnotherCodeIsTheSameOne() {
        assertRanked("no", "no", "nb", "nn")
        assertRanked("no", "no", "nb-NO", "nn-NO")
        assertRanked("nb", "nb", "no", "nn")
        assertRanked("nn", "nn", "no", "nb")
        assertRanked("tl", "tl", "fil")
        assertRanked("fil", "fil", "tl")
        assertRanked("zh", "zh", "cmn")
        assertRanked("zh-Hant", "zh-Hant", "cmn-Hant", "cmn")
    }
}
