package com.edde746.tortuga.net

import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException

internal actual fun Throwable.isCertificateDateFailure(): Boolean =
    generateSequence(this) { it.cause }.any { it is CertificateExpiredException || it is CertificateNotYetValidException }
