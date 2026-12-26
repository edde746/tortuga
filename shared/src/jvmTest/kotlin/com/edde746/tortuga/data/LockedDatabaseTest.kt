package com.edde746.tortuga.data

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.edde746.tortuga.data.db.TortugaDatabase
import com.edde746.tortuga.data.settings.DeviceSettingsRepository
import com.edde746.tortuga.data.sync.HybridClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.file.Files
import java.sql.DriverManager
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/** A read, a write and a query flow's readers when another connection holds the database's lock, or a table is gone. */
class LockedDatabaseTest {
    @Test
    fun aReaderSeesTheNextChangeAfterAReadThatFoundTheDatabaseLocked() = runTest {
        val file = Files.createTempFile("tortuga-locked", ".db")
        // No busy timeout: a read that meets another connection's lock fails at once with SQLITE_BUSY.
        val driver = JdbcSqliteDriver("jdbc:sqlite:$file", Properties().apply { setProperty("busy_timeout", "0") }, TortugaDatabase.Schema)
        try {
            val db = Db(TortugaDatabase(driver), StandardTestDispatcher(testScheduler), { 0L }, HybridClock.DEFAULT_MAX_DRIFT_MILLIS)
            val seen = mutableListOf<Int>()
            backgroundScope.launch { DeviceSettingsRepository(db).observe().collect { seen += it.downloadsAtOnce } }
            runCurrent()

            DriverManager.getConnection("jdbc:sqlite:$file").use { other ->
                other.createStatement().use { statement ->
                    statement.execute("BEGIN EXCLUSIVE")
                    statement.execute("INSERT INTO device_setting VALUES ('downloads.atOnce', '2')")
                    driver.notifyListeners("device_setting")
                    runCurrent()
                    statement.execute("COMMIT")
                }
            }
            advanceTimeBy(1.minutes)
            runCurrent()

            assertEquals(listOf(1, 2), seen)
        } finally {
            driver.close()
            Files.deleteIfExists(file)
        }
    }

    @Test
    fun aWriteWaitsForAnotherConnectionsLock() = runBlocking {
        val file = Files.createTempDirectory("tortuga-locked").resolve(DATABASE_FILE_NAME)
        val data = testData(TestClock(), DatabaseFactory(file))
        try {
            val write = DriverManager.getConnection("jdbc:sqlite:$file").use { other ->
                other.createStatement().use { statement ->
                    statement.execute("BEGIN IMMEDIATE")
                    val write = async(Dispatchers.IO) { runCatching { data.profiles.create("Alex", null) } }
                    // Time for a write that doesn't wait to have failed.
                    withTimeoutOrNull(500.milliseconds) { write.join() }
                    statement.execute("COMMIT")
                    write
                }
            }
            assertEquals(listOf(write.await().getOrThrow()), data.profiles.profiles())
        } finally {
            data.close()
        }
    }

    @Test
    fun aReadThatFindsTheDatabaseBusyIsReadAgainAndSucceeds() = runTest {
        val file = Files.createTempFile("tortuga-locked", ".db")
        val driver = JdbcSqliteDriver("jdbc:sqlite:$file", Properties().apply { setProperty("busy_timeout", "0") }, TortugaDatabase.Schema)
        try {
            val db = Db(TortugaDatabase(driver), StandardTestDispatcher(testScheduler), { 0L }, HybridClock.DEFAULT_MAX_DRIFT_MILLIS)
            val read = DriverManager.getConnection("jdbc:sqlite:$file").use { other ->
                other.createStatement().use { statement ->
                    statement.execute("BEGIN EXCLUSIVE")
                    statement.execute("INSERT INTO device_setting VALUES ('downloads.atOnce', '2')")
                    val read = backgroundScope.async { runCatching { DeviceSettingsRepository(db).settings().downloadsAtOnce } }
                    runCurrent()
                    assertFalse(read.isCompleted, "the busy read waits to read again")
                    statement.execute("COMMIT")
                    read
                }
            }
            advanceTimeBy(1.minutes)
            runCurrent()

            assertEquals(2, read.await().getOrThrow())
        } finally {
            driver.close()
            Files.deleteIfExists(file)
        }
    }

    @Test
    fun aReadThatFailsOtherwiseEndsItsReaderOnce() = runTest {
        val file = Files.createTempFile("tortuga-locked", ".db")
        val driver = JdbcSqliteDriver("jdbc:sqlite:$file", Properties(), TortugaDatabase.Schema)
        try {
            val db = Db(TortugaDatabase(driver), StandardTestDispatcher(testScheduler), { 0L }, HybridClock.DEFAULT_MAX_DRIFT_MILLIS)
            val seen = mutableListOf<Int>()
            val reader = DriverManager.getConnection("jdbc:sqlite:$file").use { other ->
                other.createStatement().use { statement ->
                    statement.execute("ALTER TABLE device_setting RENAME TO device_setting_away")
                    val reader = backgroundScope.async { runCatching { DeviceSettingsRepository(db).observe().collect { seen += it.downloadsAtOnce } } }
                    runCurrent()
                    statement.execute("ALTER TABLE device_setting_away RENAME TO device_setting")
                    statement.execute("INSERT INTO device_setting VALUES ('downloads.atOnce', '2')")
                    driver.notifyListeners("device_setting")
                    reader
                }
            }
            advanceTimeBy(1.minutes)
            runCurrent()

            assertTrue(reader.isCompleted, "the failure reached the reader instead of being read again")
            assertTrue(reader.await().isFailure)
            assertEquals(emptyList(), seen, "nothing was read again")
        } finally {
            driver.close()
            Files.deleteIfExists(file)
        }
    }
}
