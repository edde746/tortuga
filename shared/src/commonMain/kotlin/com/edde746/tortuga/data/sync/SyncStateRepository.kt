package com.edde746.tortuga.data.sync

import com.edde746.tortuga.data.Db
import com.edde746.tortuga.data.db.Sync_state

/**
 * The account's pull cursor: the server version up to which changes have been pulled. The account with
 * a cursor is the one the local synced data belongs to ([dataAccount]); there is at most one.
 */
class SyncStateRepository internal constructor(private val db: Db) {
    /** `null` while [accountId] isn't the data's account. */
    suspend fun pullCursor(accountId: String): Long? = db.read { syncStateQueries.selectCursor(accountId).executeAsOneOrNull() }

    /** The history [pullCursor] counts in (`PullResponse.historyId`); null until a server that names it was pulled from. */
    suspend fun historyId(accountId: String): String? =
        db.read { syncStateQueries.selectHistoryId(accountId).executeAsOneOrNull()?.history_id }

    suspend fun setPullCursor(accountId: String, cursor: Long, historyId: String? = null) {
        db.write { q.syncStateQueries.upsert(Sync_state(accountId, cursor, now(), historyId)) }
    }

    /** The account the local synced data belongs to, or null when it belongs to none. */
    suspend fun dataAccount(): String? = db.read { syncStateQueries.selectAccount().executeAsOneOrNull() }
}
