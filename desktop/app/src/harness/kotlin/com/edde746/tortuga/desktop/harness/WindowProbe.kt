package com.edde746.tortuga.desktop.harness

import com.edde746.tortuga.desktop.AppWindow
import com.edde746.tortuga.desktop.bind
import com.edde746.tortuga.desktop.int
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_BYTE
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.invoke.MethodHandle

/**
 * The app's window as the OS has it, for the test report, in physical pixels. On Windows its frame and monitor,
 * whether DWM draws its chrome dark, the dialog it owns and the process's handle counts (the libmpv handle leak check),
 * from Win32 on its HWND. Under Wayland a client never learns its window's position, its output or its decoration's
 * look, so there the frame is the content area at 0, 0 (the compositor draws the decorations; the harness reads the
 * frame from KWin) and the rest is unknown.
 */
internal object WindowProbe {
    private val isWindows = System.getProperty("os.name").startsWith("Windows")

    /** [window]'s outer rect `[x, y, width, height]`. */
    fun frameRect(window: AppWindow): List<Int> = if (isWindows) Win32.windowRect(window.hwnd) else content(window)

    /** [window]'s content area (what Compose draws) under Wayland, where the report's probes are relative to it; null on Windows. */
    fun contentRect(window: AppWindow): List<Int>? = if (isWindows) null else content(window)

    /**
     * The area Compose lays out, as compose-dcomp has it (`[x, y, width, height]`, screen pixels; at 0, 0 under Wayland):
     * fullscreen it is the monitor, maximized it is within the frame.
     */
    fun clientRect(window: AppWindow): List<Int> = window.scope.getClientRectScreenPx().let { (left, top, right, bottom) -> listOf(left, top, right - left, bottom - top) }

    private fun content(window: AppWindow): List<Int> = window.state.sizePx.let { listOf(0, 0, it.width, it.height) }

    /** The monitor under [window]; null under Wayland. */
    fun monitorRect(window: AppWindow): List<Int>? = if (isWindows) Win32.monitorRect(window.hwnd) else null

    /** Whether DWM draws [window]'s title bar and frame dark; null under Wayland. */
    fun darkChrome(window: AppWindow): Boolean? = if (isWindows) Win32.darkFrame(window.hwnd) else null

    /**
     * The dialog open over [window] (Windows: the enabled popup its HWND owns, `GetWindow(GW_ENABLEDPOPUP)`, such as a
     * file dialog, `#32770`): its title, its window class, its frame, whether it is the foreground window, whether its
     * chrome is dark and, for a file dialog, the text of its file-name field (its first edit control: a save's proposed
     * name, or what was typed); null while none is, and always under Wayland.
     */
    fun dialog(window: AppWindow): Map<String, Any?>? = if (isWindows) Win32.popup(window.hwnd) else null

    /** The process's kernel, GDI and USER handle counts on Windows; empty elsewhere. */
    fun handleCounts(): Map<String, Int> = if (isWindows) Win32.handleCounts() else emptyMap()

