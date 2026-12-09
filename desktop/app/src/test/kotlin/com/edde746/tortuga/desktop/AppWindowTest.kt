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
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.draw.drawBehind
import org.junit.Assume.assumeFalse
import java.awt.EventQueue
import java.awt.GraphicsEnvironment
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertTrue

class AppWindowTest {
    /** An exception in one of the window's frames is reported as an uncaught one, and the window goes on drawing. */
    @Test
    fun theWindowDrawsOnAfterAFrameThrows() {
        assumeFalse("no display", GraphicsEnvironment.isHeadless())
        val reported = CopyOnWriteArrayList<Throwable>()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> reported += e }
        val drawnAfter = CountDownLatch(1)
        var thrown = false
        var window: ComposeWindow? = null
        try {
            EventQueue.invokeAndWait {
                val opened = appWindow()
                window = opened
                opened.setSize(200, 200)
                opened.setContent {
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
                opened.isVisible = true
            }
            assertTrue(drawnAfter.await(10, TimeUnit.SECONDS), "no frame was drawn after the exception (thrown: $thrown)")
            assertTrue(reported.any { it.message == "a frame that throws" }, "the exception wasn't reported: $reported")
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
            EventQueue.invokeAndWait { window?.dispose() }
        }
    }
}
