package com.edde746.tortuga.desktop

import com.edde746.tortuga.net.TortugaHttpClient
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertNull

/** The media controls' artwork, fetched by the app ([fetchArtwork]): the OS gets the bytes, never the URL. */
class ArtworkTest {
    private val image = Random(3).nextBytes(40_000)
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val http = TortugaHttpClient.create("test")

    init {
        server.createContext("/KEY/poster/tt1.jpg") { exchange ->
            exchange.sendResponseHeaders(200, image.size.toLong())
            exchange.responseBody.use { it.write(image) }
        }
        server.createContext("/missing") { exchange ->
            exchange.sendResponseHeaders(404, -1)
            exchange.close()
        }
        server.start()
    }

    @AfterTest
    fun stop() {
        server.stop(0)
        http.close()
    }

    private val base get() = "http://127.0.0.1:${server.address.port}"

    @Test
    fun theArtworkComesThroughTheAppsClient() = runBlocking {
        assertContentEquals(image, fetchArtwork(http, "$base/KEY/poster/tt1.jpg", maxBytes = image.size.toLong()))
    }

    @Test
    fun aFailedOrOversizedAnswerIsNoArtwork() = runBlocking {
        assertNull(fetchArtwork(http, "$base/missing", maxBytes = image.size.toLong()))
        assertNull(fetchArtwork(http, "$base/KEY/poster/tt1.jpg", maxBytes = image.size - 1L))
    }
}
