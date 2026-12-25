package com.edde746.tortuga.desktop.windows

import dev.edde746.mpv.engine.jvm.MpvPlayerEngine
import com.edde746.tortuga.desktop.windows.WindowsRegistry.Root.CURRENT_USER
import com.edde746.tortuga.log.Log
import com.edde746.tortuga.playback.output.DisplayInfo
import com.edde746.tortuga.playback.output.DisplayMode
import com.edde746.tortuga.playback.output.ExitRestoringOutputHost
import com.edde746.tortuga.playback.output.OutputPlan
import com.edde746.tortuga.playback.output.PlaybackOutputHost
import com.edde746.tortuga.presentation.settings.DeviceFeatures
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** A display as [WindowsDisplayMatching] reads and switches it ([WindowsDisplay]). */
internal interface MatchedDisplay : RecoverableDisplay {
    val device: String
    fun currentMode(): WindowsDisplay.Mode?
    fun modes(): List<WindowsDisplay.Mode>
    fun setMode(mode: WindowsDisplay.Mode): Boolean
    fun restoreMode(): Boolean
    fun sdrWhiteNits(): Double?
    fun monitorPath(): String?
}

/** What [WindowsDisplayMatching] sets on a playback's mpv: [MpvPlayerEngine]'s calls of the same names. */
internal interface DisplayPlayer {
    fun setAudioPassthrough(enabled: Boolean)
    fun setHdrOutput(enabled: Boolean)
    fun holdForDisplay(held: Boolean)
    fun setDisplayFps(fps: Double?)
    fun setSdrWhite(nits: Double?)
}

/**
 * Display matching on Windows: each playback's [PlaybackOutputHost] ([host]) switches the display the window is on to
 * the mode and HDR state the shared policy picks (a mode only while the player is fullscreen; leaving fullscreen brings
 * a plan without one, which puts the mode back), and back when the playback ends; [close] (the app's exit) and a JVM
 * shutdown hook put back whatever is still switched. While something plays, the display under the window is looked at
 * every [WATCH_MS]: a window that stayed on another one for two looks in a row (not merely dragged across an edge) has
 * its playback restore the one it left and plan for the new one ([PlaybackOutputHost.onDisplayChanged]). A player
 * leaving a display it switched waits, paused and black, until the display is back in its own mode and HDR state
 * ([ExitRestoringOutputHost.restoreBeforeExit]), so the screen under it shows in the display's own mode, not the
 * video's. A mode set with `CDS_FULLSCREEN` also goes back when the process dies; HDR doesn't, so each switch is
 * recorded before Windows is asked ([DisplayRecovery], in the registry), and what a run that died left switched is put
 * back at the next start and at each display change ([recover]).
 *
 * One `display` thread does the switching and the recovery, in order (a switch blocks for a moment), so a playback reads
 * the display only after the one before it has restored it; the playback's read waits for that without blocking the main
 * thread. Switching HDR drops a temporary mode (Windows goes back to the mode in the registry), so a plan switches HDR
 * first and then sets its mode, again if HDR changed; a restore turns HDR off first, then goes back to the saved mode.
 * Before HDR goes off mpv stops presenting HDR ([MpvPlayerEngine.setHdrOutput]) and its swapchain gets [HINT_SETTLE_MS]
 * to follow, so the display never leaves HDR under an HDR swapchain. A plan that switches anything holds its playback
 * ([MpvPlayerEngine.holdForDisplay]) from before the switch until [SETTLE_MS] after it, while the monitor syncs to the
 * new signal, so the picture doesn't go blank under the sound. After each mode change the playback's mpv gets the new
 * rate ([MpvPlayerEngine.setDisplayFps]), since its child window hears nothing of the change, and presents HDR only with
 * the plan's HDR output ([MpvPlayerEngine.setHdrOutput]), set again after an HDR switch as its swapchain follows the
 * display's new state; while it presents HDR, SDR video's white is the display's SDR white level
 * ([MpvPlayerEngine.setSdrWhite]), read at each plan. The plan's audio passthrough goes to the playback's mpv as each plan
 * comes ([MpvPlayerEngine.setAudioPassthrough]), offering every format: Windows doesn't say which formats a device takes
 * undecoded, so WASAPI asks the device as it opens a bitstream, in exclusive mode (the only one that carries one), and
 * mpv decodes what it refuses and plays that in shared mode, through the system's mixer and its spatial sound.
 *
 * @param window the window's HWND, read on the main thread when a playback reads the display.
 * @param displayOf the display a window (its HWND) is on.
 * @param recovery the record of what is switched, in the registry.
 * @param onEvent what was switched, for the test report.
 */
