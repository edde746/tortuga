package com.edde746.tortuga.net

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.utils.io.core.toByteArray
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.Foundation.NSURL
import platform.Foundation.NSURLCache
import platform.Foundation.NSURLRequest
import platform.Foundation.NSURLSession
import platform.Foundation.dataTaskWithURL
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_global_queue
import platform.posix.AF_INET
import platform.posix.INADDR_LOOPBACK
import platform.posix.QOS_CLASS_DEFAULT
import platform.posix.SOCK_STREAM
import platform.posix.accept
import platform.posix.bind
import platform.posix.close
import platform.posix.getsockname
import platform.posix.listen
import platform.posix.recv
import platform.posix.send
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.socklen_tVar
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalForeignApi::class)
class PlatformHttpEngineTest {
    /** The shared URL cache is a plain file: an answer there leaves the link's key and the token on disk. */
    @Test
    fun answersStayOutOfTheSystemsUrlCache() = runBlocking {
        val server = socket(AF_INET, SOCK_STREAM, 0)
        val port = listenOnLoopback(server)
        val client = HttpClient(platformHttpEngine)
        try {
            answer(server, times = 2)
            val link = "http://127.0.0.1:$port/key/manifest.json"
            assertEquals(BODY, client.get(link) { header("Authorization", "Bearer token") }.bodyAsText())

            // Another session's answer, asked for later, has arrived there.
            val control = "http://127.0.0.1:$port/control"
            NSURLSession.sharedSession.dataTaskWithURL(NSURL(string = control)).resume()
            withTimeout(10.seconds) { while (cached(control) == null) delay(20.milliseconds) }
            assertNull(cached(link))
        } finally {
            client.close()
            close(server)
            NSURLCache.sharedURLCache.removeAllCachedResponses()
        }
    }

    private fun cached(link: String) = NSURLCache.sharedURLCache.cachedResponseForRequest(NSURLRequest(NSURL(string = link)))

    /** Binds [server] to a free port of the loopback and listens there; the port. */
    private fun listenOnLoopback(server: Int): Int = memScoped {
        val address = alloc<sockaddr_in>()
        address.sin_family = AF_INET.convert()
        address.sin_addr.s_addr = swapped(INADDR_LOOPBACK)
        val size = alloc<socklen_tVar>()
        size.value = sizeOf<sockaddr_in>().convert()
        check(bind(server, address.ptr.reinterpret(), size.value) == 0) { "no port to bind" }
        check(listen(server, 4) == 0) { "can't listen" }
        check(getsockname(server, address.ptr.reinterpret(), size.ptr) == 0) { "no address" }
        val port = address.sin_port.toInt()
        (port and 0xFF shl 8) or (port shr 8)
    }

    private fun swapped(address: UInt): UInt =
        (address and 0xFFu shl 24) or (address and 0xFF00u shl 8) or (address shr 8 and 0xFF00u) or (address shr 24)

    /** Answers the next [times] requests to [server] with [BODY], cacheable, off this thread. */
    private fun answer(server: Int, times: Int) = dispatch_async(dispatch_get_global_queue(QOS_CLASS_DEFAULT.convert(), 0u)) {
        val head = "HTTP/1.1 200 OK\r\nCache-Control: max-age=600\r\nContent-Length: ${BODY.length}\r\nConnection: close\r\n\r\n"
        val answer = (head + BODY).toByteArray()
        repeat(times) {
            val connection = accept(server, null, null)
            ByteArray(4096).usePinned { recv(connection, it.addressOf(0), 4096u, 0) }
            answer.usePinned { send(connection, it.addressOf(0), answer.size.convert(), 0) }
            close(connection)
        }
    }

    private companion object {
        const val BODY = "{}"
    }
}
