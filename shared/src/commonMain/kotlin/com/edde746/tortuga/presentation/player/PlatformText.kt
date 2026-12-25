package com.edde746.tortuga.presentation.player

/**
 * [value] with [minFractionDigits] to [maxFractionDigits] decimals, rounded half up, in the digits and decimal
 * separator of [locale] (`1.25` in English, `1,25` in German), its thousands grouped unless not [grouping].
 */
internal expect fun localizedDecimal(value: Double, minFractionDigits: Int, maxFractionDigits: Int, locale: String, grouping: Boolean = true): String

/** What a formatter of [localizedDecimal] is made for. */
internal data class DecimalFormatKey(val minFractionDigits: Int, val maxFractionDigits: Int, val locale: String, val grouping: Boolean)

/**
 * Text in the order readers of [locale] expect, by the platform's collation (JDK/ICU `Collator`, `NSString`):
 * "Čeština" among the C's, where code points put it after "Tiếng Việt"; a word before longer ones, "Star Wars" before
 * "Starman".
 */
internal expect fun localeOrder(locale: String): Comparator<String>

/** Whether [text] holds [needle] as readers of [locale] search: case and accents aside, "francais" finds "Français". */
internal expect fun localeContains(text: String, needle: String, locale: String): Boolean
