package com.edde746.tortuga.sync.account

import com.edde746.tortuga.data.DatabaseFactory
import com.edde746.tortuga.data.setAside
import com.edde746.tortuga.presentation.account.signUp
import com.edde746.tortuga.sync.FakeSyncServer
import com.edde746.tortuga.sync.TestDevice
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals

class SetAsideDatabaseTest {
    /** The copy a reset keeps for a bug report holds the account's library, history and addon links. */
    @Test
    fun signingOutAndDeletingTheAccountDeleteTheDatabaseAResetKept() = runTest {
        val leave = listOf<suspend (SyncAccount) -> Unit>({ it.signOut(discardUnsynced = true) }, { it.deleteAccount() })
        for (left in leave) {
            val folder = Files.createTempDirectory("tortuga-aside")
            val database = DatabaseFactory(folder.resolve("tortuga.db"))
            folder.resolve("tortuga.db").writeText("the damaged database")
            folder.resolve("tortuga.db-wal").writeText("its journal")
            database.setAside(now = 1L)
            fun kept() = folder.listDirectoryEntries("tortuga.db.reset-*").size

            val server = FakeSyncServer()
            TestDevice("Phone", server, this, backgroundScope, database = database).use { phone ->
                phone.signUp(server)
                assertEquals(2, kept(), "kept while the account stays")
                left(phone.account)
                assertEquals(0, kept())
            }
        }
    }
}
