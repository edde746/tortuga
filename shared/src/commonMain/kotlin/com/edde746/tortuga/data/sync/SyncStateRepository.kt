package com.edde746.tortuga.data.sync

import com.edde746.tortuga.data.Db
import com.edde746.tortuga.data.db.Sync_state
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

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

    /** [pulled]: the account was pulled to its end once, or has nothing to pull ([observePulled]). */
    suspend fun setPullCursor(accountId: String, cursor: Long, historyId: String? = null, pulled: Boolean = false) {
        db.write { q.syncStateQueries.upsert(Sync_state(accountId, cursor, now(), historyId, pulled)) }
    }

    /** [observePulled] now. */
    suspend fun pulled(): Boolean = db.read { syncStateQueries.selectPulled().executeAsOneOrNull() } == true

    /** Whether the data's account was pulled to its end once: what isn't here then, the account doesn't have. */
    fun observePulled(): Flow<Boolean> =
        db.observeOneOrNull(db.database.syncStateQueries.selectPulled()).map { it == true }.distinctUntilChanged()

    /** The account the local synced data belongs to, or null when it belongs to none. */
    suspend fun dataAccount(): String? = db.read { syncStateQueries.selectAccount().executeAsOneOrNull() }
}
