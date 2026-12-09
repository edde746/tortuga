package com.edde746.tortuga.downloads.android

import com.edde746.tortuga.downloads.KtorTransport
import com.edde746.tortuga.downloads.TransferListener
import com.edde746.tortuga.downloads.TransferRequest
import com.edde746.tortuga.downloads.TransferResult
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class TransferHostTest {
    private val directory: File = Files.createTempDirectory("tortuga-host").toFile()
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun cleanUp() {
        worker.cancel()
        directory.deleteRecursively()
    }

    @Test
    fun aStartWhileTheStoppedRunStillUnwindsWaitsForItAndKeepsTheNewRunsResult() = runBlocking {
        // Every answer's body stays open with nothing in it: each run waits for bytes until it is stopped.
        val http = HttpClient(MockEngine { respond(ByteChannel(), HttpStatusCode.OK, headersOf(HttpHeaders.ContentLength, "1000")) })
        val host = TransferHost().also { it.attach(worker) }
        val transport = WorkerTransport(KtorTransport(http) { null }, host)
        val listener = HeldListener()

        transport.start(request, listener)
        withTimeout(5.seconds) { listener.responses.receive() }

        // Stopped, the first run unwinds only after the download started again (a write held up by a slow volume).
        transport.stop("1")
        transport.start(request, listener)
        assertNull(withTimeoutOrNull(300.milliseconds) { listener.responses.receive() }, "the new run waits for the stopped one")
        listener.release.countDown()
        withTimeout(5.seconds) { listener.responses.receive() }

        assertEquals(emptyList(), listener.results, "the first run's late result doesn't end the new one")
        transport.stop("1")
        assertEquals(TransferResult.Stopped, withTimeout(5.seconds) { listener.ended.receive() }, "the new run stops")
        assertEquals(listOf<TransferResult>(TransferResult.Stopped), listener.results, "once")
    }

    private val request = TransferRequest(
        id = "1",
        url = "https://cdn.example/video.mkv",
        headers = emptyMap(),
        partPath = File(directory, "video.mkv.part").path,
        offset = 0,
        expectedSize = 1000,
        validator = null,
        title = "Video",
        wifiOnly = false,
    )

    /** Holds the first run in its answer until [release]. */
    private class HeldListener : TransferListener {
        val release = CountDownLatch(1)
        val responses = Channel<Unit>(Channel.UNLIMITED)
        val ended = Channel<TransferResult>(Channel.UNLIMITED)
        val results = CopyOnWriteArrayList<TransferResult>()
        private val answers = AtomicInteger()

        override fun onProgress(id: String, bytes: Long, totalBytes: Long?) = Unit

        override fun onResponse(id: String, validator: String?) {
            responses.trySend(Unit)
            if (answers.incrementAndGet() == 1) release.await()
        }

        override fun onResult(id: String, result: TransferResult) {
            results += result
            ended.trySend(result)
        }
    }
}
