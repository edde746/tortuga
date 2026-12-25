package com.edde746.tortuga.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import dev.composedcomp.DirectCompositionCloseReason
import dev.composedcomp.Win32PointerIcons
import dev.composedcomp.WindowPlacementMode
import dev.edde746.mpv.engine.BundledShaders
import dev.edde746.mpv.engine.PlayerEngine
import dev.edde746.mpv.engine.ShaderDirectories
import dev.edde746.mpv.engine.ShaderRenderer
import dev.edde746.mpv.engine.jvm.MpvEngineOptions
import dev.edde746.mpv.engine.jvm.MpvNatives
import dev.edde746.mpv.engine.jvm.MpvPlayerEngine
import dev.edde746.mpv.engine.jvm.MpvVideoSurface
import dev.edde746.mpv.engine.jvm.ReleaseOutcome
import dev.edde746.mpv.engine.jvm.WaylandSession
import com.edde746.tortuga.app.AppBootstrap
import com.edde746.tortuga.app.AppSession
import com.edde746.tortuga.app.BundledText
import com.edde746.tortuga.app.PlatformPlayback
import com.edde746.tortuga.app.PlayerUnavailableException
import com.edde746.tortuga.app.RootSession
import com.edde746.tortuga.app.Startup
import com.edde746.tortuga.app.StartupFailedException
import com.edde746.tortuga.crash.crashReports
import com.edde746.tortuga.data.DatabaseFactory
import com.edde746.tortuga.desktop.discord.DesktopDiscordPresence
import com.edde746.tortuga.desktop.linux.LinuxPlaybackOutput
import com.edde746.tortuga.desktop.linux.PipeWirePassthrough
import com.edde746.tortuga.desktop.players.DesktopPlayerApps
import com.edde746.tortuga.desktop.windows.WindowsAccessibility
import com.edde746.tortuga.desktop.windows.WindowsDisplayMatching
import com.edde746.tortuga.input.InputProfile
import com.edde746.tortuga.log.Log
import com.edde746.tortuga.log.appEngineLog
import com.edde746.tortuga.model.FormFactor
import com.edde746.tortuga.playback.output.PlaybackOutputHost
import com.edde746.tortuga.playback.players.PlayerAppLauncher
import com.edde746.tortuga.presentation.player.BuildDiscordConfig
import com.edde746.tortuga.presentation.player.DiscordPresenceHost
import com.edde746.tortuga.presentation.player.MediaControlsHost
import com.edde746.tortuga.presentation.player.PlayerConfig
import com.edde746.tortuga.presentation.settings.DeviceFeatures
import com.edde746.tortuga.ui.app.SaveResult
import com.edde746.tortuga.ui.app.StartingScreen
import com.edde746.tortuga.ui.app.StartupFailureScreen
import com.edde746.tortuga.ui.app.TortugaApp
import com.edde746.tortuga.ui.app.TortugaPlatform
import com.edde746.tortuga.ui.app.TortugaRoot
import com.edde746.tortuga.ui.crash.SentryReports
import com.edde746.tortuga.ui.player.LocalHiddenPointerIcon
import com.edde746.tortuga.ui.probe.LocalLayoutProbe
import com.edde746.tortuga.ui.probe.LocalStoreProbe
import com.edde746.tortuga.ui.theme.TortugaTheme
import dev.edde746.desktop.DesktopNetwork
import dev.edde746.desktop.DialogParent
import dev.edde746.desktop.DisplayAwake
import dev.edde746.desktop.SingleInstance
import dev.edde746.desktop.linux.Flatpak
import dev.edde746.desktop.linux.LinuxDisplayAwake
import dev.edde746.desktop.linux.LinuxMediaControls
import dev.edde746.desktop.windows.WindowsDisplayAwake
import dev.edde746.desktop.windows.WindowsDisplayChanges
import dev.edde746.desktop.windows.WindowsMediaControls
import io.sentry.Sentry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText
import kotlin.system.exitProcess
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val isWindows = System.getProperty("os.name").startsWith("Windows")
private val isLinux = System.getProperty("os.name").startsWith("Linux")

/**
 * The smallest content area, in dp, the window takes (a test launch's window size included; less only on a smaller
 * screen's work area): every screen is laid out for it as for the default 1280x720.
 */
internal val MinimumWindowSize = 640 to 480

/**
 * The UI thread (`Dispatchers.Main`: the window's, compose-dcomp's), as an executor: what is handed to it before the
 * window exists runs once the window does.
 */
