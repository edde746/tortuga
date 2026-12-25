package com.edde746.tortuga.presentation.calendar

import com.edde746.tortuga.app.AppGraph
import com.edde746.tortuga.app.addonRegistry
import com.edde746.tortuga.data.library.AskedMetas
import com.edde746.tortuga.data.library.LibraryItem
import com.edde746.tortuga.model.Extras
import com.edde746.tortuga.model.MetaItem
import com.edde746.tortuga.net.asTimeSource
import com.edde746.tortuga.net.delayWhileLeft
import com.edde746.tortuga.presentation.board.answersMayDiffer
import com.edde746.tortuga.presentation.board.installedAddonsFlow
import com.edde746.tortuga.presentation.library.libraryFlows
import com.edde746.tortuga.trackers.firstMeta
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.time.Instant

fun AppGraph.calendarStore(profileId: String, host: CalendarHost): CalendarStore = CalendarStore(
    episodeFeed(profileId, Extras.CALENDAR_VIDEOS_IDS) { it.onCalendar }, libraryFlows(profileId).library, host, clock, scope,
    kidsGate(profileId), data.settings.observe(profileId), foreground,
)

/**
 * The count of new episodes of each library series that has any ([newEpisodeCounts]), by id: the badge on its card;
 * none until the addons answer. Collecting it asks the addons for the series' last videos ([EpisodeFeed]). An episode
 * they list ahead of its release counts from its release on ([nextNewEpisode]), with nothing else changing.
 */
internal fun AppGraph.newEpisodeCounts(profileId: String): Flow<Map<String, Int>> =
    newEpisodes(profileId) { items, metas, now -> newEpisodeCounts(items, metas, now) }.onStart { emit(emptyMap()) }.distinctUntilChanged()

/**
 * The library series that new episodes bring back to Continue Watching, on their Up next ([newEpisodesUpNext]); none
 * until the addons answer. Collecting it asks what [newEpisodeCounts] asks, and a series comes back as its episode's
 * release passes, as the badge counts it. A series the last videos have [leftBehind] is asked for whole, one at a time,
 * and comes back once that answers ([AppGraph.wholeTitles]); one that didn't, again as it may ([answersMayDiffer]).
 * It can be collected off the main thread: what it takes from the graph, it takes as it is made.
 */
internal fun AppGraph.newEpisodesUpNext(profileId: String): Flow<List<LibraryItem>> {
    class Answered(val items: List<LibraryItem>, val metas: List<MetaItem>, val now: Instant)
    val registry = addonRegistry(profileId)
    val asked = wholeTitles.getOrPut(profileId) {
        AskedMetas({ clock.now().toEpochMilliseconds() }) { type, id -> firstMeta(registry, type, id) }
    }
    val answersMayDiffer = answersMayDiffer(profileId)
    val newEpisodes = newEpisodes(profileId, ::Answered)
    return channelFlow {
        val answered = MutableStateFlow<Answered?>(null)
        val whole = MutableStateFlow(emptyMap<String, MetaItem>())
        launch {
            combine(answered.filterNotNull(), answersMayDiffer, ::Pair).collect { (last, answers) ->
                asked.answersAsOf(answers)
                for ((item, meta) in leftBehind(last.items, last.metas, last.now)) {
                    // A title kept from before serves until an episode it doesn't list comes out.
                    val newest = meta.videos.filter { it.released != null && it.released <= last.now }.maxBy { it.released ?: Instant.DISTANT_PAST }.id
                    val title = asked.meta(item.type, item.id, state = newest) { it.video(newest) != null } ?: continue
                    whole.update { if (it[item.id] === title) it else it + (item.id to title) }
                }
            }
        }
        combine(newEpisodes.onEach { answered.value = it }, whole) { last, titles ->
            newEpisodesUpNext(last.items, last.metas, last.now, titles)
        }.onStart { emit(emptyList()) }.distinctUntilChanged().collect(::send)
    }
}

/**
 * [of] the profile's library, the addons' last videos of its series ([EpisodeFeed]) and the time: again as either
 * changes, as the app returns to the foreground, and while it is there when an episode they list ahead of its release
 * comes out ([nextNewEpisode]).
 */
@OptIn(ExperimentalCoroutinesApi::class)
private fun <T> AppGraph.newEpisodes(profileId: String, of: (List<LibraryItem>, List<MetaItem>, Instant) -> T): Flow<T> {
    val library = libraryFlows(profileId).library
    val feed = episodeFeed(profileId, Extras.LAST_VIDEOS_IDS) { it.followsNewEpisodes }
    return combine(feed.state, library, foreground) { answers, items, shown -> Triple(answers.metas, items, shown) }
        .transformLatest { (metas, items, shown) ->
            while (true) {
                val now = clock.now()
                emit(of(items, metas, now))
                val next = nextNewEpisode(items, metas, now)?.takeIf { shown } ?: break
                delayWhileLeft { next - clock.now() }
            }
        }
}

/**
 * The profile's [EpisodeFeed] of [extraName] for the items of [library] (its library unless given) that it [follows],
 * in up to [parts] requests a catalog, one per [key] and profile: a feed of other items or rules takes a key of its own.
 */
internal fun AppGraph.episodeFeed(
    profileId: String,
    extraName: String,
    library: Flow<List<LibraryItem>> = libraryFlows(profileId).library,
    key: String = extraName,
    parts: Int = 1,
    follows: (LibraryItem) -> Boolean,
): EpisodeFeed =
    episodeFeeds.getOrPut(profileId to key) {
        EpisodeFeed(
            extraName, follows, library, installedAddonsFlow(profileId), foreground, aggregator, scope, clock.asTimeSource(),
            network.map { it.online }.distinctUntilChanged(), parts,
        )
    }
