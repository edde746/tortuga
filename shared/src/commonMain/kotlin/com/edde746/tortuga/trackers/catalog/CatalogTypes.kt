package com.edde746.tortuga.trackers.catalog

import dev.edde746.trackers.catalog.CatalogType

/** The Stremio type of a tracker list's titles of [this] type: `movie` or `series` (an anime show is a series). */
val CatalogType.stremioType: String
    get() = when (this) {
        CatalogType.MOVIE -> "movie"
        CatalogType.SERIES -> "series"
    }

/** The tracker list type of Stremio's [type] (`movie`, `series`); `null` for any other, which no tracker lists. */
fun catalogType(type: String): CatalogType? = CatalogType.entries.firstOrNull { it.stremioType == type }
