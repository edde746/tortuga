package com.edde746.tortuga.desktop.windows

import com.edde746.tortuga.desktop.windows.WindowsDisplay.Mode
import com.edde746.tortuga.playback.output.DisplayMode
import com.edde746.tortuga.playback.output.ExitRestoringOutputHost
import com.edde746.tortuga.playback.output.OutputPlan
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A player leaving a display whose mode its playback switched waits until the display is back in its own mode, so the
 * screen under it never shows in the video's.
 */
class WindowsDisplayMatchingTest {
    /** A 60 Hz monitor that also has 24 Hz; its way back to its own mode holds until [letGo]. */
    private class Monitor : MatchedDisplay {
        @Volatile var current = HZ60
        val restoring = CountDownLatch(1)
        val letGo = CountDownLatch(1)

        override val device = """\\.\DISPLAY1"""
        override fun currentMode() = current
        override fun modes() = listOf(HZ24, HZ60)
        override fun setMode(mode: Mode): Boolean {
            current = mode
            return true
        }
        override fun restoreMode(): Boolean {
            restoring.countDown()
            letGo.await()
            current = HZ60
            return true
        }
        override fun sdrWhiteNits(): Double? = null
        override fun monitorPath(): String? = null
        override fun hdr() = WindowsDisplay.Hdr(supported = false, enabled = false)
        override fun setHdr(enabled: Boolean) = false
        override fun registryMode() = HZ60
        override fun saveMode(mode: Mode) = true
    }

    private class Player : DisplayPlayer {
        @Volatile var held = false
        override fun setAudioPassthrough(enabled: Boolean) = Unit
        override fun setHdrOutput(enabled: Boolean) = Unit
        override fun holdForDisplay(held: Boolean) {
            this.held = held
        }
        override fun setDisplayFps(fps: Double?) = Unit
        override fun setSdrWhite(nits: Double?) = Unit
    }

    @Test
    fun aPlayerLeavingASwitchedModeWaitsHeldUntilTheDisplayIsBackInItsOwn() = runBlocking {
        val monitor = Monitor()
        val applied = CountDownLatch(1)
        val matching = WindowsDisplayMatching(
            window = { 1L },
            displayOf = { monitor },
            recovery = DisplayRecovery({ null }, {}, "this", { true }, { null }),
            onEvent = { name, _ -> if (name == "displayApplied") applied.countDown() },
        )
        try {
            val player = Player()
            val host = assertIs<ExitRestoringOutputHost>(matching.host(player))
            host.display()
            host.apply(film(DisplayMode(id = 24, width = 3840, height = 2160, refreshRate = 24.0)))
            assertTrue(applied.await(5, SECONDS))
            assertEquals(HZ24, monitor.current)
            assertTrue(host.modeSwitched)

            val leaving = async(Dispatchers.Default) { host.restoreBeforeExit() }
            assertTrue(monitor.restoring.await(5, SECONDS))
            assertFalse(leaving.isCompleted, "the player stays while the display goes back")
            assertTrue(player.held, "and nothing plays meanwhile")
            monitor.letGo.countDown()
            leaving.await()
            assertEquals(HZ60, monitor.current)
            assertFalse(host.modeSwitched)
        } finally {
            matching.close()
        }
    }

    @Test
    fun aPlaybackThatSwitchedNothingLeavesAtOnce() = runBlocking {
        val monitor = Monitor()
        val applied = CountDownLatch(1)
        val matching = WindowsDisplayMatching(
            window = { 1L },
            displayOf = { monitor },
            recovery = DisplayRecovery({ null }, {}, "this", { true }, { null }),
            onEvent = { name, _ -> if (name == "displayApplied") applied.countDown() },
        )
        try {
            val host = assertIs<ExitRestoringOutputHost>(matching.host(Player()))
            host.display()
            host.apply(film(mode = null))
            assertTrue(applied.await(5, SECONDS))
            assertFalse(host.modeSwitched)
        } finally {
            matching.close()
        }
    }

    private fun film(mode: DisplayMode?) = OutputPlan(
        frameRate = 24.0,
        seamlessOnly = false,
        mode = mode,
        hdr = false,
        hdrOutput = false,
        enableHdr = false,
        audioPassthrough = false,
    )

    private companion object {
        val HZ60 = Mode(3840, 2160, 60, 60.0)
        val HZ24 = Mode(3840, 2160, 24, 24.0)
    }
}