    private object Win32 {
        private val user32 = SymbolLookup.libraryLookup("user32", Arena.global())
        private val kernel32 = SymbolLookup.libraryLookup("kernel32", Arena.global())
        private val dwmapi = SymbolLookup.libraryLookup("dwmapi", Arena.global())
        private val getWindowRect = user32.bind("GetWindowRect", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS))
        private val monitorFromWindow = user32.bind("MonitorFromWindow", FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT))
        private val getMonitorInfoW = user32.bind("GetMonitorInfoW", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS))
        private val getWindow = user32.bind("GetWindow", FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT))
        private val findWindowExW = user32.bind("FindWindowExW", FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS))
        private val getWindowTextW = user32.bind("GetWindowTextW", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT))
        private val getClassNameW = user32.bind("GetClassNameW", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT))
        private val getForegroundWindow = user32.bind("GetForegroundWindow", FunctionDescriptor.of(ADDRESS))
        private val isWindowVisible = user32.bind("IsWindowVisible", FunctionDescriptor.of(JAVA_INT, ADDRESS))
        private val getGuiResources = user32.bind("GetGuiResources", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT))
        private val getCurrentProcess = kernel32.bind("GetCurrentProcess", FunctionDescriptor.of(ADDRESS))
        private val getProcessHandleCount = kernel32.bind("GetProcessHandleCount", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS))
        private val dwmGetWindowAttribute = dwmapi.bind("DwmGetWindowAttribute", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT))

        private const val MONITOR_DEFAULTTONEAREST = 2
        private const val GW_ENABLEDPOPUP = 6

        /** DWMWA_USE_IMMERSIVE_DARK_MODE: 20 since Windows 10 20H1, 19 on the builds before it. */
        private val DARK_MODE_ATTRIBUTES = intArrayOf(20, 19)

        fun windowRect(hwnd: Long): List<Int> = Arena.ofConfined().use { a ->
            val rect = a.allocate(16)
            check(getWindowRect.int(MemorySegment.ofAddress(hwnd), rect) != 0) { "GetWindowRect failed" }
            rect.list()
        }

        fun monitorRect(hwnd: Long): List<Int> = Arena.ofConfined().use { a ->
            val monitor = monitorFromWindow.invokeWithArguments(MemorySegment.ofAddress(hwnd), MONITOR_DEFAULTTONEAREST) as MemorySegment
            val info = a.allocate(40) // MONITORINFO: cbSize, rcMonitor, rcWork, dwFlags
            info.set(JAVA_INT, 0, 40)
            check(getMonitorInfoW.int(monitor, info) != 0) { "GetMonitorInfoW failed" }
            info.asSlice(4, 16).list()
        }

        fun darkFrame(hwnd: Long): Boolean = Arena.ofConfined().use { a ->
            val value = a.allocate(JAVA_INT)
            check(DARK_MODE_ATTRIBUTES.any { dwmGetWindowAttribute.int(MemorySegment.ofAddress(hwnd), it, value, 4) == 0 }) {
                "Windows can't say whether the window's frame is dark (DwmGetWindowAttribute)"
            }
            value.get(JAVA_INT, 0) != 0
        }

        fun popup(owner: Long): Map<String, Any?>? {
            val popup = getWindow.invokeWithArguments(MemorySegment.ofAddress(owner), GW_ENABLEDPOPUP) as MemorySegment
            if (popup.address() == 0L || popup.address() == owner) return null
            val className = text(getClassNameW, popup)
            val foreground = (getForegroundWindow.invokeWithArguments() as MemorySegment).address()
            return linkedMapOf(
                "title" to text(getWindowTextW, popup),
                "class" to className,
                "frame" to windowRect(popup.address()),
                "active" to (foreground == popup.address()),
                "darkChrome" to runCatching { darkFrame(popup.address()) }.getOrNull(),
                "fileName" to if (className == "#32770") firstEdit(popup)?.let { text(getWindowTextW, it) } else null,
            )
        }

        /**
         * The first visible edit control under [parent], depth first in the order Windows keeps its children (the order
         * EnumChildWindows walks): a file dialog's file-name field, inside its combo box.
         */
        private fun firstEdit(parent: MemorySegment): MemorySegment? {
            var child = MemorySegment.NULL
            while (true) {
                child = findWindowExW.invokeWithArguments(parent, child, MemorySegment.NULL, MemorySegment.NULL) as MemorySegment
                if (child.address() == 0L) return null
                if (isWindowVisible.int(child) == 0) continue
                if (text(getClassNameW, child) == "Edit") return child
                firstEdit(child)?.let { return it }
            }
        }

        /** A window's text or class name through [call] (`GetWindowTextW`, `GetClassNameW`). */
        private fun text(call: MethodHandle, hwnd: MemorySegment): String = Arena.ofConfined().use { a ->
            val buffer = a.allocate(1024)
            val n = call.int(hwnd, buffer, 512)
            String(buffer.asSlice(0, 2L * n).toArray(JAVA_BYTE), Charsets.UTF_16LE)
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