internal val uiThread: Executor = Dispatchers.Main.asExecutor()

/**
 * The desktop app (Windows; Linux as a native Wayland client) in one window ([AppWindow]), with mpv's video under the
 * Compose layer behind the player route: the product's account shell ([TortugaRoot]). See [Cli] for its options.
 */
fun main(args: Array<String>) {
    val cli = try {
        Cli.parse(args)
    } catch (e: Cli.Error) {
        System.err.println("tortuga: ${e.message}\n\n${Cli.USAGE}")
        exitProcess(2)
    }
    runApp(cli, test = null)
}

/**
 * Runs the app with [cli]'s options: the product, or what [test] asks for instead (the harness launcher's, in
 * desktop/app/src/harness: a session of its own such as a dev session's app ([TortugaApp]), a device of its own, the
 * test report). The window runs on this thread, which becomes the UI thread, while another starts the core; returns
 * once the window has closed, and the process ends there unless the app's own close ends it ([DesktopApp.close]).
 */
internal fun runApp(cli: Cli, test: TestLaunch?) {
    val session = test?.session
    // The window is a Wayland client on Linux: in an X11 session (or none) there is no compositor to open it on.
    if (isLinux && System.getenv("WAYLAND_DISPLAY").isNullOrEmpty() && System.getenv("WAYLAND_SOCKET").isNullOrEmpty()) refuseWithoutWayland()
    // One app per data directory (SingleInstance): a later start, such as the one the OS makes for a link of the app's
    // while Tortuga runs, hands its link to the running app and exits, before it touches the database or starts the
    // test launch. A test session without a data directory has a database of its own in memory: any number run side
    // by side.
    val instance = (test?.dataDir?.toAbsolutePath() ?: DatabaseFactory.defaultDirectory().takeUnless { session != null })?.let { directory ->
        try {
            SingleInstance.claim(directory, cli.link, appName = "Tortuga", linkSchemes = Cli.LINK_SCHEMES, log = PlatformLog) ?: exitProcess(0)
        } catch (e: IOException) {
            System.err.println("tortuga: ${e.message}")
            exitProcess(1)
        }
    }
    // The system's languages, region and caption settings, before the window or the core reads them.
    Bootstrap.reportSystemInputs()
    val window = AppWindow(test)
    test?.start(window)
    // The window opens on this thread with the splash while another starts the shared core (the database, the
    // account), and DesktopApp fills it once the core is up. The product's start begins first, so the splash can name
    // its steps.
    val startup = if (session != null) null else Startup(test?.slowStartMillis ?: 0)
    val startupExit = AtomicInteger(-1)
    val startingClose = StartingClose { reason ->
        test?.event("close", mapOf("starting" to true, "reason" to reason.toString()))
        test?.finish("ok")
        startupExit.set(reason.exitCode)
        window.close()
    }
    window.onClose = startingClose::close
    window.setContent { window.Scaled(test) { StartingScreen(startup?.state?.collectAsState()?.value?.status) } }
    test?.mark("bootstrap")
    val version = DesktopApp::class.java.`package`?.implementationVersion ?: "dev"
    val start = CoreStart(cli, test, instance, startup, version, window, startingClose)
    Thread({ startCore(start) }, "bootstrap").start()
    val (width, height) = test?.windowSize ?: (1280 to 720)
    try {
        window.run(width, height, test?.uiScale)
    } catch (e: Exception) {
        // No window (no Wayland compositor, no Direct3D 12 device): no app.
        System.err.println("tortuga: the window couldn't open: ${e.message}")
        e.printStackTrace()
        exitProcess(1)
    }
    when {
        startupExit.get() >= 0 -> exitProcess(startupExit.get())
        // Ended without a close request (a WM_QUIT): the UI thread is gone, so the app's close can't run.
        !window.closing -> {
            System.err.println("tortuga: the window ended without a close request")
            exitProcess(1)
        }
    }
}

/**
 * Ends the process in a session without a Wayland compositor (X11): the window needs one. Says so on stderr and, where
 * the desktop has a notification service and `notify-send`, as a notification, since a start from the menu has no
 * terminal.
 */
private fun refuseWithoutWayland(): Nothing {
    val message = "Tortuga needs a Wayland session (KDE Plasma or GNOME on Wayland). Log out and choose a Wayland session to use it."
    System.err.println("tortuga: no Wayland session (WAYLAND_DISPLAY isn't set). $message")
    try {
        ProcessBuilder("notify-send", "--app-name=Tortuga", "--icon=com.edde746.tortuga", "Tortuga can't start", message)
            .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
            .waitFor(5, TimeUnit.SECONDS)
    } catch (_: IOException) {
        // No notify-send: stderr alone.
    }
    exitProcess(1)
}

