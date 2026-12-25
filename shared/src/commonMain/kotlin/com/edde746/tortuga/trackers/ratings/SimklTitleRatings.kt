package com.edde746.tortuga.trackers.ratings

import com.edde746.tortuga.data.tracker.SimklCache
import com.edde746.tortuga.model.ImdbId
import dev.edde746.trackers.SimklApiClient
import dev.edde746.trackers.TrackerException
import dev.edde746.trackers.TrackerService
import dev.edde746.trackers.ratings.RatingSource
import dev.edde746.trackers.ratings.RatingTitle
import dev.edde746.trackers.ratings.TitleRating
import dev.edde746.trackers.ratings.TrackerRatingsSource
import io.ktor.http.Url
import io.ktor.http.encodeURLParameter
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Simkl's scores for a title: its own, IMDb's and MyAnimeList's, from the record of the title's Simkl page, which
 * `/redirect` names by the title's other ids (api.simkl.org/api-reference/simkl/redirect). Simkl asks apps to keep that
 * page's id and blocks those that look up too many a day, so each title is looked up once ([SimklCache.page]).
 */
internal class SimklTitleRatings(private val client: SimklApiClient, private val cache: SimklCache) : TrackerRatingsSource {
    override val service: TrackerService get() = TrackerService.SIMKL

    override suspend fun ratings(title: RatingTitle): List<TitleRating> {
        val lookup = lookup(title) ?: return emptyList()
        val page = cache.page(lookup) ?: client.redirect(lookup)?.let(::page)?.also { cache.keepPage(lookup, it) } ?: return emptyList()
        val record = try {
            client.record("/$page").json
        } catch (e: TrackerException.Api) {
            if (e.status != 404) throw e
            // The page is gone (merged into another): the next visit looks the title up again.
            cache.forgetPage(lookup)
            return emptyList()
        }
        val scores = (record as? JsonObject)?.get("ratings") as? JsonObject ?: return emptyList()
        return SOURCES.mapNotNull { (key, source) ->
            val score = scores[key] as? JsonObject ?: return@mapNotNull null
            TitleRating.of(source, score.text("rating")?.toDoubleOrNull(), score.text("votes")?.toLongOrNull(), TrackerService.SIMKL)
        }
    }

    private companion object {
        val SOURCES = listOf("simkl" to RatingSource.SIMKL, "imdb" to RatingSource.IMDB, "mal" to RatingSource.MYANIMELIST)

        /** `/redirect`'s query, with every id the title has; `null` without any. */
        fun lookup(title: RatingTitle): String? {
            val ids = title.ids
            val anime = title.anime
            val known = listOfNotNull(
                ids.imdb?.takeIf { ImdbId.parse(it) != null }?.let { "imdb" to it },
                ids.tmdb?.let { "tmdb" to it.toString() },
                // TMDB numbers movies and shows apart.
                ids.tmdb?.let { "type" to if (title.movie) "movie" else "tv" },
                ids.tvdb?.let { "tvdb" to it.toString() },
                anime?.mal?.let { "mal" to it.toString() },
                anime?.anilist?.let { "anilist" to it.toString() },
                anime?.kitsu?.let { "kitsu" to it.toString() },
                anime?.anidb?.let { "anidb" to it.toString() },
            )
            if (known.isEmpty()) return null
            return (listOf("to" to "simkl") + known).joinToString("&") { (key, value) -> "$key=${value.encodeURLParameter()}" }
        }

        /** The kind and id of the page [location] is (`movies/53536`); `null` for another (an unknown title's search). */
        fun page(location: String): String? {
            val (kind, id) = Url(location).segments.takeIf { it.size >= 2 } ?: return null
            return if (kind in KINDS && id.toLongOrNull() != null) "$kind/$id" else null
        }

        val KINDS = setOf("movies", "tv", "anime")

        fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull
    }
}
