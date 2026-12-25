package com.edde746.tortuga.net

import com.edde746.tortuga.addons.AddonTransport
import com.edde746.tortuga.addons.json
import com.edde746.tortuga.downloads.KtorTransport
import com.edde746.tortuga.downloads.TransferListener
import com.edde746.tortuga.downloads.TransferRequest
import com.edde746.tortuga.downloads.TransferResult
import com.edde746.tortuga.model.transportUrl
import com.edde746.tortuga.playback.resolve.ResolveResult
import com.edde746.tortuga.playback.resolve.StreamRequest
import com.edde746.tortuga.playback.resolve.StreamResolver
import com.edde746.tortuga.playback.resolve.lcgBytes
import com.edde746.tortuga.playback.resolve.redirect
import com.edde746.tortuga.playback.resolve.serveFile
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.uuid.Uuid

/**
 * The user name and password in an address reach the server that asks for them, whichever part of the app makes the
 * request, and no other host.
 */
class UrlCredentialsTest {
    private val file = lcgBytes(200_000)

    /** `user` and `pä:ss` as Basic authorization. */
    private val basic = "Basic dXNlcjpww6Q6c3M="
    private val login = "user:p%C3%A4%3Ass@"

    /**
     * Each request's host, after the user name its address still carries, and `Authorization`, in order. URLSession
     * answers a server that wants Digest from the address.
     */
    private val sent = mutableListOf<Pair<String, String?>>()

    /** The app's client: `dav.example` serves `/file.mkv` and `/manifest.json` to who signs in, `/away…` leads to `cdn.example`. */
    private fun TestScope.client(): HttpClient {
        val handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData = { request ->
            val authorization = request.headers[HttpHeaders.Authorization]
            sent += (request.url.user?.let { "$it@" }.orEmpty() + request.url.host) to authorization
            when {
                request.url.host != "dav.example" -> if (request.url.encodedPath == "/manifest.json") json(MANIFEST) else serveFile(request, file)
                authorization != basic -> respond("", HttpStatusCode.Unauthorized)
                request.url.encodedPath == "/moved.mkv" -> redirect("https://dav.example/file.mkv")
                request.url.encodedPath.startsWith("/away") -> redirect("https://cdn.example" + request.url.encodedPath.removePrefix("/away"))
                request.url.encodedPath == "/manifest.json" -> json(MANIFEST)
                else -> serveFile(request, file)
            }
        }
        val engine = object : HttpClientEngineFactory<MockEngineConfig> {
            override fun create(block: MockEngineConfig.() -> Unit) = MockEngine(
                MockEngineConfig().apply {
                    dispatcher = StandardTestDispatcher(testScheduler)
                    addHandler(handler)
                },
            )
        }
        return TortugaHttpClient.create("test", engine)
    }

    @Test
    fun aStreamsAddressSignsInAndThePlayerGetsItWhole() = runTest {
        val resolver = StreamResolver(client())
        suspend fun url(path: String) = assertIs<ResolveResult.Resolved>(resolver.resolveHead(StreamRequest("https://${login}dav.example$path"))).stream.url

        assertEquals("https://${login}dav.example/file.mkv", url("/file.mkv"))
        assertEquals("https://${login}dav.example/file.mkv", url("/moved.mkv"), "moved on the same server")
        sent.clear()
        assertEquals("https://cdn.example/file.mkv", url("/away/file.mkv"), "another host gets neither")
        assertEquals(listOf("user@dav.example" to basic, "cdn.example" to null), sent)
    }

    @Test
    fun aDownloadSignsIn() = runTest {
        val directory = Path(SystemTemporaryDirectory, "tortuga-credentials-${Uuid.random()}")
        val part = Path(directory, "video.mkv.part")
        val transport = KtorTransport(client(), StandardTestDispatcher(testScheduler), SystemFileSystem, testTimeSource)
        val listener = object : TransferListener {
            override fun onResponse(id: String, validator: String?) = Unit
            override fun onProgress(id: String, bytes: Long, totalBytes: Long?) = Unit
            override fun onResult(id: String, result: TransferResult) = Unit
        }
        try {
            for (path in listOf("/file.mkv", "/away/file.mkv")) {
                val request = TransferRequest("1", "https://${login}dav.example$path", emptyMap(), "$part", 0, file.size.toLong(), null, "Video", false)
                assertIs<TransferResult.Completed>(transport.transfer(request, listener), path)
            }
        } finally {
            SystemFileSystem.delete(part, mustExist = false)
            SystemFileSystem.delete(directory, mustExist = false)
        }
        assertEquals(listOf("user@dav.example" to basic, "user@dav.example" to basic, "cdn.example" to null), sent)
    }

    @Test
    fun anAddonBehindALoginInstallsAndItsRedirectTakesNoCredentialsAlong() = runTest {
        val addons = AddonTransport(client(), parseDispatcher = StandardTestDispatcher(testScheduler))
        assertEquals("Private", addons.manifest("https://${login}dav.example/manifest.json".transportUrl()).manifest.name)
        addons.manifest("https://${login}dav.example/away/manifest.json".transportUrl())
        assertEquals(listOf("user@dav.example" to basic, "user@dav.example" to basic, "cdn.example" to null), sent)
    }

    private companion object {
        const val MANIFEST = """{"id":"org.example.private","version":"1.0.0","name":"Private","types":["movie"],"resources":["stream"]}"""
    }
}