/**
 * What closing the window does while no app has it: until [DesktopApp] takes it, and again once [DesktopApp.restart] lets
 * it go. While the core starts or Reset data sets the database aside, the user's close waits for the end of that: the
 * app that starts closes at once ([asked]), a failure ends the process. On the startup failure screen nothing is open, so
 * it ends the process there and then, as a window lost (the Wayland connection gone) or failed does at any time. [end]
 * closes the window and ends the process, once. UI thread.
 */
internal class StartingClose(private val end: (DirectCompositionCloseReason) -> Unit) {
    private var starting = true
    private var ended = false

    /** The user closed the window while the core started. */
    var asked = false
        private set

    fun close(reason: DirectCompositionCloseReason) {
        if (starting && reason == DirectCompositionCloseReason.User) {
            asked = true
        } else if (!ended) {
            ended = true
            end(reason)
        }
    }

    /** The core starts again, or its database is being set aside. */
    fun begin() {
        starting = true
    }

    /** The start, or setting the database aside, failed: the startup failure screen shows. */
    fun failed() {
        starting = false
        if (asked) close(DirectCompositionCloseReason.User)
    }
}

/** What starting the shared core takes, again after a failed start ([startCore]). */
private class CoreStart(
    val cli: Cli,
    val test: TestLaunch?,
    val instance: SingleInstance?,
    /** The product's start; null for a test session. */
    val startup: Startup?,
    val version: String,
    val window: AppWindow,
    /** What closing the window does until [DesktopApp] takes it, and again once [DesktopApp.restart] lets it go. */
    val startingClose: StartingClose,
) {
    /**
     * The link the next app follows as it shows: the one the app started with ([Cli.link]); after [DesktopApp.restart],
     * the one the ended app's root still held (a link handed over while its startup failure screen showed). UI thread.
     */
    var link: String? = cli.link
}

/**
 * Starts the shared core on this thread (`bootstrap`), then fills the window ([DesktopApp]) on the UI thread once the
 * window exists. A product whose database can't be opened ([StartupFailedException]) shows the startup failure screen
 * in the window instead, whose Retry, and Reset data once the database is set aside, start it again
 * ([startCoreAgain]).
 */
private fun startCore(start: CoreStart) {
    val test = start.test
    val session = test?.session
    val window = start.window
    val boot = try {
        session?.boot(start.version) ?: Bootstrap.product(start.version, checkNotNull(start.startup), test?.dataDir)
    } catch (e: StartupFailedException) {
        System.err.println("tortuga: the start failed: ${e.failure.error}")
        uiThread.execute {
            window.setContent {
                window.Scaled(test) {
                    // A test launch's report has the screen's controls, as it has the app's.
                    CompositionLocalProvider(LocalLayoutProbe provides test?.layoutProbe) {
                        StartupFailureScreen(
                            e.failure,
                            onRetry = { startCoreAgain(start) },
                            onReset = {
                                setDataAside(start)
                                startCoreAgain(start)
                            },
                            copy = { window.scope.setClipboardText(it) },
                            deletesDownloads = false,
                        )
                    }
                }
            }
            start.startingClose.failed()
        }
        return
    } catch (e: Exception) {
        // Without the core there is no app: the process ends with the error. The window isn't closed first: after a
        // retry it may still hold an engine that never let go of it ([DesktopApp.close]).
        System.err.println("tortuga: the start failed")
        e.printStackTrace()
        exitProcess(1)
    }
    test?.mark("bootstrapped")
    // Crash reports through Sentry's Java SDK while this device has them on: the product's to this build's endpoint, a
    // test session's to its own. They hold uncaught exceptions on any thread, and the exceptions the shared core's
    // coroutines survived; a crash in native code (libmpv) ends the JVM before any Java code runs, so none of those is
    // reported.
    SentryReports.follow(session?.crashReports(boot) ?: boot.crashReports(), boot.graph.scope) { configure ->
        Sentry.init { options -> configure(options) }
    }
    // Online or not, for the offline states and the downloads; the shared core hears it on the UI thread.
    val network = DesktopNetwork({ online -> uiThread.execute { boot.onNetworkChanged(online, metered = false) } }, PlatformLog)
    network.start()

    // The app reads the window (its HWND, the display under it) as it is made: once the window exists. Closed
    // meanwhile: the process is ending.
    if (!window.awaitReady()) return
    val app = DesktopApp(start, boot, network)
    uiThread.execute {
        if (window.closing) return@execute
        test?.mark("edt")
        if (start.startingClose.asked) app.close(0) else app.show()
    }
}

