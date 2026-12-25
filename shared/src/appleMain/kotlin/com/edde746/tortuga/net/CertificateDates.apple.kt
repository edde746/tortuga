package com.edde746.tortuga.net

import io.ktor.client.engine.darwin.DarwinHttpRequestException
import platform.Foundation.NSNumber
import platform.Foundation.NSURLErrorServerCertificateHasBadDate
import platform.Foundation.NSURLErrorServerCertificateNotYetValid

/** URLSession mostly reports such a certificate as untrusted, with Secure Transport's own code beside it. */
internal actual fun Throwable.isCertificateDateFailure(): Boolean {
    val error = generateSequence(this) { it.cause }.filterIsInstance<DarwinHttpRequestException>().firstOrNull()?.origin ?: return false
    if (error.code == NSURLErrorServerCertificateHasBadDate || error.code == NSURLErrorServerCertificateNotYetValid) return true
    return (error.userInfo["_kCFStreamErrorCodeKey"] as? NSNumber)?.intValue in CERTIFICATE_DATE_CODES
}

/** `errSSLCertExpired` and `errSSLCertNotYetValid`. */
private val CERTIFICATE_DATE_CODES = setOf(-9814, -9815)
