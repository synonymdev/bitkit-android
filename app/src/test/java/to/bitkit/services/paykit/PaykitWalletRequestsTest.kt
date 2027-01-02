package to.bitkit.services.paykit

import androidx.lifecycle.viewModelScope
import com.synonym.paykit.AccountEvent
import com.synonym.paykit.AllowList
import com.synonym.paykit.AllowedPeer
import com.synonym.paykit.Amount
import com.synonym.paykit.BillingPeriod
import com.synonym.paykit.ConversionRate
import com.synonym.paykit.DeliveryEvent
import com.synonym.paykit.EndpointCandidate
import com.synonym.paykit.EndpointSource
import com.synonym.paykit.EntryReceipt
import com.synonym.paykit.InboxEvent
import com.synonym.paykit.ListEndpoint
import com.synonym.paykit.MessageDelivery
import com.synonym.paykit.MethodException
import com.synonym.paykit.MethodOutcome
import com.synonym.paykit.MethodPayment
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.OneTimeRequest
import com.synonym.paykit.OneTimeRequestList
import com.synonym.paykit.OneTimeRequestStatus
import com.synonym.paykit.PaidFor
import com.synonym.paykit.PayeeActivityList
import com.synonym.paykit.PayeeRequest
import com.synonym.paykit.PayeeStatus
import com.synonym.paykit.PaymentDecision
import com.synonym.paykit.PaymentEntry
import com.synonym.paykit.PaymentOptions
import com.synonym.paykit.PaymentOutcome
import com.synonym.paykit.PaymentRefusal
import com.synonym.paykit.PaymentResult
import com.synonym.paykit.PaymentStage
import com.synonym.paykit.PeriodView
import com.synonym.paykit.PriorPaymentDoubt
import com.synonym.paykit.Receipt
import com.synonym.paykit.RefusalKind
import com.synonym.paykit.ReplyGrant
import com.synonym.paykit.RequestConversion
import com.synonym.paykit.RequestDestination
import com.synonym.paykit.RequestDraft
import com.synonym.paykit.RequestId
import com.synonym.paykit.RequestLists
import com.synonym.paykit.SentAllowance
import com.synonym.paykit.SentRequest
import com.synonym.paykit.ShownDestination
import com.synonym.paykit.StorageException
import com.synonym.paykit.WalletEvent
import com.synonym.paykit.WalletEventData
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletFailure
import com.synonym.paykit.WalletPause
import com.synonym.paykit.WalletReceiveReport
import com.synonym.paykit.WalletRestoreState
import dagger.Lazy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argThat
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.check
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.mockingDetails
import org.mockito.kotlin.never
import org.mockito.kotlin.reset
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import to.bitkit.R
import to.bitkit.async.appScope
import to.bitkit.data.backup.PaykitWalletBackupStore
import to.bitkit.data.paykit.PaykitWalletStore
import to.bitkit.ext.fromHex
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.models.PaykitAllowanceLimits
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAsset
import to.bitkit.models.PaykitExchangeRate
import to.bitkit.models.PaykitRequestPrice
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.repositories.ConnectivityRepo
import to.bitkit.repositories.ConnectivityState
import to.bitkit.repositories.LightningRail
import to.bitkit.repositories.LightningState
import to.bitkit.repositories.OnchainSendBlockedError
import to.bitkit.repositories.PendingPaymentRepo
import to.bitkit.repositories.PubkyContactError
import to.bitkit.repositories.PubkyRepo
import to.bitkit.test.memoryKeychain
import to.bitkit.ui.screens.paymentrequests.PaymentRequestItem
import to.bitkit.ui.screens.paymentrequests.PaymentRequestsViewModel
import to.bitkit.utils.AppError
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource

@OptIn(ExperimentalCoroutinesApi::class)
class PaykitWalletRequestsTest {
    companion object {
        private val OWN_BYTES = ByteArray(32) { 1 }
        private val PAYER_BYTES = ByteArray(32) { 4 }
        private val PAYER = checkNotNull(PubkyPublicKeyFormat.fromBytes(PAYER_BYTES))
        private val OTHER_PAYEE = checkNotNull(PubkyPublicKeyFormat.fromBytes(ByteArray(32) { 5 }))
        private val HASH = ByteArray(32) { 9 }
        private val RECORD = ByteArray(8) { 7 }
        private val OTHER_HASH = ByteArray(32) { 10 }
    }

    @get:Rule
    val folder = TemporaryFolder()

    private val wallet = mock<NativeWallet>()
    private val reviewed = destination(PaykitBitcoin.amount(5uL))
    private val stage = PaykitPaymentPlans()
    private val orderPayments = mock<PaykitOrderPayments>()
    private val rails = mock<PaykitPaymentRails>()
    private val walletBackup = PaykitWalletBackupStore(memoryKeychain(), Json)
    private lateinit var receipts: PaykitReceipts
    private lateinit var orders: PaykitJsonFile<List<PaykitSentRequest>>
    private var storeChanges = 0

    /** Whether the feed is read at once, for each failed call that can have left a message. */
    private val messagesLeft = mutableListOf<Boolean>()
    private val storeReads = mutableListOf<Pair<NativeWallet, WalletReceiveReport>>()

    /** How many reads of the feed the wallet answered with its records listed. */
    private var readsAnswered = 0

    /** How often something read the feed, or can have. */
    private var looks = 0
    private var onListsReceived: (NativeWallet, Set<String>) -> Unit = { _, _ -> }
    private lateinit var sut: PaykitWalletRequests

    @Before
    fun setUp() {
        orders = PaykitJsonFile(File(folder.root, "sent.json"), ListSerializer(PaykitSentRequest.serializer())) {
            emptyList()
        }
        receipts = PaykitReceipts(
            PaykitJsonFile(File(folder.root, "receipts.json"), ListSerializer(PaykitReceipt.serializer())) {
                emptyList()
            },
        )
        val report = receiveReport()
        whenever { wallet.receive() }.thenReturn(report)
        whenever { orderPayments.find(any()) }.thenReturn(emptyMap())
        whenever { wallet.requests() }.thenReturn(requestList())
        whenever { wallet.blockedCounterparties() }.thenReturn(emptyList())
        whenever { wallet.recurringRequests() }.thenReturn(recurringRequestList())
        whenever { wallet.identity() }.thenReturn(OWN_BYTES)
        wallet.stubFromLists()
        sut = createSut()
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun bitcoin(sats: ULong) = PaykitRequestPrice(PaykitAmount(PaykitAsset.BTC, sats))

    private fun receiveReport(
        vararg events: WalletEvent,
        stopped: Boolean = false,
        more: Boolean = false,
        recordsUnlisted: String? = null,
        scopeKeysAwaited: Boolean = false,
    ) = mock<WalletReceiveReport> {
        on { this.events } doReturn events.toList()
        on { this.stopped } doReturn stopped
        on { this.more } doReturn more
        on { this.recordsUnlisted } doReturn recordsUnlisted
        on { this.scopeKeysAwaited } doReturn scopeKeysAwaited
    }

    private fun keptBatches() =
        WalletEvent(ByteArray(1), emptyList(), WalletEventData.Delivery(DeliveryEvent.KeptBatchesWaiting(1uL, "code")))

    private fun deferred() = WalletEvent(
        ByteArray(1),
        emptyList(),
        WalletEventData.Inbox(InboxEvent.ProtocolDeferred(1uL, null, "paykit", "allowance")),
    )

    private fun TestScope.changesSeen(): List<Unit> {
        val seen = mutableListOf<Unit>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sut.changes.collect { seen += it } }
        return seen
    }

    private fun journal() = PaykitMethodJournal(
        PaykitJsonFile(File(folder.root, "journal.json"), ListSerializer(PaykitMethodAttempt.serializer())) {
            emptyList()
        },
    )

    private fun checks() = PaykitPaymentChecks(
        PaykitJsonFile(File(folder.root, "checks.json"), ListSerializer(PaykitPaymentCheck.serializer())) {
            emptyList()
        },
    )

    private fun createSut(
        orderPayments: PaykitOrderPayments = this.orderPayments,
        canPayWithoutRequest: Boolean = false,
        savedContacts: List<String> = emptyList(),
        listSenders: Set<String> = emptySet(),
        effects: PaykitOutcomeEffects? = null,
        ioDispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
        clock: Clock = Clock.System,
        isPaused: () -> Boolean = { false },
        onPaused: (NativeWallet) -> Unit = {},
        isDeletingProfile: () -> Boolean = { false },
        openWallet: () -> NativeWallet? = { wallet },
        isOpen: (NativeWallet?) -> Boolean = { it === openWallet() },
        listedWallet: () -> NativeWallet? = openWallet,
        isReconciledSinceLoss: (NativeWallet) -> Boolean = { true },
        underWay: PaykitActionsUnderWay = PaykitActionsUnderWay(),
        storeWrites: StateFlow<Long> = MutableStateFlow(0L),
        readContacts: suspend () -> List<String> = { savedContacts },
        openCheck: () -> () -> Boolean = { { true } },
    ) = PaykitWalletRequests(
        wallet = openWallet,
        orders = orders,
        journal = journal(),
        ledger = PaykitJsonFile(
            File(folder.root, "outcomes.json"),
            MapSerializer(String.serializer(), PaykitOutcomeRank.serializer()),
        ) { emptyMap() },
        walletBackup = walletBackup,
        plans = stage,
        effects = { effects },
        usdtAddress = { "0xabc" },
        orderPayments = orderPayments,
        receipts = receipts,
        rails = { rails },
        ioDispatcher = ioDispatcher,
        clock = clock,
        canPayWithoutRequest = canPayWithoutRequest,
        onStoreChanged = { storeChanges++ },
        onMessageLeft = { messagesLeft += it },
        isPaused = isPaused,
        onPaused = onPaused,
        isDeletingProfile = isDeletingProfile,
        onReading = { _, _ -> looks++ },
        onReadAnswered = { readsAnswered++ },
        onStoreRead = { wallet, report, _ -> storeReads += wallet to report },
        savedContacts = { readContacts() },
        isListSender = { it in listSenders },
        onListsReceived = { wallet, senders -> onListsReceived(wallet, senders) },
        listedWallet = listedWallet,
        isOpen = isOpen,
        isReconciledSinceLoss = isReconciledSinceLoss,
        underWay = underWay,
        storeWrites = storeWrites,
        openCheck = openCheck,
    )

    private suspend fun PaykitWalletRequests.pay(id: RequestId, plan: PaykitPaymentPlan): PaykitPayResult =
        pay(id, plan, reviewed) { true }.result

    private suspend fun PaykitWalletRequests.payContact(publicKey: String, plan: PaykitPaymentPlan): PaykitPayResult =
        payContact(publicKey, plan, reviewed) { true }.result

    private fun request(
        seed: Byte,
        status: OneTimeRequestStatus,
        held: PaymentRefusal? = null,
        expiresAtMs: ULong? = null,
        deadlineMs: ULong? = null,
        label: String? = null,
        metadata: String? = null,
        reference: String = "Dinner",
    ) = mock<OneTimeRequest> {
        on { id } doReturn RequestId(PAYER_BYTES, ByteArray(32) { seed })
        on { amount } doReturn PaykitBitcoin.amount(1uL)
        on { paymentReference } doReturn reference
        on { this.status } doReturn status
        on { this.held } doReturn held
        on { proposalExpiresAtMs } doReturn expiresAtMs
        on { paymentDeadlineMs } doReturn deadlineMs
        on { this.label } doReturn label
        on { metadataJson } doReturn metadata?.encodeToByteArray()
    }

    private fun failure(code: String, refusal: PaymentRefusal? = null) = mock<WalletFailure> {
        on { code() } doReturn code
        on { refusal() } doReturn refusal
    }

    /** A failure of a call whose message Paykit kept, to send it later. */
    private fun keptFailure(code: String = "transport_no_answer") = failure(code).also {
        whenever(it.keptBatch()).thenReturn(ByteArray(1))
    }

    /** Reads the feed, while [meanwhile] happens. */
    private suspend fun read(report: WalletReceiveReport = receiveReport(), meanwhile: suspend () -> Unit = {}) {
        var next = meanwhile
        whenever(wallet.receive()).doSuspendableAnswer {
            next.also { next = {} }()
            report
        }
        sut.onRead(wallet, sut.receive(wallet))
    }

    /** Reads the feed of [wallet], which Paykit answers with [report]. */
    private suspend fun PaykitWalletRequests.readFeedAs(
        report: WalletReceiveReport,
        wallet: NativeWallet = this@PaykitWalletRequestsTest.wallet,
    ): PaykitFeedReadEnd {
        doReturn(report).whenever(wallet).receive()
        return onRead(wallet, receive(wallet))
    }

    @Test
    fun `the lists count as synced from the first feed read until the wallet closes or opens again`() = runTest {
        val changes = mutableListOf<Unit>()
        val collector = launch(UnconfinedTestDispatcher(testScheduler)) { sut.changes.collect { changes += it } }
        assertFalse(sut.isSynced)

        sut.onSynced()
        sut.onSynced()
        assertTrue(sut.isSynced)
        assertEquals(1, changes.size)

        sut.onReset()
        assertFalse(sut.isSynced)
        assertEquals(2, changes.size)
        collector.cancel()
    }

    @Test
    fun `paying stages the plan while Paykit pays and handles the outcome`() = runTest {
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
        val outcome = PaymentOutcome.Paid("attempt", "message")
        var staged: PaykitPaymentPlan? = null
        whenever(wallet.payRequest(any(), any())).doSuspendableAnswer {
            staged = stage.current
            PaymentResult(PaymentDecision.Outcome(outcome), emptyList())
        }
        whenever(wallet.payments()).thenReturn(emptyList())

        val result = sut.pay(RequestId(PAYER_BYTES, HASH), plan)

        assertEquals(plan.copy(payee = PAYER, destination = reviewed), staged?.copy(request = null))
        assertNull(stage.current)
        assertEquals(PaykitPayResult.Outcome(outcome), result)
        verify(wallet).acknowledgePaymentOutcome(outcome)
    }

    @Test
    fun `a payment ends with the first end of the request it is for`() = runTest {
        val id = RequestId(PAYER_BYTES, HASH)
        val nowMs = 10_000L
        val clock = mock<Clock> { on { now() } doReturn Instant.fromEpochMilliseconds(nowMs) }
        val sut = createSut(clock = clock)
        var staged: PaykitReviewedRequest? = null
        whenever(wallet.payRequest(any(), any())).doSuspendableAnswer {
            staged = stage.current?.request
            stage.began("attempt")
            throw WalletException.OutcomeUnknown(failure("unknown"))
        }
        val before = nowMs.toULong() - 1uL
        val after = nowMs.toULong() + 1uL
        val ends = listOf(
            incoming(id, OneTimeRequestStatus.OPEN, expiresAtMs = before) to true,
            incoming(id, OneTimeRequestStatus.OPEN, expiresAtMs = after, deadlineMs = before) to true,
            incoming(id, OneTimeRequestStatus.OPEN, expiresAtMs = before, deadlineMs = after) to true,
            incoming(id, OneTimeRequestStatus.OPEN, deadlineMs = before) to true,
            incoming(id, OneTimeRequestStatus.OPEN, expiresAtMs = after, deadlineMs = after) to false,
            incoming(id, OneTimeRequestStatus.OPEN) to false,
        )

        ends.forEachIndexed { index, (request, isEnded) ->
            whenever(wallet.request(id)).thenReturn(request)

            sut.pay(id, PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL))

            assertEquals(PaykitIncomingRequest.key(id), staged?.key)
            assertEquals(PaykitPaymentFailure.REQUEST_EXPIRED.takeIf { isEnded }, staged?.refusal, "$index")
        }
    }

    @Test
    fun `the feed is read before a payment, unless it was just read to its end`() = runTest {
        val id = RequestId(PAYER_BYTES, HASH)
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
        val clock = mock<Clock>()
        fun at(ms: Long) = whenever(clock.now()).thenReturn(Instant.fromEpochMilliseconds(ms))
        whenever(wallet.payRequest(any(), any())).thenAnswer { throw WalletException.NotSent(failure("cancelled")) }
        val sut = createSut(clock = clock)
        suspend fun reads(): Int {
            clearInvocations(wallet)
            assertFailsWith<WalletException.NotSent> { sut.pay(id, plan) }
            val calls = mockingDetails(wallet).invocations.map { it.method.name }
            return calls.take(calls.indexOf("payRequest")).count { it == "receive" }
        }

        at(1_000L)
        assertEquals(PaykitFeedReadEnd.COMPLETE, sut.readFeedAs(receiveReport()))
        at(5_999L)
        assertEquals(0, reads())
        at(6_000L)
        assertEquals(1, reads())
        assertEquals(0, reads(), "the payment's own read counts too")

        at(20_000L)
        sut.readFeedAs(receiveReport(more = true))
        sut.readFeedAs(receiveReport(), wallet = mock())
        doReturn(receiveReport()).whenever(wallet).receive()
        assertEquals(1, reads(), "a read that stopped early, or of another wallet, says nothing")

        at(30_000L)
        val report = sut.receive(wallet)
        at(35_000L)
        sut.onRead(wallet, report)
        assertEquals(1, reads(), "a read is as old as Paykit's answer")
    }

    // What follows a read can wait for the network, as when Paykit is asked whether another phone took over.
    @Test
    fun `the feed's last answer counts, also when an older read ends after it or nothing follows it`() = runTest {
        whenever(wallet.payRequest(any(), any())).thenAnswer { throw WalletException.NotSent(failure("cancelled")) }
        val whole = receiveReport()
        val parts = listOf(receiveReport(more = true), receiveReport(stopped = true))
        for (part in parts) {
            for (endsLate in listOf(true, false)) {
                val name = "more ${part.more}, stopped ${part.stopped}, an older one ends late $endsLate"
                doReturn(whole).whenever(wallet).receive()
                val older = sut.receive(wallet)
                if (!endsLate) {
                    sut.onRead(wallet, older)
                    assertTrue(sut.wasLastReadWhole(wallet), name)
                    assertTrue(sut.wasLastReadToEnd(wallet), name)
                }

                doReturn(part).whenever(wallet).receive()
                val newer = sut.receive(wallet)
                if (endsLate) {
                    sut.onRead(wallet, newer)
                    sut.onRead(wallet, older)
                }
                assertFalse(sut.wasLastReadWhole(wallet), name)
                assertFalse(sut.wasLastReadToEnd(wallet), name)

                clearInvocations(wallet)
                doReturn(whole).whenever(wallet).receive()
                assertFailsWith<WalletException.NotSent> { sut.pay(RequestId(PAYER_BYTES, HASH), byHand) }
                verify(wallet).receive()
            }
        }
    }

    private val byHand = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
    private val unanswered = PaykitPayResult.Refused("transport_no_answer")
    private val paidOutcome = PaymentOutcome.Paid("attempt", "message")
    private val paid = PaymentResult(PaymentDecision.Outcome(paidOutcome), emptyList())

    @Test
    fun `a payment by hand ends soon while Paykit's server gives no answer, and Paykit isn't told to pay`() = runTest {
        val sut = createSut(ioDispatcher = StandardTestDispatcher(testScheduler))
        whenever(wallet.receive()).doSuspendableAnswer { awaitCancellation() }

        val result = withTimeout(10.seconds) { sut.pay(RequestId(PAYER_BYTES, HASH), byHand) }

        assertEquals(unanswered, result)
        assertTrue(sut.paying.value.isEmpty())
        assertEquals(PaykitPaymentNews(), sut.paymentNews.value)
        verify(wallet, never()).payRequest(any(), any())
    }

    @Test
    fun `no payment starts while the profile is being deleted, which is asked once the payment counts`() = runTest {
        val seen = mutableListOf<Boolean>()
        var isDeleting = true
        lateinit var sut: PaykitWalletRequests
        sut = createSut(
            canPayWithoutRequest = true,
            isDeletingProfile = {
                seen += sut.hasUnansweredPayment
                isDeleting
            },
        )
        val id = RequestId(PAYER_BYTES, HASH)
        val payments = listOf<suspend () -> PaykitPayResult>({ sut.pay(id, byHand) }, { sut.payContact(PAYER, byHand) })
        val paying = mutableListOf<Set<String>>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sut.paying.toList(paying) }

        for (pay in payments) assertFailsWith<PaykitWalletClosedError> { pay() }
        assertEquals(PaykitAutomaticPayResult.WAITING, sut.payUnderAllowance(id, "0303", 5uL) { true })

        assertEquals(listOf(true, true, true), seen)
        assertFalse(sut.hasUnansweredPayment)
        assertEquals(listOf(emptySet()), paying, "No list ever shows one as being paid")
        assertNull(sut.contactHold(PAYER))
        verify(wallet, never()).receive()
        verify(wallet, never()).payRequest(any(), any())
        verify(wallet, never()).payWithoutRequest(any(), any(), any())
        verify(wallet, never()).payUnderAllowance(any(), any(), anyOrNull())

        isDeleting = false
        whenever(wallet.payRequest(any(), any())).thenReturn(paid)
        whenever(wallet.payWithoutRequest(any(), any(), any())).thenReturn(paid)
        for (pay in payments) assertEquals(PaykitPayResult.Outcome(paidOutcome), pay())
    }

    @Test
    fun `a payment has no answer until Paykit gives one, also one that isn't confirmed yet`() = runTest {
        val sut = createSut(canPayWithoutRequest = true)
        val requestAnswer = CompletableDeferred<PaymentResult>()
        val contactAnswer = CompletableDeferred<PaymentResult>()
        val pending = PaymentResult(PaymentDecision.Outcome(PaymentOutcome.Pending("attempt")), emptyList())
        whenever(wallet.payments()).thenReturn(emptyList())
        whenever(wallet.payRequest(any(), any())).doSuspendableAnswer { requestAnswer.await() }
        whenever(wallet.payWithoutRequest(any(), any(), any())).doSuspendableAnswer { contactAnswer.await() }
        val request = async { sut.pay(RequestId(PAYER_BYTES, HASH), byHand) }
        val contact = async { sut.payContact(OTHER_PAYEE, byHand) }
        runCurrent()
        val whileBoth = sut.hasUnansweredPayment
        assertFalse(sut.closeUnlessPaying { fail("A payment has no answer yet") })
        requestAnswer.complete(pending)
        request.await()
        val whileOne = sut.hasUnansweredPayment
        contactAnswer.complete(pending)
        contact.await()

        assertEquals(listOf(true, true), listOf(whileBoth, whileOne))
        assertFalse(sut.hasUnansweredPayment)
        var closes = 0
        assertTrue(sut.closeUnlessPaying { closes++ })
        assertEquals(1, closes)
    }

    @Test
    fun `a payment that starts as its wallet begins to close counts only once the close has begun`() {
        var hasBegun = false
        val seen = mutableListOf<Boolean>()
        val sut = createSut(
            // Asked right after the payment counts.
            isDeletingProfile = {
                seen += hasBegun
                true
            },
        )
        val payer = thread(start = false) {
            runBlocking { sut.payUnderAllowance(RequestId(PAYER_BYTES, HASH), "0303", 5uL) { true } }
        }

        val isClosing = sut.closeUnlessPaying {
            payer.start()
            // It waits here, or went on and has ended.
            while (payer.isAlive && payer.state != Thread.State.BLOCKED) Thread.sleep(1)
            hasBegun = true
        }
        payer.join()

        assertTrue(isClosing)
        assertEquals(listOf(true), seen)
    }

    @Test
    fun `a payment by hand is stopped after five seconds, then each second until it answers`() = runTest {
        val sut = createSut(ioDispatcher = StandardTestDispatcher(testScheduler), canPayWithoutRequest = true)
        val waitEnded = WalletException.RetryLater(failure("wait_ended"))
        val ended = PaymentResult(PaymentDecision.Error(waitEnded), emptyList())
        val payments = listOf<suspend () -> PaykitPayResult>(
            { sut.pay(RequestId(PAYER_BYTES, HASH), byHand) },
            { sut.payContact(PAYER, byHand) },
        )
        for ((index, pay) in payments.withIndex()) {
            // The second stop is the one that ends it, as the first can end another call.
            val left = Channel<Unit>(Channel.UNLIMITED)
            suspend fun answer(): PaymentResult {
                repeat(2) { left.receive() }
                return ended
            }
            whenever(wallet.payRequest(any(), any())).doSuspendableAnswer { answer() }
            whenever(wallet.payWithoutRequest(any(), any(), any())).doSuspendableAnswer { answer() }
            val stops = stopsOf(wallet) { left.trySend(Unit) }

            assertEquals(PaykitPayResult.Refused("wait_ended"), withTimeout(60.seconds) { pay() }, "$index")
            val key = PaykitIncomingRequest.key(RequestId(PAYER_BYTES, HASH))
            if (index == 0) assertTrue(sut.wasNeverMade(key), "It can be tried again without a read")

            advanceTimeBy(20.seconds)
            assertEquals(listOf(5L, 6L), stops, "$index")
            assertTrue(sut.paying.value.isEmpty())
            whenever(wallet.payRequest(any(), any())).doSuspendableAnswer { paid }
            whenever(wallet.payWithoutRequest(any(), any(), any())).doSuspendableAnswer { paid }
            assertEquals(PaykitPayResult.Outcome(paidOutcome), pay(), "Nothing was paid, so it can be at once: $index")
        }
    }

    /**
     * Has the wallet make each payment by hand in [time], unless what this returns stops it before, by when nothing was
     * paid.
     */
    private suspend fun paysIn(time: Duration): () -> Unit {
        val waitEnded = WalletException.RetryLater(failure("wait_ended"))
        var underWay = CompletableDeferred<PaymentResult>()
        suspend fun pay(): PaymentResult {
            val call = CompletableDeferred<PaymentResult>().also { underWay = it }
            return withTimeoutOrNull(time) { call.await() } ?: paid
        }
        whenever(wallet.payRequest(any(), any())).doSuspendableAnswer { pay() }
        whenever(wallet.payPeriod(any(), any(), any())).doSuspendableAnswer { pay() }
        whenever(wallet.payWithoutRequest(any(), any(), any())).doSuspendableAnswer { pay() }
        return { underWay.complete(PaymentResult(PaymentDecision.Error(waitEnded), emptyList())) }
    }

    @Test
    fun `a payment by hand goes through that Paykit is told to make only after more than five seconds`() = runTest {
        val id = RequestId(PAYER_BYTES, HASH)
        val period = shown(id).copy(
            recurrence = SubscriptionFrequency.DAILY.recurrence(0L),
            period = BillingPeriod(startsAt = 5uL, endsAt = 9uL),
            isSubscribed = true,
        )
        val lnurl = reviewed.copy(endpoint = PaykitBitcoin.LIGHTNING_LNURL, payload = "lnurl1pay")
        val payments = mapOf<String, suspend (PaykitWalletRequests) -> PaykitPayResult>(
            "request" to { it.pay(id, byHand) },
            "period" to { it.payPeriod(period, byHand, reviewed) { true }.result },
            "contact" to { it.payContact(PAYER, byHand, lnurl) { true }.result },
        )
        val report = receiveReport()
        whenever(wallet.receive()).doSuspendableAnswer {
            delay(6.5.seconds)
            report
        }
        whenever(rails.invoice(any(), any(), anyOrNull())).doSuspendableAnswer {
            delay(6.5.seconds)
            "lnbcrt1"
        }
        val stop = paysIn(2.seconds)
        val ends = payments.mapValues { (_, pay) ->
            val sut = createSut(ioDispatcher = StandardTestDispatcher(testScheduler), canPayWithoutRequest = true)
            val stops = stopsOf(wallet, stop)
            val result = withTimeout(60.seconds) { pay(sut) }
            advanceTimeBy(20.seconds)
            result to stops
        }

        val expected = PaykitPayResult.Outcome(paidOutcome) to listOf(5L, 6L)
        assertEquals(payments.mapValues { expected }, ends)
    }

    @Test
    fun `a payment Paykit is told to make late is stopped once five more seconds are over`() = runTest {
        val sut = createSut(ioDispatcher = StandardTestDispatcher(testScheduler))
        val report = receiveReport()
        whenever(wallet.receive()).doSuspendableAnswer {
            delay(6.5.seconds)
            report
        }
        val stops = stopsOf(wallet, paysIn(40.seconds))

        val result = withTimeout(60.seconds) { sut.pay(RequestId(PAYER_BYTES, HASH), byHand) }

        assertEquals(PaykitPayResult.Refused("wait_ended"), result)
        assertEquals(listOf(5L, 6L, 11L), stops)
    }

    @Test
    fun `what holds the wallet before a payment is stopped five seconds after the tap, then the payment anew`() =
        runTest {
            val sut = createSut(ioDispatcher = StandardTestDispatcher(testScheduler))
            // Another call of the user has it.
            val turn = Mutex(locked = true)
            val report = receiveReport()
            whenever(wallet.receive()).doSuspendableAnswer { turn.withLock { report } }
            val stop = paysIn(40.seconds)
            val stops = stopsOf(wallet) { if (turn.isLocked) turn.unlock() else stop() }

            val result = withTimeout(60.seconds) { sut.pay(RequestId(PAYER_BYTES, HASH), byHand) }

            assertEquals(PaykitPayResult.Refused("wait_ended"), result)
            assertEquals(listOf(5L, 10L), stops)
        }

    @Test
    fun `no payment is stopped while the payment method pays, nor before five more seconds are over`() = runTest {
        val sut = createSut(ioDispatcher = StandardTestDispatcher(testScheduler))
        val pending = PaymentOutcome.Pending("attempt")
        val answer = CompletableDeferred<PaymentResult>()
        whenever(wallet.payRequest(any(), any())).doSuspendableAnswer {
            delay(3.seconds)
            stage.began("attempt")
            // Paykit can ask for the same payment again, which then ends between two looks.
            for (seconds in listOf(12.0, 0.2)) {
                sut.journal.running.start("attempt")
                delay(seconds.seconds)
                sut.journal.running.end("attempt")
                delay(4.3.seconds)
            }
            answer.await()
        }
        val stops = stopsOf(wallet) {
            answer.complete(PaymentResult(PaymentDecision.Outcome(pending), emptyList()))
        }

        val result = withTimeout(60.seconds) { sut.pay(RequestId(PAYER_BYTES, HASH), byHand) }

        assertEquals(PaykitPayResult.Outcome(pending), result)
        assertEquals(listOf(25L), stops, "It paid until 15 and from 19.3 to 19.5")
    }

    @Test
    fun `no payment is stopped that has its answer, that no screen shows, or that an allowance makes`() = runTest {
        val sut = createSut(ioDispatcher = StandardTestDispatcher(testScheduler))
        val stops = stopsOf(wallet)
        val id = RequestId(PAYER_BYTES, HASH)
        whenever(wallet.payRequest(any(), any())).doSuspendableAnswer {
            delay(4.seconds)
            paid
        }
        assertEquals(PaykitPayResult.Outcome(paidOutcome), sut.pay(id, byHand))
        advanceTimeBy(20.seconds)
        assertEquals(emptyList(), stops, "answered")

        whenever(wallet.payRequest(any(), any())).doSuspendableAnswer {
            delay(20.seconds)
            paid
        }
        var isShown = true
        val left = async { sut.pay(id, byHand, reviewed) { isShown } }
        advanceTimeBy(4.seconds)
        isShown = false
        left.await()
        assertEquals(emptyList(), stops, "left")

        // Its screen says that it went through long before Paykit does.
        whenever(wallet.payRequest(any(), any())).doSuspendableAnswer {
            sut.journal.begin(lightningAttempt().copy(state = PaykitMethodAttempt.State.PAID))
            stage.began("attempt")
            delay(20.seconds)
            paid
        }
        sut.pay(id, byHand)
        advanceTimeBy(20.seconds)
        assertEquals(emptyList(), stops, "shown as sent")

        whenever(wallet.payUnderAllowance(any(), any(), anyOrNull())).doSuspendableAnswer {
            delay(20.seconds)
            paid
        }
        // Another request, as an Allowance pays none that was answered by hand.
        sut.payUnderAllowance(RequestId(PAYER_BYTES, OTHER_HASH), "0303", 5uL) { true }
        verify(wallet).payUnderAllowance(any(), any(), anyOrNull())
        assertEquals(emptyList(), stops, "automatic")
    }

    @Test
    fun `a payment goes out once the record of the one before it is no longer waited for`() = runTest {
        val clock = object : Clock {
            override fun now() = Instant.fromEpochMilliseconds(testScheduler.currentTime)
        }
        val sut = createSut(ioDispatcher = StandardTestDispatcher(testScheduler), clock = clock)
        val turn = Mutex()
        val stopped = CompletableDeferred<Unit>()
        val report = receiveReport()
        whenever(wallet.receive()).doSuspendableAnswer { turn.withLock { report } }
        val paidFor = mutableListOf<RequestId>()
        whenever(wallet.payRequest(any(), any())).doSuspendableAnswer { call ->
            turn.withLock {
                val id = call.getArgument<RequestId>(0).also { paidFor += it }
                val attemptId = "attempt${paidFor.size}"
                sut.journal.begin(lightningAttempt().copy(attemptId = attemptId, paymentHash = attemptId))
                stage.began(attemptId)
                sut.journal.update(attemptId) { it.copy(state = PaykitMethodAttempt.State.PAID) }
                if (id.requestHash.contentEquals(HASH)) stopped.await()
                PaymentResult(PaymentDecision.Outcome(PaymentOutcome.PaidOutcomeUnwritten(attemptId)), emptyList())
            }
        }
        val stops = stopsOf(wallet) { stopped.complete(Unit) }
        val first = RequestId(PAYER_BYTES, HASH)
        val second = RequestId(ByteArray(32) { 5 }, OTHER_HASH)

        val firstResult = sut.pay(first, byHand)
        assertEquals(PaykitPayResult.Outcome(PaymentOutcome.PaidUnreported("attempt1")), firstResult)
        // Long enough for the next payment to read the feed first, which waits for its turn too.
        advanceTimeBy(20.seconds)
        assertEquals(emptyList(), stops)
        val secondResult = withTimeout(60.seconds) { sut.pay(second, byHand) }

        assertEquals(PaykitPayResult.Outcome(PaymentOutcome.PaidUnreported("attempt2")), secondResult)
        assertEquals(listOf(25L), stops)
        assertEquals(listOf(first, second), paidFor)
    }

    @Test
    fun `a contact opens once the record of the payment before it is no longer waited for`() = runTest {
        val sut = createSut(ioDispatcher = StandardTestDispatcher(testScheduler), canPayWithoutRequest = true)
        val turn = Mutex()
        val stopped = CompletableDeferred<Unit>()
        whenever(wallet.payRequest(any(), any())).doSuspendableAnswer {
            turn.withLock {
                sut.journal.begin(lightningAttempt())
                stage.began("attempt")
                sut.journal.running.start("attempt")
                sut.journal.update("attempt") { it.copy(state = PaykitMethodAttempt.State.PAID) }
                sut.journal.running.end("attempt")
                stopped.await()
                PaymentResult(PaymentDecision.Outcome(PaymentOutcome.PaidOutcomeUnwritten("attempt")), emptyList())
            }
        }
        whenever(wallet.contactDestinationPreview(any(), any(), any())).doSuspendableAnswer {
            turn.withLock { throw WalletException.RetryLater(failure("waiting_for_list")) }
        }
        val stops = stopsOf(wallet) { stopped.complete(Unit) }
        sut.pay(RequestId(PAYER_BYTES, HASH), byHand)
        advanceTimeBy(20.seconds)
        assertEquals(emptyList(), stops, "Not after a payment by itself")

        val opened = async { PaykitContactPayment.resolve(sut, PAYER) }
        advanceTimeBy(5.5.seconds)
        val isOpened = opened.isCompleted
        stopped.complete(Unit)

        assertIs<PaykitContactPayment.Failure>(opened.await())
        assertTrue(isOpened)
        assertEquals(listOf(25L), stops)
        verify(wallet).payRequest(any(), any())
        assertEquals(PaykitMethodAttempt.State.PAID, sut.journal.attempt("attempt")?.state)
        advanceTimeBy(20.seconds)
        assertEquals(listOf(25L), stops, "Not after its answer")
    }

    @Test
    fun `nothing is stopped for a contact while any payment is made, nor after it was left`() = runTest {
        val sut = createSut(ioDispatcher = StandardTestDispatcher(testScheduler))
        val stops = stopsOf(wallet)
        // One from before says nothing.
        sut.journal.running.start("earlier")
        sut.journal.running.end("earlier")
        var isShown = true
        val waiting = launch { sut.stopWaitsBeforePreview { isShown } }

        advanceTimeBy(5.5.seconds)
        assertEquals(listOf(5L), stops)
        sut.journal.running.start("other")
        advanceTimeBy(10.seconds)
        sut.journal.running.end("other")
        assertEquals(listOf(5L), stops)
        // It returned at 15.5, which the look at 16 sees.
        advanceTimeBy(6.seconds)
        assertEquals(listOf(5L, 21L), stops)

        isShown = false
        advanceTimeBy(10.seconds)
        assertEquals(listOf(5L, 21L), stops)
        assertTrue(waiting.isCompleted)
    }

    @Test
    fun `a contact's details are given up on once nothing comes for nine seconds, and a late answer is dropped`() =
        runTest {
            val writes = MutableStateFlow(0L)
            val sut = createSut(
                ioDispatcher = StandardTestDispatcher(testScheduler),
                canPayWithoutRequest = true,
                storeWrites = writes,
            )
            val late = CompletableDeferred<Unit>()
            whenever(wallet.contactDestinationPreview(any(), any(), any())).doSuspendableAnswer {
                late.await()
                listOf(shown(reviewed))
            }
            fun open() = async { PaykitContactPayment.resolve(sut, PAYER) }
            val opened = open()

            advanceTimeBy(8.seconds)
            writes.update { it + 1 }
            advanceTimeBy(8.9.seconds)
            val isOver = mutableListOf(opened.isCompleted)
            advanceTimeBy(0.2.seconds)
            isOver += opened.isCompleted
            // The first one is still under way.
            val again = open()
            advanceTimeBy(9.1.seconds)
            isOver += again.isCompleted
            late.complete(Unit)
            advanceTimeBy(1.minutes)

            assertEquals(listOf(false, true, true), isOver, "Nine seconds after Paykit wrote something")
            val unconfirmed = PaykitContactPayment.Failure(R.string.wallet__payment_request_identity_unconfirmed)
            assertEquals<List<PaykitContactPayment>>(List(2) { unconfirmed }, listOf(opened.await(), again.await()))
            verify(wallet).contactDestinationPreview(any(), any(), any())
            verify(wallet, never()).payWithoutRequest(any(), any(), any())
        }

    @Test
    fun `whether one is a contact stays unknown once nothing comes for nine seconds`() = runTest {
        val contacts = CompletableDeferred<List<String>>()
        val sut = createSut(
            ioDispatcher = StandardTestDispatcher(testScheduler),
            canPayWithoutRequest = true,
            readContacts = { contacts.await() },
        )
        val refusal = WalletException.Permanent(failure("no_destination"))
        whenever(wallet.contactDestinationPreview(any(), any(), any())).thenAnswer { throw refusal }

        val asked = async { runCatching { sut.isContact(PAYER) } }
        val opened = async { PaykitContactPayment.resolve(sut, PAYER) }
        advanceTimeBy(9.1.seconds)
        val isOver = listOf(asked.isCompleted, opened.isCompleted)
        contacts.complete(emptyList())

        assertEquals(listOf(true, true), isOver)
        assertIs<PaykitRequestsError.NoAnswer>(asked.await().exceptionOrNull())
        val unconfirmed = PaykitContactPayment.Failure(R.string.wallet__payment_request_identity_unconfirmed)
        assertEquals<PaykitContactPayment>(unconfirmed, opened.await())
        val previews = argumentCaptor<PaymentOptions>()
        verify(wallet, atLeastOnce()).contactDestinationPreview(any(), any(), previews.capture())
        assertTrue(previews.allValues.none { it.publicEndpointsConfirmed }, "Never at its public details")
    }

    @Test
    fun `the feed is readable only once a read of it worked, and one just made is enough`() = runTest {
        val clock = object : Clock {
            override fun now() = Instant.fromEpochMilliseconds(testScheduler.currentTime)
        }
        val sut = createSut(ioDispatcher = StandardTestDispatcher(testScheduler), clock = clock)
        val report = receiveReport()
        val refusals = listOf(
            WalletException.RetryLater(failure("transport")),
            WalletException.OutcomeUnknown(failure("transport_no_answer")),
        )
        var read: suspend () -> WalletReceiveReport = { report }
        whenever(wallet.receive()).doSuspendableAnswer { read() }
        for (refusal in refusals) {
            read = { throw refusal }
            assertFalse(sut.isFeedReadable())
        }
        val stopped = receiveReport(stopped = true)
        read = { stopped }
        assertFalse(sut.isFeedReadable())

        read = { report }
        clearInvocations(wallet)
        assertTrue(sut.isFeedReadable())
        assertTrue(sut.isFeedReadable())
        verify(wallet).receive()

        advanceTimeBy(1.minutes)
        read = { awaitCancellation() }
        assertFalse(withTimeout(10.seconds) { sut.isFeedReadable() })
        assertFalse(createSut(openWallet = { null }).isFeedReadable())
    }

    @Test
    fun `a payment tried again waits for the read under way, and goes out once that is answered`() = runTest {
        val sut = createSut(ioDispatcher = StandardTestDispatcher(testScheduler))
        val answer = CompletableDeferred<WalletReceiveReport>()
        val report = receiveReport()
        whenever(wallet.receive()).doSuspendableAnswer { answer.await() }
        whenever(wallet.payRequest(any(), any())).thenReturn(paid)
        val id = RequestId(PAYER_BYTES, HASH)
        assertEquals(unanswered, withTimeout(10.seconds) { sut.pay(id, byHand) })

        val again = async { sut.pay(id, byHand) }
        runCurrent()
        answer.complete(report)

        assertEquals(PaykitPayResult.Outcome(paidOutcome), again.await())
        verify(wallet).receive()
        verify(wallet).payRequest(any(), any())
    }

    @Test
    fun `a payment by hand and a request to a contact go out while a push call gets no answer`() = runTest {
        val sut = createSut(ioDispatcher = StandardTestDispatcher(testScheduler))
        val report = receiveReport()
        whenever(wallet.receive()).thenReturn(report)
        whenever(wallet.payRequest(any(), any())).thenReturn(paid)
        val id = RequestId(PAYER_BYTES, HASH)
        whenever(wallet.sendRequest(any(), any())).thenReturn(SentRequest("msg", MessageDelivery.Accepted(1uL), id))
        backgroundScope.launch { sut.callingPush(wallet) { awaitCancellation() } }
        runCurrent()

        assertEquals(PaykitPayResult.Outcome(paidOutcome), sut.pay(id, byHand))
        sut.sendRequest(PAYER, bitcoin(1uL), "", null, emptyList())

        verify(wallet).payRequest(any(), any())
        verify(wallet).sendRequest(any(), any())
    }

    @Test
    fun `a read that ends without an answer is made once more before a payment by hand`() = runTest {
        val noAnswer = WalletException.OutcomeUnknown(failure("transport_no_answer"))
        val offline = WalletException.RetryLater(failure("transport"))
        val report = receiveReport()
        whenever(wallet.payRequest(any(), any())).thenReturn(paid)
        val left = ArrayDeque<() -> WalletReceiveReport>()
        whenever(wallet.receive()).thenAnswer { left.removeFirst()() }
        suspend fun pay(vararg reads: () -> WalletReceiveReport): Pair<PaykitPayResult, List<String>> {
            left += reads
            clearInvocations(wallet)
            val result = createSut().pay(RequestId(PAYER_BYTES, HASH), byHand)
            val calls = mockingDetails(wallet).invocations.map { it.method.name }
            return result to calls.filter { it == "receive" || it == "payRequest" }
        }
        val success = PaykitPayResult.Outcome(paidOutcome)

        assertEquals(success to listOf("receive", "receive", "payRequest"), pay({ throw noAnswer }, { report }))
        assertEquals(unanswered to listOf("receive", "receive"), pay({ throw noAnswer }, { throw noAnswer }))
        assertEquals(success to listOf("receive", "payRequest"), pay({ throw offline }))
    }

    @Test
    fun `a read made once more before a payment by hand has the whole wait again`() = runTest {
        val sut = createSut(ioDispatcher = StandardTestDispatcher(testScheduler))
        val noAnswer = WalletException.OutcomeUnknown(failure("transport_no_answer"))
        val report = receiveReport()
        val left = ArrayDeque(listOf({ throw noAnswer }, { report }))
        whenever(wallet.receive()).doSuspendableAnswer {
            delay(8.seconds)
            left.removeFirst()()
        }
        whenever(wallet.payRequest(any(), any())).thenReturn(paid)

        assertEquals(PaykitPayResult.Outcome(paidOutcome), sut.pay(RequestId(PAYER_BYTES, HASH), byHand))
    }

    @Test
    fun `a payment by hand waits while a slow read goes on, however long another payment takes`() = runTest {
        val writes = MutableStateFlow(0L)
        val sut = createSut(ioDispatcher = StandardTestDispatcher(testScheduler), storeWrites = writes)
        whenever(wallet.receive()).doSuspendableAnswer {
            repeat(5) {
                delay(8.seconds)
                writes.value++
            }
            awaitCancellation()
        }
        suspend fun secondsOfAPayment(): Long {
            val startedAtMs = currentTime
            assertEquals(unanswered, withTimeout(60.seconds) { sut.pay(RequestId(PAYER_BYTES, HASH), byHand) })
            return (currentTime - startedAtMs) / 1_000
        }

        assertEquals(49L, secondsOfAPayment(), "the last write came after 40")

        launch {
            stage.during(byHand.copy(payee = OTHER_PAYEE)) {
                stage.began("other")
                delay(25.seconds)
            }
        }
        runCurrent()
        assertEquals(9L, secondsOfAPayment(), "nothing was written since")
        verify(wallet, never()).payRequest(any(), any())
    }

    @Test
    fun `a request whose payment got no answer is payable at once, and its review ends as soon as the payment`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val sut = createSut(ioDispatcher = StandardTestDispatcher(testScheduler))
            val id = RequestId(PAYER_BYTES, HASH)
            val answer = CompletableDeferred<WalletReceiveReport>()
            val report = receiveReport()
            val listed = requestList(request(9, OneTimeRequestStatus.OPEN))
            // The wallet lists nothing until the call before is over.
            var before: Deferred<*> = CompletableDeferred(Unit)
            whenever(wallet.receive()).doSuspendableAnswer {
                before = answer
                answer.await()
            }
            whenever(wallet.requests()).doSuspendableAnswer {
                before.await()
                listed
            }
            whenever(wallet.blockedCounterparties()).doSuspendableAnswer {
                before.await()
                emptyList()
            }
            val list = createList(sut)
            fun status() = list.uiState.value.incoming.single().status
            runCurrent()
            assertEquals(PaykitIncomingRequest.Status.PAYABLE, status())

            val payment = async { sut.pay(id, byHand) }
            runCurrent()
            assertEquals(PaykitIncomingRequest.Status.BEING_PAID, status())
            assertEquals(unanswered, payment.await())
            runCurrent()
            assertEquals(PaykitIncomingRequest.Status.PAYABLE, status())
            assertFailsWith<PaykitRequestsError.NoAnswer> {
                withTimeout(10.seconds) { sut.destinations(id, held = null) }
            }

            answer.complete(report)
            whenever(wallet.payRequest(any(), any())).thenAnswer {
                before = CompletableDeferred<Unit>()
                paid
            }
            assertEquals(PaykitPayResult.Outcome(paidOutcome), sut.pay(id, byHand))
            runCurrent()
            assertEquals(PaykitIncomingRequest.Status.BEING_PAID, status(), "Paykit was told to pay this time")
            list.viewModelScope.cancel()
        }

    @Test
    fun `a request a payment went out for isn't payable again when another payment of it gets no answer`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val clock = object : Clock {
            override fun now() = Instant.fromEpochMilliseconds(testScheduler.currentTime)
        }
        val sut = createSut(ioDispatcher = StandardTestDispatcher(testScheduler), clock = clock)
        val id = RequestId(PAYER_BYTES, HASH)
        val report = receiveReport()
        val listed = requestList(request(9, OneTimeRequestStatus.OPEN))
        var isPaid = false
        // Nothing answers any more once it was paid, so the list still shows what it read before.
        whenever(wallet.receive()).doSuspendableAnswer { if (isPaid) awaitCancellation() else report }
        whenever(wallet.requests()).doSuspendableAnswer { if (isPaid) awaitCancellation() else listed }
        whenever(wallet.payRequest(any(), any())).thenAnswer {
            isPaid = true
            paid
        }
        val list = createList(sut, clock)
        runCurrent()
        assertEquals(PaykitPayResult.Outcome(paidOutcome), sut.pay(id, byHand))
        delay(1.minutes)

        assertEquals(unanswered, sut.pay(id, byHand))
        runCurrent()

        assertEquals(PaykitIncomingRequest.Status.BEING_PAID, list.uiState.value.incoming.single().status)
        list.viewModelScope.cancel()
    }

    @Test
    fun `a request listed anew while its payment gets ready is payable again when that gets no answer`() =
        withListBeforePayment { sut, status, payment ->
            sut.notifyChanged()
            runCurrent()
            assertEquals(PaykitIncomingRequest.Status.BEING_PAID, status())

            assertEquals(unanswered, payment.await())
            runCurrent()

            assertEquals(PaykitIncomingRequest.Status.PAYABLE, status())
        }

    @Test
    fun `a request read while its payment gets ready still shows as expired in time after no answer`() =
        withListBeforePayment { sut, status, payment ->
            // As the app does when it comes back to the foreground, which changes no list.
            sut.incomingRequests()
            assertEquals(unanswered, payment.await())
            runCurrent()
            assertEquals(PaykitIncomingRequest.Status.PAYABLE, status())

            advanceTimeBy(12_000L - currentTime)
            runCurrent()

            assertEquals(PaykitIncomingRequest.Status.EXPIRED, status())
        }

    /**
     * Runs [block] with a payment by hand that asks for its invoice first and gets no answer from Paykit's server then,
     * for a request that expires after 12 seconds, and with the status the list shows. The wallet lists nothing more
     * once it waits for that answer.
     */
    private fun withListBeforePayment(
        block: suspend TestScope.(
            sut: PaykitWalletRequests,
            status: () -> PaykitIncomingRequest.Status,
            payment: Deferred<PaykitPayResult>,
        ) -> Unit,
    ) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val clock = object : Clock {
            override fun now() = Instant.fromEpochMilliseconds(testScheduler.currentTime)
        }
        val sut = createSut(ioDispatcher = StandardTestDispatcher(testScheduler), clock = clock)
        val listed = requestList(request(9, OneTimeRequestStatus.OPEN, expiresAtMs = 12_000uL))
        var isWaiting = false
        whenever(wallet.receive()).doSuspendableAnswer {
            isWaiting = true
            awaitCancellation()
        }
        whenever(wallet.requests()).doSuspendableAnswer { if (isWaiting) awaitCancellation() else listed }
        whenever(rails.invoice(any(), any(), anyOrNull())).doSuspendableAnswer {
            delay(1.seconds)
            "lnbcrt1"
        }
        val list = createList(sut, clock)
        runCurrent()
        val lnurl = reviewed.copy(endpoint = PaykitBitcoin.LIGHTNING_LNURL, payload = "lnurl1pay")
        val payment = async { sut.pay(RequestId(PAYER_BYTES, HASH), byHand, lnurl) { true }.result }
        runCurrent()

        block(sut, { list.uiState.value.incoming.single().status }, payment)
        list.viewModelScope.cancel()
    }

    @Test
    fun `only a request Paykit still lists as open keeps what it was before this app paid it`() {
        val before = listOf(
            OneTimeRequestStatus.OPEN,
            OneTimeRequestStatus.HELD,
            OneTimeRequestStatus.BEING_PAID_HERE,
            OneTimeRequestStatus.MAY_BE_PAID,
        ).associateWith {
            PaykitIncomingRequest.from(request(9, it), PAYER, nowMs = 0L, isBeingPaid = true).statusBeforePayment
        }

        assertEquals(
            mapOf(
                OneTimeRequestStatus.OPEN to PaykitIncomingRequest.Status.PAYABLE,
                OneTimeRequestStatus.HELD to PaykitIncomingRequest.Status.HELD,
                OneTimeRequestStatus.BEING_PAID_HERE to null,
                OneTimeRequestStatus.MAY_BE_PAID to null,
            ),
            before,
        )
    }

    @Test
    fun `a request declined during its payment is declined when that is never made`() {
        for (status in listOf(OneTimeRequestStatus.OPEN, OneTimeRequestStatus.HELD)) {
            val paying = PaykitIncomingRequest.from(request(9, status), PAYER, nowMs = 0L, isBeingPaid = true)

            val declined = paying.declined()

            assertEquals(PaykitIncomingRequest.Status.BEING_PAID, declined.status)
            assertEquals(PaykitIncomingRequest.Status.DECLINED, declined.statusBeforePayment)
        }
    }

    private suspend fun createList(
        requests: PaykitWalletRequests,
        clock: Clock = Clock.System,
    ): PaymentRequestsViewModel {
        val allowances = mock<PaykitWalletAllowances> { on { changes } doReturn MutableSharedFlow() }
        val service = mock<PaykitWalletService>()
        whenever(service.warnedPayments()).thenReturn(emptyList())
        val pubkyRepo = mock<PubkyRepo> {
            on { publicKey } doReturn MutableStateFlow(null)
            on { awaitsSession } doReturn MutableStateFlow(false)
            on { contactsLoadVersion } doReturn MutableStateFlow(0L)
            on { contacts } doReturn MutableStateFlow(emptyList())
            on { namedContacts } doReturn MutableStateFlow(emptyList())
            on { legacyPayments() } doReturn emptyMap()
        }
        return PaymentRequestsViewModel(mock(), requests, allowances, service, pubkyRepo, clock)
    }

    @Test
    fun `what a read left behind by a payment brings is dropped once another wallet is open`() = runTest {
        var open = wallet
        val effects = mock<PaykitOutcomeEffects>()
        val sut = createSut(
            effects = effects,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            openWallet = { open },
        )
        val answer = CompletableDeferred<WalletReceiveReport>()
        val report = receiveReport()
        whenever(wallet.receive()).doSuspendableAnswer { answer.await() }
        whenever(wallet.paymentOutcomes()).thenReturn(listOf(paidOutcome))
        assertEquals(unanswered, sut.pay(RequestId(PAYER_BYTES, HASH), byHand))

        val next = mock<NativeWallet>()
        open = next
        sut.onReset()
        answer.complete(report)
        runCurrent()

        verify(wallet).paymentOutcomes()
        verify(wallet, never()).acknowledgePaymentOutcome(any())
        verifyNoInteractions(effects, next)
    }

    @Test
    fun `a read left behind by a payment can be waited for until all it brought is noted`() = runTest {
        val sut = createSut(ioDispatcher = StandardTestDispatcher(testScheduler))
        sut.awaitReadToPay()
        val answer = CompletableDeferred<WalletReceiveReport>()
        val outcomes = CompletableDeferred<List<PaymentOutcome>>()
        val report = receiveReport()
        whenever(wallet.receive()).doSuspendableAnswer { answer.await() }
        whenever(wallet.paymentOutcomes()).doSuspendableAnswer { outcomes.await() }
        assertEquals(unanswered, sut.pay(RequestId(PAYER_BYTES, HASH), byHand))

        val wait = launch { sut.awaitReadToPay() }
        runCurrent()
        assertFalse(wait.isCompleted)
        answer.complete(report)
        runCurrent()
        assertEquals(listOf(wallet to report), storeReads)
        assertFalse(wait.isCompleted, "its outcomes are still read")

        outcomes.complete(emptyList())
        runCurrent()
        assertTrue(wait.isCompleted)
    }

    @Test
    fun `another store knows nothing of a payment that was never made`() = runTest {
        val sut = createSut(ioDispatcher = StandardTestDispatcher(testScheduler))
        val id = RequestId(PAYER_BYTES, HASH)
        whenever(wallet.receive()).doSuspendableAnswer { awaitCancellation() }
        assertEquals(unanswered, sut.pay(id, byHand))
        assertTrue(sut.wasNeverMade(PaykitIncomingRequest.key(id)))

        sut.forgetPayments()

        assertFalse(sut.wasNeverMade(PaykitIncomingRequest.key(id)))
    }

    @Test
    fun `a wallet was read whole once a read brought all it did itself, until it closes or opens again`() =
        runTest {
            for (report in listOf(
                receiveReport(more = true),
                receiveReport(stopped = true),
                receiveReport(recordsUnlisted = "code"),
                receiveReport(keptBatches()),
            )) {
                read(report)
                assertFalse(sut.wasReadWhole(wallet))
            }

            // The keys of others can take until the identity's signer is online.
            for (report in listOf(receiveReport(deferred()), receiveReport(scopeKeysAwaited = true))) {
                read(report)
                read(receiveReport(more = true))
                assertTrue(sut.wasReadWhole(wallet), "Once is enough")
                assertFalse(sut.wasReadWhole(mock()))

                sut.onReset()
                assertFalse(sut.wasReadWhole(wallet))
            }
        }

    @Test
    fun `a push call counts as a read of the feed only while Paykit owes its first one, or can't say so`() = runTest {
        suspend fun countsAsRead(): Boolean {
            val before = looks
            assertEquals("registered", sut.callingPush(wallet) { "registered" })
            return looks > before
        }
        for (owesRead in listOf(true, false)) {
            whenever(wallet.restoreState()).thenReturn(WalletRestoreState(owesRead, cursor = null, alarm = null))
            assertEquals(owesRead, countsAsRead())
        }

        whenever(wallet.restoreState()).thenAnswer { throw WalletException.Closed() }
        assertTrue(countsAsRead())
    }

    @Test
    fun `what waits for the first read Paykit owes goes on once the wallet reconciled, or when it can't say so`() =
        runTest {
            whenever(wallet.restoreState()).thenReturn(WalletRestoreState(true, cursor = null, alarm = null))
            val waiting = launch { sut.awaitReconciled(wallet) }
            runCurrent()
            sut.onReconciled()
            runCurrent()
            assertTrue(waiting.isActive)

            whenever(wallet.restoreState()).thenReturn(WalletRestoreState(false, cursor = null, alarm = null))
            sut.onReconciled()
            runCurrent()
            assertTrue(waiting.isCompleted)

            whenever(wallet.restoreState()).thenAnswer { throw WalletException.Closed() }
            sut.awaitReconciled(wallet)
        }

    @Test
    fun `no second allowance goes out for one that may be on its way until a read since then is whole`() = runTest {
        val offline = WalletException.RetryLater(failure("transport_no_answer"))
        val unclear = WalletException.OutcomeUnknown(keptFailure())
        val kept = SentAllowance(RECORD, "id", "message", MessageDelivery.Kept(ByteArray(1)))
        val report = receiveReport()
        var receive: suspend () -> WalletReceiveReport = { report }
        var propose: () -> SentAllowance = { kept }
        whenever(wallet.receive()).doSuspendableAnswer { receive() }
        whenever(wallet.allowances()).thenReturn(allowanceList())
        whenever(wallet.proposeExecutableAllowance(any(), any(), any())).thenAnswer { propose() }
        val allowances = createAllowances()
        for ((name, answer) in listOf("unclear" to { throw unclear }, "kept" to { kept })) {
            receive = { report }
            propose = answer
            sut.catchUp(wallet)
            // One that begins before the proposal and ends after it says nothing.
            val earlier = CompletableDeferred<WalletReceiveReport>()
            receive = { earlier.await() }
            val reading = launch(UnconfinedTestDispatcher(testScheduler)) { sut.receive(wallet) }
            receive = { throw offline }
            clearInvocations(wallet)
            assertEquals(name == "kept", allowances.propose().isSuccess, name)
            earlier.complete(report)
            reading.join()

            assertEquals(offline, allowances.propose().exceptionOrNull(), name)
            verify(wallet).proposeExecutableAllowance(any(), any(), any())

            receive = { report }
            assertEquals(name == "kept", allowances.propose().isSuccess, name)
            verify(wallet, times(2)).proposeExecutableAllowance(any(), any(), any())
        }
    }

    @Test
    fun `after an allowance that was sent the next one goes out without another read of the feed`() = runTest {
        whenever(wallet.allowances()).thenReturn(allowanceList())
        whenever(wallet.proposeExecutableAllowance(any(), any(), any()))
            .thenReturn(SentAllowance(RECORD, "id", "message", MessageDelivery.Accepted(1uL)))
        val allowances = createAllowances()
        sut.catchUp(wallet)
        clearInvocations(wallet)

        repeat(2) { assertTrue(allowances.propose().isSuccess) }

        verify(wallet, times(2)).proposeExecutableAllowance(any(), any(), any())
        verify(wallet, never()).receive()
    }

    // That read sent what was kept, so nothing holds the button any more.
    @Test
    fun `no second allowance goes out while the list waits for a key, also once the first one is over`() = runTest {
        val actions = PaykitActionsUnderWay()
        sut = createSut(underWay = actions)
        val kept = SentAllowance(RECORD, "id", "message", MessageDelivery.Kept(ByteArray(1)))
        val awaitsKey = WalletException.RetryLater(failure("value_awaits_key"))
        val report = receiveReport(scopeKeysAwaited = true)
        whenever(wallet.allowances()).thenReturn(allowanceList())
        whenever(wallet.proposeExecutableAllowance(any(), any(), any())).thenReturn(kept)
        val allowances = createAllowances()
        val contact = PaykitActionsUnderWay.Subject.Contact(PAYER)
        actions.run(PaykitActionsUnderWay.Action.PROPOSE, contact, isListed = { false }) {
            allowances.propose().getOrThrow()
        }
        assertEquals(setOf<PaykitActionsUnderWay.Subject>(contact), actions.actions.value.keys)

        whenever(wallet.receive()).thenReturn(report)
        whenever(wallet.allowances()).thenAnswer { throw awaitsKey }
        sut.receive(wallet)

        assertTrue(actions.actions.value.isEmpty())
        assertEquals(awaitsKey, allowances.propose().exceptionOrNull())
        verify(wallet).proposeExecutableAllowance(any(), any(), any())
    }

    private suspend fun PaykitWalletAllowances.propose() =
        propose(PAYER, PaykitWalletAllowances.terms(5uL, 50uL), PaykitAllowanceLimits(1, 10))

    private suspend fun createAllowances(): PaykitWalletAllowances {
        whenever(wallet.identity()).thenReturn(ByteArray(32) { 1 })
        val service = mock<PaykitWalletService> { on { listedWallet } doReturn wallet }
        return PaykitWalletAllowances(
            walletService = Lazy { service },
            journal = PaykitAllowanceJournal(
                PaykitJsonFile(File(folder.root, "allowances.json"), PaykitAllowanceState.serializer()) {
                    PaykitAllowanceState()
                },
            ),
            requests = Lazy { sut },
            walletBackup = walletBackup,
            settingsStore = mock { on { areAllowancesEnabled } doReturn flowOf(true) },
            underWay = PaykitActionsUnderWay(),
            store = mock { on { writes } doReturn MutableStateFlow(0L) },
            ioDispatcher = Dispatchers.Unconfined,
        )
    }

    @Test
    fun `a payment reads on while more of the feed waits, but not for long`() = runTest {
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
        val more = receiveReport(more = true)
        val end = receiveReport()
        var nowMs = 1_000L
        val clock = mock<Clock> { on { now() } doAnswer { Instant.fromEpochMilliseconds(nowMs) } }
        whenever(wallet.payRequest(any(), any())).thenAnswer { throw WalletException.NotSent(failure("cancelled")) }
        val sut = createSut(clock = clock)
        suspend fun reads(vararg reports: WalletReceiveReport, takeMs: Long): Int {
            clearInvocations(wallet)
            val left = ArrayDeque(reports.toList())
            whenever(wallet.receive()).thenAnswer {
                nowMs += takeMs
                left.removeFirstOrNull() ?: more
            }
            assertFailsWith<WalletException.NotSent> { sut.pay(RequestId(PAYER_BYTES, HASH), plan) }
            val calls = mockingDetails(wallet).invocations.map { it.method.name }
            return calls.take(calls.indexOf("payRequest")).count { it == "receive" }
        }

        sut.readFeedAs(end)
        sut.readFeedAs(more)
        assertEquals(3, reads(more, more, end, takeMs = 100L), "A cancellation may be further on")
        nowMs += 60_000L
        assertEquals(1, reads(receiveReport(stopped = true, more = true), takeMs = 100L))
        assertEquals(20, reads(takeMs = 100L))
        assertEquals(2, reads(takeMs = 15_000L), "The user waits")
    }

    @Test
    fun `a wallet is brought up to date by a new read to the end, however many it takes`() = runTest {
        val more = receiveReport(more = true)
        val end = receiveReport()
        var nowMs = 1_000L
        val clock = mock<Clock> { on { now() } doAnswer { Instant.fromEpochMilliseconds(nowMs) } }
        whenever(wallet.payeeActivity()).thenReturn(activityList())
        val sut = createSut(clock = clock)
        suspend fun reads(vararg reports: WalletReceiveReport, takeMs: Long): Pair<PaykitFeedReadEnd, Int> {
            clearInvocations(wallet)
            val left = ArrayDeque(reports.toList())
            whenever(wallet.receive()).thenAnswer {
                nowMs += takeMs
                left.removeFirstOrNull() ?: more
            }
            val readEnd = sut.bringUpToDate(wallet)
            return readEnd to mockingDetails(wallet).invocations.count { it.method.name == "receive" }
        }

        assertEquals(PaykitFeedReadEnd.COMPLETE to 2, reads(more, end, takeMs = 100L))
        assertEquals(PaykitFeedReadEnd.COMPLETE to 1, reads(end, takeMs = 100L), "However fresh the last one is")
        assertEquals(PaykitFeedReadEnd.INCOMPLETE to 1, reads(receiveReport(stopped = true), takeMs = 100L))
        val many = Array(200) { more } + end
        assertEquals(PaykitFeedReadEnd.COMPLETE to 201, reads(*many, takeMs = 100L), "A message at a time")
        assertEquals(PaykitFeedReadEnd.COMPLETE to 3, reads(more, more, end, takeMs = 15_000L))
    }

    @Test
    fun `bringing a wallet up to date with a feed that never ends stops at the caller's limit`() = runTest {
        val sut = createSut(ioDispatcher = StandardTestDispatcher(testScheduler))
        val more = receiveReport(more = true)
        var reads = 0
        whenever(wallet.receive()).doSuspendableAnswer {
            reads++
            delay(1.seconds)
            more
        }

        assertNull(withTimeoutOrNull(30.seconds) { sut.bringUpToDate(wallet) })

        assertEquals(30, reads)
        advanceTimeBy(1.minutes)
        assertEquals(30, reads, "Nobody waits for it any more")
    }

    @Test
    fun `the feed is read before a payment under an allowance, unless it was just read to its end`() = runTest {
        val clock = mock<Clock>()
        fun at(ms: Long) = whenever(clock.now()).thenReturn(Instant.fromEpochMilliseconds(ms))
        whenever(wallet.payUnderAllowance(any(), any(), anyOrNull()))
            .thenAnswer { throw WalletException.NotSent(failure("cancelled")) }
        val sut = createSut(clock = clock)
        suspend fun reads(): Int {
            clearInvocations(wallet)
            sut.payUnderAllowance(RequestId(PAYER_BYTES, HASH), "0303", 5uL) { true }
            val calls = mockingDetails(wallet).invocations.map { it.method.name }
            return calls.take(calls.indexOf("payUnderAllowance")).count { it == "receive" }
        }

        at(1_000L)
        sut.readFeedAs(receiveReport())
        at(5_999L)
        assertEquals(0, reads())
        at(6_000L)
        assertEquals(1, reads())
    }

    @Test
    fun `a payment under an allowance that waited for another one goes out only on a new read`() = runTest {
        var nowMs = 0L
        val clock = object : Clock {
            override fun now() = Instant.fromEpochMilliseconds(nowMs)
        }
        val sut = createSut(clock = clock)
        val end = receiveReport()
        val steps = mutableListOf<String>()
        var read = { end }
        whenever(wallet.receive()).doSuspendableAnswer {
            steps += "read"
            read()
        }
        var byHandEnds = CompletableDeferred<PaymentResult>()
        whenever(wallet.payRequest(any(), any())).doSuspendableAnswer {
            stage.began("by hand")
            byHandEnds.await()
        }
        whenever(wallet.payUnderAllowance(any(), any(), anyOrNull())).doSuspendableAnswer {
            steps += "pay"
            pending("automatic")
        }
        suspend fun payAfter(waitMs: Long, isCovered: Boolean = true, meanwhile: () -> Unit = {}): List<Any> {
            read()
            sut.readFeed(wallet)
            byHandEnds = CompletableDeferred()
            val first = async { sut.pay(RequestId(PAYER_BYTES, OTHER_HASH), byHand) }
            runCurrent()
            steps.clear()
            val automatic = async {
                sut.payUnderAllowance(RequestId(PAYER_BYTES, HASH), "0303", 5uL) {
                    steps += "look"
                    isCovered
                }
            }
            runCurrent()
            assertEquals(emptyList(), steps, "It waits")
            nowMs += waitMs
            meanwhile()
            byHandEnds.complete(pending("by hand"))
            first.await()
            return listOf(automatic.await()) + steps
        }

        val started = PaykitAutomaticPayResult.STARTED
        assertEquals(listOf(started, "look", "pay"), payAfter(4_999L))
        assertEquals(listOf(started, "read", "look", "pay"), payAfter(5_000L))
        assertEquals(listOf(started, "read", "look", "pay"), payAfter(1L) { sut.onReturn() }, "The app was left")
        val failing: () -> WalletReceiveReport = { throw WalletException.RetryLater(failure("transport")) }
        fun readMeanwhile() = launch(start = CoroutineStart.UNDISPATCHED) { sut.receive(wallet) }
        fun failMeanwhile() {
            read = failing
            launch(start = CoroutineStart.UNDISPATCHED) {
                assertFailsWith<WalletException.RetryLater> { sut.receive(wallet) }
            }
            read = { end }
        }
        val afterFailed = payAfter(1L) { failMeanwhile() }
        assertEquals(listOf(started, "read", "read", "look", "pay"), afterFailed)
        val afterBoth = payAfter(1L) {
            readMeanwhile()
            failMeanwhile()
        }
        assertEquals(listOf(started, "read", "read", "read", "look", "pay"), afterBoth)
        val stopped = payAfter(5_000L, isCovered = false)
        assertEquals(listOf(PaykitAutomaticPayResult.STOPPED, "read", "look"), stopped)
        val unread = payAfter(5_000L) { read = failing }
        assertEquals(listOf(PaykitAutomaticPayResult.WAITING, "read"), unread)
    }

    @Test
    fun `a payment under an allowance is looked at again when a read ended meanwhile or its own got too old`() =
        runTest {
            var nowMs = 0L
            val clock = object : Clock {
                override fun now() = Instant.fromEpochMilliseconds(nowMs)
            }
            val sut = createSut(clock = clock)
            val end = receiveReport()
            val steps = mutableListOf<String>()
            var read = { end }
            whenever(wallet.receive()).doSuspendableAnswer {
                steps += "read"
                read()
            }
            var onOutcomes = {}
            whenever(wallet.paymentOutcomes()).doSuspendableAnswer {
                onOutcomes()
                emptyList()
            }
            whenever(wallet.payUnderAllowance(any(), any(), anyOrNull())).doSuspendableAnswer {
                steps += "pay"
                pending("automatic")
            }
            suspend fun payWhile(onLook: suspend () -> Unit = {}): List<String> {
                nowMs += 60_000L
                steps.clear()
                var looks = 0
                val result = sut.payUnderAllowance(RequestId(PAYER_BYTES, HASH), "0303", 5uL) {
                    steps += "look"
                    if (looks++ == 0) onLook()
                    true
                }
                assertEquals(PaykitAutomaticPayResult.STARTED, result)
                return steps.toList()
            }

            val seen = mapOf(
                "nothing" to payWhile(),
                "a read" to payWhile { sut.receive(wallet) },
                "a read that failed" to payWhile {
                    read = { throw WalletException.RetryLater(failure("transport")) }
                    assertFailsWith<WalletException.RetryLater> { sut.receive(wallet) }
                    read = { end }
                },
                "a short look" to payWhile { nowMs += 4_999L },
                "a long look" to payWhile { nowMs += 5_000L },
                "outcomes that take long" to run {
                    onOutcomes = {
                        nowMs += 5_000L
                        onOutcomes = {}
                    }
                    payWhile()
                },
            )

            val once = listOf("read", "look", "pay")
            val again = listOf("read", "look", "read", "look", "pay")
            val readAnew = listOf("read", "look", "read", "read", "look", "pay")
            val expected = mapOf(
                "nothing" to once,
                "a read" to again,
                "a read that failed" to readAnew,
                "a short look" to once,
                "a long look" to again,
                "outcomes that take long" to listOf("read", "read", "look", "pay"),
            )
            assertEquals(expected, seen)
        }

    @Test
    fun `nothing is paid under an allowance on a read that began before the user came back`() = runTest {
        val end = receiveReport()
        var returns = 1
        whenever(wallet.receive()).doSuspendableAnswer {
            if (returns-- > 0) sut.onReturn()
            end
        }
        whenever(wallet.payUnderAllowance(any(), any(), anyOrNull())).thenReturn(pending("automatic"))
        suspend fun pay() = sut.payUnderAllowance(RequestId(PAYER_BYTES, HASH), "0303", 5uL) { true }

        assertEquals(PaykitAutomaticPayResult.STARTED, pay())
        verify(wallet, times(2)).receive()

        // Each time again: another pass decides.
        returns = Int.MAX_VALUE
        sut.onReturn()
        clearInvocations(wallet)
        assertEquals(PaykitAutomaticPayResult.WAITING, pay())
        verify(wallet, times(3)).receive()
        verify(wallet, never()).payUnderAllowance(any(), any(), anyOrNull())
        assertEquals(emptySet(), sut.paying.value)
    }

    @Test
    fun `a payment the method gets only after its call ended never takes the place of the next one`() = runTest {
        val paid = mutableListOf<String>()
        val sut = createSut()
        val method = payingMethod(sut, paid)
        var pay: suspend () -> PaymentResult = { pending("") }
        whenever(wallet.payUnderAllowance(any(), any(), anyOrNull())).doSuspendableAnswer { pay() }
        // Either the first call names its attempt, or only the references tell the two requests apart.
        for ((reference, isNamed) in listOf("Dinner" to true, "Lunch" to false)) {
            val (lateId, nextId) = "late $reference" to "next $reference"
            val first = request(1, OneTimeRequestStatus.OPEN, reference = reference)
            val second = request(2, OneTimeRequestStatus.OPEN, reference = "Dinner")
            whenever(wallet.requests()).thenReturn(requestList(first, second))
            sut.notifyChanged()
            pay = {
                if (!isNamed) throw WalletException.OutcomeUnknown(failure("transport_no_answer"))
                pending(lateId)
            }
            sut.payUnderAllowance(shown(first.id, reference), "0303", 5uL) { true }
            var late: Result<MethodOutcome>? = null
            pay = {
                late = runCatching { method.pay(automatic(lateId, reference)) }
                method.pay(automatic(nextId, "Dinner"))
                pending(nextId)
            }
            sut.payUnderAllowance(second.id, "0303", 5uL) { true }

            assertIs<MethodException.NotSubmitted>(late?.exceptionOrNull(), reference)
            assertEquals("invoice $nextId", paid.single(), reference)
            assertNull(sut.journal.attempt(lateId), reference)
            paid.clear()
        }
    }

    private suspend fun payingMethod(
        sut: PaykitWalletRequests,
        paid: MutableList<String>,
    ): PaykitWalletPaymentMethod {
        whenever(rails.isNodeRunning()).thenReturn(true)
        whenever(rails.stagedPlan()).thenAnswer { stage.current }
        whenever(rails.began(any(), any())).thenAnswer { stage.began(it.getArgument(0), it.getArgument<String>(1)) }
        whenever(rails.paymentHash(any())).thenAnswer { it.getArgument<String>(0) }
        whenever(rails.payLightning(any(), any(), anyOrNull(), any(), any(), any()))
            .thenAnswer { paid += it.getArgument<String>(0) }
        val scope = appScope(Dispatchers.Unconfined, "PaykitWalletRequestsTest")
        return PaykitWalletPaymentMethod(rails, usdt = null, sut.journal, scope, lightningWait = Duration.ZERO)
    }

    /** What Paykit hands over for a request it pays under the Allowance "0303". */
    private fun automatic(id: String, reference: String) = MethodPayment(
        payer = ByteArray(32),
        payee = PAYER_BYTES,
        endpoint = PaykitBitcoin.LIGHTNING_BOLT11,
        payload = "invoice $id",
        amount = PaykitBitcoin.amount(5uL),
        attemptId = id,
        paymentReference = reference,
        userStarted = false,
        allowanceRecordKey = byteArrayOf(0x03, 0x03),
    )

    private fun pending(id: String) = PaymentResult(PaymentDecision.Outcome(PaymentOutcome.Pending(id)), emptyList())

    @Test
    fun `a request gets its payment whatever its reference says and no other one, listed or not`() = runTest {
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
        val generated = PaykitPaymentReference.of(note = "", orderId = "0a1b2c3d")
        val references = listOf(
            generated,
            PaykitPaymentReference.of(note = generated, orderId = "1"),
            "  Lunch  with\u00A0Ana ",
            "\uD83C\uDF5C e\u0301 ".repeat(51) + "!",
            "x".repeat(256),
        )
        val payments = references.flatMapIndexed { index, reference ->
            val request = request((index + 1).toByte(), OneTimeRequestStatus.OPEN, reference = reference)
            listOf(request, null).map { Triple(it, request.id, automatic("$index", reference)) }
        }
        val isFor = mutableListOf<Boolean?>()
        val notFound = WalletException.Permanent(failure("not_found"))
        for ((listed, id, automatic) in payments) {
            doAnswer { listed ?: throw notFound }.whenever(wallet).request(id)
            val reference = checkNotNull(automatic.paymentReference)
            val byHand = automatic.copy(payload = reviewed.payload, userStarted = true, allowanceRecordKey = null)
            fun ask(payment: MethodPayment) = listOf(reference, "Gym").forEach {
                isFor += stage.current?.isFor(payment.copy(paymentReference = it))
            }
            whenever(wallet.payRequest(any(), any())).thenAnswer {
                ask(byHand)
                pending("by hand")
            }
            whenever(wallet.payUnderAllowance(any(), any(), anyOrNull())).thenAnswer {
                ask(automatic)
                pending("automatic")
            }

            createSut().pay(shown(id, reference), plan, reviewed) { true }
            assertEquals(listOf<Boolean?>(true, false), isFor, "By hand: '$reference'")
            isFor.clear()
            createSut().payUnderAllowance(shown(id, reference), "0303", 5uL) { true }
            assertEquals(listOf<Boolean?>(true, false), isFor, "Under an allowance: '$reference'")
            isFor.clear()
        }
    }

    @Test
    fun `a request the wallet doesn't list right now is paid by its own time and note`() = runTest {
        val notFound = WalletException.Permanent(failure("not_found"))
        whenever(wallet.request(any())).thenAnswer { throw notFound }
        val request = shown(RequestId(PAYER_BYTES, HASH)).copy(expiresAtMs = 90_000L, note = "Lunch")
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
        val staged = mutableListOf<PaykitReviewedRequest?>()
        whenever(wallet.payRequest(any(), any())).thenAnswer {
            staged += stage.current?.request
            pending("by hand")
        }
        whenever(wallet.payUnderAllowance(any(), any(), anyOrNull())).thenAnswer {
            staged += stage.current?.request
            pending("automatic")
        }

        createSut().pay(request, plan, reviewed) { true }
        createSut().payUnderAllowance(request, "0303", 5uL) { true }

        val own = Instant.fromEpochMilliseconds(90_000L) to "Lunch"
        assertEquals(listOf(own, own), staged.map { it?.expiresAt to it?.note })
    }

    @Test
    fun `nothing is paid under an allowance while more of the feed waits or it is stopped`() = runTest {
        whenever(wallet.payUnderAllowance(any(), any(), anyOrNull()))
            .thenAnswer { throw WalletException.NotSent(failure("cancelled")) }
        val end = receiveReport()
        val parts = listOf(
            receiveReport(more = true),
            receiveReport(stopped = true),
            receiveReport(recordsUnlisted = "listing"),
        )
        suspend fun pay() = sut.payUnderAllowance(RequestId(PAYER_BYTES, HASH), "0303", 5uL) { true }

        parts.forEach { part ->
            sut.readFeedAs(end)
            sut.readFeedAs(part)
            assertEquals(PaykitAutomaticPayResult.WAITING, pay())
        }
        verify(wallet, never()).payUnderAllowance(any(), any(), anyOrNull())
        assertEquals(PaykitPaymentNews(), sut.paymentNews.value, "Paykit was told to pay nothing")

        whenever(wallet.receive()).thenReturn(end)
        assertEquals(PaykitAutomaticPayResult.REFUSED, pay())
        verify(wallet).payUnderAllowance(any(), any(), anyOrNull())
    }

    @Test
    fun `the feed is read to its end only once nothing waits any more, also no record this wallet has to write`() =
        runTest {
            val reads = listOf(
                receiveReport() to true,
                receiveReport(keptBatches()) to false,
                receiveReport(deferred()) to false,
                receiveReport(deferred(), keptBatches()) to false,
                receiveReport(scopeKeysAwaited = true) to false,
                receiveReport(keptBatches(), scopeKeysAwaited = true) to false,
                receiveReport(recordsUnlisted = "listing") to false,
                receiveReport(stopped = true) to false,
                receiveReport(more = true) to false,
            )

            reads.forEachIndexed { index, (report, isAtEnd) ->
                whenever(wallet.receive()).thenReturn(report)
                assertEquals(isAtEnd, sut.readToEnd(wallet), "$index")
            }
        }

    @Test
    fun `each read that listed the records is told of as the wallet answers it, whoever asked for it`() = runTest {
        val reads = listOf(
            receiveReport() to 1,
            receiveReport(more = true) to 1,
            receiveReport(stopped = true) to 1,
            receiveReport(recordsUnlisted = "listing") to 0,
        )
        reads.forEachIndexed { index, (report, told) ->
            whenever(wallet.receive()).thenReturn(report)
            readsAnswered = 0
            sut.receive(wallet)
            assertEquals(told, readsAnswered, "$index")

            sut.readFeed(wallet)
            assertEquals(2 * told, readsAnswered, "$index")
        }

        whenever(wallet.receive()).thenAnswer { throw WalletException.RetryLater(failure("offline")) }
        readsAnswered = 0
        assertTrue(runCatching { sut.receive(wallet) }.isFailure)
        assertEquals(0, readsAnswered)
    }

    @Test
    fun `an action is over once a read sent all that was kept, also while the wallet waits for a key`() = runTest {
        val actions = PaykitActionsUnderWay()
        val sut = createSut(underWay = actions)
        val allowance = PaykitActionsUnderWay.Subject.Allowance("id")
        actions.run(PaykitActionsUnderWay.Action.END, allowance, isListed = { false }) {}
        val reads = listOf(
            receiveReport(more = true) to false,
            receiveReport(keptBatches(), scopeKeysAwaited = true) to false,
            receiveReport(scopeKeysAwaited = true) to true,
        )

        for ((report, isOver) in reads) {
            whenever(wallet.receive()).thenReturn(report)
            sut.receive(wallet)
            assertEquals(isOver, actions.actions.value.isEmpty())
        }
    }

    @Test
    fun `a payment call tells that it runs, and whether Paykit knows how it ended`() = runTest {
        val open = request(9, OneTimeRequestStatus.OPEN)
        whenever(wallet.requests()).thenReturn(requestList(open))
        whenever(wallet.payments()).thenReturn(emptyList())
        val decisions = listOf(
            PaymentDecision.Outcome(PaymentOutcome.Paid("attempt", "message")) to true,
            PaymentDecision.Outcome(PaymentOutcome.Failed("attempt", "no route")) to true,
            PaymentDecision.Error(WalletException.NotSent(failure("destination"))) to true,
            PaymentDecision.Outcome(PaymentOutcome.PaidUnreported("attempt")) to false,
            PaymentDecision.Outcome(PaymentOutcome.Pending("attempt")) to false,
            PaymentDecision.Error(WalletException.NotSent(failure("payment_in_progress"))) to false,
            PaymentDecision.Error(WalletException.OutcomeUnknown(failure("timeout"))) to false,
            PaymentDecision.Error(WalletException.Storage(StorageException.Unknown())) to false,
        )
        for ((decision, isDecided) in decisions) {
            for (isThrown in listOf(false, true)) {
                val error = (decision as? PaymentDecision.Error)?.error
                if (isThrown && error == null) continue
                var isPaying = false
                whenever(wallet.payRequest(any(), any())).thenAnswer {
                    isPaying = sut.paymentNews.value.isPaying
                    if (isThrown) throw checkNotNull(error)
                    PaymentResult(decision, emptyList())
                }
                val undecided = sut.paymentNews.value.undecided

                runCatching { sut.pay(open.id, PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING)) }

                val message = "$decision, thrown: $isThrown"
                assertTrue(isPaying, message)
                assertFalse(sut.paymentNews.value.isPaying, message)
                assertEquals(if (isDecided) undecided else undecided + 1, sut.paymentNews.value.undecided, message)
            }
        }
    }

    @Test
    fun `the news names the attempt of a payment until its call ended`() = runTest {
        val open = request(1, OneTimeRequestStatus.OPEN)
        whenever(wallet.requests()).thenReturn(requestList(open))
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING)
        val errors = listOf(
            null,
            WalletException.OutcomeUnknown(failure("timeout")),
            WalletException.NotSent(failure("no_destination")),
        )
        for (error in errors) {
            val sut = createSut()
            val underWay = mutableListOf(sut.paymentNews.value.underWay)
            whenever(wallet.payRequest(any(), any())).thenAnswer {
                stage.began("attempt")
                underWay += sut.paymentNews.value.underWay
                error?.let { throw it }
                pending("attempt")
            }

            runCatching { sut.pay(open.id, plan) }

            underWay += sut.paymentNews.value.underWay
            assertEquals(listOf(emptySet(), setOf("attempt"), emptySet()), underWay, "$error")
        }
    }

    @Test
    fun `nothing is paid under an allowance when a read finds more in the feed at the last moment`() = runTest {
        sut.readFeedAs(receiveReport())
        doReturn(receiveReport(more = true)).whenever(wallet).receive()

        val result = sut.payUnderAllowance(RequestId(PAYER_BYTES, HASH), "0303", 5uL) {
            // The read has just ended, and nothing has handled its report yet.
            sut.receive(wallet)
            true
        }

        assertEquals(PaykitAutomaticPayResult.WAITING, result)
        verify(wallet, never()).payUnderAllowance(any(), any(), anyOrNull())
        assertEquals(emptySet(), sut.paying.value)
    }

    @Test
    fun `nothing is paid under an allowance while the feed is still being read, which it waits for only so long`() =
        runTest {
            val clock = object : Clock {
                override fun now() = Instant.fromEpochMilliseconds(testScheduler.currentTime)
            }
            val sut = createSut(ioDispatcher = UnconfinedTestDispatcher(testScheduler), clock = clock)
            whenever(wallet.payUnderAllowance(any(), any(), anyOrNull()))
                .thenAnswer { throw WalletException.NotSent(failure("cancelled")) }
            val id = RequestId(PAYER_BYTES, HASH)
            val report = CompletableDeferred<WalletReceiveReport>()
            sut.readFeedAs(receiveReport())
            whenever(wallet.receive()).doSuspendableAnswer { report.await() }

            val result = withTimeoutOrNull(20.seconds) {
                sut.payUnderAllowance(id, "0303", 5uL) {
                    backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { sut.readFeed(wallet) }
                    true
                }
            }
            assertEquals(PaykitAutomaticPayResult.WAITING, result)
            assertEquals(5.seconds.inWholeMilliseconds, currentTime)
            // The first one, and the one under way: none is begun behind that.
            verify(wallet, times(2)).receive()
            verify(wallet, never()).payUnderAllowance(any(), any(), anyOrNull())

            report.complete(receiveReport())
            runCurrent()
            assertEquals(PaykitAutomaticPayResult.REFUSED, sut.payUnderAllowance(id, "0303", 5uL) { true })
            verify(wallet).payUnderAllowance(any(), any(), anyOrNull())
        }

    @Test
    fun `a payment under an allowance reads on by itself when a read left more of the feed`() = runTest {
        whenever(wallet.payUnderAllowance(any(), any(), anyOrNull())).thenReturn(pending("automatic"))
        val (more, end) = receiveReport(more = true) to receiveReport()
        // One more than each try reads.
        val reports = List(20) { more } + end
        var reads = 0
        whenever(wallet.receive()).thenAnswer { reports[reads++] }

        val result = sut.payUnderAllowance(RequestId(PAYER_BYTES, HASH), "0303", 5uL) { true }

        assertEquals(PaykitAutomaticPayResult.STARTED, result)
        inOrder(wallet) {
            verify(wallet, times(reports.size)).receive()
            verify(wallet).payUnderAllowance(any(), any(), anyOrNull())
        }
    }

    @Test
    fun `nothing is paid under an allowance after a read that failed, until one goes through`() = runTest {
        whenever(wallet.payUnderAllowance(any(), any(), anyOrNull()))
            .thenAnswer { throw WalletException.NotSent(failure("cancelled")) }
        val end = receiveReport()
        suspend fun pay() = sut.payUnderAllowance(RequestId(PAYER_BYTES, HASH), "0303", 5uL) { true }

        whenever(wallet.receive()).thenAnswer { throw WalletException.RetryLater(failure("transport")) }
        assertEquals(PaykitAutomaticPayResult.WAITING, pay())
        verify(wallet, never()).payUnderAllowance(any(), any(), anyOrNull())

        doReturn(end).whenever(wallet).receive()
        assertEquals(PaykitAutomaticPayResult.REFUSED, pay())
        verify(wallet).payUnderAllowance(any(), any(), anyOrNull())
    }

    @Test
    fun `a payment under an allowance is tried no more once one by hand began`() = runTest {
        val sut = createSut(ioDispatcher = UnconfinedTestDispatcher(testScheduler))
        sut.readFeedAs(receiveReport())
        val byHandEnds = CompletableDeferred<PaymentResult>()
        whenever(wallet.payRequest(any(), any())).doSuspendableAnswer {
            stage.began("by hand")
            byHandEnds.await()
        }
        var seen = 0
        // Asked twice before each try, the second time when the wait before it is over.
        val isAppOnScreen = flow {
            if (seen++ == 3) {
                backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    sut.pay(RequestId(PAYER_BYTES, OTHER_HASH), byHand)
                }
            }
            emit(true)
        }
        var looks = 0

        val result = withTimeoutOrNull(20.seconds) {
            sut.payUnderAllowance(shown(RequestId(PAYER_BYTES, HASH)), "0303", 5uL, isAppOnScreen) {
                if (looks++ == 0) sut.receive(wallet)
                true
            }
        }

        byHandEnds.complete(pending("by hand"))
        assertEquals(PaykitAutomaticPayResult.WAITING, result)
        assertEquals(1, looks)
        verify(wallet, never()).payUnderAllowance(any(), any(), anyOrNull())
    }

    @Test
    fun `a payment under an allowance leaves its request after five seconds behind a slow read`() = runTest {
        val sut = createSut(ioDispatcher = UnconfinedTestDispatcher(testScheduler))
        val answer = CompletableDeferred<WalletReceiveReport>()
        whenever(wallet.receive()).doSuspendableAnswer { answer.await() }
        val reading = launch(start = CoroutineStart.UNDISPATCHED) { sut.receive(wallet) }
        var ends = 0
        val following = launch(start = CoroutineStart.UNDISPATCHED) { sut.putOffEnds.collect { ends++ } }

        val paying = async(start = CoroutineStart.UNDISPATCHED) {
            sut.payUnderAllowance(RequestId(PAYER_BYTES, HASH), "0303", 5uL) { true }
        }
        assertEquals(1, sut.paying.value.size)
        advanceTimeBy(5.seconds + 1.milliseconds)

        assertTrue(paying.isCompleted)
        assertEquals(PaykitAutomaticPayResult.WAITING, paying.await())
        assertEquals(emptySet(), sut.paying.value)
        verify(wallet, times(1)).receive()
        verify(wallet, never()).payUnderAllowance(any(), any(), anyOrNull())
        assertEquals(0, ends)
        answer.complete(receiveReport())
        reading.join()
        runCurrent()
        assertEquals(1, ends, "It is looked at again")

        sut.receive(wallet)
        runCurrent()
        assertEquals(1, ends, "Nothing was put off for this read")
        following.cancel()
    }

    @Test
    fun `an outcome of an earlier payment ends no wait for an allowance's, but what the user does ends it`() = runTest {
        sut.readFeedAs(receiveReport())
        whenever(wallet.payments()).thenReturn(emptyList())
        sut.expectAutomaticPayment()
        assertTrue(sut.isAutomaticPaymentFirst)

        val before = storeChanges
        sut.handleOutcomes(listOf(PaymentOutcome.Failed("earlier", "refused")), wallet)
        assertEquals(before + 1, storeChanges)
        assertTrue(sut.isAutomaticPaymentFirst)

        sut.decline(RequestId(PAYER_BYTES, HASH))
        assertFalse(sut.isAutomaticPaymentFirst)
    }

    @Test
    fun `nothing is paid under an allowance by a read from before one that failed`() = runTest {
        sut.readFeedAs(receiveReport())
        whenever(wallet.receive()).thenAnswer { throw WalletException.RetryLater(failure("transport")) }
        var looks = 0

        val result = sut.payUnderAllowance(RequestId(PAYER_BYTES, HASH), "0303", 5uL) {
            if (looks++ == 0) assertFailsWith<WalletException.RetryLater> { sut.receive(wallet) }
            true
        }

        assertEquals(PaykitAutomaticPayResult.WAITING, result)
        verify(wallet, never()).payUnderAllowance(any(), any(), anyOrNull())
    }

    @Test
    fun `a payment under an allowance reads again when a later read failed before its own was noted`() = runTest {
        val clock = object : Clock {
            override fun now() = Instant.fromEpochMilliseconds(0L)
        }
        val sut = createSut(clock = clock)
        whenever(wallet.payUnderAllowance(any(), any(), anyOrNull())).thenReturn(pending("automatic"))
        val end = receiveReport()
        var reads = 0
        whenever(wallet.receive()).doSuspendableAnswer {
            when (reads++) {
                // The wallet has answered this one, and the next one is over before anyone gets to that answer.
                0 -> assertFailsWith<WalletException.RetryLater> { sut.receive(wallet) }
                1 -> throw WalletException.RetryLater(failure("transport"))
            }
            end
        }

        val result = sut.payUnderAllowance(RequestId(PAYER_BYTES, HASH), "0303", 5uL) { true }

        assertEquals(PaykitAutomaticPayResult.STARTED, result)
        inOrder(wallet) {
            verify(wallet, times(3)).receive()
            verify(wallet).payUnderAllowance(any(), any(), anyOrNull())
        }
    }

    @Test
    fun `a payment under an allowance asks right before it goes out, and pays nothing without a yes`() = runTest {
        sut.readFeedAs(receiveReport())
        val id = RequestId(PAYER_BYTES, HASH)

        assertEquals(PaykitAutomaticPayResult.STOPPED, sut.payUnderAllowance(id, "0303", 5uL) { false })
        assertEquals(PaykitAutomaticPayResult.WAITING, sut.payUnderAllowance(id, "0303", 5uL) { error("unread") })

        verify(wallet, never()).payUnderAllowance(any(), any(), anyOrNull())
        assertEquals(emptySet(), sut.paying.value)
    }

    @Test
    fun `a feed that can't be read doesn't stop a payment`() = runTest {
        whenever(wallet.receive()).thenAnswer { throw WalletException.RetryLater(failure("transport")) }
        whenever(wallet.payRequest(any(), any())).thenAnswer {
            stage.began("attempt")
            throw WalletException.OutcomeUnknown(failure("timeout"))
        }

        val result = sut.pay(
            RequestId(PAYER_BYTES, HASH),
            PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL),
        )

        assertEquals(PaykitPayResult.Pending, result)
    }

    @Test
    fun `the invoice of an lnurl is asked for before the feed is read and Paykit pays`() = runTest {
        val lnurl = reviewed.copy(endpoint = PaykitBitcoin.LIGHTNING_LNURL, payload = "lnurl1pay")
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL, comment = "Thanks")
        val id = RequestId(PAYER_BYTES, HASH)
        whenever(rails.invoice("lnurl1pay", 5_000uL, "Thanks")).thenReturn("lnbcrt1")
        val invoices = mutableListOf<String?>()
        whenever(wallet.payRequest(any(), any())).doSuspendableAnswer {
            invoices += stage.current?.lnurlInvoice
            stage.began("attempt")
            throw WalletException.OutcomeUnknown(failure("timeout"))
        }
        whenever(wallet.payWithoutRequest(any(), any(), any())).doSuspendableAnswer {
            invoices += stage.current?.lnurlInvoice
            stage.began("attempt")
            throw WalletException.OutcomeUnknown(failure("timeout"))
        }
        val sut = createSut(canPayWithoutRequest = true)

        sut.pay(id, plan, lnurl) { true }
        inOrder(rails, wallet) {
            verify(rails).invoice(any(), any(), any())
            verify(wallet).receive()
            verify(wallet).payRequest(any(), any())
        }
        sut.payContact(PAYER, plan, lnurl) { true }

        assertEquals(listOf<String?>("lnbcrt1", "lnbcrt1"), invoices)
    }

    @Test
    fun `an lnurl that gives no invoice leaves Paykit unasked and says why`() = runTest {
        val lnurl = reviewed.copy(endpoint = PaykitBitcoin.LIGHTNING_LNURL, payload = "lnurl1pay")
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
        val tooLow = PaykitRailNotSent("too low", PaykitPaymentFailure.BELOW_MINIMUM, minimumSats = 9uL)
        val errors = listOf(tooLow, IllegalStateException("offline"))
        var call = 0
        whenever(rails.invoice(any(), any(), anyOrNull())).thenAnswer { throw errors[call++] }

        val refused = assertFailsWith<PaykitRailNotSent> {
            sut.pay(RequestId(PAYER_BYTES, HASH), plan, lnurl) { true }
        }
        assertEquals(PaykitPaymentFailure.BELOW_MINIMUM to 9uL, refused.failure to refused.minimumSats)
        val unanswered = assertFailsWith<PaykitRailNotSent> {
            sut.pay(RequestId(PAYER_BYTES, HASH), plan, lnurl) { true }
        }
        assertNull(unanswered.failure)
        verify(wallet, never()).payRequest(any(), any())
        assertTrue(sut.paying.value.isEmpty())
        val key = PaykitIncomingRequest.key(RequestId(PAYER_BYTES, HASH))
        assertTrue(sut.wasNeverMade(key), "It can be tried again without a read")

        whenever(rails.invoice(any(), any(), anyOrNull())).thenAnswer { throw tooLow }
        val period = PaykitIncomingRequest(
            id = RequestId(PAYER_BYTES, HASH),
            payee = PAYER,
            amount = PaykitBitcoin.amount(5uL),
            note = "",
            createdAtMs = 0L,
            expiresAtMs = null,
            status = PaykitIncomingRequest.Status.PAYABLE,
            manualOnly = false,
            recurrence = SubscriptionFrequency.DAILY.recurrence(0L),
            period = BillingPeriod(startsAt = 5uL, endsAt = 9uL),
            isSubscribed = true,
        )
        assertFailsWith<PaykitRailNotSent> { sut.payPeriod(period, plan, lnurl) { true } }
        assertTrue(sut.wasNeverMade(period.key), "It can be tried again without a read")
    }

    @Test
    fun `declining a request ends its payment under way before Paykit takes the decline`() = runTest {
        val id = RequestId(PAYER_BYTES, HASH)
        val request = PaykitReviewedRequest(PaykitIncomingRequest.key(id), null)
        val other = PaykitReviewedRequest("other", null)
        sut.journal.running.start("attempt", request)
        sut.journal.running.start("other", other)
        var refusal: PaykitPaymentFailure? = null
        whenever(wallet.rejectRequest(any(), anyOrNull())).doSuspendableAnswer {
            refusal = request.refusal
            "message"
        }

        sut.decline(id)

        assertEquals(PaykitPaymentFailure.REQUEST_UNAVAILABLE, refusal)
        assertNull(other.refusal)
    }

    @Test
    fun `a request dismissed here reads rejected and one its sender ended canceled`() = runTest {
        val dismissed = request(1, OneTimeRequestStatus.REJECTED)
        val withdrawn = request(2, OneTimeRequestStatus.CANCELLED)
        whenever(wallet.requests()).thenReturn(requestList(dismissed, withdrawn))

        val statuses = sut.incomingRequests().map { it.status }

        assertEquals(listOf(PaykitIncomingRequest.Status.DECLINED, PaykitIncomingRequest.Status.CANCELLED), statuses)
    }

    @Test
    fun `a request is dismissed with a rejection, which Paykit keeps`() = runTest {
        val id = RequestId(PAYER_BYTES, HASH)
        whenever(wallet.rejectRequest(any(), anyOrNull())).thenReturn("message")
        val changes = changesSeen()

        sut.decline(id)

        verify(wallet).rejectRequest(id, null)
        verify(wallet, never()).cancelRequest(any(), anyOrNull())
        assertEquals(1, changes.size)
    }

    @Test
    fun `a request dismissed twice still reads rejected after a restart, though the second is refused`() = runTest {
        var status = OneTimeRequestStatus.OPEN
        whenever(wallet.requests()).thenAnswer { requestList(request(1, status)) }
        whenever(wallet.rejectRequest(any(), anyOrNull())).thenAnswer {
            if (status == OneTimeRequestStatus.REJECTED) throw WalletException.Permanent(failure("rejected"))
            status = OneTimeRequestStatus.REJECTED
            "message"
        }
        val id = sut.incomingRequests().single().id

        sut.decline(id)
        assertFailsWith<PaykitRequestsError.Unavailable> { sut.decline(id) }

        verify(wallet, never()).cancelRequest(any(), anyOrNull())
        assertEquals(PaykitIncomingRequest.Status.DECLINED, createSut().incomingRequests().single().status)
    }

    @Test
    fun `a decline Paykit kept counts until a whole read of the feed that began after it, then the record does`() =
        runTest {
            suspend fun status() = sut.incomingRequests().single().status
            val open = request(1, OneTimeRequestStatus.OPEN)
            whenever(wallet.requests()).thenReturn(requestList(open))
            val kept = WalletException.OutcomeUnknown(keptFailure())
            whenever(wallet.rejectRequest(any(), anyOrNull())).thenAnswer { throw kept }
            val request = sut.incomingRequests().single()

            read { sut.decline(request.id) }

            assertEquals(PaykitIncomingRequest.Status.DECLINED, status(), "The read began before the decline")
            assertTrue(storeChanges > 0)
            assertEquals(listOf(true), messagesLeft)
            for (report in listOf(receiveReport(more = true), receiveReport(keptBatches()))) {
                read(report)
                assertEquals(PaykitIncomingRequest.Status.DECLINED, status())
            }
            verify(wallet, times(1)).rejectRequest(any(), anyOrNull())

            // Paykit drops what it kept once the server refuses that for good, whatever else still waits.
            for (report in listOf(
                receiveReport(deferred()),
                receiveReport(scopeKeysAwaited = true),
                receiveReport(),
            )) {
                read(report)
                assertEquals(PaykitIncomingRequest.Status.PAYABLE, status())

                sut.decline(request.id)
                assertEquals(PaykitIncomingRequest.Status.DECLINED, status())
            }
            sut.forgetPayments()
            sut.notifyChanged()
            assertEquals(PaykitIncomingRequest.Status.PAYABLE, status(), "Another store knows nothing of it")
        }

    @Test
    fun `a decline Paykit kept and sent counts until the record of its request can be opened again`() = runTest {
        suspend fun status() = sut.incomingRequests().single().status
        val open = request(1, OneTimeRequestStatus.OPEN)
        whenever(wallet.requests()).thenReturn(requestList(open))
        val kept = WalletException.OutcomeUnknown(keptFailure())
        whenever(wallet.rejectRequest(any(), anyOrNull())).thenAnswer { throw kept }
        sut.decline(sut.incomingRequests().single().id)
        assertEquals(PaykitIncomingRequest.Status.DECLINED, status())

        whenever(wallet.requests()).thenReturn(requestList(leftOut = 1uL))
        repeat(2) {
            read(receiveReport(scopeKeysAwaited = true))
            assertEquals(PaykitIncomingRequest.Status.DECLINED, status(), "What was last read is from before it")
        }

        // It was refused for good, which the record says once it is read, also when that is the last time for now.
        for (list in listOf(requestList(open), requestList(leftOut = 1uL))) {
            whenever(wallet.requests()).thenReturn(list)
            read()
            assertEquals(PaykitIncomingRequest.Status.PAYABLE, status())
        }
    }

    @Test
    fun `a list read before a kept decline was sent doesn't tell how the request stands since`() = runTest {
        val open = requestList(request(1, OneTimeRequestStatus.OPEN))
        val kept = WalletException.OutcomeUnknown(keptFailure())
        whenever(wallet.rejectRequest(any(), anyOrNull())).thenAnswer { throw kept }
        // The list comes from before, or was asked for before and comes only once the decline was sent.
        for (isUnderWay in listOf(false, true)) {
            whenever(wallet.requests()).thenReturn(open)
            sut.decline(sut.incomingRequests().single().id)
            val answers = CompletableDeferred<Unit>().apply { if (!isUnderWay) complete(Unit) }
            whenever(wallet.requests()).doSuspendableAnswer {
                answers.await()
                open
            }
            val shown = async(UnconfinedTestDispatcher(testScheduler)) { sut.incomingRequests().single().status }

            sut.receive(wallet)
            if (isUnderWay) answers.complete(Unit)
            assertEquals(PaykitIncomingRequest.Status.DECLINED, shown.await(), "$isUnderWay")

            // Its record can't be opened now.
            whenever(wallet.requests()).thenReturn(requestList(leftOut = 1uL))
            assertEquals(PaykitIncomingRequest.Status.DECLINED, sut.incomingRequests().single().status, "$isUnderWay")

            whenever(wallet.requests()).thenReturn(open)
            sut.notifyChanged()
            assertEquals(PaykitIncomingRequest.Status.PAYABLE, sut.incomingRequests().single().status, "$isUnderWay")
        }
    }

    @Test
    fun `a read that overlaps the one that opened the record doesn't bring its decline back`() = runTest {
        suspend fun status() = sut.incomingRequests().single().status
        val open = request(1, OneTimeRequestStatus.OPEN)
        whenever(wallet.requests()).thenReturn(requestList(open))
        val kept = WalletException.OutcomeUnknown(keptFailure())
        whenever(wallet.rejectRequest(any(), anyOrNull())).thenAnswer { throw kept }
        sut.decline(sut.incomingRequests().single().id)

        read(receiveReport(scopeKeysAwaited = true)) {
            read()
            assertEquals(PaykitIncomingRequest.Status.PAYABLE, status(), "The server refused it, as the record says")
            whenever(wallet.requests()).thenReturn(requestList(leftOut = 1uL))
        }

        assertEquals(PaykitIncomingRequest.Status.PAYABLE, status())
    }

    @Test
    fun `a request that ended or may be paid meanwhile reads as its record though Paykit kept its decline`() = runTest {
        val open = request(1, OneTimeRequestStatus.OPEN)
        whenever(wallet.requests()).thenReturn(requestList(open))
        val kept = WalletException.OutcomeUnknown(keptFailure())
        whenever(wallet.rejectRequest(any(), anyOrNull())).thenAnswer { throw kept }
        sut.decline(sut.incomingRequests().single().id)

        for ((status, shown) in listOf(
            OneTimeRequestStatus.CANCELLED to PaykitIncomingRequest.Status.CANCELLED,
            OneTimeRequestStatus.BEING_PAID_HERE to PaykitIncomingRequest.Status.BEING_PAID,
            OneTimeRequestStatus.MAY_BE_PAID to PaykitIncomingRequest.Status.MAY_BE_PAID,
        )) {
            val current = request(1, status)
            whenever(wallet.requests()).thenReturn(requestList(current))
            sut.notifyChanged()

            assertEquals(shown, sut.incomingRequests().single().status)
        }
    }

    @Test
    fun `a decline that failed is an error, and the feed is read again only when it can have left a message`() =
        runTest {
            val open = request(1, OneTimeRequestStatus.OPEN)
            whenever(wallet.requests()).thenReturn(requestList(open))
            val id = sut.incomingRequests().single().id
            for ((error, isLeft) in mapOf(
                WalletException.OutcomeUnknown(failure("transport_no_answer")) to true,
                WalletException.NotSent(failure("transport")) to false,
                WalletException.RetryLater(failure("dispatch_conflict")) to false,
                WalletException.Closed() to false,
            )) {
                messagesLeft.clear()
                whenever(wallet.rejectRequest(any(), anyOrNull())).thenAnswer { throw error }

                assertEquals<Throwable>(error, assertFailsWith<WalletException> { sut.decline(id) })

                assertEquals(PaykitIncomingRequest.Status.PAYABLE, sut.incomingRequests().single().status, "$error")
                assertEquals(listOf(true).takeIf { isLeft }.orEmpty(), messagesLeft, "$error")
            }
        }

    @Test
    fun `a credit Paykit can't tell is asked for once`() = runTest {
        val periodRecord = ByteArray(8) { 8 }
        for ((code, isAskedAgain) in listOf(
            "maybe_credited" to false,
            "settlement_bucket_full" to false,
            "dispatch_unavailable" to true,
        )) {
            var isChanged = false

            // The feed gives new byte arrays at each read.
            fun records() = activityList(
                payee(PayeeStatus.PROOF_RECEIVED).copy(record = RECORD.copyOf(), divergent = isChanged),
                payee(PayeeStatus.ACCEPTED).copy(
                    record = ByteArray(8) { 6 },
                    recurring = true,
                    periods = listOf(
                        PeriodView(
                            record = periodRecord.copyOf(),
                            billingPeriod = BillingPeriod(0uL, 10uL),
                            details = if (isChanged) listOf(mock()) else emptyList(),
                            paid = true,
                            recordUnread = false,
                            mayBePaid = false,
                            beingPaidHere = false,
                            credited = false,
                            receipt = null,
                            allowance = null,
                            proofJson = null,
                        ),
                    ),
                ),
            )
            val asked = mutableListOf<String>()
            val refusal = WalletException.RetryLater(failure(code))
            suspend fun refusing(wallet: NativeWallet) {
                whenever(wallet.payeeActivity()).thenAnswer { records() }
                whenever(wallet.confirmPayment(any(), anyOrNull())).thenAnswer {
                    asked += it.getArgument<ByteArray>(0).toHex()
                    throw refusal
                }
            }
            refusing(wallet)
            sut.readFeedAs(receiveReport())
            val both = listOf(RECORD.toHex(), periodRecord.toHex())

            repeat(3) { sut.followOrders(wallet) }
            assertEquals(if (isAskedAgain) both + both + both else both, asked, code)

            asked.clear()
            isChanged = true
            repeat(2) { sut.followOrders(wallet) }
            assertEquals(if (isAskedAgain) both + both else both, asked, "$code, once the records changed")

            asked.clear()
            val opened = mock<NativeWallet>()
            refusing(opened)
            sut.readFeedAs(receiveReport(), opened)
            sut.followOrders(opened)
            assertEquals(both, asked, "$code, by the wallet opened anew")
        }
    }

    @Test
    fun `a credit Paykit can't tell yet is asked for until it can`() = runTest {
        val refusal = WalletException.RetryLater(failure("maybe_credited"))
        var asked = 0
        var isReconciled = false
        whenever(wallet.payeeActivity()).thenReturn(activityList(payee(PayeeStatus.PROOF_RECEIVED)))
        whenever(wallet.confirmPayment(any(), anyOrNull())).thenAnswer {
            asked++
            if (!isReconciled) throw refusal
            "receipt"
        }

        // With records still to be listed, the answer can change by itself.
        sut.readFeedAs(receiveReport(recordsUnlisted = "listing"))
        repeat(2) { sut.followOrders(wallet) }
        sut.readFeedAs(receiveReport())
        repeat(2) { sut.followOrders(wallet) }
        assertEquals(3, asked)

        // Once reconciled, the wallet may tell, of the same record.
        sut.onReconciled()
        isReconciled = true
        sut.followOrders(wallet)
        assertEquals(4, asked)
    }

    /** What this wallet sold, a subscription or a one-time request, whose payment waits until it is [isCredited]. */
    private fun paidRecord(isSubscription: Boolean, isChanged: Boolean = false, isCredited: Boolean = false) = when {
        !isSubscription -> payee(if (isCredited) PayeeStatus.RECEIPTED else PayeeStatus.PROOF_RECEIVED)
            .copy(divergent = isChanged)

        else -> payee(PayeeStatus.ACCEPTED).copy(
            record = OTHER_HASH,
            recurring = true,
            periods = listOf(
                PeriodView(
                    record = RECORD,
                    billingPeriod = BillingPeriod(0uL, 10uL),
                    details = if (isChanged) listOf(mock()) else emptyList(),
                    paid = true,
                    recordUnread = false,
                    mayBePaid = false,
                    beingPaidHere = false,
                    credited = isCredited,
                    receipt = null,
                    allowance = null,
                    proofJson = null,
                ),
            ),
        )
    }

    @Test
    fun `a payment that still confirms is asked for by each read and backed up once, and again once it is credited`() =
        runTest {
            val news = changesSeen()
            for (isSubscription in listOf(false, true)) {
                val name = "subscription: $isSubscription"
                orders.save(listOf(PaykitSentRequest("id", PAYER, 1uL, "", 0L, requestHash = HASH.toHex())))
                var receipt: String? = null
                var isCredited = false
                whenever(wallet.payeeActivity())
                    .thenAnswer { activityList(paidRecord(isSubscription, isCredited = isCredited)) }
                whenever(wallet.confirmPayment(RECORD, null)).thenAnswer {
                    isCredited = receipt != null
                    receipt
                }
                storeChanges = 0
                sut.followOrders(wallet)
                assertEquals(1, storeChanges, name)

                val told = news.size
                clearInvocations(wallet)
                repeat(2) { sut.followOrders(wallet) }
                assertEquals(1, storeChanges, name)
                verify(wallet, times(2)).confirmPayment(RECORD, null)
                verify(wallet, times(2)).payeeActivity()
                assertEquals(told, news.size, name)

                receipt = "receipt"
                sut.followOrders(wallet)
                assertEquals(2, storeChanges, name)
                verify(wallet, times(4)).payeeActivity()
                assertEquals(told + 1, news.size, name)
            }
        }

    @Test
    fun `a payment that still confirms is backed up again once its record changed or the wallet opened anew`() =
        runTest {
            for (isSubscription in listOf(false, true)) {
                val name = "subscription: $isSubscription"
                var isChanged = false
                val opened = mock<NativeWallet>()
                for (open in listOf(wallet, opened)) {
                    whenever(open.payeeActivity())
                        .thenAnswer { activityList(paidRecord(isSubscription, isChanged = isChanged)) }
                    whenever(open.confirmPayment(any(), anyOrNull())).thenReturn(null)
                }
                storeChanges = 0
                repeat(2) { sut.followOrders(wallet) }
                assertEquals(1, storeChanges, name)

                isChanged = true
                repeat(2) { sut.followOrders(wallet) }
                assertEquals(2, storeChanges, "$name, once the record changed")

                repeat(2) { sut.followOrders(opened) }
                assertEquals(3, storeChanges, "$name, by the wallet opened anew")
            }
        }

    @Test
    fun `a receipt that failed is sent on after the next read, which doesn't come sooner for it`() = runTest {
        orders.save(listOf(PaykitSentRequest("id", PAYER, 1uL, "", 0L, requestHash = HASH.toHex())))
        val period = PeriodView(
            record = RECORD,
            billingPeriod = BillingPeriod(0uL, 10uL),
            details = emptyList(),
            paid = true,
            recordUnread = false,
            mayBePaid = false,
            beingPaidHere = false,
            credited = false,
            receipt = null,
            allowance = null,
            proofJson = null,
        )
        val records = listOf(
            payee(PayeeStatus.PROOF_RECEIVED),
            payee(PayeeStatus.RECEIPTED),
            payee(PayeeStatus.ACCEPTED).copy(recurring = true, periods = listOf(period)),
        )
        for ((error, isLeft) in mapOf(
            WalletException.NeedsUser(keptFailure("settlement_warning_unsaved")) to true,
            WalletException.OutcomeUnknown(failure("transport_no_answer")) to true,
            WalletException.RetryLater(failure("transport")) to false,
        )) {
            whenever(wallet.confirmPayment(any(), anyOrNull())).thenAnswer { throw error }
            for (record in records) {
                messagesLeft.clear()
                whenever(wallet.payeeActivity()).thenReturn(activityList(record))

                sut.followOrders(wallet)

                assertEquals(listOf(false).takeIf { isLeft }.orEmpty(), messagesLeft, "$error, ${record.status}")
            }
        }
    }

    @Test
    fun `a request being paid, or that may be paid, isn't dismissed and stays`() = runTest {
        val id = RequestId(PAYER_BYTES, HASH)
        val refusals = listOf(
            WalletException.RetryLater(failure("payment_in_progress")),
            WalletException.NeedsUser(failure("may_be_paid_reconcile")),
        )
        for (refusal in refusals) {
            whenever(wallet.rejectRequest(any(), anyOrNull())).thenAnswer { throw refusal }

            assertEquals(refusal, assertFailsWith<WalletException> { sut.decline(id) })
        }

        verify(wallet, never()).cancelRequest(any(), anyOrNull())
    }

    @Test
    fun `a request a failed payment accepted is dismissed by canceling it`() = runTest {
        val id = RequestId(PAYER_BYTES, HASH)
        whenever(wallet.rejectRequest(any(), anyOrNull()))
            .thenAnswer { throw WalletException.NotSent(failure("already_accepted")) }
        whenever(wallet.cancelRequest(any(), anyOrNull())).thenReturn("message")

        sut.decline(id)

        verify(wallet).cancelRequest(id, null)
    }

    @Test
    fun `a request cancelled before its payment goes out again ends that`() = runTest {
        whenever(wallet.paymentOutcomes()).thenReturn(emptyList())
        whenever(wallet.payeeActivity()).thenReturn(activityList())
        val open = request(1, OneTimeRequestStatus.OPEN)
        whenever(wallet.requests()).thenReturn(requestList(open))
        val reviewed = sut.review(sut.incomingRequests().single())
        followRead()
        assertNull(reviewed.refusal)

        val cancelled = request(1, OneTimeRequestStatus.CANCELLED)
        whenever(wallet.requests()).thenReturn(requestList(cancelled))
        followRead()

        assertEquals(PaykitPaymentFailure.REQUEST_UNAVAILABLE, reviewed.refusal)
    }

    @Test
    fun `a payment being prepared ends as soon as the read that cancelled its request is shown`() = runTest {
        val id = RequestId(PAYER_BYTES, HASH)
        val payment = PaykitReviewedRequest(PaykitIncomingRequest.key(id), null)
        sut.journal.running.start("attempt", payment)
        val beingPaid = incoming(id, OneTimeRequestStatus.BEING_PAID_HERE)
        whenever(wallet.requests()).thenReturn(requestList(beingPaid))
        sut.showRead(wallet, hasEvents = true)
        assertNull(payment.refusal)

        val cancelled = incoming(id, OneTimeRequestStatus.CANCELLED)
        whenever(wallet.requests()).thenReturn(requestList(cancelled))
        sut.showRead(wallet, hasEvents = true)

        assertEquals(PaykitPaymentFailure.REQUEST_UNAVAILABLE, payment.refusal)
    }

    @Test
    fun `a payment being prepared ends as soon as another payment's own read cancelled its request`() = runTest {
        whenever(wallet.paymentOutcomes()).thenReturn(emptyList())
        val id = RequestId(PAYER_BYTES, HASH)
        val payment = PaykitReviewedRequest(PaykitIncomingRequest.key(id), null)
        sut.journal.running.start("attempt", payment)
        val beingPaid = incoming(id, OneTimeRequestStatus.BEING_PAID_HERE)
        whenever(wallet.requests()).thenReturn(requestList(beingPaid))
        sut.readFeed(wallet)
        assertNull(payment.refusal)

        val cancelled = incoming(id, OneTimeRequestStatus.CANCELLED)
        whenever(wallet.requests()).thenReturn(requestList(cancelled))
        sut.readFeed(wallet)

        assertEquals(PaykitPaymentFailure.REQUEST_UNAVAILABLE, payment.refusal)
    }

    @Test
    fun `a request cancelled, paid elsewhere or whose payee is blocked ends its payment under way`() = runTest {
        whenever(wallet.paymentOutcomes()).thenReturn(emptyList())
        whenever(wallet.payeeActivity()).thenReturn(activityList())
        val id = RequestId(PAYER_BYTES, HASH)
        fun start() = PaykitReviewedRequest(PaykitIncomingRequest.key(id), null)
            .also { sut.journal.running.start("attempt", it) }

        val open = start()
        val beingPaid = incoming(id, OneTimeRequestStatus.BEING_PAID_HERE)
        whenever(wallet.requests()).thenReturn(requestList(beingPaid))
        followRead()
        assertNull(open.refusal)

        val endings = listOf(
            incoming(id, OneTimeRequestStatus.CANCELLED),
            incoming(id, OneTimeRequestStatus.PAID),
            incoming(id, OneTimeRequestStatus.OPEN, receipt = mock()),
        )
        for (request in endings) {
            val ended = start()
            whenever(wallet.requests()).thenReturn(requestList(request))
            followRead()
            assertEquals(PaykitPaymentFailure.REQUEST_UNAVAILABLE, ended.refusal)
        }

        val blocked = start()
        whenever(wallet.requests()).thenReturn(requestList(beingPaid))
        whenever(wallet.blockedCounterparties()).thenReturn(listOf(PAYER_BYTES))
        followRead()
        assertEquals(PaykitPaymentFailure.REQUEST_UNAVAILABLE, blocked.refusal)

        whenever(wallet.blockedCounterparties()).thenReturn(emptyList())
        val unblocked = start()
        followRead()
        assertNull(unblocked.refusal)
    }

    @Test
    fun `a payment to a payee who was blocked ends also while the requests can't be read`() = runTest {
        val payment = PaykitReviewedRequest(PaykitIncomingRequest.key(RequestId(PAYER_BYTES, HASH)), null)
        sut.journal.running.start("attempt", payment)
        whenever(wallet.requests()).thenAnswer { throw WalletException.RetryLater(failure("store_busy")) }
        whenever(wallet.blockedCounterparties()).thenReturn(listOf(PAYER_BYTES))

        sut.showRead(wallet, hasEvents = false)

        assertEquals(PaykitPaymentFailure.REQUEST_UNAVAILABLE, payment.refusal)
    }

    @Test
    fun `a payment in doubt goes out again only while its request's payee isn't blocked`() = runTest {
        val retry = PaykitSavingsRetry(sut, mock(), mock(), Clock.System)
        val send = refusedPaykitSend("attempt")
        for (status in listOf(OneTimeRequestStatus.BEING_PAID_HERE, OneTimeRequestStatus.MAY_BE_PAID)) {
            paysInDoubt(request(1, status))
            assertEquals(listOf(true, true, true), retry.answers(send), "$status")

            whenever(wallet.blockedCounterparties()).thenReturn(listOf(PAYER_BYTES))
            assertEquals(1, sut.incomingRequests().size, "$status")
            assertEquals(listOf(false, false, false), retry.answers(send), "$status")

            whenever(wallet.blockedCounterparties()).thenReturn(emptyList())
            assertEquals(listOf(true, true, true), retry.answers(send), "$status")
        }
    }

    @Test
    fun `a payment goes out again by what a feed read still under way brought of its request`() = runTest {
        val retry = PaykitSavingsRetry(sut, mock(), mock(), Clock.System)
        val send = refusedPaykitSend("attempt")
        val open = requestList(request(1, OneTimeRequestStatus.MAY_BE_PAID))
        val canceled = requestList(request(1, OneTimeRequestStatus.CANCELLED))
        paysInDoubt(open.entries.single())
        var listed = { open }
        doAnswer { listed() }.whenever(wallet).requests()
        val failed = { throw WalletException.RetryLater(failure("store_busy")) }
        for ((name, prepare) in retry.lastChecks(send)) {
            for ((brought, goesOut) in listOf({ canceled } to false, { open } to true, failed to false)) {
                listed = { open }
                sut.notifyChanged()
                assertTrue(retry.isOffered(send))
                val check = prepare()

                read {
                    listed = brought
                    clearInvocations(wallet)
                    if (goesOut) check() else assertFailsWith<OnchainSendBlockedError>(name) { check() }
                    verify(wallet).requestLists()
                }
            }
        }
    }

    @Test
    fun `a payment stays here when a feed read ends its request while the last check still asks for its payee`() =
        runTest {
            val retry = PaykitSavingsRetry(sut, mock(), mock(), Clock.System)
            val send = refusedPaykitSend("attempt")
            val open = request(1, OneTimeRequestStatus.MAY_BE_PAID)
            paysInDoubt(open)
            val report = receiveReport()
            doReturn(report).whenever(wallet).receive()
            for ((name, prepare) in retry.lastChecks(send)) {
                var listed = requestList(open)
                var isListed = false
                doAnswer {
                    isListed = true
                    listed
                }.whenever(wallet).requests()
                val check = prepare()
                isListed = false
                doSuspendableAnswer {
                    if (isListed && listed.entries.single() == open) {
                        listed = requestList(request(1, OneTimeRequestStatus.CANCELLED))
                        sut.receive(wallet)
                    }
                    emptyList<ByteArray>()
                }.whenever(wallet).blockedCounterparties()

                assertFailsWith<OnchainSendBlockedError>(name) { check() }
            }
        }

    @Test
    fun `a payment offered again stays here once its payee is blocked`() = runTest {
        whenever(wallet.paymentOutcomes()).thenReturn(emptyList())
        whenever(wallet.payeeActivity()).thenReturn(activityList())
        val retry = PaykitSavingsRetry(sut, mock(), mock(), Clock.System)
        val send = refusedPaykitSend("attempt")
        paysInDoubt(request(1, OneTimeRequestStatus.MAY_BE_PAID))
        assertTrue(retry.isOffered(send))
        val checkMadeBefore = retry.submissionCheck(send)

        whenever(wallet.blockedCounterparties()).thenReturn(listOf(PAYER_BYTES))

        assertFailsWith<OnchainSendBlockedError> { retry.submissionCheck(send) }
        assertFailsWith<OnchainSendBlockedError> { retry.authorize(send) }
        // Paykit hears of a block as it reads its feed, which also ends what waits for the node by then.
        sut.onRead(wallet, receiveReport())
        sut.afterReceive(wallet)
        assertFailsWith<OnchainSendBlockedError> { checkMadeBefore() }
    }

    @Test
    fun `a payment waiting for the node stays here once its wallet closed, also when it kept its store`() = runTest {
        whenever(wallet.paymentOutcomes()).thenReturn(emptyList())
        var closes = 0
        var listed: NativeWallet? = wallet
        sut = createSut(
            listedWallet = { listed },
            openCheck = { closes.let { before -> { closes == before } } },
        )
        val retry = PaykitSavingsRetry(sut, mock(), mock(), Clock.System)
        paysInDoubt(request(1, OneTimeRequestStatus.MAY_BE_PAID))
        val ends = mapOf<String, () -> Unit>(
            "store kept" to { closes++ },
            "store replaced" to { sut.onStoreReplaced() },
            "began to close before" to { listed = null },
            "began to close before, and opened again" to { listed = mock<NativeWallet>() },
        )
        for ((name, end) in ends) {
            listed = wallet
            val check = retry.submissionCheck(refusedPaykitSend("attempt"))
            check()

            end()

            assertFailsWith<OnchainSendBlockedError>(name) { check() }
        }
    }

    @Test
    fun `a payment in doubt never goes out again once its request's record contradicts itself`() = runTest {
        val retry = PaykitSavingsRetry(sut, mock(), mock(), Clock.System)
        for (request in contradictoryRequests()) {
            paysInDoubt(request)

            assertEquals(1, sut.incomingRequests().size, "${request.status}")
            assertEquals(listOf(false, false, false), retry.answers(refusedPaykitSend("attempt")), "${request.status}")
        }
    }

    @Test
    fun `a payment offered again stays here once its request's record contradicts itself`() = runTest {
        whenever(wallet.paymentOutcomes()).thenReturn(emptyList())
        whenever(wallet.payeeActivity()).thenReturn(activityList())
        val retry = PaykitSavingsRetry(sut, mock(), mock(), Clock.System)
        for (request in contradictoryRequests()) {
            paysInDoubt(request(1, OneTimeRequestStatus.MAY_BE_PAID))
            val checkMadeBefore = retry.submissionCheck(refusedPaykitSend("attempt"))
            sut.afterReceive(wallet)
            checkMadeBefore()

            whenever(wallet.requests()).thenReturn(requestList(request))
            sut.onRead(wallet, receiveReport())
            sut.afterReceive(wallet)

            assertFailsWith<OnchainSendBlockedError>("${request.status}") { checkMadeBefore() }
        }
    }

    // Paykit marks a record that contradicts itself whatever its status, or says so by the status alone.
    private fun contradictoryRequests(): List<OneTimeRequest> {
        val marked = request(1, OneTimeRequestStatus.MAY_BE_PAID)
        whenever(marked.divergent).thenReturn(true)
        return listOf(marked, request(1, OneTimeRequestStatus.DIVERGENT))
    }

    // A payment from savings for [request] that may have gone out.
    private suspend fun paysInDoubt(request: OneTimeRequest) {
        whenever(wallet.payments()).thenReturn(emptyList())
        whenever(wallet.requests()).thenReturn(requestList(request))
        sut.notifyChanged()
        sut.journal.begin(
            onchainAttempt("attempt", viaSpending = false)
                .copy(paysFor = PaykitIncomingRequest.key(request.id), state = PaykitMethodAttempt.State.SUBMITTING)
        )
    }

    @Test
    fun `nothing over or sent of a blocked contact is listed, and the lists ask no server`() = runTest {
        val beingPaid = request(1, OneTimeRequestStatus.BEING_PAID_HERE)
        val paid = request(2, OneTimeRequestStatus.PAID)
        val expired = request(3, OneTimeRequestStatus.EXPIRED)
        whenever(wallet.requests()).thenReturn(requestList(beingPaid, paid, expired))
        whenever(wallet.payments()).thenReturn(emptyList())
        whenever(wallet.payeeActivity()).thenReturn(activityList())
        whenever(wallet.paymentOutcomes()).thenReturn(emptyList())
        orders.save(listOf(PaykitSentRequest("id", PAYER, 1uL, "", 0L, requestHash = HASH.toHex())))
        assertEquals(3, sut.incomingRequests().size)
        assertEquals(1, sut.sentRequests().size)

        whenever(wallet.blockedCounterparties()).thenReturn(listOf(PAYER_BYTES))
        sut.notifyChanged()

        assertEquals(listOf(beingPaid.id), sut.incomingRequests().map { it.id })
        assertTrue(sut.sentRequests().isEmpty())
        verify(wallet, never()).allowList()
    }

    @Test
    fun `nothing a restore holds for a blocked contact is listed`() = runTest {
        val held = request(1, OneTimeRequestStatus.HELD, mock<PaymentRefusal>())
        whenever(wallet.requests()).thenReturn(requestList(held))
        assertEquals(PaykitIncomingRequest.Status.HELD, sut.incomingRequests().single().status)

        // Paykit keeps the status of what a restore holds, whoever the payee is.
        whenever(wallet.blockedCounterparties()).thenReturn(listOf(PAYER_BYTES))
        sut.notifyChanged()

        assertTrue(sut.incomingRequests().isEmpty())
    }

    /** The feed shows what a read brought before the app acts on it. */
    private suspend fun followRead() {
        sut.showRead(wallet, hasEvents = true)
        sut.afterReceive(wallet)
    }

    private fun incoming(
        id: RequestId,
        status: OneTimeRequestStatus,
        expiresAtMs: ULong? = null,
        deadlineMs: ULong? = null,
        receipt: Receipt? = null,
    ) = mock<OneTimeRequest> {
        on { this.id } doReturn id
        on { paymentReference } doReturn "Dinner"
        on { this.status } doReturn status
        on { this.receipt } doReturn receipt
        on { proposalExpiresAtMs } doReturn expiresAtMs
        on { paymentDeadlineMs } doReturn deadlineMs
    }

    @Test
    fun `a request is never paid with a send of everything`() = runTest {
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.ONCHAIN, amountSats = 5uL, sendMax = true)

        assertFailsWith<PaykitRequestsError.FixedAmount> { sut.pay(RequestId(PAYER_BYTES, HASH), plan) }

        verify(wallet, never()).payRequest(any(), any())
    }

    @Test
    fun `a request is known to be being paid from the call until its outcome is recorded`() = runTest {
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
        val id = RequestId(PAYER_BYTES, HASH)
        val decision = PaymentDecision.Outcome(PaymentOutcome.Paid("attempt", "message"))
        val seen = mutableListOf<Set<String>>()
        whenever(wallet.payRequest(any(), any())).doSuspendableAnswer {
            seen += sut.paying.value
            PaymentResult(decision, emptyList())
        }
        whenever(wallet.payments()).doSuspendableAnswer {
            seen += sut.paying.value
            emptyList()
        }
        val pays = setOf(PaykitIncomingRequest.key(id))

        sut.pay(id, plan)

        assertEquals(listOf(pays, pays), seen)
        assertTrue(sut.paying.value.isEmpty())

        whenever(wallet.payRequest(any(), any())).thenAnswer { throw WalletException.NotSent(failure("not_sent")) }
        assertFails { sut.pay(id, plan) }
        assertTrue(sut.paying.value.isEmpty())
    }

    @Test
    fun `a user who looks on sees a paid request at once, though the wallet is too busy to record it`() = runTest {
        val effects = mock<PaykitOutcomeEffects>()
        val sut = createSut(effects = effects)
        val outcome = PaymentOutcome.Paid("attempt", "message")
        val isFree = CompletableDeferred<Unit>()
        whenever(wallet.payRequest(any(), any()))
            .thenReturn(PaymentResult(PaymentDecision.Outcome(outcome), emptyList()))
        whenever(wallet.payments()).doSuspendableAnswer {
            isFree.await()
            emptyList()
        }
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
        val pay = async(UnconfinedTestDispatcher(testScheduler)) { sut.pay(RequestId(PAYER_BYTES, HASH), plan) }

        val isAnswered = pay.isCompleted
        verify(wallet, never()).acknowledgePaymentOutcome(any())
        isFree.complete(Unit)

        assertTrue(isAnswered)
        assertEquals(PaykitPayResult.Outcome(outcome), pay.await())
        verify(effects).apply(outcome, null, null, isShown = true)
        verify(wallet).acknowledgePaymentOutcome(outcome)
    }

    @Test
    fun `a payment whose screen closed before the wallet was free to record it is told`() = runTest {
        val effects = mock<PaykitOutcomeEffects>()
        val sut = createSut(effects = effects)
        val outcome = PaymentOutcome.Paid("attempt", "message")
        val isFree = CompletableDeferred<Unit>()
        var isShown = true
        whenever(wallet.payRequest(any(), any()))
            .thenReturn(PaymentResult(PaymentDecision.Outcome(outcome), emptyList()))
        whenever(wallet.payments()).doSuspendableAnswer {
            isFree.await()
            emptyList()
        }
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
        sut.pay(RequestId(PAYER_BYTES, HASH), plan, reviewed) { isShown }

        isShown = false
        isFree.complete(Unit)

        verify(effects).apply(outcome, null, null, isShown = false)
    }

    @Test
    fun `a payment that failed or may have gone out, or that nobody looks at, is recorded before it is answered`() =
        runTest {
            val cases = listOf(
                PaymentOutcome.Uncertain("uncertain") to true,
                PaymentOutcome.Failed("failed", "no route") to true,
                PaymentOutcome.Paid("paid", "message") to false,
                PaymentOutcome.Pending("pending") to false,
            )
            for ((outcome, isShown) in cases) {
                val sut = createSut()
                val isFree = CompletableDeferred<Unit>()
                whenever(wallet.payRequest(any(), any()))
                    .thenReturn(PaymentResult(PaymentDecision.Outcome(outcome), emptyList()))
                whenever(wallet.payments()).doSuspendableAnswer {
                    isFree.await()
                    emptyList()
                }
                val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
                val pay = async(UnconfinedTestDispatcher(testScheduler)) {
                    sut.pay(RequestId(PAYER_BYTES, HASH), plan, reviewed) { isShown }.result
                }

                assertFalse(pay.isCompleted, "$outcome")
                isFree.complete(Unit)
                assertEquals(PaykitPayResult.Outcome(outcome), pay.await())
            }
        }

    @Test
    fun `a payment still open is answered at once, and a failure told before or after that frees its request`() =
        runTest {
            val open = request(1, OneTimeRequestStatus.OPEN)
            val id = open.id
            val pending = PaymentOutcome.Pending("attempt")
            val failed = PaymentOutcome.Failed("attempt", "no route")
            val entry = mock<PaymentEntry> {
                on { attemptId } doReturn "attempt"
                on { payee } doReturn id.payee
                on { requestHash } doReturn id.requestHash
            }
            whenever(wallet.requests()).thenReturn(requestList(open))
            // Paykit can drop the payment from its list before the wallet is free.
            val cases = listOf(true, false)
                .flatMap { isToldFirst -> listOf(listOf(entry), emptyList()).map { isToldFirst to it } }
            for ((isToldFirst, payments) in cases) {
                folder.root.listFiles()?.forEach { it.delete() }
                val sut = createSut()
                val case = "Told first: $isToldFirst, payments: ${payments.size}"
                val answer = CompletableDeferred<Unit>()
                val isFree = CompletableDeferred<Unit>()
                whenever(wallet.payRequest(any(), any())).doSuspendableAnswer {
                    stage.began("attempt")
                    answer.await()
                    PaymentResult(PaymentDecision.Outcome(pending), emptyList())
                }
                // As during a read of the feed, which has the wallet to itself.
                whenever(wallet.payments()).doSuspendableAnswer {
                    isFree.await()
                    payments
                }
                val pay = async(UnconfinedTestDispatcher(testScheduler)) { sut.pay(id, byHand) }
                if (isToldFirst) sut.handleOutcomes(listOf(failed), wallet)

                answer.complete(Unit)

                assertTrue(pay.isCompleted, case)
                assertEquals(PaykitPayResult.Outcome(pending), pay.await())
                isFree.complete(Unit)
                if (!isToldFirst) {
                    assertEquals(PaykitIncomingRequest.Status.BEING_PAID, sut.incomingRequests().single().status)
                    sut.handleOutcomes(listOf(failed), wallet)
                }
                assertEquals(PaykitIncomingRequest.Status.PAYABLE, sut.incomingRequests().single().status, case)
            }
        }

    @Test
    fun `a payment without an answer isn't kept waiting by another one that the wallet is too busy to record`() =
        runTest {
            val effects = mock<PaykitOutcomeEffects>()
            val sut = createSut(effects = effects)
            val isFree = CompletableDeferred<Unit>()
            whenever(wallet.payRequest(any(), any())).doSuspendableAnswer { paid }
            whenever(wallet.payments()).doSuspendableAnswer {
                isFree.await()
                emptyList()
            }
            assertEquals(PaykitPayResult.Outcome(paidOutcome), sut.pay(RequestId(PAYER_BYTES, HASH), byHand))

            val attempt = lightningAttempt().copy(attemptId = "second", paymentHash = "second")
            whenever(wallet.payRequest(any(), any())).doSuspendableAnswer {
                sut.journal.begin(attempt)
                stage.began("second")
                throw WalletException.OutcomeUnknown(failure("transport_no_answer"))
            }
            val second = async(UnconfinedTestDispatcher(testScheduler)) {
                sut.pay(RequestId(PAYER_BYTES, OTHER_HASH), byHand)
            }

            val isAnswered = second.isCompleted
            verify(effects, never()).keepUnanswered(any(), anyOrNull(), anyOrNull(), any())
            isFree.complete(Unit)

            assertTrue(isAnswered)
            assertEquals(PaykitPayResult.Pending, second.await())
            verify(effects).keepUnanswered(any(), eq(OTHER_HASH), anyOrNull(), eq(false))
        }

    @Test
    fun `a sheet closed while Paykit pays takes neither the user's choice nor the outcome with it`() = runTest {
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
        val outcome = PaymentOutcome.Paid("attempt", "message")
        val asksMethod = CompletableDeferred<Unit>()
        var staged: PaykitPaymentPlan? = null
        whenever(wallet.payRequest(any(), any())).doSuspendableAnswer {
            asksMethod.await()
            staged = stage.current
            PaymentResult(PaymentDecision.Outcome(outcome), emptyList())
        }
        whenever(wallet.payments()).thenReturn(emptyList())
        val sheet = launch(UnconfinedTestDispatcher(testScheduler)) { sut.pay(RequestId(PAYER_BYTES, HASH), plan) }

        sheet.cancel()
        asksMethod.complete(Unit)
        sheet.join()

        assertEquals(plan.copy(payee = PAYER, destination = reviewed), staged?.copy(request = null))
        assertNull(stage.current)
        verify(wallet).acknowledgePaymentOutcome(outcome)
    }

    @Test
    fun `a pay that went through is its outcome even when recording it fails`() = runTest {
        val outcome = PaymentOutcome.Paid("attempt", "message")
        whenever(wallet.payRequest(any(), any()))
            .thenReturn(PaymentResult(PaymentDecision.Outcome(outcome), emptyList()))
        whenever(wallet.payments()).thenThrow(IllegalStateException("ledger unavailable"))

        val result = sut.pay(RequestId(PAYER_BYTES, HASH), PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING))

        assertEquals(PaykitPayResult.Outcome(outcome), result)
    }

    @Test
    fun `a request that may already be paid is never paid again`() = runTest {
        val doubt = RefusalKind.MayBePaid(mock<PriorPaymentDoubt>())
        val refusal = mock<PaymentRefusal> { on { kind() } doReturn doubt }
        val error = WalletException.NeedsUser(failure("may_be_paid", refusal))
        whenever(wallet.payRequest(any(), any())).thenReturn(PaymentResult(PaymentDecision.Error(error), emptyList()))

        val result = sut.pay(RequestId(PAYER_BYTES, HASH), PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING))

        assertEquals(PaykitPayResult.MayBePaid, result)
    }

    // As Paykit does, refuses each preview of a request until exactly the doubt [doubt] tells is confirmed.
    private suspend fun stubDoubt(doubt: () -> PaymentRefusal): List<PaymentOptions> {
        val asked = mutableListOf<PaymentOptions>()
        whenever(wallet.requestDestinationPreview(any(), any())).thenAnswer {
            val options = it.getArgument<PaymentOptions>(1)
            asked += options
            val refusal = doubt()
            if (refusal !in options.confirmedRefusals) {
                throw WalletException.NeedsUser(failure("may_be_paid", refusal))
            }
            listOf(shown(reviewed))
        }
        return asked
    }

    @Test
    fun `a request from before the server lost the account is paid over exactly the doubt its review shows`() =
        runTest {
            val since = refusal(RefusalKind.MayBePaid(doubtSinceLoss))
            val asked = stubDoubt { since }
            val request = request(1, OneTimeRequestStatus.MAY_BE_PAID)
            whenever(wallet.requests()).thenReturn(requestList(request))
            whenever(wallet.payRequest(any(), any()))
                .thenAnswer { throw WalletException.NotSent(failure("cancelled")) }

            val listed = sut.incomingRequests().single()
            sut.notifyChanged()

            assertEquals(PaykitIncomingRequest.Status.HELD, listed.status)
            assertTrue(listed.isPayable)
            assertEquals(PaykitIncomingRequest.Status.HELD, sut.incomingRequests().single().status)
            assertEquals(1, asked.size, "The list asks once")

            val way = sut.destinationsOf(listed).single()
            assertTrue(way.isInDoubtSinceLoss)
            assertEquals(listOf(emptyList(), listOf(since)), asked.drop(1).map { it.confirmedRefusals })
            val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
            assertFailsWith<WalletException.NotSent> { sut.pay(listed.id, plan, way) { true } }

            verify(wallet).payRequest(any(), check { assertEquals(listOf(since), it.confirmedRefusals) })
        }

    @Test
    fun `a request in doubt for any other reason is never the user's to pay`() = runTest {
        val doubts = listOf(
            null,
            doubtSinceLoss.copy(beforeLoss = null),
            doubtSinceLoss.copy(restored = listOf("a")),
            doubtSinceLoss.copy(unknown = listOf("a")),
            doubtSinceLoss.copy(orphaned = listOf("a")),
            doubtSinceLoss.copy(pendingAtMethod = listOf("a")),
            doubtSinceLoss.copy(otherAppFailed = listOf("a")),
            doubtSinceLoss.copy(nextPossiblyDuplicate = true),
            doubtSinceLoss.copy(divergent = true),
            doubtSinceLoss.copy(afterDistrust = true),
            doubtSinceLoss.copy(earlyPin = true),
            doubtSinceLoss.copy(unverifiedHistory = true),
            doubtSinceLoss.copy(mayBeMoved = true),
            doubtSinceLoss.copy(claimDeletedByAge = true),
        ).map { refusal(RefusalKind.MayBePaid(it)) }
        var doubt = doubts.first()
        val asked = stubDoubt { doubt }
        val request = request(1, OneTimeRequestStatus.MAY_BE_PAID)
        whenever(wallet.requests()).thenReturn(requestList(request))

        for (other in doubts) {
            doubt = other
            sut.notifyChanged()
            val listed = sut.incomingRequests().single()

            assertEquals(PaykitIncomingRequest.Status.MAY_BE_PAID, listed.status, "${other.kind()}")
            val error = assertFailsWith<WalletException.NeedsUser> { sut.destinationsOf(listed) }
            assertEquals("may_be_paid", sut.refusalCode(error))
        }

        assertTrue(asked.all { it.confirmedRefusals.isEmpty() })
    }

    @Test
    fun `a request from before the loss can't be paid once a read of the feed brought another doubt`() = runTest {
        var doubt = refusal(RefusalKind.MayBePaid(doubtSinceLoss))
        stubDoubt { doubt }
        val request = request(1, OneTimeRequestStatus.MAY_BE_PAID)
        whenever(wallet.requests()).thenReturn(requestList(request))
        assertTrue(sut.incomingRequests().single().isPayable)

        // Another app of the user tried to pay it.
        doubt = refusal(RefusalKind.MayBePaid(doubtSinceLoss.copy(otherAppFailed = listOf("a"))))
        sut.onRead(wallet, receiveReport())
        val listed = sut.incomingRequests().single()

        assertEquals(PaykitIncomingRequest.Status.MAY_BE_PAID, listed.status)
        assertFalse(listed.isPayable)
    }

    @Test
    fun `a request from before the loss is nobody's to pay until all records are here and reconciled`() = runTest {
        val since = refusal(RefusalKind.MayBePaid(doubtSinceLoss))
        val asked = stubDoubt { since }
        val request = request(1, OneTimeRequestStatus.MAY_BE_PAID)
        whenever(wallet.requests()).thenReturn(requestList(request))
        var reconciled: NativeWallet? = null
        sut = createSut(isReconciledSinceLoss = { it === reconciled })

        val early = sut.incomingRequests().single()
        assertEquals(PaykitIncomingRequest.Status.MAY_BE_PAID, early.status)
        assertFalse(early.isPayable)
        val error = assertFailsWith<WalletException.NeedsUser> { sut.destinationsOf(early) }
        assertEquals("may_be_paid", sut.refusalCode(error))
        assertTrue(asked.all { it.confirmedRefusals.isEmpty() })

        reconciled = wallet
        sut.notifyChanged()
        val listed = sut.incomingRequests().single()
        assertEquals(PaykitIncomingRequest.Status.HELD, listed.status)
        assertTrue(sut.destinationsOf(listed).single().isInDoubtSinceLoss)

        // The server lost the account again.
        reconciled = null
        sut.notifyChanged()
        assertEquals(PaykitIncomingRequest.Status.MAY_BE_PAID, sut.incomingRequests().single().status)
        assertFailsWith<WalletException.NeedsUser> { sut.destinationsOf(listed) }
    }

    @Test
    fun `a request from before the loss stays declined while Paykit keeps its decline`() = runTest {
        val since = refusal(RefusalKind.MayBePaid(doubtSinceLoss))
        stubDoubt { since }
        val request = request(1, OneTimeRequestStatus.MAY_BE_PAID)
        whenever(wallet.requests()).thenReturn(requestList(request))
        val kept = WalletException.OutcomeUnknown(keptFailure())
        whenever(wallet.rejectRequest(any(), anyOrNull())).thenAnswer { throw kept }
        val listed = sut.incomingRequests().single()
        assertTrue(listed.isPayable)

        sut.decline(listed.id)

        val declined = sut.incomingRequests().single()
        assertEquals(PaykitIncomingRequest.Status.DECLINED, declined.status)
        assertFalse(declined.isPayable)
    }

    @Test
    fun `a payment on its way when the server lost the account is never made again`() = runTest {
        val since = refusal(RefusalKind.MayBePaid(doubtSinceLoss))
        stubDoubt { since }
        val request = request(1, OneTimeRequestStatus.MAY_BE_PAID)
        whenever(wallet.requests()).thenReturn(requestList(request))
        val states = mapOf(
            PaykitMethodAttempt.State.SUBMITTING to PaykitIncomingRequest.Status.MAY_BE_PAID,
            PaykitMethodAttempt.State.PAID to PaykitIncomingRequest.Status.MAY_BE_PAID,
            PaykitMethodAttempt.State.FAILED to PaykitIncomingRequest.Status.HELD,
        )
        for ((state, status) in states) {
            File(folder.root, "journal.json").delete()
            val attempt = lightningAttempt().copy(paysFor = PaykitIncomingRequest.key(request.id), state = state)
            sut = createSut()
            sut.journal.begin(attempt)
            val listed = sut.incomingRequests().single()

            assertEquals(status, listed.status, "$state")
            val ways = runCatching { sut.destinationsOf(listed) }.getOrNull()
            assertEquals(state == PaykitMethodAttempt.State.FAILED, ways != null, "$state")
        }

        File(folder.root, "journal.json").writeText("unreadable")
        sut = createSut()
        val unknown = sut.receivedRequests().single()
        assertEquals(PaykitIncomingRequest.Status.MAY_BE_PAID, unknown.status, "Nobody knows what went out")
        assertFailsWith<WalletException.NeedsUser> { sut.destinationsOf(unknown) }
        verify(wallet, never()).payRequest(any(), any())
    }

    @Test
    fun `a request from before the loss that a restore holds too is paid over both`() = runTest {
        val held = refusal(mock<RefusalKind.HeldAfterRestore>())
        val since = refusal(RefusalKind.MayBePaid(doubtSinceLoss))
        stubDoubt { since }
        val request = request(1, OneTimeRequestStatus.MAY_BE_PAID, held)
        whenever(wallet.requests()).thenReturn(requestList(request))

        val listed = sut.incomingRequests().single()

        assertEquals(PaykitIncomingRequest.Status.HELD, listed.status)
        assertEquals(listOf(held, since), sut.destinationsOf(listed).single().confirmations)
    }

    @Test
    fun `a request from before the loss stays in doubt for a blocked payee and expires like any other`() = runTest {
        val since = refusal(RefusalKind.MayBePaid(doubtSinceLoss))
        val asked = stubDoubt { since }
        val request = request(1, OneTimeRequestStatus.MAY_BE_PAID)
        whenever(wallet.requests()).thenReturn(requestList(request))
        whenever(wallet.blockedCounterparties()).thenReturn(listOf(PAYER_BYTES))
        assertEquals(PaykitIncomingRequest.Status.MAY_BE_PAID, sut.incomingRequests().single().status)
        assertTrue(asked.isEmpty())

        whenever(wallet.blockedCounterparties()).thenReturn(emptyList())
        val expired = request(1, OneTimeRequestStatus.MAY_BE_PAID, expiresAtMs = 1uL)
        whenever(wallet.requests()).thenReturn(requestList(expired))
        sut.notifyChanged()
        assertEquals(PaykitIncomingRequest.Status.EXPIRED, sut.incomingRequests().single().status)
    }

    @Test
    fun `an attempt that failed since the payment may already be out is not paid again`() = runTest {
        val doubt = RefusalKind.MayBePaid(mock<PriorPaymentDoubt>())
        val inner = mock<PaymentRefusal> { on { kind() } doReturn doubt }
        val outer = mock<PaymentRefusal> {
            on { kind() } doReturn RefusalKind.AttemptFailed
            on { attemptedFailure() } doReturn inner
        }
        val error = WalletException.NeedsUser(failure("attempt_failed", outer))
        whenever(wallet.payRequest(any(), any())).thenReturn(PaymentResult(PaymentDecision.Error(error), emptyList()))

        val result = sut.pay(RequestId(PAYER_BYTES, HASH), PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING))

        assertEquals(PaykitPayResult.MayBePaid, result)
    }

    @Test
    fun `a refusal Paykit throws means what it means as an answer`() {
        fun failed(reason: PaymentRefusal) = mock<PaymentRefusal> {
            on { kind() } doReturn RefusalKind.AttemptFailed
            on { attemptedFailure() } doReturn reason
        }
        val doubt = refusal(RefusalKind.MayBePaid(mock<PriorPaymentDoubt>()))
        val changed = refusal(RefusalKind.Destination)
        val expected = listOf(
            WalletException.NeedsUser(failure("may_be_paid", doubt)) to PaykitPayResult.MayBePaid,
            WalletException.NeedsUser(failure("attempt_failed", failed(doubt))) to PaykitPayResult.MayBePaid,
            WalletException.NotSent(failure("attempt_failed", failed(changed))) to
                PaykitPayResult.Refused("destination_changed"),
            WalletException.Permanent(failure("cancelled")) to PaykitPayResult.Refused("cancelled"),
            IllegalStateException("offline") to null,
        )
        for ((error, result) in expected) assertEquals(result, sut.refusal(error))
    }

    @Test
    fun `what the last check found says how a failed attempt ends, and any other cause is only refused`() = runTest {
        for ((kind, code) in listOf(
            RefusalKind.Destination to "destination_changed",
            RefusalKind.Cancelled to "cancelled",
            RefusalKind.Rejected to "rejected",
            RefusalKind.AlreadyPaid to "already_paid",
            RefusalKind.DeadlinePassed to "deadline_passed",
            RefusalKind.NotFound to "not_found",
            RefusalKind.PaymentInProgress to "attempt_failed",
            RefusalKind.IdentityUnconfirmed to "attempt_failed",
        )) {
            val inner = mock<PaymentRefusal> { on { kind() } doReturn kind }
            val outer = mock<PaymentRefusal> {
                on { kind() } doReturn RefusalKind.AttemptFailed
                on { attemptedFailure() } doReturn inner
            }
            val decision = PaymentDecision.Error(WalletException.NotSent(failure("attempt_failed", outer)))
            whenever(wallet.payRequest(any(), any())).thenReturn(PaymentResult(decision, emptyList()))

            val result = sut.pay(RequestId(PAYER_BYTES, HASH), PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING))

            assertEquals(PaykitPayResult.Refused(code), result, "$kind")
        }
    }

    @Test
    fun `a request's ways show their price at the agreed rate, and one is paid with only what it needs`() = runTest {
        val lightningRate = refusal(mock<RefusalKind.PricedByRate>())
        val onchainRate = refusal(mock<RefusalKind.PricedByRate>())
        val held = refusal(mock<RefusalKind.HeldAfterRestore>())
        val lightning = destination(PaykitBitcoin.amount(2_500uL)).copy(confirmations = listOf(lightningRate))
        val onchain = destination(PaykitBitcoin.amount(2_500uL), PaykitBitcoin.onchainIdentifiers().first())
            .copy(confirmations = listOf(onchainRate))
        val outcome = PaymentOutcome.Paid("attempt", "message")
        val asked = mutableListOf<PaymentOptions>()
        var previewed: PaykitPreview? = null
        var staged: PaykitPaymentPlan? = null
        whenever(wallet.requestDestinationPreview(any(), any())).thenAnswer {
            asked += it.getArgument<PaymentOptions>(1)
            previewed = stage.preview
            listOf(shown(lightning), shown(onchain))
        }
        whenever(wallet.payRequest(any(), any())).thenAnswer {
            staged = stage.current
            PaymentResult(PaymentDecision.Outcome(outcome), emptyList())
        }
        whenever(wallet.payments()).thenReturn(emptyList())
        val id = RequestId(PAYER_BYTES, HASH)
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.ONCHAIN, amountSats = 2_500uL)

        // In the order Paykit gives them. What a restore left open is accepted for every way.
        val ways = sut.destinations(id, held)

        assertEquals(
            listOf(
                lightning.copy(confirmations = listOf(held, lightningRate)),
                onchain.copy(confirmations = listOf(held, onchainRate)),
            ),
            ways,
        )
        // A preview that names a way, or confirms a price, is refused as a misuse.
        val options = asked.single()
        assertEquals(listOf(held), options.confirmedRefusals)
        assertNull(options.endpoint)
        assertNull(options.listApp)
        assertNull(options.expectedPayloadHash)
        assertNull(options.expectedAmount)
        assertFalse(options.publicEndpointsConfirmed)
        assertEquals(PaykitPreview(paysFor = PaykitIncomingRequest.key(id)), previewed)
        assertNull(stage.preview)
        verify(wallet, never()).payRequest(any(), any())

        assertEquals(PaykitPayment(PaykitPayResult.Outcome(outcome), null), sut.pay(id, plan, ways.last()) { true })
        verify(wallet).payRequest(eq(id), check { assertPays(ways.last(), it) })
        assertEquals(plan.copy(payee = PAYER, destination = ways.last()), staged?.copy(request = null))
    }

    @Test
    fun `a request whose invoice was sent otherwise is offered no way, also when Paykit refuses it`() = runTest {
        val id = RequestId(PAYER_BYTES, HASH)
        val codes = mapOf(
            PaykitPaymentFailure.INVOICE_PENDING to "invoice_pending",
            PaykitPaymentFailure.ALREADY_PAID to "invoice_paid",
        )
        var found = PaykitPaymentFailure.INVOICE_PENDING
        var refusal: WalletException? = null
        whenever { wallet.requestDestinationPreview(any(), any()) }.thenAnswer {
            val invoices = checkNotNull(stage.preview).requestInvoices
            invoices["expired"] = CompletableDeferred(value = null)
            invoices["invoice"] = CompletableDeferred(found)
            refusal?.let { throw it }
            listOf(shown(reviewed))
        }
        for ((sent, code) in codes) {
            found = sent
            for (answer in listOf(null, WalletException.NotSent(failure("no_destination")))) {
                refusal = answer

                val thrown = assertFailsWith<PaykitRequestsError> { sut.destinations(id, held = null) }

                assertEquals(code, sut.refusalCode(thrown), "$answer")
            }
        }
    }

    @Test
    fun `a request's invoice sent while its review is open keeps it from being paid another way`() = runTest {
        val id = RequestId(PAYER_BYTES, HASH)
        val method = payingMethod(sut, mutableListOf())
        val address = "bcrt1qw508d6qejxtdg4y5r3zarvary0c5xw7kygt080"
        val onchain = destination(PaykitBitcoin.amount(5uL), PaykitBitcoin.onchainIdentifiers().first())
            .copy(payload = address)
        var sent: PaykitRailPayment.Status? = null
        var failure: PaykitPaymentFailure? = null
        whenever(rails.spendableSats()).thenReturn(PaykitSpendable(lightning = 0uL, onchain = 10_000uL))
        whenever(rails.preview()).thenAnswer { stage.preview }
        whenever { rails.hasPaid(any()) }.thenReturn(false)
        whenever { rails.earlierSend(any(), any()) }.thenAnswer { sent }
        whenever(wallet.requestDestinationPreview(any(), any())).thenAnswer {
            val listed = listOf(PaykitBitcoin.LIGHTNING_BOLT11 to "invoice", onchain.endpoint to address)
            val candidates = listed.mapIndexed { index, (identifier, payload) ->
                EndpointCandidate(index.toUInt(), identifier, payload, EndpointSource.REQUEST, PaidFor.REQUEST)
            }
            assertTrue(1u in method.selectEndpoints(candidates, onchain.amount).payable)
            listOf(shown(onchain))
        }
        // Paykit can hand over the payment without asking for its endpoint again.
        whenever(wallet.payRequest(any(), any())).doSuspendableAnswer {
            val payment = MethodPayment(
                payer = ByteArray(32),
                payee = PAYER_BYTES,
                endpoint = onchain.endpoint,
                payload = address,
                amount = onchain.amount,
                attemptId = "attempt",
                paymentReference = "Dinner",
                userStarted = true,
            )
            assertEquals(MethodOutcome.Failed, method.pay(payment))
            failure = sut.journal.attempt("attempt")?.failure
            PaymentResult(PaymentDecision.Outcome(PaymentOutcome.Failed("attempt", "message")), emptyList())
        }
        val way = sut.destinations(id, held = null).single()
        assertEquals(listOf("invoice"), way.requestInvoices)

        sent = PaykitRailPayment.Status.PENDING
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.ONCHAIN, amountSats = 5uL, satsPerVbyte = 7u)
        sut.pay(id, plan, way) { true }

        assertEquals(PaykitPaymentFailure.INVOICE_PENDING, failure)
    }

    @Test
    fun `a preview says which request it is for, and only one with rates that it has them`() = runTest {
        val rated = request(2, OneTimeRequestStatus.OPEN)
        whenever(rated.conversion).thenReturn(RequestConversion.Fixed(listOf(ConversionRate("usdt", "100000"))))
        val requests = listOf(request(1, OneTimeRequestStatus.OPEN), rated)
        requests.forEach { whenever(wallet.request(it.id)).thenReturn(it) }
        val previews = mutableListOf<PaykitPreview?>()
        whenever(wallet.requestDestinationPreview(any(), any())).thenAnswer {
            previews += stage.preview
            listOf(shown(reviewed))
        }
        whenever(wallet.contactDestinationPreview(any(), any(), any())).thenAnswer {
            previews += stage.preview
            listOf(shown(reviewed))
        }
        val sut = createSut(canPayWithoutRequest = true)

        requests.forEach { sut.destinations(it.id, held = null) }
        sut.contactDestinations(PAYER, reviewed.amount, isPublic = false, isEntered = true)

        val (plain, withRates) = requests.map { PaykitIncomingRequest.key(it.id) }
        val expected = listOf<PaykitPreview?>(
            PaykitPreview(paysFor = plain),
            PaykitPreview(hasRates = true, paysFor = withRates),
            PaykitPreview(),
        )
        assertEquals(expected, previews)
    }

    @Test
    fun `a preview has the rates of a request that is only listed yet, as records can still be missing`() = runTest {
        val rated = request(2, OneTimeRequestStatus.OPEN)
        whenever(rated.conversion).thenReturn(RequestConversion.Fixed(listOf(ConversionRate("usdt", "100000"))))
        whenever(wallet.requests()).thenReturn(requestList(rated, complete = false))
        val previews = mutableListOf<PaykitPreview?>()
        // The read that was under way has listed the last records by now, so Paykit answers.
        whenever(wallet.requestDestinationPreview(any(), any())).thenAnswer {
            previews += stage.preview
            listOf(shown(reviewed))
        }

        for (code in listOf("records_not_listed", "scope_keys_awaited")) {
            val refusal = WalletException.RetryLater(failure(code))
            doAnswer { throw refusal }.whenever(wallet).request(any())
            sut.destinations(rated.id, held = null)
        }

        val withRates = PaykitPreview(hasRates = true, paysFor = PaykitIncomingRequest.key(rated.id))
        assertEquals(listOf<PaykitPreview?>(withRates, withRates), previews)
    }

    @Test
    fun `a preview Paykit refuses ends with that refusal, and none is confirmed for the user`() = runTest {
        for (code in listOf("held_after_restore", "may_be_paid", "counterparty_blocked", "unsupported_endpoint")) {
            val error = WalletException.NeedsUser(failure(code, mock()))
            val wallet = mock<NativeWallet>()
            whenever(wallet.requests()).thenReturn(requestList())
            whenever(wallet.requestDestinationPreview(any(), any())).thenAnswer { throw error }
            sut = createSut(openWallet = { wallet })

            val thrown = assertFailsWith<WalletException.NeedsUser> {
                sut.destinations(RequestId(PAYER_BYTES, HASH), held = null)
            }

            assertEquals(code, sut.refusalCode(thrown))
            verify(wallet).requestDestinationPreview(any(), check { assertTrue(it.confirmedRefusals.isEmpty()) })
        }
    }

    @Test
    fun `a request never goes to its payee's public endpoints, also tried again with nothing else left`() = runTest {
        val id = RequestId(PAYER_BYTES, HASH)
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
        val asked = mutableListOf<PaymentOptions>()
        val paid = mutableListOf<PaymentOptions>()
        val failed = PaymentOutcome.Failed("attempt", "message")
        whenever(wallet.requests()).thenReturn(requestList())
        whenever(wallet.payments()).thenReturn(emptyList())
        whenever(wallet.payRequest(any(), any())).thenAnswer {
            paid += it.getArgument<PaymentOptions>(1)
            PaymentResult(PaymentDecision.Outcome(failed), emptyList())
        }
        val sut = createSut(canPayWithoutRequest = true)

        for (code in listOf("waiting_for_list", "no_destination", "unsupported_endpoint")) {
            val refusal = WalletException.NotSent(failure(code))
            whenever(wallet.requestDestinationPreview(any(), any())).thenAnswer {
                asked += it.getArgument<PaymentOptions>(1)
                listOf(shown(reviewed))
            }
            val way = sut.destinations(id, held = null).single()
            assertFalse(way.isPublic)
            assertEquals(PaykitPayResult.Outcome(failed), sut.pay(id, plan, way) { true }.result)

            whenever(wallet.requestDestinationPreview(any(), any())).thenAnswer {
                asked += it.getArgument<PaymentOptions>(1)
                throw refusal
            }
            val thrown = assertFailsWith<WalletException> { sut.destinations(id, held = null) }
            assertEquals(code, sut.refusalCode(thrown))
        }

        assertEquals(List(6) { false }, asked.map { it.publicEndpointsConfirmed })
        assertEquals(List(3) { false }, paid.map { it.publicEndpointsConfirmed })
        verify(wallet, never()).contactDestinationPreview(any(), any(), any())
        verify(wallet, never()).payWithoutRequest(any(), any(), any())
    }

    @Test
    fun `a payment under an allowance goes to the request's invoice alone, also with nothing else left`() = runTest {
        val id = RequestId(PAYER_BYTES, HASH)
        val report = receiveReport()
        whenever(wallet.receive()).thenReturn(report)
        val sut = createSut(canPayWithoutRequest = true)
        val ends = mapOf(
            "waiting_for_list" to PaykitAutomaticPayResult.WAITING,
            "no_destination" to PaykitAutomaticPayResult.REFUSED,
            "unsupported_endpoint" to PaykitAutomaticPayResult.REFUSED,
            "method_not_submitted" to PaykitAutomaticPayResult.NOT_SUBMITTED,
        )

        for ((code, end) in ends) {
            val refusal = WalletException.NotSent(failure(code))
            whenever(wallet.payUnderAllowance(any(), any(), anyOrNull())).thenAnswer { throw refusal }

            repeat(2) { assertEquals(end, sut.payUnderAllowance(id, "0303", 5uL) { true }, code) }
        }

        // It takes no options, so nothing can confirm public endpoints to it.
        verify(wallet, times(8)).payUnderAllowance(id, "0303".fromHex(), PaykitBitcoin.LIGHTNING_BOLT11)
        verify(wallet, never()).payRequest(any(), any())
        verify(wallet, never()).payWithoutRequest(any(), any(), any())
        verify(wallet, never()).contactDestinationPreview(any(), any(), any())
    }

    @Test
    fun `a blocked payee offers no way to pay, by request or without one`() = runTest {
        val rate = refusal(mock<RefusalKind.PricedByRate>())
        val blocked = refusal(mock<RefusalKind.Blocked>())
        val ways = listOf(
            shown(reviewed.copy(confirmations = listOf(rate, blocked))),
            shown(reviewed.copy(confirmations = listOf(blocked))),
        )
        whenever(wallet.requestDestinationPreview(any(), any())).thenReturn(ways)
        whenever(wallet.contactDestinationPreview(any(), any(), any())).thenReturn(ways)
        val sut = createSut(canPayWithoutRequest = true)

        val refusals = listOf(
            assertFailsWith<PaykitRequestsError.Blocked> {
                sut.destinations(RequestId(PAYER_BYTES, HASH), held = null)
            },
            assertFailsWith<PaykitRequestsError.Blocked> {
                sut.contactDestinations(PAYER, reviewed.amount, isPublic = true, isEntered = true)
            },
        )

        assertEquals(listOf<String?>("blocked", "blocked"), refusals.map { sut.refusalCode(it) })
    }

    @Test
    fun `a reviewed way that is gone, with no other the picked balance pays, is reviewed again`() = runTest {
        val decision = PaymentDecision.Error(WalletException.NeedsUser(failure("destination_changed")))
        whenever(wallet.payRequest(any(), any())).thenReturn(PaymentResult(decision, emptyList()))

        val result = sut.pay(RequestId(PAYER_BYTES, HASH), PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING))

        assertEquals(PaykitPayResult.Refused("destination_changed"), result)
        verify(wallet).payRequest(any(), any())
    }

    @Test
    fun `the app tells how a payment ended only when nothing on screen shows it`() = runTest {
        val outcome = PaymentOutcome.Paid("attempt", "message")
        whenever(wallet.payRequest(any(), any()))
            .thenReturn(PaymentResult(PaymentDecision.Outcome(outcome), emptyList()))
        whenever(wallet.payments()).thenReturn(emptyList())
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)

        for (isShown in listOf(true, false)) {
            File(folder.root, "outcomes.json").delete()
            val effects = mock<PaykitOutcomeEffects>()
            sut = createSut(effects = effects)
            sut.pay(RequestId(PAYER_BYTES, HASH), plan, destination(PaykitBitcoin.amount(5uL))) { isShown }
            verify(effects).apply(outcome, null, null, isShown)
        }
    }

    @Test
    fun `an end the feed brings before the payment answers is left only to a screen that goes on to show it`() =
        runTest {
            val paid = PaymentOutcome.Paid("attempt", "message")
            val failed = PaymentOutcome.Failed("attempt", "no route")
            val another = PaymentOutcome.Failed("another", "no route")
            val unknown = WalletException.OutcomeUnknown(failure("timeout"))
            val refused = WalletException.NeedsUser(failure("destination_changed"))
            val doubt = RefusalKind.MayBePaid(mock<PriorPaymentDoubt>())
            val mayBePaid = WalletException.NeedsUser(failure("already_paid", refusal(doubt)))
            // How the payment answers, with the ends that its screen shows by itself after that.
            val answers = mapOf<() -> PaymentDecision, List<PaymentOutcome>>(
                { PaymentDecision.Outcome(paid) } to listOf(paid),
                { PaymentDecision.Outcome(failed) } to listOf(failed),
                { PaymentDecision.Outcome(PaymentOutcome.Pending("attempt")) } to listOf(paid, failed),
                { PaymentDecision.Outcome(PaymentOutcome.Uncertain("attempt")) } to listOf(paid, failed),
                { PaymentDecision.Error(unknown) } to listOf(paid, failed),
                { PaymentDecision.Error(WalletException.Storage(StorageException.Corrupt())) } to listOf(paid, failed),
                { throw unknown } to listOf(paid, failed),
                { error("the call ended early") } to listOf(paid, failed),
                { PaymentDecision.Error(refused) } to listOf(failed),
                { PaymentDecision.Error(mayBePaid) } to emptyList(),
                { throw refused } to emptyList(),
            )
            whenever(wallet.payments()).thenReturn(emptyList())
            for ((case, answer) in answers.entries.withIndex()) {
                for ((end, isShownAtAnswer) in listOf(paid to true, paid to false, failed to true, failed to false)) {
                    File(folder.root, "outcomes.json").delete()
                    val told = mutableListOf<Pair<PaymentOutcome, Boolean>>()
                    sut = createSut(effects = recordingEffects { outcome, isShown -> told += outcome to isShown })
                    var isShown = true
                    whenever(wallet.payRequest(any(), any())).doSuspendableAnswer {
                        stage.began("attempt")
                        sut.handleOutcomes(listOf(end, another), wallet)
                        isShown = isShownAtAnswer
                        PaymentResult(answer.key(), emptyList())
                    }

                    val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING)
                    val payment = runCatching { sut.pay(RequestId(PAYER_BYTES, HASH), plan, reviewed) { isShown } }

                    // Paid wins over any other end.
                    val ends = listOf(end, (payment.getOrNull()?.result as? PaykitPayResult.Outcome)?.outcome)
                    val strongest = if (paid in ends) paid else failed
                    val expected = listOf(another to false, strongest to (isShownAtAnswer && strongest in answer.value))
                    assertEquals(expected, told, "Answer $case, $end, shown: $isShownAtAnswer")
                }
            }
        }

    @Test
    fun `an end the feed brings right after an open answer is told once, by the screen or by the app`() = runTest {
        val answers = listOf(
            PaymentDecision.Outcome(PaymentOutcome.Pending("attempt")),
            PaymentDecision.Outcome(PaymentOutcome.Uncertain("attempt")),
            PaymentDecision.Error(WalletException.OutcomeUnknown(failure("timeout"))),
        )
        val ends = mapOf(
            PaymentOutcome.Paid("attempt", "message") to PaykitAppOutcomeEffects.Notice.PAID,
            PaymentOutcome.Failed("attempt", "no route") to PaykitAppOutcomeEffects.Notice.FAILED,
        )
        whenever(wallet.payments()).thenReturn(emptyList())
        for ((index, answer) in answers.withIndex()) {
            for ((end, notice) in ends) {
                for (closes in listOf("never", "before the answer", "before the end", "after the end")) {
                    File(folder.root, "outcomes.json").delete()
                    val pending = PendingPaymentRepo()
                    val told = mutableListOf<PaykitAppOutcomeEffects.Notice>()
                    val effects = PaykitAppOutcomeEffects(
                        checks(),
                        linkContact = { _, _ -> },
                        notify = { notice, _ -> told += notice },
                        isToldByApp = pending::tellsEnd,
                        follow = pending::follow,
                    )
                    sut = createSut(effects = effects)
                    var isShown = true
                    whenever(wallet.payRequest(any(), any())).doSuspendableAnswer {
                        stage.began("attempt")
                        isShown = closes != "before the answer"
                        PaymentResult(answer, emptyList())
                    }
                    val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING)
                    sut.pay(RequestId(PAYER_BYTES, HASH), plan, reviewed) { isShown }
                    told.clear()

                    if (closes == "before the end") assertEquals(emptyList(), pending.leaveScreen())
                    sut.handleOutcomes(listOf(end), wallet)

                    val case = "Answer $index, $notice, closes: $closes"
                    val isLeftToScreen = closes == "never" || closes == "after the end"
                    assertEquals(if (isLeftToScreen) emptyList() else listOf(notice), told, case)
                    val isPaid = end is PaymentOutcome.Paid
                    assertEquals(if (isLeftToScreen) listOf(isPaid) else emptyList(), pending.leaveScreen(), case)
                }
            }
        }
    }

    @Test
    fun `the end of a payment begun earlier is left to the screen that was answered with it`() = runTest {
        val pending = PendingPaymentRepo()
        val told = mutableListOf<PaykitAppOutcomeEffects.Notice>()
        val effects = PaykitAppOutcomeEffects(
            checks(),
            linkContact = { _, _ -> },
            notify = { notice, _ -> told += notice },
            isToldByApp = pending::tellsEnd,
            follow = pending::follow,
        )
        sut = createSut(effects = effects)
        whenever(wallet.payments()).thenReturn(emptyList())
        // Paykit still has the earlier payment open, so the method begins none.
        val open = PaymentResult(PaymentDecision.Outcome(PaymentOutcome.Pending("earlier")), emptyList())
        whenever(wallet.payRequest(any(), any())).thenReturn(open)
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING)
        sut.pay(RequestId(PAYER_BYTES, HASH), plan, reviewed) { true }

        sut.handleOutcomes(listOf(PaymentOutcome.Paid("earlier", "message")), wallet)

        assertEquals(emptyList(), told)
        assertEquals(listOf(true), pending.leaveScreen())
    }

    @Test
    fun `an end is told at once when nobody looked at the payment as the feed brought it`() = runTest {
        val paid: PaymentOutcome = PaymentOutcome.Paid("attempt", "message")
        val told = mutableListOf<Pair<PaymentOutcome, Boolean>>()
        val sut = createSut(effects = recordingEffects { outcome, isShown -> told += outcome to isShown })
        whenever(wallet.payments()).thenReturn(emptyList())
        whenever(wallet.payRequest(any(), any())).doSuspendableAnswer {
            stage.began("attempt")
            sut.handleOutcomes(listOf(paid), wallet)
            assertEquals(listOf(paid to false), told)
            PaymentResult(PaymentDecision.Outcome(paid), emptyList())
        }

        sut.pay(RequestId(PAYER_BYTES, HASH), PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING), reviewed) { false }

        assertEquals(1, told.size)
    }

    @Test
    fun `a payment that may have gone out is told, also while its screen is open, unless it ended`() = runTest {
        val warning = PaymentOutcome.Uncertain("attempt")
        val divergent = PaymentOutcome.RecordDivergent("attempt", byteArrayOf(1))
        val answers = listOf(
            PaymentDecision.Outcome(PaymentOutcome.Paid("attempt", "message")),
            PaymentDecision.Outcome(PaymentOutcome.Failed("attempt", "no route")),
            PaymentDecision.Outcome(divergent),
            PaymentDecision.Outcome(PaymentOutcome.Pending("attempt")),
            PaymentDecision.Error(WalletException.OutcomeUnknown(failure("timeout"))),
            null,
        )
        whenever(wallet.payments()).thenReturn(emptyList())
        for (answer in answers) {
            for (brought in listOf(listOf(warning), emptyList())) {
                File(folder.root, "outcomes.json").delete()
                val applied = mutableListOf<Pair<PaymentOutcome, Boolean>>()
                sut = createSut(effects = recordingEffects { outcome, isShown -> applied += outcome to isShown })
                whenever(wallet.payRequest(any(), any())).doSuspendableAnswer {
                    stage.began("attempt")
                    sut.handleOutcomes(brought, wallet)
                    PaymentResult(answer ?: error("the call ended early"), emptyList())
                }

                val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING)
                sut.pay(RequestId(PAYER_BYTES, HASH), plan, reviewed) { true }

                val outcome = (answer as? PaymentDecision.Outcome)?.outcome
                val expected = if (outcome is PaymentOutcome.Paid || outcome is PaymentOutcome.Failed) {
                    outcome to true
                } else {
                    (brought + listOfNotNull(outcome.takeIf { it == divergent })).firstOrNull()?.let { it to false }
                }
                val told = applied.filterNot { it.first is PaymentOutcome.Pending }
                assertEquals(listOfNotNull(expected), told, "$answer, brought: ${brought.size}")
            }
        }
    }

    @Test
    fun `the end of a payment is waited for until its method knows it`() = runTest {
        val journal = sut.journal
        journal.begin(lightningAttempt())
        val end = async(UnconfinedTestDispatcher(testScheduler)) { sut.endOf("attempt") }
        journal.begin(lightningAttempt().copy(attemptId = "another"))
        assertFalse(end.isCompleted)

        val paid = journal.update("attempt") { it.copy(state = PaykitMethodAttempt.State.PAID) }

        assertEquals(paid, end.await())
        assertNull(sut.endOf("unknown"))
    }

    @Test
    fun `every payment that no end was told of, or that paid a request, is kept once its store is gone`() = runTest {
        val kept = mutableListOf<Triple<String, String?, ULong?>>()
        val toldPaid = mutableListOf<String>()
        sut = createSut(
            effects = recordingEffects(
                onKeep = { attempt, hash, period, isToldPaid ->
                    kept += Triple(attempt.attemptId, hash?.toHex(), period)
                    if (isToldPaid) toldPaid += attempt.attemptId
                },
            ) { _, _ -> },
        )
        val id = RequestId(PAYER_BYTES, HASH)
        val request = PaykitIncomingRequest.key(id)
        val period = PaykitIncomingRequest.key(id, BillingPeriod(startsAt = 5uL, endsAt = 9uL))
        val open = lightningAttempt()
        listOf(
            open.copy(attemptId = "request", paysFor = request),
            open.copy(attemptId = "period", paysFor = period, allowance = "0303"),
            open.copy(attemptId = "contact"),
            open.copy(attemptId = "told", paysFor = request),
            open.copy(attemptId = "paid", paysFor = request, state = PaykitMethodAttempt.State.PAID),
            open.copy(attemptId = "paid contact", state = PaykitMethodAttempt.State.PAID),
            open.copy(attemptId = "told paid", paysFor = request, state = PaykitMethodAttempt.State.PAID),
            open.copy(attemptId = "told paid contact", state = PaykitMethodAttempt.State.PAID),
            open.copy(attemptId = "failed", paysFor = request, state = PaykitMethodAttempt.State.FAILED),
        ).forEach(sut.journal::begin)
        // Paykit told how these ended, though the rail never did for the first.
        whenever(wallet.payments()).thenReturn(emptyList())
        val told = listOf(
            PaymentOutcome.Failed("told", "no route"),
            PaymentOutcome.Paid("told paid", "message"),
            PaymentOutcome.Paid("told paid contact", "message"),
        )
        sut.handleOutcomes(told, wallet)

        sut.keepUnfinished()

        val hash = HASH.toHex()
        val expected = listOf(
            Triple("request", hash, null),
            Triple("period", hash, 5uL),
            Triple("contact", null, null),
            Triple("paid", hash, null),
            Triple("told paid", hash, null),
        )
        assertEquals<List<Triple<String, String?, ULong?>>>(expected, kept)
        assertEquals(listOf("told paid"), toldPaid)
    }

    @Test
    fun `a paid request is not offered again once the store that knew of its payment is gone`() = runTest {
        val key = PaykitIncomingRequest.key(RequestId(PAYER_BYTES, HASH))
        journal().begin(lightningAttempt().copy(paysFor = key, state = PaykitMethodAttempt.State.PAID))
        sut = createSut(effects = PaykitAppOutcomeEffects(checks(), linkContact = { _, _ -> }, notify = { _, _ -> }))
        val open = request(9, OneTimeRequestStatus.OPEN)
        whenever(wallet.requests()).thenReturn(requestList(open))
        val request = sut.incomingRequests().single()
        assertEquals(key, PaymentRequestItem.from(request).payable?.key)

        sut.keepUnfinished()

        val item = PaymentRequestItem.from(request, needsCheck = checks().all().any { it.isFor(request) })
        assertEquals(R.string.wallet__payment_request_needs_check, item.statusRes)
        assertNull(item.payable)
    }

    @Test
    fun `a request told to be paid is not offered by an older store, and its payment is not in doubt`() = runTest {
        val key = PaykitIncomingRequest.key(RequestId(PAYER_BYTES, HASH))
        val paid = lightningAttempt().copy(
            paysFor = key,
            state = PaykitMethodAttempt.State.PAID,
            paymentHash = OTHER_HASH.toHex(),
        )
        journal().begin(paid)
        sut = createSut(effects = PaykitAppOutcomeEffects(checks(), linkContact = { _, _ -> }, notify = { _, _ -> }))
        whenever(wallet.payments()).thenReturn(emptyList())
        sut.handleOutcomes(listOf(PaymentOutcome.PaidUnreported(paid.attemptId)), wallet)
        assertEquals(emptyList(), checks().all())

        sut.keepUnfinished()

        suspend fun listed(status: OneTimeRequestStatus): PaymentRequestItem {
            val request = request(9, status)
            whenever(wallet.requests()).thenReturn(requestList(request))
            sut.notifyChanged()
            val incoming = sut.incomingRequests().single()
            return PaymentRequestItem.from(incoming, needsCheck = checks().all().any { it.isFor(incoming) })
        }
        val open = listed(OneTimeRequestStatus.OPEN)
        assertEquals(R.string.wallet__payment_request_needs_check, open.statusRes)
        assertNull(open.payable)
        // Its activity shows it as paid.
        assertFalse(checks().all().any { it.isFor(OTHER_HASH.toHex()) })
        assertEquals(R.string.wallet__payment_request_status_paid, listed(OneTimeRequestStatus.PAID).statusRes)
    }

    @Test
    fun `a request never goes out from a wallet opened after its sign-in ended`() = runTest {
        var isCurrent = true
        val sut = createSut(openWallet = { wallet.also { isCurrent = false } })

        val result = runCatching {
            sut.sendRequest(PAYER, bitcoin(1uL), "", null, emptyList(), isCurrent = { isCurrent })
        }

        assertEquals(PubkyContactError.SignInChanged, result.exceptionOrNull())
        assertTrue(orders.load().isEmpty())
        verify(wallet, never()).sendRequest(any(), any())
    }

    @Test
    fun `payments left open that can't be kept to be checked fail the caller`() = runTest {
        sut = createSut(effects = recordingEffects(onKeep = { _, _, _, _ -> throw AppError("full") }) { _, _ -> })
        sut.keepUnfinished()
        sut.journal.begin(lightningAttempt())

        assertFailsWith<AppError> { sut.keepUnfinished() }
    }

    private fun recordingEffects(
        onKeep: (PaykitMethodAttempt, ByteArray?, ULong?, Boolean) -> Unit = { _, _, _, _ -> },
        onPaidAutomatically: (PaykitMethodAttempt, String) -> Unit = { _, _ -> },
        onShow: (PaykitMethodAttempt) -> Unit = {},
        onApply: (PaymentOutcome, Boolean) -> Unit,
    ) = object : PaykitOutcomeEffects {
        override suspend fun apply(
            outcome: PaymentOutcome,
            payment: PaymentEntry?,
            attempt: PaykitMethodAttempt?,
            isShown: Boolean,
        ) = onApply(outcome, isShown)

        override fun leaveToScreen(attemptId: String, isShown: () -> Boolean) = Unit

        override suspend fun keepUnanswered(
            attempt: PaykitMethodAttempt,
            requestHash: ByteArray?,
            periodStartsAt: ULong?,
            isToldPaid: Boolean,
        ) = onKeep(attempt, requestHash, periodStartsAt, isToldPaid)

        override suspend fun showOpen(attempt: PaykitMethodAttempt) = onShow(attempt)

        override suspend fun tellPaid(attempt: PaykitMethodAttempt) = Unit

        override fun tellPaidAutomatically(attempt: PaykitMethodAttempt, publicKey: String) =
            onPaidAutomatically(attempt, publicKey)
    }

    @Test
    fun `an automatic payment is told once the method paid it, and not while it is pending or failed`() = runTest {
        val told = mutableListOf<Pair<String, String>>()
        val effects = recordingEffects(
            onPaidAutomatically = { attempt, publicKey -> told += attempt.attemptId to publicKey },
        ) { _, _ -> }
        val sut = createSut(ioDispatcher = StandardTestDispatcher(testScheduler), effects = effects)
        val payer = PubkyPublicKeyFormat.fromBytes(PAYER_BYTES)
        listOf(PaykitMethodAttempt.State.FAILED, PaykitMethodAttempt.State.PAID).forEach { end ->
            whenever(wallet.payUnderAllowance(any(), any(), anyOrNull())).doSuspendableAnswer {
                sut.journal.begin(lightningAttempt().copy(attemptId = "$end", allowance = "0303"))
                stage.began("$end")
                delay(2.seconds)
                sut.journal.update("$end") { it.copy(state = end) }
                delay(4.seconds)
                paid
            }

            val paying = async { sut.payUnderAllowance(RequestId(PAYER_BYTES, HASH), "0303", 5uL) { true } }
            advanceTimeBy(1.seconds)
            assertEquals(emptyList(), told)
            advanceTimeBy(2.seconds)
            assertEquals(if (end == PaykitMethodAttempt.State.PAID) listOf("$end" to payer) else emptyList(), told)
            assertTrue(paying.isActive, "Paykit still writes its records")

            paying.await()
        }
    }

    @Test
    fun `an automatic payment that ends after a sign-out is told to nobody, also while its wallet is open`() = runTest {
        val told = mutableListOf<String>()
        val effects = recordingEffects(onPaidAutomatically = { attempt, _ -> told += attempt.attemptId }) { _, _ -> }
        for (staysOpen in listOf(false, true)) {
            var hasSignedOut = false
            val sut = createSut(
                ioDispatcher = StandardTestDispatcher(testScheduler),
                effects = effects,
                openWallet = { wallet.takeIf { staysOpen || !hasSignedOut } },
                listedWallet = { wallet.takeUnless { hasSignedOut } },
            )
            whenever(wallet.payUnderAllowance(any(), any(), anyOrNull())).doSuspendableAnswer {
                sut.journal.begin(lightningAttempt().copy(attemptId = "$staysOpen", allowance = "0303"))
                stage.began("$staysOpen")
                hasSignedOut = true
                sut.journal.update("$staysOpen") { it.copy(state = PaykitMethodAttempt.State.PAID) }
                delay(4.seconds)
                paid
            }

            runCatching { sut.payUnderAllowance(RequestId(PAYER_BYTES, HASH), "0303", 5uL) { true } }

            assertEquals(emptyList(), told, "Its wallet stays open: $staysOpen")
        }
    }

    @Test
    fun `an automatic payment ends only once a notice on its way is told, so none comes after a sign-out`() = runTest {
        val isTelling = CompletableDeferred<Unit>()
        val told = CopyOnWriteArrayList<String>()
        val effects = recordingEffects(
            onPaidAutomatically = { attempt, _ ->
                isTelling.complete(Unit)
                Thread.sleep(300)
                told += attempt.attemptId
            },
        ) { _, _ -> }
        val sut = createSut(ioDispatcher = Dispatchers.IO, effects = effects)
        whenever(wallet.payUnderAllowance(any(), any(), anyOrNull())).doSuspendableAnswer {
            sut.journal.begin(lightningAttempt().copy(allowance = "0303"))
            stage.began("attempt")
            sut.journal.update("attempt") { it.copy(state = PaykitMethodAttempt.State.PAID) }
            isTelling.await()
            paid
        }

        sut.payUnderAllowance(RequestId(PAYER_BYTES, HASH), "0303", 5uL) { true }

        assertEquals(listOf("attempt"), told)
    }

    @Test
    fun `an automatic payment that ends after Paykit answered is left to its outcome`() = runTest {
        val told = mutableListOf<String>()
        val effects = recordingEffects(onPaidAutomatically = { attempt, _ -> told += attempt.attemptId }) { _, _ -> }
        val sut = createSut(ioDispatcher = StandardTestDispatcher(testScheduler), effects = effects)
        whenever(wallet.payUnderAllowance(any(), any(), anyOrNull())).doSuspendableAnswer {
            sut.journal.begin(lightningAttempt().copy(allowance = "0303"))
            stage.began("attempt")
            paid
        }

        sut.payUnderAllowance(RequestId(PAYER_BYTES, HASH), "0303", 5uL) { true }
        sut.journal.update("attempt") { it.copy(state = PaykitMethodAttempt.State.PAID) }
        advanceTimeBy(1.seconds)

        assertEquals(emptyList(), told)
    }

    @Test
    fun `a screen gets the attempt of its own payment as Paykit begins it`() = runTest {
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
        val began = mutableListOf<String>()
        val screen = object : PaykitPaymentScreen {
            override fun isShown() = true

            override fun onTold() {
                began += "told"
            }

            override fun onBegan(attemptId: String) {
                began += attemptId
            }
        }
        val beganWhilePaying = mutableListOf<List<String>>()
        var attemptId = "attempt"
        whenever(wallet.payRequest(any(), any())).doSuspendableAnswer {
            sut.journal.begin(lightningAttempt().copy(attemptId = attemptId, paymentHash = attemptId))
            stage.began(attemptId)
            beganWhilePaying += began.toList()
            PaymentResult(PaymentDecision.Outcome(PaymentOutcome.Paid(attemptId, "message")), emptyList())
        }

        sut.pay(RequestId(PAYER_BYTES, HASH), plan, reviewed, screen)
        attemptId = "another"
        sut.pay(RequestId(PAYER_BYTES, ByteArray(32) { 1 }), plan, reviewed) { true }
        stage.began("none")

        assertEquals(List(2) { listOf("told", "attempt") }, beganWhilePaying)
        assertEquals(listOf("told", "attempt"), began)
        assertEquals("attempt", sut.attempt("attempt")?.paymentHash)
        assertNull(sut.attempt("none"))
    }

    @Test
    fun `a Lightning payment made under an Allowance is known by its payment hash`() = runTest {
        val failed = PaykitMethodAttempt.State.FAILED
        sut.journal.begin(lightningAttempt().copy(attemptId = "automatic", paymentHash = "0a", allowance = "01"))
        sut.journal.begin(
            lightningAttempt().copy(attemptId = "failed", paymentHash = "0b", allowance = "01", state = failed)
        )
        sut.journal.begin(
            lightningAttempt().copy(attemptId = "earlier", paymentHash = "0c", allowance = "01", state = failed)
        )
        sut.journal.begin(lightningAttempt().copy(attemptId = "by the user", paymentHash = "0c"))

        val paid = listOf("0a", "0b", "0c", "0d").filter { sut.isAutomatic(it, isPaid = true) }
        val unpaid = listOf("0A", "0b", "0c", "0d").filter { sut.isAutomatic(it, isPaid = false) }

        assertEquals(listOf("0a"), paid)
        assertEquals(listOf("0A", "0b"), unpaid)
        assertEquals(listOf("0a", "0c"), listOf("0a", "0b", "0c", "0d").filter { sut.isAttempted(it, isPaid = true) })
        assertEquals(
            listOf("0A", "0b", "0c"),
            listOf("0A", "0b", "0c", "0d").filter { sut.isAttempted(it, isPaid = false) },
        )
    }

    @Test
    fun `the amount of a Lightning payment made for Paykit is known by its payment hash`() = runTest {
        sut.journal.begin(lightningAttempt())
        sut.journal.begin(
            lightningAttempt().copy(
                attemptId = "swap",
                rail = PaykitMethodAttempt.Rail.ONCHAIN,
                paymentHash = "cdef",
            )
        )
        val failed = PaykitMethodAttempt.State.FAILED
        sut.journal.begin(lightningAttempt().copy(attemptId = "failed", paymentHash = "0123", state = failed))
        // One and a half sats.
        sut.journal.begin(
            lightningAttempt().copy(attemptId = "msats", paymentHash = "4567", amountValue = "0.000000015")
        )

        assertEquals(1_000uL, sut.lightningAmountSats("abcd"))
        assertEquals(2uL, sut.lightningAmountSats("4567"))
        listOf("cdef", "0123", "unknown").forEach { assertNull(sut.lightningAmountSats(it), it) }
    }

    @Test
    fun `a payment answers with the attempt it began, also while its outcome is unknown`() = runTest {
        val id = RequestId(PAYER_BYTES, HASH)
        whenever(wallet.payments()).thenReturn(emptyList())
        val attempt = PaykitMethodAttempt(
            attemptId = "earlier",
            endpoint = PaykitBitcoin.LIGHTNING_BOLT11,
            payload = "payload",
            amountValue = "0.00000005",
            rail = PaykitMethodAttempt.Rail.LIGHTNING,
            createdAtMs = 0L,
        )
        sut.journal.begin(attempt)
        sut.journal.begin(attempt.copy(attemptId = "approved"))
        whenever(wallet.payRequest(any(), any())).doSuspendableAnswer {
            stage.began("approved")
            throw WalletException.OutcomeUnknown(failure("unknown"))
        }
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)

        val answer = sut.pay(id, plan, destination(PaykitBitcoin.amount(5uL))) { true }

        assertEquals(PaykitPayment(PaykitPayResult.Pending, attempt.copy(attemptId = "approved")), answer)
    }

    private fun refusal(kind: RefusalKind) = mock<PaymentRefusal> { on { kind() } doReturn kind }

    private fun destination(amount: Amount, endpoint: String = PaykitBitcoin.LIGHTNING_BOLT11) =
        PaykitDestination(appId = "aa", endpoint = endpoint, payload = "payload", payloadHash = "bb", amount = amount)

    private fun shown(destination: PaykitDestination) = ShownDestination(
        appId = destination.appId.fromHex(),
        identifier = destination.endpoint,
        payload = destination.payload,
        payloadHash = destination.payloadHash.fromHex(),
        amount = destination.amount,
        confirmations = destination.confirmations,
    )

    private fun assertPays(destination: PaykitDestination, options: PaymentOptions) {
        assertEquals(destination.endpoint, options.endpoint)
        assertEquals(destination.appId, options.listApp?.toHex())
        assertEquals(destination.payloadHash, options.expectedPayloadHash?.toHex())
        assertEquals(destination.amount, options.expectedAmount)
        assertEquals(destination.isPublic, options.publicEndpointsConfirmed)
        assertEquals(destination.confirmations, options.confirmedRefusals)
        assertFalse(options.unconfirmedIdentityConfirmed)
    }

    @Test
    fun `the open request of a blocked payee is left out, and a held one keeps what the restore left open`() = runTest {
        val refusal = mock<PaymentRefusal>()
        val held = request(1, OneTimeRequestStatus.HELD, refusal)
        val open = request(2, OneTimeRequestStatus.OPEN)
        val blocked = request(3, OneTimeRequestStatus.BLOCKED)
        whenever(wallet.requests()).thenReturn(requestList(blocked, held, open))

        val incoming = sut.incomingRequests()

        assertEquals(
            listOf(PaykitIncomingRequest.Status.HELD, PaykitIncomingRequest.Status.PAYABLE),
            incoming.map { it.status },
        )
        assertEquals(listOf(refusal, null), incoming.map { it.held })
        assertTrue(incoming.all { it.isPayable })
        val keys = setOf(held, open, blocked).map { PaykitIncomingRequest.key(it.id) }.toSet()
        assertEquals(keys, sut.listedKeys())
        assertEquals(keys, sut.incomingRead().listed)
    }

    @Test
    fun `a request can still be paid after its contact was deleted`() = runTest {
        var peers = listOf(AllowedPeer(PAYER_BYTES, kept = true, reply = mock<ReplyGrant>()))
        var isBlocked = false
        val open = request(9, OneTimeRequestStatus.OPEN)
        val blocked = request(9, OneTimeRequestStatus.BLOCKED)
        val outcome = PaymentOutcome.Paid("attempt", "message")
        val refusal = WalletException.Permanent(failure("counterparty_blocked"))
        val report = receiveReport()
        whenever(wallet.receive()).thenReturn(report)
        whenever { wallet.feedWait(any()) }.doSuspendableAnswer { awaitCancellation() }
        whenever(wallet.allowList()).thenAnswer { AllowList(peers, emptyList(), emptyList(), emptyList()) }
        whenever(wallet.removeKeptPeer(PAYER_BYTES)).thenAnswer { peers = emptyList() }
        // As Paykit does: a blocked payee's requests read blocked, and paying one is refused.
        whenever(wallet.block(any())).thenAnswer { isBlocked = true }
        whenever(wallet.requests()).thenAnswer { requestList(if (isBlocked) blocked else open) }
        whenever(wallet.payRequest(any(), any())).thenAnswer {
            val decision = if (isBlocked) PaymentDecision.Error(refusal) else PaymentDecision.Outcome(outcome)
            PaymentResult(decision, emptyList())
        }
        whenever(wallet.payments()).thenReturn(emptyList())
        whenever(wallet.resumePayments()).thenReturn(emptyList())
        val service = createWalletService(UnconfinedTestDispatcher(testScheduler))
        try {
            service.runWallet(wallet)

            service.deleteContact(PAYER) {}

            assertEquals(emptyList(), service.contacts())
            val listed = sut.incomingRequests().single()
            assertEquals(PaykitIncomingRequest.Status.PAYABLE, listed.status)
            val result = sut.pay(open.id, PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 1uL))
            assertEquals(PaykitPayResult.Outcome(outcome), result)
        } finally {
            // A feed left open would keep the test's clock running for ever.
            service.shutdown()
        }
    }

    private val contactLists = mock<PaykitContactLists> {
        on { allowList(any()) } doSuspendableAnswer { it.getArgument<NativeWallet>(0).allowList() }
        on { removing<Any?>(any(), any(), any()) } doSuspendableAnswer {
            it.getArgument<suspend () -> Any?>(2)()
        }
    }

    private fun createWalletService(ioDispatcher: CoroutineDispatcher) = PaykitWalletService(
        store = mock(),
        pubkyService = mock(),
        keychain = mock(),
        json = Json,
        pubkyRepo = Lazy { mock<PubkyRepo> { on { publicKey } doReturn MutableStateFlow("pubkyself") } },
        lightningRepo = Lazy { mock { on { lightningState } doReturn MutableStateFlow(LightningState()) } },
        requests = Lazy { mock { onBlocking { activeSubscriptions() } doReturn emptySet() } },
        rails = Lazy { mock() },
        usdtRail = Lazy { mock() },
        paymentChecks = Lazy { mock() },
        usdtContacts = Lazy { mock() },
        receipts = Lazy { mock() },
        contactLists = Lazy { contactLists },
        locksReaders = Lazy { mock() },
        walletBackup = mock(),
        publicEndpoints = Lazy { mock() },
        allowances = Lazy { mock { onBlocking { refresh() } doReturn Result.success(Unit) } },
        automaticPayments = Lazy { mock() },
        requestPresenter = Lazy { mock() },
        reminders = Lazy { mock() },
        requestNotifications = mock(),
        keepContactPaymentsOn = Lazy { mock() },
        pushRegistration = Lazy { mock() },
        sharedPubkyClient = mock(),
        backedUpRecords = Lazy { mock() },
        leftRecords = Lazy { mock() },
        storeBackups = mock(),
        storeBackupStore = mock(),
        legacyBackup = mock(),
        settingsStore = mock(),
        accountLoss = PaykitAccountLoss(mock(), ioDispatcher),
        timeSource = TimeSource.Monotonic,
        ioDispatcher = ioDispatcher,
    )

    @Test
    fun `a listed request reads expired from the moment it expires, and the lists are told then`() = runTest {
        val clock = object : Clock {
            override fun now() = Instant.fromEpochMilliseconds(testScheduler.currentTime)
        }
        sut = createSut(ioDispatcher = UnconfinedTestDispatcher(testScheduler), clock = clock)
        val expiring = request(1, OneTimeRequestStatus.OPEN, expiresAtMs = 95_000uL, deadlineMs = 60_000uL)
        val later = request(2, OneTimeRequestStatus.HELD, expiresAtMs = 90_000uL)
        whenever(wallet.requests()).thenReturn(requestList(expiring, later))
        val changes = changesSeen()

        assertTrue(sut.incomingRequests().all { it.isPayable })
        advanceTimeBy(60.seconds)
        assertTrue(changes.isEmpty())
        runCurrent()

        assertEquals(1, changes.size)
        val status = sut.incomingRequests().map { it.status }
        assertEquals(listOf(PaykitIncomingRequest.Status.EXPIRED, PaykitIncomingRequest.Status.HELD), status)

        sut.onReset()
        advanceTimeBy(60.seconds)
        assertEquals(2, changes.size)
    }

    @Test
    fun `a request Paykit can't open right now stays as last read, and isn't the user's to pay until it opens`() =
        runTest {
            val request = request(1, OneTimeRequestStatus.OPEN)
            whenever(wallet.requests()).thenReturn(requestList(request))
            val listed = sut.incomingRequests().single()

            val paid = request(2, OneTimeRequestStatus.PAID)
            whenever(wallet.requests()).thenReturn(requestList(paid, leftOut = 1uL))
            repeat(2) {
                sut.notifyChanged()
                val unread = sut.incomingRequests().last()
                assertEquals(listed.copy(isUnread = true, mayBeBehind = true), unread)
                assertFalse(unread.isPayable)
            }

            whenever(wallet.requests()).thenReturn(requestList(request))
            sut.notifyChanged()
            assertEquals(listOf(listed), sut.incomingRequests())
        }

    @Test
    fun `a request Paykit can't open right now isn't expired by a clock that was ahead when it was read`() = runTest {
        var nowMs = 0L
        val clock = object : Clock {
            override fun now() = Instant.fromEpochMilliseconds(nowMs)
        }
        val open = request(1, OneTimeRequestStatus.OPEN, expiresAtMs = 1_000uL)
        // Left out at once, or first in a list that isn't complete.
        for (next in listOf(requestList(leftOut = 1uL), requestList(open, complete = false))) {
            sut = createSut(clock = clock)
            nowMs = 2_000L
            whenever(wallet.requests()).thenReturn(requestList(open))
            assertEquals(PaykitIncomingRequest.Status.EXPIRED, sut.incomingRequests().single().status)

            nowMs = 500L
            whenever(wallet.requests()).thenReturn(next)
            sut.notifyChanged()
            val shown = if (next.complete) sut.incomingRequests() else sut.receivedSoFar()
            assertEquals(PaykitIncomingRequest.Status.PAYABLE, shown.single().status)

            // Nor by the time that comes again, until the record is read.
            nowMs = 1_000L
            whenever(wallet.requests()).thenReturn(requestList(leftOut = 1uL))
            sut.notifyChanged()
            assertEquals(PaykitIncomingRequest.Status.PAYABLE, sut.incomingRequests().single().status)

            whenever(wallet.requests()).thenReturn(requestList(open))
            sut.notifyChanged()
            assertEquals(PaykitIncomingRequest.Status.EXPIRED, sut.incomingRequests().single().status)
        }
    }

    /** Nothing is read while the clock is right again and the deadline still ahead, as with the app closed. */
    @Test
    fun `a request read by a clock that was ahead isn't expired once its deadline comes with nothing read between`() =
        runTest {
            var nowMs = 2_000L
            val clock = object : Clock {
                override fun now() = Instant.fromEpochMilliseconds(nowMs)
            }
            sut = createSut(clock = clock)
            val whole = requestList(request(1, OneTimeRequestStatus.OPEN, expiresAtMs = 1_000uL))
            val incomplete = requestList(leftOut = 1uL)
            whenever(wallet.requests()).thenReturn(whole)
            assertEquals(PaykitIncomingRequest.Status.EXPIRED, sut.incomingRequests().single().status)

            nowMs = 1_000L
            whenever(wallet.requests()).thenReturn(incomplete)
            sut.notifyChanged()

            assertEquals(PaykitIncomingRequest.Status.PAYABLE, sut.incomingRequests().single().status)
        }

    /** That read may have begun before the deadline. */
    @Test
    fun `a request doesn't stay expired by a read during which the clock was put right`() = runTest {
        var nowMs = 0L
        val clock = object : Clock {
            override fun now() = Instant.fromEpochMilliseconds(nowMs)
        }
        sut = createSut(clock = clock)
        val whole = requestList(request(1, OneTimeRequestStatus.OPEN, expiresAtMs = 1_000uL))
        val incomplete = requestList(leftOut = 1uL)
        var listed = whole
        whenever(wallet.requests()).thenAnswer {
            nowMs = 1_000L
            listed
        }
        suspend fun status(list: OneTimeRequestList, isShared: Boolean, startMs: Long): PaykitIncomingRequest.Status {
            listed = list
            nowMs = startMs
            sut.notifyChanged()
            return sut.receivedRequests(isShared).single().status
        }
        for (isShared in listOf(true, false)) {
            status(whole, isShared, startMs = 2_000L)
            assertEquals(PaykitIncomingRequest.Status.PAYABLE, status(incomplete, isShared, startMs = 1_000L))

            // One that had expired by a read before stays so.
            status(whole, isShared, startMs = 1_000L)
            assertEquals(PaykitIncomingRequest.Status.EXPIRED, status(incomplete, isShared, startMs = 2_000L))
        }
    }

    @Test
    fun `a clock set back while a whole list is read counts for its requests, and for when it is read again`() =
        runTest {
            val startedMs = testScheduler.currentTime
            var isAhead = true
            val clock = object : Clock {
                override fun now(): Instant {
                    val aheadMs = if (isAhead) 2_000 else 0
                    return Instant.fromEpochMilliseconds(testScheduler.currentTime - startedMs + aheadMs)
                }
            }
            val sut = createSut(ioDispatcher = StandardTestDispatcher(testScheduler), clock = clock)
            val list = requestList(request(1, OneTimeRequestStatus.OPEN, expiresAtMs = 1_000uL))
            whenever(wallet.requests()).thenAnswer {
                isAhead = false
                list
            }
            for (isShared in listOf(true, false)) {
                isAhead = true
                sut.notifyChanged()
                val request = sut.receivedRequests(isShared).single()
                assertEquals(PaykitIncomingRequest.Status.PAYABLE, request.status, "Shared: $isShared")
            }

            val told = async { sut.changes.first() }
            advanceTimeBy(900)
            assertFalse(told.isCompleted)
            advanceTimeBy(200)
            assertTrue(told.isCompleted, "Its deadline came")
            assertEquals(PaykitIncomingRequest.Status.EXPIRED, sut.receivedRequests().single().status)
        }

    @Test
    fun `a request that had expired stays so while a later list isn't complete`() = runTest {
        val open = request(1, OneTimeRequestStatus.OPEN, expiresAtMs = 1_000uL)
        val paid = request(1, OneTimeRequestStatus.PAID, expiresAtMs = 1_000uL)
        val behind = listOf(requestList(open, complete = false), requestList(complete = false))
        whenever(wallet.requests()).thenReturn(behind.first())
        assertEquals(PaykitIncomingRequest.Status.PAYABLE, sut.receivedSoFar().single().status)

        whenever(wallet.requests()).thenReturn(requestList(open))
        sut.notifyChanged()
        assertEquals(PaykitIncomingRequest.Status.EXPIRED, sut.incomingRequests().single().status)
        for (list in behind) {
            whenever(wallet.requests()).thenReturn(list)
            sut.notifyChanged()
            assertEquals(PaykitIncomingRequest.Status.EXPIRED, sut.receivedSoFar().single().status)
        }

        // One that was paid in time never expired, whatever a list behind its record says. A receipt says so as well.
        val receipt = mock<Receipt>()
        val receipted = request(1, OneTimeRequestStatus.OPEN, expiresAtMs = 1_000uL)
        whenever(receipted.receipt).thenReturn(receipt)
        for (answered in listOf(paid, receipted)) {
            whenever(wallet.requests()).thenReturn(requestList(answered))
            sut.notifyChanged()
            assertEquals(PaykitIncomingRequest.Status.PAID, sut.incomingRequests().single().status)
            whenever(wallet.requests()).thenReturn(behind.first())
            sut.notifyChanged()
            assertEquals(PaykitIncomingRequest.Status.PAYABLE, sut.receivedSoFar().single().status)
        }
    }

    @Test
    fun `a restored wallet shows what it has before its first read, and all of it decides nothing until then`() =
        runTest {
            val waiting = PaykitIncomingRequest.Status.PAYABLE
            val expired = PaykitIncomingRequest.Status.EXPIRED
            val overdue = request(1, OneTimeRequestStatus.OPEN, deadlineMs = 1uL)
            val paid = request(2, OneTimeRequestStatus.PAID)
            val listed = arrayOf(overdue, request(3, OneTimeRequestStatus.EXPIRED), paid)
            whenever(wallet.requests()).thenReturn(requestList(*listed, notLoaded = 1uL, complete = false))
            whenever(wallet.payeeActivity()).thenReturn(activityList())

            val soFar = sut.receivedSoFar()
            assertEquals(listOf(waiting, waiting, PaykitIncomingRequest.Status.PAID), soFar.map { it.status })
            assertTrue(soFar.all { it.mayBeBehind })
            val deciders = mapOf<String, suspend () -> Any?>(
                "what opens by itself" to { sut.incomingRequests() },
                "what is paid under an allowance" to { sut.receivedRequests(isShared = false) },
                "what is gone" to { sut.listedKeys() },
                "what is still to load" to { sut.isHistoryLoading() },
            )
            for ((name, decide) in deciders) {
                assertFailsWith<PaykitRequestsError.RecordsNotListed>(name) { decide() }
            }

            whenever(wallet.requests()).thenReturn(requestList(*listed))
            read()
            assertEquals(
                listOf(expired, expired, PaykitIncomingRequest.Status.PAID),
                sut.incomingRequests().map { it.status },
            )
            assertFalse(sut.incomingRequests().any { it.mayBeBehind })
            assertEquals(3, sut.listedKeys()?.size)
        }

    @Test
    fun `a wallet another phone goes on with says so when its list isn't complete`() = runTest {
        whenever(wallet.requests()).thenReturn(requestList(complete = false))
        whenever(wallet.paused()).thenReturn(mock<WalletPause>())

        assertFailsWith<PaykitRequestsError.WalletPaused> { sut.incomingRequests() }
        assertEquals(emptyList(), sut.receivedSoFar())
    }

    /** What the list tells of [current], and what the read of it alone does. */
    private suspend fun bothReads(
        current: OneTimeRequest,
        sut: PaykitWalletRequests = this.sut,
    ): Pair<PaykitIncomingRequest?, PaykitIncomingRequest?> {
        whenever(wallet.requests()).thenReturn(requestList(current))
        whenever(wallet.request(any())).thenReturn(current)
        sut.notifyChanged()
        return sut.receivedRequests(isShared = false).singleOrNull() to sut.receivedRequest(current.id)
    }

    /** Asserts that both reads tell the same, however Paykit reads the request, and answers what they told. */
    private suspend fun assertReadAlike(
        sut: PaykitWalletRequests = this.sut,
    ): Map<OneTimeRequestStatus, PaykitIncomingRequest.Status?> {
        val told = mutableMapOf<OneTimeRequestStatus, PaykitIncomingRequest.Status?>()
        for (status in OneTimeRequestStatus.entries) {
            for (expiresAtMs in listOf(1uL, null)) {
                for (isManualOnly in listOf(true, false)) {
                    val current = request(1, status, expiresAtMs = expiresAtMs)
                    whenever(current.manualOnly).thenReturn(isManualOnly)
                    val (listed, alone) = bothReads(current, sut)
                    assertEquals(listed, alone, "$status, expires $expiresAtMs, by hand only $isManualOnly")
                    told[status] = alone?.status
                }
            }
        }
        return told
    }

    @Test
    fun `a request read alone stands as the list tells it`() = runTest {
        val open = assertReadAlike()
        assertEquals(PaykitIncomingRequest.Status.PAYABLE, open[OneTimeRequestStatus.OPEN])
        assertEquals(PaykitIncomingRequest.Status.MAY_BE_PAID, open[OneTimeRequestStatus.MAY_BE_PAID])
        assertNull(open[OneTimeRequestStatus.BLOCKED])
        val (_, expired) = bothReads(request(1, OneTimeRequestStatus.OPEN, expiresAtMs = 1uL))
        assertEquals(PaykitIncomingRequest.Status.EXPIRED, expired?.status)

        whenever(wallet.blockedCounterparties()).thenReturn(listOf(PAYER_BYTES))
        val ofBlocked = assertReadAlike()
        assertNull(ofBlocked[OneTimeRequestStatus.HELD])
        assertNull(ofBlocked[OneTimeRequestStatus.CANCELLED])
        whenever(wallet.blockedCounterparties()).thenReturn(emptyList())

        stubDoubt { refusal(RefusalKind.MayBePaid(doubtSinceLoss)) }
        assertEquals(PaykitIncomingRequest.Status.HELD, assertReadAlike()[OneTimeRequestStatus.MAY_BE_PAID])
        whenever(wallet.blockedCounterparties()).thenReturn(listOf(PAYER_BYTES))
        assertEquals(PaykitIncomingRequest.Status.MAY_BE_PAID, assertReadAlike()[OneTimeRequestStatus.MAY_BE_PAID])
    }

    @Test
    fun `a request read alone stands as the list tells it while it is paid`() = runTest {
        val open = request(1, OneTimeRequestStatus.OPEN)
        var whilePaid = emptyMap<OneTimeRequestStatus, PaykitIncomingRequest.Status?>()
        whenever(wallet.payRequest(any(), any())).doSuspendableAnswer {
            whilePaid = assertReadAlike()
            PaymentResult(PaymentDecision.Outcome(PaymentOutcome.Paid("attempt", "message")), emptyList())
        }

        sut.pay(open.id, PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING))

        assertEquals(PaykitIncomingRequest.Status.BEING_PAID, whilePaid[OneTimeRequestStatus.OPEN])
        // A payment went out for it, which its record may not say yet.
        assertEquals(PaykitIncomingRequest.Status.BEING_PAID, assertReadAlike()[OneTimeRequestStatus.OPEN])
    }

    @Test
    fun `a request read alone stands as the list tells it while Paykit keeps its decline and once that is sent`() =
        runTest {
            val open = request(1, OneTimeRequestStatus.OPEN)
            whenever(wallet.requests()).thenReturn(requestList(open))
            val kept = WalletException.OutcomeUnknown(keptFailure())
            whenever(wallet.rejectRequest(any(), anyOrNull())).thenAnswer { throw kept }
            sut.decline(open.id)
            assertEquals(PaykitIncomingRequest.Status.DECLINED, assertReadAlike()[OneTimeRequestStatus.OPEN])

            read()
            // Once it is sent, the record says how the request stands.
            assertEquals(PaykitIncomingRequest.Status.PAYABLE, assertReadAlike()[OneTimeRequestStatus.OPEN])
        }

    @Test
    fun `a request read alone can't be answered either while another phone goes on with the wallet`() = runTest {
        val paused = createSut(isPaused = { true })
        assertReadAlike(paused)

        val (_, alone) = bothReads(request(1, OneTimeRequestStatus.OPEN), paused)
        assertEquals(true, alone?.isUnread)
        assertEquals(false, alone?.isPayable)
    }

    @Test
    fun `what is read while another phone goes on with the wallet doesn't say which requests are left`() = runTest {
        val open = request(1, OneTimeRequestStatus.OPEN)
        whenever(wallet.requests()).thenReturn(requestList(open))
        for (isPaused in listOf(false, true)) {
            val sut = createSut(isPaused = { isPaused })

            val received = sut.receivedRead()
            val recurring = sut.recurringForLists()

            assertEquals(!isPaused, received.hasAll)
            assertEquals(!isPaused, received.listed.isNotEmpty())
            assertEquals(!isPaused, recurring.hasAll)
            assertEquals(!isPaused, sut.listedKeys() != null)
        }
    }

    @Test
    fun `a request read alone tells nothing while records can be missing or its own can't be opened`() = runTest {
        val open = request(1, OneTimeRequestStatus.OPEN)
        bothReads(open)
        val refusals = listOf(
            WalletException.RetryLater(failure("records_not_listed")) to null,
            WalletException.RetryLater(failure("scope_keys_awaited")) to null,
            WalletException.Recovery(failure("paused")) to mock<WalletPause>(),
        )
        for ((refusal, pause) in refusals) {
            whenever(wallet.paused()).thenReturn(pause)
            whenever(wallet.requests()).thenReturn(requestList(open, complete = false))
            doAnswer { throw refusal }.whenever(wallet).request(any())
            val listed = runCatching { sut.receivedRequests(isShared = false) }.exceptionOrNull()
            val alone = runCatching { sut.receivedRequest(open.id) }.exceptionOrNull()
            assertEquals(listOf(true, true), listOf(listed, alone).map { it?.isListIncomplete() })
            assertEquals(pause != null, alone is PaykitRequestsError.WalletPaused)
        }

        doAnswer { throw WalletException.Permanent(failure("not_found")) }.whenever(wallet).request(any())
        assertNull(sut.receivedRequest(open.id))
    }

    @Test
    fun `a payment by hand gets Paykit's own refusal while records can be missing`() = runTest {
        val id = RequestId(PAYER_BYTES, HASH)
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
        val refusals = mapOf<String, (String) -> WalletException>(
            "records_not_listed" to { WalletException.RetryLater(failure(it)) },
            "scope_keys_awaited" to { WalletException.RetryLater(failure(it)) },
            "paused" to { WalletException.Recovery(failure(it)) },
        )
        for ((code, refused) in refusals) {
            val refusal = refused(code)
            val ofLook = refused(code)
            clearInvocations(wallet)
            doAnswer { throw ofLook }.whenever(wallet).request(any())
            whenever(wallet.payRequest(any(), any())).thenAnswer {
                PaymentResult(PaymentDecision.Error(refusal), emptyList())
            }
            whenever(wallet.requestDestinationPreview(any(), any())).thenAnswer { throw refusal }
            val sut = createSut()

            assertEquals(PaykitPayResult.Refused(code), sut.pay(id, plan))
            verify(wallet).request(id)
            assertSame(refusal, runCatching { sut.destinations(id, held = null) }.exceptionOrNull())
            verify(wallet, times(2)).request(id)
        }
    }

    @Test
    fun `a decline that was sent stays with the lists though its request was read alone since`() = runTest {
        val open = request(1, OneTimeRequestStatus.OPEN)
        bothReads(open)
        val kept = WalletException.OutcomeUnknown(keptFailure())
        whenever(wallet.rejectRequest(any(), anyOrNull())).thenAnswer { throw kept }
        sut.decline(open.id)
        read()
        val rejected = request(1, OneTimeRequestStatus.REJECTED)
        whenever(wallet.request(any())).thenReturn(rejected)
        assertEquals(PaykitIncomingRequest.Status.DECLINED, sut.receivedRequest(open.id)?.status)

        // The next list can't open the record, and shows the request as it was read before the decline.
        whenever(wallet.requests()).thenReturn(requestList(leftOut = 1uL))
        sut.notifyChanged()

        val read = sut.receivedRead()
        assertEquals(PaykitIncomingRequest.Status.DECLINED, read.requests.single().status)
        assertFalse(read.hasAll)
        assertEquals(emptySet(), read.listed)

        whenever(wallet.requests()).thenReturn(requestList(rejected))
        sut.notifyChanged()
        assertTrue(sut.receivedRead().hasAll)
    }

    @Test
    fun `a request listed before stays while the list isn't complete, and one declined since stays declined`() =
        runTest {
            val declined = request(1, OneTimeRequestStatus.OPEN)
            val other = request(2, OneTimeRequestStatus.OPEN)
            whenever(wallet.requests()).thenReturn(requestList(declined, other))
            val kept = WalletException.OutcomeUnknown(keptFailure())
            whenever(wallet.rejectRequest(any(), anyOrNull())).thenAnswer { throw kept }
            val listed = sut.incomingRequests()
            sut.decline(listed.first().id)

            whenever(wallet.requests()).thenReturn(requestList(declined, complete = false))
            repeat(2) {
                read()
                val (first, second) = sut.receivedSoFar()
                assertEquals(PaykitIncomingRequest.Status.DECLINED, first.status)
                assertEquals(listed.last().copy(isUnread = true, mayBeBehind = true), second)
            }

            whenever(wallet.requests()).thenReturn(requestList(declined))
            read()
            assertEquals(listOf(listed.first()), sut.incomingRequests())
        }

    @Test
    fun `the lists reload after each read until they are complete, also after one without events`() = runTest {
        val changes = changesSeen()
        whenever(wallet.requests()).thenReturn(requestList(complete = false))
        whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(complete = false))
        for (count in 1..2) {
            assertFailsWith<PaykitRequestsError.RecordsNotListed> { sut.recurringForLists() }
            assertFailsWith<PaykitRequestsError.RecordsNotListed> { sut.incomingRequests() }
            sut.receivedSoFar()
            sut.showRead(wallet, hasEvents = false)
            assertEquals(count, changes.size)
        }

        doReturn(requestList(request(1, OneTimeRequestStatus.OPEN))).whenever(wallet).requests()
        whenever(wallet.recurringRequests()).thenReturn(recurringRequestList())
        assertTrue(sut.recurringForLists().requests.isEmpty())
        assertEquals(1, sut.incomingRequests().size)
        sut.showRead(wallet, hasEvents = false)
        assertEquals(2, changes.size)

        whenever(wallet.requests()).thenReturn(requestList(complete = false))
        sut.expireReads()
        sut.receivedSoFar()
        sut.readFeed(wallet)
        assertEquals(3, changes.size, "A payment read the feed")
    }

    @Test
    fun `while another phone goes on with the wallet its requests are shown, but none is the user's to answer`() =
        runTest {
            var isPaused = true
            val sut = createSut(isPaused = { isPaused })
            val request = request(1, OneTimeRequestStatus.OPEN)
            whenever(wallet.requests()).thenReturn(requestList(request))

            val shown = sut.incomingRequests().single()
            assertTrue(shown.isOpen)
            assertFalse(shown.isPayable)

            isPaused = false
            assertEquals(listOf(shown.copy(isUnread = false)), sut.incomingRequests())
        }

    @Test
    fun `a payment refused because another phone goes on with the wallet tells of that, any other doesn't`() =
        runTest {
            val paused = mutableListOf<NativeWallet>()
            val sut = createSut(onPaused = { paused += it })
            val open = request(9, OneTimeRequestStatus.OPEN)
            whenever(wallet.requests()).thenReturn(requestList(open))
            for (code in listOf("alarm", "paused")) {
                assertEquals(emptyList(), paused)
                val refused = PaymentDecision.Error(WalletException.Recovery(failure(code)))
                whenever(wallet.payRequest(any(), any())).thenReturn(PaymentResult(refused, emptyList()))

                val result = sut.pay(open.id, PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING))

                assertEquals(PaykitPayResult.Refused(code), result)
            }
            assertEquals(listOf(wallet), paused)
        }

    @Test
    fun `a request that is missing leaves the list once Paykit opens every record, or with its wallet`() = runTest {
        var openWallet = wallet
        val sut = createSut(openWallet = { openWallet })
        val request = request(1, OneTimeRequestStatus.OPEN)
        whenever(wallet.requests()).thenReturn(requestList(request))
        assertEquals(1, sut.incomingRequests().size)
        val next = mock<NativeWallet> {
            onBlocking { requests() } doReturn requestList(leftOut = 1uL)
            onBlocking { recurringRequests() } doReturn recurringRequestList()
            onBlocking { blockedCounterparties() } doReturn emptyList()
        }
        next.stubFromLists()

        openWallet = next
        assertEquals(emptyList(), sut.incomingRequests())
        openWallet = wallet
        assertEquals(1, sut.incomingRequests().size)
        whenever(wallet.requests()).thenReturn(requestList())
        sut.notifyChanged()
        assertEquals(emptyList(), sut.incomingRequests())
    }

    /** Its record may say that it was paid. */
    @Test
    fun `a request Paykit can't open right now expires only once its record was read since`() = runTest {
        var nowMs = 1L
        val clock = object : Clock {
            override fun now() = Instant.fromEpochMilliseconds(nowMs)
        }
        val request = request(1, OneTimeRequestStatus.OPEN, expiresAtMs = 1_000uL)
        for (isWhole in listOf(true, false)) {
            nowMs = 1L
            val sut = createSut(clock = clock)
            whenever(wallet.requests()).thenReturn(requestList(request, complete = isWhole))
            if (!isWhole) nowMs = 1_000L
            assertTrue((if (isWhole) sut.incomingRequests() else sut.receivedSoFar()).single().isOpen)
            nowMs = 1_000L

            whenever(wallet.requests()).thenReturn(requestList(leftOut = 1uL))
            sut.expireReads()
            val kept = sut.incomingRequests().single()
            assertTrue(kept.isOpen, "$isWhole")
            assertFalse(kept.isPayable)
            assertEquals(kept, kept.shown(nowMs, isBeingPaid = false))

            for (list in listOf(requestList(request), requestList(leftOut = 1uL))) {
                whenever(wallet.requests()).thenReturn(list)
                sut.expireReads()
                assertEquals(PaykitIncomingRequest.Status.EXPIRED, sut.incomingRequests().single().status)
            }
        }
    }

    @Test
    fun `a listed request says when it was made, by when it can be paid and why it ended`() = runTest {
        val request = OneTimeRequest(
            id = RequestId(PAYER_BYTES, HASH),
            record = RECORD,
            amount = PaykitBitcoin.amount(1uL),
            paymentReference = "Dinner",
            label = null,
            proposalExpiresAtMs = 3_000uL,
            createdAtMs = 1_000uL,
            paymentDeadlineMs = 2_000uL,
            acceptedEndpointIdentifiers = null,
            conversion = null,
            metadataJson = null,
            status = OneTimeRequestStatus.CANCELLED,
            stopReason = "Sold\nout",
            stoppedBy = null,
            held = null,
            manualOnly = false,
            divergent = false,
            receipt = null,
            allowance = null,
            proofJson = null,
        )
        whenever(wallet.requests()).thenReturn(requestList(request))

        val listed = sut.incomingRequests().single()

        assertEquals(1_000L, listed.createdAtMs)
        assertEquals(2_000L, listed.expiresAtMs)
        assertEquals("Sold out", listed.stopReason)
    }

    @Test
    fun `the lists are told when a sent request nobody answered expires`() = runTest {
        val clock = object : Clock {
            override fun now() = Instant.fromEpochMilliseconds(testScheduler.currentTime)
        }
        sut = createSut(ioDispatcher = UnconfinedTestDispatcher(testScheduler), clock = clock)
        val open = PaykitSentRequest("open", PAYER, 1uL, "", createdAtMs = 0, expiresAtMs = 60_000)
        val accepted = open.copy(id = "accepted", expiresAtMs = 30_000, status = PaykitSentRequest.Status.ACCEPTED)
        orders.save(listOf(open.copy(status = PaykitSentRequest.Status.REQUESTED), accepted))
        val changes = changesSeen()

        sut.sentRequests()
        advanceTimeBy(60.seconds)
        assertTrue(changes.isEmpty())
        runCurrent()

        assertEquals(1, changes.size)
    }

    @Test
    fun `lists that can't be read as a request expires are told again`() = runTest {
        val clock = object : Clock {
            override fun now() = Instant.fromEpochMilliseconds(testScheduler.currentTime)
        }
        sut = createSut(ioDispatcher = UnconfinedTestDispatcher(testScheduler), clock = clock)
        val received = request(1, OneTimeRequestStatus.OPEN, expiresAtMs = 60_000uL, deadlineMs = 60_000uL)
        whenever(wallet.requests()).thenReturn(requestList(received))
        val sent = PaykitSentRequest("open", PAYER, 1uL, "", createdAtMs = 0, expiresAtMs = 200_000)
        orders.save(listOf(sent.copy(status = PaykitSentRequest.Status.REQUESTED)))
        val changes = changesSeen()
        sut.incomingRequests()
        sut.sentRequests()
        whenever(wallet.blockedCounterparties()).thenAnswer { throw WalletException.Closed() }

        advanceTimeBy(61.seconds)
        assertEquals(1, changes.size)
        assertFailsWith<WalletException.Closed> { sut.incomingRequests() }
        // A sent request expires only later, so its list has nothing to be told of yet.
        assertFailsWith<WalletException.Closed> { sut.sentRequests() }
        advanceTimeBy(31.seconds)
        assertEquals(2, changes.size)

        advanceTimeBy(109.seconds)
        assertEquals(3, changes.size)
        assertFailsWith<WalletException.Closed> { sut.sentRequests() }
        advanceTimeBy(31.seconds)
        assertEquals(4, changes.size)
    }

    @Test
    fun `a list that can't be read is read again after a while, unless something else tells of it`() = runTest {
        sut = createSut(ioDispatcher = UnconfinedTestDispatcher(testScheduler))
        val changes = changesSeen()
        whenever(wallet.requests()).thenReturn(requestList(complete = false))
        assertFailsWith<PaykitRequestsError.RecordsNotListed> { sut.incomingRequests() }
        whenever(wallet.requests()).thenAnswer { throw WalletException.Closed() }
        sut.expireReads()
        assertFailsWith<WalletException.Closed> { sut.incomingRequests() }
        advanceTimeBy(1.minutes)
        assertEquals(0, changes.size)

        doAnswer { throw WalletException.RetryLater(failure("transport")) }.whenever(wallet).requests()
        repeat(2) {
            sut.expireReads()
            assertFailsWith<WalletException.RetryLater> { sut.incomingRequests() }
            advanceTimeBy(29.seconds)
            assertEquals(it, changes.size)
            advanceTimeBy(2.seconds)
            assertEquals(it + 1, changes.size)
        }

        doReturn(requestList(request(1, OneTimeRequestStatus.OPEN))).whenever(wallet).requests()
        sut.expireReads()
        assertEquals(1, sut.incomingRequests().size)
        val told = changes.size
        sut.incomingRequests()
        advanceTimeBy(1.minutes)
        assertEquals(told, changes.size)
    }

    /** Told at once, two screens would have each other read on and on without a pause. */
    @Test
    fun `lists that can be read only now and then are read again after a while, not at once`() = runTest {
        sut = createSut(ioDispatcher = UnconfinedTestDispatcher(testScheduler))
        var reads = 0
        whenever(wallet.requests()).thenAnswer {
            reads++
            // It ends in any case, so that this fails and doesn't hang.
            if (reads % 2 == 1 && reads < 20) throw WalletException.RetryLater(failure("transport"))
            requestList()
        }
        repeat(2) {
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                sut.changes.onStart { emit(Unit) }.collect { runSuspendCatching { sut.incomingRequests() } }
            }
        }
        runCurrent()
        assertEquals(2, reads)
        advanceTimeBy(29.seconds)
        assertEquals(2, reads)
        advanceTimeBy(2.seconds)
        assertEquals(4, reads)
    }

    /** Only the first read that works after it tells the lists at once. */
    @Test
    fun `lists that can be read only now and then don't read on and on once a change came due`() = runTest {
        val clock = object : Clock {
            override fun now() = Instant.fromEpochMilliseconds(testScheduler.currentTime)
        }
        sut = createSut(ioDispatcher = UnconfinedTestDispatcher(testScheduler), clock = clock)
        val expiring = requestList(request(1, OneTimeRequestStatus.OPEN, expiresAtMs = 60_000uL))
        whenever(wallet.requests()).thenReturn(expiring)
        repeat(2) {
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                sut.changes.onStart { emit(Unit) }.collect { runSuspendCatching { sut.incomingRequests() } }
            }
        }
        runCurrent()
        var reads = 0
        doAnswer {
            reads++
            // It ends in any case, so that this fails and doesn't hang.
            if (reads % 2 == 1 && reads < 20) throw WalletException.RetryLater(failure("transport"))
            requestList()
        }.whenever(wallet).requests()

        advanceTimeBy(61.seconds)
        assertEquals(4, reads)
        advanceTimeBy(31.seconds)
        assertEquals(6, reads)
    }

    /** The change that came due has them all read again at once only one more time for each of the two lists. */
    @Test
    fun `a list that fails after a change came due doesn't have the others read on and on`() = runTest {
        val clock = object : Clock {
            override fun now() = Instant.fromEpochMilliseconds(testScheduler.currentTime)
        }
        sut = createSut(ioDispatcher = UnconfinedTestDispatcher(testScheduler), clock = clock)
        val expiring = requestList(request(1, OneTimeRequestStatus.OPEN, expiresAtMs = 60_000uL))
        whenever(wallet.requests()).thenReturn(expiring)
        val reads = listOf<suspend () -> Any>(sut::incomingRequests, sut::recurringRequests, sut::recurringRequests)
        for (read in reads) {
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                sut.changes.onStart { emit(Unit) }.collect { runSuspendCatching { read() } }
            }
        }
        runCurrent()
        // Each time the lists are told, the first two reads fail and the third one works, first for the recurring
        // requests and then for the one-time ones.
        var walletReads = 0
        doAnswer {
            walletReads++
            // It ends in any case, so that this fails and doesn't hang.
            if (walletReads % 3 != 0 && walletReads < 30) throw WalletException.RetryLater(failure("transport"))
            RequestLists(expiring, recurringRequestList())
        }.whenever(wallet).requestLists()

        advanceTimeBy(61.seconds)
        assertEquals(9, walletReads)
        advanceTimeBy(30.seconds)
        assertEquals(12, walletReads)
    }

    @Test
    fun `the lists are told at the moment they are to reload, unless the wallet closed`() = runTest {
        val clock = object : Clock {
            override fun now() = Instant.fromEpochMilliseconds(testScheduler.currentTime)
        }
        sut = createSut(ioDispatcher = UnconfinedTestDispatcher(testScheduler), clock = clock)
        val changes = changesSeen()

        repeat(2) { sut.reloadAt(60_000) }
        advanceTimeBy(60.seconds)
        assertEquals(0, changes.size)
        runCurrent()
        assertEquals(1, changes.size)

        sut.reloadAt(120_000)
        sut.onReset()
        assertEquals(2, changes.size)
        advanceTimeBy(5.minutes)
        assertEquals(2, changes.size)
    }

    @Test
    fun `the lists are told at once when the moment they are to reload just passed`() = runTest {
        val clock = object : Clock {
            override fun now() = Instant.fromEpochMilliseconds(testScheduler.currentTime)
        }
        sut = createSut(ioDispatcher = UnconfinedTestDispatcher(testScheduler), clock = clock)
        val changes = changesSeen()
        advanceTimeBy(60.seconds)

        sut.reloadAt(60_000)
        advanceTimeBy(1.seconds)

        assertEquals(1, changes.size)
    }

    @Test
    fun `the lists are told once after a while of what couldn't be read beside them`() = runTest {
        sut = createSut(ioDispatcher = UnconfinedTestDispatcher(testScheduler))
        val changes = changesSeen()

        repeat(2) { sut.reloadLater() }
        advanceTimeBy(29.seconds)
        assertEquals(0, changes.size)
        advanceTimeBy(5.minutes)
        assertEquals(1, changes.size)
    }

    @Test
    fun `a paid request says which way it was paid, never the way of a failed attempt`() = runTest {
        val paid = request(1, OneTimeRequestStatus.PAID)
        val other = request(2, OneTimeRequestStatus.PAID)
        whenever(wallet.requests()).thenReturn(requestList(paid, other))
        fun payment(hash: Byte, identifier: String, isPaid: Boolean) = mock<PaymentEntry> {
            on { payee } doReturn PAYER_BYTES
            on { requestHash } doReturn ByteArray(32) { hash }
            on { endpoint } doReturn identifier
            on { paidByMethod } doReturn isPaid
        }
        val savings = payment(1, PaykitBitcoin.onchainIdentifiers().first(), isPaid = true)
        val failed = payment(1, PaykitBitcoin.LIGHTNING_BOLT11, isPaid = false)
        whenever(wallet.payments()).thenReturn(listOf(savings, failed))

        val rails = sut.incomingRequests().map { it.paidWith }

        assertEquals(listOf(PaykitMethodAttempt.Rail.ONCHAIN, null), rails)
    }

    @Test
    fun `once paykit has said that a request is paid nothing more is asked of it`() = runTest {
        val paid = request(1, OneTimeRequestStatus.PAID)
        val calls = mutableListOf<String>()
        whenever(wallet.blockedCounterparties()).thenAnswer { emptyList<ByteArray>().also { calls += "blocked" } }
        whenever(wallet.payments()).thenAnswer { emptyList<PaymentEntry>().also { calls += "payments" } }
        whenever(wallet.requests()).thenAnswer { requestList(paid).also { calls += "requests" } }

        assertEquals(PaykitIncomingRequest.Status.PAID, sut.incomingRequests().single().status)

        assertEquals("requests", calls.last())
        assertEquals(setOf("blocked", "payments", "requests"), calls.toSet())
    }

    @Test
    fun `an on-chain payment from spending says spending, also after a restart`() = runTest {
        val paid = listOf(request(1, OneTimeRequestStatus.PAID), request(2, OneTimeRequestStatus.PAID))
        whenever(wallet.requests()).thenReturn(requestList(*paid.toTypedArray()))
        val payments = paid.map { it.id }.mapIndexed { index, id ->
            mock<PaymentEntry> {
                on { attemptId } doReturn "attempt-$index"
                on { payee } doReturn id.payee
                on { requestHash } doReturn id.requestHash
                on { endpoint } doReturn PaykitBitcoin.onchainIdentifiers().first()
                on { paidByMethod } doReturn true
            }
        }
        whenever(wallet.payments()).thenReturn(payments)
        sut.journal.begin(onchainAttempt("attempt-0", viaSpending = true))
        sut.journal.begin(onchainAttempt("attempt-1", viaSpending = false))

        val rails = createSut().incomingRequests().map { it.paidWith }

        assertEquals(listOf(PaykitMethodAttempt.Rail.LIGHTNING, PaykitMethodAttempt.Rail.ONCHAIN), rails)
    }

    @Test
    fun `a journal that can't be read leaves the way the endpoint names`() = runTest {
        val paid = request(1, OneTimeRequestStatus.PAID)
        whenever(wallet.requests()).thenReturn(requestList(paid))
        val id = paid.id
        val payment = mock<PaymentEntry> {
            on { attemptId } doReturn "attempt"
            on { payee } doReturn id.payee
            on { requestHash } doReturn id.requestHash
            on { endpoint } doReturn PaykitBitcoin.LIGHTNING_BOLT11
            on { paidByMethod } doReturn true
        }
        whenever(wallet.payments()).thenReturn(listOf(payment))
        File(folder.root, "journal.json").writeText("not a journal")

        val listed = createSut().incomingRequests().single()

        assertEquals(PaykitMethodAttempt.Rail.LIGHTNING, listed.paidWith)
    }

    @Test
    fun `only what shows how a request was paid reads the payments`() = runTest {
        val id = RequestId(PAYER_BYTES, ByteArray(32) { 1 })
        val payment = mock<PaymentEntry> {
            on { attemptId } doReturn "attempt"
            on { payee } doReturn id.payee
            on { requestHash } doReturn id.requestHash
            on { endpoint } doReturn PaykitBitcoin.LIGHTNING_BOLT11
            on { paidByMethod } doReturn true
        }
        val requests = requestList(request(1, OneTimeRequestStatus.PAID))
        whenever(wallet.requests()).thenReturn(requests)
        whenever(wallet.payments()).thenReturn(listOf(payment))

        val decidedBy = sut.receivedRequests() + sut.requestsOf(PAYER)

        assertEquals(List(2) { PaykitIncomingRequest.Status.PAID }, decidedBy.map { it.status })
        verify(wallet, never()).payments()
        val shown = sut.incomingRequests() + sut.receivedSoFar()
        assertEquals(List(2) { PaykitMethodAttempt.Rail.LIGHTNING }, shown.map { it.paidWith })
    }

    private fun onchainAttempt(attemptId: String, viaSpending: Boolean) = PaykitMethodAttempt(
        attemptId = attemptId,
        endpoint = PaykitBitcoin.onchainIdentifiers().first(),
        payload = "address",
        amountValue = "1",
        rail = PaykitMethodAttempt.Rail.ONCHAIN,
        createdAtMs = 0,
        state = PaykitMethodAttempt.State.PAID,
        viaSpending = viaSpending,
    )

    @Test
    fun `paid requests are listed also when the payments can't be read`() = runTest {
        val paid = request(1, OneTimeRequestStatus.PAID)
        whenever(wallet.requests()).thenReturn(requestList(paid))
        whenever(wallet.payments()).thenThrow(IllegalStateException("ledger unavailable"))

        val listed = sut.incomingRequests().single()

        assertEquals(PaykitIncomingRequest.Status.PAID, listed.status)
        assertNull(listed.paidWith)
    }

    @Test
    fun `a shop's request is told from a contact's by the label it sells under`() = runTest {
        val shop = request(1, OneTimeRequestStatus.OPEN, label = "shop-1")
        val contact = request(2, OneTimeRequestStatus.OPEN)
        whenever(wallet.requests()).thenReturn(requestList(shop, contact))

        assertEquals(listOf(true, false), sut.incomingRequests().map { it.isMerchantRequest })
    }

    @Test
    fun `a request's note is the one in its metadata, on one line and of 256 characters at most`() = runTest {
        val notes = mapOf(
            """{"note":" Pubky Shop order 1a2b3c4d "}""" to "Pubky Shop order 1a2b3c4d",
            """{"order":7,"note":"Two\nlines\u0000"}""" to "Two lines",
            """{"note":"${"a".repeat(300)}"}""" to "a".repeat(256),
        )
        for ((metadata, note) in notes) {
            val shop = request(1, OneTimeRequestStatus.OPEN, label = "shop", metadata = metadata)
            val contact = request(2, OneTimeRequestStatus.OPEN, metadata = metadata)
            whenever(wallet.requests()).thenReturn(requestList(shop, contact))
            sut.notifyChanged()
            assertEquals(listOf(note, note), sut.incomingRequests().map { it.note }, metadata)
        }
    }

    @Test
    fun `a shop's request without a note in its metadata shows none, never its reference`() = runTest {
        val unreadable = listOf(
            null, "", "{", "[]", "\"note\"", "{}", """{"note":null}""", """{"note":7}""", """{"note":{"a":"b"}}""",
            """{"note":" \n"}""",
        )
        for (metadata in unreadable) {
            val shop = request(1, OneTimeRequestStatus.OPEN, label = "shop", metadata = metadata)
            val contact = request(2, OneTimeRequestStatus.OPEN, metadata = metadata)
            whenever(wallet.requests()).thenReturn(requestList(shop, contact))
            assertEquals(listOf("", "Dinner"), sut.incomingRequests().map { it.note }, metadata)
        }
    }

    @Test
    fun `a payment is handed the note its request shows`() = runTest {
        val shop = request(1, OneTimeRequestStatus.OPEN, label = "shop", metadata = """{"note":"Order 7"}""")
        whenever(wallet.requests()).thenReturn(requestList(shop))
        whenever(wallet.request(shop.id)).thenReturn(shop)
        var note: String? = null
        whenever(wallet.payRequest(any(), any())).doSuspendableAnswer {
            note = stage.current?.request?.note
            PaymentResult(PaymentDecision.Outcome(PaymentOutcome.Paid("attempt", "message")), emptyList())
        }

        sut.pay(shop.id, PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING))

        assertEquals("Order 7", note)
        assertEquals("Order 7", sut.review(sut.incomingRequests().single()).note)
    }

    @Test
    fun `a request that ended before its payment is refused with how it ended, which the lists show then`() = runTest {
        val ends = listOf(
            Triple("cancelled", OneTimeRequestStatus.CANCELLED, PaykitIncomingRequest.Status.CANCELLED),
            Triple("rejected", OneTimeRequestStatus.REJECTED, PaykitIncomingRequest.Status.DECLINED),
            Triple("already_paid", OneTimeRequestStatus.PAID, PaykitIncomingRequest.Status.PAID),
        )
        var recorded = OneTimeRequestStatus.OPEN
        var onPay = {}
        var refusal: WalletException? = null
        whenever(wallet.requests()).thenAnswer { requestList(request(1, recorded)) }
        whenever(wallet.request(any())).thenAnswer { request(1, recorded) }
        whenever(wallet.payRequest(any(), any())).thenAnswer {
            onPay()
            PaymentResult(PaymentDecision.Error(checkNotNull(refusal)), emptyList())
        }
        for ((code, end, shown) in ends) {
            recorded = OneTimeRequestStatus.OPEN
            onPay = { recorded = end }
            refusal = WalletException.Permanent(failure(code))
            sut = createSut()
            val changes = changesSeen()
            val id = sut.incomingRequests().single().id

            val result = sut.pay(id, PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING))

            assertEquals(PaykitPayResult.Refused(code), result)
            assertTrue(changes.isNotEmpty(), code)
            assertEquals(shown, sut.incomingRequests().single().status, code)
        }
    }

    @Test
    fun `a request another wallet may have paid offers no payment right after its refusal`() = runTest {
        val doubt = refusal(RefusalKind.MayBePaid(mock<PriorPaymentDoubt>()))
        val handled = "being_handled_by_other_wallet"
        val mayBePaid = OneTimeRequestStatus.MAY_BE_PAID to PaykitIncomingRequest.Status.MAY_BE_PAID
        val isHandled =
            OneTimeRequestStatus.BEING_HANDLED_BY_OTHER_WALLET to PaykitIncomingRequest.Status.HANDLED_ELSEWHERE
        val answers = listOf(
            Triple(WalletException.NeedsUser(failure("may_be_paid", doubt)), PaykitPayResult.MayBePaid, mayBePaid),
            Triple(
                WalletException.NeedsUser(failure("may_be_paid_reconcile", doubt)),
                PaykitPayResult.MayBePaid,
                mayBePaid,
            ),
            Triple(WalletException.RetryLater(failure(handled)), PaykitPayResult.Refused(handled), isHandled),
        )
        var recorded = OneTimeRequestStatus.OPEN
        whenever(wallet.requests()).thenAnswer { requestList(request(1, recorded)) }
        for ((refusal, expected, states) in answers) {
            val (state, shown) = states
            recorded = OneTimeRequestStatus.OPEN
            whenever(wallet.payRequest(any(), any())).thenAnswer {
                recorded = state
                PaymentResult(PaymentDecision.Error(refusal), emptyList())
            }
            sut = createSut()
            val request = sut.incomingRequests().single()
            assertTrue(request.isPayable)

            val result = sut.pay(request.id, PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING))

            assertEquals(expected, result)
            val after = sut.incomingRequests().single()
            assertEquals(shown, after.status)
            assertFalse(after.isPayable)
        }
    }

    @Test
    fun `an unknown outcome Paykit answers keeps the request from being paid again`() =
        assertRequestStaysBeingPaid(WalletException.OutcomeUnknown(failure("timeout")), isThrown = false)

    @Test
    fun `an unknown outcome Paykit throws keeps the request from being paid again`() =
        assertRequestStaysBeingPaid(WalletException.OutcomeUnknown(failure("timeout")), isThrown = true)

    @Test
    fun `a wallet that stopped before the payment went out leaves the request payable`() = runTest {
        val open = request(9, OneTimeRequestStatus.OPEN)
        val stopped = PaymentDecision.Error(WalletException.Recovery(failure("alarm")))
        whenever(wallet.requests()).thenReturn(requestList(open))
        whenever(wallet.payRequest(any(), any())).thenAnswer {
            stage.began("attempt")
            PaymentResult(stopped, emptyList())
        }

        val result = sut.pay(open.id, PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING))

        assertEquals(PaykitPayResult.Refused("alarm"), result)
        assertTrue(sut.incomingRequests().single().isPayable)
    }

    @Test
    fun `a payment made while the wallet stopped keeps its request from being paid again`() = runTest {
        val open = request(9, OneTimeRequestStatus.OPEN)
        whenever(wallet.requests()).thenReturn(requestList(open))
        whenever(wallet.payments()).thenReturn(emptyList())
        for (outcome in listOf(PaymentOutcome.PaidUnreported("attempt"), PaymentOutcome.Pending("attempt"))) {
            sut.forgetPayments()
            val answer = PaymentResult(PaymentDecision.Outcome(outcome), emptyList())
            whenever(wallet.payRequest(any(), any())).thenReturn(answer)

            val result = sut.pay(open.id, PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING))

            assertEquals(PaykitPayResult.Outcome(outcome), result)
            assertFalse(sut.incomingRequests().single().isPayable, "$outcome")
        }
    }

    @Test
    fun `a storage failure Paykit answers keeps the request from being paid again`() =
        assertRequestStaysBeingPaid(WalletException.Storage(StorageException.Unknown()), isThrown = false)

    @Test
    fun `a storage failure Paykit throws keeps the request from being paid again`() =
        assertRequestStaysBeingPaid(WalletException.Storage(StorageException.Unknown()), isThrown = true)

    @Test
    fun `an unclear answer leaves the request payable only when this payment's own attempt sent nothing`() = runTest {
        val open = request(9, OneTimeRequestStatus.OPEN)
        val key = PaykitIncomingRequest.key(open.id)
        val failed = lightningAttempt().copy(paysFor = key, state = PaykitMethodAttempt.State.FAILED)
        whenever(wallet.requests()).thenReturn(requestList(open))
        whenever(wallet.payments()).thenReturn(emptyList())
        val cases = listOf<Triple<String, Boolean, suspend (PaykitWalletRequests) -> Unit>>(
            Triple("The method sent nothing", true) {
                it.journal.begin(failed)
                stage.began("attempt")
            },
            Triple("Its failure came first", true) {
                it.journal.begin(lightningAttempt())
                stage.began("attempt")
                it.handleOutcomes(listOf(PaymentOutcome.Failed("attempt", "no route")), wallet)
            },
            Triple("It may have gone out", false) {
                it.journal.begin(lightningAttempt())
                stage.began("attempt")
            },
            Triple("Only an earlier one failed", false) {
                it.journal.begin(failed)
                stage.began("later")
            },
            Triple("The journal can't be read", false) {
                it.journal.begin(failed)
                stage.began("attempt")
                File(folder.root, "journal.json").writeText("damaged")
            },
        )
        val unclear = listOf(WalletException.OutcomeUnknown(failure("timeout")), WalletException.Closed())
        for ((reason, isPayable, happens) in cases) {
            for (error in unclear) {
                folder.root.listFiles()?.forEach { it.delete() }
                val sut = createSut()
                whenever(wallet.payRequest(any(), any())).doSuspendableAnswer {
                    happens(sut)
                    PaymentResult(PaymentDecision.Error(error), emptyList())
                }

                val result = sut.pay(open.id, PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING))

                assertEquals(PaykitPayResult.Pending, result, reason)
                File(folder.root, "journal.json").takeIf { "read" in reason }?.delete()
                assertEquals(isPayable, sut.incomingRequests().single().isPayable, "$reason: $error")
            }
        }
    }

    @Test
    fun `an error Paykit doesn't know keeps the request from being paid again`() =
        assertRequestStaysBeingPaid(IllegalStateException("the call ended early"), isThrown = true)

    private fun assertRequestStaysBeingPaid(error: Exception, isThrown: Boolean) = runTest {
        val open = request(9, OneTimeRequestStatus.OPEN)
        whenever(wallet.requests()).thenReturn(requestList(open))
        whenever(wallet.payRequest(any(), any())).thenAnswer {
            if (error is WalletException) stage.began("attempt")
            if (isThrown) throw error
            PaymentResult(PaymentDecision.Error(error as WalletException), emptyList())
        }

        val result = sut.pay(open.id, PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING))

        assertEquals(PaykitPayResult.Pending, result)
        val listed = sut.incomingRequests().single()
        assertEquals(PaykitIncomingRequest.Status.BEING_PAID, listed.status)
        assertFalse(listed.isPayable)
    }

    @Test
    fun `an unclear answer before the payment began refuses it, and Paykit is asked what it left open`() = runTest {
        val open = request(9, OneTimeRequestStatus.OPEN)
        whenever(wallet.requests()).thenReturn(requestList(open))
        val errors = listOf(
            WalletException.OutcomeUnknown(failure("transport_no_answer")) to "transport_no_answer",
            WalletException.Storage(StorageException.Unknown()) to null,
        )
        for ((error, code) in errors) {
            for (isThrown in listOf(false, true)) {
                val undecided = sut.paymentNews.value.undecided
                whenever(wallet.payRequest(any(), any())).thenAnswer {
                    if (isThrown) throw error
                    PaymentResult(PaymentDecision.Error(error), emptyList())
                }

                val result = runCatching {
                    sut.pay(open.id, PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING))
                }

                val message = "$error, thrown: $isThrown"
                if (isThrown) {
                    assertEquals(code, result.exceptionOrNull()?.let(sut::refusalCode), message)
                } else {
                    assertIs<PaykitPayResult.Refused>(result.getOrNull(), message)
                }
                assertTrue(sut.incomingRequests().single().isPayable, message)
                assertEquals(undecided + 1, sut.paymentNews.value.undecided, message)
            }
        }
    }

    @Test
    fun `an unclear answer whose batch Paykit sends itself keeps the request from being paid again`() = runTest {
        val open = request(9, OneTimeRequestStatus.OPEN)
        whenever(wallet.requests()).thenReturn(requestList(open))
        val kept = failure("transport_no_answer")
        whenever(kept.keptBatch()).thenReturn(ByteArray(1))
        val error = WalletException.OutcomeUnknown(kept)
        for (isThrown in listOf(false, true)) {
            sut.forgetPayments()
            whenever(wallet.payRequest(any(), any())).thenAnswer {
                if (isThrown) throw error
                PaymentResult(PaymentDecision.Error(error), emptyList())
            }

            val result = sut.pay(open.id, PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING))

            assertEquals(PaykitPayResult.Pending, result, "Thrown: $isThrown")
            assertFalse(sut.incomingRequests().single().isPayable, "Thrown: $isThrown")
        }
    }

    @Test
    fun `a payment without an answer keeps its warning across a restart until its outcome arrives`() = runTest {
        val unknown = WalletException.OutcomeUnknown(failure("timeout"))
        val payment = mock<PaymentEntry> { on { attemptId } doReturn "attempt" }
        whenever(wallet.payments()).thenReturn(listOf(payment))
        for (error in listOf(null, unknown, WalletException.Closed())) {
            folder.root.listFiles()?.forEach { it.delete() }
            val effects = PaykitAppOutcomeEffects(checks(), linkContact = { _, _ -> }, notify = { _, _ -> })
            val paying = createSut(effects = effects)
            whenever(wallet.payRequest(any(), any())).thenAnswer {
                journal().begin(lightningAttempt())
                stage.began("attempt")
                error?.let { throw it }
                PaymentResult(PaymentDecision.Error(unknown), emptyList())
            }

            val result =
                paying.pay(RequestId(PAYER_BYTES, HASH), PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING))

            assertEquals(PaykitPayResult.Pending, result, "Thrown: $error")
            // What a relaunched app reads.
            val check = checks().all().single()
            assertEquals("attempt", check.attemptId, "Thrown: $error")
            assertEquals(HASH.toHex(), check.requestHash)
            assertTrue(check.isFor("abcd"))

            paying.handleOutcomes(listOf(PaymentOutcome.Paid("attempt", "message")), wallet)
            assertTrue(checks().all().isEmpty())
        }
    }

    @Test
    fun `only a usdt payment of the last minute that didn't fail is a recent one`() {
        val clock = mock<Clock> { on { now() } doReturn Instant.fromEpochMilliseconds(100_000) }
        val sut = createSut(clock = clock)
        assertFalse(sut.hasRecentUsdt())
        val old = usdtAttempt("old", createdAtMs = 40_000)
        listOf(
            lightningAttempt().copy(createdAtMs = 99_000),
            old,
            // The clock was set back since.
            old.copy(attemptId = "later", createdAtMs = 101_000),
            old.copy(attemptId = "failed", createdAtMs = 99_000, state = PaykitMethodAttempt.State.FAILED),
        ).forEach {
            sut.journal.begin(it)
            assertFalse(sut.hasRecentUsdt(), it.attemptId)
        }

        sut.journal.begin(usdtAttempt("recent", createdAtMs = 41_000))
        assertTrue(sut.hasRecentUsdt())
        sut.journal.update("recent") { it.copy(state = PaykitMethodAttempt.State.PAID) }
        assertTrue(sut.hasRecentUsdt())
    }

    @Test
    fun `a recent usdt payment is awaited until paykit knows how it ended, or it is a minute old`() = runTest {
        val clock = mock<Clock> {
            on { now() } doAnswer { Instant.fromEpochMilliseconds(testScheduler.currentTime) }
        }
        var stage = PaymentStage.PAYING
        val payment = mock<PaymentEntry> {
            on { attemptId } doReturn "attempt"
            on { this.stage } doAnswer { stage }
            on { paidByMethod } doReturn true
        }
        whenever(wallet.payments()).thenReturn(listOf(payment))
        val sut = createSut(clock = clock)
        sut.journal.begin(usdtAttempt("attempt", createdAtMs = 0))

        val waiting = launch { sut.awaitRecentUsdt(wallet) }
        advanceTimeBy(10.seconds)
        sut.journal.update("attempt") { it.copy(state = PaykitMethodAttempt.State.PAID) }
        advanceTimeBy(10.seconds)
        assertTrue(waiting.isActive)

        stage = PaymentStage.FINISHED
        sut.expireReads()
        advanceTimeBy(2.seconds)
        assertTrue(waiting.isCompleted)

        stage = PaymentStage.PAYING
        sut.expireReads()
        val late = launch { sut.awaitRecentUsdt(wallet) }
        advanceTimeBy(30.seconds)
        assertTrue(late.isActive)
        advanceTimeBy(10.seconds)
        assertTrue(late.isCompleted)
    }

    @Test
    fun `a usdt payment is awaited also while the list of payments lacks it`() = runTest {
        val clock = mock<Clock> { on { now() } doReturn Instant.fromEpochMilliseconds(1_000) }
        whenever(wallet.payments()).thenReturn(emptyList())
        val sut = createSut(clock = clock)
        sut.journal.begin(usdtAttempt("attempt", createdAtMs = 0))

        val waiting = launch { sut.awaitRecentUsdt(wallet) }
        advanceTimeBy(10.seconds)
        assertTrue(waiting.isActive)

        sut.journal.update("attempt") { it.copy(state = PaykitMethodAttempt.State.FAILED) }
        advanceTimeBy(2.seconds)
        assertTrue(waiting.isCompleted)
    }

    @Test
    fun `a paid usdt payment is awaited while paykit lacks it or takes it for failed`() = runTest {
        val clock = mock<Clock> { on { now() } doReturn Instant.fromEpochMilliseconds(1_000) }
        whenever(wallet.payments()).thenReturn(emptyList())
        val sut = createSut(clock = clock)
        sut.journal.begin(usdtAttempt("attempt", createdAtMs = 0))
        val waiting = launch { sut.awaitRecentUsdt(wallet) }
        runCurrent()

        // The call that pays still runs, so the payments last read lack it.
        sut.journal.update("attempt") { it.copy(state = PaykitMethodAttempt.State.PAID) }
        advanceTimeBy(5.seconds)
        assertTrue(waiting.isActive)

        val takenForFailed = finishedPayment(isPaid = false)
        whenever(wallet.payments()).thenReturn(listOf(takenForFailed))
        sut.expireReads()
        advanceTimeBy(5.seconds)
        assertTrue(waiting.isActive)

        val paid = finishedPayment(isPaid = true)
        whenever(wallet.payments()).thenReturn(listOf(paid))
        sut.handleOutcomes(listOf(PaymentOutcome.Paid("attempt", "message")), wallet)
        advanceTimeBy(2.seconds)
        assertTrue(waiting.isCompleted)
    }

    private fun finishedPayment(isPaid: Boolean) = mock<PaymentEntry> {
        on { attemptId } doReturn "attempt"
        on { stage } doReturn PaymentStage.FINISHED
        on { paidByMethod } doReturn isPaid
    }

    private fun usdtAttempt(attemptId: String, createdAtMs: Long) = lightningAttempt().copy(
        attemptId = attemptId,
        rail = PaykitMethodAttempt.Rail.USDT,
        createdAtMs = createdAtMs,
        paymentHash = null,
    )

    @Test
    fun `a payment known to have ended keeps no warning`() = runTest {
        val unknown = WalletException.OutcomeUnknown(failure("timeout"))
        val failed = lightningAttempt().copy(state = PaykitMethodAttempt.State.FAILED)
        whenever(wallet.payments()).thenReturn(emptyList())
        listOf(
            "The method was never asked" to suspend { journal().begin(lightningAttempt()) },
            "The method sent nothing" to suspend {
                journal().begin(failed)
                stage.began("attempt")
            },
            "Its outcome came first" to suspend {
                journal().begin(lightningAttempt())
                stage.began("attempt")
                createSut().handleOutcomes(listOf(PaymentOutcome.Paid("attempt", "message")), wallet)
            },
        ).forEach { (reason, happens) ->
            folder.root.listFiles()?.forEach { it.delete() }
            val effects = PaykitAppOutcomeEffects(checks(), linkContact = { _, _ -> }, notify = { _, _ -> })
            whenever(wallet.payRequest(any(), any())).doSuspendableAnswer {
                happens()
                PaymentResult(PaymentDecision.Error(unknown), emptyList())
            }

            createSut(effects = effects)
                .pay(RequestId(PAYER_BYTES, HASH), PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING))

            assertTrue(checks().all().isEmpty(), reason)
        }
    }

    @Test
    fun `a request the node has no record of paying stays pending after a restart, with no second pay`() = runTest {
        val key = PaykitIncomingRequest.key(RequestId(PAYER_BYTES, HASH))
        journal().begin(lightningAttempt().copy(paysFor = key, lightningRail = LightningRail.Ldk))
        val relaunched = createSut()
        val scope = appScope(Dispatchers.Unconfined, "PaykitWalletRequestsTest")
        val method = PaykitWalletPaymentMethod(rails, usdt = null, journal = relaunched.journal, scope = scope)
        whenever(rails.isNodeRunning()).thenReturn(true)
        whenever(rails.listsSparkPayments(any())).thenReturn(true)
        whenever(rails.lightningPayment("abcd", LightningRail.Ldk)).thenReturn(null)
        // Paykit reads a request as being paid for as long as its method calls the attempt pending.
        whenever(wallet.requests()).doSuspendableAnswer {
            val isPending = method.payment("attempt") == MethodOutcome.Pending
            requestList(request(9, if (isPending) OneTimeRequestStatus.BEING_PAID_HERE else OneTimeRequestStatus.OPEN))
        }

        val pending = PaymentRequestItem.from(relaunched.incomingRequests().single())
        assertEquals(R.string.wallet__payment_request_pending, pending.statusRes)
        assertFalse(pending.isActive)
        assertNull(pending.payable)
        assertEquals(setOf(key), relaunched.triedRequests())

        val failed = PaykitRailPayment(PaykitRailPayment.Status.FAILED, null, 5L, rail = LightningRail.Ldk)
        whenever(rails.lightningPayment("abcd", LightningRail.Ldk)).thenReturn(failed)
        relaunched.notifyChanged()
        assertEquals(key, PaymentRequestItem.from(relaunched.incomingRequests().single()).payable?.key)
    }

    private fun lightningAttempt() = PaykitMethodAttempt(
        attemptId = "attempt",
        endpoint = PaykitBitcoin.LIGHTNING_BOLT11,
        payload = "lnbcrt1",
        amountValue = "0.00001",
        rail = PaykitMethodAttempt.Rail.LIGHTNING,
        createdAtMs = 1,
        paymentHash = "abcd",
    )

    @Test
    fun `a contact payment that may have gone out is pending, never refused`() = runTest {
        val errors = listOf(
            WalletException.OutcomeUnknown(failure("timeout")),
            WalletException.Storage(StorageException.Unknown()),
        )
        for (error in errors) {
            for (isThrown in listOf(false, true)) {
                whenever(wallet.payWithoutRequest(any(), any(), any())).thenAnswer {
                    stage.began("attempt")
                    if (isThrown) throw error
                    PaymentResult(PaymentDecision.Error(error), emptyList())
                }
                val contactSut = createSut(canPayWithoutRequest = true)

                val result = contactSut.payContact(PAYER, PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING))

                assertEquals(PaykitPayResult.Pending, result, "${error::class.simpleName}, thrown: $isThrown")
            }
        }
    }

    @Test
    fun `a wallet that closes says nothing was sent only while the payment had not begun`() = runTest {
        val closed = WalletException.Closed()
        for (isThrown in listOf(false, true)) {
            for (hasBegun in listOf(false, true)) {
                whenever(wallet.payRequest(any(), any())).thenAnswer {
                    if (hasBegun) stage.began("attempt")
                    if (isThrown) throw closed
                    PaymentResult(PaymentDecision.Error(closed), emptyList())
                }

                val result = runCatching {
                    sut.pay(RequestId(PAYER_BYTES, HASH), PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING))
                }.getOrNull()

                assertEquals(hasBegun, result == PaykitPayResult.Pending, "Thrown: $isThrown, begun: $hasBegun")
            }
        }
    }

    @Test
    fun `a request that went out can be paid again only once Paykit reports its payment failed`() = runTest {
        val open = request(9, OneTimeRequestStatus.OPEN)
        val payment = mock<PaymentEntry> {
            on { attemptId } doReturn "attempt"
            on { payee } doReturn PAYER_BYTES
            on { requestHash } doReturn HASH
        }
        val pending = PaymentDecision.Outcome(PaymentOutcome.Pending("attempt"))
        whenever(wallet.requests()).thenReturn(requestList(open))
        whenever(wallet.payments()).thenReturn(listOf(payment))
        whenever(wallet.payRequest(any(), any())).thenReturn(PaymentResult(pending, emptyList()))
        sut.pay(open.id, PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING))
        assertEquals(PaykitIncomingRequest.Status.BEING_PAID, sut.incomingRequests().single().status)

        sut.handleOutcomes(listOf(PaymentOutcome.Failed("attempt", "no route")), wallet)

        assertEquals(PaykitIncomingRequest.Status.PAYABLE, sut.incomingRequests().single().status)
    }

    @Test
    fun `a request whose payment failed can be paid again though an outcome before it can't be handled`() = runTest {
        val uncertain = PaymentOutcome.Uncertain("another")
        val failed = PaymentOutcome.Failed("attempt", "no route")
        val pending = PaymentDecision.Outcome(PaymentOutcome.Pending("attempt"))
        val open = request(9, OneTimeRequestStatus.OPEN)
        val payment = mock<PaymentEntry> {
            on { attemptId } doReturn "attempt"
            on { payee } doReturn PAYER_BYTES
            on { requestHash } doReturn HASH
        }
        sut = createSut(effects = recordingEffects { outcome, _ -> if (outcome == uncertain) throw AppError("full") })
        whenever(wallet.requests()).thenReturn(requestList(open))
        whenever(wallet.payments()).thenReturn(listOf(payment))
        whenever(wallet.payRequest(any(), any())).thenReturn(PaymentResult(pending, emptyList()))
        sut.pay(open.id, PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING))
        assertEquals(PaykitIncomingRequest.Status.BEING_PAID, sut.incomingRequests().single().status)
        val changes = storeChanges

        assertFailsWith<AppError> { sut.handleOutcomes(listOf(uncertain, failed), wallet) }

        assertEquals(PaykitIncomingRequest.Status.PAYABLE, sut.incomingRequests().single().status)
        assertEquals(changes + 1, storeChanges)
        verify(wallet).acknowledgePaymentOutcome(failed)
        verify(wallet, never()).acknowledgePaymentOutcome(uncertain)
    }

    @Test
    fun `a request of a new store isn't held back by a payment of the one before`() = runTest {
        val open = request(9, OneTimeRequestStatus.OPEN)
        val pending = PaymentDecision.Outcome(PaymentOutcome.Pending("attempt"))
        whenever(wallet.requests()).thenReturn(requestList(open))
        whenever(wallet.payments()).thenReturn(emptyList())
        whenever(wallet.payRequest(any(), any())).thenReturn(PaymentResult(pending, emptyList()))
        sut.pay(open.id, PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING))
        assertEquals(PaykitIncomingRequest.Status.BEING_PAID, sut.incomingRequests().single().status)

        sut.forgetPayments()

        assertEquals(PaykitIncomingRequest.Status.PAYABLE, sut.incomingRequests().single().status)
    }

    @Test
    fun `a failure the feed brings before pay returns leaves the request payable`() = runTest {
        val open = request(9, OneTimeRequestStatus.OPEN)
        val pending = PaymentDecision.Outcome(PaymentOutcome.Pending("attempt"))
        whenever(wallet.requests()).thenReturn(requestList(open))
        whenever(wallet.payments()).thenReturn(emptyList())
        whenever(wallet.payRequest(any(), any())).doSuspendableAnswer {
            sut.handleOutcomes(listOf(PaymentOutcome.Failed("attempt", "no route")), wallet)
            PaymentResult(pending, emptyList())
        }

        sut.pay(open.id, PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING))

        assertEquals(PaykitIncomingRequest.Status.PAYABLE, sut.incomingRequests().single().status)
    }

    @Test
    fun `a received payment that can't be saved is saved by the next check`() = runTest {
        val order = PaykitSentRequest("id", PAYER, 1_000uL, "", 0L, invoice = "lnbcrt1invoice")
        orders.save(listOf(order))
        whenever(wallet.payeeActivity()).thenReturn(activityList())
        whenever(rails.paymentHash("lnbcrt1invoice")).thenReturn("0909")
        whenever(rails.receivedLightning("0909", 1_000_000uL)).thenReturn(5L)
        sut = createSut(orderPayments = PaykitOrderPayments(rails = { rails }, paymentsVersion = { 1L }))
        // A directory in the temporary file's place fails the write of the orders.
        val blocked = File(folder.root, "sent.json.tmp").apply { mkdirs() }

        assertTrue(runSuspendCatching { sut.followOrders(wallet) }.isFailure)
        blocked.delete()
        sut.followOrders(wallet)

        assertEquals(PaykitSentRequest.Status.PAID, orders.load().single().status)
        assertEquals(PaykitMethodAttempt.Rail.LIGHTNING, orders.load().single().paidWith)
    }

    @Test
    fun `a payment that couldn't be saved is looked up until it is, also after a look that found none`() = runTest {
        orders.save(listOf(PaykitSentRequest("id", PAYER, 1_000uL, "", 0L, invoice = "lnbcrt1invoice")))
        whenever(wallet.payeeActivity()).thenReturn(activityList())
        whenever(rails.paymentHash("lnbcrt1invoice")).thenReturn("0909")
        whenever(rails.receivedLightning("0909", 1_000_000uL)).thenReturn(5L, null, 5L)
        sut = createSut(orderPayments = PaykitOrderPayments(rails = { rails }, paymentsVersion = { 1L }))
        val blocked = File(folder.root, "sent.json.tmp").apply { mkdirs() }

        assertTrue(runSuspendCatching { sut.followOrders(wallet) }.isFailure)
        blocked.delete()
        sut.followOrders(wallet)
        assertNull(orders.load().single().paidWith)
        sut.followOrders(wallet)

        assertEquals(PaykitMethodAttempt.Rail.LIGHTNING, orders.load().single().paidWith)
    }

    @Test
    fun `a payment found late replaces none that was recorded while it was looked for`() = runTest {
        val order = PaykitSentRequest("id", PAYER, 1uL, "", 0L, invoice = "lnbc")
        orders.save(listOf(order))
        val paid = order.copy(
            status = PaykitSentRequest.Status.PAID,
            paidWith = PaykitMethodAttempt.Rail.ONCHAIN,
            paidAtMs = 10L,
        )
        whenever(wallet.payeeActivity()).thenReturn(activityList())
        whenever(orderPayments.find(any())).thenAnswer {
            orders.save(listOf(paid))
            mapOf(order.id to PaykitOrderPayment(PaykitMethodAttempt.Rail.LIGHTNING, 7L))
        }

        sut.followOrders(wallet)

        assertEquals(paid, orders.load().single())
    }

    @Test
    fun `a request that went out is sent even when recording it fails`() = runTest {
        whenever(wallet.sendRequest(any(), any())).doSuspendableAnswer {
            // A directory in the temporary file's place fails the next write of the orders.
            File(folder.root, "sent.json.tmp").mkdir()
            SentRequest("msg", MessageDelivery.Accepted(1uL), RequestId(PAYER_BYTES, HASH))
        }

        val sent = sut.sendRequest(PAYER, bitcoin(1uL), "", null, emptyList())

        assertEquals(HASH.toHex(), sent.requestHash)
        assertEquals(PaykitSentRequest.Status.REQUESTED, sent.status)
        assertEquals(sent.id, orders.load().single().id)
    }

    @Test
    fun `each change the user makes asks for a backup of the store`() = runTest {
        sut = createSut(canPayWithoutRequest = true)
        val id = RequestId(PAYER_BYTES, HASH)
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
        val pending = PaymentResult(PaymentDecision.Outcome(PaymentOutcome.Pending("attempt")), emptyList())
        whenever(wallet.payments()).thenReturn(emptyList())
        whenever(wallet.payRequest(any(), any())).thenReturn(pending)
        whenever(wallet.payWithoutRequest(any(), any(), any())).thenReturn(pending)
        whenever(wallet.rejectRequest(any(), anyOrNull())).thenReturn("message")
        whenever(wallet.sendRequest(any(), any())).thenReturn(SentRequest("msg", MessageDelivery.Accepted(1uL), id))
        orders.save(listOf(PaykitSentRequest("id", PAYER, 1uL, "", 0L, requestHash = HASH.toHex())))
        whenever(wallet.payeeActivity()).thenReturn(activityList(payee(PayeeStatus.PROOF_RECEIVED)))
        val changes = mapOf<String, suspend () -> Unit>(
            "a payment made" to { sut.pay(id, plan) },
            "a payment without a request" to { sut.payContact(PAYER, plan) },
            "a payment that ended" to {
                sut.handleOutcomes(listOf(PaymentOutcome.Failed("attempt", "no route")), wallet)
            },
            "a request declined" to { sut.decline(id) },
            "a request sent" to {
                sut.sendRequest(PAYER, bitcoin(1uL), "", null, listOf(ListEndpoint("btc-lightning-bolt11", "lnbc")))
            },
            "a payment credited" to { sut.followOrders(wallet) },
        )
        for ((name, change) in changes) {
            storeChanges = 0
            change()
            assertTrue(storeChanges > 0, name)
        }
    }

    @Test
    fun `a payment that throws asks for a backup of the store too`() = runTest {
        whenever(wallet.payRequest(any(), any())).thenAnswer { throw WalletException.Closed() }

        runCatching { sut.pay(RequestId(PAYER_BYTES, HASH), PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING)) }

        assertTrue(storeChanges > 0)
    }

    @Test
    fun `a read of the feed made for a payment tells the store's backup where it ended`() = runTest {
        val report = receiveReport()
        whenever(wallet.receive()).thenReturn(report)
        val pending = PaymentResult(PaymentDecision.Outcome(PaymentOutcome.Pending("attempt")), emptyList())
        whenever(wallet.payRequest(any(), any())).thenReturn(pending)
        whenever(wallet.payments()).thenReturn(emptyList())

        sut.pay(RequestId(PAYER_BYTES, HASH), PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL))

        assertEquals(listOf(wallet to report), storeReads)
    }

    @Test
    fun `reading what nobody changed asks for no backup of the store`() = runTest {
        whenever(wallet.paymentOutcomes()).thenReturn(emptyList())
        whenever(wallet.payeeActivity()).thenReturn(activityList())

        sut.afterReceive(wallet)
        sut.incomingRequests()
        sut.sentRequests()

        assertEquals(0, storeChanges)
    }

    @Test
    fun `the order is saved before the request goes out and gets its hash after`() = runTest {
        whenever(wallet.sendRequest(any(), any())).doSuspendableAnswer {
            assertEquals(PaykitSentRequest.Status.SENDING, orders.load().single().status)
            SentRequest("msg", MessageDelivery.Accepted(1uL), RequestId(PAYER_BYTES, HASH))
        }

        val sent = sut.sendRequest(
            PAYER,
            bitcoin(1_000uL),
            "coffee",
            null,
            listOf(ListEndpoint(PaykitBitcoin.LIGHTNING_BOLT11, "lnbc"))
        )

        assertEquals(PaykitSentRequest.Status.REQUESTED, sent.status)
        assertEquals(HASH.toHex(), sent.requestHash)
        assertEquals("lnbc", sent.invoice)
        assertEquals(listOf(sent), orders.load())
    }

    @Test
    fun `a request Paykit keeps for later is listed as being sent, and the feed is read at once for it`() = runTest {
        whenever(wallet.sendRequest(any(), any())).thenReturn(
            SentRequest("msg", MessageDelivery.Kept(ByteArray(1)), RequestId(PAYER_BYTES, HASH)),
            SentRequest("next", MessageDelivery.Queued(1uL, null), RequestId(PAYER_BYTES, OTHER_HASH)),
        )

        val kept = sut.sendRequest(PAYER, bitcoin(1uL), "", null, emptyList())

        assertEquals(PaykitSentRequest.Status.SENDING, kept.status)
        assertEquals(listOf(kept), orders.load())
        assertEquals(listOf(true), messagesLeft, "No pass sends it before the feed was read")

        sut.sendRequest(PAYER, bitcoin(1uL), "", null, emptyList())
        assertEquals(listOf(true), messagesLeft, "A queued one goes out with a pass")
    }

    @Test
    fun `a request without an answer is kept once the user waited, also when it began behind another call`() = runTest {
        val answer = CompletableDeferred<SentRequest>()
        val kept = SentRequest("msg", MessageDelivery.Kept(ByteArray(1)), RequestId(PAYER_BYTES, HASH))
        whenever(wallet.sendRequest(any(), any())).doSuspendableAnswer { answer.await() }
        var asked = 0
        // The first ask finds another call under way, which it doesn't end.
        doAnswer { if (++asked == 2) answer.complete(kept) }.whenever(wallet).stopWaitingForFirstTry()
        val sut = createSut(ioDispatcher = StandardTestDispatcher(testScheduler))

        val send = async { sut.sendRequest(PAYER, bitcoin(1uL), "", null, emptyList()) }
        advanceTimeBy(PaykitRequestSender.ANSWER_WAIT)
        assertEquals(0, asked)
        runCurrent()
        assertEquals(1, asked)
        assertFalse(send.isCompleted)

        assertEquals(HASH.toHex(), send.await().requestHash)
        assertEquals(listOf(true), messagesLeft)
        advanceTimeBy(1.minutes)
        assertEquals(2, asked)
    }

    @Test
    fun `a request answered in time, or whose wallet closed, isn't asked to stop waiting`() = runTest {
        val answers = ArrayDeque<() -> SentRequest>(
            listOf(
                { SentRequest("msg", MessageDelivery.Queued(1uL, null), RequestId(PAYER_BYTES, HASH)) },
                { throw WalletException.Closed() },
            ),
        )
        whenever(wallet.sendRequest(any(), any())).doSuspendableAnswer {
            delay(4.seconds)
            answers.removeFirst()()
        }
        val sut = createSut(ioDispatcher = StandardTestDispatcher(testScheduler))

        sut.sendRequest(PAYER, bitcoin(1uL), "", null, emptyList())
        assertFailsWith<WalletException.Closed> { sut.sendRequest(PAYER, bitcoin(1uL), "", null, emptyList()) }
        advanceTimeBy(1.minutes)

        verify(wallet, never()).stopWaitingForFirstTry()
    }

    @Test
    fun `a request counts as sent once its first try ended, and holds up no other send until then`() = runTest {
        val queued = MessageDelivery.Queued(0uL, null)
        val tries = listOf("a", "b").associateWith { CompletableDeferred<MessageDelivery?>() }
        whenever(wallet.sendRequest(any(), any())).thenReturn(
            SentRequest("a", queued, RequestId(PAYER_BYTES, HASH)),
            SentRequest("b", queued, RequestId(PAYER_BYTES, OTHER_HASH)),
        )
        whenever(wallet.messageDelivery(any())).thenReturn(queued)
        whenever(wallet.messageDeliveryAfterTry(any())).doSuspendableAnswer { call ->
            tries.getValue(call.getArgument(0)).await()
        }
        suspend fun answer(msgId: String, delivery: MessageDelivery) {
            whenever(wallet.messageDelivery(msgId)).thenReturn(delivery)
            tries.getValue(msgId).complete(delivery)
        }

        val first = async { sut.sendRequest(PAYER, bitcoin(1uL), "", null, emptyList()) }
        val second = async { sut.sendRequest(PAYER, bitcoin(2uL), "", null, emptyList()) }
        runCurrent()
        verify(wallet, times(2)).sendRequest(any(), any())
        assertEquals(List(2) { PaykitSentRequest.Status.SENDING }, orders.load().map { it.status })
        assertFalse(first.isCompleted || second.isCompleted)

        answer("b", MessageDelivery.Accepted(1uL))
        assertEquals(PaykitSentRequest.Status.REQUESTED, second.await().status)
        assertFalse(first.isCompleted)
        answer("a", queued)
        assertEquals(PaykitSentRequest.Status.SENDING, first.await().status)

        assertEquals(setOf(first.await(), second.await()), orders.load().toSet())
        verify(wallet).messageDeliveryAfterTry("a")
        verify(wallet).messageDeliveryAfterTry("b")
        verify(wallet, times(2)).sendRequest(any(), any())
    }

    @Test
    fun `a request whose first try can't be followed stays as being sent`() = runTest {
        whenever(wallet.sendRequest(any(), any()))
            .thenReturn(SentRequest("msg", MessageDelivery.Queued(0uL, null), RequestId(PAYER_BYTES, HASH)))
        whenever(wallet.messageDeliveryAfterTry("msg")).thenThrow(WalletException.Closed())

        val sent = sut.sendRequest(PAYER, bitcoin(1uL), "", null, emptyList())

        assertEquals(PaykitSentRequest.Status.SENDING, sent.status)
        assertEquals(listOf(sent), orders.load())
        verify(wallet, times(1)).sendRequest(any(), any())
    }

    @Test
    fun `a request that may no longer be kept leaves no order and never reaches Paykit`() = runTest {
        val changes = changesSeen()

        assertFailsWith<CancellationException> {
            sut.sendRequest(PAYER, bitcoin(1uL), "", null, emptyList(), PaykitRequestSend().also { it.leave() })
        }

        assertTrue(orders.load().isEmpty())
        assertTrue(changes.isEmpty())
        verify(wallet, never()).sendRequest(any(), any())
    }

    @Test
    fun `an order that can't be saved is never told as kept, and doesn't reach Paykit`() = runTest {
        assertTrue(File(folder.root, "sent.json.tmp").mkdir())
        val send = PaykitRequestSend()

        assertFailsWith<Exception> { sut.sendRequest(PAYER, bitcoin(1uL), "", null, emptyList(), send) }

        assertFalse(send.kept.isCompleted)
        assertTrue(orders.load().isEmpty())
        verify(wallet, never()).sendRequest(any(), any())
    }

    @Test
    fun `a request is listed as being sent once its order is kept, and goes out once also when the user leaves`() =
        runTest {
            val paykit = CompletableDeferred<Unit>()
            whenever(wallet.sendRequest(any(), any())).doSuspendableAnswer {
                paykit.await()
                SentRequest("msg", MessageDelivery.Accepted(1uL), RequestId(PAYER_BYTES, HASH))
            }
            val online = MutableStateFlow(ConnectivityState.CONNECTED)
            val connectivityRepo = mock<ConnectivityRepo> { on { isOnline } doReturn online }
            val sender = PaykitRequestSender(connectivityRepo, UnconfinedTestDispatcher(testScheduler))
            val changes = changesSeen()
            val ends = mutableListOf<PaykitSentRequest>()

            val send = sender.start(
                send = { sut.sendRequest(PAYER, bitcoin(1uL), "", null, emptyList(), it) },
                onUnanswered = {},
                onEnd = { ends += it.getOrThrow() },
            )
            assertEquals(1, changes.size)
            assertEquals(PaykitSentRequest.Status.SENDING, orders.load().single().status)
            assertFalse(send.leave())
            online.value = ConnectivityState.DISCONNECTED
            paykit.complete(Unit)
            runCurrent()

            verify(wallet, times(1)).sendRequest(any(), any())
            assertEquals(PaykitSentRequest.Status.REQUESTED, orders.load().single().status)
            assertEquals(orders.load(), ends)
        }

    @Test
    fun `a refused request the user took as on its way stays listed as failed, and is never sent again`() = runTest {
        for (code in listOf("not_now", "dispatch_not_admitted")) {
            reset(wallet)
            orders.save(emptyList())
            whenever(wallet.sendRequest(any(), any())).thenAnswer { throw WalletException.NotSent(failure(code)) }

            assertFailsWith<Exception>(code) {
                sut.sendRequest(
                    PAYER,
                    bitcoin(1uL),
                    "",
                    null,
                    emptyList(),
                    object : PaykitSendWatch {
                        override fun mayKeep() = true
                        override fun onKept(order: PaykitSentRequest) = assertEquals(orders.load().single(), order)
                        override fun mayDrop() = false
                    },
                )
            }

            assertEquals(PaykitSentRequest.Status.FAILED, orders.load().single().status, code)
            assertFalse(orders.load().single().isSendUnclear, code)
            verify(wallet, times(1)).sendRequest(any(), any())
        }
    }

    @Test
    fun `a request is listed while the wallet still sends it, which answers nothing else meanwhile`() = runTest {
        val paykit = CompletableDeferred<Unit>()
        whenever(wallet.sendRequest(any(), any())).doSuspendableAnswer {
            paykit.await()
            SentRequest("msg", MessageDelivery.Accepted(1uL), RequestId(PAYER_BYTES, HASH))
        }
        assertTrue(sut.sentRequests().isEmpty())
        verify(wallet).blockedCounterparties()

        val sending = launch { sut.sendRequest(PAYER, bitcoin(1uL), "", null, emptyList()) }
        runCurrent()

        assertEquals(PaykitSentRequest.Status.SENDING, sut.sentRequests().single().status)
        verify(wallet).blockedCounterparties()
        paykit.complete(Unit)
        sending.join()
        assertEquals(PaykitSentRequest.Status.REQUESTED, sut.sentRequests().single().status)
    }

    @Test
    fun `a retry of a request that wasn't sent is one new order with a reference of its own`() = runTest {
        val references = mutableListOf<String?>()
        whenever(wallet.sendRequest(any(), any())).doSuspendableAnswer {
            references += it.getArgument<RequestDraft>(1).paymentReference
            if (references.size == 1) throw WalletException.NotJoined()
            SentRequest("msg", MessageDelivery.Accepted(1uL), RequestId(PAYER_BYTES, HASH))
        }

        assertFailsWith<WalletException.NotJoined> { sut.sendRequest(PAYER, bitcoin(1uL), "", null, emptyList()) }
        assertTrue(orders.load().isEmpty())
        val sent = sut.sendRequest(PAYER, bitcoin(1uL), "", null, emptyList())

        assertEquals(listOf(sent), orders.load())
        assertEquals(2, references.distinct().size)
        assertEquals(PaykitPaymentReference.of("", sent.id), references.last())
    }

    @Test
    fun `a request's address names its payer before it goes out, after a restart and until a wipe`() = runTest {
        fun payers(of: PaykitWalletRequests) = of.receivedPaymentContacts().contactsForAddresses(listOf("bc1"))
        assertTrue(payers(sut).isEmpty())
        whenever(wallet.sendRequest(any(), any())).doSuspendableAnswer {
            assertEquals(setOf(PAYER), payers(sut))
            SentRequest("msg", MessageDelivery.Accepted(1uL), RequestId(PAYER_BYTES, HASH))
        }

        val endpoint = ListEndpoint(PaykitBitcoin.onchainIdentifiers().first(), "bc1")
        sut.sendRequest(PAYER, bitcoin(1uL), "", null, listOf(endpoint))

        assertEquals(setOf(PAYER), payers(createSut(openWallet = { null })))
        assertTrue(sut.hasRequestAddress("bc1"))
        assertFalse(sut.hasRequestAddress("bc2"))

        assertTrue(File(folder.root, "sent.json").delete())
        sut.onReset()
        assertTrue(payers(sut).isEmpty())
    }

    @Test
    fun `a payment to a shop's or a Locks request names its payer until a whole read lists it no more`() = runTest {
        val reader = ByteArray(32) { 6 }
        fun service(payer: ByteArray, address: String, reference: String) =
            payee(PayeeStatus.REQUESTED, label = "service").copy(
                payer = payer,
                requestHash = address.toByteArray(),
                paymentReference = reference,
                destination = RequestDestination.Endpoints(
                    listOf(ListEndpoint(PaykitBitcoin.onchainIdentifiers().first(), address)),
                ),
            )

        fun payers(address: String) = sut.receivedPaymentContacts().contactsForAddresses(listOf(address))
        val changes = changesSeen()
        assertTrue(payers("shop").isEmpty())
        // The feed gives new objects at each read.
        whenever(wallet.payeeActivity()).thenAnswer {
            activityList(
                service(PAYER_BYTES, "shop", "639767d3e38fe93aa1a384814d92aa2d"),
                service(reader, "locks", "locks-639767d3e38fe93aa1a384814d92aa2d"),
            )
        }

        sut.followOrders(wallet)
        sut.followOrders(wallet)

        assertEquals(1, changes.size, "The payments already in the activity list are looked up")
        assertEquals(setOf(PAYER), payers("shop"))
        assertEquals(setOf(PubkyPublicKeyFormat.fromBytes(reader)), payers("locks"))
        assertTrue(sut.hasRequestAddress("locks"))
        assertEquals(setOf("shop", "locks"), sut.serviceRecords().map { it.requestHash?.decodeToString() }.toSet())
        assertEquals(emptyList(), orders.load())

        // While more waits the list can be short.
        whenever(wallet.payeeActivity()).thenReturn(activityList())
        for (part in listOf(receiveReport(more = true), receiveReport(recordsUnlisted = "listing"))) {
            whenever(wallet.receive()).thenReturn(part)
            sut.receive(wallet)
            sut.followOrders(wallet)
            assertEquals(setOf(PAYER), payers("shop"))
            assertEquals(2, sut.serviceRecords().size)
        }
        val end = receiveReport()
        whenever(wallet.receive()).thenReturn(end)
        sut.receive(wallet)
        sut.followOrders(wallet)
        assertTrue(payers("shop").isEmpty())
        assertEquals(emptyList(), sut.serviceRecords())
    }

    @Test
    fun `the requests a connected service sent are gone with the store`() = runTest {
        whenever(wallet.payeeActivity()).thenReturn(activityList(payee(PayeeStatus.REQUESTED, label = "shop")))
        sut.followOrders(wallet)
        assertEquals(1, sut.serviceRecords().size)

        sut.forgetPayments()

        assertEquals(emptyList(), sut.serviceRecords())
    }

    @Test
    fun `a service's request is read with its price in bitcoin`() {
        val rates = RequestConversion.Fixed(listOf(ConversionRate("usdt", "1"), ConversionRate("btc", "0.00001")))
        fun sats(amount: Amount, conversion: RequestConversion? = null) = PaykitSentRequest.ofService(
            payee(PayeeStatus.REQUESTED, label = "shop").copy(
                amount = amount,
                conversion = conversion,
                destination = RequestDestination.Endpoints(emptyList()),
            ),
        )?.sats

        assertEquals(1_500uL, sats(PaykitBitcoin.amount(1_500uL)))
        assertEquals(5_000uL, sats(Amount("usd", "5"), rates))
        assertEquals(0uL, sats(Amount("usdt", "5")), "One paid in USDT alone has no bitcoin price")
    }

    @Test
    fun `an address of a request that never went out names nobody`() = runTest {
        whenever(wallet.sendRequest(any(), any())).thenAnswer {
            assertTrue(sut.hasRequestAddress("bc1"))
            throw WalletException.NotJoined()
        }

        assertFailsWith<WalletException.NotJoined> {
            val endpoint = ListEndpoint(PaykitBitcoin.onchainIdentifiers().first(), "bc1")
            sut.sendRequest(PAYER, bitcoin(1uL), "", null, listOf(endpoint))
        }

        assertFalse(sut.hasRequestAddress("bc1"))
    }

    @Test
    fun `a dollar request carries its rates, and may still be paid a day after it expires`() = runTest {
        var draft: RequestDraft? = null
        whenever(wallet.sendRequest(any(), any())).doSuspendableAnswer {
            draft = it.getArgument<RequestDraft>(1)
            SentRequest("msg", MessageDelivery.Accepted(1uL), RequestId(PAYER_BYTES, HASH))
        }
        val rates = listOf(ConversionRate("btc", "0.00001"), ConversionRate("usdt", "1"))
        val expiresAtMs = 1_800_000_000_000L

        val sent = sut.sendRequest(
            PAYER,
            PaykitRequestPrice(PaykitAmount(PaykitAsset.USD, 2_550uL), rates),
            "coffee",
            expiresAtMs,
            listOf(sut.usdtEndpoint()),
        )

        val sentDraft = checkNotNull(draft)
        assertEquals(Amount("usd", "25.5"), sentDraft.amount)
        assertEquals(RequestConversion.Fixed(rates), sentDraft.conversion)
        assertEquals(expiresAtMs.toULong(), sentDraft.proposalExpiresAtMs)
        assertEquals((expiresAtMs + 24.hours.inWholeMilliseconds).toULong(), sentDraft.paymentDeadlineMs)
        assertEquals(
            RequestDestination.Endpoints(listOf(ListEndpoint(PaykitUsdtProfile.IDENTIFIER, "0xabc"))),
            sentDraft.destination,
        )
        assertEquals(PaykitAmount(PaykitAsset.USD, 2_550uL), sent.amount)
        assertEquals(25_500uL, sent.sats)
    }

    @Test
    fun `a bitcoin request has no payment deadline and no rates`() = runTest {
        var draft: RequestDraft? = null
        whenever(wallet.sendRequest(any(), any())).doSuspendableAnswer {
            draft = it.getArgument<RequestDraft>(1)
            SentRequest("msg", MessageDelivery.Accepted(1uL), RequestId(PAYER_BYTES, HASH))
        }

        sut.sendRequest(PAYER, bitcoin(1_000uL), "coffee", 1_800_000_000_000L, emptyList())

        val sentDraft = checkNotNull(draft)
        assertEquals(PaykitBitcoin.amount(1_000uL), sentDraft.amount)
        assertNull(sentDraft.paymentDeadlineMs)
        assertNull(sentDraft.conversion)
    }

    @Test
    fun `a send whose payment was found meanwhile stays paid`() = runTest {
        whenever(wallet.sendRequest(any(), any())).doSuspendableAnswer {
            orders.save(orders.load().map { it.copy(status = PaykitSentRequest.Status.PAID) })
            SentRequest("msg", MessageDelivery.Accepted(1uL), RequestId(PAYER_BYTES, HASH))
        }

        val sent = sut.sendRequest(PAYER, bitcoin(1_000uL), "coffee", null, emptyList())

        assertEquals(PaykitSentRequest.Status.PAID, sent.status)
        assertEquals(HASH.toHex(), sent.requestHash)
    }

    @Test
    fun `a request with no note carries a generated reference that reads back as no note`() = runTest {
        var reference: String? = null
        whenever(wallet.sendRequest(any(), any())).doSuspendableAnswer {
            reference = it.getArgument<RequestDraft>(1).paymentReference
            SentRequest("msg", MessageDelivery.Accepted(1uL), RequestId(PAYER_BYTES, HASH))
        }

        val sent = sut.sendRequest(PAYER, bitcoin(1_000uL), "", null, emptyList())

        val sentReference = checkNotNull(reference)
        assertTrue(sentReference.length in 1..256)
        assertEquals("", sent.note)
        assertEquals("", PaykitPaymentReference.note(sentReference))
        assertEquals("coffee", PaykitPaymentReference.of("coffee", sent.id))
        assertEquals("coffee", PaykitPaymentReference.note("coffee"))
    }

    @Test
    fun `a typed note that looks like a generated reference still reads back as the note`() = runTest {
        val note = "bitkit-0a1b2c3d"

        val reference = PaykitPaymentReference.of(note, "11111111")

        assertEquals("bitkit-0a1b2c3d ", reference)
        assertEquals("bitkit-0a1b2c3d ", PaykitPaymentReference.note(reference))
        assertEquals("", PaykitPaymentReference.note(note))
    }

    @Test
    fun `a request Paykit didn't send leaves no order`() = runTest {
        val error = WalletException.NotSent(failure("blocked"))
        whenever(wallet.sendRequest(any(), any())).thenThrow(error)

        assertFailsWith<WalletException.NotSent> { sut.sendRequest(PAYER, bitcoin(1uL), "", null, emptyList()) }

        assertTrue(orders.load().isEmpty())
    }

    @Test
    fun `a contact that takes no request from this identity is said so and leaves no order`() = runTest {
        val notAdmitted = WalletException.NotSent(failure("dispatch_not_admitted"))
        whenever(wallet.sendRequest(any(), any())).thenThrow(notAdmitted)
        assertFailsWith<PaykitRequestsError.RecipientUnavailable> {
            sut.sendRequest(PAYER, bitcoin(1uL), "", null, emptyList())
        }
        assertTrue(orders.load().isEmpty())

        reset(wallet)
        val blocked = WalletException.NeedsUser(failure("counterparty_blocked"))
        whenever(wallet.sendRequest(any(), any())).thenThrow(blocked)
        assertFailsWith<PaykitRequestsError.RecipientUnavailable> {
            sut.sendRequest(PAYER, bitcoin(1uL), "", null, emptyList())
        }
        assertTrue(orders.load().isEmpty())
    }

    @Test
    fun `a request Paykit refused leaves no order and reloads the lists`() =
        runTest {
            val errors = listOf(
                WalletException.InvalidInput("amount"),
                WalletException.NotJoined(),
                WalletException.RetryLater(failure("not_now")),
                WalletException.Permanent(failure("divergent")),
            )
            var call = 0
            whenever(wallet.sendRequest(any(), any())).doSuspendableAnswer {
                // Lets the lists take the first of the two news.
                yield()
                throw errors[call++]
            }
            val changes = changesSeen()

            errors.forEach { error ->
                val thrown = assertFailsWith<WalletException> {
                    sut.sendRequest(PAYER, bitcoin(1uL), "", null, emptyList())
                }
                assertEquals(error::class, thrown::class)
                assertTrue(orders.load().isEmpty())
            }
            assertEquals(2 * errors.size, changes.size, "Once when an order is kept, and once when it is dropped")
        }

    @Test
    fun `all who ask after the same news share one read of the lists`() = runTest {
        val requests = requestList(request(1, OneTimeRequestStatus.OPEN))
        val reading = CompletableDeferred<Unit>()
        whenever(wallet.requests()).doSuspendableAnswer {
            reading.await()
            requests
        }
        val screens = List(2) { async { sut.incomingRequests() } }
        runCurrent()
        reading.complete(Unit)
        assertEquals(1, screens.awaitAll().distinct().single().size)
        sut.listedKeys()
        sut.duePayments()
        sut.recurringRequests()
        sut.readLists(wallet)
        verify(wallet, times(1)).requests()
        verify(wallet, times(1)).recurringRequests()

        sut.notifyChanged()
        sut.readLists(wallet)
        sut.receivedRequests()
        verify(wallet, times(2)).requests()

        sut.onRead(wallet, receiveReport())
        sut.receivedRequests()
        sut.recurringRequests()
        verify(wallet, times(3)).requests()
        verify(wallet, times(3)).recurringRequests()

        // What an Allowance must leave to the user, or may pay, can come with a read that is still under way.
        sut.requestsOf(PAYER)
        sut.receivedRequests(isShared = false)
        verify(wallet, times(5)).requests()

        sut.expireReads()
        sut.receivedRequests()
        verify(wallet, times(6)).requests()
    }

    @Test
    fun `the wallet goes through its requests once for both lists, and not again before there is news`() = runTest {
        val lists = RequestLists(
            requestList(request(1, OneTimeRequestStatus.OPEN)),
            recurringRequestList(leftOut = 1uL),
        )
        doReturn(lists).whenever(wallet).requestLists()
        assertEquals(1, withoutPaidWith { sut.incomingRequests() }.size)
        assertEquals(emptyList(), sut.recurringRequests())
        assertNull(sut.listedKeys(), "One of them lacks a record")
        sut.readLists(wallet)
        verify(wallet, times(1)).requestLists()

        sut.notifyChanged()
        awaitAll(async { sut.recurringRequests() }, async { sut.receivedRequests() })
        verify(wallet, times(2)).requestLists()
        verify(wallet, never()).requests()
        verify(wallet, never()).recurringRequests()
    }

    @Test
    fun `a read of both lists that failed leaves nothing for either`() = runTest {
        val lists = RequestLists(requestList(request(1, OneTimeRequestStatus.OPEN)), recurringRequestList())
        var error: WalletException? = WalletException.RetryLater(failure("store_busy"))
        doAnswer { error?.let { throw it } ?: lists }.whenever(wallet).requestLists()
        assertFailsWith<WalletException.RetryLater> { sut.receivedRequests() }
        assertFailsWith<WalletException.RetryLater> { sut.recurringRequests() }
        verify(wallet, times(2)).requestLists()

        error = null
        assertEquals(emptyList(), sut.recurringRequests())
        assertEquals(1, sut.receivedRequests().size)
        verify(wallet, times(3)).requestLists()
    }

    @Test
    fun `lists told to reload go by what was read already, unless the wallet changed since`() = runTest {
        val listed = mutableListOf(request(1, OneTimeRequestStatus.OPEN))
        whenever(wallet.requests()).doSuspendableAnswer { requestList(*listed.toTypedArray()) }
        val told = changesSeen()

        // As a look at what to open and the feed's start do.
        suspend fun look() = withoutPaidWith { sut.recurringForLists().requests + sut.incomingRead().requests }
        assertEquals(1, look().size)
        sut.readLists(wallet)

        sut.reloadNow()
        assertEquals(1, told.size)
        assertEquals(1, look().size)
        sut.readLists(wallet)
        verify(wallet, times(1)).requestLists()
        verify(wallet, times(1)).blockedCounterparties()
        verify(wallet, times(1)).payments()

        listed += request(2, OneTimeRequestStatus.OPEN)
        sut.expireReads()
        sut.reloadNow()
        assertEquals(2, look().size, "What changed between the two looks is seen by the second")

        val part = receiveReport(more = true)
        whenever(wallet.receive()).doSuspendableAnswer {
            listed += request(3, OneTimeRequestStatus.OPEN)
            part
        }
        sut.receive(wallet)
        assertEquals(3, look().size, "What a part of the feed brought is seen, though nothing is told of it yet")

        listed += request(4, OneTimeRequestStatus.OPEN)
        sut.onSynced()
        assertEquals(3, told.size)
        assertEquals(4, look().size, "The first whole read of the feed has all lists read again")
    }

    /** What the lists read of the wallet, in order. */
    private suspend fun listReads(): MutableList<String> {
        val reads = mutableListOf<String>()
        whenever(wallet.requests()).doSuspendableAnswer { requestList().also { reads += "requests" } }
        whenever(wallet.payments()).doSuspendableAnswer { emptyList<PaymentEntry>().also { reads += "payments" } }
        whenever(wallet.recurringRequests()).doSuspendableAnswer {
            recurringRequestList().also { reads += "recurringRequests" }
        }
        return reads
    }

    /** Has the lists read again after news, as each screen that shows them does. */
    private fun TestScope.showNews(sut: PaykitWalletRequests): List<Deferred<Any>> {
        sut.notifyChanged()
        val reads = listOf<suspend () -> Any>(sut::incomingRequests, sut::recurringForLists)
        return reads.map { read -> async { readingForList { read() } } }.also { runCurrent() }
    }

    @Test
    fun `no list is read while a payment by hand waits for its answer, and each once after it`() = runTest {
        val sut = createSut(ioDispatcher = StandardTestDispatcher(testScheduler))
        val reads = listReads()
        val report = receiveReport()
        // News comes before Paykit is told to pay, and after.
        whenever(wallet.receive()).doSuspendableAnswer { report.also { delay(2.seconds) } }
        val answer = CompletableDeferred<Unit>()
        whenever(wallet.payRequest(any(), any())).doSuspendableAnswer {
            answer.await()
            paid
        }
        val payment = async { sut.pay(RequestId(PAYER_BYTES, HASH), byHand) }
        runCurrent()

        val screens = List(3) {
            advanceTimeBy(1.seconds)
            showNews(sut)
        }.flatten()
        sut.readLists(wallet)
        val reminders = async { readingForReminders { sut.recurringRequests() } }
        runCurrent()
        verify(wallet).payRequest(any(), any())
        assertEquals(emptyList(), reads)
        assertTrue(screens.all { it.isActive } && reminders.isActive)

        answer.complete(Unit)
        payment.await()
        reads.clear()
        screens.awaitAll()
        reminders.await()
        assertEquals(listOf("payments", "recurringRequests", "requests"), reads.sorted())
    }

    @Test
    fun `no list is read while an allowance is about to pay, except one never read, and each once after it`() =
        runTest {
            val sut = createSut(ioDispatcher = StandardTestDispatcher(testScheduler))
            val reads = listReads()
            val lists = listOf("requests", "recurringRequests", "payments")
            assertFalse(sut.hasReadLists)
            sut.expectAutomaticPayment()
            sut.readLists(wallet)
            assertEquals(lists, reads)
            assertTrue(sut.hasReadLists)

            reads.clear()
            val screens = showNews(sut)
            sut.readLists(wallet)
            val reminders = async { readingForReminders { sut.recurringRequests() } }
            runCurrent()
            assertEquals(emptyList(), reads)
            assertTrue(screens.all { it.isActive } && reminders.isActive)
            // What decides something waits for nothing.
            sut.receivedRequests()
            assertEquals(listOf("requests", "recurringRequests"), reads)

            sut.endAutomaticPayment()
            screens.awaitAll()
            reminders.await()
            assertEquals(lists.sorted(), reads.sorted())

            // Another store's lists were never read either.
            sut.onStoreReplaced()
            assertFalse(sut.hasReadLists)
            sut.notifyChanged()
            reads.clear()
            sut.expectAutomaticPayment()
            sut.readLists(wallet)
            assertEquals(lists, reads)
        }

    @Test
    fun `a list being read as the user pays by hand is read to its end, and the next one only after the answer`() =
        runTest {
            val sut = createSut(ioDispatcher = StandardTestDispatcher(testScheduler))
            val reads = listReads()
            val requests = CompletableDeferred<OneTimeRequestList>()
            whenever(wallet.requests()).doSuspendableAnswer {
                reads += "requests"
                requests.await()
            }
            reads.clear()
            val answer = CompletableDeferred<Unit>()
            whenever(wallet.payRequest(any(), any())).doSuspendableAnswer {
                answer.await()
                paid
            }
            val feed = launch { sut.readLists(wallet) }
            runCurrent()
            val payment = async { sut.pay(RequestId(PAYER_BYTES, HASH), byHand) }
            runCurrent()

            requests.complete(requestList())
            runCurrent()
            assertTrue(feed.isCompleted, "The feed goes on")
            assertEquals(listOf("requests", "recurringRequests"), reads)
            val screen = async { readingForList { sut.incomingRequests() } }
            runCurrent()
            assertTrue(screen.isActive)
            assertEquals(listOf("requests", "recurringRequests"), reads)

            answer.complete(Unit)
            payment.await()
            screen.await()
            assertTrue("payments" in reads)
        }

    @Test
    fun `the lists are read within a second once nobody waits for a payment any more`() = runTest {
        val sut = createSut(ioDispatcher = StandardTestDispatcher(testScheduler))
        val reads = listReads()
        val answers = Channel<Unit>(Channel.UNLIMITED)
        whenever(wallet.payRequest(any(), any())).doSuspendableAnswer {
            answers.receive()
            paid
        }
        var isShown = true
        val left = async { sut.pay(RequestId(PAYER_BYTES, HASH), byHand, reviewed) { isShown } }
        runCurrent()
        val screens = showNews(sut)

        isShown = false
        advanceTimeBy(1.seconds)
        runCurrent()
        assertTrue(screens.all { it.isCompleted })
        assertTrue(left.isActive)

        // The next payment counts by itself, also once the one that went on alone has its answer.
        val next = async { sut.pay(RequestId(PAYER_BYTES, ByteArray(32) { 9 }), byHand) }
        runCurrent()
        answers.send(Unit)
        left.await()
        reads.clear()
        val later = showNews(sut)
        assertEquals(emptyList(), reads)

        answers.send(Unit)
        next.await()
        later.awaitAll()
    }

    @Test
    fun `however a payment by hand ends, the lists are read after it and wait for the next one`() = runTest {
        val sut = createSut(ioDispatcher = StandardTestDispatcher(testScheduler))
        val reads = listReads()
        var pay: suspend () -> PaymentResult = { paid }
        whenever(wallet.payRequest(any(), any())).doSuspendableAnswer { pay() }
        val ends = mapOf<String, Pair<PaykitPaymentPlan, suspend () -> PaymentResult>>(
            "answered" to (byHand to { paid }),
            "threw" to (byHand to { throw WalletException.Closed() }),
            "threw before Paykit was told to pay" to (byHand.copy(sendMax = true) to { error("Paid") }),
            "was given up" to (byHand to { awaitCancellation() }),
        )
        for ((name, end) in ends) {
            val (plan, answer) = end
            pay = answer
            val payment = async { runCatching { sut.pay(RequestId(PAYER_BYTES, HASH), plan) } }
            runCurrent()
            assertEquals(name == "was given up", payment.isActive, name)
            payment.cancelAndJoin()
            reads.clear()
            val screens = showNews(sut)
            assertTrue(screens.all { it.isCompleted }, name)
            assertTrue(reads.isNotEmpty(), name)

            val nextAnswer = CompletableDeferred<Unit>()
            pay = {
                nextAnswer.await()
                paid
            }
            val next = launch { sut.pay(RequestId(PAYER_BYTES, ByteArray(32) { 9 }), byHand) }
            runCurrent()
            reads.clear()
            val waiting = showNews(sut)
            assertEquals(emptyList(), reads, name)
            next.cancelAndJoin()
            waiting.awaitAll()
            // It goes on alone, and the one after it waits for its answer.
            nextAnswer.complete(Unit)
            runCurrent()
        }
    }

    /** Has a request open to pay for as long as the returned screen says so, with the app on screen as [onScreen]. */
    private fun TestScope.openToPay(
        sut: PaykitWalletRequests,
        onScreen: Flow<Boolean> = flowOf(true),
    ): MutableStateFlow<Boolean> {
        val isShown = MutableStateFlow(true)
        backgroundScope.launch { sut.whileOpen(isShown, onScreen) { isShown.value } }
        runCurrent()
        return isShown
    }

    @Test
    fun `while a request is open to pay no list is read, and each once after it is closed`() = runTest {
        val sut = createSut(ioDispatcher = StandardTestDispatcher(testScheduler))
        val reads = listReads()
        val isShown = openToPay(sut)

        val screens = showNews(sut)
        sut.readLists(wallet)
        assertEquals(emptyList(), reads)
        assertTrue(screens.all { it.isActive })

        isShown.value = false
        runCurrent()
        screens.awaitAll()
        sut.readLists(wallet)
        assertEquals(listOf("payments", "recurringRequests", "requests"), reads.sorted())
    }

    @Test
    fun `a review open during news reads no payments`() = runTest {
        val sut = createSut(ioDispatcher = StandardTestDispatcher(testScheduler))
        // Built first, as it stubs mocks of its own.
        val listed = requestList(request(1, OneTimeRequestStatus.OPEN))
        whenever(wallet.requests()).thenReturn(listed)
        val arrived = withoutPaidWith { sut.incomingRequests() }.single()
        openToPay(sut)

        sut.notifyChanged()
        sut.readLists(wallet)
        assertEquals(arrived.key, sut.current(arrived)?.key)
        assertNotNull(sut.listedKeys())
        assertEquals(1, withoutPaidWith { sut.duePayments() + sut.incomingRequests() }.size)

        verify(wallet, never()).payments()
    }

    @Test
    fun `the lists are read with the payments last, so one that opens meanwhile comes before them`() = runTest {
        val sut = createSut(ioDispatcher = StandardTestDispatcher(testScheduler))
        val reads = listReads()
        sut.readLists(wallet)
        assertEquals(listOf("requests", "recurringRequests", "payments"), reads)

        val recurring = CompletableDeferred<Unit>()
        whenever(wallet.recurringRequests()).doSuspendableAnswer {
            reads += "recurringRequests"
            recurring.await()
            recurringRequestList()
        }
        reads.clear()
        sut.notifyChanged()
        val feed = launch { sut.readLists(wallet) }
        runCurrent()
        openToPay(sut)
        recurring.complete(Unit)
        runCurrent()

        assertTrue(feed.isCompleted, "The feed goes on")
        assertEquals(listOf("requests", "recurringRequests"), reads)
    }

    @Test
    fun `a request open to pay keeps the next one from opening, not a decision`() = runTest {
        val sut = createSut(ioDispatcher = StandardTestDispatcher(testScheduler))
        openToPay(sut)

        val nextToOpen = async { sut.awaitNothingToPay() }
        val screen = async { readingForList { sut.receivedRequests() } }
        runCurrent()

        assertTrue(nextToOpen.isActive)
        assertTrue(screen.isActive)
        assertEquals(0, sut.receivedRequests().size)
        nextToOpen.cancel()
        screen.cancel()
    }

    @Test
    fun `the lists wait until no request is open any more, which is also looked at each second`() = runTest {
        val sut = createSut(ioDispatcher = StandardTestDispatcher(testScheduler))
        val reads = listReads()
        var isToCome = true
        val first = backgroundScope.launch { sut.whileOpen(MutableStateFlow(Unit), flowOf(true)) { isToCome } }
        val second = openToPay(sut)
        val screens = showNews(sut)

        second.value = false
        runCurrent()
        assertEquals(emptyList(), reads)

        // A sheet that didn't come up after all changes nothing that Send shows.
        isToCome = false
        advanceTimeBy(1.seconds)
        runCurrent()
        assertTrue(first.isCompleted)
        assertTrue(screens.all { it.isCompleted })
    }

    @Test
    fun `the lists are read while the app is left, and wait again once it returns to the open request`() = runTest {
        val sut = createSut(ioDispatcher = StandardTestDispatcher(testScheduler))
        val reads = listReads()
        val isOnScreen = MutableStateFlow(true)
        val isShown = openToPay(sut, isOnScreen)

        isOnScreen.value = false
        val left = showNews(sut)
        assertTrue(left.all { it.isCompleted })

        isOnScreen.value = true
        runCurrent()
        reads.clear()
        val back = showNews(sut)
        sut.readLists(wallet)
        assertEquals(emptyList(), reads)

        isShown.value = false
        runCurrent()
        assertTrue(back.all { it.isCompleted })
        assertTrue("requests" in reads)
    }

    @Test
    fun `a read of the lists goes on for the others when who began it stops waiting`() = runTest {
        val reading = CompletableDeferred<Unit>()
        whenever(wallet.requests()).doSuspendableAnswer {
            reading.await()
            requestList(request(1, OneTimeRequestStatus.OPEN))
        }
        // As a sending pass does, which lets the lists be read first, but not for long.
        val pass = launch { sut.readLists(wallet) }
        runCurrent()
        val badge = async { sut.incomingRequests() }
        runCurrent()

        pass.cancelAndJoin()
        runCurrent()
        reading.complete(Unit)

        assertEquals(1, badge.await().size)
        verify(wallet, times(1)).requests()
    }

    @Test
    fun `a list that couldn't be read is read again by the next who asks`() = runTest {
        whenever(wallet.requests()).thenAnswer { throw WalletException.RetryLater(failure("records_not_listed")) }
        assertFailsWith<WalletException.RetryLater> { sut.receivedRequests() }

        val requests = requestList(request(1, OneTimeRequestStatus.OPEN))
        doReturn(requests).whenever(wallet).requests()
        assertEquals(1, sut.receivedRequests().size)
    }

    @Test
    fun `a receive reloads the lists only when it brought events`() = runTest {
        val changes = changesSeen()

        sut.showRead(wallet, hasEvents = false)
        assertTrue(changes.isEmpty())

        sut.showRead(wallet, hasEvents = true)
        assertEquals(1, changes.size)
    }

    @Test
    fun `a request leaves the list once its payee is blocked, also when that read brings no event`() = runTest {
        val expired = request(1, OneTimeRequestStatus.EXPIRED)
        whenever(wallet.requests()).thenReturn(requestList(expired))
        var listed = emptyList<PaykitIncomingRequest>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            sut.changes.collect { listed = sut.incomingRequests() }
        }

        // Another app's block arrives as an event before Paykit's own list has it.
        sut.showRead(wallet, hasEvents = true)
        assertEquals(listOf(expired.id), listed.map { it.id })

        whenever(wallet.blockedCounterparties()).thenReturn(listOf(PAYER_BYTES))
        sut.showRead(wallet, hasEvents = false)

        assertTrue(listed.isEmpty())
    }

    @Test
    fun `following orders that nothing changed writes nothing`() = runTest {
        whenever(wallet.payeeActivity()).thenReturn(activityList())

        sut.followOrders(wallet)

        assertFalse(File(folder.root, "sent.json").exists())
    }

    @Test
    fun `a request Paykit still holds queued is not shown as waiting for payment`() = runTest {
        val queued = MessageDelivery.Queued(1uL, null)
        whenever(wallet.payeeActivity()).thenReturn(activityList(payee(PayeeStatus.REQUESTED)))
        whenever(wallet.sendRequest(any(), any())).doSuspendableAnswer {
            // The feed reads this wallet's own record before the send returns.
            sut.followOrders(wallet)
            SentRequest("msg", queued, RequestId(PAYER_BYTES, HASH))
        }

        val sending = sut.sendRequest(PAYER, bitcoin(1uL), "", null, emptyList())
        assertEquals(PaykitSentRequest.Status.SENDING, sending.status)

        whenever(wallet.messageDelivery("msg")).thenReturn(queued)
        sut.followOrders(wallet)
        assertEquals(PaykitSentRequest.Status.SENDING, orders.load().single().status)

        whenever(wallet.messageDelivery("msg")).thenThrow(WalletException.Closed())
        sut.followOrders(wallet)
        assertEquals(PaykitSentRequest.Status.SENDING, orders.load().single().status)

        reset(wallet)
        whenever(wallet.payeeActivity()).thenReturn(activityList(payee(PayeeStatus.REQUESTED)))
        whenever(wallet.messageDelivery("msg")).thenReturn(MessageDelivery.Accepted(2uL))
        sut.followOrders(wallet)
        assertEquals(PaykitSentRequest.Status.REQUESTED, orders.load().single().status)
        verify(wallet).messageDelivery("msg")

        sut.followOrders(wallet)
        verify(wallet).messageDelivery("msg")
    }

    @Test
    fun `a request a later try delivers counts as sent without a read of the feed, and the caller tells the lists`() =
        runTest {
            val answered = PaykitSentRequest("answered", PAYER, 1uL, "", 0L, status = PaykitSentRequest.Status.ACCEPTED)
            orders.save(listOf(PaykitSentRequest("id", PAYER, 1uL, "", 0L, msgId = "msg"), answered))
            var told = 0
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sut.changes.collect { told++ } }
            val failed = MessageDelivery.Failed("unknown", 1uL)

            whenever(wallet.messageDelivery("msg")).thenThrow(WalletException.Closed())
            sut.followDeliveries(wallet)
            assertEquals(PaykitSentRequest.Status.SENDING, orders.load().first().status)

            val ends = listOf(
                MessageDelivery.Queued(1uL, null) to PaykitSentRequest.Status.SENDING,
                MessageDelivery.Accepted(2uL) to PaykitSentRequest.Status.REQUESTED,
                failed to PaykitSentRequest.Status.FAILED,
            )
            for ((delivery, status) in ends) {
                orders.save(listOf(PaykitSentRequest("id", PAYER, 1uL, "", 0L, msgId = "msg"), answered))
                reset(wallet)
                whenever(wallet.messageDelivery("msg")).thenReturn(delivery)

                assertEquals(status != PaykitSentRequest.Status.SENDING, sut.followDeliveries(wallet), "$delivery")

                assertEquals(listOf(status, answered.status), orders.load().map { it.status }, "$delivery")
                verify(wallet, never()).receive()
                verify(wallet, never()).payeeActivity()
            }
            assertEquals(0, told)
        }

    @Test
    fun `a request that a wallet opened for a withdrawal alone delivers counts as sent`() = runTest {
        val sut = createSut(openWallet = { null }, isOpen = { it === wallet })
        orders.save(listOf(PaykitSentRequest("id", PAYER, 1uL, "", 0L, msgId = "msg")))
        whenever(wallet.messageDelivery("msg")).thenReturn(MessageDelivery.Accepted(2uL))

        sut.followDeliveries(wallet)

        assertEquals(PaykitSentRequest.Status.REQUESTED, orders.load().single().status)
    }

    @Test
    fun `a receipt a later try delivers shows as sent without a read of the feed`() = runTest {
        receipts.add("receipt", listOf("txid"))
        whenever(wallet.messageDelivery("receipt")).thenReturn(MessageDelivery.Queued(1uL, null))
        sut.followDeliveries(wallet)
        assertEquals(mapOf("txid" to PaykitReceiptStatus.SENDING), receipts.statuses.first())

        whenever(wallet.messageDelivery("receipt")).thenReturn(MessageDelivery.Accepted(2uL))
        sut.followDeliveries(wallet)

        assertEquals(mapOf("txid" to PaykitReceiptStatus.SENT), receipts.statuses.first())
        verify(wallet, never()).receive()
        verify(wallet, never()).payeeActivity()
    }

    @Test
    fun `a request that couldn't be delivered stays failed until the payer answers it`() = runTest {
        whenever(wallet.payeeActivity()).thenReturn(activityList(payee(PayeeStatus.REQUESTED)))
        whenever(wallet.sendRequest(any(), any())).thenReturn(
            SentRequest("msg", MessageDelivery.Failed("unknown", 1uL), RequestId(PAYER_BYTES, HASH)),
        )

        val failed = sut.sendRequest(PAYER, bitcoin(1uL), "", null, emptyList())
        assertEquals(PaykitSentRequest.Status.FAILED, failed.status)
        sut.followOrders(wallet)
        assertEquals(PaykitSentRequest.Status.FAILED, orders.load().single().status)

        whenever(wallet.payeeActivity()).thenReturn(activityList(payee(PayeeStatus.ACCEPTED)))
        sut.followOrders(wallet)
        assertEquals(PaykitSentRequest.Status.ACCEPTED, orders.load().single().status)
    }

    @Test
    fun `a proof that arrived is credited and the order follows its record`() = runTest {
        orders.save(listOf(PaykitSentRequest("id", PAYER, 1uL, "", 0L, requestHash = HASH.toHex())))
        val proofReceived = payee(PayeeStatus.PROOF_RECEIVED)
        whenever(wallet.payeeActivity())
            .thenReturn(activityList(proofReceived), activityList(payee(PayeeStatus.RECEIPTED)))

        sut.followOrders(wallet)

        verify(wallet, atLeastOnce()).confirmPayment(RECORD, null)
        val order = orders.load().single()
        assertEquals(PaykitSentRequest.Status.PAID, order.status)
        assertEquals(RECORD.toHex(), order.record)
    }

    @Test
    fun `the receipt Paykit sends is kept for the payment it credited alone, and followed`() = runTest {
        val order = PaykitSentRequest("id", PAYER, 1uL, "", 0L, address = "bcrt1q", requestHash = HASH.toHex())
        orders.save(listOf(order))
        whenever(wallet.paymentOutcomes()).thenReturn(emptyList())
        whenever(wallet.payeeActivity()).thenReturn(
            activityList(payee(PayeeStatus.PROOF_RECEIVED, attemptId = "a1")),
            activityList(payee(PayeeStatus.RECEIPTED, attemptId = "a1")),
        )
        whenever(wallet.confirmPayment(RECORD, null)).thenAnswer {
            sut.onPaymentVerified("a1", listOf("txid"))
            "receipt"
        }
        whenever(wallet.messageDelivery("receipt")).thenReturn(MessageDelivery.Accepted(1uL))

        sut.afterReceive(wallet)

        assertEquals(mapOf("txid" to PaykitReceiptStatus.SENT), receipts.statuses.first())
    }

    @Test
    fun `a receipt that couldn't be written is kept on a later pass`() = runTest {
        orders.save(listOf(PaykitSentRequest("id", PAYER, 1uL, "", 0L, requestHash = HASH.toHex())))
        whenever(wallet.paymentOutcomes()).thenReturn(emptyList())
        whenever(wallet.payeeActivity()).thenReturn(
            activityList(payee(PayeeStatus.PROOF_RECEIVED, attemptId = "a1")),
            activityList(payee(PayeeStatus.RECEIPTED, attemptId = "a1")),
        )
        whenever(wallet.confirmPayment(RECORD, null)).thenAnswer {
            sut.onPaymentVerified("a1", listOf("txid"))
            "receipt"
        }
        whenever(wallet.messageDelivery("receipt")).thenReturn(MessageDelivery.Accepted(1uL))
        // Nothing can be written to a directory.
        val blocked = File(folder.root, "receipts.json.tmp").apply { mkdirs() }

        sut.afterReceive(wallet)
        assertEquals(PaykitSentRequest.Status.PAID, orders.load().single().status)
        assertEquals(emptyMap(), receipts.statuses.first())

        blocked.delete()
        sut.afterReceive(wallet)
        assertEquals(mapOf("txid" to PaykitReceiptStatus.SENT), receipts.statuses.first())

        clearInvocations(wallet)
        sut.afterReceive(wallet)
        // One once kept isn't asked for again.
        verify(wallet, never()).confirmPayment(any(), anyOrNull())
    }

    // As a wallet backup brings it back after Paykit credited its payment: without the message of its receipt.
    private suspend fun restoreReceiptedRequest(sut: PaykitWalletRequests) {
        val order = PaykitSentRequest("id", PAYER, 1uL, "", 0L, requestHash = HASH.toHex())
        whenever(wallet.paymentOutcomes()).thenReturn(emptyList())
        whenever(wallet.payeeActivity()).thenReturn(activityList(payee(PayeeStatus.RECEIPTED, attemptId = "a1")))
        sut.restore(listOfNotNull(PaykitBackedUpRequest.of(order)?.toOrder(order.id)), wallet)
        receipts.restore(listOf("txid"))
    }

    private suspend fun nameReceipt(sut: PaykitWalletRequests) =
        whenever(wallet.confirmPayment(RECORD, null)).thenAnswer {
            sut.onPaymentVerified("a1", listOf("txid"))
            "receipt"
        }

    @Test
    fun `a restored request gets its receipt from Paykit once`() = runTest {
        restoreReceiptedRequest(sut)
        nameReceipt(sut)

        repeat(3) { sut.afterReceive(wallet) }

        verify(wallet, times(1)).confirmPayment(RECORD, null)
        val order = orders.load().single()
        assertEquals(PaykitSentRequest.Status.PAID, order.status)
        assertEquals("receipt", order.receiptMsgId)
        // Paykit no longer knows how a receipt from before the restore was delivered, so the backup's word stands.
        assertEquals(mapOf("txid" to PaykitReceiptStatus.SENT), receipts.statuses.first())
    }

    @Test
    fun `a restored request gets its receipt once the wallet has its payments again`() = runTest {
        val clock = mock<Clock>()
        whenever(clock.now()).thenReturn(Instant.fromEpochMilliseconds(0))
        val sut = createSut(clock = clock)
        restoreReceiptedRequest(sut)
        sut.afterReceive(wallet)
        assertNull(orders.load().single().receiptMsgId, "A wallet that hasn't synced confirms no payment")

        whenever(clock.now()).thenReturn(Instant.fromEpochMilliseconds(5.minutes.inWholeMilliseconds))
        nameReceipt(sut)
        sut.afterReceive(wallet)

        assertEquals("receipt", orders.load().single().receiptMsgId)
    }

    @Test
    fun `a receipt is asked for anew once the store was replaced`() = runTest {
        val clock = mock<Clock>()
        whenever(clock.now()).thenReturn(Instant.fromEpochMilliseconds(0))
        val sut = createSut(clock = clock)
        restoreReceiptedRequest(sut)
        sut.afterReceive(wallet)
        whenever(clock.now()).thenReturn(Instant.fromEpochMilliseconds(60.minutes.inWholeMilliseconds))

        sut.forgetPayments()
        nameReceipt(sut)
        sut.afterReceive(wallet)

        assertEquals("receipt", orders.load().single().receiptMsgId)
    }

    @Test
    fun `a receipt whose payment is never confirmed isn't asked for without end`() = runTest {
        val clock = mock<Clock>()
        val sut = createSut(clock = clock)
        whenever(clock.now()).thenReturn(Instant.fromEpochMilliseconds(0))
        restoreReceiptedRequest(sut)
        repeat(60) {
            whenever(clock.now()).thenReturn(Instant.fromEpochMilliseconds(it.minutes.inWholeMilliseconds))
            sut.afterReceive(wallet)
        }

        assertEquals(PaykitSentRequest.Status.PAID, orders.load().single().status)
        verify(wallet, times(10)).confirmPayment(RECORD, null)
    }

    @Test
    fun `a proof for a request that reads cancelled is credited, gets its receipt and shows paid`() = runTest {
        orders.save(listOf(PaykitSentRequest("id", PAYER, 1uL, "", 0L, requestHash = HASH.toHex())))
        whenever(wallet.paymentOutcomes()).thenReturn(emptyList())
        whenever(wallet.payeeActivity()).thenReturn(
            activityList(payee(PayeeStatus.CANCELLED)),
            activityList(payee(PayeeStatus.PROOF_RECEIVED, attemptId = "a1")),
            activityList(payee(PayeeStatus.RECEIPTED, attemptId = "a1")),
        )
        whenever(wallet.confirmPayment(RECORD, null)).thenAnswer {
            sut.onPaymentVerified("a1", listOf("hash"))
            "receipt"
        }
        whenever(wallet.messageDelivery("receipt")).thenReturn(MessageDelivery.Accepted(1uL))

        sut.afterReceive(wallet)
        assertEquals(PaykitSentRequest.Status.CANCELLED, orders.load().single().status)
        sut.afterReceive(wallet)

        verify(wallet).confirmPayment(RECORD, null)
        assertEquals(PaykitSentRequest.Status.PAID, orders.load().single().status)
        assertEquals(mapOf("hash" to PaykitReceiptStatus.SENT), receipts.statuses.first())
    }

    @Test
    fun `a usdt transfer that Paykit didn't credit stays with the first request whose proof names it`() = runTest {
        val sent = PaykitSentRequest("id", PAYER, 0uL, "", 0L, requestHash = HASH.toHex(), usdtUnits = 5uL)
        orders.save(listOf(sent, sent.copy(id = "other", requestHash = OTHER_HASH.toHex())))
        val received = PaykitUsdtReceived("0xab:1", units = 4uL, receivedAtMs = 9L)
        whenever(wallet.payeeActivity()).thenReturn(
            activityList(
                payee(PayeeStatus.PROOF_RECEIVED, attemptId = "a1"),
                payee(PayeeStatus.PROOF_RECEIVED, attemptId = "a2").copy(record = OTHER_HASH, requestHash = OTHER_HASH),
            ),
        )
        whenever(wallet.confirmPayment(RECORD, null)).thenAnswer {
            sut.onUsdtReceived("a1", received)
            null
        }
        whenever(wallet.confirmPayment(OTHER_HASH, null)).thenAnswer {
            sut.onUsdtReceived("a2", received)
            null
        }

        sut.followOrders(wallet)

        assertEquals(listOf(received, null), orders.load().map { it.usdtReceived })
        assertEquals(PaykitSentRequest.Status.PROOF_RECEIVED, orders.load().first().status)
        assertEquals(PaykitSentRequest.UsdtResult.UNDERPAID, orders.load().first().usdtResult)
    }

    @Test
    fun `the request Paykit credits a usdt transfer to takes it from the one whose proof named it first`() = runTest {
        val received = PaykitUsdtReceived("0xab:1", units = 5uL, receivedAtMs = 9L)
        val first = PaykitSentRequest(
            id = "id",
            payer = PAYER,
            sats = 0uL,
            note = "",
            createdAtMs = 0L,
            requestHash = HASH.toHex(),
            usdtUnits = 10uL,
            usdtReceived = received,
        )
        val second = first.copy(id = "other", requestHash = OTHER_HASH.toHex(), usdtUnits = 5uL, usdtReceived = null)
        orders.save(listOf(first, second))
        fun other(status: PayeeStatus) =
            payee(status, attemptId = "a2").copy(record = OTHER_HASH, requestHash = OTHER_HASH)
        whenever(wallet.payeeActivity())
            .thenReturn(activityList(other(PayeeStatus.PROOF_RECEIVED)), activityList(other(PayeeStatus.RECEIPTED)))
        whenever(wallet.confirmPayment(OTHER_HASH, null)).thenAnswer {
            sut.onUsdtReceived("a2", received)
            sut.onPaymentVerified("a2", listOf(received.transfer), received)
            "receipt"
        }

        sut.followOrders(wallet)

        assertEquals(listOf(null, received), orders.load().map { it.usdtReceived })
        assertEquals(listOf(null, "receipt"), orders.load().map { it.receiptMsgId })
        assertEquals(listOf(null, PaykitSentRequest.UsdtResult.VERIFIED), orders.load().map { it.usdtResult })
    }

    // A request that was refused a transfer and paid in bitcoin can still hold it, with a receipt that names no payment
    // of it.
    @Test
    fun `the request whose receipt names a usdt transfer takes it from one that doesn't`() = runTest {
        val credited = PaykitUsdtReceived("0xab:1", units = 5uL, receivedAtMs = 9L)
        val refused = PaykitSentRequest(
            id = "refused",
            payer = PAYER,
            sats = 1uL,
            note = "",
            createdAtMs = 0L,
            requestHash = OTHER_HASH.toHex(),
            status = PaykitSentRequest.Status.PAID,
            usdtUnits = 10uL,
            usdtReceived = credited,
            receiptMsgId = "bitcoin",
        )
        val restored = refused.copy(
            id = "id",
            sats = 0uL,
            requestHash = HASH.toHex(),
            usdtUnits = 5uL,
            receiptMsgId = "receipt",
        )
        receipts.add("bitcoin", listOf("txid"))
        receipts.add("receipt", listOf(credited.transfer))
        whenever(wallet.payeeActivity())
            .thenReturn(activityList(payee(PayeeStatus.PROOF_RECEIVED, attemptId = "a1")))
        whenever(wallet.confirmPayment(RECORD, null)).thenAnswer {
            sut.onUsdtReceived("a1", credited)
            null
        }

        // The transfer comes with the backup, or only with the check of a proof that fails.
        for (isRestored in listOf(true, false)) {
            if (isRestored) {
                orders.save(listOf(refused))
                sut.restore(listOf(restored), wallet)
            } else {
                orders.save(listOf(refused, restored.copy(usdtReceived = null)))
                sut.followOrders(wallet)
            }

            assertEquals(listOf(null, credited), orders.load().map { it.usdtReceived }, "restored: $isRestored")
        }
    }

    @Test
    fun `a restored receipt brings its usdt transfer to a request that has it without one`() = runTest {
        val credited = PaykitUsdtReceived("0xab:1", units = 5uL, receivedAtMs = 9L)
        val here = PaykitSentRequest(
            id = "id",
            payer = PAYER,
            sats = 0uL,
            note = "",
            createdAtMs = 0L,
            requestHash = HASH.toHex(),
            status = PaykitSentRequest.Status.PAID,
            usdtUnits = 5uL,
            usdtReceived = credited,
        )
        orders.save(listOf(here))
        receipts.add("receipt", listOf(credited.transfer))

        // A backup's transfer that its receipt doesn't name is left out as it is read.
        sut.restore(listOf(here.copy(usdtReceived = null, receiptMsgId = "receipt")), wallet)

        assertEquals(listOf(credited), orders.load().map { it.usdtReceived })
    }

    // Neither copy of the request whose receipt names the transfer has it: only the one that holds it does.
    @Test
    fun `a restored receipt takes its usdt transfer from the request that holds it`() = runTest {
        val credited = PaykitUsdtReceived("0xab:1", units = 5uL, receivedAtMs = 9L)
        val holder = PaykitSentRequest(
            id = "holder",
            payer = PAYER,
            sats = 0uL,
            note = "",
            createdAtMs = 0L,
            requestHash = OTHER_HASH.toHex(),
            usdtUnits = 10uL,
            usdtReceived = credited,
        )
        orders.save(listOf(holder))
        receipts.add("receipt", listOf(credited.transfer))
        val restored = holder.copy(id = "id", requestHash = HASH.toHex(), usdtReceived = null, receiptMsgId = "receipt")

        sut.restore(listOf(restored), wallet)

        assertEquals(listOf(null, credited), orders.load().map { it.usdtReceived })
    }

    @Test
    fun `a restore ends the same whichever request of the backup comes first`() = runTest {
        val credited = PaykitUsdtReceived("0xab:1", units = 5uL, receivedAtMs = 9L)
        val other = PaykitUsdtReceived("0xcd:1", units = 4uL, receivedAtMs = 9L)
        val holder = PaykitSentRequest(
            id = "holder",
            payer = PAYER,
            sats = 0uL,
            note = "",
            createdAtMs = 0L,
            requestHash = OTHER_HASH.toHex(),
            usdtUnits = 10uL,
            usdtReceived = credited,
        )
        val first = holder.copy(usdtReceived = other)
        val second = holder.copy(id = "id", requestHash = HASH.toHex(), receiptMsgId = "receipt")
        receipts.add("receipt", listOf(credited.transfer))

        for (backedUp in listOf(listOf(first, second), listOf(second, first))) {
            orders.save(listOf(holder))
            repeat(2) {
                sut.restore(backedUp, wallet)

                assertEquals(listOf(other, credited), orders.load().map { it.usdtReceived })
            }
        }
    }

    @Test
    fun `a restore gives the usdt transfers alike in any order of the copies, and again`() = runTest {
        val credited = PaykitUsdtReceived("0xab:1", units = 5uL, receivedAtMs = 9L)
        val other = PaykitUsdtReceived("0xcd:1", units = 4uL, receivedAtMs = 9L)
        val holder = PaykitSentRequest(
            id = "7",
            payer = PAYER,
            sats = 0uL,
            note = "",
            createdAtMs = 0L,
            requestHash = "77".repeat(32),
            usdtUnits = 10uL,
            usdtReceived = credited,
        )
        receipts.add("bitcoin", listOf("11".repeat(32)))
        receipts.add("another transfer", listOf("0xef:1"))
        receipts.add("first", listOf(credited.transfer))
        receipts.add("second", listOf(credited.transfer))
        receipts.add("other", listOf(other.transfer))
        receipts.add("third", listOf("0x12:1"))
        fun copy(
            id: String,
            holding: PaykitUsdtReceived? = null,
            receipt: String? = null,
            isPaid: Boolean = false,
        ) = holder.copy(
            id = id,
            requestHash = id.repeat(64),
            status = if (isPaid || receipt != null) PaykitSentRequest.Status.PAID else holder.status,
            usdtReceived = holding,
            receiptMsgId = receipt,
        )
        val third = PaykitUsdtReceived("0x12:1", units = 3uL, receivedAtMs = 9L)
        // The request with the ID 7 holds `credited` here, and nothing else does.
        val cases = listOf(
            listOf(copy("7", receipt = "bitcoin"), copy("6", receipt = "first"), copy("4", receipt = "second")) to
                listOf("7" to null, "4" to null, "6" to null),
            listOf(copy("7", receipt = "bitcoin"), copy("6", holding = credited)) to
                listOf("7" to null, "6" to credited),
            listOf(copy("7", receipt = "another transfer"), copy("6", holding = credited)) to
                listOf("7" to null, "6" to credited),
            listOf(
                copy("7", holding = other, isPaid = true),
                copy("5", holding = other),
                copy("6", receipt = "first"),
                copy("4", receipt = "second"),
            ) to listOf("7" to credited, "4" to null, "5" to other, "6" to null),
            // What would replace it goes elsewhere.
            listOf(
                copy("7", holding = other, isPaid = true),
                copy("6", receipt = "other"),
                copy("5", holding = credited),
            ) to listOf("7" to credited, "5" to null, "6" to other),
            // A receipt whose payments can't be read says nothing about what is held.
            listOf(copy("7", receipt = "unreadable")) to listOf("7" to null),
            // A later one claims the replacement too.
            listOf(
                copy("7", holding = other, isPaid = true),
                copy("6", holding = other, isPaid = true),
                copy("5", holding = credited),
            ) to listOf("7" to other, "6" to null, "5" to credited),
        )

        // Here the request with the ID 6 holds `other` besides.
        val casesOfTwo = listOf(
            // What would replace it is held by another.
            listOf(copy("7", holding = other, isPaid = true), copy("5", holding = credited)) to
                listOf("7" to credited, "6" to other, "5" to null),
            // Two copies of a request, one paid with what another holds.
            listOf(copy("7", holding = other, isPaid = true), copy("7", holding = third)) to
                listOf("7" to credited, "6" to other),
            // A receipt gives the other holder another.
            listOf(
                copy("6", holding = third, receipt = "third"),
                copy("7", holding = other, isPaid = true),
                copy("5", holding = credited),
            ) to listOf("7" to other, "6" to third, "5" to credited),
            // Two want the same one.
            listOf(copy("7", holding = third, isPaid = true), copy("6", holding = third, isPaid = true)) to
                listOf("7" to credited, "6" to third),
            // Two would swap.
            listOf(copy("7", holding = other, isPaid = true), copy("6", holding = credited, isPaid = true)) to
                listOf("7" to credited, "6" to other),
        )
        val one = listOf(holder)
        val two = one + holder.copy(id = "6", requestHash = "6".repeat(64), usdtReceived = other)
        val all = cases.map { one to it } + casesOfTwo.map { two to it }

        all.forEachIndexed { case, (here, restored) ->
            val (backup, expected) = restored
            val orderings = listOf(here, here.reversed()).flatMap { present ->
                listOf(backup, backup.reversed()).map { present to it }
            }
            for ((present, backedUp) in orderings) {
                orders.save(present)
                repeat(2) {
                    sut.restore(backedUp, wallet)

                    // Each request by its ID, as the new ones are listed in the backup's order.
                    val kept = orders.load().map { it.id to it.usdtReceived }.sortedBy { it.first }
                    assertEquals(expected.sortedBy { it.first }, kept, "case $case")
                }
            }
        }
    }

    @Test
    fun `a restore keeps both of two requests with the same terms, whichever comes first`() = runTest {
        val here = PaykitSentRequest("here", PAYER, 1_500uL, "coffee", 0L, invoice = "lnbc")
        val own = here.copy(requestHash = HASH.toHex(), status = PaykitSentRequest.Status.REQUESTED)
        val twin = own.copy(id = "twin", requestHash = OTHER_HASH.toHex(), status = PaykitSentRequest.Status.PAID)

        for (backedUp in listOf(listOf(own, twin), listOf(twin, own))) {
            orders.save(listOf(here))
            repeat(2) {
                sut.restore(backedUp, wallet)

                val kept = orders.load().map { it.id to it.requestHash }
                assertEquals(listOf("here" to own.requestHash, "twin" to twin.requestHash), kept)
            }
        }
    }

    @Test
    fun `a restore matches neither of two copies with the same terms to an unclear send`() = runTest {
        val here = PaykitSentRequest("here", PAYER, 1_500uL, "coffee", 0L, invoice = "lnbc")
        val open = here.copy(id = "open", requestHash = HASH.toHex(), status = PaykitSentRequest.Status.REQUESTED)
        val paid = here.copy(id = "paid", requestHash = OTHER_HASH.toHex(), status = PaykitSentRequest.Status.PAID)

        for (backedUp in listOf(listOf(open, paid), listOf(paid, open))) {
            orders.save(listOf(here))
            repeat(2) {
                sut.restore(backedUp, wallet)

                val kept = orders.load().associate { it.id to (it.requestHash to it.status) }
                assertEquals(
                    mapOf(
                        "here" to (null to here.status),
                        "open" to (open.requestHash to open.status),
                        "paid" to (paid.requestHash to paid.status),
                    ),
                    kept,
                )
                assertEquals(3, orders.load().size)
            }
        }
    }

    @Test
    fun `a restore takes two copies of a request as one`() = runTest {
        val here = PaykitSentRequest("here", PAYER, 1_500uL, "coffee", 0L, invoice = "lnbc")
        val twin = here.copy(id = "twin")
        val own = here.copy(requestHash = HASH.toHex(), status = PaykitSentRequest.Status.REQUESTED)
        val listed = own.copy(id = "listed")
        val again = own.copy(id = "again")
        // What is here, what the backup holds, and what is left here.
        val cases = listOf(
            // Its copy under another ID belongs to it once its hash is known, not to the twin with the same terms.
            Triple(listOf(here, twin), listOf(own, listed), listOf("here" to own.requestHash, "twin" to null)),
            // Two copies with one hash are one request.
            Triple(listOf(here), listOf(listed, again), listOf("here" to own.requestHash)),
        )

        for ((present, backup, kept) in cases) {
            for (backedUp in listOf(backup, backup.reversed())) {
                orders.save(present)
                repeat(2) {
                    sut.restore(backedUp, wallet)

                    assertEquals(kept, orders.load().map { it.id to it.requestHash })
                }
            }
        }
    }

    @Test
    fun `a list that is brought back keeps its order`() = runTest {
        val first = PaykitSentRequest("2", PAYER, 1_500uL, "coffee", 0L, requestHash = OTHER_HASH.toHex())
        val second = first.copy(id = "3", requestHash = HASH.toHex())
        val again = first.copy(id = "1")
        orders.save(emptyList())

        sut.restore(listOf(first, second, again), wallet)

        // Two copies of one request are listed where the first is, under the smaller ID.
        val kept = orders.load().map { it.id to it.requestHash }
        assertEquals(listOf("1" to first.requestHash, "3" to second.requestHash), kept)
    }

    @Test
    fun `a request paid in bitcoin keeps no usdt transfer that didn't pay it`() = runTest {
        val underpaid = PaykitUsdtReceived("0xab:1", units = 4uL, receivedAtMs = 9L)
        orders.save(
            listOf(
                PaykitSentRequest(
                    id = "id",
                    payer = PAYER,
                    sats = 1uL,
                    note = "",
                    createdAtMs = 0L,
                    requestHash = HASH.toHex(),
                    usdtUnits = 5uL,
                    usdtReceived = underpaid,
                ),
            ),
        )
        whenever(wallet.payeeActivity()).thenReturn(
            activityList(payee(PayeeStatus.PROOF_RECEIVED, attemptId = "a2")),
            activityList(payee(PayeeStatus.RECEIPTED, attemptId = "a2")),
        )
        whenever(wallet.confirmPayment(RECORD, null)).thenAnswer {
            sut.onPaymentVerified("a2", listOf("hash"))
            "receipt"
        }

        sut.followOrders(wallet)

        val order = orders.load().single()
        assertEquals("receipt", order.receiptMsgId)
        assertNull(order.usdtReceived)
        assertFalse(order.isPaidInUsdt)
    }

    @Test
    fun `a paid request keeps the usdt transfer that paid it when an older proof names another one`() = runTest {
        val credited = PaykitUsdtReceived("0xab:1", units = 5uL, receivedAtMs = 9L)
        val paid = PaykitSentRequest(
            id = "id",
            payer = PAYER,
            sats = 0uL,
            note = "",
            createdAtMs = 0L,
            requestHash = HASH.toHex(),
            status = PaykitSentRequest.Status.PAID,
            usdtUnits = 5uL,
            usdtReceived = credited,
        )
        whenever(wallet.payeeActivity())
            .thenReturn(activityList(payee(PayeeStatus.PROOF_RECEIVED, attemptId = "a1")))
        whenever(wallet.confirmPayment(RECORD, null)).thenAnswer {
            sut.onUsdtReceived("a1", PaykitUsdtReceived("0xab:2", units = 4uL, receivedAtMs = 8L))
            null
        }
        // Its receipt can still be missing here, as after a restore.
        for (receiptMsgId in listOf("receipt", null)) {
            orders.save(listOf(paid.copy(receiptMsgId = receiptMsgId)))

            sut.followOrders(wallet)

            val order = orders.load().single()
            assertEquals(credited, order.usdtReceived, "$receiptMsgId")
            assertEquals(PaykitSentRequest.Status.PAID, order.status, "$receiptMsgId")
        }
    }

    @Test
    fun `usdt whose receipt couldn't be kept is verified only on the pass that keeps both`() = runTest {
        orders.save(
            listOf(PaykitSentRequest("id", PAYER, 0uL, "", 0L, requestHash = HASH.toHex(), usdtUnits = 5uL)),
        )
        val received = PaykitUsdtReceived("0xab:1", units = 5uL, receivedAtMs = 9L)
        whenever(wallet.payeeActivity()).thenReturn(
            activityList(payee(PayeeStatus.PROOF_RECEIVED, attemptId = "a1")),
            activityList(payee(PayeeStatus.RECEIPTED, attemptId = "a1")),
        )
        whenever(wallet.confirmPayment(RECORD, null)).thenAnswer {
            sut.onUsdtReceived("a1", received)
            sut.onPaymentVerified("a1", listOf(received.transfer), received)
            "receipt"
        }
        // Nothing can be written to a directory.
        val blocked = File(folder.root, "receipts.json.tmp").apply { mkdirs() }

        sut.followOrders(wallet)
        val missed = orders.load().single()
        assertEquals(PaykitSentRequest.Status.PAID, missed.status)
        assertNull(missed.receiptMsgId)
        assertNull(missed.usdtResult)

        blocked.delete()
        val changes = changesSeen()
        sut.followOrders(wallet)
        val kept = orders.load().single()
        assertEquals("receipt", kept.receiptMsgId)
        assertEquals(received, kept.usdtReceived)
        assertEquals(PaykitSentRequest.UsdtResult.VERIFIED, kept.usdtResult)
        assertTrue(changes.isNotEmpty())
    }

    @Test
    fun `a receipt that couldn't be kept is asked for again in the same pass`() = runTest {
        orders.save(listOf(PaykitSentRequest("id", PAYER, 5uL, "", 0L, requestHash = HASH.toHex())))
        whenever(wallet.payeeActivity()).thenReturn(
            activityList(payee(PayeeStatus.PROOF_RECEIVED, attemptId = "a1")),
            activityList(payee(PayeeStatus.RECEIPTED, attemptId = "a1")),
        )
        // Nothing can be written to a directory.
        val blocked = File(folder.root, "receipts.json.tmp").apply { mkdirs() }
        var checks = 0
        whenever(wallet.confirmPayment(RECORD, null)).thenAnswer {
            if (++checks == 2) blocked.delete()
            sut.onPaymentVerified("a1", listOf("hash"))
            "receipt"
        }

        sut.followOrders(wallet)

        assertEquals("receipt", orders.load().single().receiptMsgId)
        assertEquals(2, checks)
    }

    @Test
    fun `a usdt transfer reported while the requests can't be written is kept after the check`() = runTest {
        val sent = PaykitSentRequest("id", PAYER, 0uL, "", 0L, requestHash = HASH.toHex(), attemptId = "a1")
        orders.save(listOf(sent))
        val received = PaykitUsdtReceived("0xab:1", units = 4uL, receivedAtMs = 9L)
        whenever(wallet.payeeActivity()).thenReturn(activityList(payee(PayeeStatus.PROOF_RECEIVED, attemptId = "a1")))
        whenever(wallet.confirmPayment(RECORD, null)).thenReturn(null)
        // Nothing can be written to a directory.
        val blocked = File(folder.root, "sent.json.tmp").apply { mkdirs() }
        sut.onUsdtReceived("a1", received)
        blocked.delete()

        sut.followOrders(wallet)

        assertEquals(received, orders.load().single().usdtReceived)
    }

    @Test
    fun `what a check found for one wallet is not kept for the next`() = runTest {
        orders.save(listOf(PaykitSentRequest("id", PAYER, 1uL, "", 0L, requestHash = HASH.toHex())))
        whenever(wallet.payeeActivity())
            .thenReturn(activityList(payee(PayeeStatus.PROOF_RECEIVED, attemptId = "a1")))
        whenever(wallet.confirmPayment(RECORD, null)).thenReturn("receipt")
        sut.onUsdtReceived("a1", PaykitUsdtReceived("0xab:1", units = 4uL, receivedAtMs = 9L))
        sut.onPaymentVerified("a1", listOf("0xab:1"))

        sut.onReset()
        sut.followOrders(wallet)

        assertNull(orders.load().single().receiptMsgId)
        assertEquals(emptyMap(), receipts.statuses.first())
    }

    @Test
    fun `usdt that isn't credited says only that it came too early, too late or was too little`() {
        val day = 24 * 60 * 60 * 1_000L
        val request = PaykitSentRequest(
            id = "id",
            payer = PAYER,
            sats = 0uL,
            note = "",
            createdAtMs = 10 * day,
            expiresAtMs = 11 * day,
            usdCents = 500uL,
            usdtUnits = 5_000_000uL,
            status = PaykitSentRequest.Status.PROOF_RECEIVED,
        )
        fun result(units: ULong, atMs: Long, of: PaykitSentRequest = request) =
            of.copy(usdtReceived = PaykitUsdtReceived("0xab:1", units, atMs)).usdtResult

        assertNull(request.usdtResult)
        assertNull(result(5_000_000uL, 12 * day))
        assertEquals(PaykitSentRequest.UsdtResult.UNDERPAID, result(4_999_999uL, 12 * day))
        assertEquals(PaykitSentRequest.UsdtResult.AFTER_EXPIRY, result(5_000_000uL, 12 * day + 1))
        assertEquals(PaykitSentRequest.UsdtResult.UNDERPAID, result(4_999_999uL, 12 * day + 1))
        // A time is taken to be up to two hours off, as the payment method tells Paykit.
        assertNull(result(5_000_000uL, 10 * day - 2 * 60 * 60 * 1_000L))
        assertEquals(PaykitSentRequest.UsdtResult.BEFORE_REQUEST, result(1uL, 9 * day))
        assertNull(result(5_000_000uL, 99 * day, of = request.copy(usdCents = null)))
    }

    @Test
    fun `usdt is verified only for a paid request with its receipt`() {
        val paid = PaykitSentRequest(
            id = "id",
            payer = PAYER,
            sats = 0uL,
            note = "",
            createdAtMs = 0L,
            usdtUnits = 5uL,
            status = PaykitSentRequest.Status.PAID,
            usdtReceived = PaykitUsdtReceived("0xab:1", units = 5uL, receivedAtMs = 9L),
            receiptMsgId = "receipt",
        )

        assertEquals(PaykitSentRequest.UsdtResult.VERIFIED, paid.usdtResult)
        assertNull(paid.copy(receiptMsgId = null).usdtResult)
        assertNull(paid.copy(receiptMsgId = null, usdtUnits = 6uL).usdtResult)
        assertNull(paid.copy(status = PaykitSentRequest.Status.PROOF_RECEIVED).usdtResult)
        // Its receipt says what paid it, also when bitcoin arrived for it too.
        assertEquals(
            PaykitSentRequest.UsdtResult.VERIFIED,
            paid.copy(paidWith = PaykitMethodAttempt.Rail.LIGHTNING).usdtResult,
        )
    }

    @Test
    fun `a proof that credits nothing yet leaves no receipt`() = runTest {
        orders.save(listOf(PaykitSentRequest("id", PAYER, 1uL, "", 0L, requestHash = HASH.toHex())))
        whenever(wallet.payeeActivity()).thenReturn(activityList(payee(PayeeStatus.PROOF_RECEIVED)))
        whenever(wallet.confirmPayment(RECORD, null)).thenReturn(null)

        sut.followOrders(wallet)

        assertEquals(emptyMap(), receipts.statuses.first())
        assertEquals(PaykitSentRequest.Status.PROOF_RECEIVED, orders.load().single().status)
    }

    @Test
    fun `a shop's payment is neither confirmed nor taken for this wallet's own request`() = runTest {
        val order = PaykitSentRequest("id", PAYER, 1uL, "", 0L)
        orders.save(listOf(order))
        whenever(wallet.payeeActivity()).thenReturn(activityList(payee(PayeeStatus.PROOF_RECEIVED, label = "shop")))

        sut.followOrders(wallet)

        verify(wallet, never()).confirmPayment(any(), anyOrNull())
        assertEquals(listOf(order), orders.load())
    }

    @Test
    fun `changes that arrive while a reader is busy fold into one`() = runTest {
        val busy = CompletableDeferred<Unit>()
        var seen = 0
        val reader = launch(UnconfinedTestDispatcher(testScheduler)) {
            sut.changes.collect {
                if (seen++ == 0) busy.await()
            }
        }
        sut.showRead(wallet, hasEvents = true)

        repeat(3) { sut.showRead(wallet, hasEvents = true) }
        busy.complete(Unit)
        testScheduler.advanceUntilIdle()

        assertEquals(2, seen)
        reader.cancel()
    }

    @Test
    fun `a request its payer rejected reads rejected, and one canceled after its acceptance canceled`() {
        val requested = PaykitSentRequest.Status.REQUESTED

        assertEquals(PaykitSentRequest.Status.DECLINED, PaykitWalletRequests.status(PayeeStatus.REJECTED, requested))
        assertEquals(PaykitSentRequest.Status.CANCELLED, PaykitWalletRequests.status(PayeeStatus.CANCELLED, requested))
    }

    @Test
    fun `a payment's note is the one of the request it paid`() = runTest {
        val request = mock<OneTimeRequest> {
            on { id } doReturn RequestId(PAYER_BYTES, HASH)
            on { amount } doReturn PaykitBitcoin.amount(1uL)
            on { paymentReference } doReturn "Dinner"
            on { status } doReturn OneTimeRequestStatus.PAID
        }
        whenever(wallet.requests()).thenReturn(requestList(request))
        whenever(wallet.payments()).thenReturn(emptyList())
        fun payment(payee: ByteArray, hash: ByteArray?) = mock<PaymentEntry> {
            on { this.payee } doReturn payee
            on { requestHash } doReturn hash
        }

        assertEquals("Dinner", sut.paidNote(payment(PAYER_BYTES, HASH)))
        assertEquals("", sut.paidNote(payment(ByteArray(32) { 5 }, HASH)))
        assertEquals("", sut.paidNote(payment(PAYER_BYTES, null)))
    }

    @Test
    fun `a payment Paykit is unsure of by itself is kept for a check without a message, and its end is told`() =
        runTest {
            val checks = checks()
            val told = mutableListOf<PaykitAppOutcomeEffects.Notice>()
            val effects = PaykitAppOutcomeEffects(
                checks,
                linkContact = { _, _ -> },
                notify = { notice, _ -> told += notice },
            )
            sut = createSut(effects = effects)
            whenever(wallet.payments()).thenReturn(emptyList())

            sut.handleOutcomes(listOf(PaymentOutcome.Uncertain("attempt")), wallet)

            assertEquals(listOf("attempt"), checks.all().map { it.attemptId })
            assertEquals(emptyList(), told)

            sut.handleOutcomes(listOf(PaymentOutcome.Failed("attempt", "no route")), wallet)

            assertEquals(emptyList(), checks.all())
            assertEquals(listOf(PaykitAppOutcomeEffects.Notice.FAILED), told)
        }

    @Test
    fun `a payment paykit can't tell of stays one after a restart, until its end is told`() = runTest {
        whenever(wallet.payments()).thenReturn(emptyList())
        sut.handleOutcomes(listOf(PaymentOutcome.Uncertain("first"), PaymentOutcome.Uncertain("second")), wallet)
        sut.handleOutcomes(listOf(PaymentOutcome.Pending("first"), PaymentOutcome.Paid("second", "message")), wallet)

        assertEquals(setOf("first"), sut.uncertainPayments())
        assertEquals(setOf("first"), createSut().uncertainPayments())
    }

    @Test
    fun `which payments paykit can't tell of isn't known while their file can't be read`() = runTest {
        File(folder.root, "outcomes.json").writeText("damaged")

        assertNull(sut.uncertainPayments())
    }

    /** Notes in [payments] what each outcome is applied with. */
    private suspend fun effectsNoting(payments: MutableList<PaymentEntry?>) = mock<PaykitOutcomeEffects>().also {
        whenever(it.apply(any(), anyOrNull(), anyOrNull(), any())).thenAnswer { call ->
            payments += call.getArgument<PaymentEntry?>(1)
        }
    }

    @Test
    fun `the payment of one outcome is asked for alone, those of several all at once`() = runTest {
        val payment = finishedPayment(isPaid = true)
        val applied = mutableListOf<PaymentEntry?>()
        val sut = createSut(effects = effectsNoting(applied))
        doReturn(payment).whenever(wallet).payment("attempt")
        doReturn(null).whenever(wallet).payment("unknown")

        sut.handleOutcomes(listOf(PaymentOutcome.Uncertain("attempt")), wallet)
        sut.handleOutcomes(listOf(PaymentOutcome.Uncertain("unknown")), wallet)
        assertEquals(listOf(payment, null), applied)
        verify(wallet, never()).payments()

        applied.clear()
        whenever(wallet.payments()).thenReturn(listOf(payment))
        clearInvocations(wallet)
        val outcomes = listOf(PaymentOutcome.Paid("other", "message"), PaymentOutcome.Paid("attempt", "message"))
        sut.handleOutcomes(outcomes, wallet)
        assertEquals(listOf(null, payment), applied)
        verify(wallet, times(1)).payments()
        verify(wallet, never()).payment(any())
    }

    @Test
    fun `an outcome whose payment can't be read stays for later`() = runTest {
        val applied = mutableListOf<PaymentEntry?>()
        val sut = createSut(effects = effectsNoting(applied))
        doAnswer { throw WalletException.RetryLater(failure("store_busy")) }.whenever(wallet).payment(any())

        assertFailsWith<WalletException.RetryLater> {
            sut.handleOutcomes(listOf(PaymentOutcome.Paid("attempt", "message")), wallet)
        }

        assertEquals(emptyList(), applied)
        verify(wallet, never()).acknowledgePaymentOutcome(any())
    }

    @Test
    fun `no outcomes reads no payments`() = runTest {
        sut.handleOutcomes(emptyList(), wallet)

        verify(wallet, never()).payments()
    }

    @Test
    fun `a wallet whose identity signed out lists nothing, but still takes the outcomes it brings`() = runTest {
        val outcome = PaymentOutcome.Paid("attempt", "message")
        whenever(wallet.payments()).thenReturn(emptyList())
        val sut = createSut(listedWallet = { null })

        assertFailsWith<PaykitWalletClosedError> { sut.receivedRequests() }
        assertFailsWith<PaykitWalletClosedError> { sut.recurringRequests() }
        sut.handleOutcomes(listOf(outcome), wallet)

        verify(wallet).acknowledgePaymentOutcome(outcome)
    }

    @Test
    fun `outcomes of a wallet closed meanwhile are left alone`() = runTest {
        sut.handleOutcomes(listOf(PaymentOutcome.Paid("attempt", "message")), mock<NativeWallet>())

        verify(wallet, never()).payments()
        verify(wallet, never()).acknowledgePaymentOutcome(any())
    }

    @Test
    fun `an outcome handed over twice at once is applied once`() = runTest {
        val outcome = PaymentOutcome.Paid("attempt", "message")
        val applied = mutableListOf<PaymentOutcome>()
        val effects = object : PaykitOutcomeEffects {
            override suspend fun apply(
                outcome: PaymentOutcome,
                payment: PaymentEntry?,
                attempt: PaykitMethodAttempt?,
                isShown: Boolean,
            ) {
                yield()
                applied += outcome
            }

            override fun leaveToScreen(attemptId: String, isShown: () -> Boolean) = Unit

            override suspend fun keepUnanswered(
                attempt: PaykitMethodAttempt,
                requestHash: ByteArray?,
                periodStartsAt: ULong?,
                isToldPaid: Boolean,
            ) = Unit

            override suspend fun showOpen(attempt: PaykitMethodAttempt) = Unit

            override suspend fun tellPaid(attempt: PaykitMethodAttempt) = Unit

            override fun tellPaidAutomatically(attempt: PaykitMethodAttempt, publicKey: String) = Unit
        }
        val concurrent = createSut(effects = effects)
        whenever(wallet.payments()).thenReturn(emptyList())

        listOf(
            async { concurrent.handleOutcomes(listOf(outcome), wallet) },
            async { concurrent.handleOutcomes(listOf(outcome), wallet) },
        ).awaitAll()

        assertEquals(listOf<PaymentOutcome>(outcome), applied)
        verify(wallet, times(2)).acknowledgePaymentOutcome(outcome)
    }

    @Test
    fun `a wallet closed meanwhile writes nothing into the orders`() = runTest {
        orders.save(listOf(PaykitSentRequest("id", PAYER, 1uL, "", 0L, requestHash = HASH.toHex())))
        val activity = activityList(payee(PayeeStatus.REQUESTED))
        val closed = mock<NativeWallet> { on { payeeActivity() } doReturn activity }

        assertFailsWith<PaykitWalletClosedError> { sut.followOrders(closed) }

        assertNull(orders.load().single().record)
    }

    private val invoice = ListEndpoint(PaykitBitcoin.LIGHTNING_BOLT11, "lnbc")

    private suspend fun sendCoffee() = sut.sendRequest(PAYER, bitcoin(1uL), "coffee", null, listOf(invoice))

    @Test
    fun `a request keeps the app that sent it, and goes out also when that can't be told`() = runTest {
        whenever(wallet.sendRequest(any(), any()))
            .thenReturn(SentRequest("msg", MessageDelivery.Accepted(1uL), RequestId(PAYER_BYTES, HASH)))
        whenever(wallet.appId()).thenReturn(byteArrayOf(1, 2)).thenAnswer { throw WalletException.Closed() }

        assertEquals("0102", sendCoffee().appId)
        assertNull(sendCoffee().appId)

        assertEquals(listOf("0102", null), orders.load().map { it.appId })
    }

    @Test
    fun `the open requests of a removed app end with it`() = runTest {
        val clock = mock<Clock> { on { now() } doReturn Instant.fromEpochMilliseconds(5_000) }
        val open = PaykitSentRequest(
            id = "open",
            payer = PAYER,
            sats = 1uL,
            note = "",
            createdAtMs = 0,
            expiresAtMs = 6_000,
            requestHash = HASH.toHex(),
            status = PaykitSentRequest.Status.REQUESTED,
            appId = "0102",
        )
        val sending = open.copy(id = "sending", status = PaykitSentRequest.Status.SENDING, expiresAtMs = null)
        val unclear = sending.copy(id = "unclear", requestHash = null)
        val others = PaykitSentRequest.Status.entries - listOf(open.status, sending.status)
        val kept = others.map { open.copy(id = it.name, status = it) } + listOf(
            open.copy(id = "another app's", appId = "0304"),
            open.copy(id = "from before", appId = null),
            open.copy(id = "expired", expiresAtMs = 5_000),
        )
        orders.save(listOf(open, sending, unclear) + kept)
        sut = createSut(clock = clock)
        val changes = changesSeen()

        sut.onAppRemoved("0102", wallet)

        val ended = listOf(open, sending, unclear).map { it.copy(status = PaykitSentRequest.Status.CANCELLED) }
        assertEquals(ended + kept, orders.load())
        assertEquals(1, changes.size)
        sut.onAppRemoved("0102", wallet)
        assertEquals(1, changes.size)
    }

    // Nobody knows who sent one that came back from the wallet backup, and with the whole profile every app goes.
    @Test
    fun `an open request of an unknown app ends only once the whole profile goes`() = runTest {
        val own = PaykitSentRequest("own", PAYER, 1uL, "", 0L, requestHash = HASH.toHex(), appId = "0102")
        val restored = checkNotNull(checkNotNull(PaykitBackedUpRequest.of(own)).toOrder("restored"))
        assertNull(restored.appId)
        val kept = listOf(
            own.copy(id = "another app's", appId = "0304"),
            restored.copy(id = "paid", status = PaykitSentRequest.Status.PAID),
        )
        for ((endsUnknown, ended) in listOf(false to setOf("own"), true to setOf("own", "restored"))) {
            orders.save(listOf(own, restored) + kept)

            sut.onAppRemoved("0102", wallet, endsUnknown = endsUnknown)

            val canceled = orders.load().filter { it.status == PaykitSentRequest.Status.CANCELLED }
            assertEquals(ended, canceled.map { it.id }.toSet(), "The whole profile: $endsUnknown")
            assertEquals(
                ended,
                sut.backup().filterValues { it.status == PaykitBackedUpRequest.Status.CANCELLED }.keys,
                "Kept in the backup, the whole profile: $endsUnknown",
            )
        }
    }

    // The identity still lists the app then. What waits to be sent goes with the store.
    @Test
    fun `an app that may not have left with its profile ends only the requests that never went out`() = runTest {
        val sending = PaykitSentRequest("sending", PAYER, 1uL, "", 0L, requestHash = HASH.toHex(), appId = "0102")
            .copy(status = PaykitSentRequest.Status.SENDING)
        val sent = sending.copy(id = "sent", status = PaykitSentRequest.Status.REQUESTED)
        val all = listOf(sent, sending).flatMap { listOf(it, it.copy(id = "unknown app's ${it.id}", appId = null)) }
        for ((endsSent, ended) in listOf(false to all.filter { it.status == sending.status }, true to all)) {
            orders.save(all)

            sut.onAppRemoved("0102", wallet, endsUnknown = true, endsSent = endsSent)

            assertEquals(
                all.map { if (it in ended) it.copy(status = PaykitSentRequest.Status.CANCELLED) else it },
                orders.load(),
                "The app left: $endsSent",
            )
        }
    }

    @Test
    fun `an app that may not have left ends nothing that can be the next one's`() = runTest {
        val sending = PaykitSentRequest("sending", PAYER, 1uL, "", 0L, requestHash = HASH.toHex(), appId = "0102")
            .copy(status = PaykitSentRequest.Status.SENDING)
        val sent = sending.copy(id = "sent", status = PaykitSentRequest.Status.REQUESTED)
        val proposal = sending.copy(id = "proposal", appId = null, frequency = SubscriptionFrequency.MONTHLY)
        orders.save(listOf(sending, sent, proposal))

        sut.onAppRemoved("0102", wallet, endsSent = false, endsUnknown = false)

        val ended = sending.copy(status = PaykitSentRequest.Status.CANCELLED)
        assertEquals(listOf(ended, sent, proposal), orders.load())
    }

    // Any app of the identity can go on with one that the payer has.
    @Test
    fun `a subscription ends with its app only when it never went out and the app's store is lost`() = runTest {
        val sent = PaykitSentRequest("sent", PAYER, 1uL, "", 0L, requestHash = HASH.toHex(), msgId = "msg")
            .copy(frequency = SubscriptionFrequency.MONTHLY, status = PaykitSentRequest.Status.REQUESTED)
        val sending = sent.copy(id = "sending", status = PaykitSentRequest.Status.SENDING)
        orders.save(listOf(sent, sending))

        sut.onAppRemoved("0102", wallet)
        assertEquals(listOf(sent, sending), orders.load())

        sut.onAppRemoved("0102", wallet, endsSent = false)
        assertEquals(listOf(sent, sending.copy(status = PaykitSentRequest.Status.CANCELLED)), orders.load())
    }

    @Test
    fun `what never went out also ends right after its app's store made way, before the next one is there`() = runTest {
        val store = PaykitWalletStore(folder.newFolder(), mock())
        store.file("paykit.sqlite").writeText("damaged")
        orders = PaykitJsonFile(
            store.file(PaykitWalletRequests.SENT_REQUESTS_FILE),
            ListSerializer(PaykitSentRequest.serializer()),
            store = store,
        ) { emptyList() }
        val sending = PaykitSentRequest("id", PAYER, 1uL, "", 0L, requestHash = HASH.toHex(), appId = "0102")
            .copy(status = PaykitSentRequest.Status.SENDING)
        orders.save(listOf(sending))
        store.replace("0102-1")
        assertFalse(store.exists)
        sut = createSut(openWallet = { null })

        sut.onAppRemoved("0102", wallet = null, endsSent = false)

        assertEquals(PaykitSentRequest.Status.CANCELLED, orders.load().single().status)
        assertEquals(PaykitBackedUpRequest.Status.CANCELLED, sut.backup().getValue("id").status)
    }

    // As when the open that restored its store finds it removed.
    @Test
    fun `the open requests of a removed app end while no wallet is open too`() = runTest {
        orders.save(listOf(PaykitSentRequest("id", PAYER, 1uL, "", 0L, requestHash = HASH.toHex(), appId = "0102")))
        sut = createSut(openWallet = { null })

        sut.onAppRemoved("0102", wallet = null)

        assertEquals(PaykitSentRequest.Status.CANCELLED, orders.load().single().status)
        assertEquals(PaykitBackedUpRequest.Status.CANCELLED, sut.backup().getValue("id").status)
    }

    // The identity's next app reads the same record, which says requested until the payer's proof is there.
    @Test
    fun `a request that ended with its app stays canceled until it was paid`() = runTest {
        val order = PaykitSentRequest("id", PAYER, 1uL, "", 0L, requestHash = HASH.toHex(), appId = "0102")
        whenever(wallet.paymentOutcomes()).thenReturn(emptyList())
        for (isProven in listOf(true, false)) {
            orders.save(listOf(order))
            whenever(orderPayments.find(any())).thenReturn(emptyMap())
            whenever(wallet.payeeActivity()).thenReturn(activityList(payee(PayeeStatus.REQUESTED)))

            sut.onAppRemoved("0102", wallet)
            sut.afterReceive(wallet)

            assertEquals(PaykitSentRequest.Status.CANCELLED, orders.load().single().status)
            assertEquals(PaykitBackedUpRequest.Status.CANCELLED, sut.backup().getValue("id").status)

            if (isProven) {
                whenever(wallet.payeeActivity())
                    .thenReturn(activityList(payee(PayeeStatus.RECEIPTED, attemptId = "a1")))
            } else {
                val payment = PaykitOrderPayment(PaykitMethodAttempt.Rail.ONCHAIN, paidAtMs = 1L)
                whenever(orderPayments.find(any())).thenReturn(mapOf("id" to payment))
            }
            sut.afterReceive(wallet)

            assertEquals(PaykitSentRequest.Status.PAID, orders.load().single().status, "Proven: $isProven")
        }
    }

    // The identity's next app decides it by its whole feed. Nobody can pay the request, also when it did go out.
    @Test
    fun `a request whose send was unclear as its app was removed is canceled, or failed when it never went out`() =
        runTest {
            val order = PaykitSentRequest("id", PAYER, 1uL, "coffee", 0L, invoice = "lnbc", appId = "0102")
            val outcomes = listOf(
                listOf(sold()) to PaykitSentRequest.Status.CANCELLED,
                emptyList<PayeeRequest>() to PaykitSentRequest.Status.FAILED,
            )
            for ((records, status) in outcomes) {
                orders.save(listOf(order))
                whenever(wallet.payeeActivity()).thenReturn(activityList(*records.toTypedArray()))

                sut.onAppRemoved("0102", wallet)
                repeat(2) { sut.afterReceive(wallet) }

                assertEquals(status, orders.load().single().status)
                assertEquals(records.singleOrNull()?.let { HASH.toHex() }, orders.load().single().requestHash)
            }
        }

    @Test
    fun `requests that can't be read or written don't stop the removal of their app`() = runTest {
        val file = File(folder.root, "sent.json")
        orders.save(listOf(PaykitSentRequest("id", PAYER, 1uL, "", 0L, requestHash = HASH.toHex(), appId = "0102")))
        val saved = file.readText()

        for (other in listOf(mock<NativeWallet>(), null)) sut.onAppRemoved("0102", other)
        assertEquals(saved, file.readText())

        file.writeText("unreadable")
        sut.onAppRemoved("0102", wallet)
        assertEquals("unreadable", file.readText())
    }

    @Test
    fun `a request kept without the app that sent it still loads, and stays as it is`() = runTest {
        val file = File(folder.root, "sent.json")
        file.writeText(
            """[{"id":"id","payer":"$PAYER","sats":1,"note":"","createdAtMs":0,"requestHash":"${HASH.toHex()}",""" +
                """"status":"REQUESTED"}]""",
        )

        sut.onAppRemoved("0102", wallet)

        val order = PaykitSentRequest("id", PAYER, 1uL, "", 0L, requestHash = HASH.toHex())
        assertEquals(listOf(order.copy(status = PaykitSentRequest.Status.REQUESTED)), orders.load())
    }

    private val unclearErrors
        get() = listOf(
            WalletException.OutcomeUnknown(failure("maybe_sent")),
            IllegalStateException("no answer"),
        )

    @Test
    fun `a request Paykit answered with an error never went out, also when it can't be read then`() = runTest {
        whenever(wallet.receive()).thenAnswer { throw WalletException.RetryLater(failure("transport")) }
        val errors = listOf(
            WalletException.NeedsUser(failure("app_removed")),
            WalletException.Recovery(failure("recovery_required")),
            WalletException.Recovery(failure("dispatch_not_current")),
            WalletException.RetryLater(failure("transport")),
            WalletException.OutcomeUnknown(failure("transport_no_answer")),
            WalletException.Storage(StorageException.Unavailable()),
            WalletException.Recovery(failure("paused")),
        )
        for (error in errors) {
            whenever(wallet.sendRequest(any(), any())).thenAnswer { throw error }

            assertEquals<Throwable>(error, assertFailsWith<WalletException> { sendCoffee() })
            assertTrue(orders.load().isEmpty(), "$error")
        }
        verify(wallet, never()).receive()
        assertEquals(listOf(true), messagesLeft, "Only an unknown outcome can have left a message")
    }

    @Test
    fun `a request whose send ended unclear is sent when the feed shows its record`() = runTest {
        whenever(wallet.payeeActivity()).thenReturn(activityList(sold()))
        for (error in unclearErrors) {
            clearInvocations(wallet)
            whenever(wallet.sendRequest(any(), any())).thenAnswer { throw error }
            // The end of the feed can take several reads.
            val reports = listOf(receiveReport(more = true), receiveReport())
            whenever(wallet.receive()).thenReturn(reports.first(), reports.last())

            val sent = sendCoffee()

            assertEquals(PaykitSentRequest.Status.REQUESTED, sent.status, "$error")
            assertEquals(HASH.toHex(), sent.requestHash)
            assertEquals(RECORD.toHex(), sent.record)
            assertEquals(listOf(sent), orders.load())
            verify(wallet, times(1)).sendRequest(any(), any())
            verify(wallet, times(2)).receive()
            orders.save(emptyList())
        }
    }

    @Test
    fun `a request whose send ended unclear never went out when the whole feed shows no record`() = runTest {
        whenever(wallet.payeeActivity()).thenReturn(activityList())
        for (error in unclearErrors) {
            whenever(wallet.sendRequest(any(), any())).thenAnswer { throw error }

            assertEquals(error::class, assertFailsWith<Exception> { sendCoffee() }::class)

            assertTrue(orders.load().isEmpty())
        }
    }

    @Test
    fun `a request whose send ended unclear stays sending while the kept requests can't be read`() = runTest {
        val file = File(folder.root, "sent.json")
        var kept: String? = null
        whenever(wallet.sendRequest(any(), any()))
            .thenAnswer { throw WalletException.OutcomeUnknown(failure("maybe_sent")) }
        whenever(wallet.payeeActivity()).thenAnswer {
            if (kept == null) {
                kept = file.readText()
                file.writeText("unreadable")
            }
            activityList(sold())
        }

        assertEquals(PaykitSentRequest.Status.SENDING, sendCoffee().status)

        file.writeText(requireNotNull(kept))
        sut.afterReceive(wallet)
        assertEquals(PaykitSentRequest.Status.REQUESTED, orders.load().single().status)
        verify(wallet).sendRequest(any(), any())
    }

    @Test
    fun `a request whose send ended unclear stays sending until the feed is read to its end`() = runTest {
        var read: () -> WalletReceiveReport = { throw WalletException.RetryLater(failure("transport")) }
        whenever(wallet.receive()).thenAnswer { read() }
        whenever(wallet.payeeActivity()).thenReturn(activityList())
        whenever(wallet.sendRequest(any(), any()))
            .thenAnswer { throw WalletException.OutcomeUnknown(failure("maybe_sent")) }
        val unfinished = listOf(
            receiveReport(stopped = true),
            receiveReport(more = true),
            receiveReport(recordsUnlisted = "quota"),
            receiveReport(scopeKeysAwaited = true),
            receiveReport(keptBatches()),
            receiveReport(deferred()),
        )
        unfinished.forEachIndexed { index, report ->
            orders.save(emptyList())
            read = { report }

            assertEquals(PaykitSentRequest.Status.SENDING, sendCoffee().status, "$index")
            sut.afterReceive(wallet)
            assertEquals(PaykitSentRequest.Status.SENDING, orders.load().single().status, "$index")
        }
        read = { throw WalletException.RetryLater(failure("transport")) }
        assertEquals(PaykitSentRequest.Status.SENDING, sendCoffee().status)

        val whole = receiveReport()
        read = { whole }
        whenever(wallet.payeeActivity()).thenReturn(activityList(sold()))
        sut.afterReceive(wallet)

        // One of the two was sent, and no record says that the other was.
        assertEquals(
            listOf(PaykitSentRequest.Status.REQUESTED, PaykitSentRequest.Status.FAILED),
            orders.load().map { it.status },
        )
    }

    @Test
    fun `a request whose send ended unclear stays sending while a record can't be opened`() = runTest {
        whenever(wallet.payeeActivity()).thenReturn(activityList(leftOut = 1uL))
        whenever(wallet.sendRequest(any(), any()))
            .thenAnswer { throw WalletException.OutcomeUnknown(failure("maybe_sent")) }

        assertEquals(PaykitSentRequest.Status.SENDING, sendCoffee().status)
        sut.afterReceive(wallet)
        assertEquals(PaykitSentRequest.Status.SENDING, orders.load().single().status)
        verify(wallet).sendRequest(any(), any())

        // Its own record says that it went out, whatever the others are.
        whenever(wallet.payeeActivity()).thenReturn(activityList(sold(), leftOut = 1uL))
        sut.afterReceive(wallet)
        assertEquals(PaykitSentRequest.Status.REQUESTED, orders.load().single().status)
        orders.save(emptyList())
        assertEquals(PaykitSentRequest.Status.REQUESTED, sendCoffee().status)

        orders.save(listOf(PaykitSentRequest("id", PAYER, 1uL, "coffee", 0L, invoice = "lnbc")))
        whenever(wallet.payeeActivity()).thenReturn(activityList())
        sut.afterReceive(wallet)
        assertEquals(PaykitSentRequest.Status.FAILED, orders.load().single().status)
    }

    @Test
    fun `a request the wallet closed under keeps its order, which the feed decides once it is open again`() = runTest {
        var open: NativeWallet? = wallet
        sut = createSut(openWallet = { open })
        whenever(wallet.sendRequest(any(), any())).thenAnswer {
            // A shutdown clears the open wallet before it closes the one sending.
            open = null
            throw WalletException.Closed()
        }
        assertFailsWith<WalletException.Closed> { sendCoffee() }
        assertEquals(PaykitSentRequest.Status.SENDING, orders.load().single().status)
        verify(wallet, never()).receive()

        open = wallet
        sut = createSut(openWallet = { open })
        whenever(wallet.payeeActivity()).thenReturn(activityList(sold()))
        sut.afterReceive(wallet)

        assertEquals(PaykitSentRequest.Status.REQUESTED, orders.load().single().status)
        assertEquals(HASH.toHex(), orders.load().single().requestHash)
    }

    @Test
    fun `a request the app was closed during fails when no record of it is found`() = runTest {
        orders.save(listOf(PaykitSentRequest("id", PAYER, 1uL, "coffee", 0L, invoice = "lnbc")))
        whenever(wallet.payeeActivity()).thenReturn(activityList())

        sut.afterReceive(wallet)

        assertEquals(PaykitSentRequest.Status.FAILED, orders.load().single().status)
    }

    @Test
    fun `two unclear requests to one payer for one amount are told apart, with and without the same note`() = runTest {
        fun order(id: String, note: String, invoice: String) =
            PaykitSentRequest(id, PAYER, 1uL, note, 0L, invoice = invoice)
        val sameNote = listOf(order("11111111", "coffee", "lnbc1"), order("22222222", "coffee", "lnbc2"))
        val noNote = listOf(order("11111111", "", "lnbc1"), order("22222222", "", "lnbc2"))
        val first = byteArrayOf(1)
        val second = byteArrayOf(2)
        for (saved in listOf(sameNote, noNote)) {
            val records = saved.zip(listOf(first, second)).map { (order, hash) ->
                sold(PaykitPaymentReference.of(order.note, order.id), order.invoice, requestHash = hash)
            }
            orders.save(saved)
            whenever(wallet.payeeActivity()).thenReturn(activityList(*records.reversed().toTypedArray()))
            sut.afterReceive(wallet)
            assertEquals(listOf<String?>(first.toHex(), second.toHex()), orders.load().map { it.requestHash })

            orders.save(saved)
            whenever(wallet.payeeActivity()).thenReturn(activityList(records.last()))
            sut.afterReceive(wallet)
            assertEquals(listOf(null, second.toHex()), orders.load().map { it.requestHash })
            assertEquals(PaykitSentRequest.Status.FAILED, orders.load().first().status)
        }
    }

    @Test
    fun `an unclear request for only usdt never takes the record of one that asks for bitcoin too`() = runTest {
        val order = PaykitSentRequest("usdt", PAYER, 0uL, "coffee", 0L, usdCents = 500uL, usdtUnits = 5_000_000uL)
        orders.save(listOf(order, order.copy(id = "both", sats = 5_000uL, invoice = "lnbc")))
        val endpoints = listOf(
            ListEndpoint(PaykitBitcoin.LIGHTNING_BOLT11, "lnbc"),
            ListEndpoint(PaykitUsdtProfile.IDENTIFIER, "0xabc"),
        )
        val record = sold().copy(amount = Amount("usd", "5"), destination = RequestDestination.Endpoints(endpoints))
        whenever(wallet.payeeActivity()).thenReturn(activityList(record))

        sut.afterReceive(wallet)

        val (usdtOnly, both) = orders.load()
        assertEquals(PaykitSentRequest.Status.FAILED, usdtOnly.status)
        assertEquals(PaykitSentRequest.Status.REQUESTED to HASH.toHex(), both.status to both.requestHash)
    }

    // With the same note they have the same reference, and every request for USDT has the same address.
    @Test
    fun `of two unclear requests for only usdt a record is the one's that expires with it`() = runTest {
        val soon = PaykitSentRequest(
            id = "soon",
            payer = PAYER,
            sats = 0uL,
            note = "coffee",
            createdAtMs = 0L,
            expiresAtMs = 60_000,
            usdCents = 500uL,
            usdtUnits = 5_000_000uL,
        )
        val usdt = RequestDestination.Endpoints(listOf(ListEndpoint(PaykitUsdtProfile.IDENTIFIER, "0xabc")))
        // Also where the backup of an iPhone has it rounded.
        for (expiresAtMs in listOf(120_000uL, 119_999uL)) {
            orders.save(listOf(soon, soon.copy(id = "later", expiresAtMs = 120_000)))
            val record = sold().copy(
                amount = Amount("usd", "5"),
                destination = usdt,
                proposalExpiresAtMs = expiresAtMs,
            )
            whenever(wallet.payeeActivity()).thenReturn(activityList(record))

            sut.afterReceive(wallet)

            val shown = listOf(
                PaykitSentRequest.Status.FAILED to null,
                PaykitSentRequest.Status.REQUESTED to HASH.toHex(),
            )
            assertEquals(shown, orders.load().map { it.status to it.requestHash }, "$expiresAtMs")
        }
    }

    @Test
    fun `a request being sent holds back no unclear one that expires at another time`() = runTest {
        val unclear = PaykitSentRequest("unclear", PAYER, 1uL, "coffee", 0L, expiresAtMs = 60_000, invoice = "lnbc")
        orders.save(listOf(unclear))
        whenever(wallet.payeeActivity()).thenReturn(activityList())
        var shown = emptyList<PaykitSentRequest.Status>()
        whenever(wallet.sendRequest(any(), any())).doSuspendableAnswer {
            sut.afterReceive(wallet)
            shown = orders.load().map { it.status }
            SentRequest("msg", MessageDelivery.Accepted(1uL), RequestId(PAYER_BYTES, HASH))
        }

        sendCoffee()

        assertEquals(listOf(PaykitSentRequest.Status.FAILED, PaykitSentRequest.Status.SENDING), shown)
    }

    @Test
    fun `a record that differs in anything the request says, or belongs to another order, isn't its own`() = runTest {
        val order = PaykitSentRequest("id", PAYER, 1uL, "coffee", 0L, invoice = "lnbc")
        val linked = PaykitSentRequest("other", PAYER, 1uL, "coffee", 0L, requestHash = "ff")
        val others = listOf(
            sold(reference = "tea"),
            sold().copy(proposalExpiresAtMs = 60_000uL),
            sold(invoice = "lnbc2"),
            sold(requestHash = byteArrayOf(-1)),
            sold().copy(payer = ByteArray(32) { 5 }),
            sold().copy(amount = PaykitBitcoin.amount(2uL)),
            sold().copy(recurring = true),
            sold().copy(label = "shop"),
        )
        others.forEachIndexed { index, record ->
            orders.save(listOf(order, linked))
            whenever(wallet.payeeActivity()).thenReturn(activityList(record))

            sut.afterReceive(wallet)

            assertEquals(PaykitSentRequest.Status.FAILED, orders.load().first().status, "$index")
            assertNull(orders.load().first().requestHash)
        }
    }

    private var lastDraft: RequestDraft? = null

    private suspend fun stubSending() = whenever(wallet.sendRequest(any(), any())).doSuspendableAnswer {
        lastDraft = it.getArgument<RequestDraft>(1)
        SentRequest("msg", MessageDelivery.Accepted(1uL), RequestId(PAYER_BYTES, HASH))
    }

    /** The payee's record of the request sent last, as Paykit reads it back. */
    private fun recordOfLastSent(
        status: PayeeStatus = PayeeStatus.REQUESTED,
        attemptId: String? = null,
    ) = checkNotNull(lastDraft).let { draft ->
        payee(status, attemptId = attemptId).copy(
            paymentReference = draft.paymentReference,
            destination = draft.destination,
            amount = draft.amount,
            createdAtMs = 5uL,
            proposalExpiresAtMs = draft.proposalExpiresAtMs,
            paymentDeadlineMs = draft.paymentDeadlineMs,
            conversion = draft.conversion,
            metadataJson = draft.metadataJson,
        )
    }

    private suspend fun followFeedRead(more: Boolean = false) {
        sut.readFeedAs(receiveReport(more = more))
        sut.afterReceive(wallet)
    }

    // Both a wallet restored without a backup of the request and one whose phone was lost right after it was sent.
    @Test
    fun `a request this wallet sent is listed from its record once the feed is read to its end`() = runTest {
        stubSending()
        val onchain = ListEndpoint(PaykitBitcoin.onchainIdentifiers().first(), "bc1")
        val usdt = ListEndpoint(PaykitUsdtProfile.IDENTIFIER, "0xab")
        val now = Clock.System.now()
        val market = PaykitExchangeRate("100000", now.toEpochMilliseconds())
        val asked = listOf(PaykitAmount(PaykitAsset.BTC, 1_500uL), PaykitAmount(PaykitAsset.USD, 550uL)).flatMap {
            listOf(it to listOf(invoice, onchain), it to listOf(invoice, onchain, usdt), it to listOf(usdt))
        }
        for ((amount, endpoints) in asked) {
            for ((note, expiresAtMs) in listOf("Coffee" to 1_800_000_000_000L, "" to null)) {
                val name = "$amount, '$note', ${endpoints.size} ways"
                orders.save(emptyList())
                val price = PaykitRequestPrice.at(amount, endpoints.map { it.identifier }, market, now)
                val sent = sut.sendRequest(PAYER, price, note, expiresAtMs, endpoints)
                whenever(wallet.payeeActivity()).thenReturn(activityList(recordOfLastSent()))
                orders.save(emptyList())

                followFeedRead(more = true)
                assertEquals(emptyList(), orders.load(), "$name: what is still to be read can tell more")

                repeat(2) { followFeedRead() }
                val listed = orders.load().single()
                val expected = sent.copy(id = listed.id, createdAtMs = 5L, record = RECORD.toHex(), msgId = null)
                assertEquals(expected, listed, name)
            }
        }
        verify(wallet, times(asked.size * 2)).sendRequest(any(), any())
        verify(wallet, never()).confirmPayment(any(), anyOrNull())
        verify(wallet, never()).cancelSentRequest(any(), anyOrNull())
        assertEquals(1, sut.sentRequests().size)
    }

    @Test
    fun `a request from an older backup isn't told expired before its record is loaded`() = runTest {
        stubSending()
        val sent = sut.sendRequest(PAYER, bitcoin(1_500uL), "coffee", expiresAtMs = 1_000L, listOf(invoice))
        val record = recordOfLastSent()
        suspend fun unloaded() = sut.sentRequests().map { it.isRecordUnloaded }

        whenever(wallet.payeeActivity()).thenReturn(activityList(notLoaded = 1uL))
        sut.expireReads()
        assertEquals(listOf(true), unloaded())
        orders.save(listOf(sent.copy(expiresAtMs = null)))
        assertEquals(listOf(false), unloaded(), "It never expires")
        orders.save(listOf(sent.copy(status = PaykitSentRequest.Status.DECLINED)))
        assertEquals(listOf(false), unloaded(), "It has its answer")
        orders.save(listOf(sent.copy(frequency = SubscriptionFrequency.MONTHLY)))
        assertEquals(listOf(false), unloaded(), "The record of a subscription never moves")
        orders.save(listOf(sent))

        whenever(wallet.payeeActivity()).thenReturn(activityList(record, notLoaded = 1uL))
        sut.expireReads()
        assertEquals(listOf(false), unloaded(), "Its record is here, and says that nobody paid")
        whenever(wallet.payeeActivity()).thenReturn(activityList())
        sut.expireReads()
        assertEquals(listOf(false), unloaded(), "Nothing is left to load")

        val changes = changesSeen()
        whenever(wallet.payeeActivity()).thenReturn(activityList(record.copy(status = PayeeStatus.RECEIPTED)))
        assertEquals(0, sut.showLoaded(wallet, missing = 1))
        assertEquals(listOf(PaykitSentRequest.Status.PAID), sut.sentRequests().map { it.status })
        assertTrue(changes.isNotEmpty())
    }

    /** No later read gets over it, so nothing has it read again, and what a list shows beside it still shows. */
    @Test
    fun `a damaged file of the sent requests gives the lists none, and stays as it is`() = runTest {
        sut = createSut(ioDispatcher = UnconfinedTestDispatcher(testScheduler))
        val file = File(folder.root, "sent.json").apply { writeText("damaged") }
        val changes = changesSeen()

        assertEquals(emptyList(), sut.sentForLists().requests)
        assertFailsWith<SerializationException>("Whoever counts on them hears of it") { sut.sentRequests() }
        advanceTimeBy(5.minutes)
        assertEquals(0, changes.size)
        assertEquals("damaged", file.readText())
    }

    /** A list that failed is read again once a moment came, which here would go on without end. */
    @Test
    fun `a damaged file isn't read again and again once a request expired`() = runTest {
        val clock = object : Clock {
            override fun now() = Instant.fromEpochMilliseconds(testScheduler.currentTime)
        }
        sut = createSut(ioDispatcher = UnconfinedTestDispatcher(testScheduler), clock = clock)
        val expiring = listOf(60_000uL, 180_000uL).mapIndexed { index, expiresAtMs ->
            request((index + 1).toByte(), OneTimeRequestStatus.OPEN, expiresAtMs = expiresAtMs)
        }
        whenever(wallet.requests()).thenReturn(requestList(*expiring.toTypedArray()))
        File(folder.root, "sent.json").writeText("damaged")
        val changes = changesSeen()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            sut.changes.onStart { emit(Unit) }.collect {
                sut.incomingRequests()
                sut.sentForLists()
            }
        }

        advanceTimeBy(179.seconds)
        assertEquals(1, changes.size)
        advanceTimeBy(5.minutes)
        assertEquals(2, changes.size, "A later moment still counts")
    }

    /** No read of a wallet that another phone goes on with completes its list. */
    @Test
    fun `the lists of a paused wallet aren't read again and again once a request expired`() = runTest {
        val clock = object : Clock {
            override fun now() = Instant.fromEpochMilliseconds(testScheduler.currentTime)
        }
        sut = createSut(ioDispatcher = UnconfinedTestDispatcher(testScheduler), clock = clock)
        val expiring = request(1, OneTimeRequestStatus.OPEN, expiresAtMs = 60_000uL)
        whenever(wallet.requests()).thenReturn(requestList(expiring))
        val changes = changesSeen()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            sut.changes.onStart { emit(Unit) }.collect { runCatching { sut.incomingRequests() } }
        }
        whenever(wallet.requests()).thenReturn(requestList(complete = false))
        whenever(wallet.paused()).thenReturn(mock<WalletPause>())

        advanceTimeBy(5.minutes)
        assertEquals(1, changes.size)
    }

    /** Its record is looked for only when it is past its expiry as the read begins, so the next read does. */
    @Test
    fun `a sent request that expires while the list is read isn't told expired before the next read`() = runTest {
        var nowMs = 0L
        val clock = object : Clock {
            override fun now() = Instant.fromEpochMilliseconds(nowMs)
        }
        sut = createSut(ioDispatcher = UnconfinedTestDispatcher(testScheduler), clock = clock)
        stubSending()
        sut.sendRequest(PAYER, bitcoin(1_500uL), "coffee", expiresAtMs = 1_000L, listOf(invoice))
        whenever(wallet.payeeActivity()).thenReturn(activityList(notLoaded = 1uL))
        whenever(wallet.blockedCounterparties()).thenAnswer {
            nowMs = 1_000
            emptyList<ByteArray>()
        }
        sut.expireReads()
        val changes = changesSeen()

        val read = sut.sentForLists()
        assertEquals(0L, read.atMs)
        assertEquals(listOf(true), read.requests.map { it.isRecordUnloaded })
        runCurrent()
        assertEquals(1, changes.size)
        assertEquals(listOf(true), sut.sentRequests().map { it.isRecordUnloaded }, "Its record is still to load")
        whenever(wallet.payeeActivity()).thenReturn(activityList())
        sut.expireReads()
        assertEquals(listOf(false), sut.sentRequests().map { it.isRecordUnloaded })
    }

    @Test
    fun `a sent request is read again as it expires though the clock was put right during the read before`() = runTest {
        var aheadMs = 100_000L
        val clock = object : Clock {
            override fun now() = Instant.fromEpochMilliseconds(testScheduler.currentTime + aheadMs)
        }
        sut = createSut(ioDispatcher = UnconfinedTestDispatcher(testScheduler), clock = clock)
        val open = PaykitSentRequest("open", PAYER, 1uL, "", createdAtMs = 0, expiresAtMs = 60_000)
        orders.save(listOf(open.copy(status = PaykitSentRequest.Status.REQUESTED)))
        whenever(wallet.blockedCounterparties()).thenAnswer {
            aheadMs = 0L
            emptyList<ByteArray>()
        }
        val changes = changesSeen()

        assertEquals(0L, sut.sentForLists().atMs)
        advanceTimeBy(60.seconds)
        assertTrue(changes.isEmpty())
        runCurrent()

        assertEquals(1, changes.size)
        assertEquals(60_000L, sut.sentForLists().atMs)
    }

    @Test
    fun `an answer that comes while the records are read counts for the sent requests`() = runTest {
        stubSending()
        val sent = sut.sendRequest(PAYER, bitcoin(1_500uL), "coffee", expiresAtMs = 1_000L, listOf(invoice))
        val record = recordOfLastSent()
        whenever(wallet.payeeActivity()).doSuspendableAnswer {
            orders.save(listOf(sent.copy(status = PaykitSentRequest.Status.ACCEPTED)))
            activityList(record, notLoaded = 1uL)
        }
        sut.expireReads()

        assertEquals(listOf(PaykitSentRequest.Status.ACCEPTED), sut.sentRequests().map { it.status })
    }

    @Test
    fun `older payments are loading as long as one of the lists misses some`() = runTest {
        val lists = listOf(
            Triple(requestList(), activityList(), false),
            Triple(requestList(notLoaded = 2uL), activityList(), true),
            Triple(requestList(), activityList(notLoaded = 1uL), true),
            Triple(requestList(leftOut = 1uL), activityList(leftOut = 1uL), false),
        )
        for ((requests, activity, isLoading) in lists) {
            whenever(wallet.requests()).thenReturn(requests)
            whenever(wallet.payeeActivity()).thenReturn(activity)
            sut.expireReads()

            assertEquals(isLoading, sut.isHistoryLoading())
        }
    }

    /** A list without any payment shows that it is loading until that is told. */
    @Test
    fun `whether older payments are still to load is asked again after a while when it can't be told`() = runTest {
        sut = createSut(ioDispatcher = UnconfinedTestDispatcher(testScheduler))
        val changes = changesSeen()
        whenever(wallet.requests()).thenReturn(requestList())
        whenever(wallet.payeeActivity()).thenAnswer { throw WalletException.RetryLater(failure("transport")) }

        assertFailsWith<WalletException.RetryLater> { sut.isHistoryLoading() }
        assertEquals(0, changes.size)
        advanceTimeBy(31.seconds)
        assertEquals(1, changes.size)
    }

    @Test
    fun `older payments that can't be loaded don't stay loading, unless a later update brings one`() = runTest {
        whenever(wallet.requests()).thenReturn(requestList(notLoaded = 2uL))
        whenever(wallet.payeeActivity()).thenReturn(activityList())
        sut.expireReads()
        assertTrue(sut.isHistoryLoading())
        val changes = changesSeen()

        assertEquals(2, sut.showLoaded(wallet, missing = 2))
        assertEquals(0, changes.size, "Nothing new to show")
        repeat(2) { sut.onHistoryUpdated(wallet, isStalled = true) }
        assertFalse(sut.isHistoryLoading())
        assertEquals(1, changes.size, "The screens are told once")

        sut.onHistoryUpdated(wallet, isStalled = false)
        assertTrue(sut.isHistoryLoading())
        sut.onHistoryUpdated(wallet, isStalled = true)
        sut.onReset()
        assertTrue(sut.isHistoryLoading(), "The wallet opens anew")
    }

    @Test
    fun `a sent request is told neither failed nor expired while the records aren't all listed`() = runTest {
        val unclear = PaykitSentRequest("unclear", PAYER, 1uL, "coffee", 0L, invoice = "lnbc")
        val overdue = unclear.copy(
            id = "overdue",
            requestHash = HASH.toHex(),
            status = PaykitSentRequest.Status.REQUESTED,
            expiresAtMs = 1L,
        )
        suspend fun sent() = sut.sentRequests().associate { it.id to (it.status to it.isRecordUnloaded) }
        orders.save(listOf(unclear, overdue))
        whenever(wallet.payeeActivity()).thenReturn(activityList(sold(), complete = false))
        followFeedRead()
        val waiting = mapOf(
            "unclear" to (PaykitSentRequest.Status.SENDING to false),
            "overdue" to (PaykitSentRequest.Status.REQUESTED to true),
        )
        assertEquals(waiting, sent())

        whenever(wallet.payeeActivity()).thenReturn(activityList(sold()))
        followFeedRead()
        val decided = mapOf(
            "unclear" to (PaykitSentRequest.Status.FAILED to false),
            "overdue" to (PaykitSentRequest.Status.REQUESTED to false),
        )
        assertEquals(decided, sent())
    }

    /** Its order follows the record only later, and a record Paykit can't open may be any request's. */
    @Test
    fun `a sent request expires only once no record of it can say that it was answered`() = runTest {
        val once = PaykitSentRequest(
            id = "once",
            payer = PAYER,
            sats = 1uL,
            note = "coffee",
            createdAtMs = 0L,
            expiresAtMs = 1_000L,
            requestHash = HASH.toHex(),
            status = PaykitSentRequest.Status.REQUESTED,
        )
        for (order in listOf(once, once.copy(id = "monthly", frequency = SubscriptionFrequency.MONTHLY))) {
            orders.save(listOf(order))
            val reads = listOf(
                activityList(leftOut = 1uL) to true,
                activityList(payee(PayeeStatus.PROOF_RECEIVED)) to true,
                activityList(payee(PayeeStatus.RECEIPTED), leftOut = 1uL) to true,
                activityList(payee(PayeeStatus.REQUESTED), complete = false) to true,
                activityList(payee(PayeeStatus.REQUESTED), leftOut = 1uL, notLoaded = 1uL) to false,
                activityList(notLoaded = 1uL) to (order.frequency == null),
                activityList() to false,
            )
            reads.forEachIndexed { index, (activity, isWaiting) ->
                // Each as the first one, as one that had expired stays so.
                sut = createSut()
                whenever(wallet.payeeActivity()).thenReturn(activity)
                val request = sut.sentRequests().single()
                assertEquals(isWaiting, request.isRecordUnloaded, "${order.id}, read $index")
            }
        }
    }

    @Test
    fun `a sent request that had expired stays so until its record says that it was answered`() = runTest {
        val once = PaykitSentRequest(
            id = "once",
            payer = PAYER,
            sats = 1uL,
            note = "coffee",
            createdAtMs = 0L,
            expiresAtMs = 1_000L,
            requestHash = HASH.toHex(),
            status = PaykitSentRequest.Status.REQUESTED,
        )
        for (order in listOf(once, once.copy(id = "monthly", frequency = SubscriptionFrequency.MONTHLY))) {
            sut = createSut()
            orders.save(listOf(order))
            val requested = payee(PayeeStatus.REQUESTED)
            val reads = listOf(
                activityList(leftOut = 1uL) to true,
                activityList(requested) to false,
                activityList(leftOut = 1uL) to false,
                activityList(complete = false) to false,
                activityList(requested, complete = false) to false,
                activityList(notLoaded = 1uL) to false,
                activityList(payee(PayeeStatus.PROOF_RECEIVED), leftOut = 1uL) to true,
                activityList(leftOut = 1uL) to true,
            )
            reads.forEachIndexed { index, (activity, isWaiting) ->
                whenever(wallet.payeeActivity()).thenReturn(activity)
                sut.expireReads()
                val request = sut.sentRequests().single()
                assertEquals(isWaiting, request.isRecordUnloaded, "${order.id}, read $index")
            }
        }
    }

    /** Before its deadline nothing asks for its record, so a clock that is right again changes nothing kept of it. */
    @Test
    fun `a sent request read by a clock that was ahead isn't expired by that once its deadline comes`() = runTest {
        var nowMs = 0L
        val clock = object : Clock {
            override fun now() = Instant.fromEpochMilliseconds(nowMs)
        }
        val once = PaykitSentRequest(
            id = "once",
            payer = PAYER,
            sats = 1uL,
            note = "coffee",
            createdAtMs = 0L,
            expiresAtMs = 1_000L,
            requestHash = HASH.toHex(),
            status = PaykitSentRequest.Status.REQUESTED,
        )
        for (order in listOf(once, once.copy(id = "monthly", frequency = SubscriptionFrequency.MONTHLY))) {
            sut = createSut(clock = clock)
            orders.save(listOf(order))
            suspend fun isUnloaded(atMs: Long, activity: PayeeActivityList): Boolean {
                nowMs = atMs
                whenever(wallet.payeeActivity()).thenReturn(activity)
                sut.expireReads()
                return sut.sentRequests().single().isRecordUnloaded
            }
            val requested = activityList(payee(PayeeStatus.REQUESTED))
            assertFalse(isUnloaded(atMs = 2_000L, requested), order.id)
            assertFalse(isUnloaded(atMs = 500L, requested), order.id)

            assertTrue(isUnloaded(atMs = 1_000L, activityList(leftOut = 1uL)), order.id)

            assertFalse(isUnloaded(atMs = 1_000L, requested), order.id)
            assertFalse(isUnloaded(atMs = 1_000L, activityList(leftOut = 1uL)), order.id)
        }
    }

    /** As when the app was closed right after Paykit had it: the payer may have answered it since. */
    @Test
    fun `a sent request whose send ended unclear expires only once that is settled`() = runTest {
        val once = PaykitSentRequest(
            id = "once",
            payer = PAYER,
            sats = 1uL,
            note = "coffee",
            createdAtMs = 0L,
            expiresAtMs = 1_000L,
        )
        for (order in listOf(once, once.copy(id = "monthly", frequency = SubscriptionFrequency.MONTHLY))) {
            orders.save(listOf(order))
            whenever(wallet.payeeActivity()).thenReturn(activityList())
            sut.expireReads()
            assertTrue(sut.sentRequests().single().isRecordUnloaded, order.id)

            orders.save(listOf(order.neverSent()))
            sut.expireReads()
            assertFalse(sut.sentRequests().single().isRecordUnloaded, order.id)
        }
    }

    // As from the backup of an iPhone, which keeps one whose send ended unclear.
    @Test
    fun `an unclear send isn't told failed while its record may still be to load`() = runTest {
        val day = 86_400_000L
        val now = Clock.System.now().toEpochMilliseconds()
        val order = PaykitSentRequest("unclear", PAYER, 1uL, "coffee", now - 40 * day, invoice = "lnbc")
        val monthly = order.copy(frequency = SubscriptionFrequency.MONTHLY)
        val sending = PaykitSentRequest.Status.SENDING
        val failed = PaykitSentRequest.Status.FAILED
        val cases = listOf(
            order to sending,
            order.copy(expiresAtMs = now - 35 * day) to sending,
            order.copy(expiresAtMs = now + day) to failed,
            monthly to failed,
        )
        for ((unclear, expected) in cases) {
            orders.save(listOf(unclear))
            whenever(wallet.payeeActivity()).thenReturn(activityList(notLoaded = 1uL))
            followFeedRead()
            assertEquals(listOf(expected), orders.load().map { it.status }, "$unclear")

            whenever(wallet.payeeActivity()).thenReturn(activityList())
            followFeedRead()
            assertEquals(listOf(failed), orders.load().map { it.status }, "$unclear")
        }
    }

    /** The order of a request that went out, as after the app was closed before it knew that. */
    private fun PaykitSentRequest.asUnclear() =
        copy(requestHash = null, msgId = null, status = PaykitSentRequest.Status.SENDING)

    // The order of the wallet backup, of another phone, and the one listed from Paykit's record have IDs of their own.
    @Test
    fun `a request is listed once whoever brings its order`() = runTest {
        stubSending()
        val sent = sendCoffee()
        whenever(wallet.payeeActivity()).thenReturn(activityList(recordOfLastSent()))
        val copies = listOf(sent.id, "other phone").mapNotNull { PaykitBackedUpRequest.of(sent)?.toOrder(it) }

        orders.save(emptyList())
        sut.restore(copies, wallet)
        assertEquals(listOf(sent.id), orders.load().map { it.id }, "Two phones backed it up")
        followFeedRead()
        assertEquals(listOf(sent.id), orders.load().map { it.id }, "Its own order is there")

        orders.save(emptyList())
        followFeedRead()
        val listed = orders.load()
        assertEquals(listOf(HASH.toHex()), listed.map { it.requestHash })
        sut.restore(copies, wallet)
        assertEquals(listed, orders.load(), "The backup came after the record")
    }

    // Another phone was restored and listed it from its record, under an ID of its own and with the note as the record
    // has it.
    @Test
    fun `a backup's copy tells that an unclear send went out`() = runTest {
        stubSending()
        val onchain = ListEndpoint(PaykitBitcoin.onchainIdentifiers().first(), "bc1")
        for (note in listOf("Coffee", "", "bitkit-0a1b2c3d")) {
            orders.save(emptyList())
            val sent = sut.sendRequest(PAYER, bitcoin(1_500uL), note, 1_800_000_000_000L, listOf(invoice, onchain))
            val record = recordOfLastSent()
            whenever(wallet.payeeActivity()).thenReturn(activityList(record))
            val unclear = sent.asUnclear()
            val listed = checkNotNull(PaykitSentRequest.ofOwn(record))
            val copy = checkNotNull(PaykitBackedUpRequest.of(listed)?.toOrder("other phone"))

            orders.save(listOf(unclear))
            sut.restore(listOf(copy), wallet)
            val linked = unclear.copy(requestHash = sent.requestHash, status = sent.status)
            assertEquals(listOf(linked), orders.load(), note)
            followFeedRead()
            assertEquals(listOf(sent.id to sent.requestHash), orders.load().map { it.id to it.requestHash }, note)
            assertEquals(listOf(PaykitSentRequest.Status.REQUESTED), orders.load().map { it.status }, note)

            val others = listOf(
                "either could be it" to listOf(unclear, unclear.copy(id = "twin")),
                "another request" to listOf(unclear.copy(note = "Tea")),
                "another USDT amount" to listOf(unclear.copy(usdtUnits = 1uL)),
            )
            for ((name, saved) in others) {
                orders.save(saved)
                sut.restore(listOf(copy), wallet)
                assertEquals(saved + copy, orders.load(), name)
            }
        }
    }

    // One phone listed it from Paykit's record, which doesn't have what the other phone learned besides.
    @Test
    fun `a backup's copy adds what only it knows of a request`() = runTest {
        stubSending()
        val sent = sendCoffee()
        val usdt = PaykitUsdtReceived(transfer = "0xab:1", units = 1uL, receivedAtMs = 5L)
        val failed = sent.copy(status = PaykitSentRequest.Status.FAILED)
        val paid = sent.copy(
            status = PaykitSentRequest.Status.PAID,
            paidWith = PaykitMethodAttempt.Rail.LIGHTNING,
            paidAtMs = 1_000L,
        )
        val credited = sent.copy(
            status = PaykitSentRequest.Status.PAID,
            receiptMsgId = "receipt",
            usdtReceived = usdt,
        )
        // A proof named the same transfer for another request, which it doesn't pay.
        val uncredited = sent.copy(
            id = "uncredited",
            createdAtMs = 0L,
            requestHash = "09",
            status = PaykitSentRequest.Status.PROOF_RECEIVED,
            usdtUnits = 2uL,
            usdtReceived = usdt,
        )
        assertEquals(PaykitSentRequest.UsdtResult.UNDERPAID, uncredited.usdtResult)
        val verified = PaykitSentRequest.UsdtResult.VERIFIED
        for (id in listOf(sent.id, "other phone")) {
            fun restored(known: PaykitSentRequest): PaykitSentRequest {
                val receipt = known.receiptMsgId
                    ?.let { PaykitReceipt(listOf(usdt.transfer), it, PaykitReceiptStatus.SENT) }
                // A backup's receipts are restored before its requests.
                receipt?.let { receipts.add(checkNotNull(it.msgId), it.payments) }
                sut.restore(listOf(checkNotNull(PaykitBackedUpRequest.of(known, receipt)?.toOrder(id))), wallet)
                return orders.load().last()
            }
            whenever(wallet.payeeActivity()).thenReturn(activityList(recordOfLastSent()))
            orders.save(listOf(sent))
            assertEquals(sent, restored(sent), id)
            assertEquals(failed, restored(failed), id)
            followFeedRead()
            val statuses = orders.load().map { it.status }
            assertEquals(listOf(PaykitSentRequest.Status.FAILED), statuses, "Its record still reads requested")

            orders.save(listOf(sent))
            assertEquals(paid, restored(paid), id)
            val other = paid.copy(paidWith = PaykitMethodAttempt.Rail.ONCHAIN, paidAtMs = 2_000L)
            assertEquals(paid, restored(other), "What is known here stays")

            whenever(wallet.payeeActivity()).thenReturn(activityList())
            orders.save(listOf(sent))
            assertEquals(credited, restored(credited), id)
            followFeedRead()
            val shown = orders.load().map { it.status to it.usdtResult }
            val expected = listOf(PaykitSentRequest.Status.PAID to verified)
            assertEquals(expected, shown, "Paykit has no record of it on this phone")

            // One transfer shows with one request only, the one it was credited to, whichever is here first.
            orders.save(listOf(uncredited, sent))
            restored(credited)
            assertEquals(listOf(null, verified), orders.load().map { it.usdtResult }, id)
            assertEquals(listOf(uncredited.status, credited.status), orders.load().map { it.status }, id)
            orders.save(listOf(credited))
            sut.restore(listOf(uncredited), wallet)
            assertEquals(listOf(verified, null), orders.load().map { it.usdtResult }, id)
            assertEquals(listOf(credited.status, uncredited.status), orders.load().map { it.status }, id)
        }
    }

    // Paykit's records on a restored wallet can be older than the wallet backup.
    @Test
    fun `a request restored as paid stays paid while its record doesn't say so`() = runTest {
        stubSending()
        val paid = sendCoffee().copy(status = PaykitSentRequest.Status.PAID)
        val copy = checkNotNull(PaykitBackedUpRequest.of(paid)?.toOrder("backup"))
        for (status in listOf(PayeeStatus.REQUESTED, PayeeStatus.ACCEPTED, PayeeStatus.PROOF_RECEIVED)) {
            whenever(wallet.payeeActivity()).thenReturn(activityList(recordOfLastSent(status)))
            orders.save(emptyList())
            sut.restore(listOf(copy), wallet)

            repeat(2) { followFeedRead() }

            assertEquals(listOf(paid.status), orders.load().map { it.status }, "$status")
        }
    }

    // Its record reads requested on every phone, though nobody can pay it any more.
    @Test
    fun `a request that ended with its app is canceled after a restore, whichever comes first`() = runTest {
        stubSending()
        whenever(wallet.appId()).thenReturn(byteArrayOf(1, 2))
        val sent = sendCoffee()
        whenever(wallet.payeeActivity()).thenReturn(activityList(recordOfLastSent()))
        sut.onAppRemoved("0102", wallet)
        val canceled = PaykitSentRequest.Status.CANCELLED
        val copy = checkNotNull(PaykitBackedUpRequest.of(orders.load().single())?.toOrder("backup"))
        for (isReadFirst in listOf(true, false)) {
            orders.save(emptyList())
            if (isReadFirst) followFeedRead()
            val listed = List(if (isReadFirst) 1 else 0) { PaykitSentRequest.Status.REQUESTED }
            assertEquals(listed, orders.load().map { it.status })

            sut.restore(listOf(copy), wallet)
            assertEquals(listOf(canceled), orders.load().map { it.status }, "Read first: $isReadFirst")
            followFeedRead()
            assertEquals(listOf(canceled), orders.load().map { it.status }, "Read first: $isReadFirst")
        }

        // What the payer did counts more, whether this phone knows of it before or after.
        val answered = listOf(
            PaykitSentRequest.Status.ACCEPTED,
            PaykitSentRequest.Status.PROOF_RECEIVED,
            PaykitSentRequest.Status.PAID,
        )
        for (status in answered) {
            orders.save(listOf(sent.copy(status = status)))
            sut.restore(listOf(copy), wallet)
            assertEquals(listOf(status), orders.load().map { it.status })
        }
        orders.save(listOf(copy))
        whenever(wallet.payeeActivity()).thenReturn(activityList(recordOfLastSent(PayeeStatus.ACCEPTED)))
        followFeedRead()
        assertEquals(listOf(PaykitSentRequest.Status.ACCEPTED), orders.load().map { it.status })
    }

    // The older of two backups can have a request as still being sent. Its message is on the phone that sent it.
    @Test
    fun `a request restored as being sent ends as another backup says, whichever comes first`() = runTest {
        stubSending()
        val sent = sendCoffee()
        val sending = PaykitSentRequest.Status.SENDING
        whenever(wallet.payeeActivity()).thenReturn(activityList(recordOfLastSent()))
        fun copy(status: PaykitSentRequest.Status) =
            checkNotNull(PaykitBackedUpRequest.of(sent.copy(status = status))?.toOrder("backup"))
        for (status in listOf(PaykitSentRequest.Status.FAILED, PaykitSentRequest.Status.CANCELLED)) {
            for (copies in listOf(listOf(sending, status), listOf(status, sending))) {
                orders.save(emptyList())

                copies.forEach { sut.restore(listOf(copy(it)), wallet) }
                assertEquals(listOf(status), orders.load().map { it.status }, "$copies")
                followFeedRead()
                assertEquals(listOf(status), orders.load().map { it.status }, "$copies")
            }

            // How the send of one from this phone ended is known here.
            orders.save(listOf(sent.copy(status = sending)))
            assertEquals("msg", orders.load().single().msgId)
            sut.restore(listOf(copy(status)), wallet)
            assertEquals(listOf(sending), orders.load().map { it.status })
        }
    }

    // Two requests that take USDT alone have the same address, and without an expiry nothing tells them apart.
    @Test
    fun `a request that never went out hides no later one of the same terms`() = runTest {
        stubSending()
        val price = PaykitRequestPrice(PaykitAmount(PaykitAsset.USD, 550uL), emptyList())
        val usdtOnly = listOf(ListEndpoint(PaykitUsdtProfile.IDENTIFIER, "0xab"))
        val sent = sut.sendRequest(PAYER, price, "coffee", null, usdtOnly)
        whenever(wallet.payeeActivity()).thenReturn(activityList(recordOfLastSent()))
        orders.save(listOf(sent.asUnclear().neverSent()))

        followFeedRead()

        assertEquals(listOf(null, sent.requestHash), orders.load().map { it.requestHash })
        val statuses = listOf(PaykitSentRequest.Status.FAILED, PaykitSentRequest.Status.REQUESTED)
        assertEquals(statuses, orders.load().map { it.status })
    }

    // Paykit can answer once and for all that a payment isn't credited, so what it found then is told only then.
    @Test
    fun `a request is listed before its payment is looked at`() = runTest {
        stubSending()
        val price = PaykitRequestPrice(PaykitAmount(PaykitAsset.USD, 550uL), emptyList())
        sut.sendRequest(PAYER, price, "", null, listOf(ListEndpoint(PaykitUsdtProfile.IDENTIFIER, "0xab")))
        val record = recordOfLastSent(PayeeStatus.PROOF_RECEIVED, attemptId = "a1")
        whenever(wallet.payeeActivity()).thenReturn(activityList(record))
        var listed: List<PaykitSentRequest>? = null
        whenever(wallet.confirmPayment(any(), anyOrNull())).doSuspendableAnswer {
            listed = orders.load()
            "receipt"
        }
        orders.save(emptyList())

        followFeedRead()

        assertEquals(listOf(HASH.toHex()), listed?.map { it.requestHash })
    }

    @Test
    fun `a paid request listed from its record reads paid, with its receipt`() = runTest {
        stubSending()
        sendCoffee()
        whenever(wallet.payeeActivity())
            .thenReturn(activityList(recordOfLastSent(PayeeStatus.RECEIPTED, attemptId = "a1")))
        whenever(wallet.paymentOutcomes()).thenReturn(emptyList())
        whenever(wallet.messageDelivery("receipt")).thenReturn(MessageDelivery.Accepted(1uL))
        nameReceipt(sut)
        orders.save(emptyList())

        repeat(3) { followFeedRead() }

        assertEquals(listOf(PaykitSentRequest.Status.PAID), orders.load().map { it.status })
        assertEquals(mapOf("txid" to PaykitReceiptStatus.SENT), receipts.statuses.first())
        verify(wallet, times(1)).confirmPayment(RECORD, null)
    }

    @Test
    fun `a payment without a proof shows on a request listed from its record`() = runTest {
        stubSending()
        val onchain = ListEndpoint(PaykitBitcoin.onchainIdentifiers().first(), "bc1")
        sut.sendRequest(PAYER, bitcoin(1uL), "coffee", null, listOf(onchain))
        whenever(wallet.payeeActivity()).thenReturn(activityList(recordOfLastSent()))
        val payment = PaykitOrderPayment(PaykitMethodAttempt.Rail.ONCHAIN, paidAtMs = 1_000L)
        whenever(orderPayments.find(any())).thenAnswer { call ->
            call.getArgument<List<PaykitSentRequest>>(0).associate { it.id to payment }
        }
        orders.save(emptyList())
        sut = createSut()
        followFeedRead(more = true)
        assertEquals(emptySet(), sut.receivedPaymentContacts().contactsForAddresses(listOf("bc1")))
        var changes = 0
        val told = launch(UnconfinedTestDispatcher(testScheduler)) { sut.changes.collect { changes++ } }

        followFeedRead()

        assertEquals(listOf<Long?>(1_000L), orders.load().map { it.paidAtMs })
        assertEquals(listOf(PaykitSentRequest.Status.PAID), orders.load().map { it.status })
        // Each change has the Activity rows of received payments looked at for their payers.
        assertEquals(setOf(PAYER), sut.receivedPaymentContacts().contactsForAddresses(listOf("bc1")))
        assertTrue(changes > 0)
        told.cancel()
    }

    @Test
    fun `only a request bitkit sent and can show is listed from its record`() = runTest {
        stubSending()
        val dollars = PaykitAmount(PaykitAsset.USD, 550uL)
        val price = PaykitRequestPrice(dollars, listOf(ConversionRate("btc", "0.00001")))
        sut.sendRequest(PAYER, price, "", null, listOf(invoice))
        val own = recordOfLastSent()
        val others = listOf(
            own.copy(label = "shop"),
            own.copy(requestHash = null),
            own.copy(destination = RequestDestination.Any),
            own.copy(amount = Amount("doge", "1")),
            own.copy(conversion = null),
            own.copy(destination = RequestDestination.Endpoints(emptyList())),
            own.copy(paymentDeadlineMs = 1_800_000_000_000uL),
            own.copy(
                amount = PaykitBitcoin.amount(1_500uL),
                proposalExpiresAtMs = 1_800_000_000_000uL,
                paymentDeadlineMs = 1_800_086_400_000uL,
            ),
        )
        others.forEachIndexed { index, record ->
            orders.save(emptyList())
            whenever(wallet.payeeActivity()).thenReturn(activityList(record))
            followFeedRead()
            assertEquals(emptyList(), orders.load(), "$index")
        }

        whenever(wallet.payeeActivity()).thenReturn(activityList(own, own))
        followFeedRead()
        assertEquals(listOf(HASH.toHex()), orders.load().map { it.requestHash })
    }

    // The order may still be linked to that record, or Paykit may be sending it right now.
    @Test
    fun `a record that may be of an unclear send gets no row of its own`() = runTest {
        val record = sold().copy(amount = PaykitBitcoin.amount(2uL))
        whenever(wallet.payeeActivity()).thenReturn(activityList(record))
        val unclear = PaykitSentRequest("id", PAYER, 1uL, "coffee", 0L, invoice = "lnbc")
        orders.save(listOf(unclear))
        sut.readFeedAs(receiveReport())

        sut.followOrders(wallet)
        assertEquals(listOf(unclear), orders.load())

        orders.save(listOf(unclear.neverSent()))
        sut.followOrders(wallet)
        assertEquals(listOf(null, HASH.toHex()), orders.load().map { it.requestHash }, "The record is of another one")
    }

    // Two requests that take USDT alone have the same address, so with the same note nothing else tells them apart.
    @Test
    fun `a record with another expiry is listed as another request`() = runTest {
        stubSending()
        val price = PaykitRequestPrice(PaykitAmount(PaykitAsset.USD, 550uL), emptyList())
        val expiresAtMs = 1_800_000_000_000L
        sut.sendRequest(PAYER, price, "coffee", expiresAtMs, listOf(ListEndpoint(PaykitUsdtProfile.IDENTIFIER, "0xab")))
        val unclear = orders.load().single().asUnclear()
        val expiries = listOf(
            expiresAtMs to true,
            // An order from the backup of an iPhone can be a millisecond off.
            expiresAtMs - 1 to true,
            expiresAtMs + 60_000 to false,
            null to false,
        )
        for ((expiry, isIts) in expiries) {
            val record = recordOfLastSent().copy(
                proposalExpiresAtMs = expiry?.toULong(),
                paymentDeadlineMs = expiry?.let { it.toULong() + 86_400_000uL },
            )
            whenever(wallet.payeeActivity()).thenReturn(activityList(record))
            orders.save(listOf(unclear))

            followFeedRead()

            val shown = orders.load().map { it.requestHash to it.status }
            val requested = HASH.toHex() to PaykitSentRequest.Status.REQUESTED
            val unsent = null to PaykitSentRequest.Status.FAILED
            assertEquals(if (isIts) listOf(requested) else listOf(unsent, requested), shown, "$expiry")
        }
    }

    @Test
    fun `a request to a blocked contact listed from its record stays hidden`() = runTest {
        stubSending()
        sendCoffee()
        whenever(wallet.payeeActivity()).thenReturn(activityList(recordOfLastSent()))
        whenever(wallet.blockedCounterparties()).thenReturn(listOf(PAYER_BYTES))
        orders.save(emptyList())

        followFeedRead()

        assertEquals(1, orders.load().size)
        assertEquals(emptyList(), sut.sentRequests())
    }

    @Test
    fun `a request being sent is left to its own send`() = runTest {
        orders.save(listOf(PaykitSentRequest("unclear", PAYER, 1uL, "coffee", 0L, invoice = "lnbc")))
        whenever(wallet.payeeActivity()).thenReturn(activityList(sold()))
        whenever(wallet.sendRequest(any(), any())).doSuspendableAnswer {
            // Nothing tells the two orders apart, so the record is the one of the send under way.
            sut.afterReceive(wallet)
            assertTrue(orders.load().all { it.requestHash == null && it.status == PaykitSentRequest.Status.SENDING })
            SentRequest("msg", MessageDelivery.Accepted(1uL), RequestId(PAYER_BYTES, HASH))
        }

        val sent = sendCoffee()
        sut.afterReceive(wallet)

        assertEquals(HASH.toHex(), sent.requestHash)
        val (unclear, kept) = orders.load()
        assertEquals(PaykitSentRequest.Status.FAILED, unclear.status)
        assertEquals(HASH.toHex(), kept.requestHash)
    }

    @Test
    fun `a request paid before its unclear send was decided stays paid`() = runTest {
        val order = PaykitSentRequest("id", PAYER, 1uL, "coffee", 0L, invoice = "lnbc")
        orders.save(listOf(order.copy(status = PaykitSentRequest.Status.PAID)))
        whenever(wallet.payeeActivity()).thenReturn(activityList(), activityList(sold()))

        sut.afterReceive(wallet)
        assertEquals(PaykitSentRequest.Status.PAID, orders.load().single().status)
        whenever(wallet.payeeActivity()).thenReturn(activityList(sold()))
        sut.afterReceive(wallet)

        assertEquals(PaykitSentRequest.Status.PAID, orders.load().single().status)
        assertEquals(RECORD.toHex(), orders.load().single().record)
    }

    @Test
    fun `a request paid to its own address without a proof reads paid, whatever its record says`() = runTest {
        val payment = PaykitOrderPayment(PaykitMethodAttempt.Rail.ONCHAIN, paidAtMs = 1_000L)
        orders.save(listOf(PaykitSentRequest("id", PAYER, 1uL, "", 0L, requestHash = HASH.toHex())))
        whenever(orderPayments.find(any())).thenReturn(mapOf("id" to payment), emptyMap())
        whenever(wallet.payeeActivity())
            .thenReturn(activityList(payee(PayeeStatus.ACCEPTED)), activityList(payee(PayeeStatus.CANCELLED)))
        val changes = changesSeen()

        sut.followOrders(wallet)
        sut.followOrders(wallet)

        val order = orders.load().single()
        assertEquals(PaykitSentRequest.Status.PAID, order.status)
        assertEquals(PaykitMethodAttempt.Rail.ONCHAIN, order.paidWith)
        assertEquals(1_000L, order.paidAtMs)
        assertEquals(1, changes.size)
    }

    @Test
    fun `a request paid without a proof is closed at the payer an hour later, once the feed is read whole`() = runTest {
        val paidAtMs = 1_000L
        val clock = mock<Clock> { on { now() } doReturn Instant.fromEpochMilliseconds(paidAtMs) }
        val sut = createSut(clock = clock)
        orders.save(listOf(paidOrder(paidAtMs)))
        whenever(wallet.payeeActivity()).thenReturn(activityList(payee(PayeeStatus.ACCEPTED)))
        sut.onSynced()
        sut.followOrders(wallet)
        verify(wallet, never()).cancelSentRequest(any(), anyOrNull())

        whenever(clock.now()).thenReturn(Instant.fromEpochMilliseconds(paidAtMs) + 1.hours)
        sut.onReset()
        sut.followOrders(wallet)
        verify(wallet, never()).cancelSentRequest(any(), anyOrNull())

        sut.onSynced()
        storeChanges = 0
        sut.followOrders(wallet)

        verify(wallet).cancelSentRequest(argThat { contentEquals(RECORD) }, eq("Paid outside Paykit"))
        assertTrue(storeChanges > 0, "The canceled request asks for a backup of the store")
        assertEquals(PaykitSentRequest.Status.PAID, orders.load().single().status)
        assertTrue(messagesLeft.isEmpty())

        val kept = WalletException.OutcomeUnknown(keptFailure())
        whenever(wallet.cancelSentRequest(any(), anyOrNull())).thenAnswer { throw kept }
        sut.followOrders(wallet)
        assertEquals(listOf(false), messagesLeft)
    }

    @Test
    fun `a paid request with a proof, an answer or a cancellation is not closed again`() = runTest {
        orders.save(listOf(paidOrder(paidAtMs = 1_000L)))
        sut.onSynced()
        val statuses = listOf(PayeeStatus.RECEIPTED, PayeeStatus.REJECTED, PayeeStatus.CANCELLED)

        statuses.forEach {
            whenever(wallet.payeeActivity()).thenReturn(activityList(payee(it)))
            sut.followOrders(wallet)
        }

        verify(wallet, never()).cancelSentRequest(any(), anyOrNull())
    }

    @Test
    fun `a second payment waits for the first, whose plan it never reads or clears`() = runTest {
        val first = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 1uL)
        val second = PaykitPaymentPlan(PaykitMethodAttempt.Rail.ONCHAIN, amountSats = 2uL)
        val seen = mutableListOf<PaykitPaymentPlan?>()

        listOf(
            async {
                stage.during(first) {
                    yield()
                    seen += stage.current
                }
            },
            async { stage.during(second) { seen += stage.current } },
        ).awaitAll()

        assertEquals(listOf<PaykitPaymentPlan?>(first, second), seen)
        assertNull(stage.current)
    }

    @Test
    fun `a payment waits for the one to another contact only until that began`() = runTest {
        val first = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 1uL, payee = PAYER)
        val second = PaykitPaymentPlan(PaykitMethodAttempt.Rail.ONCHAIN, amountSats = 2uL, payee = OTHER_PAYEE)
        val answers = List(2) { CompletableDeferred<Unit>() }
        val began = mutableListOf<Pair<PaykitPaymentPlan, String>>()
        val payments = listOf(first, second).zip(answers) { plan, answer ->
            backgroundScope.async { stage.during(plan, onBegan = { began += plan to it }) { answer.await() } }
        }
        runCurrent()
        assertEquals(first, stage.current)

        stage.began(first, "first")
        runCurrent()
        assertEquals(second, stage.current)

        // Neither what the first does from then on nor its answer is the second one's.
        stage.began(first, "late")
        answers[0].complete(Unit)
        runCurrent()
        assertEquals(second, stage.current)

        stage.began(second, "second")
        assertNull(stage.current)
        answers[1].complete(Unit)
        payments.awaitAll()
        assertEquals(listOf(first to "first", second to "second"), began)
    }

    @Test
    fun `a payment that begins only after its call ended isn't taken for the next one to the contact`() = runTest {
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 1uL, payee = PAYER)
        val began = mutableListOf<String>()
        stage.during(plan) {}

        stage.during(plan.copy(), onBegan = began::add) {
            stage.began(plan, "late")
            assertEquals(plan, stage.current)
        }

        assertEquals(emptyList(), began)
    }

    @Test
    fun `no payee is kept once the last payment to them ended or gave up its turn`() = runTest {
        fun plan(payee: String) = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 1uL, payee = payee)
        val answers = List(2) { CompletableDeferred<Unit>() }
        val first = backgroundScope.async {
            stage.during(plan(PAYER)) {
                stage.began("first")
                answers[0].await()
            }
        }
        val waiting = List(2) { backgroundScope.async { stage.during(plan(PAYER)) { answers[1].await() } } }
        val other = backgroundScope.async { runCatching { stage.during(plan(OTHER_PAYEE)) { error("refused") } } }
        runCurrent()
        assertTrue(other.isCompleted)
        assertEquals(setOf(PAYER), stage.payees)

        waiting[0].cancelAndJoin()
        answers[0].complete(Unit)
        first.await()
        runCurrent()
        assertEquals(setOf(PAYER), stage.payees)

        answers[1].complete(Unit)
        waiting[1].await()
        assertEquals(emptySet(), stage.payees)
    }

    @Test
    fun `a second payment to a contact waits until the first has its answer`() = runTest {
        val answer = CompletableDeferred<PaymentResult>()
        val asked = mutableListOf<RequestId>()
        whenever(wallet.payments()).thenReturn(emptyList())
        whenever(wallet.payRequest(any(), any())).doSuspendableAnswer {
            asked += it.getArgument<RequestId>(0)
            stage.began("attempt")
            answer.await()
        }
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
        val ids = listOf(HASH, HASH, OTHER_HASH).map { RequestId(PAYER_BYTES, it) }

        val payments = ids.map { id -> async { sut.pay(id, plan) }.also { runCurrent() } }

        assertEquals(ids.take(1), asked)
        answer.complete(pendingPayment())
        payments.awaitAll()
        // Paykit itself refuses a request that is paid or being paid already.
        assertEquals(ids.groupingBy { it }.eachCount(), asked.groupingBy { it }.eachCount())
    }

    @Test
    fun `a payment without a request goes while one to another contact waits for its answer`() = runTest {
        val answer = CompletableDeferred<PaymentResult>()
        var staged: PaykitPaymentPlan? = null
        whenever(wallet.payments()).thenReturn(emptyList())
        whenever(wallet.payRequest(any(), any())).doSuspendableAnswer {
            stage.began("first")
            answer.await()
        }
        whenever(wallet.payWithoutRequest(any(), any(), any())).doSuspendableAnswer {
            staged = stage.current
            stage.began("attempt")
            pendingPayment()
        }
        val sut = createSut(canPayWithoutRequest = true)
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
        val first = async { sut.pay(RequestId(PAYER_BYTES, HASH), plan) }
        runCurrent()

        val second = async { sut.payContact(OTHER_PAYEE, plan, reviewed.copy(isPublic = true)) { true }.result }
        runCurrent()

        assertTrue(second.isCompleted)
        assertEquals(pendingPayment().payResult(), second.await())
        assertEquals(OTHER_PAYEE, staged?.payee)
        assertFalse(first.isCompleted)
        answer.complete(pendingPayment())
        first.await()
    }

    @Test
    fun `how a payment ended is told once and as its own while one to another contact waits for its answer`() =
        runTest {
            val firstFailed: PaymentOutcome = PaymentOutcome.Failed("first", "no route")
            val secondPaid: PaymentOutcome = PaymentOutcome.Paid("second", "message")
            val told = mutableListOf<Pair<PaymentOutcome, Boolean>>()
            val effects = recordingEffects { outcome, isShown -> told += outcome to isShown }
            val sut = createSut(canPayWithoutRequest = true, effects = effects)
            val answers = List(2) { CompletableDeferred<PaymentResult>() }
            whenever(wallet.payments()).thenReturn(emptyList())
            whenever(wallet.payRequest(any(), any())).doSuspendableAnswer {
                stage.began("first")
                answers[0].await()
            }
            whenever(wallet.payWithoutRequest(any(), any(), any())).doSuspendableAnswer {
                stage.began("second")
                answers[1].await()
            }
            val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
            var isSecondShown = true
            val first = async { sut.pay(RequestId(PAYER_BYTES, HASH), plan) }
            runCurrent()
            val second = async { sut.payContact(OTHER_PAYEE, plan, reviewed) { isSecondShown } }
            runCurrent()

            // Each is left to its own screen, as long as that is open.
            sut.handleOutcomes(listOf(firstFailed), wallet)
            assertEquals(emptyList(), told)
            isSecondShown = false
            repeat(2) { sut.handleOutcomes(listOf(secondPaid), wallet) }
            assertEquals(listOf(secondPaid to false), told)
            answers[1].complete(PaymentResult(PaymentDecision.Outcome(secondPaid), emptyList()))
            runCurrent()
            assertEquals(true to false, second.isCompleted to first.isCompleted)
            assertEquals(listOf(secondPaid to false), told)

            answers[0].complete(PaymentResult(PaymentDecision.Outcome(firstFailed), emptyList()))
            first.await()
            assertEquals(listOf(secondPaid to false, firstFailed to true), told)
        }

    @Test
    fun `paying a contact without a request is unavailable while the gate is off`() = runTest {
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)

        assertFailsWith<PaykitRequestsError.PayWithoutRequestUnavailable> { sut.payContact(PAYER, plan) }
        assertFailsWith<PaykitRequestsError.PayWithoutRequestUnavailable> {
            sut.contactDestinations(PAYER, reviewed.amount, isPublic = false, isEntered = true)
        }
        verifyNoInteractions(wallet)
    }

    @Test
    fun `a contact is found however its key is written`() = runTest {
        val sut = createSut(
            canPayWithoutRequest = true,
            savedContacts = listOf(PAYER),
            listSenders = setOf(PAYER),
        )
        // Upper case, no prefix, and unused bits set in its last symbol.
        val written = PAYER.removePrefix("pubky").dropLast(1).uppercase() + "B"
        assertTrue(PubkyPublicKeyFormat.matches(PAYER, written))

        assertTrue(sut.isContact(written))
        assertTrue(sut.hasSentList(written))
        assertFalse(sut.isContact("no key"))
        assertFalse(sut.hasSentList("no key"))
    }

    @Test
    fun `a contact saved since the review isn't paid at its public details`() = runTest {
        val sut = createSut(canPayWithoutRequest = true, savedContacts = listOf(PAYER))
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
        val public = reviewed.copy(isPublic = true)
        whenever(wallet.payWithoutRequest(any(), any(), any()))
            .thenReturn(PaymentResult(PaymentDecision.Outcome(PaymentOutcome.Pending("attempt")), emptyList()))
        whenever(wallet.payments()).thenReturn(emptyList())

        whenever(wallet.contactDestinationPreview(any(), any(), any())).thenReturn(listOf(shown(reviewed)))
        val payment = sut.payContact(PAYER, plan, public) { true }
        assertEquals(PaykitPayResult.Refused("destination_changed"), payment.result)
        for (code in listOf("waiting_for_list", "no_destination", "transport")) {
            val refusal = WalletException.NotSent(failure(code))
            whenever(wallet.contactDestinationPreview(any(), any(), any())).thenAnswer { throw refusal }
            val refused = sut.payContact(PAYER, plan, public) { true }
            assertEquals(PaykitPayResult.Refused("destination_changed"), refused.result, code)
        }
        verify(wallet, never()).payWithoutRequest(any(), any(), any())

        // Its apps send no private lists, so the public details are the only ones it has.
        val noLists = WalletException.Permanent(failure("no_private_lists"))
        whenever(wallet.contactDestinationPreview(any(), any(), any())).thenAnswer { throw noLists }
        assertIs<PaykitPayResult.Outcome>(sut.payContact(PAYER, plan, public) { true }.result)
    }

    @Test
    fun `a read tells whose private payment lists it brought`() = runTest {
        fun message(kind: String) = WalletEvent(
            id = byteArrayOf(1),
            owners = emptyList(),
            data = WalletEventData.Inbox(
                InboxEvent.MessageReceived(
                    receipt = EntryReceipt(byteArrayOf(1), null, byteArrayOf(2), 1uL),
                    seq = 1uL,
                    kind = kind,
                    msgId = "m1",
                    sender = PAYER_BYTES,
                ),
            ),
        )
        val list = receiveReport(message("paykit.private_payment_list"))
        val remembered = mutableListOf<Triple<NativeWallet, Set<String>, Int?>>()
        onListsReceived = { of, senders -> remembered += Triple(of, senders, sut.receivedLists.value[PAYER]) }
        sut.onRead(wallet, receiveReport(message("paykit.payment_request")))
        assertEquals(emptyMap(), sut.receivedLists.value)

        repeat(2) { sut.onRead(wallet, list) }

        assertEquals(mapOf(PAYER to 2), sut.receivedLists.value)
        // Before whoever waits for the list hears of it.
        assertEquals(listOf(Triple(wallet, setOf(PAYER), null), Triple(wallet, setOf(PAYER), 1)), remembered)

        onListsReceived = { _, _ -> throw AppError("disk full") }
        assertEquals(PaykitFeedReadEnd.COMPLETE, sut.onRead(wallet, list))
        assertEquals(mapOf(PAYER to 3), sut.receivedLists.value)
    }

    @Test
    fun `a read tells that it brought a newer version of the identity's document`() = runTest {
        fun account(event: AccountEvent) = WalletEvent(byteArrayOf(1), emptyList(), WalletEventData.Account(event))
        val update = account(AccountEvent.IdentityUpdated(2uL))
        sut.onRead(wallet, receiveReport(account(AccountEvent.RenewalSeen)))
        sut.onRead(wallet, receiveReport())
        assertEquals(0, sut.identityUpdates.value)

        sut.onRead(wallet, receiveReport(update, account(AccountEvent.IdentityUpdated(3uL)), more = true))
        assertEquals(1, sut.identityUpdates.value)

        // Also by a read that a payment waits for.
        val report = receiveReport(update)
        whenever(wallet.receive()).thenReturn(report)
        sut.readFeed(wallet)
        assertEquals(2, sut.identityUpdates.value)
    }

    @Test
    fun `paying a contact pays the reviewed way with the plan staged and handles the outcome`() = runTest {
        val outcome = PaymentOutcome.Paid("attempt", "message")
        var staged: PaykitPaymentPlan? = null
        whenever(wallet.payWithoutRequest(any(), any(), any())).doSuspendableAnswer {
            staged = stage.current
            PaymentResult(PaymentDecision.Outcome(outcome), emptyList())
        }
        whenever(wallet.payments()).thenReturn(emptyList())
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)

        val result = createSut(canPayWithoutRequest = true).payContact(PAYER, plan)

        assertEquals(PaykitPayResult.Outcome(outcome), result)
        assertEquals(plan.copy(payee = PAYER, destination = reviewed), staged)
        assertNull(stage.current)
        verify(wallet).payWithoutRequest(
            payee = check { assertTrue(it.contentEquals(PAYER_BYTES)) },
            amount = eq(reviewed.amount),
            options = check { assertPays(reviewed, it) },
        )
        verify(wallet).acknowledgePaymentOutcome(outcome)
    }

    @Test
    fun `a second payment to a contact pays nothing while the first waits for its answer`() = runTest {
        val answers = stubContactPayments(CompletableDeferred(), CompletableDeferred())
        val sut = createSut(canPayWithoutRequest = true)
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
        val payments = List(2) { async { sut.payContact(PAYER, plan) } }
        runCurrent()

        answers.forEach { it.complete(pendingPayment()) }

        assertEquals(
            listOf(pendingPayment().payResult(), PaykitPayResult.Refused("earlier_payment_unanswered")),
            payments.awaitAll(),
        )
        verify(wallet).payWithoutRequest(any(), any(), any())
    }

    @Test
    fun `a second payment to a contact pays nothing while the first waits for its invoice`() = runTest {
        stubContactPayments(CompletableDeferred(pendingPayment()), CompletableDeferred(pendingPayment()))
        val lnurl = reviewed.copy(endpoint = PaykitBitcoin.LIGHTNING_LNURL, payload = "lnurl1pay")
        val invoice = CompletableDeferred<String>()
        whenever { rails.invoice(any(), any(), anyOrNull()) }.doSuspendableAnswer { invoice.await() }
        val sut = createSut(canPayWithoutRequest = true)
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
        val payments = List(2) { async { sut.payContact(PAYER, plan, lnurl) { true }.result } }
        runCurrent()

        invoice.complete("lnbcrt1")

        assertEquals(PaykitPayResult.Refused("earlier_payment_unanswered"), payments.awaitAll().last())
        verify(wallet).payWithoutRequest(any(), any(), any())
    }

    @Test
    fun `a contact can be paid again once the payment before was refused or failed`() = runTest {
        val refusal = WalletException.NotSent(failure("transport"))
        val paid = stubContactPayments(
            CompletableDeferred(PaymentResult(PaymentDecision.Error(refusal), emptyList())),
            CompletableDeferred<PaymentResult>().apply { completeExceptionally(refusal) },
            CompletableDeferred(pendingPayment()),
        )
        val sut = createSut(canPayWithoutRequest = true)
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)

        val results = paid.map { runCatching { sut.payContact(PAYER, plan) }.getOrNull() }

        assertEquals(listOf(PaykitPayResult.Refused("transport"), null, pendingPayment().payResult()), results)
    }

    @Test
    fun `a second payment to a contact pays nothing until the first has its answer, also once that went out`() =
        runTest {
            val answers = stubContactPayments(CompletableDeferred(), CompletableDeferred(pendingPayment()))
            val sut = createSut(canPayWithoutRequest = true)
            val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
            val first = async { sut.payContact(PAYER, plan) }
            runCurrent()
            sut.journal.begin(lightningAttempt().copy(state = PaykitMethodAttempt.State.PAID))
            stage.began("attempt")
            runCurrent()

            assertEquals(PaykitContactHold.UnderWay, sut.contactHold(PAYER))
            assertEquals(PaykitPayResult.Refused("earlier_payment_unanswered"), sut.payContact(PAYER, plan))

            answers[0].complete(pendingPayment())
            first.await()
            assertNull(sut.contactHold(PAYER))
            assertEquals(pendingPayment().payResult(), sut.payContact(PAYER, plan))
            verify(wallet, times(2)).payWithoutRequest(any(), any(), any())
        }

    @Test
    fun `a payment that its method made is told at once, and only once whatever Paykit answers`() = runTest {
        val unknown = WalletException.OutcomeUnknown(failure("timeout"))
        val answers = listOf<() -> PaymentDecision>(
            { PaymentDecision.Outcome(PaymentOutcome.Paid("attempt", "message")) },
            { PaymentDecision.Outcome(PaymentOutcome.PaidOutcomeUnwritten("attempt")) },
            { PaymentDecision.Error(unknown) },
            { PaymentDecision.Error(WalletException.NotSent(failure("transport"))) },
            { throw unknown },
            { error("the call ended early") },
        )
        var answer = answers.first()
        var answered = CompletableDeferred<Unit>()
        whenever(wallet.payments()).thenReturn(emptyList())
        whenever(wallet.payWithoutRequest(any(), any(), any())).doSuspendableAnswer {
            sut.journal.begin(lightningAttempt())
            stage.began("attempt")
            sut.journal.update("attempt") { it.copy(state = PaykitMethodAttempt.State.PAID) }
            answered.await()
            PaymentResult(answer(), emptyList())
        }
        for ((index, next) in answers.withIndex()) {
            for ((isShown, isAnsweredAtOnce) in listOf(true, false).flatMap { listOf(it to true, it to false) }) {
                val case = "Answer $index, shown: $isShown, at once: $isAnsweredAtOnce"
                listOf("outcomes.json", "journal.json", "checks.json").forEach { File(folder.root, it).delete() }
                val pending = PendingPaymentRepo()
                val told = mutableListOf<PaykitAppOutcomeEffects.Notice>()
                val effects = PaykitAppOutcomeEffects(
                    checks(),
                    linkContact = { _, _ -> },
                    notify = { notice, _ -> told += notice },
                    isToldByApp = pending::tellsEnd,
                    isToldPaid = pending::isToldPaid,
                    follow = pending::follow,
                )
                sut = createSut(canPayWithoutRequest = true, effects = effects)
                answer = next
                answered = CompletableDeferred()
                if (isAnsweredAtOnce) answered.complete(Unit)
                val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
                val payment = async { sut.payContact(PAYER, plan, reviewed) { isShown } }
                runCurrent()

                assertTrue(payment.isCompleted, case)
                val (result, attempt) = payment.await()
                assertEquals(PaykitPayResult.Outcome(PaymentOutcome.PaidUnreported("attempt")), result, case)
                assertEquals(PaykitMethodAttempt.State.PAID, attempt?.state, case)
                if (isShown) pending.showedEnd("attempt", isPaid = true)
                answered.complete(Unit)
                runCurrent()
                sut.handleOutcomes(listOf(PaymentOutcome.Paid("attempt", "message")), wallet)

                val expected = if (isShown) emptyList() else listOf(PaykitAppOutcomeEffects.Notice.CONTACT_PAID)
                assertEquals(expected, told, case)
                assertEquals(emptyList(), pending.leaveScreen(), case)
            }
        }
    }

    @Test
    fun `a payment told as its screen closed isn't told again by its answer`() = runTest {
        val pending = PendingPaymentRepo()
        val told = mutableListOf<PaykitAppOutcomeEffects.Notice>()
        val effects = PaykitAppOutcomeEffects(
            checks(),
            linkContact = { _, _ -> },
            notify = { notice, _ -> told += notice },
            isToldByApp = pending::tellsEnd,
            follow = pending::follow,
        )
        val sut = createSut(canPayWithoutRequest = true, effects = effects)
        val toldByClosing = mutableListOf<Boolean>()
        var closes = false
        whenever(wallet.payments()).thenReturn(emptyList())
        whenever(wallet.payWithoutRequest(any(), any(), any())).doSuspendableAnswer {
            sut.journal.begin(lightningAttempt())
            stage.began("attempt")
            PaymentResult(PaymentDecision.Outcome(PaymentOutcome.Paid("attempt", "message")), emptyList())
        }
        // The end was left to the screen by then, which closes before the payment is handed to it.
        whenever(wallet.acknowledgePaymentOutcome(any())).doSuspendableAnswer {
            sut.journal.update("attempt") { it.copy(state = PaykitMethodAttempt.State.PAID) }
            closes = true
        }
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
        sut.payContact(PAYER, plan, reviewed) {
            if (closes) toldByClosing += pending.leaveScreen()
            !closes
        }
        runCurrent()

        assertEquals(listOf(true), toldByClosing)
        assertEquals(emptyList(), told)
    }

    @Test
    fun `a payment that its method didn't make yet, or failed to, waits for Paykit's answer`() = runTest {
        for (state in listOf(PaykitMethodAttempt.State.SUBMITTING, PaykitMethodAttempt.State.FAILED)) {
            File(folder.root, "journal.json").delete()
            val answers = stubContactPayments(CompletableDeferred())
            val sut = createSut(canPayWithoutRequest = true)
            val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
            val payment = async { sut.payContact(PAYER, plan) }
            runCurrent()
            sut.journal.begin(lightningAttempt().copy(state = state))
            stage.began("attempt")
            runCurrent()
            assertFalse(payment.isCompleted, "$state")

            answers.single().complete(pendingPayment())

            assertEquals(pendingPayment().payResult(), payment.await(), "$state")
        }
    }

    @Test
    fun `a pending payment to one contact doesn't refuse one to another`() = runTest {
        val answers = stubContactPayments(CompletableDeferred(), CompletableDeferred())
        val sut = createSut(canPayWithoutRequest = true)
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
        val payments = listOf(PAYER, OTHER_PAYEE).map { async { sut.payContact(it, plan) } }
        runCurrent()

        answers.forEach { it.complete(pendingPayment()) }

        assertEquals(List(2) { pendingPayment().payResult() }, payments.awaitAll())
    }

    @Test
    fun `an open payment to a contact holds back another one after a restart until the user agrees`() = runTest {
        for (rail in PaykitMethodAttempt.Rail.entries) {
            File(folder.root, "journal.json").delete()
            journal().begin(contactAttempt().copy(rail = rail, usdtTransferId = "transfer"))
            val paid = mutableListOf<ByteArray>()
            whenever(wallet.payments()).thenReturn(emptyList())
            whenever(wallet.payWithoutRequest(any(), any(), any())).doSuspendableAnswer {
                paid += it.getArgument<ByteArray>(0)
                pendingPayment()
            }
            val sut = createSut(canPayWithoutRequest = true)

            assertEquals(PaykitContactHold.Open(payAgain("attempt")), sut.contactHold(PAYER), "$rail")
            val refused = PaykitPayResult.Refused("earlier_payment_unanswered")
            assertEquals(refused, sut.payContact(PAYER, byHand), "$rail")
            assertEquals(emptyList(), paid, "$rail")

            assertNull(sut.contactHold(OTHER_PAYEE), "$rail")
            assertEquals(pendingPayment().payResult(), sut.payContact(OTHER_PAYEE, byHand), "$rail")

            assertEquals(pendingPayment().payResult(), sut.payAgain(payAgain("attempt")), "$rail")
            assertEquals(2, paid.size, "$rail")
            assertEquals(setOf("attempt"), sut.openPayments().value, "The first is still looked up")
            assertEquals(PaykitContactHold.Open(payAgain("attempt")), sut.contactHold(PAYER), "Each one asks")
        }
    }

    @Test
    fun `a payment the app ended before it left holds back no other to the contact after a restart`() = runTest {
        val attempt = contactAttempt()
        val neverSent = listOf(
            attempt.copy(paymentHash = null),
            attempt.copy(awaitsLightningAdmission = true),
            attempt.copy(rail = PaykitMethodAttempt.Rail.ONCHAIN, isUnsent = true),
            attempt.copy(rail = PaykitMethodAttempt.Rail.USDT),
        )
        for (earlier in neverSent) {
            File(folder.root, "journal.json").delete()
            journal().begin(earlier)
            stubContactPayments(CompletableDeferred(pendingPayment()))
            val sut = createSut(canPayWithoutRequest = true)

            sut.journal.running.start("attempt")
            assertEquals(PaykitContactHold.UnderWay, sut.contactHold(PAYER), "$earlier")
            assertEquals(PaykitMethodAttempt.State.SUBMITTING, sut.journal.attempt("attempt")?.state, "$earlier")
            sut.journal.running.end("attempt")

            assertNull(sut.contactHold(PAYER), "$earlier")
            assertEquals(pendingPayment().payResult(), sut.payContact(PAYER, byHand), "$earlier")
            assertEquals(PaykitMethodAttempt.State.FAILED, sut.journal.attempt("attempt")?.state, "$earlier")
        }
    }

    @Test
    fun `a payment that can have left before the app ended holds back another one to the contact`() = runTest {
        val onchain = contactAttempt().copy(rail = PaykitMethodAttempt.Rail.ONCHAIN)
        val maybeSent = listOf(
            contactAttempt(),
            onchain,
            onchain.copy(isUnsent = true, txid = "ab"),
            // It can be out from an earlier send, as the hardware wallet signs it only once.
            onchain.copy(isUnsent = true, signedTransaction = signedTransaction("51" to 1_000uL)),
            contactAttempt().copy(rail = PaykitMethodAttempt.Rail.USDT, usdtTransferId = "transfer"),
        )
        for (earlier in maybeSent) {
            File(folder.root, "journal.json").delete()
            journal().begin(earlier)
            val sut = createSut(canPayWithoutRequest = true)

            assertEquals(PaykitContactHold.Open(payAgain("attempt")), sut.contactHold(PAYER), "$earlier")
            val refused = PaykitPayResult.Refused("earlier_payment_unanswered")
            assertEquals(refused, sut.payContact(PAYER, byHand), "$earlier")
            assertEquals(PaykitMethodAttempt.State.SUBMITTING, sut.journal.attempt("attempt")?.state, "$earlier")
        }
        verify(wallet, never()).payWithoutRequest(any(), any(), any())
    }

    private fun payAgain(vararg attemptIds: String) =
        PaykitPayAgain(OWN_BYTES.toHex(), PAYER_BYTES.toHex(), attemptIds.toSet())

    private suspend fun PaykitWalletRequests.payAgain(
        asked: PaykitPayAgain,
        isAgreed: Boolean = true,
        plan: PaykitPaymentPlan = byHand,
        destination: PaykitDestination = reviewed,
    ): PaykitPayResult {
        val screen = object : PaykitPaymentScreen {
            override val payAgain = asked.copy(isAgreed = isAgreed)
            override fun isShown() = true
        }
        return payContact(PAYER, plan, destination, screen).result
    }

    @Test
    fun `what the user agreed to holds for the payer, the contact and the open payments it names only`() = runTest {
        stubContactPayments(CompletableDeferred(pendingPayment()))
        val sut = createSut(canPayWithoutRequest = true)
        sut.journal.begin(contactAttempt())
        val other = ByteArray(32) { 9 }.toHex()
        val others = listOf(
            payAgain(),
            payAgain("other"),
            payAgain("attempt").copy(payer = other),
            payAgain("attempt").copy(payee = other),
        )
        for (agreed in others) {
            assertEquals(PaykitPayResult.Refused("earlier_payment_unanswered"), sut.payAgain(agreed), "$agreed")
        }

        sut.journal.begin(contactAttempt().copy(attemptId = "second"))
        assertEquals(PaykitContactHold.Open(payAgain("attempt", "second")), sut.contactHold(PAYER))
        val refused = PaykitPayResult.Refused("earlier_payment_unanswered")
        assertEquals(refused, sut.payAgain(payAgain("attempt")), "The user knows of one only")
        verify(wallet, never()).payWithoutRequest(any(), any(), any())

        assertEquals(pendingPayment().payResult(), sut.payAgain(payAgain("attempt", "second")))
    }

    @Test
    fun `nobody pays as another identity than the one that agreed, also with nothing open`() = runTest {
        val sut = createSut(canPayWithoutRequest = true)
        sut.journal.begin(contactAttempt())
        whenever(wallet.identity()).thenReturn(ByteArray(32) { 9 })
        assertNull(sut.contactHold(PAYER))

        assertEquals(PaykitPayResult.Refused("earlier_payment_unanswered"), sut.payAgain(payAgain("attempt")))
        verify(wallet, never()).payWithoutRequest(any(), any(), any())
    }

    @Test
    fun `a payment the user was asked about first pays nothing once that went through, unlike once it failed`() =
        runTest {
            stubContactPayments(CompletableDeferred(pendingPayment()), CompletableDeferred(pendingPayment()))
            val sut = createSut(canPayWithoutRequest = true)
            val asked = payAgain("attempt")
            sut.journal.begin(contactAttempt())
            val refused = PaykitPayResult.Refused("earlier_payment_unanswered")
            assertEquals(refused, sut.payAgain(asked, isAgreed = false))
            assertEquals(PaykitContactHold.Open(asked), sut.contactHold(PAYER, asked))
            assertNull(sut.contactHold(PAYER, asked.copy(isAgreed = true)))

            sut.journal.update("attempt") { it.copy(state = PaykitMethodAttempt.State.PAID) }
            for (isAgreed in listOf(true, false)) {
                assertEquals(refused, sut.payAgain(asked, isAgreed), "$isAgreed")
                assertEquals(PaykitContactHold.Over, sut.contactHold(PAYER, asked.copy(isAgreed = isAgreed)))
            }
            verify(wallet, never()).payWithoutRequest(any(), any(), any())
            assertNull(sut.contactHold(PAYER), "A payment opened since then is one of its own")

            sut.journal.update("attempt") { it.copy(state = PaykitMethodAttempt.State.FAILED) }
            for (isAgreed in listOf(true, false)) {
                assertEquals(pendingPayment().payResult(), sut.payAgain(asked, isAgreed), "$isAgreed")
            }
        }

    @Test
    fun `an earlier payment is looked at again right before the next one is handed over`() = runTest {
        val lnurl = reviewed.copy(endpoint = PaykitBitcoin.LIGHTNING_LNURL, payload = "lnurl1pay")
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
        val file = File(folder.root, "journal.json")
        val refused = PaykitPayResult.Refused("earlier_payment_unanswered")
        val changes = mapOf<String, suspend (PaykitMethodJournal) -> Unit>(
            "paid" to { it.update("attempt") { paid -> paid.copy(state = PaykitMethodAttempt.State.PAID) } },
            "another one" to { it.begin(contactAttempt().copy(attemptId = "second")) },
            "unreadable" to { file.writeText("unreadable") },
            "still open" to { },
        )
        for ((name, change) in changes) {
            file.delete()
            stubContactPayments(CompletableDeferred(pendingPayment()))
            val invoice = CompletableDeferred<String>()
            whenever { rails.invoice(any(), any(), anyOrNull()) }.doSuspendableAnswer { invoice.await() }
            val sut = createSut(canPayWithoutRequest = true)
            sut.journal.begin(contactAttempt())
            val payment = async { sut.payAgain(payAgain("attempt"), plan = plan, destination = lnurl) }
            runCurrent()

            change(sut.journal)
            invoice.complete("lnbcrt1")

            val expected = if (name == "still open") pendingPayment().payResult() else refused
            assertEquals(expected, payment.await(), name)
        }
        verify(wallet).payWithoutRequest(any(), any(), any())
    }

    @Test
    fun `a payment whose method found that an earlier one went through is refused as one held back`() = runTest {
        val failed = PaymentOutcome.Failed("second", "not sent")
        val sut = createSut(canPayWithoutRequest = true)
        val attempt = contactAttempt().copy(attemptId = "second", state = PaykitMethodAttempt.State.FAILED)
        val ends = listOf(
            null to PaykitPayResult.Outcome(failed),
            PaykitPaymentFailure.EARLIER_PAID to PaykitPayResult.Refused("earlier_payment_unanswered"),
        )
        for ((failure, result) in ends) {
            stubContactPayments(CompletableDeferred(PaymentResult(PaymentDecision.Outcome(failed), emptyList())))
            sut.journal.begin(attempt)
            sut.journal.update("second") { it.copy(failure = failure) }

            assertEquals(result, sut.payAgain(payAgain("attempt")), "$failure")
        }
    }

    @Test
    fun `nothing the user agreed to lets two payments go out at once`() = runTest {
        val answers = stubContactPayments(CompletableDeferred(), CompletableDeferred(pendingPayment()))
        val sut = createSut(canPayWithoutRequest = true)
        val refused = PaykitPayResult.Refused("earlier_payment_unanswered")
        sut.journal.begin(contactAttempt())
        // The first is told to be paid again, as Paykit does by itself.
        sut.journal.running.start("attempt")
        assertEquals(PaykitContactHold.UnderWay, sut.contactHold(PAYER))
        assertEquals(refused, sut.payAgain(payAgain("attempt")))
        verify(wallet, never()).payWithoutRequest(any(), any(), any())

        sut.journal.running.end("attempt")
        val payments = List(2) { async { sut.payAgain(payAgain("attempt")) } }
        runCurrent()
        assertEquals(PaykitContactHold.UnderWay, sut.contactHold(PAYER))
        answers[0].complete(pendingPayment())

        assertEquals(listOf(pendingPayment().payResult(), refused), payments.awaitAll())
        verify(wallet).payWithoutRequest(any(), any(), any())
    }

    @Test
    fun `an open payment of a contact's request holds back no payment to the contact, nor that one a request`() =
        runTest {
            val sut = createSut(canPayWithoutRequest = true)
            sut.journal.begin(contactAttempt().copy(paysFor = "request"))
            assertNull(sut.contactHold(PAYER))

            sut.journal.begin(contactAttempt().copy(attemptId = "contact"))
            whenever(wallet.payments()).thenReturn(emptyList())
            whenever(wallet.payRequest(any(), any())).thenReturn(paid)

            assertEquals(PaykitPayResult.Outcome(paidOutcome), sut.pay(RequestId(PAYER_BYTES, HASH), byHand))
        }

    @Test
    fun `a payment answered as pending holds back the next one to the contact until its end is known`() = runTest {
        for (end in listOf(PaykitMethodAttempt.State.PAID, PaykitMethodAttempt.State.FAILED)) {
            File(folder.root, "journal.json").delete()
            val sut = createSut(canPayWithoutRequest = true)
            whenever(wallet.payments()).thenReturn(emptyList())
            var payments = 0
            whenever(wallet.payWithoutRequest(any(), any(), any())).doSuspendableAnswer {
                payments++
                sut.journal.begin(contactAttempt())
                stage.began("attempt")
                pendingPayment()
            }
            assertEquals(pendingPayment().payResult(), sut.payContact(PAYER, byHand), "$end")

            // The contact's new list changes nothing about it.
            val sentAnew = reviewed.copy(payload = "lnbcrt2")
            val refused = PaykitPayResult.Refused("earlier_payment_unanswered")
            assertEquals(PaykitContactHold.Open(payAgain("attempt")), sut.contactHold(PAYER), "$end")
            assertEquals(refused, sut.payContact(PAYER, byHand, sentAnew) { true }.result, "$end")
            assertEquals(1, payments, "$end")

            sut.journal.update("attempt") { it.copy(state = end) }
            assertNull(sut.contactHold(PAYER), "$end")
            sut.payContact(PAYER, byHand)
            assertEquals(2, payments, "$end")
        }
    }

    @Test
    fun `an open payment to a contact is asked about for as long as it is open, whatever the phone's clock says`() =
        runTest {
            val nowMs = 10.days.inWholeMilliseconds
            val clock = object : Clock {
                override fun now() = Instant.fromEpochMilliseconds(nowMs)
            }
            for (age in listOf(0.days, 1.days, 9.days, (-1).days)) {
                File(folder.root, "journal.json").delete()
                val sut = createSut(canPayWithoutRequest = true, clock = clock)
                sut.journal.begin(contactAttempt().copy(createdAtMs = nowMs - age.inWholeMilliseconds))

                repeat(2) {
                    assertEquals(PaykitContactHold.Open(payAgain("attempt")), sut.contactHold(PAYER), "$age")
                }
            }
        }

    @Test
    fun `a contact isn't paid while the journal can't tell of an earlier payment`() = runTest {
        stubContactPayments(CompletableDeferred(pendingPayment()))
        val sut = createSut(canPayWithoutRequest = true)
        sut.journal.begin(contactAttempt())
        val file = File(folder.root, "journal.json")
        val saved = file.readText()
        file.writeText("unreadable")

        assertEquals(PaykitContactHold.Unknown, sut.contactHold(PAYER))
        assertIs<PaykitRailNotSent>(runCatching { sut.payContact(PAYER, byHand) }.exceptionOrNull())
        assertIs<PaykitRailNotSent>(runCatching { sut.payAgain(payAgain("attempt")) }.exceptionOrNull())
        verify(wallet, never()).payWithoutRequest(any(), any(), any())

        file.writeText(saved)
        assertEquals(PaykitContactHold.Open(payAgain("attempt")), sut.contactHold(PAYER))
    }

    @Test
    fun `the open payments that left on the node are shown, but none that ended or is still being sent`() = runTest {
        val shown = mutableListOf<String>()
        val effects = recordingEffects(onShow = { shown += it.attemptId }) { _, _ -> }
        val sut = createSut(effects = effects)
        val open = contactAttempt().copy(lightningRail = LightningRail.Ldk)
        listOf(
            open.copy(attemptId = "node"),
            open.copy(attemptId = "request", paysFor = "request"),
            open.copy(attemptId = "spark", lightningRail = LightningRail.Spark),
            open.copy(attemptId = "never sent", lightningRail = null, paymentHash = null),
            open.copy(attemptId = "paid", state = PaykitMethodAttempt.State.PAID),
            open.copy(attemptId = "failed", state = PaykitMethodAttempt.State.FAILED),
            open.copy(attemptId = "sending"),
            open.copy(attemptId = "prepared"),
            open.copy(attemptId = "left"),
        ).forEach { sut.journal.begin(it) }
        sut.journal.running.start("sending")
        val leaving = PaykitLightningSubmission(LightningRail.Ldk)
        sut.journal.claimInvoice("prepared", "ln1", "01", leaving.copy(isLeaving = false))
        sut.journal.claimInvoice("left", "ln2", "02", leaving.copy(isLeaving = false))
        sut.journal.claimInvoice("left", "ln2", "02", leaving)

        sut.showOpenPayments()

        assertEquals(listOf("node", "request", "left"), shown)
    }

    private fun contactAttempt() = lightningAttempt().copy(
        createdAtMs = Clock.System.now().toEpochMilliseconds(),
        payee = PAYER_BYTES.toHex(),
        payer = OWN_BYTES.toHex(),
    )

    @Test
    fun `an open payment holds back those of the identity that made it, and of any when it names none`() = runTest {
        val other = ByteArray(32) { 9 }
        for (payer in listOf(OWN_BYTES, other, null)) {
            File(folder.root, "journal.json").delete()
            journal().begin(contactAttempt().copy(payer = payer?.toHex()))
            for (user in listOf(OWN_BYTES, other)) {
                whenever(wallet.identity()).thenReturn(user)
                val sut = createSut(canPayWithoutRequest = true)

                val isHeld = payer == null || payer.contentEquals(user)
                val hold = PaykitContactHold.Open(payAgain("attempt").copy(payer = user.toHex()))
                assertEquals(hold.takeIf { isHeld }, sut.contactHold(PAYER), "${payer?.toHex()} ${user.toHex()}")
            }
        }
        assertNull(createSut(canPayWithoutRequest = true, listedWallet = { null }).contactHold(PAYER))
    }

    @Test
    fun `a contact isn't paid while the identity that pays can't be read`() = runTest {
        stubContactPayments(CompletableDeferred(pendingPayment()))
        val sut = createSut(canPayWithoutRequest = true)
        sut.journal.begin(contactAttempt().copy(createdAtMs = 1))
        whenever(wallet.identity()).thenThrow(IllegalStateException("unreadable"))

        assertEquals(PaykitContactHold.Unknown, sut.contactHold(PAYER))
        assertIs<PaykitRailNotSent>(runCatching { sut.payContact(PAYER, byHand) }.exceptionOrNull())
        verify(wallet, never()).payWithoutRequest(any(), any(), any())
    }

    @Test
    fun `an earlier failure counts as paid again while a later payment of its invoice may be out on the node`() =
        runTest {
            val again = contactAttempt().copy(lightningRail = LightningRail.Ldk, earlierNodeRecordMs = 7_000)
            listOf(
                again.copy(attemptId = "open", paymentHash = "0A"),
                again.copy(attemptId = "first", paymentHash = "0b", earlierNodeRecordMs = null),
                again.copy(attemptId = "spark", paymentHash = "0c", lightningRail = LightningRail.Spark),
                again.copy(attemptId = "failed", paymentHash = "0d", state = PaykitMethodAttempt.State.FAILED),
                again.copy(attemptId = "prepared", paymentHash = "0e", awaitsLightningAdmission = true),
                again.copy(attemptId = "sending", paymentHash = "0f"),
            ).forEach { sut.journal.begin(it) }
            sut.journal.running.start("sending")

            assertEquals(mapOf("0a" to "open"), sut.paymentsMadeAgain().mapValues { it.value.attemptId })
            val hashes = listOf("0a", "0b", "0c", "0d", "0e", "0f")
            assertEquals(listOf("0a", "0b"), hashes.filter { sut.hasOpenNodePayment(it) })
        }

    @Test
    fun `a payment to a contact that still waits at a sign-out refuses none after it`() = runTest {
        val answers = stubContactPayments(CompletableDeferred(), CompletableDeferred(pendingPayment()))
        val sut = createSut(canPayWithoutRequest = true)
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
        val first = async { sut.payContact(PAYER, plan) }
        runCurrent()

        sut.forgetActions()
        val second = async { sut.payContact(PAYER, plan) }
        runCurrent()
        answers[0].complete(pendingPayment())

        assertEquals(List(2) { pendingPayment().payResult() }, listOf(first, second).awaitAll())
    }

    @Test
    fun `no other payment goes to a contact before it is noted that the last one may have gone out`() = runTest {
        val kept = mutableListOf<String>()
        val effects = recordingEffects(
            onKeep = { attempt, _, _, _ -> kept += attempt.attemptId },
            onApply = { _, _ -> },
        )
        val sut = createSut(canPayWithoutRequest = true, effects = effects)
        val unknown = WalletException.OutcomeUnknown(failure("timeout"))
        val answers = mapOf<() -> PaymentResult, List<String>>(
            { throw unknown } to listOf("attempt"),
            // Paykit tells how this one ended.
            { pendingPayment() } to emptyList(),
        )
        for ((answer, warned) in answers) {
            kept.clear()
            File(folder.root, "journal.json").delete()
            whenever(wallet.payWithoutRequest(any(), any(), any())).doSuspendableAnswer {
                sut.journal.begin(lightningAttempt())
                stage.began("attempt")
                answer()
            }
            // The wallet is busy with what the feed brought of another payment.
            val isBusy = CompletableDeferred<Unit>()
            whenever(wallet.payments()).doSuspendableAnswer {
                isBusy.await()
                emptyList()
            }
            val feed = async { sut.handleOutcomes(listOf(PaymentOutcome.Paid("other", "message")), wallet) }
            runCurrent()

            val payment = async { sut.payContact(PAYER, byHand) }
            runCurrent()

            assertTrue(payment.isCompleted, "The user looks on")
            assertEquals(PaykitContactHold.UnderWay, sut.contactHold(PAYER))
            assertEquals(PaykitPayResult.Refused("earlier_payment_unanswered"), sut.payContact(PAYER, byHand))
            isBusy.complete(Unit)
            feed.await()
            runCurrent()
            assertNull(sut.contactHold(PAYER))
            assertEquals(warned, kept)
        }
    }

    @Test
    fun `a warning that couldn't be kept is kept later, and no other payment goes to the contact before`() = runTest {
        var open: NativeWallet? = wallet
        var isWritable = false
        val kept = mutableListOf<String>()
        val effects = recordingEffects(
            onKeep = { attempt, _, _, _ ->
                if (!isWritable) throw IOException("disk")
                kept += attempt.attemptId
            },
            onApply = { _, _ -> },
        )
        val sut = createSut(
            canPayWithoutRequest = true,
            effects = effects,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            openWallet = { open },
        )
        whenever(wallet.payments()).thenReturn(emptyList())
        whenever(wallet.payWithoutRequest(any(), any(), any())).doSuspendableAnswer {
            sut.journal.begin(lightningAttempt())
            stage.began("attempt")
            throw WalletException.OutcomeUnknown(failure("timeout"))
        }
        suspend fun pay(isShown: Boolean) {
            isWritable = false
            File(folder.root, "journal.json").delete()
            val payment = withTimeout(1.seconds) { sut.payContact(PAYER, byHand, reviewed) { isShown } }
            assertEquals(PaykitPayResult.Pending, payment.result, "It says so at once")
            advanceTimeBy(2.minutes)
            assertEquals(PaykitContactHold.UnderWay, sut.contactHold(PAYER))
            assertEquals(emptyList(), kept)
        }

        for (isShown in listOf(true, false)) {
            pay(isShown)
            isWritable = true
            advanceTimeBy(1.minutes)
            assertEquals(listOf("attempt"), kept)
            assertNull(sut.contactHold(PAYER))
            kept.clear()
        }
        // The next open of the wallet asks how it ended.
        pay(isShown = true)
        open = null
        isWritable = true
        advanceTimeBy(1.minutes)
        assertNull(sut.contactHold(PAYER))
        assertEquals(emptyList(), kept)
    }

    /** Has each payment to a contact wait for its own answer, in the order they are made. */
    private suspend fun stubContactPayments(
        vararg answers: CompletableDeferred<PaymentResult>,
    ): List<CompletableDeferred<PaymentResult>> {
        val next = answers.iterator()
        whenever(wallet.payWithoutRequest(any(), any(), any())).doSuspendableAnswer { next.next().await() }
        whenever(wallet.payments()).thenReturn(emptyList())
        return answers.toList()
    }

    private fun pendingPayment() =
        PaymentResult(PaymentDecision.Outcome(PaymentOutcome.Pending("attempt")), emptyList())

    private fun PaymentResult.payResult() = PaykitPayResult.Outcome((decision as PaymentDecision.Outcome).outcome)

    @Test
    fun `a contact's ways say whether they are its public ones`() = runTest {
        val confirmed = mutableListOf<Boolean>()
        whenever(wallet.contactDestinationPreview(any(), eq(reviewed.amount), any())).thenAnswer {
            confirmed += it.getArgument<PaymentOptions>(2).publicEndpointsConfirmed
            listOf(shown(reviewed))
        }
        val contactSut = createSut(canPayWithoutRequest = true)

        for (isPublic in listOf(false, true)) {
            assertEquals(
                listOf(reviewed.copy(isPublic = isPublic)),
                contactSut.contactDestinations(PAYER, reviewed.amount, isPublic, isEntered = true),
            )
        }
        assertEquals(listOf(false, true), confirmed)
    }

    @Test
    fun `a contact's ways are judged by the amount only once the user entered it`() = runTest {
        val judged = mutableListOf<Boolean?>()
        whenever(wallet.contactDestinationPreview(any(), any(), any())).thenAnswer {
            judged += stage.preview?.judgesAmount
            listOf(shown(reviewed))
        }
        val contactSut = createSut(canPayWithoutRequest = true)

        for (isEntered in listOf(false, true)) {
            contactSut.contactDestinations(PAYER, reviewed.amount, isPublic = false, isEntered)
        }

        assertEquals(listOf<Boolean?>(false, true), judged)
    }

    @Test
    fun `a contact waiting for its list is refused with the code that leads to its public ways`() = runTest {
        whenever(wallet.contactDestinationPreview(any(), any(), any()))
            .thenAnswer { throw WalletException.RetryLater(failure("waiting_for_list")) }

        val error = assertFailsWith<WalletException> {
            createSut(canPayWithoutRequest = true)
                .contactDestinations(PAYER, reviewed.amount, isPublic = false, isEntered = false)
        }

        assertEquals("waiting_for_list", sut.refusalCode(error))
    }

    @Test
    fun `paying an invalid contact key fails before Paykit is called`() = runTest {
        assertFailsWith<PaykitRequestsError.InvalidPublicKey> {
            createSut(canPayWithoutRequest = true)
                .payContact("not a key", PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL))
        }
        verifyNoInteractions(wallet)
    }

    private fun paidOrder(paidAtMs: Long) = PaykitSentRequest(
        id = "id",
        payer = PAYER,
        sats = 1uL,
        note = "",
        createdAtMs = 0L,
        requestHash = HASH.toHex(),
        record = RECORD.toHex(),
        status = PaykitSentRequest.Status.PAID,
        paidWith = PaykitMethodAttempt.Rail.LIGHTNING,
        paidAtMs = paidAtMs,
    )

    private fun sold(
        reference: String = "coffee",
        invoice: String? = "lnbc",
        requestHash: ByteArray = HASH,
    ) = payee(PayeeStatus.REQUESTED).copy(
        requestHash = requestHash,
        paymentReference = reference,
        destination = RequestDestination.Endpoints(
            listOfNotNull(invoice).map { ListEndpoint(PaykitBitcoin.LIGHTNING_BOLT11, it) },
        ),
    )

    private fun payee(status: PayeeStatus, label: String? = null, attemptId: String? = null) = PayeeRequest(
        record = RECORD,
        payer = PAYER_BYTES,
        requestHash = HASH,
        paymentReference = null,
        destination = null,
        amount = PaykitBitcoin.amount(1uL),
        label = label,
        attemptId = attemptId,
        status = status,
        stopReason = null,
        stoppedBy = null,
        divergent = false,
        recurring = false,
        recurrence = null,
        perPeriodEndpoints = false,
        createdAtMs = null,
        acceptanceCreatedAtMs = null,
        proposalExpiresAtMs = null,
        paymentDeadlineMs = null,
        periodDeadlineS = null,
        acceptedEndpointIdentifiers = null,
        conversion = null,
        metadataJson = null,
        periods = emptyList(),
    )
}