/**
 * Sets the database aside ([AppBootstrap.resetData]) for the startup failure screen's Reset data, the window's close
 * waiting meanwhile; a failure throws, and the screen says so. UI thread.
 */
private suspend fun setDataAside(start: CoreStart) {
    start.startingClose.begin()
    try {
        withContext(Dispatchers.IO) { AppBootstrap.resetData(Bootstrap.database(start.test?.dataDir)) }
    } catch (e: Exception) {
        start.startingClose.failed()
        throw e
    }
}

/** The splash in the window again (UI thread), and the core started anew on a thread of its own ([startCore]). */
private fun startCoreAgain(start: CoreStart) {
    start.startingClose.begin()
    start.window.setContent { start.window.Scaled(start.test) { StartingScreen(start.startup?.state?.collectAsState()?.value?.status) } }
    Thread({ startCore(start) }, "bootstrap").start()
}

/**
 * [content] in the window's frame ([AppWindow.Frame]) and the app's theme, at the display's scale or a test launch's own
 * ([TestLaunch.uiScale]), its text at [textScale] over the desktop's.
 */
@Composable
private fun AppWindow.Scaled(test: TestLaunch?, textScale: Float = 1f, content: @Composable () -> Unit) = Frame {
    val base = LocalDensity.current
    CompositionLocalProvider(LocalDensity provides Density(test?.uiScale ?: base.density, base.fontScale * textScale)) {
        TortugaTheme { content() }
    }
}

/**
 * The window and everything in it. Fullscreen is borderless on Windows, the compositor's under Wayland ([AppWindow]).
 * On Windows the playbacks show in the System Media Transport Controls
 * ([WindowsMediaControls]) and switch the display's mode and HDR state ([WindowsDisplayMatching]); on Linux they show
 * through MPRIS ([LinuxMediaControls]). On both the Passthrough setting reaches each playback's mpv
 * ([WindowsDisplayMatching], [LinuxPlaybackOutput]), and with the Discord setting on, the playbacks show on Discord
 * ([DesktopDiscordPresence]). A playing video keeps the display awake ([WindowsDisplayAwake], [LinuxDisplayAwake])
 * while the window isn't minimized. The app follows the link it started with ([Cli.link]) and the ones later starts hand
 * it ([SingleInstance]), bringing its window forward. Closing releases the playback and waits for mpv before the window
 * goes (Linux's video plane lives under the window's surface) and puts the display back, then exits; the end of the
 * session, which closes no window, still saves what a close does ([sessionEnd]). A start whose
 * database couldn't be opened after all shows the startup failure screen, whose Retry and Reset data release the app
 * and start the core again in the window ([restart]).
 */
private class DesktopApp(private val start: CoreStart, private val boot: AppBootstrap, private val network: DesktopNetwork) {
    private val cli = start.cli
    private val test = start.test

    /** The product's start, which its account shell finishes; null for a test session. */
    private val startup = start.startup
    private val instance = start.instance

    private val window = start.window

    /** The file dialogs over the window ([FileChoosers]). */
    private val files = FileChoosers(window)
    private val closing = AtomicBoolean(false)
    /** The engines whose mpv hasn't terminated yet: the playing one, and earlier ones still tearing down. */
    private val engines = CopyOnWriteArrayList<MpvPlayerEngine>()
    /** How many playbacks this run has had, which numbers their mpv logs; written on the main thread. */
    @Volatile private var playbacks = 0
    private var app: AppSession? = null
    private var root: RootSession? = null
    /** Windows' Text size over the desktop's scale ([readAccessibility]), which the app's text follows. Compose state. */
    private var textScale by mutableStateOf(1f)

    private val mediaControls: DesktopMediaControls? = when {
        isWindows -> WindowsMediaControls(DesktopMediaControls.artwork(boot.graph.http), { window.hwnd }, uiThread, PlatformLog)
        // The bus name under the app id, which the Flatpak's sandbox lets the app own; its desktop entry has that name.
        isLinux -> LinuxMediaControls(
            appId = "com.edde746.tortuga",
            identity = "Tortuga",
            loader = DesktopMediaControls.artwork(boot.graph.http),
            raise = window::raise,
            dispatcher = uiThread,
            log = PlatformLog,
        )
        else -> null
    }?.let { session ->
        DesktopMediaControls(session) { command -> test?.event("mediaCommand", mapOf("command" to command.toString())) }
    }
    private val displayMatching = if (isWindows) WindowsDisplayMatching({ window.hwnd }) { name, detail -> test?.event(name, detail) } else null

