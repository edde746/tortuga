package com.edde746.tortuga.trackers

import com.edde746.tortuga.data.settings.SettingsRepository
import com.edde746.tortuga.data.tracker.SimklCache
import com.edde746.tortuga.data.tracker.TrackerAccountRepository
import com.edde746.tortuga.data.tracker.TrackerWriteQueue
import com.edde746.tortuga.log.Log
import com.edde746.tortuga.model.MetaItem
import com.edde746.tortuga.sync.account.ServerSession
import com.edde746.tortuga.sync.account.SyncApi
import com.edde746.tortuga.trackers.ids.AnimeEntryTitles
import com.edde746.tortuga.trackers.ids.TraktEpisodes
import com.edde746.tortuga.trackers.ratings.TrackerRatings
import dev.edde746.trackers.OAuthRelay
import dev.edde746.trackers.TrackerProvider
import dev.edde746.trackers.TrackerService
import dev.edde746.trackers.trakt.TraktLists
import dev.edde746.trackers.trakt.TraktProvider
import dev.edde746.trackers.trakt.TraktRelated
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The trackers of one app process: the [accounts] of every profile on this device and one
 * [TrackerCoordinator] per profile, which lives as long as the hub. Installed on the app graph by [installTrackers];
 * playback sessions and the Detail and Library stores reach their profile's coordinator through it, and Detail its
 * [ratings].
 *
 * The queued-write replays it triggers: a profile's coordinator starting, an account connecting, and the platform's
 * [onForeground] and [onNetworkRestored]. The account's connection list is listed only when it can have changed:
 * when the bootstrap asks ([refreshConnections]: the account restored or signed in in the foreground), on
 * [onForeground] when the last listing is older than [LISTING_MAX_AGE], after a connect or a disconnect here, when the
 * account server says a connection is gone, and when a pull reports another connections counter ([onTrackersVersion]).
 * Main-thread confined.
 */
class TrackerHub internal constructor(
    accountRepository: TrackerAccountRepository,
    private val queue: TrackerWriteQueue,
    private val settings: SettingsRepository,
    tokens: TrackerTokenStore,
    server: ServerSession,
    api: SyncApi,
    providers: List<TrackerProvider>,
    clientIds: Map<TrackerService, String>,
    internal val resolver: TrackerIdResolver,
    /** Trakt's numbers of an anime's episodes; null in a build without Trakt. */
    private val traktEpisodes: TraktEpisodes?,
    /** The titles the anime list entries of the MyAnimeList and AniList rows open as, for Detail. */
    internal val animeTitles: AnimeEntryTitles,
    relay: OAuthRelay?,
    simkl: SimklCache,
    private val loadMeta: suspend (profileId: String, type: String, id: String) -> MetaItem?,
    private val clock: Clock,
    private val timeSource: TimeSource.WithComparableMarks,
    private val scope: CoroutineScope,
) {
    private val coordinators = mutableMapOf<String, TrackerCoordinator>()

    /** Sign-in, connections and their switches; connecting replays the profile's queued writes. */
    val accounts: TrackerAccounts = TrackerAccounts(
        repository = accountRepository,
        settings = settings,
        tokens = tokens,
        server = server,
        api = api,
        providers = providers,
        clientIds = clientIds,
        relay = relay,
        simkl = simkl,
        clock = clock,
        timeSource = timeSource,
        onConnected = { profileId -> coordinator(profileId).replayQueuedWrites() },
        relist = { refreshConnections() },
    )

    /** The connected trackers' scores for Detail's ratings row, kept per title for every profile of the process. */
    internal val ratings: TrackerRatings = TrackerRatings({ accounts.ratingsSources(it) }, resolver, timeSource)

    /** Trakt's related titles for Detail's "More like this" where this build has Trakt: no account needed. */
    internal val related: TraktRelated? = providers.firstNotNullOfOrNull { (it as? TraktProvider)?.related }

    /** Trakt's public lists for collections where this build has Trakt: no account needed. */
    internal val traktLists: TraktLists? = providers.firstNotNullOfOrNull { (it as? TraktProvider)?.lists }

    init {
        // Tokens never outlive their connection, whichever way it went (a deleted profile, sync dropping the data).
        scope.launch {
            accountRepository.observeConnections().collect {
                try {
                    accounts.clearUnusedTokens()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, e) { "clearing unused tracker sessions failed" }
                }
            }
        }
    }

    /** The profile's coordinator, created on first use (which replays what an earlier run left queued). */
    fun coordinator(profileId: String): TrackerCoordinator = coordinators.getOrPut(profileId) {
        TrackerCoordinator(
            profileId = profileId,
            accounts = accounts,
            resolver = resolver,
            traktEpisodes = traktEpisodes,
            queue = queue,
            settings = settings,
            loadMeta = { type, id -> loadMeta(profileId, type, id) },
            clock = clock,
            timeSource = timeSource,
            parentScope = scope,
        )
    }

    /**
     * The app came back to the foreground: list the account's connections unless that was done less than
     * [LISTING_MAX_AGE] ago, and replay queued writes.
     */
    fun onForeground() {
        scope.launch { accounts.syncConnectionsIfOlderThan(LISTING_MAX_AGE) }
        coordinators.values.forEach { it.replayQueuedWrites() }
    }

    /** The network came back: replay queued writes. */
    fun onNetworkRestored() = coordinators.values.forEach { it.replayQueuedWrites() }

    /** Lists the account's connections and makes this device's the same ([TrackerAccounts.syncConnections]). */
    fun refreshConnections() {
        scope.launch { accounts.syncConnections() }
    }

    /** A pull reported the account's tracker connections counter: list them when it moved ([TrackerAccounts.onTrackersVersion]). */
    fun onTrackersVersion(version: Long) {
        scope.launch { accounts.onTrackersVersion(version) }
    }

    internal fun marks(profileId: String): WatchedMarkListener = coordinator(profileId).marks

    /**
     * The app is quitting: every profile's open playback ends with its stop, and what the services' channels hold goes
     * out ([TrackerCoordinator.settle]), for at most [SETTLE_TIMEOUT]; what is still unsent then is dropped (a failed
     * write is queued for the next run as it fails).
     */
    suspend fun settle() = settle("the quit") { it.settle() }

    /**
     * The app left the screen where the system suspends it then: every profile's open playback that counts as watched ends
     * with its stop ([TrackerCoordinator.settleAway]), and what the services' channels hold goes out, for at most
     * [SETTLE_TIMEOUT]; what is still unsent then goes out as the app comes back, if it does.
     */
    suspend fun settleAway() = settle("the app leaving the screen") { it.settleAway() }

    private suspend fun settle(what: String, settle: suspend (TrackerCoordinator) -> Unit) {
        val settled = withTimeoutOrNull(SETTLE_TIMEOUT) {
            coroutineScope { for (coordinator in coordinators.values) launch { settle(coordinator) } }
        }
        if (settled == null) Log.w(TAG) { "the trackers' last writes didn't go out within $SETTLE_TIMEOUT of $what" }
    }

    private companion object {
        const val TAG = "trackers"

        /**
         * A safety net beside the counter pulls report: a return to the foreground lists the connections at most this
         * often (and a server without the counter shows another device's change by then).
         */
        val LISTING_MAX_AGE = 30.minutes

        /** The longest a quit, or the app leaving the screen, waits for the trackers ([settle], [settleAway]). */
        val SETTLE_TIMEOUT = 3.seconds
    }
}
