package com.edde746.tortuga.data.tracker

import com.edde746.tortuga.data.Db
import com.edde746.tortuga.data.db.Simkl_list
import com.edde746.tortuga.data.db.Simkl_page
import dev.edde746.trackers.AnimeIds
import dev.edde746.trackers.ExternalIds
import dev.edde746.trackers.TrackerService
import dev.edde746.trackers.catalog.CatalogItem
import dev.edde746.trackers.catalog.CatalogType
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * What this device keeps of Simkl's answers, so it asks again only for what changed: a profile's lists as last read
 * ([list]), which go with the sign-in they were read under ([TrackerAccountRepository]), and which Simkl page a title
 * is ([page]).
 */
class SimklCache internal constructor(private val db: Db) {
    /** The profile's list [listId] as read under [activity]; `null` when none is kept, or one read under another. */
    internal suspend fun list(profileId: String, listId: String, activity: String): List<CatalogItem>? {
        val parts = db.read { simklQueries.selectList(profileId, listId).executeAsList() }
        if (parts.isEmpty() || parts.any { it.activity != activity }) return null
        return parts.flatMap { json.decodeFromString(titles, it.items_json) }.map(KeptTitle::toItem)
    }

    /** Keeps [items] as the profile's list [listId], read under [activity] with the sign-in of [connectedAt] while that lasts. */
    internal suspend fun keepList(profileId: String, connectedAt: Long, listId: String, activity: String, items: List<CatalogItem>) {
        val parts = items.map(::KeptTitle).chunked(PART).ifEmpty { listOf(emptyList()) }.map { json.encodeToString(titles, it) }
        db.write {
            if (q.trackerQueries.selectAccount(profileId, TrackerService.SIMKL.id).executeAsOneOrNull()?.connected_at != connectedAt) return@write
            q.simklQueries.deleteList(profileId, listId)
            parts.forEachIndexed { part, titles -> q.simklQueries.insertListPart(Simkl_list(profileId, listId, part.toLong(), activity, titles)) }
        }
    }

    internal suspend fun dropLists(profileId: String) {
        db.write { q.simklQueries.deleteLists(profileId) }
    }

    /** The Simkl page (`movies/53536`) kept for [lookup], the ids a title is looked up with. */
    internal suspend fun page(lookup: String): String? = db.read { simklQueries.selectPage(lookup).executeAsOneOrNull() }

    internal suspend fun keepPage(lookup: String, page: String) {
        db.write { q.simklQueries.upsertPage(Simkl_page(lookup, page)) }
    }

    internal suspend fun forgetPage(lookup: String) {
        db.write { q.simklQueries.deletePage(lookup) }
    }

    /** A title of a kept list: what Simkl's lists say of one. */
    @Serializable
    private class KeptTitle(
        val movie: Boolean,
        val name: String,
        val ids: ExternalIds,
        val anime: AnimeIds? = null,
        val poster: String? = null,
        val year: Int? = null,
    ) {
        constructor(item: CatalogItem) : this(item.type == CatalogType.MOVIE, item.name, item.ids, item.anime, item.poster, item.year)

        fun toItem() = CatalogItem(if (movie) CatalogType.MOVIE else CatalogType.SERIES, name, ids, anime, poster = poster, year = year)
    }

    private companion object {
        /** The titles of one stored part of a list. */
        const val PART = 500

        val json = Json { ignoreUnknownKeys = true }
        val titles = ListSerializer(KeptTitle.serializer())
    }
}