    /**
     * Windows' display changes and wakes from sleep: a display change lets the display matching put back what a run that
     * died left switched ([WindowsDisplayMatching.recover]); a wake reloads the playing engines' audio output
     * ([MpvPlayerEngine.onSystemResume]), which can play silence on a stale stream.
     */
    @Suppress("unused") // Kept for its listener thread.
    private val windowsEvents = if (isWindows) {
        try {
            WindowsDisplayChanges(
                onResume = { engines.forEach(MpvPlayerEngine::onSystemResume) },
                onChange = { displayMatching?.recover() },
                log = PlatformLog,
            )
        } catch (e: IllegalStateException) {
            Log.w("DesktopApp", e) { "display changes and wakes from sleep aren't followed" }
            null
        }
    } else {
        null
    }
    private val displayAwake: DisplayAwake? = when {
        isWindows -> WindowsDisplayAwake(PlatformLog)
        isLinux -> LinuxDisplayAwake("Tortuga", "Playing a video", window.dialogParent as DialogParent.Wayland, PlatformLog)
        else -> null
    }

    /**
     * Discord's Rich Presence as this build's Discord application ([BuildDiscordConfig]), or a dev session's
     * ([TestSession.discordApplicationId]); none without one: Settings offers no Discord switch and nothing connects.
     */
    private val discord = test?.session.let { if (it != null) it.discordApplicationId else BuildDiscordConfig.config.applicationId }
        ?.let { DesktopDiscordPresence(it) }

    /**
     * The device settings this desktop offers: hardware decoding everywhere; HDR and frame-rate matching where the
     * display under the window can switch them (Windows), HDR on Linux where the compositor shows an HDR video plane
     * ([LinuxPlaybackOutput]); passthrough on Windows and Linux, in the formats the output takes undecoded where Linux's
     * PipeWire says so ([PipeWirePassthrough]). Crash reporting isn't integrated. Read each time Settings asks, as the
     * window may be on another display by then.
     */
    private val deviceFeatures: DeviceFeatures
        get() = displayMatching?.features()
            ?: DeviceFeatures(hardwareDecoding = true, hdr = isLinux && WaylandSession.compositorDescribesHdr, matchFrameRate = false, audioPassthrough = isLinux)

    /**
     * Where mpv keeps the GPU shaders it compiled (`gpu-shader-cache-dir`), in the data directory's cache: a user shader
     * that took seconds to compile (ArtCNN's on Direct3D 11) loads at once from the next playback on. Compiled shaders
     * hold nothing of the user's, so a test session whose database is in memory shares the device's.
     */
    private val shaderCache: Path = Bootstrap.cacheDirectory(test?.dataDir ?: DatabaseFactory.defaultDirectory()).let { Path.of(it, "mpv-shaders") }

