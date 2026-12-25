package com.edde746.tortuga.presentation.player

import java.text.Collator
import java.text.RuleBasedCollator
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

internal actual fun localeOrder(locale: String): Comparator<String> {
    val collator = collators.computeIfAbsent(locale, ::spacedCollator)
    return Comparator { a, b -> collator.compare(a, b) }
}

/**
 * [locale]'s collator with spaces that count: the JDK's rules skip them until all else is equal, which puts "Starman"
 * before "Star Wars"; ICU's, on the other platforms, have a space before every letter.
 */
private fun spacedCollator(locale: String): Collator {
    val collator = Collator.getInstance(Locale.forLanguageTag(locale))
    if (collator !is RuleBasedCollator) return collator
    // Built from rules, a collator decomposes, which would order the scripts anew.
    return RuleBasedCollator(collator.rules + "& '_' < ' '").apply { decomposition = collator.decomposition }
}

/** Built from its rules once per locale. */
private val collators = ConcurrentHashMap<String, Collator>()
