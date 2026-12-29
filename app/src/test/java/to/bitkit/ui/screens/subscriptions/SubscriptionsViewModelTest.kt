package to.bitkit.ui.screens.subscriptions

import android.content.Context
import androidx.lifecycle.viewModelScope
import app.cash.turbine.test
import com.synonym.paykit.RequestId
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.serialization.SerializationException
import org.junit.Test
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
import to.bitkit.repositories.PubkyRepo
import to.bitkit.services.paykit.PaykitActionsUnderWay
import to.bitkit.services.paykit.PaykitActionsUnderWay.Action
import to.bitkit.services.paykit.PaykitActionsUnderWay.Subject
import to.bitkit.services.paykit.PaykitBitcoin
import to.bitkit.services.paykit.PaykitFirstPayment
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitRecurringRead
import to.bitkit.services.paykit.PaykitRequestsError
import to.bitkit.services.paykit.PaykitSentRead
import to.bitkit.services.paykit.PaykitSentRequest
import to.bitkit.services.paykit.PaykitSubscriptionAcceptance
import to.bitkit.services.paykit.PaykitSubscriptionRole
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.services.paykit.SubscriptionFrequency
import to.bitkit.services.paykit.isReadingForList
import to.bitkit.services.paykit.isWithoutPaidWith
import to.bitkit.services.paykit.notListedError
import to.bitkit.services.paykit.pausedWalletError
import to.bitkit.services.paykit.stubRecurringForLists
import to.bitkit.services.paykit.stubSentForLists
import to.bitkit.test.BaseUnitTest
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.utils.AppError
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class SubscriptionsViewModelTest : BaseUnitTest() {
    companion object {
        /** The title and text of what isn't confirmed yet. */
        private val UNCONFIRMED = "Pending" to "Not confirmed yet"
    }

    private val context = mock<Context> { on { getString(any()) } doReturn "" }
    private val requestChanges = MutableSharedFlow<Unit>()
    private val storeVersion = MutableStateFlow(0L)

    /** When the lists are read, now if null. */
    private var readAt: Instant? = null
    private val clock = object : Clock {
        override fun now() = readAt ?: Clock.System.now()
    }

    private val requests = mock<PaykitWalletRequests> {
        on { changes } doReturn requestChanges
        on { storeVersion } doReturn storeVersion
        onBlocking { isWalletExpected() } doReturn false
        onBlocking { endSubscription(any()) } doReturn false
        onBlocking { cancelSubscription(any()) } doReturn false
        onBlocking { recurringSoFar() } doReturn PaykitRecurringRead(emptyList(), atMs = 0L)
        stubRecurringForLists(clock)
        stubSentForLists(clock)
    }
    private val actions = PaykitActionsUnderWay()
    private val pubkyRepo = mock<PubkyRepo> {
        on { namedContacts } doReturn MutableStateFlow(emptyList())
        onBlocking { isDeletingContact(any()) } doReturn false
    }

    private fun stubUnconfirmed() {
        whenever(context.getString(R.string.subscriptions__pending)).thenReturn(UNCONFIRMED.first)
        whenever(context.getString(R.string.subscriptions__unanswered_description)).thenReturn(UNCONFIRMED.second)
    }

    private fun incoming(id: Byte, status: PaykitIncomingRequest.Status, isSubscribed: Boolean) =
        PaykitIncomingRequest(
            id = RequestId(ByteArray(32) { 1 }, ByteArray(32) { id }),
            payee = "payee",
            amount = PaykitBitcoin.amount(1_000uL),
            note = "",
            createdAtMs = 0L,
            expiresAtMs = null,
            status = status,
            manualOnly = false,
            recurrence = SubscriptionFrequency.MONTHLY.recurrence(0L),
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

    private fun createSut() = SubscriptionsViewModel(
        context = context,
        requests = requests,
        actions = actions,
        pubkyRepo = pubkyRepo,
    )

    private fun SubscriptionsViewModel.subscription(id: String) = uiState.value.subscriptions.first { it.id == id }

    /** What the wallet has of [request] while it hasn't read all its records, as of now. */
    private suspend fun stubSoFar(request: PaykitIncomingRequest) {
        whenever(requests.recurringSoFar())
            .thenReturn(PaykitRecurringRead(listOf(request), Clock.System.now().toEpochMilliseconds()))
    }

    private suspend fun stubLoaded() {
        whenever(requests.recurringRequests()).thenReturn(listOf(running, proposal))
        whenever(requests.sentRequests()).thenReturn(listOf(sentSubscription, sentOnce))
    }

    @Test
    fun `loads subscriptions and leaves one-time requests out`() = test {
        stubLoaded()
        val sut = createSut()
        advanceUntilIdle()

        val state = sut.uiState.value
        assertEquals(listOf(running.key, proposal.key, sentSubscription.id), state.subscriptions.map { it.id })
        assertEquals(
            listOf(PaykitSubscriptionRole.Payer, PaykitSubscriptionRole.Payer, PaykitSubscriptionRole.Payee),
            state.subscriptions.map { it.role },
        )
        assertTrue(state.hasLoaded)
    }

    @Test
    fun `while a payment by hand comes first the subscriptions stay as they were`() = test {
        val payment = CompletableDeferred<Unit>()
        var listed = listOf(running)
        var isPaying = false
        whenever(requests.recurringRequests()).doSuspendableAnswer {
            if (isPaying && isReadingForList()) payment.await()
            listed
        }
        whenever(requests.sentRequests()).thenReturn(emptyList())
        val sut = createSut()
        advanceUntilIdle()
        val before = sut.uiState.value
        assertEquals(1, before.subscriptions.size)

        isPaying = true
        listed = listOf(running, proposal)
        requestChanges.emit(Unit)
        advanceUntilIdle()
        assertEquals(before, sut.uiState.value)

        payment.complete(Unit)
        advanceUntilIdle()
        assertEquals(2, sut.uiState.value.subscriptions.size)
    }

    @Test
    fun `a closed wallet shows nothing of the identity before`() = test {
        stubLoaded()
        val sut = createSut()
        advanceUntilIdle()

        whenever(requests.recurringRequests()).thenAnswer { throw PaykitWalletClosedError() }
        requestChanges.emit(Unit)
        advanceUntilIdle()

        assertTrue(sut.uiState.value.subscriptions.isEmpty())
    }

    @Test
    fun `a wallet that opens again keeps the subscriptions read last, and one with another store none`() = test {
        stubLoaded()
        whenever(requests.isWalletExpected()).thenReturn(true)
        val sut = createSut()
        advanceUntilIdle()
        val shown = sut.uiState.value.subscriptions
        assertTrue(shown.isNotEmpty())

        whenever(requests.recurringRequests()).thenAnswer { throw PaykitWalletClosedError() }
        requestChanges.emit(Unit)
        advanceUntilIdle()
        assertEquals(shown, sut.uiState.value.subscriptions)

        storeVersion.value++
        advanceUntilIdle()
        assertTrue(sut.uiState.value.subscriptions.isEmpty())
    }

    @Test
    fun `nothing counts as loaded until the wallet gave its subscriptions`() = test {
        whenever(requests.isWalletExpected()).thenReturn(true)
        whenever(requests.sentRequests()).thenReturn(emptyList())
        val notListed = notListedError()
        var error: Throwable? = PaykitWalletClosedError()
        whenever(requests.recurringRequests()).doSuspendableAnswer { error?.let { throw it } ?: emptyList() }
        val sut = createSut()
        advanceUntilIdle()
        assertFalse(sut.uiState.value.hasLoaded)

        for (next in listOf(notListed, PaykitWalletClosedError(), notListed)) {
            error = next
            requestChanges.emit(Unit)
            advanceUntilIdle()
            assertFalse(sut.uiState.value.hasLoaded, "$next")
        }

        error = null
        requestChanges.emit(Unit)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.hasLoaded)

        error = notListed
        requestChanges.emit(Unit)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.hasLoaded, "The wallet gave its list")

        error = PaykitWalletClosedError()
        requestChanges.emit(Unit)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.hasLoaded, "The same wallet opens again")

        storeVersion.value++
        advanceUntilIdle()
        assertFalse(sut.uiState.value.hasLoaded, "The next wallet's list isn't there yet")

        whenever(requests.isWalletExpected()).thenReturn(false)
        requestChanges.emit(Unit)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.hasLoaded, "No wallet opens after a sign-out")
    }

    /** The requests tell the lists to make that read again after a while. */
    @Test
    fun `a first read that failed doesn't count as loaded, unless no later one can work`() = test {
        whenever(requests.sentRequests()).thenReturn(emptyList())
        val failure = WalletException.RetryLater(mock<WalletFailure>())
        var error: Throwable? = failure
        whenever(requests.recurringRequests()).doSuspendableAnswer { error?.let { throw it } ?: listOf(running) }
        val sut = createSut()
        advanceUntilIdle()
        assertFalse(sut.uiState.value.hasLoaded)

        for (next in listOf(null, failure)) {
            error = next
            requestChanges.emit(Unit)
            advanceUntilIdle()
            assertEquals(listOf(running.key), sut.uiState.value.subscriptions.map { it.id })
            assertTrue(sut.uiState.value.hasLoaded, "$next")
        }

        for (lasting in listOf(PaykitRequestsError.WalletPaused(), SerializationException("damaged file"))) {
            storeVersion.value++
            error = lasting
            requestChanges.emit(Unit)
            advanceUntilIdle()
            assertTrue(sut.uiState.value.hasLoaded, "$lasting")
        }
    }

    @Test
    fun `subscriptions show before the wallet read all its records, which then count as loaded`() = test {
        whenever(requests.isWalletExpected()).thenReturn(true)
        stubLoaded()
        whenever(requests.recurringRequests()).thenAnswer { throw PaykitRequestsError.RecordsNotListed() }
        val notListed = notListedError()
        whenever(requests.endSubscription(running.id)).thenAnswer { throw notListed }
        val sut = createSut()
        advanceUntilIdle()
        assertFalse(sut.uiState.value.hasLoaded)
        assertEquals(listOf(sentSubscription.id), sut.uiState.value.subscriptions.map { it.id })

        stubSoFar(running)
        requestChanges.emit(Unit)
        advanceUntilIdle()
        assertFalse(sut.uiState.value.hasLoaded)
        assertEquals(listOf(running.key, sentSubscription.id), sut.uiState.value.subscriptions.map { it.id })

        assertEquals(notListed, sut.cancel(sut.subscription(running.key))?.exceptionOrNull(), "The wallet's own answer")

        doReturn(listOf(running, proposal)).whenever(requests).recurringRequests()
        requestChanges.emit(Unit)
        advanceUntilIdle()
        assertTrue(sut.uiState.value.hasLoaded)
        assertEquals(3, sut.uiState.value.subscriptions.size)
    }

    @Test
    fun `a proposal past its expiry looks expired once a whole list gave it, and stays so`() = test {
        val received = proposal.copy(expiresAtMs = 1L)
        val sent = sentSubscription.copy(expiresAtMs = 1L)
        whenever(requests.isWalletExpected()).thenReturn(true)
        whenever(requests.recurringRequests()).thenAnswer { throw PaykitRequestsError.RecordsNotListed() }
        stubSoFar(received.copy(mayBeBehind = true))
        whenever(requests.sentRequests()).thenReturn(listOf(sent))
        val sut = createSut()
        fun expired() = sut.uiState.value.subscriptions.map { it.isExpired(Clock.System.now()) }
        advanceUntilIdle()
        assertEquals(listOf(false, true), expired())
        requestChanges.emit(Unit)
        advanceUntilIdle()
        assertEquals(listOf(false, true), expired())

        doReturn(listOf(received)).whenever(requests).recurringRequests()
        requestChanges.emit(Unit)
        advanceUntilIdle()
        assertEquals(listOf(true, true), expired())

        stubSoFar(received)
        whenever(requests.recurringRequests()).thenAnswer { throw PaykitRequestsError.RecordsNotListed() }
        requestChanges.emit(Unit)
        advanceUntilIdle()
        assertEquals(listOf(true, true), expired())
    }

    @Test
    fun `whether a proposal expired is what the wallet says of it so far, not what the screen showed before`() = test {
        // As a restored one.
        val received = proposal.copy(status = PaykitIncomingRequest.Status.HELD, expiresAtMs = 1L)
        whenever(requests.isWalletExpected()).thenReturn(true)
        whenever(requests.recurringRequests()).thenAnswer { throw PaykitRequestsError.RecordsNotListed() }
        whenever(requests.sentRequests()).thenReturn(emptyList())
        val sut = createSut()
        advanceUntilIdle()
        val hadExpired = PaykitRecurringRead(listOf(received), atMs = 1L) to true
        val reads = listOf(
            hadExpired,
            // Only by a clock that was ahead.
            PaykitRecurringRead(listOf(received.copy(mayBeBehind = true)), atMs = 1L) to false,
            hadExpired,
            // The list is whole by now, and was read before the deadline.
            PaykitRecurringRead(listOf(received), atMs = 0L) to false,
        )
        reads.forEachIndexed { index, (read, isExpired) ->
            whenever(requests.recurringSoFar()).thenReturn(read)
            val fresh = createSut()
            requestChanges.emit(Unit)
            advanceUntilIdle()
            for (screen in listOf(fresh, sut)) {
                val shown = screen.uiState.value.subscriptions.single()
                assertEquals(isExpired, shown.isExpired(Clock.System.now()), "Read $index, fresh: ${screen === fresh}")
            }
        }
    }

    /** A record still to come may say that it was accepted. */
    @Test
    fun `a proposal read last before its expiry doesn't look expired while the wallet doesn't answer`() = test {
        val received = proposal.copy(expiresAtMs = 1L)
        val sent = sentSubscription.copy(expiresAtMs = 1L)
        whenever(requests.recurringRequests()).doSuspendableAnswer { awaitCancellation() }
        for ((atMs, isExpired) in listOf(0L to false, 1L to true)) {
            whenever(requests.lastSubscriptions())
                .thenReturn(PaykitRecurringRead(listOf(received), atMs) to PaykitSentRead(listOf(sent), atMs))
            val sut = createSut()
            advanceUntilIdle()
            val now = Clock.System.now()
            assertEquals(listOf(isExpired, isExpired), sut.uiState.value.subscriptions.map { it.isExpired(now) })
        }
    }

    /** The list of what contacts ask of the user says nothing of it. */
    @Test
    fun `a sent proposal looks expired only by its own read, once that looked for its record`() = test {
        val sent = sentSubscription.copy(expiresAtMs = 1L)
        doReturn(PaykitRecurringRead(emptyList(), atMs = 1L)).whenever(requests).recurringForLists()
        doReturn(PaykitSentRead(listOf(sent), atMs = 0L)).whenever(requests).sentForLists()
        whenever(requests.isWalletExpected()).thenReturn(true)
        val notListed = notListedError()
        for (isListWhole in listOf(true, false)) {
            if (!isListWhole) doAnswer { throw notListed }.whenever(requests).recurringForLists()
            doReturn(PaykitSentRead(listOf(sent), atMs = 0L)).whenever(requests).sentForLists()
            val sut = createSut()
            fun shown() = sut.uiState.value.subscriptions.single()
            advanceUntilIdle()
            val now = Clock.System.now()
            assertFalse(shown().isExpired(now), "Read before that, whole: $isListWhole")
            assertFalse(shown().canCancel(now))

            val reads = listOf(sent.copy(isRecordUnloaded = true) to false, sent to true)
            for ((read, isExpired) in reads) {
                doReturn(PaykitSentRead(listOf(read), atMs = 1L)).whenever(requests).sentForLists()
                requestChanges.emit(Unit)
                advanceUntilIdle()
                assertEquals(isExpired, shown().isExpired(now), "Whole: $isListWhole")
            }
        }
    }

    @Test
    fun `a proposal that expires after a whole list doesn't look expired before the next one`() = test {
        val received = proposal.copy(expiresAtMs = 1L)
        val sent = sentSubscription.copy(expiresAtMs = 1L)
        whenever(requests.isWalletExpected()).thenReturn(true)
        whenever(requests.recurringRequests()).thenReturn(listOf(received))
        stubSoFar(received.copy(mayBeBehind = true))
        whenever(requests.sentRequests()).thenReturn(listOf(sent))
        readAt = Instant.fromEpochMilliseconds(0)
        val sut = createSut()
        fun shown() = sut.uiState.value.subscriptions
        advanceUntilIdle()
        val now = Clock.System.now()
        assertTrue(sut.uiState.value.hasLoaded)
        assertEquals(listOf(false, false), shown().map { it.isExpired(now) })
        assertFalse(shown().any { it.isProposalActionable(now) || it.canCancel(now) })

        doAnswer { throw PaykitRequestsError.RecordsNotListed() }.whenever(requests).recurringRequests()
        requestChanges.emit(Unit)
        advanceUntilIdle()
        assertEquals(listOf(false, false), shown().map { it.isExpired(now) })

        readAt = null
        doReturn(listOf(received)).whenever(requests).recurringRequests()
        requestChanges.emit(Unit)
        advanceUntilIdle()
        assertEquals(listOf(true, true), shown().map { it.isExpired(now) })
    }

    @Test
    fun `a cancel refused as another phone goes on with the wallet says so`() = test {
        whenever(context.getString(R.string.subscriptions__phone_paused_title)).thenReturn("Paused")
        whenever(context.getString(R.string.subscriptions__phone_paused_description)).thenReturn("Another phone")
        stubLoaded()
        val paused = pausedWalletError()
        whenever(requests.cancelSubscription(sentSubscription.id)).thenAnswer { throw paused }
        val sut = createSut()
        advanceUntilIdle()

        ToastEventBus.events.test {
            assertTrue(sut.cancel(sut.subscription(sentSubscription.id))?.isFailure == true)
            assertEquals("Paused" to "Another phone", awaitItem().let { it.title to it.description })
        }
    }

    @Test
    fun `subscribing returns the payment due now`() = test {
        stubLoaded()
        val accepted = PaykitSubscriptionAcceptance.Sent(PaykitFirstPayment(running))
        whenever(requests.subscribe(proposal)).thenReturn(accepted)
        val sut = createSut()
        advanceUntilIdle()

        assertEquals(accepted, sut.subscribe(sut.subscription(proposal.key))?.getOrThrow())
    }

    @Test
    fun `the read that tells whether subscribing changed anything asks for no payments`() = test {
        stubLoaded()
        val reads = mutableListOf<Pair<Boolean, Boolean>>()
        doSuspendableAnswer {
            reads += isReadingForList() to isWithoutPaidWith()
            PaykitRecurringRead(listOf(running, proposal), atMs = 0L)
        }.whenever(requests).recurringForLists()
        val accepted = PaykitSubscriptionAcceptance.Sent(PaykitFirstPayment(running))
        whenever(requests.subscribe(proposal)).thenReturn(accepted)
        val sut = createSut()
        advanceUntilIdle()
        reads.clear()

        // The screen opens the first payment once this returns.
        assertEquals(accepted, sut.subscribe(sut.subscription(proposal.key))?.getOrThrow())

        assertEquals(listOf(false to true), reads)
    }

    @Test
    fun `nothing is accepted while the profile is being deleted, which is asked once the acceptance is under way`() =
        test {
            whenever(context.getString(R.string.common__error)).thenReturn("Oops")
            whenever(context.getString(R.string.other__try_again)).thenReturn("Try again")
            stubLoaded()
            whenever(requests.subscribe(proposal)).thenReturn(PaykitSubscriptionAcceptance.Sent(null))
            val sut = createSut()
            advanceUntilIdle()
            var isDeleting = true
            val seen = mutableListOf<Set<String>>()
            whenever(pubkyRepo.isDeletingProfile()).thenAnswer {
                seen += actions.accepting()
                isDeleting
            }

            ToastEventBus.events.test {
                assertTrue(sut.subscribe(sut.subscription(proposal.key))?.isFailure == true)
                assertEquals("Oops" to "Try again", awaitItem().let { it.title to it.description })
            }
            assertEquals(listOf(setOf(proposal.key)), seen)
            verify(requests, never()).subscribe(any())
            assertEquals(emptySet(), actions.accepting())

            isDeleting = false
            assertTrue(sut.subscribe(sut.subscription(proposal.key))?.isSuccess == true)
        }

    @Test
    fun `nothing of a contact is accepted while it is being deleted, asked once the acceptance is under way`() = test {
        stubLoaded()
        whenever(requests.subscribe(proposal)).thenReturn(PaykitSubscriptionAcceptance.Sent(null))
        val sut = createSut()
        advanceUntilIdle()
        val contact = sut.subscription(proposal.key).counterparty
        val seen = mutableListOf<Set<String>>()
        whenever(pubkyRepo.isDeletingContact(contact)).thenAnswer {
            seen += actions.accepting()
            true
        }

        assertTrue(sut.subscribe(sut.subscription(proposal.key))?.isFailure == true)
        assertEquals(listOf(setOf(proposal.key)), seen)
        verify(requests, never()).subscribe(any())
        assertEquals(emptySet(), actions.accepting())

        whenever(pubkyRepo.isDeletingContact(contact)).thenReturn(false)
        assertTrue(sut.subscribe(sut.subscription(proposal.key))?.isSuccess == true)
    }

    @Test
    fun `ending a subscription goes on while the profile is being deleted`() = test {
        stubLoaded()
        whenever(pubkyRepo.isDeletingProfile()).thenReturn(true)
        val sut = createSut()
        advanceUntilIdle()

        assertTrue(sut.cancel(sut.subscription(running.key))?.isSuccess == true)
    }

    @Test
    fun `an acceptance kept for later waits for no list, and says that it isn't confirmed unless its sheet closed`() =
        test {
            stubUnconfirmed()
            stubLoaded()
            whenever(requests.subscribe(proposal)).thenReturn(PaykitSubscriptionAcceptance.Kept)
            val sut = createSut()
            advanceUntilIdle()
            val shown = sut.uiState.value
            whenever(requests.recurringRequests()).doSuspendableAnswer { awaitCancellation() }

            for (isShown in listOf(true, false)) {
                ToastEventBus.events.test {
                    val subscribing = backgroundScope.async {
                        sut.subscribe(sut.subscription(proposal.key)) { isShown }
                    }
                    advanceUntilIdle()

                    assertTrue(subscribing.isCompleted)
                    assertEquals(PaykitSubscriptionAcceptance.Kept, subscribing.await()?.getOrThrow())
                    if (isShown) assertEquals(UNCONFIRMED, awaitItem().let { it.title to it.description })
                    expectNoEvents()
                }
                assertEquals(shown, sut.uiState.value)
                actions.reset()
            }
        }

    @Test
    fun `a cancel kept for later is told once, for a subscription the user pays and one they created`() = test {
        stubUnconfirmed()
        stubLoaded()
        whenever(requests.endSubscription(running.id)).thenReturn(true)
        whenever(requests.cancelSubscription(sentSubscription.id)).thenReturn(true)
        val sut = createSut()
        advanceUntilIdle()

        for (id in listOf(running.key, sentSubscription.id)) {
            ToastEventBus.events.test {
                assertTrue(sut.cancel(sut.subscription(id))?.isSuccess == true)
                val told = awaitItem()
                assertEquals(UNCONFIRMED, told.title to told.description)
                assertEquals("PaymentRequestUnconfirmedToast", told.testTag)
                sut.tellUnconfirmed(Subject.Subscription(id))
                expectNoEvents()
            }
        }
    }

    @Test
    fun `an acceptance that is told as unconfirmed and then fails says so once more`() = test {
        stubUnconfirmed()
        whenever(context.getString(R.string.common__error)).thenReturn("Oops")
        stubLoaded()
        val answer = CompletableDeferred<PaykitSubscriptionAcceptance>()
        whenever(requests.subscribe(proposal)).doSuspendableAnswer { answer.await() }
        val sut = createSut()
        advanceUntilIdle()
        ToastEventBus.events.test {
            backgroundScope.launch { sut.subscribe(sut.subscription(proposal.key)) }
            advanceUntilIdle()
            repeat(2) { sut.tellUnconfirmed(Subject.Subscription(proposal.key)) }
            assertEquals(UNCONFIRMED, awaitItem().let { it.title to it.description })
            expectNoEvents()

            answer.completeExceptionally(AppError("Refused"))
            advanceUntilIdle()
            assertEquals("Oops", awaitItem().title)
            expectNoEvents()
        }
    }

    @Test
    fun `a sheet opened again answers nothing while the first answer is under way, and can once it failed`() = test {
        stubLoaded()
        var answer = CompletableDeferred<PaykitSubscriptionAcceptance>()
        whenever(requests.subscribe(proposal)).doSuspendableAnswer { answer.await() }
        val first = createSut()
        advanceUntilIdle()
        val subscribing = backgroundScope.async { first.subscribe(first.subscription(proposal.key)) }
        advanceUntilIdle()

        val again = createSut()
        advanceUntilIdle()
        val shown = again.subscription(proposal.key)
        assertEquals(mapOf<Subject, Action>(Subject.Subscription(proposal.key) to Action.ACCEPT), again.underWay.value)
        assertNull(again.subscribe(shown))
        assertNull(again.cancel(shown))
        assertTrue(again.cancel(again.subscription(running.key))?.isSuccess == true, "Another one can go on")

        answer.completeExceptionally(AppError("Refused"))
        advanceUntilIdle()
        assertTrue(subscribing.await()?.isFailure == true)
        answer = CompletableDeferred(PaykitSubscriptionAcceptance.Sent(null))
        assertTrue(again.subscribe(shown)?.isSuccess == true)
        verify(requests, times(2)).subscribe(proposal)
        verify(requests, never()).endSubscription(proposal.id)
    }

    @Test
    fun `a kept acceptance is made once until the feed was read, and a listed one is over at once`() = test {
        stubLoaded()
        var acceptance: PaykitSubscriptionAcceptance = PaykitSubscriptionAcceptance.Kept
        whenever(requests.subscribe(proposal)).doSuspendableAnswer { acceptance }
        whenever(requests.recurringRequests()).doSuspendableAnswer {
            listOf(running, proposal.copy(isSubscribed = acceptance != PaykitSubscriptionAcceptance.Kept))
        }
        val sut = createSut()
        advanceUntilIdle()
        val shown = sut.subscription(proposal.key)

        sut.subscribe(shown)
        advanceUntilIdle()
        assertNull(sut.subscribe(shown))
        verify(requests).subscribe(proposal)

        actions.feedWasRead(actions.feedReadBegins())
        assertTrue(sut.underWay.value.isEmpty())

        acceptance = PaykitSubscriptionAcceptance.Sent(null)
        assertTrue(sut.subscribe(shown)?.isSuccess == true)
        assertTrue(sut.underWay.value.isEmpty())
    }

    @Test
    fun `a screen shows the subscriptions read last until the wallet gives its lists`() = test {
        stubLoaded()
        whenever(requests.lastSubscriptions()).thenReturn(
            PaykitRecurringRead(listOf(proposal), atMs = 0L) to
                PaykitSentRead(listOf(sentSubscription, sentOnce), atMs = 0L),
        )
        val listed = CompletableDeferred<Unit>()
        whenever(requests.recurringRequests()).doSuspendableAnswer {
            listed.await()
            listOf(running)
        }
        whenever(requests.subscribe(proposal)).thenReturn(PaykitSubscriptionAcceptance.Kept)

        val sut = createSut()
        advanceUntilIdle()

        assertEquals(listOf(proposal.key, sentSubscription.id), sut.uiState.value.subscriptions.map { it.id })
        assertFalse(sut.uiState.value.hasLoaded, "One that isn't listed isn't gone yet")
        assertTrue(sut.subscribe(sut.subscription(proposal.key))?.isSuccess == true)

        listed.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf(running.key, sentSubscription.id), sut.uiState.value.subscriptions.map { it.id })
        assertTrue(sut.uiState.value.hasLoaded)
    }

    @Test
    fun `subscribing finishes after its sheet closed`() = test {
        stubLoaded()
        val gate = CompletableDeferred<Unit>()
        var isAccepted = false
        whenever(requests.subscribe(proposal)).doSuspendableAnswer {
            gate.await()
            isAccepted = true
            PaykitSubscriptionAcceptance.Sent(null)
        }
        val sut = createSut()
        advanceUntilIdle()
        val subscribing = backgroundScope.launch { sut.subscribe(sut.subscription(proposal.key)) }
        advanceUntilIdle()

        subscribing.cancel()
        sut.viewModelScope.cancel()
        gate.complete(Unit)
        advanceUntilIdle()

        assertTrue(isAccepted)
        verify(requests, times(2)).recurringRequests()
    }

    @Test
    fun `cancelling a subscription it pays declines it`() = test {
        stubLoaded()
        val sut = createSut()
        advanceUntilIdle()

        assertTrue(sut.cancel(sut.subscription(running.key))?.isSuccess == true)

        verify(requests).endSubscription(running.id)
    }

    @Test
    fun `cancelling a created subscription withdraws it`() = test {
        stubLoaded()
        val sut = createSut()
        advanceUntilIdle()

        assertTrue(sut.cancel(sut.subscription(sentSubscription.id))?.isSuccess == true)

        verify(requests).cancelSubscription(sentSubscription.id)
    }

    @Test
    fun `a cancel finishes and reloads after its sheet closed`() = test {
        stubLoaded()
        val gate = CompletableDeferred<Unit>()
        var isCanceled = false
        whenever(requests.endSubscription(running.id)).doSuspendableAnswer {
            gate.await()
            isCanceled = true
            false
        }
        val sut = createSut()
        advanceUntilIdle()
        val canceling = backgroundScope.launch { sut.cancel(sut.subscription(running.key)) }
        advanceUntilIdle()

        canceling.cancel()
        sut.viewModelScope.cancel()
        gate.complete(Unit)
        advanceUntilIdle()

        assertTrue(isCanceled)
        verify(requests, times(2)).recurringRequests()
    }

    @Test
    fun `whether a cancel shows in the list is read at once, also while a payment by hand comes first`() = test {
        stubLoaded()
        val sut = createSut()
        advanceUntilIdle()
        whenever(requests.recurringRequests()).doSuspendableAnswer {
            if (isReadingForList()) awaitCancellation()
            emptyList()
        }

        val canceling = backgroundScope.launch { sut.cancel(sut.subscription(running.key)) }
        advanceUntilIdle()

        assertTrue(canceling.isCompleted)
        assertEquals(listOf(sentSubscription.id), sut.uiState.value.subscriptions.map { it.id })
    }

    @Test
    fun `a cancel that fails once its identity signed out tells the next one nothing`() = test {
        stubLoaded()
        val answer = CompletableDeferred<Unit>()
        whenever(requests.endSubscription(running.id)).doSuspendableAnswer {
            answer.await()
            false
        }
        val sut = createSut()
        advanceUntilIdle()
        val canceling = backgroundScope.async { sut.cancel(sut.subscription(running.key)) }
        advanceUntilIdle()

        ToastEventBus.events.test {
            actions.reset()
            answer.completeExceptionally(AppError("Closed"))
            advanceUntilIdle()

            assertTrue(canceling.await()?.isFailure == true)
            expectNoEvents()
        }
    }

    @Test
    fun `a failed cancel is a failure and shows a retry hint, never Paykit's own text`() = test {
        whenever(context.getString(R.string.other__try_again)).thenReturn("Please try again.")
        whenever(context.getString(R.string.common__error)).thenReturn("Oops")
        stubLoaded()
        whenever(requests.cancelSubscription(sentSubscription.id))
            .thenAnswer { throw WalletException.InvalidInput("raw detail") }
        val sut = createSut()
        advanceUntilIdle()

        ToastEventBus.events.test {
            assertTrue(sut.cancel(sut.subscription(sentSubscription.id))?.isFailure == true)
            assertEquals("Oops" to "Please try again.", awaitItem().let { it.title to it.description })
        }
    }
}
