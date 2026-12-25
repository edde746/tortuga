package com.edde746.tortuga.format

import kotlin.concurrent.Volatile

/**
 * The platform's formatters, each kept once [make] made it for its key: making one reads the locale's data, and a long
 * list words hundreds of dates or sizes. Safe on any thread; the formatters are only as safe as the platform has them.
 */
internal class FormatterCache<K, F : Any>(private val make: (K) -> F) {
    @Volatile
    private var kept: Map<K, F> = emptyMap()

    operator fun get(key: K): F = kept[key] ?: make(key).also { kept = kept + (key to it) }
}
