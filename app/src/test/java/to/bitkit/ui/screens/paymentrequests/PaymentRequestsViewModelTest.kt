package to.bitkit.ui.screens.paymentrequests

import com.synonym.paykit.Amount
import com.synonym.paykit.BillingPeriod
import com.synonym.paykit.RequestId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.repositories.PubkyRepo
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitPaymentCheck
import to.bitkit.services.paykit.PaykitPaymentChecks
import to.bitkit.services.paykit.PaykitSentRequest
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.services.paykit.SubscriptionFrequency
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PaymentRequestsViewModelTest : BaseUnitTest(StandardTestDispatcher()) {
    private companion object {
        val SENT = PaykitSentRequest("id", "pubkypayer", 1uL, "", 0L)
    }

    private val requests = mock<PaykitWalletRequests>()
    private val checks = mock<PaykitPaymentChecks>()
    private val backupStateVersion = MutableStateFlow(0L)
    private val pubkyRepo = mock<PubkyRepo> {
        on { signIn } doReturn MutableStateFlow(null)
        on { backupStateVersion } doReturn backupStateVersion
        on { identityRefreshVersion } doReturn MutableStateFlow(0L)
    }

    @Test
    fun `changes during the first load fold into one more load, which shows what it read`() = test {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        whenever(requests.changes).thenReturn(changes)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(pubkyRepo.isRingAdoptedIdentity()).thenReturn(false)
        whenever(requests.recurringRequests()).thenReturn(emptyList())
        whenever(checks.all()).thenReturn(emptyList())
        val firstRead = CompletableDeferred<Unit>()
        var reads = 0
        whenever(requests.sentRequests()).doSuspendableAnswer {
            if (++reads == 1) firstRead.await()
            if (reads == 1) emptyList() else listOf(SENT)
        }
        whenever(requests.incomingRequests()).thenReturn(emptyList())
        val sut = PaymentRequestsViewModel(testDispatcher, requests, checks, pubkyRepo)
        runCurrent()

        repeat(3) {
            changes.emit(Unit)
            runCurrent()
        }
        firstRead.complete(Unit)
        advanceUntilIdle()

        assertEquals(2, reads)
        assertEquals(listOf(SENT), sut.uiState.value.sent)
    }

    @Test
    fun `a load after a cancel shows what it read, never the load still under way`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(pubkyRepo.isRingAdoptedIdentity()).thenReturn(false)
        whenever(requests.recurringRequests()).thenReturn(emptyList())
        whenever(checks.all()).thenReturn(emptyList())
        whenever(requests.incomingRequests()).thenReturn(emptyList())
        val firstRead = CompletableDeferred<Unit>()
        var reads = 0
        whenever(requests.sentRequests()).doSuspendableAnswer {
            if (++reads == 1) {
                firstRead.await()
                listOf(SENT)
            } else {
                emptyList()
            }
        }
        val sut = PaymentRequestsViewModel(testDispatcher, requests, checks, pubkyRepo)
        runCurrent()

        sut.cancel(SENT)
        runCurrent()
        firstRead.complete(Unit)
        advanceUntilIdle()

        assertEquals(2, reads)
        assertTrue(sut.uiState.value.sent.isEmpty())
    }

    @Test
    fun `a wallet closed by a sign-out or switch clears the requests and checks shown`() = test {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        whenever(requests.changes).thenReturn(changes)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(pubkyRepo.isRingAdoptedIdentity()).thenReturn(false)
        whenever(requests.recurringRequests()).thenReturn(emptyList())
        whenever(checks.all()).thenReturn(listOf(PaykitPaymentCheck(attemptId = "a", requestHash = "ab")))
        var isClosed = false
        whenever(requests.sentRequests()).thenReturn(listOf(SENT))
        whenever(requests.incomingRequests()).doSuspendableAnswer {
            if (isClosed) throw PaykitWalletClosedError()
            emptyList()
        }
        val sut = PaymentRequestsViewModel(testDispatcher, requests, checks, pubkyRepo)
        advanceUntilIdle()
        assertEquals(listOf(SENT), sut.uiState.value.sent)
        assertEquals(setOf("ab"), sut.uiState.value.checkedHashes)

        isClosed = true
        changes.emit(Unit)
        advanceUntilIdle()

        assertTrue(sut.uiState.value.incoming.isEmpty())
        assertTrue(sut.uiState.value.sent.isEmpty())
        assertTrue(sut.uiState.value.checkedHashes.isEmpty())
    }

    @Test
    fun `a profile linked from pubky ring is offered no payments or requests`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.recurringRequests()).thenReturn(emptyList())
        whenever(checks.all()).thenReturn(emptyList())
        whenever(requests.sentRequests()).thenReturn(emptyList())
        whenever(requests.incomingRequests()).thenReturn(emptyList())

        whenever(pubkyRepo.isRingAdoptedIdentity()).thenReturn(false)
        val other = PaymentRequestsViewModel(testDispatcher, requests, checks, pubkyRepo)
        advanceUntilIdle()
        assertFalse(other.uiState.value.isUnavailable)

        whenever(pubkyRepo.isRingAdoptedIdentity()).thenReturn(true)
        val ring = PaymentRequestsViewModel(testDispatcher, requests, checks, pubkyRepo)
        advanceUntilIdle()
        assertTrue(ring.uiState.value.isUnavailable)
        assertTrue(ring.uiState.value.isIdentityChecked)
    }

    @Test
    fun `no payment or request is offered until the identity is checked`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.recurringRequests()).thenReturn(emptyList())
        whenever(checks.all()).thenReturn(emptyList())
        whenever(requests.sentRequests()).thenReturn(emptyList())
        whenever(requests.incomingRequests()).thenReturn(emptyList())
        whenever(pubkyRepo.isRingAdoptedIdentity()).thenReturn(true)
        val initialized = CompletableDeferred<Unit>()
        whenever(pubkyRepo.awaitInitialization()).doSuspendableAnswer { initialized.await() }

        val sut = PaymentRequestsViewModel(testDispatcher, requests, checks, pubkyRepo)
        advanceUntilIdle()
        assertFalse(sut.uiState.value.isIdentityChecked)
        assertFalse(sut.uiState.value.isUnavailable)

        initialized.complete(Unit)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isIdentityChecked)
        assertTrue(sut.uiState.value.isUnavailable)
    }

    @Test
    fun `a sign-out that ends a ring identity offers payments again`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.recurringRequests()).thenReturn(emptyList())
        whenever(checks.all()).thenReturn(emptyList())
        whenever(requests.sentRequests()).thenReturn(emptyList())
        whenever(requests.incomingRequests()).thenReturn(emptyList())
        whenever(pubkyRepo.isRingAdoptedIdentity()).thenReturn(true)

        val sut = PaymentRequestsViewModel(testDispatcher, requests, checks, pubkyRepo)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isUnavailable)

        // The teardown deleted the Ring keys and bumped the backup state.
        whenever(pubkyRepo.isRingAdoptedIdentity()).thenReturn(false)
        backupStateVersion.value = 1L
        advanceUntilIdle()
        assertFalse(sut.uiState.value.isUnavailable)
    }

    @Test
    fun `loads due subscription periods beside requests, and sent subscriptions only under subscriptions`() = test {
        val oneTime = incoming(id = 1)
        val due = incoming(id = 2, period = mock<BillingPeriod>())
        val sentSubscription = SENT.copy(id = "monthly", frequency = SubscriptionFrequency.entries.first())
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(pubkyRepo.isRingAdoptedIdentity()).thenReturn(false)
        whenever(checks.all()).thenReturn(emptyList())
        whenever(requests.incomingRequests()).thenReturn(listOf(oneTime))
        whenever(requests.recurringRequests()).thenReturn(listOf(due, incoming(id = 3)))
        whenever(requests.sentRequests()).thenReturn(listOf(SENT, sentSubscription))

        val sut = PaymentRequestsViewModel(testDispatcher, requests, checks, pubkyRepo)
        advanceUntilIdle()

        val state = sut.uiState.value
        assertEquals(listOf(oneTime), state.incoming)
        assertEquals(listOf(due), state.duePeriods)
        assertEquals(listOf(SENT), state.sent)
    }

    @Test
    fun `a closed wallet clears the due subscription periods shown`() = test {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        whenever(requests.changes).thenReturn(changes)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(pubkyRepo.isRingAdoptedIdentity()).thenReturn(false)
        whenever(checks.all()).thenReturn(emptyList())
        whenever(requests.incomingRequests()).thenReturn(emptyList())
        whenever(requests.recurringRequests()).thenReturn(listOf(incoming(id = 2, period = mock<BillingPeriod>())))
        whenever(requests.sentRequests()).thenReturn(emptyList())
        val sut = PaymentRequestsViewModel(testDispatcher, requests, checks, pubkyRepo)
        advanceUntilIdle()
        assertEquals(1, sut.uiState.value.duePeriods.size)

        whenever(requests.incomingRequests()).thenAnswer { throw PaykitWalletClosedError() }
        changes.emit(Unit)
        advanceUntilIdle()

        assertTrue(sut.uiState.value.duePeriods.isEmpty())
    }

    private fun incoming(id: Int, period: BillingPeriod? = null) = PaykitIncomingRequest(
        id = RequestId(ByteArray(32), ByteArray(32) { id.toByte() }),
        payee = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg",
        amount = Amount("btc", "0.00025"),
        note = "",
        expiresAtMs = null,
        status = PaykitIncomingRequest.Status.PAYABLE,
        manualOnly = false,
        period = period,
    )
}

