package com.edde746.tortuga.downloads

import com.edde746.tortuga.data.downloads.NewDownload
import com.edde746.tortuga.data.settings.DeviceSetting
import com.edde746.tortuga.playback.resolve.headers
import com.edde746.tortuga.playback.resolve.lcgBytes
import com.edde746.tortuga.playback.session.urlStream
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.writeString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Downloads whose storage went away or lost its files: moved, found missing, and what they left deleted. */
class DownloadLocationsTest {
    private val bytes = lcgBytes(100_000, seed = 19)

    private val DownloadsHarness.card get() = DownloadLocation("volume:1", Path(root, "card").toString(), "SD card", removable = true)
    private val DownloadsHarness.device get() = DownloadLocation(DownloadLocation.INTERNAL, Path(root, "device").toString(), "Internal storage", removable = false)

    /** The film completed on a card, which was then taken out. */
    private suspend fun DownloadsHarness.filmOnAnAbsentCard(): Long {
        serveCdn(bytes)
        platform.locationList = listOf(device, card)
        data.deviceSettings.set(DeviceSetting.DownloadLocation, card.id)
        val id = install().enqueue(profileId, FILM, FILM.id, cdnChoice()).id
        settle()
        complete(fakeTransport.started.single())
        assertEquals(DownloadStatus.COMPLETED, download(id)?.status)
        platform.locationList = listOf(device)
        return id
    }

    /** A download of [videoId] an earlier session completed at [locationId], as [fileName] in `Movies`. */
    private suspend fun DownloadsHarness.completed(metaId: String, videoId: String, locationId: String): Long {
        val repo = data.downloads
        val meta = if (metaId == SHOW.id) SHOW else FILM
        val new = NewDownload(
            type = meta.type, metaId = metaId, videoId = videoId, title = meta.name, year = null, episodeTitle = null, season = null,
            episode = null, poster = null, thumbnail = null, stream = cdnChoice("$videoId.mkv"), locationId = locationId, keepSynced = metaId == SHOW.id,
        )
        val id = repo.enqueue(profileId, new, meta).id
        repo.setPath(id, "Movies/${fileName(videoId)}")
        repo.complete(id, 1000, null)
        return id
    }

    /** Without the colon of an episode's id, which a Windows file name can't hold. */
    private fun fileName(videoId: String) = "${videoId.replace(':', '-')}.mkv"

    private fun touch(path: Path) {
        path.parent?.let { SystemFileSystem.createDirectories(it) }
        SystemFileSystem.sink(path).buffered().use { it.writeString("x") }
    }

    @Test
    fun aTitleDeletedWithItsCardGoneDownloadsAgainAndTheOldFileGoesOnceTheCardIsBack() = downloadsTest(fake = true) { h ->
        val id = h.filmOnAnAbsentCard()
        val old = Path(h.fakeTransport.started.single().partPath.removeSuffix(DownloadNames.PART))
        h.manager.delete(h.profileId, id)
        h.settle()

        h.manager.enqueue(h.profileId, FILM, FILM.id, cdnChoice())
        h.settle()
        h.complete(h.fakeTransport.started.last())
        val local = assertNotNull(h.manager.localVideo(h.profileId, FILM.id, FILM.id))
        assertTrue(local.path.startsWith(h.device.path), local.path)
        assertTrue(SystemFileSystem.exists(old))

        h.platform.locationList = listOf(h.device, h.card)
        h.manager.refreshStorage()
        h.settle()
        assertFalse(SystemFileSystem.exists(old))
        assertTrue(SystemFileSystem.exists(Path(local.path)))
    }

    @Test
    fun retryingADownloadWhoseCardIsGoneStartsOverAtTheLocationChosenNow() = downloadsTest(fake = true) { h ->
        val id = h.filmOnAnAbsentCard()
        val old = Path(h.fakeTransport.started.single().partPath.removeSuffix(DownloadNames.PART))
        assertNull(h.manager.localVideo(h.profileId, FILM.id, FILM.id, failIfGone = true))
        h.settle()
        assertEquals(DownloadFailure(DownloadFailureKind.LOCATION_UNAVAILABLE), h.download(id)?.failure)

        h.manager.retry(id)
        h.settle()
        val request = h.fakeTransport.started.last()
        assertTrue(request.partPath.startsWith(h.device.path), request.partPath)
        assertEquals(0L, request.offset)
        h.complete(request)
        assertEquals(DownloadStatus.COMPLETED, h.download(id)?.status)

        h.platform.locationList = listOf(h.device, h.card)
        h.manager.refreshStorage()
        h.settle()
        assertFalse(SystemFileSystem.exists(old))
    }

