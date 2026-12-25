package com.edde746.tortuga.server.service

import com.edde746.tortuga.server.auth.GitHubClient
import com.edde746.tortuga.server.auth.Secrets
import com.edde746.tortuga.server.crypto.RecordCipher
import com.edde746.tortuga.server.crypto.RecordCipher.Companion.NO_ACCOUNT
import com.edde746.tortuga.server.crypto.RecordCipher.Field
import com.edde746.tortuga.server.db.Database
import com.edde746.tortuga.server.http.badRequest
import com.edde746.tortuga.server.http.notFound
import com.edde746.tortuga.server.service.AppleHandoffs.Companion.PROOF_PREFIX
import com.edde746.tortuga.server.service.AppleHandoffs.Companion.appReturn
import com.edde746.tortuga.server.service.AppleHandoffs.Companion.checkCollect
import com.edde746.tortuga.server.service.AppleHandoffs.Companion.checkStart
import com.edde746.tortuga.server.service.AppleHandoffs.Companion.providerError
import com.edde746.tortuga.sync.api.GitHubHandoff
import com.edde746.tortuga.sync.api.HandoffCollectRequest
import com.edde746.tortuga.sync.api.HandoffStartRequest
import com.edde746.tortuga.sync.api.HandoffStartResponse
import com.edde746.tortuga.sync.api.SyncPaths
import java.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.toJavaDuration
import org.slf4j.LoggerFactory

/**
 * GitHub web flows between the app's start, GitHub's redirect to the return page and the app's pickup (protocol on
 * `HandoffStartRequest`), as [AppleHandoffs] keeps Apple's: under a state this server issued, sealed with the data key
 * and bound to that state, for the verifier that started it and the proof its return page sent the browser back with.
 */
class GitHubHandoffs(
    private val db: Database,
    private val github: GitHubClient,
    private val cipher: RecordCipher,
    private val clock: Clock,
) {
    /**
     * Issues the state of a flow for [request]'s challenge and return, and for an app that says which `redirect_uri` its
     * authorize URL carries, the PKCE challenge of a verifier kept here.
     */
    suspend fun start(request: HandoffStartRequest): HandoffStartResponse {
        checkStart(request)
        if ((request.providerRedirectUri?.length ?: 0) > MAX_REDIRECT_URI_LENGTH) throw badRequest("providerRedirectUri too long")
        val state = Secrets.generate("")
        val codeVerifier = request.providerRedirectUri?.let { Secrets.generate("") }
        db.transaction {
            update(
                """
                INSERT INTO github_handoffs (state, challenge, redirect_uri, provider_redirect_uri, code_verifier, expires_at)
                VALUES (?, ?, ?, ?, ?, ?)
                """,
                state, request.challenge, request.redirectUri, request.providerRedirectUri, codeVerifier,
                clock.instant() + TTL.toJavaDuration(),
            )
        }
        return HandoffStartResponse(state, TTL.inWholeMilliseconds, codeVerifier?.let(Secrets::sha256Base64Url))
    }

    /**
     * Keeps GitHub's authorization [code] for [state], once, and returns where the browser goes back to the app with
     * the proof; null (nothing written) for a state that isn't waiting: never issued, expired or already returned.
     */
    suspend fun returned(state: String, code: String): String? {
        val proof = Secrets.generate(PROOF_PREFIX)
        val sealed = cipher.seal(Field.GITHUB_HANDOFF, NO_ACCOUNT, state.encodeToByteArray(), code.encodeToByteArray())
        val redirectUri = db.transaction {
            queryOne(
                """
                UPDATE github_handoffs SET proof_hash = ?, sealed_code = ?
                WHERE state = ? AND proof_hash IS NULL AND expires_at > ? RETURNING redirect_uri
                """,
                Secrets.sha256Base64Url(proof), sealed, state, clock.instant(),
            ) { it.getString("redirect_uri") }
        } ?: return null
        return appReturn(redirectUri, SyncPaths.RETURN_STATE to state, SyncPaths.RETURN_PROOF to proof)
    }

    /**
     * The user declined, or GitHub refused the request: ends the flow for [state] and returns where the browser takes
     * the [error] back.
     */
    suspend fun declined(state: String, error: String): String? = db.transaction {
        queryOne(
            "DELETE FROM github_handoffs WHERE state = ? AND proof_hash IS NULL AND expires_at > ? RETURNING redirect_uri",
            state, clock.instant(),
        ) { it.getString("redirect_uri") }
    }?.let { appReturn(it, SyncPaths.RETURN_STATE to state, SyncPaths.RETURN_ERROR to providerError(error)) }

    /**
     * Hands the result over once, to [request]'s verifier and proof: deletes it, then exchanges its code at GitHub, so
     * a code GitHub refuses (401) or that GitHub couldn't take (502) is spent as well. A code that doesn't open with the
     * data key (sealed with a key that was lost and replaced) is gone, as an expired one is.
     */
    suspend fun collect(request: HandoffCollectRequest): GitHubHandoff {
        checkCollect(request)
        val result = db.transaction {
            queryOne(
                """
                DELETE FROM github_handoffs WHERE state = ? AND challenge = ? AND proof_hash = ? AND expires_at > ?
                RETURNING sealed_code, code_verifier, provider_redirect_uri
                """,
                request.state, Secrets.sha256Base64Url(request.verifier), Secrets.sha256Base64Url(request.proof),
                clock.instant(),
            ) { Result(it.getBytes("sealed_code"), it.getString("code_verifier"), it.getString("provider_redirect_uri")) }
        } ?: throw notFound("Nothing to collect")
        val code = cipher.open(Field.GITHUB_HANDOFF, NO_ACCOUNT, request.state.encodeToByteArray(), result.sealedCode) ?: run {
            log.warn("A web sign-in's result doesn't open with the data key; treated as gone")
            throw notFound("Nothing to collect")
        }
        return GitHubHandoff(github.exchangeCode(code.decodeToString(), result.codeVerifier, result.providerRedirectUri))
    }

    /** What a flow's row holds for the exchange. */
    private class Result(val sealedCode: ByteArray, val codeVerifier: String?, val providerRedirectUri: String?)

    private companion object {
        val log = LoggerFactory.getLogger(GitHubHandoffs::class.java)

        /** How long a flow may take, from its start to the app's pickup. */
        val TTL = 10.minutes

        const val MAX_REDIRECT_URI_LENGTH = 2048
    }
}
