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
import org.junit.Assume.assumeTrue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AppWindowTest {
    /**
     * An exception in one of the window's frames is reported once, as an uncaught one, and the window goes on drawing.
     * Where compose-dcomp opens a window: Windows, or Linux in a Wayland session.
     */
    @Test
    fun theWindowDrawsOnAfterAFrameThrows() {
        val os = System.getProperty("os.name")
        assumeTrue(
            "no compose-dcomp window here",
            os.startsWith("Windows") || os.startsWith("Linux") && !System.getenv("WAYLAND_DISPLAY").isNullOrEmpty(),
        )
        val reported = CopyOnWriteArrayList<Throwable>()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> reported += e }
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
                    if (!thrown) {
                        thrown = true
                        throw IllegalStateException("a frame that throws")
                    }
                    drawnAfter.countDown()
                },
            )
        }
        var failure: Throwable? = null
        val ui = Thread({
            try {
                window.run(320, 240, pixelsPerDp = null)
            } catch (e: Throwable) {
                failure = e
            }
        }, "window")
        ui.start()
        try {
            assertTrue(window.awaitReady(), "the window didn't open: $failure")
            assertTrue(drawnAfter.await(10, TimeUnit.SECONDS), "no frame was drawn after the exception (thrown: $thrown)")
            assertEquals(1, reported.count { it.message == "a frame that throws" }, "the exception wasn't reported once: $reported")
        } finally {
            window.close()
            ui.join(10_000)
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
    }
}
