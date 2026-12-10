package com.edde746.tortuga.trackers.ratings

import com.edde746.trackers.TrackerService
import com.edde746.trackers.ratings.RatingSource
import com.edde746.trackers.ratings.TitleRating

/** The ratings row's merge: one score per source, in [RatingSource] order. */
internal object TitleRatings {
    /**
     * One score per source from every answer: the source's own service first (Trakt's from Trakt, MyAnimeList's from
     * MyAnimeList, …), then MDBList, the ratings aggregator that refreshes them daily, then Simkl, and the addon's
     * meta last (its IMDb rating is whatever the addon cached). Ordered by [RatingSource].
     */
    fun merge(ratings: List<TitleRating>): List<TitleRating> =
        ratings.groupBy { it.source }
            .map { (source, candidates) -> candidates.minBy { precedence(source, it.origin) } }
            .sortedBy { it.source.ordinal }

    private fun precedence(source: RatingSource, origin: TrackerService?): Int = when (origin) {
        null -> 4
        source.service -> 0
        TrackerService.MDBLIST -> 1
        TrackerService.SIMKL -> 2
        else -> 3
    }
}
