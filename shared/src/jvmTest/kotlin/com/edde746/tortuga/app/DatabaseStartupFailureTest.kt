@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.edde746.tortuga.app

import com.edde746.tortuga.data.DataFault
import com.edde746.tortuga.data.DatabaseFactory
import com.edde746.tortuga.data.LocalData
import com.edde746.tortuga.data.db.TortugaDatabase
import com.edde746.tortuga.secrets.MemorySecretStore
import com.edde746.tortuga.sync.api.DeviceDescriptor
import com.edde746.tortuga.sync.api.DevicePlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** A product start on a database it can't use fails with what the startup failure screen shows, and a reset recovers. */
class DatabaseStartupFailureTest {
    private val file: Path = Files.createTempDirectory("tortuga-start").resolve("tortuga.db")
    private val database get() = DatabaseFactory(file)

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        SystemInputs.report(listOf("en"), region = null, captions = false, audioDescriptions = false)
    }

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun aFileThatIsNotADatabaseIsUnreadableAndAResetStartsOverWithTheFileSetAside() = runTest {
        val damaged = ByteArray(4096) { (it % 251).toByte() }
        file.writeBytes(damaged)

        val failure = assertFailsWith<StartupFailedException> { start() }.failure
        assertEquals(DataFault.UNREADABLE, failure.fault)
        assertTrue(failure.details.startsWith("Tortuga test\n"), failure.details)

        AppBootstrap.resetData(database)
        start().use { boot -> assertEquals(emptyList(), boot.graph.data.profiles.profiles()) }
        // The file itself; a journal SQLite left beside it went along.
        val aside = file.parent.listDirectoryEntries("tortuga.db.reset-*").filterNot { it.name.endsWith("-wal") || it.name.endsWith("-shm") }
        assertEquals(1, aside.size, aside.toString())
        assertContentEquals(damaged, aside.single().readBytes())
    }

    @Test
    fun aDatabaseALaterVersionWroteIsRefusedAndLeftAsItIs() = runTest {
        LocalData(database).use { it.profiles.create("Alex", null) }
        val later = TortugaDatabase.Schema.version + 1
        sql("PRAGMA user_version = $later")

        val failure = assertFailsWith<StartupFailedException> { start() }.failure
        assertEquals(DataFault.NEWER, failure.fault)
        assertEquals(later, sql("PRAGMA user_version"))
        assertEquals(1L, sql("SELECT count(*) FROM profile"))
    }

    @Test
    fun aMigrationThatFailsIsUnreadable() = runTest {
        // Version 1 by its number, without its tables: the migration to this version fails.
        sql("PRAGMA user_version = 1")

        assertEquals(DataFault.UNREADABLE, assertFailsWith<StartupFailedException> { start() }.failure.fault)
    }

    private fun start() = AppBootstrap.product(
        database, MemorySecretStore(), BuildFlavor.SIDELOADED, "test", DeviceDescriptor("Test", DevicePlatform.WINDOWS), "cache", Startup(),
    )

    /** [statement] on the file through a connection of its own: a query's first column of its first row. */
    private fun sql(statement: String): Long? = DriverManager.getConnection("jdbc:sqlite:$file").use { connection ->
        connection.createStatement().use { if (it.execute(statement)) it.resultSet.use { rows -> if (rows.next()) rows.getLong(1) else null } else null }
    }
}
