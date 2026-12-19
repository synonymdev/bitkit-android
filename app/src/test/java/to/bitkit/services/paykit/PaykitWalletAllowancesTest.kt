package to.bitkit.services.paykit

import com.synonym.paykit.AllowanceRole
import com.synonym.paykit.AllowanceStatus
import com.synonym.paykit.AllowanceView
import com.synonym.paykit.DispatchAlarm
import com.synonym.paykit.LimitPeriod
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.PeriodLimit
import com.synonym.paykit.PeriodView
import com.synonym.paykit.RecurringRequest
import com.synonym.paykit.RecurringRequestStatus
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletFailure
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.models.PaykitPaymentStateBackup
import to.bitkit.ui.screens.subscriptions.AllowanceSheetViewModel
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PaykitWalletAllowancesTest {
    companion object {
        private val RECORD = ByteArray(8) { 3 }
    }

    private val wallet = mock<NativeWallet>()
    private var alarmsShown = 0
    private val sut = PaykitWalletAllowances(
        wallet = { wallet },
        ioDispatcher = Dispatchers.Unconfined,
        alarmText = {
            alarmsShown++
            "title" to "description"
        },
    )

    @Test
    fun `a ledger alarm shows once after receives, again at an open or alarm event, and anew once cleared`() = runTest {
        val alarm = DispatchAlarm.Rollback("fork")
        whenever(wallet.ledgerAlarm()).thenReturn(alarm)

        sut.showLedgerAlarm(wallet)
        sut.showLedgerAlarm(wallet)
        assertEquals(1, alarmsShown)

        sut.showLedgerAlarm(wallet, isOpen = true)
        assertEquals(2, alarmsShown)

        whenever(wallet.ledgerAlarm()).thenReturn(null)
        sut.showLedgerAlarm(wallet)
        whenever(wallet.ledgerAlarm()).thenReturn(alarm)
        sut.showLedgerAlarm(wallet)
        assertEquals(3, alarmsShown)
    }

    @Test
    fun `Bitkit's own terms read back as their limits`() {
        val limits = PaykitWalletAllowances.bitkitLimits(PaykitWalletAllowances.terms(1_000uL, 50_000uL))

        assertEquals(PaykitAllowance.Limits(perPaymentSats = 1_000uL, monthlySats = 50_000uL), limits)
    }

    @Test
    fun `terms Bitkit can't show are read as none`() {
        val terms = PaykitWalletAllowances.terms(1_000uL, 50_000uL)
        val limit = terms.periodLimits.single()
        val anchor = PaykitWalletAllowances.MONTH_ANCHOR

        listOf(
            terms.copy(asset = PaykitUsdtProfile.ASSET),
            terms.copy(lifetimeAmountLimit = PaykitBitcoin.amount(1uL)),
            terms.copy(perPaymentAmount = null),
            terms.copy(periodLimits = listOf(limit, limit)),
            terms.copy(periodLimits = listOf(limit.copy(paymentCountLimit = 2uL))),
            terms.copy(periodLimits = listOf(limit.copy(period = LimitPeriod.Anchored(2uL, "month", anchor)))),
            terms.copy(periodLimits = listOf(limit.copy(period = LimitPeriod.Anchored(1uL, "week", anchor)))),
            terms.copy(periodLimits = listOf(PeriodLimit(null, null, limit.period))),
            terms.copy(periodLimits = listOf(limit.copy(period = LimitPeriod.Anchored(1uL, "month", "2025-01-15")))),
            terms.copy(perPaymentAmount = terms.perPaymentAmount?.copy(minimum = PaykitBitcoin.amount(1uL))),
            terms.copy(activeFrom = anchor),
            terms.copy(expiresAt = anchor),
            terms.copy(allowedPaymentEndpointIdentifiers = listOf(PaykitBitcoin.LIGHTNING_BOLT11)),
        ).forEach { assertNull(PaykitWalletAllowances.bitkitLimits(it), "$it") }
    }

    @Test
    fun `a per-payment limit above the month is refused`() {
        assertFailsWith<IllegalArgumentException> { PaykitWalletAllowances.terms(2uL, 1uL) }
        assertEquals(10, AllowanceSheetViewModel.clampPerPayment(50, 10))
        assertEquals(5, AllowanceSheetViewModel.clampPerPayment(5, 500))
    }

    @Test
    fun `terms Bitkit can't show are never accepted`() = runTest {
        val allowance = allowance(AllowanceStatus.PROPOSED).copy(terms = null)

        assertFailsWith<PaykitAllowanceError.UnsupportedTerms> {
            sut.accept(checkNotNull(PaykitAllowance.from(allowance)))
        }
    }

    @Test
    fun `an executor under terms Bitkit can't show is never confirmed`() = runTest {
        val allowance = allowance(AllowanceStatus.ACCEPTED).copy(terms = null)

        assertFailsWith<PaykitAllowanceError.UnsupportedTerms> {
            sut.confirmExecutor(checkNotNull(PaykitAllowance.from(allowance)))
        }
        verify(wallet, never()).confirmAllowanceExecutor(any(), any())
    }

    @Test
    fun `a freshly accepted allowance resumes its executor until its consent is held`() = runTest {
        whenever(wallet.allowances()).thenReturn(listOf(allowance(AllowanceStatus.ACCEPTED)))
        sut.afterReceive(wallet)
        verify(wallet, times(1)).resumeAllowanceExecutor(RECORD)

        whenever(wallet.allowances()).thenReturn(listOf(allowance(AllowanceStatus.ACCEPTED, consented = true)))
        sut.afterReceive(wallet)
        verify(wallet, times(1)).resumeAllowanceExecutor(RECORD)
    }

    @Test
    fun `an executor waiting for the user's confirmation isn't resumed`() = runTest {
        whenever(wallet.allowances()).thenReturn(listOf(allowance(AllowanceStatus.ACCEPTED, needsConfirmation = true)))

        sut.afterReceive(wallet)

        verify(wallet, never()).resumeAllowanceExecutor(any())
    }

    @Test
    fun `an executor resumed on a quiet receive counts as a change to back up`() = runTest {
        whenever(wallet.allowances()).thenReturn(listOf(allowance(AllowanceStatus.ACCEPTED)))
        val changes = async(start = CoroutineStart.UNDISPATCHED) { sut.changes.first() }

        sut.afterReceive(wallet)

        verify(wallet).resumeAllowanceExecutor(RECORD)
        assertEquals(Unit, withTimeout(1_000) { changes.await() })
    }

    @Test
    fun `an executor that isn't resumed is left until a reset`() = runTest {
        val notResumed = WalletException.Permanent(
            mock<WalletFailure> { on { code() } doReturn "allowance_not_resumed" },
        )
        whenever(wallet.allowances()).thenReturn(listOf(allowance(AllowanceStatus.ACCEPTED)))
        whenever(wallet.resumeAllowanceExecutor(any())).thenThrow(notResumed)

        sut.afterReceive(wallet)
        sut.afterReceive(wallet)
        verify(wallet, times(1)).resumeAllowanceExecutor(RECORD)

        sut.reset()
        sut.afterReceive(wallet)
        verify(wallet, times(2)).resumeAllowanceExecutor(RECORD)
    }

    @Test
    fun `an executor that needs confirming can still be ended`() {
        val view = allowance(AllowanceStatus.ACCEPTED, needsConfirmation = true)
        val allowance = checkNotNull(PaykitAllowance.from(view))

        assertTrue(allowance.needsConfirmation)
        assertTrue(allowance.canEnd)
    }

    @Test
    fun `subscribed covers every running status, and held ones only with a period record`() {
        val period = mock<PeriodView>()
        listOf(
            RecurringRequestStatus.SUBSCRIBED,
            RecurringRequestStatus.BEING_PAID_HERE,
            RecurringRequestStatus.BEING_HANDLED_BY_OTHER_WALLET,
            RecurringRequestStatus.MAY_BE_PAID,
            RecurringRequestStatus.PAID,
        ).forEach { assertTrue(PaykitIncomingRequest.isSubscribed(recurring(it, emptyList())), "$it") }
        listOf(RecurringRequestStatus.HELD, RecurringRequestStatus.BLOCKED, RecurringRequestStatus.DIVERGENT).forEach {
            assertFalse(PaykitIncomingRequest.isSubscribed(recurring(it, emptyList())), "$it")
            assertTrue(PaykitIncomingRequest.isSubscribed(recurring(it, listOf(period))), "$it")
        }
        assertFalse(PaykitIncomingRequest.isSubscribed(recurring(RecurringRequestStatus.OPEN, emptyList())))
    }

    @Test
    fun `the v0 1 notice needs a subscription or an identity's allowance group`() {
        val group = JsonObject(mapOf("groups" to JsonArray(listOf(JsonPrimitive("g")))))
        val empty = JsonObject(mapOf("groups" to JsonArray(emptyList())))

        assertFalse(PaykitV01SubscriptionsNotice.hadSubscriptionsOrAllowances(null))
        assertFalse(PaykitV01SubscriptionsNotice.hadSubscriptionsOrAllowances(PaykitPaymentStateBackup()))
        assertFalse(
            PaykitV01SubscriptionsNotice.hadSubscriptionsOrAllowances(
                PaykitPaymentStateBackup(allowances = JsonObject(mapOf("id" to empty))),
            ),
        )
        assertTrue(
            PaykitV01SubscriptionsNotice.hadSubscriptionsOrAllowances(
                PaykitPaymentStateBackup(allowances = JsonObject(mapOf("id" to group))),
            ),
        )
        assertTrue(
            PaykitV01SubscriptionsNotice.hadSubscriptionsOrAllowances(
                PaykitPaymentStateBackup(subscriptions = mapOf("s" to JsonPrimitive(1))),
            ),
        )
    }

    private fun recurring(status: RecurringRequestStatus, periods: List<PeriodView>) = mock<RecurringRequest> {
        on { this.status } doReturn status
        on { this.periods } doReturn periods
    }

    private fun allowance(
        status: AllowanceStatus,
        needsConfirmation: Boolean = false,
        consented: Boolean = false,
    ) = AllowanceView(
        record = RECORD,
        counterparty = ByteArray(32) { 1 },
        allowanceId = "id",
        role = AllowanceRole.ALLOWER,
        proposedHere = false,
        terms = PaykitWalletAllowances.terms(1_000uL, 50_000uL),
        status = status,
        executorAppId = null,
        consented = consented,
        confirmationNeeded = needsConfirmation,
        hold = mock(),
        blocked = null,
    )
}
