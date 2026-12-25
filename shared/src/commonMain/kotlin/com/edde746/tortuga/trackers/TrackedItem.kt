package com.edde746.tortuga.trackers

import com.edde746.tortuga.model.MetaItem
import com.edde746.tortuga.model.SeriesInfo
import dev.edde746.trackers.TrackerContext
import dev.edde746.trackers.TrackerService
import kotlinx.serialization.Serializable

/**
 * The item a tracker write is about, for every service: [context] numbers an episode as IMDb and TVDB do, or as TMDB
 * where nothing else is known ([TrackerContext.tmdbNumbers]), [tmdb] is its place on Trakt and MDBList where the two
 * differ, and [contentType] decides which accounts take it. While it is [unplaced], [tmdb] is the addon's own number and
 * nothing of it may go to those two; [meta] is the title to place it by.
 */
internal data class TrackedItem(
    val context: TrackerContext,
    val contentType: TrackerContentType,
    val tmdb: SeriesInfo? = null,
    val unplaced: Unplaced? = null,
    val meta: MetaItem? = null,
) {
    /** The item as [service] numbers it. */
    fun on(service: TrackerService): TrackerContext =
        if (tmdb == null || service !in TMDB_NUMBERED) {
            context
        } else {
            context.copy(season = tmdb.season, episode = tmdb.episode, tmdbNumbers = unplaced == null)
        }

    /** [unplaced], where [service] is one that has to wait for the place. */
    fun unplacedOn(service: TrackerService): Unplaced? = unplaced.takeIf { service in TMDB_NUMBERED }

    companion object {
        /** The services that count seasons and episodes as TMDB does. */
        val TMDB_NUMBERED = setOf(TrackerService.TRAKT, TrackerService.MDBLIST)
    }
}

/**
 * An anime's episode whose place on Trakt and MDBList isn't known yet, as Trakt's list of the show couldn't be had. What
 * finds it later, with the title [type] and the addon's own number: [mapped], its place on TMDB by the datasets. Stored
 * with a queued mark.
 */
@Serializable
data class Unplaced(val type: String, val mapped: SeriesInfo? = null)
