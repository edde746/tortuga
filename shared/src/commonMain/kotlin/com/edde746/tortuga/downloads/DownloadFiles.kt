package com.edde746.tortuga.downloads

import com.edde746.tortuga.data.downloads.DownloadRow
import com.edde746.tortuga.log.Log
import com.edde746.tortuga.net.UriComponent
import kotlinx.io.IOException
import kotlinx.io.Sink
import kotlinx.io.buffered
import kotlinx.io.files.FileSystem
import kotlinx.io.files.Path

/**
 * Where a download's files go under its location's directory: `Movies/Title (Year)/Title (Year)
 * [tag].ext`, `TV Shows/Show (Year)/Season 01/S01E02 - Title [tag].ext`, the subtitles in `<video base>_subs/`, the
 * artwork in `artwork/<hash>.<ext>`. The tag (8 hex digits of a hash of `type:metaId:videoId`) keeps two videos with
 * the same names apart. Paths are stored relative to the location, with `/` separators.
 */
internal object DownloadNames {
    const val MOVIES = "Movies"
    const val SHOWS = "TV Shows"
    const val ARTWORK = "artwork"
    const val PART = ".part"

    /**
     * What sits next to a part file while a platform transport works on it (Apple: a received body), and the resume
     * data earlier versions kept there, which goes with the part.
     */
    val PART_SIDECARS = listOf(".part.resume", ".part.incoming")

    /** The video's path under its location, with [extension]. */
    fun videoPath(row: DownloadRow, extension: String): String {
        val tag = tag(row.type, row.metaId, row.videoId)
        val name = withYear(clean(row.title).ifEmpty { row.metaId.let(::clean).ifEmpty { "Video" } }, row.year)
        val season = row.season
        val episode = row.episode
        val base = when {
            season != null && episode != null -> {
                val code = "S${pad(season)}E${pad(episode)}"
                val title = row.episodeTitle?.let(::clean).orEmpty()
                "$SHOWS/$name/Season ${pad(season)}/${if (title.isEmpty()) code else "$code - $title"} [$tag]"
            }
            row.type == "movie" || row.videoId == row.metaId -> "$MOVIES/$name/$name [$tag]"
            else -> "$SHOWS/$name/${row.episodeTitle?.let(::clean)?.ifEmpty { null } ?: clean(row.videoId)} [$tag]"
        }
        return "$base.$extension"
    }

    /** The subtitles' directory of the video at [videoPath]. */
    fun subtitlesDirectory(videoPath: String): String = videoPath.substringBeforeLast('.') + "_subs"

    /** Where a subtitle saved from [url] goes in its video's [directory] ([subtitlesDirectory]). */
    fun subtitlePath(directory: String, url: String, language: String?, extension: String): String =
        "$directory/${hex64(fnv64(url))}.${language ?: "und"}.$extension"

    /** Where an image saved from [url] goes. */
    fun artworkPath(url: String): String {
        val segment = url.substringBefore('?').substringBefore('#').substringAfterLast('/')
        val extension = segment.substringAfterLast('.', "").lowercase().takeIf { it in IMAGE_EXTENSIONS } ?: "jpg"
        return "$ARTWORK/${hex64(fnv64(url))}.$extension"
    }

    /**
     * The file's extension, from its [filename] (the resolve's), else the stream's [hinted] name: only a video
     * container's ([VIDEO_EXTENSIONS]), so an addon or its server can't save a program or script (`exe`, `bat`, `hta`,
     * `js`) at a path it can predict; `mkv` otherwise (mpv tells the container from the content).
     */
    fun extension(filename: String?, hinted: String?): String =
        listOfNotNull(filename, hinted).firstNotNullOfOrNull { name ->
            name.substringAfterLast('.', "").lowercase().takeIf { it in VIDEO_EXTENSIONS }
        } ?: "mkv"

    fun tag(type: String, metaId: String, videoId: String): String = hex32(fnv32("$type:$metaId:$videoId"))

    /** The tag in a video's or its subtitle's [path]; null for a file this app didn't name. */
    fun tagOf(path: String): String? = TAG.find(path)?.groupValues?.get(1)

