package com.edde746.tortuga.sync.account

import com.edde746.tortuga.sync.FakeSyncServer
import com.edde746.tortuga.sync.TestDevice
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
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

    /** The code on screen stays good: the clock is set right meanwhile, or the Wi-Fi's sign-in page answered. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun aDeviceLinkGoesOnWaitingThroughACertificateOutsideItsDates() = runTest {
        val server = FakeSyncServer()
        server.downFailure = { SSLHandshakeException("PKIX path validation failed").initCause(CertificateNotYetValidException()) }
        TestDevice("Phone", server, this, backgroundScope).use { phone ->
            phone.account.restore()
            phone.account.signIn(server.serverUrl) { TestDevice.credential("alice") }
            TestDevice("TV", server, this, backgroundScope).use { tv ->
                tv.account.restore()
                val pending = tv.account.startDeviceLink(server.serverUrl)
                server.down = true
                val result = async { pending.awaitResult() }
                advanceTimeBy(60_000)

                server.down = false
                phone.account.claimDeviceLink(pending.code).approve()
                assertEquals(DeviceLinkOutcome.LINKED, result.await())
            }
        }
    }
}
