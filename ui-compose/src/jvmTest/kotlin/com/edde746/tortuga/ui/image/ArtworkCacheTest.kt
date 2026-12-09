package com.edde746.tortuga.ui.image

import coil3.PlatformContext
import io.ktor.client.HttpClient
import okio.Path.Companion.toOkioPath
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The artwork disk cache: in the app's folder, readable by its owner alone, one writer at a time. */
class ArtworkCacheTest {
    private val parent: Path = Files.createTempDirectory("artwork-cache-test")
    private val directory = parent.resolve("artwork")

    @AfterTest
    fun delete() = parent.toFile().deleteRecursively().let { }

    /** The loader keeps artwork in the folder it is given, not Coil's default in the shared temporary folder. */
    @Test
    fun theLoaderKeepsArtworkInTheAppsFolderReadableByItsOwnerAlone() {
        val loader = artworkImageLoader(PlatformContext.INSTANCE, HttpClient(), directory.toFile())
        val cache = assertNotNull(loader.diskCache)
        assertEquals(directory.toOkioPath(), cache.directory)
        if ("posix" in FileSystems.getDefault().supportedFileAttributeViews()) {
            assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(directory))
        }
        cache.shutdown()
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
