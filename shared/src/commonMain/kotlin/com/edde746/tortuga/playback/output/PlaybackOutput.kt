package com.edde746.tortuga.playback.output

import dev.edde746.mpv.engine.EngineState
import dev.edde746.mpv.engine.VideoInfo
import com.edde746.tortuga.data.settings.DeviceSettings
import com.edde746.tortuga.log.Log
import com.edde746.tortuga.model.FormFactor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The platform's side of a playback's output (display-mode and HDR switching, passthrough): the display
 * the player is on, and switching it and the audio route to what [OutputPolicy] decides. One per playback on
 * platforms that can switch something (`TortugaPlatform.playbackOutput`). Called on the main thread.
 */
interface PlaybackOutputHost {
    /**
     * The display the player is on, before the playback changed anything there. Read at the playback's start, and again
     * once the player came to another display ([onDisplayChanged]), after [restore]. It suspends rather than blocking the
     * main thread while the display can't be read yet (Windows: a restore of the mode and HDR still running).
     */
    suspend fun display(): DisplayInfo

    /**
     * Calls [listener], from any thread, once the player's window has come to stay on another display than the one
     * [display] read last; null stops it. A platform whose player can't move does nothing.
     */
    fun onDisplayChanged(listener: (() -> Unit)?)

    /**
     * Makes the output follow [plan]. Each plan is complete ([OutputPlan]): what it leaves at its default (no [mode],
     * no [OutputPlan.enableHdr]) goes back to how it was before the playback, if an earlier plan changed it.
     */
    fun apply(plan: OutputPlan)

    /**
     * The playback ended, or its player left this display for another: the display's mode and HDR state as they were
     * before it. A platform whose app can quit during a playback also restores on its way out.
     */
    fun restore()
}

/**
 * A host that gives the display back its own mode before the player leaves (an Android TV's, Windows'): where the
 * playback switched the mode, the screen under the player would otherwise show in the content's mode, then blank as the
 * display resyncs. Called on the main thread.
 */
interface ExitRestoringOutputHost : PlaybackOutputHost {
    /**
     * The display shows another mode now than as the playback started: a forced switch, the frame-rate vote's (on
     * Windows also HDR the playback turned on).
     */
    val modeSwitched: Boolean

    /**
     * [restore], holding playback (nothing plays meanwhile, whatever is asked), then returns once the display has
     * left the mode it showed and held another one for a moment ([ModeSwitch.awaitLeft]; on Windows once the switch
     * back has returned), or has given up waiting.
     */
    suspend fun restoreBeforeExit()
}

/**
 * The display's own mode, by its id, across playbacks that follow each other at once (another stream picked in the
 * player): the next one reads the display while it still shows the last one's content mode, since the switch back takes
 * seconds, and would take that for the display's own.
 */
class OwnMode(private val timeSource: TimeSource = TimeSource.Monotonic) {
    private class Left(val own: Int, val content: Int, val at: TimeMark)

    private var left: Left? = null

    /** A playback ended with the display, whose own mode is [own], showing [shown]. */
    fun left(own: Int, shown: Int) {
        left = Left(own, shown, timeSource.markNow()).takeIf { own != shown }
    }

    /**
     * The own mode of a display that shows [shown] as a playback starts: the one remembered while the display is still
     * on its way back to it ([ModeSwitch.EXIT_WATCHDOG_MS] at most), else [shown].
     */
    fun of(shown: Int): Int {
        val last = left ?: return shown
        left = null
        return if (last.content == shown && last.at.elapsedNow().inWholeMilliseconds < ModeSwitch.EXIT_WATCHDOG_MS) last.own else shown
    }
}

/** The display's way back from a mode the playback switched it to, as the player leaves. */
object ModeSwitch {
    /** How long the display holds its new mode before the player may leave: a TV's mode change can come in steps. */
    const val EXIT_SETTLE_MS = 250L

    /**
     * How long the player waits at most for the display to leave the content's mode: a TV box's mode change can land
     * more than 3 s after the window withdraws its mode (3.6 s on an Amlogic box from 60 Hz back to 50 Hz).
     */
    const val EXIT_WATCHDOG_MS = 5_000L

