package com.edde746.tortuga.downloads

import com.edde746.tortuga.addons.AddonError
import com.edde746.tortuga.addons.Loadable
import com.edde746.tortuga.data.downloads.DownloadRow
import com.edde746.tortuga.data.downloads.DownloadStream
import com.edde746.tortuga.log.Log
import com.edde746.tortuga.playback.resolve.ResolveFailure
import com.edde746.tortuga.playback.resolve.ResolveResult
import com.edde746.tortuga.playback.resolve.ResolvedStream
import com.edde746.tortuga.playback.resolve.StreamHeaders
import com.edde746.tortuga.playback.session.StreamChoice
import com.edde746.tortuga.strings.T
import com.edde746.tortuga.strings.isolate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** How one run of a download ended ([DownloadWorker.run]). */
internal sealed interface Outcome {
    data class Completed(val bytes: Long) : Outcome

    data class Failed(val failure: DownloadFailure) : Outcome {
        constructor(kind: DownloadFailureKind, httpStatus: Int? = null) : this(DownloadFailure(kind, httpStatus))
    }

    /** The volume is full: the queue stops. */
    data object DiskFull : Outcome

    /** Back to the queue, nothing counted: the network no longer allows it, or the platform stopped the transfer. */
    data object Requeue : Outcome

    /**
     * Back to the queue, held: its server gave no answer through the retries while the network allowed them. It tries
     * again, retries anew, once the network changes or the app comes to the foreground (DownloadManager).
     */
    data object Unreachable : Outcome

    /** Back to the queue, held until another download ends: it fits the volume, but not beside what the running transfers still write. */
    data object NoRoom : Outcome

    /** The download no longer exists, or was paused or cancelled as the queue started it: its row stays as it is. */
    data object Gone : Outcome
}

/**
 * Runs one download until it completes or fails (DownloadManager's transfer rules):
 * resolves the stream right before each attempt (or reuses the download's last resolve while it is [REUSE_WINDOW]
 * old and the download's stream unchanged: an addon's service may mint a new URL per resolve), refuses an error video
 * ([ResolvedStream.errorVideo]) and a playlist (HLS, DASH: its link's extension, else the transferred file's first
 * bytes, [isDocument]), checks the free space (one that fits only without the transfers running now ends
 * [Outcome.NoRoom]), transfers into the `.part` file resuming what is there (none when the
 * file starts afresh: a part a failed deletion left there is another file's), recovers an expired link (re-resolving
 * the original stream, else finding the same stream in its addon's answer again; once more each time the `.part` grew
 * since the last recovery, so a link that delivers nothing ends it), restarts from zero only when the file isn't the
 * same, retries network and server failures [MAX_RETRIES] times [RETRY_DELAY] apart (counted again from zero after an
 * attempt that left more of the file than it started with; one that brought nothing resolves the stream again, as its
 * link may lead to a server that is down; a server that never answered then leaves the download [Outcome.Unreachable],
 * not failed), verifies the size the server gave (an addon's is a guess, for the free space alone) and moves the file
 * into place. A file past what the volume holds in one ([DownloadPlatform.maxFileBytes]), or a write that fails at
 * FAT32's limit, ends it as too large for the volume. A part that can't be deleted, and a failed write when the
 * location has [StorageFloor.BYTES] free or more, end it as the location unavailable; a failed write with less free ends
 * it as a full volume (the queue stops): the transport's error can't tell, its text being the OS's, in the user's
 * language.
 */
internal class DownloadWorker(private val env: DownloadEnv, private val transfers: Transfers, private val timeSource: TimeSource) {
    /** Each download's last resolve, in memory only (its URL and headers carry keys), by download id. Main thread. */
    private val resolves = mutableMapOf<Long, LastResolve>()

    /** The transfers running now, by download id. Main thread. */
    private val writing = mutableMapOf<Long, Writing>()

    /** Forgets [id]'s last resolve: it completed, failed, was cancelled or deleted. */
    fun forget(id: Long) {
        resolves.remove(id)
    }

