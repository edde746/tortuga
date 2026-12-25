package com.edde746.tortuga.downloads

import com.edde746.tortuga.data.downloads.DownloadRow
import com.edde746.tortuga.data.downloads.DownloadStream
import com.edde746.tortuga.data.downloads.LeftoverFile
import com.edde746.tortuga.data.downloads.SavedMeta
import com.edde746.tortuga.data.downloads.SavedSubtitle
import com.edde746.tortuga.data.downloads.pictureUrls
import com.edde746.tortuga.lang.LanguageTags
import com.edde746.tortuga.log.Log
import com.edde746.tortuga.net.readBody
import com.edde746.tortuga.playback.subtitles.PackedSubtitle
import com.edde746.tortuga.playback.subtitles.SubtitleRequest
import com.edde746.tortuga.playback.subtitles.SubtitleResolver
import com.edde746.tortuga.playback.subtitles.subtitleExtension
import com.edde746.tortuga.playback.subtitles.subtitleFileUrl
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.plugins.timeout
import io.ktor.client.request.prepareGet
import io.ktor.http.contentLength
import io.ktor.http.isSuccess
import io.ktor.utils.io.exhausted
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlin.time.Duration.Companion.seconds

/**
 * What a completed download keeps besides its file: the artwork (the meta's poster,
 * background and logo, the episode's thumbnail) as files under the location's `artwork/`, and the addon subtitles for
 * the subtitle languages to save (`DownloadSubtitleLanguages`, else the first owner's subtitle and second subtitle
 * languages, `ProfileSettings.savedSubtitleLanguages`), looked up by the file's hash,
 * size and name as playback looks them up, in `<video base>_subs/`. The meta itself is saved when the download is
 * queued. Each part that fails stays marked missing and is tried again later; it never fails the download. Subtitles
 * stay missing too while an addon couldn't answer the lookup (`FoundSubtitles.complete`).
 * An extra is at most [MAX_ARTWORK_BYTES] or [MAX_SUBTITLE_BYTES]: a larger answer is no image or subtitle and is
 * dropped (the part deleted), whatever its `Content-Length` says.
 */
internal class DownloadExtras(private val env: DownloadEnv) {
    /**
     * Saves what the completed [id] misses, unless its location isn't there: folders made where a drive belongs would
     * pass for the drive's own ([DownloadEnv.presentPath]). [metas]: the saved metas read so far, by meta id (null when
     * there is none), with the artwork saved since: a title's (a long series' is megabytes) is read once for all of its
     * downloads.
     */
    suspend fun save(id: Long, metas: MutableMap<String, SavedMeta?>) {
        val row = env.repo.download(id) ?: return
        if (env.presentPath(row.locationId, row.relativePath) == null) return
        if (!row.artworkSaved) env.repo.setArtworkSaved(row.id, saveArtwork(row, metas))
        if (!row.subtitlesSaved) env.repo.setSubtitlesSaved(row.id, saveSubtitles(row))
    }

    /** Deletes the artwork of [metas] that neither the title nor a download of it shows any more: its addon gave other addresses since. */
    suspend fun deleteReplacedArtwork(metas: Collection<SavedMeta>) {
        for (saved in metas) {
            val meta = saved.meta ?: continue
            val named = meta.videos.mapTo(hashSetOf(meta.preview.poster, meta.preview.background, meta.preview.logo)) { it.thumbnail }
            if (named.containsAll(saved.artwork.keys)) continue
            env.repo.forMeta(saved.metaId).flatMapTo(named) { listOf(it.poster, it.thumbnail) }
            val replaced = saved.artwork.filterKeys { it !in named }
            env.repo.removeArtwork(saved.metaId, replaced.keys)
            deleteArtwork(saved.locationId, replaced.values)
        }
    }

