package com.edde746.tortuga.downloads

import com.edde746.tortuga.addons.Loadable
import com.edde746.tortuga.data.downloads.DownloadStream
import com.edde746.tortuga.data.downloads.SavedSubtitle
import com.edde746.tortuga.data.library.librarySnapshot
import com.edde746.tortuga.data.settings.DeviceSetting
import com.edde746.tortuga.data.settings.ProfileSetting
import com.edde746.tortuga.model.Stream
import com.edde746.tortuga.playback.session.STREAM_ADDON
import com.edde746.tortuga.playback.session.choice
import com.edde746.tortuga.playback.session.json
import com.edde746.tortuga.playback.session.urlStream
import com.edde746.tortuga.playback.resolve.lcgBytes
import com.edde746.tortuga.playback.resolve.headers
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.launch
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DownloadManagerTest {
    private val bytes = lcgBytes(400_000, seed = 3)

    @Test
    fun aMovieResolvesDownloadsAndCompletesUnderItsName() = downloadsTest { h ->
        h.serveCdn(bytes)
        val manager = h.install()

        val queued = manager.enqueue(h.profileId, FILM, FILM.id, cdnChoice())
        assertEquals(DownloadStatus.QUEUED, queued.status)
        h.settle()

        val done = assertNotNull(h.download(queued.id))
        assertEquals(DownloadStatus.COMPLETED, done.status)
        assertEquals(bytes.size.toLong(), done.bytes)
        assertEquals(bytes.size.toLong(), done.totalBytes)
        val tag = DownloadNames.tag("movie", FILM.id, FILM.id)
        val path = "Movies/The Shawshank Redemption (1994)/The Shawshank Redemption (1994) [$tag].mkv"
        assertContentEquals(bytes, read(h.file(path)))
        assertFalse(h.exists("$path.part"))

        val local = assertNotNull(manager.localVideo(h.profileId, FILM.id, FILM.id))
        assertEquals(h.file(path).toString(), local.path)
        assertEquals(bytes.size.toLong(), local.size)
        assertEquals("film.mkv", local.filename)
        assertEquals(cdnChoice(), local.stream)
        assertNull(manager.localVideo("another profile", FILM.id, FILM.id))
    }

    @Test
    fun downloadsRunOneAtATimeOldestFirst() = downloadsTest(fake = true) { h ->
        h.serveCdn(bytes)
        val manager = h.install()
        val first = manager.enqueue(h.profileId, SHOW, "tt0903747:1:1", cdnChoice("1.mkv"))
        h.wallClock.now += 1000
        val second = manager.enqueue(h.profileId, SHOW, "tt0903747:1:2", cdnChoice("2.mkv"))
        h.wallClock.now += 1000
        val third = manager.enqueue(h.profileId, SHOW, "tt0903747:1:3", cdnChoice("3.mkv"))
        h.settle()

        assertEquals(listOf(first.id.toString()), h.fakeTransport.started.map { it.id })
        assertEquals(DownloadStatus.DOWNLOADING, h.download(first.id)?.status)
        assertEquals(DownloadStatus.QUEUED, h.download(second.id)?.status)
        assertEquals(DownloadStatus.QUEUED, h.download(third.id)?.status)

        h.complete(h.fakeTransport.started.last())
        assertEquals(DownloadStatus.COMPLETED, h.download(first.id)?.status)
        assertEquals(listOf(first.id, second.id).map { it.toString() }, h.fakeTransport.started.map { it.id })

        h.data.deviceSettings.set(DeviceSetting.DownloadsAtOnce, 2)
        h.settle()
        assertEquals(listOf(first.id, second.id, third.id).map { it.toString() }, h.fakeTransport.started.map { it.id })
    }

    @Test
    fun anInterruptedTransferResumesWithRangeAndIfRange() = downloadsTest { h ->
        var cut = true
        h.routes["cdn.example"] = { request ->
            if (request.headers[HttpHeaders.Range] == null && cut) {
                // The first transfer's connection drops after 150 000 bytes.
                cut = false
                respond(bytes.copyOf(150_000), HttpStatusCode.OK, headers(HttpHeaders.ContentLength to "${bytes.size}", HttpHeaders.ETag to "\"v1\""))
            } else {
                serveVideo(request, bytes)
            }
        }
        val manager = h.install()
        val id = manager.enqueue(h.profileId, FILM, FILM.id, cdnChoice()).id
        h.settle()

        assertEquals(DownloadStatus.QUEUED, h.download(id)?.status)
        assertEquals(150_000L, h.download(id)?.bytes)
        h.advance(DownloadWorker.RETRY_DELAY)

        assertEquals(DownloadStatus.COMPLETED, h.download(id)?.status)
        val transfers = h.transferRequests()
        assertEquals(listOf(null, "bytes=150000-"), transfers.map { it.headers[HttpHeaders.Range] })
        assertEquals("\"v1\"", transfers.last().headers[HttpHeaders.IfRange])
        val local = assertNotNull(manager.localVideo(h.profileId, FILM.id, FILM.id))
        assertContentEquals(bytes, read(Path(local.path)))
    }

    @Test
    fun anExpiredLinkIsResolvedAgainAndTheSameFileResumes() = downloadsTest { h ->
        var transfers = 0
        h.routes["cdn.example"] = { request ->
            if (!isTransfer(request)) {
                serveVideo(request, bytes)
            } else {
                when (transfers++) {
                    0 -> respond(bytes.copyOf(150_000), HttpStatusCode.OK, headers(HttpHeaders.ContentLength to "${bytes.size}", HttpHeaders.ETag to "\"v1\""))
                    1 -> respond("expired", HttpStatusCode.Forbidden)
                    else -> serveVideo(request, bytes)
                }
            }
        }
        val manager = h.install()
        val id = manager.enqueue(h.profileId, FILM, FILM.id, cdnChoice()).id
        h.settle()
        h.advance(DownloadWorker.RETRY_DELAY)

        assertEquals(DownloadStatus.COMPLETED, h.download(id)?.status)
        assertEquals(listOf(null, "bytes=150000-", "bytes=150000-"), h.transferRequests().map { it.headers[HttpHeaders.Range] })
        assertEquals(2, h.http.requests.count { it.headers[HttpHeaders.Range] == "bytes=0-65535" }, "the retry reuses the resolve; the 403 resolves again")
        assertContentEquals(bytes, read(Path(assertNotNull(manager.localVideo(h.profileId, FILM.id, FILM.id)).path)))
    }

    @Test
    fun aFileOfAnotherSizeAfterExpiryStartsOver() = downloadsTest { h ->
        val replaced = lcgBytes(350_000, seed = 9)
        var current = bytes
        var transfers = 0
        h.routes["cdn.example"] = { request ->
            if (!isTransfer(request)) {
                serveVideo(request, current)
            } else {
                when (transfers++) {
                    0 -> {
                        current = replaced
                        respond(bytes.copyOf(150_000), HttpStatusCode.OK, headers(HttpHeaders.ContentLength to "${bytes.size}", HttpHeaders.ETag to "\"v1\""))
                    }
                    1 -> respond("expired", HttpStatusCode.Gone)
                    else -> serveVideo(request, current, etag = "\"v2\"")
                }
            }
        }
        val manager = h.install()
        val id = manager.enqueue(h.profileId, FILM, FILM.id, cdnChoice()).id
        h.settle()
        h.advance(DownloadWorker.RETRY_DELAY)

        assertEquals(DownloadStatus.COMPLETED, h.download(id)?.status)
        assertEquals(listOf(null, "bytes=150000-", null), h.transferRequests().map { it.headers[HttpHeaders.Range] })
        assertContentEquals(replaced, read(Path(assertNotNull(manager.localVideo(h.profileId, FILM.id, FILM.id)).path)))
    }

    @Test
    fun aStreamThatNoLongerResolvesIsFoundAgainInItsAddon() = downloadsTest { h ->
        h.serveCdn(bytes)
        var lazyHits = 0
        h.routes["lazy.example"] = { if (lazyHits++ == 0) respond("", HttpStatusCode.NotFound) else redirectTo("https://cdn.example/film.mkv") }
        h.serveStreams { listOf(urlStream("https://lazy.example/play/abc", name = "Renamed")) }
        val manager = h.install()

        val id = manager.enqueue(h.profileId, FILM, FILM.id, choice(urlStream("https://lazy.example/play/abc", name = "Original"))).id
        h.settle()

        assertEquals(DownloadStatus.COMPLETED, h.download(id)?.status)
        assertEquals("Renamed", (h.data.downloads.download(id)?.stream as? DownloadStream.Picked)?.choice?.stream?.name)
    }

    @Test
    fun aDeadLinkIsAskedForAgainPastTheCachedAnswer() = downloadsTest { h ->
        h.serveCdn(bytes)
        var answers = 0
        h.routes["streams.example.com"] = {
            val stream = """{"url":"https://links.example/${++answers}","behaviorHints":{"filename":"film.mkv"}}"""
            if (answers == 2) {
                respond("", HttpStatusCode.ServiceUnavailable)
            } else {
                respond("""{"streams":[$stream]}""", headers = headers(HttpHeaders.CacheControl to "max-age=3600"))
            }
        }
        h.routes["links.example"] = { request ->
            if (request.url.segments.last() == "1") respond("", HttpStatusCode.Gone) else redirectTo("https://cdn.example/film.mkv")
        }
        val manager = h.install()
        val listed = h.graph.aggregator.streams(listOf(STREAM_ADDON), "movie", FILM.id).last().single().state
        val stream = assertIs<Loadable.Ready<List<Stream>>>(listed).content.single()

        val id = manager.enqueue(h.profileId, FILM, FILM.id, choice(stream)).id
        h.settle()
        assertEquals(DownloadStatus.QUEUED, h.download(id)?.status, "its addon is down: the stored answer doesn't stand in")
        h.advance(DownloadWorker.RETRY_DELAY)

        assertEquals(DownloadStatus.COMPLETED, h.download(id)?.status)
        assertEquals(3, answers)
    }

    /** The addon sends no streams but the ones its title carries: while it is down, the stream isn't gone. */
    @Test
    fun aDeadLinkATitleCarriesWaitsForItsAddon() = downloadsTest { h ->
        h.serveCdn(bytes)
        val stream = urlStream("https://links.example/play")
        var asked = 0
        h.serveMeta(listOf(SHOW.copy(videos = SHOW.videos.map { it.copy(streams = listOf(stream)) }))) { asked++ == 0 }
        h.routes["links.example"] = { if (asked < 2) respond("", HttpStatusCode.Gone) else redirectTo("https://cdn.example/film.mkv") }
        val profile = h.createProfile("Sam", listOf(META_ADDON))
        val manager = h.install()

        val id = manager.enqueue(profile, SHOW, "tt0903747:1:1", choice(stream, META_ADDON)).id
        h.settle()
        assertEquals(DownloadStatus.QUEUED, h.download(id)?.status)
        h.advance(DownloadWorker.RETRY_DELAY)

        assertEquals(DownloadStatus.COMPLETED, h.download(id)?.status)
    }

    @Test
    fun aStreamItsAddonNoLongerOffersIsGone() = downloadsTest { h ->
        h.routes["lazy.example"] = { respond("", HttpStatusCode.NotFound) }
        h.serveStreams { listOf(urlStream("https://lazy.example/play/other")) }
        val manager = h.install()

        val id = manager.enqueue(h.profileId, FILM, FILM.id, choice(urlStream("https://lazy.example/play/abc"))).id
        h.settle()

        assertEquals(DownloadFailure(DownloadFailureKind.STREAM_GONE), h.download(id)?.failure)
        assertEquals(DownloadStatus.FAILED, h.download(id)?.status)
    }

    @Test
    fun aFileShorterThanAnnouncedFailsAndIsDeleted() = downloadsTest(fake = true) { h ->
        h.serveCdn(bytes)
        val manager = h.install()
        val id = manager.enqueue(h.profileId, FILM, FILM.id, cdnChoice()).id
        h.settle()
        val request = h.fakeTransport.started.single()

        h.complete(request, size = bytes.size - 10L)

        assertEquals(DownloadFailure(DownloadFailureKind.SIZE_MISMATCH), h.download(id)?.failure)
        assertFalse(SystemFileSystem.exists(Path(request.partPath)))
    }

    @Test
    fun anErrorVideoIsNeverDownloaded() = downloadsTest { h ->
        h.serveCdn(bytes)
        val manager = h.install()

        val id = manager.enqueue(h.profileId, FILM, FILM.id, cdnChoice("videos/downloading_v2.mp4")).id
        h.settle()

        assertEquals(DownloadFailure(DownloadFailureKind.ERROR_VIDEO), h.download(id)?.failure)
        assertTrue(h.transferRequests().isEmpty())
    }

    @Test
    fun aStreamFoundAgainThatIsAnErrorVideoIsNeverDownloaded() = downloadsTest { h ->
        h.serveCdn(bytes)
        var lazyHits = 0
        h.routes["lazy.example"] = { if (lazyHits++ == 0) respond("", HttpStatusCode.NotFound) else redirectTo("https://cdn.example/videos/downloading_v2.mp4") }
        h.serveStreams { listOf(urlStream("https://lazy.example/play/abc")) }
        val manager = h.install()

        val id = manager.enqueue(h.profileId, FILM, FILM.id, choice(urlStream("https://lazy.example/play/abc"))).id
        h.settle()

        assertEquals(DownloadFailure(DownloadFailureKind.ERROR_VIDEO), h.download(id)?.failure)
        assertTrue(h.transferRequests().isEmpty())
    }

    @Test
    fun aPlaylistLinkIsRefusedBeforeTransferring() = downloadsTest { h ->
        h.serveCdn(bytes)
        val manager = h.install()

        val id = manager.enqueue(h.profileId, FILM, FILM.id, cdnChoice("live/index.m3u8")).id
        h.settle()

        assertEquals(DownloadFailure(DownloadFailureKind.UNSUPPORTED), h.download(id)?.failure)
        assertTrue(h.transferRequests().isEmpty())
    }

    @Test
    fun aPlaylistServedWithoutItsExtensionIsRefusedOnceItArrives() = downloadsTest { h ->
        val playlist = "#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXTINF:10.0,\nsegment0.ts\n#EXT-X-ENDLIST\n".encodeToByteArray()
        h.serveCdn(playlist)
        val manager = h.install()

        val id = manager.enqueue(h.profileId, FILM, FILM.id, cdnChoice("play/abc")).id
        h.settle()

        assertEquals(DownloadStatus.FAILED, h.download(id)?.status)
        assertEquals(DownloadFailure(DownloadFailureKind.UNSUPPORTED), h.download(id)?.failure)
        assertNull(manager.localVideo(h.profileId, FILM.id, FILM.id))
        assertTrue(SystemFileSystem.list(h.file("Movies/The Shawshank Redemption (1994)")).isEmpty(), "nothing kept")
    }

    @Test
    fun aFileThatCantBeDeletedWithItsDownloadIsDeletedLater() = downloadsTest { h ->
        h.serveCdn(bytes)
        val manager = h.install()
        val id = manager.enqueue(h.profileId, FILM, FILM.id, cdnChoice()).id
        h.settle()
        val video = Path(assertNotNull(manager.localVideo(h.profileId, FILM.id, FILM.id)).path)
        // Something in the way of the deletion: the file's name is a folder with something in it.
        SystemFileSystem.delete(video)
        SystemFileSystem.createDirectories(Path(video, "held"))

        manager.delete(h.profileId, id)
        h.settle()
        assertNull(h.data.downloads.download(id))
        assertTrue(SystemFileSystem.exists(video))

        SystemFileSystem.delete(Path(video, "held"))
        manager.enqueue(h.profileId, SHOW, "tt0903747:1:1", cdnChoice("1.mkv"))
        h.settle()
        assertFalse(SystemFileSystem.exists(video), "tried again with the next change")
        assertEquals(emptyList(), h.data.downloads.leftovers())
    }

    @Test
    fun aDownloadWithoutRoomForItsSizeFailsBeforeTransferring() = downloadsTest(fake = true) { h ->
        h.serveCdn(bytes)
        h.platform.free = StorageFloor.BYTES
        val manager = h.install()

        val id = manager.enqueue(h.profileId, FILM, FILM.id, cdnChoice()).id
        h.settle()

        assertEquals(DownloadFailure(DownloadFailureKind.NOT_ENOUGH_SPACE), h.download(id)?.failure)
        assertTrue(h.fakeTransport.started.isEmpty())
    }

    /** Where the rest arrives as a file of its own that is then copied (Apple), it takes its size twice. */
    @Test
    fun aResumeThroughACopyNeedsRoomForTheRestTwiceAndKeepsWhatArrived() = downloadsTest(fake = true) { h ->
        h.serveCdn(bytes)
        h.fakeTransport.resumesThroughCopy = true
        val manager = h.install()
        val id = manager.enqueue(h.profileId, FILM, FILM.id, cdnChoice()).id
        h.settle()
        val first = h.fakeTransport.started.single()
        writePart(first, 100_000)
        manager.pause(id)
        h.settle()

        h.platform.free = StorageFloor.BYTES + 599_999
        manager.resume(id)
        h.settle()
        assertEquals(DownloadFailure(DownloadFailureKind.NOT_ENOUGH_SPACE), h.download(id)?.failure)
        assertTrue(SystemFileSystem.exists(Path(first.partPath)))

        h.platform.free = StorageFloor.BYTES + 600_000
        manager.retry(id)
        h.settle()
        assertEquals(100_000L, h.fakeTransport.started.last().offset)
    }

    @Test
    fun aFileLargerThanTheVolumeHoldsIsRefusedBeforeTransferring() = downloadsTest(fake = true) { h ->
        h.serveCdn(bytes)
        h.platform.largestFile = bytes.size - 1L
        val manager = h.install()

        val id = manager.enqueue(h.profileId, FILM, FILM.id, cdnChoice()).id
        h.settle()

        assertEquals(DownloadFailure(DownloadFailureKind.FILE_TOO_LARGE), h.download(id)?.failure)
        assertTrue(h.fakeTransport.started.isEmpty())
    }

    @Test
    fun anAddonsSizeIsShownButNotHeldAgainstTheFile() = downloadsTest(fake = true) { h ->
        // The server never says how large the file is.
        h.routes["cdn.example"] = { respond(ByteReadChannel(bytes), HttpStatusCode.OK) }
        val manager = h.install()
        val choice = cdnChoice().let { it.copy(stream = it.stream.copy(behaviorHints = it.stream.behaviorHints.copy(videoSize = 450_000))) }
        val id = manager.enqueue(h.profileId, FILM, FILM.id, choice).id
        h.settle()

        val request = h.fakeTransport.started.single()
        assertNull(request.expectedSize)
        assertEquals(450_000L, h.download(id)?.totalBytes)

        h.complete(request, size = bytes.size.toLong())
        assertEquals(DownloadStatus.COMPLETED, h.download(id)?.status)
        assertEquals(bytes.size.toLong(), h.download(id)?.totalBytes)
    }

    @Test
    fun aMissingLocationFailsTheDownload() = downloadsTest(fake = true) { h ->
        h.serveCdn(bytes)
        val manager = h.install()
        h.platform.locationList = emptyList()

        val id = manager.enqueue(h.profileId, FILM, FILM.id, cdnChoice()).id
        h.settle()

        assertEquals(DownloadFailure(DownloadFailureKind.LOCATION_UNAVAILABLE), h.download(id)?.failure)
    }

    @Test
    fun aFailedWriteOnAVolumeWithoutRoomIsAFullDiskAndStopsTheQueue() = downloadsTest(fake = true) { h ->
        h.serveCdn(bytes)
        val manager = h.install()
        val first = manager.enqueue(h.profileId, SHOW, "tt0903747:1:1", cdnChoice("1.mkv")).id
        h.wallClock.now += 1000
        val second = manager.enqueue(h.profileId, SHOW, "tt0903747:1:2", cdnChoice("2.mkv")).id
        h.settle()

        // The OS's error, in the user's language, can't say the disk is full: the space left does.
        h.platform.free = StorageFloor.BYTES - 1
        h.fakeTransport.finish(first.toString(), TransferResult.WriteFailed)
        h.settle()

        val diskFull = DownloadFailure(DownloadFailureKind.DISK_FULL)
        assertEquals(diskFull, h.download(first)?.failure)
        assertEquals(diskFull, h.download(second)?.failure)
        assertEquals(1, h.fakeTransport.started.size)
    }

    @Test
    fun aFailedWriteWithRoomLeftOrUnreadableSpaceIsALocationUnavailable() = downloadsTest(fake = true) { h ->
        h.serveCdn(bytes)
        val manager = h.install()
        val first = manager.enqueue(h.profileId, SHOW, "tt0903747:1:1", cdnChoice("1.mkv")).id
        h.wallClock.now += 1000
        val second = manager.enqueue(h.profileId, SHOW, "tt0903747:1:2", cdnChoice("2.mkv")).id
        h.settle()

        h.fakeTransport.finish(first.toString(), TransferResult.WriteFailed)
        h.settle()
        h.platform.free = null
        h.fakeTransport.finish(second.toString(), TransferResult.WriteFailed)
        h.settle()

        val unavailable = DownloadFailure(DownloadFailureKind.LOCATION_UNAVAILABLE)
        assertEquals(unavailable, h.download(first)?.failure, "room left")
        assertEquals(unavailable, h.download(second)?.failure, "free space unknown")
        assertEquals(listOf(first, second).map { it.toString() }, h.fakeTransport.started.map { it.id })
    }

    @Test
    fun theSavedMetaShowsSavedArtworkAsFiles() = downloadsTest { h ->
        h.serveCdn(bytes)
        h.routes["img.example"] = { respond(ByteArray(10), HttpStatusCode.OK, headers(HttpHeaders.ContentType to "image/jpeg")) }
        val manager = h.install()

        val queued = manager.enqueue(h.profileId, SHOW, "tt0903747:1:2", cdnChoice())
        assertEquals("https://img.example/bb.jpg", manager.savedMeta("series", SHOW.id)?.preview?.poster, "saved when queued")
        h.settle()

        val meta = assertNotNull(manager.savedMeta("series", SHOW.id))
        val poster = assertNotNull(meta.preview.poster)
        assertTrue(poster.startsWith("file:///"), poster)
        assertTrue(assertNotNull(meta.videos.first { it.id == "tt0903747:1:2" }.thumbnail).startsWith("file:///"))
        assertEquals("https://img.example/1-1.jpg", meta.videos.first { it.id == "tt0903747:1:1" }.thumbnail)
        val download = assertNotNull(h.download(queued.id))
        assertEquals(poster, download.poster)
        assertEquals("Cat's in the Bag...", download.episodeTitle)
        assertEquals(1, download.season)
        assertEquals(2, download.episode)
    }

    @Test
    fun theLibraryKeepsTheAddonsPosterWhereTheSavedMetaHasTheFile() = downloadsTest { h ->
        h.serveCdn(bytes)
        h.routes["img.example"] = { respond(ByteArray(10), HttpStatusCode.OK, headers(HttpHeaders.ContentType to "image/jpeg")) }
        val manager = h.install()
        manager.enqueue(h.profileId, SHOW, "tt0903747:1:2", cdnChoice())
        h.settle()
        val saved = assertNotNull(manager.savedMeta("series", SHOW.id))
        assertTrue(assertNotNull(saved.preview.poster).startsWith("file:///"))
        val library = h.data.library

        // Offline, a card's or Detail's mark works from the saved meta: the item it creates takes the poster the
        // download was saved with, since it syncs to devices that don't have the file.
        library.markVideoWatched(h.profileId, saved, "tt0903747:1:1", true)
        assertEquals("https://img.example/bb.jpg", library.item(h.profileId, SHOW.id)?.poster)

        // Online, Detail gives it the addon's poster of now; Add to library and a play from Downloads over the saved meta
        // keep that one.
        library.addToLibrary(h.profileId, SHOW.copy(preview = SHOW.preview.copy(poster = "https://img.example/bb-2.jpg")).librarySnapshot())
        library.addToLibrary(h.profileId, saved.librarySnapshot())
        library.upsertFromMeta(h.profileId, saved.librarySnapshot())
        library.markAllWatched(h.profileId, saved, true)
        assertEquals("https://img.example/bb-2.jpg", library.item(h.profileId, SHOW.id)?.poster)
    }

    @Test
    fun subtitlesAreSavedNextToTheVideo() = downloadsTest { h ->
        h.serveCdn(bytes)
        h.routes["subs.example.com"] = { request ->
            if (request.url.segments.firstOrNull() == "subtitles") {
                json("""{"subtitles":[{"id":"1","lang":"eng","url":"https://subs.example.com/files/1.srt"}]}""")
            } else {
                respond("1\n00:00:01,000 --> 00:00:02,000\nHello\n", HttpStatusCode.OK)
            }
        }
        h.data.settings.set(h.profileId, ProfileSetting.SubtitleLanguages, listOf("en"))
        val manager = h.install()

        manager.enqueue(h.profileId, FILM, FILM.id, cdnChoice())
        h.settle()

        val local = assertNotNull(manager.localVideo(h.profileId, FILM.id, FILM.id))
        val subtitle = local.subtitles.single()
        assertEquals("en", subtitle.language)
        assertTrue("_subs${pathSeparator(subtitle.path)}" in subtitle.path && subtitle.path.endsWith(".en.srt"), subtitle.path)
        assertTrue(SystemFileSystem.exists(Path(subtitle.path)))
        val sentHash = h.http.requests.first { it.url.host == "subs.example.com" && it.url.segments.firstOrNull() == "subtitles" }
        assertTrue(sentHash.url.toString().contains("videoSize=${bytes.size}"), "looked up by the file's size")
    }

    @Test
    fun aPackedSubtitleIsSavedUnpacked() = downloadsTest { h ->
        h.serveCdn(bytes)
        h.routes["subs.example.com"] = { request ->
            if (request.url.segments.firstOrNull() == "subtitles") {
                json("""{"subtitles":[{"id":"1","lang":"eng","url":"https://subs.example.com/files/1.srt.gz"}]}""")
            } else {
                respond(Base64.decode("H4sICAAAAAAA/21vdmllLnNydAAz5DIwsAIhQx0DAwMFXV07BaiAEUiAyyM1Jyefy5CKqgAdwF1acgAAAA=="), HttpStatusCode.OK)
            }
        }
        h.data.settings.set(h.profileId, ProfileSetting.SubtitleLanguages, listOf("en"))
        val manager = h.install()

        manager.enqueue(h.profileId, FILM, FILM.id, cdnChoice())
        h.settle()

        val subtitle = assertNotNull(manager.localVideo(h.profileId, FILM.id, FILM.id)).subtitles.single()
        assertTrue(subtitle.path.endsWith(".en.srt"), subtitle.path)
        assertTrue(read(Path(subtitle.path)).decodeToString().startsWith("1\n00:00:01,000 -->"))
    }

    @Test
    fun anEmptySubtitleAnswerIsNotKeptAndIsAskedForAgain() = downloadsTest { h ->
        h.serveCdn(bytes)
        var file = ""
        h.routes["subs.example.com"] = { request ->
            if (request.url.segments.firstOrNull() == "subtitles") {
                json("""{"subtitles":[{"id":"1","lang":"eng","url":"https://subs.example.com/files/1.srt"}]}""")
            } else {
                respond(file, HttpStatusCode.OK)
            }
        }
        h.data.settings.set(h.profileId, ProfileSetting.SubtitleLanguages, listOf("en"))
        val manager = h.install()
        manager.enqueue(h.profileId, FILM, FILM.id, cdnChoice())
        h.settle()
        assertEquals(emptyList(), assertNotNull(manager.localVideo(h.profileId, FILM.id, FILM.id)).subtitles)

        // The network coming back saves what a download misses.
        file = "1\n00:00:01,000 --> 00:00:02,000\nHello\n"
        h.network(online = false)
        h.network(online = true)
        val subtitle = assertNotNull(manager.localVideo(h.profileId, FILM.id, FILM.id)).subtitles.single()
        assertEquals(file, read(Path(subtitle.path)).decodeToString())
    }

    @Test
    fun subtitlesAnAddonCouldntLookUpAreAskedForAgain() = downloadsTest { h ->
        h.serveCdn(bytes)
        var lookups = 0
        h.routes["subs.example.com"] = { request ->
            if (request.url.segments.firstOrNull() == "subtitles") {
                if (lookups++ == 0) {
                    respond("", HttpStatusCode.ServiceUnavailable)
                } else {
                    json("""{"subtitles":[{"id":"1","lang":"eng","url":"https://subs.example.com/files/1.srt"}]}""")
                }
            } else {
                respond("1\n00:00:01,000 --> 00:00:02,000\nHello\n", HttpStatusCode.OK)
            }
        }
        h.data.settings.set(h.profileId, ProfileSetting.SubtitleLanguages, listOf("en"))
        val manager = h.install()
        manager.enqueue(h.profileId, FILM, FILM.id, cdnChoice())
        h.settle()
        assertEquals(emptyList(), assertNotNull(manager.localVideo(h.profileId, FILM.id, FILM.id)).subtitles)

        h.network(online = false)
        h.network(online = true)

        assertEquals("en", assertNotNull(manager.localVideo(h.profileId, FILM.id, FILM.id)).subtitles.single().language)
    }

    /** The addon that couldn't answer is the first of the two, so its answer moves the other's subtitle down. */
    @Test
    fun anAddonThatAnswersLaterAddsItsSubtitleToTheOthers() = downloadsTest { h ->
        h.serveCdn(bytes)
        var down = true
        fun serveSubtitles(host: String) {
            h.routes[host] = { request ->
                when {
                    request.url.segments.firstOrNull() != "subtitles" -> respond("from $host", HttpStatusCode.OK)
                    down && host == "subs.example.com" -> respond("", HttpStatusCode.ServiceUnavailable)
                    else -> json("""{"subtitles":[{"id":"1","lang":"eng","url":"https://$host/files/1.srt"}]}""")
                }
            }
        }
        serveSubtitles("subs.example.com")
        serveSubtitles("subs2.example.com")
        h.data.addons.install(
            h.profileId, "https://subs2.example.com/manifest.json",
            """{"id":"org.example.subs2","version":"1.0.0","name":"Subs 2","types":["movie"],"resources":["subtitles"]}""",
        )
        h.data.settings.set(h.profileId, ProfileSetting.SubtitleLanguages, listOf("en"))
        val manager = h.install()
        suspend fun saved() = assertNotNull(manager.localVideo(h.profileId, FILM.id, FILM.id)).subtitles.map { read(Path(it.path)).decodeToString() }
        manager.enqueue(h.profileId, FILM, FILM.id, cdnChoice())
        h.settle()
        assertEquals(listOf("from subs2.example.com"), saved())

        down = false
        h.network(online = false)
        h.network(online = true)

        assertEquals(listOf("from subs2.example.com", "from subs.example.com"), saved())
    }

    @Test
    fun aSubtitleVersion1SavedByItsPlaceIsNotSavedTwice() = downloadsTest { h ->
        h.serveCdn(bytes)
        h.routes["subs.example.com"] = { request ->
            if (request.url.segments.firstOrNull() == "subtitles") {
                json("""{"subtitles":[{"id":"1","lang":"eng","url":"https://subs.example.com/files/1.srt"}]}""")
            } else {
                respond("Hello", HttpStatusCode.OK)
            }
        }
        val manager = h.install()
        val id = manager.enqueue(h.profileId, FILM, FILM.id, cdnChoice()).id
        h.settle()
        h.data.settings.set(h.profileId, ProfileSetting.SubtitleLanguages, listOf("en"))
        val row = assertNotNull(h.data.downloads.download(id))
        val folder = DownloadNames.subtitlesDirectory(assertNotNull(row.relativePath))
        h.data.downloads.addSubtitle(id, SavedSubtitle("$folder/1.en.srt", "Subs", "en"))
        h.data.downloads.setSubtitlesSaved(id, false)

        h.network(online = false)
        h.network(online = true)

        assertEquals(listOf("$folder/1.en.srt"), h.data.downloads.subtitles(id).map { it.relativePath })
        assertTrue(assertNotNull(h.data.downloads.download(id)).subtitlesSaved)
    }

    @Test
    fun aDownloadDeletedWhileItsSubtitleArrivesLeavesNoFile() = downloadsTest { h ->
        h.serveCdn(bytes)
        val arrived = CompletableDeferred<Unit>()
        h.routes["subs.example.com"] = { request ->
            if (request.url.segments.firstOrNull() == "subtitles") {
                json("""{"subtitles":[{"id":"1","lang":"eng","url":"https://subs.example.com/files/1.srt"}]}""")
            } else {
                arrived.await()
                respond("Hello", HttpStatusCode.OK)
            }
        }
        h.data.settings.set(h.profileId, ProfileSetting.SubtitleLanguages, listOf("en"))
        val manager = h.install()
        val id = manager.enqueue(h.profileId, FILM, FILM.id, cdnChoice()).id
        h.settle()
        assertEquals(DownloadStatus.COMPLETED, h.download(id)?.status)

        manager.delete(h.profileId, id)
        h.settle()
        arrived.complete(Unit)
        h.settle()

        assertNull(h.download(id))
        assertFalse(h.exists("Movies"))
    }

    @Test
    fun aPictureTwoTitlesShareStaysUntilBothAreDeleted() = downloadsTest { h ->
        h.serveCdn(bytes)
        h.routes["img.example"] = { respond(ByteArray(10), HttpStatusCode.OK, headers(HttpHeaders.ContentType to "image/jpeg")) }
        val sequel = FILM.copy(preview = FILM.preview.copy(id = "tt0000002", name = "The sequel"))
        val manager = h.install()
        val first = manager.enqueue(h.profileId, FILM, FILM.id, cdnChoice()).id
        val second = manager.enqueue(h.profileId, sequel, sequel.id, cdnChoice("sequel.mkv")).id
        h.settle()
        val picture = DownloadNames.artworkPath("https://img.example/poster.jpg")

        manager.delete(h.profileId, first)
        h.settle()
        assertTrue(h.exists(picture))

        manager.delete(h.profileId, second)
        h.settle()
        assertFalse(h.exists(picture))
    }

    @Test
    fun artworkFollowsTheAddressesTheAddonGivesNow() = downloadsTest { h ->
        h.serveCdn(bytes)
        h.serveStreams { videoId -> listOf(urlStream("https://cdn.example/$videoId.mkv")) }
        h.routes["img.example"] = { respond(ByteArray(10), HttpStatusCode.OK, headers(HttpHeaders.ContentType to "image/jpeg")) }
        h.data.addons.install(h.profileId, META_ADDON.transportUrl, """{"id":"org.example.meta","version":"1.0.0","name":"Meta","types":["series"],"resources":["meta"]}""")
        h.serveMeta(listOf(SHOW))
        val manager = h.install()
        manager.keepSynced(h.profileId, SHOW, KeepSynced(1))
        h.settle()
        val before = DownloadNames.artworkPath("https://img.example/bb.jpg")
        assertTrue(h.exists(before))

        val now = "https://img.example/bb-2.jpg"
        h.serveMeta(listOf(SHOW.copy(preview = SHOW.preview.copy(poster = now))))
        manager.keepSynced(h.profileId, assertNotNull(manager.savedMeta("series", SHOW.id)), KeepSynced(1))
        h.settle()

        val file = fileUrl(h.file(DownloadNames.artworkPath(now)).toString())
        assertEquals(file, manager.savedMeta("series", SHOW.id)?.preview?.poster)
        assertEquals(file, manager.all.value.single().poster)
        assertTrue(h.exists(DownloadNames.artworkPath(now)))
        assertFalse(h.exists(before), "the one before goes")
        assertEquals("https://img.example/bb-2.jpg", h.data.downloads.rule(h.profileId, SHOW.id)?.poster)
    }

    /** Offline, Detail shows the saved title, whose pictures are files; a stream picked from there queues with it. */
    @Test
    fun aDownloadQueuedFromTheSavedTitleKeepsTheAddonsPictures() = downloadsTest { h ->
        h.serveCdn(bytes)
        h.routes["img.example"] = { respond(ByteArray(10), HttpStatusCode.OK, headers(HttpHeaders.ContentType to "image/jpeg")) }
        val manager = h.install()
        manager.enqueue(h.profileId, SHOW, "tt0903747:1:1", cdnChoice("1.mkv"))
        h.settle()

        val id = manager.enqueue(h.profileId, assertNotNull(manager.savedMeta("series", SHOW.id)), "tt0903747:1:2", cdnChoice("2.mkv")).id
        h.settle()

        assertEquals("https://img.example/bb.jpg", h.data.downloads.savedMeta(SHOW.id)?.meta?.preview?.poster)
        assertEquals("https://img.example/bb.jpg", h.data.downloads.download(id)?.poster)
    }

    /** A transfer writes its progress every two seconds, with every download's row read again each time. */
    @Test
    fun aDownloadsStreamIsDecodedAgainOnlyWhenItChanges() = downloadsTest(fake = true) { h ->
        val id = h.install().enqueue(h.profileId, FILM, FILM.id, cdnChoice()).id
        h.settle()
        val seen = mutableListOf<DownloadStream>()
        val watching = launch { h.data.downloads.observeDownloads().collect { seen += it.single().stream } }
        h.settle()

        h.data.downloads.setProgress(id, 10)
        h.settle()
        assertEquals(2, seen.size)
        assertSame(seen[0], seen[1])

        h.data.downloads.setStream(id, cdnChoice(name = "Another"))
        h.settle()
        assertEquals("Another", assertIs<DownloadStream.Picked>(seen.last()).choice.stream.name)
        watching.cancel()
    }

    @Test
    fun artworkPastItsSizeIsNotKept() = downloadsTest { h ->
        h.serveCdn(bytes)
        // No Content-Length: only the bytes tell.
        h.routes["img.example"] = { respond(ByteReadChannel(ByteArray(33 * 1024 * 1024)), HttpStatusCode.OK) }
        val manager = h.install()

        val id = manager.enqueue(h.profileId, FILM, FILM.id, cdnChoice()).id
        h.settle()

        assertEquals(DownloadStatus.COMPLETED, h.download(id)?.status)
        assertEquals("https://img.example/poster.jpg", manager.savedMeta("movie", FILM.id)?.preview?.poster)
        assertFalse(assertNotNull(h.data.downloads.download(id)).artworkSaved)
        assertEquals(emptyList(), SystemFileSystem.list(h.file(DownloadNames.ARTWORK)))
    }
}

/** A transfer's request (whole, or from an offset on), not one of the resolve's ranged reads. */
private fun isTransfer(request: io.ktor.client.request.HttpRequestData) = request.headers[HttpHeaders.Range]?.endsWith("-") != false

private fun io.ktor.client.engine.mock.MockRequestHandleScope.redirectTo(location: String) =
    respond(ByteArray(0), HttpStatusCode.Found, headers(HttpHeaders.Location to location))

private fun pathSeparator(path: String) = if ('\\' in path) "\\" else "/"