    @Test
    fun retryingAFileTooLargeForItsVolumeMovesItToTheLocationChosenSince() = downloadsTest(fake = true) { h ->
        h.serveCdn(bytes)
        h.platform.locationList = listOf(h.device, h.card)
        h.platform.largestFile = bytes.size - 1L
        val manager = h.install()
        val id = manager.enqueue(h.profileId, FILM, FILM.id, cdnChoice()).id
        h.settle()
        assertEquals(DownloadFailure(DownloadFailureKind.FILE_TOO_LARGE), h.download(id)?.failure)

        h.platform.largestFile = null
        manager.setLocation(h.card.id)
        h.settle()
        manager.retry(id)
        h.settle()

        assertTrue(h.fakeTransport.started.single().partPath.startsWith(h.card.path))
    }

    /** A folder picked on a PC can hold another program's downloads, or another PC's Tortuga's. */
    @Test
    fun aFolderTheUserPicksKeepsThePartFilesOfOthersAndLosesTheOnesOfThisDevice() = downloadsTest(fake = true) { h ->
        h.serveCdn(bytes)
        h.platform.choosesFolder = true
        val folder = DownloadLocation.folder(Path(h.root, "media").toString())
        h.data.deviceSettings.set(DeviceSetting.DownloadLocation, folder.id)
        val others = Path(folder.path, "Movies", "Another film [0a1b2c3d].mkv.part")
        touch(others)
        val manager = h.install()
        val id = manager.enqueue(h.profileId, FILM, FILM.id, cdnChoice()).id
        h.settle()
        val request = h.fakeTransport.started.single()
        writePart(request, 1000)
        manager.pause(id)
        h.settle()

        // Cancelled while the drive is away.
        val away = Path(h.root, "away")
        SystemFileSystem.atomicMove(Path(folder.path), away)
        manager.cancel(h.profileId, id)
        h.settle()
        SystemFileSystem.atomicMove(away, Path(folder.path))
        assertTrue(SystemFileSystem.exists(Path(request.partPath)))
        manager.refreshStorage()
        h.settle()

        assertFalse(SystemFileSystem.exists(Path(request.partPath)))
        assertTrue(SystemFileSystem.exists(others))
    }

    /** A PC's Videos folder can be on a drive that isn't there at the launch. */
    @Test
    fun aPcsDefaultFolderWhoseDriveIsAwayKeepsItsDownloadsAndTheOnesDeletedGoOnceItIsBack() = downloadsTest(fake = true) { h ->
        val folder = DownloadLocation.folder(Path(h.root, "Videos").toString())
        h.platform.choosesFolder = true
        h.platform.locationList = listOf(folder)
        val film = h.completed(FILM.id, FILM.id, folder.id)
        val episode = h.completed(SHOW.id, "tt0903747:1:1", folder.id)
        val files = listOf(FILM.id, "tt0903747:1:1").map { Path(folder.path, "Movies", fileName(it)) }
        files.forEach(::touch)
        val away = Path(h.root, "away")
        SystemFileSystem.atomicMove(Path(folder.path), away)

        val manager = h.install()
        assertEquals(listOf<DownloadStatus?>(DownloadStatus.COMPLETED, DownloadStatus.COMPLETED), listOf(film, episode).map { h.download(it)?.status })
        manager.delete(h.profileId, film)
        h.settle()

        SystemFileSystem.atomicMove(away, Path(folder.path))
        manager.refreshStorage()
        h.settle()
        assertEquals(files.drop(1), files.filter(SystemFileSystem::exists))
        assertNotNull(manager.localVideo(h.profileId, SHOW.id, "tt0903747:1:1"))
    }

    /** A network share that drops while the launch goes through its files, whichever file it is at. */
    @Test
    fun aDriveThatGoesAwayWhileTheLaunchLooksForItsFilesKeepsItsDownloads() {
        for (operations in 0..5) downloadsTest(fake = true) { h ->
            val folder = DownloadLocation.folder(Path(h.root, "media").toString())
            h.platform.choosesFolder = true
            h.platform.locationList = listOf(folder)
            val ids = listOf(h.completed(FILM.id, FILM.id, folder.id), h.completed(SHOW.id, "tt0903747:1:1", folder.id))
            listOf(FILM.id, "tt0903747:1:1").forEach { touch(Path(folder.path, "Movies", fileName(it))) }

            h.io.held = true
            h.install()
            repeat(operations) {
                h.io.held = false
                h.io.held = true
                h.settle()
            }
            SystemFileSystem.atomicMove(Path(folder.path), Path(h.root, "away"))
            h.io.held = false
            h.settle()

            assertEquals(ids.map { DownloadStatus.COMPLETED }, ids.map { h.download(it)?.status }, "gone after $operations file operations")
        }
    }

