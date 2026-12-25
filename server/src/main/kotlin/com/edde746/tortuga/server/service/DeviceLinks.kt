package com.edde746.tortuga.server.service

import com.edde746.tortuga.server.auth.Secrets
import com.edde746.tortuga.server.db.Database
import com.edde746.tortuga.server.db.Tx
import com.edde746.tortuga.server.db.instant
import com.edde746.tortuga.server.db.uuid
import com.edde746.tortuga.server.http.Bearer
import com.edde746.tortuga.server.http.badRequest
import com.edde746.tortuga.server.http.notFound
import com.edde746.tortuga.sync.api.DeviceDescriptor
import com.edde746.tortuga.sync.api.LINK_CODE_ALPHABET
import com.edde746.tortuga.sync.api.LINK_CODE_LENGTH
import com.edde746.tortuga.sync.api.LinkClaimResponse
import com.edde746.tortuga.sync.api.LinkPollResponse
import com.edde746.tortuga.sync.api.LinkStartRequest
import com.edde746.tortuga.sync.api.LinkStartResponse
import com.edde746.tortuga.sync.api.LinkStatus
import com.edde746.tortuga.sync.api.SyncProtocol
import com.edde746.tortuga.sync.api.normalizeLinkCode
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Instant
import java.util.Base64
import java.util.UUID
import kotlin.time.Duration.Companion.minutes
import kotlin.time.toJavaDuration
import org.slf4j.LoggerFactory

/**
 * Device links (protocol on [LinkStartRequest]): a signed-out device asks to sign in, a signed-in device
 * approves it, and the poll that finds the approval opens the new device's own session on the approving account. The
 * server keeps only the hash of the new device's secret, so only that device can collect the session; no key travels.
 */
