package to.bitkit.ui.screens.paymentrequests

import app.cash.turbine.test
import com.synonym.paykit.AllowanceStatus
import com.synonym.paykit.Amount
import com.synonym.paykit.BillingPeriod
import com.synonym.paykit.OneTimeRequestStatus
import com.synonym.paykit.PaymentRefusal
import com.synonym.paykit.RefusalKind
import com.synonym.paykit.RequestId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import org.junit.Test
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.stub
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.mockito.stubbing.Answer
import to.bitkit.data.backup.PaykitWalletBackupStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.services.paykit.PaykitAllowance
import to.bitkit.services.paykit.PaykitBitcoin
import to.bitkit.services.paykit.PaykitDestination
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitListedAllowances
import to.bitkit.services.paykit.PaykitListedProposals
import to.bitkit.services.paykit.PaykitOffer
import to.bitkit.services.paykit.PaykitOfferList
import to.bitkit.services.paykit.PaykitPaymentCheck
import to.bitkit.services.paykit.PaykitReceivedRead
import to.bitkit.services.paykit.PaykitRequestNotifications
import to.bitkit.services.paykit.PaykitRequestsError
import to.bitkit.services.paykit.PaykitSubscription
import to.bitkit.services.paykit.PaykitWalletAllowances
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.services.paykit.SubscriptionFrequency
import to.bitkit.services.paykit.doubtSinceLoss
import to.bitkit.services.paykit.isReadingForList
import to.bitkit.services.paykit.isWithoutPaidWith
import to.bitkit.services.paykit.stubRecurringForLists
import to.bitkit.services.paykit.toSubscription
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.memoryKeychain
import to.bitkit.utils.AppError
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PaymentRequestPresenterTest : BaseUnitTest() {
    companion object {
        /** The JVM class holding Paykit's top-level functions, which Kotlin cannot name. */
        private const val PAYKIT_FUNCTIONS_CLASS = "com.synonym.paykit.PaykitKt"

        private const val ALICE = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        private const val BOB = "pubky8pinxras7ttb4i1bix6bgnpy9n3fqn9i9o4pg7stpmu5m7qyh4co"
    }

    private val paying = MutableStateFlow(emptySet<String>())
    private val dismissed = MutableStateFlow<List<String>>(emptyList())
    private var hasAllRecurring = true

    // What the lists leave out, as of a blocked contact.
    private var hidden = emptySet<String>()
    private val requests = mock<PaykitWalletRequests> {
        on { paying } doReturn paying
        on { dismissed } doReturn dismissed
        onBlocking { destinations(any(), anyOrNull()) } doReturn emptyList()
        onBlocking { periodDestinations(any()) } doReturn emptyList()
        onBlocking { recurringRequests() } doReturn emptyList()
        onBlocking { incomingRequests() } doReturn emptyList()
        onBlocking { incomingRead() } doSuspendableAnswer {
            val read = PaykitReceivedRead((it.mock as PaykitWalletRequests).incomingRequests(), hasAll = true)
            PaykitReceivedRead(read.requests, read.hasAll, read.listed + hidden, blocked = hidden)
        }
        onBlocking { listedKeys() } doReturn emptySet()
        stubRecurringForLists(hidden = { hidden }) { hasAllRecurring }
    }
    private var listedAsks = emptyList<PaykitAllowance>()
    private val allowances = mock<PaykitWalletAllowances> {
        onBlocking { allowances(any()) } doAnswer { listedAsks }
        onBlocking { listed() } doAnswer { PaykitListedAllowances(listedAsks, hasAll = true) }
    }
    private var stored: String? = null
    private val keychain = mock<Keychain> {
        on { loadString(any()) } doAnswer { stored }
        onBlocking { upsertString(any(), any()) } doAnswer { stored = it.getArgument(1) }
    }
    private var walletBackup = PaykitWalletBackupStore(memoryKeychain(), Json)
    private var identity: String? = ALICE
    private var posted = emptySet<String>()
    private var postedOffers = emptySet<String>()
    private val notifications = mock<PaykitRequestNotifications> {
        on { posted() } doAnswer { posted }
        on { postedOffers() } doAnswer { postedOffers }
        on { removeSettledOffers(any(), any()) } doAnswer {
            postedOffers -= it.getArgument<Set<String>>(0).filter(it.getArgument<PaykitOfferList>(1)::isOver).toSet()
        }
    }

    private var checks: List<PaykitPaymentCheck>? = emptyList()

    private fun presenter() = PaymentRequestPresenter(
        requests = requests,
        allowances = allowances,
        shownRequests = PaykitShownRequests(keychain, testDispatcher),
        walletBackup = walletBackup,
        ioDispatcher = testDispatcher,
        checks = { checkNotNull(checks) { "unreadable" } },
        notifications = notifications,
        identity = { identity },
    )

    @Test
    fun `a wipe waits out a mark under way, so nothing is saved after it`() = wipeWaitsFor { markShown(payable()) }

    @Test
    fun `each read takes away the notifications of settled requests, but not of one that came during it`() = test {
        val incoming = listOf(payable(), payable(2))
        whenever(requests.isSynced).thenReturn(false)
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(requests.incomingRequests()).thenAnswer {
            posted = setOf("1", "2")
            incoming
        }
        whenever(requests.recurringRequests()).thenAnswer {
            posted += "3"
            emptyList<PaykitIncomingRequest>()
        }
        val sut = presenter()

        // Before the feed was read, the store may not have the notified request yet.
        sut.presentNext({ false }) { _, _ -> }
        verify(notifications, never()).removeSettled(any(), any())

        whenever(requests.isSynced).thenReturn(true)
        posted = setOf("1")
        whenever(notifications.postedInsufficientBalance()).thenThrow(IllegalStateException("no manager"))
        sut.presentNext({ false }) { _, _ -> }
        verify(notifications).removeSettled(setOf("1"), incoming)

        // One that can't be read may be the notified one, but a request says nothing of a subscription's payment.
        clearInvocations(notifications)
        val reminder = due(1uL).key
        whenever(requests.listedKeys()).thenReturn(null)
        for (hasAll in listOf(true, false)) {
            hasAllRecurring = hasAll
            posted = setOf("2", reminder)
            sut.presentNext({ false }) { _, _ -> }
        }
        verify(notifications).removeSettled(setOf(reminder), emptyList())
        verify(notifications, times(1)).removeSettled(any(), any())

        // One that was read says itself that it is settled, but not one that is only left from an earlier read.
        val paid = payable(3).copy(status = PaykitIncomingRequest.Status.PAID)
        val unread = payable(4).copy(isUnread = true)
        whenever(requests.incomingRequests()).thenReturn(listOf(paid, unread))
        posted = setOf("2", paid.key, unread.key)
        sut.presentNext({ false }) { _, _ -> }
        verify(notifications).removeSettled(setOf(paid.key), listOf(paid, unread))
        verify(notifications, times(2)).removeSettled(any(), any())

        // It can be read by the time the keys are asked for, which the next check goes by.
        whenever(requests.listedKeys()).thenReturn(setOf(paid.key, unread.key))
        posted = setOf("2", unread.key)
        sut.presentNext({ false }) { _, _ -> }
        verify(notifications).removeSettled(setOf("2"), listOf(paid, unread))
        verify(notifications, times(3)).removeSettled(any(), any())
    }

    @Test
    fun `the reminder of a settled payment goes though the requests can't be read, and one of a due one stays`() =
        test {
            whenever(requests.isSynced).thenReturn(true)
            whenever(requests.incomingRequests()).thenAnswer { throw PaykitRequestsError.RecordsNotListed() }
            val due = due(1uL)
            // A payment may have gone out for this one, though Paykit lists it as due.
            val warned = due(2uL)
            whenever(requests.recurringRequests()).thenAnswer { listOf(subscribed(due, warned)) }
            checks = listOf(check(warned))
            posted = setOf(due.key, warned.key, due(3uL).key, "1")

            presenter().presentNext({ true }) { _, _ -> }

            verify(notifications).removeSettled(setOf(due.key, warned.key, due(3uL).key), listOf(due))
            verify(notifications, times(1)).removeSettled(any(), any())
        }

    @Test
    fun `the reminder of a settled payment goes though another subscription can't be read`() = test {
        whenever(requests.isSynced).thenReturn(true)
        hasAllRecurring = false
        val due = due(1uL)
        val unread = proposal(8).copy(isUnread = true)
        whenever(requests.recurringRequests()).thenAnswer { listOf(subscribed(due), unread) }
        val left = PaykitIncomingRequest.key(unread.id, BillingPeriod(1uL, 2uL))
        posted = setOf(due.key, due(2uL).key, left)

        presenter().presentNext({ true }) { _, _ -> }

        verify(notifications).removeSettled(setOf(due.key, due(2uL).key), listOf(due))
        verify(notifications, times(1)).removeSettled(any(), any())
    }

    @Test
    fun `what a blocked contact asked for loses its notifications though other records can't be read`() = test {
        whenever(requests.isSynced).thenReturn(true)
        whenever(requests.listedKeys()).thenReturn(null)
        hasAllRecurring = false
        val (request, proposal, subscribed) = listOf(payable(2), proposal(3), due(1uL))
        hidden = setOf(request, proposal, subscribed).map { PaykitIncomingRequest.key(it.id) }.toSet()
        posted = setOf(request.key, subscribed.key, "4")
        whenever(notifications.postedInsufficientBalance()).thenReturn(setOf(request.key, "4"))
        postedOffers = setOf("subscription:${proposal.key}", "subscription:5")

        presenter().presentNext({ true }) { _, _ -> }

        verify(notifications).removeSettled(setOf(request.key), emptyList())
        verify(notifications).removeSettled(setOf(subscribed.key), emptyList())
        verify(notifications).removeSettledInsufficientBalance(setOf(request.key), emptyList(), hidden)
        verify(notifications, times(2)).removeSettled(any(), any())
        assertEquals(setOf("subscription:5"), postedOffers)
    }

    @Test
    fun `a request opens and what is settled loses its notification though the subscriptions can't be read`() = test {
        whenever(requests.isSynced).thenReturn(true)
        whenever(requests.recurringRequests()).thenAnswer { throw PaykitRequestsError.RecordsNotListed() }
        whenever(requests.listedKeys()).thenAnswer { throw PaykitRequestsError.RecordsNotListed() }
        val paid = payable(2, PaykitIncomingRequest.Status.PAID)
        whenever(requests.incomingRequests()).thenReturn(listOf(paid))
        posted = setOf(paid.key, "3", due(1uL).key)
        val subscription = "subscription:${proposal().key}"
        postedOffers = setOf(subscription, "allowance:4")
        val opened = mutableListOf<PaykitNextToOpen>()
        val sut = presenter()

        sut.presentNext(areAllowancesOn = { false }, { true }) { opened += it }
        verify(notifications).removeSettled(setOf(paid.key), listOf(paid))
        verify(notifications, times(1)).removeSettled(any(), any())
        assertEquals(setOf(subscription), postedOffers)

        // One tapped that is gone by now holds up no other.
        val request = payable()
        whenever(requests.incomingRequests()).thenReturn(listOf(request))
        sut.open("3")
        sut.presentNext(areAllowancesOn = { true }, { true }) { opened += it }
        assertEquals(listOf<PaykitNextToOpen>(PaykitNextToOpen.Request(request, emptyList())), opened)
    }

    @Test
    fun `an offer of one kind loses its notification though a tapped one of the other can't be read`() = test {
        whenever(requests.isSynced).thenReturn(true)
        whenever(requests.listedProposals()).doSuspendableAnswer { awaitCancellation() }
        val accepted = proposal().copy(isSubscribed = true)
        whenever(requests.recurringRequests()).thenReturn(listOf(accepted))
        whenever(allowances.listed()).doSuspendableAnswer { awaitCancellation() }
        val answered = setOf("subscription:${accepted.key}", "allowance:4")
        postedOffers = answered
        val sut = presenter()

        sut.open("allowance:4")
        sut.presentNext(areAllowancesOn = { true }, { true }) {}
        assertEquals(setOf("allowance:4"), postedOffers)

        // They are off by the time the subscriptions are given up.
        postedOffers = answered
        sut.open("subscription:${accepted.key}")
        sut.presentNext(areAllowancesOn = { false }, { true }) {}
        assertEquals(setOf("subscription:${accepted.key}"), postedOffers)
    }

    @Test
    fun `each read takes away the notifications of answered offers, by the list of each kind alone`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        val proposal = proposal()
        val accepted = proposal(3).copy(isSubscribed = true)
        // Left from an earlier read, which can't tell what became of it.
        val unread = proposal(4).copy(isSubscribed = true, isUnread = true)
        whenever(requests.recurringRequests()).thenReturn(listOf(proposal, accepted, unread))
        var asks = PaykitListedAllowances(
            listOf(allowance("4"), allowance("5", lifecycle = AllowanceStatus.ACCEPTED)),
            hasAll = false,
        )
        whenever(allowances.listed()).thenAnswer { asks }
        // A one-time request that can't be read says nothing of the offers.
        whenever(requests.listedKeys()).thenReturn(null)
        hasAllRecurring = false
        val waiting = setOf("subscription:${proposal.key}", "allowance:4")
        val missing = setOf("subscription:${unread.key}", "allowance:missing")
        val all = waiting + missing + setOf("subscription:${accepted.key}", "allowance:5")
        postedOffers = all
        val sut = presenter()
        suspend fun look(areOn: Boolean = true) = sut.presentNext(areAllowancesOn = { areOn }, { false }) {}

        // Before the feed was read, the store may not have the notified offer yet.
        look()
        assertEquals(all, postedOffers)

        whenever(requests.isSynced).thenReturn(true)
        look()
        assertEquals(waiting + missing, postedOffers)
        hasAllRecurring = true
        asks = asks.copy(hasAll = true, isWhole = false)
        look()
        assertEquals(waiting + "allowance:missing", postedOffers)
        asks = asks.copy(isWhole = true)
        look()
        assertEquals(waiting, postedOffers)
        look(areOn = false)
        assertEquals(setOf("subscription:${proposal.key}"), postedOffers)
    }

    @Test
    fun `nothing is looked for to open while a request is open to pay or waited for, and it opens after`() = test {
        whenever(requests.isSynced).thenReturn(true)
        whenever(requests.incomingRequests()).thenReturn(listOf(payable()))
        whenever(requests.recurringRequests()).thenReturn(emptyList())
        val payment = CompletableDeferred<Unit>()
        whenever(requests.awaitNothingToPay()).doSuspendableAnswer { payment.await() }
        val shown = mutableListOf<String>()
        val sut = presenter()

        val looks = listOf(
            launch { sut.presentNextAllowance({ true }) {} },
            launch { sut.presentNextSubscription({ true }) {} },
            launch { sut.presentNext({ true }) { request, _ -> shown += request.key } },
        )
        verify(allowances, never()).allowances(any())
        verify(requests, never()).recurringRequests()
        verify(requests, never()).incomingRequests()
        // What the user opened meanwhile is still marked.
        val marking = launch { sut.markShown(payable(seed = 2)) }
        assertTrue(marking.isCompleted)

        payment.complete(Unit)
        looks.joinAll()
        assertEquals(listOf(payable().key), shown)
    }

    @Test
    fun `what is looked for to open comes after an allowance's payment, but not what the user tapped`() = test {
        whenever(requests.isSynced).thenReturn(true)
        whenever(requests.incomingRequests()).thenReturn(listOf(payable()))
        val payment = CompletableDeferred<Unit>()
        whenever(requests.awaitAutomaticPayment()).doSuspendableAnswer { payment.await() }
        val shown = mutableListOf<String>()
        val sut = presenter()

        val look = launch { sut.presentNext({ true }) { request, _ -> shown += request.key } }
        verify(requests, never()).incomingRequests()
        sut.open(payable().key)
        sut.presentNext({ true }) { request, _ -> shown += "tapped ${request.key}" }
        assertEquals(listOf("tapped ${payable().key}"), shown)

        payment.complete(Unit)
        look.join()
        verify(requests, times(2)).incomingRequests()
    }

    @Test
    fun `a look for the next one reads no way any was paid, as it shows none`() = test {
        whenever(requests.isSynced).thenReturn(true)
        val asked = mutableListOf<Boolean>()
        suspend fun <T> answered(answer: T): T = answer.also { asked += isWithoutPaidWith() }
        whenever(requests.incomingRequests()).doSuspendableAnswer { answered(listOf(payable())) }
        whenever(requests.recurringRequests()).doSuspendableAnswer { answered(emptyList()) }
        val sut = presenter()

        sut.presentNext({ true }) { _, _ -> }

        assertEquals(List(2) { true }, asked)
    }

    @Test
    fun `one look reads each list once, and opens an allowance first, then a subscription, then a request`() = test {
        whenever(requests.isSynced).thenReturn(true)
        val proposal = payable(seed = 2).copy(recurrence = SubscriptionFrequency.MONTHLY.recurrence(0L))
        listedAsks = listOf(allowance("4"))
        whenever(requests.recurringRequests()).thenAnswer { listOf(proposal, subscribed(due(1uL))) }
        whenever(requests.incomingRequests()).thenReturn(listOf(payable()))
        val opened = mutableListOf<PaykitNextToOpen>()
        val sut = presenter()
        suspend fun look() = sut.presentNext(areAllowancesOn = { true }, canPresent = { true }) { opened += it }

        look()
        assertEquals("4", (opened.single() as PaykitNextToOpen.Allowance).allowance.id)
        sut.markAllowanceShown("4")
        look()
        assertEquals(proposal.key, (opened.last() as PaykitNextToOpen.Subscription).subscription.id)
        sut.markSubscriptionShown(proposal.key)
        verify(requests).recurringRequests()
        verify(requests, never()).incomingRequests()

        look()
        assertEquals(due(1uL).key, (opened.last() as PaykitNextToOpen.Request).request.key)
        assertEquals(3, opened.size)
        verify(requests, times(2)).recurringRequests()
        verify(requests).incomingRequests()
    }

    @Test
    fun `a look asks the wallet for nothing to tidy up once a request opens`() = test {
        whenever(requests.isSynced).thenReturn(true)
        whenever(requests.incomingRequests()).thenReturn(listOf(payable()))
        posted = setOf("1", due(1uL).key)
        val sut = presenter()
        // One the wallet lists no more.
        sut.markShown(payable(seed = 2))
        val shown = mutableListOf<String>()

        sut.presentNext({ true }) { request, _ -> shown += request.key }
        assertEquals(listOf(payable().key), shown)
        verify(requests, never()).listedKeys()
        sut.markShown(payable())

        sut.presentNext({ true }) { request, _ -> shown += request.key }
        assertEquals(1, shown.size)
        // The reminder with each look, the request with the second one.
        verify(notifications, times(3)).removeSettled(any(), any())
        assertEquals(setOf(payable().key), PaykitShownRequests(keychain, testDispatcher).load(ALICE))
    }

    @Test
    fun `the changes during a look for the next request fold into one more look`() = test {
        val news = MutableSharedFlow<Unit>()
        whenever(requests.changes).thenReturn(news)
        whenever(allowances.updates).thenReturn(MutableSharedFlow())
        val look = CompletableDeferred<Unit>()
        var looks = 0
        val sut = presenter()
        val following = launch {
            sut.changes.collect {
                looks++
                look.await()
            }
        }

        repeat(4) { news.emit(Unit) }
        look.complete(Unit)

        assertEquals(2, looks)
        following.cancel()
    }

    @Test
    fun `a look for the next request that began waits for no payment by hand, so a wipe doesn't either`() = test {
        whenever(requests.isSynced).thenReturn(true)
        posted = setOf("1", due(1uL).key)
        // As a read for a list does once the user pays by hand.
        suspend fun <T> asked(answer: T): T = answer.also { if (isReadingForList()) awaitCancellation() }
        whenever(requests.incomingRequests()).doSuspendableAnswer { asked(listOf(payable())) }
        whenever(requests.recurringRequests()).doSuspendableAnswer { asked(emptyList()) }
        whenever(requests.listedKeys()).doSuspendableAnswer { asked(emptySet()) }
        whenever(requests.destinations(any(), anyOrNull())).doSuspendableAnswer { asked(emptyList()) }
        val shown = mutableListOf<String>()
        val sut = presenter()

        for (look in listOf<suspend () -> Unit>(
            { sut.presentNextSubscription({ true }) {} },
            { sut.presentNext({ true }) { request, _ -> shown += request.key } },
        )) {
            val looking = launch { look() }
            val wipe = launch { sut.resetForWipe() }
            assertTrue(looking.isCompleted)
            assertTrue(wipe.isCompleted)
        }
        assertEquals(listOf(payable().key), shown)
    }

    @Test
    fun `leaving the identity takes its notifications away`() = test {
        presenter().reset()

        verify(notifications).clear()
    }

    @Test
    fun `a wipe waits out the marks of a deletion too`() = wipeWaitsFor {
        whenever(requests.receivedRequests(any())).thenReturn(listOf(payable().copy(payee = BOB)))
        markRequestsShown(setOf(BOB))
    }

    private fun wipeWaitsFor(mark: suspend PaymentRequestPresenter.() -> Unit) = test {
        val saving = CompletableDeferred<Unit>()
        val finishSave = CompletableDeferred<Unit>()
        whenever(keychain.upsertString(any(), any())).doSuspendableAnswer {
            saving.complete(Unit)
            finishSave.await()
        }
        val sut = presenter()
        launch { sut.mark() }
        saving.await()
        var isWipeDone = false
        val wipe = launch {
            sut.resetForWipe()
            isWipeDone = true
        }
        assertFalse(isWipeDone)

        finishSave.complete(Unit)
        wipe.join()

        assertTrue(isWipeDone)
    }

    @Test
    fun `a request whose sheet was visible never opens by itself again, after a relaunch or an identity switch`() =
        test {
            whenever(requests.isSynced).thenReturn(true)
            whenever(requests.changes).thenReturn(MutableSharedFlow())
            var incoming = listOf(payable(), payable(2))
            whenever(requests.incomingRequests()).thenAnswer { incoming }
            whenever(requests.listedKeys()).thenAnswer { incoming.map { it.key }.toSet() }
            val shown = mutableListOf<PaykitIncomingRequest>()
            val before = presenter()
            before.markShown(payable(2))
            before.presentNext({ true }) { request, _ -> shown += request }
            // Not visible yet, so the next read presents it again.
            before.presentNext({ true }) { request, _ -> shown += request }
            before.markShown(payable())
            assertEquals(listOf(payable().key, payable().key), shown.map { it.key })

            val relaunched = presenter()
            relaunched.presentNext({ true }) { request, _ -> shown += request }
            identity = BOB
            relaunched.reset()
            relaunched.presentNext({ true }) { request, _ -> shown += request }
            relaunched.markShown(payable())
            identity = ALICE
            relaunched.reset()
            relaunched.presentNext({ true }) { request, _ -> shown += request }
            assertEquals(listOf(payable().key, payable().key, payable().key), shown.map { it.key })

            // Trimmed to what the wallet lists: one gone from the list and back opens again.
            incoming = listOf(payable(2))
            presenter().presentNext({ true }) { request, _ -> shown += request }
            incoming = listOf(payable(), payable(2))
            presenter().presentNext({ true }) { request, _ -> shown += request }
            assertEquals(4, shown.size)
        }

    @Test
    fun `no open request of a deleted contact opens by itself, also after a relaunch, and all stay in the list`() =
        test {
            whenever(requests.isSynced).thenReturn(true)
            val before = payable().copy(payee = ALICE)
            val covered = payable(2).copy(payee = BOB, awaitsAutomaticPayment = true)
            val beingPaid = payable(3, PaykitIncomingRequest.Status.BEING_PAID).copy(payee = BOB)
            val over = payable(4, PaykitIncomingRequest.Status.PAID).copy(payee = BOB)
            var incoming = listOf(covered, beingPaid, over, before)
            whenever(requests.incomingRequests()).thenAnswer { incoming }
            whenever(requests.receivedRequests(any())).thenAnswer { incoming }
            val shown = mutableListOf<String>()
            val sut = presenter()

            sut.markRequestsShown(setOf(BOB))
            assertEquals(setOf(covered.key, beingPaid.key), PaykitShownRequests(keychain, testDispatcher).load(ALICE))

            // Once they are gone no allowance pays the first two any more.
            incoming = listOf(covered.copy(awaitsAutomaticPayment = false), payable(3).copy(payee = BOB), over, before)
            listOf(sut, presenter()).forEach { it.presentNext({ true }) { request, _ -> shown += request.key } }
            assertEquals(listOf(before.key, before.key), shown)
            assertEquals(3, sut.payableCount.first())
        }

    @Test
    fun `a request the user declines never opens by itself, and a check under way doesn't hold that up`() = test {
        whenever(requests.isSynced).thenReturn(true)
        val slow = payable()
        val declined = payable(2)
        whenever(requests.incomingRequests()).thenReturn(listOf(slow, declined))
        val answer = CompletableDeferred<List<PaykitDestination>>()
        whenever(requests.destinations(any(), anyOrNull())).doSuspendableAnswer {
            if (PaykitIncomingRequest.key(it.getArgument(0)) == slow.key) answer.await() else emptyList()
        }
        val sut = presenter()
        val shown = mutableListOf<String>()
        val check = launch { sut.presentNext({ true }) { request, _ -> shown += request.key } }
        testScheduler.runCurrent()

        val decline = launch { sut.markDeclined(declined.copy(awaitsAutomaticPayment = true)) }
        testScheduler.runCurrent()
        assertTrue(decline.isCompleted)
        assertTrue(check.isActive)

        answer.completeExceptionally(AppError("no answer"))
        check.join()
        presenter().presentNext({ true }) { request, _ -> shown += request.key }
        assertEquals(emptyList(), shown)
    }

    @Test
    fun `a deletion of no contacts reads no requests, one of a contact does once`() = test {
        whenever(requests.receivedRequests(any())).thenReturn(listOf(payable().copy(payee = BOB)))
        val sut = presenter()

        sut.markRequestsShown(emptySet())
        verify(requests, never()).receivedRequests(any())
        assertNull(stored)

        sut.markRequestsShown(setOf(BOB))
        verify(requests, times(1)).receivedRequests(any())
        assertNotNull(stored)
    }

    @Test
    fun `a deletion goes on when the requests or the shown ones can't be read`() = test {
        val sut = presenter()
        var read: () -> List<PaykitIncomingRequest> = { throw PaykitWalletClosedError() }
        whenever(requests.receivedRequests(any())).thenAnswer { read() }
        sut.markRequestsShown(setOf(BOB))
        assertNull(stored)

        read = { listOf(payable().copy(payee = BOB)) }
        stored = "unreadable"
        sut.markRequestsShown(setOf(BOB))
        assertEquals("unreadable", stored)
    }

    @Test
    fun `a deletion goes on while a check waits for another contact, and the check then opens none of theirs`() = test {
        whenever(requests.isSynced).thenReturn(true)
        val slow = payable().copy(payee = ALICE)
        val deleted = listOf(payable(2), payable(3)).map { it.copy(payee = BOB) }
        whenever(requests.incomingRequests()).thenReturn(listOf(slow) + deleted)
        whenever(requests.receivedRequests(any())).thenReturn(listOf(slow) + deleted)
        val answer = CompletableDeferred<List<PaykitDestination>>()
        whenever(requests.destinations(any(), anyOrNull())).doSuspendableAnswer {
            if (PaykitIncomingRequest.key(it.getArgument(0)) == slow.key) answer.await() else emptyList()
        }
        val sut = presenter()
        val shown = mutableListOf<String>()
        val check = launch { sut.presentNext({ true }) { request, _ -> shown += request.key } }
        testScheduler.runCurrent()

        val deletion = launch { sut.markRequestsShown(setOf(BOB)) }
        testScheduler.runCurrent()
        assertTrue(deletion.isCompleted)
        assertTrue(check.isActive)

        answer.completeExceptionally(AppError("no answer"))
        check.join()
        assertEquals(emptyList(), shown)
        assertEquals(deleted.map { it.key }.toSet(), PaykitShownRequests(keychain, testDispatcher).load(ALICE))
    }

    @Test
    fun `a sign-out while the requests of a deleted contact are read marks none for the next identity`() = test {
        whenever(requests.isSynced).thenReturn(true)
        val read = CompletableDeferred<List<PaykitIncomingRequest>>()
        whenever(requests.receivedRequests(any())).doSuspendableAnswer { read.await() }
        whenever(requests.incomingRequests()).thenReturn(listOf(payable()))
        val sut = presenter()
        val deletion = launch { sut.markRequestsShown(setOf(payable().payee)) }
        testScheduler.runCurrent()

        identity = BOB
        sut.reset()
        read.complete(listOf(payable()))
        deletion.join()
        assertNull(stored)

        val shown = mutableListOf<String>()
        sut.presentNext({ true }) { request, _ -> shown += request.key }
        assertEquals(listOf(payable().key), shown)
    }

    @Test
    fun `a shown request of a payee blocked for a while doesn't open again once they are unblocked`() = test {
        whenever(requests.isSynced).thenReturn(true)
        var incoming = listOf(payable())
        whenever(requests.incomingRequests()).thenAnswer { incoming }
        whenever(requests.listedKeys()).thenReturn(setOf(payable().key))
        val shown = mutableListOf<PaykitIncomingRequest>()
        presenter().markShown(payable())

        incoming = emptyList()
        presenter().presentNext({ true }) { request, _ -> shown += request }
        // Nor when what the wallet lists can't be read.
        whenever(requests.listedKeys()).thenAnswer { throw PaykitWalletClosedError() }
        presenter().presentNext({ true }) { request, _ -> shown += request }
        incoming = listOf(payable())
        presenter().presentNext({ true }) { request, _ -> shown += request }

        assertEquals(emptyList(), shown)
    }

    @Test
    fun `shown periods of a payee blocked for a while don't open again, and a new period does`() = test {
        whenever(requests.isSynced).thenReturn(true)
        whenever(requests.incomingRequests()).thenReturn(emptyList())
        val periods = listOf(due(1uL), due(2uL))
        val shown = mutableListOf<String>()
        suspend fun check() = presenter().presentNext({ true }) { request, _ -> shown += request.key }
        periods.forEach { presenter().markShown(it) }

        // Paykit tells no unpaid periods of a blocked payee.
        whenever(requests.listedKeys()).thenReturn(setOf(PaykitIncomingRequest.key(periods.first().id)))
        check()
        whenever(requests.recurringRequests()).thenAnswer { listOf(subscribed(*periods.toTypedArray())) }
        whenever(requests.listedKeys()).thenReturn(periods.map { it.key }.toSet())
        check()
        assertEquals(emptyList(), shown)

        whenever(requests.recurringRequests())
            .thenAnswer { listOf(subscribed(*periods.toTypedArray(), due(3uL))) }
        check()
        assertEquals(listOf(due(3uL).key), shown)
    }

    @Test
    fun `a period no longer due is forgotten`() = test {
        whenever(requests.isSynced).thenReturn(true)
        whenever(requests.incomingRequests()).thenReturn(emptyList())
        val sut = presenter()
        sut.markShown(due(1uL))
        sut.markShown(due(2uL))

        whenever(requests.recurringRequests()).thenAnswer { listOf(subscribed(due(2uL))) }
        whenever(requests.listedKeys()).thenReturn(setOf(due(2uL).key))
        sut.presentNext({ true }) { _, _ -> }

        assertEquals(setOf(due(2uL).key), PaykitShownRequests(keychain, testDispatcher).load(ALICE))
    }

    @Test
    fun `a request Paykit can't pay now stays in the list and the next one opens with its ways`() = test {
        whenever(requests.isSynced).thenReturn(true)
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(requests.incomingRequests()).thenReturn(listOf(payable(), payable(2)))
        val ways = listOf(destination())
        whenever(requests.destinations(any(), anyOrNull())).thenAnswer {
            if (PaykitIncomingRequest.key(it.getArgument(0)) == payable().key) error("waiting for the contact's list")
            ways
        }
        val shown = mutableListOf<Pair<String, List<PaykitDestination>?>>()

        presenter().presentNext({ true }) { request, destinations -> shown += request.key to destinations }

        assertEquals<List<Pair<String, List<PaykitDestination>?>>>(listOf(payable(2).key to ways), shown)
        assertNull(stored)
    }

    @Test
    fun `a payment that needs a warning waits in the list, and opens only from its reminder`() = test {
        whenever(requests.isSynced).thenReturn(true)
        whenever(requests.incomingRequests()).thenReturn(listOf(payable()))
        whenever(requests.recurringRequests()).thenAnswer { listOf(subscribed(due(1uL))) }
        val sinceLoss = mock<PaymentRefusal> { on { kind() } doReturn RefusalKind.MayBePaid(doubtSinceLoss) }
        val inDoubt = listOf(destination().copy(confirmations = listOf(sinceLoss)))
        whenever(requests.periodDestinations(any())).thenReturn(inDoubt)
        val sut = presenter()
        val shown = mutableListOf<String>()

        sut.presentNext({ true }) { request, _ -> shown += request.key }
        assertEquals(listOf(payable().key), shown)
        assertEquals(2, sut.payableCount.first())

        sut.open(due(1uL).key)
        sut.presentNext({ true }) { request, _ -> shown += request.key }
        assertEquals(listOf(payable().key, due(1uL).key), shown)
    }

    @Test
    fun `a request doesn't open over what was opened while its ways were read`() = test {
        whenever(requests.isSynced).thenReturn(true)
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(requests.incomingRequests()).thenReturn(listOf(payable()))
        var isFree = true
        whenever(requests.destinations(any(), anyOrNull())).thenAnswer {
            isFree = false
            emptyList<PaykitDestination>()
        }
        val shown = mutableListOf<PaykitIncomingRequest>()

        presenter().presentNext({ isFree }) { request, _ -> shown += request }

        assertTrue(shown.isEmpty())
    }

    @Test
    fun `a shown set that can't be read presents nothing and is never saved over`() = test {
        whenever(requests.isSynced).thenReturn(true)
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(requests.incomingRequests()).thenReturn(listOf(payable()))
        stored = "unreadable"
        val sut = presenter()
        val shown = mutableListOf<PaykitIncomingRequest>()

        sut.presentNext({ true }) { request, _ -> shown += request }
        sut.markShown(payable())

        assertTrue(shown.isEmpty())
        assertEquals("unreadable", stored)
    }

    @Test
    fun `a reset while a check reads the requests presents nothing of the old wallet`() = test {
        whenever(requests.isSynced).thenReturn(true)
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        val read = CompletableDeferred<List<PaykitIncomingRequest>>()
        whenever(requests.incomingRequests()).doSuspendableAnswer { read.await() }
        val sut = presenter()
        val shown = mutableListOf<PaykitIncomingRequest>()
        val check = launch { sut.presentNext({ true }) { request, _ -> shown += request } }
        testScheduler.runCurrent()

        sut.reset()
        read.complete(listOf(payable()))
        check.join()

        assertTrue(shown.isEmpty())
        assertEquals(0, sut.payableCount.first())
    }

    @Test
    fun `a check asked while one reads waits for it, then reads again and presents what arrived`() = test {
        whenever(requests.isSynced).thenReturn(true)
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        val firstRead = CompletableDeferred<List<PaykitIncomingRequest>>()
        var reads = 0
        whenever(requests.incomingRequests()).doSuspendableAnswer {
            if (++reads == 1) firstRead.await() else listOf(payable())
        }
        val sut = presenter()
        val shown = mutableListOf<PaykitIncomingRequest>()
        val first = launch { sut.presentNext({ true }) { request, _ -> shown += request } }
        testScheduler.runCurrent()

        val second = launch { sut.presentNext({ true }) { request, _ -> shown += request } }
        testScheduler.runCurrent()
        firstRead.complete(emptyList())
        first.join()
        second.join()

        assertEquals(2, reads)
        assertEquals(listOf(payable().key), shown.map { it.key })
    }

    @Test
    fun `while another phone goes on with the wallet no request counts as waiting here`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(requests.incomingRequests()).thenReturn(listOf(payable()))
        val sut = presenter()
        sut.presentNext({ true }) { _, _ -> }
        assertEquals(1, sut.payableCount.first())

        whenever(requests.isWalletPaused).thenReturn(true)
        sut.presentNext({ true }) { _, _ -> }

        assertEquals(0, sut.payableCount.first())
    }

    @Test
    fun `every read after the wallet reads its feed presents a new request, never one already shown`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        var incoming: List<PaykitIncomingRequest>? = null
        var isSynced = false
        whenever(requests.incomingRequests()).thenAnswer { incoming ?: throw PaykitWalletClosedError() }
        whenever(requests.isSynced).thenAnswer { isSynced }
        val sut = presenter()
        val shown = mutableListOf<PaykitIncomingRequest>()
        val present = { request: PaykitIncomingRequest, _: List<PaykitDestination>? -> shown += request }

        sut.presentNext({ true }, present)
        incoming = listOf(payable())
        sut.presentNext({ true }, present)
        assertTrue(shown.isEmpty())
        assertEquals(1, sut.payableCount.first())

        isSynced = true
        sut.presentNext({ true }, present)
        sut.markShown(payable())
        assertEquals(listOf(payable().key), shown.map { it.key })

        incoming = listOf(payable(), payable(2))
        sut.presentNext({ false }, present)
        assertEquals(1, shown.size)
        sut.presentNext({ true }, present)
        sut.markShown(payable(2))
        sut.presentNext({ true }, present)
        assertEquals(listOf(payable().key, payable(2).key), shown.map { it.key })
    }

    @Test
    fun `a request a restore held counts on the bell but is never presented`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(requests.incomingRequests())
            .thenReturn(listOf(payable(status = PaykitIncomingRequest.Status.HELD)))
        whenever(requests.isSynced).thenReturn(true)
        val sut = presenter()
        val shown = mutableListOf<PaykitIncomingRequest>()

        sut.presentNext({ true }) { request, _ -> shown += request }

        assertTrue(shown.isEmpty())
        assertEquals(1, sut.payableCount.first())
    }

    @Test
    fun `each due period of a subscription opens by itself once, the oldest first`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(requests.isSynced).thenReturn(true)
        whenever(requests.incomingRequests()).thenReturn(listOf(payable()))
        val pending = due(3uL, PaykitIncomingRequest.Status.BEING_PAID)
        whenever(requests.recurringRequests()).thenAnswer { listOf(subscribed(due(1uL), due(2uL), pending)) }
        val sut = presenter()
        val shown = mutableListOf<PaykitIncomingRequest>()

        repeat(4) {
            sut.presentNext({ true }) { request, _ -> shown += request }
            sut.markShown(shown.last())
        }

        assertEquals(listOf(due(1uL).key, due(2uL).key, payable().key), shown.map { it.key })
        assertEquals(3, sut.payableCount.first())
    }

    @Test
    fun `a period dismissed after it was read doesn't open, and the next one does`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(requests.isSynced).thenReturn(true)
        whenever(requests.recurringRequests()).thenAnswer { listOf(subscribed(due(1uL), due(2uL))) }
        whenever(requests.periodDestinations(any())).thenAnswer {
            dismissed.value = listOf(due(1uL).key)
            emptyList<PaykitDestination>()
        }
        val shown = mutableListOf<String>()

        presenter().presentNext({ true }) { request, _ -> shown += request.key }

        assertEquals(listOf(due(2uL).key), shown)
    }

    @Test
    fun `a tapped period dismissed after it was read is told to be gone`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(requests.isSynced).thenReturn(true)
        whenever(requests.recurringRequests()).thenAnswer { listOf(subscribed(due(1uL))) }
        val opened = mutableListOf<PaykitNextToOpen>()
        val sut = presenter()
        sut.open(due(1uL).key)

        sut.presentNext(
            areAllowancesOn = { false },
            canPresent = {
                dismissed.value = listOf(due(1uL).key)
                true
            },
        ) { opened += it }

        assertEquals(listOf<PaykitNextToOpen>(PaykitNextToOpen.Gone(null)), opened)
    }

    @Test
    fun `a tapped reminder opens its own payment first, also one shown before and before the feed is read`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(requests.incomingRequests()).thenReturn(listOf(payable()))
        var periods: List<PaykitIncomingRequest>? = null
        whenever(requests.recurringRequests())
            .thenAnswer { listOf(subscribed(*(periods ?: throw PaykitWalletClosedError()).toTypedArray())) }
        var isUnlocked = false
        val sut = presenter()
        val shown = mutableListOf<PaykitIncomingRequest>()
        val present = { request: PaykitIncomingRequest, _: List<PaykitDestination>? -> shown += request }
        sut.markShown(due(2uL))

        // A cold start: neither the wallet is open nor the app unlocked.
        sut.open(due(2uL).key)
        sut.presentNext({ isUnlocked }, present)
        periods = listOf(due(1uL), due(2uL))
        sut.presentNext({ isUnlocked }, present)
        assertTrue(shown.isEmpty())

        isUnlocked = true
        sut.presentNext({ isUnlocked }, present)
        assertEquals(listOf(due(2uL).key), shown.map { it.key })

        // Then the others open as ever.
        whenever(requests.isSynced).thenReturn(true)
        sut.presentNext({ isUnlocked }, present)
        assertEquals(listOf(due(2uL).key, due(1uL).key), shown.map { it.key })
    }

    @Test
    fun `a tapped payment that is settled or gone is told once the feed is read, and nothing opens in its place`() =
        test {
            whenever(requests.changes).thenReturn(MutableSharedFlow())
            val asked = allowance("4")
            listedAsks = listOf(asked)
            val cancelled = payable(2, PaykitIncomingRequest.Status.CANCELLED)
            val warned = payable(3)
            whenever(requests.incomingRequests()).thenReturn(listOf(payable(), cancelled, warned))
            val beingPaid = due(1uL, PaykitIncomingRequest.Status.BEING_PAID)
            // Its subscription lists only what is due.
            val paid = due(2uL, PaykitIncomingRequest.Status.PAID)
            whenever(requests.recurringRequests()).thenAnswer {
                listOf(subscribed(beingPaid).stub { on { payment(paid.key) } doReturn paid })
            }
            // A payment may have gone out for this one, though Paykit lists it as open.
            checks = listOf(check(warned))
            for (request in listOf(cancelled, beingPaid, paid, warned, null)) {
                val key = request?.key ?: "unlisted"
                whenever(requests.isSynced).thenReturn(false)
                val sut = presenter()
                val opened = mutableListOf<PaykitNextToOpen>()
                suspend fun look(canPresent: Boolean = true) =
                    sut.presentNext(areAllowancesOn = { true }, { canPresent }) { opened += it }
                sut.open(key)

                look()
                whenever(requests.isSynced).thenReturn(true)
                look(canPresent = false)
                assertEquals(emptyList(), opened, key)

                look()
                assertEquals(listOf<PaykitNextToOpen>(PaykitNextToOpen.Gone(request)), opened, key)

                look()
                assertEquals(PaykitNextToOpen.Allowance(asked), opened.last(), key)
            }
        }

    @Test
    fun `a tapped payment missing while a record can't be opened isn't told to be gone, and the others open`() = test {
        whenever(requests.isSynced).thenReturn(true)
        val request = payable()
        whenever(requests.incomingRequests()).thenReturn(listOf(request))
        whenever(requests.listedKeys()).thenReturn(null)
        val opened = mutableListOf<PaykitNextToOpen>()
        val sut = presenter().apply { open(payable(2).key) }

        sut.presentNext(areAllowancesOn = { true }, { true }) { opened += it }

        assertEquals(listOf<PaykitNextToOpen>(PaykitNextToOpen.Request(request, emptyList())), opened)
    }

    @Test
    fun `a tapped payment that Paykit can open only after the lists were read opens`() = test {
        whenever(requests.isSynced).thenReturn(true)
        hasAllRecurring = false
        val cases = listOf(payable(), due(1uL)).flatMap { tapped -> listOf(tapped to true, tapped to false) }
        for ((tapped, hasAll) in cases) {
            var isLeftOut = true
            whenever(requests.incomingRequests()).thenAnswer {
                listOfNotNull(tapped.takeUnless { it.isDuePeriod || isLeftOut })
            }
            whenever(requests.recurringRequests()).thenAnswer {
                if (tapped.isDuePeriod && !isLeftOut) listOf(subscribed(tapped)) else emptyList()
            }
            whenever(requests.listedKeys()).thenAnswer {
                isLeftOut = false
                setOf(tapped.key).takeIf { hasAll }
            }
            val opened = mutableListOf<PaykitNextToOpen>()
            val sut = presenter().apply { open(tapped.key) }

            sut.presentNext(areAllowancesOn = { true }, { true }) { opened += it }

            val expected = listOf<PaykitNextToOpen>(PaykitNextToOpen.Request(tapped, null))
            assertEquals(expected, opened, "${tapped.key} $hasAll")
        }
    }

    @Test
    fun `a tapped payment opens rather than another one though the other kind can't be read any more`() = test {
        whenever(requests.isSynced).thenReturn(true)
        hasAllRecurring = false
        val tapped = listOf(payable(), due(1uL))
        val opened = tapped.map { payment ->
            var isLeftOut = true
            // Stubbed so that none of the answers of the payment before runs.
            doAnswer {
                if (payment.isDuePeriod && !isLeftOut) throw PaykitRequestsError.RecordsNotListed()
                listOfNotNull(payable(9), payment.takeUnless { it.isDuePeriod || isLeftOut })
            }.whenever(requests).incomingRequests()
            doAnswer {
                if (!payment.isDuePeriod && !isLeftOut) throw PaykitRequestsError.RecordsNotListed()
                if (payment.isDuePeriod && !isLeftOut) listOf(subscribed(payment)) else emptyList()
            }.whenever(requests).recurringRequests()
            doAnswer {
                isLeftOut = false
                throw PaykitRequestsError.RecordsNotListed()
            }.whenever(requests).listedKeys()
            val shown = mutableListOf<PaykitNextToOpen>()
            presenter().apply { open(payment.key) }
                .presentNext(areAllowancesOn = { true }, { true }) { shown += it }
            shown.toList()
        }

        assertEquals(tapped.map { listOf<PaykitNextToOpen>(PaykitNextToOpen.Request(it, null)) }, opened)
    }

    @Test
    fun `a tapped payment of a contact blocked since is told to be gone, whatever else can't be opened`() = test {
        whenever(requests.isSynced).thenReturn(true)
        hasAllRecurring = false
        for (tapped in listOf(payable(), due(1uL))) {
            // Paykit can open it with the first read, or only by the next one.
            for ((isReadLate, hasAll) in listOf(false to false, true to false, true to true)) {
                val blocked = setOf(PaykitIncomingRequest.key(tapped.id))
                doAnswer {
                    hidden = blocked
                    setOf(tapped.key).takeIf { hasAll }
                }.whenever(requests).listedKeys()
                hidden = if (isReadLate) emptySet() else blocked
                val opened = mutableListOf<PaykitNextToOpen>()
                val sut = presenter().apply { open(tapped.key) }

                sut.presentNext(areAllowancesOn = { true }, { true }) { opened += it }

                val case = "${tapped.key} $isReadLate $hasAll"
                assertEquals(listOf<PaykitNextToOpen>(PaykitNextToOpen.Gone(null)), opened, case)
            }
        }
    }

    @Test
    fun `a tapped offer opens first once the feed is read, also one shown before, or tells that it is gone`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        val request = payable()
        whenever(requests.incomingRequests()).thenReturn(listOf(request))
        val proposal = proposal()
        val subscription = checkNotNull(proposal.toSubscription())
        whenever(requests.recurringRequests()).thenReturn(listOf(proposal))
        val asked = allowance("4")
        val answered = allowance("5", lifecycle = AllowanceStatus.ACCEPTED)
        listedAsks = listOf(answered, asked)
        whenever(requests.listedProposals()).thenReturn(PaykitListedProposals(listOf(subscription), isWhole = true))
        presenter().markSubscriptionShown(proposal.key)
        presenter().markAllowanceShown(asked.id)
        val gone = PaykitOffer.Kind.entries.associateWith(PaykitNextToOpen::GoneOffer)
        val expected = listOf(
            Triple("subscription:${proposal.key}", true, PaykitNextToOpen.Subscription(subscription)),
            Triple("subscription:${proposal(3).key}", true, gone.getValue(PaykitOffer.Kind.SUBSCRIPTION)),
            Triple("allowance:4", true, PaykitNextToOpen.Allowance(asked)),
            Triple("allowance:5", true, gone.getValue(PaykitOffer.Kind.ALLOWANCE)),
            Triple("allowance:4", false, gone.getValue(PaykitOffer.Kind.ALLOWANCE)),
        )
        for ((key, withAllowances, next) in expected) {
            whenever(requests.isSynced).thenReturn(false)
            val sut = presenter()
            val opened = mutableListOf<PaykitNextToOpen>()
            suspend fun look(canPresent: Boolean = true) =
                sut.presentNext({ withAllowances }, { canPresent }) { opened += it }
            sut.open(key)

            look()
            whenever(requests.isSynced).thenReturn(true)
            look(canPresent = false)
            assertEquals(emptyList(), opened, key)

            look()
            assertEquals(listOf(next), opened, key)

            // Then the others open as ever.
            look()
            assertEquals(PaykitNextToOpen.Request(request, emptyList()), opened.last(), key)
        }
    }

    @Test
    fun `a tapped offer goes by the list of its kind alone, however little of it can be read`() = test {
        whenever(requests.isSynced).thenReturn(true)
        val subscription = checkNotNull(proposal().toSubscription())
        val asked = allowance("4")
        suspend fun opened(key: String) = mutableListOf<PaykitNextToOpen>().also { opened ->
            val sut = presenter().apply { open(key) }
            sut.presentNext(areAllowancesOn = { true }, { true }) { opened += it }
        }
        whenever(requests.recurringRequests()).thenAnswer { throw PaykitRequestsError.RecordsNotListed() }

        var proposals: PaykitListedProposals? = null
        whenever(requests.listedProposals())
            .thenAnswer { proposals ?: throw PaykitRequestsError.RecordsNotListed() }
        val answered = allowance("5", lifecycle = AllowanceStatus.ACCEPTED)
        var asks: PaykitListedAllowances? = PaykitListedAllowances(listOf(asked, answered), hasAll = false)
        whenever(allowances.listed()).thenAnswer { asks ?: throw PaykitRequestsError.RecordsNotListed() }
        assertEquals(listOf<PaykitNextToOpen>(PaykitNextToOpen.Allowance(asked)), opened("allowance:4"))
        val gone = PaykitNextToOpen.GoneOffer(PaykitOffer.Kind.ALLOWANCE)
        assertEquals(listOf<PaykitNextToOpen>(gone), opened("allowance:5"))

        proposals = PaykitListedProposals(listOf(subscription), isWhole = false)
        asks = null
        val opened = opened("subscription:${subscription.id}")
        assertEquals(listOf<PaykitNextToOpen>(PaykitNextToOpen.Subscription(subscription)), opened)
        proposals = proposals.copy(listed = setOf(subscription.id, "over"))
        val goneSubscription = PaykitNextToOpen.GoneOffer(PaykitOffer.Kind.SUBSCRIPTION)
        assertEquals(listOf<PaykitNextToOpen>(goneSubscription), opened("subscription:over"))
        assertEquals(0, testScheduler.currentTime)
    }

    @Test
    fun `a tapped offer that no list tells of is asked for again, and let go without a word after ten seconds`() =
        test {
            whenever(requests.isSynced).thenReturn(true)
            val request = payable()
            whenever(requests.incomingRequests()).thenReturn(listOf(request))
            val asked = allowance("4")
            val unread = PaykitListedAllowances(emptyList(), hasAll = true, isWhole = false)
            fun reads(last: suspend () -> PaykitListedAllowances) = listOf<suspend () -> PaykitListedAllowances>(
                { throw PaykitRequestsError.RecordsNotListed() },
                { unread },
                last,
            )
            whenever(allowances.allowances(any())).doSuspendableAnswer { allowances.listed().entries }
            val others = PaykitNextToOpen.Request(request, emptyList())
            for ((reads, next, seconds) in listOf(
                Triple(
                    reads { PaykitListedAllowances(listOf(asked), hasAll = true) },
                    PaykitNextToOpen.Allowance(asked),
                    2,
                ),
                Triple(
                    reads { PaykitListedAllowances(emptyList(), hasAll = true) },
                    PaykitNextToOpen.GoneOffer(PaykitOffer.Kind.ALLOWANCE),
                    2,
                ),
                Triple(reads { unread }, others, 10),
                Triple(reads { awaitCancellation() }, others, 10),
            )) {
                var read = 0
                whenever(allowances.listed()).doSuspendableAnswer { reads[minOf(read++, reads.lastIndex)]() }
                val opened = mutableListOf<PaykitNextToOpen>()
                val sut = presenter().apply { open("allowance:4") }
                val startedAtMs = testScheduler.currentTime

                sut.presentNext(areAllowancesOn = { true }, { true }) { opened += it }

                assertEquals(listOf(next), opened)
                assertEquals(seconds * 1_000L, testScheduler.currentTime - startedAtMs)
            }
        }

    @Test
    fun `no check waits again for the subscriptions that a tapped one was let go for`() = test {
        whenever(requests.isSynced).thenReturn(true)
        whenever(requests.listedProposals()).doSuspendableAnswer { awaitCancellation() }
        whenever(requests.recurringRequests()).doSuspendableAnswer { awaitCancellation() }
        val asked = allowance("4")
        listedAsks = listOf(asked)
        val opened = mutableListOf<PaykitNextToOpen>()
        val sut = presenter().apply { open("subscription:${proposal().key}") }

        sut.presentNext(areAllowancesOn = { true }, { true }) { opened += it }

        assertEquals(listOf<PaykitNextToOpen>(PaykitNextToOpen.Allowance(asked)), opened)
        sut.markAllowanceShown(asked.id)
        sut.open("subscription:${proposal().key}")
        sut.presentNext(areAllowancesOn = { true }, { true }) { opened += it }
        assertEquals(1, opened.size)
        assertEquals(20_000, testScheduler.currentTime)
    }

    @Test
    fun `one-time requests open though the subscriptions stay unread, whose due payments stay counted`() = test {
        whenever(requests.isSynced).thenReturn(true)
        val due = due(1uL)
        whenever(requests.recurringRequests()).thenAnswer { listOf(subscribed(due)) }
        val sut = presenter()
        sut.presentNext({ false }) { _, _ -> }
        assertEquals(1, sut.payableCount.first())
        whenever(requests.listedProposals()).doSuspendableAnswer { awaitCancellation() }
        whenever(requests.recurringRequests()).doSuspendableAnswer { awaitCancellation() }
        whenever(requests.listedKeys()).doSuspendableAnswer { awaitCancellation() }
        val request = payable()
        whenever(requests.incomingRequests()).thenReturn(listOf(request))
        posted = setOf(due.key, payable(2).key)
        clearInvocations(notifications)
        val opened = mutableListOf<PaykitNextToOpen>()

        sut.open("subscription:${proposal().key}")
        sut.presentNext(areAllowancesOn = { true }, { true }) { opened += it }
        assertEquals(listOf<PaykitNextToOpen>(PaykitNextToOpen.Request(request, emptyList())), opened)
        assertEquals(2, sut.payableCount.first())

        // A payment tapped meanwhile waits for the subscriptions, and nothing opens in its place.
        whenever(requests.incomingRequests()).thenAnswer {
            sut.open(due.key)
            listOf(request)
        }
        sut.open("subscription:${proposal().key}")
        sut.presentNext(areAllowancesOn = { true }, { true }) { opened += it }
        assertEquals(1, opened.size)
        verify(notifications, never()).removeSettled(any(), any())
    }

    @Test
    fun `one-time requests open after the tap on a subscription whose list fails each time`() = test {
        whenever(requests.isSynced).thenReturn(true)
        whenever(requests.listedProposals()).thenAnswer { throw PaykitRequestsError.RecordsNotListed() }
        whenever(requests.recurringRequests()).thenAnswer { throw PaykitRequestsError.RecordsNotListed() }
        val request = payable()
        whenever(requests.incomingRequests()).thenReturn(listOf(request))
        val opened = mutableListOf<PaykitNextToOpen>()
        val sut = presenter().apply { open("subscription:${proposal().key}") }

        sut.presentNext(areAllowancesOn = { true }, { true }) { opened += it }

        assertEquals(listOf<PaykitNextToOpen>(PaykitNextToOpen.Request(request, emptyList())), opened)
        assertEquals(10_000, testScheduler.currentTime)
    }

    @Test
    fun `no allowance opens once they are switched off while it is read, and its notification goes`() = test {
        whenever(requests.isSynced).thenReturn(true)
        listedAsks = listOf(allowance("4"))
        var areOn = true
        whenever(allowances.listed()).thenAnswer {
            areOn = false
            PaykitListedAllowances(listedAsks, hasAll = true)
        }
        postedOffers = setOf("allowance:4")
        val opened = mutableListOf<PaykitNextToOpen>()
        val sut = presenter()

        sut.presentNext(areAllowancesOn = { areOn }, { true }) { opened += it }
        assertEquals(emptyList(), opened)
        assertEquals(emptySet(), postedOffers)

        areOn = true
        sut.open("allowance:4")
        sut.presentNext(areAllowancesOn = { areOn }, { true }) { opened += it }
        assertEquals(listOf<PaykitNextToOpen>(PaykitNextToOpen.GoneOffer(PaykitOffer.Kind.ALLOWANCE)), opened)
    }

    @Test
    fun `no allowance opens once they are switched off after it was read`() = test {
        whenever(requests.isSynced).thenReturn(true)
        listedAsks = listOf(allowance("4"))
        val opened = mutableListOf<PaykitNextToOpen>()
        val sut = presenter()
        // On before and after the read, and off before it opens.
        for ((key, asksBefore) in listOf(null to 3, "allowance:4" to 2)) {
            key?.let(sut::open)
            var asks = 0

            sut.presentNext(areAllowancesOn = { asks++ < asksBefore }, { true }) { opened += it }
        }

        assertEquals(listOf<PaykitNextToOpen>(PaykitNextToOpen.GoneOffer(PaykitOffer.Kind.ALLOWANCE)), opened)
    }

    @Test
    fun `a tapped offer waits for a wallet that closed, and a wipe doesn't wait for its read`() = test {
        val asked = allowance("4")
        var isOpen = true
        whenever(requests.isSynced).thenAnswer { isOpen }
        val opened = mutableListOf<PaykitNextToOpen>()
        val sut = presenter().apply { open("allowance:4") }
        suspend fun look() = sut.presentNext(areAllowancesOn = { true }, { true }) { opened += it }

        var closes = true
        whenever(allowances.listed()).thenAnswer {
            isOpen = !closes
            if (closes) throw PaykitWalletClosedError()
            PaykitListedAllowances(listOf(asked), hasAll = true)
        }
        look()
        assertTrue(opened.isEmpty())
        isOpen = true
        closes = false
        look()
        assertEquals(listOf<PaykitNextToOpen>(PaykitNextToOpen.Allowance(asked)), opened)

        sut.open("allowance:5")
        whenever(allowances.listed()).doSuspendableAnswer { awaitCancellation() }
        val check = launch { look() }
        testScheduler.runCurrent()
        val startedAtMs = testScheduler.currentTime
        sut.resetForWipe()
        assertEquals(startedAtMs, testScheduler.currentTime)
        check.join()
        assertEquals(1, opened.size)
    }

    @Test
    fun `a tapped reminder of a payment past its deadline tells that, as it is due no more`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(requests.isSynced).thenReturn(true)
        val period = BillingPeriod(1uL, 2uL)
        val subscription = payable().copy(
            recurrence = SubscriptionFrequency.DAILY.recurrence(0L),
            isSubscribed = true,
            periodDeadlineS = 60uL,
        )
        whenever(requests.recurringRequests()).thenReturn(listOf(subscription))
        val sut = presenter()
        sut.open(PaykitIncomingRequest.key(subscription.id, period))
        val opened = mutableListOf<PaykitNextToOpen>()

        val answer = Answer<Any?> { period.takeIf { _ -> it.method.name.startsWith("billingPeriodAt") } }
        mockStatic(Class.forName(PAYKIT_FUNCTIONS_CLASS), answer).use {
            sut.presentNext(areAllowancesOn = { true }, { true }) { opened += it }
        }

        val gone = assertIs<PaykitNextToOpen.Gone>(opened.single()).request
        assertEquals(PaykitIncomingRequest.Status.UNAVAILABLE to 60_001L, gone?.status to gone?.expiresAtMs)
    }

    @Test
    fun `nothing else opens once a notification was tapped, also while it was already looked for`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(requests.isSynced).thenReturn(true)
        val tapped = payable(2)
        whenever(requests.incomingRequests()).thenReturn(listOf(payable(), tapped))
        listedAsks = listOf(allowance("4"))
        for (withAllowances in listOf(true, false)) {
            val sut = presenter()
            val opened = mutableListOf<PaykitNextToOpen>()

            // Tapped right before the other one would have opened.
            sut.presentNext({ withAllowances }, { sut.open(tapped.key).let { true } }) { opened += it }
            if (opened.isEmpty()) sut.presentNext({ withAllowances }, { true }) { opened += it }

            assertEquals(listOf<PaykitNextToOpen>(PaykitNextToOpen.Request(tapped, destinations = null)), opened)
        }
    }

    @Test
    fun `a payment tapped while another one's ways are read waits for those of no further one`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(requests.isSynced).thenReturn(true)
        val (first, second, tapped) = List(3) { payable(it + 1) }
        whenever(requests.incomingRequests()).thenReturn(listOf(first, second, tapped))
        val answer = CompletableDeferred<List<PaykitDestination>>()
        val asked = mutableListOf<String>()
        whenever(requests.destinations(any(), anyOrNull())).doSuspendableAnswer {
            asked += PaykitIncomingRequest.key(it.getArgument(0))
            answer.await()
        }
        val sut = presenter()
        val opened = mutableListOf<PaykitNextToOpen>()
        val check = launch { sut.presentNext({ true }, { true }) { opened += it } }
        testScheduler.runCurrent()

        sut.open(tapped.key)
        val next = launch { sut.presentNext({ true }, { true }) { opened += it } }
        answer.completeExceptionally(AppError("no answer"))
        joinAll(check, next)

        assertEquals(listOf(first.key), asked)
        assertEquals(listOf<PaykitNextToOpen>(PaykitNextToOpen.Request(tapped, destinations = null)), opened)
    }

    @Test
    fun `a sign-out forgets a tapped reminder`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(requests.incomingRequests()).thenReturn(emptyList())
        whenever(requests.recurringRequests()).thenAnswer { listOf(subscribed(due(1uL))) }
        val sut = presenter()
        val shown = mutableListOf<PaykitIncomingRequest>()
        sut.open(due(1uL).key)

        sut.reset()
        sut.presentNext({ true }) { request, _ -> shown += request }

        assertTrue(shown.isEmpty())
    }

    @Test
    fun `received ask is presented once, also after a relaunch, and an offer never`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(requests.isSynced).thenReturn(true)
        whenever(requests.incomingRequests()).thenReturn(listOf(payable()))
        val offer = allowance("1", PaykitAllowance.Role.ALLOWEE)
        val answered = allowance("2", lifecycle = AllowanceStatus.ACCEPTED)
        val sent = allowance("3").copy(isProposedByMe = true)
        val blocked = allowance("5").copy(isBlocked = true)
        val ask = allowance("4")
        listedAsks = listOf(offer, answered, sent, blocked, ask)
        val shown = mutableListOf<PaykitAllowance>()
        val sut = presenter()

        assertFalse(sut.presentNextAllowance({ false }) { shown += it })
        assertTrue(sut.presentNextAllowance({ true }) { shown += it })
        sut.markAllowanceShown(ask.id)
        assertFalse(sut.presentNextAllowance({ true }) { shown += it })
        assertEquals(listOf(ask.id), shown.map { it.id })

        // A check of the requests, which trims what was shown of them, keeps it.
        sut.markShown(payable())
        val requestsShown = mutableListOf<PaykitIncomingRequest>()
        val relaunched = presenter()
        relaunched.presentNext({ true }) { request, _ -> requestsShown += request }
        assertFalse(relaunched.presentNextAllowance({ true }) { shown += it })
        presenter().presentNext({ true }) { request, _ -> requestsShown += request }
        assertTrue(requestsShown.isEmpty())
        assertEquals(1, shown.size)
    }

    @Test
    fun `an ask opens by itself only as Paykit lists it now, whatever the last list says`() = test {
        whenever(requests.isSynced).thenReturn(true)
        val ask = allowance("4")
        val unreadable = allowance("5")
        val blocked = allowance("6")
        whenever(allowances.allowances(any())).thenReturn(listOf(unreadable, blocked, ask))
        val shown = mutableListOf<PaykitAllowance>()
        val sut = presenter()

        listedAsks = listOf(blocked.copy(isBlocked = true))
        assertFalse(sut.presentNextAllowance({ true }) { shown += it })
        listedAsks += ask
        assertTrue(sut.presentNextAllowance({ true }) { shown += it })
        assertEquals(listOf(ask), shown)
    }

    @Test
    fun `a proposed subscription is presented once, also after a relaunch, when the user can answer it`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(requests.isSynced).thenReturn(true)
        whenever(requests.incomingRequests()).thenReturn(listOf(payable()))
        val monthly = SubscriptionFrequency.MONTHLY.recurrence(0L)
        val proposal = payable(seed = 2).copy(recurrence = monthly)
        val blocked = payable(seed = 3, status = PaykitIncomingRequest.Status.UNAVAILABLE).copy(recurrence = monthly)
        val expired = payable(seed = 4, status = PaykitIncomingRequest.Status.EXPIRED).copy(recurrence = monthly)
        val running = payable(seed = 5).copy(recurrence = monthly, isSubscribed = true)
        whenever(requests.recurringRequests()).thenReturn(listOf(blocked, expired, running, proposal))
        val shown = mutableListOf<PaykitSubscription>()
        val sut = presenter()

        assertFalse(sut.presentNextSubscription({ false }) { shown += it })
        assertTrue(sut.presentNextSubscription({ true }) { shown += it })
        assertEquals(listOf(proposal.key), shown.map { it.id })
        sut.markSubscriptionShown(proposal.key)
        assertFalse(sut.presentNextSubscription({ true }) { shown += it })

        // A check of the requests, which trims what was shown of them, keeps it.
        sut.markShown(payable())
        val relaunched = presenter()
        relaunched.presentNext({ true }) { _, _ -> }
        relaunched.presentNextAllowance({ true }) {}
        assertFalse(relaunched.presentNextSubscription({ true }) { shown += it })
        assertEquals(1, shown.size)
    }

    @Test
    fun `what was shown doesn't open again after Paykit couldn't open its record for a while`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(requests.isSynced).thenReturn(true)
        val monthly = SubscriptionFrequency.MONTHLY.recurrence(0L)
        val proposal = payable(seed = 2).copy(recurrence = monthly)
        var isOpen = true
        whenever(requests.listedKeys()).thenAnswer { setOf(payable().key, proposal.key).takeIf { isOpen } }
        // Another of each stays listed, so what was shown is trimmed.
        whenever(requests.incomingRequests()).thenAnswer { listOfNotNull(payable().takeIf { isOpen }) }
        whenever(requests.recurringRequests()).thenAnswer {
            listOfNotNull(proposal.takeIf { isOpen }, payable(seed = 3).copy(recurrence = monthly))
        }
        val shown = mutableListOf<String>()
        suspend fun present() = with(presenter()) {
            presentNext({ true }) { request, _ -> shown += request.key }
            presentNextSubscription({ true }) { shown += it.id }
            presentNextAllowance({ true }) { shown += it.id }
        }
        with(presenter()) {
            markShown(payable())
            listOf(proposal.key, payable(seed = 3).key).forEach { markSubscriptionShown(it) }
            listOf("4", "5").forEach { markAllowanceShown(it) }
        }

        for (opens in listOf(false, true)) {
            isOpen = opens
            listedAsks = listOfNotNull(allowance("4").takeIf { isOpen }, allowance("5"))
            present()
        }

        assertEquals(emptyList(), shown)
    }

    @Test
    fun `a proposal shown before a restore doesn't open by itself again, for that identity alone`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(requests.isSynced).thenReturn(true)
        val proposal = payable(seed = 2).copy(recurrence = SubscriptionFrequency.MONTHLY.recurrence(0L))
        whenever(requests.recurringRequests()).thenReturn(listOf(proposal))
        val ask = allowance("4")
        listedAsks = listOf(ask)
        presenter().markAllowanceShown(ask.id)
        presenter().markSubscriptionShown(proposal.key)
        val backup = walletBackup.load()

        // The phone that is restored has only what the wallet backup brings.
        stored = null
        walletBackup = PaykitWalletBackupStore(memoryKeychain(), Json)
        walletBackup.update { it + backup }

        assertFalse(presenter().presentNextAllowance({ true }) {})
        assertFalse(presenter().presentNextSubscription({ true }) {})
        identity = BOB
        assertTrue(presenter().presentNextAllowance({ true }) {})
        assertTrue(presenter().presentNextSubscription({ true }) {})
    }

    @Test
    fun `an asked-for allowance waits for the feed and for a tapped reminder`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        listedAsks = listOf(allowance("4"))
        val sut = presenter()

        assertFalse(sut.presentNextAllowance({ true }) {})
        whenever(requests.isSynced).thenReturn(true)
        sut.open(due(1uL).key)
        assertFalse(sut.presentNextAllowance({ true }) {})
    }

    @Test
    fun `a request that may be paid already or was shown doesn't open, the next one does`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        val mayBePaid = payable(2, PaykitIncomingRequest.Status.MAY_BE_PAID)
        whenever(requests.incomingRequests()).thenReturn(listOf(payable(), mayBePaid, payable(3)))
        whenever(requests.isSynced).thenReturn(true)
        val sut = presenter()
        val shown = mutableListOf<PaykitIncomingRequest>()
        sut.markShown(payable())

        sut.presentNext({ true }) { request, _ -> shown += request }

        assertEquals(listOf(payable(3).key), shown.map { it.key })
    }

    @Test
    fun `a request an allowance may still pay waits in the list, and opens once it is the user's`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        var incoming = listOf(payable().copy(awaitsAutomaticPayment = true))
        whenever(requests.incomingRequests()).thenAnswer { incoming }
        whenever(requests.isSynced).thenReturn(true)
        val sut = presenter()
        val shown = mutableListOf<PaykitIncomingRequest>()

        sut.presentNext({ true }) { request, _ -> shown += request }
        assertEquals(emptyList(), shown)
        assertEquals(1, sut.payableCount.first())

        incoming = listOf(payable())
        sut.presentNext({ true }) { request, _ -> shown += request }
        assertEquals(incoming, shown)
    }

    @Test
    fun `a request a payment may have gone out for doesn't open with Pay, though Paykit lists it as open`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(requests.isSynced).thenReturn(true)
        whenever(requests.incomingRequests()).thenReturn(listOf(payable()))
        whenever(requests.recurringRequests()).thenAnswer { listOf(subscribed(due(1uL), due(2uL))) }
        checks = listOf(check(payable()), check(due(1uL)))
        val sut = presenter()
        val shown = mutableListOf<PaykitIncomingRequest>()

        repeat(2) {
            sut.presentNext({ true }) { request, _ -> shown += request }
            shown.lastOrNull()?.let { sut.markShown(it) }
        }

        assertEquals(listOf(due(2uL).key), shown.map { it.key })
        assertEquals(1, sut.payableCount.first())
    }

    @Test
    fun `no request opens while the payments that may have paid can't be read`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(requests.isSynced).thenReturn(true)
        whenever(requests.incomingRequests()).thenReturn(listOf(payable()))
        checks = null
        val sut = presenter()
        val shown = mutableListOf<PaykitIncomingRequest>()

        sut.presentNext({ true }) { request, _ -> shown += request }
        assertEquals(emptyList(), shown)

        checks = emptyList()
        sut.presentNext({ true }) { request, _ -> shown += request }
        assertEquals(listOf(payable().key), shown.map { it.key })
    }

    private fun check(request: PaykitIncomingRequest) =
        PaykitPaymentCheck.of("attempt", request.id.requestHash, request.period?.startsAt, activity = null)

    @Test
    fun `a request being paid waits on the bell no more`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(requests.incomingRequests()).thenReturn(listOf(payable(), payable(2)))
        val sut = presenter()
        sut.presentNext({ false }) { _, _ -> }
        assertEquals(2, sut.payableCount.first())

        paying.value = setOf(payable().key)

        assertEquals(1, sut.payableCount.first())
    }

    @Test
    fun `the user hears once of a request that expired unopened, and not of one being paid or never seen`() = test {
        val expired = PaykitIncomingRequest.Status.EXPIRED
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(requests.incomingRequests())
            .thenReturn(listOf(payable(), payable(2), payable(3, expired)))
            .thenReturn(listOf(payable(1, expired), payable(2, expired), payable(3, expired)))
        val sut = presenter()

        sut.expired.test {
            sut.presentNext({ false }) { _, _ -> }
            expectNoEvents()

            paying.value = setOf(payable(2).key)
            sut.presentNext({ false }) { _, _ -> }
            assertEquals(listOf(payable().key), awaitItem().map { it.key })

            sut.presentNext({ false }) { _, _ -> }
            expectNoEvents()
        }
    }

    @Test
    fun `the end of a tapped request is told once, as the answer to the tap`() = test {
        val expired = payable(status = PaykitIncomingRequest.Status.EXPIRED)
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(requests.isSynced).thenReturn(true)
        whenever(requests.incomingRequests()).thenReturn(listOf(payable())).thenReturn(listOf(expired))
        val sut = presenter()
        val opened = mutableListOf<PaykitNextToOpen>()

        sut.expired.test {
            sut.presentNext({ false }) { _, _ -> }
            sut.open(expired.key)
            sut.presentNext(areAllowancesOn = { false }, { true }) { opened += it }
            expectNoEvents()
        }

        assertEquals(listOf<PaykitNextToOpen>(PaykitNextToOpen.Gone(expired)), opened)
    }

    @Test
    fun `an unrecorded request is shown without pay, neither counted nor presented`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        val status = PaykitIncomingRequest.status(OneTimeRequestStatus.UNRECORDED, isReceipted = false)
        val unrecorded = payable(status = status)
        whenever(requests.incomingRequests()).thenReturn(listOf(unrecorded))
        whenever(requests.isSynced).thenReturn(true)
        val sut = presenter()
        val shown = mutableListOf<PaykitIncomingRequest>()

        sut.presentNext({ true }) { request, _ -> shown += request }

        assertEquals(PaykitIncomingRequest.Status.UNAVAILABLE, status)
        assertFalse(unrecorded.isPayable)
        assertTrue(shown.isEmpty())
        assertEquals(0, sut.payableCount.first())
    }

    @Test
    fun `a request Paykit can't open right now stays counted, opens only from its reminder and tells its end`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(requests.isSynced).thenReturn(true)
        val unread = payable().copy(isUnread = true)
        whenever(requests.incomingRequests()).thenReturn(listOf(unread))
        val sut = presenter()
        val shown = mutableListOf<PaykitIncomingRequest>()

        sut.presentNext({ true }) { request, _ -> shown += request }
        assertTrue(shown.isEmpty())
        assertEquals(1, sut.payableCount.first())

        sut.open(unread.key)
        sut.presentNext({ true }) { request, _ -> shown += request }
        assertEquals(listOf(unread), shown)

        val expired = unread.copy(status = PaykitIncomingRequest.Status.EXPIRED)
        whenever(requests.incomingRequests()).thenReturn(listOf(expired))
        sut.expired.test {
            sut.presentNext({ false }) { _, _ -> }
            assertEquals(listOf(expired), awaitItem())
        }
    }

    private fun destination() = PaykitDestination(
        appId = "aa",
        endpoint = PaykitBitcoin.LIGHTNING_BOLT11,
        payload = "lnbcrt1",
        payloadHash = "bb",
        amount = Amount("btc", "0.0001"),
    )

    private fun payable(
        seed: Int = 1,
        status: PaykitIncomingRequest.Status = PaykitIncomingRequest.Status.PAYABLE,
    ) = PaykitIncomingRequest(
        id = RequestId(ByteArray(32), ByteArray(32) { seed.toByte() }),
        payee = "pubky",
        amount = Amount("btc", "0.0001"),
        note = "",
        createdAtMs = 0L,
        expiresAtMs = null,
        status = status,
        manualOnly = false,
    )

    private fun proposal(seed: Int = 2) =
        payable(seed).copy(recurrence = SubscriptionFrequency.MONTHLY.recurrence(0L))

    private fun allowance(
        id: String,
        role: PaykitAllowance.Role = PaykitAllowance.Role.ALLOWER,
        lifecycle: AllowanceStatus = AllowanceStatus.PROPOSED,
    ) = PaykitAllowance(
        id = id,
        counterparty = BOB,
        role = role,
        lifecycle = lifecycle,
        isProposedByMe = false,
        perPaymentMaxSats = 1uL,
        monthlyLimitSats = 2uL,
    )

    /** A subscription that has these [periods] due. */
    private fun subscribed(vararg periods: PaykitIncomingRequest) = mock<PaykitIncomingRequest> {
        on { id } doReturn periods.first().id
        on { isSubscribed } doReturn true
        on { duePayments() } doReturn periods.toList()
    }

    private suspend fun PaymentRequestPresenter.presentNext(
        canPresent: suspend () -> Boolean,
        present: (PaykitIncomingRequest, List<PaykitDestination>?) -> Unit,
    ) = presentNext(areAllowancesOn = { false }, canPresent) {
        if (it is PaykitNextToOpen.Request) present(it.request, it.destinations)
    }

    /** Whether a check opens an Allowance to answer. */
    private suspend fun PaymentRequestPresenter.presentNextAllowance(
        canPresent: suspend () -> Boolean,
        present: (PaykitAllowance) -> Unit,
    ): Boolean {
        var isOpened = false
        presentNext(areAllowancesOn = { true }, canPresent) {
            if (it !is PaykitNextToOpen.Allowance) return@presentNext
            isOpened = true
            present(it.allowance)
        }
        return isOpened
    }

    /** Whether a check opens a subscription to answer. */
    private suspend fun PaymentRequestPresenter.presentNextSubscription(
        canPresent: suspend () -> Boolean,
        present: (PaykitSubscription) -> Unit,
    ): Boolean {
        var isOpened = false
        presentNext(areAllowancesOn = { false }, canPresent) {
            if (it !is PaykitNextToOpen.Subscription) return@presentNext
            isOpened = true
            present(it.subscription)
        }
        return isOpened
    }

    private fun due(
        startsAt: ULong,
        status: PaykitIncomingRequest.Status = PaykitIncomingRequest.Status.PAYABLE,
    ) = payable(seed = 9, status = status).copy(
        recurrence = SubscriptionFrequency.DAILY.recurrence(0L),
        period = BillingPeriod(startsAt, startsAt + 1uL),
        isSubscribed = true,
    )
}
