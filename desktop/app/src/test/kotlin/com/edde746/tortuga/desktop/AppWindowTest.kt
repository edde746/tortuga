package com.edde746.tortuga.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import dev.composedcomp.DirectCompositionCloseReason
import org.junit.Assume.assumeTrue
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AppWindowTest {
    /**
     * The window closed while the core starts waits for the start, or for the database being set aside; on the startup
     * failure screen it ends the app at once, and a window lost ends it at any time.
     */
    @Test
    fun aCloseBeforeTheAppShowsWaitsForTheStartAndEndsAFailedOne() {
        val ends = mutableListOf<DirectCompositionCloseReason>()
        val user = DirectCompositionCloseReason.User

        val whileStarting = StartingClose { ends += it }
        whileStarting.close(user)
        assertTrue(whileStarting.asked && ends.isEmpty(), "the start goes on")
        whileStarting.failed()
        assertEquals(listOf<DirectCompositionCloseReason>(user), ends, "the failed start ends as asked")

        ends.clear()
        val onFailure = StartingClose { ends += it }
        onFailure.failed()
        assertEquals(emptyList(), ends, "the failure screen stays")
        onFailure.begin()
        onFailure.close(user)
        assertEquals(emptyList(), ends, "not while Reset data moves the database")
        onFailure.failed()
        onFailure.close(user)
        assertEquals(listOf<DirectCompositionCloseReason>(user), ends, "once")
    }

    /**
     * An exception in a frame of the open window is reported once, as an uncaught one, and the window goes on drawing.
     * Where compose-dcomp opens a window: Windows, or Linux in a Wayland session.
     */
    @Test
    fun theWindowDrawsOnAfterAFrameThrows() {
        assumeTrue("no compose-dcomp window here", isWindows || os.startsWith("Linux") && !System.getenv("WAYLAND_DISPLAY").isNullOrEmpty())
        val reported = CopyOnWriteArrayList<Throwable>()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> reported += e }
        val throwNext = AtomicBoolean()
        val drawnAfter = CountDownLatch(1)
        var thrown = false
        val window = AppWindow(test = null)
        window.setContent {
            // A new frame, and a new draw, every frame.
            var tick by remember { mutableIntStateOf(0) }
            LaunchedEffect(Unit) { while (true) withFrameNanos { tick++ } }
            Box(
                Modifier.fillMaxSize().drawBehind {
                    tick
                    if (throwNext.getAndSet(false)) {
                        thrown = true
                        throw IllegalStateException("a frame that throws")
                    }
                    if (thrown) drawnAfter.countDown()
                },
            )
        }
        try {
            window.open {
                throwNext.set(true)
                assertTrue(drawnAfter.await(10, TimeUnit.SECONDS), "no frame was drawn after the exception (thrown: $thrown)")
                assertEquals(1, reported.count { it.message == "a frame that throws" }, "the exception wasn't reported once: $reported")
            }
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
    }

    /**
     * Windows: the window's icons are the mark at the sizes Windows asks for at the window's DPI (`SM_CXSMICON`, the
     * title bar's; `SM_CXICON`, the taskbar's), the title bar's cream (the dark title bar's), the taskbar's for the
     * taskbar's scheme (`SystemUsesLightTheme`): navy on a light taskbar, cream on a dark one. At a scale Windows'
     * Settings offers.
     */
    @Test
    fun theWindowsIconsAreTheMarkForTheScaleAndTheTaskbar() {
        assumeTrue("not Windows", isWindows)
        val light = systemUsesLightTheme()
        assumeTrue("SystemUsesLightTheme unset", light != null)
        val window = AppWindow(test = null)
        window.open {
            val until = System.nanoTime() + 10_000_000_000L
            while (window.icons == null && System.nanoTime() < until) Thread.sleep(50)
            val icons = assertNotNull(window.icons, "no icons were set")
            val user32 = SymbolLookup.libraryLookup("user32", Arena.global())
            val dpi = user32.bind("GetDpiForWindow", FunctionDescriptor.of(JAVA_INT, JAVA_LONG)).int(window.hwnd)
            val metric = user32.bind("GetSystemMetricsForDpi", FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT))
            val small = metric.int(49, dpi) // SM_CXSMICON
            val big = metric.int(11, dpi) // SM_CXICON
            assertEquals("windows/mark-dark-$small", icons.small.name)
            assertEquals(small to small, icons.small.width to icons.small.height)
            assertEquals("windows/mark-${if (light == true) "light" else "dark"}-$big", icons.big.name)
            assertEquals(big to big, icons.big.width to icons.big.height)
        }
    }

    private val os = System.getProperty("os.name")
    private val isWindows = os.startsWith("Windows")

    /** HKCU's `SystemUsesLightTheme` (the taskbar's and Start's scheme), as `reg` reads it; null when unset. */
    private fun systemUsesLightTheme(): Boolean? {
        val reg = ProcessBuilder("reg", "query", "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize", "/v", "SystemUsesLightTheme")
            .redirectErrorStream(true).start()
        val out = reg.inputStream.bufferedReader().readText()
        if (reg.waitFor() != 0) return null
        return Regex("SystemUsesLightTheme\\s+REG_DWORD\\s+0x([0-9a-fA-F]+)").find(out)?.groupValues?.get(1)?.toInt(16)?.let { it != 0 }
    }

    /** Runs the window on a thread of its own, the UI thread, and [checks] once it is ready; closes it after. */
    private fun AppWindow.open(checks: () -> Unit) {
        var failure: Throwable? = null
        val ui = Thread({
            try {
                run(320, 240, pixelsPerDp = null)
            } catch (e: Throwable) {
                failure = e
            }
        }, "window")
        ui.start()
        try {
            assertTrue(awaitReady(), "the window didn't open: $failure")
            checks()
        } finally {
            close()
            ui.join(10_000)
        }
    }
}
