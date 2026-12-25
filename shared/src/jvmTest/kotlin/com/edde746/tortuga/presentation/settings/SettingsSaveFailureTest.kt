package com.edde746.tortuga.presentation.settings

import com.edde746.tortuga.app.testGraph
import com.edde746.tortuga.data.DatabaseFactory
import com.edde746.tortuga.data.LocalData
import com.edde746.tortuga.data.sync.HybridClock
import com.edde746.tortuga.model.FormFactor
import com.edde746.tortuga.strings.T
import java.nio.file.Files
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** Settings changes the database refuses, as on a full disk (a trigger that aborts each write stands for one). */
class SettingsSaveFailureTest {
    @Test
    fun aChangeThatCantBeStoredGoesBackAndTheNoticeSaysSo() = runTest {
        val directory = Files.createTempDirectory("tortuga-settings")
        val file = directory.resolve("tortuga.db")
        val data = LocalData(DatabaseFactory(file), { 1_790_000_000_000L }, StandardTestDispatcher(testScheduler), HybridClock.DEFAULT_MAX_DRIFT_MILLIS)
        val graph = testGraph(data)
        try {
            val profile = data.profiles.create("Ann", null)
            val host = object : AppearanceSettingsHost {
                override fun interfaceLanguageChanged(tag: String?) = Unit
            }
            val appearance = graph.appearanceSettingsStore(profile.id, kids = false, host)
            val features = DeviceFeatures(hardwareDecoding = true, hdr = false, matchFrameRate = false, audioPassthrough = true)
            val device = graph.deviceSettingsStore(profile.id, { features }, FormFactor.HANDHELD)
            runCurrent()
            DriverManager.getConnection("jdbc:sqlite:$file").use { other ->
                for (table in listOf("setting", "device_setting")) {
                    other.createStatement().use {
                        it.execute("CREATE TRIGGER refuse_$table BEFORE INSERT ON $table BEGIN SELECT RAISE(ABORT, 'database or disk is full'); END")
                    }
                }
            }

            appearance.toggle("hideWatched", true)
            assertTrue(appearance.state.value.hideWatched.checked, "the switch moves at once")
            runCurrent()
            assertFalse(appearance.state.value.hideWatched.checked, "and goes back to what is stored")
            assertEquals(T.settings.saveFailed, graph.menuNotices.value[profile.id])

            graph.menuNotices.value = emptyMap()
            val crashReports = device.state.value.crashReports.checked
            device.toggle("crashReports", !crashReports)
            runCurrent()
            assertEquals(crashReports, device.state.value.crashReports.checked)
            assertEquals(T.settings.saveFailed, graph.menuNotices.value[profile.id], "a device setting's too")
        } finally {
            graph.close()
            directory.toFile().deleteRecursively()
        }
    }
}