    /**
     * Runs [id]; [attached] is the result of a transfer the platform already runs (reattached at launch). [stopping]
     * tells a deliberate stop (pause, cancel, delete, the network) from the app closing.
     */
    suspend fun run(id: Long, attached: CompletableDeferred<TransferResult>?, stopping: () -> Boolean): Outcome {
        var row = env.repo.download(id) ?: return Outcome.Gone
        if (row.status == DownloadStatus.PAUSED || row.status == DownloadStatus.CANCELLED) return Outcome.Gone
        var retries = row.attempts
        // The `.part`'s size when an expired link was last recovered: another expiry recovers again only past it.
        var recoveredAt: Long? = null
        var restarts = 0
        var reattached = attached
        while (true) {
            val directory = env.locationPath(row.locationId) ?: return Outcome.Failed(DownloadFailureKind.LOCATION_UNAVAILABLE)
            val result: TransferResult
            val expected: Long?
            val path: String
            // What of the file was there as the attempt started: one that ends with more re-arms the retries.
            val startedWith: Long
            if (reattached != null) {
                path = row.relativePath ?: return Outcome.Requeue
                expected = row.totalBytes
                startedWith = row.downloadedBytes
                val running = reattached
                val offset = env.io { size(Path("${child(directory, path)}${DownloadNames.PART}")) } ?: 0L
                result = whileWriting(id, Writing(directory, row.totalBytes, offset, maxOf(offset, row.downloadedBytes))) {
                    env.repo.setStatus(id, DownloadStatus.DOWNLOADING)
                    transfers.await(id.toString(), running, stopping)
                }
                reattached = null
            } else {
                env.repo.setStatus(id, DownloadStatus.RESOLVING)
                val reused = resolves[id]?.takeIf { it.from == row.stream && it.at.elapsedNow() < REUSE_WINDOW }?.stream
                val stream = reused ?: when (val step = resolve(row)) {
                    is Step.Go -> step.stream
                    is Step.Stop -> return step.outcome
                    is Step.Retry -> {
                        row = retry(row, ++retries, step.failure) { return it }
                        continue
                    }
                }
                row = env.repo.download(id) ?: return Outcome.Gone
                if (reused == null) resolves[id] = LastResolve(stream, row.stream, timeSource.markNow())
                val size = stream.size.takeIf { stream.sizeFromServer }
                if (row.totalBytes != null && size != null && size != row.totalBytes) {
                    Log.i(TAG) { "download $id: the file changed size; starting over" }
                    row = restart(row) { return it }
                }
                val fresh = row.relativePath == null
                path = row.relativePath ?: DownloadNames.videoPath(row, DownloadNames.extension(stream.filename, row.hintedFilename()))
                    .also { env.repo.setPath(id, it) }
                val video = child(directory, path)
                if (!env.io { env.createDirectories(directory, path.substringBeforeLast('/')) }) {
                    return Outcome.Failed(DownloadFailureKind.LOCATION_UNAVAILABLE)
                }
                val part = Path("$video${DownloadNames.PART}")
                if (fresh && !env.io { deletePart(video) }) return Outcome.Failed(DownloadFailureKind.LOCATION_UNAVAILABLE)
                var offset = env.io { size(part) } ?: 0L
                if (size != null && offset > size) {
                    if (!env.io { deletePart(video) }) return Outcome.Failed(DownloadFailureKind.LOCATION_UNAVAILABLE)
                    offset = 0
                }
                startedWith = maxOf(offset, row.downloadedBytes)
                val needed = stream.size?.let { toWrite(it, offset) }
                val free = env.io { env.platform.freeBytes(directory) }
                if (needed != null && !StorageFloor.fits(free, needed)) return Outcome.Failed(DownloadFailureKind.NOT_ENOUGH_SPACE)
                if (size != null && env.io { env.platform.maxFileBytes(directory) }?.let { size > it } == true) {
                    return Outcome.Failed(DownloadFailureKind.FILE_TOO_LARGE)
                }
                env.repo.setResolved(id, size, stream.videoHash, stream.filename)
                expected = size
                if (size != null && offset == size) {
                    result = TransferResult.Completed(offset, row.validator)
                } else {
                    // Counted and taken without suspending between, so two starting at once don't both take the same room.
                    val others = writing.entries.filter { it.value.directory == directory }.sumOf { (other, transfer) -> stillToWrite(other, transfer) }
                    if (others > 0 && !StorageFloor.fits(free, others + (needed ?: 0))) {
                        Log.i(TAG) { "download $id: no room beside the transfers running now; it waits for one to end" }
                        return Outcome.NoRoom
                    }
                    val request = TransferRequest(
                        id = id.toString(),
                        url = stream.url,
                        headers = headers(stream),
                        partPath = part.toString(),
                        offset = offset,
                        expectedSize = size,
                        validator = row.validator.takeIf { offset > 0 },
                        title = title(row),
                        wifiOnly = env.wifiOnly(),
                    )
                    result = whileWriting(id, Writing(directory, stream.size, offset, arrived = offset)) {
                        env.repo.setStatus(id, DownloadStatus.DOWNLOADING)
                        env.repo.setTransferring(id, true)
                        transfers.transfer(request, stopping)
                    }
                }
            }
            env.repo.setTransferring(id, false)
            val reported = transfers.live.value[id]?.bytes ?: 0L
            transfers.clear(id)
            val video = child(directory, path)
            val partBytes = if (result is TransferResult.Completed) 0L else env.io { size(Path("$video${DownloadNames.PART}")) } ?: 0L
            val progress = maxOf(partBytes, reported)
            if (result !is TransferResult.Completed) {
                env.repo.setProgress(id, progress)
                if (progress > startedWith && retries > 0) {
                    retries = 0
                    env.repo.setAttempts(id, 0)
                }
            }
            when (result) {
                is TransferResult.Completed -> return complete(id, video, expected, result)
                is TransferResult.Http -> when {
                    result.status in EXPIRED && recoveredAt.let { it == null || partBytes > it } -> {
                        Log.i(TAG) { "download $id: HTTP ${result.status}; resolving the stream again" }
                        recoveredAt = partBytes
                        forget(id)
                        row = env.repo.download(id) ?: return Outcome.Gone
                    }
                    result.status == RANGE_NOT_SATISFIABLE -> {
                        forget(id)
                        if (++restarts > MAX_RESTARTS) return Outcome.Failed(DownloadFailureKind.HTTP, result.status)
                        row = restart(row) { return it }
                    }
                    result.status >= 500 || result.status == TOO_MANY_REQUESTS -> {
                        if (progress <= startedWith) forget(id)
                        row = retry(row, ++retries, DownloadFailure(DownloadFailureKind.HTTP, result.status)) { return it }
                    }
                    else -> return Outcome.Failed(DownloadFailureKind.HTTP, result.status)
                }
                TransferResult.Changed -> {
                    Log.i(TAG) { "download $id: the server's file changed; starting over" }
                    forget(id)
                    if (++restarts > MAX_RESTARTS) return Outcome.Failed(DownloadFailureKind.NETWORK)
                    row = restart(row) { return it }
                }
                is TransferResult.Network -> {
                    Log.i(TAG) { "download $id: transfer failed (${result.kind})" }
                    if (!env.networkAllows()) return Outcome.Requeue
                    if (progress <= startedWith) forget(id)
                    row = retry(row, ++retries, DownloadFailure(DownloadFailureKind.NETWORK)) { return it }
                }
                TransferResult.DiskFull -> return Outcome.DiskFull
                TransferResult.WriteFailed -> {
                    val free = env.io { env.platform.freeBytes(directory) }
                    return when {
                        !StorageFloor.fits(free, 0) -> Outcome.DiskFull
                        partBytes in FAT32_MAX_BYTES - StorageFloor.SAMPLE_BYTES..FAT32_MAX_BYTES -> Outcome.Failed(DownloadFailureKind.FILE_TOO_LARGE)
                        else -> Outcome.Failed(DownloadFailureKind.LOCATION_UNAVAILABLE)
                    }
                }
                TransferResult.Stopped -> return Outcome.Requeue
            }
        }
    }

