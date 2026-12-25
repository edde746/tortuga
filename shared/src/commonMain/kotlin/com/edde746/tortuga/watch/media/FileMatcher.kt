package com.edde746.tortuga.watch.media

import com.edde746.tortuga.addons.AddonAggregator
import com.edde746.tortuga.addons.AddonError
import com.edde746.tortuga.addons.AddonLoadable
import com.edde746.tortuga.addons.AggrRequest
import com.edde746.tortuga.addons.Loadable
import com.edde746.tortuga.data.settings.SettingsRepository
import com.edde746.tortuga.data.streams.StreamHistoryRepository
import com.edde746.tortuga.downloads.LocalVideo
import com.edde746.tortuga.model.Descriptor
import com.edde746.tortuga.model.Stream
import com.edde746.tortuga.playback.session.LocalVideos
import com.edde746.tortuga.playback.session.StreamChoice
import com.edde746.tortuga.playback.streams.StreamFilter
import com.edde746.tortuga.playback.streams.StreamSort
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * A file of the room's media on this device: [choice] for [title], or the download [local] (from its [choice]). The
 * `ref` of the Open Watch Party SDK's candidates and choice: two are the same file when they play the same stream for
 * the same video, whatever meta object they carry.
 */
class RoomFile internal constructor(val title: RoomTitle, val choice: StreamChoice, val local: LocalVideo?) {
    override fun equals(other: Any?): Boolean =
        other is RoomFile && other.title.meta.id == title.meta.id && other.title.videoId == title.videoId && other.choice == choice

    override fun hashCode(): Int = (title.meta.id.hashCode() * 31 + title.videoId.hashCode()) * 31 + choice.hashCode()

    override fun toString(): String = "RoomFile(${title.videoId}, $choice, local=${local != null})"
}

/**
 * A guest's [files] of the room's media, and whether some addon failed, or didn't answer in time, while it was asked
 * ([searchFailed]): no files then doesn't mean the addons have none.
 */
class RoomFiles internal constructor(val files: List<RoomFile>, val searchFailed: Boolean)

/**
 * A guest's files of the room's media, in the order it prefers them (watch together's resolver core; the SDK opens
 * them in turn and decides by duration):
 *
 * 1. The guest's own download of the room's video ([localVideos]), under the room's ids or its mapped ones.
 * 2. The streams the profile's installed addons offer for the room's type and video id (the download's own stream left
 *    out); when none of them is a candidate, the same request for the guest's own video of its title, then under the
 *    room's mapped ids ([RoomMedia.imdbId], [RoomMedia.tmdbId]), the IMDb form first. The guest's own video comes with
 *    the streams its meta carries, as in the Streams list.
 * 3. The streams are ranked ([CandidateRanking]): the host's video hash, file name or size first, then the closest
 *    size, then the profile's own order (auto-play's pick, the last link, the filters). Streams an addon marks not
 *    ready are left out, so an answer of only those asks the mapped ids too.
 *
 * Only stream lists are fetched; nothing is opened here. Once some addon sent a candidate, the others have [SETTLE_TIME] from
 * the start of the request; without any, the request has all the time there is but [LATER_TIME] for each later id some
 * addon takes. An addon that fails or doesn't answer by then is reported ([RoomFiles.searchFailed]), so the guest is told
 * the search failed rather than that it has no stream.
 */
