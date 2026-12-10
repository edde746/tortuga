package com.edde746.tortuga.trackers.ratings

import dev.edde746.trackers.TrackerService
import dev.edde746.trackers.ratings.RatingSource
import dev.edde746.trackers.ratings.TitleRating

/** The ratings row's merge: one score per source, in [SHOWN] order. */
internal object TitleRatings {
    /**
     * The sources the ratings row names and draws, in its order ([com.edde746.tortuga.presentation.detail.DetailRatings]);
     * a source a later trackers library adds stays off the row until the app shows it.
     */
    val SHOWN: List<RatingSource> = listOf(
        RatingSource.ROTTEN_TOMATOES_CRITICS,
        RatingSource.ROTTEN_TOMATOES_AUDIENCE,
        RatingSource.IMDB,
        RatingSource.TMDB,
        RatingSource.METACRITIC,
        RatingSource.LETTERBOXD,
        RatingSource.TRAKT,
        RatingSource.SIMKL,
        RatingSource.MYANIMELIST,
        RatingSource.ANILIST,
    )

    /**
     * One score per source from every answer: the source's own service first (Trakt's from Trakt, MyAnimeList's from
     * MyAnimeList, …), then MDBList, the ratings aggregator that refreshes them daily, then Simkl, and the addon's
     * meta last (its IMDb rating is whatever the addon cached). Only [SHOWN] sources, in its order.
     */
    fun merge(ratings: List<TitleRating>): List<TitleRating> =
        ratings.filter { it.source in SHOWN }
            .groupBy { it.source }
            .map { (source, candidates) -> candidates.minBy { precedence(source, it.origin) } }
            .sortedBy { SHOWN.indexOf(it.source) }

    private fun precedence(source: RatingSource, origin: TrackerService?): Int = when (origin) {
        null -> 4
        source.service -> 0
        TrackerService.MDBLIST -> 1
        TrackerService.SIMKL -> 2
        else -> 3
    }
}