    /** Runs [transfer] with what it still has to write counted against the room of the downloads that start meanwhile. */
    private inline fun whileWriting(id: Long, entry: Writing, transfer: () -> TransferResult): TransferResult {
        writing[id] = entry
        try {
            return transfer()
        } finally {
            writing.remove(id)
        }
    }

    /** What a transfer of a file of [total] bytes writes from [offset] on ([DownloadTransport.resumesThroughCopy]). */
    private fun toWrite(total: Long, offset: Long): Long {
        val left = (total - offset).coerceAtLeast(0)
        return if (offset > 0 && env.platform.transport.resumesThroughCopy) 2 * left else left
    }

    /** What [transfer], the download [id]'s, has yet to write; 0 while its file's size isn't known. */
    private fun stillToWrite(id: Long, transfer: Writing): Long {
        val live = transfers.live.value[id]
        val total = live?.totalBytes ?: transfer.total ?: return 0
        return (toWrite(total, transfer.offset) - ((live?.bytes ?: transfer.arrived) - transfer.offset)).coerceAtLeast(0)
    }

    /**
     * The file is all there: a video file (a playlist or a page, [isDocument], is refused), its size verified against
     * [expected], moved into place.
     */
    private suspend fun complete(id: Long, video: Path, expected: Long?, result: TransferResult.Completed): Outcome {
        val part = Path("$video${DownloadNames.PART}")
        val bytes = env.io { size(part) } ?: return Outcome.Failed(DownloadFailureKind.LOCATION_UNAVAILABLE)
        val head = env.io { head(part, HEAD_BYTES) } ?: return Outcome.Failed(DownloadFailureKind.LOCATION_UNAVAILABLE)
        val refused = when {
            isDocument(head) -> DownloadFailureKind.UNSUPPORTED.also { Log.i(TAG) { "download $id: the file is a playlist or a page" } }
            expected != null && bytes != expected -> DownloadFailureKind.SIZE_MISMATCH.also { Log.w(TAG) { "download $id: $bytes bytes arrived of $expected" } }
            else -> null
        }
        if (refused != null) {
            if (!env.io { deletePart(video) }) return Outcome.Failed(DownloadFailureKind.LOCATION_UNAVAILABLE)
            env.repo.resetFile(id)
            return Outcome.Failed(refused)
        }
        // Once the file moves, the download is complete: a stop meanwhile doesn't leave the file in place unrecorded.
        return withContext(NonCancellable) {
            if (!env.io { move(part, video) }) return@withContext Outcome.Failed(DownloadFailureKind.LOCATION_UNAVAILABLE)
            env.io { DownloadNames.PART_SIDECARS.forEach { delete(Path("$video$it")) } }
            env.repo.complete(id, bytes, result.validator)
            Outcome.Completed(bytes)
        }
    }

