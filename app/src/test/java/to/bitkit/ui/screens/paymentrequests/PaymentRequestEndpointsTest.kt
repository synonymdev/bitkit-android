package to.bitkit.ui.screens.paymentrequests

import com.synonym.paykit.Amount
import com.synonym.paykit.ListEndpoint
import com.synonym.paykit.RequestId
import kotlinx.coroutines.test.runTest
import org.junit.Test
import to.bitkit.R
import to.bitkit.services.paykit.PaykitBitcoin
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitPaymentConfirmation
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

class PaymentRequestEndpointsTest {
    companion object {
        private const val ADDRESS = "bcrt1qw508d6qejxtdg4y5r3zarvary0c5xw7kygt080"
        private const val INVOICE = "lnbcrt1invoice"
    }

    @Test
    fun `a request offers an invoice for its sats and lifetime plus the receive address`() = runTest {
        var invoiceArgs: Triple<ULong, String, UInt>? = null

        val endpoints = PaymentRequestEndpoints.build(
            sats = 25_000uL,
            note = "Dinner",
            lifetime = 1.hours,
            rails = PaymentRequestRail.entries,
            invoice = { sats, description, expiry ->
                INVOICE.also { invoiceArgs = Triple(sats, description, expiry) }
            },
            address = { ADDRESS },
        )

        assertEquals(Triple(25_000uL, "Dinner", 3_600u), invoiceArgs)
        assertEquals(
            listOfNotNull(
                ListEndpoint(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE),
                PaykitBitcoin.onchainIdentifier(ADDRESS)?.let { ListEndpoint(it, ADDRESS) },
            ),
            endpoints,
        )
    }

    @Test
    fun `a short-lived request still gets a one-minute invoice without an oversized note`() = runTest {
        var invoiceArgs: Pair<String, UInt>? = null

        PaymentRequestEndpoints.build(
            sats = 1_000uL,
            note = "x".repeat(PaymentRequestEndpoints.MAX_INVOICE_DESCRIPTION_BYTES + 1),
            lifetime = 5.seconds,
            rails = listOf(PaymentRequestRail.Spending),
            invoice = { _, description, expiry -> INVOICE.also { invoiceArgs = description to expiry } },
            address = { error("not asked") },
        )

        assertEquals("" to 60u, invoiceArgs)
    }

    @Test
    fun `savings is offered only from the dust limit up`() {
        assertEquals(listOf(PaymentRequestRail.Spending), PaymentRequestEndpoints.available(545uL, true))
        assertEquals(listOf(PaymentRequestRail.Savings), PaymentRequestEndpoints.available(546uL, false))
    }

    @Test
    fun `the confirmation text names the doubt in the iOS order`() {
        assertEquals(
            R.string.wallet__payment_request_still_pending,
            PaymentRequestDisplay.confirmationRes(PaykitPaymentConfirmation.Reason.MayBePaid(1, 1, 1)),
        )
        assertEquals(
            R.string.wallet__payment_request_other_wallet_failed,
            PaymentRequestDisplay.confirmationRes(PaykitPaymentConfirmation.Reason.MayBePaid(1, 0, 0)),
        )
        assertEquals(
            R.string.wallet__payment_request_may_be_paid,
            PaymentRequestDisplay.confirmationRes(PaykitPaymentConfirmation.Reason.MayBePaid(0, 0, 1)),
        )
        assertEquals(
            R.string.wallet__payment_request_blocked,
            PaymentRequestDisplay.confirmationRes(PaykitPaymentConfirmation.Reason.Blocked),
        )
    }

    @Test
    fun `the presenter skips requests already shown and ones that may be paid`() {
        fun request(byte: Byte, status: PaykitIncomingRequest.Status) = PaykitIncomingRequest(
            id = RequestId(ByteArray(32), ByteArray(32) { byte }),
            payee = "pubky",
            amount = Amount("btc", "0.0001"),
            note = "",
            expiresAtMs = null,
            status = status,
            manualOnly = false,
        )
        val shown = request(1, PaykitIncomingRequest.Status.PAYABLE)
        val mayBePaid = request(2, PaykitIncomingRequest.Status.MAY_BE_PAID)
        val next = request(3, PaykitIncomingRequest.Status.PAYABLE)

        assertEquals(next, PaymentRequestPresenter.next(listOf(shown, mayBePaid, next), setOf(shown.key)))
        assertNull(PaymentRequestPresenter.next(listOf(shown, mayBePaid), setOf(shown.key)))
    }
}
