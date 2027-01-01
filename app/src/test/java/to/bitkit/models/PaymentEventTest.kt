package to.bitkit.models

import org.junit.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse

class PaymentEventTest {
    @Test
    fun `payment events log their type and their fields`() {
        val sent = PaymentEvent.Successful("id", "hash", null, 5uL).toLogText()
        val failed = PaymentEvent.Failed("id", "hash", PaymentFailureReason.ROUTE_NOT_FOUND).toLogText()

        assertContains(sent, "PaymentSuccessful")
        assertContains(sent, "feePaidMsat")
        assertContains(failed, "PaymentFailed")
        assertContains(failed, "ROUTE_NOT_FOUND")
        assertFalse("PaymentSuccessful" in failed)
    }
}
