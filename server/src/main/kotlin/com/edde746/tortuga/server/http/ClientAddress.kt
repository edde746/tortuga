package com.edde746.tortuga.server.http

import io.ktor.http.HttpHeaders
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.plugins.mutableOriginConnectionPoint
import io.ktor.server.plugins.origin
import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException

/**
 * What every per-client limit counts this call's client as: the HTTP rate limits and the tracker sign-in relay's. It
 * is the address the call came from, behind a trusted proxy the last one in `X-Forwarded-For`
 * ([com.edde746.tortuga.server.ServerConfig.trustForwardedHeaders]), as [addressKey] counts it.
 */
val ApplicationCall.clientAddress: String get() = addressKey(request.origin.remoteAddress)

/**
 * Takes each call's client address from the proxy in front: the last entry of the last `X-Forwarded-For` line, which is
 * the address the proxy itself saw. What comes before it is what the client sent, on the same line (Caddy, nginx) or on
 * a line of its own (HAProxy).
 */
fun Application.installForwardedAddress() {
    intercept(ApplicationCallPipeline.Setup) {
        val seen = call.request.headers.getAll(HttpHeaders.XForwardedFor)?.lastOrNull()?.substringAfterLast(',')?.trim()
        if (!seen.isNullOrEmpty()) call.mutableOriginConnectionPoint.remoteAddress = seen
    }
}

/**
 * What a client address ([remoteAddress]) is counted as: an IPv6 address by its /64, one subscriber's prefix (an
 * IPv4-mapped one as the IPv4 address), anything else as it is. Only literals are parsed; nothing is looked up.
 */
fun addressKey(remoteAddress: String): String {
    val literal = remoteAddress.removePrefix("[").substringBefore(']').substringBefore('%')
    val isLiteral = ':' in literal && literal.all { it == ':' || it == '.' || it.digitToIntOrNull(16) != null }
    if (!isLiteral) return remoteAddress
    val address = try {
        InetAddress.getByName(literal)
    } catch (e: UnknownHostException) {
        return remoteAddress
    }
    if (address !is Inet6Address) return address.hostAddress
    return InetAddress.getByAddress(address.address.copyOf().apply { fill(0, 8, 16) }).hostAddress
}
