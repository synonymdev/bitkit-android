package to.bitkit.ui.screens.paymentrequests

import com.synonym.paykit.Amount
import org.junit.Test
import to.bitkit.R
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAsset
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitSentRequest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PaymentRequestDisplayTest {
    @Test
    fun `an unaccepted sent request past its expiry shows as expired, and an accepted one never does`() {
        val request = PaykitSentRequest(
            id = "order",
            payer = "pubkyalice",
            sats = 1_000uL,
            note = "",
            createdAtMs = 0,
            expiresAtMs = 1_000,
            status = PaykitSentRequest.Status.REQUESTED,
        )

        assertFalse(PaymentRequestDisplay.isExpired(request, nowMs = 999))
        assertTrue(PaymentRequestDisplay.isActive(request, nowMs = 999))
        assertTrue(PaymentRequestDisplay.isExpired(request, nowMs = 1_000))
        assertFalse(PaymentRequestDisplay.isActive(request, nowMs = 1_000))
        assertEquals(R.string.wallet__payment_request_status_expired, PaymentRequestDisplay.statusRes(request, 1_000))
        assertEquals(PaykitSentRequest.Status.REQUESTED, request.status)

        val unloaded = request.copy(isRecordUnloaded = true)
        assertFalse(PaymentRequestDisplay.isExpired(unloaded, nowMs = 1_000), "It may have been paid")
        assertTrue(PaymentRequestDisplay.isActive(unloaded, nowMs = 1_000))
        assertEquals(R.string.wallet__payment_request_waiting, PaymentRequestDisplay.statusRes(unloaded, 1_000))

        val accepted = request.copy(status = PaykitSentRequest.Status.ACCEPTED)
        assertFalse(PaymentRequestDisplay.isExpired(accepted, nowMs = 5_000))
        assertEquals(
            R.string.wallet__payment_request_pending,
            PaymentRequestDisplay.statusRes(accepted, nowMs = 5_000),
        )
    }

    @Test
    fun `only a sent request without a record says that it failed to send`() {
        val failed = PaykitSentRequest(
            id = "order",
            payer = "pubkyalice",
            sats = 1_000uL,
            note = "",
            createdAtMs = 0,
            status = PaykitSentRequest.Status.FAILED,
        )

        assertEquals(R.string.settings__support__title_unsuccess, PaymentRequestDisplay.statusRes(failed))
        // Its delivery failed, but it may have reached the payer.
        assertEquals(
            R.string.wallet__payment_request_status_unavailable,
            PaymentRequestDisplay.statusRes(failed.copy(requestHash = "ab")),
        )
        assertEquals(
            R.string.wallet__payment_request_status_unavailable,
            PaymentRequestDisplay.statusRes(PaykitIncomingRequest.Status.UNAVAILABLE),
        )
    }

    @Test
    fun `an amount in dollars, bitcoin or usdt shows in its own currency, rounded up`() {
        assertEquals(PaykitAmount(PaykitAsset.USD, 1_235uL), Amount("usd", "12.341").toPaykitAmount())
        assertEquals(PaykitAmount(PaykitAsset.BTC, 25_000uL), Amount("btc", "0.00025").toPaykitAmount())
        assertEquals(PaykitAmount(PaykitAsset.USDT, 2_000_000uL), Amount("usdt", "2").toPaykitAmount())
        assertNull(Amount("usd", "a lot").toPaykitAmount())
    }
}