    /**
     * A name safe as one path component on every platform, at most [MAX_COMPONENT_BYTES] bytes of UTF-8 cut between
     * characters: with the episode code, the tag, the extension and a part file's suffixes around it, a file's name
     * stays under the 255 bytes APFS, ext4 and f2fs allow, whatever its script.
     */
    fun clean(name: String): String {
        val replaced = name.replace(":", " -").replace(INVALID, "").replace(SPACES, " ").trim().trimEnd('.', ' ')
        val short = utf8Prefix(replaced, MAX_COMPONENT_BYTES).let { if (it.length < replaced.length) it.trimEnd('.', ' ') else it }
        return if (short.uppercase().substringBefore('.') in RESERVED) "_$short" else short
    }

    /** The longest start of [text] that is at most [maxBytes] bytes of UTF-8, never splitting a surrogate pair. */
    private fun utf8Prefix(text: String, maxBytes: Int): String {
        var bytes = 0
        var end = 0
        while (end < text.length) {
            val char = text[end]
            val pair = char.isHighSurrogate() && end + 1 < text.length && text[end + 1].isLowSurrogate()
            val size = when {
                pair -> 4
                char.code < 0x80 -> 1
                char.code < 0x800 -> 2
                else -> 3
            }
            if (bytes + size > maxBytes) break
            bytes += size
            end += if (pair) 2 else 1
        }
        return text.substring(0, end)
    }

    private fun withYear(name: String, year: Int?) = if (year != null) "$name ($year)" else name

    private fun pad(number: Int) = number.toString().padStart(2, '0')

    private fun fnv32(text: String): UInt {
        var hash = 0x811c9dc5u
        for (byte in text.encodeToByteArray()) {
            hash = hash xor byte.toUByte().toUInt()
            hash *= 0x01000193u
        }
        return hash
    }

    private fun fnv64(text: String): ULong {
        var hash = 0xcbf29ce484222325uL
        for (byte in text.encodeToByteArray()) {
            hash = hash xor byte.toUByte().toULong()
            hash *= 0x100000001b3uL
        }
        return hash
    }

    private fun hex32(value: UInt) = value.toString(16).padStart(8, '0')

    private fun hex64(value: ULong) = value.toString(16).padStart(16, '0')

    private val TAG = Regex("""\[([0-9a-f]{8})\](?=\.[^./]+$|_subs/)""")
    private const val MAX_COMPONENT_BYTES = 120
    private val INVALID = Regex("""[\\/*?"<>|\u0000-\u001F\u007F]""")
    private val SPACES = Regex("""\s+""")
    private val VIDEO_EXTENSIONS = setOf(
        "mkv", "mp4", "m4v", "webm", "avi", "mov", "ts", "m2ts", "mts", "wmv", "flv", "mpg", "mpeg", "ogv", "3gp",
    )
    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif", "avif")
    private val RESERVED = setOf("CON", "PRN", "AUX", "NUL") + (1..9).flatMap { listOf("COM$it", "LPT$it") }
}

/**
 * The downloads' file operations over [fileSystem], under the locations' directories. None throws: a failure is
 * logged (never with a path) and reported by the return value.
 */
internal class DownloadFiles(private val fileSystem: FileSystem) {
    fun size(path: Path): Long? = try {
        fileSystem.metadataOrNull(path)?.takeIf { it.isRegularFile }?.size
    } catch (_: IOException) {
        null
    }

    fun exists(path: Path): Boolean = try {
        fileSystem.exists(path)
    } catch (_: IOException) {
        false
    }

    /**
     * No file shows at [path]; false when reading that throws. The files of a volume that went away count as missing too:
     * the caller looks whether it is still there, after ([DownloadEnv.presentPath]).
     */
    fun missing(path: Path): Boolean = try {
        fileSystem.metadataOrNull(path) == null
    } catch (_: IOException) {
        false
    }

    /** Creates [directory] and its parents; false when that fails (the location went away, no permission). */
    fun createDirectories(directory: Path): Boolean = try {
        fileSystem.createDirectories(directory)
        true
    } catch (e: IOException) {
        Log.w(TAG) { "can't create a directory (${e::class.simpleName})" }
        false
    }

    /** Deletes [path]; false when it is still there (no permission, a volume gone read-only, a non-empty directory). */
    fun delete(path: Path): Boolean = try {
        fileSystem.delete(path, mustExist = false)
        true
    } catch (e: IOException) {
        Log.w(TAG) { "can't delete a file (${e::class.simpleName})" }
        false
    }

