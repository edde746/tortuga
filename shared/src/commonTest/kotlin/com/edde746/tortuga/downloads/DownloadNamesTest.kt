package com.edde746.tortuga.downloads

import com.edde746.tortuga.data.downloads.DownloadRow
import com.edde746.tortuga.data.downloads.DownloadStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DownloadNamesTest {
    @Test
    fun aDownloadKeepsOnlyAVideoContainersExtension() {
        assertEquals("mp4", DownloadNames.extension("Movie.2026.1080p.MP4", "Movie.mkv"))
        assertEquals("webm", DownloadNames.extension(null, "clip.webm"))
        assertEquals("m2ts", DownloadNames.extension("setup.exe", "Movie.m2ts"), "the hint's container, where the file's name has none")
        for (name in listOf("setup.exe", "run.bat", "page.hta", "script.js", "Movie.mkv.lnk", "Movie")) {
            assertEquals("mkv", DownloadNames.extension(name, name), name)
        }
    }

    /** APFS, ext4 and f2fs refuse a name over 255 bytes: the part file's, with its longest suffix, must fit. */
    @Test
    fun everyNameOfALongTitleInAnyScriptFitsIn255Bytes() {
        val titles = listOf("進撃の巨人".repeat(30), "한국어 제목 ".repeat(30), "a" + "\uD83C\uDFAC".repeat(80), "x".repeat(400))
        for (title in titles) {
            val path = DownloadNames.videoPath(row(title, episodeTitle = title), "mkv")
            for (name in path.split('/')) {
                val longest = name + DownloadNames.PART_SIDECARS.maxBy { it.length }
                assertTrue(longest.encodeToByteArray().size <= 255, "${longest.encodeToByteArray().size} bytes: $longest")
                assertEquals(name, name.encodeToByteArray().decodeToString(), "no character cut in half")
            }
        }
    }

    @Test
    fun aDeleteCharacterIsTakenOutOfANameAndShortNamesStayWhole() {
        assertEquals("Title", DownloadNames.clean("Ti\u007Ftle"))
        assertEquals("進撃の巨人 - 第1話", DownloadNames.clean("進撃の巨人: 第1話"))
    }

    @Test
    fun aFileUrlKeepsTheDriveLetterAndTheShareItsFileIsOn() {
        assertEquals("file:///home/sam/My%20Videos/a.jpg", fileUrl("/home/sam/My Videos/a.jpg"))
        assertEquals("file:///C:/Users/Sam/a.jpg", fileUrl("C:\\Users\\Sam\\a.jpg"))
        assertEquals("file:////NAS/media/artwork/a.jpg", fileUrl("\\\\NAS\\media\\artwork\\a.jpg"))
    }

    private fun row(title: String, episodeTitle: String) = DownloadRow(
        id = 1, type = "series", metaId = "tt1", videoId = "tt1:1:2", title = title, year = 2013,
        episodeTitle = episodeTitle, season = 1, episode = 2, poster = null, thumbnail = null,
        status = DownloadStatus.QUEUED, failure = null, stream = DownloadStream.None, locationId = "internal",
        relativePath = null, totalBytes = null, downloadedBytes = 0, validator = null, videoHash = null, filename = null,
        addedAt = 0, completedAt = null, attempts = 0, keepSynced = false, transferring = false, artworkSaved = false,
        subtitlesSaved = false,
    )
}