    /**
     * Deletes the artwork files [paths] at [locationId], but those another saved title there names too (one address, one
     * file); the ones that can't be deleted now are left for later ([com.edde746.tortuga.data.downloads.DownloadRepository.leftovers]).
     */
    suspend fun deleteArtwork(locationId: String, paths: Collection<String>) {
        if (paths.isEmpty()) return
        val used = env.repo.savedArtwork().filter { it.locationId == locationId }.flatMapTo(hashSetOf()) { it.artwork.values }
        val unused = paths.filter { it !in used }
        val directory = env.presentPath(locationId, "${DownloadNames.ARTWORK}/")
        val left = if (directory == null) unused else env.io { unused.filterNot { delete(child(directory, it)) } }
        env.repo.addLeftovers(left.map { LeftoverFile(locationId, it) })
    }

    private suspend fun saveArtwork(row: DownloadRow, metas: MutableMap<String, SavedMeta?>): Boolean {
        if (row.metaId !in metas) metas[row.metaId] = env.repo.savedMeta(row.metaId)
        val saved = metas[row.metaId] ?: return true
        // A saved meta that can't be read names no artwork: it stays missing until the meta is saved again (the next
        // download of the title, a Keep synced run) and is fetched then.
        val meta = saved.meta ?: return false
        // It can be another location than the download's.
        val directory = env.presentPath(saved.locationId, null) ?: return false
        var complete = true
        val added = mutableMapOf<String, String>()
        for (url in meta.pictureUrls(row.videoId)) {
            val path = DownloadNames.artworkPath(url)
            if (saved.artwork[url] == path && env.io { exists(child(directory, path)) }) continue
            if (saveArtwork(row.metaId, url, directory, path)) added[url] = path else complete = false
        }
        metas[row.metaId] = saved.copy(artwork = saved.artwork + added)
        // From here on the download shows the title's pictures of now, saved, in place of the ones it was queued with.
        if (complete) env.repo.setPictures(row.id, meta.preview.poster ?: row.poster, meta.video(row.videoId)?.thumbnail ?: row.thumbnail)
        return complete
    }

    /**
     * Saves [url] at [path] (another title's file there is the same picture) and names it in the title's artwork: also
     * when stopped as the file came into place, so that whoever deletes the title finds it.
     */
    private suspend fun saveArtwork(metaId: String, url: String, directory: String, path: String): Boolean {
        val file = child(directory, path)
        var there = env.io { exists(file) }
        try {
            if (!there) there = fetch(url, directory, path, MAX_ARTWORK_BYTES)
        } finally {
            withContext(NonCancellable) { if (there || env.io { exists(file) }) env.repo.addArtwork(metaId, mapOf(url to path)) }
        }
        return there
    }

    private suspend fun saveSubtitles(row: DownloadRow): Boolean {
        val owner = env.repo.owners(row.id).firstOrNull() ?: return true
        val languages = env.device.value?.downloadSubtitleLanguages ?: env.settings.settings(owner).savedSubtitleLanguages
        val wanted = languages.mapNotNull(LanguageTags::canonical).distinct()
        if (wanted.isEmpty()) return true
        val videoPath = row.relativePath ?: return false
        val directory = env.locationPath(row.locationId) ?: return false
        // A download whose stream can't be read looks its subtitles up by its file alone.
        val choice = (row.stream as? DownloadStream.Picked)?.choice
        val request = SubtitleRequest(
            type = row.type,
            videoId = row.videoId,
            videoHash = row.videoHash,
            // The addon's size first, as stremio-core sends it.
            videoSize = choice?.stream?.behaviorHints?.videoSize ?: row.totalBytes,
            filename = row.filename,
            streamSubtitles = choice?.stream?.subtitles.orEmpty(),
            streamAddonName = choice?.addonName.orEmpty(),
        )
        // What the player would add as the file opens; the rest stay with the addons.
        val found = env.subtitles.resolve(request, env.addons(owner), wanted)
        val folder = DownloadNames.subtitlesDirectory(videoPath)
        val saved = env.repo.subtitles(row.id).toMutableList()
        // Version 1.0 named the files by their place in the answer ("1.en.srt"): known by their title and language.
        val numbered = saved.filterTo(mutableListOf()) { NUMBERED.containsMatchIn(it.relativePath.substringAfterLast('/')) }
        val streams = request.streamSubtitles.mapTo(hashSetOf()) { subtitleFileUrl(it.url.trim()) }
        var complete = found.complete
        for (subtitle in found.added) {
            val path = DownloadNames.subtitlePath(folder, subtitle.url, subtitle.language, subtitleExtension(subtitle.url))
            if (saved.any { it.relativePath == path }) continue
            val title = subtitle.title ?: subtitle.language.orEmpty()
            val before = numbered.firstOrNull { it.title == title && it.language == subtitle.language }
            if (before != null) {
                numbered -= before
                continue
            }
            // An addon that answers later adds to what is there, up to what one lookup keeps of a language.
            if (subtitle.url !in streams && saved.count { it.language == subtitle.language } >= SubtitleResolver.DEFAULT_MAX_PER_LANGUAGE) continue
            if (fetch(subtitle.url, directory, path, MAX_SUBTITLE_BYTES, ::unpackSubtitle)) {
                val file = SavedSubtitle(path, title, subtitle.language)
                env.repo.addSubtitle(row.id, file)
                saved += file
            } else {
                complete = false
            }
        }
        return complete
    }