    private val platform = object : TortugaPlatform {
        override val formFactor = FormFactor.DESKTOP

        /** In the data directory's cache, beside [shaderCache]: this user's alone. */
        override val artworkCacheDirectory = shaderCache.resolveSibling("artwork").toFile()

        /** The OS's double-click interval, as the window reads it (Windows `GetDoubleClickTime`, the desktop's on Linux). */
        override val playerConfig = PlayerConfig.defaults(InputProfile.DESKTOP, window.state.doubleClickTimeoutMillis)

        /** False while the window is minimized (followed in [show]). */
        override var windowVisible by mutableStateOf(true)

        override val fullscreen get() = window.isFullscreen

        /** Windows: a screen reader runs (Narrator, NVDA, JAWS), read as the window comes to the front ([readAccessibility]). */
        override var assistiveTechnology by mutableStateOf(false)

        /**
         * A playback on an engine of its own. Libmpv missing from the app's mpv/ (an install missing files), or there
         * but not loading, fails with [PlayerUnavailableException]. The library is looked up before the engine loads
         * it, so a missing one fails only this play: once the engine's classes have tried to load a library and failed,
         * they stay failed until the app restarts.
         */
        override fun createPlayback(): PlatformPlayback {
            engines.removeIf { it.awaitReleased(Duration.ZERO) == ReleaseOutcome.RELEASED }
            try {
                MpvNatives.library
            } catch (e: IllegalArgumentException) {
                throw PlayerUnavailableException(e)
            }
            playbacks++
            // Every playback gets its own engine; a later one logs next to the first (each starts its log file anew).
            val mpvLog = cli.mpvLog?.let { if (playbacks == 1) it else it.resolveSibling("${it.fileName.toString().substringBeforeLast('.')}-$playbacks.log") }
            // The engine's TLS roots are its default: the JDK's and the system's, as the app's HTTP client trusts.
            val mpv = try {
                MpvPlayerEngine(
                    MpvEngineOptions {
                        log = appEngineLog
                        logFile = mpvLog
                        shaderCache = this@DesktopApp.shaderCache
                        extraOptions = cli.mpvOptions
                        if (isLinux) passthroughCodecs = PipeWirePassthrough::codecs
                    },
                )
            } catch (e: LinkageError) {
                // Its class initialisation failed loading the library (a broken file, a dependency missing), or failed
                // at an earlier play.
                throw PlayerUnavailableException(e)
            }
            engines += mpv
            test?.onEngine(mpv, playbacks)
            return object : PlatformPlayback {
                override val engine: PlayerEngine = mpv
                override val hardwareDecoder = mpv.hardwareDecoder
                override val mediaControls: MediaControlsHost? = this@DesktopApp.mediaControls
                override val output: PlaybackOutputHost? = displayMatching?.host(mpv) ?: if (isLinux) LinuxPlaybackOutput(mpv) else null

                /** Plain-text subtitles keep to the window, their place on the desktop, not to the picture. */
                override val subtitleMargins = true

                override fun keepDisplayAwake(awake: Boolean) {
                    displayAwake?.keepAwake(awake)
                }
            }
        }

        @Composable
        override fun VideoSurface(engine: PlayerEngine, modifier: Modifier) = MpvVideoSurface(engine as MpvPlayerEngine, window.scope, modifier)

        override fun deviceFeatures(): DeviceFeatures = this@DesktopApp.deviceFeatures

        override val discordPresence: DiscordPresenceHost? = this@DesktopApp.discord

        /**
         * mpv, VLC and the other players found here, and programs as custom players ([DesktopPlayerApps]). None inside
         * the Flatpak: its sandbox sees no host programs and can't start them.
         */
        override val playerApps: PlayerAppLauncher? = if (isWindows || (isLinux && !Flatpak.sandboxed)) DesktopPlayerApps(observer = test?.playerApps) else null

        override fun setFullscreen(fullscreen: Boolean) {
            val before = test?.frameRect(window)
            window.setFullscreen(fullscreen)
            test?.event(
                "fullscreen",
                mapOf(
                    "fullscreen" to window.isFullscreen, "frameBefore" to before, "frameAfter" to test.frameRect(window),
                    "monitor" to test.monitorRect(window),
                ),
            )
        }

        /** The system browser ([browse]); false where it doesn't take [url], and the app offers it to a phone instead. */
        override fun openUrl(url: String): Boolean = browse(url)

        // The window's clipboard has no sensitive flag: a secret is copied as any other text (AppPlatform.setClipboardText).
        // A clipboard the OS refuses (another app holds it) is left as it is.
        override fun setClipboardText(text: String, sensitive: Boolean) {
            window.scope.setClipboardText(text)
        }

        override fun chooseFolder(title: String, initial: String?, onChosen: (String) -> Unit, onFailed: (portal: Boolean) -> Unit) =
            files.chooseDirectory(title, initial, onChosen, failed = { onFailed(isLinux) })

        override val hasFileDialogs = true

        /**
         * The bundled shaders in the app's resources folder's shaders/ (`compose.application.resources.dir`), the
         * imported ones in shaders/ beside the database (a test session without a data directory, whose database is in
         * memory, imports into a temporary folder), ambient lighting's in the cache beside [shaderCache]. Windows renders
         * through libplacebo (`gpu-next`), Linux's video plane through mpv's renderer on OpenGL ES, whose failing compute
         * shaders (NVScaler's, ArtCNN's) it doesn't offer.
         */
        override val shaderFiles = System.getProperty("compose.application.resources.dir")?.let { resources ->
            val data = test?.dataDir ?: DatabaseFactory.defaultDirectory().takeUnless { test?.session != null }
                ?: Files.createTempDirectory("tortuga-shaders")
            val renderer = if (isWindows) ShaderRenderer.LIBPLACEBO else ShaderRenderer.OPENGL_ES
            ShaderDirectories(
                renderer,
                BundledShaders.Directory(Path.of(resources, "shaders").toString()),
                cacheDirectory = shaderCache.resolveSibling("shader-files").toString(),
                customDirectory = data.resolve("shaders").toString(),
            )
        }

        override fun saveFile(fileName: String, text: String, done: (SaveResult) -> Unit) = files.saveTextFile(fileName, text, done)

        override fun openFile(opened: (name: String, text: String) -> Unit, failed: () -> Unit) = files.openTextFile(opened, failed)

        /**
         * The files under [folder] in the app's resources folder (`compose.application.resources.dir`, which the
         * packaged app, Gradle's run task and the harness launcher's argfile set), at any depth.
         */
        override fun bundledTexts(folder: String): List<BundledText> {
            val root = System.getProperty("compose.application.resources.dir")?.let { Path.of(it, folder) }
            if (root == null || !root.isDirectory()) return emptyList()
            return Files.walk(root).use { paths ->
                paths.filter { it.isRegularFile() }.map { BundledText(root.relativize(it).invariantSeparatorsPathString, it.readText()) }.toList()
            }.sortedBy { it.path }
        }

        override fun exit() = close(0)
    }

