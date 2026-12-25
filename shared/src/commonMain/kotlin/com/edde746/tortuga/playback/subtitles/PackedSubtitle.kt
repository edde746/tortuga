package com.edde746.tortuga.playback.subtitles

import com.edde746.tortuga.data.library.Zlib
import com.edde746.tortuga.net.WebUrl
import io.ktor.http.parseUrl

private const val STREAMING_SERVER_PORT = 11470
private val LOOPBACK = setOf("127.0.0.1", "localhost")

/**
 * The address of the subtitle file itself: the addon SDK's guide has addons send a file through the converter of
 * Stremio's streaming server on the viewer's own device (`http://127.0.0.1:11470/subtitles.vtt?from=<file>`), which
 * isn't there, so such an address is replaced by the web address it converts. Any other [url] as it is.
 */
internal fun subtitleFileUrl(url: String): String {
    val parsed = if (WebUrl.isWeb(url)) parseUrl(url) else null
    if (parsed == null || parsed.host !in LOOPBACK || parsed.port != STREAMING_SERVER_PORT || !parsed.encodedPath.startsWith("/subtitles.")) return url
    return parsed.parameters["from"]?.trim()?.takeIf(WebUrl::isWeb) ?: url
}

/** A subtitle's file as servers pack it: gzipped, or in a ZIP archive. */
internal object PackedSubtitle {
    /** How many first bytes [isPacked] reads. */
    const val MAGIC_BYTES = 4

    fun isPacked(head: ByteArray): Boolean = isGzip(head) || isZip(head)

    /**
     * The subtitle in [file]: a gzip file unpacked, a ZIP archive's first subtitle, any other file as it is.
     *
     * @throws IllegalArgumentException when the archive is damaged, holds no subtitle or unpacks to more than [maxBytes].
     */
    fun unpack(file: ByteArray, maxBytes: Int): ByteArray = when {
        isGzip(file) -> Zlib.inflateRaw(file, gzipData(file), maxBytes)
        isZip(file) -> firstSubtitle(file, maxBytes)
        else -> file
    }

    private fun isGzip(file: ByteArray) = file.size >= MAGIC_BYTES && file.u16(0) == 0x8B1F && file[2].toInt() == DEFLATE

    private fun isZip(file: ByteArray) = file.size >= MAGIC_BYTES && file.u32(0) == ZIP_ENTRY

    /** Where the data of the gzip [file] starts (RFC 1952): past its header's optional fields. */
    private fun gzipData(file: ByteArray): Int {
        val flags = file.u8(3)
        var at = 10
        if (flags and 0x04 != 0) at += 2 + file.u16(at)
        // The file's name, then a comment, each ending in a zero byte.
        for (flag in intArrayOf(0x08, 0x10)) {
            if (flags and flag == 0) continue
            while (file.u8(at) != 0) at++
            at++
        }
        return if (flags and 0x02 != 0) at + 2 else at
    }

    /** The first subtitle the ZIP archive [file] lists in its directory, which has the sizes its entries may leave out. */
    private fun firstSubtitle(file: ByteArray, maxBytes: Int): ByteArray {
        val end = (file.size - ZIP_END_BYTES downTo 0).firstOrNull { file.u32(it) == ZIP_END }
        requireNotNull(end) { "the archive has no directory" }
        var entry = file.u32(end + 16)
        repeat(file.u16(end + 10)) {
            require(file.u32(entry) == ZIP_DIRECTORY) { "the archive's directory is damaged" }
            val nameLength = file.u16(entry + 28)
            require(entry + 46 + nameLength <= file.size) { "the archive's directory is damaged" }
            val name = file.decodeToString(entry + 46, entry + 46 + nameLength)
            if (name.substringAfterLast('.', "").lowercase() in SUBTITLE_EXTENSIONS) {
                val local = file.u32(entry + 42)
                val data = local + 30 + file.u16(local + 26) + file.u16(local + 28)
                return when (val method = file.u16(entry + 10)) {
                    0 -> {
                        val size = file.u32(entry + 24)
                        require(size in 0..maxBytes && data <= file.size - size) { "the archive's subtitle is cut short" }
                        file.copyOfRange(data, data + size)
                    }
                    DEFLATE -> Zlib.inflateRaw(file, data, maxBytes)
                    else -> throw IllegalArgumentException("the archive packs its subtitle by method $method")
                }
            }
            entry += 46 + nameLength + file.u16(entry + 30) + file.u16(entry + 32)
        }
        throw IllegalArgumentException("the archive holds no subtitle")
    }

    private fun ByteArray.u8(at: Int): Int {
        require(at in indices) { "the archive is cut short" }
        return this[at].toInt() and 0xFF
    }

    private fun ByteArray.u16(at: Int): Int = u8(at) or (u8(at + 1) shl 8)

    private fun ByteArray.u32(at: Int): Int = u16(at) or (u16(at + 2) shl 16)

    private const val DEFLATE = 8
    private const val ZIP_ENTRY = 0x04034B50
    private const val ZIP_DIRECTORY = 0x02014B50
    private const val ZIP_END = 0x06054B50
    private const val ZIP_END_BYTES = 22
}