    /**
     * GETs [url] into [path] under [directory] (through a `.part` file, moved into place only when it holds something,
     * at most [maxBytes], and [prepare] is done with it); false when that fails, so the part stays missing and is asked
     * for again.
     */
    private suspend fun fetch(url: String, directory: String, path: String, maxBytes: Long, prepare: (part: Path) -> Unit = {}): Boolean {
        if (!env.io { env.createDirectories(directory, path.substringBeforeLast('/')) }) return false
        val target = child(directory, path)
        val part = Path("$target${DownloadNames.PART}")
        return try {
            env.http.prepareGet(url) {
                expectSuccess = false
                timeout { requestTimeoutMillis = FETCH_TIMEOUT.inWholeMilliseconds }
            }.execute { response ->
                if (!response.status.isSuccess()) {
                    Log.d(TAG) { "an extra answered HTTP ${response.status.value}" }
                    return@execute false
                }
                if ((response.contentLength() ?: 0L) > maxBytes) {
                    Log.w(TAG) { "an extra announced ${response.contentLength()} bytes, past its $maxBytes" }
                    return@execute false
                }
                response.readBody { channel ->
                    withContext(env.io) {
                        var bytes = 0L
                        env.files.sink(part).use { sink ->
                            while (!channel.exhausted() && bytes <= maxBytes) bytes += sink.transferFrom(channel.readBuffer(CHUNK_BYTES))
                        }
                        if (bytes in 1..maxBytes) {
                            prepare(part)
                            return@withContext env.files.move(part, target)
                        }
                        if (bytes > maxBytes) Log.w(TAG) { "an extra ran past its $maxBytes bytes" } else Log.d(TAG) { "an extra answered an empty body" }
                        env.files.delete(part)
                        false
                    }
                }
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) { env.io { delete(part) } }
            throw e
        } catch (e: Exception) {
            Log.d(TAG) { "an extra failed (${e::class.simpleName})" }
            env.io { delete(part) }
            false
        }
    }

    /** The packed subtitle at [part] becomes the subtitle in it. */
    private fun unpackSubtitle(part: Path) {
        val head = env.files.head(part, PackedSubtitle.MAGIC_BYTES) ?: return
        if (!PackedSubtitle.isPacked(head)) return
        val packed = checkNotNull(env.files.head(part, MAX_SUBTITLE_BYTES.toInt()))
        val subtitle = PackedSubtitle.unpack(packed, MAX_SUBTITLE_BYTES.toInt())
        env.files.sink(part).use { it.write(subtitle) }
    }

    private companion object {
        const val TAG = "downloads"
        const val CHUNK_BYTES = 64L * 1024
        val NUMBERED = Regex("""^\d{1,3}\.""")

        /** Far past a poster's, a background's or a logo's size, even a 4K PNG's. */
        const val MAX_ARTWORK_BYTES = 32L * 1024 * 1024

        /** Far past a subtitle file's size, even an ASS file's with its styles. */
        const val MAX_SUBTITLE_BYTES = 16L * 1024 * 1024
        val FETCH_TIMEOUT = 60.seconds
    }
}
