package com.edde746.tortuga.desktop.windows

import com.edde746.tortuga.desktop.windows.WindowsDisplay.Mode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class DisplayRecoveryTest {
    private val tv = """\\?\DISPLAY#SAM7356#5&2b4bc4d0&0&UID4352#{e6f07b5f-ee97-4a90-b076-33f57bf4eaa7}"""
    private val desk = """\\?\DISPLAY#GSM5B7F#5&2b4bc4d0&0&UID4353#{e6f07b5f-ee97-4a90-b076-33f57bf4eaa7}"""
    private val uhd60 = Mode(3840, 2160, 60, 60.0)
    private val uhd24 = Mode(3840, 2160, 24, 24.0)

    private class Display(var hdrOn: Boolean, var registry: Mode?) : RecoverableDisplay {
        val calls = mutableListOf<String>()
        override fun hdr() = WindowsDisplay.Hdr(supported = true, enabled = hdrOn)
        override fun setHdr(enabled: Boolean): Boolean {
            calls += "hdr $enabled"
            hdrOn = enabled
            return true
        }
        override fun registryMode() = registry
        override fun saveMode(mode: Mode): Boolean {
            calls += "save ${mode.frequency}"
            registry = mode
            return true
        }
    }

    private class Store(var text: String?)

    private fun recovery(store: Store, owner: String = "this", alive: Set<String> = setOf("this"), displays: Map<String, RecoverableDisplay> = emptyMap()) =
        DisplayRecovery({ store.text }, { store.text = it }, owner, { it in alive }, { displays[it] })

    @Test
    fun aRunThatDiedHasItsHdrTurnedOffAndItsRecordCleared() {
        val display = Display(hdrOn = true, registry = uhd60)
        val store = Store(DisplayRecovery.encode(listOf(DisplaySwitch(tv, "dead", hdr = true))))
        val recovered = recovery(store, displays = mapOf(tv to display)).recover()
        assertEquals(listOf("hdr false"), display.calls)
        assertEquals(1, recovered.size)
        assertNull(store.text)
    }

    @Test
    fun aSwitchOfARunThatLivesIsLeftAlone() {
        val display = Display(hdrOn = true, registry = uhd60)
        val switches = listOf(DisplaySwitch(tv, "this", hdr = true), DisplaySwitch(desk, "other", hdr = true))
        val store = Store(DisplayRecovery.encode(switches))
        val recovered = recovery(store, alive = setOf("this", "other"), displays = mapOf(tv to display, desk to display)).recover()
        assertEquals(emptyList(), recovered)
        assertEquals(emptyList(), display.calls)
        assertEquals(switches, DisplayRecovery.decode(store.text))
    }

    /** What the user set since the run died stays: HDR they turned off is left off, a mode they saved is kept. */
    @Test
    fun whatTheDisplayNoLongerShowsIsNotPutBack() {
        val display = Display(hdrOn = false, registry = Mode(2560, 1440, 144, 144.0))
        val store = Store(DisplayRecovery.encode(listOf(DisplaySwitch(tv, "dead", hdr = true, savedMode = uhd60, writtenMode = uhd24))))
        recovery(store, displays = mapOf(tv to display)).recover()
        assertEquals(emptyList(), display.calls)
        assertNull(store.text)
    }

    /** A run that died while the registry held the 24 Hz it wrote leaves the user's 60 Hz back in it. */
    @Test
    fun aRegistryStillHoldingTheWrittenModeGetsTheUsersModeBack() {
        val display = Display(hdrOn = false, registry = uhd24)
        val store = Store(DisplayRecovery.encode(listOf(DisplaySwitch(tv, "dead", savedMode = uhd60, writtenMode = uhd24))))
        recovery(store, displays = mapOf(tv to display)).recover()
        assertEquals(listOf("save 60"), display.calls)
        assertEquals(uhd60, display.registry)
        assertNull(store.text)
    }

    @Test
    fun aMonitorNotConnectedKeepsItsRecordUntilItIs() {
        val switch = DisplaySwitch(tv, "dead", hdr = true)
        val store = Store(DisplayRecovery.encode(listOf(switch)))
        assertEquals(emptyList(), recovery(store).recover())
        assertEquals(listOf(switch), DisplayRecovery.decode(store.text))
        val display = Display(hdrOn = true, registry = uhd60)
        assertEquals(listOf(switch), recovery(store, displays = mapOf(tv to display)).recover())
        assertFalse(display.hdrOn)
        assertNull(store.text)
    }

    @Test
    fun aRunRecordsItsOwnSwitchInPlaceAndForgetsItOnceEmpty() {
        val other = DisplaySwitch(desk, "dead", hdr = true)
        val store = Store(DisplayRecovery.encode(listOf(other)))
        val recovery = recovery(store)
        recovery.record(DisplaySwitch(tv, "this", hdr = true))
        recovery.record(DisplaySwitch(tv, "this", hdr = true, savedMode = uhd60, writtenMode = uhd24))
        assertEquals(listOf(other, DisplaySwitch(tv, "this", hdr = true, savedMode = uhd60, writtenMode = uhd24)), DisplayRecovery.decode(store.text))
        recovery.record(DisplaySwitch(tv, "this"))
        assertEquals(listOf(other), DisplayRecovery.decode(store.text))
    }
}
