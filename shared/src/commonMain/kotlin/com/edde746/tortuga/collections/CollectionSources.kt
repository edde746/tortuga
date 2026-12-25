package com.edde746.tortuga.collections

import com.edde746.tortuga.addons.PlannedRequest
import com.edde746.tortuga.crypto.cryptoProvider
import com.edde746.tortuga.model.Descriptor
import com.edde746.tortuga.model.ExtraValue
import com.edde746.tortuga.model.Extras
import com.edde746.tortuga.model.ManifestCatalog
import com.edde746.tortuga.model.ResourcePath
import com.edde746.tortuga.model.ResourceRequest
import com.edde746.tortuga.model.Resources
import com.edde746.tortuga.presentation.board.RowFeed
import com.edde746.tortuga.presentation.settings.serviceName
import com.edde746.tortuga.strings.T
import com.edde746.tortuga.trackers.catalog.catalogType
import dev.edde746.trackers.TrackerService
import dev.edde746.trackers.catalog.TrackerCatalog
import dev.edde746.trackers.catalog.TrackerCatalogSource
import dev.edde746.trackers.trakt.TraktLists
import dev.whyoleg.cryptography.algorithms.SHA256

/** Whether a folder's source can show its titles now, and what it lacks when it can't ([note]). */
sealed interface SourceState {
    /** It shows [feed]'s titles: an addon's catalog, or a tracker's list (a connected account's, or [TraktLists]). */
    data class Ready(val feed: RowFeed) : SourceState

    /** The addon isn't installed, or is turned off: [name] is its name in the source, else its manifest id. */
    data class NeedsAddon(val name: String) : SourceState

    /** The addon [addonName] is there without the catalog [catalogName] (its name in the source, else its id). */
    data class NeedsCatalog(val addonName: String, val catalogName: String) : SourceState

    /** The tracker [service] isn't connected on this profile. */
    data class NeedsTracker(val service: TrackerService) : SourceState

    /** It can't show here at all; [text] says why. */
    data class Unavailable(val text: String) : SourceState
}

/** The line that tells the user what a source lacks; null for a ready one. */
val SourceState.note: String?
    get() = when (this) {
        is SourceState.Ready -> null
        is SourceState.NeedsAddon -> T.collections.needsAddon(name = name)
        is SourceState.NeedsCatalog -> T.collections.needsCatalog(addon = addonName, catalog = catalogName)
        is SourceState.NeedsTracker -> T.settings.trackers.connectNamed(name = serviceName(service))
        is SourceState.Unavailable -> text
    }

object CollectionSources {
    /**
     * [source] against the profile's enabled [addons] (installed order), its connected trackers' [trackers] and
     * Trakt's public lists where this build has Trakt ([traktLists]).
     *
     * An addon source takes the addon whose transport URL is its `addonUrl` when it has one (no other installation of
     * that addon stands in for it), else, of those whose manifest id is its `addonId`, the one it was picked from
     * ([installationId]) if that has the catalog, else the first that does. The catalog is the one of its type and id,
     * the type in any case when none matches exactly (an addon's export may write its own types in lower case). Its genre
     * goes as the `genre` extra; without one, a catalog that requires a genre is asked for its "None" when it lists it,
     * else for no genre, which addons answer with the whole list.
     * A catalog that needs an extra other than a genre, or doesn't take the genre, can't show. A tracker source takes
     * its service's connected account; a Trakt public list takes [traktLists], with or without a Trakt account.
     */
    fun resolve(
        source: CollectionSource,
        addons: List<Descriptor>,
        trackers: List<TrackerCatalogSource>,
        traktLists: TraktLists?,
    ): SourceState = when (source) {
        is CollectionSource.AddonCatalog -> addon(source, addons)
        is CollectionSource.TrackerList -> tracker(source, trackers, traktLists)
    }

    private fun addon(source: CollectionSource.AddonCatalog, addons: List<Descriptor>): SourceState {
        val url = source.addonUrl
        val installations =
            if (url != null) addons.filter { it.transportUrl.removeSuffix(MANIFEST).trimEnd('/') == url }
            else addons.filter { it.manifest.id == source.addonId }
        if (installations.isEmpty()) return SourceState.NeedsAddon(source.addonName ?: source.addonId)
        val picked = source.installation?.let { id -> installations.firstOrNull { installationId(it) == id } }
        val (addon, catalog) = (listOfNotNull(picked) + installations).firstNotNullOfOrNull { addon -> catalog(addon, source)?.let { addon to it } }
            ?: return SourceState.NeedsCatalog(installations.first().manifest.name, source.catalogName ?: source.catalogId)
        val genres = catalog.extraProp(Extras.GENRE)
        val needsOther = catalog.extra.any { it.isRequired && it.name != Extras.GENRE }
        if (needsOther || (source.genre != null && genres == null)) return SourceState.Unavailable(T.collections.needsFilter)
        val genre = source.genre ?: genres?.takeIf { it.isRequired }?.options?.firstOrNull { it.equals(NO_GENRE, ignoreCase = true) }
        val path = ResourcePath(Resources.CATALOG, catalog.type, catalog.id, listOfNotNull(genre?.let { ExtraValue(Extras.GENRE, it) }))
        return SourceState.Ready(RowFeed.Addon(PlannedRequest(addon, ResourceRequest(addon.transport, path))))
    }

    /** [source]'s catalog of [addon]: of its type and id, else of its id and its type in another case. */
    private fun catalog(addon: Descriptor, source: CollectionSource.AddonCatalog): ManifestCatalog? {
        val named = addon.manifest.catalogs.filter { it.id == source.catalogId }
        return named.firstOrNull { it.type == source.type } ?: named.firstOrNull { it.type.equals(source.type, ignoreCase = true) }
    }

    /**
     * What tells [addon] from another installation of the same addon in a stored source
     * ([CollectionSource.AddonCatalog.installation]): a digest of its transport URL, which may hold keys.
     */
    fun installationId(addon: Descriptor): String =
        cryptoProvider.get(SHA256).hasher().hashBlocking(addon.transportUrl.encodeToByteArray()).toHexString(0, INSTALLATION_BYTES)

    private fun tracker(source: CollectionSource.TrackerList, trackers: List<TrackerCatalogSource>, traktLists: TraktLists?): SourceState {
        val service = TrackerService.fromId(source.service) ?: return SourceState.Unavailable(T.collections.kind.unknown(name = source.service))
        val catalog = TrackerCatalog(service, source.listId, source.kind, source.type?.let(::catalogType), source.name)
        if (service == TrackerService.TRAKT && source.kind == TrackerCatalog.Kind.PUBLIC_LIST) {
            return traktLists?.let { SourceState.Ready(RowFeed.Tracker(it, catalog)) }
                ?: SourceState.Unavailable(T.collections.traktUnavailable)
        }
        val account = trackers.firstOrNull { it.service == service } ?: return SourceState.NeedsTracker(service)
        return SourceState.Ready(RowFeed.Tracker(account, catalog))
    }

    private const val MANIFEST = "/manifest.json"
    private const val INSTALLATION_BYTES = 8
}
