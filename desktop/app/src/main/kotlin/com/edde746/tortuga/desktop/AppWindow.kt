package com.edde746.tortuga.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import com.edde746.tortuga.desktop.linux.KdeDecorationPalette
import com.edde746.tortuga.desktop.linux.WaylandOutputs
import com.edde746.tortuga.strings.T
import com.edde746.tortuga.ui.theme.TortugaColors
import dev.composedcomp.DirectCompositionCloseReason
import dev.composedcomp.DirectCompositionConfig
import dev.composedcomp.DirectCompositionWindowScope
import dev.composedcomp.DirectCompositionWindowState
import dev.composedcomp.UnsafeNativeHandleApi
import dev.composedcomp.WindowIconSize
import dev.composedcomp.WindowPlacementMode
import dev.composedcomp.WindowSystemTheme
import dev.composedcomp.runDirectCompositionWindow
import dev.edde746.desktop.DialogParent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.CountDownLatch
import kotlin.math.roundToInt

private val isWindows = System.getProperty("os.name").startsWith("Windows")
private val isLinux = System.getProperty("os.name").startsWith("Linux")

/**
 * The app's one window: a compose-dcomp window ([runDirectCompositionWindow]: Win32 and DirectComposition on Windows, a
 * native Wayland client on Linux), run by [run] on its caller's thread, which becomes the UI thread (`Dispatchers.Main`,
 * [uiThread]). It shows with its first presented frame, titled, its title bar and frame dark whatever the system's
 * mode (DWM's on Windows; KWin's decoration palette, [KdeDecorationPalette], or compose-dcomp's client-side frame
 * under Wayland), in the theme's background ([Frame]). Its content is one slot ([setContent]): the splash first, then
 * the app or the startup failure screen, in one composition. Its native window (the HWND, or the Wayland surface)
 * exists once compose-dcomp's `onReady` has run; [scope] and [awaitReady] wait for it.
 */
@OptIn(UnsafeNativeHandleApi::class)
internal class AppWindow(private val test: TestLaunch?) {
    val state = DirectCompositionWindowState(initialTitle = T.app.name, initialDarkTitleBar = true)

    private val ready = CompletableFuture<DirectCompositionWindowScope>()
    private val ended = CountDownLatch(1)
    private val slot = mutableStateOf<@Composable () -> Unit>({})

    /** The placement fullscreen leaves to: the last one the window showed in out of it, whoever entered it; the UI thread's. */
    private var beforeFullscreen = WindowPlacementMode.Normal

    /** The placement the window shows in while it isn't minimized, which a restore brings back. */
    @Volatile private var restoresTo = WindowPlacementMode.Normal

    /** Fullscreen was left while the window was minimized: Windows still restores it to fullscreen; the UI thread's. */
    private var leftFullscreenMinimized = false

    /**
     * What a close request does (on the UI thread): the start's, until the app takes it. The [reason] is the user's close,
     * or the window lost (the Wayland connection gone) or failed while running; compose-dcomp keeps the UI thread until
     * the window is closed ([close]), so the app's close runs whole for each.
     */
    @Volatile var onClose: (reason: DirectCompositionCloseReason) -> Unit = {}

    /** [close] has been asked: the window is going. */
    @Volatile var closing = false
        private set

    /** The icons the window has ([Icons]); null until they are set. */
    @Volatile var icons: WindowIcons? = null
        private set

    /** The window as compose-dcomp has it; waits until it exists. Off the UI thread, or on it once the window exists. */
    val scope: DirectCompositionWindowScope get() = ready.join()

    /** The window's HWND (Windows); waits as [scope] does. */
    val hwnd: Long get() = scope.nativeSurfaceHandle

    /** The parent of the file dialogs over the window; waits as [scope] does. */
    val dialogParent: DialogParent
        get() = scope.let { if (isWindows) DialogParent.Win32(it.nativeSurfaceHandle) else DialogParent.Wayland(it.nativeDisplayHandle, it.nativeSurfaceHandle) }

    /**
     * Borderless fullscreen on the window's monitor (Windows), the compositor's fullscreen under Wayland; minimized from
     * fullscreen too, which a restore brings back ([showsFullscreen]).
     */
    val isFullscreen: Boolean get() = showsFullscreen(state.placementMode, restoresTo)

    /** Minimized (by the user, or [minimize]): the window presents nothing. */
    val isMinimized: Boolean get() = state.placementMode == WindowPlacementMode.Minimized