    /**
     * Counts a failed attempt; past [MAX_RETRIES] it fails with [failure] (a network failure, no answer at all, leaves
     * it [Outcome.Unreachable]), else waits [RETRY_DELAY] queued.
     */
    private suspend inline fun retry(row: DownloadRow, attempts: Int, failure: DownloadFailure, fail: (Outcome) -> Nothing): DownloadRow {
        env.repo.setAttempts(row.id, attempts)
        if (attempts > MAX_RETRIES) fail(if (failure.kind == DownloadFailureKind.NETWORK) Outcome.Unreachable else Outcome.Failed(failure))
        env.repo.setStatus(row.id, DownloadStatus.QUEUED)
        delay(RETRY_DELAY)
        if (!env.networkAllows()) fail(Outcome.Requeue)
        return env.repo.download(row.id) ?: fail(Outcome.Gone)
    }

    /**
     * Nothing of the file is kept: the part goes, and the next attempt starts from zero. A part that can't be deleted, or
     * whose location went, fails it as the location unavailable.
     */
    private suspend inline fun restart(row: DownloadRow, fail: (Outcome) -> Nothing): DownloadRow {
        if (row.relativePath != null) {
            val directory = env.locationPath(row.locationId) ?: fail(Outcome.Failed(DownloadFailureKind.LOCATION_UNAVAILABLE))
            if (!env.io { deletePart(child(directory, row.relativePath)) }) fail(Outcome.Failed(DownloadFailureKind.LOCATION_UNAVAILABLE))
        }
        env.repo.resetFile(row.id)
        return env.repo.download(row.id) ?: fail(Outcome.Gone)
    }

