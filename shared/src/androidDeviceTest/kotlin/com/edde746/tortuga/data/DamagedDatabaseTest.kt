package com.edde746.tortuga.data

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** A database SQLite finds damaged stays on the device, and its open fails for the start to offer a reset. */
class DamagedDatabaseTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext

    @AfterTest
    fun cleanUp() {
        context.deleteDatabase(NAME)
    }

    @Test
    fun aDamagedDatabaseIsKeptAndItsOpenFailsAsUnreadable() = runTest {
        val file = context.getDatabasePath(NAME).apply { parentFile?.mkdirs() }
        val damaged = ByteArray(4096) { (it % 251).toByte() }
        file.writeBytes(damaged)

        LocalData(DatabaseFactory.named(context, NAME)).use { data ->
            assertEquals(DataFault.UNREADABLE, assertFailsWith<DatabaseFaultException> { data.open() }.fault)
        }
        assertContentEquals(damaged, file.readBytes())
    }

    private companion object {
        const val NAME = "damaged-test.db"
    }
}