internal class WindowsDisplayMatching(
    private val window: () -> Long,
    private val displayOf: (hwnd: Long) -> MatchedDisplay = WindowsDisplay::forWindow,
    private val recovery: DisplayRecovery = DisplayRecovery(
        read = { WindowsRegistry.string(CURRENT_USER, RECORD_KEY, RECORD_VALUE) },
        write = { if (it == null) WindowsRegistry.delete(CURRENT_USER, RECORD_KEY, RECORD_VALUE) else WindowsRegistry.setString(CURRENT_USER, RECORD_KEY, RECORD_VALUE, it) },
        owner = OWNER,
        isAlive = ::isAlive,
        find = WindowsDisplay::withMonitor,
    ),
    private val onEvent: (name: String, detail: Map<String, Any?>) -> Unit = { _, _ -> },
) : AutoCloseable {
    private val thread: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { Thread(it, "display").apply { isDaemon = true } }
    private val dispatcher = thread.asCoroutineDispatcher()
    private val shutdownHook = Thread(::close, "display-restore")

    // The display thread's state: the display of the playback, what it changed there (and its record), and the end of
    // its hold. What it switched is also read on the main thread, as a player leaves.
    private var display: MatchedDisplay? = null
    @Volatile private var switchedTo: WindowsDisplay.Mode? = null
    @Volatile private var hdrTurnedOn = false
    private var switch: DisplaySwitch? = null
    private var holdRelease: ScheduledFuture<*>? = null

    /** The playback held for a switch, until [holdRelease] lets it go. */
    private var held: DisplayPlayer? = null
    private var watch: ScheduledFuture<*>? = null

    init {
        Runtime.getRuntime().addShutdownHook(shutdownHook)
        recover()
    }

    /**
     * What the display under the window can switch, for the Settings rows: HDR where it supports HDR, forcing the
     * frame rate where its resolution comes with more than one rate (Windows has no setting of its own that follows a
     * video's rate); neither when the display can't be read. Passthrough always. Read on the calling thread (a few
     * milliseconds).
     */
    fun features(): DeviceFeatures {
        val display = try {
            window().takeIf { it != 0L }?.let(displayOf)
        } catch (e: Exception) {
            Log.w(TAG, e) { "reading the display failed; no display switching" }
            null
        }
        return DeviceFeatures(
            hardwareDecoding = true,
            hdr = display?.hdr()?.supported == true,
            matchFrameRate = (display?.modes()?.size ?: 0) > 1,
            audioPassthrough = true,
        )
    }

    /** The output host of the playback on [engine]. */
    fun host(engine: MpvPlayerEngine): ExitRestoringOutputHost = host(
        object : DisplayPlayer {
            override fun setAudioPassthrough(enabled: Boolean) = engine.setAudioPassthrough(enabled)

            override fun setHdrOutput(enabled: Boolean) = engine.setHdrOutput(enabled)

            override fun holdForDisplay(held: Boolean) = engine.holdForDisplay(held)

            override fun setDisplayFps(fps: Double?) = engine.setDisplayFps(fps)

            override fun setSdrWhite(nits: Double?) = engine.setSdrWhite(nits)
        },
    )

    /** The output host of the playback on [player]. */
    fun host(player: DisplayPlayer): ExitRestoringOutputHost = object : ExitRestoringOutputHost {
        override suspend fun display(): DisplayInfo {
            val hwnd = window()
            return withContext(dispatcher) {
                try {
                    read(hwnd)
                } finally {
                    // Come from a display whose switch still held the playback: it goes on once this one has settled,
                    // or couldn't be read.
                    if (held === player) releaseHoldLater(player)
                }
            }
        }

        override fun onDisplayChanged(listener: (() -> Unit)?) {
            val hwnd = if (listener == null) 0L else window()
            post("watch") {
                watch?.cancel(false)
                watch = listener?.let { watchDisplay(hwnd, it) }
                if (listener == null) held = null
            }
        }

        override fun apply(plan: OutputPlan) {
            player.setAudioPassthrough(plan.audioPassthrough)
            post("apply") { applyPlan(plan, player) }
        }

        override fun restore() = post("restore") { restoreDisplay(player) }

        override val modeSwitched: Boolean get() = switchedTo != null || hdrTurnedOn

        override suspend fun restoreBeforeExit() = withContext(dispatcher) {
            attempt("restore") {
                player.holdForDisplay(true)
                restoreDisplay(player)
            }
        }
    }

    /** Puts back what a run that died left switched ([DisplayRecovery]); from any thread, at a display change. */
    fun recover() = post("recovery") {
        val recovered = recovery.recover()
        if (recovered.isEmpty()) return@post
        Log.i(TAG) { "put back what an earlier run left switched: $recovered" }
        val switches = recovered.map {
            val display = WindowsDisplay.withMonitor(it.monitor)
            mapOf("device" to display?.device, "hdr" to it.hdr, "mode" to it.savedMode?.toDisplayMode()?.describe(), "hdrEnabled" to display?.hdr()?.enabled)
        }
        onEvent("displayRecovered", mapOf("switches" to switches))
    }

    /** Puts the display back as it was before a playback switched it (the app is closing), then stops the thread. */
    override fun close() {
        if (thread.isShutdown) return
        runCatching { Runtime.getRuntime().removeShutdownHook(shutdownHook) }
        post("restore") { restoreDisplay(null) }
        thread.shutdown()
        thread.awaitTermination(15, TimeUnit.SECONDS)
    }

    private fun post(what: String, block: () -> Unit) {
        if (thread.isShutdown) return
        thread.execute { attempt(what, block) }
    }

    /** [block] on the display thread; a failure is logged, and the thread goes on. */
    private fun attempt(what: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            Log.w(TAG, e) { "display $what failed" }
        }
    }

    /**
     * Calls [listener] once the window [hwnd] has been on a display other than the playback's for two looks in a row.
     * Looks during a switch don't count: a monitor may drop off the desktop while it syncs, and Windows puts the window
     * on another one meanwhile.
     */
    private fun watchDisplay(hwnd: Long, listener: () -> Unit): ScheduledFuture<*> {
        var seen: String? = null
        return thread.scheduleWithFixedDelay({
            attempt("watch") {
                val now = display?.takeIf { held == null }?.let { read -> displayOf(hwnd).device.takeIf { it != read.device } }
                if (now != null && now == seen) listener()
                seen = now
            }
        }, WATCH_MS, WATCH_MS, TimeUnit.MILLISECONDS)
    }

    private fun releaseHoldLater(engine: DisplayPlayer) {
        holdRelease = thread.schedule({
            held = null
            engine.holdForDisplay(false)
        }, SETTLE_MS, TimeUnit.MILLISECONDS)
    }

    private fun read(hwnd: Long): DisplayInfo {
        restoreDisplay(null) // Nothing is switched when a playback starts; a missed restore is undone before reading.
        val display = displayOf(hwnd).also { display = it }
        val hdr = display.hdr()
        val info = DisplayInfo(
            modes = display.modes().map { it.toDisplayMode() },
            current = display.currentMode()?.toDisplayMode(),
            hdrSupported = hdr?.supported == true,
            hdrEnabled = hdr?.enabled == true,
        )
        onEvent("displayInfo", mapOf("device" to display.device, "current" to info.current?.describe(), "modes" to info.modes.map { it.describe() }, "hdrSupported" to info.hdrSupported, "hdrEnabled" to info.hdrEnabled))
        return info
    }

    private fun applyPlan(plan: OutputPlan, engine: DisplayPlayer) {
        // Without HDR output (the Hdr setting off) mpv tone-maps to SDR, even on a display whose HDR is on.
        engine.setHdrOutput(plan.hdrOutput)
        // A plan before the playback read the display has nothing to switch here.
        val display = display ?: return
        val mode = plan.mode
        val switches = plan.enableHdr != hdrTurnedOn || (if (mode == null) switchedTo != null else switchedTo?.frequency != mode.id)
        if (switches) {
            holdRelease?.cancel(false)
            held = engine
            engine.holdForDisplay(true)
        }
        val (hdrSet, modeSet) = try {
            switch(display, plan, engine)
        } finally {
            if (switches) releaseHoldLater(engine)
        }
        if (hdrSet != null) engine.setHdrOutput(plan.hdrOutput)
        if (hdrSet == false || modeSet == false) Log.w(TAG) { "display switch refused: hdr=$hdrSet mode=$modeSet for $plan" }
        val state = state(display)
        if (modeSet != null) engine.setDisplayFps(if (switchedTo != null) state.refreshHz else null)
        // mpv presents in PQ: SDR video at the white DWM shows the controls and every other window at, not mpv's 203.
        val sdrWhite = if (plan.hdrOutput && state.hdrEnabled == true) display.sdrWhiteNits() else null
        engine.setSdrWhite(sdrWhite)
        onEvent(
            "displayApplied",
            mapOf(
                "frameRate" to plan.frameRate, "mode" to mode?.describe(), "enableHdr" to plan.enableHdr, "hdr" to plan.hdr, "hdrOutput" to plan.hdrOutput,
                "sdrWhite" to sdrWhite,
                "hdrSet" to hdrSet, "modeSet" to modeSet, "held" to switches,
            ) + state.fields,
        )
    }

    /** Switches [display]'s HDR state, then its mode, to [plan]'s: whether each switch was taken, null where none was due. */
    private fun switch(display: MatchedDisplay, plan: OutputPlan, engine: DisplayPlayer): Pair<Boolean?, Boolean?> {
        var hdrSet: Boolean? = null
        var modeSet: Boolean? = null
        if (plan.enableHdr != hdrTurnedOn) {
            hdrSet = if (plan.enableHdr) turnHdrOn(display) else turnHdrOff(display, engine)
            if (hdrSet && switchedTo != null) {
                // The HDR switch dropped the mode set before it: the display is back at its registry mode.
                switchedTo = null
                if (plan.mode == null) modeSet = true
            }
        }
        val mode = plan.mode
        if (mode == null) {
            if (switchedTo != null) modeSet = restoreMode(display)
        } else if (switchedTo?.frequency != mode.id) {
            modeSet = setMode(display, WindowsDisplay.Mode(mode.width, mode.height, mode.id, mode.refreshRate))
        }
        return hdrSet to modeSet
    }

    /**
     * Undoes what the playback switched: HDR first (after its mpv, if still playing, stopped presenting HDR), then the
     * saved mode; its mpv reads the rate itself again. What doesn't go back stays recorded for a later run's recovery.
     */
    private fun restoreDisplay(engine: DisplayPlayer?) {
        holdRelease?.cancel(false)
        holdRelease = null
        val display = display ?: return
        val changed = switchedTo != null || hdrTurnedOn || switch != null
        val hdr = if (hdrTurnedOn) turnHdrOff(display, engine) else null
        val mode = if (switchedTo != null) restoreMode(display) else null
        switch?.let { left -> if (DisplayRecovery.putBack(left, display)) record(display) { DisplaySwitch(it.monitor, it.owner) } }
        this.display = null
        switch = null
        if (mode != null) engine?.setDisplayFps(null)
        if (changed) onEvent("displayRestored", mapOf("modeRestored" to mode, "hdrRestored" to hdr) + state(display).fields)
    }

    /** HDR on, recorded before Windows is asked; true when it took. */
    private fun turnHdrOn(display: MatchedDisplay): Boolean {
        record(display) { it.copy(hdr = true) }
        val set = display.setHdr(true)
        // What the display shows, not what the call answered: a refused switch can still turn HDR on (a Remote
        // Desktop session's display does), and HDR on here is this playback's (the plan enables HDR only when the
        // display had it off), to turn off again at the restore.
        hdrTurnedOn = display.hdr()?.enabled == true
        if (!hdrTurnedOn) record(display) { it.copy(hdr = false) }
        return set
    }

    /** HDR off, after [engine]'s mpv stopped presenting HDR; true when it took. */
    private fun turnHdrOff(display: MatchedDisplay, engine: DisplayPlayer?): Boolean {
        if (engine != null) {
            engine.setHdrOutput(false)
            Thread.sleep(HINT_SETTLE_MS)
        }
        val set = display.setHdr(false)
        hdrTurnedOn = display.hdr()?.enabled == true
        if (!hdrTurnedOn) record(display) { it.copy(hdr = false) }
        return set
    }

    /**
     * Switches to [target], recorded while the switch runs: a 24, 48 or 60 Hz switch has the registry hold [target] for
     * a moment ([WindowsDisplay.setMode]).
     */
    private fun setMode(display: MatchedDisplay, target: WindowsDisplay.Mode): Boolean {
        val saved = display.registryMode()
        if (saved != null) record(display) { it.copy(savedMode = saved, writtenMode = target) }
        val set = display.setMode(target)
        if (saved != null) record(display) { it.copy(savedMode = null, writtenMode = null) }
        if (set) switchedTo = target
        return set
    }

    private fun restoreMode(display: MatchedDisplay): Boolean = display.restoreMode().also { if (it) switchedTo = null }

    /**
     * Records the switch on [display]'s monitor as [change] makes it from the one recorded ([DisplayRecovery.record]),
     * before Windows is asked for it. Nothing is recorded for a monitor DisplayConfig doesn't name, whose HDR it can't
     * switch either.
     */
    private fun record(display: MatchedDisplay, change: (DisplaySwitch) -> DisplaySwitch) {
        val monitor = switch?.monitor ?: display.monitorPath() ?: return
        val next = change(switch ?: DisplaySwitch(monitor, OWNER))
        recovery.record(next)
        switch = next.takeUnless { it.isEmpty }
    }

    /** The display's mode and HDR state now, as the report shows them. */
    private class State(val current: WindowsDisplay.Mode?, val hdrEnabled: Boolean?) {
        val refreshHz: Double? get() = current?.refreshHz
        val fields: Map<String, Any?> get() = mapOf("current" to current?.toDisplayMode()?.describe(), "hdrEnabled" to hdrEnabled)
    }

    private fun state(display: MatchedDisplay) = State(display.currentMode(), display.hdr()?.enabled)

    private companion object {
        const val TAG = "display"

        /** How long a monitor takes to show a picture again after its mode or HDR state switched. */
        const val SETTLE_MS = 2_000L

        /** How often the display under the window is looked at while something plays. */
        const val WATCH_MS = 1_000L

        /** How long mpv's swapchain gets to leave HDR before the display does. */
        const val HINT_SETTLE_MS = 200L

        /** Where [DisplayRecovery] keeps its record, in `HKEY_CURRENT_USER`. */
        const val RECORD_KEY = "Software\\Tortuga\\DisplayRecovery"
        const val RECORD_VALUE = "Switched"

        /** This run, as the record names it: its process id and start time, which a reused process id doesn't share. */
        val OWNER: String = ProcessHandle.current().let { "${it.pid()}@${startMillis(it)}" }

        fun startMillis(process: ProcessHandle): Long = process.info().startInstant().map { it.toEpochMilli() }.orElse(0L)

        /** Whether the run [owner] ([OWNER]'s form) still lives. */
        fun isAlive(owner: String): Boolean {
            val pid = owner.substringBefore('@').toLongOrNull() ?: return false
            val start = owner.substringAfter('@').toLongOrNull() ?: return false
            return ProcessHandle.of(pid).map { startMillis(it) == start }.orElse(false)
        }

        /** A GDI mode as the policy sees it: its id is the GDI frequency, which [WindowsDisplay.setMode] takes back. */
        fun WindowsDisplay.Mode.toDisplayMode() = DisplayMode(id = frequency, width = width, height = height, refreshRate = refreshHz)

        fun DisplayMode.describe(): String = "${width}x$height@${"%.3f".format(java.util.Locale.ROOT, refreshRate)}"
    }
}
