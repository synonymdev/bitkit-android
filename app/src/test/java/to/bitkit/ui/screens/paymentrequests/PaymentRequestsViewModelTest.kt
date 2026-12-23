package to.bitkit.ui.screens.paymentrequests

import android.content.Context
import com.synonym.paykit.RequestId
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.R
import to.bitkit.models.PubkyProfile
import to.bitkit.models.Toast
import to.bitkit.repositories.PubkyRepo
import to.bitkit.services.paykit.PaykitBitcoin
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitPaymentCheck
import to.bitkit.services.paykit.PaykitPaymentChecks
import to.bitkit.services.paykit.PaykitSentRequest
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.test.BaseUnitTest
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.utils.AppError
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

    private val context = mock<Context> { on { getString(any()) } doReturn "" }
    private val requests = mock<PaykitWalletRequests> {
        on { paying } doReturn MutableStateFlow(emptySet())
    }
    private val checks = mock<PaykitPaymentChecks>()
    private val backupStateVersion = MutableStateFlow(0L)
    private val publicKey = MutableStateFlow<String?>("pubkyowner")
    private val contactsLoadVersion = MutableStateFlow(0L)
    private val pubkyRepo = mock<PubkyRepo> {
        on { signIn } doReturn MutableStateFlow(null)
        on { backupStateVersion } doReturn backupStateVersion
        on { identityRefreshVersion } doReturn MutableStateFlow(0L)
        on { publicKey } doReturn publicKey
        on { contactsLoadVersion } doReturn contactsLoadVersion
    }
    private var nowMs = 0L
    private val clock = object : Clock {
        override fun now() = Instant.fromEpochMilliseconds(nowMs)
    }

    @Test
    fun `changes during the first load fold into one more load, which shows what it read`() = test {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        whenever(requests.changes).thenReturn(changes)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(pubkyRepo.isRingAdoptedIdentity()).thenReturn(false)
        whenever(checks.all()).thenReturn(emptyList())
        val firstRead = CompletableDeferred<Unit>()
        var reads = 0
        whenever(requests.sentRequests()).doSuspendableAnswer {
            if (++reads == 1) firstRead.await()
            if (reads == 1) emptyList() else listOf(SENT)
        }
        whenever(requests.incomingRequests()).thenReturn(emptyList())
        val sut = PaymentRequestsViewModel(context, testDispatcher, requests, checks, pubkyRepo, clock)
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
    fun `a load after a decline shows what it read, never the load still under way`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(pubkyRepo.isRingAdoptedIdentity()).thenReturn(false)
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
        val sut = PaymentRequestsViewModel(context, testDispatcher, requests, checks, pubkyRepo, clock)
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
        whenever(pubkyRepo.isRingAdoptedIdentity()).thenReturn(false)
        whenever(checks.all()).thenReturn(emptyList())
        whenever(requests.sentRequests()).thenReturn(emptyList())
        val paymentEnds = CompletableDeferred<Unit>()
        whenever(requests.incomingRequests()).doSuspendableAnswer {
            if (paying.value.isNotEmpty()) paymentEnds.await()
            listOf(if (paymentEnds.isCompleted) PAID else OPEN, OTHER)
        }
        val sut = PaymentRequestsViewModel(context, testDispatcher, requests, checks, pubkyRepo, clock)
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
    fun `a wallet closed by a sign-out or switch clears the requests and checks shown`() = test {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        whenever(requests.changes).thenReturn(changes)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(pubkyRepo.isRingAdoptedIdentity()).thenReturn(false)
        whenever(checks.all()).thenReturn(listOf(PaykitPaymentCheck(attemptId = "a", requestHash = "ab")))
        var isClosed = false
        whenever(requests.sentRequests()).thenReturn(listOf(SENT))
        whenever(requests.incomingRequests()).doSuspendableAnswer {
            if (isClosed) throw PaykitWalletClosedError()
            emptyList()
        }
        val sut = PaymentRequestsViewModel(context, testDispatcher, requests, checks, pubkyRepo, clock)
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
        whenever(checks.all()).thenReturn(emptyList())
        whenever(requests.sentRequests()).thenReturn(emptyList())
        whenever(requests.incomingRequests()).thenReturn(emptyList())

        whenever(pubkyRepo.isRingAdoptedIdentity()).thenReturn(false)
        val other = PaymentRequestsViewModel(context, testDispatcher, requests, checks, pubkyRepo, clock)
        advanceUntilIdle()
        assertFalse(other.uiState.value.isUnavailable)

        whenever(pubkyRepo.isRingAdoptedIdentity()).thenReturn(true)
        val ring = PaymentRequestsViewModel(context, testDispatcher, requests, checks, pubkyRepo, clock)
        advanceUntilIdle()
        assertTrue(ring.uiState.value.isUnavailable)
        assertTrue(ring.uiState.value.isIdentityChecked)
    }

    @Test
    fun `no payment or request is offered until the identity is checked`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(checks.all()).thenReturn(emptyList())
        whenever(requests.sentRequests()).thenReturn(emptyList())
        whenever(requests.incomingRequests()).thenReturn(emptyList())
        whenever(pubkyRepo.isRingAdoptedIdentity()).thenReturn(true)
        val initialized = CompletableDeferred<Unit>()
        whenever(pubkyRepo.awaitInitialization()).doSuspendableAnswer { initialized.await() }

        val sut = PaymentRequestsViewModel(context, testDispatcher, requests, checks, pubkyRepo, clock)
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
        whenever(checks.all()).thenReturn(emptyList())
        whenever(requests.sentRequests()).thenReturn(emptyList())
        whenever(requests.incomingRequests()).thenReturn(emptyList())
        whenever(pubkyRepo.isRingAdoptedIdentity()).thenReturn(true)

        val sut = PaymentRequestsViewModel(context, testDispatcher, requests, checks, pubkyRepo, clock)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.isUnavailable)

        // The teardown deleted the Ring keys and bumped the backup state.
        whenever(pubkyRepo.isRingAdoptedIdentity()).thenReturn(false)
        backupStateVersion.value = 1L
        advanceUntilIdle()
        assertFalse(sut.uiState.value.isUnavailable)
    }

    @Test
    fun `a sent request that expires moves to the past requests with the next load`() = test {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        whenever(requests.changes).thenReturn(changes)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(pubkyRepo.isRingAdoptedIdentity()).thenReturn(false)
        whenever(checks.all()).thenReturn(emptyList())
        whenever(requests.incomingRequests()).thenReturn(emptyList())
        whenever(requests.sentRequests()).thenReturn(listOf(SENT.copy(expiresAtMs = 1_000)))
        nowMs = 999
        val sut = PaymentRequestsViewModel(context, testDispatcher, requests, checks, pubkyRepo, clock)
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
        whenever(pubkyRepo.isRingAdoptedIdentity()).thenReturn(false)
        whenever(checks.all()).thenReturn(emptyList())
        whenever(requests.sentRequests()).thenReturn(emptyList())
        whenever(requests.incomingRequests()).thenReturn(listOf(OPEN))
        val declines = CompletableDeferred<Unit>()
        whenever(requests.decline(any())).doSuspendableAnswer { declines.await() }
        val sut = PaymentRequestsViewModel(context, testDispatcher, requests, checks, pubkyRepo, clock)
        advanceUntilIdle()

        val dismissal = async { sut.dismiss(OPEN) }
        runCurrent()
        assertTrue(sut.uiState.value.items.single().isBusy)
        assertFalse(sut.dismiss(OPEN))

        declines.completeExceptionally(AppError("offline"))
        assertFalse(dismissal.await())
        assertFalse(sut.uiState.value.items.single().isBusy)

        whenever(requests.decline(any())).thenReturn(Unit)
        assertTrue(sut.dismiss(OPEN))
    }

    @Test
    fun `a dismissal paykit refuses shows a retry hint`() = test {
        whenever(context.getString(R.string.other__try_again)).thenReturn("Please try again.")
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(pubkyRepo.isRingAdoptedIdentity()).thenReturn(false)
        whenever(requests.decline(any())).doSuspendableAnswer { throw WalletException.NeedsUser(mock<WalletFailure>()) }
        val sut = PaymentRequestsViewModel(context, testDispatcher, requests, checks, pubkyRepo, clock)
        val toasts = mutableListOf<Toast>()
        val collectJob = launch { ToastEventBus.events.collect { toasts.add(it) } }
        advanceUntilIdle()

        assertFalse(sut.dismiss(OPEN))
        advanceUntilIdle()

        assertEquals("Please try again.", toasts.single().description)
        collectJob.cancel()
    }

    @Test
    fun `there is nobody to ask without a profile or once no contact is listed`() = test {
        val contacts = MutableStateFlow(emptyList<PubkyProfile>())
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(pubkyRepo.contacts).thenReturn(contacts)
        whenever(pubkyRepo.isRingAdoptedIdentity()).thenReturn(false)
        val sut = PaymentRequestsViewModel(context, testDispatcher, requests, checks, pubkyRepo, clock)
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
}

