package com.edde746.tortuga.app

import dev.edde746.mpv.engine.PlayerEngine
import com.edde746.tortuga.kids.KidsVerdict
import com.edde746.tortuga.log.Log
import com.edde746.tortuga.model.MetaItemPreview
import com.edde746.tortuga.playback.output.PlaybackOutput
import com.edde746.tortuga.playback.players.PlayerAppHandoff
import com.edde746.tortuga.playback.session.PlayRequest
import com.edde746.tortuga.playback.session.PlaybackSession
import com.edde746.tortuga.playback.session.SessionEvent
import com.edde746.tortuga.playback.session.TrackCarry
import com.edde746.tortuga.playback.suggest.StreamPicks
import com.edde746.tortuga.presentation.navigation.Route
import com.edde746.tortuga.presentation.navigation.TortugaNavigator
import com.edde746.tortuga.presentation.player.DeviceLevels
import com.edde746.tortuga.presentation.player.DiscordPresence
import com.edde746.tortuga.presentation.player.MediaControls
import com.edde746.tortuga.presentation.player.PlayerConfig
import com.edde746.tortuga.presentation.player.PlayerHost
import com.edde746.tortuga.presentation.player.PlayerStore
import com.edde746.tortuga.strings.T
import com.edde746.tortuga.watch.RoomPlayback
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

/**
 * One playback: the OS side ([platform], with its [engine]), the shared [session] over the engine, the player screen's
 * [store] over the session, and where the platform has them the OS media [controls], Discord's Rich Presence
 * ([discord]) and the display output following it. [config] is the store's keymap profile and timings; [watch] is the
 * playback as a watch-together room follows it.
 */
class ActivePlayback internal constructor(
    val platform: PlatformPlayback,
    val session: PlaybackSession,
    val store: PlayerStore,
    val controls: MediaControls?,
    internal val discord: DiscordPresence?,
    internal val output: PlaybackOutput?,
    val config: PlayerConfig,
) {
    val engine: PlayerEngine get() = platform.engine

    internal val watch = RoomPlayback(session, store.watchPlayer, store.inPictureInPicture)

    private val mutableExiting = MutableStateFlow(false)

    /**
     * The player waits for the display to go back to its own mode before it closes ([PlaybackOutput.releaseBeforeExit]):
     * it shows black whole, controls included, and nothing plays.
     */
    val exiting: StateFlow<Boolean> = mutableExiting.asStateFlow()

    internal fun exit() {
        mutableExiting.value = true
    }
}

/**
 * Starts and ends the playbacks of one [AppSession]. [play] opens the player over a new [PlatformPlayback], or hands
 * the video to a player app instead ([handoff]) when that is the player for the play; leaving the player (its route
 * popped by Back or Close, or replaced by another screen) ends the playback, which saves the progress and releases the
 * engine. Main thread only.
 *
 * With the Streams sheet ([Route.Streams]) on top, the player replaces it: Back from the player returns to the screen
 * the sheet was over. When the session asks for a stream to be picked (the next or previous episode without a binge
 * match, or an auto-played stream that didn't start), that video's Streams sheet opens over the player, with the
 * session's notice; a stream picked there plays in the same player (its sleep timer, fullscreen and zoom go on), and
 * closing the sheet without one closes the player too, which has nothing left to play. Every player takes on the user's
 * track and speed picks in the title's earlier players while the app runs ([PlaybackSession.trackCarries]): the binge
 * goes on with the same subtitles, audio and speed through Detail or Continue Watching.
 *
 * @param publish receives [active] whenever it changes (the app session's state).
 */
