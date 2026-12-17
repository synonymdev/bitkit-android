package to.bitkit.services.paykit

import com.synonym.bitkitcore.LnurlPayData
import org.junit.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PaykitLivePaymentRailsTest {
    private fun lnurl(minSendable: ULong, maxSendable: ULong) = LnurlPayData(
        uri = "lnurl1payee",
        callback = "https://example.com/pay",
        minSendable = minSendable,
        maxSendable = maxSendable,
        metadataStr = "[]",
        commentAllowed = null,
        allowsNostr = false,
        nostrPubkey = null,
    )

    @Test
    fun `an lnurl accepts exactly the routed millisats within its limits`() {
        val data = lnurl(minSendable = 1_000uL, maxSendable = 2_000_000uL)

        assertTrue(PaykitLivePaymentRails.lnurlAccepts(data, 1_000uL))
        assertTrue(PaykitLivePaymentRails.lnurlAccepts(data, 2_000_000uL))
        assertFalse(PaykitLivePaymentRails.lnurlAccepts(data, 999uL))
        assertFalse(PaykitLivePaymentRails.lnurlAccepts(data, 2_000_001uL))
        assertFalse(PaykitLivePaymentRails.lnurlAccepts(lnurl(0uL, 1_000uL), 0uL))
    }

    @Test
    fun `an lnurl fixed to a fraction of a sat takes no whole-sat amount around it`() {
        val data = lnurl(minSendable = 500_500uL, maxSendable = 500_500uL)

        assertTrue(PaykitLivePaymentRails.lnurlAccepts(data, 500_500uL))
        assertFalse(PaykitLivePaymentRails.lnurlAccepts(data, 500_000uL))
        assertFalse(PaykitLivePaymentRails.lnurlAccepts(data, 501_000uL))
    }
}
