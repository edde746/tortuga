package com.edde746.tortuga.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.window.WindowExceptionHandler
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
import dev.edde746.mpv.engine.jvm.WaylandWindow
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
import com.edde746.tortuga.strings.T
import com.edde746.tortuga.ui.app.SaveResult
import com.edde746.tortuga.ui.app.StartingScreen
import com.edde746.tortuga.ui.app.StartupFailureScreen
import com.edde746.tortuga.ui.app.TortugaApp
import com.edde746.tortuga.ui.app.TortugaPlatform
import com.edde746.tortuga.ui.app.TortugaRoot
import com.edde746.tortuga.ui.crash.SentryReports
import com.edde746.tortuga.ui.probe.LocalLayoutProbe
import com.edde746.tortuga.ui.probe.LocalStoreProbe
import com.edde746.tortuga.ui.theme.TortugaColors
import com.edde746.tortuga.ui.theme.TortugaTheme
import dev.edde746.desktop.DesktopNetwork
import dev.edde746.desktop.DesktopWindow
import dev.edde746.desktop.DisplayAwake
import dev.edde746.desktop.SingleInstance
import dev.edde746.desktop.linux.Flatpak
import dev.edde746.desktop.linux.LinuxDisplayAwake
import dev.edde746.desktop.linux.LinuxMediaControls
import dev.edde746.desktop.windows.WindowsDisplayAwake
import dev.edde746.desktop.windows.WindowsDisplayChanges
import dev.edde746.desktop.windows.WindowsMediaControls
import io.sentry.Sentry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.Color
import java.awt.Dimension
import java.awt.Frame
import java.awt.GraphicsEnvironment
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import javax.imageio.ImageIO
import javax.swing.JFrame
import javax.swing.SwingUtilities
import javax.swing.WindowConstants
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText
import kotlin.math.roundToInt
import kotlin.system.exitProcess
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

private val isWindows = System.getProperty("os.name").startsWith("Windows")
private val isLinux = System.getProperty("os.name").startsWith("Linux")

/**
 * The smallest content area, in dp, the window takes (a test launch's window size included; less only on a smaller
 * screen's work area): every screen is laid out for it as for the default 1280x720.
 */
internal val MinimumWindowSize = 640 to 480

/**
 * The desktop app (Windows; Linux natively on Wayland) in one window, with mpv's video under the Compose layer behind
 * the player route: the product's account shell ([TortugaRoot]). See [Cli] for its options.
 */
fun main(args: Array<String>) {
    // Before anything touches AWT: in a Wayland session AWT runs on JetBrains Runtime's Wayland toolkit, the window is
    // a WaylandWindow and video shows on the engine's video plane (it fails here, naming what the JVM lacks).
    WaylandSession.useNativeToolkit()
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
 * test report). Returns once the window and the core are on their way; the UI thread fills the window.
 */
