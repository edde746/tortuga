package com.edde746.tortuga.server.http

import com.edde746.tortuga.server.service.SyncRecords
import com.edde746.tortuga.sync.api.SyncProtocol
import io.ktor.http.HttpHeaders
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.netty.NettyApplicationCall
import io.ktor.server.request.contentLength
import io.ktor.server.request.path
import io.ktor.util.AttributeKey
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * The heap that HTTP calls may hold at once: [total] bytes, shared by every call. A call reserves before it holds:
 * [CALL_BYTES] for itself and [BODY_COST] times its body's length before a byte of the body is read, and what it builds
 * once it knows the size (a pull's page, a push's stale records: [reserveBytes]). Everything a call reserved returns
 * once it has ended and its answer's last byte is with the kernel, or its connection closed. A call that finds no room
 * is answered 503 with Retry-After ([ServerBusy]), as when every database connection is busy; one whose body is longer
 * than its path takes, or that alone needs more than [total], is answered 413. On Netty a request also holds what came
 * in with it until its call is admitted ([BodyGate]), so the bytes of requests not yet admitted count too.
 *
 * No client takes it all: the calls of one address that haven't shown a session hold at most [strangerMost] together,
 * those with one [memberMost] for each address and each account, and a reservation larger than a small call's
 * ([SMALL_CALL_BYTES]) leaves [spare] free, so that sign-ins, refreshes and small syncs get in beside large ones.
 */
class ByteBudget(val total: Long) {
    private val reserved = AtomicLong()

    /** What each client holds of [reserved], by address or account; none at zero. Guards itself. */
    private val clients = HashMap<String, Long>()

    /** Room for one call of [ENGINE_BODY_BYTES], the largest a call without a session reserves. */
    private val strangerMost = maxOf(total / 8, CALL_BYTES + BODY_COST * ENGINE_BODY_BYTES)

    /** Room for the largest push. */
    private val memberMost = maxOf(total / 2, PUSH_MOST_BYTES)

    /** None on a budget that just holds the largest push. */
    private val spare = (total - PUSH_MOST_BYTES).coerceIn(0, total / 8)

    /** What the calls in progress have reserved. */
    val held: Long get() = reserved.get()

    fun tryReserve(bytes: Long): Boolean {
        while (true) {
            val current = reserved.get()
            if (current + bytes > total) return false
            if (reserved.compareAndSet(current, current + bytes)) return true
        }
    }

    fun release(bytes: Long) {
        reserved.addAndGet(-bytes)
    }

    /** [tryReserve] for a call of [holders] (its address, its account), with a session or without ([member]). */
    internal fun tryReserve(bytes: Long, holders: List<String>, member: Boolean): Boolean = synchronized(clients) {
        val most = if (member) memberMost else strangerMost
        if (holders.any { (clients[it] ?: 0) + bytes > most }) return false
        val room = if (bytes > SMALL_CALL_BYTES) spare else 0
        if (!tryReserve(bytes + room)) return false
        release(room)
        holders.forEach { clients[it] = (clients[it] ?: 0) + bytes }
        true
    }

    internal fun release(bytes: Long, holders: List<String>) {
        synchronized(clients) {
            holders.forEach { holder -> clients.computeIfPresent(holder) { _, held -> (held - bytes).takeIf { it > 0 } } }
        }
        release(bytes)
    }

    companion object {
        /**
         * What a body costs per byte of its length while it is read and parsed and what it turned into is kept: a push
         * holds its body, then its records' compact JSON, then their sealed copies (each no larger than the body).
         */
        const val BODY_COST = 3

        /** What a call holds besides its body and what it builds: the engine's request, headers and coroutine. */
        const val CALL_BYTES = 8L * 1024

        /**
         * What the engine buffers of a body before the call reads it (Ktor's request channel holds up to 1 MiB): a body
         * without a Content-Length counts as at least this long.
         */
        const val ENGINE_BODY_BYTES = 1L shl 20

        /** The largest body of every request but a push: a sign-in's ID token and code, a tracker's tokens, all under 24 KiB. */
        const val SMALL_BODY_BYTES = 64L * 1024

        /** What a call with a body of [SMALL_BODY_BYTES] reserves at admission. */
        const val SMALL_CALL_BYTES = CALL_BYTES + BODY_COST * SMALL_BODY_BYTES

        /**
         * The hosted default: a quarter of [heap] (server/README.md, Memory and load). A heap whose quarter can't hold the
         * largest push ([PUSH_MOST_BYTES]) fails, naming the heap the server needs: every such push would get 413.
         */
        fun ofHeap(heap: Long = Runtime.getRuntime().maxMemory()): Long {
            val needed = 4 * PUSH_MOST_BYTES
            require(heap / 4 >= PUSH_MOST_BYTES) {
                "The heap is ${heap shr 20} MiB, and a push of the largest body (${SyncProtocol.MAX_REQUEST_BYTES shr 20} MiB) " +
                    "needs a heap of at least ${(needed + (1 shl 20) - 1) shr 20} MiB, a quarter of it for requests: raise -Xmx or " +
                    "-XX:MaxRAMPercentage"
            }
            return heap / 4
        }
    }
}

/**
 * What the parser holds per byte of the longest string it copies, besides the body: the string's characters twice, two
 * bytes each (as read, and joined), its compact copy while that doubles, and the copy's final array.
 */
internal const val PARSE_COST = 7L

