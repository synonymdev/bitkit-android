package to.bitkit.viewmodels

import org.junit.Test
import to.bitkit.R
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PaykitRefusalTest {
    @Test
    fun `a payment paykit can't make yet waits instead of ending as refused`() {
        val codes = listOf("waiting_for_list", "client_not_now", "value_awaits_key")
        for (code in codes) {
            for (isRequest in listOf(true, false)) {
                assertEquals(PaykitRefusal.WAITING, PaykitRefusal.of(code, isRequest), code)
            }
        }
    }

    @Test
    fun `a payment refused as the device clock is behind says so and can be swiped again`() {
        for (isRequest in listOf(true, false)) {
            val refusal = PaykitRefusal.of("waiting_for_list_clock_behind", isRequest)

            assertEquals(R.string.wallet__contact_pay_clock_behind, refusal.description(isRequest))
            assertTrue(refusal.keepsReview)
            assertFalse(refusal.endsUsdtReview(isRequest))
        }
    }

    @Test
    fun `a payment that may be under way already never reads as not sent`() {
        val codes =
            listOf("may_be_paid", "may_be_paid_reconcile", "payment_in_progress", "being_handled_by_other_wallet")
        for (code in codes) {
            for (isRequest in listOf(true, false)) {
                val refusal = PaykitRefusal.of(code, isRequest)

                assertEquals(R.string.wallet__payment_request_needs_check, refusal.description(isRequest), code)
            }
        }
    }

    @Test
    fun `a payment the app stopped waiting for says that nothing was sent and can be swiped again`() {
        for (code in listOf("wait_ended", "transport_no_answer")) {
            for (isRequest in listOf(true, false)) {
                val refusal = PaykitRefusal.of(code, isRequest)

                assertEquals(R.string.wallet__payment_request_identity_unconfirmed, refusal.description(isRequest))
                assertTrue(refusal.keepsReview)
                assertFalse(refusal.endsUsdtReview(isRequest))
            }
        }
    }

    @Test
    fun `a contact's payment refused for the one before it says that one is pending`() {
        val refusal = PaykitRefusal.of("earlier_payment_unanswered", isRequest = false)

        assertEquals(R.string.slashtags__error_pay_title, refusal.title(isRequest = false))
        assertEquals(R.string.usdt__error_pending, refusal.description(isRequest = false))
        assertTrue(refusal.keepsReview)
        assertTrue(refusal.endsUsdtReview(isRequest = false), "The review itself says or asks what holds it back")
    }

    @Test
    fun `a payment refused as another phone goes on with the wallet reads as the card that says so`() {
        for (isRequest in listOf(true, false)) {
            val refusal = PaykitRefusal.of("paused", isRequest)

            assertEquals(R.string.subscriptions__phone_paused_title, refusal.title(isRequest))
            assertEquals(R.string.subscriptions__phone_paused_description, refusal.description(isRequest))
        }
    }

    @Test
    fun `an open request with nowhere to pay it can't be paid right now, and only one that ended is gone`() {
        for (code in listOf("no_destination", "unsupported_endpoint")) {
            val refusal = PaykitRefusal.of(code)

            assertEquals(R.string.wallet__payment_request_refused, refusal.description(isRequest = true), code)
        }
        val ended = mapOf(
            "deadline_passed" to R.string.wallet__payment_request_expired,
            "cancelled" to R.string.wallet__payment_request_unavailable,
            "rejected" to R.string.wallet__payment_request_unavailable,
            "not_found" to R.string.wallet__payment_request_unavailable,
            "already_paid" to R.string.subscriptions__allowance_request_already_paid,
        )
        for ((code, description) in ended) {
            assertEquals(description, PaykitRefusal.of(code).description(isRequest = true), code)
        }
    }

    @Test
    fun `a request whose invoice was sent as an ordinary code says what became of that`() {
        val paid = PaykitRefusal.of("invoice_paid")
        val pending = PaykitRefusal.of("invoice_pending")

        assertEquals(R.string.wallet__payment_request, paid.title(isRequest = true))
        assertEquals(R.string.wallet__send_quickpay__already_paid, paid.description(isRequest = true))
        assertEquals(R.string.hardware__send_payment_pending_title, pending.title(isRequest = true))
        assertEquals(R.string.hardware__send_payment_pending_text, pending.description(isRequest = true))
        assertFalse(paid.keepsReview || pending.keepsReview)
    }

    @Test
    fun `a request paid otherwise than its record says can't be paid right now`() {
        val refusal = PaykitRefusal.of("divergent")

        assertEquals(R.string.wallet__payment_request_refused, refusal.description(isRequest = true))
    }

    @Test
    fun `a request paid meanwhile says that it is paid, and a contact paid without one names no request`() {
        val request = PaykitRefusal.of("already_paid")
        val contact = PaykitRefusal.of("already_paid", isRequest = false)

        assertEquals(R.string.subscriptions__allowance_request_already_paid, request.description(isRequest = true))
        assertEquals(R.string.wallet__contact_pay_refused, contact.description(isRequest = false))
    }
}
