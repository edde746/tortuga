@file:OptIn(ExperimentalForeignApi::class)

package com.edde746.tortuga.net

import com.edde746.tortuga.log.Log
import kotlin.io.encoding.Base64
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.convert
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import platform.CoreFoundation.CFArrayGetCount
import platform.CoreFoundation.CFArrayGetValueAtIndex
import platform.CoreFoundation.CFDataGetBytePtr
import platform.CoreFoundation.CFDataGetLength
import platform.CoreFoundation.CFRelease
import platform.Foundation.NSBundle
import platform.Foundation.NSCachesDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSLock
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSString
import platform.Foundation.NSURLAuthenticationChallenge
import platform.Foundation.NSURLAuthenticationMethodServerTrust
import platform.Foundation.NSURLCredential
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionAuthChallengeDisposition
import platform.Foundation.NSURLSessionAuthChallengePerformDefaultHandling
import platform.Foundation.NSURLSessionTask
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.NSUserDomainMask
import platform.Foundation.create
import platform.Foundation.serverTrust
import platform.Foundation.stringWithContentsOfFile
import platform.Foundation.writeToFile
import platform.Security.SecCertificateCopyData
import platform.Security.SecTrustCopyCertificateChain
import platform.Security.SecTrustEvaluateWithError
import platform.Security.SecTrustRef
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_global_queue
import platform.posix.QOS_CLASS_UTILITY

/**
 * mpv's `tls-ca-file` on Apple platforms. The platforms give an app no list of the roots they trust, and mpv's FFmpeg
 * (OpenSSL) reads none of their trust, so the file holds two sets:
 * - Mozilla's root certificates as curl publishes them (`cacert.pem` in the app's resources, from
 *   https://curl.se/docs/caextract.html), for any host with a public certificate: an addon's stream host, a CDN a
 *   stream redirects to;
 * - the certificate authorities, roots and intermediates, of every server chain the app's HTTP client (URLSession)
 *   accepted in this process ([takeTrustedRoots]): a stream server under a CA in a profile the user trusts plays too,
 *   since the app's client reaches a stream's URL before the player does.
 *
 * The second set starts over with each process, so a CA the user removed counts from the next start. The file is in the
 * app's own folder in Caches (the temporary folder loses what lies unread for three days on a Mac, under a running app
 * too), and is written again when something cleared it.
 */
fun trustedRootsFile(): String = TrustedRoots.file()

/**
 * The Darwin engine's challenge handler: a server certificate the system trusts for its host has its authorities taken
 * into [trustedRootsFile]. The system then decides every challenge as it does with no handler.
 */
internal fun takeTrustedRoots(
    session: NSURLSession,
    task: NSURLSessionTask,
    challenge: NSURLAuthenticationChallenge,
    completionHandler: (NSURLSessionAuthChallengeDisposition, NSURLCredential?) -> Unit,
) {
    val trust = challenge.protectionSpace.serverTrust
    if (challenge.protectionSpace.authenticationMethod != NSURLAuthenticationMethodServerTrust || trust == null) {
        return completionHandler(NSURLSessionAuthChallengePerformDefaultHandling, challenge.proposedCredential)
    }
    // An evaluation can fetch over the network (revocation, a missing intermediate): off URLSession's delegate queue.
    dispatch_async(dispatch_get_global_queue(QOS_CLASS_UTILITY.convert(), 0u)) {
        if (SecTrustEvaluateWithError(trust, null)) TrustedRoots.add(authorities(trust))
        completionHandler(NSURLSessionAuthChallengePerformDefaultHandling, challenge.proposedCredential)
    }
}

/** The DER certificates of [trust]'s evaluated chain but the server's own; that one alone when it is its own root. */
private fun authorities(trust: SecTrustRef): List<ByteArray> {
    val chain = SecTrustCopyCertificateChain(trust) ?: return emptyList()
    try {
        val certificates = (0L until CFArrayGetCount(chain)).map { index ->
            val data = checkNotNull(SecCertificateCopyData(CFArrayGetValueAtIndex(chain, index)?.reinterpret())) { "certificate without data" }
            try {
                checkNotNull(CFDataGetBytePtr(data)).reinterpret<ByteVar>().readBytes(CFDataGetLength(data).toInt())
            } finally {
                CFRelease(data)
            }
        }
        return certificates.drop(1).ifEmpty { certificates }
    } finally {
        CFRelease(chain)
    }
}

private object TrustedRoots {
    private const val TAG = "TrustedRoots"

    private val directory: String =
        "${NSSearchPathForDirectoriesInDomains(NSCachesDirectory, NSUserDomainMask, true).first()}/${NSBundle.mainBundle.bundleIdentifier ?: "tortuga"}"
    private val path = "$directory/mpv-ca.pem"
    private val lock = NSLock()
    private val bundled: String = NSBundle.mainBundle.pathForResource("cacert", "pem")
        ?.let { NSString.stringWithContentsOfFile(it, NSUTF8StringEncoding, null) }
        ?: "".also { Log.w(TAG) { "The app has no cacert.pem: mpv trusts only the servers the app reached" } }
    private val certificates = LinkedHashMap<String, ByteArray>()

    init {
        write()
    }

    fun file(): String {
        lock.lock()
        try {
            if (!NSFileManager.defaultManager.fileExistsAtPath(path)) write()
        } finally {
            lock.unlock()
        }
        return path
    }

    fun add(chain: List<ByteArray>) {
        lock.lock()
        try {
            val added = chain.count { certificates.put(Base64.encode(it), it) == null }
            if (added > 0) write()
        } finally {
            lock.unlock()
        }
    }

    private fun write() {
        NSFileManager.defaultManager.createDirectoryAtPath(directory, withIntermediateDirectories = true, attributes = null, error = null)
        val pem = NSString.create(string = bundled + "\n" + pemCertificates(certificates.values))
        if (!pem.writeToFile(path, atomically = true, encoding = NSUTF8StringEncoding, error = null)) {
            Log.w(TAG) { "Couldn't write $path" }
        }
    }
}