    /**
     * Whether the [display]'s mode left [contentId] and held its next one [EXIT_SETTLE_MS] within [EXIT_WATCHDOG_MS]: a
     * later change starts the settle again, a return to [contentId] waits on.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun awaitLeft(display: StateFlow<Int?>, contentId: Int): Boolean = withTimeoutOrNull(EXIT_WATCHDOG_MS) {
        display.transformLatest { mode ->
            if (mode != null && mode != contentId) {
                delay(EXIT_SETTLE_MS)
                emit(Unit)
            }
        }.first()
    } != null
}

/**
 * One playback's output on a [formFactor] device: once the device settings are read, [PlaybackOutputHost.apply]s a plan
 * without a video (HDR output as the setting and the display allow, the audio passthrough), then a plan for each video
 * the [engineState] reports (its first [VideoInfo], and again when a later file's frame rate or dynamic range differs,
 * or it turns out short: a [trailer], or its duration reported as a few minutes, [OutputPolicy.isShort]) and whenever
 * the player enters or leaves [fullscreen] (a desktop switches the mode only while fullscreen), and restores the
 * display when [release]d.
 *
 * The display is read at the start, so every plan is decided against the display's own mode and HDR state rather than one
 * the playback switched to. Once the player's window came to another display, the one it left is restored, the new one
 * read and the output planned again. Between files (a next episode) the last plan stays.
 *
 * Main thread.
 */
class PlaybackOutput internal constructor(
    engineState: StateFlow<EngineState>,
    trailer: Flow<Boolean>,
    fullscreen: Flow<Boolean>,
    private val formFactor: FormFactor,
    private val settings: suspend () -> DeviceSettings,
    private val host: PlaybackOutputHost,
    parentScope: CoroutineScope,
) {
    private val scope = CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]))
    private var applied: OutputPlan? = null
    private var released = false

    /** The player's window came to another display. */
    private val moves = Channel<Unit>(Channel.CONFLATED)

    init {
        scope.launch {
            val loaded = settings()
            // The first plan has no video yet; each later one is decided for the latest video and fullscreen state.
            val videos = combine(engineState, trailer) { state, isTrailer ->
                state.video?.let { ShownVideo(it, OutputPolicy.isShort(isTrailer, state.durationSeconds)) }
            }
                .filterNotNull()
                .distinctUntilChanged { old, new -> old.key == new.key }
                .stateIn(this, SharingStarted.Eagerly, null)
            host.onDisplayChanged { moves.trySend(Unit) }
            while (true) {
                val display = readDisplay() ?: return@launch
                val planning = launch {
                    combine(videos, fullscreen) { shown, inFullscreen ->
                        OutputPolicy.plan(shown?.video, display, loaded, formFactor, inFullscreen, short = shown?.short == true)
                    }.collect(::apply)
                }
                moves.receive()
                planning.cancelAndJoin()
                Log.i(TAG) { "the player came to another display" }
                if (applied != null) host.restore()
                applied = null
            }
        }
    }

    /** The display as the host reads it; null when that fails. */
    private suspend fun readDisplay(): DisplayInfo? = try {
        host.display()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e(TAG, e) { "reading the display failed; the output stays as it is" }
        null
    }

    /** The playback ended: the display goes back to how it was, if anything changed it. */
    fun release() {
        if (released) return
        end()
        if (applied != null) host.restore()
    }

    private fun end() {
        released = true
        scope.cancel()
        host.onDisplayChanged(null)
    }

    /**
     * The player leaves a display whose mode the playback switched, on a host that restores it before then
     * ([ExitRestoringOutputHost]): [releaseBeforeExit] waits for it.
     */
    val restoresBeforeExit: Boolean
        get() = !released && applied != null && (host as? ExitRestoringOutputHost)?.modeSwitched == true

    /**
     * [release] on the player's way out, where [restoresBeforeExit]: returns once the display is back in its own mode
     * ([ExitRestoringOutputHost.restoreBeforeExit]); otherwise at once.
     */
    suspend fun releaseBeforeExit() {
        val exitHost = host as? ExitRestoringOutputHost
        if (exitHost == null || !restoresBeforeExit) return release()
        end()
        exitHost.restoreBeforeExit()
    }

    private fun apply(plan: OutputPlan) {
        if (plan == applied) return
        applied = plan
        host.apply(plan)
    }

    /** A video as the plans see it: [key] changes when its plan may. */
    private class ShownVideo(val video: VideoInfo, val short: Boolean) {
        val key = Triple(video.fps?.let(OutputPolicy::contentRate), video.dynamicRange, short)
    }

    private companion object {
        const val TAG = "PlaybackOutput"
    }
}
