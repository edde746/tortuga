package com.edde746.tortuga.desktop.harness

import com.edde746.tortuga.desktop.bind
import com.edde746.tortuga.desktop.int
import java.awt.Component
import java.awt.Window
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import javax.swing.JFrame

/**
 * The app's windows as the OS has them, for the test report: on Windows their frames and monitors in physical pixels,
 * whether DWM draws their chrome dark and the process's handle counts (the libmpv handle leak check), from Win32; on
 * Linux AWT's bounds, which are the compositor's pixels, and nothing of the chrome (a Wayland window's decoration
 * palette can't be read back).
 */
internal object WindowProbe {
    private val isWindows = System.getProperty("os.name").startsWith("Windows")

    /**
     * [window]'s outer rect `[x, y, width, height]`. On Linux a fullscreen window has no decorations while AWT keeps the
     * windowed insets, so its frame is its content area then.
     */
    fun frameRect(window: Window, fullscreen: Boolean): List<Int> = when {
        isWindows -> Win32.windowRect(Win32.hwnd(window))
        fullscreen && window is JFrame -> contentRect(window) ?: window.bounds.list()
        else -> window.bounds.list()
    }

    /**
     * The content area (what Compose draws, inside the frame's decorations) `[x, y, width, height]` on Linux, where
     * AWT's pixels are the screen's; null on Windows, whose AWT coordinates are scaled (its frame comes from Win32).
     */
    fun contentRect(window: JFrame): List<Int>? {
        if (isWindows || !window.isShowing) return null
        val pane = window.contentPane
        val origin = pane.locationOnScreen
        return listOf(origin.x, origin.y, pane.width, pane.height)
    }

    /** The monitor under [window], `[x, y, width, height]`. */
    fun monitorRect(window: Window): List<Int> =
        if (isWindows) Win32.monitorRect(Win32.hwnd(window)) else window.graphicsConfiguration.bounds.list()

    /** Whether DWM draws [window]'s title bar and frame dark; null off Windows. */
    fun darkChrome(window: Window): Boolean? = if (isWindows) Win32.darkFrame(Win32.hwnd(window)) else null

    /** The process's kernel, GDI and USER handle counts on Windows; empty elsewhere. */
    fun handleCounts(): Map<String, Int> = if (isWindows) Win32.handleCounts() else emptyMap()

    private fun java.awt.Rectangle.list() = listOf(x, y, width, height)

    private object Win32 {
        private val user32 = SymbolLookup.libraryLookup("user32", Arena.global())
        private val kernel32 = SymbolLookup.libraryLookup("kernel32", Arena.global())
        private val dwmapi = SymbolLookup.libraryLookup("dwmapi", Arena.global())
        private val getWindowRect = user32.bind("GetWindowRect", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS))
        private val monitorFromWindow = user32.bind("MonitorFromWindow", FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT))
        private val getMonitorInfoW = user32.bind("GetMonitorInfoW", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS))
        private val getGuiResources = user32.bind("GetGuiResources", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT))
        private val getCurrentProcess = kernel32.bind("GetCurrentProcess", FunctionDescriptor.of(ADDRESS))
        private val getProcessHandleCount = kernel32.bind("GetProcessHandleCount", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS))
        private val dwmGetWindowAttribute = dwmapi.bind("DwmGetWindowAttribute", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT))

        private const val MONITOR_DEFAULTTONEAREST = 2

        /** DWMWA_USE_IMMERSIVE_DARK_MODE: 20 since Windows 10 20H1, 19 on the builds before it. */
        private val DARK_MODE_ATTRIBUTES = intArrayOf(20, 19)

        // AWT's peer of a window and its HWND, through the JDK's internals the app's JVM flags export.
        private val componentAccessor = Class.forName("sun.awt.AWTAccessor").getMethod("getComponentAccessor").invoke(null)
        private val getPeer = Class.forName("sun.awt.AWTAccessor\$ComponentAccessor").getMethod("getPeer", Component::class.java)
        private val getHWnd = Class.forName("sun.awt.windows.WComponentPeer").getMethod("getHWnd")

        fun hwnd(window: Window): MemorySegment {
            val peer = checkNotNull(getPeer.invoke(componentAccessor, window)) { "window ${window.name} has no native window" }
            return MemorySegment.ofAddress(getHWnd.invoke(peer) as Long)
        }

        fun windowRect(hwnd: MemorySegment): List<Int> = Arena.ofConfined().use { a ->
            val rect = a.allocate(16)
            check(getWindowRect.int(hwnd, rect) != 0) { "GetWindowRect failed" }
            rect.list()
        }

        fun monitorRect(hwnd: MemorySegment): List<Int> = Arena.ofConfined().use { a ->
            val monitor = monitorFromWindow.invokeWithArguments(hwnd, MONITOR_DEFAULTTONEAREST) as MemorySegment
            val info = a.allocate(40) // MONITORINFO: cbSize, rcMonitor, rcWork, dwFlags
            info.set(JAVA_INT, 0, 40)
            check(getMonitorInfoW.int(monitor, info) != 0) { "GetMonitorInfoW failed" }
            info.asSlice(4, 16).list()
        }

        fun darkFrame(hwnd: MemorySegment): Boolean = Arena.ofConfined().use { a ->
            val value = a.allocate(JAVA_INT)
            check(DARK_MODE_ATTRIBUTES.any { dwmGetWindowAttribute.int(hwnd, it, value, 4) == 0 }) {
                "Windows can't say whether the window's frame is dark (DwmGetWindowAttribute)"
            }
            value.get(JAVA_INT, 0) != 0
        }

        fun handleCounts(): Map<String, Int> = Arena.ofConfined().use { a ->
            val process = getCurrentProcess.invokeWithArguments() as MemorySegment
            val count = a.allocate(JAVA_INT)
            check(getProcessHandleCount.int(process, count) != 0) { "GetProcessHandleCount failed" }
            mapOf("kernel" to count.get(JAVA_INT, 0), "gdi" to getGuiResources.int(process, 0), "user" to getGuiResources.int(process, 1))
        }

        /** A `RECT` (left, top, right, bottom) as `[x, y, width, height]`. */
        private fun MemorySegment.list(): List<Int> {
            val left = get(JAVA_INT, 0)
            val top = get(JAVA_INT, 4)
            return listOf(left, top, get(JAVA_INT, 8) - left, get(JAVA_INT, 12) - top)
        }
    }
}
