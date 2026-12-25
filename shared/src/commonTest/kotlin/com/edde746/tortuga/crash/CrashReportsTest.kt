@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.edde746.tortuga.crash

import com.edde746.tortuga.app.BuildFlavor
import com.edde746.tortuga.data.LocalData
import com.edde746.tortuga.data.inMemoryDatabase
import com.edde746.tortuga.data.settings.DeviceSetting
import com.edde746.tortuga.data.sync.HybridClock
import com.edde746.tortuga.model.FormFactor
import com.edde746.tortuga.presentation.settings.DeviceFeatures
import com.edde746.tortuga.presentation.settings.DeviceSettingsStore
import com.edde746.tortuga.sync.api.DevicePlatform
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

class CrashReportsTest {
    private val dsn = "https://public@crashes.example/1"

    private fun TestScope.data() = LocalData(
        inMemoryDatabase(), { 1_790_000_000_000L },
        StandardTestDispatcher(testScheduler), HybridClock.DEFAULT_MAX_DRIFT_MILLIS,
    )

    @Test
    fun reportsGoToTheDsnWhileTheDeviceSettingIsOn() = runTest {
        val data = data()
        val reports = CrashReports(data.deviceSettings, dsn, "tortuga@1.0.0", CrashReports.PRODUCTION, "store-android", backgroundScope, emptyFlow())
        runCurrent()
        assertEquals(dsn, reports.active.value, "on while the setting is unset")

        data.deviceSettings.set(DeviceSetting.CrashReports, false)
        runCurrent()
        assertNull(reports.active.value)

        data.deviceSettings.set(DeviceSetting.CrashReports, true)
        runCurrent()
        assertEquals(dsn, reports.active.value)
        data.close()
    }

    /** Android tells of a freeze from while reports were off as they turn on again: too old to be sent. */
    @Test
    fun nothingFromBeforeReportsWereTurnedOnIsSent() = runTest {
        val data = data()
        val reports = CrashReports(data.deviceSettings, dsn, "tortuga@1.0.0", CrashReports.PRODUCTION, "store-android", backgroundScope, emptyFlow())
        var now = 1_790_000_000_000L
        val clock = object : Clock {
            override fun now() = Instant.fromEpochMilliseconds(now)
        }
        val features = DeviceFeatures(hardwareDecoding = true, hdr = false, matchFrameRate = false, audioPassthrough = false)
        val settings = DeviceSettingsStore(data.deviceSettings, { features }, FormFactor.HANDHELD, clock, backgroundScope) { error("not saved: $it") }
        runCurrent()
        assertTrue(reports.sends(now - 86_400_000), "on by default, a freeze is told of at the next launch")

        settings.toggle("crashReports", false)
        runCurrent()
        assertFalse(reports.sends(now))
        val frozen = now + 1000
        now += 2000
        settings.toggle("crashReports", true)
        runCurrent()
        assertFalse(reports.sends(frozen), "from while they were off")
        assertTrue(reports.sends(now))
        data.close()
    }

    @Test
    fun aBuildWithoutADsnNeverReports() = runTest {
        val data = data()
        data.deviceSettings.set(DeviceSetting.CrashReports, true)
        val reports = CrashReports(data.deviceSettings, " ", "tortuga@1.0.0", CrashReports.PRODUCTION, "store-android", backgroundScope, emptyFlow())
        runCurrent()
        assertNull(reports.active.value)
        data.close()
    }

