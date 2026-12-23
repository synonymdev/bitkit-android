package to.bitkit.viewmodels

import org.junit.Test
import to.bitkit.R
import kotlin.test.assertEquals

class PaykitRefusalTest {
    @Test
    fun `a payment paykit can't make yet waits instead of ending as refused`() {
        for (code in listOf("waiting_for_list", "client_not_now", "value_awaits_key")) {
            for (isRequest in listOf(true, false)) {
                assertEquals(PaykitRefusal.WAITING, PaykitRefusal.of(code, isRequest), code)
            }
        }
    }

    @Test
    fun `a payment refused as another phone goes on with the wallet reads as the card that says so`() {
        for (isRequest in listOf(true, false)) {
            val refusal = PaykitRefusal.of("paused", isRequest)

            assertEquals(R.string.subscriptions__phone_paused_title, refusal.title(isRequest))
            assertEquals(R.string.subscriptions__phone_paused_description, refusal.description(isRequest))
        }
    }
}
