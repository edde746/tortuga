package com.edde746.tortuga.playback.subtitles

import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PackedSubtitleTest {
    private val subtitle = "1\n00:00:01,000 --> 00:00:02,000\nHello\n".repeat(3)

    @Test
    fun aGzippedFileIsUnpacked() {
        assertEquals(subtitle, PackedSubtitle.unpack(GZIP, 1_000).decodeToString())
    }

    @Test
    fun anArchiveGivesItsFirstSubtitle() {
        assertEquals(subtitle, PackedSubtitle.unpack(ZIP, 1_000).decodeToString())
    }

    @Test
    fun aPlainFileStaysAsItIs() {
        assertEquals(subtitle, PackedSubtitle.unpack(subtitle.encodeToByteArray(), 1_000).decodeToString())
    }

    @Test
    fun aDamagedOrHugeArchiveIsRefused() {
        for (packed in listOf(GZIP, ZIP)) {
            assertFailsWith<IllegalArgumentException>("past the limit") { PackedSubtitle.unpack(packed, 50) }
            for (size in 4 until packed.size step 7) {
                // Cut in its trailer, which isn't read, a gzip file still unpacks.
                if (packed === GZIP && size >= packed.size - 8) continue
                assertFailsWith<IllegalArgumentException>("cut at $size") { PackedSubtitle.unpack(packed.copyOf(size), 1_000) }
            }
        }
    }

    @Test
    fun anAddressOnTheLocalStreamingServerIsTheFilesOwn() {
        val file = "https://subs.example/f.srt.gz?a=1&b=2"
        val encoded = "https%3A%2F%2Fsubs.example%2Ff.srt.gz%3Fa%3D1%26b%3D2"
        assertEquals(file, subtitleFileUrl("http://127.0.0.1:11470/subtitles.vtt?from=$encoded"))
        assertEquals(file, subtitleFileUrl("http://localhost:11470/subtitles.srt?offset=0&from=$encoded"))
        for (other in listOf(
            "http://127.0.0.1:11470/subtitles.vtt?from=file%3A%2F%2F%2Fetc%2Fpasswd",
            "http://127.0.0.1:8080/subtitles.vtt?from=$encoded",
            "https://subs.example/subtitles.vtt?from=$encoded",
        )) {
            assertEquals(other, subtitleFileUrl(other))
        }
    }

    private companion object {
        val GZIP = Base64.decode(
            "H4sICAAAAAAA/21vdmllLnNydAAz5DIwsAIhQx0DAwMFXV07BaiAEUiAyyM1Jyefy5CKqgAdwF1acgAAAA==",
        )

        /** A text file, `Movie.SRT` and an ASS file, written as a stream: their sizes are in the directory alone. */
        val ZIP = Base64.decode(
            "UEsDBBQACAAIAAAAIVAAAAAAAAAAAAAAAAALAAAAcmVhZCBtZS50eHQLLk0qySzJSS0GAFBLBwglS8glCwAAAAkAAABQSwMEFAAIAAgAAAAhUA" +
            "AAAAAAAAAAAAAAAAkAAABNb3ZpZS5TUlQz5DIwsAIhQx0DAwMFXV07BaiAEUiAyyM1Jyefy5CKqgBQSwcIHcBdWiEAAAByAAAAUEsDBBQACAAI" +
            "AAAAIVAAAAAAAAAAAAAAAAAJAAAAb3RoZXIuYXNzqwAAUEsHCIMW3IwDAAAAAQAAAFBLAQIUAxQACAAIAAAAIVAlS8glCwAAAAkAAAALAAAAAA" +
            "AAAAAAAACAAQAAAAByZWFkIG1lLnR4dFBLAQIUAxQACAAIAAAAIVAdwF1aIQAAAHIAAAAJAAAAAAAAAAAAAACAAUQAAABNb3ZpZS5TUlRQSwEC" +
            "FAMUAAgACAAAACFQgxbcjAMAAAABAAAACQAAAAAAAAAAAAAAgAGcAAAAb3RoZXIuYXNzUEsFBgAAAAADAAMApwAAAN" +
            "YAAAAAAA==",
        )
    }
}
