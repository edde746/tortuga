package com.edde746.tortuga.ui.image

import coil3.Extras
import coil3.Uri
import coil3.annotation.ExperimentalCoilApi
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.network.CacheStrategy
import coil3.network.CacheStrategy.ReadResult
import coil3.network.CacheStrategy.WriteResult
import coil3.network.ConnectivityChecker
import coil3.network.DeDupeConcurrentRequestStrategy
import coil3.network.HttpException
import coil3.network.NetworkClient
import coil3.network.NetworkFetcher
import coil3.network.NetworkRequest
import coil3.network.NetworkResponse
import coil3.network.ktor3.asNetworkClient
import coil3.request.Options
import io.ktor.client.HttpClient
import kotlinx.coroutines.withTimeoutOrNull
import okio.IOException
import java.time.DateTimeException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Fetches artwork from the web through [http]. What is stored is used without asking its server for its own Cache-Control
 * or Expires lifetime, [PICTURE_LIFETIME] for a picture without one and [FAILURE_LIFETIME] for a stored failure (a poster
 * not there yet). Then the server is asked again, by the picture's ETag and date where it has them, at most once per
 * [ASKING_PAUSE] by [clock]; the picture already stored shows where that fails.
 */
@OptIn(ExperimentalCoilApi::class)
internal fun artworkFetcher(http: HttpClient, clock: TimeSource): Fetcher.Factory<Uri> {
    val asked = ConcurrentHashMap<String, TimeMark>()
    val network = NetworkFetcher.Factory(
        networkClient = { ArtworkClient(http, asked, clock) },
        cacheStrategy = { ArtworkFreshness(asked) },
        connectivityChecker = { ConnectivityChecker.ONLINE },
        // Two cards of one picture: the second takes what the first stored.
        concurrentRequestStrategy = { DeDupeConcurrentRequestStrategy() },
    )
    return Fetcher.Factory { data, options, loader -> network.create(data, options, loader)?.let(::StoredWhereRenewalFails) }
}

/** [network]'s picture. A failed renewal is noted by then, so fetching once more reads the stored one, whoever else does. */
private class StoredWhereRenewalFails(private val network: Fetcher) : Fetcher {
    override suspend fun fetch(): FetchResult? = try {
        network.fetch()
    } catch (_: RenewalFailed) {
        network.fetch()
    }
}

private class RenewalFailed : IOException("The stored picture couldn't be renewed")

/** Whether stored artwork is used or asked about again; [asked]: when each picture last was, by address. */
@OptIn(ExperimentalCoilApi::class)
private class ArtworkFreshness(private val asked: Map<String, TimeMark>) : CacheStrategy {
    override suspend fun read(cacheResponse: NetworkResponse, networkRequest: NetworkRequest, options: Options): ReadResult {
        // A stored date in the future (the device's clock was set back) says nothing.
        if (System.currentTimeMillis() - cacheResponse.responseMillis in 0 until cacheResponse.lifetimeMillis()) return ReadResult(cacheResponse)
        if (!cacheResponse.isPicture) return ReadResult(networkRequest)
        if (asked[networkRequest.url]?.let { it.elapsedNow() < ASKING_PAUSE } == true) return ReadResult(cacheResponse)
        val headers = networkRequest.headers.newBuilder()
        cacheResponse.headers["ETag"]?.let { headers["If-None-Match"] = it }
        cacheResponse.headers["Last-Modified"]?.let { headers["If-Modified-Since"] = it }
        return ReadResult(networkRequest.copy(headers = headers.build(), extras = networkRequest.extras.newBuilder().set(RENEWAL, true).build()))
    }

    override suspend fun write(cacheResponse: NetworkResponse?, networkRequest: NetworkRequest, networkResponse: NetworkResponse, options: Options): WriteResult {
        val result = CacheStrategy.DEFAULT.write(cacheResponse, networkRequest, networkResponse, options)
        // Coil would leave the stored failure this one follows open, and nothing could be stored in its place.
        if (result.response == null && !networkResponse.isPicture) throw HttpException(networkResponse)
        return result
    }
}

/** Artwork's requests through [http]; one that renews a stored picture is noted in [asked] and throws [RenewalFailed] where it gets none. */
private class ArtworkClient(http: HttpClient, private val asked: MutableMap<String, TimeMark>, private val clock: TimeSource) : NetworkClient {
    private val network = http.asNetworkClient()

    override suspend fun <T> executeRequest(request: NetworkRequest, block: suspend (response: NetworkResponse) -> T): T {
        if (request.extras[RENEWAL] != true) return network.executeRequest(request, block)
        val answer = try {
            withTimeoutOrNull(RENEWAL_WAIT) {
                network.executeRequest(request) { response -> if (response.isPicture) Answer(block(response)) else null }
            }
        } catch (_: IOException) {
            null
        }
        asked[request.url] = clock.markNow()
        return (answer ?: throw RenewalFailed()).value
    }

    private class Answer<T>(val value: T)
}

/** Marks a request that asks about a stored picture again. */
private val RENEWAL = Extras.Key(default = false)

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

/** How long a picture just asked about isn't again: every card that shows it would, and wait as long for a server that hangs. */
private val ASKING_PAUSE = 1.minutes
