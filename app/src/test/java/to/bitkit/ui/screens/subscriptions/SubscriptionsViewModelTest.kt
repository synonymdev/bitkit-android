package to.bitkit.ui.screens.subscriptions

import app.cash.turbine.test
import com.synonym.paykit.BillingPeriod
import com.synonym.paykit.RequestId
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.repositories.PubkyRepo
import to.bitkit.services.paykit.PaykitBitcoin
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitPaymentChecks
import to.bitkit.services.paykit.PaykitSentRequest
import to.bitkit.services.paykit.PaykitV01SubscriptionsNotice
import to.bitkit.services.paykit.PaykitWalletAllowances
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.services.paykit.SubscriptionFrequency
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SubscriptionsViewModelTest : BaseUnitTest() {
    private val requestChanges = MutableSharedFlow<Unit>()
    private val requests = mock<PaykitWalletRequests> { on { changes } doReturn requestChanges }
    private val allowances = mock<PaykitWalletAllowances> { on { updates } doReturn MutableSharedFlow() }
    private val checks = mock<PaykitPaymentChecks> { on { all() } doReturn emptyList() }
    private val v01Notice = mock<PaykitV01SubscriptionsNotice> { on { shouldShow() } doReturn true }
    private val pubkyRepo = mock<PubkyRepo> {
        on { contacts } doReturn MutableStateFlow(emptyList())
        on { signIn } doReturn MutableStateFlow(null)
        on { backupStateVersion } doReturn MutableStateFlow(0L)
        on { identityRefreshVersion } doReturn MutableStateFlow(0L)
    }

    private fun incoming(id: Byte, status: PaykitIncomingRequest.Status, isSubscribed: Boolean) =
        PaykitIncomingRequest(
            id = RequestId(ByteArray(32) { 1 }, ByteArray(32) { id }),
            payee = "payee",
            amount = PaykitBitcoin.amount(1_000uL),
            note = "",
            expiresAtMs = null,
            status = status,
            manualOnly = false,
            recurrence = SubscriptionFrequency.MONTHLY.recurrence(0L),
            period = BillingPeriod(0uL, 10uL),
            isSubscribed = isSubscribed,
        )

    private val running = incoming(1, PaykitIncomingRequest.Status.PAYABLE, isSubscribed = true)
    private val proposal = incoming(2, PaykitIncomingRequest.Status.PAYABLE, isSubscribed = false)
    private val sentSubscription = PaykitSentRequest(
        id = "sent",
        payer = "payer",
        sats = 1_000uL,
        note = "",
        createdAtMs = 0L,
        frequency = SubscriptionFrequency.MONTHLY,
    )
    private val sentOnce = sentSubscription.copy(id = "once", frequency = null)

    private suspend fun createSut(isRing: Boolean = false): SubscriptionsViewModel {
        whenever(pubkyRepo.isRingAdoptedIdentity()).thenReturn(isRing)
        return SubscriptionsViewModel(
            bgDispatcher = testDispatcher,
            requests = requests,
            allowances = allowances,
            checks = checks,
            v01Notice = v01Notice,
            pubkyRepo = pubkyRepo,
        )
    }

    private suspend fun stubLoaded() {
        whenever(requests.recurringRequests()).thenReturn(listOf(running, proposal))
        whenever(requests.sentRequests()).thenReturn(listOf(sentSubscription, sentOnce))
        whenever(allowances.allowances()).thenReturn(emptyList())
    }

    @Test
    fun `loads subscriptions and leaves one-time requests out`() = test {
        stubLoaded()
        val sut = createSut()
        advanceUntilIdle()

        val state = sut.uiState.value
        assertEquals(listOf(sentSubscription), state.proposed)
        assertEquals(listOf(running), state.active)
        assertEquals(listOf(proposal), state.proposals)
        assertTrue(state.ended.isEmpty())
        assertTrue(state.showsV01Notice)
        assertTrue(state.hasLoaded)
    }

    @Test
    fun `only an identity with a Paykit wallet is offered to create subscriptions and Allowances`() = test {
        stubLoaded()

        val own = createSut()
        advanceUntilIdle()
        assertTrue(own.uiState.value.isIdentityChecked)
        assertFalse(own.uiState.value.isUnavailable)

        val ring = createSut(isRing = true)
        advanceUntilIdle()
        assertTrue(ring.uiState.value.isIdentityChecked)
        assertTrue(ring.uiState.value.isUnavailable)
    }

    @Test
    fun `a closed wallet shows nothing of the identity before`() = test {
        stubLoaded()
        val sut = createSut()
        advanceUntilIdle()

        whenever(requests.recurringRequests()).thenAnswer { throw PaykitWalletClosedError() }
        requestChanges.emit(Unit)
        advanceUntilIdle()

        assertTrue(sut.uiState.value.paying.isEmpty())
        assertTrue(sut.uiState.value.proposed.isEmpty())
    }

    @Test
    fun `cancelling a subscription it pays declines it and closes its sheet`() = test {
        stubLoaded()
        val sut = createSut()
        advanceUntilIdle()

        sut.cancelled.test {
            sut.cancel(running)
            assertEquals(running.key, awaitItem())
        }

        verify(requests).decline(running.id)
        assertFalse(running.key in sut.uiState.value.busyKeys)
    }

    @Test
    fun `cancelling a proposed subscription withdraws it`() = test {
        stubLoaded()
        val sut = createSut()
        advanceUntilIdle()

        sut.cancelled.test {
            sut.cancel(sentSubscription)
            assertEquals(sentSubscription.id, awaitItem())
        }

        verify(requests).cancelSentRequest(sentSubscription.id)
    }

    @Test
    fun `a failed cancel frees the swipe without closing`() = test {
        stubLoaded()
        whenever(requests.cancelSentRequest(sentSubscription.id)).thenAnswer { throw PaykitWalletClosedError() }
        val sut = createSut()
        advanceUntilIdle()

        sut.cancelled.test {
            sut.cancel(sentSubscription)
            advanceUntilIdle()
            expectNoEvents()
        }

        assertTrue(sut.uiState.value.busyKeys.isEmpty())
    }

    @Test
    fun `dismissing the v0_1 notice hides it for good`() = test {
        stubLoaded()
        val sut = createSut()
        advanceUntilIdle()

        sut.dismissV01Notice()
        advanceUntilIdle()

        assertFalse(sut.uiState.value.showsV01Notice)
        verify(v01Notice).dismiss()
    }
}