internal fun runApp(cli: Cli, test: TestLaunch?) {
    val session = test?.session
    // One app per data directory (SingleInstance): a later start, such as the one the OS makes for a stremio: link
    // while Tortuga runs, hands its link to the running app and exits, before it touches the database or starts the
    // test launch. A test session without a data directory has a database of its own in memory: any number run side
    // by side.
    val instance = (test?.dataDir?.toAbsolutePath() ?: DatabaseFactory.defaultDirectory().takeUnless { session != null })?.let { directory ->
        try {
            SingleInstance.claim(directory, cli.link, appName = "Tortuga", linkScheme = "stremio:", log = PlatformLog) ?: exitProcess(0)
        } catch (e: IOException) {
            System.err.println("tortuga: ${e.message}")
            exitProcess(1)
        }
    }
    // Windows: Compose draws over mpv's child window through Skiko's DirectComposition swapchain. Must be set before
    // any Compose/Skiko class initializes.
    if (isWindows) System.setProperty("compose.interop.blending", "true")
    // Where Compose draws nothing (the frames before its first, a screen fading in or out, a screen after the player),
    // the window under its swapchain shows on Windows. AWT paints Skiko's canvas window with its background colour
    // (black: Compose asks for a transparent one) only while background erasing is on; Skiko turns it off unless told
    // otherwise, which left the look and feel's light grey or the video host's last pixels there.
    if (isWindows) System.setProperty("skiko.rendering.noerasebackground", "false")
    if (isLinux && !System.getProperty("java.vm.vendor").orEmpty().contains("JetBrains")) {
        System.err.println("tortuga: warning: not running on JetBrains Runtime; without its Wayland toolkit the window shows no video. Start Tortuga with JetBrains Runtime 25, which the Flatpak bundles.")
    }
    // Every window's title bar and frame dark, whatever the system's light or dark mode, from its first frame: DWM's
    // on Windows and the X hints in an X11 session (DesktopWindow), KWin's decoration palette in a Wayland session.
    SwingUtilities.invokeLater {
        DesktopWindow.useChrome(dark = true, log = PlatformLog)
        WaylandSession.useChrome(dark = true)
    }

    // The system's languages, region and caption settings, before the window or the core reads them.
    Bootstrap.reportSystemInputs()
    test?.start()
    // The window opens on the UI thread with the splash while this thread starts the shared core (the database, the
    // account), and DesktopApp fills it once the core is up: the UI thread runs the two in order. The product's start
    // begins first, so the splash can name its steps.
    val startup = if (session != null) null else Startup(test?.slowStartMillis ?: 0)
    lateinit var window: JFrame
    SwingUtilities.invokeLater {
        test?.mark("windowStart")
        window = openWindow(test?.windowSize, startup, test)
        test?.mark("windowVisible")
    }
    test?.mark("bootstrap")
    val version = DesktopApp::class.java.`package`?.implementationVersion ?: "dev"
    startCore(CoreStart(cli, test, instance, startup, version) { window })
}

/** What starting the shared core takes, again after a failed start ([startCore]). */
private class CoreStart(
    val cli: Cli,
    val test: TestLaunch?,
    val instance: SingleInstance?,
    /** The product's start; null for a test session. */
    val startup: Startup?,
    val version: String,
    /** The window [openWindow] opened, once it has (the UI thread). */
    val window: () -> JFrame,
)

/**
 * Starts the shared core on this thread, then fills the window ([DesktopApp]) on the UI thread. A product whose database
 * can't be opened ([StartupFailedException]) shows the startup failure screen in the window instead, whose Retry, and
 * Reset data once the database is set aside, start it again ([startCoreAgain]).
 */
private fun startCore(start: CoreStart) {
    val test = start.test
    val session = test?.session
    val boot = try {
        session?.boot(start.version) ?: Bootstrap.product(start.version, checkNotNull(start.startup), test?.dataDir)
    } catch (e: StartupFailedException) {
        System.err.println("tortuga: the start failed: ${e.failure.error}")
        SwingUtilities.invokeLater {
            start.window().setScaledContent {
                // A test launch's report has the screen's controls, as it has the app's.
                CompositionLocalProvider(LocalLayoutProbe provides test?.layoutProbe) {
                    StartupFailureScreen(
                        e.failure,
                        onRetry = { startCoreAgain(start) },
                        onReset = {
                            withContext(Dispatchers.IO) { AppBootstrap.resetData(Bootstrap.database(test?.dataDir)) }
                            startCoreAgain(start)
                        },
                        copy = { Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(it), null) },
                    )
                }
            }
        }
        return
    } catch (e: Exception) {
        // Without the core there is no app: the process ends with the error. The window isn't disposed first: after a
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
    val network = DesktopNetwork({ online -> SwingUtilities.invokeLater { boot.onNetworkChanged(online, metered = false) } }, PlatformLog)
    network.start()

    SwingUtilities.invokeLater {
        test?.mark("edt")
        DesktopApp(start, boot, network).show()
    }
}

