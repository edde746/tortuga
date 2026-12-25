package com.edde746.tortuga.presentation.board

import com.edde746.tortuga.app.AppGraph
import com.edde746.tortuga.data.library.LibraryItem
import com.edde746.tortuga.data.library.TitleMark
import com.edde746.tortuga.data.library.WatchedBitField
import com.edde746.tortuga.data.library.hasEpisodes
import com.edde746.tortuga.model.Extras
import com.edde746.tortuga.model.MetaItem
import com.edde746.tortuga.model.Video
import com.edde746.tortuga.net.delayWhileLeft
import com.edde746.tortuga.presentation.calendar.EpisodeFeedState
import com.edde746.tortuga.presentation.calendar.episodeFeed
import com.edde746.tortuga.presentation.library.libraryFlows
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.transformLatest
import kotlin.time.Instant

/**
 * The ids of the [items] the profile has finished, by [now]: a movie watched ([LibraryItem.isWatched]), and a series
 * (any episodic type) whose videos out by [now] are all marked watched, in the first of [metas] with its id and
 * videos. Specials (season 0) don't count, and a video without a release date counts as out, as marking a series
 * watched takes it. A series with a new episode out is not finished, nor is one [metas] don't answer for.
 *
 * [metas] are what the addons send for the profile's last videos (Cinemeta: each series' latest twenty, newest
 * seasons): a series counts as finished when those that are out are watched.
 */
internal fun finishedTitles(items: List<LibraryItem>, metas: List<MetaItem>, now: Instant): Set<String> {
    val answers = Answers(metas)
    return items.mapNotNullTo(HashSet()) { item ->
        item.id.takeIf { if (item.type == "movie") item.isWatched else answers.finished(item, now) == true }
    }
}

/**
 * The ids of the series (any episodic type, [hasEpisodes]) of [items] whose cards say they are watched, by [now]: finished
 * as [finishedTitles] says; one [metas] don't answer for (offline, an addon without last videos, the answer still on its
 * way) while its item rests as finishing it leaves it: watched, with no episode left to go on with nor one left out
 * between those marked.
 */
internal fun finishedSeries(items: List<LibraryItem>, metas: List<MetaItem>, now: Instant): Set<String> {
    val answers = Answers(metas)
    return items.mapNotNullTo(HashSet()) { item ->
        item.id.takeIf { hasEpisodes(item.type) && (answers.finished(item, now) ?: item.restsFinished) }
    }
}

/**
 * At no position, and on a watched episode with none out left after it ([com.edde746.tortuga.data.library.settled]), or
 * counted as watched without one; and no gap in its marks, as an episode unmarked since leaves one.
 */
private val LibraryItem.restsFinished: Boolean
    get() = state.timeOffset == 0L && (if (state.videoId == null) isWatched else state.flaggedWatched == 1L) &&
        WatchedBitField.marksWithoutGap(state.watchedVideos)

/** The first of [metas] with each id and videos. */
private class Answers(metas: List<MetaItem>) {
    private val byId = HashMap<String, MetaItem>().also { map -> metas.forEach { if (it.videos.isNotEmpty()) map.getOrPut(it.id) { it } } }

    /** The videos of the series [item] out by [now] are all marked watched; null without an answer. */
    fun finished(item: LibraryItem, now: Instant): Boolean? {
        val meta = byId[item.id] ?: return null
        if (meta.preview.isLive) return false
        val out = meta.videos.filter { it.seriesInfo?.season != 0 && it.isOutBy(now) }
        val marks = WatchedBitField.of(item.state.watchedVideos, meta)
        return out.isNotEmpty() && out.all { marks.isWatched(it.id) }
    }
}

/** The first release after [now] among [metas]' videos, when [finishedTitles] may change with time alone; null with none. */
private fun nextRelease(metas: List<MetaItem>, now: Instant): Instant? =
    metas.asSequence().flatMap { it.videos }.mapNotNull { it.released }.filter { it > now }.minOrNull()

private fun Video.isOutBy(now: Instant): Boolean = released?.let { it <= now } ?: true

/**
 * The titles Home's catalog and tracker rows and Discover leave out for [profileId]: while its "Hide watched titles"
 * switch is on ([com.edde746.tortuga.data.settings.ProfileSetting.HideWatched]), the titles it has finished
 * ([finishedTitles]); none while it is off. Its watched movies count at once; its watched series once the addons
 * answer for their last videos (an [com.edde746.tortuga.presentation.calendar.EpisodeFeed] of all the profile's watched
 * series, in the library or not), and again as one of their episodes comes out and as the app returns to the foreground.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun AppGraph.hiddenWatchedTitles(profileId: String): Flow<Set<String>> =
    data.settings.observe(profileId).map { it.hideWatched }.distinctUntilChanged()
        .flatMapLatest { hide -> if (hide) watchedTitles(profileId, ::finishedTitles) else flowOf(emptySet()) }

/**
 * What [profileId]'s cards show of their titles, by id: in the library, watched ([finishedSeries] for one with episodes),
 * or watched in part.
 */
internal fun AppGraph.titleMarks(profileId: String): Flow<Map<String, TitleMark>> = libraryFlows(profileId).marks

/** [TitleMark]s of [marks], the library's, with the [finished] series watched. */
internal fun withFinished(marks: Map<String, TitleMark>, finished: Set<String>): Map<String, TitleMark> =
    marks.mapValues { (id, mark) -> if (mark.partlyWatched && id in finished) mark.copy(watched = true, partlyWatched = false) else mark }

/**
 * [of] the profile's watched titles, the addons' last videos of the series among them and the time: at once, then as either
 * changes, as one of their episodes comes out and as the app returns to the foreground.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun AppGraph.watchedTitles(profileId: String, of: (List<LibraryItem>, List<MetaItem>, Instant) -> Set<String>): Flow<Set<String>> {
    val watched = libraryFlows(profileId).watched
    val feed = episodeFeed(profileId, Extras.LAST_VIDEOS_IDS, watched, key = FINISHED_FEED, parts = FINISHED_PARTS) { hasEpisodes(it.type) }
    val answered = feed.state.onStart { emit(EpisodeFeedState(emptyList(), asked = false, loading = true)) }
    return combine(answered, watched, foreground) { answers, items, shown -> Triple(answers.metas, items, shown) }
        .transformLatest { (metas, items, shown) ->
            while (true) {
                val now = clock.now()
                emit(of(items, metas, now))
                val next = nextRelease(metas, now)?.takeIf { shown } ?: break
                delayWhileLeft { next - clock.now() }
            }
        }
        .distinctUntilChanged()
}

/** The key of the feed of the profile's watched series' last videos ([AppGraph.episodeFeed]). */
private const val FINISHED_FEED = "finished"

/** That feed's requests at most: with the usual 100 series in each, 5,000 of them. */
private const val FINISHED_PARTS = 50
