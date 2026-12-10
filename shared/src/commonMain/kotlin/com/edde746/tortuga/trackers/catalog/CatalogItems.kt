package com.edde746.tortuga.trackers.catalog

import com.edde746.tortuga.model.ImdbId
import com.edde746.tortuga.model.MetaItemPreview
import dev.edde746.trackers.catalog.CatalogItem
import dev.edde746.trackers.catalog.TrackerCatalogPage

/** Tracker list items as Stremio meta previews, by the Stremio ids the installed addons resolve. */
internal object CatalogItems {
    /**
     * The id Cinemeta-style addons resolve: the IMDb id, else `tmdb:<id>` (the TMDB addons' form). `null` when the
     * item has neither, and no addon could open it.
     */
    fun stremioId(imdb: String?, tmdb: Long?): String? = when {
        imdb != null && ImdbId.parse(imdb) != null -> imdb
        tmdb != null && tmdb > 0 -> "tmdb:$tmdb"
        else -> null
    }

    /**
     * An anime-list id in the form Stremio anime addons take (`kitsu:`, `mal:`, `anilist:`, `anidb:`; the Anime
     * Kitsu addon lists all four prefixes), for items without an IMDb or TMDB id. Kitsu first: most anime addons key
     * on it.
     */
    fun animeId(kitsu: Long? = null, mal: Long? = null, anilist: Long? = null, anidb: Long? = null): String? = when {
        kitsu != null && kitsu > 0 -> "kitsu:$kitsu"
        mal != null && mal > 0 -> "mal:$mal"
        anilist != null && anilist > 0 -> "anilist:$anilist"
        anidb != null && anidb > 0 -> "anidb:$anidb"
        else -> null
    }

    /**
     * [item] as a Stremio meta preview whose id the installed addons resolve ([stremioId], else [animeId]): the row
     * shows the tracker's name and poster, the item's page loads through the addons. `null` for an item no addon could
     * open.
     */
    fun preview(item: CatalogItem): MetaItemPreview? {
        val anime = item.anime
        val id = stremioId(item.ids.imdb, item.ids.tmdb?.toLong())
            ?: animeId(anime?.kitsu?.toLong(), anime?.mal?.toLong(), anime?.anilist?.toLong(), anime?.anidb?.toLong())
            ?: return null
        return MetaItemPreview(
            id = id,
            type = item.type.stremioType,
            name = item.name,
            poster = item.poster,
            background = item.background,
            description = item.description,
            releaseInfo = item.year?.toString(),
        )
    }
}

/** The page's items as Stremio meta previews ([CatalogItems.preview]); those no addon could open are left out. */
internal val TrackerCatalogPage.previews: List<MetaItemPreview> get() = items.mapNotNull(CatalogItems::preview)