    fun show() {
        test?.mark("appCreated")
        val session = test?.session
        val content: @Composable () -> Unit = if (session != null) {
            val app = session.app(boot, platform)
            this.app = app
            ({ TortugaApp(app, platform) })
        } else {
            val root = RootSession(
                graph = boot.graph,
                account = checkNotNull(boot.account),
                sync = checkNotNull(boot.sync),
                signIn = DesktopSignInPlatform(test?.signInBrowser),
                platform = platform,
                startup = checkNotNull(startup),
            )
            this.root = root
            ({ TortugaRoot(root, platform, onRetry = { restart(resetData = false) }, onReset = { restart(resetData = true) }) })
        }
        test?.onShow(window, files, root, app) { close(0) }

        // Closing is the app's from now on, no longer the start's.
        window.onClose = { reason -> close(reason.exitCode) }
        Runtime.getRuntime().addShutdownHook(sessionEnd)
        val state = window.state
        watching = boot.graph.scope.launch(Dispatchers.Main) {
            // Minimized, the app is in the background (sync stops its periodic pulls, playback still pushes) and the
            // player lets the display sleep (TortugaPlatform.windowVisible). What the window went through before: it
            // opened while the core started.
            launch {
                val minimized = snapshotFlow { state.placementMode == WindowPlacementMode.Minimized }
                platform.windowVisible = state.placementMode != WindowPlacementMode.Minimized
                if (platform.windowVisible) boot.onForeground()
                minimized.drop(1).collect { iconified ->
                    platform.windowVisible = !iconified
                    if (iconified) boot.onBackground() else boot.onForeground()
                }
            }
            // The desktop's foreground: sync and the trackers catch up when the window comes back (sync pulls only when
            // its last pull is a minute old, so switching windows costs nothing), and the OS's accessibility settings
            // are read again, as the user may have changed them meanwhile.
            launch {
                snapshotFlow { state.isFocused }.drop(1).filter { it }.collect {
                    boot.onForeground()
                    readAccessibility()
                }
            }
        }
        readAccessibility()
        val shown = test?.content(content) ?: content
        window.setContent {
            if (test != null) LaunchedEffect(test) { test.watchStartup() }
            window.Scaled(test, textScale) {
                CompositionLocalProvider(
                    LocalLayoutProbe provides test?.layoutProbe,
                    LocalStoreProbe provides test?.storeProbe,
                    LocalHiddenPointerIcon provides Win32PointerIcons.None,
                    content = shown,
                )
            }
        }
        test?.mark("contentSet")
        start.link?.let(::openLink)
        instance?.receiveStarts { start ->
            uiThread.execute {
                window.raise(start.activationToken)
                start.link?.let(::openLink)
            }
        }
    }

    /** The window's minimized and focus states followed ([show]) until [restart]. */
    private var watching: Job? = null

    /** Follows a link the OS opened Tortuga with ([Cli.link], or a later start's): the product's root, or the test session's app. */
    private fun openLink(url: String) {
        val root = root
        if (root != null) root.openUrl(url) else app?.openIncomingLink(url)
    }

