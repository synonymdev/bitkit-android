package to.bitkit.ui.screens.paymentrequests

import android.content.Context
import androidx.lifecycle.viewModelScope
import com.synonym.paykit.BillingPeriod
import com.synonym.paykit.PaymentEntry
import com.synonym.paykit.PaymentOutcome
import com.synonym.paykit.RequestId
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.R
import to.bitkit.ext.toHex
import to.bitkit.models.PubkyProfile
import to.bitkit.models.Toast
import to.bitkit.repositories.PubkyRepo
import to.bitkit.services.paykit.LegacyPaykitPayment
import to.bitkit.services.paykit.PaykitAppOutcomeEffects
import to.bitkit.services.paykit.PaykitBitcoin
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitJsonFile
import to.bitkit.services.paykit.PaykitPaymentCheck
import to.bitkit.services.paykit.PaykitPaymentChecks
import to.bitkit.services.paykit.PaykitRecurringRead
import to.bitkit.services.paykit.PaykitRequestsError
import to.bitkit.services.paykit.PaykitSentRequest
import to.bitkit.services.paykit.PaykitWalletAllowances
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.services.paykit.SubscriptionFrequency
import to.bitkit.services.paykit.isReadingForList
import to.bitkit.services.paykit.notListedError
import to.bitkit.services.paykit.pausedWalletError
import to.bitkit.services.paykit.stubSentForLists
import to.bitkit.test.BaseUnitTest
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.utils.AppError
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class PaymentRequestsViewModelTest : BaseUnitTest(StandardTestDispatcher()) {
    private companion object {
        val SENT = PaykitSentRequest("id", "pubkypayer", 1uL, "", 0L)
        val OPEN = incoming(1)
        val OTHER = incoming(2)
        val PAID = OPEN.copy(status = PaykitIncomingRequest.Status.PAID)

        fun incoming(hash: Byte) = PaykitIncomingRequest(
            id = RequestId(ByteArray(32) { 4 }, ByteArray(32) { hash }),
            payee = "pubkypayee",
            amount = PaykitBitcoin.amount(1_000uL),
            note = "",
            createdAtMs = 0L,
            expiresAtMs = null,
            status = PaykitIncomingRequest.Status.PAYABLE,
            manualOnly = false,
        )
    }

    @get:Rule
    val folder = TemporaryFolder()

    private var nowMs = 0L
    private val clock = object : Clock {
        override fun now() = Instant.fromEpochMilliseconds(nowMs)
    }
    private val context = mock<Context> { on { getString(any()) } doReturn "" }
    private val storeVersion = MutableStateFlow(0L)
    private val dismissed = MutableStateFlow<List<String>>(emptyList())
    private val requests = mock<PaykitWalletRequests> {
        on { paying } doReturn MutableStateFlow(emptySet())
        on { dismissed } doReturn dismissed
        on { storeVersion } doReturn storeVersion
        onBlocking { receivedSoFar() } doReturn emptyList()
        onBlocking { recurringSoFar() } doReturn PaykitRecurringRead(emptyList(), atMs = 0L)
        stubSentForLists(clock)
        onBlocking { isWalletExpected() } doReturn false
        onBlocking { isHistoryLoading() } doReturn false
        onBlocking { recurringRequests() } doReturn emptyList()
    }
    private val allowanceChanges = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private val allowances = mock<PaykitWalletAllowances> { on { changes } doReturn allowanceChanges }
    private val walletService = mock<PaykitWalletService> {
        onBlocking { warnedPayments() } doReturn emptyList()
    }
    private val publicKey = MutableStateFlow<String?>("pubkyowner")
    private val awaitsSession = MutableStateFlow(false)
    private val contactsLoadVersion = MutableStateFlow(0L)
    private val pubkyRepo = mock<PubkyRepo> {
        on { publicKey } doReturn publicKey
        on { awaitsSession } doReturn awaitsSession
        on { contactsLoadVersion } doReturn contactsLoadVersion
        on { namedContacts } doReturn MutableStateFlow(emptyList())
        on { legacyPayments() } doReturn emptyMap()
    }

    @Test
    fun `changes during the first load fold into one more load, which shows what it read`() = test {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        whenever(requests.changes).thenReturn(changes)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        val firstRead = CompletableDeferred<Unit>()
        var reads = 0
        whenever(requests.sentRequests()).doSuspendableAnswer {
            if (++reads == 1) firstRead.await()
            if (reads == 1) emptyList() else listOf(SENT)
        }
        whenever(requests.incomingRequests()).thenReturn(emptyList())
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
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
    fun `while a payment by hand comes first a list shows what it had, or that it loads if it never had one`() = test {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        whenever(requests.changes).thenReturn(changes)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.sentRequests()).thenReturn(emptyList())
        var payment = CompletableDeferred<Unit>()
        var listed = OPEN
        suspend fun awaitPayment() {
            if (isReadingForList()) payment.await()
        }
        whenever(requests.incomingRequests()).doSuspendableAnswer {
            awaitPayment()
            listOf(listed)
        }
        whenever(requests.recurringRequests()).doSuspendableAnswer {
            awaitPayment()
            emptyList()
        }
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isLoadingScreen)
        payment.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf(OPEN), sut.uiState.value.incoming)

        payment = CompletableDeferred()
        listed = PAID
        val before = sut.uiState.value
        repeat(3) {
            changes.emit(Unit)
            advanceUntilIdle()
        }
        assertEquals(before, sut.uiState.value)

        payment.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf(PAID), sut.uiState.value.incoming)
    }

    @Test
    fun `an allowance that changes shows again which requests wait for the user`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.sentRequests()).thenReturn(emptyList())
        val paidByAllowance = OPEN.copy(awaitsAutomaticPayment = true)
        whenever(requests.incomingRequests()).thenReturn(listOf(paidByAllowance))
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        advanceUntilIdle()
        assertEquals(listOf(paidByAllowance), sut.uiState.value.incoming)

        whenever(requests.incomingRequests()).thenReturn(listOf(OPEN))
        allowanceChanges.emit(Unit)
        advanceUntilIdle()

        assertEquals(listOf(OPEN), sut.uiState.value.incoming)
    }

    @Test
    fun `the payments of 3_2 are listed with the requests and go with them when the wallet closes`() = test {
        val changes = MutableSharedFlow<Unit>()
        whenever(requests.changes).thenReturn(changes)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.incomingRequests()).thenReturn(emptyList())
        whenever(requests.sentRequests()).thenReturn(listOf(SENT))
        val payment = LegacyPaykitPayment("pubkypayee", "5", "usd", 1L, LegacyPaykitPayment.Kind.PAID)
        whenever(pubkyRepo.legacyPayments()).thenReturn(mapOf("old" to payment))
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        advanceUntilIdle()

        assertEquals(listOf(SENT.id, "old"), sut.uiState.value.items.map { it.key })

        whenever(requests.incomingRequests()).thenAnswer { throw PaykitWalletClosedError() }
        whenever(requests.sentRequests()).thenAnswer { throw PaykitWalletClosedError() }
        whenever(walletService.warnedPayments()).thenAnswer { throw PaykitWalletClosedError() }
        changes.emit(Unit)
        advanceUntilIdle()

        assertTrue(sut.uiState.value.items.isEmpty())
    }

    @Test
    fun `payments of 3_2 are listed or still to come though the requests can't be read`() = test {
        val changes = MutableSharedFlow<Unit>()
        whenever(requests.changes).thenReturn(changes)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.incomingRequests()).thenReturn(emptyList())
        whenever(requests.sentRequests()).thenAnswer { throw WalletException.RetryLater(mock<WalletFailure>()) }
        val payment = LegacyPaykitPayment("pubkypayee", "5", "usd", 1L, LegacyPaykitPayment.Kind.PAID)
        whenever(pubkyRepo.legacyPayments()).thenReturn(mapOf("old" to payment))
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        advanceUntilIdle()
        assertEquals(listOf("old"), sut.uiState.value.items.map { it.key })

        whenever(pubkyRepo.legacyPayments()).thenReturn(null)
        changes.emit(Unit)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isLoadingScreen)
    }

    @Test
    fun `payments of 3_2 that can't be read stay as they were, and are read again after a while`() = test {
        val changes = MutableSharedFlow<Unit>()
        whenever(requests.changes).thenReturn(changes)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.incomingRequests()).thenReturn(emptyList())
        whenever(requests.sentRequests()).thenReturn(emptyList())
        val payment = LegacyPaykitPayment("pubkypayee", "5", "usd", 1L, LegacyPaykitPayment.Kind.PAID)
        suspend fun fail() =
            whenever(pubkyRepo.legacyPayments()).thenAnswer { throw WalletException.RetryLater(mock<WalletFailure>()) }
        fail()
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isLoadingScreen, "Nothing says that there are none")
        verify(requests).reloadLater()

        for (payments in listOf(mapOf("old" to payment), emptyMap())) {
            doReturn(payments).whenever(pubkyRepo).legacyPayments()
            changes.emit(Unit)
            advanceUntilIdle()
            assertEquals(payments.keys.toList(), sut.uiState.value.items.map { it.key })

            fail()
            changes.emit(Unit)
            advanceUntilIdle()
            assertEquals(payments.keys.toList(), sut.uiState.value.items.map { it.key })
            assertFalse(sut.uiState.value.isLoadingScreen)
        }
        verify(requests, times(3)).reloadLater()
    }

    /** Nothing reads them again then, so an empty list would go on loading for good. */
    @Test
    fun `payments of 3_2 that can never be read any more end the loading, also after a read that failed`() = test {
        val changes = MutableSharedFlow<Unit>()
        whenever(requests.changes).thenReturn(changes)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.incomingRequests()).thenReturn(emptyList())
        whenever(requests.sentRequests()).thenReturn(emptyList())
        val payments = mapOf("old" to LegacyPaykitPayment("pubkypayee", "5", "usd", 1L, LegacyPaykitPayment.Kind.PAID))
        for (lasting in listOf(PaykitRequestsError.WalletPaused(), SerializationException("damaged"))) {
            val passing = WalletException.RetryLater(mock<WalletFailure>())
            var read: () -> Map<String, LegacyPaykitPayment> = { throw passing }
            doAnswer { read() }.whenever(pubkyRepo).legacyPayments()
            val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
            advanceUntilIdle()
            assertTrue(sut.uiState.value.isLoadingScreen, "$lasting")

            read = { throw lasting }
            changes.emit(Unit)
            advanceUntilIdle()
            assertFalse(sut.uiState.value.isLoadingScreen, "$lasting")

            read = { payments }
            changes.emit(Unit)
            advanceUntilIdle()
            read = { throw lasting }
            changes.emit(Unit)
            advanceUntilIdle()
            assertEquals(payments.keys, sut.uiState.value.legacyPayments.keys, "$lasting")
        }
    }

    /** The next store's own reads tell the lists. */
    @Test
    fun `payments of 3_2 whose read fails once its store is gone aren't read again for that`() = test {
        val payments = CompletableDeferred<Map<String, LegacyPaykitPayment>?>()
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.incomingRequests()).thenReturn(emptyList())
        whenever(requests.sentRequests()).thenReturn(emptyList())
        whenever(pubkyRepo.legacyPayments()).doSuspendableAnswer { payments.await() }
        PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        advanceUntilIdle()

        storeVersion.value++
        payments.completeExceptionally(WalletException.RetryLater(mock<WalletFailure>()))
        advanceUntilIdle()

        verify(requests, never()).reloadLater()
    }

    @Test
    fun `payments of 3_2 that can't be shown yet keep an empty list from saying that there is nothing`() = test {
        val changes = MutableSharedFlow<Unit>()
        whenever(requests.changes).thenReturn(changes)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.incomingRequests()).thenReturn(emptyList())
        whenever(requests.sentRequests()).thenReturn(emptyList())
        whenever(pubkyRepo.legacyPayments()).thenReturn(null)
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isLoadingScreen)
        assertTrue(sut.uiState.value.hasLoaded, "The requests are known")
        assertTrue(sut.uiState.value.items.isEmpty())

        whenever(requests.sentRequests()).thenReturn(listOf(SENT))
        changes.emit(Unit)
        advanceUntilIdle()
        assertFalse(sut.uiState.value.isLoadingScreen)
        assertEquals(listOf(SENT.id), sut.uiState.value.items.map { it.key })

        whenever(requests.sentRequests()).thenReturn(emptyList())
        changes.emit(Unit)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isLoadingScreen)

        val paidByAllowance =
            OPEN.copy(status = PaykitIncomingRequest.Status.BEING_PAID, awaitsAutomaticPayment = true)
        whenever(requests.incomingRequests()).thenReturn(listOf(paidByAllowance))
        changes.emit(Unit)
        advanceUntilIdle()
        assertEquals(1, sut.uiState.value.items.size)
        assertTrue(sut.uiState.value.listed.isEmpty())
        assertTrue(sut.uiState.value.isLoadingScreen, "The list shows none of what there is")

        whenever(requests.sentRequests()).thenAnswer { throw PaykitWalletClosedError() }
        whenever(requests.incomingRequests()).thenAnswer { throw PaykitWalletClosedError() }
        whenever(walletService.warnedPayments()).thenAnswer { throw PaykitWalletClosedError() }
        changes.emit(Unit)
        advanceUntilIdle()
        assertFalse(sut.uiState.value.isLoadingScreen, "Signed out")
    }

    @Test
    fun `a load after a decline shows what it read, never the load still under way`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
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
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        runCurrent()

        sut.decline(OPEN)
        runCurrent()
        firstRead.complete(Unit)
        advanceUntilIdle()

        assertEquals(2, reads)
        assertTrue(sut.uiState.value.sent.isEmpty())
    }

    @Test
    fun `a request being paid can't be paid again or dismissed, before the wallet lists it again`() = test {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        val paying = MutableStateFlow(emptySet<String>())
        whenever(requests.changes).thenReturn(changes)
        whenever(requests.paying).thenReturn(paying)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.sentRequests()).thenReturn(emptyList())
        val paymentEnds = CompletableDeferred<Unit>()
        whenever(requests.incomingRequests()).doSuspendableAnswer {
            if (paying.value.isNotEmpty()) paymentEnds.await()
            listOf(if (paymentEnds.isCompleted) PAID else OPEN, OTHER)
        }
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        advanceUntilIdle()
        assertEquals(listOf(OPEN, OTHER), sut.uiState.value.incoming)

        paying.value = setOf(OPEN.key)
        changes.emit(Unit)
        runCurrent()

        val (paid, other) = sut.uiState.value.incoming
        assertEquals(PaykitIncomingRequest.Status.BEING_PAID, paid.status)
        assertFalse(paid.isPayable)
        assertEquals(OTHER, other)

        paymentEnds.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf(PAID, OTHER), sut.uiState.value.incoming)
    }

    @Test
    fun `the list leaves out what an allowance pays now, and shows what it can't pay yet or the user pays`() = test {
        val paying = MutableStateFlow(emptySet<String>())
        val waiting = OPEN.copy(awaitsAutomaticPayment = true)
        val beingPaid = OTHER.copy(status = PaykitIncomingRequest.Status.BEING_PAID, awaitsAutomaticPayment = true)
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(requests.paying).thenReturn(paying)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(pubkyRepo.isRingAdoptedIdentity()).thenReturn(false)
        whenever(requests.sentRequests()).thenReturn(emptyList())
        whenever(requests.incomingRequests()).thenReturn(listOf(waiting, beingPaid))
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        advanceUntilIdle()

        assertEquals(listOf(waiting.key, beingPaid.key), sut.uiState.value.items.map { it.key })
        assertEquals(waiting, sut.uiState.value.listed.single().payable)

        paying.value = setOf(waiting.key)
        advanceUntilIdle()

        val paid = sut.uiState.value.listed.single()
        assertEquals(waiting.key, paid.key)
        assertFalse(paid.isActive)
    }

    @Test
    fun `a request Paykit can't open right now stays where it was, without a way to pay or dismiss it`() = test {
        val unread = OPEN.copy(isUnread = true)
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.sentRequests()).thenReturn(emptyList())
        whenever(requests.incomingRequests()).thenReturn(listOf(unread, PAID))
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        advanceUntilIdle()

        val listed = sut.uiState.value.waiting.single()
        assertEquals(PaymentRequestItem.from(OPEN).copy(payable = null), listed)
        assertTrue(listed.isActive)
    }

    @Test
    fun `a request the list shows leaves it once an allowance pays it`() = test {
        val paying = MutableStateFlow(emptySet<String>())
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(requests.paying).thenReturn(paying)
        whenever(requests.isPayingAutomatically(OPEN.key)).thenReturn(true)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.sentRequests()).thenReturn(emptyList())
        whenever(requests.incomingRequests()).thenReturn(listOf(OPEN.copy(awaitsAutomaticPayment = true), OTHER))
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        advanceUntilIdle()
        assertEquals(listOf(OPEN.key, OTHER.key), sut.uiState.value.listed.map { it.key })

        paying.value = setOf(OPEN.key, OTHER.key)
        advanceUntilIdle()

        assertEquals(listOf(OTHER.key), sut.uiState.value.listed.map { it.key })
    }

    @Test
    fun `a subscription's period being paid can't be paid again either`() = test {
        val paying = MutableStateFlow(emptySet<String>())
        val periods = listOf(BillingPeriod(0uL, 10uL), BillingPeriod(10uL, 20uL))
        val (first, second) = periods.map { PaykitIncomingRequest.key(OTHER.id, it) }
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(requests.paying).thenReturn(paying)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(pubkyRepo.isRingAdoptedIdentity()).thenReturn(false)
        whenever(requests.sentRequests()).thenReturn(emptyList())
        whenever(requests.incomingRequests()).thenReturn(emptyList())
        whenever(requests.recurringRequests())
            .thenReturn(listOf(OTHER.copy(isSubscribed = true, duePeriods = periods)))
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        advanceUntilIdle()

        paying.value = setOf(first)
        advanceUntilIdle()

        assertEquals(
            listOf(
                first to PaykitIncomingRequest.Status.BEING_PAID,
                second to PaykitIncomingRequest.Status.PAYABLE,
            ),
            sut.uiState.value.incoming.map { it.key to it.status },
        )
    }

    @Test
    fun `what expires while its payment waits for an answer, or before the next list, can't be paid`() = test {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        val paying = MutableStateFlow(emptySet<String>())
        val received = listOf(OPEN.copy(expiresAtMs = 10_000L), incoming(3).copy(expiresAtMs = 12_000L))
        val periods = listOf(BillingPeriod(0uL, 2_000uL), BillingPeriod(2_000uL, 4_000uL))
        nowMs = 2_000L
        whenever(requests.changes).thenReturn(changes)
        whenever(requests.paying).thenReturn(paying)
        whenever(requests.wasNeverMade(any())).thenReturn(true)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.sentRequests()).thenReturn(emptyList())
        whenever(requests.incomingRequests()).thenReturn(received)
        whenever(requests.recurringRequests())
            .thenReturn(listOf(OTHER.copy(isSubscribed = true, duePeriods = periods, periodDeadlineS = 10uL)))
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        fun statuses() = sut.uiState.value.incoming.map { it.status }
        advanceUntilIdle()
        assertEquals(List(4) { PaykitIncomingRequest.Status.PAYABLE }, statuses())
        // No list comes any more: the wallet still waits for its server.
        whenever(requests.incomingRequests()).doSuspendableAnswer { awaitCancellation() }
        whenever(requests.recurringRequests()).doSuspendableAnswer { awaitCancellation() }

        paying.value = sut.uiState.value.incoming.map { it.key }.toSet()
        runCurrent()
        assertEquals(List(4) { PaykitIncomingRequest.Status.BEING_PAID }, statuses())
        nowMs = 11_000L
        paying.value = emptySet()
        changes.emit(Unit)
        runCurrent()
        val (expired, open) = PaykitIncomingRequest.Status.EXPIRED to PaykitIncomingRequest.Status.PAYABLE
        assertEquals(listOf(expired, open, expired, open), statuses())

        nowMs = 12_000L
        changes.emit(Unit)
        runCurrent()
        assertEquals(List(4) { expired }, statuses())
        sut.viewModelScope.cancel()
    }

    @Test
    fun `a request of a list that isn't complete stays open past its deadline until its record is read`() = test {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        val late = OPEN.copy(expiresAtMs = 1_000L)
        nowMs = 2_000L
        whenever(requests.changes).thenReturn(changes)
        whenever(requests.isWalletExpected()).thenReturn(true)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.sentRequests()).thenReturn(emptyList())
        whenever(requests.incomingRequests()).doSuspendableAnswer { throw PaykitRequestsError.RecordsNotListed() }
        whenever(requests.receivedSoFar()).thenReturn(listOf(late.copy(mayBeBehind = true)))
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        fun statuses() = sut.uiState.value.incoming.map { it.status }
        advanceUntilIdle()
        assertEquals(listOf(PaykitIncomingRequest.Status.PAYABLE), statuses())

        doSuspendableAnswer { listOf(late) }.whenever(requests).incomingRequests()
        changes.emit(Unit)
        advanceUntilIdle()
        assertEquals(listOf(PaykitIncomingRequest.Status.EXPIRED), statuses())
        sut.viewModelScope.cancel()
    }

    @Test
    fun `what a whole list gave as open expires only by a whole list once a later one wasn't`() = test {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        val period = BillingPeriod(0uL, 1_000uL)
        val request = OPEN.copy(expiresAtMs = 2_000L)
        val subscription = OTHER.copy(isSubscribed = true, duePeriods = listOf(period), periodDeadlineS = 1uL)
        val sent = SENT.copy(status = PaykitSentRequest.Status.REQUESTED, expiresAtMs = 2_000L)
        val open = R.string.wallet__payment_request_waiting
        val expired = R.string.wallet__payment_request_status_expired
        val paid = R.string.wallet__payment_request_status_paid
        whenever(requests.changes).thenReturn(changes)
        whenever(requests.isWalletExpected()).thenReturn(true)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        for (error in listOf(null, PaykitRequestsError.RecordsNotListed(), PaykitRequestsError.WalletPaused())) {
            for (isPaid in listOf(false, true)) {
                nowMs = 1_000L
                doReturn(listOf(request)).whenever(requests).incomingRequests()
                doReturn(listOf(subscription)).whenever(requests).recurringRequests()
                doReturn(listOf(sent)).whenever(requests).sentRequests()
                val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
                fun statuses() = sut.uiState.value.items.map { it.statusRes }
                advanceUntilIdle()
                val before = statuses()
                assertEquals(open, before.last())

                if (error != null) {
                    doSuspendableAnswer { throw error }.whenever(requests).incomingRequests()
                    doSuspendableAnswer { throw error }.whenever(requests).recurringRequests()
                    changes.emit(Unit)
                    advanceUntilIdle()
                }
                nowMs = 3_000L
                changes.emit(Unit)
                advanceUntilIdle()
                assertEquals(if (error == null) List(3) { expired } else before, statuses(), "$error")
                // The next whole list decides, each about what it lists.
                val part = if (isPaid) request.copy(status = PaykitIncomingRequest.Status.PAID) else request
                doReturn(listOf(part)).whenever(requests).incomingRequests()
                changes.emit(Unit)
                advanceUntilIdle()
                val first = if (isPaid) paid else expired
                assertEquals(listOf(first) + if (error == null) List(2) { expired } else before.drop(1), statuses())

                doReturn(
                    listOf(
                        if (isPaid) {
                            subscription.copy(duePeriods = emptyList(), paidPeriods = listOf(period))
                        } else {
                            subscription
                        },
                    ),
                ).whenever(requests).recurringRequests()
                doReturn(listOf(if (isPaid) sent.copy(status = PaykitSentRequest.Status.PAID) else sent))
                    .whenever(requests).sentRequests()
                changes.emit(Unit)
                advanceUntilIdle()
                assertEquals(List(3) { first }, statuses(), "$error, paid: $isPaid")
                sut.viewModelScope.cancel()
            }
        }
    }

    @Test
    fun `a period a whole list gave as due is offered for payment only by a whole list`() = test {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        val subscription = OTHER.copy(isSubscribed = true, duePeriods = listOf(BillingPeriod(0uL, 1_000uL)))
        whenever(requests.changes).thenReturn(changes)
        whenever(requests.isWalletExpected()).thenReturn(true)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.incomingRequests()).thenReturn(emptyList())
        whenever(requests.sentRequests()).thenReturn(emptyList())
        whenever(requests.recurringRequests()).thenReturn(listOf(subscription))
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        fun offered() = sut.uiState.value.items.single().let { it.statusRes to (it.payable != null) }
        advanceUntilIdle()
        val open = R.string.wallet__payment_request_waiting
        assertEquals(open to true, offered())

        doSuspendableAnswer { throw PaykitRequestsError.RecordsNotListed() }.whenever(requests).recurringRequests()
        changes.emit(Unit)
        advanceUntilIdle()
        assertEquals(open to false, offered())

        doReturn(listOf(subscription)).whenever(requests).recurringRequests()
        changes.emit(Unit)
        advanceUntilIdle()
        assertEquals(open to true, offered())
        sut.viewModelScope.cancel()
    }

    @Test
    fun `a sent request stays open past its deadline when only the other lists are read since`() = test {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        nowMs = 1_000L
        whenever(requests.changes).thenReturn(changes)
        whenever(requests.isWalletExpected()).thenReturn(true)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.incomingRequests()).thenReturn(emptyList())
        whenever(requests.sentRequests())
            .thenReturn(listOf(SENT.copy(status = PaykitSentRequest.Status.REQUESTED, expiresAtMs = 2_000L)))
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        fun statuses() = sut.uiState.value.items.map { it.statusRes }
        advanceUntilIdle()
        val open = listOf(R.string.wallet__payment_request_waiting)
        assertEquals(open, statuses())

        nowMs = 3_000L
        doSuspendableAnswer {
            delay(1)
            throw PaykitRequestsError.RecordsNotListed()
        }.whenever(requests).recurringRequests()
        changes.emit(Unit)
        advanceUntilIdle()

        assertEquals(open, statuses(), "It may have been paid")
        sut.viewModelScope.cancel()
    }

    /** Its record is looked for only by a read that begins after it expired. */
    @Test
    fun `a sent request that expires after it was read isn't told expired before the next read`() = test {
        nowMs = 1_000L
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.incomingRequests()).thenReturn(emptyList())
        var isRead = false
        whenever(requests.sentRequests()).thenAnswer {
            isRead = true
            listOf(SENT.copy(status = PaykitSentRequest.Status.REQUESTED, expiresAtMs = 2_000L))
        }
        whenever(walletService.warnedPayments()).thenAnswer {
            if (isRead) nowMs = 3_000L
            emptyList<PaykitPaymentCheck>()
        }
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        advanceUntilIdle()

        assertEquals(3_000L, nowMs)
        assertEquals(listOf(R.string.wallet__payment_request_waiting), sut.uiState.value.items.map { it.statusRes })
    }

    /** The headings of the days go by the last read of any part, and what was sent expires only once it is read. */
    @Test
    fun `the day of the list moves on with each part that is read, whatever fails beside it`() = test {
        val changes = MutableSharedFlow<Unit>()
        nowMs = 1_000L
        whenever(requests.changes).thenReturn(changes)
        whenever(requests.isWalletExpected()).thenReturn(true)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.incomingRequests()).thenReturn(emptyList())
        whenever(requests.sentRequests())
            .thenReturn(listOf(SENT.copy(status = PaykitSentRequest.Status.REQUESTED, expiresAtMs = 2_000L)))
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        advanceUntilIdle()
        assertEquals(1_000L, sut.uiState.value.loadedAtMs)

        nowMs = 3_000L
        doSuspendableAnswer { throw WalletException.RetryLater(mock<WalletFailure>()) }
            .whenever(requests).recurringRequests()
        changes.emit(Unit)
        advanceUntilIdle()

        assertEquals(3_000L, sut.uiState.value.loadedAtMs)
        assertEquals(
            listOf(R.string.wallet__payment_request_waiting),
            sut.uiState.value.items.map { it.statusRes },
            "It may have been paid",
        )

        // Of the next store only the received requests are read so far.
        nowMs = 5_000L
        doSuspendableAnswer { awaitCancellation() }.whenever(requests).recurringRequests()
        storeVersion.value++
        changes.emit(Unit)
        advanceUntilIdle()
        assertEquals(5_000L, sut.uiState.value.loadedAtMs)
    }

    @Test
    fun `what a whole list already gave as expired stays so while a later one isn't whole`() = test {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        nowMs = 3_000L
        whenever(requests.changes).thenReturn(changes)
        whenever(requests.isWalletExpected()).thenReturn(true)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.incomingRequests()).thenReturn(listOf(OPEN.copy(expiresAtMs = 2_000L)))
        whenever(requests.sentRequests())
            .thenReturn(listOf(SENT.copy(status = PaykitSentRequest.Status.REQUESTED, expiresAtMs = 2_000L)))
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        fun statuses() = sut.uiState.value.items.map { it.statusRes }
        advanceUntilIdle()
        val expired = List(2) { R.string.wallet__payment_request_status_expired }
        assertEquals(expired, statuses())

        doSuspendableAnswer { throw PaykitRequestsError.RecordsNotListed() }.whenever(requests).incomingRequests()
        doSuspendableAnswer { throw PaykitRequestsError.RecordsNotListed() }.whenever(requests).recurringRequests()
        changes.emit(Unit)
        advanceUntilIdle()

        assertEquals(expired, statuses())
        sut.viewModelScope.cancel()
    }

    @Test
    fun `a request an allowance waits to pay is listed as expired once it expires`() = test {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        whenever(requests.changes).thenReturn(changes)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.sentRequests()).thenReturn(emptyList())
        whenever(requests.incomingRequests())
            .thenReturn(listOf(OPEN.copy(awaitsAutomaticPayment = true, expiresAtMs = 3_000L)))
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        advanceUntilIdle()
        whenever(requests.incomingRequests()).doSuspendableAnswer { awaitCancellation() }

        nowMs = 3_000L
        changes.emit(Unit)
        runCurrent()

        val listed = sut.uiState.value.listed.map { it.statusRes }
        assertEquals(listOf(R.string.wallet__payment_request_status_expired), listed)
        sut.viewModelScope.cancel()
    }

    /** The wallet stays expected, as the key is still here, and closes with the sign-in. */
    @Test
    fun `an empty list waits for payments of 3_2 while its wallet is closed, unless no sign-in is to come`() = test {
        val changes = MutableSharedFlow<Unit>()
        whenever(requests.changes).thenReturn(changes)
        whenever(requests.isWalletExpected()).thenReturn(true)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.incomingRequests()).thenReturn(emptyList())
        whenever(requests.sentRequests()).thenReturn(emptyList())
        whenever(pubkyRepo.legacyPayments()).thenReturn(null)
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        advanceUntilIdle()

        whenever(requests.incomingRequests()).thenAnswer { throw PaykitWalletClosedError() }
        whenever(requests.sentRequests()).thenAnswer { throw PaykitWalletClosedError() }
        whenever(walletService.warnedPayments()).thenAnswer { throw PaykitWalletClosedError() }
        changes.emit(Unit)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isLoadingScreen)

        whenever(pubkyRepo.lacksSignIn).thenReturn(true)
        changes.emit(Unit)
        advanceUntilIdle()
        assertFalse(sut.uiState.value.isLoadingScreen)
    }

    /** The key is still here, so the wallet stays expected, but without a sign-in nothing opens it again. */
    @Test
    fun `lists that no wallet was open long enough to give stop loading once no sign-in is to come`() = test {
        val changes = MutableSharedFlow<Unit>()
        val received = CompletableDeferred<List<PaykitIncomingRequest>>()
        whenever(requests.changes).thenReturn(changes)
        whenever(requests.isWalletExpected()).thenReturn(true)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.incomingRequests()).doSuspendableAnswer { received.await() }
        whenever(requests.sentRequests()).thenReturn(emptyList())
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        advanceUntilIdle()

        received.completeExceptionally(PaykitWalletClosedError())
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isLoadingScreen, "The wallet opens again")

        whenever(requests.sentRequests()).thenAnswer { throw PaykitWalletClosedError() }
        whenever(walletService.warnedPayments()).thenAnswer { throw PaykitWalletClosedError() }
        whenever(pubkyRepo.lacksSignIn).thenReturn(true)
        storeVersion.value++
        changes.emit(Unit)
        advanceUntilIdle()
        assertFalse(sut.uiState.value.isLoadingScreen)
    }

    @Test
    fun `a wallet closed by a sign-out or switch clears the requests and checks shown`() = test {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        whenever(requests.changes).thenReturn(changes)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        val check = PaykitPaymentCheck(attemptId = "a", requestHash = "ab")
        var isClosed = false
        whenever(walletService.warnedPayments()).doSuspendableAnswer {
            if (isClosed) throw PaykitWalletClosedError()
            listOf(check)
        }
        whenever(requests.sentRequests()).thenReturn(listOf(SENT))
        whenever(requests.incomingRequests()).doSuspendableAnswer {
            if (isClosed) throw PaykitWalletClosedError()
            emptyList()
        }
        whenever(requests.recurringRequests()).doSuspendableAnswer {
            if (isClosed) throw PaykitWalletClosedError()
            emptyList()
        }
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        advanceUntilIdle()
        assertEquals(listOf(SENT), sut.uiState.value.sent)
        assertEquals(listOf("ab"), sut.uiState.value.checks?.map { it.requestHash })

        isClosed = true
        changes.emit(Unit)
        advanceUntilIdle()

        assertTrue(sut.uiState.value.incoming.isEmpty())
        assertTrue(sut.uiState.value.sent.isEmpty())
        assertEquals(0, sut.uiState.value.checks?.size)
    }

    @Test
    fun `the list stays loading until the wallet gave one, never empty before`() = test {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        whenever(requests.changes).thenReturn(changes)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.isWalletExpected()).thenReturn(true)
        val notListed = notListedError()
        var error: Throwable? = PaykitWalletClosedError()
        whenever(requests.incomingRequests()).doSuspendableAnswer { error?.let { throw it } ?: emptyList() }
        whenever(requests.recurringRequests()).doSuspendableAnswer { error?.let { throw it } ?: emptyList() }
        whenever(walletService.warnedPayments()).doSuspendableAnswer {
            (error as? PaykitWalletClosedError)?.let { throw it }
            emptyList()
        }
        whenever(requests.sentRequests()).thenReturn(emptyList())
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isLoadingScreen)

        for (next in listOf(notListed, PaykitWalletClosedError(), notListed)) {
            error = next
            changes.emit(Unit)
            advanceUntilIdle()
            assertTrue(sut.uiState.value.isLoadingScreen, "$next")
        }

        error = null
        changes.emit(Unit)
        advanceUntilIdle()
        assertFalse(sut.uiState.value.isLoadingScreen)

        error = notListed
        changes.emit(Unit)
        advanceUntilIdle()
        assertFalse(sut.uiState.value.isLoadingScreen, "The wallet gave its list")

        error = PaykitWalletClosedError()
        changes.emit(Unit)
        advanceUntilIdle()
        assertFalse(sut.uiState.value.isLoadingScreen, "The same wallet opens again")

        storeVersion.value++
        changes.emit(Unit)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isLoadingScreen, "The next wallet's list isn't there yet")

        whenever(requests.isWalletExpected()).thenReturn(false)
        changes.emit(Unit)
        advanceUntilIdle()
        assertFalse(sut.uiState.value.isLoadingScreen, "No wallet opens after a sign-out")
    }

    /** The requests tell the lists to make that read again after a while. */
    @Test
    fun `an empty list stays loading after a first read that failed, until one can be made`() = test {
        val changes = MutableSharedFlow<Unit>()
        whenever(requests.changes).thenReturn(changes)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.sentRequests()).thenReturn(emptyList())
        val failure = WalletException.RetryLater(mock<WalletFailure>())
        var error: Throwable? = failure
        whenever(requests.incomingRequests()).doSuspendableAnswer { error?.let { throw it } ?: listOf(OPEN) }
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isLoadingScreen, "Nothing says that there are none")

        // What another part has shows meanwhile.
        whenever(requests.sentRequests()).thenReturn(listOf(SENT))
        changes.emit(Unit)
        advanceUntilIdle()
        assertEquals(listOf(SENT), sut.uiState.value.sent)
        assertFalse(sut.uiState.value.isLoadingScreen)

        error = null
        changes.emit(Unit)
        advanceUntilIdle()
        assertEquals(listOf(OPEN) to listOf(SENT), sut.uiState.value.let { it.incoming to it.sent })
        assertTrue(sut.uiState.value.hasLoaded)

        error = failure
        changes.emit(Unit)
        advanceUntilIdle()
        assertEquals(listOf(OPEN) to listOf(SENT), sut.uiState.value.let { it.incoming to it.sent })
        assertTrue(sut.uiState.value.hasLoaded, "It was read before")
    }

    /** It reads the same each time, so nothing would end the loading. */
    @Test
    fun `a part whose file is damaged ends the loading, and what the others have shows`() = test {
        val changes = MutableSharedFlow<Unit>()
        whenever(requests.changes).thenReturn(changes)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.incomingRequests()).thenReturn(emptyList())
        whenever(requests.sentRequests()).thenReturn(emptyList())
        for (damaged in listOf("other", "legacy")) {
            val error = SerializationException("damaged")
            doAnswer { if (damaged == "other") throw error else emptyList<PaykitIncomingRequest>() }
                .whenever(requests).recurringRequests()
            doAnswer { if (damaged == "legacy") throw error else emptyMap<String, LegacyPaykitPayment>() }
                .whenever(pubkyRepo).legacyPayments()
            val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
            advanceUntilIdle()
            assertFalse(sut.uiState.value.isLoadingScreen, damaged)

            whenever(requests.incomingRequests()).thenReturn(listOf(OPEN))
            changes.emit(Unit)
            advanceUntilIdle()
            assertEquals(listOf(OPEN), sut.uiState.value.incoming, damaged)
            whenever(requests.incomingRequests()).thenReturn(emptyList())
        }
        verify(requests, never()).reloadLater()
    }

    @Test
    fun `a list that isn't complete yet shows what it has, and stays loading while that is nothing`() = test {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        whenever(requests.changes).thenReturn(changes)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.isWalletExpected()).thenReturn(true)
        var isComplete = false
        val read = { listed: List<PaykitIncomingRequest> ->
            if (isComplete) listed else throw PaykitRequestsError.RecordsNotListed()
        }
        whenever(requests.incomingRequests()).doSuspendableAnswer { read(listOf(OPEN, OTHER)) }
        whenever(requests.recurringRequests()).doSuspendableAnswer { read(emptyList()) }
        whenever(requests.sentRequests()).thenReturn(emptyList())
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isLoadingScreen)

        whenever(requests.receivedSoFar()).thenReturn(listOf(PAID))
        whenever(requests.sentRequests()).thenReturn(listOf(SENT))
        changes.emit(Unit)
        advanceUntilIdle()
        assertFalse(sut.uiState.value.isLoadingScreen)
        assertFalse(sut.uiState.value.hasLoaded)
        assertEquals(listOf(PAID), sut.uiState.value.incoming)
        assertEquals(listOf(SENT), sut.uiState.value.sent)

        isComplete = true
        changes.emit(Unit)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.hasLoaded)
        assertEquals(listOf(OPEN, OTHER), sut.uiState.value.incoming)

        isComplete = false
        changes.emit(Unit)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.hasLoaded)
        val kept = listOf(OPEN, OTHER).map { it.copy(mayBeBehind = true) }
        assertEquals(kept, sut.uiState.value.incoming, "The wallet gave its whole list before")
    }

    @Test
    fun `a wallet another phone goes on with shows what it has, and isn't loading`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.isWalletExpected()).thenReturn(true)
        whenever(requests.incomingRequests()).doSuspendableAnswer { throw PaykitRequestsError.WalletPaused() }
        whenever(requests.recurringRequests()).doSuspendableAnswer { throw PaykitRequestsError.WalletPaused() }
        whenever(requests.receivedSoFar()).thenReturn(listOf(PAID))
        whenever(requests.sentRequests()).thenReturn(emptyList())

        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        advanceUntilIdle()

        assertTrue(sut.uiState.value.hasLoaded)
        assertEquals(listOf(PAID), sut.uiState.value.incoming)
    }

    @Test
    fun `an empty list stays loading while older payments are loaded, and shows each as it comes`() = test {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        whenever(requests.changes).thenReturn(changes)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.incomingRequests()).thenReturn(emptyList())
        whenever(requests.sentRequests()).thenReturn(emptyList())
        whenever(requests.isHistoryLoading()).thenReturn(true)
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isLoadingScreen)
        assertTrue(sut.uiState.value.hasLoaded, "Nothing else waits for them")

        whenever(requests.incomingRequests()).thenReturn(listOf(PAID))
        changes.emit(Unit)
        advanceUntilIdle()
        assertFalse(sut.uiState.value.isLoadingScreen)
        assertEquals(listOf(PAID), sut.uiState.value.incoming)

        whenever(requests.incomingRequests()).thenReturn(emptyList())
        whenever(requests.isHistoryLoading()).thenReturn(false)
        changes.emit(Unit)
        advanceUntilIdle()
        assertFalse(sut.uiState.value.isLoadingScreen, "There is nothing")
    }

    /** The key is still here, so the wallet stays expected, but without a sign-in nothing opens it again. */
    @Test
    fun `an empty list stops waiting for older payments once its wallet is closed and no sign-in is to come`() = test {
        val changes = MutableSharedFlow<Unit>()
        whenever(requests.changes).thenReturn(changes)
        whenever(requests.isWalletExpected()).thenReturn(true)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.incomingRequests()).thenReturn(emptyList())
        whenever(requests.sentRequests()).thenReturn(emptyList())
        whenever(requests.isHistoryLoading()).thenReturn(true)
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        advanceUntilIdle()

        whenever(requests.incomingRequests()).thenAnswer { throw PaykitWalletClosedError() }
        whenever(requests.recurringRequests()).thenAnswer { throw PaykitWalletClosedError() }
        changes.emit(Unit)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isLoadingScreen, "The wallet opens again")

        whenever(pubkyRepo.lacksSignIn).thenReturn(true)
        changes.emit(Unit)
        advanceUntilIdle()
        assertFalse(sut.uiState.value.isLoadingScreen)
    }

    @Test
    fun `a request that was paid offers no payment, though the subscriptions are still being read`() = test {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        whenever(requests.changes).thenReturn(changes)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.sentRequests()).thenReturn(emptyList())
        whenever(requests.recurringRequests()).doSuspendableAnswer { awaitCancellation() }
        whenever(requests.incomingRequests()).thenReturn(listOf(OPEN))
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        runCurrent()
        assertEquals(listOf(OPEN), sut.uiState.value.incoming)

        whenever(requests.incomingRequests()).thenReturn(listOf(PAID))
        changes.emit(Unit)
        runCurrent()

        assertEquals(listOf(PAID), sut.uiState.value.incoming)
        sut.viewModelScope.cancel()
    }

    @Test
    fun `a period that may be paid already is shown with its warning, though the requests are still read`() = test {
        val subscribed = OTHER.copy(isSubscribed = true, duePeriods = listOf(BillingPeriod(0uL, 10uL)))
        val check = PaykitPaymentCheck(attemptId = "a", requestHash = OTHER.id.requestHash.toHex(), periodStartsAt = 0L)
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(walletService.warnedPayments()).thenReturn(listOf(check))
        whenever(requests.sentRequests()).thenReturn(emptyList())
        whenever(requests.incomingRequests()).doSuspendableAnswer { awaitCancellation() }
        whenever(requests.recurringRequests()).thenReturn(listOf(subscribed))
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        runCurrent()

        assertTrue(sut.uiState.value.items.single().needsCheck)
        sut.viewModelScope.cancel()
    }

    // As when what an identity left couldn't all be brought back, on a full phone.
    @Test
    fun `while the warnings can't all be read the open requests are listed as to check, not to pay`() = test {
        val changes = MutableSharedFlow<Unit>()
        whenever(requests.changes).thenReturn(changes)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.sentRequests()).thenReturn(emptyList())
        val declined = OTHER.copy(status = PaykitIncomingRequest.Status.DECLINED)
        whenever(requests.incomingRequests()).thenReturn(listOf(OPEN, declined))
        var isAllBack = false
        whenever(walletService.warnedPayments()).thenAnswer {
            if (!isAllBack) throw AppError("not all back")
            emptyList<PaykitPaymentCheck>()
        }
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        advanceUntilIdle()

        val (open, ended) = sut.uiState.value.items
        assertTrue(open.needsCheck && open.payable == null && !open.isActive)
        assertFalse(ended.needsCheck)

        isAllBack = true
        changes.emit(Unit)
        advanceUntilIdle()

        assertEquals(OPEN, sut.uiState.value.items.first().payable)
    }

    @Test
    fun `a wallet that closes before the warnings are read leaves the list as it was`() = test {
        val changes = MutableSharedFlow<Unit>()
        whenever(requests.changes).thenReturn(changes)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.isWalletExpected()).thenReturn(true)
        whenever(requests.sentRequests()).thenReturn(emptyList())
        whenever(requests.incomingRequests()).thenReturn(listOf(OPEN))
        var isClosed = false
        whenever(walletService.warnedPayments()).thenAnswer {
            if (isClosed) throw PaykitWalletClosedError()
            emptyList<PaykitPaymentCheck>()
        }
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        advanceUntilIdle()
        assertEquals(OPEN, sut.uiState.value.items.single().payable)

        isClosed = true
        changes.emit(Unit)
        advanceUntilIdle()

        val item = sut.uiState.value.items.single()
        assertEquals(OPEN, item.payable)
        assertFalse(item.needsCheck)
    }

    @Test
    fun `a payment made whose record is unclear is to check, never to pay or failed, also after a restart`() = test {
        val file = File(folder.root, "payment-checks.json")
        fun checks() = PaykitPaymentChecks(
            PaykitJsonFile(file, ListSerializer(PaykitPaymentCheck.serializer())) { emptyList() },
        )

        val period = BillingPeriod(0uL, 10uL)
        val effects = PaykitAppOutcomeEffects(checks(), linkContact = { _, _ -> }, notify = { _, _ -> })
        for ((request, paidPeriod) in listOf(OPEN to null, OTHER to period)) {
            val payment = mock<PaymentEntry> {
                on { requestHash } doReturn request.id.requestHash
                on { this.period } doReturn paidPeriod
            }
            effects.apply(PaymentOutcome.RecordDivergent("a${paidPeriod?.startsAt}", ByteArray(1)), payment, null)
        }
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.sentRequests()).thenReturn(emptyList())
        whenever(requests.recurringRequests())
            .thenReturn(listOf(OTHER.copy(isSubscribed = true, duePeriods = listOf(period))))

        // Whatever Paykit lists the request as meanwhile.
        for (status in listOf(
            PaykitIncomingRequest.Status.PAYABLE,
            PaykitIncomingRequest.Status.HELD,
            PaykitIncomingRequest.Status.BEING_PAID,
            PaykitIncomingRequest.Status.MAY_BE_PAID,
        )) {
            whenever(requests.incomingRequests()).thenReturn(listOf(OPEN.copy(status = status)))
            whenever(walletService.warnedPayments()).thenReturn(checks().all())
            val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
            runCurrent()

            // The list and the details both show these.
            val items = sut.uiState.value.items
            assertEquals(2, items.size, "$status")
            assertTrue(items.all { it.needsCheck && it.payable == null && !it.isActive }, "$status")
            sut.viewModelScope.cancel()
        }
    }

    @Test
    fun `once the store is another one nothing read before it counts, also of a load still under way`() = test {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        whenever(requests.changes).thenReturn(changes)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.sentRequests()).thenReturn(listOf(SENT))
        whenever(requests.isWalletExpected()).thenReturn(true)
        var read = CompletableDeferred(listOf(OPEN))
        whenever(requests.incomingRequests()).doSuspendableAnswer { read.await() }
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        runCurrent()
        assertEquals(listOf(OPEN), sut.uiState.value.incoming)

        val before = CompletableDeferred<List<PaykitIncomingRequest>>()
        read = before
        changes.emit(Unit)
        runCurrent()
        whenever(requests.sentRequests()).thenAnswer { throw WalletException.RetryLater(mock<WalletFailure>()) }
        storeVersion.value++
        runCurrent()
        assertTrue(sut.uiState.value.isLoadingScreen)

        read = CompletableDeferred()
        changes.emit(Unit)
        before.complete(listOf(OPEN))
        runCurrent()
        assertTrue(sut.uiState.value.isLoadingScreen)

        read.complete(listOf(PAID))
        runCurrent()
        assertEquals(listOf(PAID), sut.uiState.value.incoming)
    }

    @Test
    fun `a wallet that closes and opens again keeps what was read last until its next list`() = test {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        whenever(requests.changes).thenReturn(changes)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.isWalletExpected()).thenReturn(true)
        var error: Throwable? = null
        whenever(requests.incomingRequests()).doSuspendableAnswer { error?.let { throw it } ?: listOf(OPEN) }
        whenever(requests.sentRequests()).doSuspendableAnswer { error?.let { throw it } ?: listOf(SENT) }
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        advanceUntilIdle()

        for (next in listOf(PaykitWalletClosedError(), WalletException.RetryLater(mock<WalletFailure>()))) {
            error = next
            changes.emit(Unit)
            advanceUntilIdle()

            assertEquals(listOf(OPEN), sut.uiState.value.incoming, "$next")
            assertEquals(listOf(SENT), sut.uiState.value.sent, "$next")
        }
    }

    @Test
    fun `a sent request that expires moves to the past requests with the next load`() = test {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        whenever(requests.changes).thenReturn(changes)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.incomingRequests()).thenReturn(emptyList())
        whenever(requests.sentRequests()).thenReturn(listOf(SENT.copy(expiresAtMs = 1_000)))
        nowMs = 999
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.items.single().isActive)

        nowMs = 1_000
        changes.emit(Unit)
        advanceUntilIdle()

        assertFalse(sut.uiState.value.items.single().isActive)
    }

    @Test
    fun `dismissing says whether the request was declined, and keeps its buttons busy meanwhile`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.sentRequests()).thenReturn(emptyList())
        whenever(requests.incomingRequests()).thenReturn(listOf(OPEN))
        val declines = CompletableDeferred<Unit>()
        whenever(requests.dismiss(any())).doSuspendableAnswer { declines.await() }
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        advanceUntilIdle()

        val dismissal = async { sut.dismiss(OPEN) }
        runCurrent()
        assertTrue(sut.uiState.value.items.single().isBusy)
        assertFalse(sut.dismiss(OPEN))

        declines.completeExceptionally(AppError("offline"))
        assertFalse(dismissal.await())
        assertFalse(sut.uiState.value.items.single().isBusy)

        whenever(requests.dismiss(any())).thenReturn(Unit)
        assertTrue(sut.dismiss(OPEN))
    }

    @Test
    fun `what was dismissed leaves the list before any read ends, and no read from before brings it back`() = test {
        val kept = incoming(3)
        val subscription = OTHER.copy(isSubscribed = true, duePeriods = listOf(BillingPeriod(0uL, 10uL)))
        val due = subscription.duePayments().single()
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        whenever(requests.changes).thenReturn(changes)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.sentRequests()).thenReturn(emptyList())
        stubDismissals()
        val earlier = CompletableDeferred<Unit>()
        val later = CompletableDeferred<Unit>()
        suspend fun awaitRead(number: Int) = when (number) {
            1 -> Unit
            2 -> earlier.await()
            else -> later.await()
        }
        var reads = 0
        whenever(requests.incomingRequests()).doSuspendableAnswer {
            awaitRead(++reads)
            listOf(OPEN, kept)
        }
        var periodReads = 0
        whenever(requests.recurringRequests()).doSuspendableAnswer {
            val read = ++periodReads
            awaitRead(read)
            // A dismissed period is never due again.
            listOf(if (read > 2) subscription.copy(duePeriods = emptyList()) else subscription)
        }
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        fun waiting() = sut.uiState.value.waiting.map { it.key }.toSet()
        advanceUntilIdle()
        assertEquals(setOf(OPEN.key, due.key, kept.key), waiting())
        changes.emit(Unit)
        runCurrent()
        assertEquals(2 to 2, reads to periodReads)

        val dismissals = listOf(OPEN, due).map { async { sut.dismiss(it) } }
        runCurrent()
        assertTrue(dismissals.all { it.isCompleted && it.await() })
        val declined = OPEN.copy(status = PaykitIncomingRequest.Status.DECLINED)
        assertEquals(listOf(declined, kept), sut.uiState.value.incoming)

        earlier.complete(Unit)
        runCurrent()
        assertEquals(3 to 3, reads to periodReads)
        assertEquals(listOf(declined, kept), sut.uiState.value.incoming)

        // Open again, as Paykit says of a dismissal that it kept and that was refused for good.
        later.complete(Unit)
        advanceUntilIdle()
        assertEquals(setOf(OPEN.key, kept.key), waiting())
    }

    @Test
    fun `a read from during a payment that was never made doesn't bring back what was dismissed since`() = test {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        val paying = MutableStateFlow(emptySet<String>())
        whenever(requests.changes).thenReturn(changes)
        whenever(requests.paying).thenReturn(paying)
        whenever(requests.wasNeverMade(OPEN.key)).thenReturn(true)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.sentRequests()).thenReturn(emptyList())
        stubDismissals()
        val earlier = CompletableDeferred<Unit>()
        var reads = 0
        whenever(requests.incomingRequests()).doSuspendableAnswer {
            when (++reads) {
                1 -> listOf(OPEN)
                2 -> listOf(OPEN.shown(nowMs, isBeingPaid = true)).also { earlier.await() }
                else -> awaitCancellation()
            }
        }
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        advanceUntilIdle()
        paying.value = setOf(OPEN.key)
        changes.emit(Unit)
        runCurrent()
        assertEquals(2, reads)
        paying.value = emptySet()
        runCurrent()
        assertEquals(listOf(OPEN), sut.uiState.value.incoming)

        assertTrue(sut.dismiss(OPEN))
        earlier.complete(Unit)
        runCurrent()

        assertEquals(3, reads)
        val declined = OPEN.copy(status = PaykitIncomingRequest.Status.DECLINED)
        assertEquals(listOf(declined), sut.uiState.value.incoming)
        sut.viewModelScope.cancel()
    }

    @Test
    fun `what is dismissed during a payment that was never made can't be paid again, and the others can`() = test {
        val kept = incoming(3)
        val subscription = OTHER.copy(isSubscribed = true, duePeriods = listOf(BillingPeriod(0uL, 10uL)))
        val due = subscription.duePayments().single()
        val paying = MutableStateFlow(emptySet<String>())
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(requests.paying).thenReturn(paying)
        whenever(requests.wasNeverMade(any())).thenReturn(true)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.sentRequests()).thenReturn(emptyList())
        stubDismissals()
        var reads = 0
        whenever(requests.incomingRequests()).doSuspendableAnswer {
            if (++reads > 1) awaitCancellation()
            listOf(OPEN, kept)
        }
        var periodReads = 0
        whenever(requests.recurringRequests()).doSuspendableAnswer {
            if (++periodReads > 1) awaitCancellation()
            listOf(subscription)
        }
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        fun open() = sut.uiState.value.incoming.filter { it.isOpen }.map { it.key }.toSet()
        advanceUntilIdle()
        val all = setOf(OPEN.key, due.key, kept.key)
        assertEquals(all, open())
        paying.value = all
        runCurrent()
        assertEquals(emptySet(), open())

        assertTrue(sut.dismiss(OPEN))
        assertTrue(sut.dismiss(due))
        runCurrent()
        paying.value = emptySet()
        runCurrent()

        assertEquals(setOf(kept.key), open())
        // No read has ended since, so nothing else takes them out of "Pending".
        assertEquals(
            listOf(OPEN.copy(status = PaykitIncomingRequest.Status.DECLINED), kept),
            sut.uiState.value.incoming,
        )
        sut.viewModelScope.cancel()
    }

    @Test
    fun `a request dismissed from its details leaves the list before any read of it ends`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.sentRequests()).thenReturn(emptyList())
        stubDismissals()
        whenever(requests.incomingRequests()).thenReturn(listOf(OPEN))
        // Each screen has its own.
        val list = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        val details = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        advanceUntilIdle()
        assertEquals(1, list.uiState.value.waiting.size)
        val reads = CompletableDeferred<Unit>()
        whenever(requests.incomingRequests()).doSuspendableAnswer {
            reads.await()
            emptyList()
        }

        assertTrue(details.dismiss(OPEN))
        runCurrent()

        assertTrue(list.uiState.value.waiting.isEmpty())
        reads.complete(Unit)
        advanceUntilIdle()
    }

    @Test
    fun `a slow read of the payments of 3_2 hides no request that paykit opened again`() = test {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        whenever(requests.changes).thenReturn(changes)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.sentRequests()).thenReturn(emptyList())
        stubDismissals()
        whenever(requests.incomingRequests()).thenReturn(listOf(OPEN))
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        advanceUntilIdle()
        val legacy = CompletableDeferred<Unit>()
        whenever(pubkyRepo.legacyPayments()).doSuspendableAnswer {
            legacy.await()
            emptyMap()
        }
        changes.emit(Unit)
        runCurrent()

        assertTrue(sut.dismiss(OPEN))
        // The next read of the requests lists it as open again.
        runCurrent()
        assertEquals(listOf(OPEN), sut.uiState.value.incoming)
        legacy.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf(OPEN), sut.uiState.value.incoming)
    }

    private suspend fun stubDismissals() {
        whenever(requests.dismiss(any())).doSuspendableAnswer {
            dismissed.value += it.getArgument<PaykitIncomingRequest>(0).key
        }
    }

    @Test
    fun `a dismissal paykit refuses shows a retry hint`() = test {
        whenever(context.getString(R.string.other__try_again)).thenReturn("Please try again.")
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.dismiss(any())).doSuspendableAnswer { throw WalletException.NeedsUser(mock<WalletFailure>()) }
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        val toasts = mutableListOf<Toast>()
        val collectJob = launch { ToastEventBus.events.collect { toasts.add(it) } }
        advanceUntilIdle()

        assertFalse(sut.dismiss(OPEN))
        advanceUntilIdle()

        assertEquals("Please try again.", toasts.single().description)
        collectJob.cancel()
    }

    @Test
    fun `a dismissal refused as another phone goes on with the wallet says so`() = test {
        whenever(context.getString(R.string.subscriptions__phone_paused_title)).thenReturn("Paused")
        whenever(context.getString(R.string.subscriptions__phone_paused_description)).thenReturn("Another phone")
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        val paused = pausedWalletError()
        whenever(requests.dismiss(any())).doSuspendableAnswer { throw paused }
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        val toasts = mutableListOf<Toast>()
        val collectJob = launch { ToastEventBus.events.collect { toasts.add(it) } }
        advanceUntilIdle()

        assertFalse(sut.dismiss(OPEN))
        advanceUntilIdle()

        assertEquals("Paused" to "Another phone", toasts.single().let { it.title to it.description })
        collectJob.cancel()
    }

    @Test
    fun `there is nobody to ask without a profile or once no contact is listed`() = test {
        val contacts = MutableStateFlow(emptyList<PubkyProfile>())
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(pubkyRepo.contacts).thenReturn(contacts)
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        advanceUntilIdle()
        assertFalse(sut.hasNoContacts.value)

        contactsLoadVersion.value = 1L
        advanceUntilIdle()
        assertTrue(sut.hasNoContacts.value)

        contacts.value = listOf(PubkyProfile.placeholder("pubkyalice"))
        advanceUntilIdle()
        assertFalse(sut.hasNoContacts.value)

        publicKey.value = null
        advanceUntilIdle()
        assertTrue(sut.hasNoContacts.value)
    }

    @Test
    fun `an identity that waits for its session may have contacts to ask`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        publicKey.value = null
        awaitsSession.value = true
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        advanceUntilIdle()
        assertFalse(sut.hasNoContacts.value)

        awaitsSession.value = false
        advanceUntilIdle()
        assertTrue(sut.hasNoContacts.value)
    }

    @Test
    fun `loads a subscription's due and paid periods beside requests, and sent subscriptions elsewhere`() = test {
        val paid = BillingPeriod(0uL, 10uL)
        val due = BillingPeriod(10uL, 20uL)
        val subscription = OTHER.copy(isSubscribed = true, paidPeriods = listOf(paid), duePeriods = listOf(due))
        val sentSubscription = SENT.copy(id = "monthly", frequency = SubscriptionFrequency.entries.first())
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(pubkyRepo.isRingAdoptedIdentity()).thenReturn(false)
        whenever(requests.incomingRequests()).thenReturn(listOf(OPEN))
        whenever(requests.recurringRequests()).thenReturn(listOf(subscription))
        whenever(requests.sentRequests()).thenReturn(listOf(SENT, sentSubscription))

        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        advanceUntilIdle()

        val state = sut.uiState.value
        assertEquals(
            listOf(
                OPEN.key to PaykitIncomingRequest.Status.PAYABLE,
                PaykitIncomingRequest.key(OTHER.id, due) to PaykitIncomingRequest.Status.PAYABLE,
                PaykitIncomingRequest.key(OTHER.id, paid) to PaykitIncomingRequest.Status.PAID,
            ),
            state.incoming.map { it.key to it.status },
        )
        assertEquals(listOf(SENT), state.sent)
        assertEquals(state.items.size, state.items.map { it.tagId }.toSet().size)
    }

    @Test
    fun `a closed wallet clears the subscription periods shown`() = test {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        whenever(requests.changes).thenReturn(changes)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(pubkyRepo.isRingAdoptedIdentity()).thenReturn(false)
        whenever(requests.incomingRequests()).thenReturn(emptyList())
        whenever(requests.recurringRequests())
            .thenReturn(listOf(OTHER.copy(isSubscribed = true, duePeriods = listOf(BillingPeriod(0uL, 10uL)))))
        whenever(requests.sentRequests()).thenReturn(emptyList())
        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)
        advanceUntilIdle()
        assertEquals(1, sut.uiState.value.incoming.size)

        whenever(requests.recurringRequests()).thenAnswer { throw PaykitWalletClosedError() }
        changes.emit(Unit)
        advanceUntilIdle()

        assertTrue(sut.uiState.value.incoming.isEmpty())
    }
}

