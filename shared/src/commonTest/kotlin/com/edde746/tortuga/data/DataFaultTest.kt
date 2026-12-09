package com.edde746.tortuga.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Which failures to open the database the start offers a reset for, as each platform's driver words them. */
class DataFaultTest {
    private fun fault(message: String) = DataFault.of(databaseFault(IllegalStateException("open failed", RuntimeException(message))))

    @Test
    fun aDatabaseALaterVersionWroteIsNewerOnAndroidAndApplePlatforms() {
        assertEquals(DataFault.NEWER, fault("Can't downgrade database from version 15 to 14"))
        assertEquals(DataFault.NEWER, fault("Database version 15 newer than config version 14"))
    }

    @Test
    fun aDamagedFileIsUnreadable() {
        assertEquals(DataFault.UNREADABLE, fault("database disk image is malformed (code 11 SQLITE_CORRUPT)"))
        assertEquals(DataFault.UNREADABLE, fault("file is not a database (code 26 SQLITE_NOTADB)"))
    }

    @Test
    fun aFullDiskAndAFileSqliteCantOpenOfferNoReset() {
        assertNull(fault("database or disk is full (code 13 SQLITE_FULL)"))
        // What a WAL database gives on a full disk, where its -shm file can't be made.
        assertNull(fault("unable to open database file (code 14 SQLITE_CANTOPEN)"))
    }
}
