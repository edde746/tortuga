package com.edde746.tortuga.playback.subtitles

import com.edde746.tortuga.log.Log
import com.edde746.tortuga.net.readBody
import io.ktor.client.HttpClient
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.request.prepareGet
import io.ktor.http.isSuccess
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.Buffer
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/**
 * The external subtitles' files on this device, for the engine: a remote subtitle is fetched with the app's [http]
 * client into [directory] (within [TIMEOUT], at most [MAX_BYTES], unpacked: [PackedSubtitle]), and the engine adds that file. mpv's `sub-add`
 * reads a URL before it returns, on the engine's command thread, so a subtitle server that stalled would hold up every
 * pause, seek and state report after it, for as long as the server liked and with no limit on what it sent.
 *
 * A URL is fetched once per process. The directory holds this process's files alone: the first fetch empties what an
 * earlier process left there. Main thread.
 */
class SubtitleFiles internal constructor(
    private val http: HttpClient,
    private val directory: Path,
    private val io: CoroutineDispatcher,
) {
    constructor(http: HttpClient) : this(http, subtitleDirectory(), Dispatchers.IO)

    private val fetched = mutableMapOf<String, String>()
    private val preparing = Mutex()
    private var prepared = false

    /**
     * The file for the engine to add of the subtitle at [url]: [url] itself when it is no web address (a `data:`
     * one), else the file fetched from it. Null when the fetch fails, answers more than [MAX_BYTES] or doesn't finish
     * within [TIMEOUT], which is logged: the video plays without it. Cancelling the caller cancels the fetch.
     */
    suspend fun local(url: String): String? {
        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) return url
        fetched[url]?.let { return it }
        val path = try {
            val body = withTimeoutOrNull(TIMEOUT) { download(url) }
            if (body == null) {
                Log.w(TAG) { "a subtitle took over ${TIMEOUT.inWholeSeconds} s; playing without it" }
                return null
            }
            withContext(io) { save(url, body) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, e) { "a subtitle failed; playing without it" }
            return null
        }
        fetched[url] = path
        return path
    }

    private suspend fun download(url: String): Buffer = http.prepareGet(url) { expectSuccess = false }.execute { response ->
        check(response.status.isSuccess()) { "HTTP ${response.status.value}" }
        val body = response.readBody { it.readBuffer(MAX_BYTES + 1) }
        check(body.size <= MAX_BYTES) { "longer than $MAX_BYTES bytes" }
        body
    }

    private suspend fun save(url: String, body: Buffer): String {
        preparing.withLock {
            if (!prepared) {
                if (SystemFileSystem.exists(directory)) SystemFileSystem.list(directory).forEach { SystemFileSystem.delete(it, mustExist = false) }
                SystemFileSystem.createDirectories(directory)
                prepared = true
            }
        }
        val file = Path(directory, "${Uuid.random()}.${subtitleExtension(url)}")
        SystemFileSystem.sink(file).buffered().use { it.write(PackedSubtitle.unpack(body.readByteArray(), MAX_BYTES.toInt())) }
        return file.toString()
    }

    private companion object {
        const val TAG = "subtitles"

        /** How long a subtitle's fetch may take before the video plays without it. */
        val TIMEOUT = 10.seconds

        /** Far past a subtitle file's size, even an ASS file's with its styles. */
        const val MAX_BYTES = 16L * 1024 * 1024
    }
}

internal val SUBTITLE_EXTENSIONS = setOf("srt", "vtt", "ass", "ssa", "sub", "ttml", "smi")

/** The subtitle file's extension from its URL (a packed one's inside); `srt` (what subtitle addons serve) when it names none. */
internal fun subtitleExtension(url: String): String =
    url.substringBefore('?').substringBefore('#').substringAfterLast('/').lowercase().removeSuffix(".gz").removeSuffix(".zip").substringAfterLast('.', "")
        .takeIf { it in SUBTITLE_EXTENSIONS } ?: "srt"

/**
 * Where this user's fetched subtitles go ([SubtitleFiles]): a directory of the app's own that other users can't read
 * (Linux's temporary directory is every user's).
 */
internal expect fun subtitleDirectory(): Path
