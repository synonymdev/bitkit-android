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
