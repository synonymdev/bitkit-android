package to.bitkit.ui.screens.subscriptions

import com.synonym.paykit.Amount
import com.synonym.paykit.BillingPeriod
import com.synonym.paykit.RequestId
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import org.junit.Test
import to.bitkit.ext.toHex
import to.bitkit.services.paykit.PaykitBitcoin
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitPaymentCheck
import to.bitkit.services.paykit.PaykitUsdtProfile
import to.bitkit.services.paykit.SubscriptionFrequency
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SubscriptionsUiStateTest {
    private val hash = ByteArray(32) { 2 }

    private fun request(frequency: SubscriptionFrequency = SubscriptionFrequency.MONTHLY, sats: ULong = 1_200uL) =
        PaykitIncomingRequest(
            id = RequestId(ByteArray(32) { 1 }, hash),
            payee = "payee",
            amount = PaykitBitcoin.amount(sats),
            note = "",
            expiresAtMs = null,
            status = PaykitIncomingRequest.Status.PAYABLE,
            manualOnly = false,
            recurrence = frequency.recurrence(0L),
            period = BillingPeriod(0uL, 10uL),
            isSubscribed = true,
        )

    @Test
    fun `a due period with an open payment check is not payable`() {
        val request = request()

        assertTrue(SubscriptionsUiState(paying = persistentListOf(request)).canPay(request))
        assertFalse(SubscriptionsUiState(checkedHashes = persistentSetOf(hash.toHex())).canPay(request))
        assertFalse(SubscriptionsUiState().canPay(request.copy(period = null)))
    }

    @Test
    fun `an earlier period's open payment check leaves the next period payable`() {
        val earlier = PaykitPaymentCheck(attemptId = "a", requestHash = hash.toHex(), periodStartsAt = 0L)
        val keys = persistentSetOf(checkNotNull(earlier.key))
        val next = request().copy(period = BillingPeriod(10uL, 20uL))

        assertFalse(SubscriptionsUiState(checkedHashes = keys).canPay(request()))
        assertTrue(SubscriptionsUiState(checkedHashes = keys).canPay(next))
        assertTrue(SubscriptionsUiState(checkedHashes = keys).needsCheck(next.copy(period = null)))
    }

    @Test
    fun `a held or blocked proposal can be paid on the user's yes, or declined`() {
        listOf(PaykitIncomingRequest.Status.HELD, PaykitIncomingRequest.Status.BLOCKED).forEach {
            val proposal = request().copy(status = it, isSubscribed = false)
            val state = SubscriptionsUiState(paying = persistentListOf(proposal))

            assertTrue(state.canPay(proposal))
            assertEquals(listOf(proposal), state.proposals)
        }
    }

    @Test
    fun `the monthly cost adds each running subscription's month`() {
        val state = SubscriptionsUiState(
            paying = persistentListOf(
                request(SubscriptionFrequency.MONTHLY, 1_200uL),
                request(SubscriptionFrequency.YEARLY, 1_200uL),
                request(SubscriptionFrequency.DAILY, 10uL),
            ),
        )

        assertEquals(1_200uL + 100uL + 300uL, state.monthlyCostSats)
        val usdt = request().copy(amount = Amount(PaykitUsdtProfile.ASSET, "1"))
        assertNull(SubscriptionsUiState(paying = persistentListOf(usdt)).monthlyCostSats)
    }
}
