package to.bitkit.wearlink

import java.math.BigInteger
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AttestationStatusListTest {
    private val published = """
        {
          "entries": {
            "1100cacd4407fb6302d6c96c1c14c004": { "status": "REVOKED", "reason": "KEY_COMPROMISE" },
            "c35747a084470c3135aeefe2b8d40cd6": { "status": "SUSPENDED", "reason": "SOFTWARE_FLAW" },
            "2d0b": { "status": "WITHDRAWN" },
            "00AB12": { "status": "REVOKED", "expires": "2030-01-01" },
            "77": {}
          }
        }
    """.trimIndent()

    private val list = statusList(published)

    private fun serial(hex: String) = BigInteger(hex, 16)

    @Test
    fun `a revoked certificate is listed as revoked`() =
        assertEquals(AttestationStatusList.Status.Revoked, list.status(serial("1100cacd4407fb6302d6c96c1c14c004")))

    @Test
    fun `a suspended certificate is listed as suspended`() =
        assertEquals(AttestationStatusList.Status.Suspended, list.status(serial("c35747a084470c3135aeefe2b8d40cd6")))

    @Test
    fun `a certificate listed with a status this version does not know is still listed`() {
        assertEquals(AttestationStatusList.Status.Unknown, list.status(serial("2d0b")))
        assertEquals(AttestationStatusList.Status.Unknown, list.status(serial("77")))
    }

    @Test
    fun `a certificate that is not listed has no status`() = assertNull(list.status(serial("1100cacd")))

    @Test
    fun `a serial is found however the list writes it`() =
        assertEquals(AttestationStatusList.Status.Revoked, list.status(serial("ab12")))

    @Test
    fun `an empty list names no certificate`() =
        assertNull(statusList("""{"entries":{}}""").status(BigInteger.ONE))

    @Test
    fun `a response that is not the list is refused, never taken for an empty one`() {
        val responses = listOf("", "{}", "[]", "<html>Sign in to the network</html>", """{"entries":[]}""", "null")

        for (response in responses) {
            assertFailsWith<LinkError.Malformed>(response) { statusList(response) }
        }
    }

    @Test
    fun `a response beyond the size limit is refused, counted in bytes`() {
        val padding = "é".repeat(AttestationStatusList.MAX_BYTES / 2)
        val response = """{"entries":{},"padding":"$padding"}"""

        assertTrue(response.length < AttestationStatusList.MAX_BYTES)
        assertFailsWith<LinkError.Malformed> { statusList(response) }
    }

    @Test
    fun `a response that is not valid text is refused`() {
        val body = """{"entries":{}}""".encodeToByteArray() + byteArrayOf(0xC3.toByte())

        assertFailsWith<LinkError.Malformed> { AttestationStatusList.parse(body) }
    }

    @Test
    fun `a chain is listed when any of its certificates is`() {
        val attestation = TestAttestation()
        val key = LinkCrypto.generateKeyPair(SecureRandom())
        val chain = attestation.chain(key.public, ByteArray(32))
        val factory = CertificateFactory.getInstance("X.509")
        val serials = chain.map {
            (factory.generateCertificate(it.inputStream()) as X509Certificate).serialNumber.toString(16)
        }

        for (serial in serials) {
            val listed = statusList("""{"entries":{"$serial":{"status":"REVOKED"}}}""")
            assertTrue(listed.lists(chain), "serial '$serial'")
        }
        assertFalse(statusList("""{"entries":{"ffff":{"status":"REVOKED"}}}""").lists(chain))
    }

    @Test
    fun `a chain that cannot be read counts as listed`() =
        assertTrue(statusList("""{"entries":{}}""").lists(listOf(ByteArray(8) { 1 })))
}