    /** The stream's final URL, size and hash, right before an attempt. */
    private suspend fun resolve(row: DownloadRow): Step {
        val choice = when (val stored = row.stream) {
            is DownloadStream.Picked -> stored.choice
            // One that can't be read can't be resolved either: the user picks a stream again, as for none.
            DownloadStream.None, is DownloadStream.Unreadable -> return Step.Stop(Outcome.Failed(DownloadFailureKind.NO_STREAM))
        }
        val request = choice.request() ?: return Step.Stop(Outcome.Failed(DownloadFailureKind.UNSUPPORTED))
        return when (val result = env.resolver.resolve(request)) {
            is ResolveResult.Resolved -> go(row, result.stream)
            is ResolveResult.Failed -> {
                val failure = result.failure
                if (failure is ResolveFailure.Http && failure.status in EXPIRED) findAgain(row, choice) else step(failure)
            }
        }
    }

    /**
     * The stored stream no longer resolves (403, 404, 410): its addon's streams are fetched again (the ones the title
     * carries for the video, when that addon sends the title, then its `/stream` answer), never from the cache, which
     * may hold the dead link, and the same stream found as the stream history finds it
     * ([StreamChoice.indexOfRemembered]); gone when the addon no longer offers it, tried again when it gave no answer.
     */
    private suspend fun findAgain(row: DownloadRow, choice: StreamChoice): Step {
        val addon = env.ownerAddons(row.id).firstOrNull { it.transportUrl == choice.addonUrl }
            ?: return Step.Stop(Outcome.Failed(DownloadFailureKind.STREAM_GONE))
        val sentMeta = env.aggregator.meta(listOf(addon), row.type, row.metaId, uncached = true).last().firstOrNull()?.state
        val carried = (sentMeta as? Loadable.Ready)?.content?.carriedStreams(row.videoId).orEmpty()
        val streams = carried.takeIf { StreamChoice.indexOfRemembered(it, addon.transportUrl, choice) >= 0 }
            ?: when (val state = env.aggregator.streams(listOf(addon), row.type, row.videoId, uncached = true).last().firstOrNull()?.state) {
                is Loadable.Ready -> state.content
                // An addon with no `/stream` to ask offers only what its title carries.
                else -> if (gaveNoAnswer(state ?: sentMeta)) return Step.Retry(DownloadFailure(DownloadFailureKind.NETWORK)) else emptyList()
            }
        val index = StreamChoice.indexOfRemembered(streams, addon.transportUrl, choice)
        if (index < 0) return Step.Stop(Outcome.Failed(DownloadFailureKind.STREAM_GONE))
        val found = StreamChoice(streams[index], addon.transportUrl, addon.manifest.name)
        if (found.stream != choice.stream) env.repo.setStream(row.id, found)
        val request = found.request() ?: return Step.Stop(Outcome.Failed(DownloadFailureKind.UNSUPPORTED))
        return when (val result = env.resolver.resolve(request)) {
            is ResolveResult.Resolved -> go(row, result.stream)
            is ResolveResult.Failed -> step(result.failure)
        }
    }

    /** The addon couldn't be reached or its server failed, which says nothing about what it offers. */
    private fun gaveNoAnswer(state: Loadable<*>?): Boolean = when (val error = (state as? Loadable.Error)?.error) {
        AddonError.Timeout, is AddonError.Network -> true
        is AddonError.Http -> error.status >= 500
        else -> false
    }

    /**
     * [stream] to download, unless the server sent an error video in place of the file, or the stream is a playlist
     * (HLS, DASH) by its link's or its file name's extension: its segments aren't downloaded.
     */
    private fun go(row: DownloadRow, stream: ResolvedStream): Step {
        stream.errorVideo?.let { sign ->
            Log.w(TAG) { "download ${row.id}: the stream is an error video ($sign)" }
            return Step.Stop(Outcome.Failed(DownloadFailureKind.ERROR_VIDEO))
        }
        val playlist = listOfNotNull(stream.url.substringBefore('#').substringBefore('?'), stream.filename)
            .any { it.substringAfterLast('/').substringAfterLast('.', "").lowercase() in PLAYLIST_EXTENSIONS }
        if (playlist) {
            Log.i(TAG) { "download ${row.id}: the stream is a playlist" }
            return Step.Stop(Outcome.Failed(DownloadFailureKind.UNSUPPORTED))
        }
        return Step.Go(stream)
    }

