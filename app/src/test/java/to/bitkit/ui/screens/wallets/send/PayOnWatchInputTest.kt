package to.bitkit.ui.screens.wallets.send

import com.synonym.bitkitcore.LightningInvoice
import com.synonym.bitkitcore.LnurlPayData
import com.synonym.bitkitcore.NetworkType
import com.synonym.bitkitcore.PaykitEndpoint
import com.synonym.bitkitcore.ServiceRouteLeg
import kotlinx.collections.immutable.persistentListOf
import org.junit.Test
import to.bitkit.ext.paykitSats
import to.bitkit.viewmodels.LnurlParams
import to.bitkit.viewmodels.PaykitRouteUi
import to.bitkit.viewmodels.PaykitSwapRouteUi
import to.bitkit.viewmodels.SendMethod
import to.bitkit.viewmodels.SendUiState
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Which send states offer Pay on Watch, and what they hand over. */
class PayOnWatchInputTest {
    private companion object {
        const val INVOICE = "lnbcrt10u1pexample"
        const val SATS = 1_000uL

        val ENDPOINT = PaykitEndpoint(methodId = "btc-regtest-p2wpkh", value = "bcrt1qexample")
        val LNURL = LnurlPayData(
            uri = "lnurl1example",
            callback = "https://example.com/pay",
            minSendable = 1_000_000u,
            maxSendable = 1_000_000u,
            metadataStr = "[]",
            commentAllowed = null,
            allowsNostr = false,
            nostrPubkey = null,
        )
    }

    private fun invoice(bolt11: String = INVOICE, sats: ULong = SATS) = LightningInvoice(
        bolt11 = bolt11,
        paymentHash = byteArrayOf(1, 2, 3),
        amountSatoshis = sats,
        timestampSeconds = 0uL,
        expirySeconds = 86_400uL,
        isExpired = false,
        description = "test",
        networkType = NetworkType.REGTEST,
        payeeNodeId = null,
    )

    private fun lightning() = SendUiState(
        amount = SATS,
        payMethod = SendMethod.LIGHTNING,
        decodedInvoice = invoice(),
    )

    @Test
    fun `a bolt11 invoice with an amount is handed over as decoded`() {
        assertEquals(INVOICE, lightning().payOnWatchInput())
    }

    @Test
    fun `the unused bolt11 field of the send state offers nothing`() {
        assertNull(SendUiState(payMethod = SendMethod.LIGHTNING, bolt11 = INVOICE).payOnWatchInput())
    }

    @Test
    fun `an invoice without an amount is not offered, whatever was typed on the phone`() {
        assertNull(lightning().copy(decodedInvoice = invoice(sats = 0uL)).payOnWatchInput())
    }

    @Test
    fun `a blank invoice is not offered`() {
        assertNull(lightning().copy(decodedInvoice = invoice(bolt11 = " ")).payOnWatchInput())
    }

    @Test
    fun `an onchain send is not offered`() {
        assertNull(lightning().copy(payMethod = SendMethod.ONCHAIN).payOnWatchInput())
    }

    @Test
    fun `an lnurl pay is not offered`() {
        assertNull(lightning().copy(lnurl = LnurlParams.LnurlPay(LNURL)).payOnWatchInput())
    }

    @Test
    fun `a payment request is not offered`() {
        assertNull(lightning().copy(isPaymentRequest = true).payOnWatchInput())
    }

    @Test
    fun `a subscription payment is not offered`() {
        assertNull(lightning().copy(isSubscriptionPayment = true).payOnWatchInput())
        assertNull(lightning().copy(isInitialSubscriptionPayment = true).payOnWatchInput())
    }

    @Test
    fun `a hardware wallet's send is not offered`() {
        assertNull(lightning().copy(hardwareWalletId = "trezor").payOnWatchInput())
    }

    @Test
    fun `a contact payment over a spark leg or a swap is not offered`() {
        val leg = ServiceRouteLeg(
            service = "spark",
            endpoint = ENDPOINT,
            delivered = paykitSats(SATS),
            debit = paykitSats(SATS),
            atomicity = "trusted",
            validUntilUnix = 0uL,
        )
        val route = PaykitRouteUi(persistentListOf(ENDPOINT), offersSparkLeg = true, serviceLeg = leg)

        assertNull(lightning().copy(paykitRoute = route).payOnWatchInput())
        assertNull(lightning().copy(paykitSwapRoute = PaykitSwapRouteUi(ENDPOINT)).payOnWatchInput())
        assertEquals(INVOICE, lightning().copy(paykitRoute = route.copy(serviceLeg = null)).payOnWatchInput())
    }
}
