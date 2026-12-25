package com.edde746.tortuga.ui.image

import coil3.ImageLoader
import coil3.PlatformContext
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.size.Size
import com.sun.net.httpserver.Headers
import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import okio.Path.Companion.toOkioPath
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Image
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource

/** The artwork disk cache: in the app's folder, readable by its owner alone, one writer at a time, renewed as it ages. */
class ArtworkCacheTest {
    private val parent: Path = Files.createTempDirectory("artwork-cache-test")
    private val directory = parent.resolve("artwork")

    @AfterTest
    fun delete() = parent.toFile().deleteRecursively().let { }

    /** The loader keeps artwork in the folder it is given, not Coil's default in the shared temporary folder. */
    @Test
    fun theLoaderKeepsArtworkInTheAppsFolderReadableByItsOwnerAlone() {
        val loader = artworkImageLoader(PlatformContext.INSTANCE, HttpClient(), directory.toFile()) { emptySet() }
        val cache = assertNotNull(loader.diskCache)
        assertEquals(directory.toOkioPath(), cache.directory)
        if ("posix" in FileSystems.getDefault().supportedFileAttributeViews()) {
            assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(directory))
        }
        cache.shutdown()
        loader.shutdown()
    }

    /** An addon's image address opens no file but the artwork saved with downloads: on Windows a path can name another computer. */
    @Test
    fun onlyFilesInTheArtworkFoldersAreOpened() = runBlocking {
        val folder = Files.createDirectories(parent.resolve("Tortuga"))
        val image = Bitmap().apply { allocN32Pixels(2, 2) }.let { Image.makeFromBitmap(it).encodeToData()!!.bytes }
        val saved = Files.write(folder.resolve("poster 1.png"), image)
        val other = Files.write(parent.resolve("other.png"), image)
        val loader = artworkImageLoader(PlatformContext.INSTANCE, HttpClient(), directory.toFile()) { setOf(folder.toString()) }
        suspend fun shows(address: String) =
            loader.execute(ImageRequest.Builder(PlatformContext.INSTANCE).data(address).build()) is SuccessResult

        assertTrue(shows(saved.toUri().toString()))
        for (address in listOf(other.toUri().toString(), "$other", "$folder/../other.png", "//localhost/share/x.png", "jar:$other")) {
            assertFalse(shows(address), address)
        }
        loader.diskCache?.shutdown()
        loader.shutdown()
    }

    /**
     * Stored artwork past its lifetime is asked about again: a new picture shows, an unchanged one stays, and so does the
     * stored one where its server fails or can't be reached.
     */
    @Test
    fun aStoredPicturePastItsLifetimeIsRenewedAndKeptWhereThatFails() = withServer { address, answers, asked ->
        val expired = mapOf("Cache-Control" to "max-age=0", "ETag" to "\"1\"")
        val clock = TestTimeSource()
        val loader = artworkImageLoader(PlatformContext.INSTANCE, HttpClient(), directory.toFile(), clock) { emptySet() }
        // A picture just asked about isn't again.
        suspend fun widthLater(): Int? {
            clock += 1.minutes
            return loader.width(address)
        }
        answers += Answer(200, picture(2), expired)
        assertEquals(2, widthLater())
        answers += Answer(304, null, expired)
        assertEquals(2, widthLater())
        assertEquals("\"1\"", asked.last()["If-None-Match"]?.single())
        answers += Answer(200, picture(3), expired)
        assertEquals(3, widthLater())
        answers += Answer(404, null, expired)
        assertEquals(3, widthLater(), "the server lost it")
        answers += Answer(503, null, emptyMap())
        assertEquals(3, widthLater())
        stopServer()
        assertEquals(3, widthLater(), "no connection")
        loader.diskCache?.shutdown()
        loader.shutdown()
    }

    /** A stored picture past its lifetime shows on every card that has it at once where its server can't be reached or lost it, asked once. */
    @Test
    fun everyCardOfAStoredPictureShowsItWhereItsServerFails() = withServer { address, answers, asked ->
        val clock = TestTimeSource()
        val loader = artworkImageLoader(PlatformContext.INSTANCE, HttpClient(), directory.toFile(), clock) { emptySet() }
        // Large enough that one card still reads it as the next asks.
        val stored = picture(1200, 1200)
        suspend fun cards() = coroutineScope { List(8) { async(Dispatchers.Default) { loader.width(address) } }.awaitAll() }
        answers += Answer(200, stored, mapOf("Cache-Control" to "max-age=0"))
        assertEquals(1200, loader.width(address))
        answers += Answer(404, null, emptyMap())
        assertEquals(List(8) { 1200 }, cards(), "the server lost it")
        assertEquals(2, asked.size)
        stopServer()
        repeat(3) {
            clock += 1.minutes
            assertEquals(List(8) { 1200 }, cards(), "no connection")
        }
        loader.diskCache?.shutdown()
        loader.shutdown()
    }

    /** Within its lifetime a stored picture shows without a request; a stored failure past its own is asked for again. */
    @Test
    fun storedArtworkCountsForItsLifetimeAlone() = withServer { address, answers, asked ->
        val loader = artworkImageLoader(PlatformContext.INSTANCE, HttpClient(), directory.toFile()) { emptySet() }
        answers += Answer(404, null, mapOf("Cache-Control" to "public, max-age=0"))
        assertNull(loader.width(address), "not there yet")
        answers += Answer(503, null, emptyMap())
        assertNull(loader.width(address), "a failure that isn't stored")
        // A lifetime that can't be read is over.
        answers += Answer(200, picture(2), mapOf("Expires" to "soon"))
        assertEquals(2, loader.width(address))
        answers += Answer(200, picture(3), mapOf("Cache-Control" to "public, max-age=600"))
        assertEquals(3, loader.width(address))
        assertEquals(3, loader.width(address))
        assertEquals(4, asked.size)
        // Without a lifetime of its own it has some days.
        answers += Answer(200, picture(4), emptyMap())
        assertEquals(4, loader.width("$address?plain"))
        assertEquals(4, loader.width("$address?plain"))
        assertEquals(5, asked.size)
        loader.diskCache?.shutdown()
        loader.shutdown()
    }

    /** An SVG drawing, as some addons' logos are, shows. */
    @Test
    fun anSvgDrawingShows() = withServer { address, answers, _ ->
        val loader = artworkImageLoader(PlatformContext.INSTANCE, HttpClient(), directory.toFile()) { emptySet() }
        val drawing = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 40 20"><rect width="40" height="20" fill="red"/></svg>"""
        answers += Answer(200, drawing.encodeToByteArray(), mapOf("Content-Type" to "image/svg+xml"))
        assertEquals(40, loader.width(address))
        loader.diskCache?.shutdown()
        loader.shutdown()
    }

    private class Answer(val code: Int, val body: ByteArray?, val headers: Map<String, String>)

    private var server: HttpServer? = null

    @AfterTest
    fun stopServer() {
        server?.stop(0)
        server = null
    }

    /** Runs [test] with a server's address, its answers in turn, and the headers of the requests it got. */
    private fun withServer(test: suspend (address: String, answers: MutableList<Answer>, asked: List<Headers>) -> Unit) = runBlocking {
        val answers = Collections.synchronizedList(mutableListOf<Answer>())
        val asked = Collections.synchronizedList(mutableListOf<Headers>())
        val started = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server = started
        started.createContext("/") { exchange ->
            asked += exchange.requestHeaders
            val answer = answers.removeAt(0)
            answer.headers.forEach { (name, value) -> exchange.responseHeaders[name] = value }
            exchange.sendResponseHeaders(answer.code, answer.body?.size?.toLong() ?: -1)
            answer.body?.let(exchange.responseBody::write)
            exchange.close()
        }
        started.start()
        test("http://127.0.0.1:${started.address.port}/art", answers, asked)
    }

    /** A picture of [width] × [height] pixels. */
    private fun picture(width: Int, height: Int = 2): ByteArray = Bitmap().apply { allocN32Pixels(width, height) }.let { Image.makeFromBitmap(it).encodeToData()!!.bytes }

    /** The width of the picture at [address], loaded past the memory cache; null where it fails. */
    private suspend fun ImageLoader.width(address: String): Int? = execute(
        ImageRequest.Builder(PlatformContext.INSTANCE).data(address).size(Size.ORIGINAL).memoryCachePolicy(CachePolicy.DISABLED).build(),
    ).image?.takeIf { it.width > 0 }?.width

    /** A second loader on a folder in use keeps its artwork in memory; the folder opens again once the first lets go. */
    @Test
    fun aFolderInUseOpensNoSecondDiskCacheUntilLetGo() {
        val first = assertNotNull(openArtworkDiskCache(directory.toFile()))
        assertNull(openArtworkDiskCache(directory.toFile()), "two writers on one journal")
        first.shutdown()
        assertNotNull(openArtworkDiskCache(directory.toFile())).shutdown()
    }
}