    /**
     * Opens the window with a content area of [widthDp]×[heightDp] (at [pixelsPerDp] pixels a dp instead of the
     * display's scale, a test launch's `--ui-scale`), scaled down to fit: on Windows the work area (the screen without
     * its taskbar: Windows clamps a larger window to the whole screen, which puts the player's controls under the
     * taskbar), centred there; under Wayland the smallest output with room for the title bar and a panel
     * ([WaylandOutputs]: KWin maps a larger window as it is, beyond the screen), where the compositor places it.
     * Resizing stops at [MinimumWindowSize], or at the fitted size where that is smaller. Returns once the window has
     * closed; throws when it couldn't open.
     */
    fun run(widthDp: Int, heightDp: Int, pixelsPerDp: Float?) {
        val fit = if (isWindows) Win32WorkArea.fit(widthDp, heightDp, pixelsPerDp) else null
        val waylandFit = if (isLinux) WaylandOutputs.fit(widthDp, heightDp, pixelsPerDp) else null
        val config = DirectCompositionConfig(
            widthDp = fit?.widthDp ?: waylandFit?.first ?: widthDp,
            heightDp = fit?.heightDp ?: waylandFit?.second ?: heightDp,
            x = fit?.x ?: Int.MIN_VALUE,
            y = fit?.y ?: Int.MIN_VALUE,
            // The desktop entry's id (desktop/app/packaging/linux): the desktop shows the window as that entry's app.
            appId = "com.edde746.tortuga",
            // The app image's copy (packagedResources); unpacked from compose-dcomp's jar without one.
            nativeLibraryPath = System.getProperty("compose.application.resources.dir")?.let { resources ->
                Path.of(resources, "dcomp", if (isWindows) "dcomp_host.dll" else "libdcomp_host.so")
            },
        )
        test?.mark("windowStart")
        try {
            runDirectCompositionWindow(
                state = state,
                config = config,
                // An exception in Compose's frame (its layout or drawing, input) goes where an uncaught one on the UI
                // thread goes (stderr, crash reports) and the window keeps drawing; so does a failure of the window
                // while it runs, before its Failure close request. One that stops Compose's recomposer (thrown while
                // composing or in an effect) ends the window with a Failure close request, and one before onReady has
                // returned, the first frame's included, ends this call.
                exceptionHandler = { e -> Thread.currentThread().let { it.uncaughtExceptionHandler.uncaughtException(it, e) } },
                onCloseRequest = { reason -> onClose(reason) },
                onReady = { scope ->
                    // The minimum in the content's dp: the display's, whichever the window is on, or the test launch's
                    // own scale.
                    val (minWidth, minHeight) = MinimumWindowSize
                    if (pixelsPerDp == null) {
                        state.setMinMaxSizeDp(minOf(minWidth, config.widthDp), minOf(minHeight, config.heightDp))
                    } else {
                        val scale = state.dpiScale
                        state.setMinMaxSizePx(
                            minOf(minWidth * pixelsPerDp, config.widthDp * scale).roundToInt(),
                            minOf(minHeight * pixelsPerDp, config.heightDp * scale).roundToInt(),
                        )
                    }
                    if (isLinux) KdeDecorationPalette.applyDark(scope.nativeDisplayHandle, scope.nativeSurfaceHandle)
                    // Shown with its first presented frame, which may be presented already.
                    if (test != null) {
                        if (state.telemetry.composePresentCount > 0) {
                            test.mark("windowVisible")
                        } else {
                            var shown: AutoCloseable? = null
                            shown = scope.addOnFramePresentedListener {
                                test.mark("windowVisible")
                                shown?.close()
                            }
                        }
                    }
                    ready.complete(scope)
                },
            ) {
                slot.value()
                Icons()
                LaunchedEffect(Unit) {
                    snapshotFlow { state.placementMode }.filter { it != WindowPlacementMode.Minimized }.collect { mode ->
                        val leave = leftFullscreenMinimized && mode == WindowPlacementMode.Fullscreen
                        leftFullscreenMinimized = false
                        if (leave) {
                            state.placementMode = restoresTo
                        } else {
                            restoresTo = mode
                            if (mode != WindowPlacementMode.Fullscreen) beforeFullscreen = mode
                        }
                    }
                }
                if (test != null) {
                    // Marked at the next frame's start, as the report's other milestones are.
                    LaunchedEffect(Unit) {
                        withFrameNanos { }
                        test.mark("firstFrame")
                    }
                }
            }
        } finally {
            ready.completeExceptionally(IllegalStateException("the window is gone"))
            ended.countDown()
        }
    }

    /** Waits until the window exists; false when it closed or never opened. Off the UI thread. */
    fun awaitReady(): Boolean = try {
        ready.join()
        true
    } catch (_: CompletionException) {
        false
    }

