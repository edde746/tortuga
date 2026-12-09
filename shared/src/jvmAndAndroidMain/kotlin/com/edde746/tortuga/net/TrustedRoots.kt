package com.edde746.tortuga.net

import java.io.File
import java.security.KeyStore
import java.security.cert.X509Certificate
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * The root certificates the app's HTTP client trusts: on Android those of the app's network security config (the
 * system's CAs), on the desktop the JDK's and the system's ([useSystemTrust]).
 */
internal expect fun trustedRoots(): Collection<X509Certificate>

/** The runtime's default trust manager: the JDK's roots, or on Android the app's network security config's. */
internal fun defaultTrustManager(): X509TrustManager {
    val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(null as KeyStore?) }
    return factory.trustManagers.filterIsInstance<X509TrustManager>().single()
}

private var written: File? = null

/**
 * [trustedRoots] as one PEM file, `mpv-ca.pem` in [directory]: mpv's `tls-ca-file`, so its FFmpeg, whose TLS reads none
 * of these stores, trusts the servers the app's HTTP client trusts and no other. Written by the first call of each
 * process, so a CA added or removed counts from the next start; later calls return that file.
 */
@Synchronized
fun trustedRootsFile(directory: File): File = written ?: File(directory.apply { mkdirs() }, "mpv-ca.pem").also { file ->
    file.writeText(pemCertificates(trustedRoots().map { it.encoded }))
    written = file
}