/** The splash in the window again (UI thread), and the core started anew on a thread of its own ([startCore]). */
private fun startCoreAgain(start: CoreStart) {
    start.window().setScaledContent { StartingScreen(start.startup?.state?.collectAsState()?.value?.status) }
    Thread({ startCore(start) }, "bootstrap").start()
}

/** [content] in the window, in the app's theme, at the desktop's scale ([DesktopWindow.uiScale]). */
private fun JFrame.setScaledContent(content: @Composable () -> Unit) = setComposeContent {
    val base = LocalDensity.current
    CompositionLocalProvider(LocalDensity provides Density(base.density * DesktopWindow.uiScale, base.fontScale)) {
        TortugaTheme { content() }
    }
}

/**
 * The app's window: in a Wayland session a [WaylandWindow], under whose surface the engine shows video
 * ([MpvVideoSurface]); elsewhere a [ComposeWindow] (in an X11 session it shows no video: every playback fails, saying
 * video needs a Wayland session). Its Compose frames report an exception (in layout, drawing or input) where an
 * uncaught one on the UI thread goes (stderr, crash reports) and go on drawing: thrown on, it would end the window's
 * frame loop, leaving a window that never paints again while the app runs on.
 */
@OptIn(ExperimentalComposeUiApi::class)
internal fun appWindow(): JFrame {
    val handler = WindowExceptionHandler { e -> Thread.currentThread().let { it.uncaughtExceptionHandler.uncaughtException(it, e) } }
    return if (WaylandSession.active) {
        WaylandWindow(log = appEngineLog).apply { compose.exceptionHandler = handler }
    } else {
        ComposeWindow().apply { exceptionHandler = handler }
    }
}

/** Sets [content] as the Compose content of an [appWindow]. */
internal fun JFrame.setComposeContent(content: @Composable () -> Unit) = when (this) {
    is WaylandWindow -> setContent(content)
    is ComposeWindow -> setContent { content() }
    else -> throw IllegalArgumentException("${javaClass.name} is no app window")
}

/** The window's HWND on Windows, where the [appWindow] is a [ComposeWindow]. */
private val JFrame.windowHandle: Long get() = (this as ComposeWindow).windowHandle

/**
 * The window, with the splash ([StartingScreen], naming [startup]'s step; a test session's has none; its first frame is
 * [test]'s `firstFrame`): the theme's background (what Swing paints where the window grows before Compose catches up,
 * and under a Wayland window's Compose; the look and feel's light grey otherwise), a 16:9 content area (or [windowSize])
 * scaled down to fit the screen's work area (the screen without its taskbar or panels: Windows clamps a larger frame to
 * the whole screen, which puts the player's controls under the taskbar), shown and in front. The frame is sized once
 * the peer exists and its insets are known (pack() would use Compose's intrinsic size). AWT scales on Windows and on
 * Wayland; under X11 Compose applies the desktop's scale itself ([DesktopWindow.uiScale]). Resizing stops at
 * [MinimumWindowSize], or at the fitted size on a work area smaller than that. Closing it does nothing until
 * [DesktopApp] takes it, and fills it.
 */
