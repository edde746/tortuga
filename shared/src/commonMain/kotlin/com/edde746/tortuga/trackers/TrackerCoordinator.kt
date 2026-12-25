package com.edde746.tortuga.trackers

import com.edde746.tortuga.data.settings.SettingsRepository
import com.edde746.tortuga.data.tracker.QueuedRating
import com.edde746.tortuga.data.tracker.QueuedTrackerContent
import com.edde746.tortuga.data.tracker.QueuedTrackerWrite
import com.edde746.tortuga.data.tracker.QueuedWatchlist
import com.edde746.tortuga.data.tracker.TrackerWriteQueue
import com.edde746.tortuga.log.Log
import com.edde746.tortuga.model.MetaItem
import com.edde746.tortuga.model.SeriesInfo
import com.edde746.tortuga.model.StremioId
import com.edde746.tortuga.model.Video
import com.edde746.tortuga.model.videoIsTitle
import com.edde746.tortuga.playback.session.PlaybackObserver
import com.edde746.tortuga.playback.session.PlaybackPosition
import com.edde746.tortuga.playback.session.PlaybackSession
import com.edde746.tortuga.playback.session.countsAsWatched
import com.edde746.tortuga.trackers.catalog.WatchlistMembership
import com.edde746.tortuga.trackers.ids.TraktEpisodes
import dev.edde746.trackers.AnimeIds
import dev.edde746.trackers.EpisodeHistory
import dev.edde746.trackers.ExternalIds
import dev.edde746.trackers.HistoryItem
import dev.edde746.trackers.Rating
import dev.edde746.trackers.RatingKind
import dev.edde746.trackers.RatingTarget
import dev.edde746.trackers.RealtimeScrobble
import dev.edde746.trackers.ScrobblePolicy
import dev.edde746.trackers.ScrobbleState
import dev.edde746.trackers.SeriesProgress
import dev.edde746.trackers.SendResult
import dev.edde746.trackers.ServiceChannel
import dev.edde746.trackers.Tracker
import dev.edde746.trackers.TrackerContext
import dev.edde746.trackers.TrackerException
import dev.edde746.trackers.TrackerMediaKind
import dev.edde746.trackers.TrackerService
import dev.edde746.trackers.catalog.WatchlistOutcome
import dev.edde746.trackers.catalog.WatchlistTarget
import dev.edde746.trackers.isTransientTrackerFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.runningFold
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs
import kotlin.time.Clock
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource

/**
 * The only place tracker writes leave the app, for one profile. Every connected, enabled tracker whose content filter
 * takes the item gets each write, in parallel across services and in order within one ([ServiceChannel]).
 *
 * - **Playback** ([follow] a [PlaybackSession]): start, pause, resume, a seek (a position jump of more than 5 s) and
 *   stop reach the [RealtimeScrobble] trackers (Trakt, Simkl, MDBList) as live reports, within each service's
 *   [ScrobblePolicy] (Trakt: nothing before 1 %, a re-start at most every 30 s, a seek checkpoint every 5 s) and a 1 s
 *   debounce of duplicate states. Once the video counts as watched (`PlaybackRules.countsAsWatched`: the profile's
 *   `WatchedThresholdPercent` by position, or the credits' start) the other trackers mark it watched, once per
 *   playback, or at stop if it got there between two reports.
 * - **One watch, one write per service:** a realtime tracker whose playback report started owns the watch; its stop
 *   and [RealtimeScrobble.reconcileWatchedAfterStop] record it, and the threshold mark leaves it out. Every report
 *   carries the profile's threshold: Simkl and MDBList record a stop from there on, Trakt always from 80 %. A pause or stop
 *   of a session whose start never landed isn't sent (it would only invent one); if its start or its stop didn't
 *   land, the watch falls back to a history write. From the moment the video counts until the service has it, the watch
 *   also waits in the [TrackerWriteQueue], so it isn't lost with a process that dies before the stop. A playback
 *   resumed past where the video counted, of a video the library had as watched before it, is the end of a watch the
 *   services have: no [EpisodeHistory] tracker hears of it, as each would file a rewatch.
 * - **Manual marks** from Detail and Library ([marks]) go out one at a time, in the order they were made, to
 *   [Tracker.markWatched]/[Tracker.markUnwatched]: a movie or episode to every tracker (an unwatched episode only to
 *   [EpisodeHistory] ones, since a series counter can't lose one episode); a season or show to [EpisodeHistory]
 *   trackers as [EpisodeHistory.writeHistory] batches of [HISTORY_BATCH] episodes, one request each (marked watched,
 *   only those that weren't: each would count another play), and one entry update per series to [SeriesProgress] ones.
 *   Unmarked, that entry goes back to before the first of its episodes the mark covers (a whole show: to its start),
 *   and a season whose episodes can't all be numbered on the entry leaves it as it is: an entry can span several
 *   seasons, and a counter set blind would take theirs too.
 * - **Ratings** from Detail ([userScores], [rate]): the user gives one score, 1–10, and every [Rating] tracker that
 *   takes the title gets it (a movie or a show; an anime list only for a title with anime ids), in its service's
 *   channel like a mark. Reads ask the trackers in parallel, each answering for itself; a rating still queued for one
 *   shows in place of its answer.
 * - **Watchlists** from Detail and the cards' menus ([watchlist], [setWatchlisted]): the user puts a title on, or
 *   takes it off, one tracker's list at a time (Trakt's and MDBList's watchlist, Simkl's plan-to-watch, MyAnimeList's
 *   and AniList's planning, the anime lists only for anime), in its service's channel like a mark. Whether a title is
 *   on a list is never asked of the service: it is what the list's pages the Board and Discover read say, and the
 *   user's writes ([com.edde746.tortuga.trackers.catalog.WatchlistMembership]); a write on its way or queued shows
 *   what it writes, and one that fails for good goes back.
 * - **Retries:** a failed watched/unwatched write, rating or watchlist write goes to the persisted [TrackerWriteQueue],
 *   coalesced per remote row, and is replayed by [replayQueuedWrites] (on start, on connect, on app resume and network
 *   restore), a history tracker's rows batched as a season mark's are. A replay failing transiently (rate limit, 5xx,
 *   network, no access token from the account server or the secret store) keeps its attempts and defers that service
 *   for the rest of the pass; one the service can't name the item for is dropped; any other failure counts one of its
 *   5 attempts, and after the fifth the write is kept as failed ([TrackerWriteQueue.recordFailure]), which Trackers
 *   settings shows. Live reports are never queued, only logged.
 * - **An anime episode's place** on Trakt and MDBList is read from Trakt's own list of the show ([TraktEpisodes]). While
 *   that can't be had, none of the episode goes to them, live reports included (a stop can record a watch): its mark is
 *   queued as [Unplaced], and the replay that gets the list places it before it is sent ([placeQueued]), after the
 *   writes that need no place.
 * - **Rate limits:** a rate-limited service gets no request until the wait it asked for ends
 *   ([TrackerException.RateLimited.retryAfterSeconds]), or for [RATE_LIMIT_HOLD] when it didn't say: its live
 *   reports are skipped, its watched writes queued and its replays wait.
 * - **Isolation:** the session only posts events here; tracker work runs in this coordinator's own scope and every
 *   failure is logged, so no tracker error reaches playback.
 *
 * Main-thread confined, like the stores. Built by [TrackerHub.coordinator].
 */