    @Test
    fun aCoroutineTheProductSurvivedIsReportedOnlyWhileTheDeviceSettingIsOn() = runTest {
        val data = data()
        val boundary = FailureBoundary(crash = false)
        val app = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]) + boundary)
        val reports = CrashReports(data.deviceSettings, dsn, "tortuga@1.0.0", CrashReports.PRODUCTION, "store-android", app, boundary.failures)
        val sent = mutableListOf<String?>()
        backgroundScope.launch { reports.failures.collect { sent += it.message } }
        // A store's scope, as every store builds it from the app's.
        val store = CoroutineScope(app.coroutineContext + SupervisorJob(app.coroutineContext[Job]))
        runCurrent()

        store.launch { error("while on") }
        runCurrent()
        data.deviceSettings.set(DeviceSetting.CrashReports, false)
        runCurrent()
        store.launch { error("while off") }
        runCurrent()

        assertEquals(listOf<String?>("while on"), sent)
        data.close()
    }

    @Test
    fun scrubbedTextHasNoAddonPathAndNoHomeDirectory() {
        val addon = "https://addon.example/key=ABCDEFGHIJKLMNOPQRSTUVWXYZ234567ABCDEFGHIJKLMNOPQRST/manifest.json"
        val windows = CrashReports.scrub("""failed: $addon while reading C:\Users\Jane Doe\AppData\Roaming\Tortuga\tortuga.db""", """C:\Users\Jane Doe""")
        assertEquals("""failed: https://addon.example/… while reading ~\AppData\Roaming\Tortuga\tortuga.db""", windows)

        val slashes = CrashReports.scrub("open c:/users/jane doe/Videos/a.mkv", """C:\Users\Jane Doe""")
        assertEquals("open ~/Videos/a.mkv", slashes)

        val linux = CrashReports.scrub("/home/jane/.local/share/tortuga/x.db", "/home/jane")
        assertTrue(linux.startsWith("~/"))
        assertFalse("jane" in CrashReports.scrub("/home/jane/x", "/home/jane"))
        assertEquals("/data/user/0/x", CrashReports.scrub("/data/user/0/x", "/"), "a root home changes nothing")
    }

    /** The folder names Android draws at random as it installs an app are the same in every report until its next update. */
    @Test
    fun scrubbedTextHasNoAndroidInstallFolder() {
        val folder = "/data/app/~~Wv3kT9xQ2LmZ8aBcD1eF0g==/com.edde746.tortuga-hJ5nP7rS4uYwX6zA2bC9dQ=="
        assertEquals("dlopen failed: lib/arm64/libmpv.so", CrashReports.scrub("dlopen failed: $folder/lib/arm64/libmpv.so", null))
        assertEquals("base.apk!libmpv.so", CrashReports.withoutInstallFolder("$folder/base.apk!libmpv.so"))
        assertEquals("base.apk", CrashReports.withoutInstallFolder("/data/app/com.edde746.tortuga-hJ5nP7rS4uYwX6zA2bC9dQ==/base.apk"), "Android 10 and before")
        assertEquals("/apex/com.android.art/lib64/libart.so", CrashReports.withoutInstallFolder("/apex/com.android.art/lib64/libart.so"))
    }

    /** A report names the version and commit it was built from, and the store's or download's artifact that sent it. */
    @Test
    fun reportsNameTheirCommitAndTheArtifactThatSentThem() {
        assertEquals("tortuga@1.0.1+0fd1091", CrashReports.releaseName("1.0.1", "0fd1091ab3c2e4f5a6b7c8d9e0f1a2b3c4d5e6f7"))
        assertEquals("tortuga@1.0.1", CrashReports.releaseName("1.0.1", ""), "sources that weren't a git checkout")
        assertEquals(
            listOf("store-android", "store-android", "amazon-android", "sideloaded-android", "apple-ios", "apple-tvos", "apple-macos", "store-windows", "sideloaded-linux"),
            listOf(
                BuildFlavor.STORE to DevicePlatform.ANDROID, BuildFlavor.STORE to DevicePlatform.ANDROID_TV, BuildFlavor.AMAZON to DevicePlatform.ANDROID_TV,
                BuildFlavor.SIDELOADED to DevicePlatform.ANDROID, BuildFlavor.APPLE to DevicePlatform.IPADOS, BuildFlavor.APPLE to DevicePlatform.TVOS,
                BuildFlavor.APPLE to DevicePlatform.MACOS, BuildFlavor.STORE to DevicePlatform.WINDOWS, BuildFlavor.SIDELOADED to DevicePlatform.LINUX,
            ).map { (flavor, platform) -> CrashReports.distribution(flavor, platform) },
            "a phone's and a TV's install of one APK, an iPhone's and an iPad's of one app, are one artifact",
        )
    }
}