private fun openWindow(windowSize: Pair<Int, Int>?, startup: Startup?, test: TestLaunch?): JFrame {
    val window = appWindow()
    val scale = DesktopWindow.uiScale
    window.title = T.app.name
    window.background = Color(TortugaColors.Background.toArgb())
    window.contentPane.background = window.background
    // Packaged builds get their icon from nativeDistributions; this covers the title bar and taskbar of `run`.
    DesktopApp::class.java.getResource("/icons/tortuga.png")?.let { window.iconImage = ImageIO.read(it) }
    window.defaultCloseOperation = WindowConstants.DO_NOTHING_ON_CLOSE
    window.addNotify()
    val insets = window.insets
    val frameWidth = insets.left + insets.right
    val frameHeight = insets.top + insets.bottom
    val (width, height) = windowSize ?: (1280 to 720)
    val workArea = GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds
    val fit = minOf(1f, (workArea.width - frameWidth) / (width * scale), (workArea.height - frameHeight) / (height * scale))
    val contentWidth = (width * scale * fit).roundToInt()
    val contentHeight = (height * scale * fit).roundToInt()
    val (minWidth, minHeight) = MinimumWindowSize
    window.minimumSize = Dimension(
        minOf((minWidth * scale).roundToInt(), contentWidth) + frameWidth,
        minOf((minHeight * scale).roundToInt(), contentHeight) + frameHeight,
    )
    window.setSize(contentWidth + frameWidth, contentHeight + frameHeight)
    window.setLocationRelativeTo(null)
    window.isVisible = true
    window.toFront()
    window.setScaledContent {
        StartingScreen(startup?.state?.collectAsState()?.value?.status)
        // Marked at the next frame's start, as the report's other milestones are.
        if (test != null) LaunchedEffect(test) { withFrameNanos { }; test.mark("firstFrame") }
    }
    return window
}

/**
 * The window and everything in it. Borderless fullscreen goes through [DesktopWindow] (Win32 on Windows),
 * never AWT's exclusive fullscreen. On Windows the playbacks show in the System Media Transport Controls
 * ([WindowsMediaControls]) and switch the display's mode and HDR state ([WindowsDisplayMatching]); on Linux they show
 * through MPRIS ([LinuxMediaControls]). On both the Passthrough setting reaches each playback's mpv
 * ([WindowsDisplayMatching], [LinuxPlaybackOutput]), and with the Discord setting on, the playbacks show on Discord
 * ([DesktopDiscordPresence]). A playing video keeps the display awake ([WindowsDisplayAwake], [LinuxDisplayAwake])
 * while the window isn't minimized. The app follows the `stremio:` link it started with and the ones later starts hand
 * it ([SingleInstance]), bringing its window forward. Closing releases the playback and waits for mpv before the window
 * goes (Linux's video plane lives under the window's surface) and puts the display back, then exits. A start whose
 * database couldn't be opened after all shows the startup failure screen, whose Retry and Reset data release the app
 * and start the core again in the window ([restart]).
 */
private class DesktopApp(private val start: CoreStart, private val boot: AppBootstrap, private val network: DesktopNetwork) {
    private val cli = start.cli
    private val test = start.test

    /** The product's start, which its account shell finishes; null for a test session. */
    private val startup = start.startup
    private val instance = start.instance

