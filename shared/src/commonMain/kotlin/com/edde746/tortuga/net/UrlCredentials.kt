package com.edde746.tortuga.net

import io.ktor.client.plugins.api.Send
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.http.HttpHeaders
import kotlin.io.encoding.Base64

/**
 * Sends the user name and password an address carries (`https://user:password@host/…`: a WebDAV stream, an addon behind
 * a login) as Basic `Authorization`, which OkHttp never does by itself, unless the request has an `Authorization` of its
 * own. The address goes out with both still in it: URLSession answers a server that wants Digest with them, OkHttp
 * ignores them. It runs on every hop of a request, and takes both out of the address once that hop answered, so a
 * redirect Ktor follows, which starts from the address before it, can't carry them to another host; Ktor drops the
 * header there.
 */
internal val UrlCredentials = createClientPlugin("UrlCredentials") {
    on(Send) { request ->
        val url = request.url
        val user = url.encodedUser
        if (user != null && HttpHeaders.Authorization !in request.headers) {
            val credentials = UriComponent.decode(user) + ":" + UriComponent.decode(url.encodedPassword.orEmpty())
            request.headers[HttpHeaders.Authorization] = "Basic " + Base64.encode(credentials.encodeToByteArray())
        }
        val call = proceed(request)
        url.encodedUser = null
        url.encodedPassword = null
        call
    }
}
