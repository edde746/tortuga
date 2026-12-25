package com.edde746.tortuga.trackers

import com.edde746.tortuga.model.SeriesInfo
import dev.edde746.trackers.TrackerContext
import dev.edde746.trackers.TrackerService

/**
 * The item a tracker write is about, for every service: [context] numbers an episode as IMDb and TVDB do, [tmdb] is its
 * place on Trakt and MDBList where the two differ, and [contentType] decides which accounts take it.
 */
internal data class TrackedItem(val context: TrackerContext, val contentType: TrackerContentType, val tmdb: SeriesInfo? = null) {
    /** The item as [service] numbers it. */
    fun on(service: TrackerService): TrackerContext =
        if (tmdb == null || service !in TMDB_NUMBERED) context else context.copy(season = tmdb.season, episode = tmdb.episode)

    companion object {
        /** The services that count seasons and episodes as TMDB does. */
        val TMDB_NUMBERED = setOf(TrackerService.TRAKT, TrackerService.MDBLIST)
    }
}
