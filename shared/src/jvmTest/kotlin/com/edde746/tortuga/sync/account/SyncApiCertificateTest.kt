package com.edde746.tortuga.sync.account

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import kotlinx.coroutines.runBlocking
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateNotYetValidException
import javax.net.ssl.SSLHandshakeException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** On a device whose clock is years off every certificate is outside its dates: the user is told to check the clock, not the connection. */
class SyncApiCertificateTest {
    private suspend fun error(cause: Throwable): AccountError {
        val api = SyncApi(HttpClient(MockEngine { throw SSLHandshakeException("PKIX path validation failed").initCause(cause) }))
        return assertFailsWith<AccountException> { api.info("https://sync.test") }.error
    }

    @Test
    fun aCertificateOutsideItsDatesPointsAtTheClock() = runBlocking {
        assertEquals(AccountError.ClockWrong, error(CertPathValidatorException("validity check failed", CertificateNotYetValidException())))
        assertEquals(AccountError.Network, error(CertPathValidatorException("Path does not chain with any of the trust anchors")))
    }
}
