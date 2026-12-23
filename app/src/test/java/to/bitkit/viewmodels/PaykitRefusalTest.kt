package to.bitkit.viewmodels

import org.junit.Test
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
}
