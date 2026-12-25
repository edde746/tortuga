package com.edde746.tortuga.ui.image

import coil3.Extras
import coil3.annotation.ExperimentalCoilApi
import coil3.network.CacheStrategy
import coil3.network.CacheStrategy.ReadResult
import coil3.network.NetworkClient
import coil3.network.NetworkRequest
import coil3.network.NetworkResponse
import coil3.network.NetworkResponseBody
import coil3.network.ktor3.asNetworkClient
import coil3.request.Options
import io.ktor.client.HttpClient
import kotlinx.coroutines.withTimeoutOrNull
import okio.Buffer
import okio.IOException
import java.time.DateTimeException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds

/**
 * How long stored artwork is used without asking its server: its own Cache-Control or Expires lifetime, [PICTURE_LIFETIME]
 * for a picture without one and [FAILURE_LIFETIME] for a stored failure (a poster not there yet). Then the server is
 * asked again, by the picture's ETag and date where it has them; the picture already stored shows where that fails
 * ([ArtworkClient]).
 */
@OptIn(ExperimentalCoilApi::class)
internal class ArtworkFreshness(private val now: () -> Long = System::currentTimeMillis) : CacheStrategy by CacheStrategy.DEFAULT {
    override suspend fun read(cacheResponse: NetworkResponse, networkRequest: NetworkRequest, options: Options): ReadResult {
        // A stored date in the future (the device's clock was set back) says nothing.
        if (now() - cacheResponse.responseMillis in 0 until cacheResponse.lifetimeMillis()) return ReadResult(cacheResponse)
        if (!cacheResponse.isPicture) return ReadResult(networkRequest)
        val headers = networkRequest.headers.newBuilder()
        cacheResponse.headers["ETag"]?.let { headers["If-None-Match"] = it }
        cacheResponse.headers["Last-Modified"]?.let { headers["If-Modified-Since"] = it }
        return ReadResult(networkRequest.copy(headers = headers.build(), extras = networkRequest.extras.newBuilder().set(STORED, cacheResponse).build()))
    }
}

/** Artwork's requests through [http]; one for a picture already stored answers with it once the server fails to. */
internal class ArtworkClient(http: HttpClient) : NetworkClient {
    private val network = http.asNetworkClient()

    override suspend fun <T> executeRequest(request: NetworkRequest, block: suspend (response: NetworkResponse) -> T): T {
        val stored = request.extras[STORED] ?: return network.executeRequest(request, block)
        val answer = try {
            withTimeoutOrNull(RENEWAL_WAIT) {
                network.executeRequest(request) { response -> if (response.isPicture) Answer(block(response)) else null }
            }
        } catch (_: IOException) {
            null
        }
        // "Not modified", at the time the picture came: it stays stored as it is, and is asked about again.
        return if (answer != null) answer.value else block(stored.copy(code = NOT_MODIFIED, body = NetworkResponseBody(Buffer())))
    }

    private class Answer<T>(val value: T)
}

/** The stored picture a request asks about again. */
private val STORED = Extras.Key<NetworkResponse?>(default = null)

private const val NOT_MODIFIED = 304

/** Not a failure: the picture, or that the stored one is still it. */
private val NetworkResponse.isPicture: Boolean get() = code in 200..299 || code == NOT_MODIFIED

/** From its arrival here, less the age it came with. */
private fun NetworkResponse.lifetimeMillis(): Long {
    val directives = headers["Cache-Control"].orEmpty().lowercase().split(',').map { it.trim() }
    if ("no-cache" in directives || "no-store" in directives) return 0
    val maxAge = directives.firstNotNullOfOrNull { if (it.startsWith("max-age=")) it.substringAfter('=').trim('"').toLongOrNull() else null }
    if (maxAge != null) return (maxAge - (headers["Age"]?.toLongOrNull() ?: 0)).coerceIn(0, LONGEST_SECONDS) * 1000
    // A date that isn't one ("0", "-1") is one past.
    headers["Expires"]?.let { return (httpDate(it) ?: 0) - (headers["Date"]?.let(::httpDate) ?: responseMillis) }
    return (if (isPicture) PICTURE_LIFETIME else FAILURE_LIFETIME).inWholeMilliseconds
}

private fun httpDate(value: String): Long? = try {
    ZonedDateTime.parse(value.trim(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
} catch (_: DateTimeException) {
    null
}

private val PICTURE_LIFETIME = 7.days
private val FAILURE_LIFETIME = 1.days

/** A lifetime past any use, so it counts in milliseconds without overflowing. */
private val LONGEST_SECONDS = (365 * 100).days.inWholeSeconds

/** How long a picture already stored waits for its server's answer: a network that hangs would keep it off the screen. */
private val RENEWAL_WAIT = 10.seconds
