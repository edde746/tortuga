package com.edde746.tortuga.desktop

import com.edde746.tortuga.desktop.linux.MprisArtwork
import com.edde746.tortuga.net.TortugaHttpClient
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/** The media controls' artwork: fetched by the app ([fetchArtwork]), handed to MPRIS as a private file ([MprisArtwork]). */
class ArtworkTest {
    private val image = Random(3).nextBytes(40_000)
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val http = TortugaHttpClient.create("test")
    private val folder: Path = Files.createTempDirectory("artwork")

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

    @OptIn(ExperimentalPathApi::class)
    @AfterTest
    fun stop() {
        server.stop(0)
        http.close()
        folder.deleteRecursively()
    }

    private val base get() = "http://127.0.0.1:${server.address.port}"

    @Test
    fun theArtworkComesThroughTheAppsClient() = runBlocking {
        assertContentEquals(image, fetchArtwork(http, "$base/KEY/poster/tt1.jpg"))
    }

    @Test
    fun aFailedOrOversizedAnswerIsNoArtwork() = runBlocking {
        assertNull(fetchArtwork(http, "$base/missing"))
        assertNull(fetchArtwork(http, "$base/KEY/poster/tt1.jpg", maxBytes = image.size - 1L))
    }

    /** MPRIS gets a file of the bytes only this user can read, never the URL; a newer one replaces it, and none is left. */
    @Test
    fun mprisGetsAPrivateFileOfTheBytes() {
        assumeTrue("POSIX permissions", "posix" in FileSystems.getDefault().supportedFileAttributeViews())
        val directory = folder.resolve("com.edde746.tortuga-artwork")
        val artwork = MprisArtwork(directory)
        val first = Path.of(URI(artwork.write(image)))
        assertContentEquals(image, Files.readAllBytes(first))
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(first)))
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(directory)))

        val second = Path.of(URI(artwork.write(byteArrayOf(1, 2, 3))))
        assertFalse(Files.exists(first), "the earlier artwork is gone")
        assertFalse(first == second, "a new name, which clients don't take from their cache")

        artwork.clear()
        assertFalse(Files.exists(directory))
    }
}