    /** Deletes [path] and, for a directory, everything under it; false when any of it is still there. */
    fun deleteRecursively(path: Path): Boolean {
        val metadata = try {
            fileSystem.metadataOrNull(path) ?: return true
        } catch (e: IOException) {
            Log.w(TAG) { "can't read a file's metadata (${e::class.simpleName})" }
            return false
        }
        // Every child is tried, whatever an earlier one did.
        val children = if (metadata.isDirectory) list(path).map(::deleteRecursively).all { it } else true
        return children && delete(path)
    }

    /** The part file of the video at [video], with what a platform transport keeps next to it; false as [delete]. */
    fun deletePart(video: Path): Boolean =
        (listOf(DownloadNames.PART) + DownloadNames.PART_SIDECARS).map { delete(Path("$video$it")) }.all { it }

    /** Deletes the video at [relativePath] under [directory] with its part file, its subtitles and the folders left empty; false as [delete]. */
    fun deleteVideo(directory: String, relativePath: String): Boolean {
        val video = child(directory, relativePath)
        val deleted = listOf(delete(video), deletePart(video), deleteRecursively(child(directory, DownloadNames.subtitlesDirectory(relativePath)))).all { it }
        deleteEmptyParents(video.parent, Path(directory))
        return deleted
    }

    /** The first [count] bytes of [path] (all of a shorter file); null when it can't be read. */
    fun head(path: Path, count: Int): ByteArray? = try {
        fileSystem.source(path).buffered().use { source ->
            val bytes = ByteArray(count)
            var read = 0
            while (read < count) {
                val n = source.readAtMostTo(bytes, read, count)
                if (n < 0) break
                read += n
            }
            bytes.copyOf(read)
        }
    } catch (e: IOException) {
        Log.w(TAG) { "can't read a file (${e::class.simpleName})" }
        null
    }

    /** A new file at [path] (replacing one there), to write; throws on I/O failure. */
    fun sink(path: Path): Sink = fileSystem.sink(path).buffered()

    /** Moves [from] onto [to], replacing it; false when that fails. */
    fun move(from: Path, to: Path): Boolean = try {
        fileSystem.atomicMove(from, to)
        true
    } catch (e: IOException) {
        Log.w(TAG) { "can't move a file into place (${e::class.simpleName})" }
        false
    }

    fun list(directory: Path): List<Path> = try {
        if (fileSystem.metadataOrNull(directory)?.isDirectory == true) fileSystem.list(directory).toList() else emptyList()
    } catch (_: IOException) {
        emptyList()
    }

    /** Deletes the empty directories from [directory] up to, not including, [root]. */
    fun deleteEmptyParents(directory: Path?, root: Path) {
        var current = directory
        val top = root.toString()
        while (current != null && current.toString().length > top.length && current.toString().startsWith(top)) {
            if (exists(current)) {
                if (list(current).isNotEmpty()) return
                delete(current)
            }
            current = current.parent
        }
    }

    /** Every file under [directory], at any depth. */
    fun filesUnder(directory: Path): List<Path> = list(directory).flatMap { child ->
        val metadata = try {
            fileSystem.metadataOrNull(child)
        } catch (_: IOException) {
            null
        }
        when {
            metadata == null -> emptyList()
            metadata.isDirectory -> filesUnder(child)
            else -> listOf(child)
        }
    }

    /** The total size of the files under [directory], at any depth. */
    fun totalSize(directory: Path): Long = list(directory).sumOf { child ->
        val metadata = try {
            fileSystem.metadataOrNull(child)
        } catch (_: IOException) {
            null
        }
        when {
            metadata == null -> 0L
            metadata.isDirectory -> totalSize(child)
            else -> metadata.size.coerceAtLeast(0L)
        }
    }

    private companion object {
        const val TAG = "downloads"
    }
}

/** A path under [directory] given with `/` separators. */
internal fun child(directory: String, relativePath: String): Path = Path(directory, *relativePath.split('/').toTypedArray())

/**
 * A `file://` URL for the absolute [path] (Coil and Nuke load them): each segment percent-encoded, Windows' drive
 * letter and backslashes as a file URL has them, and a network share's two leading separators kept (`file:////NAS/media`).
 */
internal fun fileUrl(path: String): String {
    val slashed = path.replace('\\', '/')
    val segments = slashed.split('/').filter { it.isNotEmpty() }
    val encoded = segments.mapIndexed { index, segment ->
        if (index == 0 && DRIVE.matches(segment)) segment else UriComponent.encode(segment)
    }
    return (if (slashed.startsWith("//")) "file:////" else "file:///") + encoded.joinToString("/")
}

private val DRIVE = Regex("""[A-Za-z]:""")
