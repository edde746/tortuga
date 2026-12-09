package com.edde746.tortuga.data

/**
 * Why the database can't be used as it is, so the start offers to reset it ([com.edde746.tortuga.app.StartupFailure]).
 */
enum class DataFault {
    /** The database is damaged, isn't a database, or its update to this version's schema failed. */
    UNREADABLE,

    /** A later version of the app wrote the database; this one can't open it, an update of the app does. */
    NEWER,
    ;

    internal companion object {
        /** The fault [error] or one of its causes reports; null for any other failure (a full disk among them). */
        fun of(error: Throwable): DataFault? = causes(error).firstNotNullOfOrNull { (it as? DatabaseFaultException)?.fault }
    }
}

/** The database can't be used as it is: [fault]. */
class DatabaseFaultException internal constructor(val fault: DataFault, message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)

/**
 * [error] from opening or updating the database, as the start reports it: a [DatabaseFaultException] when SQLite or the
 * platform's driver says the file is damaged or not a database, or that a later version wrote it, else [error] itself.
 * Every driver's exceptions carry SQLite's wording: Android's `SQLiteDatabaseCorruptException` and `SQLiteException`,
 * sqlite-jdbc's and SQLiter's. A full disk (`SQLITE_FULL`) and a file SQLite can't open (`SQLITE_CANTOPEN`, which is also
 * what a WAL database on a full disk gives) stay as they are: the data may be sound, and Retry is the way out.
 */
internal fun databaseFault(error: Throwable): Throwable {
    if (DataFault.of(error) != null) return error
    val text = causes(error).joinToString("\n") { it.toString() }.lowercase()
    return when {
        NEWER.any { it in text } -> DatabaseFaultException(DataFault.NEWER, "A later version of the app wrote the database", error)
        STORAGE_FULL.any { it in text } -> error
        UNREADABLE.any { it in text } -> DatabaseFaultException(DataFault.UNREADABLE, "The database can't be read", error)
        else -> error
    }
}

/** Whether [error] or one of its causes says the disk is full. */
internal fun isStorageFull(error: Throwable): Boolean = causes(error).any { cause -> STORAGE_FULL.any { it in cause.toString().lowercase() } }

/** [error] and its causes, at most 16 (a longer chain is cyclic). */
private fun causes(error: Throwable): Sequence<Throwable> = generateSequence(error) { it.cause }.take(16)

/** Android's `onDowngrade` ("Can't downgrade database from version 9 to 8"), SQLiter's version check. */
private val NEWER = listOf("can't downgrade database", "newer than config version")

private val STORAGE_FULL = listOf("sqlite_full", "database or disk is full", "no space left on device", "not enough space on the disk")

/** SQLite's result codes and texts for a file that isn't a sound database. */
private val UNREADABLE = listOf("sqlite_corrupt", "sqlite_notadb", "file is not a database", "database disk image is malformed")