// On an immediate main dispatcher, as the app's, init's collector loads before the constructor ends.
@OptIn(ExperimentalCoroutinesApi::class)
class PaymentRequestsViewModelImmediateTest : BaseUnitTest(UnconfinedTestDispatcher()) {
    private val context = mock<Context> { on { getString(any()) } doReturn "" }
    private val requests = mock<PaykitWalletRequests> {
        on { paying } doReturn MutableStateFlow(emptySet())
    }
    private val checks = mock<PaykitPaymentChecks>()
    private val backupStateVersion = MutableStateFlow(0L)
    private val pubkyRepo = mock<PubkyRepo> {
        on { signIn } doReturn MutableStateFlow(null)
        on { backupStateVersion } doReturn backupStateVersion
        on { identityRefreshVersion } doReturn MutableStateFlow(0L)
        on { publicKey } doReturn MutableStateFlow(null)
        on { contactsLoadVersion } doReturn MutableStateFlow(0L)
    }
    private val clock = Clock.System

    @Test
    fun `the first load runs while the view model is still being built`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(pubkyRepo.isRingAdoptedIdentity()).thenReturn(false)
        whenever(checks.all()).thenReturn(emptyList())
        whenever(requests.sentRequests()).thenReturn(listOf(PaykitSentRequest("id", "pubkypayer", 1uL, "", 0L)))
        whenever(requests.incomingRequests()).thenReturn(emptyList())

        val sut = PaymentRequestsViewModel(context, testDispatcher, requests, checks, pubkyRepo, clock)

        assertTrue(sut.uiState.value.hasLoaded)
        assertEquals(1, sut.uiState.value.sent.size)
    }

    @Test
    fun `the list shows it is loading until its first load ends, also when the wallet can't open`() = test {
        val opening = CompletableDeferred<Unit>()
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(pubkyRepo.isRingAdoptedIdentity()).thenReturn(false)
        whenever(requests.incomingRequests()).doSuspendableAnswer {
            opening.await()
            throw PaykitWalletClosedError()
        }

        val sut = PaymentRequestsViewModel(context, testDispatcher, requests, checks, pubkyRepo, clock)

        assertTrue(sut.uiState.value.isIdentityChecked)
        assertTrue(sut.uiState.value.isLoadingScreen)
        opening.complete(Unit)
        assertFalse(sut.uiState.value.isLoadingScreen)
        assertTrue(sut.uiState.value.items.isEmpty())
    }
}