/**
 * The most a push reserves of the byte budget: the call and its largest body, its longest string's parse, and twice its
 * stale records, which stop once those before the last reach [SyncRecords.PAGE_BYTES] (the last is at most a record and
 * its id, each sealed, and the answer's 96 bytes; 1 KiB covers those). The server doesn't start on a heap whose budget
 * is smaller ([ByteBudget.ofHeap]).
 */
internal const val PUSH_MOST_BYTES: Long = ByteBudget.CALL_BYTES + ByteBudget.BODY_COST * SyncProtocol.MAX_REQUEST_BYTES +
    PARSE_COST * SyncProtocol.MAX_RECORD_BYTES +
    2 * (SyncRecords.PAGE_BYTES + SyncProtocol.MAX_RECORD_BYTES + 4L * SyncProtocol.MAX_RECORD_ID_LENGTH + 1024)

/** What one call from [address] has reserved of a [ByteBudget]; all of it returns once the call's answer is sent. */
internal class CallBytes(private val budget: ByteBudget, private val address: String) {
    private class Share(val bytes: Long, val holders: List<String>)

    private val shares = ArrayList<Share>(2)

    /** The body of a call that shows its session first ([admitBody]): its length, and the gate that holds it back. */
    var waitingBody: Long? = null
    var gate: BodyGate? = null

    /** Reserves [bytes], counted for [account] once the call has a session. */
    @Synchronized
    fun reserve(bytes: Long, account: UUID?) {
        if (shares.sumOf { it.bytes } + bytes > budget.total) throw tooLarge("Request needs more memory than the server has for requests")
        val holders = if (account == null) listOf("stranger $address") else listOf("address $address", "account $account")
        if (!budget.tryReserve(bytes, holders, member = account != null)) throw ServerBusy("No memory free for the request")
        shares += Share(bytes, holders)
    }

    @Synchronized
    fun releaseAll() {
        shares.forEach { budget.release(it.bytes, it.holders) }
        shares.clear()
    }
}

private val CallBytesKey = AttributeKey<CallBytes>("tortuga.callBytes")

/**
 * Reserves [bytes] more of the budget for this call until it ends: 503 [ServerBusy] when there is no room, 413 when the
 * budget could never hold them.
 */
fun ApplicationCall.reserveBytes(bytes: Long) =
    attributes[CallBytesKey].reserve(bytes, attributes.getOrNull(BearerKey)?.session?.accountId)

/**
 * Admits a body that [installByteBudget] left waiting: [authenticate] first shows the call's session (it throws for a
 * token that has none, and the body is never read), then the body's bytes are reserved, counted for its account, and it
 * is read on. Does nothing for a body admitted already.
 */
suspend fun ApplicationCall.admitBody(authenticate: suspend () -> Unit) {
    val bytes = attributes[CallBytesKey]
    val length = bytes.waitingBody ?: return
    authenticate()
    reserveBytes(ByteBudget.BODY_COST * length)
    bytes.waitingBody = null
    bytes.gate?.admitted()
}

/**
 * Returns what this call has reserved, before it ends: a call that stays open once its work is done (a notice stream,
 * which [SyncEvents][com.edde746.tortuga.server.service.SyncEvents] budgets) would hold it for hours.
 */
fun ApplicationCall.releaseBytes() = attributes.getOrNull(CallBytesKey)?.releaseAll()

/**
 * Admits every call against [budget] before anything reads its body, and returns what the call reserved once it ended
 * and, on Netty, its answer is sent ([BodyGate.ended]). [bodyLimit] is the largest body a path takes: a Content-Length
 * past it is refused (413) at once, and a body without one (chunked) counts as the limit, or
 * [ByteBudget.ENGINE_BODY_BYTES] when that is more. On Netty, the connection's [BodyGate] learns the outcome: an
 * admitted call's body is read on, a refused call's connection closes once it is answered. A body past
 * [ByteBudget.SMALL_BODY_BYTES] on a path [needsSession] names waits, unread and not reserved, until its route has
 * looked its session up ([admitBody]).
 */
fun Application.installByteBudget(budget: ByteBudget, needsSession: (String) -> Boolean = { false }, bodyLimit: (String) -> Long) {
    intercept(ApplicationCallPipeline.Plugins) {
        // On Netty, the connection's reads wait for this call's admission ([BodyGate]); another engine has none.
        val gate = (call as? NettyApplicationCall)?.context?.pipeline()?.get(BodyGate::class.java)
        val path = call.request.path()
        val limit = bodyLimit(path)
        val bytes = CallBytes(budget, call.clientAddress)
        call.attributes.put(CallBytesKey, bytes)
        try {
            try {
                val declared = call.request.contentLength()
                if (declared != null && declared > limit) throw tooLarge("Request body too large")
                // A request without Content-Length and without Transfer-Encoding has no body (HTTP/1.1).
                val length = declared ?: when {
                    call.request.headers.contains(HttpHeaders.TransferEncoding) -> maxOf(limit, ByteBudget.ENGINE_BODY_BYTES)
                    else -> 0
                }
                if (length > ByteBudget.SMALL_BODY_BYTES && needsSession(path)) {
                    bytes.reserve(ByteBudget.CALL_BYTES, account = null)
                    bytes.waitingBody = length
                    bytes.gate = gate
                } else {
                    bytes.reserve(ByteBudget.CALL_BYTES + ByteBudget.BODY_COST * length, account = null)
                }
            } catch (e: Throwable) {
                gate?.refused()
                throw e
            }
            if (bytes.waitingBody == null) gate?.admitted()
            proceed()
        } finally {
            if (gate == null) bytes.releaseAll() else gate.ended(bytes)
        }
    }
}