    /**
     * Windows' accessibility settings ([WindowsAccessibility]): whether a screen reader runs, for the player
     * ([TortugaPlatform.assistiveTechnology]), and the text size ([textScale]). Nothing elsewhere. On the UI thread.
     */
    private fun readAccessibility() {
        if (!isWindows) return
        platform.assistiveTechnology = WindowsAccessibility.screenReader()
        textScale = WindowsAccessibility.textScale()
    }

    /** What a quit owes has run ([shutdown]), or nothing is owed ([restart]). */
    private val settled = CompletableDeferred<Unit>()

    /** The playback's last progress and the trackers' stop (bounded: [RootSession.shutdown], [AppSession.shutdown]). */
    private suspend fun shutdown() {
        try {
            app?.shutdown()
            root?.shutdown()
        } finally {
            settled.complete(Unit)
        }
    }

    /**
     * The JVM's shutdown hook. The end of the session (Windows' sign-out, shutdown and restart, which compose-dcomp
     * turns into a TERM, or a TERM itself) asks no window to close, so what a quit owes runs here, on the UI thread,
     * which goes on meanwhile: for 4 s, as Windows gives an app about 5. [close]'s own exit finds it done.
     */
    private val sessionEnd = Thread({
        // Without its UI thread nothing can run any more.
        if (!window.isGone) {
            if (closing.compareAndSet(false, true)) {
                test?.event("sessionEnd")
                boot.graph.scope.launch { shutdown() }
            }
            runBlocking { withTimeoutOrNull(4.seconds) { settled.await() } }
            test?.finish("ok")
        }
    }, "session-end")

    /**
     * Ends the playback (the engine terminates on its own thread; the display restore is queued), waits for mpv, the
     * display, and what the quit owes first ([shutdown]), then exits with [code].
     */
    fun close(code: Int) {
        if (!closing.compareAndSet(false, true)) return
        test?.event("close")
        // A start from now on waits for this process to end and is the next app.
        instance?.stop()
        // Undispatched: the playback stops now, before the engines are awaited.
        boot.graph.scope.launch(start = CoroutineStart.UNDISPATCHED) { shutdown() }
        Thread({
            val began = System.nanoTime()
            val released = releasePlayback()
            test?.event("released", mapOf("terminated" to released, "engines" to playbacks, "ms" to (System.nanoTime() - began) / 1_000_000))
            test?.finish(if (released) "ok" else "terminate-timeout")
            runBlocking { settled.await() }
            // An engine that never let go (ABANDONED, or still PENDING) leaves its video output on the window, so the
            // window stays as it is, showing, until the process ends: on Wayland closing or hiding it destroys the
            // surface the video plane is attached to. Only a window every engine let go of is closed, and before the
            // exit.
            if (released) {
                window.close()
                window.awaitClosed()
            }
            network.close()
            boot.close()
            instance?.close()
            exitProcess(code)
        }, "shutdown").start()
    }

    /**
     * The startup failure screen's Retry, and its Reset data ([resetData]: the database set aside once the core is
     * closed; a failure throws, and the screen says so): releases what this app holds as [close] does, keeping the
     * window and the data directory, then starts the core again ([startCoreAgain]), whose app follows the link this
     * one's root still held ([CoreStart.link]). UI thread.
     */
    private suspend fun restart(resetData: Boolean) {
        if (closing.compareAndSet(false, true)) {
            start.startingClose.begin()
            window.onClose = start.startingClose::close
            watching?.cancel()
            start.link = root?.waitingLink
            app?.close()
            root?.close()
            settled.complete(Unit)
            withContext(Dispatchers.IO) {
                releasePlayback()
                network.close()
                boot.close()
            }
        }
        if (resetData) setDataAside(start)
        startCoreAgain(start)
    }

    /**
     * Waits for mpv and the display to be released and closes the desktop's integrations and the file dialogs; whether
     * every engine let go of the window ([ReleaseOutcome.RELEASED]). One that didn't is logged with its outcome: the
     * window then must stay showing, neither closed nor hidden ([close]).
     */
    private fun releasePlayback(): Boolean {
        val held = engines.map { it.awaitReleased(10.seconds) }.filter { it != ReleaseOutcome.RELEASED }
        if (held.isNotEmpty()) System.err.println("tortuga: mpv kept the window after 10 s (${held.joinToString()}); keeping it showing")
        val released = held.isEmpty()
        displayMatching?.close()
        mediaControls?.close()
        discord?.close()
        displayAwake?.close()
        files.close()
        return released
    }
}