    /** The window [openWindow] opened. */
    private val window = start.window()
    private val desktop = DesktopWindow(window)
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
        isWindows -> DesktopMediaControls(
            WindowsMediaControls(DesktopMediaControls.artwork(boot.graph.http), { window.windowHandle }, log = PlatformLog),
        ) { command -> test?.event("mediaCommand", mapOf("command" to command.toString())) }
        // The bus name under the app id, which the Flatpak's sandbox lets the app own; its desktop entry has that name.
        isLinux -> DesktopMediaControls(
            LinuxMediaControls(
                appId = "com.edde746.tortuga",
                identity = "Tortuga",
                loader = DesktopMediaControls.artwork(boot.graph.http),
                raise = { SwingUtilities.invokeLater { window.toFront(); window.requestFocus() } },
                log = PlatformLog,
            ),
        ) { command -> test?.event("mediaCommand", mapOf("command" to command.toString())) }
        else -> null
    }
    private val displayMatching = if (isWindows) WindowsDisplayMatching({ window.windowHandle }) { name, detail -> test?.event(name, detail) } else null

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
        isWindows -> WindowsDisplayAwake()
        isLinux -> LinuxDisplayAwake(application = "Tortuga", reason = "Playing a video", log = PlatformLog)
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
     * PipeWire says so ([PipeWirePassthrough]). Crash reporting isn't integrated. Detected when Settings first shows.
     */
    private val deviceFeatures by lazy {
        displayMatching?.features()
            ?: DeviceFeatures(hardwareDecoding = true, hdr = isLinux && WaylandSession.compositorDescribesHdr, matchFrameRate = false, audioPassthrough = isLinux)
    }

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

        override val playerConfig = PlayerConfig.defaults(InputProfile.DESKTOP, doubleClickIntervalMillis())

        /** False while the window is minimized (the listener in [show]). */
        override var windowVisible by mutableStateOf(true)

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
        override fun VideoSurface(engine: PlayerEngine, modifier: Modifier) = MpvVideoSurface(engine as MpvPlayerEngine, window, modifier)

        override fun deviceFeatures(): DeviceFeatures = this@DesktopApp.deviceFeatures

        override val discordPresence: DiscordPresenceHost? = this@DesktopApp.discord

        /**
         * mpv, VLC and the other players found here, and programs as custom players ([DesktopPlayerApps]). None inside
         * the Flatpak: its sandbox sees no host programs and can't start them.
         */
        override val playerApps: PlayerAppLauncher? = if (isWindows || (isLinux && !Flatpak.sandboxed)) DesktopPlayerApps(observer = test?.playerApps) else null

        override fun setFullscreen(fullscreen: Boolean) {
            val before = test?.frameRect(window, desktop)
            desktop.setFullscreen(fullscreen)
            test?.event(
                "fullscreen",
                mapOf(
                    "fullscreen" to desktop.isFullscreen, "frameBefore" to before, "frameAfter" to test.frameRect(window, desktop),
                    "monitor" to test.monitorRect(window),
                ),
            )
        }

        /** The system browser ([browse]); false where it doesn't take [url], and the app offers it to a phone instead. */
        override fun openUrl(url: String): Boolean = browse(url)

        // AWT has no sensitive flag: a secret is copied as any other text (AppPlatform.setClipboardText).
        override fun setClipboardText(text: String, sensitive: Boolean) =
            Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)

        override fun chooseFolder(title: String, initial: String?, onChosen: (String) -> Unit) = chooseDirectory(window, title, initial, onChosen)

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

        override fun saveFile(fileName: String, text: String, done: (SaveResult) -> Unit) = saveTextFile(window, fileName, text, done)

        override fun openFile(opened: (name: String, text: String) -> Unit, failed: () -> Unit) = openTextFile(window, opened, failed)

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
        test?.onShow(window, desktop, root, app) { close(0) }

        val scale = DesktopWindow.uiScale
        window.addWindowListener(windowListener)
        // What the window went through before the listener: it opened while the core started.
        platform.windowVisible = window.extendedState and Frame.ICONIFIED == 0
        if (platform.windowVisible) boot.onForeground()
        readAccessibility()
        window.setComposeContent {
            if (test != null) LaunchedEffect(test) { test.watchStartup() }
            val base = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(base.density * scale, base.fontScale * textScale),
                LocalLayoutProbe provides test?.layoutProbe,
                LocalStoreProbe provides test?.storeProbe,
                content = content,
            )
        }
        test?.mark("contentSet")
        cli.link?.let(::openLink)
        instance?.receive { link ->
            SwingUtilities.invokeLater {
                raise()
                link?.let(::openLink)
            }
        }
    }

    private val windowListener = object : WindowAdapter() {
        override fun windowClosing(e: WindowEvent) = close(0)

        // The desktop's foreground: sync and the trackers catch up when the window comes back (sync pulls only when its
        // last pull is a minute old, so switching windows costs nothing), and the OS's accessibility settings are read
        // again, as the user may have changed them meanwhile.
        override fun windowActivated(e: WindowEvent) {
            boot.onForeground()
            readAccessibility()
        }

        // Minimized, the app is in the background (sync stops its periodic pulls, playback still pushes) and the player
        // lets the display sleep (TortugaPlatform.windowVisible).
        override fun windowIconified(e: WindowEvent) {
            platform.windowVisible = false
            boot.onBackground()
        }

        override fun windowDeiconified(e: WindowEvent) {
            platform.windowVisible = true
            boot.onForeground()
        }
    }

    /** Follows a link the OS opened Tortuga with ([Cli.link], or a later start's): the product's root, or the test session's app. */
    private fun openLink(url: String) {
        val root = root
        if (root != null) root.openUrl(url) else app?.openIncomingLink(url)
    }

    /** The window in front, restored if minimized: a later start (a link opened, the app started again) comes here. */
    private fun raise() {
        if (window.extendedState and Frame.ICONIFIED != 0) window.extendedState = window.extendedState and Frame.ICONIFIED.inv()
        window.toFront()
        window.requestFocus()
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

    /**
     * Ends the playback (the engine terminates on its own thread; the display restore is queued), waits for mpv, the
     * display, and what the quit owes first, the playback's last progress and the trackers' stop (bounded:
     * [RootSession.shutdown], [AppSession.shutdown]), then exits with [code].
     */
    fun close(code: Int) {
        if (!closing.compareAndSet(false, true)) return
        test?.event("close")
        // A start from now on waits for this process to end and is the next app.
        instance?.stop()
        // Undispatched: the playback stops now, before the engines are awaited.
        val teardown = boot.graph.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            app?.shutdown()
            root?.shutdown()
        }
        Thread({
            val began = System.nanoTime()
            val released = releasePlayback()
            test?.event("released", mapOf("terminated" to released, "engines" to playbacks, "ms" to (System.nanoTime() - began) / 1_000_000))
            test?.finish(if (released) "ok" else "terminate-timeout")
            runBlocking { teardown.join() }
            // An engine that never let go (ABANDONED, or still PENDING) leaves its video output on the window, so the
            // window stays as it is, displayable and showing, until the process ends: on Wayland disposing or hiding it
            // destroys the surface the video plane is attached to. Only a window every engine let go of is disposed,
            // and before the exit: JetBrains Runtime's Wayland toolkit disposes a window still displayable at exit from
            // its shutdown hook, off the event thread, which Compose refuses (IllegalStateException).
            if (released) SwingUtilities.invokeAndWait { window.dispose() }
            network.close()
            boot.close()
            instance?.close()
            exitProcess(code)
        }, "shutdown").start()
    }

    /**
     * The startup failure screen's Retry, and its Reset data ([resetData]: the database set aside once the core is
     * closed; a failure throws, and the screen says so): releases what this app holds as [close] does, keeping the
     * window and the data directory, then starts the core again ([startCoreAgain]). UI thread.
     */
    private suspend fun restart(resetData: Boolean) {
        if (closing.compareAndSet(false, true)) {
            window.removeWindowListener(windowListener)
            app?.close()
            root?.close()
            withContext(Dispatchers.IO) {
                releasePlayback()
                network.close()
                boot.close()
            }
        }
        if (resetData) withContext(Dispatchers.IO) { AppBootstrap.resetData(Bootstrap.database(test?.dataDir)) }
        startCoreAgain(start)
    }

    /**
     * Waits for mpv and the display to be released and closes the desktop's integrations; whether every engine let go of
     * the window ([ReleaseOutcome.RELEASED]). One that didn't is logged with its outcome: the window then must stay
     * displayable and showing, neither disposed nor hidden ([close]).
     */
    private fun releasePlayback(): Boolean {
        val held = engines.map { it.awaitReleased(10.seconds) }.filter { it != ReleaseOutcome.RELEASED }
        if (held.isNotEmpty()) System.err.println("tortuga: mpv kept the window after 10 s (${held.joinToString()}); keeping it showing")
        val released = held.isEmpty()
        displayMatching?.close()
        mediaControls?.close()
        discord?.close()
        displayAwake?.close()
        return released
    }

    companion object {
        /** The OS double-click interval (Windows `GetDoubleClickTime`, the desktop's setting on Linux). */
        private fun doubleClickIntervalMillis(): Long =
            (Toolkit.getDefaultToolkit().getDesktopProperty("awt.multiClickInterval") as? Int)?.toLong() ?: 500L
    }
}
