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
import dev.composedcomp.WindowPlacementMode
import dev.composedcomp.runDirectCompositionWindow
import dev.edde746.desktop.DialogParent
import kotlinx.coroutines.flow.filter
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
    val state = DirectCompositionWindowState(initialTitle = T.app.name)

    private val ready = CompletableFuture<DirectCompositionWindowScope>()
    private val ended = CountDownLatch(1)
    private val slot = mutableStateOf<@Composable () -> Unit>({})

    /** The placement fullscreen leaves to (normal or maximized); the UI thread's. */
    private var beforeFullscreen = WindowPlacementMode.Normal

    /** The placement the window shows in while it isn't minimized, which a restore brings back. */
    @Volatile private var restoresTo = WindowPlacementMode.Normal

    /**
     * What a close request does (on the UI thread): the start's, until the app takes it. The [reason] is the user's close,
     * or the window lost (the Wayland connection gone) or failed while running; compose-dcomp keeps the UI thread until
     * the window is closed ([close]), so the app's close runs whole for each.
     */
    @Volatile var onClose: (reason: DirectCompositionCloseReason) -> Unit = {}

    /** [close] has been asked: the window is going. */
    @Volatile var closing = false
        private set

    /** The window as compose-dcomp has it; waits until it exists. Off the UI thread, or on it once the window exists. */
    val scope: DirectCompositionWindowScope get() = ready.join()

    /** The window's HWND (Windows); waits as [scope] does. */
    val hwnd: Long get() = scope.hwnd

    /** The parent of the file dialogs over the window; waits as [scope] does. */
    val dialogParent: DialogParent
        get() = scope.let { if (isWindows) DialogParent.Win32(it.hwnd) else DialogParent.Wayland(it.nativeDisplayHandle, it.nativeSurfaceHandle) }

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
            title = T.app.name,
            widthDp = fit?.widthDp ?: waylandFit?.first ?: widthDp,
            heightDp = fit?.heightDp ?: waylandFit?.second ?: heightDp,
            x = fit?.x ?: Int.MIN_VALUE,
            y = fit?.y ?: Int.MIN_VALUE,
            darkTitleBar = true,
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
                // while it runs, before its Failure close request.
                exceptionHandler = { e -> Thread.currentThread().let { it.uncaughtExceptionHandler.uncaughtException(it, e) } },
                onCloseRequest = { reason -> onClose(reason) },
                onReady = { scope ->
                    // The minimum in the content's dp: the display's, or the test launch's own scale.
                    val scale = state.dpiScale
                    val pixels = pixelsPerDp ?: scale
                    val (minWidth, minHeight) = MinimumWindowSize
                    state.setMinMaxSizePx(
                        minOf(minWidth * pixels, config.widthDp * scale).roundToInt(),
                        minOf(minHeight * pixels, config.heightDp * scale).roundToInt(),
                    )
                    if (isLinux) KdeDecorationPalette.applyDark(scope.nativeDisplayHandle, scope.nativeSurfaceHandle)
                    setIcon(scope)
                    // Shown with its first presented frame, which may be presented already.
                    if (test != null) {
                        if (state.composePresentCount > 0) {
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
                LaunchedEffect(Unit) {
                    snapshotFlow { state.placementMode }.filter { it != WindowPlacementMode.Minimized }.collect { restoresTo = it }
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

    /** Enters or leaves fullscreen, back to the placement it had before. On the UI thread. */
    fun setFullscreen(fullscreen: Boolean) {
        if (fullscreen == isFullscreen) return
        if (fullscreen) beforeFullscreen = state.placementMode.takeIf { it == WindowPlacementMode.Maximized } ?: WindowPlacementMode.Normal
        val mode = if (fullscreen) WindowPlacementMode.Fullscreen else beforeFullscreen
        restoresTo = mode
        state.placementMode = mode
    }

    /**
     * In front, restored if minimized: a later start (a link opened, the app started again) or MPRIS's Raise. Windows
     * restores a minimized window to the placement it had, fullscreen included; under Wayland a minimized window is the
     * app's own request ([minimize]), which it takes back.
     */
    fun raise() {
        if (!isWindows && isMinimized) state.placementMode = WindowPlacementMode.Normal
        state.bringToFront()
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

    /** Waits until [run] has returned: the window is gone. Off the UI thread. */
    fun awaitClosed() = ended.await()

    /**
     * The title bar's and the taskbar's icon for unpackaged runs (packaged builds get theirs from the image), decoded off
     * the UI thread.
     */
    private fun setIcon(scope: DirectCompositionWindowScope) {
        val png = AppWindow::class.java.getResource("/icons/tortuga.png") ?: return
        Thread({
            val image = Image.makeFromEncoded(png.readBytes())
            val info = ImageInfo(image.width, image.height, ColorType.BGRA_8888, ColorAlphaType.UNPREMUL)
            val bitmap = Bitmap().apply { allocPixels(info) }
            if (!image.readPixels(bitmap, 0, 0)) return@Thread
            val pixels = bitmap.readPixels(info) ?: return@Thread
            scope.runOnUiThread { if (!closing) state.setIconBgra(pixels, info.width, info.height) }
        }, "window-icon").apply { isDaemon = true }.start()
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