class FileMatcher internal constructor(
    private val profileId: String,
    private val aggregator: AddonAggregator,
    private val installedAddons: suspend () -> List<Descriptor>,
    private val streamHistory: StreamHistoryRepository,
    private val settings: SettingsRepository,
    /** The profile's downloads on this device; null without downloads. */
    private val localVideos: LocalVideos? = null,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {
    /** This profile's files of [media], played as [title], in the order the guest prefers them, found [within] that time. */
    suspend fun files(media: RoomMedia, title: RoomTitle, within: Duration = SEARCH_TIME): RoomFiles {
        if (media.metaId.isEmpty()) return RoomFiles(emptyList(), searchFailed = false)
        val videos = videos(media, title)
        val local = download(videos)
        val own = listOfNotNull(local?.let { RoomFile(title, it.stream, it) })
        val host = media.fingerprint ?: return RoomFiles(own, searchFailed = false)
        val search = streams(videos, title, host, within)
        val streams = search.choices.filterNot { local != null && it.sameRelease(local.stream) }
        return RoomFiles(own + streams.map { RoomFile(title, it, local = null) }, search.failed)
    }

    /** The room's video under every id it goes by here: the room's own, the guest's own ([title]), its mapped ones. */
    private fun videos(media: RoomMedia, title: RoomTitle): List<AddonVideo> =
        (listOf(media.ownVideo) + listOfNotNull(title.video) + media.mappedVideos()).distinct()

    /** This title's video as its own addon names it; null for the room's own title ([RoomTitle.minimal]). */
    private val RoomTitle.video: AddonVideo? get() = AddonVideo(meta.type, meta.id, videoId).takeUnless { minimal }

    /** The guest's download of the room's video, under any of its ids ([videos]); null when it has none. */
    private suspend fun download(videos: List<AddonVideo>): LocalVideo? {
        val downloads = localVideos ?: return null
        for (video in videos) downloads.localVideo(video.metaId, video.videoId)?.let { return it }
        return null
    }

    private suspend fun streams(videos: List<AddonVideo>, title: RoomTitle, host: FileFingerprint, within: Duration): StreamSearch {
        val began = timeSource.markNow()
        val addons = installedAddons()
        val loaded = settings.settings(profileId)
        val own = title.video
        // Streams are asked for by type and video id alone: one request where only the title's id differs, the guest's own
        // title's.
        val asked = videos.map { if (own != null && it.type == own.type && it.videoId == own.videoId) own else it }.distinctBy { it.type to it.videoId }
        val taken = asked.map { AggrRequest.streams(it.type, it.videoId).plan(addons).isNotEmpty() }
        var failed = false
        for ((index, video) in asked.withIndex()) {
            val found = if (video == own) aggregator.streams(addons, title.meta, title.videoId) else aggregator.streams(addons, video.type, video.videoId)
            val later = taken.drop(index + 1).count { it }
            val states = answers(found, within - began.elapsedNow() - LATER_TIME * later)
            // An empty answer is no failure: that addon has no stream.
            failed = failed || states.any { answer -> answer.state.let { it is Loadable.Error && it.error != AddonError.EmptyContent || it == Loadable.Loading } }
            val remembered = streamHistory.lastStream(profileId, video.metaId, video.videoId)
                ?.let { StreamChoice.fromHistory(it, addonName = "") }
            val ranked = withContext(aggregator.parseDispatcher) {
                CandidateRanking.rank(states, host, StreamFilter.of(loaded), StreamSort.of(loaded), loaded.streamAutoPlay, remembered)
            }
            if (ranked.isNotEmpty()) return StreamSearch(ranked, failed)
        }
        return StreamSearch(emptyList(), failed)
    }

    /** What the addons sent for one request: every answer, or those there are after [SETTLE_TIME] (a candidate among them) or [within]. */
    private suspend fun answers(found: Flow<List<AddonLoadable<List<Stream>>>>, within: Duration): List<AddonLoadable<List<Stream>>> {
        var latest = emptyList<AddonLoadable<List<Stream>>>()
        val settled = flow {
            emit(false)
            delay(SETTLE_TIME)
            emit(true)
        }
        withTimeoutOrNull(within) {
            combine(found, settled) { states, enough ->
                latest = states
                states.none { it.state == Loadable.Loading } || enough && states.any { (it.state as? Loadable.Ready)?.content?.any(CandidateRanking::takes) == true }
            }.first { it }
        }
        return latest
    }

    /** The ranked [choices] of a search, and whether an addon failed in it. */
    private class StreamSearch(val choices: List<StreamChoice>, val failed: Boolean)

    internal companion object {
        /**
         * How long a guest's search may take, its title's lookup ([RoomTitleResolver]) included: inside the 30 s after which
         * the Open Watch Party SDK takes it as having found nothing.
         */
        val SEARCH_TIME: Duration = 26.seconds

        /** How long the addons have once one of them sent a candidate. */
        val SETTLE_TIME: Duration = 8.seconds

        /** What a request leaves of the search's time for each id asked after it. */
        val LATER_TIME: Duration = 4.seconds
    }
}
