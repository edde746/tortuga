package com.edde746.tortuga.data

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlSchema
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem

/**
 * Where the app's SQLite database lives, and how to open it. Opening creates the database or migrates it to the
 * current schema version through the schema [LocalData] passes (`TortugaDatabase.Schema`, whose migrations are
 * `src/commonMain/sqldelight/migrations`).
 *
 * Each platform constructs it its own way: a file under the platform's app-data location, a caller-chosen location,
 * or a private in-memory database for tests. [LocalData] opens it.
 */
expect class DatabaseFactory {
    internal fun createDriver(schema: SqlSchema<QueryResult.Value<Unit>>): SqlDriver

    /** The database file's path; null for a database in memory. */
    internal fun file(): String?
}

/** File name of the database on every platform. */
internal const val DATABASE_FILE_NAME = "tortuga.db"

/**
 * Sets the database aside with its journal files, as `tortuga.db.reset-<now>` (epoch milliseconds) beside it, after
 * deleting a copy an earlier reset left: the next open creates a new database, and the last one set aside stays for a
 * bug report. Nothing may have it open. A database in memory, or one never created, has nothing to set aside.
 */
internal fun DatabaseFactory.setAside(now: Long) {
    val file = Path(file() ?: return)
    val directory = checkNotNull(file.parent) { "The database file has no directory" }
    if (!SystemFileSystem.exists(directory)) return
    val prefix = "${file.name}.reset-"
    for (old in SystemFileSystem.list(directory)) {
        if (old.name.startsWith(prefix)) SystemFileSystem.delete(old)
    }
    for (suffix in listOf("", "-wal", "-shm", "-journal")) {
        val from = Path("$file$suffix")
        if (SystemFileSystem.exists(from)) SystemFileSystem.atomicMove(from, Path(directory, "$prefix$now$suffix"))
    }
}

/**
 * How long a statement waits for another connection's lock before SQLITE_BUSY, on the drivers that let the app set
 * it (desktop's sqlite-jdbc, 3 s by default; Apple's SQLiter, 5 s). A commit takes longer than those while the disk is
 * saturated (12 s on a Windows PC with a 61 GB file written beside it). Android's framework fixes its own
 * 2.5 s per connection, and its connection pool queues the app's writers, so they don't meet each other's locks.
 */
internal const val BUSY_TIMEOUT_MILLIS = 60_000