    /** What the window shows from now on. On the UI thread. */
    fun setContent(content: @Composable () -> Unit) {
        slot.value = content
    }

    /** [content] over the theme's background: what shows where [content] draws nothing (a screen fading in or out). */
    @Composable
    fun Frame(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
        Box(modifier.fillMaxSize().background(TortugaColors.Background)) { content() }
    }

    /**
     * Enters or leaves fullscreen, back to the placement it had before. On the UI thread. Any placement set on a
     * minimized window shows it, so on Windows one that leaves fullscreen while minimized stays there, and gets its
     * placement once it is restored; a Wayland compositor doesn't tell of a restore.
     */
    fun setFullscreen(fullscreen: Boolean) {
        if (fullscreen == isFullscreen) return
        val mode = if (fullscreen) WindowPlacementMode.Fullscreen else beforeFullscreen
        restoresTo = mode
        leftFullscreenMinimized = isWindows && !fullscreen && isMinimized
        if (!leftFullscreenMinimized) state.placementMode = mode
    }

    /**
     * In front, restored if minimized: a later start (a link opened, the app started again) or MPRIS's Raise. Windows
     * restores a minimized window to the placement it had, fullscreen included; under Wayland a minimized window is the
     * app's own request ([minimize]), which it takes back, and the compositor lets the window come to the front only
     * with the [activationToken] the desktop gave the later start.
     */
    fun raise(activationToken: String? = null) {
        if (!isWindows && isMinimized) state.placementMode = WindowPlacementMode.Normal
        state.bringToFront(activationToken)
    }

    /**
     * Minimized at once; the window stays until [close]. Under Wayland in place of hiding while a video may still draw on
     * it: hiding unmaps the surface the video plane is a part of.
     */
    fun minimize() {
        state.placementMode = WindowPlacementMode.Minimized
    }

    /** Closes the window (on its UI thread); [run] then returns. Any thread. */
    fun close() {
        closing = true
        ready.thenAccept { it.runOnUiThread(state::close) }
    }

    /** [run] has returned: the window and its UI thread are gone. */
    val isGone: Boolean get() = ended.count == 0L

    /** Waits until [run] has returned: the window is gone. Off the UI thread. */
    fun awaitClosed() = ended.await()

    /**
     * Sets the window's icons, decoded off the UI thread, and sets them again when what chooses them changes ([icons]).
     *
     * - Windows: the mark alone (`desktop/app/icons/windows`, made by `tools/brand/brand.py`), each icon at its slot's
     *   size for the window's display scale ([WindowsIconScales]). The small icon, the title bar's (16 px at 100 %), is
     *   the cream mark: the title bar is dark in either mode. The big icon, the taskbar's and Alt+Tab's (32 px at
     *   100 %), is the mark for the taskbar's scheme ([DirectCompositionWindowState.shellTheme], Windows'
     *   `SystemUsesLightTheme`): navy on a light taskbar, cream on a dark one. A pinned zip build's taskbar button shows
     *   the exe's icon (the tile) whatever the window's, and the MSIX's the package's assets.
     * - Linux: the app icon, the desktop entry's (the tile), as the toplevel's one icon.
     */
    @Composable
    private fun Icons() {
        if (isWindows) {
            val scale = WindowsIconScales.firstOrNull { it >= state.dpiScale - 0.01f } ?: WindowsIconScales.last()
            val taskbar = if (state.shellTheme == WindowSystemTheme.Light) "light" else "dark"
            LaunchedEffect(scale, taskbar) {
                val (small, big) = withContext(Dispatchers.Default) {
                    WindowIcon.read("windows/mark-dark-${(16 * scale).roundToInt()}") to
                        WindowIcon.read("windows/mark-$taskbar-${(32 * scale).roundToInt()}")
                }
                small.setOn(state, WindowIconSize.Small)
                big.setOn(state, WindowIconSize.Big)
                icons = WindowIcons(small, big)
            }
        } else {
            LaunchedEffect(Unit) {
                val tile = withContext(Dispatchers.Default) { WindowIcon.read("tortuga") }
                tile.setOn(state, WindowIconSize.Both)
                icons = WindowIcons(tile, tile)
            }
        }
    }
}

/**
 * The display scales Windows' Settings offers, which the window's Windows icons are made for (`tools/brand/brand.py`'s
 * WINDOWS_SCALES); a window at a custom scale between two takes the larger's, which the shell scales down.
 */
private val WindowsIconScales = listOf(1f, 1.25f, 1.5f, 1.75f, 2f, 2.25f, 2.5f, 3f, 3.5f)

/** The window's icons ([AppWindow.icons]): the title bar's ([small]) and the taskbar's ([big]); one image on Linux. */
internal class WindowIcons(val small: WindowIcon, val big: WindowIcon)