    @Test
    fun anEpisodeQueuedFromTheSavedTitleKeepsTheAddonsPicturesWhenItsCardIsGone() = downloadsTest(fake = true) { h ->
        h.serveCdn(bytes)
        h.routes["img.example"] = { respond(ByteArray(10), HttpStatusCode.OK, headers(HttpHeaders.ContentType to "image/jpeg")) }
        h.platform.locationList = listOf(h.device, h.card)
        h.data.deviceSettings.set(DeviceSetting.DownloadLocation, h.card.id)
        val manager = h.install()
        manager.enqueue(h.profileId, SHOW, "tt0903747:1:1", cdnChoice("1.mkv"))
        h.settle()
        h.complete(h.fakeTransport.started.single())
        val saved = assertNotNull(manager.savedMeta("series", SHOW.id))
        assertTrue(assertNotNull(saved.preview.poster).startsWith("file:"), saved.preview.poster)
        h.platform.locationList = listOf(h.device)

        manager.enqueue(h.profileId, saved, "tt0903747:1:2", cdnChoice("2.mkv"))

        val meta = assertNotNull(h.data.downloads.savedMeta(SHOW.id)?.meta)
        assertEquals("https://img.example/bb.jpg", meta.preview.poster)
        assertEquals("https://img.example/1-1.jpg", meta.video("tt0903747:1:1")?.thumbnail)
    }

    @Test
    fun resumeAllLeavesAnEpisodeWithoutAStreamWaitingForAPickWhenItsCardIsGone() = downloadsTest(fake = true) { h ->
        h.serveCdn(bytes)
        h.serveStreams { videoId -> if (videoId.endsWith(":1:2")) emptyList() else listOf(urlStream("https://cdn.example/$videoId.mkv")) }
        h.platform.locationList = listOf(h.device, h.card)
        h.data.deviceSettings.set(DeviceSetting.DownloadLocation, h.card.id)
        val manager = h.install()
        manager.enqueueEpisodes(h.profileId, SHOW, season = 1, SeasonPick.ALL, reference = null)
        h.settle()
        h.platform.locationList = listOf(h.device)

        manager.resumeAll(h.profileId)
        h.settle()

        assertEquals(DownloadFailure(DownloadFailureKind.NO_STREAM), manager.all.value.single { it.videoId == "tt0903747:1:2" }.failure)
    }

    @Test
    fun theLaunchDeletesWhatAResetLeftInTheDevicesOwnStorageAlone() = downloadsTest(fake = true) { h ->
        h.platform.locationList = listOf(h.device, h.card)
        fun files(location: DownloadLocation) = listOf(
            Path(location.path, "Movies", "A film", "A film [0a1b2c3d].mkv"),
            Path(location.path, "Movies", "A film", "A film [0a1b2c3d]_subs", "0123456789abcdef.en.srt"),
            Path(location.path, "artwork", "0123456789abcdef.jpg"),
        )
        (files(h.device) + files(h.card)).forEach(::touch)
        val own = Path(h.device.path, "Movies", "Home video.mkv")
        touch(own)

        h.install()

        assertEquals(emptyList(), files(h.device).filter(SystemFileSystem::exists))
        assertTrue(SystemFileSystem.exists(own), "not named by the app")
        assertEquals(files(h.card), files(h.card).filter(SystemFileSystem::exists))
    }

    /** A device set up from a backup has the list of downloads, but not the files, which are left out of it. */
    @Test
    fun theLaunchFindsCompletedDownloadsWithoutTheirFileAndKeepSyncedFetchesThemAgain() = downloadsTest(fake = true) { h ->
        h.serveCdn(bytes)
        h.serveStreams { videoId -> listOf(urlStream("https://cdn.example/$videoId.mkv")) }
        h.platform.locationList = listOf(h.device, h.card)
        val repo = h.data.downloads
        val episode = h.completed(SHOW.id, "tt0903747:1:1", h.device.id)
        val film = h.completed(FILM.id, FILM.id, h.card.id)
        repo.setRule(h.profileId, SHOW.id, "series", 1, SHOW.name, null)
        h.network(online = false)

        val manager = h.install()

        assertEquals(DownloadFailure(DownloadFailureKind.FILE_MISSING), h.download(episode)?.failure)
        assertEquals(0L, h.download(episode)?.bytes)
        assertEquals(DownloadStatus.COMPLETED, h.download(film)?.status, "the card isn't in: nothing can be told of its files")

        h.network(online = true)
        assertEquals(DownloadStatus.DOWNLOADING, h.download(episode)?.status)
        assertEquals(2, manager.all.value.size)
    }
}
