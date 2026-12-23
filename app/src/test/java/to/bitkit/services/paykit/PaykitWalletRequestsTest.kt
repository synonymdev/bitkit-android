package to.bitkit.services.paykit

import com.synonym.paykit.AllowList
import com.synonym.paykit.AllowedPeer
import com.synonym.paykit.Amount
import com.synonym.paykit.ConversionRate
import com.synonym.paykit.ListEndpoint
import com.synonym.paykit.MessageDelivery
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.OneTimeRequest
import com.synonym.paykit.OneTimeRequestStatus
import com.synonym.paykit.PayeeRequest
import com.synonym.paykit.PayeeStatus
import com.synonym.paykit.PaymentDecision
import com.synonym.paykit.PaymentEntry
import com.synonym.paykit.PaymentOutcome
import com.synonym.paykit.PaymentRefusal
import com.synonym.paykit.PaymentResult
import com.synonym.paykit.PriorPaymentDoubt
import com.synonym.paykit.Receipt
import com.synonym.paykit.RefusalKind
import com.synonym.paykit.ReplyGrant
import com.synonym.paykit.RequestConversion
import com.synonym.paykit.RequestDestination
import com.synonym.paykit.RequestDraft
import com.synonym.paykit.RequestId
import com.synonym.paykit.SentRequest
import com.synonym.paykit.StorageException
import com.synonym.paykit.WalletEvent
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletFailure
import com.synonym.paykit.WalletReceiveReport
import dagger.Lazy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argThat
import org.mockito.kotlin.check
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.reset
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import to.bitkit.ext.toHex
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAsset
import to.bitkit.models.PaykitRequestPrice
import to.bitkit.models.PubkyPublicKeyFormat
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class PaykitWalletRequestsTest {
    companion object {
        private val PAYER_BYTES = ByteArray(32) { 4 }
        private val PAYER = checkNotNull(PubkyPublicKeyFormat.fromBytes(PAYER_BYTES))
        private val HASH = ByteArray(32) { 9 }
        private val RECORD = ByteArray(8) { 7 }
    }

    @get:Rule
    val folder = TemporaryFolder()

    private val wallet = mock<NativeWallet>()
    private val payer = mock<PaykitDestinationWallet>()
    private val reviewed = destination(PaykitBitcoin.amount(5uL))
    private val stage = PaykitPaymentPlans()
    private val orderPayments = mock<PaykitOrderPayments>()
    private lateinit var receipts: PaykitReceipts
    private lateinit var orders: PaykitJsonFile<List<PaykitSentRequest>>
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
        whenever { wallet.requests() }.thenReturn(emptyList())
        sut = createSut()
    }

    private fun bitcoin(sats: ULong) = PaykitRequestPrice(PaykitAmount(PaykitAsset.BTC, sats))

    private fun receiveReport(vararg events: WalletEvent) = mock<WalletReceiveReport> {
        on { this.events } doReturn events.toList()
    }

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
        destinations: PaykitDestinationWallet? = payer,
        canPayWithoutRequest: Boolean = false,
        effects: PaykitOutcomeEffects? = null,
        ioDispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
        clock: Clock = Clock.System,
        openWallet: () -> NativeWallet? = { wallet },
    ) = PaykitWalletRequests(
        wallet = openWallet,
        orders = orders,
        journal = journal(),
        ledger = PaykitJsonFile(
            File(folder.root, "outcomes.json"),
            MapSerializer(String.serializer(), PaykitOutcomeRank.serializer()),
        ) { emptyMap() },
        dismissed = PaykitJsonFile(File(folder.root, "dismissed.json"), SetSerializer(String.serializer())) {
            emptySet()
        },
        plans = stage,
        effects = { effects },
        usdtAddress = { "0xabc" },
        orderPayments = orderPayments,
        receipts = receipts,
        ioDispatcher = ioDispatcher,
        clock = clock,
        destinationWallet = { destinations },
        canPayWithoutRequest = canPayWithoutRequest,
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
        label: String? = null,
    ) = mock<OneTimeRequest> {
        on { id } doReturn RequestId(PAYER_BYTES, ByteArray(32) { seed })
        on { amount } doReturn PaykitBitcoin.amount(1uL)
        on { paymentReference } doReturn "Dinner"
        on { this.status } doReturn status
        on { this.held } doReturn held
        on { proposalExpiresAtMs } doReturn expiresAtMs
        on { this.label } doReturn label
    }

    private fun failure(code: String, refusal: PaymentRefusal? = null) = mock<WalletFailure> {
        on { code() } doReturn code
        on { refusal() } doReturn refusal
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
        whenever(payer.payRequest(any(), any())).doSuspendableAnswer {
            staged = stage.current
            PaymentResult(PaymentDecision.Outcome(outcome), emptyList())
        }
        whenever(wallet.payments()).thenReturn(emptyList())

        val result = sut.pay(RequestId(PAYER_BYTES, HASH), plan)

        assertEquals(plan, staged?.copy(request = null, payee = null))
        assertNull(stage.current)
        assertEquals(PaykitPayResult.Outcome(outcome), result)
        verify(wallet).acknowledgePaymentOutcome(outcome)
    }

    @Test
    fun `a payment ends with the expiry of the request it is for`() = runTest {
        val id = RequestId(PAYER_BYTES, HASH)
        val expired = incoming(id, OneTimeRequestStatus.OPEN, expiresAtMs = 1uL)
        whenever(wallet.requests()).thenReturn(listOf(expired))
        var staged: PaykitReviewedRequest? = null
        whenever(payer.payRequest(any(), any())).doSuspendableAnswer {
            staged = stage.current?.request
            throw WalletException.OutcomeUnknown(failure("unknown"))
        }

        sut.pay(id, PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL))

        assertEquals(PaykitIncomingRequest.key(id), staged?.key)
        assertEquals(PaykitPaymentFailure.REQUEST_EXPIRED, staged?.refusal)
    }

    @Test
    fun `declining a request ends its payment under way before Paykit takes the decline`() = runTest {
        val id = RequestId(PAYER_BYTES, HASH)
        val request = PaykitReviewedRequest(PaykitIncomingRequest.key(id), null)
        val other = PaykitReviewedRequest("other", null)
        sut.journal.running.start("attempt", request)
        sut.journal.running.start("other", other)
        var refusal: PaykitPaymentFailure? = null
        whenever(wallet.cancelRequest(any(), anyOrNull())).doSuspendableAnswer {
            refusal = request.refusal
            "record"
        }

        sut.decline(id)

        assertEquals(PaykitPaymentFailure.REQUEST_UNAVAILABLE, refusal)
        assertNull(other.refusal)
    }

    @Test
    fun `a request dismissed here reads rejected and one its sender ended canceled, also after a restart`() = runTest {
        val dismissed = request(1, OneTimeRequestStatus.CANCELLED)
        val withdrawn = request(2, OneTimeRequestStatus.CANCELLED)
        val refused = request(3, OneTimeRequestStatus.CANCELLED)
        whenever(wallet.requests()).thenReturn(listOf(dismissed, withdrawn, refused))
        whenever(wallet.cancelRequest(any(), anyOrNull())).thenReturn("message")
        sut.decline(dismissed.id)
        whenever(wallet.cancelRequest(any(), anyOrNull())).thenThrow(WalletException.NotJoined())
        assertFails { sut.decline(refused.id) }

        val statuses = createSut().incomingRequests().map { it.status }

        val canceled = PaykitIncomingRequest.Status.CANCELLED
        assertEquals(listOf(PaykitIncomingRequest.Status.DECLINED, canceled, canceled), statuses)
    }

    @Test
    fun `a request cancelled before its payment goes out again ends that`() = runTest {
        whenever(wallet.paymentOutcomes()).thenReturn(emptyList())
        whenever(wallet.payeeActivity()).thenReturn(emptyList())
        whenever(wallet.allowList()).thenReturn(AllowList(emptyList(), emptyList(), emptyList(), emptyList()))
        val open = request(1, OneTimeRequestStatus.OPEN)
        whenever(wallet.requests()).thenReturn(listOf(open))
        val reviewed = sut.review(sut.incomingRequests().single())
        sut.afterReceive(wallet)
        assertNull(reviewed.refusal)

        val cancelled = request(1, OneTimeRequestStatus.CANCELLED)
        whenever(wallet.requests()).thenReturn(listOf(cancelled))
        sut.afterReceive(wallet)

        assertEquals(PaykitPaymentFailure.REQUEST_UNAVAILABLE, reviewed.refusal)
    }

    @Test
    fun `a dismissal is kept before paykit takes it, as the wallet can close right after`() = runTest {
        val dismissed = request(1, OneTimeRequestStatus.CANCELLED)
        whenever(wallet.requests()).thenReturn(listOf(dismissed))
        var atTheDecline: List<PaykitIncomingRequest.Status>? = null
        whenever(wallet.cancelRequest(any(), anyOrNull())).doSuspendableAnswer {
            atTheDecline = createSut().incomingRequests().map { request -> request.status }
            "message"
        }

        sut.decline(dismissed.id)

        assertEquals(listOf(PaykitIncomingRequest.Status.DECLINED), atTheDecline)
    }

    @Test
    fun `a request cancelled, paid elsewhere or whose payee is blocked ends its payment under way`() = runTest {
        whenever(wallet.paymentOutcomes()).thenReturn(emptyList())
        whenever(wallet.payeeActivity()).thenReturn(emptyList())
        whenever(wallet.allowList()).thenReturn(AllowList(emptyList(), emptyList(), emptyList(), emptyList()))
        val id = RequestId(PAYER_BYTES, HASH)
        fun start() = PaykitReviewedRequest(PaykitIncomingRequest.key(id), null)
            .also { sut.journal.running.start("attempt", it) }

        val open = start()
        val beingPaid = incoming(id, OneTimeRequestStatus.BEING_PAID_HERE)
        whenever(wallet.requests()).thenReturn(listOf(beingPaid))
        sut.afterReceive(wallet)
        assertNull(open.refusal)

        val endings = listOf(
            incoming(id, OneTimeRequestStatus.CANCELLED),
            incoming(id, OneTimeRequestStatus.PAID),
            incoming(id, OneTimeRequestStatus.OPEN, receipt = mock()),
        )
        for (request in endings) {
            val ended = start()
            whenever(wallet.requests()).thenReturn(listOf(request))
            sut.afterReceive(wallet)
            assertEquals(PaykitPaymentFailure.REQUEST_UNAVAILABLE, ended.refusal)
        }

        val blocked = start()
        whenever(wallet.requests()).thenReturn(listOf(beingPaid))
        whenever(wallet.allowList())
            .thenReturn(AllowList(emptyList(), listOf(PAYER_BYTES), emptyList(), emptyList()))
        sut.afterReceive(wallet)
        assertEquals(PaykitPaymentFailure.REQUEST_UNAVAILABLE, blocked.refusal)
    }

    private fun incoming(
        id: RequestId,
        status: OneTimeRequestStatus,
        expiresAtMs: ULong? = null,
        receipt: Receipt? = null,
    ) = mock<OneTimeRequest> {
        on { this.id } doReturn id
        on { this.status } doReturn status
        on { this.receipt } doReturn receipt
        on { proposalExpiresAtMs } doReturn expiresAtMs
    }

    @Test
    fun `a request is never paid with a send of everything`() = runTest {
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.ONCHAIN, amountSats = 5uL, sendMax = true)

        assertFailsWith<PaykitRequestsError.FixedAmount> { sut.pay(RequestId(PAYER_BYTES, HASH), plan) }

        verify(payer, never()).payRequest(any(), any())
    }

    @Test
    fun `a request is known to be being paid from the call until its outcome is recorded`() = runTest {
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
        val id = RequestId(PAYER_BYTES, HASH)
        val decision = PaymentDecision.Outcome(PaymentOutcome.Paid("attempt", "message"))
        val seen = mutableListOf<Set<String>>()
        whenever(payer.payRequest(any(), any())).doSuspendableAnswer {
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

        whenever(payer.payRequest(any(), any())).thenAnswer { throw WalletException.NotSent(failure("not_sent")) }
        assertFails { sut.pay(id, plan) }
        assertTrue(sut.paying.value.isEmpty())
    }

    @Test
    fun `a sheet closed while Paykit pays takes neither the user's choice nor the outcome with it`() = runTest {
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
        val outcome = PaymentOutcome.Paid("attempt", "message")
        val asksMethod = CompletableDeferred<Unit>()
        var staged: PaykitPaymentPlan? = null
        whenever(payer.payRequest(any(), any())).doSuspendableAnswer {
            asksMethod.await()
            staged = stage.current
            PaymentResult(PaymentDecision.Outcome(outcome), emptyList())
        }
        whenever(wallet.payments()).thenReturn(emptyList())
        val sheet = launch(UnconfinedTestDispatcher(testScheduler)) { sut.pay(RequestId(PAYER_BYTES, HASH), plan) }

        sheet.cancel()
        asksMethod.complete(Unit)
        sheet.join()

        assertEquals(plan, staged?.copy(request = null, payee = null))
        assertNull(stage.current)
        verify(wallet).acknowledgePaymentOutcome(outcome)
    }

    @Test
    fun `a pay that went through is its outcome even when recording it fails`() = runTest {
        val outcome = PaymentOutcome.Paid("attempt", "message")
        whenever(payer.payRequest(any(), any()))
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
        whenever(payer.payRequest(any(), any())).thenReturn(PaymentResult(PaymentDecision.Error(error), emptyList()))

        val result = sut.pay(RequestId(PAYER_BYTES, HASH), PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING))

        assertEquals(PaykitPayResult.MayBePaid, result)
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
        whenever(payer.payRequest(any(), any())).thenReturn(PaymentResult(PaymentDecision.Error(error), emptyList()))

        val result = sut.pay(RequestId(PAYER_BYTES, HASH), PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING))

        assertEquals(PaykitPayResult.MayBePaid, result)
    }

    @Test
    fun `a request's way shows its price at the agreed rate and is paid with only what its review showed`() = runTest {
        val byRate = mock<RefusalKind.PricedByRate>()
        val priced = mock<PaymentRefusal> { on { kind() } doReturn byRate }
        val afterRestore = mock<RefusalKind.HeldAfterRestore>()
        val held = mock<PaymentRefusal> { on { kind() } doReturn afterRestore }
        val shown = destination(PaykitBitcoin.amount(2_500uL))
        val outcome = PaymentOutcome.Paid("attempt", "message")
        val asked = mutableListOf<List<PaymentRefusal>>()
        val paid = mutableListOf<PaykitDestination>()
        var staged: PaykitPaymentPlan? = null
        val payer = object : PaykitDestinationWallet {
            override suspend fun requestDestinations(
                id: RequestId,
                confirmed: List<PaymentRefusal>,
            ): List<PaykitDestination> {
                asked += confirmed
                if (held !in confirmed) throw WalletException.NeedsUser(failure("held_after_restore", held))
                if (priced !in confirmed) throw WalletException.NeedsUser(failure("priced_by_rate", priced))
                return listOf(shown)
            }

            override suspend fun contactDestinations(
                payee: ByteArray,
                amount: Amount,
                isPublic: Boolean,
                confirmed: List<PaymentRefusal>,
            ): List<PaykitDestination> = error("a request has its own ways")

            override suspend fun payWithoutRequest(payee: ByteArray, destination: PaykitDestination): PaymentResult =
                error("a request is paid as one")

            override suspend fun payRequest(id: RequestId, destination: PaykitDestination): PaymentResult {
                paid += destination
                staged = stage.current
                return PaymentResult(PaymentDecision.Outcome(outcome), emptyList())
            }
        }
        sut = createSut(destinations = payer)
        whenever(wallet.payments()).thenReturn(emptyList())
        val id = RequestId(PAYER_BYTES, HASH)
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 2_500uL)

        val reviewed = sut.destinations(id).single()
        assertEquals(shown.copy(confirmations = listOf(held, priced)), reviewed)
        assertEquals(listOf(emptyList(), listOf(held), listOf(held, priced)), asked)
        assertTrue(paid.isEmpty())

        assertEquals(PaykitPayment(PaykitPayResult.Outcome(outcome), null), sut.pay(id, plan, reviewed) { true })
        assertEquals(listOf(reviewed), paid)
        assertEquals(plan.copy(payee = PAYER), staged?.copy(request = null))
    }

    @Test
    fun `a refusal the review doesn't show is never accepted for the user`() = runTest {
        for ((code, kind) in listOf(
            "may_be_paid" to RefusalKind.MayBePaid(mock<PriorPaymentDoubt>()),
            "attempt_failed" to RefusalKind.AttemptFailed,
        )) {
            val refusal = mock<PaymentRefusal> { on { this.kind() } doReturn kind }
            val error = WalletException.NeedsUser(failure(code, refusal))
            val payer = mock<PaykitDestinationWallet>()
            whenever(payer.requestDestinations(any(), any())).thenAnswer { throw error }
            sut = createSut(destinations = payer)

            val thrown = assertFailsWith<WalletException.NeedsUser> { sut.destinations(RequestId(PAYER_BYTES, HASH)) }

            assertEquals(code, sut.refusalCode(thrown))
            verify(payer).requestDestinations(any(), any())
        }
    }

    @Test
    fun `a rate Paykit asks about again after it was accepted leaves no way to pay`() = runTest {
        val byRate = mock<RefusalKind.PricedByRate>()
        val priced = mock<PaymentRefusal> { on { kind() } doReturn byRate }
        val error = WalletException.NeedsUser(failure("priced_by_rate", priced))
        val payer = mock<PaykitDestinationWallet>()
        whenever(payer.requestDestinations(any(), any())).thenAnswer { throw error }
        sut = createSut(destinations = payer)

        val thrown = assertFailsWith<PaykitRequestsError.NoDestination> {
            sut.destinations(RequestId(PAYER_BYTES, HASH))
        }

        assertEquals("no_destination", sut.refusalCode(thrown))
        verify(payer, times(2)).requestDestinations(any(), any())
    }

    @Test
    fun `a request in another currency without an agreed rate offers no way to pay`() = runTest {
        val payer = mock<PaykitDestinationWallet>()
        sut = createSut(destinations = payer)
        val usdt = PaykitUsdtProfile.IDENTIFIER
        val unpriced = listOf(
            destination(Amount("usd", "2.50")),
            destination(Amount("usd", "2.50"), PaykitBitcoin.onchainIdentifiers().first()),
            destination(Amount("usd", "2.50"), usdt),
            destination(Amount("usdt", "2.50")),
            destination(PaykitBitcoin.amount(5uL), usdt),
        )
        for (destination in unpriced) {
            whenever(payer.requestDestinations(any(), any())).thenReturn(listOf(destination))
            assertFailsWith<PaykitRequestsError.NoDestination>("$destination") {
                sut.destinations(RequestId(PAYER_BYTES, HASH))
            }
        }
    }

    @Test
    fun `the app tells how a payment ended only when nothing on screen shows it`() = runTest {
        val outcome = PaymentOutcome.Paid("attempt", "message")
        val payer = mock<PaykitDestinationWallet>()
        whenever(payer.payRequest(any(), any()))
            .thenReturn(PaymentResult(PaymentDecision.Outcome(outcome), emptyList()))
        whenever(wallet.payments()).thenReturn(emptyList())
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)

        for (isShown in listOf(true, false)) {
            File(folder.root, "outcomes.json").delete()
            val effects = mock<PaykitOutcomeEffects>()
            sut = createSut(destinations = payer, effects = effects)
            sut.pay(RequestId(PAYER_BYTES, HASH), plan, destination(PaykitBitcoin.amount(5uL))) { isShown }
            verify(effects).apply(outcome, null, null, isShown)
        }
    }

    @Test
    fun `a payment answers with the attempt it began, also while its outcome is unknown`() = runTest {
        val id = RequestId(PAYER_BYTES, HASH)
        val payer = mock<PaykitDestinationWallet>()
        sut = createSut(destinations = payer)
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
        whenever(payer.payRequest(any(), any())).doSuspendableAnswer {
            stage.began("approved")
            throw WalletException.OutcomeUnknown(failure("unknown"))
        }
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)

        val answer = sut.pay(id, plan, destination(PaykitBitcoin.amount(5uL))) { true }

        assertEquals(PaykitPayment(PaykitPayResult.Pending, attempt.copy(attemptId = "approved")), answer)
    }

    private fun destination(amount: Amount, endpoint: String = PaykitBitcoin.LIGHTNING_BOLT11) =
        PaykitDestination(appId = "aa", endpoint = endpoint, payload = "payload", payloadHash = "bb", amount = amount)

    @Test
    fun `the open request of a blocked payee is left out, and a held one keeps what the restore left open`() = runTest {
        val refusal = mock<PaymentRefusal>()
        val held = request(1, OneTimeRequestStatus.HELD, refusal)
        val open = request(2, OneTimeRequestStatus.OPEN)
        val blocked = request(3, OneTimeRequestStatus.BLOCKED)
        whenever(wallet.requests()).thenReturn(listOf(blocked, held, open))

        val incoming = sut.incomingRequests()

        assertEquals(
            listOf(PaykitIncomingRequest.Status.HELD, PaykitIncomingRequest.Status.PAYABLE),
            incoming.map { it.status },
        )
        assertEquals(listOf(refusal, null), incoming.map { it.held })
        assertTrue(incoming.all { it.isPayable })
    }

    @Test
    fun `a request can still be paid after its contact was deleted`() = runTest {
        var peers = listOf(AllowedPeer(PAYER_BYTES, kept = true, reply = mock<ReplyGrant>()))
        var isBlocked = false
        val open = request(9, OneTimeRequestStatus.OPEN)
        val blocked = request(9, OneTimeRequestStatus.BLOCKED)
        val outcome = PaymentOutcome.Paid("attempt", "message")
        val refusal = WalletException.Permanent(failure("counterparty_blocked"))
        whenever { wallet.receive() }.doSuspendableAnswer { awaitCancellation() }
        whenever(wallet.allowList()).thenAnswer { AllowList(peers, emptyList(), emptyList(), emptyList()) }
        whenever(wallet.removeKeptPeer(PAYER_BYTES)).thenAnswer { peers = emptyList() }
        // As Paykit does: a blocked payee's requests read blocked, and paying one is refused.
        whenever(wallet.block(any())).thenAnswer { isBlocked = true }
        whenever(wallet.requests()).thenAnswer { listOf(if (isBlocked) blocked else open) }
        whenever(payer.payRequest(any(), any())).thenAnswer {
            val decision = if (isBlocked) PaymentDecision.Error(refusal) else PaymentDecision.Outcome(outcome)
            PaymentResult(decision, emptyList())
        }
        whenever(wallet.payments()).thenReturn(emptyList())
        whenever(wallet.resumePayments()).thenReturn(emptyList())
        val service = createWalletService(UnconfinedTestDispatcher(testScheduler))
        service.runWallet(wallet)

        service.deleteContact(PAYER)

        assertEquals(emptyList(), service.contacts())
        val listed = sut.incomingRequests().single()
        assertEquals(PaykitIncomingRequest.Status.PAYABLE, listed.status)
        val result = sut.pay(open.id, PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 1uL))
        assertEquals(PaykitPayResult.Outcome(outcome), result)
        service.shutdown()
    }

    private fun createWalletService(ioDispatcher: CoroutineDispatcher) = PaykitWalletService(
        store = mock(),
        pubkyService = mock(),
        keychain = mock(),
        json = Json,
        pubkyRepo = Lazy { mock() },
        lightningRepo = Lazy { mock() },
        requests = Lazy { mock() },
        rails = Lazy { mock() },
        usdtRail = Lazy { mock() },
        paymentChecks = Lazy { mock() },
        usdtContacts = Lazy { mock() },
        receipts = Lazy { mock() },
        ioDispatcher = ioDispatcher,
    )

    @Test
    fun `a listed request reads expired from the moment it expires, and the lists are told then`() = runTest {
        val clock = object : Clock {
            override fun now() = Instant.fromEpochMilliseconds(testScheduler.currentTime)
        }
        sut = createSut(ioDispatcher = UnconfinedTestDispatcher(testScheduler), clock = clock)
        val expiring = request(1, OneTimeRequestStatus.OPEN, expiresAtMs = 60_000uL)
        val later = request(2, OneTimeRequestStatus.HELD, expiresAtMs = 90_000uL)
        whenever(wallet.requests()).thenReturn(listOf(expiring, later))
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
    fun `a paid request says which way it was paid, never the way of a failed attempt`() = runTest {
        val paid = request(1, OneTimeRequestStatus.PAID)
        val other = request(2, OneTimeRequestStatus.PAID)
        whenever(wallet.requests()).thenReturn(listOf(paid, other))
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
    fun `an on-chain payment from spending says spending, also after a restart`() = runTest {
        val paid = listOf(request(1, OneTimeRequestStatus.PAID), request(2, OneTimeRequestStatus.PAID))
        whenever(wallet.requests()).thenReturn(paid)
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
        whenever(wallet.requests()).thenReturn(listOf(paid))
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
        whenever(wallet.requests()).thenReturn(listOf(paid))
        whenever(wallet.payments()).thenThrow(IllegalStateException("ledger unavailable"))

        val listed = sut.incomingRequests().single()

        assertEquals(PaykitIncomingRequest.Status.PAID, listed.status)
        assertNull(listed.paidWith)
    }

    @Test
    fun `a shop's request is told from a contact's by the label it sells under`() = runTest {
        val shop = request(1, OneTimeRequestStatus.OPEN, label = "shop-1")
        val contact = request(2, OneTimeRequestStatus.OPEN)
        whenever(wallet.requests()).thenReturn(listOf(shop, contact))

        assertEquals(listOf(true, false), sut.incomingRequests().map { it.isMerchantRequest })
    }

    @Test
    fun `a refusal the user can't confirm is reported with its code`() = runTest {
        val error = WalletException.Permanent(failure("cancelled"))
        whenever(payer.payRequest(any(), any())).thenReturn(PaymentResult(PaymentDecision.Error(error), emptyList()))

        val result = sut.pay(RequestId(PAYER_BYTES, HASH), PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING))

        assertEquals(PaykitPayResult.Refused("cancelled"), result)
    }

    @Test
    fun `an unknown outcome Paykit answers keeps the request from being paid again`() =
        assertRequestStaysBeingPaid(WalletException.OutcomeUnknown(failure("timeout")), isThrown = false)

    @Test
    fun `an unknown outcome Paykit throws keeps the request from being paid again`() =
        assertRequestStaysBeingPaid(WalletException.OutcomeUnknown(failure("timeout")), isThrown = true)

    @Test
    fun `an unwritten record Paykit answers keeps the request from being paid again`() =
        assertRequestStaysBeingPaid(WalletException.Recovery(failure("storage_failed")), isThrown = false)

    @Test
    fun `an unwritten record Paykit throws keeps the request from being paid again`() =
        assertRequestStaysBeingPaid(WalletException.Recovery(failure("storage_failed")), isThrown = true)

    @Test
    fun `a storage failure Paykit answers keeps the request from being paid again`() =
        assertRequestStaysBeingPaid(WalletException.Storage(StorageException.Unknown()), isThrown = false)

    @Test
    fun `a storage failure Paykit throws keeps the request from being paid again`() =
        assertRequestStaysBeingPaid(WalletException.Storage(StorageException.Unknown()), isThrown = true)

    @Test
    fun `an open restore question Paykit answers keeps the request from being paid again`() =
        assertRequestStaysBeingPaid(WalletException.RestoreQuestionOpen(), isThrown = false)

    @Test
    fun `an open restore question Paykit throws keeps the request from being paid again`() =
        assertRequestStaysBeingPaid(WalletException.RestoreQuestionOpen(), isThrown = true)

    @Test
    fun `an error Paykit doesn't know keeps the request from being paid again`() =
        assertRequestStaysBeingPaid(IllegalStateException("the call ended early"), isThrown = true)

    private fun assertRequestStaysBeingPaid(error: Exception, isThrown: Boolean) = runTest {
        val open = request(9, OneTimeRequestStatus.OPEN)
        whenever(wallet.requests()).thenReturn(listOf(open))
        whenever(payer.payRequest(any(), any())).thenAnswer {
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
    fun `a payment without an answer keeps its warning across a restart until its outcome arrives`() = runTest {
        val unknown = WalletException.OutcomeUnknown(failure("timeout"))
        val payment = mock<PaymentEntry> { on { attemptId } doReturn "attempt" }
        whenever(wallet.payments()).thenReturn(listOf(payment))
        for (error in listOf(null, unknown, WalletException.Closed())) {
            folder.root.listFiles()?.forEach { it.delete() }
            val effects = PaykitAppOutcomeEffects(checks(), linkContact = { _, _ -> }, notify = { _, _ -> })
            val paying = createSut(effects = effects)
            whenever(payer.payRequest(any(), any())).thenAnswer {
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
            whenever(payer.payRequest(any(), any())).doSuspendableAnswer {
                happens()
                PaymentResult(PaymentDecision.Error(unknown), emptyList())
            }

            createSut(effects = effects)
                .pay(RequestId(PAYER_BYTES, HASH), PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING))

            assertTrue(checks().all().isEmpty(), reason)
        }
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
            WalletException.Recovery(failure("storage_failed")),
            WalletException.OutcomeUnknown(failure("timeout")),
            WalletException.Storage(StorageException.Unknown()),
            WalletException.RestoreQuestionOpen(),
        )
        for (error in errors) {
            for (isThrown in listOf(false, true)) {
                whenever(payer.payWithoutRequest(any(), any())).thenAnswer {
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
                whenever(payer.payRequest(any(), any())).thenAnswer {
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
        whenever(wallet.requests()).thenReturn(listOf(open))
        whenever(wallet.payments()).thenReturn(listOf(payment))
        whenever(payer.payRequest(any(), any())).thenReturn(PaymentResult(pending, emptyList()))
        sut.pay(open.id, PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING))
        assertEquals(PaykitIncomingRequest.Status.BEING_PAID, sut.incomingRequests().single().status)

        sut.handleOutcomes(listOf(PaymentOutcome.Failed("attempt", "no route")), wallet)

        assertEquals(PaykitIncomingRequest.Status.PAYABLE, sut.incomingRequests().single().status)
    }

    @Test
    fun `a request of a new store isn't held back by a payment of the one before`() = runTest {
        val open = request(9, OneTimeRequestStatus.OPEN)
        val pending = PaymentDecision.Outcome(PaymentOutcome.Pending("attempt"))
        whenever(wallet.requests()).thenReturn(listOf(open))
        whenever(wallet.payments()).thenReturn(emptyList())
        whenever(payer.payRequest(any(), any())).thenReturn(PaymentResult(pending, emptyList()))
        sut.pay(open.id, PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING))
        assertEquals(PaykitIncomingRequest.Status.BEING_PAID, sut.incomingRequests().single().status)

        sut.forgetPayments()

        assertEquals(PaykitIncomingRequest.Status.PAYABLE, sut.incomingRequests().single().status)
    }

    @Test
    fun `a failure the feed brings before pay returns leaves the request payable`() = runTest {
        val open = request(9, OneTimeRequestStatus.OPEN)
        val pending = PaymentDecision.Outcome(PaymentOutcome.Pending("attempt"))
        whenever(wallet.requests()).thenReturn(listOf(open))
        whenever(wallet.payments()).thenReturn(emptyList())
        whenever(payer.payRequest(any(), any())).doSuspendableAnswer {
            sut.handleOutcomes(listOf(PaymentOutcome.Failed("attempt", "no route")), wallet)
            PaymentResult(pending, emptyList())
        }

        sut.pay(open.id, PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING))

        assertEquals(PaykitIncomingRequest.Status.PAYABLE, sut.incomingRequests().single().status)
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
    fun `an address of a request that never went out names nobody`() = runTest {
        whenever(wallet.sendRequest(any(), any())).thenAnswer {
            assertTrue(sut.hasRequestAddress("bc1"))
            throw WalletException.Closed()
        }

        assertFailsWith<WalletException.Closed> {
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
    fun `a send the feed followed meanwhile keeps what the feed found`() = runTest {
        whenever(wallet.sendRequest(any(), any())).doSuspendableAnswer {
            orders.save(orders.load().map { it.copy(status = PaykitSentRequest.Status.PAID, requestHash = "followed") })
            SentRequest("msg", MessageDelivery.Accepted(1uL), RequestId(PAYER_BYTES, HASH))
        }

        val sent = sut.sendRequest(PAYER, bitcoin(1_000uL), "coffee", null, emptyList())

        assertEquals(PaykitSentRequest.Status.PAID, sent.status)
        assertEquals("followed", sent.requestHash)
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
    fun `a request still owed a record read after every try leaves no order`() = runTest {
        whenever(wallet.sendRequest(any(), any())).thenAnswer {
            throw WalletException.RetryLater(failure("record_read_owed"))
        }

        assertFailsWith<WalletException.RetryLater> { sut.sendRequest(PAYER, bitcoin(1uL), "", null, emptyList()) }

        assertTrue(orders.load().isEmpty())
    }

    @Test
    fun `a request Paykit refused as invalid, closed or not joined leaves no order and reloads the lists`() =
        runTest {
            val errors = listOf(
                WalletException.InvalidInput("amount"),
                WalletException.Closed(),
                WalletException.NotJoined(),
            )
            var call = 0
            whenever(wallet.sendRequest(any(), any())).thenAnswer { throw errors[call++] }
            val changes = changesSeen()

            errors.forEach { error ->
                val thrown = assertFailsWith<WalletException> {
                    sut.sendRequest(PAYER, bitcoin(1uL), "", null, emptyList())
                }
                assertEquals(error, thrown)
                assertTrue(orders.load().isEmpty())
            }
            assertEquals(errors.size, changes.size)
        }

    @Test
    fun `a request a shutdown cut short leaves no order though the wallet is no longer open`() = runTest {
        var open: NativeWallet? = wallet
        sut = createSut(openWallet = { open })
        whenever(wallet.sendRequest(any(), any())).thenAnswer {
            // A shutdown clears the open wallet before it closes the one sending.
            open = null
            throw WalletException.Closed()
        }

        assertFailsWith<WalletException.Closed> { sut.sendRequest(PAYER, bitcoin(1uL), "", null, emptyList()) }

        assertTrue(orders.load().isEmpty())
    }

    @Test
    fun `a request that may have gone out keeps its order`() = runTest {
        whenever(wallet.sendRequest(any(), any())).thenAnswer { throw WalletException.RetryLater(failure("not_now")) }

        assertFailsWith<WalletException.RetryLater> { sut.sendRequest(PAYER, bitcoin(1uL), "", null, emptyList()) }

        assertEquals(1, orders.load().size)
    }

    @Test
    fun `a retry's receive handles what it brought and reloads the lists`() = runTest {
        var calls = 0
        // The retry then fails for a reason that keeps the order, so only the receive tells the lists.
        whenever(wallet.sendRequest(any(), any())).thenAnswer {
            val code = if (calls++ == 0) "record_read_owed" else "not_now"
            throw WalletException.RetryLater(failure(code))
        }
        val report = receiveReport(mock<WalletEvent>())
        whenever(wallet.receive()).thenReturn(report)
        whenever(wallet.paymentOutcomes()).thenReturn(emptyList())
        whenever(wallet.payeeActivity()).thenReturn(emptyList())
        val changes = changesSeen()

        assertFailsWith<WalletException.RetryLater> { sut.sendRequest(PAYER, bitcoin(1uL), "", null, emptyList()) }

        assertEquals(2, calls)
        verify(wallet).paymentOutcomes()
        verify(wallet).payeeActivity()
        assertEquals(1, changes.size)
    }

    @Test
    fun `a receive reloads the lists only when it brought events`() = runTest {
        whenever(wallet.paymentOutcomes()).thenReturn(emptyList())
        whenever(wallet.payeeActivity()).thenReturn(emptyList())
        val changes = changesSeen()

        sut.afterReceive(wallet, hasEvents = false)
        assertTrue(changes.isEmpty())

        sut.afterReceive(wallet, hasEvents = true)
        assertEquals(1, changes.size)
    }

    @Test
    fun `a record read owed is retried after a receive`() = runTest {
        var calls = 0
        whenever(wallet.sendRequest(any(), any())).doSuspendableAnswer {
            if (calls++ == 0) throw WalletException.RetryLater(failure("record_read_owed"))
            SentRequest("msg", MessageDelivery.Accepted(1uL), RequestId(PAYER_BYTES, HASH))
        }

        sut.sendRequest(PAYER, bitcoin(1uL), "", null, emptyList())

        assertEquals(2, calls)
        verify(wallet, times(1)).receive()
    }

    @Test
    fun `record read owed gives up after three tries`() = runTest {
        var calls = 0
        val error = assertFailsWith<WalletException.RetryLater> {
            PaykitRecordReadOwed.retrying(receive = {}) {
                calls++
                throw WalletException.RetryLater(failure("record_read_owed"))
            }
        }
        assertEquals(3, calls)
        assertTrue(PaykitRecordReadOwed.isRecordReadOwed(error))
        assertTrue(!PaykitRecordReadOwed.isRecordReadOwed(WalletException.RetryLater(failure("not_now"))))
    }

    @Test
    fun `following orders that nothing changed writes nothing`() = runTest {
        whenever(wallet.payeeActivity()).thenReturn(emptyList())

        sut.followOrders(wallet)

        assertFalse(File(folder.root, "sent.json").exists())
    }

    @Test
    fun `a request Paykit still holds queued is not shown as waiting for payment`() = runTest {
        val queued = MessageDelivery.Queued(1uL, null)
        whenever(wallet.payeeActivity()).thenReturn(listOf(payee(PayeeStatus.REQUESTED)))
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
        whenever(wallet.payeeActivity()).thenReturn(listOf(payee(PayeeStatus.REQUESTED)))
        whenever(wallet.messageDelivery("msg")).thenReturn(MessageDelivery.Accepted(2uL))
        sut.followOrders(wallet)
        assertEquals(PaykitSentRequest.Status.REQUESTED, orders.load().single().status)
        verify(wallet).messageDelivery("msg")

        sut.followOrders(wallet)
        verify(wallet).messageDelivery("msg")
    }

    @Test
    fun `a request that couldn't be delivered stays failed until the payer answers it`() = runTest {
        whenever(wallet.payeeActivity()).thenReturn(listOf(payee(PayeeStatus.REQUESTED)))
        whenever(wallet.sendRequest(any(), any())).thenReturn(
            SentRequest("msg", MessageDelivery.Failed("unknown", 1uL), RequestId(PAYER_BYTES, HASH)),
        )

        val failed = sut.sendRequest(PAYER, bitcoin(1uL), "", null, emptyList())
        assertEquals(PaykitSentRequest.Status.FAILED, failed.status)
        sut.followOrders(wallet)
        assertEquals(PaykitSentRequest.Status.FAILED, orders.load().single().status)

        whenever(wallet.payeeActivity()).thenReturn(listOf(payee(PayeeStatus.ACCEPTED)))
        sut.followOrders(wallet)
        assertEquals(PaykitSentRequest.Status.ACCEPTED, orders.load().single().status)
    }

    @Test
    fun `a proof that arrived is credited and the order follows its record`() = runTest {
        orders.save(listOf(PaykitSentRequest("id", PAYER, 1uL, "", 0L, requestHash = HASH.toHex())))
        val proofReceived = payee(PayeeStatus.PROOF_RECEIVED)
        whenever(wallet.payeeActivity()).thenReturn(listOf(proofReceived), listOf(payee(PayeeStatus.RECEIPTED)))

        sut.followOrders(wallet)

        verify(wallet).confirmPayment(RECORD, null)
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
            listOf(payee(PayeeStatus.PROOF_RECEIVED, attemptId = "a1")),
            listOf(payee(PayeeStatus.RECEIPTED, attemptId = "a1")),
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
            listOf(payee(PayeeStatus.PROOF_RECEIVED, attemptId = "a1")),
            listOf(payee(PayeeStatus.RECEIPTED, attemptId = "a1")),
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

        sut.afterReceive(wallet)
        // One once kept isn't asked for again.
        verify(wallet, times(2)).confirmPayment(RECORD, null)
    }

    @Test
    fun `a proof for a request that reads cancelled is credited, gets its receipt and shows paid`() = runTest {
        orders.save(listOf(PaykitSentRequest("id", PAYER, 1uL, "", 0L, requestHash = HASH.toHex())))
        whenever(wallet.paymentOutcomes()).thenReturn(emptyList())
        whenever(wallet.payeeActivity()).thenReturn(
            listOf(payee(PayeeStatus.CANCELLED)),
            listOf(payee(PayeeStatus.PROOF_RECEIVED, attemptId = "a1")),
            listOf(payee(PayeeStatus.RECEIPTED, attemptId = "a1")),
        )
        whenever(wallet.confirmPayment(RECORD, null)).thenAnswer {
            sut.onPaymentVerified("a1", listOf("hash"))
            "receipt"
        }
        whenever(wallet.messageDelivery("receipt")).thenReturn(MessageDelivery.Accepted(1uL))

        sut.afterReceive(wallet)
        assertEquals(PaykitSentRequest.Status.DECLINED, orders.load().single().status)
        sut.afterReceive(wallet)

        verify(wallet).confirmPayment(RECORD, null)
        assertEquals(PaykitSentRequest.Status.PAID, orders.load().single().status)
        assertEquals(mapOf("hash" to PaykitReceiptStatus.SENT), receipts.statuses.first())
    }

    @Test
    fun `the usdt a proof names is kept with its request, once, and tells who paid`() = runTest {
        val sent = PaykitSentRequest("id", PAYER, 0uL, "", 0L, requestHash = HASH.toHex(), usdtUnits = 5uL)
        orders.save(listOf(sent, sent.copy(id = "other", requestHash = "ff", attemptId = "a2")))
        val received = PaykitUsdtReceived("0xab:1", units = 4uL, receivedAtMs = 9L)
        whenever(wallet.payeeActivity()).thenReturn(listOf(payee(PayeeStatus.PROOF_RECEIVED, attemptId = "a1")))
        whenever(wallet.confirmPayment(RECORD, null)).thenAnswer {
            assertEquals(PAYER, sut.onUsdtReceived("a1", received))
            null
        }

        sut.followOrders(wallet)

        assertEquals(listOf(received, null), orders.load().map { it.usdtReceived })
        assertEquals(PaykitSentRequest.Status.PROOF_RECEIVED, orders.load().first().status)
        assertEquals(PaykitSentRequest.UsdtResult.UNDERPAID, orders.load().first().usdtResult)

        assertEquals(PAYER, sut.onUsdtReceived("a2", received))
        assertNull(orders.load().last().usdtReceived)
        assertNull(sut.onUsdtReceived("unknown", received.copy(transfer = "0xcd:2")))
    }

    @Test
    fun `usdt counts only in full, and within the time its request allows`() {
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
        )
        fun result(units: ULong, atMs: Long, of: PaykitSentRequest = request) =
            of.copy(usdtReceived = PaykitUsdtReceived("0xab:1", units, atMs)).usdtResult

        assertNull(request.usdtResult)
        assertEquals(PaykitSentRequest.UsdtResult.VERIFIED, result(5_000_000uL, 12 * day))
        assertEquals(PaykitSentRequest.UsdtResult.UNDERPAID, result(4_999_999uL, 12 * day))
        assertEquals(PaykitSentRequest.UsdtResult.AFTER_EXPIRY, result(5_000_000uL, 12 * day + 1))
        assertEquals(PaykitSentRequest.UsdtResult.UNDERPAID, result(4_999_999uL, 12 * day + 1))
        // A time is taken to be up to two hours off, as the payment method tells Paykit.
        assertEquals(PaykitSentRequest.UsdtResult.VERIFIED, result(5_000_000uL, 10 * day - 2 * 60 * 60 * 1_000L))
        assertEquals(PaykitSentRequest.UsdtResult.BEFORE_REQUEST, result(1uL, 9 * day))
        assertEquals(
            PaykitSentRequest.UsdtResult.VERIFIED,
            result(5_000_000uL, 99 * day, of = request.copy(usdCents = null)),
        )
    }

    @Test
    fun `a proof that credits nothing yet leaves no receipt`() = runTest {
        orders.save(listOf(PaykitSentRequest("id", PAYER, 1uL, "", 0L, requestHash = HASH.toHex())))
        whenever(wallet.payeeActivity()).thenReturn(listOf(payee(PayeeStatus.PROOF_RECEIVED)))
        whenever(wallet.confirmPayment(RECORD, null)).thenReturn(null)

        sut.followOrders(wallet)

        assertEquals(emptyMap(), receipts.statuses.first())
        assertEquals(PaykitSentRequest.Status.PROOF_RECEIVED, orders.load().single().status)
    }

    @Test
    fun `a shop's payment is neither confirmed nor taken for this wallet's own request`() = runTest {
        val order = PaykitSentRequest("id", PAYER, 1uL, "", 0L)
        orders.save(listOf(order))
        whenever(wallet.payeeActivity()).thenReturn(listOf(payee(PayeeStatus.PROOF_RECEIVED, label = "shop")))

        sut.followOrders(wallet)

        verify(wallet, never()).confirmPayment(any(), anyOrNull())
        assertEquals(listOf(order), orders.load())
    }

    @Test
    fun `an order follows the records a retry's receive brought, even when the confirmation then fails`() = runTest {
        orders.save(listOf(PaykitSentRequest("id", PAYER, 1uL, "", 0L, requestHash = HASH.toHex())))
        var calls = 0
        whenever(wallet.confirmPayment(RECORD, null)).thenAnswer {
            val code = if (calls++ == 0) "record_read_owed" else "not_now"
            throw WalletException.RetryLater(failure(code))
        }
        whenever(wallet.paymentOutcomes()).thenReturn(emptyList())
        whenever(wallet.payeeActivity())
            .thenReturn(listOf(payee(PayeeStatus.PROOF_RECEIVED)), listOf(payee(PayeeStatus.RECEIPTED)))

        sut.followOrders(wallet)

        assertEquals(2, calls)
        assertEquals(PaykitSentRequest.Status.PAID, orders.load().single().status)
    }

    @Test
    fun `changes that arrive while a reader is busy fold into one`() = runTest {
        whenever(wallet.paymentOutcomes()).thenReturn(emptyList())
        whenever(wallet.payeeActivity()).thenReturn(emptyList())
        val busy = CompletableDeferred<Unit>()
        var seen = 0
        val reader = launch(UnconfinedTestDispatcher(testScheduler)) {
            sut.changes.collect {
                if (seen++ == 0) busy.await()
            }
        }
        sut.afterReceive(wallet, hasEvents = true)

        repeat(3) { sut.afterReceive(wallet, hasEvents = true) }
        busy.complete(Unit)
        testScheduler.advanceUntilIdle()

        assertEquals(2, seen)
        reader.cancel()
    }

    @Test
    fun `a request its payer dismissed reads rejected, however Paykit tells it`() {
        listOf(PayeeStatus.REJECTED, PayeeStatus.CANCELLED).forEach {
            assertEquals(
                PaykitSentRequest.Status.DECLINED,
                PaykitWalletRequests.status(it, PaykitSentRequest.Status.REQUESTED),
                "$it",
            )
        }
    }

    @Test
    fun `a payment's note is the one of the request it paid`() = runTest {
        val request = mock<OneTimeRequest> {
            on { id } doReturn RequestId(PAYER_BYTES, HASH)
            on { amount } doReturn PaykitBitcoin.amount(1uL)
            on { paymentReference } doReturn "Dinner"
            on { status } doReturn OneTimeRequestStatus.PAID
        }
        whenever(wallet.requests()).thenReturn(listOf(request))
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
    fun `no outcomes reads no payments`() = runTest {
        sut.handleOutcomes(emptyList(), wallet)

        verify(wallet, never()).payments()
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

            override suspend fun keepUnanswered(attempt: PaykitMethodAttempt, requestHash: ByteArray?) = Unit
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
        val error = WalletException.OutcomeUnknown(failure("timeout"))
        whenever(wallet.sendRequest(any(), any())).thenThrow(error)
        assertFailsWith<WalletException.OutcomeUnknown> { sut.sendRequest(PAYER, bitcoin(1uL), "", null, emptyList()) }
        val activity = listOf(payee(PayeeStatus.REQUESTED))
        val closed = mock<NativeWallet> { onBlocking { payeeActivity() } doReturn activity }

        assertFailsWith<PaykitWalletClosedError> { sut.followOrders(closed) }

        assertNull(orders.load().single().requestHash)
    }

    @Test
    fun `a request whose outcome is unknown keeps its order, which the feed links to its record`() = runTest {
        val error = WalletException.OutcomeUnknown(failure("timeout"))
        whenever(wallet.sendRequest(any(), any())).thenThrow(error)

        assertFailsWith<WalletException.OutcomeUnknown> { sut.sendRequest(PAYER, bitcoin(1uL), "", null, emptyList()) }
        assertEquals(PaykitSentRequest.Status.SENDING, orders.load().single().status)

        whenever(wallet.payeeActivity()).thenReturn(listOf(payee(PayeeStatus.REQUESTED)))
        sut.followOrders(wallet)

        val order = orders.load().single()
        assertEquals(HASH.toHex(), order.requestHash)
        assertEquals(RECORD.toHex(), order.record)
        assertEquals(PaykitSentRequest.Status.REQUESTED, order.status)
    }

    @Test
    fun `a record either of two unanswered orders for that payer and amount could have made links to neither`() =
        runTest {
            orders.save(
                listOf(
                    PaykitSentRequest("first", PAYER, 1uL, "", 0L),
                    PaykitSentRequest("second", PAYER, 1uL, "", 1L),
                )
            )
            whenever(wallet.payeeActivity()).thenReturn(listOf(payee(PayeeStatus.REQUESTED)))

            sut.followOrders(wallet)

            assertTrue(orders.load().all { it.requestHash == null && it.record == null })
        }

    @Test
    fun `a request paid to its own address without a proof reads paid, whatever its record says`() = runTest {
        val payment = PaykitOrderPayment(PaykitMethodAttempt.Rail.ONCHAIN, paidAtMs = 1_000L)
        orders.save(listOf(PaykitSentRequest("id", PAYER, 1uL, "", 0L, requestHash = HASH.toHex())))
        whenever(orderPayments.find(any())).thenReturn(mapOf("id" to payment), emptyMap())
        whenever(wallet.payeeActivity())
            .thenReturn(listOf(payee(PayeeStatus.ACCEPTED)), listOf(payee(PayeeStatus.CANCELLED)))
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
        whenever(wallet.payeeActivity()).thenReturn(listOf(payee(PayeeStatus.ACCEPTED)))
        sut.onSynced()
        sut.followOrders(wallet)
        verify(wallet, never()).cancelSentRequest(any(), anyOrNull())

        whenever(clock.now()).thenReturn(Instant.fromEpochMilliseconds(paidAtMs) + 1.hours)
        sut.onReset()
        sut.followOrders(wallet)
        verify(wallet, never()).cancelSentRequest(any(), anyOrNull())

        sut.onSynced()
        sut.followOrders(wallet)

        verify(wallet).cancelSentRequest(argThat { contentEquals(RECORD) }, eq("Paid outside Paykit"))
        assertEquals(PaykitSentRequest.Status.PAID, orders.load().single().status)
    }

    @Test
    fun `a paid request with a proof, an answer or a cancellation is not closed again`() = runTest {
        orders.save(listOf(paidOrder(paidAtMs = 1_000L)))
        sut.onSynced()
        val statuses = listOf(PayeeStatus.RECEIPTED, PayeeStatus.REJECTED, PayeeStatus.CANCELLED)

        statuses.forEach {
            whenever(wallet.payeeActivity()).thenReturn(listOf(payee(it)))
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
    fun `paying a contact without a request is unavailable while the gate is off`() = runTest {
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)

        assertFailsWith<PaykitRequestsError.PayWithoutRequestUnavailable> { sut.payContact(PAYER, plan) }
        assertFailsWith<PaykitRequestsError.PayWithoutRequestUnavailable> {
            sut.contactDestinations(PAYER, reviewed.amount, isPublic = false)
        }
        assertFailsWith<PaykitRequestsError.PayWithoutRequestUnavailable> {
            createSut(destinations = null, canPayWithoutRequest = true)
                .contactDestinations(PAYER, reviewed.amount, isPublic = false)
        }
        verifyNoInteractions(payer)
    }

    @Test
    fun `paying a contact pays the reviewed way with the plan staged and handles the outcome`() = runTest {
        val outcome = PaymentOutcome.Paid("attempt", "message")
        var staged: PaykitPaymentPlan? = null
        whenever(payer.payWithoutRequest(any(), any())).doSuspendableAnswer {
            staged = stage.current
            PaymentResult(PaymentDecision.Outcome(outcome), emptyList())
        }
        whenever(wallet.payments()).thenReturn(emptyList())
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)

        val result = createSut(canPayWithoutRequest = true).payContact(PAYER, plan)

        assertEquals(PaykitPayResult.Outcome(outcome), result)
        assertEquals(plan.copy(payee = PAYER), staged)
        assertNull(stage.current)
        verify(payer).payWithoutRequest(check { assertTrue(it.contentEquals(PAYER_BYTES)) }, eq(reviewed))
        verify(wallet).acknowledgePaymentOutcome(outcome)
    }

    @Test
    fun `a contact's ways say whether they are its public ones`() = runTest {
        whenever(payer.contactDestinations(any(), any(), any(), any())).thenReturn(listOf(reviewed))
        val contactSut = createSut(canPayWithoutRequest = true)

        for (isPublic in listOf(false, true)) {
            assertEquals(
                listOf(reviewed.copy(isPublic = isPublic)),
                contactSut.contactDestinations(PAYER, reviewed.amount, isPublic),
            )
            verify(payer).contactDestinations(any(), eq(reviewed.amount), eq(isPublic), eq(emptyList()))
        }
    }

    @Test
    fun `a contact waiting for its list is refused with the code that leads to its public ways`() = runTest {
        whenever(payer.contactDestinations(any(), any(), any(), any()))
            .thenAnswer { throw WalletException.RetryLater(failure("waiting_for_list")) }

        val error = assertFailsWith<WalletException> {
            createSut(canPayWithoutRequest = true).contactDestinations(PAYER, reviewed.amount, isPublic = false)
        }

        assertEquals("waiting_for_list", sut.refusalCode(error))
    }

    @Test
    fun `paying an invalid contact key fails before Paykit is called`() = runTest {
        assertFailsWith<PaykitRequestsError.InvalidPublicKey> {
            createSut(canPayWithoutRequest = true)
                .payContact("not a key", PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL))
        }
        verifyNoInteractions(payer)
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

    private fun payee(status: PayeeStatus, label: String? = null, attemptId: String? = null) = PayeeRequest(
        record = RECORD,
        payer = PAYER_BYTES,
        requestHash = HASH,
        amount = PaykitBitcoin.amount(1uL),
        label = label,
        attemptId = attemptId,
        status = status,
        divergent = false,
        recurring = false,
        periods = emptyList(),
    )
}
