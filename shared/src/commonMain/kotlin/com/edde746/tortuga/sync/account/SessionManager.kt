package com.edde746.tortuga.sync.account

import com.edde746.tortuga.log.Log
import kotlin.concurrent.Volatile
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * A session on an account server that authenticated calls run with: this device's ([SessionManager]), or a
 * development session's stand-in for the fake tracker server (the dev module's `DevServerSession`).
 */
interface ServerSession {
    /** There is a session; without one every [authorized] call fails with [AccountError.NotSignedIn]. */
    val signedIn: Boolean

    /**
     * Runs [call] (one request) with the server URL and a valid access token.
     *
     * @throws AccountException [AccountError.NotSignedIn] without a session, [AccountError.SessionEnded] once the
     *   server refuses it, or whatever [call] throws.
     */
    suspend fun <T> authorized(call: suspend (serverUrl: String, accessToken: String) -> T): T
}

/**
 * This device's session: the tokens in the `SecretStore` ([SessionVault]) and in memory, and the access-token
 * refresh every authenticated call goes through ([authorized]).
 *
 * - An access token about to run out ([StoredTokens.accessExpiresAtMillis], a deadline by this device's clock) is
 *   refreshed before the call; a call answered [TokenExpiredException] refreshes and runs once more.
 * - Refreshes are single-flight: concurrent callers wait for one refresh and use its tokens. Refresh tokens rotate,
 *   so two refreshes with the same token would race.
 * - [AccountError.SessionEnded] (unauthorized, or an invalid refresh token) forgets the session and reports it through
 *   [onEnded], also when the secret store can't delete it; the user signs in again. A refusal of an access token a
 *   concurrent refresh replaced meanwhile ends nothing: the call runs once more with the new token.
 * - Loading, setting, clearing, refreshing and ending the session take turns ([refreshLock]), so a refresh still
 *   running when the session is cleared or replaced lands before it, never over it.
 * - The secret store's failures are [AccountException]s ([SessionVault]), but for a refresh's: its tokens are used at
 *   once, and later calls save them again, [SAVE_RETRY_MILLIS] after a failure, until the store takes them. A restart
 *   before that finds the ones before, which the server accepts only until the new ones are used, and ends the session.
 * - A refresh that got no answer keeps the old tokens: the server accepts them until the new ones are used, so the next
 *   attempt retries with them.
 * - A refresh that was sent runs to its end and stores its tokens, also when its caller is cancelled meanwhile (a
 *   screen closed, the app left).
 */
internal class SessionManager(
    private val api: SyncApi,
    private val vault: SessionVault,
    private val clock: () -> Long,
    private val onEnded: (StoredSession) -> Unit,
) : ServerSession {
    private val current = MutableStateFlow<StoredSession?>(null)
    private val refreshLock = Mutex()

    /** When a call saves [current]'s tokens, which the secret store doesn't have yet; null once it does. */
    @Volatile
    private var saveAtMillis: Long? = null

    val session: StateFlow<StoredSession?> = current.asStateFlow()

    override val signedIn: Boolean get() = current.value != null

    suspend fun load(): StoredSession? = refreshLock.withLock { vault.load().also { current.value = it } }

    suspend fun set(session: StoredSession) {
        refreshLock.withLock {
            vault.store(session)
            current.value = session
        }
    }

    suspend fun clear() {
        refreshLock.withLock {
            vault.clear()
            current.value = null
        }
    }

    override suspend fun <T> authorized(call: suspend (serverUrl: String, accessToken: String) -> T): T {
        var session = current.value ?: throw AccountException(AccountError.NotSignedIn)
        if (session.tokens.accessExpiresAtMillis - EXPIRY_MARGIN_MILLIS <= clock()) {
            session = refresh(session)
        } else if (saveDue()) {
            refreshLock.withLock { if (saveDue()) save() }
        }
        var refreshed = false
        var replayed = false
        while (true) {
            try {
                return call(session.serverUrl, session.tokens.accessToken)
            } catch (e: TokenExpiredException) {
                if (refreshed) throw AccountException(AccountError.Unexpected(401, "token_expired"), e)
                refreshed = true
                session = refresh(session)
            } catch (e: AccountException) {
                if (e.error != AccountError.SessionEnded) throw e
                val newer = refreshLock.withLock { endUnlessReplaced(session) }
                if (newer == null || replayed || newer.accountId != session.accountId || newer.serverUrl != session.serverUrl) throw e
                replayed = true
                session = newer
            }
        }
    }

    /** New tokens for [stale], unless another caller replaced them meanwhile. */
    private suspend fun refresh(stale: StoredSession): StoredSession = refreshLock.withLock {
        val latest = current.value ?: throw AccountException(AccountError.SessionEnded)
        if (latest.tokens.accessToken != stale.tokens.accessToken) return latest
        withContext(NonCancellable) {
            val tokens = try {
                api.refresh(latest.serverUrl, latest.tokens.refreshToken)
            } catch (e: AccountException) {
                if (e.error == AccountError.SessionEnded) endUnlessReplaced(latest)
                throw e
            }
            val next = latest.copy(tokens = tokens.received(clock()))
            current.value = next
            saveAtMillis = clock()
            save()
            Log.d(TAG) { "Session refreshed" }
            next
        }
    }

    private fun saveDue(): Boolean = saveAtMillis?.let { it <= clock() } ?: false

    /**
     * Saves [current]'s refreshed tokens. After a failure (logged by [SessionVault]) the next try waits, since a write
     * to a locked Linux keyring asks for its password each time. Callers hold [refreshLock].
     */
    private suspend fun save() {
        try {
            current.value?.let { vault.store(it) }
            saveAtMillis = null
        } catch (e: AccountException) {
            saveAtMillis = clock() + SAVE_RETRY_MILLIS
            Log.w(TAG) { "The refreshed session isn't saved: a later call tries again" }
        }
    }

    /**
     * The server ended [session]: it is forgotten here and reported through [onEnded] even when the secret store can't
     * delete it (logged by [SessionVault]); the next start loads it again, and its first call ends it again. Unless
     * the session's access token was replaced meanwhile (a refresh, a sign-in) or it is gone: then returns the session
     * there is now, if any. Callers hold [refreshLock].
     */
    private suspend fun endUnlessReplaced(session: StoredSession): StoredSession? {
        val now = current.value
        if (now?.tokens?.accessToken != session.tokens.accessToken) return now
        Log.i(TAG) { "The server ended this device's session" }
        current.value = null
        try {
            vault.clear()
        } catch (e: AccountException) {
            Log.w(TAG) { "The ended session stays in the secret store until the next start ends it again" }
        }
        onEnded(session)
        return null
    }

    private companion object {
        const val TAG = "SessionManager"

        /** Refresh a little before the server's expiry, so a request doesn't arrive just after it. */
        const val EXPIRY_MARGIN_MILLIS = 30_000L

        const val SAVE_RETRY_MILLIS = 15 * 60_000L
    }
}
