package com.edde746.tortuga.presentation.player

import com.edde746.tortuga.format.FormatterCache
import java.math.RoundingMode
import java.text.Normalizer
import java.text.NumberFormat
import java.util.Locale

internal actual fun localizedDecimal(value: Double, minFractionDigits: Int, maxFractionDigits: Int, locale: String, grouping: Boolean): String {
    val format = decimalFormats[DecimalFormatKey(minFractionDigits, maxFractionDigits, locale, grouping)]
    // A NumberFormat is one thread's at a time.
    return synchronized(format) { format.format(value) }
}

private val decimalFormats = FormatterCache<DecimalFormatKey, NumberFormat> { key ->
    NumberFormat.getNumberInstance(Locale.forLanguageTag(key.locale)).apply {
        minimumFractionDigits = key.minFractionDigits
        maximumFractionDigits = key.maxFractionDigits
        roundingMode = RoundingMode.HALF_UP
        isGroupingUsed = key.grouping
    }
}

internal actual fun localeContains(text: String, needle: String, locale: String): Boolean {
    val language = Locale.forLanguageTag(locale)
    // Lower case first, in the language's rules (Turkish İ is i), then the accents come off as combining marks.
    fun String.folded() = Normalizer.normalize(lowercase(language), Normalizer.Form.NFD).replace(COMBINING_MARKS, "")
    return needle.folded() in text.folded()
}

private val COMBINING_MARKS = Regex("""\p{M}+""")