class DeviceLinks(
    private val db: Database,
    private val sessions: Sessions,
    private val clock: Clock,
) {
    private val random = SecureRandom()

    /** Opens a link under a fresh random code, unique among the stored links. */
    suspend fun start(request: LinkStartRequest): LinkStartResponse {
        val secretHash = decodeSecretHash(request.secretHash)
            ?: throw badRequest("secretHash must be unpadded base64url of a SHA-256 hash")
        validate(request.device)
        val id = UUID.randomUUID()
        val now = clock.instant()
        val expiresAt = now + TTL.toJavaDuration()
        // 40-bit codes collide only by a fluke; another draw settles it.
        repeat(CODE_ATTEMPTS) {
            val code = newCode()
            val inserted = db.transaction {
                // An expired link the janitor hasn't removed yet mustn't hold its code.
                update("DELETE FROM device_links WHERE code = ? AND expires_at <= ?", code, now)
                update(
                    """
                    INSERT INTO device_links (id, code, secret_hash, device_name, platform, status, created_at, expires_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (code) DO NOTHING
                    """,
                    id, code, secretHash, request.device.name, request.device.platform, LinkStatus.PENDING, now,
                    expiresAt,
                )
            }
            if (inserted == 1) return LinkStartResponse(id.toString(), code, TTL.inWholeMilliseconds)
        }
        error("No free link code after $CODE_ATTEMPTS draws")
    }

    /** The device behind an open link, for the approving device's confirmation screen. */
    suspend fun claim(bearer: Bearer, code: String): LinkClaimResponse {
        val normalized = normalized(code)
        val now = clock.instant()
        return sessions.transaction(bearer) { _ ->
            queryOne(
                "SELECT device_name, platform, expires_at FROM device_links WHERE code = ? AND $OPEN",
                normalized, LinkStatus.PENDING, now,
            ) {
                LinkClaimResponse(
                    device = DeviceDescriptor(it.getString("device_name"), it.getString("platform")),
                    expiresInMillis = it.instant("expires_at").toEpochMilli() - now.toEpochMilli(),
                )
            }
        } ?: throw notFound("No open link with this code")
    }

    /** Answers an open link with the session's account: the new device's next poll signs it in there. */
    suspend fun approve(bearer: Bearer, code: String) = answer(bearer, code, LinkStatus.APPROVED)

    suspend fun reject(bearer: Bearer, code: String) = answer(bearer, code, LinkStatus.REJECTED)

    /** Answers the link with [status]; an approval names the session's account. */
    private suspend fun answer(bearer: Bearer, code: String, status: String) {
        val normalized = normalized(code)
        val answered = sessions.transaction(bearer) { session ->
            answer(normalized, status, session.accountId.takeIf { status == LinkStatus.APPROVED }, clock.instant())
        }
        if (!answered) throw notFound("No open link with this code")
    }

    /**
     * Approves the open link [code] for the account [account] returns, in the same transaction (the review sign-in's
     * demo account, which it may create): the new device's next poll signs it in there. A code that isn't open
     * answers what it is and calls nothing: the link is locked and read first.
     */
    suspend fun approve(code: String, account: Tx.() -> UUID): LinkApproval {
        val normalized = normalizeLinkCode(code) ?: return LinkApproval.NOT_FOUND
        return db.transaction {
            val now = clock.instant()
            val expired = queryOne(
                "SELECT expires_at <= ? FROM device_links WHERE code = ? AND status = ? FOR UPDATE",
                now, normalized, LinkStatus.PENDING,
            ) { it.getBoolean(1) }
            when (expired) {
                null -> LinkApproval.NOT_FOUND
                true -> LinkApproval.EXPIRED
                false -> LinkApproval.APPROVED.also { check(answer(normalized, LinkStatus.APPROVED, account(), now)) }
            }
        }
    }

    /**
     * The one answer to an open link: [status] for the stored [code], an approval for [accountId]. False when no open
     * link has the code.
     */
    private fun Tx.answer(code: String, status: String, accountId: UUID?, now: Instant): Boolean {
        val updated = update(
            "UPDATE device_links SET status = ?, approved_account_id = ? WHERE code = ? AND $OPEN",
            status, accountId, code, LinkStatus.PENDING, now,
        )
        if (updated == 1 && status == LinkStatus.APPROVED) {
            afterCommit { log.atInfo().addKeyValue("accountId", accountId).log("Device link approved") }
        }
        return updated == 1
    }

    /**
     * The new device's poll. Only [secret] whose hash started the link sees it; anything else is "no such link" and
     * changes nothing. A rejection is handed over once and the link deleted. An approval opens the device's session; the
     * link stays until it expires, and a poll that finds the session opened, as the answer that carried it was lost, gets
     * new tokens for it ([Sessions.reissue]). A session that ended took its link with it.
     *
     * The approving account's row is locked before the session's and the link's, the order account deletion and a
     * session's end take them in (the links by cascade), so a poll racing either waits for it instead of deadlocking.
     */
    suspend fun poll(linkId: String, secret: String): LinkPollResponse {
        val id = runCatching { UUID.fromString(linkId) }.getOrNull() ?: throw notFound("No such link")
        val presented = Secrets.sha256(secret)
        return db.transaction {
            val locked = queryOne(
                """
                SELECT a.id FROM device_links l JOIN accounts a ON a.id = l.approved_account_id
                WHERE l.id = ? FOR UPDATE OF a
                """,
                id,
            ) { it.uuid("id") }
            queryOne("SELECT s.id FROM device_links l JOIN sessions s ON s.id = l.session_id WHERE l.id = ? FOR UPDATE OF s", id) { it.uuid("id") }
            val link = queryOne(
                """
                SELECT secret_hash, device_name, platform, status, approved_account_id, session_id FROM device_links
                WHERE id = ? AND expires_at > ? FOR UPDATE
                """,
                id, clock.instant(),
            ) {
                StoredLink(
                    secretHash = it.getBytes("secret_hash"),
                    device = DeviceDescriptor(it.getString("device_name"), it.getString("platform")),
                    status = it.getString("status"),
                    approvedAccount = it.getObject("approved_account_id", UUID::class.java),
                    session = it.getObject("session_id", UUID::class.java),
                )
            }
            if (link == null || !MessageDigest.isEqual(link.secretHash, presented)) throw notFound("No such link")
            when (link.status) {
                LinkStatus.REJECTED -> {
                    update("DELETE FROM device_links WHERE id = ?", id)
                    LinkPollResponse(LinkStatus.REJECTED)
                }
                LinkStatus.APPROVED -> {
                    val accountId = checkNotNull(link.approvedAccount)
                    // Approved after the account lock was looked for: the device's next poll collects it.
                    if (accountId != locked) return@transaction LinkPollResponse(LinkStatus.PENDING)
                    val tokens = if (link.session != null) {
                        sessions.reissue(this, link.session)
                    } else {
                        sessions.create(this, accountId, link.device).also {
                            update("UPDATE device_links SET session_id = ? WHERE id = ?", UUID.fromString(it.deviceId), id)
                            log.atInfo().addKeyValue("accountId", accountId).log("Device linked")
                        }
                    }
                    LinkPollResponse(LinkStatus.APPROVED, accountId.toString(), tokens)
                }
                else -> LinkPollResponse(LinkStatus.PENDING)
            }
        }
    }

    private fun newCode(): String =
        String(CharArray(LINK_CODE_LENGTH) { LINK_CODE_ALPHABET[random.nextInt(LINK_CODE_ALPHABET.length)] })

    private fun normalized(code: String): String = normalizeLinkCode(code) ?: throw notFound("No open link with this code")

    private class StoredLink(
        val secretHash: ByteArray,
        val device: DeviceDescriptor,
        val status: String,
        val approvedAccount: UUID?,
        /** The session an earlier poll opened. */
        val session: UUID?,
    )

    private companion object {
        val log = LoggerFactory.getLogger(DeviceLinks::class.java)
        const val CODE_ATTEMPTS = 5
        const val SHA256_BYTES = 32

        /** How long a link waits for its approval and its pickup. */
        val TTL = 10.minutes

        /** Unpadded base64url of 32 bytes. */
        const val SECRET_HASH_LENGTH = 43

        /** Parameters: [LinkStatus.PENDING], now. Unanswered and unexpired. */
        const val OPEN = "status = ? AND expires_at > ?"

        fun decodeSecretHash(value: String): ByteArray? {
            if (value.length != SECRET_HASH_LENGTH) return null
            return runCatching { Base64.getUrlDecoder().decode(value) }.getOrNull()?.takeIf { it.size == SHA256_BYTES }
        }
    }
}

/** What [DeviceLinks.approve] found for a code: an open link it approved, a link that ran out, or none. */
enum class LinkApproval { APPROVED, EXPIRED, NOT_FOUND }

/** Checks a device name and platform against the protocol's limits. */
fun validate(device: DeviceDescriptor) {
    if (device.name.isBlank() || device.name.length > SyncProtocol.MAX_DEVICE_NAME_LENGTH) {
        throw badRequest("Device name must be 1..${SyncProtocol.MAX_DEVICE_NAME_LENGTH} characters")
    }
    if (device.platform.isBlank() || device.platform.length > SyncProtocol.MAX_PLATFORM_LENGTH) {
        throw badRequest("Platform must be 1..${SyncProtocol.MAX_PLATFORM_LENGTH} characters")
    }
}
