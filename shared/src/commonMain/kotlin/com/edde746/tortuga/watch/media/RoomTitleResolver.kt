package com.edde746.tortuga.watch.media

import com.edde746.tortuga.addons.AddonAggregator
import com.edde746.tortuga.model.Descriptor
import com.edde746.tortuga.model.MetaItem
import com.edde746.tortuga.model.SeriesInfo
import com.edde746.tortuga.model.videoIsTitle
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * What a guest's player plays for the room's media: [videoId] of [meta], under the guest's own ids.
 *
 * @property minimal [meta] is [RoomMedia]'s own (none of the guest's addons had the title): the host's title and
 *   episode line only.
 */
data class RoomTitle(val meta: MetaItem, val videoId: String, val minimal: Boolean = false)

/**
 * Finds the guest's meta for a room's media, from the profile's installed addons, as Detail picks a meta
 * ([AddonAggregator.firstMeta], each lookup [LOOKUP_TIME] at most, so an addon that doesn't answer leaves the search for
 * the files its time):
 * 1. the meta of the room's type and id, with the room's video (for a title played as a whole, the one that meta plays;
 *    where the meta doesn't list the room's video, its own of the room's season and episode);
 * 2. else the meta of the room's IMDb id ([RoomMedia.imdbId]), with its video of the room's season and episode (or the
 *    title itself, for a title played as a whole);
 * 3. else a meta made of the room's media ([RoomMedia]'s title and episode line), so playback still starts.
 */
class RoomTitleResolver internal constructor(
    private val aggregator: AddonAggregator,
    private val installedAddons: suspend () -> List<Descriptor>,
) {
    suspend fun resolve(media: RoomMedia): RoomTitle {
        val addons = installedAddons()
        aggregator.firstMeta(addons, media.type, media.metaId, LOOKUP_TIME)?.let {
            val videoId = when {
                videoIsTitle(media.metaId, media.videoId) -> it.titleVideoId
                it.plays(media.videoId) -> media.videoId
                else -> it.episode(media) ?: media.videoId
            }
            return RoomTitle(it, videoId)
        }
        val imdb = media.imdbVideo()
        if (imdb != null) {
            val meta = aggregator.firstMeta(addons, imdb.type, imdb.metaId, LOOKUP_TIME)
            if (meta != null) videoOf(meta, media, imdb)?.let { return RoomTitle(meta, it) }
        }
        return RoomTitle(media.minimalMeta(), media.videoId, minimal = true)
    }

    /** [meta]'s video for the room's, asked about as [imdb]: by season and episode, else by id; null when it has none. */
    private fun videoOf(meta: MetaItem, media: RoomMedia, imdb: AddonVideo): String? {
        if (videoIsTitle(imdb.metaId, imdb.videoId)) return meta.titleVideoId
        return meta.episode(media) ?: meta.video(imdb.videoId)?.id
    }

    /** This meta's video of [media]'s season and episode; null when it has none, or the room says neither. */
    private fun MetaItem.episode(media: RoomMedia): String? {
        val place = SeriesInfo(media.season ?: return null, media.episode ?: return null)
        return videos.firstOrNull { it.seriesInfo == place }?.id
    }

    private companion object {
        /**
         * How long one lookup waits for the addons: two of them and the search for the files ([FileMatcher.files]) fit in
         * the 30 s the Open Watch Party SDK gives them.
         */
        val LOOKUP_TIME: Duration = 5.seconds
    }
}
