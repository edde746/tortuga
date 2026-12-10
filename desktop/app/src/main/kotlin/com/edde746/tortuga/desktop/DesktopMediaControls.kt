package com.edde746.tortuga.desktop

import com.edde746.tortuga.log.Log
import com.edde746.tortuga.presentation.player.MediaControlsHost
import io.ktor.client.HttpClient
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.isSuccess
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.readByteArray
import kotlin.time.Duration.Companion.seconds

/**
 * The OS media controls on a desktop (SMTC on Windows, MPRIS on Linux), released when the app closes. Neither hands the
 * artwork URL to the OS: an addon's poster URL can carry the user's key for it, which the OS would fetch outside the
 * app's own client and MPRIS would publish to every client on the session bus. Each fetches the image with
 * [fetchArtwork] and gives the OS the bytes or a private copy.
 */
internal interface DesktopMediaControls : MediaControlsHost, AutoCloseable

/**
 * The image at [url] through the app's own client [http], or null for an answer other than 2xx, an empty one, one over
 * [maxBytes] or one that takes over 20 s (logged without the URL, which may carry a key).
 */
internal suspend fun fetchArtwork(http: HttpClient, url: String, maxBytes: Long = ARTWORK_MAX_BYTES): ByteArray? {
    var answered = false
    val image = withTimeoutOrNull(20.seconds) {
        http.prepareGet(url).execute { response ->
            answered = true
            if (!response.status.isSuccess()) {
                Log.w(TAG) { "artwork didn't load: HTTP ${response.status.value}" }
                return@execute null
            }
            val body = response.bodyAsChannel().readBuffer(maxBytes + 1)
            if (body.size > maxBytes) {
                Log.w(TAG) { "artwork over $maxBytes bytes: dropped" }
                return@execute null
            }
            body.readByteArray()
        }
    }
    if (image == null && !answered) Log.w(TAG) { "artwork didn't load within 20 s" }
    return image?.takeIf { it.isNotEmpty() }
}

/** 8 MiB: far above any poster. */
private const val ARTWORK_MAX_BYTES = 8L shl 20
private const val TAG = "MediaControls"