    private fun step(failure: ResolveFailure): Step = when (failure) {
        is ResolveFailure.Http -> if (failure.status >= 500 || failure.status == TOO_MANY_REQUESTS) {
            Step.Retry(DownloadFailure(DownloadFailureKind.HTTP, failure.status))
        } else {
            Step.Stop(Outcome.Failed(DownloadFailureKind.HTTP, failure.status))
        }
        ResolveFailure.Timeout, is ResolveFailure.Network -> Step.Retry(DownloadFailure(DownloadFailureKind.NETWORK))
        ResolveFailure.UnsupportedUrl -> Step.Stop(Outcome.Failed(DownloadFailureKind.UNSUPPORTED))
        ResolveFailure.TooManyRedirects -> Step.Stop(Outcome.Failed(DownloadFailureKind.NETWORK))
        // The resolver's own failure (logged there): another attempt fails the same way.
        ResolveFailure.Unexpected -> Step.Stop(Outcome.Failed(DownloadFailureKind.UNSUPPORTED))
    }

    /** The resolved stream's headers, with the app's `User-Agent` unless the addon asked for its own (as the player sends). */
    private fun headers(stream: ResolvedStream): Map<String, String> =
        if (stream.userAgent != null) stream.headers else stream.headers + (StreamHeaders.USER_AGENT to env.userAgent)

    /** The title the platform's notification shows: "S1E2 · Breaking Bad" (the name isolated), or the movie's name. */
    private fun title(row: DownloadRow): String {
        val season = row.season
        val episode = row.episode
        return if (season != null && episode != null) T.session.episodeTitle(T.session.episode(season.toString(), episode.toString()), isolate(row.title)) else row.title
    }

    /** A resolve kept for the next attempt of the download while its stream is still [from]. */
    private class LastResolve(val stream: ResolvedStream, val from: DownloadStream, val at: TimeMark)

    /**
     * A running transfer into [directory] of a file of [total] bytes, from [offset] on; [arrived]: the bytes in place
     * before its first progress.
     */
    private class Writing(val directory: String, val total: Long?, val offset: Long, val arrived: Long)

    private sealed interface Step {
        class Go(val stream: ResolvedStream) : Step
        class Retry(val failure: DownloadFailure) : Step
        class Stop(val outcome: Outcome) : Step
    }

    companion object {
        const val MAX_RETRIES = 3

        /** The largest file FAT32 holds. */
        const val FAT32_MAX_BYTES = 0xFFFF_FFFFL

        /** How long a resolve is reused for the same download's next attempts (resolved links live for hours). */
        val REUSE_WINDOW: Duration = 30.minutes
        val RETRY_DELAY: Duration = 30.seconds
        private const val MAX_RESTARTS = 3
        private const val RANGE_NOT_SATISFIABLE = 416
        private const val TOO_MANY_REQUESTS = 429
        private val EXPIRED = setOf(403, 404, 410)
        private val PLAYLIST_EXTENSIONS = setOf("m3u8", "m3u", "mpd")

        /** How much of a finished file [isDocument] reads. */
        private const val HEAD_BYTES = 64
        private const val TAG = "downloads"

        /**
         * A file's first bytes are a document's, not a video's: after a byte order mark and white space, a playlist
         * (`#EXTM3U`), markup (a DASH manifest, a page) or JSON. No video container starts with `#`, `<` or `{`.
         */
        private fun isDocument(head: ByteArray): Boolean {
            val text = head.decodeToString().removePrefix("\uFEFF").trimStart()
            return text.firstOrNull()?.let { it in DOCUMENT_STARTS } == true
        }

        private val DOCUMENT_STARTS = setOf('#', '<', '{')
    }
}

/** The file name the addon gave the stream, for the extension when the resolve has none (a resolve needs the stream). */
private fun DownloadRow.hintedFilename(): String? = (stream as? DownloadStream.Picked)?.choice?.stream?.behaviorHints?.filename
