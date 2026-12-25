package com.edde746.tortuga.ui.image

import coil3.PlatformContext
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import io.ktor.client.HttpClient
import kotlinx.coroutines.runBlocking
import okio.Path.Companion.toOkioPath
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Image
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The artwork disk cache: in the app's folder, readable by its owner alone, one writer at a time. */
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

    /** A second loader on a folder in use keeps its artwork in memory; the folder opens again once the first lets go. */
    @Test
    fun aFolderInUseOpensNoSecondDiskCacheUntilLetGo() {
        val first = assertNotNull(openArtworkDiskCache(directory.toFile()))
        assertNull(openArtworkDiskCache(directory.toFile()), "two writers on one journal")
        first.shutdown()
        assertNotNull(openArtworkDiskCache(directory.toFile())).shutdown()
    }
}
