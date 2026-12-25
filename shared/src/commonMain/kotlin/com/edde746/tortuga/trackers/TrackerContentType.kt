package com.edde746.tortuga.trackers

import com.edde746.tortuga.model.StremioId
import dev.edde746.trackers.TrackerContext
import kotlinx.serialization.Serializable

/**
 * The kind of content a tracker write is about, as the profile's tracker switches sort it (Movies, Series, Anime:
 * `TrackerSwitches`): which connected accounts take the write. Stored by name with queued ratings and watchlist writes.
 */
@Serializable
enum class TrackerContentType { MOVIE, SERIES, ANIME }

/**
 * The content type of the item [this] is about: anime when the resolver found anime ids for it or its meta id is an
 * anime list's (`kitsu:`, `mal:`, `anilist:`, `anidb:`), else a movie or a series by its kind: what a queued mark stored
 * without its content type is. A new write's is [TrackedItem.contentType], which also knows the anime no list entry is.
 */
val TrackerContext.contentType: TrackerContentType
    get() = when {
        anime != null || StremioId.parse(metaId) is StremioId.Anime -> TrackerContentType.ANIME
        isMovie -> TrackerContentType.MOVIE
        else -> TrackerContentType.SERIES
    }