class PlaybackController internal constructor(
    private val graph: AppGraph,
    private val profileId: String,
    private val platform: AppPlatform,
    /** The profile's hand picks of streams: each player's session records what came of them. */
    private val picks: StreamPicks,
    private val navigator: TortugaNavigator,
    private val scope: CoroutineScope,
    private val publish: (ActivePlayback?) -> Unit,
) {
    /** The playback the player shows, or null. */
    var active: ActivePlayback? = null
        private set

    private var events: Job? = null
    /** Passes the store's [com.edde746.tortuga.presentation.player.PlayerUiState.keepAwake] on to the platform. */
    private var awake: Job? = null
    /** Passes this device's subtitle brightness over HDR video on to the platform. */
    private var subtitleBrightness: Job? = null
    private var closed = false

    /**
     * The window was fullscreen before the player opened, from the first of the playbacks that replaced each other in it
     * ([PlayerStore.openedFullscreen]); null until one of them has ended.
     */
    private var fullscreenBefore: Boolean? = null

    /** The user's track and speed picks by title while the app runs, shared by every player ([PlaybackSession.trackCarries]). */
    private val trackCarries = mutableMapOf<String, TrackCarry>()

    /**
     * The profile's kids rules, taken as the session starts so the profile is read before the first play: on a
     * profile that isn't a kids profile, a play then starts at once.
     */
    private val kids = graph.kidsGate(profileId)

    /** The Streams sheet the session asked for over the player ([SessionEvent.ChooseStream]), while it is open. */
    private var choosing: Route.Streams? = null

    /** The player's way out while it waits for the display to go back to its own mode ([PlayerHost.close]). */
    private var exiting: Job? = null

    init {
        navigator.addRemovalListener { route ->
            if (route != choosing) return@addRemovalListener
            choosing = null
            // Closed without a stream picked ([play] clears it first): the player under it has nothing to play.
            if (navigator.current == Route.Player) navigator.pop(Route.Player)
        }
    }

    /**
     * What the player store asks of the app: closing the player, fullscreen, the brightness and the system's volume.
     *
     * Closing the player over a display whose mode the playback switched, where the output gives the mode back first
     * ([PlaybackOutput.restoresBeforeExit]: an Android TV, Windows), pauses, blacks the player out
     * ([ActivePlayback.exiting]) and waits for the display to be back in its own mode, [EXIT_RESTORE_TIMEOUT] at most,
     * before the player leaves: the screen under it then shows in the display's own mode, not in the content's and then
     * blank as the display resyncs. A close asked again meanwhile waits with the first.
     */
    private val host = object : PlayerHost {
        override fun close() {
            if (exiting != null) return
            val playback = active
            val output = playback?.output
            if (output == null || !output.restoresBeforeExit) return leave()
            exiting = scope.launch {
                playback.session.playerEngine.setPaused(true)
                playback.exit()
                withTimeoutOrNull(EXIT_RESTORE_TIMEOUT) { output.releaseBeforeExit() }
                exiting = null
                if (active === playback) leave()
            }
        }

        private fun leave() {
            when {
                navigator.pop(Route.Player) -> Unit
                // The player is the only screen (a dev session's direct play): leaving it leaves the app.
                navigator.current == Route.Player -> platform.exit()
                // Already gone from the stack: a late Back while it animates out.
                else -> Unit
            }
        }

        override fun setFullscreen(fullscreen: Boolean) = platform.setFullscreen(fullscreen)

        override val levels: DeviceLevels? get() = platform.deviceLevels
    }

    /** Watch together's hold on playbacks, when the session has it ([PlaybackRoom]). */
    internal var room: PlaybackRoom? = null

    /** Player apps' hand-offs, where the platform has player apps ([AppPlatform.playerApps]). */
    internal var handoff: PlayerAppHandoff? = null

    /**
     * Plays [request] in the player Settings → Player names: Tortuga's, or a player app's ([play] with a player).
     */
    fun play(request: PlayRequest) = play(request, playerId = null)

    /**
     * Plays [request] in the player [playerId] for this play only (a "Play with…" choice: `PlayerApp.TORTUGA_ID` or a
     * player app's id); null plays in the one Settings → Player names. A player app gets it through [handoff], once
     * that setting is read where it isn't yet. Tortuga's player plays it anyway in a watch-together room, as a probe,
     * and when no player app can (a stream that isn't `Playable`, a download where other apps can't open the files).
     *
     * In Tortuga's player, the current playback ends first, unless it asked for the stream itself ([choosing]) and
     * plays it; the player replaces a Streams sheet on top, or is the screen under it already. In a watch-together room
     * the room adjusts the request first, or plays it in the current playback itself (a guest's stream picked for the
     * room's media). Nothing happens once the app is closed. When no player can be made for it ([open]), the app says
     * so over its screens instead.
     *
     * On a kids profile ([AppGraph.kidsGate]) the title plays only once its gate allows it: at once when its verdict is
     * known, after the lookup otherwise; for a title it blocks, the title's page opens instead ([refuse]).
     */
    fun play(request: PlayRequest, playerId: String?) {
        if (closed) return
        val meta = request.meta.preview
        val ids = request.meta.ids
        when (kids.verdictNow(meta.type, meta.id, meta, ids)) {
            KidsVerdict.Allowed -> start(request, playerId)
            is KidsVerdict.Blocked -> refuse(meta)
            null -> scope.launch {
                val verdict = try {
                    kids.verdict(meta.type, meta.id, meta, ids)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // On to the failure boundary, which reports it; the user is told nothing played.
                    graph.notice(profileId, T.player.error.notReady)
                    throw e
                }
                if (verdict == KidsVerdict.Allowed) start(request, playerId) else refuse(meta)
            }
        }
    }

    /** The kids profile doesn't allow [title]: its page, which says why and asks a parent; back to it when it is on the stack. */
    private fun refuse(title: MetaItemPreview) {
        if (closed) return
        Log.i(TAG) { "Not playing a title this kids profile doesn't allow" }
        val page = navigator.backStack.value.lastOrNull { it is Route.Detail && it.id == title.id } ?: Route.Detail(title.type, title.id)
        if (navigator.current != page) navigator.navigate(page)
    }

    private fun start(request: PlayRequest, playerId: String?) {
        if (closed) return
        val handoff = handoff
        if (handoff == null || room?.inRoom == true || !handoff.takes(request)) return playInTortuga(request)
        handoff.play(request, playerId, ::playInTortuga)
    }

    private fun playInTortuga(request: PlayRequest) {
        if (closed) return
        handoff?.playingInTortuga(request)
        val room = room
        val toPlay = if (room == null) {
            request
        } else {
            room.beforePlay(request) ?: run {
                choosing = null
                navigator.navigate(Route.Player)
                return
            }
        }
        val asked = choosing?.takeIf { it.id == toPlay.meta.id && it.videoId == toPlay.videoId }
        val playback = active
        if (asked == null || playback == null) {
            open { it.start(toPlay) }
            return
        }
        choosing = null
        // The room starts what plays in the playback it follows; one beside it plays by itself.
        playback.session.start(if (playback.session.onEpisodeChange != null) toPlay else request)
        navigator.navigate(Route.Player)
    }

    /**
     * Opens the player over a new playback whose session has nothing to play yet: a watch-together guest's, while it
     * looks for a file matching the host's. Tortuga's player takes over from the hand-offs as for any play
     * ([PlayerAppHandoff.playingInTortuga]). Null once the app is closed, or when no player can be made ([open]).
     */
    internal fun openForRoom(): ActivePlayback? {
        if (closed) return null
        handoff?.playingInTortuga(null)
        return open {}
    }

    /**
     * A new playback in the player, the current one ended first; null when the platform can't make one
     * ([notOpened]).
     */
    private fun open(start: (PlaybackSession) -> Unit): ActivePlayback? {
        stopPlayback(replaced = true)
        choosing = null
        val playback = try {
            platform.createPlayback()
        } catch (e: Exception) {
            notOpened(e)
            return null
        }
        val session = graph.playbackSession(
            profileId, playback.engine, playback.hardwareDecoder, picks, playback.subtitleMargins, platform.largestCacheMegabytes,
        )
        session.trackCarries = trackCarries
        val config = graph.playerConfig(platform.playerConfig)
        val store = graph.playerStore(session, host, config, platform.shaderFiles, platform.hasFileDialogs)
        val controls = playback.mediaControls?.let { graph.mediaControls(store, session, it) }
        val discord = platform.discordPresence?.let { graph.discordPresence(store, session, it) }
        val output = playback.output?.let { graph.playbackOutput(store, session, platform.formFactor, it) }
        playback.attach(store)
        // Subscribed before the session starts, so nothing it emits is missed.
        events = scope.launch(start = CoroutineStart.UNDISPATCHED) { session.events.collect(::onSessionEvent) }
        awake = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            store.state.map { it.keepAwake }.distinctUntilChanged().collect(playback::keepDisplayAwake)
        }
        subtitleBrightness = scope.launch {
            graph.data.deviceSettings.observe().map { it.hdrSubtitleBrightness }.distinctUntilChanged()
                .collect(playback::setHdrSubtitleBrightness)
        }
        start(session)
        val active = ActivePlayback(playback, session, store, controls, discord, output, config)
        this.active = active
        publish(active)
        navigator.navigate(Route.Player)
        room?.onStarted(active)
        return active
    }

    /**
     * The platform made no playback for a play ([open]): the player it would have replaced, left with nothing, closes,
     * and the app says why over the screen under it ([AppGraph.notice]), wherever the play started (Detail, Continue
     * Watching, a Streams sheet, the next episode, a player app's hand-off back to Tortuga). An engine that can't load
     * ([PlayerUnavailableException]: an incomplete install) asks for a reinstall; it is logged here, the device's fault
     * and not the app's. Any other failure says the player didn't start and goes on to the failure boundary, which
     * reports it.
     */
    private fun notOpened(e: Exception) {
        fullscreenBefore = null
        if (Route.Player in navigator.backStack.value) navigator.pop(Route.Player)
        if (e !is PlayerUnavailableException) {
            graph.notice(profileId, T.player.error.notStarted)
            throw e
        }
        Log.e(TAG, e) { "No player: its engine can't load" }
        graph.notice(profileId, T.player.error.unavailable)
    }

    /**
     * Ends the current playback, if any: tells the room, leaves fullscreen unless the window had it before the player
     * opened, takes down the media controls and Discord's activity, gives the display back its mode and lets it sleep,
     * releases the platform's side, stops the store, then closes the session (which saves the progress and releases the
     * engine). The player closing with it gives the screen its own brightness back; a playback replaced at once keeps the
     * one the viewer swiped to.
     */
    fun stop() = stopPlayback(replaced = false)

    /** [stop]; [replaced] when another playback takes the player's place at once. */
    private fun stopPlayback(replaced: Boolean) {
        exiting?.cancel()
        exiting = null
        val playback = active ?: return
        active = null
        publish(null)
        events?.cancel()
        events = null
        awake?.cancel()
        awake = null
        subtitleBrightness?.cancel()
        subtitleBrightness = null
        room?.onStopped(playback, replaced)
        val before = fullscreenBefore ?: playback.store.openedFullscreen
        fullscreenBefore = before.takeIf { replaced }
        if (playback.store.state.value.fullscreen && before != true) platform.setFullscreen(false)
        if (!replaced) platform.deviceLevels?.restoreBrightness()
        playback.controls?.release()
        playback.discord?.release()
        playback.output?.release()
        playback.platform.keepDisplayAwake(false)
        playback.platform.release()
        playback.store.release()
        playback.session.close()
    }

    /** Ends the playback for good: the app is closing. */
    internal fun close() {
        closed = true
        stop()
    }

    /** [close], then returns once the playback's session has made its last writes (its progress). */
    internal suspend fun shutdown() {
        val session = active?.session
        close()
        session?.awaitClosed()
    }

    /** What the session asks beyond the player: another episode needs a stream picked, in its Streams sheet. */
    private fun onSessionEvent(event: SessionEvent) {
        if (event !is SessionEvent.ChooseStream) return
        navigator.openStreams(event.meta, event.videoId, event.notice)
        val underSheet = navigator.layout.screens.last()
        choosing = (navigator.layout.sheet as? Route.Streams)?.takeIf { underSheet == Route.Player }
    }
}

/** Watch together's part in the app's playbacks ([PlaybackController.room]). */
internal interface PlaybackRoom {
    /** This device is in a room: everything plays in Tortuga's player, which the room follows. */
    val inRoom: Boolean

    /** [request] as it plays in a room, or null when the room plays it in the current playback itself. */
    fun beforePlay(request: PlayRequest): PlayRequest?

    /** [active] opened in the player. */
    fun onStarted(active: ActivePlayback)

    /** [active] ended; [replaced] when another playback takes its place at once. */
    fun onStopped(active: ActivePlayback, replaced: Boolean)
}

private const val TAG = "playback"

/** The longest the player waits on its way out for the display to go back to its own mode. */
private val EXIT_RESTORE_TIMEOUT = 6.seconds
