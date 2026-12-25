package com.edde746.tortuga.net

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.engine.darwin.DarwinClientEngineConfig

/**
 * Darwin, whose accepted server certificates give mpv its trusted roots ([takeTrustedRoots]). It has no URL cache: the
 * default session's keeps every answer in a file, its link, which can hold an addon's key, and the request's sign-in
 * token included.
 */
internal actual val platformHttpEngine: HttpClientEngineFactory<HttpClientEngineConfig> = object : HttpClientEngineFactory<DarwinClientEngineConfig> {
    override fun create(block: DarwinClientEngineConfig.() -> Unit): HttpClientEngine = Darwin.create {
        handleChallenge(::takeTrustedRoots)
        configureSession { setURLCache(null) }
        block()
    }
}

// URLSession closes its connections itself when the device's network path changes.
internal actual fun HttpClient.closeIdleConnections() = Unit
