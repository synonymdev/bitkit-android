package to.bitkit.services.paykit

import com.synonym.paykit.Amount
import com.synonym.paykit.RequestId
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

class PaykitWakeTest {
    private fun request(hash: Byte, status: PaykitIncomingRequest.Status = PaykitIncomingRequest.Status.PAYABLE) =
        PaykitIncomingRequest(
            id = RequestId(ByteArray(32), ByteArray(32) { hash }),
            payee = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg",
            amount = Amount("btc", "0.00025"),
            note = "Dinner",
            expiresAtMs = null,
            status = status,
            manualOnly = false,
        )

    @Test
    fun `a wake notifies only payable requests neither shown nor notified`() {
        val new = request(1)
        val shown = request(2)
        val notified = request(3)
        val paid = request(4, PaykitIncomingRequest.Status.PAID)

        val fresh = PaykitRequestCheck.fresh(
            incoming = listOf(new, shown, notified, paid),
            shown = setOf(shown.key),
            notified = setOf(notified.key),
        )

        assertEquals(listOf(new), fresh)
    }

    @Test
    fun `only the relay's wake message routes to the request check`() {
        assertTrue(isPaykitRelayWake(mapOf("type" to "wake", "v" to "1")))
        assertFalse(isPaykitRelayWake(mapOf("type" to "wake", "v" to "2")))
        assertFalse(isPaykitRelayWake(mapOf("ciphertext" to "abc")))
    }

    @Test
    fun `an unavailable relay is asked again after its wait, capped at an hour`() {
        assertEquals(PaykitPushRegistration.RELAY_RETRY_DEFAULT, PaykitPushRegistration.relayRetryDelay(null))
        assertEquals(5.seconds, PaykitPushRegistration.relayRetryDelay(5_000uL))
        assertEquals(1.hours, PaykitPushRegistration.relayRetryDelay(5_000_000uL))
    }

    @Test
    fun `a request's notification id is stable and clear of the app's fixed ids`() {
        val key = request(1).key
        assertEquals(requestNotificationId(key), requestNotificationId(key))
        assertTrue(requestNotificationId(key) >= 1 shl 30)
    }
}
