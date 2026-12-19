package to.bitkit.services.paykit

import com.synonym.paykit.AcceptOptions
import com.synonym.paykit.Amount
import com.synonym.paykit.BillingPeriod
import com.synonym.paykit.ListEndpoint
import com.synonym.paykit.MessageDelivery
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.PayeeRequest
import com.synonym.paykit.PayeeStatus
import com.synonym.paykit.PaymentDecision
import com.synonym.paykit.PaymentEntry
import com.synonym.paykit.PaymentOptions
import com.synonym.paykit.PaymentOutcome
import com.synonym.paykit.PaymentRefusal
import com.synonym.paykit.PaymentResult
import com.synonym.paykit.PeriodView
import com.synonym.paykit.PriorPaymentDoubt
import com.synonym.paykit.Receipt
import com.synonym.paykit.ReceiptDetails
import com.synonym.paykit.RefusalKind
import com.synonym.paykit.RequestDestination
import com.synonym.paykit.RequestDraft
import com.synonym.paykit.RequestId
import com.synonym.paykit.SentRequest
import com.synonym.paykit.WalletEvent
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletFailure
import com.synonym.paykit.WalletReceiveReport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argThat
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.isNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.ext.toHex
import to.bitkit.models.PubkyPublicKeyFormat
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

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
    private val stage = PaykitPaymentPlans()
    private lateinit var orders: PaykitJsonFile<List<PaykitSentRequest>>
    private lateinit var sut: PaykitWalletRequests

    @Before
    fun setUp() {
        orders = PaykitJsonFile(File(folder.root, "sent.json"), ListSerializer(PaykitSentRequest.serializer())) {
            emptyList()
        }
        val report = receiveReport()
        whenever { wallet.receive() }.thenReturn(report)
        sut = createSut()
    }

    private fun receiveReport(vararg events: WalletEvent) = mock<WalletReceiveReport> {
        on { this.events } doReturn events.toList()
    }

    private fun TestScope.changesSeen(): List<Unit> {
        val seen = mutableListOf<Unit>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sut.changes.collect { seen += it } }
        return seen
    }

    private fun createSut(
        contactPay: PaykitContactPayWallet? = null,
        canPayWithoutRequest: Boolean = false,
        effects: PaykitOutcomeEffects? = null,
        openWallet: () -> NativeWallet? = { wallet },
        scheduleReminders: suspend (suspend () -> List<PaykitIncomingRequest>) -> Unit = {},
        creditQuestions: PaykitCreditQuestions = PaykitCreditQuestions(),
        receipts: PaykitReceipts? = null,
    ) = PaykitWalletRequests(
        wallet = openWallet,
        orders = orders,
        journal = PaykitMethodJournal(
            PaykitJsonFile(File(folder.root, "journal.json"), ListSerializer(PaykitMethodAttempt.serializer())) {
                emptyList()
            },
        ),
        ledger = PaykitJsonFile(
            File(folder.root, "outcomes.json"),
            MapSerializer(String.serializer(), PaykitOutcomeRank.serializer()),
        ) { emptyMap() },
        plans = stage,
        effects = { effects },
        usdtAddress = { "0xabc" },
        ioDispatcher = Dispatchers.Unconfined,
        contactPay = { contactPay },
        canPayWithoutRequest = canPayWithoutRequest,
        scheduleReminders = scheduleReminders,
        creditQuestions = creditQuestions,
        receipts = { receipts },
    )

    private fun receipts() = PaykitReceipts(
        PaykitJsonFile(File(folder.root, "receipts.json"), ListSerializer(PaykitReceipt.serializer())) { emptyList() },
    )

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
        whenever(wallet.payRequest(any(), any())).doSuspendableAnswer {
            staged = stage.current
            PaymentResult(PaymentDecision.Outcome(outcome), emptyList())
        }
        whenever(wallet.payments()).thenReturn(emptyList())

        val result = sut.pay(RequestId(PAYER_BYTES, HASH), plan)

        assertEquals(plan, staged)
        assertNull(stage.current)
        assertEquals(PaykitPayResult.Outcome(outcome), result)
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
    fun `a may-be-paid refusal asks the user, counting other apps' failures`() = runTest {
        val doubt = mock<PriorPaymentDoubt> {
            on { otherAppFailed } doReturn listOf("other")
            on { pendingAtMethod } doReturn emptyList()
            on { unknown } doReturn emptyList()
            on { orphaned } doReturn emptyList()
            on { restored } doReturn emptyList()
        }
        val refusal = mock<PaymentRefusal> { on { kind() } doReturn RefusalKind.MayBePaid(doubt) }
        val error = WalletException.NeedsUser(failure("may_be_paid", refusal))
        whenever(wallet.payRequest(any(), any())).thenReturn(PaymentResult(PaymentDecision.Error(error), emptyList()))

        val result = sut.pay(RequestId(PAYER_BYTES, HASH), PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING))

        assertIs<PaykitPayResult.NeedsConfirmation>(result)
        assertEquals(PaykitPaymentConfirmation.Reason.MayBePaid(1, 0, 0), result.confirmation.reason)
        assertEquals(refusal, result.confirmation.refusal)
    }

    @Test
    fun `an attempt-failed refusal asks about the refusal it wraps`() {
        val inner = mock<PaymentRefusal> { on { kind() } doReturn mock<RefusalKind.Blocked>() }
        val outer = mock<PaymentRefusal> {
            on { kind() } doReturn RefusalKind.AttemptFailed
            on { attemptedFailure() } doReturn inner
        }

        val confirmation = PaykitPaymentConfirmation.from(outer)

        assertEquals(PaykitPaymentConfirmation.Reason.Blocked, confirmation?.reason)
        assertEquals(inner, confirmation?.refusal)
    }

    @Test
    fun `a refusal the user can't confirm is reported with its code`() = runTest {
        val error = WalletException.Permanent(failure("cancelled"))
        whenever(wallet.payRequest(any(), any())).thenReturn(PaymentResult(PaymentDecision.Error(error), emptyList()))

        val result = sut.pay(RequestId(PAYER_BYTES, HASH), PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING))

        assertEquals(PaykitPayResult.Refused("cancelled"), result)
    }

    @Test
    fun `a pay whose outcome is unknown, answered or thrown, is pending and never refused`() = runTest {
        val error = WalletException.OutcomeUnknown(failure("outcome_unknown"))
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING)
        whenever(wallet.payRequest(any(), any()))
            .thenReturn(PaymentResult(PaymentDecision.Error(error), emptyList()))
            .thenThrow(error)

        assertEquals(PaykitPayResult.Pending, sut.pay(RequestId(PAYER_BYTES, HASH), plan))
        assertEquals(PaykitPayResult.Pending, sut.pay(RequestId(PAYER_BYTES, HASH), plan))
    }

    @Test
    fun `the order is saved before the request goes out and gets its hash after`() = runTest {
        whenever(wallet.sendRequest(any(), any())).doSuspendableAnswer {
            assertEquals(PaykitSentRequest.Status.SENDING, orders.load().single().status)
            SentRequest("msg", mock<MessageDelivery>(), RequestId(PAYER_BYTES, HASH))
        }

        val sent = sut.sendRequest(
            PAYER,
            1_000uL,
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
    fun `a usdt request asks the usdt amount at this wallet's usdt address`() = runTest {
        var draft: RequestDraft? = null
        whenever(wallet.sendRequest(any(), any())).doSuspendableAnswer {
            draft = it.getArgument<RequestDraft>(1)
            SentRequest("msg", mock<MessageDelivery>(), RequestId(PAYER_BYTES, HASH))
        }

        val sent = sut.sendUsdtRequest(PAYER, 1_500_000uL, "coffee", null)

        val sentDraft = checkNotNull(draft)
        assertEquals(PaykitUsdtProfile.amount(1_500_000uL), sentDraft.amount)
        assertEquals(
            RequestDestination.Endpoints(listOf(ListEndpoint(PaykitUsdtProfile.IDENTIFIER, "0xabc"))),
            sentDraft.destination,
        )
        assertEquals(1_500_000uL, sent.usdtUnits)
        assertEquals(PaykitSentRequest.Status.REQUESTED, sent.status)
    }

    @Test
    fun `a send the feed followed meanwhile keeps what the feed found`() = runTest {
        whenever(wallet.sendRequest(any(), any())).doSuspendableAnswer {
            orders.save(orders.load().map { it.copy(status = PaykitSentRequest.Status.PAID, requestHash = "followed") })
            SentRequest("msg", mock<MessageDelivery>(), RequestId(PAYER_BYTES, HASH))
        }

        val sent = sut.sendRequest(PAYER, 1_000uL, "coffee", null, emptyList())

        assertEquals(PaykitSentRequest.Status.PAID, sent.status)
        assertEquals("followed", sent.requestHash)
    }

    @Test
    fun `a request with no note carries a generated reference that reads back as no note`() = runTest {
        var reference: String? = null
        whenever(wallet.sendRequest(any(), any())).doSuspendableAnswer {
            reference = it.getArgument<RequestDraft>(1).paymentReference
            SentRequest("msg", mock<MessageDelivery>(), RequestId(PAYER_BYTES, HASH))
        }

        val sent = sut.sendRequest(PAYER, 1_000uL, "", null, emptyList())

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

        assertFailsWith<WalletException.NotSent> { sut.sendRequest(PAYER, 1uL, "", null, emptyList()) }

        assertTrue(orders.load().isEmpty())
    }

    @Test
    fun `a request still owed a record read after every try leaves no order`() = runTest {
        whenever(wallet.sendRequest(any(), any())).thenAnswer {
            throw WalletException.RetryLater(failure("record_read_owed"))
        }

        assertFailsWith<WalletException.RetryLater> { sut.sendRequest(PAYER, 1uL, "", null, emptyList()) }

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
                val thrown = assertFailsWith<WalletException> { sut.sendRequest(PAYER, 1uL, "", null, emptyList()) }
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

        assertFailsWith<WalletException.Closed> { sut.sendRequest(PAYER, 1uL, "", null, emptyList()) }

        assertTrue(orders.load().isEmpty())
    }

    @Test
    fun `a request that may have gone out keeps its order`() = runTest {
        whenever(wallet.sendRequest(any(), any())).thenAnswer { throw WalletException.RetryLater(failure("not_now")) }

        assertFailsWith<WalletException.RetryLater> { sut.sendRequest(PAYER, 1uL, "", null, emptyList()) }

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

        assertFailsWith<WalletException.RetryLater> { sut.sendRequest(PAYER, 1uL, "", null, emptyList()) }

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
            SentRequest("msg", mock<MessageDelivery>(), RequestId(PAYER_BYTES, HASH))
        }

        sut.sendRequest(PAYER, 1uL, "", null, emptyList())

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
    fun `a credited request keeps its receipt for the payment its proof's attempt verified`() = runTest {
        val receipts = receipts()
        val sut = createSut(receipts = receipts)
        val proofReceived = payee(PayeeStatus.PROOF_RECEIVED).copy(attemptId = "attempt-1")
        whenever(wallet.payeeActivity()).thenReturn(listOf(proofReceived))
        whenever(wallet.confirmPayment(RECORD, null)).thenAnswer {
            receipts.noteVerified("attempt-0", "other")
            receipts.noteVerified("attempt-1", "ab12")
            "msg-1"
        }

        sut.followOrders(wallet)

        assertEquals(mapOf("ab12" to PaykitReceiptStatus.SENDING), receipts.statuses.first())
    }

    @Test
    fun `a credited period keeps its receipt for the payment its own receipt's attempt verified`() = runTest {
        val receipts = receipts()
        val sut = createSut(receipts = receipts)
        val periodRecord = ByteArray(8) { 5 }
        val billing = BillingPeriod(0uL, 10uL)
        val period = PeriodView(periodRecord, billing, emptyList(), true, false, null)
        val receipt = Receipt(periodRecord, PAYER_BYTES, HASH, billing, "attempt-2", "msg-2", null, null, null)
        val recurring = payee(PayeeStatus.REQUESTED).copy(recurring = true, periods = listOf(period))
        val credited = recurring.copy(periods = listOf(period.copy(credited = true, receipt = receipt)))
        whenever(wallet.payeeActivity()).thenReturn(listOf(recurring), listOf(credited))
        whenever(wallet.confirmPayment(periodRecord, null)).thenAnswer {
            receipts.noteVerified("attempt-2", "cd34")
            "msg-2"
        }

        sut.followOrders(wallet)

        assertEquals(mapOf("cd34" to PaykitReceiptStatus.SENDING), receipts.statuses.first())
    }

    @Test
    fun `a pass after a receive follows each receipt's delivery`() = runTest {
        val receipts = receipts()
        val sut = createSut(receipts = receipts)
        receipts.noteVerified("attempt-1", "ab12")
        receipts.credit(confirm = { "msg-1" }, attemptOf = { "attempt-1" })
        whenever(wallet.paymentOutcomes()).thenReturn(emptyList())
        whenever(wallet.payeeActivity()).thenReturn(emptyList())
        whenever(wallet.messageDelivery("msg-1")).thenReturn(MessageDelivery.Accepted(acceptedAtMs = 1u))

        sut.afterReceive(wallet)

        assertEquals(mapOf("ab12" to PaykitReceiptStatus.SENT), receipts.statuses.first())
    }

    @Test
    fun `a credit the user said yes to that fails reaches the user`() = runTest {
        whenever(wallet.confirmPayment(RECORD, null)).thenAnswer { throw WalletException.NotSent(failure("offline")) }

        assertFailsWith<WalletException.NotSent> { sut.creditAccepted(RECORD.toHex()) }
    }

    @Test
    fun `a credit at a risk of counting twice is asked, and credited with the risk accepted on the yes`() = runTest {
        val questions = PaykitCreditQuestions()
        val sut = createSut(creditQuestions = questions)
        val accepted = ReceiptDetails(unmarkedCreditConfirmed = false, maybeCreditedConfirmed = true)
        orders.save(listOf(PaykitSentRequest("id", PAYER, 1uL, "", 0L, requestHash = HASH.toHex())))
        whenever(wallet.payeeActivity())
            .thenReturn(listOf(payee(PayeeStatus.PROOF_RECEIVED)), listOf(payee(PayeeStatus.RECEIPTED)))
        whenever(wallet.confirmPayment(RECORD, null))
            .thenAnswer { throw WalletException.NeedsUser(failure("maybe_credited")) }

        sut.followOrders(wallet)

        val asked = PaykitCreditQuestion(RECORD.toHex(), PaykitCreditQuestion.Risk.MAYBE_CREDITED)
        assertEquals(asked, questions.question.value)

        sut.creditAccepted(requireNotNull(questions.accept()))

        verify(wallet).confirmPayment(RECORD, accepted)
        assertNull(questions.question.value)
        // The credited request leaves the active list at once.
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
    fun `a paid period of a recurring request is credited by its own record`() = runTest {
        val periodRecord = ByteArray(8) { 5 }
        val period = PeriodView(periodRecord, BillingPeriod(0uL, 10uL), emptyList(), true, false, null)
        val credited = PeriodView(RECORD, BillingPeriod(10uL, 20uL), emptyList(), true, true, null)
        val recurring = payee(PayeeStatus.REQUESTED).copy(recurring = true, periods = listOf(period, credited))
        whenever(wallet.payeeActivity()).thenReturn(listOf(recurring))

        sut.followOrders(wallet)

        verify(wallet).confirmPayment(periodRecord, null)
        verify(wallet, never()).confirmPayment(RECORD, null)
    }

    @Test
    fun `paying a period accepts the subscription first, then pays that period`() = runTest {
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
        val outcome = PaymentOutcome.Paid("attempt", "message")
        val period = BillingPeriod(0uL, 10uL)
        whenever(wallet.payPeriod(any(), any(), any()))
            .thenReturn(PaymentResult(PaymentDecision.Outcome(outcome), emptyList()))
        whenever(wallet.payments()).thenReturn(emptyList())

        val result = sut.payPeriod(recurringRequest(period, isSubscribed = false), plan)

        val order = inOrder(wallet)
        order.verify(wallet).acceptSubscription(any(), isNull())
        order.verify(wallet).payPeriod(any(), argThat { this == period }, any())
        assertEquals(PaykitPayResult.Outcome(outcome), result)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `an outcome already handled whose acknowledgement fails counts as no change`() = runTest {
        val sut = createSut()
        val outcome = PaymentOutcome.Paid("attempt", "message")
        whenever(wallet.payments()).thenReturn(emptyList())
        sut.handleOutcomes(listOf(outcome), wallet)
        whenever(wallet.acknowledgePaymentOutcome(outcome))
            .thenAnswer { throw WalletException.RetryLater(failure("offline")) }
        val change = async(start = CoroutineStart.UNDISPATCHED) { withTimeoutOrNull(100) { sut.dataChanges.first() } }
        runCurrent()

        assertFailsWith<WalletException.RetryLater> { sut.handleOutcomes(listOf(outcome), wallet) }

        assertNull(change.await())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a reset reaches the screens without counting as a data change`() = runTest {
        val sut = createSut()
        val update = async(start = CoroutineStart.UNDISPATCHED) { sut.changes.first() }
        val change = async(start = CoroutineStart.UNDISPATCHED) { withTimeoutOrNull(100) { sut.dataChanges.first() } }
        runCurrent()

        sut.onReset()

        assertEquals(Unit, update.await())
        assertNull(change.await())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a quiet pass counts as no data change`() = runTest {
        val sut = createSut()
        whenever(wallet.payeeActivity()).thenReturn(emptyList())
        val change = async(start = CoroutineStart.UNDISPATCHED) { withTimeoutOrNull(100) { sut.dataChanges.first() } }
        runCurrent()

        sut.followOrders(wallet)

        assertNull(change.await())
    }

    @Test
    fun `a held subscription asks first, then accepts on the yes and leaves that refusal out of the payment`() =
        runTest {
            val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
            val outcome = PaymentOutcome.Paid("attempt", "message")
            val held = mock<PaymentRefusal> { on { kind() } doReturn mock<RefusalKind.HeldAfterRestore>() }
            val request = recurringRequest(BillingPeriod(0uL, 10uL), isSubscribed = false)
            whenever(wallet.acceptSubscription(any(), isNull()))
                .thenAnswer { throw WalletException.NeedsUser(failure("held_after_restore", held)) }
            whenever(wallet.payPeriod(any(), any(), any()))
                .thenReturn(PaymentResult(PaymentDecision.Outcome(outcome), emptyList()))
            whenever(wallet.payments()).thenReturn(emptyList())

            val asked = sut.payPeriod(request, plan)
            val paid = sut.payPeriod(request, plan, confirmed = listOf(held))

            assertEquals(held, (asked as PaykitPayResult.NeedsConfirmation).confirmation.refusal)
            val acceptance = AcceptOptions(possiblyCancelledConfirmed = held, blockedConfirmed = null)
            verify(wallet).acceptSubscription(any(), eq(acceptance))
            verify(wallet).payPeriod(any(), any(), argThat { confirmedRefusals.isEmpty() })
            assertEquals(PaykitPayResult.Outcome(outcome), paid)
        }

    @Test
    fun `a retry for the period's own question carries both yeses without accepting again`() = runTest {
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
        val outcome = PaymentOutcome.Paid("attempt", "message")
        val held = mock<PaymentRefusal> { on { kind() } doReturn mock<RefusalKind.HeldAfterRestore>() }
        val priced = mock<PaymentRefusal> { on { kind() } doReturn mock<RefusalKind.PricedByRate>() }
        val pricedError = WalletException.NeedsUser(failure("priced_by_rate", priced))
        val request = recurringRequest(BillingPeriod(0uL, 10uL), isSubscribed = false)
        whenever(wallet.payPeriod(any(), any(), any())).thenReturn(
            PaymentResult(PaymentDecision.Error(pricedError), emptyList()),
            PaymentResult(PaymentDecision.Outcome(outcome), emptyList()),
        )
        whenever(wallet.payments()).thenReturn(emptyList())

        val asked = sut.payPeriod(request, plan, confirmed = listOf(held))
        val paid = sut.payPeriod(request, plan, confirmed = listOf(held, priced))

        assertEquals(priced, (asked as PaykitPayResult.NeedsConfirmation).confirmation.refusal)
        verify(wallet, times(1)).acceptSubscription(any(), anyOrNull())
        verify(wallet).payPeriod(any(), any(), argThat { confirmedRefusals == listOf(priced) })
        assertEquals(PaykitPayResult.Outcome(outcome), paid)
    }

    @Test
    fun `an acceptance made for a payment that failed is made again for the next try`() = runTest {
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
        val request = recurringRequest(BillingPeriod(0uL, 10uL), isSubscribed = false)
        val offline = WalletException.NotSent(failure("offline"))
        whenever(wallet.payPeriod(any(), any(), any())).thenThrow(offline)
        whenever(wallet.recurringRequests()).thenReturn(emptyList())

        repeat(2) { assertFailsWith<WalletException.NotSent> { sut.payPeriod(request, plan) } }

        verify(wallet, times(2)).acceptSubscription(any(), anyOrNull())
    }

    @Test
    fun `an acceptance made for a cancelled payment is made again, and screens and reminders hear of it`() = runTest {
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
        val request = recurringRequest(BillingPeriod(0uL, 10uL), isSubscribed = false)
        var reschedules = 0
        val sut = createSut(scheduleReminders = {
            yield()
            reschedules++
        })
        val changes = async(start = CoroutineStart.UNDISPATCHED) { sut.changes.first() }
        whenever(wallet.recurringRequests()).thenReturn(emptyList())
        whenever(wallet.payPeriod(any(), any(), any())).doSuspendableAnswer { awaitCancellation() }

        repeat(2) {
            val paying = launch(start = CoroutineStart.UNDISPATCHED) { sut.payPeriod(request, plan) }
            paying.cancelAndJoin()
        }

        verify(wallet, times(2)).acceptSubscription(any(), anyOrNull())
        assertEquals(Unit, withTimeout(1_000) { changes.await() })
        // A suspending reschedule still runs to the end in a cancelled payment.
        assertEquals(2, reschedules)
    }

    @Test
    fun `an acceptance kept for a question the user dismissed or declined is made again for the next try`() = runTest {
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
        val request = recurringRequest(BillingPeriod(0uL, 10uL), isSubscribed = false)
        val priced = mock<PaymentRefusal> { on { kind() } doReturn mock<RefusalKind.PricedByRate>() }
        val asked = WalletException.NeedsUser(failure("priced_by_rate", priced))
        val result = PaymentResult(PaymentDecision.Error(asked), emptyList())
        whenever(wallet.payPeriod(any(), any(), any())).thenReturn(result)
        whenever(wallet.recurringRequests()).thenReturn(emptyList())

        sut.payPeriod(request, plan)
        sut.forgetAcceptance(request.id)
        sut.payPeriod(request, plan)
        sut.decline(request.id)
        sut.payPeriod(request, plan)

        verify(wallet, times(3)).acceptSubscription(any(), anyOrNull())
    }

    @Test
    fun `a decline moves the reminders even when its caller is gone once the cancel went out`() = runTest {
        var reschedules = 0
        val sut = createSut(scheduleReminders = {
            yield()
            reschedules++
        })
        whenever(wallet.recurringRequests()).thenReturn(emptyList())

        val declining = launch(start = CoroutineStart.UNDISPATCHED) { sut.decline(RequestId(PAYER_BYTES, HASH)) }
        declining.cancelAndJoin()

        verify(wallet).cancelRequest(any(), anyOrNull())
        assertEquals(1, reschedules)
    }

    @Test
    fun `an acceptance made for a paid period or a gone identity is made again for the next one`() = runTest {
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
        val outcome = PaymentOutcome.Paid("attempt", "message")
        val request = recurringRequest(BillingPeriod(0uL, 10uL), isSubscribed = false)
        val priced = mock<PaymentRefusal> { on { kind() } doReturn mock<RefusalKind.PricedByRate>() }
        val asked = WalletException.NeedsUser(failure("priced_by_rate", priced))
        whenever(wallet.payPeriod(any(), any(), any())).thenReturn(
            PaymentResult(PaymentDecision.Outcome(outcome), emptyList()),
            PaymentResult(PaymentDecision.Error(asked), emptyList()),
        )
        whenever(wallet.payments()).thenReturn(emptyList())

        sut.payPeriod(request, plan)
        sut.payPeriod(request, plan)
        sut.reset()
        sut.payPeriod(request, plan)

        verify(wallet, times(3)).acceptSubscription(any(), anyOrNull())
    }

    @Test
    fun `a period whose payment outcome is unknown is pending, tells screens and moves its reminder`() = runTest {
        val scheduled = mutableListOf<List<PaykitIncomingRequest>>()
        val sut = createSut(scheduleReminders = { scheduled.add(it()) })
        val changes = async(start = CoroutineStart.UNDISPATCHED) { sut.changes.first() }
        val unknown = WalletException.OutcomeUnknown(failure("outcome_unknown"))
        whenever(wallet.payPeriod(any(), any(), any())).thenThrow(unknown)
        whenever(wallet.recurringRequests()).thenReturn(emptyList())
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)

        val result = sut.payPeriod(recurringRequest(BillingPeriod(0uL, 10uL), isSubscribed = true), plan)

        assertEquals(PaykitPayResult.Pending, result)
        assertEquals(Unit, withTimeout(1.seconds) { changes.await() })
        assertEquals(1, scheduled.size)
    }

    @Test
    fun `a subscription accepted before its payment failed still tells screens and moves its reminder`() = runTest {
        val scheduled = mutableListOf<List<PaykitIncomingRequest>>()
        val sut = createSut(scheduleReminders = { scheduled.add(it()) })
        val changes = async(start = CoroutineStart.UNDISPATCHED) { sut.changes.first() }
        val offline = WalletException.NotSent(failure("offline"))
        whenever(wallet.payPeriod(any(), any(), any())).thenThrow(offline)
        whenever(wallet.recurringRequests()).thenReturn(emptyList())
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)

        assertFailsWith<WalletException.NotSent> {
            sut.payPeriod(recurringRequest(BillingPeriod(0uL, 10uL), isSubscribed = false), plan)
        }

        verify(wallet).acceptSubscription(any(), isNull())
        assertEquals(Unit, withTimeout(1.seconds) { changes.await() })
        assertEquals(1, scheduled.size)
    }

    @Test
    fun `an acceptance that landed earlier still pays the period`() = runTest {
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
        val outcome = PaymentOutcome.Paid("attempt", "message")
        val subscribed = WalletException.Permanent(failure("subscribed"))
        whenever(wallet.acceptSubscription(any(), anyOrNull())).thenThrow(subscribed)
        whenever(wallet.payPeriod(any(), any(), any()))
            .thenReturn(PaymentResult(PaymentDecision.Outcome(outcome), emptyList()))
        whenever(wallet.payments()).thenReturn(emptyList())

        val result = sut.payPeriod(recurringRequest(BillingPeriod(0uL, 10uL), isSubscribed = false), plan)

        assertEquals(PaykitPayResult.Outcome(outcome), result)
    }

    @Test
    fun `an acceptance that landed earlier keeps the refusals it took out of the payment`() = runTest {
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
        val blocked = mock<PaymentRefusal> { on { kind() } doReturn mock<RefusalKind.Blocked>() }
        val subscribed = WalletException.Permanent(failure("subscribed"))
        whenever(wallet.acceptSubscription(any(), anyOrNull())).thenThrow(subscribed)
        whenever(wallet.payPeriod(any(), any(), any())).thenReturn(
            PaymentResult(PaymentDecision.Outcome(PaymentOutcome.Paid("attempt", "message")), emptyList())
        )
        whenever(wallet.payments()).thenReturn(emptyList())
        val request = recurringRequest(BillingPeriod(0uL, 10uL), isSubscribed = false)

        sut.payPeriod(request, plan, listOf(blocked))

        val options = argumentCaptor<PaymentOptions>()
        verify(wallet).payPeriod(any(), any(), options.capture())
        assertTrue(options.firstValue.confirmedRefusals.isEmpty())
    }

    @Test
    fun `a period waiting for a payment list is paid to the payee's public endpoints`() = runTest {
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
        val outcome = PaymentOutcome.Paid("attempt", "message")
        whenever(wallet.payments()).thenReturn(emptyList())
        listOf("waiting_for_list", "waiting_for_list_clock_behind", "no_destination").forEach { code ->
            clearInvocations(wallet)
            val waiting = WalletException.RetryLater(failure(code))
            whenever(wallet.payPeriod(any(), any(), any())).thenReturn(
                PaymentResult(PaymentDecision.Error(waiting), emptyList()),
                PaymentResult(PaymentDecision.Outcome(outcome), emptyList()),
            )

            val result = sut.payPeriod(recurringRequest(BillingPeriod(0uL, 10uL), isSubscribed = true), plan)

            val options = argumentCaptor<PaymentOptions>()
            verify(wallet, times(2)).payPeriod(any(), any(), options.capture())
            assertEquals(listOf(false, true), options.allValues.map { it.publicEndpointsConfirmed }, code)
            assertEquals(PaykitPayResult.Outcome(outcome), result, code)
        }
    }

    @Test
    fun `a subscribed request pays its period without accepting again`() = runTest {
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
        whenever(wallet.payPeriod(any(), any(), any())).thenReturn(
            PaymentResult(PaymentDecision.Outcome(PaymentOutcome.Paid("attempt", "message")), emptyList())
        )
        whenever(wallet.payments()).thenReturn(emptyList())

        sut.payPeriod(recurringRequest(BillingPeriod(0uL, 10uL), isSubscribed = true), plan)

        verify(wallet, never()).acceptSubscription(any(), anyOrNull())
    }

    @Test
    fun `a cancelled order stays cancelled while its record still reads requested or accepted`() {
        assertEquals(
            PaykitSentRequest.Status.CANCELLED,
            PaykitWalletRequests.status(PayeeStatus.REQUESTED, PaykitSentRequest.Status.CANCELLED),
        )
        assertEquals(
            PaykitSentRequest.Status.CANCELLED,
            PaykitWalletRequests.status(PayeeStatus.ACCEPTED, PaykitSentRequest.Status.CANCELLED),
        )
        assertEquals(
            PaykitSentRequest.Status.DECLINED,
            PaykitWalletRequests.status(PayeeStatus.REJECTED, PaykitSentRequest.Status.REQUESTED),
        )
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
            override suspend fun apply(outcome: PaymentOutcome, payment: PaymentEntry?, attempt: PaykitMethodAttempt?) {
                yield()
                applied += outcome
            }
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
        assertFailsWith<WalletException.OutcomeUnknown> { sut.sendRequest(PAYER, 1uL, "", null, emptyList()) }
        val activity = listOf(payee(PayeeStatus.REQUESTED))
        val closed = mock<NativeWallet> { onBlocking { payeeActivity() } doReturn activity }

        assertFailsWith<PaykitWalletClosedError> { sut.followOrders(closed) }

        assertNull(orders.load().single().requestHash)
    }

    @Test
    fun `a request whose outcome is unknown keeps its order, which the feed links to its record`() = runTest {
        val error = WalletException.OutcomeUnknown(failure("timeout"))
        whenever(wallet.sendRequest(any(), any())).thenThrow(error)

        assertFailsWith<WalletException.OutcomeUnknown> { sut.sendRequest(PAYER, 1uL, "", null, emptyList()) }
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
    fun `cancelling a request before its record is known cancels nothing`() = runTest {
        orders.save(listOf(PaykitSentRequest("id", PAYER, 1uL, "", 0L, requestHash = HASH.toHex())))
        whenever(wallet.payeeActivity()).thenReturn(emptyList())

        assertFailsWith<PaykitRequestsError.UnknownRequest> { sut.cancelSentRequest("id") }

        verify(wallet, never()).cancelSentRequest(any(), anyOrNull())
        assertEquals(PaykitSentRequest.Status.SENDING, orders.load().single().status)
    }

    @Test
    fun `cancelling a request finds its record first, then cancels it at the payer`() = runTest {
        orders.save(listOf(PaykitSentRequest("id", PAYER, 1uL, "", 0L, requestHash = HASH.toHex())))
        whenever(wallet.payeeActivity()).thenReturn(listOf(payee(PayeeStatus.REQUESTED)))

        sut.cancelSentRequest("id")

        verify(wallet).cancelSentRequest(argThat { contentEquals(RECORD) }, isNull())
        assertEquals(PaykitSentRequest.Status.CANCELLED, orders.load().single().status)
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
        val payer = FakeContactPayWallet()
        val off = createSut(contactPay = payer)

        assertFailsWith<PaykitRequestsError.PayWithoutRequestUnavailable> {
            off.payContact(PAYER, PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL))
        }
        assertFailsWith<PaykitRequestsError.PayWithoutRequestUnavailable> { off.publicEndpoints(PAYER) }
        assertFailsWith<PaykitRequestsError.PayWithoutRequestUnavailable> {
            createSut(canPayWithoutRequest = true).publicEndpoints(PAYER)
        }
        assertTrue(payer.payments.isEmpty())
    }

    @Test
    fun `paying a contact pays its private list with the plan staged and handles the outcome`() = runTest {
        val outcome = PaymentOutcome.Paid("attempt", "message")
        var staged: PaykitPaymentPlan? = null
        val payer = FakeContactPayWallet(PaymentResult(PaymentDecision.Outcome(outcome), emptyList())) {
            staged = stage.current
        }
        whenever(wallet.payments()).thenReturn(emptyList())
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 1_500uL)

        val result = createSut(payer, canPayWithoutRequest = true).payContact(PAYER, plan)

        assertEquals(PaykitPayResult.Outcome(outcome), result)
        assertEquals(plan, staged)
        assertNull(stage.current)
        val (payee, amount, options) = payer.payments.single()
        assertTrue(payee.contentEquals(PAYER_BYTES))
        assertEquals(PaykitBitcoin.amount(1_500uL), amount)
        assertNull(options.endpoint)
        assertNull(options.listApp)
        assertFalse(options.publicEndpointsConfirmed)
        assertFalse(options.unconfirmedIdentityConfirmed)
        verify(wallet).acknowledgePaymentOutcome(outcome)
    }

    @Test
    fun `paying a contact's picked public endpoint confirms public endpoints for that app`() = runTest {
        val error = WalletException.Permanent(failure("cancelled"))
        val payer = FakeContactPayWallet(PaymentResult(PaymentDecision.Error(error), emptyList()))
        val endpoint = PaykitPublicEndpoint(ByteArray(4) { 2 }, PaykitBitcoin.LIGHTNING_LNURL, "lnurl1")

        createSut(payer, canPayWithoutRequest = true).payContact(
            PAYER,
            PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL),
            publicEndpoint = endpoint,
        )

        val options = payer.payments.single().third
        assertEquals(PaykitBitcoin.LIGHTNING_LNURL, options.endpoint)
        assertTrue(checkNotNull(options.listApp).contentEquals(endpoint.appId))
        assertTrue(options.publicEndpointsConfirmed)
    }

    @Test
    fun `a contact waiting for its list is refused with the code that offers public endpoints`() = runTest {
        val error = WalletException.RetryLater(failure("waiting_for_list"))
        val payer = FakeContactPayWallet(PaymentResult(PaymentDecision.Error(error), emptyList()))

        val result = createSut(payer, canPayWithoutRequest = true)
            .payContact(PAYER, PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL))

        assertEquals(PaykitPayResult.Refused("waiting_for_list"), result)
    }

    @Test
    fun `a contact's public endpoints are read without confirming an unconfirmed identity`() = runTest {
        val endpoint = PaykitPublicEndpoint(ByteArray(4), PaykitBitcoin.LIGHTNING_BOLT11, "lnbc")
        val payer = FakeContactPayWallet(endpoints = listOf(endpoint))

        val endpoints = createSut(payer, canPayWithoutRequest = true).publicEndpoints(PAYER)

        assertEquals(listOf(endpoint), endpoints)
        assertEquals(listOf(false), payer.endpointReads)
    }

    @Test
    fun `paying an invalid contact key fails before Paykit is called`() = runTest {
        val payer = FakeContactPayWallet()

        assertFailsWith<PaykitRequestsError.InvalidPublicKey> {
            createSut(payer, canPayWithoutRequest = true)
                .payContact("not a key", PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL))
        }
        assertTrue(payer.payments.isEmpty())
    }

    private class FakeContactPayWallet(
        private val result: PaymentResult? = null,
        private val endpoints: List<PaykitPublicEndpoint> = emptyList(),
        private val onPay: () -> Unit = {},
    ) : PaykitContactPayWallet {
        val payments = mutableListOf<Triple<ByteArray, Amount, PaymentOptions>>()
        val endpointReads = mutableListOf<Boolean>()

        override suspend fun payWithoutRequest(payee: ByteArray, amount: Amount, options: PaymentOptions) = run {
            payments += Triple(payee, amount, options)
            onPay()
            checkNotNull(result)
        }

        override suspend fun payeePublicEndpoints(payee: ByteArray, unconfirmedIdentityConfirmed: Boolean) = run {
            endpointReads += unconfirmedIdentityConfirmed
            endpoints
        }
    }

    private fun payee(status: PayeeStatus) = PayeeRequest(
        record = RECORD,
        payer = PAYER_BYTES,
        requestHash = HASH,
        amount = PaykitBitcoin.amount(1uL),
        label = null,
        attemptId = null,
        status = status,
        divergent = false,
        recurring = false,
        periods = emptyList(),
    )

    private fun recurringRequest(period: BillingPeriod, isSubscribed: Boolean) = PaykitIncomingRequest(
        id = RequestId(PAYER_BYTES, HASH),
        payee = PAYER,
        amount = PaykitBitcoin.amount(5uL),
        note = "",
        expiresAtMs = null,
        status = PaykitIncomingRequest.Status.PAYABLE,
        manualOnly = false,
        recurrence = SubscriptionFrequency.MONTHLY.recurrence(0L),
        period = period,
        isSubscribed = isSubscribed,
    )
}