class TrackerCoordinator internal constructor(
    val profileId: String,
    private val accounts: TrackerAccounts,
    private val resolver: TrackerIdResolver,
    private val traktEpisodes: TraktEpisodes?,
    private val queue: TrackerWriteQueue,
    private val settings: SettingsRepository,
    private val loadMeta: suspend (type: String, id: String) -> MetaItem?,
    private val clock: Clock,
    private val timeSource: TimeSource.WithComparableMarks,
    parentScope: CoroutineScope,
) {
    private val scope = CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]))
    private val events = Channel<Event>(Channel.UNLIMITED)
    private val pendingMarks = Channel<WatchedMark>(Channel.UNLIMITED)
    private val loaded = CompletableDeferred<Unit>()
    private val boundFlow = MutableStateFlow<List<BoundTracker>>(emptyList())
    private val bound: List<BoundTracker> get() = boundFlow.value
    private val connectedFlow = MutableStateFlow<Set<TrackerService>?>(null)

    /** The services the profile has a tracker connected to: null until its connections are read, then as they change. */
    internal val connected: StateFlow<Set<TrackerService>?> = connectedFlow
    private val channels = mutableMapOf<TrackerService, ServiceChannel>()
    private var playback: Playback? = null

    /** The observer whose playback started last ([observer]); every other observer's events are dropped. */
    private var source: PlaybackObserver? = null
    private var replay: Job? = null
    private var replayAgain = false

    /** Per service, the wait its last rate limit asked for. */
    private val holds = mutableMapOf<TrackerService, Hold>()

    /**
     * Failed writes the queue couldn't store (its database failing: a full disk), oldest first, queued again at the
     * next replay ([restoreUnsaved]); [UNSAVED_LIMIT] at most.
     */
    private val unsaved = ArrayDeque<UnsavedWrite>()

    /** The queued watches that a playback still open, or closing, records itself ([owe]): no replay sends them. */
    private val owed = mutableSetOf<Pair<TrackerService, String>>()

    /** Held while a rating finds its trackers, so a later rating of the title reaches each channel after it. */
    private val ratingOrder = Mutex()

    /** Held while a watchlist write finds its tracker, so a later write of the title reaches the channel after it. */
    private val watchlistOrder = Mutex()

    /** Where each watchlist write that isn't through stands, by its queue key ([watchlistKey]); none: [WatchlistState.IDLE]. */
    private val watchlistSends = MutableStateFlow<Map<String, WatchlistState>>(emptyMap())

    /**
     * A new observer for one producer of playbacks (a [PlaybackSession], a player app's hand-off): the coordinator
     * follows one playback at a time, the one whose observer started last, and drops the events of every other
     * observer. A start closes the playback still open with a stop at its last position. Observers only post events,
     * so they can't fail or block playback.
     */
    internal fun observer(): PlaybackObserver = object : PlaybackObserver {
        override fun onVideoStarted(meta: MetaItem, videoId: String, at: PlaybackPosition, playing: Boolean, watched: Boolean) {
            events.trySend(Event.Started(this, meta, videoId, at, playing, watched))
        }

        override fun onPlayingChanged(playing: Boolean, at: PlaybackPosition) {
            events.trySend(Event.PlayingChanged(this, playing, at))
        }

        override fun onPosition(at: PlaybackPosition) {
            events.trySend(Event.Position(this, at))
        }

        override fun onVideoStopped(at: PlaybackPosition) {
            events.trySend(Event.Stopped(this, at))
        }
    }

    /** Where Detail and Library send the user's marks. */
    internal val marks: WatchedMarkListener = WatchedMarkListener { mark -> pendingMarks.trySend(mark) }

    init {
        scope.launch {
            accounts.bound(profileId).collect {
                val ended = bound.filter { b -> it.none { now -> now.tracker === b.tracker } }
                boundFlow.value = it
                // An ended sign-in's writes went with it: nothing of them shows on the account that comes next.
                if (ended.isNotEmpty()) watchlistSends.update { sends -> sends.filterKeys { key -> ended.none { b -> key.startsWith("${b.service.id}|") } } }
                connectedFlow.value = it.mapTo(HashSet()) { b -> b.service }
                loaded.complete(Unit)
            }
        }
        scope.launch {
            loaded.await()
            for (event in events) {
                try {
                    handle(event)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, e) { "playback event failed" }
                }
            }
        }
        scope.launch {
            loaded.await()
            // One at a time: a mark may wait for its meta or the mapping datasets before it reaches the services'
            // channels, and a later one (an undo) must not get there first.
            for (mark in pendingMarks) {
                try {
                    applyMark(mark)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, e) { "manual mark failed" }
                }
            }
        }
        // The profile is bound: replay what an earlier run left queued.
        replayQueuedWrites()
    }

    /** Scrobbles the videos [session] plays from now on. */
    fun follow(session: PlaybackSession) {
        session.observe(observer())
    }

    /**
     * Replays the profile's queued writes. Safe to call any time: a call while a replay runs makes it run once more;
     * rows of a service that isn't connected or enabled wait untouched.
     */
    fun replayQueuedWrites() {
        if (replay?.isActive == true) {
            replayAgain = true
            return
        }
        replay = scope.launch {
            loaded.await()
            do {
                replayAgain = false
                try {
                    // Per pass: a call during the last one (the network back, an app resume) may have changed what
                    // failed transiently there. A service that asked for quiet stays held ([held]).
                    replayOnce(mutableSetOf())
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, e) { "write queue replay failed" }
                }
            } while (replayAgain)
        }
    }

    /**
     * The app is quitting: ends the open playback with its stop (and the watch it recorded) and returns once every
     * service's channel has sent what it holds. Unbounded: [TrackerHub.settle] bounds it.
     */
    internal suspend fun settle() = settle(quitting = true)

    /**
     * The app left the screen, where the system may end it unasked: [settle], but only a playback that counts as watched
     * ends. Its stop is what records the watch, once, so what still plays of it afterwards (the credits) is reported no
     * more; one short of that keeps its session, paused, and goes on from there.
     */
    internal suspend fun settleAway() = settle(quitting = false)

    private suspend fun settle(quitting: Boolean) {
        val done = CompletableDeferred<Unit>()
        events.trySend(Event.Settle(done, quitting))
        done.await()
    }

    // Playback

    private sealed interface Event {
        /** The observer that sent it; `null` for one that isn't a playback's. */
        val source: PlaybackObserver?

        class Started(
            override val source: PlaybackObserver,
            val meta: MetaItem,
            val videoId: String,
            val at: PlaybackPosition,
            val playing: Boolean,
            val watched: Boolean,
        ) : Event
        class PlayingChanged(override val source: PlaybackObserver, val playing: Boolean, val at: PlaybackPosition) : Event
        class Position(override val source: PlaybackObserver, val at: PlaybackPosition) : Event
        class Stopped(override val source: PlaybackObserver, val at: PlaybackPosition) : Event

        /** [settle]'s ([quitting]) and [settleAway]'s: behind the playback events sent before it. */
        class Settle(val done: CompletableDeferred<Unit>, val quitting: Boolean) : Event {
            override val source: PlaybackObserver? get() = null
        }
    }

    private suspend fun handle(event: Event) {
        if (event is Event.Settle) {
            playback?.takeIf { event.quitting || it.crossed || it.reachedThreshold }?.let(::close)
            for (channel in channels.values.toList()) channel.settle()
            event.done.complete(Unit)
            return
        }
        if (event is Event.Started) {
            source = event.source
            playback?.let(::close)
            start(event.meta, event.videoId, event.at, event.playing, event.watched)
            return
        }
        if (event.source !== source) {
            Log.d(TAG) { "dropped ${event::class.simpleName} of a playback a newer one replaced" }
            return
        }
        when (event) {
            is Event.Started, is Event.Settle -> Unit
            is Event.PlayingChanged -> playback?.let { p ->
                p.move(event.at)
                if (p.playing) reportHeldStarts(p)
                p.playing = event.playing
                report(p, if (event.playing) ScrobbleState.START else ScrobbleState.PAUSE)
            }
            is Event.Position -> playback?.let { p -> moved(p, event.at) }
            is Event.Stopped -> playback?.let { p ->
                p.move(event.at)
                close(p)
            }
        }
    }

    /**
     * Opens the playback of [videoId], [watched] before it or not; its start is reported once it plays ([playing] now,
     * else its first resume).
     */
    private suspend fun start(meta: MetaItem, videoId: String, at: PlaybackPosition, playing: Boolean, watched: Boolean) {
        if (meta.preview.isLive || bound.none { it.switches.sending }) return
        val kind = when {
            videoIsTitle(meta.id, videoId) -> TrackerMediaKind.MOVIE
            meta.video(videoId)?.seriesInfo != null -> TrackerMediaKind.EPISODE
            videoId == meta.titleVideoId -> TrackerMediaKind.MOVIE
            // An episode its addon gives no number of its own, named by its IMDb episode.
            meta.video(videoId)?.imdb != null -> TrackerMediaKind.EPISODE
            else -> return
        }
        val threshold = settings.settings(profileId).watchedThresholdPercent
        val resumedPastWatch = watched && countsAsWatched(at.positionMillis, at.durationMillis, threshold, at.creditsStartMillis)
        val item = tracked(TrackerItem(meta.id, meta.type, videoId, meta), kind) ?: return
        // The playback belongs to the accounts connected when it began; a reconnect mid-playback doesn't inherit it.
        val targets = if (resumedPastWatch) emptyList() else bound.mapNotNull { b ->
            val realtime = b.tracker as? RealtimeScrobble ?: return@mapNotNull null
            if (b.takes(item.contentType)) PlaybackTarget(b.service, realtime) else null
        }
        val p = Playback(item, threshold, targets, resumedPastWatch, playing)
        p.move(at)
        playback = p
        if (playing) report(p, ScrobbleState.START)
    }

    private suspend fun moved(p: Playback, at: PlaybackPosition) {
        val jumped = abs(at.positionMillis - p.positionMillis) > SEEK_JUMP_MILLIS
        p.move(at)
        // A seek is a checkpoint, not a transition; services without one opt out through their policy.
        if (jumped) report(p, ScrobbleState.SEEK)
        if (p.playing) reportHeldStarts(p)
        if (!p.crossed && p.reachedThreshold) {
            p.crossed = true
            dispatch(nonOwners(p), p.item, watched = true)
            for (target in p.targets) if (target.sessionStarted) owe(target, p.item)
        }
    }

    /** Queues the watch [target] records at its stop, for the next run to send should this one end before that. */
    private suspend fun owe(target: PlaybackTarget, item: TrackedItem) {
        val b = current(target.tracker)?.takeIf { it.takes(item.contentType) } ?: return
        val key = coalesceKey(target.tracker, item) ?: return
        target.owedKey = key
        owed += target.service to key
        enqueue(target.tracker, b, key, queuedMark(item, target.service, watched = true), claim = null)
    }

    /** [target] has the watch, or takes none any more: the one [owe]d to it leaves the queue. */
    private suspend fun settled(target: PlaybackTarget, item: TrackedItem) {
        coalesceKey(target.tracker, item)?.let { invalidate(target.service, it, appliedProgress = null) }
        unplacedKey(target.service, item)?.let { invalidate(target.service, it, appliedProgress = null) }
    }

    /** Ends [p], the open playback, at its last position: its stop, and the watch it recorded. */
    private fun close(p: Playback) {
        playback = null
        // A player app may tell where it got to only as it ends.
        reportHeldStarts(p)
        val watched = p.crossed || p.reachedThreshold
        // Decided once, so the two ways of recording a watch stay exclusive.
        val owners = p.targets.filter { it.sessionStarted }
        if (!p.crossed && p.reachedThreshold) dispatch(nonOwners(p), p.item, watched = true)
        // Not floored: a session that started is closed even at 0 %, or the service shows it playing for its runtime.
        report(p, ScrobbleState.STOP)
        if (!watched) return
        val percent = p.percent
        for (owner in owners) {
            // Behind the stop in the service's channel, so it knows whether the stop landed.
            channel(owner.service).submitSend(null, owner.tracker.writeSpacing) {
                try {
                    val current = current(owner.tracker) ?: return@submitSend false
                    if (!current.takes(p.item.contentType)) {
                        settled(owner, p.item)
                        false
                    } else if (owner.stopConfirmed) {
                        reconcile(current, owner, p, percent)
                    } else {
                        // The stop never landed, or its session never started, so the service's own completion rule
                        // never ran: a history write instead.
                        applyWrite(owner.tracker, listOf(p.item), watched = true)
                    }
                } finally {
                    owner.owedKey?.let { owed -= owner.service to it }
                }
            }
        }
    }

    /**
     * Trackers that mark the watch of [p] themselves: everyone whose playback report didn't start, but no history when
     * the watch is one they have.
     */
    private fun nonOwners(p: Playback): List<BoundTracker> = bound.filter { b ->
        p.targets.none { it.sessionStarted && it.tracker === b.tracker } && !(p.resumedPastWatch && b.tracker is EpisodeHistory)
    }

    /** Reports the starts that came before their service takes one ([ScrobblePolicy.startPercent]), once [p] is that far. */
    private fun reportHeldStarts(p: Playback) {
        val held = p.targets.filter { it.startHeld }
        if (held.isNotEmpty()) report(p, ScrobbleState.START, held)
    }

    /** Queues [state] for those of the playback's [targets] that take it now. */
    private fun report(p: Playback, state: ScrobbleState, targets: List<PlaybackTarget> = p.targets) {
        val now = timeSource.markNow()
        val percent = p.percent
        for (target in targets) {
            // Still the same sign-in, and still enabled for this content: the user can change either mid-playback.
            val current = current(target.tracker) ?: continue
            if (!current.takes(p.item.contentType)) continue
            if (!target.accepts(state, now)) continue
            if (state == ScrobbleState.START && !target.sessionStarted) {
                // The watch went as a history write already: a session's stop would record a second one.
                if (p.crossed) continue
                target.startHeld = percent < target.tracker.scrobblePolicy.startPercent
                if (target.startHeld) continue
            }
            target.record(state, now)
            channel(target.service).submitSend(state, target.tracker.writeSpacing) {
                if (p.item.unplacedOn(target.service) != null) p.item = placed(p.item)
                // Its session never opens then, and its watch goes as a history write at stop.
                if (p.item.unplacedOn(target.service) != null) return@submitSend false
                if (current(target.tracker) == null || held(target.service)) return@submitSend false
                // A pause or stop of a session the service never took would only invent one; its watch goes as a
                // history write at stop.
                if (!target.sessionOpen && (state == ScrobbleState.PAUSE || state == ScrobbleState.STOP)) return@submitSend false
                try {
                    target.tracker.scrobble(p.item.on(target.service), state, percent, p.thresholdPercent)
                    when (state) {
                        ScrobbleState.START, ScrobbleState.SEEK -> target.sessionOpen = true
                        ScrobbleState.STOP -> target.stopConfirmed = true
                        ScrobbleState.PAUSE -> Unit
                    }
                    if (state == ScrobbleState.STOP && percent >= recordsStopFrom(target.service, p.thresholdPercent)) {
                        // At once, not behind the wait after this request: an app that quits in it would leave the watch
                        // queued, and the service would take it for a rewatch.
                        target.recorded = true
                        settled(target, p.item)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Live reports are never queued.
                    failed(target.service, "scrobble ${state.name.lowercase()}", e)
                }
                true
            }
        }
    }

    /**
     * The watch of a stop the service took; whether a request went out, as [ServiceChannel.submit] asks. Recorded, it
     * leaves the queue; one the service didn't take waits there.
     */
    private suspend fun reconcile(b: BoundTracker, target: PlaybackTarget, p: Playback, percent: Double): Boolean {
        val tracker = target.tracker
        val item = p.item
        if (held(b.service)) {
            if (!target.recorded) retryLater(tracker, b, listOf(item), watched = true)
            return false
        }
        try {
            tracker.reconcileWatchedAfterStop(item.on(b.service), percent, p.thresholdPercent)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failed(b.service, "watched after stop", e)
            retryLater(tracker, b, listOf(item), watched = true)
            return true
        }
        settled(target, item)
        return true
    }

    // Manual marks

    private suspend fun applyMark(mark: WatchedMark) {
        if (bound.none { it.switches.sending }) return
        when (mark) {
            is WatchedMark.Title -> {
                if (mark.type == "movie") {
                    title(mark.type, mark.metaId, mark.meta, TrackerMediaKind.MOVIE)?.let { dispatch(bound, it, mark.watched) }
                    return
                }
                // A library row carries no episodes: the addons have them.
                val own = mark.meta?.takeIf { it.videos.isNotEmpty() }
                val meta = own ?: loadMeta(mark.type, mark.metaId)
                if (meta == null || meta.videos.none { it.seriesInfo != null }) {
                    Log.i(TAG) { "no episodes known for ${mark.metaId}: not marked on trackers" }
                    return
                }
                container(meta, meta.videos, mark.watched, mark.changed.takeIf { own != null }, wholeTitle = true)
            }
            is WatchedMark.Season -> container(mark.meta, mark.meta.videosInSeason(mark.season), mark.watched, mark.changed, wholeTitle = false)
            is WatchedMark.Video -> {
                val kind = if (videoIsTitle(mark.meta.id, mark.videoId)) TrackerMediaKind.MOVIE else TrackerMediaKind.EPISODE
                single(TrackerItem(mark.meta.id, mark.meta.type, mark.videoId, mark.meta), kind, mark.watched)
            }
        }
    }

    private suspend fun single(item: TrackerItem, kind: TrackerMediaKind, watched: Boolean) {
        val tracked = tracked(item, kind) ?: return
        // A series counter can't lose one episode: only a season or show unmark sets it back.
        val trackers = if (watched || tracked.context.isMovie) bound else bound.filter { it.tracker is EpisodeHistory }
        dispatch(trackers, tracked, watched)
    }

    /**
     * A season or show: [HISTORY_BATCH] episodes a request for history trackers, one update per series entry for
     * progress ones. [changed]: the episodes whose mark the library changed, the only ones a history hears are watched
     * (null: not known, so all). [wholeTitle]: every episode of the title, so an unmark takes each entry back to its
     * start.
     */
    private suspend fun container(meta: MetaItem, videos: List<Video>, watched: Boolean, changed: List<String>?, wholeTitle: Boolean) {
        val now = clock.now()
        val episodes = videos.filter { video ->
            video.seriesInfo != null && (!watched || video.released.let { it == null || it <= now })
        }
        val items = mutableListOf<TrackedItem>()
        val entries = LinkedHashMap<String, SeriesGroup>()
        for (video in episodes) {
            val item = tracked(TrackerItem(meta.id, meta.type, video.id, meta), TrackerMediaKind.EPISODE) ?: continue
            items += item
            val key = seriesGroupKey(item) ?: continue
            entries.getOrPut(key) { SeriesGroup(item) }.add(item.context)
        }
        val plays = if (watched && changed != null) changed.toHashSet().let { new -> items.filter { it.context.videoId in new } } else items
        for (b in bound) {
            if (b.tracker !is EpisodeHistory) continue
            for (batch in plays.filter { b.takes(it.contentType) }.chunked(HISTORY_BATCH)) {
                channel(b.service).submitSend(null, b.tracker.writeSpacing) { applyWrite(b.tracker, batch, watched) }
            }
        }
        val progress = bound.filter { it.tracker is SeriesProgress }
        for (group in entries.values) {
            val item = if (watched) group.watchedItem() else group.unwatchedItem(wholeTitle)
            if (item == null) {
                Log.i(TAG) { "${meta.id}: an episode unmarked has no number on its list entry, the entry is left as it is" }
                continue
            }
            dispatch(progress, item, watched)
        }
    }

    /** The series entries [item] would touch, as one key, so one entry gets one write; `null` when none maps. */
    private fun seriesGroupKey(item: TrackedItem): String? = bound
        .filter { it.takes(item.contentType) }
        .mapNotNull { b -> (b.tracker as? SeriesProgress)?.seriesEntryId(item.context)?.let { "${b.service.id}=$it" } }
        .takeIf { it.isNotEmpty() }
        ?.joinToString("|")

    // Ratings

    /**
     * The user's own score of [meta] on each tracker that rates it ([raters]). They are listed at once as
     * [UserScoreState.READING] and asked in parallel, each answer replacing its line as it comes; one that can't name
     * the title ([TrackerException.Unsupported]) leaves the list, one that fails stays as [UserScoreState.UNREADABLE].
     * A rating still queued for a tracker shows instead of asking it ([UserScoreState.QUEUED]): it is the latest the
     * user gave; once it leaves the queue the tracker is read ([followingQueue]). Empty when no tracker rates the title.
     */
    fun userScores(meta: MetaItem): Flow<List<UserScore>> = flow {
        loaded.await()
        val rating = ratingOf(meta)
        val raters = rating?.let(::raters).orEmpty()
        if (rating == null || raters.isEmpty()) {
            emit(emptyList())
            return@flow
        }
        val queued = queue.pending(profileId).mapNotNull { row -> (row.content as? QueuedTrackerContent.Rate)?.let { (row.service to row.coalesceKey) to it } }.toMap()
        val first = raters.map { b ->
            queued[b.service to ratingKey(b.service, rating.target)]
                ?.let { UserScore(b.service, it.score, UserScoreState.QUEUED) }
                ?: UserScore(b.service, null, UserScoreState.READING)
        }
        val asked = raters.filterIndexed { i, _ -> first[i].state == UserScoreState.READING }
        emitAll(
            asked.map { b -> flow { emit(b.service to readScore(b, rating.target)) } }.merge()
                .runningFold(first) { lines, (service, answer) -> lines.mapNotNull { if (it.service == service) answer else it } }
                .followingQueue(meta),
        )
    }

    /**
     * Rates [meta] [score] (1–10), or with `null` removes the rating, on the trackers that rate it ([raters]): the
     * user gives one score and each of them gets it. The writes run in this coordinator whether or not anyone watches
     * them, each in its service's channel, after the profile's earlier writes there (an earlier rating's too); a
     * failure, or a service waiting out a rate limit, queues the write for a retry as a watched write is, replacing a
     * rating queued earlier for the title, which a write that goes through drops. The flow is every tracker's line,
     * [UserScoreState.SAVING] at first, then [UserScoreState.SAVED], [UserScoreState.QUEUED] or
     * [UserScoreState.FAILED] as its write ends, a queued one read from its tracker once it leaves the queue
     * ([followingQueue]); a tracker that can't name the title, or whose account signed out or stopped taking it
     * meanwhile, leaves the list. Empty, nothing written, when no tracker rates the title.
     */
    fun rate(meta: MetaItem, score: Int?): Flow<List<UserScore>> {
        require(score == null || score in 1..10) { "a score is 1-10, not $score" }
        val lines = MutableStateFlow<List<UserScore>?>(null)
        scope.launch {
            try {
                val sends: List<Pair<RatingSend, Deferred<Boolean>>> = ratingOrder.withLock {
                    loaded.await()
                    val rating = ratingOf(meta) ?: return@withLock emptyList()
                    raters(rating).map { b ->
                        val send = RatingSend(b.service)
                        send to channel(b.service).submitSend(null, b.tracker.writeSpacing) { applyRating(b.tracker as Rating, rating, score, send) }
                    }
                }
                lines.value = sends.map { (send, _) -> UserScore(send.service, score, UserScoreState.SAVING) }
                sends.map { (send, done) -> flow { done.await(); emit(send) } }.merge().collect { send ->
                    lines.value = lines.value.orEmpty().mapNotNull { line ->
                        if (line.service != send.service) line else send.state?.let { UserScore(line.service, score, it) }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, e) { "rating failed" }
                lines.value = lines.value.orEmpty().map { if (it.state == UserScoreState.SAVING) it.copy(state = UserScoreState.FAILED) else it }
            }
        }
        return lines.filterNotNull().transformWhile { current ->
            emit(current)
            current.any { it.state == UserScoreState.SAVING }
        }.followingQueue(meta)
    }

    /**
     * These lines as they come, then, while some are [UserScoreState.QUEUED], each such line read from its tracker
     * again once its rating has left the queue (a retry sent it, a newer rating replaced it, or it was dropped or given
     * up on): what the tracker holds then. Every change to the queue is when one may have left.
     */
    private fun Flow<List<UserScore>>.followingQueue(meta: MetaItem): Flow<List<UserScore>> = flow {
        var lines = emptyList<UserScore>()
        collect {
            lines = it
            emit(it)
        }
        if (lines.none { it.state == UserScoreState.QUEUED }) return@flow
        val target = ratingOf(meta)?.target ?: return@flow
        emitAll(
            queue.observeCounts(profileId).transformWhile {
                val pending = queue.pending(profileId).filter { it.content is QueuedTrackerContent.Rate }.mapTo(HashSet()) { it.service to it.coalesceKey }
                val left = lines.filter { it.state == UserScoreState.QUEUED && (it.service to ratingKey(it.service, target)) !in pending }
                if (left.isNotEmpty()) {
                    val answers = left.associate { line -> line.service to bound.firstOrNull { it.service == line.service }?.let { readScore(it, target) } }
                    lines = lines.mapNotNull { line -> if (line.service in answers) answers[line.service] else line }
                    emit(lines)
                }
                lines.any { it.state == UserScoreState.QUEUED }
            },
        )
    }

    /** What rating [meta] means: the movie or the show, its ids, and the content type that decides who takes it. */
    private suspend fun ratingOf(meta: MetaItem): QueuedRating? {
        val kind = when {
            meta.type == "movie" -> RatingKind.MOVIE
            meta.type == "series" || meta.videos.any { it.seriesInfo != null } -> RatingKind.SHOW
            // A channel or a TV stream: no service rates those.
            else -> return null
        }
        val item = TrackerItem(meta.id, meta.type, meta.id, meta)
        val tracked = tracked(item, if (kind == RatingKind.MOVIE) TrackerMediaKind.MOVIE else TrackerMediaKind.EPISODE) ?: return null
        return QueuedRating(RatingTarget(kind, tracked.context.ids, tracked.context.anime), tracked.contentType)
    }

    /**
     * The trackers that rate [rating]'s title: each connected, enabled [Rating] tracker whose content filter takes it,
     * an anime list only when the title has anime ids.
     */
    private fun raters(rating: QueuedRating): List<BoundTracker> = bound.filter { b ->
        b.tracker is Rating && b.takes(rating.contentType) && (!b.tracker.needsAnimeIds || rating.target.anime != null)
    }

    /** [b]'s score of [target]; `null` when it can't name the title. */
    private suspend fun readScore(b: BoundTracker, target: RatingTarget): UserScore? {
        if (held(b.service)) return UserScore(b.service, null, UserScoreState.UNREADABLE)
        return try {
            UserScore(b.service, (b.tracker as Rating).rating(target), UserScoreState.READ)
        } catch (e: CancellationException) {
            throw e
        } catch (e: TrackerException.Unsupported) {
            Log.d(TAG) { "${b.service.id}: ${e.message}" }
            null
        } catch (e: Exception) {
            failed(b.service, "rating read", e)
            UserScore(b.service, null, UserScoreState.UNREADABLE)
        }
    }

    /**
     * [send]'s write of [score] (`null`: the removal) to [tracker], run in its service's channel; whether a request went
     * out. Queued for a retry when it fails or the service asked to wait, and behind a mark of the same list entry that
     * waits: a score changes the entry, and the mark, older than that then, would change nothing.
     */
    private suspend fun applyRating(tracker: Rating, rating: QueuedRating, score: Int?, send: RatingSend): Boolean {
        val b = current(tracker)?.takeIf { it.takes(rating.contentType) }
        if (b == null) {
            send.state = null
            return false
        }
        val key = ratingKey(b.service, rating.target)
        if (held(b.service)) {
            Log.i(TAG) { "${b.service.id}: rating not sent, the service asked to wait" }
            send.state = retryRating(tracker, b, key, rating, score)
            return false
        }
        if (markWaits(tracker, rating.target)) {
            send.state = retryRating(tracker, b, key, rating, score)
            replayQueuedWrites()
            return false
        }
        try {
            if (score == null) tracker.clearRating(rating.target) else tracker.rate(rating.target, score)
        } catch (e: CancellationException) {
            throw e
        } catch (e: TrackerException.Unsupported) {
            Log.d(TAG) { "${b.service.id}: ${e.message}" }
            send.state = null
            return false
        } catch (e: Exception) {
            failed(b.service, "rating", e)
            send.state = retryRating(tracker, b, key, rating, score)
            return true
        }
        invalidate(b.service, key, appliedProgress = null)
        if (score == null) scoreCleared(b.service, rating.target)
        send.state = UserScoreState.SAVED
        return true
    }

    /** [target]'s score is gone from [service]: it is no longer why the title was kept on the list there. */
    private fun scoreCleared(service: TrackerService, target: RatingTarget) {
        val key = watchlistKey(service, WatchlistTarget(target.kind == RatingKind.MOVIE, target.ids, target.anime))
        watchlistSends.update { if (it[key] == WatchlistState.KEPT_SCORE) it - key else it }
    }

    /** Whether a mark of [target]'s entry on the list [tracker] keeps waits in the queue. */
    private suspend fun markWaits(tracker: Rating, target: RatingTarget): Boolean {
        if (tracker !is SeriesProgress) return false
        fun entry(anime: AnimeIds?) = tracker.seriesEntryId(TrackerContext(metaId = "", videoId = "", kind = TrackerMediaKind.MOVIE, anime = anime))
        val rated = entry(target.anime) ?: return false
        return queue.pending(profileId).any { row ->
            row.service == tracker.service && (row.content as? QueuedTrackerContent.Mark)?.let { entry(it.context.anime) } == rated
        }
    }

    /** Queues a rating that didn't go out; its line's state then, `null` when the account is gone. */
    private suspend fun retryRating(tracker: Rating, b: BoundTracker, key: String, rating: QueuedRating, score: Int?): UserScoreState? {
        return when {
            enqueue(tracker, b, key, QueuedTrackerContent.Rate(rating, score), claim = null) -> UserScoreState.QUEUED
            current(tracker) == null -> null
            else -> UserScoreState.FAILED
        }
    }

    // Watchlists

    /**
     * Each line of [type]/[id]'s Watchlist action, [meta] its title where the caller has it (else it is loaded when the
     * id alone doesn't name the title): one per tracker with a watchlist that takes the title ([listers]), in the
     * services' order, saying whether the title is on that list as far as the app knows and where the user's last
     * change there stands. A write an earlier run left queued shows as queued. It follows the connections, the list
     * pages read and the writes. Empty when no tracker takes the title.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun watchlist(type: String, id: String, meta: MetaItem? = null): Flow<List<WatchlistLine>> = flow {
        loaded.await()
        val title = watchlistTitle(type, id, meta)
        if (title == null) {
            emit(emptyList())
            return@flow
        }
        for (row in queue.pending(profileId)) {
            val write = row.content as? QueuedTrackerContent.Watchlist ?: continue
            if (row.coalesceKey != watchlistKey(row.service, title.target)) continue
            val list = bound.firstOrNull { it.service == row.service }?.watchlist ?: continue
            if (row.coalesceKey in watchlistSends.value) continue
            list.membership.wrote(title.factKeys, write.listed, pending = true)
            watchlistSends.update { it + (row.coalesceKey to WatchlistState.QUEUED) }
        }
        emitAll(
            boundFlow.flatMapLatest { all ->
                val listers = listers(all, title)
                combine(listers.map { (_, list) -> list.membership.changes } + watchlistSends) { _ ->
                    listers.map { (b, list) ->
                        val state = watchlistSends.value[watchlistKey(b.service, title.target)] ?: WatchlistState.IDLE
                        val listed = list.membership.listed(title.keys)
                        // Why the title is where it is, until the list, read again since, has it elsewhere.
                        val outdated = when (state) {
                            WatchlistState.NOT_ADDED, WatchlistState.FULL -> listed == true
                            WatchlistState.KEPT_PROGRESS, WatchlistState.KEPT_SCORE -> listed == false
                            else -> false
                        }
                        WatchlistLine(b.service, listed, if (outdated) WatchlistState.IDLE else state)
                    }
                }
            }.distinctUntilChanged(),
        )
    }

    /**
     * Puts [type]/[id] on [service]'s list ([listed]) or takes it off, [meta] as [watchlist]'s. The write runs in this
     * coordinator, in the service's channel after the profile's earlier writes there, whether or not anyone waits for
     * it; until it is through, the title's line shows what it writes. A failure, or the service waiting out a rate
     * limit, queues it for a retry as a watched write is; a write that can't be queued, or whose retries are given up
     * on, goes back, and so does an add to a list that is full. Answers what the write came to: [WatchlistState.IDLE]
     * through, [WatchlistState.QUEUED], [WatchlistState.FULL], one of the service's reasons to leave the title's entry as
     * it is ([watchlistAnswered]) or [WatchlistState.FAILED], also when no ids the tracker knows the title by were found;
     * `null` when its account signed out meanwhile, or its switches leave out what the title turned out to be (a card's
     * menu goes by the id alone, which doesn't say that a show is anime).
     */
    fun setWatchlisted(type: String, id: String, meta: MetaItem?, service: TrackerService, listed: Boolean): Deferred<WatchlistState?> {
        val done = CompletableDeferred<WatchlistState?>()
        scope.launch {
            try {
                val sent = watchlistOrder.withLock {
                    loaded.await()
                    val title = watchlistTitle(type, id, meta)
                    val lister = title?.let { listers(bound, it) }?.firstOrNull { it.first.service == service }
                    if (lister == null) {
                        val b = bound.firstOrNull { it.service == service }
                        if (b != null && (title == null || b.takes(title.contentType))) done.complete(WatchlistState.FAILED)
                        return@withLock null
                    }
                    val (b, list) = lister
                    val key = watchlistKey(service, title.target)
                    list.membership.wrote(title.factKeys, listed, pending = true)
                    watchlistSends.update { it + (key to WatchlistState.SAVING) }
                    val send = WatchlistSend()
                    channel(service).submitSend(null, b.tracker.writeSpacing) { applyWatchlist(b.tracker, list, title, key, listed, send) } to send
                }
                if (sent == null) return@launch
                sent.first.await()
                done.complete(sent.second.state)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, e) { "${service.id}: watchlist write failed" }
            } finally {
                done.complete(null)
            }
        }
        return done
    }

    /**
     * [send]'s write of [listed] for [title] to [list], run in its service's channel; whether a request went out. Queued
     * for a retry when it fails or the service asked to wait, and a removal behind a rating of the title that waits: a
     * service that keeps a title for its score would keep it for one the user has cleared.
     */
    private suspend fun applyWatchlist(tracker: Tracker, list: BoundWatchlist, title: WatchlistTitle, key: String, listed: Boolean, send: WatchlistSend): Boolean {
        val b = current(tracker)?.takeIf { it.takes(title.contentType) }
        if (b == null) {
            list.membership.forget(title.factKeys)
            watchlistSends.update { it - key }
            send.state = null
            return false
        }
        if (held(b.service)) {
            Log.i(TAG) { "${b.service.id}: watchlist write not sent, the service asked to wait" }
            send.state = retryWatchlist(b, list, title, key, listed)
            return false
        }
        if (!listed && ratingWaits(b.service, title.target)) {
            send.state = retryWatchlist(b, list, title, key, listed)
            replayQueuedWrites()
            return false
        }
        val outcome = try {
            if (listed) list.list.addToWatchlist(title.target) else list.list.removeFromWatchlist(title.target)
        } catch (e: CancellationException) {
            throw e
        } catch (e: TrackerException.Unsupported) {
            Log.d(TAG) { "${b.service.id}: ${e.message}" }
            send.state = watchlistFailed(tracker, list, title.factKeys, key)
            return false
        } catch (e: Exception) {
            failed(b.service, "watchlist write", e)
            send.state = if (listed && listFull(e)) {
                // It replaces what was queued for the title, as a queued write would.
                invalidate(b.service, key, appliedProgress = null)
                watchlistFailed(tracker, list, title.factKeys, key, WatchlistState.FULL)
            } else {
                retryWatchlist(b, list, title, key, listed)
            }
            return true
        }
        invalidate(b.service, key, appliedProgress = null)
        send.state = watchlistAnswered(list, title.factKeys, key, listed, outcome)
        return true
    }

    /** Whether a rating of [target], or its removal, waits in the queue for [service]. */
    private suspend fun ratingWaits(service: TrackerService, target: WatchlistTarget): Boolean {
        val key = ratingKey(service, RatingTarget(if (target.isMovie) RatingKind.MOVIE else RatingKind.SHOW, target.ids, target.anime))
        return queue.pending(profileId).any { it.service == service && it.coalesceKey == key }
    }

    /**
     * The service answered a watchlist write of [listed]: the title's line says where the title is now, and with the state
     * returned why, where its entry was left as it is.
     */
    private fun watchlistAnswered(list: BoundWatchlist, keys: Set<String>, key: String, listed: Boolean, outcome: WatchlistOutcome): WatchlistState {
        val state = when {
            outcome == WatchlistOutcome.DONE -> WatchlistState.IDLE
            listed -> WatchlistState.NOT_ADDED
            outcome == WatchlistOutcome.KEPT_SCORE -> WatchlistState.KEPT_SCORE
            else -> WatchlistState.KEPT_PROGRESS
        }
        val done = state == WatchlistState.IDLE
        list.membership.wrote(keys, if (done) listed else !listed, pending = false)
        watchlistSends.update { if (done) it - key else it + (key to state) }
        return state
    }

    /** Queues a watchlist write that didn't go out; what it came to, `null` when the account is gone. */
    private suspend fun retryWatchlist(b: BoundTracker, list: BoundWatchlist, title: WatchlistTitle, key: String, listed: Boolean): WatchlistState? {
        val content = QueuedTrackerContent.Watchlist(QueuedWatchlist(title.target, title.contentType), listed)
        return when {
            enqueue(b.tracker, b, key, content, claim = null) -> {
                watchlistSends.update { it + (key to WatchlistState.QUEUED) }
                WatchlistState.QUEUED
            }
            else -> watchlistFailed(b.tracker, list, title.factKeys, key)
        }
    }

    /**
     * A watchlist write that won't go through: the title's line goes back to what the app knew before it, and says so
     * with [state], unless [tracker]'s account is gone (`null`).
     */
    private fun watchlistFailed(
        tracker: Tracker,
        list: BoundWatchlist,
        keys: Set<String>,
        key: String,
        state: WatchlistState = WatchlistState.FAILED,
    ): WatchlistState? {
        list.membership.forget(keys)
        val connected = current(tracker) != null
        watchlistSends.update { if (connected) it + (key to state) else it - key }
        return state.takeIf { connected }
    }

    /** Whether [e] is Trakt's answer that the account's list holds all it may (docs.trakt.tv: HTTP 420). */
    private fun listFull(e: Exception): Boolean = e is TrackerException.Api && e.service == TrackerService.TRAKT && e.status == 420

    /**
     * Replays a queued watchlist write. Through, the title's line says what it came to ([watchlistAnswered]); dropped or
     * given up on, the line goes back, unless a newer write of the title is on its way.
     */
    private suspend fun replayWatchlist(
        tracker: Tracker,
        list: BoundWatchlist,
        row: QueuedTrackerWrite,
        write: QueuedTrackerContent.Watchlist,
        deferred: MutableSet<TrackerService>,
    ): Boolean {
        if (!replaying(tracker, deferred) || !queue.isQueued(row.id)) return false
        val target = write.watchlist.target
        var outcome: WatchlistOutcome? = null
        var full = false
        val asked = replay(tracker, listOf(row), deferred) {
            try {
                outcome = if (write.listed) list.list.addToWatchlist(target) else list.list.removeFromWatchlist(target)
            } catch (e: TrackerException.Api) {
                if (!write.listed || !listFull(e)) throw e
                // An answer that stands until the user makes room: no retry.
                full = true
            }
        }
        val keys = WatchlistMembership.titleKeys(target)
        val answered = outcome
        when {
            answered != null -> watchlistAnswered(list, keys, row.coalesceKey, write.listed, answered)
            !queue.isQueued(row.id) && watchlistSends.value[row.coalesceKey] != WatchlistState.SAVING ->
                watchlistFailed(tracker, list, keys, row.coalesceKey, if (full) WatchlistState.FULL else WatchlistState.FAILED)
        }
        return asked
    }

    /** What a Watchlist action is about: the movie or the show, its ids, its content type, and the keys it goes by. */
    private suspend fun watchlistTitle(type: String, id: String, meta: MetaItem?): WatchlistTitle? {
        val movie = when {
            type == "movie" -> true
            type == "series" || meta?.videos?.any { it.seriesInfo != null } == true -> false
            // A channel or a TV stream: no list takes those.
            else -> return null
        }
        val kind = if (movie) TrackerMediaKind.MOVIE else TrackerMediaKind.EPISODE
        val tracked = title(type, id, meta, kind) ?: return null
        val target = WatchlistTarget(movie, tracked.context.ids, tracked.context.anime)
        val factKeys = WatchlistMembership.titleKeys(target)
        return WatchlistTitle(target, tracked.contentType, factKeys, factKeys + WatchlistMembership.titleKey(type, id))
    }

    /**
     * The trackers whose watchlist takes [title], in the services' order: connected, enabled, the content filter letting
     * it through, an anime list only for a title with anime ids.
     */
    private fun listers(all: List<BoundTracker>, title: WatchlistTitle): List<Pair<BoundTracker, BoundWatchlist>> =
        all.sortedBy { TrackerService.entries.indexOf(it.service) }.mapNotNull { b ->
            val list = b.watchlist ?: return@mapNotNull null
            if (!b.takes(title.contentType) || b.tracker.needsAnimeIds && title.target.anime == null) null else b to list
        }

    /**
     * The cards' menus' view of the watchlists: each connected tracker's that has one, with what is known of it, in the
     * services' order; again whenever a connection or what is known changes.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    internal fun watchlists(): Flow<List<BoundTracker>> = flow {
        loaded.await()
        emitAll(
            boundFlow.flatMapLatest { all ->
                val listing = all.filter { it.watchlist != null }.sortedBy { TrackerService.entries.indexOf(it.service) }
                if (listing.isEmpty()) flowOf(listing) else combine(listing.map { checkNotNull(it.watchlist).membership.changes }) { listing.toList() }
            },
        )
    }

    /** A title a Watchlist action is about; [factKeys] name it from its ids, [keys] from its Stremio id too. */
    private class WatchlistTitle(val target: WatchlistTarget, val contentType: TrackerContentType, val factKeys: Set<String>, val keys: Set<String>)

    /** One watchlist write: what it came to; until it ran, failed. */
    private class WatchlistSend {
        var state: WatchlistState? = WatchlistState.FAILED
    }

    // Writes

    /** [item]'s watched/unwatched write for [service], as the queue keeps it. */
    private fun queuedMark(item: TrackedItem, service: TrackerService, watched: Boolean) =
        QueuedTrackerContent.Mark(item.on(service), watched, item.contentType, item.unplacedOn(service))

    /** Queues a watched/unwatched write of [item] on each of [trackers] that takes it. */
    private fun dispatch(trackers: List<BoundTracker>, item: TrackedItem, watched: Boolean) {
        for (b in trackers) {
            if (!b.takes(item.contentType)) continue
            channel(b.service).submitSend(null, b.tracker.writeSpacing) { applyWrite(b.tracker, listOf(item), watched) }
        }
    }

    /**
     * One watched/unwatched write of [items], run in its service's channel: several only for a history tracker,
     * as one request. A success drops queued writes it covers, except those of items the service answered it doesn't
     * know; a failure, or a service waiting out a rate limit, queues them for a retry, unless the account was signed
     * out or reconnected meanwhile. A write to an entry whose set-back still waits is queued too: progress written first
     * would change nothing on an entry that is further along, and another set-back may take the entry less far back.
     * So are items whose place on the service can't be had yet.
     */
    private suspend fun applyWrite(tracker: Tracker, items: List<TrackedItem>, watched: Boolean): Boolean {
        val known = items.map { if (it.unplacedOn(tracker.service) != null) placed(it) else it }
        val b = current(tracker) ?: return false
        val (waiting, taken) = known.filter { b.takes(it.contentType) }.partition { it.unplacedOn(b.service) != null }
        if (waiting.isNotEmpty()) retryLater(tracker, b, waiting, watched)
        if (taken.isEmpty()) return false
        val what = if (watched) "mark watched" else "mark unwatched"
        if (held(b.service)) {
            Log.i(TAG) { "${b.service.id}: $what not sent, the service asked to wait" }
            retryLater(tracker, b, taken, watched)
            return false
        }
        if (taken.any { setBackWaits(tracker, it.context) }) {
            retryLater(tracker, b, taken, watched)
            replayQueuedWrites()
            return false
        }
        val rejected = try {
            write(tracker, taken.map { HistoryItem(it.on(b.service)) }, watched).mapTo(HashSet()) { it.context }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failed(b.service, what, e)
            retryLater(tracker, b, taken, watched)
            return true
        }
        if (rejected.isNotEmpty()) Log.w(TAG) { "${b.service.id}: $what of ${rejected.size} item(s) not applied, the service doesn't know them" }
        for (item in taken) {
            val context = item.on(b.service)
            if (context in rejected) continue
            val key = coalesceKey(tracker, context) ?: continue
            invalidate(b.service, key, if (watched) progressClaim(tracker, context) else null)
            unplacedKey(b.service, item)?.let { invalidate(b.service, it, appliedProgress = null) }
        }
        return true
    }

    /**
     * [items] to [tracker], a replay's with when each was marked: several only to a history tracker, which takes them in
     * one request. Returns the items the service answered it doesn't know.
     */
    private suspend fun write(tracker: Tracker, items: List<HistoryItem>, watched: Boolean): List<HistoryItem> {
        when {
            tracker is EpisodeHistory -> return tracker.writeHistory(items, watched)
            watched -> tracker.markWatched(items.single().context, items.single().watchedAt)
            else -> tracker.markUnwatched(items.single().context, items.single().watchedAt)
        }
        return emptyList()
    }

    /** Whether a set-back of [context]'s entry on [tracker] waits, in the queue or in memory for it. */
    private suspend fun setBackWaits(tracker: Tracker, context: TrackerContext): Boolean {
        if (tracker !is SeriesProgress) return false
        val key = coalesceKey(tracker, context) ?: return false
        return unsaved.any { it.service == tracker.service && it.key == key && it.isSetBack } || queue.setBackWaits(profileId, tracker.service, key)
    }

    /** Queues the writes of [items] that name a remote row for a retry under the sign-in [b]. */
    private suspend fun retryLater(tracker: Tracker, b: BoundTracker, items: List<TrackedItem>, watched: Boolean) {
        for (item in items) {
            val key = coalesceKey(tracker, item) ?: continue
            unplacedKey(b.service, item)?.takeIf { it != key }?.let { invalidate(b.service, it, appliedProgress = null) }
            enqueue(tracker, b, key, queuedMark(item, b.service, watched), if (watched) progressClaim(tracker, item.on(b.service)) else null)
        }
    }

    /**
     * Queues a write of [content] that isn't through under the sign-in [b] it was made through, and returns whether it
     * was. Dropped when that sign-in ended meanwhile: its queue went with it, and the row would otherwise replay through
     * the account that replaced it. One the queue can't store waits in memory for the next replay; it supersedes the
     * writes for [key] waiting there, as it does the queue's.
     */
    private suspend fun enqueue(tracker: Tracker, b: BoundTracker, key: String, content: QueuedTrackerContent, claim: Long?): Boolean {
        if (current(tracker) == null) {
            Log.i(TAG) { "${b.service.id}: failed write dropped, its account signed out meanwhile" }
            return false
        }
        val write = UnsavedWrite(b.service, b.account.connectedAt, key, content, claim, clock.now().toEpochMilliseconds())
        forgetUnsaved(b.service, key, claim, keepSetBacks = tracker is SeriesProgress && write.isSetBack)
        val queued = try {
            // Older ones first: the queue holds a claim behind the set-back made before it.
            restoreUnsaved()
            store(write)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, e) { "${b.service.id}: write not queued, kept in memory until the queue takes it" }
            unsaved.addLast(write)
            if (unsaved.size > UNSAVED_LIMIT) {
                val lost = unsaved.removeFirst()
                Log.e(TAG) { "${lost.service.id}: a failed write was lost: $UNSAVED_LIMIT newer ones wait for the queue to take them" }
            }
            return true
        }
        Log.i(TAG) { if (queued) "${b.service.id}: write queued for retry" else "${b.service.id}: write dropped (signed out, or a higher claim waits)" }
        return queued
    }

    /** Queues [write]; whether it was ([TrackerWriteQueue.enqueue]: not when its sign-in ended or a higher claim waits). */
    private suspend fun store(write: UnsavedWrite): Boolean =
        queue.enqueue(profileId, write.service, write.connectedAt, write.key, write.content, write.claim, write.watchedAt)

    /** Queues the writes the queue couldn't store before, oldest first; what it still can't waits for the next replay. */
    private suspend fun restoreUnsaved() {
        while (true) {
            val write = unsaved.removeFirstOrNull() ?: return
            try {
                store(write)
            } catch (e: CancellationException) {
                unsaved.addFirst(write)
                throw e
            } catch (e: Exception) {
                unsaved.addFirst(write)
                Log.e(TAG, e) { "${unsaved.size} failed write(s) still not queued" }
                return
            }
        }
    }

    /**
     * Drops the writes for [key] waiting in memory that a newer one covers: all of them when its [claim] is `null`,
     * otherwise claims up to it and writes that claim nothing but a set-back (the queue's rule,
     * [TrackerWriteQueue.invalidate]). [keepSetBacks]: the newer one is a set-back itself, which an earlier one may take
     * further back; the queue weighs them.
     */
    private fun forgetUnsaved(service: TrackerService, key: String, claim: Long?, keepSetBacks: Boolean = false) {
        unsaved.removeAll {
            it.service == service && it.key == key && when {
                claim == null -> !(keepSetBacks && it.isSetBack)
                it.claim == null -> !it.isSetBack
                else -> it.claim <= claim
            }
        }
    }

    /** Drops the queued writes for [key] that a write which went through covers ([TrackerWriteQueue.invalidate]). */
    private suspend fun invalidate(service: TrackerService, key: String, appliedProgress: Long?) {
        forgetUnsaved(service, key, appliedProgress)
        try {
            queue.invalidate(profileId, service, key, appliedProgress)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The write landed; a failed cleanup must not look like a failed write.
            Log.w(TAG, e) { "${service.id}: write queue cleanup failed" }
        }
    }

    private suspend fun replayOnce(deferred: MutableSet<TrackerService>) {
        restoreUnsaved()
        val rows = queue.pending(profileId)
        val unplaced = unplacedMarks(rows)
        if (unplaced.isEmpty()) return sendQueued(rows, deferred)
        // Placing waits for the addons, so what doesn't need it goes out first. A show's marks stay together: one may be
        // older than an unplaced one of the same episode, which then replaces it.
        val shows = unplaced.mapTo(HashSet()) { it.row.service to it.mark.context.ids.imdb }
        val (later, now) = rows.partition { row -> row.content is QueuedTrackerContent.Mark && (row.service to row.content.context.ids.imdb) in shows }
        sendQueued(now, deferred)
        placeQueued(unplaced)
        val ids = later.mapTo(HashSet()) { it.id }
        sendQueued(queue.pending(profileId).filter { it.id in ids }, deferred)
    }

    /**
     * Sends [rows], each through its service's channel, and returns once all of them had their turn. An anime list's
     * marks go first: a rating changes the entry, and a mark older than that change may no longer count. Ratings and
     * watchlist writes keep their order: a title whose score was cleared, then taken off the list, stays on it while it
     * has the score.
     */
    private suspend fun sendQueued(rows: List<QueuedTrackerWrite>, deferred: MutableSet<TrackerService>) {
        val sends = mutableListOf<Deferred<Boolean>>()
        // A history tracker's rows go out together per direction, as a season mark's do; a series entry's one by one.
        val batches = LinkedHashMap<Pair<Tracker, Boolean>, MutableList<Replay>>()
        for (row in rows.sortedBy { it.content !is QueuedTrackerContent.Mark }) {
            val b = sendsNow(row) ?: continue
            when (val content = row.content) {
                is QueuedTrackerContent.Rate -> {
                    // A rating: one row, one request.
                    if (!stillTakes(b, row, content.rating.contentType)) continue
                    val tracker = b.tracker
                    if (tracker is Rating) {
                        sends += channel(b.service).submitSend(null, tracker.writeSpacing) { replayRating(tracker, row, content, deferred) }
                    } else {
                        queue.complete(row.id)
                    }
                }
                is QueuedTrackerContent.Mark -> {
                    if (!stillTakes(b, row, content.contentType) || content.unplaced != null) continue
                    if (b.tracker is EpisodeHistory) {
                        batches.getOrPut(b.tracker to content.watched) { mutableListOf() } += Replay(row, content)
                    } else {
                        sends += channel(b.service).submitSend(null, b.tracker.writeSpacing) { replayRows(b.tracker, listOf(Replay(row, content)), deferred) }
                    }
                }
                is QueuedTrackerContent.Watchlist -> {
                    val list = b.watchlist
                    if (list == null) {
                        queue.complete(row.id)
                        continue
                    }
                    if (!stillTakes(b, row, content.watchlist.contentType)) {
                        watchlistFailed(b.tracker, list, WatchlistMembership.titleKeys(content.watchlist.target), row.coalesceKey)
                        continue
                    }
                    sends += channel(b.service).submitSend(null, b.tracker.writeSpacing) { replayWatchlist(b.tracker, list, row, content, deferred) }
                }
            }
        }
        for ((key, replays) in batches) {
            val tracker = key.first
            for (batch in replays.chunked(HISTORY_BATCH)) {
                sends += channel(tracker.service).submitSend(null, tracker.writeSpacing) { replayRows(tracker, batch, deferred) }
            }
        }
        sends.awaitAll()
    }

    /** The connection a replay sends [row] through; `null` while it waits: none that sends, or its playback records it itself. */
    private fun sendsNow(row: QueuedTrackerWrite): BoundTracker? =
        bound.firstOrNull { it.service == row.service }?.takeIf { it.switches.sending && (row.service to row.coalesceKey) !in owed }

    /** The marks among [rows] queued without Trakt's list of their show ([Unplaced]) that their service would take now. */
    private fun unplacedMarks(rows: List<QueuedTrackerWrite>): List<Replay> {
        if (traktEpisodes == null) return emptyList()
        return rows.mapNotNull { row ->
            (row.content as? QueuedTrackerContent.Mark)
                ?.takeIf { it.unplaced != null && sendsNow(row)?.takes(it.contentType) == true }
                ?.let { Replay(row, it) }
        }
    }

    /**
     * Places [marks], queued [Unplaced], each by its title's details as the addons have them now. The titles are loaded
     * side by side: one addon that doesn't answer holds no other's. What still can't be had leaves its marks waiting.
     */
    private suspend fun placeQueued(marks: List<Replay>) {
        val lists = traktEpisodes ?: return
        lists.retry()
        // Trakt first, one show after the other: out of its reach, neither it nor an addon is asked for the rest.
        val titles = marks.groupBy { checkNotNull(it.mark.unplaced).type to it.mark.context.metaId }
            .filterValues { of -> of.any { lists.has(checkNotNull(it.mark.context.ids.imdb)) } }
        coroutineScope {
            for ((title, of) in titles) launch {
                val meta = loadMeta(title.first, title.second) ?: return@launch
                for ((row, mark) in of) {
                    val tracker = sendsNow(row)?.tracker ?: continue
                    val item = placed(TrackedItem(mark.context, mark.contentType, unplaced = mark.unplaced, meta = meta))
                    if (item.unplaced != null) continue
                    val key = coalesceKey(tracker, item) ?: continue
                    queue.place(profileId, row, key, queuedMark(item, row.service, mark.watched))
                }
            }
        }
    }

    /** Whether [b] still takes [row]'s content [type]; a row it no longer does is dropped. */
    private suspend fun stillTakes(b: BoundTracker, row: QueuedTrackerWrite, type: TrackerContentType): Boolean {
        if (b.takes(type)) return true
        Log.i(TAG) { "${row.service.id}: queued write dropped, its content type is filtered out" }
        queue.complete(row.id)
        return false
    }

    /**
     * Replays [replays], one service's rows in one direction, as one write. A row whose item the service answers it
     * doesn't know is dropped with the rest: no retry could apply it.
     */
    private suspend fun replayRows(tracker: Tracker, replays: List<Replay>, deferred: MutableSet<TrackerService>): Boolean {
        if (!replaying(tracker, deferred)) return false
        // A newer write for a row may have replaced or covered it while this waited its turn.
        val live = replays.filter { queue.isQueued(it.row.id) }
        if (live.isEmpty()) return false
        val watched = live.first().mark.watched
        // Behind a set-back of its entry that didn't go through this pass.
        if (watched && live.any { setBackWaits(tracker, it.mark.context) }) return false
        return replay(tracker, live.map { it.row }, deferred) {
            val rejected = write(tracker, live.map { HistoryItem(it.mark.context, Instant.fromEpochMilliseconds(it.row.watchedAt)) }, watched)
            if (rejected.isNotEmpty()) Log.w(TAG) { "${tracker.service.id}: ${rejected.size} queued write(s) dropped, the service doesn't know the item" }
        }
    }

    /** Replays a queued rating: [rate]'s score, or the rating's removal. */
    private suspend fun replayRating(tracker: Rating, row: QueuedTrackerWrite, rate: QueuedTrackerContent.Rate, deferred: MutableSet<TrackerService>): Boolean {
        if (!replaying(tracker, deferred) || !queue.isQueued(row.id)) return false
        return replay(tracker, listOf(row), deferred) {
            when (val score = rate.score) {
                null -> {
                    tracker.clearRating(rate.rating.target)
                    scoreCleared(tracker.service, rate.rating.target)
                }
                else -> tracker.rate(rate.rating.target, score)
            }
        }
    }

    /** Whether [tracker] is asked this pass: still connected, not deferred, not waiting out a rate limit. */
    private fun replaying(tracker: Tracker, deferred: Set<TrackerService>): Boolean =
        tracker.service !in deferred && !held(tracker.service) && current(tracker) != null

    /**
     * Sends [rows] with [send], and drops them once it went through; whether a request went out. A transient failure
     * keeps their attempts and defers the service for the rest of the pass, one the service can't name the item for
     * drops them, and any other failure counts an attempt each: the fifth keeps them as failed, refused with the HTTP
     * status the service answered.
     */
    private suspend fun replay(tracker: Tracker, rows: List<QueuedTrackerWrite>, deferred: MutableSet<TrackerService>, send: suspend () -> Unit): Boolean {
        val service = tracker.service
        try {
            send()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            when {
                e is TrackerException.Unsupported -> {
                    for (row in rows) queue.complete(row.id)
                    failed(service, "queued write dropped", e)
                }
                isTransientTrackerFailure(e) -> {
                    // Not an answer about the write: keep its attempts, and stop asking this service for this pass.
                    deferred += service
                    failed(service, "queued write deferred", e)
                }
                else -> {
                    val givenUp = rows.count { queue.recordFailure(it.id, (e as? TrackerException.Api)?.status) }
                    failed(service, if (givenUp > 0) "$givenUp queued write(s) given up on after ${TrackerWriteQueue.MAX_ATTEMPTS} attempts" else "queued write", e)
                }
            }
            return true
        }
        for (row in rows) queue.complete(row.id)
        Log.i(TAG) { "${service.id}: ${rows.size} queued write(s) replayed" }
        return true
    }

    /** A queued watched write with its row. */
    private data class Replay(val row: QueuedTrackerWrite, val mark: QueuedTrackerContent.Mark)

    /** A failed write the queue couldn't store, as [TrackerWriteQueue.enqueue] takes it. */
    private class UnsavedWrite(
        val service: TrackerService,
        val connectedAt: Long,
        val key: String,
        val content: QueuedTrackerContent,
        val claim: Long?,
        val watchedAt: Long,
    ) {
        /** A series entry's unwatched write; asked only of keys whose watched writes claim progress. */
        val isSetBack: Boolean get() = claim == null && content is QueuedTrackerContent.Mark && !content.watched
    }

    /** One tracker's rating write: what it came to, `null` once the tracker left the list; until it ran, failed. */
    private class RatingSend(val service: TrackerService) {
        var state: UserScoreState? = UserScoreState.FAILED
    }

    // Ids

    /**
     * The title [type]/[id] as a whole. Without its [meta], that is loaded where the id alone names the title to none of
     * the services that take catalog ids.
     */
    private suspend fun title(type: String, id: String, meta: MetaItem?, kind: TrackerMediaKind): TrackedItem? {
        val known = tracked(TrackerItem(id, type, id, meta), kind)
        if (meta != null || known != null && (!known.context.ids.isEmpty || bound.all { it.tracker.needsAnimeIds })) return known
        return loadMeta(type, id)?.let { tracked(TrackerItem(id, type, id, it), kind) } ?: known
    }

    private suspend fun tracked(item: TrackerItem, kind: TrackerMediaKind): TrackedItem? {
        // The ids decide whether the item is anime, so they are looked up whenever that changes where it goes: an
        // account treats anime apart from other series or movies, or an anime tracker takes it; and for an episode, whose
        // number may be another one on the services that count differently from its id.
        val episode = kind == TrackerMediaKind.EPISODE && !videoIsTitle(item.metaId, item.videoId)
        val plain = if (kind == TrackerMediaKind.MOVIE) TrackerContentType.MOVIE else TrackerContentType.SERIES
        val animeIds = bound.any { b ->
            val takesAnime = b.takes(TrackerContentType.ANIME)
            takesAnime != b.takes(plain) || takesAnime && b.tracker.needsAnimeIds ||
                episode && b.takes(plain) && (b.service in TrackedItem.TMDB_NUMBERED || b.tracker is EpisodeHistory && item.stremioId is StremioId.Tmdb)
        }
        val resolved = try {
            resolver.resolve(item, animeIds)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, e) { "id resolution failed for ${item.videoId}, not tracked" }
            return null
        }
        val anime = resolved?.anime?.takeUnless { it.isEmpty }
        if (resolved == null || resolved.ids.isEmpty && anime == null) {
            Log.d(TAG) { "no tracker ids for ${item.videoId}" }
            return null
        }
        // An anime list's item, anime whatever the resolver found (TrackerContext.contentType).
        val animeNamespace = item.stremioId is StremioId.Anime
        // Cinemeta's numbering is IMDb's; an anime id's own numbering is not, so only the resolver's counts there.
        val series = item.meta?.video(item.videoId)?.seriesInfo?.takeIf { !animeNamespace }
        val season = if (kind == TrackerMediaKind.EPISODE) resolved.season ?: series?.season else null
        val number = if (kind == TrackerMediaKind.EPISODE) resolved.episode ?: series?.episode else null
        val context = TrackerContext(
            metaId = item.metaId,
            videoId = item.videoId,
            kind = kind,
            ids = resolved.ids,
            anime = anime,
            season = season,
            episode = number,
            animeEpisode = resolved.animeEpisode,
            animeProgress = resolved.animeProgress ?: resolved.animeEpisode,
            tmdbNumbers = resolved.tmdbNumbers,
        )
        val tracked = TrackedItem(context, if (resolved.isAnime || animeNamespace) TrackerContentType.ANIME else plain)
        return if (episode && resolved.isAnime && season != null && number != null) onTmdb(tracked, item, resolved, SeriesInfo(season, number)) else tracked
    }

    /**
     * [tracked], the anime episode [item], where it lies on Trakt and MDBList, [place] on IMDb and TVDB: by Trakt's list of
     * the show's seasons, and [Unplaced] while that can't be had; as the datasets say where the list can't be asked for or
     * has no say (a special). Trakt isn't asked while neither of the two takes the episode: it stays [Unplaced], for a
     * switch turned on during its playback.
     */
    private suspend fun onTmdb(tracked: TrackedItem, item: TrackerItem, resolved: ResolvedIds, place: SeriesInfo): TrackedItem {
        if (traktEpisodes == null || resolved.ids.imdb == null || place.season <= 0 || bound.none { it.service in TrackedItem.TMDB_NUMBERED }) {
            return tracked.copy(tmdb = resolved.tmdb)
        }
        val own = if (item.stremioId is StremioId.Tmdb) resolved.tmdb ?: place else place
        val unplaced = tracked.copy(tmdb = own, unplaced = Unplaced(item.type, resolved.tmdb), meta = item.meta)
        val taken = bound.any { it.service in TrackedItem.TMDB_NUMBERED && it.takes(tracked.contentType) }
        return if (taken) placed(unplaced) else unplaced
    }

    /** [item] with its place on Trakt and MDBList, where it is [Unplaced] and Trakt's list can be had now; else as it is. */
    private suspend fun placed(item: TrackedItem): TrackedItem {
        val unplaced = item.unplaced ?: return item
        val context = item.context
        val own = item.tmdb ?: SeriesInfo(checkNotNull(context.season), checkNotNull(context.episode))
        val place = traktEpisodes?.place(checkNotNull(context.ids.imdb), item.meta, context.videoId, own, unplaced.mapped) ?: return item
        return item.copy(tmdb = place, unplaced = null, meta = null)
    }

    // Bookkeeping

    /** [tracker]'s connection as it is now, or `null` when its sign-in ended (signed out or reconnected). */
    private fun current(tracker: Tracker): BoundTracker? = bound.firstOrNull { it.tracker === tracker }

    private fun channel(service: TrackerService): ServiceChannel =
        channels.getOrPut(service) { ServiceChannel(scope, service, TORTUGA_TRACKER_LOGGER) }

    /**
     * Queues [send] in the channel behind its earlier sends; [send] answers whether a request went out, which spaces the
     * next send by [spacing]. A rate limit holds the service itself ([failed], [held]).
     */
    private fun ServiceChannel.submitSend(report: ScrobbleState?, spacing: Duration, send: suspend () -> Boolean): Deferred<Boolean> =
        submit(report, spacing) { if (send()) SendResult.SENT else SendResult.NOT_SENT }

    /** Logs a failed request; a rate limit holds [service]'s requests for the wait it asked for, else [RATE_LIMIT_HOLD]. */
    private fun failed(service: TrackerService, what: String, e: Exception) {
        if (e is TrackerException.RateLimited) holds[service] = clock.now().let { Hold(it, it + (e.retryAfterSeconds?.seconds ?: RATE_LIMIT_HOLD)) }
        if (e is TrackerException) Log.w(TAG) { "${service.id}: $what failed: ${e.message}" } else Log.w(TAG, e) { "${service.id}: $what failed" }
    }

    /** Whether [service] is waiting out a rate limit. */
    private fun held(service: TrackerService): Boolean = holds[service]?.let { clock.now() in it.since..<it.until } == true

    /**
     * A wait by the time of day: one for a daily quota lasts for hours, and the monotonic clocks of Android and Linux
     * stand still while the device sleeps. A clock set back to before [since] ends it.
     */
    private class Hold(val since: Instant, val until: Instant)

    /**
     * The playback in progress, with the realtime trackers pinned when it began; [resumedPastWatch]: it only finishes a
     * video already watched; [playing] now, or paused.
     */
    private class Playback(
        /** Placed on Trakt and MDBList by a later report where it couldn't be at the start. */
        var item: TrackedItem,
        val thresholdPercent: Int,
        val targets: List<PlaybackTarget>,
        val resumedPastWatch: Boolean,
        var playing: Boolean,
    ) {
        var positionMillis = 0L
            private set
        private var durationMillis = 0L
        private var creditsStartMillis: Long? = null
        var crossed = false

        fun move(at: PlaybackPosition) {
            positionMillis = at.positionMillis
            if (at.durationMillis > 0) durationMillis = at.durationMillis
            if (at.creditsStartMillis != null) creditsStartMillis = at.creditsStartMillis
        }

        val reachedThreshold: Boolean get() = countsAsWatched(positionMillis, durationMillis, thresholdPercent, creditsStartMillis)

        /** The position as a percentage (0–100) of the duration, 0 while it is unknown. */
        val percent: Double get() = if (durationMillis <= 0) 0.0 else (positionMillis * 100.0 / durationMillis).coerceIn(0.0, 100.0)
    }

    /**
     * One realtime tracker pinned to the playback, with that playback's report bookkeeping: per playback and per
     * tracker, since each service's throttle windows are its own.
     */
    private class PlaybackTarget(val service: TrackerService, val tracker: RealtimeScrobble) {
        private var lastState: ScrobbleState? = null
        private var lastSentAt: ComparableTimeMark? = null
        private var lastSeekAt: ComparableTimeMark? = null

        /** A start was queued for this playback, so the target owns its watch (whether the start lands or not). */
        var sessionStarted = false
            private set

        /** The playback started before the service takes a report of it ([ScrobblePolicy.startPercent]). */
        var startHeld = false

        /** The service accepted a start (or a seek's re-start) of this playback, so it has a session to pause or stop. */
        var sessionOpen = false

        /** The service accepted the playback's stop, and so applied its own completion rule. */
        var stopConfirmed = false

        /** The queue key of the watch [owe]d to it. */
        var owedKey: String? = null

        /** The service recorded this playback's watch itself, from its stop ([recordsStopFrom]). */
        var recorded = false

        fun accepts(state: ScrobbleState, now: ComparableTimeMark): Boolean {
            val policy = tracker.scrobblePolicy
            if (state == ScrobbleState.SEEK) {
                // A checkpoint means something only while the service thinks playback runs, and only so often.
                val throttle = policy.seekThrottle ?: return false
                if (lastState != ScrobbleState.START) return false
                val last = lastSeekAt ?: return true
                return now - last >= throttle
            }
            // A pause or stop with no session behind it would only invent one.
            if (state != ScrobbleState.START && !sessionStarted) return false
            if (lastState != state) return true
            val last = lastSentAt ?: return true
            val elapsed = now - last
            if (elapsed < DUPLICATE_STATE_DEBOUNCE) return false
            return state != ScrobbleState.START || elapsed >= policy.resendThrottle
        }

        fun record(state: ScrobbleState, now: ComparableTimeMark) {
            if (state == ScrobbleState.SEEK) {
                lastSeekAt = now
                // The session keeps playing, so this counts as the latest start.
                lastState = ScrobbleState.START
                lastSentAt = now
                return
            }
            lastState = state
            lastSentAt = now
            if (state == ScrobbleState.START) sessionStarted = true
        }
    }

    /** A container's episodes on one series entry, for the single progress write it gets. */
    private class SeriesGroup(val base: TrackedItem) {
        private var count = 0
        private var maxProgress: Int? = null
        private var firstEpisode: Int? = null
        private var unnumbered = false

        fun add(context: TrackerContext) {
            count++
            val episode = context.animeEpisode
            if (episode == null) unnumbered = true else if (firstEpisode.let { it == null || episode < it }) firstEpisode = episode
            val progress = context.animeProgress ?: return
            if (maxProgress.let { it == null || progress > it }) maxProgress = progress
        }

        fun watchedItem(): TrackedItem {
            val progress = maxProgress ?: count
            return base.copy(context = base.context.copy(animeEpisode = progress, animeProgress = progress))
        }

        /**
         * The unmark of the entry from its first episode unmarked on ([wholeTitle]: from its start); `null` when an
         * episode has no number on the entry, so which part of it the mark covers can't be told.
         */
        fun unwatchedItem(wholeTitle: Boolean): TrackedItem? {
            val from = if (wholeTitle) 1 else (if (unnumbered) null else firstEpisode) ?: return null
            return base.copy(context = base.context.copy(animeEpisode = from, animeProgress = null))
        }
    }

    internal companion object {
        private const val TAG = "trackers"

        const val SEEK_JUMP_MILLIS = 5_000L

        /**
         * The percentage from which [service] records a watch from a stop reported with the profile's [thresholdPercent]:
         * Trakt has its own, Simkl and MDBList take the profile's from 50 up.
         */
        private fun recordsStopFrom(service: TrackerService, thresholdPercent: Int): Int =
            if (service == TrackerService.TRAKT) 80 else thresholdPercent.coerceAtLeast(50)

        /** The player reports a state several times around one change. */
        val DUPLICATE_STATE_DEBOUNCE = 1.seconds

        /** Episodes a history request carries (MDBList takes up to 200 shows a request). */
        const val HISTORY_BATCH = 100

        /** How long a rate limit that doesn't say when to come back (no `Retry-After`) holds its service. */
        val RATE_LIMIT_HOLD = 10.seconds

        /** Failed writes kept in memory while the queue can't store them; past it the oldest is lost. */
        const val UNSAVED_LIMIT = 100

        private fun coalesceKey(tracker: Tracker, item: TrackedItem): String? =
            if (item.unplacedOn(tracker.service) != null) unplacedKey(tracker.service, item) else coalesceKey(tracker, item.on(tracker.service))

        /**
         * The key [item]'s write waits under while it is [Unplaced] on [service], which a write of the placed episode covers
         * too; `null` for what never is.
         */
        private fun unplacedKey(service: TrackerService, item: TrackedItem): String? =
            if (service in TrackedItem.TMDB_NUMBERED && item.contentType == TrackerContentType.ANIME && !item.context.isMovie) {
                "${service.id}|unplaced|${item.context.videoId}"
            } else {
                null
            }

        /** The remote row a write changes on its service, which queued writes coalesce on. */
        fun coalesceKey(tracker: Tracker, context: TrackerContext): String? = when (tracker) {
            is SeriesProgress -> tracker.seriesEntryId(context)?.let { "${tracker.service.id}|series|$it" }
            is EpisodeHistory -> tracker.historyRowIdentity(context)?.let { row ->
                val coordinate = if (context.isMovie) "movie" else "s${context.season}e${context.episode}"
                "${tracker.service.id}|$coordinate|$row"
            }
            else -> null
        }

        /** The absolute progress a watched write claims, for series-progress trackers; `null` for history writes. */
        fun progressClaim(tracker: Tracker, context: TrackerContext): Long? =
            (tracker as? SeriesProgress)?.seriesProgress(context)?.toLong()

        /**
         * The key a queued rating of [target] coalesces on: the service's score of the title (a season or episode of it)
         * named by one id, as [titleIdentity] picks it.
         */
        fun ratingKey(service: TrackerService, target: RatingTarget): String {
            val coordinate = when (target.kind) {
                RatingKind.MOVIE -> "movie"
                RatingKind.SHOW -> "show"
                RatingKind.SEASON -> "s${target.season}"
                RatingKind.EPISODE -> "s${target.season}e${target.episode}"
            }
            return "${service.id}|rating|$coordinate|${titleIdentity(target.ids, target.anime)}"
        }

        /** The key a queued watchlist write of [target] coalesces on: the title on the service's list, named as [ratingKey] names it. */
        fun watchlistKey(service: TrackerService, target: WatchlistTarget): String =
            "${service.id}|watchlist|${if (target.isMovie) "movie" else "show"}|${titleIdentity(target.ids, target.anime)}"

        /**
         * A title named by one id, in a fixed order (IMDb, TMDB, TVDB, then the anime ids), `null` without any. Stored in
         * the queue's coalesce keys, so the order never changes.
         */
        private fun titleIdentity(ids: ExternalIds, anime: AnimeIds?): String? = listOfNotNull(
            ids.imdb?.takeIf { it.isNotBlank() }?.let { "imdb=$it" },
            ids.tmdb?.let { "tmdb=$it" },
            ids.tvdb?.let { "tvdb=$it" },
            anime?.mal?.let { "mal=$it" },
            anime?.anilist?.let { "anilist=$it" },
            anime?.simkl?.let { "simkl=$it" },
            anime?.kitsu?.let { "kitsu=$it" },
            anime?.anidb?.let { "anidb=$it" },
        ).firstOrNull()
    }
}
