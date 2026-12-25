package com.edde746.tortuga.net

/**
 * Whether this failure of a request came from a server certificate outside its dates by this device's clock: the
 * certificate ran out, or the clock is wrong, which fails every https request.
 */
internal expect fun Throwable.isCertificateDateFailure(): Boolean
