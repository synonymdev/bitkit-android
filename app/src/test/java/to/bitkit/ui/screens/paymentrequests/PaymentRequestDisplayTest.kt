package to.bitkit.ui.screens.paymentrequests

import org.junit.Test
import to.bitkit.R
import to.bitkit.services.paykit.PaykitSentRequest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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

        val accepted = request.copy(status = PaykitSentRequest.Status.ACCEPTED)
        assertFalse(PaymentRequestDisplay.isExpired(accepted, nowMs = 5_000))
        assertEquals(
            R.string.wallet__payment_request_status_accepted,
            PaymentRequestDisplay.statusRes(accepted, nowMs = 5_000),
        )
    }
}