// On an immediate main dispatcher, as the app's, init's collector loads before the constructor ends.
@OptIn(ExperimentalCoroutinesApi::class)
class PaymentRequestsViewModelImmediateTest : BaseUnitTest(UnconfinedTestDispatcher()) {
    private val requests = mock<PaykitWalletRequests>()
    private val checks = mock<PaykitPaymentChecks>()
    private val backupStateVersion = MutableStateFlow(0L)
    private val pubkyRepo = mock<PubkyRepo> {
        on { signIn } doReturn MutableStateFlow(null)
        on { backupStateVersion } doReturn backupStateVersion
        on { identityRefreshVersion } doReturn MutableStateFlow(0L)
    }

    @Test
    fun `the first load runs while the view model is still being built`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(pubkyRepo.isRingAdoptedIdentity()).thenReturn(false)
        whenever(requests.recurringRequests()).thenReturn(emptyList())
        whenever(checks.all()).thenReturn(emptyList())
        whenever(requests.sentRequests()).thenReturn(listOf(PaykitSentRequest("id", "pubkypayer", 1uL, "", 0L)))
        whenever(requests.incomingRequests()).thenReturn(emptyList())

        val sut = PaymentRequestsViewModel(testDispatcher, requests, checks, pubkyRepo)

        assertTrue(sut.uiState.value.hasLoaded)
        assertEquals(1, sut.uiState.value.sent.size)
    }
}
