// Copied from app/src/test/java/to/bitkit/nfc/NfcPaymentUriTest.kt; keep both in sync.
package to.bitkit.wear.nfc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NfcPaymentUriTest {
    @Test
    fun `keeps requests that already have a payment scheme`() {
        assertEquals("bitcoin:bc1q?lightning=lnbc1", nfcPaymentUri("bitcoin:bc1q?lightning=lnbc1"))
        assertEquals("BITCOIN:BC1Q", nfcPaymentUri("BITCOIN:BC1Q"))
        assertEquals("lightning:lnbc1", nfcPaymentUri("lightning:lnbc1"))
        assertEquals("ethereum:0xabc@42161/transfer", nfcPaymentUri("ethereum:0xabc@42161/transfer"))
        assertEquals("LIGHTNING:LNTBS1P", nfcPaymentUri("LIGHTNING:LNTBS1P"))
    }

    @Test
    fun `adds lightning to bare lightning requests`() {
        assertEquals("lightning:lnbc10u1p", nfcPaymentUri("lnbc10u1p"))
        assertEquals("lightning:lnbcrt1p", nfcPaymentUri(" lnbcrt1p "))
        assertEquals("lightning:LNURL1DP68", nfcPaymentUri("LNURL1DP68"))
    }

    @Test
    fun `adds bitcoin to bare addresses`() {
        assertEquals("bitcoin:bc1qxyz", nfcPaymentUri("bc1qxyz"))
    }

    @Test
    fun `returns null for no request`() {
        assertNull(nfcPaymentUri(null))
        assertNull(nfcPaymentUri("  "))
    }

    @Test
    fun `nfc read with a required parameter is refused`() {
        assertNull(nfcPaymentRequest("bitcoin:bcrt1qtest?amount=0.001&req-pop=callback%3a"))
        assertNull(nfcPaymentRequest("BITCOIN:BCRT1QTEST?REQ-FOO=bar"))
        // The scanner strips `lightning:` before decoding, so a wrapped Bitcoin request is checked as one.
        assertNull(nfcPaymentRequest("lightning:bitcoin:bcrt1qtest?amount=0.001&req-pop=callback%3a"))
        val wrappedInvoice = "LIGHTNING:bitcoin:?lightning=${PosNfcFixtures.SQUARE_INVOICE}&req-pop=callback%3a"
        assertNull(nfcPaymentRequest(wrappedInvoice))
        val required = "bitcoin:bcrt1qtest?amount=0.001&req-pop=callback"
        for (wrapper in listOf("bitkit://", "bitkit://lightning:", "lightning:lightning:", "lnurl:lightning:")) {
            assertNull(nfcPaymentRequest("$wrapper$required"))
        }
        val wrappedPlain = "bitkit://bitcoin:bcrt1qtest?amount=0.001"
        assertEquals(wrappedPlain, nfcPaymentRequest(wrappedPlain))
        val lnurlPay = "https://pay.example.com/lnurlp?req-x=1&lightning=LNURL1DP68GURN8GHJ7"
        assertEquals(lnurlPay, nfcPaymentRequest(lnurlPay))
        assertEquals("bitcoin:bcrt1qtest?amount=0.001", nfcPaymentRequest(" bitcoin:bcrt1qtest?amount=0.001 "))
        val invoice = PosNfcFixtures.SQUARE_INVOICE
        assertEquals("bitcoin:?lightning=$invoice", nfcPaymentRequest("bitcoin:?lightning=$invoice"))
    }

    @Test
    fun `nfc read with a required parameter behind an inner bitkit scheme is refused`() {
        // The decoder deletes every `bitkit://` in a deep link, which can turn a key into `req-`.
        val address = "bitkit://bitcoin:bcrt1qtest?amount=0.001"
        assertNull(nfcPaymentRequest("$address&bitkit://req-pop=callback"))
        assertNull(nfcPaymentRequest("$address&rebitkit://q-pop=callback"))
        // The decoder deletes only lowercase `bitkit://`, so a mixed-case one stays part of an optional key.
        val mixedCase = "bitkit://bitkit://bitcoin:bcrt1qtest?REBITKIT://Q-POP=callback"
        assertEquals(mixedCase, nfcPaymentRequest(mixedCase))
        val optional = "bitkit://bitcoin:bcrt1qtest?amount=0.001&reBitkit://q-x=1"
        assertEquals(optional, nfcPaymentRequest(optional))
        // The decoder deletes them again while the text starts with `bitkit://`, so a nested one is removed too.
        val required = "bitcoin:bcrt1qtest?amount=0.001&req-pop=x"
        assertNull(nfcPaymentRequest("bitkit://bitbitkit://kit://$required"))
        assertNull(nfcPaymentRequest("bitkit://lightning:bitbitkit://kit://$required"))
        // Once the text starts with `bitcoin:` the decoder deletes nothing more, so this key is not `req-`.
        val payable = "bitcoin:bcrt1qtest?amount=0.001&bitbitkit://kit://req-pop=x"
        assertEquals(payable, nfcPaymentRequest(payable))
        assertEquals("bitkit://$payable", nfcPaymentRequest("bitkit://$payable"))
        // The decoder's trim also removes U+0085 (NEL), which Kotlin's `trim()` keeps.
        assertNull(nfcPaymentRequest("\u0085$required"))
        assertNull(nfcPaymentRequest("bitkit://\u0085$required"))
    }

    @Test
    fun `leaves a request without an address to the decoder`() {
        val invoice = PosNfcFixtures.SQUARE_INVOICE
        // bitkit-core checks such a URI itself, its amount included.
        listOf(
            PosNfcFixtures.BIP321_URI,
            "BITCOIN:?LIGHTNING=$invoice",
            "bitcoin:?amount=0.000799&lightning=$invoice",
            "bitcoin:?lightning=$invoice&lightning=$invoice",
            "lightning:bitcoin:?amount=0.000799&lightning=$invoice",
        ).forEach { assertFalse(it, isRefusedScan(it)) }
        assertEquals(PosNfcFixtures.BIP321_URI, nfcPaymentRequest(" ${PosNfcFixtures.BIP321_URI}\n"))
        assertEquals(PosNfcFixtures.SQUARE_URI, nfcPaymentRequest(PosNfcFixtures.SQUARE_URI))
    }

    @Test
    fun `refuses a request the decoder reads only through its lnurl fallback`() {
        val request = "bitcoin:bcrt1qr289x0fhg62672e8urudfnxnsr8tcax64xk2vk?lightning=lnurl1example&req-pop=callback"
        listOf("lightning: $request", "bitkit://lightning: $request").forEach { assertTrue(it, isRefusedScan(it)) }
        listOf(" $request", "lightning:$request").forEach { assertFalse(it, reachesLnurlFallback(it)) }
    }
}
