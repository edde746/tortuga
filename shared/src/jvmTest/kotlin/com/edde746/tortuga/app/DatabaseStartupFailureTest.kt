@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.edde746.tortuga.app

import com.edde746.tortuga.data.DataFault
import com.edde746.tortuga.data.DatabaseFactory
import com.edde746.tortuga.data.LocalData
import com.edde746.tortuga.data.db.TortugaDatabase
import com.edde746.tortuga.data.settings.DeviceSetting
import com.edde746.tortuga.presentation.account.AccountDestination
import com.edde746.tortuga.presentation.account.accountGate
import com.edde746.tortuga.secrets.MemorySecretStore
import com.edde746.tortuga.sync.api.DeviceDescriptor
import com.edde746.tortuga.sync.api.DevicePlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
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
import kotlin.time.Duration.Companion.seconds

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

    /** Opening reads the header and the schema, which are sound here: the damage shows as the first screen's data is read. */
    @Test
    fun damageInTheProfilesFailsTheStartWithResetData() = runTest {
        for (table in listOf("profile", "device_setting")) {
            val data = LocalData(database)
            data.deviceSettings.set(DeviceSetting.ActiveProfileId, data.profiles.create("Alex", null).id)
            data.close()
            sql("PRAGMA wal_checkpoint(TRUNCATE)")
            val pageSize = checkNotNull(sql("PRAGMA page_size")).toInt()
            val page = checkNotNull(sql("SELECT rootpage FROM sqlite_master WHERE name = '$table'")).toInt()
            val bytes = file.readBytes()
            bytes.fill(0x5A, (page - 1) * pageSize, page * pageSize)
            file.writeBytes(bytes)

            start().use { boot ->
                val gate = boot.graph.accountGate(checkNotNull(boot.account), checkNotNull(boot.sync), Startup())
                val failed = withContext(Dispatchers.Default) {
                    withTimeout(30.seconds) { gate.state.first { it.destination is AccountDestination.Failed } }
                }.destination as AccountDestination.Failed
                assertEquals(DataFault.UNREADABLE, failed.failure.fault, table)
                gate.release()
            }
            AppBootstrap.resetData(database)
        }
    }

    private fun start() = AppBootstrap.product(
        database, MemorySecretStore(), BuildFlavor.SIDELOADED, "test", DeviceDescriptor("Test", DevicePlatform.WINDOWS), "cache", Startup(),
    )

    /** [statement] on the file through a connection of its own: a query's first column of its first row. */
    private fun sql(statement: String): Long? = DriverManager.getConnection("jdbc:sqlite:$file").use { connection ->
        connection.createStatement().use { if (it.execute(statement)) it.resultSet.use { rows -> if (rows.next()) rows.getLong(1) else null } else null }
    }
}
