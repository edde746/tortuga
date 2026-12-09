package com.edde746.tortuga.net

import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * A CA only the system's bundle has (a user's, a company's or a TLS-inspecting antivirus's) makes its servers trusted,
 * on top of the JDK's roots; the player's CA file holds the same roots.
 */
class SystemTrustTest {
    private val dir = createTempDirectory("ca-bundles")

    @AfterTest
    fun cleanUp() {
        dir.toFile().deleteRecursively()
    }

    private val server: X509Certificate =
        CertificateFactory.getInstance("X.509").generateCertificate(SERVER_PEM.byteInputStream()) as X509Certificate

    @Test
    fun theFirstBundleThatExistsCountsAndItsCaIsTrusted() {
        val missing = dir.resolve("missing.crt")
        val bundle = dir.resolve("ca-bundle.crt").apply { writeText(CA_PEM) }
        val later = dir.resolve("later.pem").apply { writeText(SERVER_PEM) }

        val roots = caBundleCertificates(listOf(missing, bundle, later))

        assertEquals(listOf("CN=Tortuga Test Root"), roots.map { it.subjectX500Principal.name })
        trustManagerWith(roots).checkServerTrusted(arrayOf(server), "RSA")
    }

    @Test
    fun withoutTheBundleOnlyTheJdkRootsCount() {
        val roots = caBundleCertificates(listOf(dir.resolve("none.crt")))
        val trust = trustManagerWith(roots)

        assertEquals(emptyList(), roots)
        assertFailsWith<CertificateException> { trust.checkServerTrusted(arrayOf(server), "RSA") }
        assertTrue(trust.acceptedIssuers.isNotEmpty())
    }

    /** mpv's `tls-ca-file` holds every root the app's HTTP client trusts, as certificates a PEM reader reads back. */
    @Test
    fun thePlayersCaFileHoldsTheClientsRoots() {
        val file = trustedRootsFile(dir.toFile())
        val read = file.inputStream().use { CertificateFactory.getInstance("X.509").generateCertificates(it) }

        assertTrue(read.isNotEmpty())
        assertEquals(trustedRoots().toSet(), read.toSet())
    }

    private companion object {
        const val CA_PEM = """-----BEGIN CERTIFICATE-----
MIIDCjCCAfKgAwIBAgIUH1BnD8qOK6fR/sI45qfVUnT5ZXAwDQYJKoZIhvcNAQEL
BQAwHDEaMBgGA1UEAwwRVG9ydHVnYSBUZXN0IFJvb3QwIBcNMjYxMjA5MjE1NDE5
WhgPMjEyNjExMTUyMTU0MTlaMBwxGjAYBgNVBAMMEVRvcnR1Z2EgVGVzdCBSb290
MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAx336atrtYs1E1qYuK2RP
q+fGLIaRLqA9xoB+FvMPmElf045coM8MKLZnw+UkpS6D32tmJSMSC7hrvPSyyuwK
ltqciKkNa4YpGzsCf2jaNbx/CpHGiNWbbJSigyFJa26Fy4xvwLgcHi8inw6fRXbG
VQMWa8vcyTbuFZmS+zkKbJKiEtr0AKdf48TuMPI9NCRCZ3APWYf21FiBamZJCYX/
K8ZuZwQPBxoGHRpYTZbRqXL9U13FCs0HQxx2ePao9WatZaklxKuPoMGlVE5woyPj
f+nr+Pc1yvlMO0rRY8bjNDEPx1hi1LDBr5I3HfcrJ+XzrncE8KFE5L8wLOfgcpyT
XQIDAQABo0IwQDAPBgNVHRMBAf8EBTADAQH/MA4GA1UdDwEB/wQEAwIBBjAdBgNV
HQ4EFgQUy8Rly8qq71H63+fwZviT+n+7OXcwDQYJKoZIhvcNAQELBQADggEBAIZV
pOAxyrrTEhS5+FAuKeUCiHDErcS+5/BsAOZhxlikwpxMbskb5FgRQJ6eyAmcq6pH
ezL20vBw6OvgPJhI1xDiUqVuy5P8ENPxkKF2NRdwRLTEejx/cf3QV4TJAZ0vwxFG
hfJRrGn+sKveCpQfct1sg/sTjl5YKRAZPWwWAB3ltupVaOw/vRc/abbwhKotlmjN
e9lZGm5Bt30oFehREOewPi5YZ4YjpVCeFJl9Nu0HHbH10sM7YUsmXV4mqL1f5A8q
+ZWtOOkJZsThXL01Fh60DjZgzj2oy/hhH8gVPnZ9tPptFctVKK6r+im8r/xYVL4c
HY2Ve51GuU/dCtxNbGA=
-----END CERTIFICATE-----
"""

        /** `server.test`, issued by [CA_PEM]'s root, valid until 2126. */
        const val SERVER_PEM = """-----BEGIN CERTIFICATE-----
MIIDDDCCAfSgAwIBAgIURTUUByRu7yhrEziy69a+klsjfMEwDQYJKoZIhvcNAQEL
BQAwHDEaMBgGA1UEAwwRVG9ydHVnYSBUZXN0IFJvb3QwIBcNMjYxMjA5MjE1NDE5
WhgPMjEyNjExMTUyMTU0MTlaMBYxFDASBgNVBAMMC3NlcnZlci50ZXN0MIIBIjAN
BgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAyLlLWgBa1hBqbwk/PliJtG1gFbls
gBhWC62Ttdm+YvibnvGqpLs9m03duC29suVfJV+MriGObM1QFp/MC6bV+EekXf6z
l+9K2yseCRGr7YH27HdeLQkd6sJeoEZbJe2awlNnQ6ZGUXeQgnZLDom5+3e0ShVU
t3xjUe/nMv7nwgOzmY8ztfJpD3FNPj9Ms4zcbqhv4Y104A8a5Fx0L//p6WyKP9t+
GpmaqT6A4iUrflyaciKO1zupwnGUKTilvGX/tlyRyec2Mdm3r+oSjevN1OM/9qgc
PaB5tH3mjJd6iluZQke4p/18M0+3QdMlQXw5X4xnZlJfRGHm/K9V5KACHQIDAQAB
o0owSDAJBgNVHRMEAjAAMA4GA1UdDwEB/wQEAwIFoDATBgNVHSUEDDAKBggrBgEF
BQcDATAWBgNVHREEDzANggtzZXJ2ZXIudGVzdDANBgkqhkiG9w0BAQsFAAOCAQEA
f8gZAJYSsRh6R742IWAq1Qwj8F0s8xmixXcyHB3oDIfM5v7Ok/cWZpzZTe76HJRZ
zIp+GmdzkUmNNFOE1ZrOC1deSxU1hBrXSdc08IKBKLHU47mbtfV27xkcGTbVcg0H
JryrkmyMyaiqJQjYgCGNUUVHg9Wfn0KqydTlgQis7uOk+Qrtv8HtiNb1wBCIa0H7
tN2JS0MLOwgTPKdrLZg8IEYxhPZA9RVgqa2DbnIKkyuna8vIVrN81KMcWX289Wtq
R6nuPS75CWILWWppf/SulbD23Zm/ezeNfp3T4/nFsHIKx8Xmtk6FOpiRQA+F9EVc
Zod8OlY5peI4d/bnIKA7Yg==
-----END CERTIFICATE-----
"""
    }
}