/** One of the window's icons: the classpath's `icons/<name>.png`, as straight-alpha BGRA. */
internal class WindowIcon private constructor(val name: String, val width: Int, val height: Int, private val bgra: ByteArray) {
    /** Sets this image as the window's [size] icon. On the UI thread. */
    fun setOn(state: DirectCompositionWindowState, size: WindowIconSize) = state.setIconBgra(bgra, width, height, size)

    companion object {
        fun read(name: String): WindowIcon {
            val png = checkNotNull(WindowIcon::class.java.getResource("/icons/$name.png")) { "no icon icons/$name.png" }
            val image = Image.makeFromEncoded(png.readBytes())
            val info = ImageInfo(image.width, image.height, ColorType.BGRA_8888, ColorAlphaType.UNPREMUL)
            val bitmap = Bitmap().apply { allocPixels(info) }
            check(image.readPixels(bitmap, 0, 0)) { "icons/$name.png didn't decode" }
            return WindowIcon(name, info.width, info.height, checkNotNull(bitmap.readPixels(info)))
        }
    }
}

/** The process's exit code after a close for this reason: 1 when the window failed, else 0. */
internal val DirectCompositionCloseReason.exitCode: Int get() = if (this is DirectCompositionCloseReason.Failure) 1 else 0

/**
 * Whether a window in [mode] shows fullscreen: in fullscreen, or minimized from it ([restoresTo], the placement it had
 * before it was minimized), which a restore brings back.
 */
internal fun showsFullscreen(mode: WindowPlacementMode, restoresTo: WindowPlacementMode): Boolean =
    mode == WindowPlacementMode.Fullscreen || mode == WindowPlacementMode.Minimized && restoresTo == WindowPlacementMode.Fullscreen

/** Windows's work area and window frame, for [AppWindow.run]'s first size and place. */
private object Win32WorkArea {
    /** A content area of [widthDp]×[heightDp] at [x], [y] (the window's outer corner, in screen pixels). */
    class Fit(val widthDp: Int, val heightDp: Int, val x: Int, val y: Int)

    private const val SPI_GETWORKAREA = 0x0030

    /** compose-dcomp's window: WS_OVERLAPPEDWINDOW, WS_EX_NOREDIRECTIONBITMAP. */
    private const val STYLE = 0x00CF0000
    private const val EX_STYLE = 0x00200000

    private val user32 = SymbolLookup.libraryLookup("user32", Arena.global())
    private val systemParametersInfoW = user32.bind("SystemParametersInfoW", FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT))
    private val getDpiForSystem = user32.bind("GetDpiForSystem", FunctionDescriptor.of(JAVA_INT))
    private val adjustWindowRectExForDpi = user32.bind("AdjustWindowRectExForDpi", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT))

    /**
     * [widthDp]×[heightDp] at [pixelsPerDp] (the display's scale when null) scaled down to fit the primary work area with
     * the window's frame, centred in it; in the display's dp, which compose-dcomp sizes the window in.
     */
    fun fit(widthDp: Int, heightDp: Int, pixelsPerDp: Float?): Fit = Arena.ofConfined().use { a ->
        val work = a.allocate(16)
        check(systemParametersInfoW.int(SPI_GETWORKAREA, 0, work, 0) != 0) { "SystemParametersInfoW(SPI_GETWORKAREA) failed" }
        val (left, top, right, bottom) = (0..3).map { work.get(JAVA_INT, 4L * it) }
        val dpi = getDpiForSystem.int()
        val scale = dpi / 96f
        val pixels = pixelsPerDp ?: scale
        val frame = a.allocate(16)
        check(adjustWindowRectExForDpi.int(frame, STYLE, 0, EX_STYLE, dpi) != 0) { "AdjustWindowRectExForDpi failed" }
        val frameWidth = frame.get(JAVA_INT, 8) - frame.get(JAVA_INT, 0)
        val frameHeight = frame.get(JAVA_INT, 12) - frame.get(JAVA_INT, 4)
        val fit = minOf(1f, (right - left - frameWidth) / (widthDp * pixels), (bottom - top - frameHeight) / (heightDp * pixels))
        val innerWidth = (widthDp * pixels * fit).roundToInt()
        val innerHeight = (heightDp * pixels * fit).roundToInt()
        val outerWidth = innerWidth + frameWidth
        val outerHeight = innerHeight + frameHeight
        Fit((innerWidth / scale).roundToInt(), (innerHeight / scale).roundToInt(), left + (right - left - outerWidth) / 2, top + (bottom - top - outerHeight) / 2)
    }
}
