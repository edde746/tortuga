package com.edde746.tortuga.trackers.ratings

import com.edde746.tortuga.presentation.detail.DetailRatings
import com.edde746.tortuga.presentation.detail.RatingLogo
import dev.edde746.trackers.TrackerService
import dev.edde746.trackers.ratings.RatingSource
import dev.edde746.trackers.ratings.TitleRating
import kotlin.test.Test
import kotlin.test.assertEquals

/** The row of a title's scores: one per source, in order, with its text, logo and label. */
class TitleRatingsTest {
    @Test
    fun theRowKeepsOneScorePerSourceInOrder() {
        val addonImdb = TitleRating(RatingSource.IMDB, 9.2, null, origin = null)
        val merged = TitleRatings.merge(
            listOf(
                TitleRating(RatingSource.SIMKL, 8.9, 100, TrackerService.SIMKL),
                addonImdb,
                TitleRating(RatingSource.IMDB, 9.3, 2, TrackerService.SIMKL),
                TitleRating(RatingSource.IMDB, 9.3, 1, TrackerService.MDBLIST),
                TitleRating(RatingSource.TRAKT, 91.0, 1, TrackerService.MDBLIST),
                TitleRating(RatingSource.TRAKT, 90.5, 2, TrackerService.TRAKT),
                TitleRating(RatingSource.MYANIMELIST, 8.6, 1, TrackerService.SIMKL),
                TitleRating(RatingSource.MYANIMELIST, 8.62, 2, TrackerService.MYANIMELIST),
                TitleRating(RatingSource.ROTTEN_TOMATOES_AUDIENCE, 98.0, 1, TrackerService.MDBLIST),
                TitleRating(RatingSource.ROTTEN_TOMATOES_CRITICS, 59.0, 1, TrackerService.MDBLIST),
            ),
        )
        assertEquals(
            listOf(
                RatingSource.ROTTEN_TOMATOES_CRITICS to TrackerService.MDBLIST,
                RatingSource.ROTTEN_TOMATOES_AUDIENCE to TrackerService.MDBLIST,
                RatingSource.IMDB to TrackerService.MDBLIST,
                RatingSource.TRAKT to TrackerService.TRAKT,
                RatingSource.SIMKL to TrackerService.SIMKL,
                RatingSource.MYANIMELIST to TrackerService.MYANIMELIST,
            ),
            merged.map { it.source to it.origin },
            "own service, then MDBList, then Simkl, the addon last",
        )
        assertEquals(listOf(addonImdb), TitleRatings.merge(listOf(addonImdb)))

        val row = merged.map { DetailRatings.of(it, imdbLink = "link:0") }
        assertEquals(listOf("59%", "98%", "9.3", "91%", "8.9", "8.62"), row.map { it.text })
        assertEquals(
            listOf(RatingLogo.RT_ROTTEN, RatingLogo.RT_UPRIGHT, RatingLogo.IMDB, RatingLogo.TRAKT, RatingLogo.SIMKL, RatingLogo.MYANIMELIST),
            row.map { it.logo },
        )
        assertEquals("Rotten Tomatoes critics 59 percent", row[0].label)
        assertEquals("IMDb 9.3", row[2].label)
        assertEquals(listOf(null, null, "link:0", null, null, null), row.map { it.linkId })
        assertEquals("82", DetailRatings.text(TitleRating(RatingSource.METACRITIC, 82.0)))
        assertEquals(RatingLogo.LETTERBOXD, DetailRatings.logo(TitleRating(RatingSource.LETTERBOXD, 4.6)))
        assertEquals("Metacritic 82", DetailRatings.of(TitleRating(RatingSource.METACRITIC, 82.0), imdbLink = null).label)
        assertEquals("8.0", DetailRatings.text(TitleRating(RatingSource.IMDB, 8.0)))
    }
}