// On an immediate main dispatcher, as the app's, init's collector loads before the constructor ends.
@OptIn(ExperimentalCoroutinesApi::class)
class PaymentRequestsViewModelImmediateTest : BaseUnitTest(UnconfinedTestDispatcher()) {
    private val context = mock<Context> { on { getString(any()) } doReturn "" }
    private val requests = mock<PaykitWalletRequests> {
        on { paying } doReturn MutableStateFlow(emptySet())
        on { dismissed } doReturn MutableStateFlow(emptyList())
        on { storeVersion } doReturn MutableStateFlow(0L)
        onBlocking { isWalletExpected() } doReturn false
        onBlocking { isHistoryLoading() } doReturn false
        onBlocking { recurringRequests() } doReturn emptyList()
        stubSentForLists()
    }
    private val allowances = mock<PaykitWalletAllowances> { on { changes } doReturn MutableSharedFlow() }
    private val walletService = mock<PaykitWalletService> {
        onBlocking { warnedPayments() } doReturn emptyList()
    }
    private val pubkyRepo = mock<PubkyRepo> {
        on { publicKey } doReturn MutableStateFlow(null)
        on { awaitsSession } doReturn MutableStateFlow(false)
        on { contactsLoadVersion } doReturn MutableStateFlow(0L)
        on { namedContacts } doReturn MutableStateFlow(emptyList())
        on { legacyPayments() } doReturn emptyMap()
    }
    private val clock = Clock.System

    @Test
    fun `the first load runs while the view model is still being built`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.sentRequests()).thenReturn(listOf(PaykitSentRequest("id", "pubkypayer", 1uL, "", 0L)))
        whenever(requests.incomingRequests()).thenReturn(emptyList())

        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)

        assertTrue(sut.uiState.value.hasLoaded)
        assertEquals(1, sut.uiState.value.sent.size)
    }

    @Test
    fun `the list shows it is loading until its first load ends, also when the wallet can't open`() = test {
        val opening = CompletableDeferred<Unit>()
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(requests.incomingRequests()).doSuspendableAnswer {
            opening.await()
            throw PaykitWalletClosedError()
        }

        val sut = PaymentRequestsViewModel(context, requests, allowances, walletService, pubkyRepo, clock)

        assertTrue(sut.uiState.value.isLoadingScreen)
        opening.complete(Unit)
        assertFalse(sut.uiState.value.isLoadingScreen)
        assertTrue(sut.uiState.value.items.isEmpty())
    }
}
