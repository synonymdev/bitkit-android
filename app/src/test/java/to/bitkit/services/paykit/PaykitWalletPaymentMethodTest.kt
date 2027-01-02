package to.bitkit.services.paykit

import com.synonym.paykit.Amount
import com.synonym.paykit.EndpointCandidate
import com.synonym.paykit.EndpointSource
import com.synonym.paykit.MethodException
import com.synonym.paykit.MethodOutcome
import com.synonym.paykit.MethodPayment
import com.synonym.paykit.MethodProof
import com.synonym.paykit.MethodTransfer
import com.synonym.paykit.PaidFor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.ListSerializer
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.lightningdevkit.ldknode.OutPoint
import org.mockito.Mockito.mockConstruction
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doCallRealMethod
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.spy
import org.mockito.kotlin.whenever
import to.bitkit.async.appScope
import to.bitkit.async.newSingleThreadDispatcher
import to.bitkit.env.Env
import to.bitkit.ext.toHex
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.repositories.LightningRail
import to.bitkit.repositories.OnchainSendInput
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource

@OptIn(ExperimentalCoroutinesApi::class)
class PaykitWalletPaymentMethodTest {
    companion object {
        private const val INVOICE = "lnbcrt1invoice"
        private const val PREIMAGE = "bb00000000000000000000000000000000000000000000000000000000000000"
        private const val HASH = "f51106ed77959130134753da4829298b466eadb9537bceb900a314b9aaae702b"
        private const val LATER_PREIMAGE = "dd00000000000000000000000000000000000000000000000000000000000000"
        private const val LATER_HASH = "5364504627bab2081fa57c2a523aa9ac8cf92c05522b904c4a85d523e1c04662"
        private const val OTHER_HASH = "aa00000000000000000000000000000000000000000000000000000000000000"
        private const val TXID = "cc00000000000000000000000000000000000000000000000000000000000000"
        private const val ADDRESS = "bcrt1qw508d6qejxtdg4y5r3zarvary0c5xw7kygt080"
        private const val SCRIPT = "0014751e76e8199196d454941c45d1b3a323f1433bd6"
        private const val OTHER_ADDRESS = "bcrt1qzyg3zyg3zyg3zyg3zyg3zyg3zyg3zyg3lgth6c"
        private val OTHER_SCRIPT = "0014" + "11".repeat(20)
        private const val TAPROOT_ADDRESS = "bcrt1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqc8gma6"
        private const val USDT_ADDRESS = "0x00000000000000000000000000000000000000aa"
        private const val USDT_OWN = "0x00000000000000000000000000000000000000bb"
        private val USDT_HASH = "0x" + "dd".repeat(32)

        // The identities of Paykit's USDT proof fixtures.
        private const val PAYER_ID = "6frao8w9ss5cn544qd64hynikrbr97ae1s5941c7ma5e1epifhgy"
        private const val PAYEE_ID = "7p4fn44qoshcwgfndz5grt7fyyz1eycqyduxdqe8o58of1byzodo"
        private val PAYER = requireNotNull(PubkyPublicKeyFormat.toBytes(PAYER_ID))
        private val PAYEE = requireNotNull(PubkyPublicKeyFormat.toBytes(PAYEE_ID))
    }

    @get:Rule
    val folder = TemporaryFolder()

    private val rails = FakeRails()
    private val scope = appScope(Dispatchers.Unconfined, "PaykitWalletPaymentMethodTest")
    private lateinit var file: File
    private lateinit var journal: PaykitMethodJournal
    private lateinit var sut: PaykitWalletPaymentMethod

    private val onchain get() = PaykitBitcoin.onchainIdentifiers(Env.network).first()

    @Before
    fun setUp() {
        file = File(folder.root, "method-journal.json")
        journal = journal()
        sut = method()
    }

    private fun journal() = PaykitMethodJournal(
        PaykitJsonFile(file, ListSerializer(PaykitMethodAttempt.serializer())) { emptyList() },
    )

    private fun method(
        usdt: PaykitUsdtRail? = null,
        scope: CoroutineScope = this.scope,
        clock: Clock = Clock.System,
        onUsdtReceived: (String?, MethodProof, PaykitUsdtReceived) -> Unit = { _, _, _ -> },
        onVerified: (String, List<String>, PaykitUsdtReceived?) -> Unit = { _, _, _ -> },
        usdtRecordedBefore: () -> Set<String> = { emptySet() },
        isWalletOpen: () -> Boolean = { true },
        lightningWait: Duration = 50.milliseconds,
        lightningPoll: Duration = 10.milliseconds,
        timeSource: TimeSource = TimeSource.Monotonic,
        isUsdtEnabled: () -> Boolean = { true },
    ) = PaykitWalletPaymentMethod(
        rails = rails,
        usdt = usdt,
        journal = journal,
        scope = scope,
        clock = clock,
        lightningWait = lightningWait,
        lightningPoll = lightningPoll,
        timeSource = timeSource,
        isUsdtEnabled = { isUsdtEnabled() },
        onUsdtReceived = onUsdtReceived,
        onVerified = onVerified,
        usdtRecordedBefore = usdtRecordedBefore,
        isWalletOpen = isWalletOpen,
    )

    private fun payment(
        endpoint: String,
        payload: String,
        sats: ULong = 1_000uL,
        attemptId: String = "attempt",
        reference: String? = null,
    ) = methodPayment(endpoint, payload, PaykitBitcoin.amount(sats), attemptId, reference)

    private fun methodPayment(
        endpoint: String,
        payload: String,
        amount: Amount,
        attemptId: String,
        reference: String? = null,
    ) = MethodPayment(PAYER, PAYEE, endpoint, payload, amount, attemptId, reference, userStarted = true).also {
        rails.reviewed = destination(it)
    }

    private fun destination(payment: MethodPayment) =
        PaykitDestination("app", payment.endpoint, payment.payload, "hash", payment.amount)

    private fun methodProof(
        endpoint: String,
        payload: String?,
        amount: Amount,
        attemptId: String,
        proofJson: ByteArray,
        paidFor: PaidFor = PaidFor.REQUEST,
    ) = MethodProof(PAYER, PAYEE, endpoint, payload, amount, paidFor, attemptId, proofJson)

    private fun candidate(id: UInt, identifier: String) =
        endpoint(id, identifier, if (identifier == onchain) ADDRESS else "payload")

    private fun endpoint(id: UInt, identifier: String, payload: String) =
        EndpointCandidate(id, identifier, payload, EndpointSource.PRIVATE_PAYMENT_LIST, PaidFor.UNREQUESTED)

    private fun onchainProof(
        payload: String?,
        sats: ULong = 1_000uL,
        proof: PaykitBitcoin.Proof = PaykitBitcoin.Proof.Onchain(SCRIPT),
    ) = methodProof(onchain, payload, PaykitBitcoin.amount(sats), "a", proof.json)

    @Test
    fun `selection ranks lightning first then on-chain in the wallet's order`() {
        rails.spendable = PaykitSpendable(lightning = 10_000uL, onchain = 10_000uL)
        val candidates = listOf(
            candidate(0u, onchain),
            candidate(1u, PaykitBitcoin.LIGHTNING_LNURL),
            candidate(2u, PaykitBitcoin.LIGHTNING_BOLT11),
        )

        val selected = sut.selectEndpoints(candidates, PaykitBitcoin.amount(1_000uL))

        assertEquals(listOf(2u, 1u, 0u), selected.payable)
        assertTrue(selected.undecided.isEmpty())
    }

    @Test
    fun `selection skips an on-chain endpoint whose payload isn't its address and falls back to a valid one`() {
        rails.spendable = PaykitSpendable(lightning = 0uL, onchain = 10_000uL)
        rails.plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.ONCHAIN, amountSats = 1_000uL, satsPerVbyte = 7u)
        val (segwit, taproot) = PaykitBitcoin.onchainIdentifiers(Env.network)
        val candidates = listOf(
            endpoint(0u, segwit, "not-an-address"),
            endpoint(1u, segwit, ADDRESS.dropLast(1)),
            endpoint(2u, segwit, TAPROOT_ADDRESS),
            endpoint(3u, taproot, TAPROOT_ADDRESS),
        )

        val selected = sut.selectEndpoints(candidates, PaykitBitcoin.amount(1_000uL))

        assertEquals(listOf(3u), selected.payable)
        assertTrue(selected.undecided.isEmpty())
    }

    @Test
    fun `an on-chain payment to no address is not sent`() = runTest {
        rails.plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.ONCHAIN, amountSats = 1_000uL, satsPerVbyte = 7u)

        assertEquals(MethodOutcome.Failed, sut.pay(payment(onchain, "not-an-address")))
        assertEquals(0, rails.onchainSends)
    }

    @Test
    fun `selection offers only the rail the plan chose and the balance covers`() {
        rails.spendable = PaykitSpendable(lightning = 999uL, onchain = 10_000uL)
        rails.plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 1_000uL)
        val candidates = listOf(candidate(0u, PaykitBitcoin.LIGHTNING_BOLT11), candidate(1u, onchain))

        val selected = sut.selectEndpoints(candidates, PaykitBitcoin.amount(1_000uL))

        assertTrue(selected.payable.isEmpty())
        assertEquals(listOf(0u), selected.undecided.map { it.id })
    }

    @Test
    fun `an endpoint this payment never goes to is no failure, so that Paykit can judge the others`() {
        rails.spendable = PaykitSpendable(lightning = 10_000uL, onchain = 10_000uL)
        val savings = PaykitPaymentPlan(PaykitMethodAttempt.Rail.ONCHAIN, amountSats = 1_000uL, satsPerVbyte = 7u)
        val sats = PaykitBitcoin.amount(1_000uL)
        val invoice = candidate(0u, PaykitBitcoin.LIGHTNING_BOLT11)
        val usdt = endpoint(0u, PaykitUsdtProfile.IDENTIFIER, USDT_ADDRESS)
        val address = candidate(0u, onchain)
        fun left(plan: PaykitPaymentPlan, endpoint: EndpointCandidate, amount: Amount, rail: PaykitUsdtRail? = null) =
            method(rail).run {
                rails.plan = plan
                selectEndpoints(listOf(endpoint), amount)
            }

        val lightning = spendingPlan(sats = 1_000uL, onchainFeeCapSats = null)
        val usdtPlan = usdtPlan(feeCap = 100uL)
        val units = PaykitUsdtProfile.amount(1_000_000uL)
        rails.invoiceRefusals["expired"] = PaykitPaymentFailure.INVOICE_EXPIRED
        val cases = mapOf(
            "unsupported" to left(lightning, candidate(0u, "btc-lightning-bolt12"), sats),
            "bitcoin for usdt" to left(usdtPlan, invoice, units, FakeUsdt()),
            "usdt for bitcoin" to left(lightning, usdt, sats, FakeUsdt()),
            "fraction of a millisat" to left(lightning, invoice, Amount(PaykitBitcoin.ASSET, "0.000000000001")),
            "usdt is off" to left(usdtPlan, usdt, units),
            "no usdt address" to left(usdtPlan, usdt.copy(payload = "no address"), units, FakeUsdt()),
            "no address" to left(savings, address.copy(payload = "no address"), sats),
            "expired invoice" to left(lightning, invoice.copy(payload = "expired"), sats),
            "savings chosen" to left(savings, invoice, sats),
            "lightning chosen" to left(lightning, address, sats),
            "bitcoin chosen" to left(lightning, usdt, Amount("usd", "1"), FakeUsdt()),
            "usdt chosen" to left(usdtPlan, invoice, Amount("usd", "1"), FakeUsdt()),
            "signed for another" to left(signedPlan(signedTransaction(OTHER_SCRIPT to 1_000uL)), address, sats),
        )

        cases.forEach { (case, selected) ->
            assertTrue(selected.payable.isEmpty(), case)
            assertTrue(selected.undecided.isEmpty(), case)
        }
    }

    @Test
    fun `what this wallet can't pay at the moment is a failure, so that the payee isn't asked for another way`() {
        val sats = PaykitBitcoin.amount(1_000uL)
        val savings = PaykitPaymentPlan(PaykitMethodAttempt.Rail.ONCHAIN, amountSats = 1_000uL, satsPerVbyte = 7u)
        val invoice = candidate(0u, PaykitBitcoin.LIGHTNING_BOLT11)
        val usdt = endpoint(0u, PaykitUsdtProfile.IDENTIFIER, USDT_ADDRESS)
        val spending = spendingPlan(sats = 1_000uL, onchainFeeCapSats = 300uL)
        fun failed(plan: PaykitPaymentPlan?, endpoint: EndpointCandidate, amount: Amount, usdtUnits: ULong? = null) =
            method(FakeUsdt(spendable = usdtUnits)).run {
                rails.plan = plan
                selectEndpoints(listOf(endpoint), amount)
            }

        rails.spendable = PaykitSpendable(lightning = 999uL, onchain = 999uL, spendingOnchain = 1_299uL)
        val units = PaykitUsdtProfile.amount(1_000_000uL)
        val cases = mapOf(
            "lightning too low" to failed(spending, invoice, sats),
            "savings too low" to failed(savings, candidate(0u, onchain), sats),
            "spending too low for the fee" to failed(spending, candidate(0u, onchain), sats),
            "usdt too low" to failed(usdtPlan(feeCap = 100uL), usdt, units, usdtUnits = 1_000_099uL),
            "usdt not known" to failed(usdtPlan(feeCap = 100uL), usdt, units),
            "no plan" to failed(null, invoice, sats),
            "a plan for another amount" to failed(savings.copy(amountSats = 999uL), candidate(0u, onchain), sats),
        )

        cases.forEach { (case, selected) ->
            assertTrue(selected.payable.isEmpty(), case)
            assertEquals(listOf(0u), selected.undecided.map { it.id }, case)
        }
    }

    @Test
    fun `a request in dollars is paid the way and the amount its review showed`() = runTest {
        rails.spendable = PaykitSpendable(lightning = 1_000uL, onchain = 0uL)
        rails.plan = spendingPlan(sats = 1_000uL, onchainFeeCapSats = null)
        rails.lightning = PaykitRailPayment(PaykitRailPayment.Status.SUCCEEDED, PREIMAGE, 5L)
        val usdt = endpoint(1u, PaykitUsdtProfile.IDENTIFIER, USDT_ADDRESS)
        val candidates = listOf(endpoint(0u, PaykitBitcoin.LIGHTNING_BOLT11, INVOICE), usdt)
        val sut = method(FakeUsdt(spendable = 1_000_100uL))

        assertEquals(listOf(0u), sut.selectEndpoints(candidates, Amount("usd", "1.00")).payable)
        // Paykit prices the endpoint then, and any other amount than the reviewed one isn't paid.
        assertFailsWith<MethodException.NotSubmitted> {
            sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE, sats = 1_001uL, attemptId = "other"))
        }
        assertIs<MethodOutcome.Paid>(sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)))

        rails.spendable = PaykitSpendable(lightning = 999uL, onchain = 0uL)
        assertEquals(listOf(0u), sut.selectEndpoints(candidates, Amount("usd", "1.00")).undecided.map { it.id })

        rails.plan = usdtPlan(feeCap = 100uL)
        assertEquals(listOf(1u), sut.selectEndpoints(candidates, Amount("usd", "1.00")).payable)
    }

    @Test
    fun `a payment without the user's choice, or for another amount, is neither selected nor sent`() = runTest {
        rails.spendable = PaykitSpendable(lightning = 10_000uL, onchain = 10_000uL)
        rails.lightning = PaykitRailPayment(PaykitRailPayment.Status.SUCCEEDED, PREIMAGE, 5L)
        val candidates = listOf(candidate(0u, PaykitBitcoin.LIGHTNING_BOLT11), candidate(1u, onchain))
        val usdt = FakeUsdt()
        val plans = listOf(null, spendingPlan(sats = 999uL, onchainFeeCapSats = 300uL))

        plans.forEachIndexed { index, plan ->
            rails.plan = plan

            assertTrue(sut.selectEndpoints(candidates, PaykitBitcoin.amount(1_000uL)).payable.isEmpty())
            assertEquals(
                listOf(0u, 1u),
                sut.selectEndpoints(candidates, PaykitBitcoin.amount(1_000uL)).undecided.map { it.id },
            )
            listOf(
                payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE, attemptId = "lightning$index"),
                payment(PaykitBitcoin.LIGHTNING_LNURL, "lnurl1pay", attemptId = "lnurl$index"),
                payment(onchain, ADDRESS, attemptId = "onchain$index"),
                usdtPayment("usdt$index"),
            ).forEach {
                assertFailsWith<MethodException.NotSubmitted>(it.attemptId) { method(usdt).pay(it) }
                assertNull(sut.payment(it.attemptId), it.attemptId)
            }
        }
        assertNull(rails.lnurlAsked)
        assertEquals(0, rails.lightningSends)
        assertEquals(0, rails.onchainSends)
        assertTrue(usdt.sent.isEmpty())
        assertTrue(rails.begun.isEmpty(), "None of them is the payment the user approved")
    }

    @Test
    fun `only the payment that was reviewed goes out, or one under the allowance that one is due under`() = runTest {
        val byHand = payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)
        val automatic = byHand.copy(userStarted = false, allowanceRecordKey = byteArrayOf(0x01))
        val spending = checkNotNull(rails.plan)
        val reviewed = spending.copy(destination = destination(byHand))
        val underAllowance = spending.copy(request = PaykitReviewedRequest("key", null, allowance = "01"))
        val lunch = reviewed.copy(request = PaykitReviewedRequest("key", null, paymentReference = "Lunch"))
        val others = listOf(
            reviewed to byHand.copy(payload = "another invoice"),
            reviewed to byHand.copy(endpoint = PaykitBitcoin.LIGHTNING_LNURL),
            reviewed to byHand.copy(payee = PAYER),
            reviewed to automatic,
            reviewed to byHand.copy(userStarted = false),
            reviewed.copy(destination = null) to byHand,
            underAllowance to byHand,
            underAllowance to automatic.copy(payee = PAYER),
            underAllowance to automatic.copy(allowanceRecordKey = byteArrayOf(0x02)),
            reviewed to byHand.copy(paymentReference = "Lunch"),
            reviewed.copy(request = PaykitReviewedRequest("key", null)) to byHand.copy(paymentReference = "Lunch"),
            lunch to byHand.copy(paymentReference = "Dinner"),
            lunch to byHand,
        )
        rails.reviewed = null

        for ((plan, payment) in others) {
            rails.plan = plan
            assertFailsWith<MethodException.NotSubmitted>("$payment") { sut.pay(payment) }
        }
        assertEquals(emptyList(), journal.attempts())
        assertEquals(0, rails.lightningSends)

        for ((plan, payment) in listOf(reviewed to byHand, underAllowance to automatic)) {
            rails.plan = plan
            rails.hash = "${if (payment.userStarted) 11 else 22}".repeat(32)
            sut.pay(payment.copy(attemptId = "${payment.userStarted}"))
        }
        assertEquals(2, rails.lightningSends)
    }

    @Test
    fun `after a restart an attempt keeps the choice it began with and a fresh one is refused`() = runTest {
        rails.onchainTxidBeforeError = false
        rails.onchainError = PaykitRailInDoubt()
        assertEquals(MethodOutcome.Pending, sut.pay(payment(onchain, ADDRESS)))

        rails.plan = null
        journal = journal()
        val restarted = method()

        val kept = checkNotNull(journal.attempt("attempt"))
        assertEquals(true to 300uL, kept.viaSpending to kept.spendingFeeCapSats)
        assertEquals(MethodOutcome.Pending, restarted.pay(payment(onchain, ADDRESS)))
        assertFailsWith<MethodException.NotSubmitted> {
            restarted.pay(payment(onchain, ADDRESS, attemptId = "fresh"))
        }
        assertEquals(1, rails.onchainSends)
    }

    @Test
    fun `a lightning payment is held to the routing fee its plan allows, kept in its attempt`() = runTest {
        sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE, attemptId = "manual"))
        rails.plan = PaykitPaymentPlan(
            rail = PaykitMethodAttempt.Rail.LIGHTNING,
            amountSats = 1_000uL,
            lightningFeeCapMsats = 10_000uL,
        )
        rails.hash = "11".repeat(32)
        sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE, attemptId = "automatic"))

        assertEquals(listOf(null, 10_000uL), rails.lightningFeeCaps)
        assertEquals(10_000uL, journal().attempt("automatic")?.lightningFeeCapMsats)
    }

    @Test
    fun `an invoice that can't be paid is left out, so that the next endpoint is taken`() {
        rails.spendable = PaykitSpendable(lightning = 10_000uL, onchain = 10_000uL)
        rails.invoiceRefusals["expired"] = PaykitPaymentFailure.INVOICE_EXPIRED
        val expired = endpoint(1u, PaykitBitcoin.LIGHTNING_BOLT11, "expired")
        val candidates = listOf(expired, candidate(2u, onchain))

        val selected = sut.selectEndpoints(candidates, PaykitBitcoin.amount(1_000uL))
        rails.preview = PaykitPreview()
        val preview = sut.selectEndpoints(candidates, PaykitBitcoin.amount(1_000uL))

        // Not a failure either, which would keep Paykit from asking the payee for newer endpoints.
        assertEquals(listOf(2u), selected.payable)
        assertTrue(selected.undecided.isEmpty())
        assertEquals(listOf(2u), preview.payable)
        assertFailsWith<MethodException.NotSubmitted> {
            sut.transfer(PaykitBitcoin.LIGHTNING_BOLT11, "expired", PaykitBitcoin.amount(1_000uL))
        }
    }

    @Test
    fun `an invoice another payment paid, as a contact can still list it, is left out of the review only`() {
        val paid = listOf("other" to "this", null to "this", "other" to null, null to null)
        for ((paidFor, paysFor) in paid) {
            keepAttempt(paidFor, PaykitMethodAttempt.State.PAID)

            assertEquals(listOf(2u), reviewed(paysFor), "$paidFor, $paysFor")
            assertTrue(reviewed(paysFor, listOf(listedInvoice)).isEmpty(), "$paidFor, $paysFor")
        }
        // Once the user approved it, the payment says that it is paid already.
        rails.preview = null
        assertEquals(listOf(1u, 2u), sut.selectEndpoints(listed, PaykitBitcoin.amount(1_000uL)).payable)
    }

    @Test
    fun `an invoice that another payment may still pay is left out of the review of a payment for no request`() {
        for (paidFor in listOf("other", null)) {
            keepAttempt(paidFor, PaykitMethodAttempt.State.SUBMITTING)
            assertEquals(listOf(2u), reviewed(paysFor = null), "$paidFor")
            assertTrue(reviewed(paysFor = null, listOf(listedInvoice)).isEmpty(), "$paidFor")

            keepAttempt(paidFor, PaykitMethodAttempt.State.SUBMITTING, paymentHash = OTHER_HASH)
            assertEquals(listOf(1u, 2u), reviewed(paysFor = null), "$paidFor")

            keepAttempt(paidFor, PaykitMethodAttempt.State.FAILED)
            assertEquals(listOf(1u, 2u), reviewed(paysFor = null), "$paidFor")
        }
    }

    @Test
    fun `the review offers an invoice whose payment stopped before it left, but not while that still runs`() {
        keepAttempt(paysFor = null, PaykitMethodAttempt.State.SUBMITTING)
        journal.update("attempt") { it.copy(awaitsLightningAdmission = true) }

        journal.running.start("attempt")
        assertEquals(listOf(2u), reviewed(paysFor = null))
        journal.running.end("attempt")

        assertEquals(listOf(1u, 2u), reviewed(paysFor = null))
        assertEquals(PaykitMethodAttempt.State.FAILED, journal.attempt("attempt")?.state)
    }

    @Test
    fun `the review offers an invoice unless another payment paid it`() {
        keepAttempt("this", PaykitMethodAttempt.State.PAID)
        assertEquals(listOf(1u, 2u), reviewed("this"))

        for (state in listOf(PaykitMethodAttempt.State.SUBMITTING, PaykitMethodAttempt.State.FAILED)) {
            keepAttempt("other", state)
            assertEquals(listOf(1u, 2u), reviewed("this"), "$state")
        }

        keepAttempt("other", PaykitMethodAttempt.State.PAID, paymentHash = OTHER_HASH)
        assertEquals(listOf(1u, 2u), reviewed("this"))

        // Its payment then fails, and says why.
        file.writeText("damaged")
        assertEquals(listOf(1u, 2u), reviewed("this"))
    }

    private val listedInvoice = endpoint(1u, PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)
    private val listed get() = listOf(listedInvoice, candidate(2u, onchain))

    private fun reviewed(paysFor: String?, candidates: List<EndpointCandidate> = listed): List<UInt> {
        rails.spendable = PaykitSpendable(lightning = 10_000uL, onchain = 10_000uL)
        rails.preview = PaykitPreview(paysFor = paysFor)
        return sut.selectEndpoints(candidates, PaykitBitcoin.amount(1_000uL)).payable
    }

    private fun keepAttempt(paysFor: String?, state: PaykitMethodAttempt.State, paymentHash: String = HASH) {
        file.delete()
        journal = journal()
        sut = method()
        journal.begin(invoiceAttempt(paysFor, state, paymentHash))
    }

    private fun invoiceAttempt(paysFor: String?, state: PaykitMethodAttempt.State, paymentHash: String = HASH) =
        PaykitMethodAttempt(
            attemptId = "attempt",
            endpoint = PaykitBitcoin.LIGHTNING_BOLT11,
            payload = INVOICE,
            amountValue = "0.00001",
            rail = PaykitMethodAttempt.Rail.LIGHTNING,
            createdAtMs = 0L,
            state = state,
            paysFor = paysFor,
            paymentHash = paymentHash.uppercase(),
        )

    @Test
    fun `the review of a request learns of a payment of its invoice made as an ordinary code`() = runTest {
        for ((source, paidFor) in ownInvoices) {
            assertEquals(mapOf(INVOICE to null), sentInReview(source, paidFor), "$source")

            rails.onEarlierSend = { PaykitRailPayment.Status.PENDING }
            val pending = mapOf(INVOICE to PaykitPaymentFailure.INVOICE_PENDING)
            assertEquals(pending, sentInReview(source, paidFor), "$source")

            // Also once the invoice can't be paid itself.
            rails.invoiceRefusals[INVOICE] = PaykitPaymentFailure.INVOICE_EXPIRED
            rails.onEarlierSend = { PaykitRailPayment.Status.SUCCEEDED }
            val paid = mapOf(INVOICE to PaykitPaymentFailure.ALREADY_PAID)
            assertEquals(paid, sentInReview(source, paidFor), "$source")

            rails.invoiceRefusals.clear()
            rails.onEarlierSend = { null }
        }
    }

    @Test
    fun `the review looks for no payment of an invoice that isn't this request's or period's alone`() = runTest {
        rails.onEarlierSend = { PaykitRailPayment.Status.SUCCEEDED }

        for (source in listOf(EndpointSource.PRIVATE_PAYMENT_LIST, EndpointSource.PUBLIC)) {
            for (paidFor in PaidFor.entries) {
                val paysFor = "request".takeIf { paidFor != PaidFor.UNREQUESTED }
                assertTrue(sentInReview(source, paidFor, paysFor).isEmpty(), "$source, $paidFor")
            }
        }
        // A subscription's own invoice is for all its periods, and can have paid another.
        assertTrue(sentInReview(EndpointSource.REQUEST, PaidFor.BILLING_PERIOD).isEmpty())
    }

    @Test
    fun `the review of a request stays open to any way where a payment of its invoice is another's or unknown`() =
        runTest {
            val payable = mapOf(INVOICE to null)
            rails.onEarlierSend = { PaykitRailPayment.Status.SUCCEEDED }
            for (paidFor in listOf("other", "request")) {
                for (state in listOf(PaykitMethodAttempt.State.PAID, PaykitMethodAttempt.State.SUBMITTING)) {
                    keepAttempt(paidFor, state)
                    assertEquals(payable, sentInReview(), "$paidFor, $state")
                }
            }
            file.writeText("damaged")
            assertEquals(payable, sentInReview())

            file.delete()
            journal = journal()
            sut = method()
            rails.hash = null
            assertEquals(payable, sentInReview())
            rails.hash = HASH
            rails.onEarlierSend = { error("offline") }
            assertEquals(payable, sentInReview())
        }

    private val ownInvoices = listOf(
        EndpointSource.REQUEST to PaidFor.REQUEST,
        EndpointSource.PERIOD_DETAILS to PaidFor.BILLING_PERIOD,
    )

    /** What a review finds out of each invoice it looks for, with [INVOICE] and an address listed by [source]. */
    private suspend fun sentInReview(
        source: EndpointSource = EndpointSource.REQUEST,
        paidFor: PaidFor = PaidFor.REQUEST,
        paysFor: String? = "request",
    ): Map<String, PaykitPaymentFailure?> {
        val preview = PaykitPreview(paysFor = paysFor)
        rails.preview = preview
        val candidates = listed.map { it.copy(source = source, paidFor = paidFor) }
        sut.selectEndpoints(candidates, PaykitBitcoin.amount(1_000uL))
        return preview.requestInvoices.mapValues { it.value.await() }
    }

    @Test
    fun `a request whose invoice was sent as an ordinary code is paid no other way`() = runTest {
        rails.onEarlierSend = { PaykitRailPayment.Status.PENDING }
        assertPaidOtherwise(PaykitPaymentFailure.INVOICE_PENDING, "open")

        rails.onEarlierSend = { PaykitRailPayment.Status.SUCCEEDED }
        assertPaidOtherwise(PaykitPaymentFailure.ALREADY_PAID, "paid")
    }

    @Test
    fun `a request whose invoice was sent to a contact is paid no other way, also when no rail can tell`() = runTest {
        rails.onEarlierSend = { error("offline") }

        val open = invoiceAttempt(paysFor = null, PaykitMethodAttempt.State.SUBMITTING)
        assertPaidOtherwise(PaykitPaymentFailure.INVOICE_PENDING, "open", open)
        val paid = invoiceAttempt(paysFor = null, PaykitMethodAttempt.State.PAID)
        assertPaidOtherwise(PaykitPaymentFailure.ALREADY_PAID, "paid", paid)
    }

    @Test
    fun `a request is paid another way after a payment of its invoice that failed or is unknown`() = runTest {
        assertPaidOtherwise(null, "none")
        assertPaidOtherwise(null, "failed", invoiceAttempt(paysFor = null, PaykitMethodAttempt.State.FAILED))

        rails.onEarlierSend = { error("offline") }
        assertPaidOtherwise(null, "unknown")
    }

    @Test
    fun `a request is paid another way though its invoice paid another request`() = runTest {
        val open = invoiceAttempt("other", PaykitMethodAttempt.State.SUBMITTING)
        rails.onEarlierSend = { PaykitRailPayment.Status.PENDING }
        assertPaidOtherwise(null, "open", open)

        rails.onEarlierSend = { PaykitRailPayment.Status.SUCCEEDED }
        assertPaidOtherwise(null, "paid", invoiceAttempt("other", PaykitMethodAttempt.State.PAID))
        // Its end is known to the rail first.
        assertPaidOtherwise(null, "paid, not looked up yet", open)
    }

    @Test
    fun `a contact is paid without a request whatever became of an invoice`() = runTest {
        rails.onEarlierSend = { PaykitRailPayment.Status.SUCCEEDED }

        for ((plan, payment) in otherWays()) {
            val usdt = freshStart()
            rails.plan = plan
            rails.reviewed = destination(payment)
            method(usdt).pay(payment)

            assertEquals(1, sends(usdt), payment.attemptId)
        }
    }

    @Test
    fun `a payment begun before its request's invoice was sent elsewhere is answered as it stands`() = runTest {
        // None of them is known to have gone out.
        rails.onchainError = IllegalStateException("offline")
        rails.onchainTxidBeforeError = false
        rails.signedError = IllegalStateException("offline")
        for ((plan, payment) in otherWays()) {
            val usdt = freshStart()
            rails.plan = forRequest(plan, payment)
            rails.onEarlierSend = { null }
            val sut = method(usdt)
            assertEquals(MethodOutcome.Pending, sut.pay(payment), payment.attemptId)

            rails.onEarlierSend = { PaykitRailPayment.Status.SUCCEEDED }

            assertEquals(MethodOutcome.Pending, sut.pay(payment), payment.attemptId)
            assertNull(journal.attempt(payment.attemptId)?.failure, payment.attemptId)
            assertEquals(1, sends(usdt), payment.attemptId)
        }
    }

    @Test
    fun `a request whose invoice was sent as an ordinary code is paid by no lnurl and no second invoice`() = runTest {
        val second = "lnbcrt1second"
        rails.hashes[second] = "second"
        val lnurl = payment(PaykitBitcoin.LIGHTNING_LNURL, "lnurl1payee", attemptId = "lnurl")
        val invoice = payment(PaykitBitcoin.LIGHTNING_BOLT11, second, attemptId = "invoice")
        val plan = spendingPlan(sats = 1_000uL, onchainFeeCapSats = null)
        // The second invoice can be one the request came with too.
        val ways = listOf(
            Triple(plan.copy(lnurlInvoice = second), lnurl, listOf(INVOICE)),
            Triple(plan, invoice, listOf(INVOICE)),
            Triple(plan, invoice, listOf(INVOICE, second)),
        )
        val told = mapOf(
            "unsent" to null,
            "unknown" to null,
            "open" to PaykitPaymentFailure.INVOICE_PENDING,
            "paid" to PaykitPaymentFailure.ALREADY_PAID,
        )
        for ((sent, failure) in told) {
            rails.onEarlierSend = { bolt11 ->
                when (sent.takeIf { bolt11 == INVOICE }) {
                    "unknown" -> error("offline")
                    "open" -> PaykitRailPayment.Status.PENDING
                    "paid" -> PaykitRailPayment.Status.SUCCEEDED
                    else -> null
                }
            }
            for ((way, payment, invoices) in ways) {
                val usdt = freshStart()
                rails.plan = forRequest(way, payment, invoices)

                method(usdt).pay(payment)

                val case = "$sent, ${payment.attemptId}, $invoices"
                assertEquals(failure, journal.attempt(payment.attemptId)?.failure, case)
                assertEquals(if (failure == null) 1 else 0, sends(usdt), case)
            }
        }
    }

    @Test
    fun `a request's only invoice is paid without another look for a payment of it`() = runTest {
        val looks = mutableListOf<String>()
        rails.onEarlierSend = { bolt11 -> PaykitRailPayment.Status.SUCCEEDED.also { looks += bolt11 } }
        val plan = spendingPlan(sats = 1_000uL, onchainFeeCapSats = null)
        val invoice = payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE, attemptId = "invoice")
        val lnurl = payment(PaykitBitcoin.LIGHTNING_LNURL, "lnurl1payee", attemptId = "lnurl")
        val automatic = payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE, attemptId = "automatic")
            .copy(userStarted = false, allowanceRecordKey = byteArrayOf(0x0A))
        val ways = listOf(
            forRequest(plan, invoice) to invoice,
            // The LNURL gives the same invoice, written another way.
            forRequest(plan.copy(lnurlInvoice = INVOICE.uppercase()), lnurl) to lnurl,
            plan.copy(request = PaykitReviewedRequest("request", null, allowance = "0a")) to automatic,
        )
        for ((way, payment) in ways) {
            val usdt = freshStart()
            rails.plan = way

            method(usdt).pay(payment)

            assertEquals(1, rails.lightningSends, payment.attemptId)
            assertTrue(looks.isEmpty(), payment.attemptId)
        }
    }

    /** Savings, Spending, a hardware wallet and USDT. */
    private fun otherWays() = listOf(
        savingsPlan() to payment(onchain, ADDRESS, attemptId = "savings"),
        spendingPlan(sats = 1_000uL, onchainFeeCapSats = 300uL) to payment(onchain, ADDRESS, attemptId = "spending"),
        signedPlan(signedTransaction(SCRIPT to 1_000uL)) to payment(onchain, ADDRESS, attemptId = "hardware"),
        usdtPlan(feeCap = 100uL) to usdtPayment("usdt"),
    )

    /** [plan] for the request "request", which came with [invoices], as its review stages it. */
    private fun forRequest(
        plan: PaykitPaymentPlan,
        payment: MethodPayment,
        invoices: List<String> = listOf(INVOICE),
    ) = plan.copy(
        request = PaykitReviewedRequest("request", expiresAtMs = null),
        destination = destination(payment).copy(requestInvoices = invoices),
    )

    /** Forgets every payment made so far, then keeps [earlier]. */
    private fun freshStart(earlier: PaykitMethodAttempt? = null): FakeUsdt {
        file.delete()
        journal = journal()
        earlier?.let { journal.begin(it) }
        rails.onchainSends = 0
        rails.lightningSends = 0
        rails.signedSends.clear()
        return FakeUsdt(spendable = 2_000_000uL)
    }

    private fun sends(usdt: FakeUsdt) =
        rails.onchainSends + rails.lightningSends + rails.signedSends.size + usdt.sent.size

    /** Pays the request in each of [otherWays], which ends unsent with [failure], or goes out when that is null. */
    private suspend fun assertPaidOtherwise(
        failure: PaykitPaymentFailure?,
        case: String,
        earlier: PaykitMethodAttempt? = null,
    ) {
        for ((plan, payment) in otherWays()) {
            val usdt = freshStart(earlier)
            rails.plan = forRequest(plan, payment)

            val outcome = method(usdt).pay(payment)

            val way = "$case, ${payment.attemptId}"
            assertEquals(failure, journal.attempt(payment.attemptId)?.failure, way)
            assertEquals(failure != null, outcome == MethodOutcome.Failed, way)
            assertEquals(if (failure == null) 1 else 0, sends(usdt), way)
        }
    }

    @Test
    fun `an invoice for a price in another currency is checked against the amount paykit gives it`() {
        rails.preview = PaykitPreview()
        rails.invoiceMsats[INVOICE] = 2_000_000uL
        val invoice = endpoint(1u, PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)

        assertEquals(listOf(1u), sut.selectEndpoints(listOf(invoice), Amount("usd", "1")).payable)

        // An accepted transfer is an object of the native library, which unit tests lack.
        mockConstruction(MethodTransfer::class.java).use {
            sut.transfer(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE, PaykitBitcoin.amount(2_000uL))
        }
        assertFailsWith<MethodException.NotSubmitted> {
            sut.transfer(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE, PaykitBitcoin.amount(2_001uL))
        }
    }

    @Test
    fun `an lnurl is asked for nothing while Paykit waits for the payment`() = runTest {
        assertEquals(MethodOutcome.Failed, sut.pay(payment(PaykitBitcoin.LIGHTNING_LNURL, "lnurl1pay")))

        assertNull(rails.lnurlAsked)
        assertEquals(0, rails.lightningSends)
    }

    @Test
    fun `a preview before the user entered an amount leaves no invoice out for the amount it takes`() {
        rails.invoiceMsats[INVOICE] = 2_000_000uL
        val invoice = endpoint(1u, PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)

        rails.preview = PaykitPreview(judgesAmount = false)
        assertEquals(listOf(1u), sut.selectEndpoints(listOf(invoice), PaykitBitcoin.amount(1uL)).payable)
        // An accepted transfer is an object of the native library, which unit tests lack.
        mockConstruction(MethodTransfer::class.java).use {
            sut.transfer(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE, PaykitBitcoin.amount(1uL))
        }

        rails.preview = PaykitPreview()
        assertTrue(sut.selectEndpoints(listOf(invoice), PaykitBitcoin.amount(1uL)).payable.isEmpty())
        assertFailsWith<MethodException.NotSubmitted> {
            sut.transfer(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE, PaykitBitcoin.amount(1uL))
        }
    }

    @Test
    fun `an attempt keeps the Allowance it is made under, and none for a payment the user makes`() = runTest {
        sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE, attemptId = "manual"))
        rails.hash = "11".repeat(32)
        rails.plan = rails.plan?.copy(request = PaykitReviewedRequest("request", null, allowance = "0a"))
        val automatic = payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE, attemptId = "automatic")
        sut.pay(automatic.copy(userStarted = false, allowanceRecordKey = byteArrayOf(0x0A)))

        assertNull(checkNotNull(journal().attempt("manual")).allowance)
        assertEquals("0a", journal().attempt("automatic")?.allowance)
    }

    @Test
    fun `an attempt that stays the same can't be saved either once the wallet closed`() {
        keepAttempt(paysFor = null, state = PaykitMethodAttempt.State.SUBMITTING)
        var isOpen = true
        val serializer = ListSerializer(PaykitMethodAttempt.serializer())
        val journal = PaykitMethodJournal(PaykitJsonFile(file, serializer, canWrite = { isOpen }) { emptyList() })
        val kept = journal.attempt("attempt")
        assertEquals(kept, journal.update("attempt") { it })

        // The payment goes out only after an attempt was saved.
        isOpen = false
        assertFailsWith<PaykitWalletClosedError> { journal.update("attempt") { it } }
    }

    @Test
    fun `a journal saved before attempts named their Allowance or who pays still loads`() {
        file.writeText(
            """
            [{"attemptId":"attempt","endpoint":"btc-lightning-bolt11","payload":"$INVOICE","amountValue":"0.00001",
            "rail":"LIGHTNING","createdAtMs":1,"state":"PAID"}]
            """.trimIndent(),
        )

        val attempt = checkNotNull(journal().attempt("attempt"))

        assertEquals(PaykitMethodAttempt.State.PAID, attempt.state)
        assertNull(attempt.allowance)
        assertNull(attempt.payer)
    }

    @Test
    fun `the user's choice for one contact pays no other one`() = runTest {
        rails.lightning = PaykitRailPayment(PaykitRailPayment.Status.SUCCEEDED, PREIMAGE, 5L)
        val payment = payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)
        val plan = checkNotNull(rails.plan)

        rails.plan = plan.copy(payee = PubkyPublicKeyFormat.fromBytes(PAYER))
        assertFailsWith<MethodException.NotSubmitted> { sut.pay(payment) }
        assertNull(sut.payment(payment.attemptId))
        assertEquals(0, rails.lightningSends)

        rails.plan = plan
        assertIs<MethodOutcome.Paid>(sut.pay(payment))
        assertEquals(1, rails.lightningSends)
    }

    @Test
    fun `transfer refuses endpoints and amounts the method doesn't pay`() {
        assertFailsWith<MethodException.NotSubmitted> { sut.transfer("other", "x", PaykitBitcoin.amount(1uL)) }
        assertFailsWith<MethodException.NotSubmitted> {
            sut.transfer(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE, Amount("usdt", "1"))
        }
    }

    @Test
    fun `a lightning payment is journaled before it is submitted and pays once`() = runTest {
        rails.onPay = { assertEquals(HASH, journal.attempt("attempt")?.paymentHash) }
        rails.lightning = PaykitRailPayment(PaykitRailPayment.Status.SUCCEEDED, PREIMAGE, 5L)

        val first = sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE))
        assertEquals(listOf("attempt"), rails.begun)
        val repeat = sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE))

        assertIs<MethodOutcome.Paid>(first)
        assertContentEquals(PaykitBitcoin.Proof.Lightning(PREIMAGE).json, first.proofJson)
        assertEquals(5uL, first.paidAtMs)
        assertIs<MethodOutcome.Paid>(repeat)
        assertEquals(1, rails.lightningSends)
        assertEquals(listOf("attempt"), rails.begun, "The plan staged at the repeat is for another payment")
    }

    @Test
    fun `a lightning payment that outlasts the wait stays pending until the rail knows how it ended`() = runTest {
        val cases = listOf(
            Triple(null, PREIMAGE, HASH),
            Triple(PaykitRailPayment(PaykitRailPayment.Status.PENDING, null, null), LATER_PREIMAGE, LATER_HASH),
        )
        for ((known, preimage, hash) in cases) {
            rails.lightning = known
            val attemptId = "known $known"
            rails.hash = hash

            val outcome = sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE, attemptId = attemptId))

            assertEquals(MethodOutcome.Pending, outcome)
            assertEquals(MethodOutcome.Pending, sut.payment(attemptId))
            assertEquals(PaykitMethodAttempt.State.SUBMITTING, journal.attempt(attemptId)?.state)
            assertEquals(setOf(attemptId), journal.open.value)

            rails.lightning = PaykitRailPayment(PaykitRailPayment.Status.SUCCEEDED, preimage, 5L)
            assertIs<MethodOutcome.Paid>(sut.payment(attemptId))
            assertTrue(journal.open.value.isEmpty())
        }
    }

    @Test
    fun `news of its end ends the wait for a lightning payment at once`() = runTest {
        val cases = listOf(
            PaykitRailPayment.Status.SUCCEEDED to MethodOutcome.Paid::class,
            PaykitRailPayment.Status.FAILED to MethodOutcome.Failed::class,
        )
        for ((status, outcome) in cases) {
            val looks = lightningLooks()
            rails.hash = if (status == PaykitRailPayment.Status.FAILED) LATER_HASH else HASH
            val began = testScheduler.currentTime
            val paying = async { payWaiting(attemptId = status.name) }
            runCurrent()
            assertEquals(listOf(began), looks)

            rails.lightning = PaykitRailPayment(status, PREIMAGE, 5L, rail = rails.lightningRail)
            rails.paymentChanges.emit(Unit)
            runCurrent()

            assertEquals(listOf(began, began), looks, "$status")
            assertEquals(outcome, paying.await()::class)
        }
    }

    @Test
    fun `news that came before the first look at a lightning payment isn't lost`() = runTest {
        val looks = lightningLooks()
        rails.onPay = { rails.paymentChanges.emit(Unit) }
        // The rail has its record only once the first look was made.
        val record = rails.onRead
        rails.onRead = {
            record()
            if (looks.size == 2) rails.lightning = succeeded()
        }

        val paying = async { payWaiting() }
        runCurrent()

        assertEquals(listOf(0L, 0L), looks)
        assertIs<MethodOutcome.Paid>(paying.await())
    }

    @Test
    fun `without news a lightning payment is looked at again after a second`() = runTest {
        val looks = lightningLooks()
        val paying = async { payWaiting() }

        advanceTimeBy(2.seconds)
        runCurrent()
        assertEquals(listOf(0L, 1_000L, 2_000L), looks)

        rails.lightning = succeeded()
        advanceTimeBy(1.seconds)
        runCurrent()
        assertIs<MethodOutcome.Paid>(paying.await())
    }

    @Test
    fun `the last pause ends with the wait for a lightning payment`() = runTest {
        val sut = method(
            scope = appScope(StandardTestDispatcher(testScheduler), "PaykitWalletPaymentMethodTest"),
            lightningWait = 10.seconds,
            lightningPoll = 3.seconds,
            timeSource = testScheduler.timeSource,
        )
        val looks = lightningLooks()

        assertEquals(MethodOutcome.Pending, sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)))

        assertEquals(listOf(0L, 3_000L, 6_000L, 9_000L), looks)
        assertEquals(10_000L, testScheduler.currentTime)
    }

    @Test
    fun `news of another payment brings only another look`() = runTest {
        val looks = lightningLooks()
        val paying = async { payWaiting() }
        runCurrent()

        rails.paymentChanges.emit(Unit)
        runCurrent()

        assertEquals(listOf(0L, 0L), looks)
        assertTrue(paying.isActive)
        // And the second starts anew.
        advanceTimeBy(999.milliseconds)
        runCurrent()
        assertEquals(2, looks.size)
        rails.lightning = succeeded()
        advanceTimeBy(1.milliseconds)
        runCurrent()
        assertIs<MethodOutcome.Paid>(paying.await())
    }

    @Test
    fun `a lightning payment cancelled between two looks stops listening for news`() = runTest {
        val app = appScope(StandardTestDispatcher(testScheduler), "PaykitWalletPaymentMethodTest")
        val sut = method(scope = app, lightningWait = 1.minutes, lightningPoll = 1.seconds)
        val looks = lightningLooks()
        val paying = async { runCatching { sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)) } }
        runCurrent()
        assertEquals(1, rails.paymentChanges.subscriptionCount.value)

        app.cancel()
        runCurrent()

        assertEquals(0, rails.paymentChanges.subscriptionCount.value)
        assertTrue(paying.await().isFailure)
        assertEquals(listOf(0L), looks)
    }

    // When each look at a payment that is still under way was made.
    private fun TestScope.lightningLooks(): List<Long> {
        val looks = mutableListOf<Long>()
        rails.lightning = PaykitRailPayment(PaykitRailPayment.Status.PENDING, null, null)
        rails.onRead = { looks += testScheduler.currentTime }
        return looks
    }

    private fun succeeded() = PaykitRailPayment(PaykitRailPayment.Status.SUCCEEDED, PREIMAGE, 5L)

    // Pays over Lightning as the app does, waiting by the test's time.
    private suspend fun TestScope.payWaiting(attemptId: String = "attempt"): MethodOutcome {
        val sut = method(
            scope = appScope(StandardTestDispatcher(testScheduler), "PaykitWalletPaymentMethodTest"),
            lightningWait = 1.minutes,
            lightningPoll = 1.seconds,
        )
        return sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE, attemptId = attemptId))
    }

    @Test
    fun `a payment Paykit stops waiting for runs to its end, and any later method tells how it ended`() = runTest {
        val submitted = CompletableDeferred<Unit>()
        rails.onPay = { submitted.await() }
        rails.lightning = PaykitRailPayment(PaykitRailPayment.Status.SUCCEEDED, PREIMAGE, 5L)
        val call = launch(start = CoroutineStart.UNDISPATCHED) {
            sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE))
        }

        call.cancelAndJoin()
        // As when the wallet opened again meanwhile.
        val reopened = method()

        assertEquals(MethodOutcome.Pending, reopened.payment("attempt"))
        assertEquals(0, rails.lightningSends)
        submitted.complete(Unit)
        assertEquals(1, rails.lightningSends)
        assertIs<MethodOutcome.Paid>(reopened.payment("attempt"))
        assertEquals(PaykitMethodAttempt.State.PAID, journal.attempt("attempt")?.state)
    }

    @Test
    fun `a lookup or a check Paykit gives up is cancelled on a thread of the app`() {
        val dispatcher = newSingleThreadDispatcher("app")
        val sut = method(scope = appScope(dispatcher, "PaykitWalletPaymentMethodTest"))
        journal.begin(
            PaykitMethodAttempt(
                attemptId = "attempt",
                endpoint = PaykitBitcoin.LIGHTNING_BOLT11,
                payload = INVOICE,
                amountValue = "1000",
                rail = PaykitMethodAttempt.Rail.LIGHTNING,
                createdAtMs = 0L,
                paymentHash = HASH,
            )
        )
        listOf<suspend () -> Unit>(
            { sut.payment("attempt") },
            { sut.verify(onchainProof(ADDRESS)) },
        ).forEach { paykitCall ->
            val asked = CountDownLatch(1)
            val cancelledOn = CompletableFuture<String>()
            rails.onRead = {
                suspendCancellableCoroutine {
                    it.invokeOnCancellation { cancelledOn.complete(Thread.currentThread().name) }
                    asked.countDown()
                }
            }
            val call = CoroutineScope(Dispatchers.Default).launch { paykitCall() }
            assertTrue(asked.await(10, TimeUnit.SECONDS))

            thread(name = "paykit") { call.cancel() }

            assertEquals("app-queue", cancelledOn.get(10, TimeUnit.SECONDS).substringBefore(" @"))
        }
        dispatcher.close()
    }

    @Test
    fun `a payment Paykit stops waiting for is never read as unsent before it went out`() = runTest {
        val quoted = CompletableDeferred<Unit>()
        val usdt = FakeUsdt().apply {
            transfer = null
            onSend = { quoted.await() }
        }
        rails.plan = usdtPlan(feeCap = 100uL)
        val call = launch(start = CoroutineStart.UNDISPATCHED) { method(usdt).pay(usdtPayment("attempt")) }

        call.cancelAndJoin()

        assertEquals(MethodOutcome.Pending, method(usdt).payment("attempt"))
        quoted.complete(Unit)
        assertEquals(listOf("quote"), usdt.sent)
        assertEquals(PaykitMethodAttempt.State.SUBMITTING, journal.attempt("attempt")?.state)
    }

    @Test
    fun `an invoice another attempt paid is not paid again and does not pay this one`() = runTest {
        rails.lightning = PaykitRailPayment(PaykitRailPayment.Status.SUCCEEDED, PREIMAGE, 5L)
        assertIs<MethodOutcome.Paid>(sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE, attemptId = "first")))

        val second = sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE, attemptId = "second"))

        assertEquals(MethodOutcome.Failed, second)
        assertEquals(1, rails.lightningSends)
        assertEquals(MethodOutcome.Failed, sut.payment("second"))
        assertEquals(PaykitPaymentFailure.ALREADY_PAID, journal().attempt("second")?.failure)
        assertIs<MethodOutcome.Paid>(sut.payment("first"))
    }

    @Test
    fun `an invoice another attempt may still pay is not sent again, and can be once that attempt failed`() = runTest {
        rails.payError = IllegalStateException("timeout")
        assertFailsWith<MethodException.Unknown> {
            sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE, attemptId = "first"))
        }
        rails.payError = null

        assertEquals(
            MethodOutcome.Failed,
            sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE, attemptId = "second")),
        )
        assertEquals(1, rails.lightningSends)
        assertEquals(PaykitPaymentFailure.INVOICE_PENDING, journal().attempt("second")?.failure)

        rails.lightning = PaykitRailPayment(PaykitRailPayment.Status.FAILED, null, 5L)
        assertEquals(MethodOutcome.Failed, sut.payment("first"))
        rails.lightning = PaykitRailPayment(PaykitRailPayment.Status.SUCCEEDED, PREIMAGE, 5L)
        assertIs<MethodOutcome.Paid>(sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE, attemptId = "third")))
        assertEquals(2, rails.lightningSends)
        assertEquals(MethodOutcome.Failed, sut.payment("first"))
    }

    @Test
    fun `an invoice is paid after another attempt stopped before it left, but not while that still runs`() = runTest {
        journal.begin(lightningAttempt("first", LightningRail.Ldk).copy(awaitsLightningAdmission = true))
        rails.lightning = PaykitRailPayment(PaykitRailPayment.Status.SUCCEEDED, PREIMAGE, 5L)

        journal.running.start("first")
        val second = payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE, attemptId = "second")
        assertEquals(MethodOutcome.Failed, sut.pay(second))
        assertEquals(0, rails.lightningSends)
        journal.running.end("first")

        assertIs<MethodOutcome.Paid>(sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE, attemptId = "third")))
        assertEquals(1, rails.lightningSends)
        assertEquals(PaykitMethodAttempt.State.FAILED, journal.attempt("first")?.state)
    }

    @Test
    fun `a request that ends while its payment is prepared is not paid from any balance`() = runTest {
        val usdt = FakeUsdt(spendable = 2_000_000uL)
        val sut = method(usdt)
        var now = Instant.fromEpochMilliseconds(1_000L)

        for ((plan, payment) in reviewedPayments()) {
            rails.reviewed = destination(payment)
            now = Instant.fromEpochMilliseconds(1_000L)
            val expiring = PaykitReviewedRequest("request", 1_000L, object : Clock { override fun now() = now })
            rails.plan = plan.copy(request = expiring)
            rails.beforeCheck = { now = Instant.fromEpochMilliseconds(1_001L) }
            usdt.beforeCheck = rails.beforeCheck
            val expired = payment.copy(attemptId = "${payment.attemptId} expired")
            assertEquals(MethodOutcome.Failed, sut.pay(expired), expired.attemptId)
            val reason = journal().attempt(expired.attemptId)?.failure
            assertEquals(PaykitPaymentFailure.REQUEST_EXPIRED, reason, expired.attemptId)

            val request = PaykitReviewedRequest("request", expiresAtMs = null)
            rails.plan = plan.copy(request = request)
            rails.beforeCheck = {
                assertEquals(listOf(request), journal.running.requests())
                request.close()
            }
            usdt.beforeCheck = rails.beforeCheck

            assertEquals(MethodOutcome.Failed, sut.pay(payment), payment.attemptId)
            assertEquals(MethodOutcome.Failed, sut.payment(payment.attemptId), payment.attemptId)
            val failure = journal().attempt(payment.attemptId)?.failure
            assertEquals(PaykitPaymentFailure.REQUEST_UNAVAILABLE, failure, payment.attemptId)
        }
        assertEquals(0, rails.lightningSends + rails.onchainSends + rails.signedSends.size + usdt.sent.size)
        assertTrue(journal.running.requests().isEmpty())
    }

    @Test
    fun `a payment still prepared when its wallet closes never goes out, from any balance`() = runTest {
        val usdt = FakeUsdt(spendable = 2_000_000uL)

        for ((plan, payment) in reviewedPayments()) {
            rails.reviewed = destination(payment)
            val prepared = CompletableDeferred<Unit>()
            var isWalletOpen = true
            rails.plan = plan
            rails.beforeCheck = { prepared.await() }
            usdt.beforeCheck = rails.beforeCheck
            val sut = method(usdt, isWalletOpen = { isWalletOpen })
            val call = launch(start = CoroutineStart.UNDISPATCHED) { sut.pay(payment) }

            // Paykit answered the user that it is pending, and the user signs out.
            call.cancelAndJoin()
            assertEquals(MethodOutcome.Pending, sut.payment(payment.attemptId), payment.attemptId)
            isWalletOpen = false
            prepared.complete(Unit)

            // The wallet opened next finds it unpaid.
            assertEquals(MethodOutcome.Failed, method(usdt).payment(payment.attemptId), payment.attemptId)
        }
        assertEquals(0, rails.lightningSends + rails.onchainSends + rails.signedSends.size + usdt.sent.size)
    }

    @Test
    fun `a payment still prepared when an earlier one the user was asked about goes through never leaves`() = runTest {
        val usdt = FakeUsdt(spendable = 2_000_000uL)
        for ((plan, payment) in reviewedPayments()) {
            val earlier = PaykitMethodAttempt(
                attemptId = "before ${payment.attemptId}",
                endpoint = onchain,
                payload = OTHER_ADDRESS,
                amountValue = "0.00001",
                rail = PaykitMethodAttempt.Rail.ONCHAIN,
                createdAtMs = 0,
            )
            journal.begin(earlier)
            val asked = PaykitPayAgain(PAYER.toHex(), PAYEE.toHex(), setOf(earlier.attemptId), isAgreed = true)
            rails.reviewed = destination(payment)
            rails.plan = plan.copy(payAgain = asked)
            rails.beforeCheck = {
                journal.update(earlier.attemptId) { it.copy(state = PaykitMethodAttempt.State.PAID) }
            }
            usdt.beforeCheck = rails.beforeCheck

            assertEquals(MethodOutcome.Failed, method(usdt).pay(payment), payment.attemptId)

            val failure = journal.attempt(payment.attemptId)?.failure
            assertEquals(PaykitPaymentFailure.EARLIER_PAID, failure, payment.attemptId)
        }
        assertEquals(0, rails.lightningSends + rails.onchainSends + rails.signedSends.size + usdt.sent.size)
    }

    @Test
    fun `the journal names who pays and who is paid before anything leaves, from any balance`() = runTest {
        val usdt = FakeUsdt(spendable = 2_000_000uL)
        val sut = method(usdt)

        for ((plan, payment) in reviewedPayments()) {
            rails.reviewed = destination(payment)
            rails.plan = plan
            var saved: PaykitMethodAttempt? = null
            rails.beforeCheck = { saved = journal().attempt(payment.attemptId) }
            usdt.beforeCheck = rails.beforeCheck

            sut.pay(payment)

            assertEquals(PAYER.toHex() to PAYEE.toHex(), saved?.payer to saved?.payee, payment.attemptId)
        }
    }

    @Test
    fun `a payment that starts once its wallet closed goes into no journal, from any balance`() = runTest {
        val usdt = FakeUsdt(spendable = 2_000_000uL)

        for ((plan, payment) in reviewedPayments()) {
            rails.reviewed = destination(payment)
            rails.plan = plan
            assertFailsWith<MethodException.NotSubmitted>(payment.attemptId) {
                method(usdt, isWalletOpen = { false }).pay(payment)
            }
        }

        // The next wallet's journal is open by then.
        assertEquals(emptyList(), journal().attempts())
        assertTrue(rails.begun.isEmpty(), "Nothing began, so none of them reads as pending")
        assertEquals(0, rails.lightningSends + rails.onchainSends + rails.signedSends.size + usdt.sent.size)
    }

    @Test
    fun `an on-chain payment that ended or whose wallet closed before it is on record never goes out`() = runTest {
        for (plan in listOf(savingsPlan(), signedPlan(signedTransaction(SCRIPT to 1_000uL)))) {
            rails.plan = plan
            var isWalletOpen = true
            rails.beforeRecord = { isWalletOpen = false }
            val closed = payment(onchain, ADDRESS, attemptId = "closed $plan")
            assertEquals(MethodOutcome.Failed, method(isWalletOpen = { isWalletOpen }).pay(closed))
            assertEquals(true, journal.attempt(closed.attemptId)?.isUnsent)

            val ended = payment(onchain, ADDRESS, attemptId = "ended $plan")
            rails.beforeRecord = {
                journal.update(ended.attemptId) { it.copy(state = PaykitMethodAttempt.State.FAILED) }
            }
            assertEquals(MethodOutcome.Failed, sut.pay(ended))
        }
        assertEquals(0, rails.onchainSends + rails.signedSends.size)
    }

    @Test
    fun `a signed payment that may be out from before stays pending when the journal can't note it`() = runTest {
        rails.plan = signedPlan(signedTransaction(SCRIPT to 1_000uL))
        rails.isSignedInDoubt = true
        // Nothing can be written while a folder is in the way.
        val obstacle = File(folder.root, "${file.name}.tmp")
        rails.beforeRecord = { assertTrue(obstacle.mkdir()) }

        assertEquals(MethodOutcome.Pending, sut.pay(payment(onchain, ADDRESS)))
        assertTrue(obstacle.delete())
        assertEquals(true, journal.attempt("attempt")?.isUnsent)

        // The rail's record of the earlier send, or none that can be read.
        rails.onchainStatuses["attempt"] = PaykitRailOnchainStatus.Pending
        assertEquals(MethodOutcome.Pending, sut.payment("attempt"))
        rails.onchainStatuses["attempt"] = PaykitRailOnchainStatus.Sent(TXID)
        assertIs<MethodOutcome.Paid>(sut.payment("attempt"))
    }

    @Test
    fun `a payment the app died in before it was handed over isn't paid by another one's withdrawal`() = runTest {
        journal.begin(
            PaykitMethodAttempt(
                attemptId = "attempt",
                endpoint = onchain,
                payload = ADDRESS,
                amountValue = "0.00001",
                rail = PaykitMethodAttempt.Rail.ONCHAIN,
                createdAtMs = 1L,
                viaSpending = true,
                isUnsent = true,
            ),
        )
        // The rail had saved its record already, which a later payment to the address matches too.
        rails.onchainStatuses["attempt"] = PaykitRailOnchainStatus.Sent(TXID)

        journal.running.start("attempt")
        assertEquals(MethodOutcome.Pending, sut.payment("attempt"))
        journal.running.end("attempt")

        assertEquals(MethodOutcome.Failed, sut.payment("attempt"))
        assertNull(journal.attempt("attempt")?.txid)
    }

    @Test
    fun `a payment that went out before its wallet closed is still followed`() = runTest {
        var isWalletOpen = true
        rails.onPay = { isWalletOpen = false }
        val sut = method(isWalletOpen = { isWalletOpen })

        assertEquals(MethodOutcome.Pending, sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)))
        assertEquals(MethodOutcome.Pending, sut.payment("attempt"))

        rails.lightning = PaykitRailPayment(PaykitRailPayment.Status.SUCCEEDED, PREIMAGE, 5L)
        assertIs<MethodOutcome.Paid>(sut.payment("attempt"))
        assertEquals(1, rails.lightningSends)
    }

    @Test
    fun `an address paid for a request pays no other request and no other billing period`() = runTest {
        assertIs<MethodOutcome.Paid>(payAddress("first", paysFor = "request@1"))

        listOf("request@2", "other").forEach {
            assertEquals(MethodOutcome.Failed, payAddress(it, paysFor = it))
            assertEquals(PaykitPaymentFailure.ADDRESS_ALREADY_PAID, journal.attempt(it)?.failure)
        }
        assertEquals(1, rails.onchainSends)
    }

    @Test
    fun `an address a send in doubt may have paid pays no other request`() = runTest {
        rails.onchainError = IllegalStateException("offline")
        assertEquals(MethodOutcome.Pending, payAddress("first", paysFor = "request"))
        rails.onchainError = null

        assertEquals(MethodOutcome.Failed, payAddress("second", paysFor = "other"))
        assertEquals(1, rails.onchainSends)
    }

    @Test
    fun `an address pays its request, or another, after an attempt that sent nothing`() = runTest {
        rails.onchainError = PaykitRailNotSent("offline")
        assertEquals(MethodOutcome.Failed, payAddress("first", paysFor = "request"))
        rails.onchainError = null

        assertIs<MethodOutcome.Paid>(payAddress("second", paysFor = "request"))
    }

    @Test
    fun `a contact is paid to the same address again without a request`() = runTest {
        rails.paidAddresses += ADDRESS

        assertIs<MethodOutcome.Paid>(payAddress("first", paysFor = null))
        assertIs<MethodOutcome.Paid>(payAddress("second", paysFor = null))
        assertEquals(2, rails.onchainSends)
    }

    @Test
    fun `after a restore the wallet's own history tells which addresses it paid`() = runTest {
        rails.paidAddresses += ADDRESS
        assertEquals(MethodOutcome.Failed, payAddress("paid", paysFor = "request"))
        assertEquals(PaykitPaymentFailure.ADDRESS_ALREADY_PAID, journal.attempt("paid")?.failure)

        rails.paidAddresses.clear()
        rails.historyError = IllegalStateException("not synced")
        assertEquals(MethodOutcome.Failed, payAddress("unread", paysFor = "request"))
        assertEquals(0, rails.onchainSends)

        rails.historyError = null
        assertIs<MethodOutcome.Paid>(payAddress("read", paysFor = "request"))
    }

    @Test
    fun `a preimage of another payment hash is neither saved nor sent`() = runTest {
        rails.hash = OTHER_HASH
        rails.lightning = PaykitRailPayment(PaykitRailPayment.Status.SUCCEEDED, PREIMAGE, 5L)

        assertEquals(MethodOutcome.Pending, sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)))

        assertEquals(MethodOutcome.Pending, sut.payment("attempt"))
        val saved = journal.attempt("attempt")
        assertNull(saved?.preimage)
        assertEquals(PaykitMethodAttempt.State.SUBMITTING, saved?.state)
    }

    @Test
    fun `a request can be paid until its last millisecond`() = runTest {
        var now = Instant.fromEpochMilliseconds(1_000L)
        val request = PaykitReviewedRequest("request", 1_000L, object : Clock { override fun now() = now })
        rails.plan = savingsPlan().copy(request = request)
        assertIs<MethodOutcome.Paid>(sut.pay(payment(onchain, ADDRESS, attemptId = "in time")))

        now = Instant.fromEpochMilliseconds(1_001L)
        assertEquals(MethodOutcome.Failed, sut.pay(payment(onchain, OTHER_ADDRESS, attemptId = "too late")))
        assertEquals(PaykitPaymentFailure.REQUEST_EXPIRED, journal().attempt("too late")?.failure)
        assertEquals(1, rails.onchainSends)
    }

    @Test
    fun `an attempt whose send never left stays unpaid, also when its invoice is paid elsewhere`() = runTest {
        rails.lightning = PaykitRailPayment(PaykitRailPayment.Status.SUCCEEDED, PREIMAGE, 5L)
        rails.isRefusedBeforeSubmit = true
        rails.payError = PaykitRailNotSent("refused", PaykitPaymentFailure.ALREADY_PAID)

        assertEquals(MethodOutcome.Failed, sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)))
        assertEquals(MethodOutcome.Failed, sut.payment("attempt"))
        assertNull(journal().attempt("attempt")?.paymentHash)
    }

    @Test
    fun `a repeat of an open attempt answers pending without sending`() = runTest {
        rails.lightning = PaykitRailPayment(PaykitRailPayment.Status.PENDING, null, null)

        assertEquals(MethodOutcome.Pending, sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)))
        assertEquals(MethodOutcome.Pending, sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)))
        assertEquals(1, rails.lightningSends)
    }

    @Test
    fun `an lnurl is paid by the invoice it gave before`() = runTest {
        rails.lightning = PaykitRailPayment(PaykitRailPayment.Status.SUCCEEDED, PREIMAGE, null)
        rails.plan = lnurlPlan(sats = 2uL)

        assertIs<MethodOutcome.Paid>(sut.pay(payment(PaykitBitcoin.LIGHTNING_LNURL, "lnurl1pay", sats = 2uL)))

        assertNull(rails.lnurlAsked)
        assertEquals(INVOICE, journal.attempt("attempt")?.bolt11)
    }

    @Test
    fun `the tags the user gave go with a lightning payment`() = runTest {
        rails.lightning = PaykitRailPayment(PaykitRailPayment.Status.SUCCEEDED, PREIMAGE, null)
        rails.plan = lnurlPlan(sats = 2uL).copy(tags = listOf("coffee"))

        sut.pay(payment(PaykitBitcoin.LIGHTNING_LNURL, "lnurl1pay", sats = 2uL))

        assertEquals(listOf("coffee"), rails.lightningTags)
    }

    @Test
    fun `a lightning send that left nothing fails the attempt`() = runTest {
        rails.payError = PaykitRailNotSent("refused")

        assertEquals(MethodOutcome.Failed, sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)))
        assertEquals(PaykitMethodAttempt.State.FAILED, journal.attempt("attempt")?.state)
    }

    @Test
    fun `a failed attempt keeps why it failed`() = runTest {
        rails.payError = PaykitRailNotSent("refused", PaykitPaymentFailure.INVOICE_EXPIRED)
        sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE, attemptId = "refused"))
        rails.payError = null
        rails.hash = "11".repeat(32)
        rails.lightning = PaykitRailPayment(
            status = PaykitRailPayment.Status.FAILED,
            preimage = null,
            timestampMs = 5L,
            failure = PaykitPaymentFailure.ROUTE_NOT_FOUND,
        )
        sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE, attemptId = "failed"))
        rails.plan = usdtPlan(feeCap = 100uL).copy(usdtQuoteId = "expired")
        method(FakeUsdt()).pay(usdtPayment("usdt"))

        assertEquals(PaykitPaymentFailure.INVOICE_EXPIRED, journal().attempt("refused")?.failure)
        assertEquals(PaykitPaymentFailure.ROUTE_NOT_FOUND, journal().attempt("failed")?.failure)
        assertEquals(PaykitPaymentFailure.USDT_QUOTE_EXPIRED, journal().attempt("usdt")?.failure)
    }

    @Test
    fun `an unanswered lightning send is unknown and stays open until it settles`() = runTest {
        rails.payError = IllegalStateException("timeout")

        assertFailsWith<MethodException.Unknown> { sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)) }
        assertEquals(MethodOutcome.Pending, sut.payment("attempt"))

        rails.lightning = PaykitRailPayment(PaykitRailPayment.Status.SUCCEEDED, PREIMAGE, null)
        assertIs<MethodOutcome.Paid>(sut.payment("attempt"))
    }

    @Test
    fun `a lightning pay whose attempt the journal no longer holds sends nothing`() = runTest {
        val spied = spy(journal)
        doReturn(null).whenever(spied).update(eq("attempt"), any())
        journal = spied
        sut = method()

        assertFailsWith<MethodException.NotSubmitted> { sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)) }
        assertEquals(0, rails.lightningSends)
    }

    @Test
    fun `a lightning pay whose journal fails before the send sends nothing`() = runTest {
        val spied = spy(journal)
        doThrow(IllegalStateException("disk full")).whenever(spied).update(eq("attempt"), any())
        journal = spied
        sut = method()

        assertFailsWith<MethodException.NotSubmitted> { sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)) }
        assertEquals(0, rails.lightningSends)
    }

    @Test
    fun `a lightning pay whose attempt ended before the send sends nothing`() = runTest {
        rails.onLightning = { journal.update("attempt") { it.copy(state = PaykitMethodAttempt.State.FAILED) } }

        assertEquals(MethodOutcome.Failed, sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)))
        assertEquals(0, rails.lightningSends)
        assertNull(journal.attempt("attempt")?.bolt11)
    }

    @Test
    fun `a lookup answers pending while the journal can't be read`() = runTest {
        rails.lightning = PaykitRailPayment(PaykitRailPayment.Status.PENDING, null, null)
        sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE))
        val spied = spy(journal)
        doThrow(IllegalStateException("disk full")).whenever(spied).attempt("attempt")
        journal = spied
        sut = method()

        assertEquals(MethodOutcome.Pending, sut.payment("attempt"))
    }

    @Test
    fun `a repeat pay whose read of the journal fails answers pending without sending`() = runTest {
        rails.lightning = PaykitRailPayment(PaykitRailPayment.Status.PENDING, null, null)
        sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE))
        val spied = spy(journal)
        doThrow(IllegalStateException("disk full")).whenever(spied).attempt("attempt")
        journal = spied
        sut = method()

        assertEquals(MethodOutcome.Pending, sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)))
        assertEquals(1, rails.lightningSends)
    }

    @Test
    fun `a failed lookup keeps an attempt paid meanwhile as paid`() = runTest {
        rails.payError = IllegalStateException("timeout")
        assertFailsWith<MethodException.Unknown> { sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)) }
        val spied = spy(journal)
        doAnswer {
            journal().update("attempt") {
                it.copy(preimage = PREIMAGE, paidAtMs = 5L, state = PaykitMethodAttempt.State.PAID)
            }
            it.callRealMethod()
        }.whenever(spied).update(eq("attempt"), any())
        journal = spied
        sut = method()

        rails.lightning = PaykitRailPayment(PaykitRailPayment.Status.FAILED, null, 5L)

        assertIs<MethodOutcome.Paid>(sut.payment("attempt"))
        assertEquals(PaykitMethodAttempt.State.PAID, journal().attempt("attempt")?.state)
    }

    @Test
    fun `an open attempt is looked up when a payment changed, else less and less often, until it ended`() = runTest {
        rails.payError = IllegalStateException("timeout")
        assertFailsWith<MethodException.Unknown> { sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)) }
        val lookedUpAt = mutableListOf<Long>()
        rails.onRead = { lookedUpAt += testScheduler.currentTime / 1_000 }
        val following = launch { sut.followOpenAttempts(journal.open) }
        advanceTimeBy(40.seconds)
        assertEquals(listOf(5L, 15, 35), lookedUpAt)
        assertEquals(emptyMap(), journal.news.value.results)

        rails.lightning = PaykitRailPayment(PaykitRailPayment.Status.SUCCEEDED, PREIMAGE, 5L)
        rails.paymentChanges.emit(Unit)
        runCurrent()
        assertEquals(40L, lookedUpAt.last())
        assertEquals(mapOf("attempt" to PaykitMethodAttempt.State.PAID), journal.news.value.results)

        advanceTimeBy(1.hours)
        assertEquals(4, lookedUpAt.size)
        following.cancel()
    }

    @Test
    fun `a usdt payment is looked up every two seconds in its first minute, and then as any other`() = runTest {
        val usdt = FakeUsdt()
        val sut = method(usdt, clock = clockOf(testScheduler))
        rails.plan = usdtPlan(feeCap = 100uL)
        assertEquals(MethodOutcome.Pending, sut.pay(usdtPayment("attempt")))
        val lookedUpAt = mutableListOf<Long>()
        usdt.onTransfer = { lookedUpAt += testScheduler.currentTime / 1_000 }

        val following = launch { sut.followOpenAttempts(journal.open) }
        advanceTimeBy(5.minutes)

        // The lookups of all open payments are at 5, 15, 35, 75 and 155 seconds, as without the recent one.
        assertEquals(((2L..58 step 2) + listOf(5L, 15, 35, 75, 155)).sorted(), lookedUpAt)
        following.cancel()
    }

    @Test
    fun `a usdt lookup without an answer holds up no other payment`() = runTest {
        val usdt = FakeUsdt()
        val sut = method(usdt, clock = clockOf(testScheduler))
        rails.payError = IllegalStateException("timeout")
        assertFailsWith<MethodException.Unknown> { sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)) }
        rails.plan = usdtPlan(feeCap = 100uL)
        assertEquals(MethodOutcome.Pending, sut.pay(usdtPayment("usdt")))
        var isUsdtAsked = false
        usdt.onTransfer = {
            isUsdtAsked = true
            awaitCancellation()
        }

        val following = launch { sut.followOpenAttempts(journal.open) }
        advanceTimeBy(3.seconds)
        assertTrue(isUsdtAsked)
        rails.lightning = PaykitRailPayment(PaykitRailPayment.Status.SUCCEEDED, PREIMAGE, 5L)
        rails.paymentChanges.emit(Unit)
        runCurrent()

        assertEquals(mapOf("attempt" to PaykitMethodAttempt.State.PAID), journal.news.value.results)
        following.cancel()
    }

    @Test
    fun `a payment with bitcoin is reported at once while an earlier usdt payment is looked up`() = runTest {
        val usdt = FakeUsdt()
        val sut = method(usdt, clock = clockOf(testScheduler))
        val bitcoinPlan = rails.plan
        rails.plan = usdtPlan(feeCap = 100uL)
        assertEquals(MethodOutcome.Pending, sut.pay(usdtPayment("usdt")))
        rails.plan = bitcoinPlan
        rails.payError = IllegalStateException("timeout")
        assertFailsWith<MethodException.Unknown> { sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)) }
        // As the USDT wallet, it answers one lookup after the other.
        val wallet = Mutex()
        val answeredAt = mutableListOf<Long>()
        usdt.onTransfer = {
            wallet.withLock {
                if (answeredAt.isEmpty()) delay(5.seconds)
                answeredAt += testScheduler.currentTime / 1_000
            }
        }

        val following = launch { sut.followOpenAttempts(journal.open) }
        advanceTimeBy(3.seconds)
        rails.lightning = PaykitRailPayment(PaykitRailPayment.Status.SUCCEEDED, PREIMAGE, 5L)
        rails.paymentChanges.emit(Unit)
        runCurrent()

        assertEquals(emptyList(), answeredAt)
        assertEquals(mapOf("attempt" to PaykitMethodAttempt.State.PAID), journal.news.value.results)
        following.cancel()
    }

    @Test
    fun `a journal that fails to be read once leaves a usdt payment just made looked up`() = runTest {
        val usdt = FakeUsdt()
        rails.plan = usdtPlan(feeCap = 100uL)
        assertEquals(MethodOutcome.Pending, method(usdt, clock = clockOf(testScheduler)).pay(usdtPayment("attempt")))
        val spied = spy(journal)
        doThrow(IllegalStateException("disk full")).doCallRealMethod().whenever(spied).recentUsdt(any())
        journal = spied
        val sut = method(usdt, clock = clockOf(testScheduler))
        val lookedUpAt = mutableListOf<Long>()
        usdt.onTransfer = { lookedUpAt += testScheduler.currentTime / 1_000 }

        val following = launch { sut.followOpenAttempts(journal.open) }
        advanceTimeBy(9.seconds)

        // The lookup of all open payments is at 5 seconds.
        assertEquals(listOf(4L, 5, 6, 8), lookedUpAt)
        following.cancel()
    }

    @Test
    fun `a usdt lookup without an answer leaves the payment open as soon as the wallet closes`() = runTest {
        val scope = appScope(StandardTestDispatcher(testScheduler), "PaykitWalletPaymentMethodTest")
        for (step in listOf("transfer", "proof")) {
            var isWalletOpen = true
            val usdt = FakeUsdt()
            val sut = method(usdt, scope = scope, isWalletOpen = { isWalletOpen })
            rails.plan = usdtPlan(feeCap = 100uL)
            assertEquals(MethodOutcome.Pending, sut.pay(usdtPayment(step)))
            usdt.transfer = PaykitUsdtTransfer(PaykitUsdtTransfer.Status.CONFIRMED, 7L)
            when (step) {
                "transfer" -> usdt.onTransfer = { awaitCancellation() }
                else -> usdt.onProof = { awaitCancellation() }
            }

            // Paykit's own lookup, which it never cancels and its close waits for.
            val lookup = async { sut.payment(step) }
            advanceTimeBy(5.seconds)
            assertTrue(lookup.isActive, step)
            isWalletOpen = false
            advanceTimeBy(1.seconds)

            assertTrue(lookup.isCompleted, step)
            assertEquals(MethodOutcome.Pending, lookup.await(), step)
            assertEquals(PaykitMethodAttempt.State.SUBMITTING, journal.attempt(step)?.state, step)
        }
    }

    @Test
    fun `a usdt lookup that begins once the wallet closes asks no server and leaves the payment open`() = runTest {
        for (step in listOf("transfer", "proof")) {
            var isWalletOpen = true
            val asked = mutableListOf<String>()
            val usdt = FakeUsdt()
            val sut = method(usdt, isWalletOpen = { isWalletOpen })
            rails.plan = usdtPlan(feeCap = 100uL)
            assertEquals(MethodOutcome.Pending, sut.pay(usdtPayment(step)))
            usdt.transfer = PaykitUsdtTransfer(PaykitUsdtTransfer.Status.CONFIRMED, 7L)
            usdt.onTransfer = {
                asked += "transfer"
                isWalletOpen = false
            }
            usdt.onProof = { asked += "proof" }
            isWalletOpen = step == "proof"

            assertEquals(MethodOutcome.Pending, sut.payment(step), step)

            assertEquals(if (step == "proof") listOf("transfer") else emptyList(), asked, step)
            assertEquals(PaykitMethodAttempt.State.SUBMITTING, journal.attempt(step)?.state, step)
        }
    }

    @Test
    fun `usdt payments just made are looked up one at a time, until each ended`() = runTest {
        val usdt = FakeUsdt()
        val sut = method(usdt, clock = clockOf(testScheduler))
        rails.plan = usdtPlan(feeCap = 100uL)
        listOf("first", "second").forEach { id ->
            sut.pay(usdtPayment(id))
            journal.update(id) { it.copy(usdtTransferId = id) }
        }
        val lookedUp = mutableListOf<String>()
        usdt.onTransfer = { lookedUp += it }

        val following = launch { sut.followOpenAttempts(journal.open) }
        advanceTimeBy(4.5.seconds)
        assertEquals(listOf("first", "second"), lookedUp)

        usdt.transfer = PaykitUsdtTransfer(PaykitUsdtTransfer.Status.CONFIRMED, 7L)
        advanceTimeBy(1.minutes)
        assertEquals(setOf("first", "second"), journal.news.value.results.keys)
        assertEquals(4, lookedUp.size)
        following.cancel()
    }

    @Test
    fun `a savings payment is sent held to the fee its review showed, kept in its attempt`() = runTest {
        rails.plan = PaykitPaymentPlan(
            PaykitMethodAttempt.Rail.ONCHAIN,
            amountSats = 1_000uL,
            satsPerVbyte = 7u,
            savingsFeeCapSats = 1_484uL,
        )

        sut.pay(payment(onchain, ADDRESS))

        assertEquals(false to 1_484uL, rails.onchainSpending)
        assertEquals(1_484uL, journal().attempt("attempt")?.savingsFeeCapSats)
    }

    @Test
    fun `a journal failing after an on-chain send leaves the payment pending`() = runTest {
        rails.plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.ONCHAIN, amountSats = 1_000uL, satsPerVbyte = 7u)
        val spied = spy(journal)
        doCallRealMethod().doThrow(IllegalStateException("disk full")).whenever(spied).update(eq("attempt"), any())
        journal = spied
        sut = method()

        assertEquals(MethodOutcome.Pending, sut.pay(payment(onchain, ADDRESS)))
        assertEquals(1, rails.onchainSends)
    }

    @Test
    fun `a journal failing before an on-chain send sends nothing`() = runTest {
        for (plan in listOf(savingsPlan(), signedPlan(signedTransaction(SCRIPT to 1_000uL)))) {
            rails.plan = plan
            val spied = spy(journal())
            doThrow(IllegalStateException("disk full")).whenever(spied).update(any(), any())
            journal = spied

            assertFailsWith<MethodException.NotSubmitted> {
                method().pay(payment(onchain, ADDRESS, attemptId = "$plan"))
            }
        }
        assertEquals(0, rails.onchainSends + rails.signedSends.size)
    }

    @Test
    fun `a lookup that can't save what the rail says leaves the payment pending`() = runTest {
        rails.payError = IllegalStateException("timeout")
        assertFailsWith<MethodException.Unknown> { sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)) }
        val spied = spy(journal)
        doThrow(IllegalStateException("disk full")).whenever(spied).update(eq("attempt"), any())
        journal = spied
        sut = method()

        rails.lightning = PaykitRailPayment(PaykitRailPayment.Status.SUCCEEDED, PREIMAGE, null)
        assertEquals(MethodOutcome.Pending, sut.payment("attempt"))
        rails.lightning = PaykitRailPayment(PaykitRailPayment.Status.FAILED, null, 5L)
        assertEquals(MethodOutcome.Pending, sut.payment("attempt"))
        assertEquals(PaykitMethodAttempt.State.SUBMITTING, journal.attempt("attempt")?.state)
    }

    @Test
    fun `a lightning payment the rail failed fails the attempt`() = runTest {
        rails.lightning = PaykitRailPayment(PaykitRailPayment.Status.FAILED, null, 5L)

        assertEquals(MethodOutcome.Failed, sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)))
    }

    @Test
    fun `an on-chain payment without a reviewed fee rate is never sent`() = runTest {
        rails.plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.ONCHAIN, amountSats = 1_000uL)

        assertEquals(MethodOutcome.Failed, sut.pay(payment(onchain, ADDRESS)))
        assertEquals(0, rails.onchainSends)
    }

    @Test
    fun `an on-chain payment sends the reviewed plan and proves its txid`() = runTest {
        rails.plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.ONCHAIN, amountSats = 1_000uL, satsPerVbyte = 7u)

        val outcome = sut.pay(payment(onchain, ADDRESS))

        assertIs<MethodOutcome.Paid>(outcome)
        assertContentEquals(PaykitBitcoin.Proof.Onchain(SCRIPT, TXID).json, outcome.proofJson)
        assertEquals(Triple(ADDRESS, 1_000uL, 7u), rails.onchainSent)
    }

    @Test
    fun `an address gets a fraction of a sat as the whole sats its review showed, and no other amount`() = runTest {
        val price = Amount(PaykitBitcoin.ASSET, "0.00000999001")
        rails.plan = savingsPlan()

        assertIs<MethodOutcome.Paid>(sut.pay(payment(onchain, ADDRESS).copy(amount = price)))
        assertEquals(1_000uL, rails.onchainSent?.second)

        rails.plan = savingsPlan().copy(amountSats = 999uL)
        assertFailsWith<MethodException.NotSubmitted> {
            sut.pay(payment(onchain, ADDRESS, attemptId = "rounded down").copy(amount = price))
        }
        assertEquals(1, rails.onchainSends)
    }

    @Test
    fun `an on-chain send carries the note of its request, not the payment reference`() = runTest {
        val requests = listOf(
            PaykitReviewedRequest("request", null, note = "Lunch", paymentReference = "0a1b2c3d") to "Lunch",
            PaykitReviewedRequest("request", null, paymentReference = "0a1b2c3d") to "",
            null to "",
        )
        for ((index, case) in requests.withIndex()) {
            val (request, note) = case
            rails.plan = savingsPlan().copy(request = request)

            sut.pay(payment(onchain, ADDRESS, attemptId = "$index", reference = request?.paymentReference))

            assertEquals(note, rails.onchainNote)
        }
    }

    @Test
    fun `an on-chain send cut short after its txid is pending, then paid once the wallet sees it`() = runTest {
        rails.plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.ONCHAIN, amountSats = 1_000uL, satsPerVbyte = 7u)
        rails.onchainError = IllegalStateException("crash")

        assertEquals(MethodOutcome.Pending, sut.pay(payment(onchain, ADDRESS)))
        assertEquals(MethodOutcome.Pending, sut.payment("attempt"))

        rails.sentTxids += TXID
        assertIs<MethodOutcome.Paid>(sut.payment("attempt"))
    }

    @Test
    fun `a spending send in doubt is paid once the rail's record finds its txid after a restart`() = runTest {
        rails.plan = PaykitPaymentPlan(
            PaykitMethodAttempt.Rail.ONCHAIN,
            amountSats = 1_000uL,
            satsPerVbyte = 7u,
            viaSpending = true,
        )
        rails.onchainTxidBeforeError = false
        rails.onchainError = PaykitRailInDoubt()

        assertEquals(MethodOutcome.Pending, sut.pay(payment(onchain, ADDRESS)))
        assertEquals(MethodOutcome.Pending, sut.payment("attempt"))

        rails.onchainStatuses["attempt"] = PaykitRailOnchainStatus.Sent(TXID)
        journal = journal()
        val outcome = method().payment("attempt")

        assertIs<MethodOutcome.Paid>(outcome)
        assertContentEquals(PaykitBitcoin.Proof.Onchain(SCRIPT, TXID).json, outcome.proofJson)
    }

    @Test
    fun `an on-chain attempt the rail never recorded fails once pay is over`() = runTest {
        rails.plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.ONCHAIN, amountSats = 1_000uL, satsPerVbyte = 7u)
        rails.onchainTxidBeforeError = false
        rails.onchainError = PaykitRailInDoubt()
        var whilePaying: MethodOutcome? = null
        rails.onchainStatuses["attempt"] = PaykitRailOnchainStatus.NeverSent
        rails.onOnchainSend = { whilePaying = sut.payment("attempt") }

        assertEquals(MethodOutcome.Pending, sut.pay(payment(onchain, ADDRESS)))

        assertEquals(MethodOutcome.Pending, whilePaying)
        assertEquals(MethodOutcome.Failed, sut.payment("attempt"))
    }

    @Test
    fun `an address is paid from all spending holds, past what lightning can send`() {
        rails.spendable = PaykitSpendable(lightning = 9_000uL, onchain = 0uL, spendingOnchain = 10_000uL)
        val address = listOf(candidate(1u, onchain))

        rails.plan = spendingPlan(sats = 9_700uL, onchainFeeCapSats = 300uL)
        assertEquals(listOf(1u), sut.selectEndpoints(address, PaykitBitcoin.amount(9_700uL)).payable)

        rails.plan = spendingPlan(sats = 9_701uL, onchainFeeCapSats = 300uL)
        assertEquals(emptyList(), sut.selectEndpoints(address, PaykitBitcoin.amount(9_701uL)).payable)
    }

    @Test
    fun `a spending send that ended unsent fails the attempt`() = runTest {
        rails.spendable = PaykitSpendable(lightning = 5_000uL, onchain = 0uL)
        rails.plan = spendingPlan(sats = 1_500uL, onchainFeeCapSats = 300uL)
        rails.onchainTxidBeforeError = false
        rails.onchainError = PaykitRailInDoubt()

        assertEquals(MethodOutcome.Pending, sut.pay(payment(onchain, ADDRESS, sats = 1_500uL)))
        assertEquals(MethodOutcome.Pending, sut.payment("attempt"))

        rails.onchainStatuses["attempt"] = PaykitRailOnchainStatus.Failed
        assertEquals(MethodOutcome.Failed, sut.payment("attempt"))
        assertEquals(PaykitMethodAttempt.State.FAILED, journal.attempt("attempt")?.state)
    }

    @Test
    fun `spending pays an on-chain endpoint within the reviewed fee`() = runTest {
        rails.spendable = PaykitSpendable(lightning = 1_700uL, onchain = 0uL)
        rails.plan = spendingPlan(sats = 1_500uL, onchainFeeCapSats = 300uL)
        val candidates = listOf(candidate(1u, onchain))

        val tooLow = sut.selectEndpoints(candidates, PaykitBitcoin.amount(1_500uL))
        assertTrue(tooLow.payable.isEmpty(), "the fee cap doesn't fit the spending balance")

        rails.spendable = PaykitSpendable(lightning = 1_800uL, onchain = 0uL)
        assertEquals(listOf(1u), sut.selectEndpoints(candidates, PaykitBitcoin.amount(1_500uL)).payable)
        val outcome = sut.pay(payment(onchain, ADDRESS, sats = 1_500uL))

        assertIs<MethodOutcome.Paid>(outcome)
        assertContentEquals(PaykitBitcoin.Proof.Onchain(SCRIPT, TXID).json, outcome.proofJson)
        assertEquals(true to 300uL, rails.onchainSpending)
        assertNull(rails.onchainSwapProvider)
    }

    @Test
    fun `a payment by a reviewed swap names its provider to the rail and keeps it`() = runTest {
        rails.spendable = PaykitSpendable(lightning = 2_000uL, onchain = 0uL)
        rails.plan = spendingPlan(sats = 1_500uL, onchainFeeCapSats = 300uL)
            .copy(swapProvider = "provider")

        sut.pay(payment(onchain, ADDRESS, sats = 1_500uL))

        assertEquals("provider", rails.onchainSwapProvider)
        assertEquals("provider", journal().attempt("attempt")?.swapProvider)
    }

    @Test
    fun `a spending plan without an on-chain fee covers only lightning`() {
        rails.spendable = PaykitSpendable(lightning = 10_000uL, onchain = 10_000uL)
        rails.plan = spendingPlan(sats = 1_000uL, onchainFeeCapSats = null)
        val candidates = listOf(candidate(0u, onchain), candidate(1u, PaykitBitcoin.LIGHTNING_BOLT11))

        assertEquals(listOf(1u), sut.selectEndpoints(candidates, PaykitBitcoin.amount(1_000uL)).payable)
    }

    @Test
    fun `lookup is null only for an attempt the journal never saw`() = runTest {
        assertNull(sut.payment("unknown"))
    }

    @Test
    fun `an attempt is pending from before it is saved, on every way to pay`() = runTest {
        val usdt = FakeUsdt(spendable = 9_000_000uL)
        val payments = listOf(
            PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 1_000uL) to
                payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE, attemptId = "lightning"),
            savingsPlan() to payment(onchain, ADDRESS, attemptId = "savings"),
            usdtPlan(feeCap = 100uL) to usdtPayment("usdt"),
        )

        payments.forEach { (plan, payment) ->
            rails.plan = plan
            rails.reviewed = destination(payment)
            val answers = mutableListOf<MethodOutcome?>()
            lateinit var sut: PaykitWalletPaymentMethod
            // Asked right before the journal saves the attempt, and again before anything is sent.
            sut = method(
                usdt = usdt,
                isWalletOpen = {
                    answers += runBlocking { sut.payment(payment.attemptId) }
                    true
                },
            )

            sut.pay(payment)

            assertEquals(setOf<MethodOutcome?>(MethodOutcome.Pending), answers.toSet(), payment.endpoint)
        }
    }

    @Test
    fun `an attempt that couldn't be saved was never sent`() = runTest {
        val sut = method(isWalletOpen = { false })

        assertFailsWith<MethodException.NotSubmitted> { sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)) }

        assertNull(sut.payment("attempt"))
        assertEquals(0, rails.lightningSends)
    }

    @Test
    fun `a paid attempt is read back after a restart`() = runTest {
        rails.lightning = PaykitRailPayment(PaykitRailPayment.Status.SUCCEEDED, PREIMAGE, null)
        sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE))
        rails.lightning = null

        journal = journal()
        val restarted = method()

        assertIs<MethodOutcome.Paid>(restarted.payment("attempt"))
    }

    @Test
    fun `an unreadable journal sends nothing`() = runTest {
        file.writeText("not json")

        assertFailsWith<MethodException.NotSubmitted> { sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)) }
        assertEquals(0, rails.lightningSends)
    }

    @Test
    fun `verify accepts a preimage of the invoice that arrived and rejects another`() = runTest {
        val proof = PaykitBitcoin.Proof.Lightning(PREIMAGE)
        val hash = proof.settlementId.toHex()
        rails.hash = hash
        rails.received[hash] = 9L
        val amount = PaykitBitcoin.amount(1uL)

        assertEquals(9uL, sut.verify(methodProof(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE, amount, "a", proof.json)))
        rails.hash = OTHER_HASH
        assertNull(sut.verify(methodProof(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE, amount, "a", proof.json)))
    }

    @Test
    fun `verify confirms nothing for a preimage of a payment that received less than the proof's amount`() = runTest {
        val proof = PaykitBitcoin.Proof.Lightning(PREIMAGE)
        val hash = proof.settlementId.toHex()
        rails.hash = hash
        rails.received[hash] = 9L
        rails.receivedMsats = 1_000uL
        val invoiceProof = { sats: ULong ->
            methodProof(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE, PaykitBitcoin.amount(sats), "a", proof.json)
        }

        assertEquals(9uL, sut.verify(invoiceProof(1uL)))
        assertNull(sut.verify(invoiceProof(1_000uL)))

        rails.receivedError = PaykitRailUnavailable()
        assertFailsWith<MethodException.Unknown> { sut.verify(invoiceProof(1uL)) }
    }

    @Test
    fun `verify confirms no lightning payment without its invoice, and none to an lnurl`() = runTest {
        rails.received[HASH] = 9L
        fun proof(endpoint: String, payload: String?) = methodProof(
            endpoint,
            payload,
            PaykitBitcoin.amount(1uL),
            "a",
            PaykitBitcoin.Proof.Lightning(PREIMAGE).json,
        )

        assertEquals(9uL, sut.verify(proof(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)))
        assertNull(sut.verify(proof(PaykitBitcoin.LIGHTNING_BOLT11, null)))
        for (payload in listOf(null, "lnurl1payee", INVOICE)) {
            assertNull(sut.verify(proof(PaykitBitcoin.LIGHTNING_LNURL, payload)), "$payload")
        }
    }

    @Test
    fun `verify confirms no lightning payment of zero`() = runTest {
        rails.received[HASH] = 9L
        val proof = PaykitBitcoin.Proof.Lightning(PREIMAGE).json
        val zero = PaykitBitcoin.amount(0uL)

        assertNull(sut.verify(methodProof(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE, zero, "a", proof)))
    }

    @Test
    fun `verify confirms no on-chain payment of zero`() = runTest {
        rails.receivedOnchain[SCRIPT] = 1_000uL to PaykitOnchainReceived(3L, listOf(TXID))
        val proof = PaykitBitcoin.Proof.Onchain(SCRIPT).json

        assertNull(sut.verify(methodProof(onchain, ADDRESS, PaykitBitcoin.amount(0uL), "a", proof)))
    }

    @Test
    fun `a lightning attempt stopped before its invoice was saved fails once pay is over`() = runTest {
        var whilePaying: MethodOutcome? = null
        rails.onLightning = { whilePaying = sut.payment("attempt") }
        rails.payError = PaykitRailNotSent("killed")
        rails.isRefusedBeforeSubmit = true

        sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE))
        assertEquals(MethodOutcome.Pending, whilePaying)

        journal.begin(
            PaykitMethodAttempt(
                attemptId = "stopped",
                endpoint = PaykitBitcoin.LIGHTNING_LNURL,
                payload = "lnurl1pay",
                amountValue = "0.00001",
                rail = PaykitMethodAttempt.Rail.LIGHTNING,
                createdAtMs = 0L,
            ),
        )
        assertEquals(MethodOutcome.Failed, method().payment("stopped"))
        assertEquals(0, rails.lightningSends)
    }

    @Test
    fun `a retry of an attempt stopped before its invoice was saved fails it without sending`() = runTest {
        journal.begin(
            PaykitMethodAttempt(
                attemptId = "stopped",
                endpoint = PaykitBitcoin.LIGHTNING_LNURL,
                payload = "lnurl1pay",
                amountValue = "0.00001",
                rail = PaykitMethodAttempt.Rail.LIGHTNING,
                createdAtMs = 0L,
            ),
        )

        val retried = sut.pay(payment(PaykitBitcoin.LIGHTNING_LNURL, "lnurl1pay", attemptId = "stopped"))

        assertEquals(MethodOutcome.Failed, retried)
        assertEquals(0, rails.lightningSends)
    }

    @Test
    fun `a payment the app died in stays open while spark may send it, then ends unpaid and can be made again`() =
        runTest {
            dieSending(LightningRail.Spark)

            rails.lightning = PaykitRailPayment(PaykitRailPayment.Status.PENDING, null, null)
            assertEquals(MethodOutcome.Pending, sut.payment("attempt"))
            rails.lightning = null
            assertEquals(MethodOutcome.Failed, sut.payment("attempt"))
            assertEquals(PaykitMethodAttempt.State.FAILED, journal().attempt("attempt")?.state)

            rails.lightning = PaykitRailPayment(PaykitRailPayment.Status.SUCCEEDED, PREIMAGE, 5L)
            assertIs<MethodOutcome.Paid>(sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE, attemptId = "again")))
            assertEquals(MethodOutcome.Failed, sut.payment("attempt"))
            assertEquals(1, rails.lightningSends)
        }

    @Test
    fun `a payment the app died in stays open and is never sent again while it may have gone out unlisted`() = runTest {
        val cases = listOf(LightningRail.Ldk to true, LightningRail.Spark to false)
        for ((rail, listsSparkPayments) in cases) {
            rails.listsSparkPayments = listsSparkPayments
            dieSending(rail)
            rails.lightning = null

            assertEquals(MethodOutcome.Pending, sut.payment("attempt"))
            assertEquals(MethodOutcome.Pending, sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)))
            assertEquals(
                MethodOutcome.Failed,
                sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE, attemptId = "again")),
            )
            assertEquals(0, rails.lightningSends)
            assertEquals(setOf("attempt"), journal.open.value)
        }
    }

    @Test
    fun `a payment the app died in while its send was still prepared ends unpaid at the next start`() = runTest {
        val earlier = PaykitRailPayment(PaykitRailPayment.Status.FAILED, null, 7_000L)
        for ((rail, listed) in LightningRail.entries.flatMap { listOf(it to null, it to earlier) }) {
            dieSending(rail, nodeRecordMs = listed?.timestampMs, isLeaving = false)
            rails.lightning = listed
            assertEquals(PaykitMethodAttempt.State.SUBMITTING, journal.attempt("attempt")?.state, "$rail $listed")

            assertEquals(MethodOutcome.Failed, sut.payment("attempt"), "$rail $listed")
            assertEquals(PaykitMethodAttempt.State.FAILED, journal.attempt("attempt")?.state, "$rail $listed")
        }
        assertEquals(0, rails.lightningSends)
    }

    @Test
    fun `an on-chain payment the app died in before its rail had it on record ends unpaid at the next start`() =
        runTest {
            val stops = listOf(
                { rails.onHasPaid = { awaitCancellation() } },
                { rails.beforeRecord = { awaitCancellation() } },
            )
            for (stop in stops) {
                file.delete()
                stop()
                dieSendingOnchain()

                assertEquals(MethodOutcome.Failed, sut.payment("attempt"))
                assertEquals(0, rails.onchainSends)
                assertEquals(emptySet(), journal.open.value)
            }
        }

    @Test
    fun `an on-chain payment the app died in once its rail had it on record stays open until it knows`() = runTest {
        rails.beforeCheck = { awaitCancellation() }
        dieSendingOnchain()
        assertEquals(MethodOutcome.Pending, sut.payment("attempt"))

        rails.onchainStatuses["attempt"] = PaykitRailOnchainStatus.Sent(TXID)
        assertIs<MethodOutcome.Paid>(sut.payment("attempt"))
    }

    @Test
    fun `an on-chain payment looked up before its rail is asked goes on`() = runTest {
        var whilePaying: MethodOutcome? = null
        rails.onHasPaid = { whilePaying = sut.payment("attempt") }

        assertIs<MethodOutcome.Paid>(payAddress("attempt", paysFor = "request"))

        assertEquals(MethodOutcome.Pending, whilePaying)
    }

    @Test
    fun `a payment the app died in that ended while the app was closed ends at the next start`() = runTest {
        for (rail in LightningRail.entries) {
            dieSending(rail)
            rails.lightning = PaykitRailPayment(PaykitRailPayment.Status.FAILED, null, 5L)
            assertEquals(MethodOutcome.Failed, sut.payment("attempt"))

            dieSending(rail)
            rails.lightning = PaykitRailPayment(PaykitRailPayment.Status.SUCCEEDED, PREIMAGE, 5L)
            assertIs<MethodOutcome.Paid>(sut.payment("attempt"))
            assertEquals(0, rails.lightningSends)
        }
    }

    @Test
    fun `a payment the app died in isn't over because an earlier try of its invoice failed`() = runTest {
        dieSending(LightningRail.Ldk, nodeRecordMs = 5L)

        rails.lightning = PaykitRailPayment(PaykitRailPayment.Status.FAILED, null, 5L)
        assertEquals(MethodOutcome.Pending, sut.payment("attempt"))
        rails.lightning = PaykitRailPayment(PaykitRailPayment.Status.FAILED, null, 9L, rail = LightningRail.Spark)
        assertEquals(MethodOutcome.Pending, sut.payment("attempt"))
        assertEquals(setOf("attempt"), journal.open.value)

        rails.lightning = PaykitRailPayment(PaykitRailPayment.Status.FAILED, null, 9L)
        assertEquals(MethodOutcome.Failed, sut.payment("attempt"))
    }

    @Test
    fun `a payment that fails in the same second as an earlier try of its invoice ends unpaid`() = runTest {
        rails.nodeRecordMs = 5_000L
        rails.lightning = PaykitRailPayment(PaykitRailPayment.Status.FAILED, null, 5_000L)

        assertEquals(MethodOutcome.Failed, sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)))
        assertEquals(1, rails.lightningSends)
    }

    // Pays until [rail] is about to send, where the app dies: then only the journal's file is left.
    private suspend fun CoroutineScope.dieSending(
        rail: LightningRail,
        nodeRecordMs: Long? = null,
        isLeaving: Boolean = true,
    ) {
        file.delete()
        journal = journal()
        rails.lightningRail = rail
        rails.nodeRecordMs = nodeRecordMs
        rails.isLeaving = isLeaving
        rails.onPay = { awaitCancellation() }
        launch(start = CoroutineStart.UNDISPATCHED) {
            method().pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE))
        }.cancelAndJoin()
        rails.onPay = {}
        journal = journal()
        sut = method()
    }

    // Pays an address until the rails stop it, where the app dies.
    private suspend fun CoroutineScope.dieSendingOnchain() {
        rails.plan = savingsPlan(paysFor = "request")
        launch(start = CoroutineStart.UNDISPATCHED) { sut.pay(payment(onchain, ADDRESS)) }.cancelAndJoin()
        rails.onHasPaid = {}
        rails.beforeRecord = {}
        rails.beforeCheck = {}
        journal = journal()
        sut = method()
    }

    @Test
    fun `a duplicate pay of an attempt still sending leaves it pending`() = runTest {
        var duplicate: MethodOutcome? = null
        var whilePaying: MethodOutcome? = null
        rails.onLightning = {
            duplicate = sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE))
            whilePaying = sut.payment("attempt")
        }
        rails.payError = PaykitRailNotSent("killed")
        rails.isRefusedBeforeSubmit = true

        sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE))

        assertEquals(MethodOutcome.Pending, duplicate)
        assertEquals(MethodOutcome.Pending, whilePaying)
    }

    @Test
    fun `verify accepts the script of the request's address once it received the amount`() = runTest {
        rails.receivedOnchain[SCRIPT] = 1_000uL to PaykitOnchainReceived(3L, listOf(TXID))

        assertEquals(3uL, sut.verify(onchainProof(ADDRESS)))
        assertEquals(3uL, sut.verify(onchainProof(ADDRESS.uppercase())))
        assertEquals(
            3uL,
            sut.verify(onchainProof(ADDRESS, proof = PaykitBitcoin.Proof.Onchain(SCRIPT, "ff".repeat(32)))),
            "the txid is a hint no check reads",
        )
    }

    @Test
    fun `verify confirms nothing while the address got too little, and fails when the wallet can't tell`() = runTest {
        rails.receivedOnchain[SCRIPT] = 999uL to PaykitOnchainReceived(3L, listOf(TXID))
        assertNull(sut.verify(onchainProof(ADDRESS)))

        rails.receivedError = PaykitRailUnavailable()
        assertFailsWith<MethodException.Unknown> { sut.verify(onchainProof(ADDRESS)) }
    }

    @Test
    fun `verify has the wallet look for a request's payment that hasn't arrived and proves nothing by it`() = runTest {
        val json = PaykitBitcoin.Proof.Onchain(SCRIPT).json
        assertNull(sut.verify(onchainProof(OTHER_ADDRESS)))
        assertNull(
            sut.verify(methodProof(onchain, ADDRESS, PaykitBitcoin.amount(1_000uL), "a", json, PaidFor.UNREQUESTED)),
        )
        assertEquals(emptyList(), rails.lookedFor, "Only the payment of a request is looked for")

        val proof = onchainProof(ADDRESS)
        assertNull(sut.verify(proof))
        assertEquals(listOf(SCRIPT to proof.attemptId), rails.lookedFor)

        assertNull(method(isWalletOpen = { false }).verify(proof))
        assertEquals(SCRIPT to "${proof.attemptId}, closed", rails.lookedFor.last(), "It can tell that it closed")

        rails.receivedOnchain[SCRIPT] = 1_000uL to PaykitOnchainReceived(3L, listOf(TXID))
        assertEquals(3uL, sut.verify(proof))
        assertEquals(2, rails.lookedFor.size, "It has arrived")
    }

    @Test
    fun `verify refuses a proof with another address`() = runTest {
        rails.receivedOnchain[SCRIPT] = 1_000uL to PaykitOnchainReceived(3L, listOf(TXID))

        assertNull(sut.verify(onchainProof(OTHER_ADDRESS)))
        assertNull(sut.verify(onchainProof(ADDRESS, proof = PaykitBitcoin.Proof.Lightning(PREIMAGE))))
    }

    @Test
    fun `verify confirms no payment to an address of another kind than the endpoint's`() = runTest {
        val script = checkNotNull(PaykitBitcoin.script(TAPROOT_ADDRESS))
        rails.receivedOnchain[script] = 1_000uL to PaykitOnchainReceived(3L, listOf(TXID))
        val json = PaykitBitcoin.Proof.Onchain(script).json
        val taproot = PaykitBitcoin.onchainIdentifiers(Env.network)[1]
        val amount = PaykitBitcoin.amount(1_000uL)

        assertEquals(3uL, sut.verify(methodProof(taproot, TAPROOT_ADDRESS, amount, "a", json)))
        assertNull(sut.verify(methodProof(onchain, TAPROOT_ADDRESS, amount, "a", json)))
    }

    @Test
    fun `a payment to the public address proves nothing for a request that named no address`() = runTest {
        rails.receivedOnchain[SCRIPT] = 1_000uL to PaykitOnchainReceived(3L, listOf(TXID))

        assertNull(sut.verify(onchainProof(payload = null)))
    }

    @Test
    fun `a payment without a request is confirmed by what the list offered for it`() = runTest {
        val lightning = PaykitBitcoin.Proof.Lightning(PREIMAGE)
        val sent = PaykitBitcoin.Proof.Onchain(SCRIPT)
        val amount = PaykitBitcoin.amount(1_000uL)
        suspend fun verify(endpoint: String, payload: String, proof: PaykitBitcoin.Proof) =
            sut.verify(methodProof(endpoint, payload, amount, "a", proof.json, PaidFor.UNREQUESTED))
        assertNull(verify(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE, lightning))
        rails.receivedOnchain[SCRIPT] = 999uL to PaykitOnchainReceived(3L, listOf(TXID))
        assertNull(verify(onchain, ADDRESS, sent))

        rails.received[HASH] = 9L
        rails.receivedOnchain[SCRIPT] = 1_000uL to PaykitOnchainReceived(3L, listOf(TXID))
        assertEquals(9uL, verify(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE, lightning))
        assertEquals(3uL, verify(onchain, ADDRESS, sent))
        assertNull(verify(onchain, OTHER_ADDRESS, sent))

        rails.receivedError = PaykitRailUnavailable()
        assertFailsWith<MethodException.Unknown> { verify(onchain, ADDRESS, sent) }
    }

    @Test
    fun `settlement ID names the settlement of a proof made for the endpoint`() {
        val proof = PaykitBitcoin.Proof.Onchain(SCRIPT, TXID)
        assertContentEquals(proof.settlementId, sut.settlementId(onchain, proof.json))
        assertNull(sut.settlementId(onchain, "{}".encodeToByteArray()))
        val usdt = FakeUsdt().proof
        assertContentEquals(usdt.settlementId, sut.settlementId(PaykitUsdtProfile.IDENTIFIER, usdt.json))
        assertNull(sut.settlementId(onchain, usdt.json))
    }

    /** The identifiers and proofs of Paykit's fixtures, and a proof of each kind for the other's endpoint. */
    @Test
    fun `a bitcoin proof names a settlement only for an endpoint of its form`() {
        val p2tr = "512079be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798"
        val scripts = listOf(
            Triple("btc-bitcoin-p2wpkh", SCRIPT, true),
            Triple("btc-bitcoin-p2tr", p2tr, true),
            Triple("btc-bitcoin-p2sh", "a914bcfeb728b584253d5f3f70bcb780e9ef218a68f487", true),
            Triple("btc-bitcoin-p2pkh", "76a914751e76e8199196d454941c45d1b3a323f1433bd688ac", true),
            Triple("btc-testnet-p2wpkh", SCRIPT, true),
            Triple("btc-bitcoin-p2pkh", SCRIPT, false),
            Triple("btc-bitcoin-p2wpkh", "0020" + "ab".repeat(32), false),
            Triple("btc-lightning-bolt11", SCRIPT, false),
            Triple("btc-liquid-p2wpkh", SCRIPT, false),
        )
        for ((endpoint, script, isNamed) in scripts) {
            val id = sut.settlementId(endpoint, PaykitBitcoin.Proof.Onchain(script).json)
            assertEquals("01$script".takeIf { isNamed }, id?.toHex(), "$endpoint $script")
        }
        val preimages = mapOf(
            "btc-lightning-bolt11" to true,
            "btc-lightning-lnurl" to true,
            "btc-lightning-bolt12" to false,
            "btc-bitcoin-p2wpkh" to false,
        )
        for ((endpoint, isNamed) in preimages) {
            val id = sut.settlementId(endpoint, PaykitBitcoin.Proof.Lightning(PREIMAGE).json)
            assertEquals(HASH.takeIf { isNamed }, id?.toHex(), endpoint)
        }
    }

    @Test
    fun `the coins, tags and send of everything the user chose are sent and kept in the attempt`() = runTest {
        val coins = listOf(OutPoint(HASH, 1u))
        rails.plan = savingsPlan().copy(coins = coins, sendMax = true, tags = listOf("lunch"))

        assertIs<MethodOutcome.Paid>(sut.pay(payment(onchain, ADDRESS)))

        val saved = listOf(OnchainSendInput(HASH, 1u))
        assertEquals(PaykitSavingsChoice(saved, sendMax = true, tags = listOf("lunch")), rails.onchainSavings)
        val attempt = requireNotNull(journal().attempt("attempt"))
        assertEquals(saved, attempt.coins)
        assertTrue(attempt.sendMax)
        assertEquals(listOf("lunch"), attempt.tags)
    }

    @Test
    fun `picked coins and a send of everything pay only from savings`() = runTest {
        val spending = spendingPlan(sats = 1_000uL, onchainFeeCapSats = 300uL)
        rails.plan = spending.copy(coins = listOf(OutPoint(HASH, 1u)))
        assertEquals(MethodOutcome.Failed, sut.pay(payment(onchain, ADDRESS, attemptId = "coins")))

        rails.plan = spending.copy(sendMax = true)
        assertEquals(
            MethodOutcome.Failed,
            sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE, attemptId = "max")),
        )

        rails.plan = savingsPlan().copy(coins = emptyList())
        assertEquals(MethodOutcome.Failed, sut.pay(payment(onchain, ADDRESS, attemptId = "none")))

        assertEquals(0, rails.onchainSends)
        assertEquals(0, rails.lightningSends)
    }

    @Test
    fun `a payment a hardware wallet signed is offered for the address and amount it pays, whatever savings hold`() {
        rails.spendable = PaykitSpendable(lightning = 0uL, onchain = 0uL)
        rails.plan = signedPlan(signedTransaction(SCRIPT to 1_000uL))
        val candidates = listOf(
            endpoint(0u, onchain, OTHER_ADDRESS),
            endpoint(1u, onchain, ADDRESS),
        )

        assertEquals(listOf(1u), sut.selectEndpoints(candidates, PaykitBitcoin.amount(1_000uL)).payable)

        rails.plan = signedPlan(signedTransaction(SCRIPT to 999uL))
        assertTrue(sut.selectEndpoints(candidates, PaykitBitcoin.amount(1_000uL)).payable.isEmpty())
    }

    @Test
    fun `a payment a hardware wallet signed is only broadcast, and kept in the attempt with its proof`() = runTest {
        val signed = signedTransaction(OTHER_SCRIPT to 5_000uL, SCRIPT to 1_000uL)
        rails.plan = signedPlan(signed)

        val outcome = assertIs<MethodOutcome.Paid>(sut.pay(payment(onchain, ADDRESS)))

        assertContentEquals(PaykitBitcoin.Proof.Onchain(SCRIPT, signed.txid).json, outcome.proofJson)
        assertEquals(listOf(signed), rails.signedSends)
        assertEquals(0, rails.onchainSends)
        assertEquals(signed, journal().attempt("attempt")?.signedTransaction)
    }

    @Test
    fun `a signed payment never handed over ends unpaid only if no server had it before`() = runTest {
        val signed = signedTransaction(SCRIPT to 1_000uL)
        for (kept in listOf(PaykitRailOnchainStatus.NoRecord, PaykitRailOnchainStatus.NeverSent)) {
            for (mayBeOut in listOf(true, false)) {
                val id = "attempt $kept $mayBeOut"
                journal.begin(signedAttempt(signed.copy(mayBeOut = mayBeOut), id)) { true }
                rails.onchainStatuses[id] = kept

                assertEquals(if (mayBeOut) MethodOutcome.Pending else MethodOutcome.Failed, sut.payment(id), id)
                journal.update(id) { it.copy(state = PaykitMethodAttempt.State.FAILED) }
            }
        }
    }

    @Test
    fun `a signed payment a server may have is held until the chain shows its end`() = runTest {
        val signed = signedTransaction(SCRIPT to 1_000uL).copy(mayBeOut = true)
        val ends = listOf(
            PaykitRailOnchainStatus.Pending to PaykitMethodAttempt.State.SUBMITTING,
            PaykitRailOnchainStatus.Sent(signed.txid) to PaykitMethodAttempt.State.PAID,
            PaykitRailOnchainStatus.Failed to PaykitMethodAttempt.State.FAILED,
        )
        for ((shown, state) in ends) {
            val id = "attempt $shown"
            journal.begin(signedAttempt(signed, id)) { true }
            rails.signedStatus = shown

            sut.payment(id)

            assertEquals(state, journal.attempt(id)?.state, "$shown")
            // The next one holds the same transaction alone.
            journal.update(id) { it.copy(state = PaykitMethodAttempt.State.FAILED) }
        }
    }

    @Test
    fun `a signed transaction pays only one of the attempts that hold it`() = runTest {
        val signed = signedTransaction(SCRIPT to 1_000uL).copy(mayBeOut = true)
        journal.begin(signedAttempt(signed, "first")) { true }
        journal.begin(signedAttempt(signed, "second")) { true }
        rails.signedStatus = PaykitRailOnchainStatus.Sent(signed.txid)

        assertEquals(MethodOutcome.Pending, sut.payment("second"))
        assertIs<MethodOutcome.Paid>(sut.payment("first"))
        assertEquals(MethodOutcome.Failed, sut.payment("second"))
    }

    @Test
    fun `a signed transaction that paid for an earlier attempt during its broadcast doesn't pay for this one`() =
        runTest {
            val signed = signedTransaction(SCRIPT to 1_000uL)
            journal.begin(signedAttempt(signed, "first")) { true }
            rails.plan = signedPlan(signed)
            rails.beforeCheck = { journal.markPaidOnchain("first", signed.txid) }

            assertEquals(MethodOutcome.Pending, sut.pay(payment(onchain, ADDRESS, attemptId = "second")))

            assertIs<MethodOutcome.Paid>(sut.payment("first"))
            assertEquals(MethodOutcome.Failed, sut.payment("second"))
        }

    @Test
    fun `a signed payment ends unpaid once the rail kept its transaction for another attempt`() = runTest {
        val signed = signedTransaction(SCRIPT to 1_000uL)
        journal.begin(signedAttempt(signed, "first")) { true }
        journal.begin(signedAttempt(signed, "second")) { true }
        rails.signedStatus = PaykitRailOnchainStatus.Sent(signed.txid)
        rails.onchainStatuses["first"] = PaykitRailOnchainStatus.Failed
        rails.onchainStatuses["second"] = PaykitRailOnchainStatus.Sent(signed.txid)

        assertEquals(MethodOutcome.Failed, sut.payment("first"))
        assertIs<MethodOutcome.Paid>(sut.payment("second"))
    }

    @Test
    fun `a late look-up of a failed signed payment leaves its transaction to the other attempt`() = runTest {
        val signed = signedTransaction(SCRIPT to 1_000uL).copy(mayBeOut = true)
        journal.begin(signedAttempt(signed, "first")) { true }
        journal.begin(signedAttempt(signed, "second")) { true }
        rails.signedStatus = PaykitRailOnchainStatus.Sent(signed.txid)
        rails.onSignedSend = {
            // While the chain is asked, the second claims the transaction and another look-up ends the first.
            rails.onSignedSend = {}
            rails.onchainStatuses["first"] = PaykitRailOnchainStatus.Failed
            rails.onchainStatuses["second"] = PaykitRailOnchainStatus.Sent(signed.txid)
            assertEquals(MethodOutcome.Failed, sut.payment("first"))
        }

        assertEquals(MethodOutcome.Pending, sut.payment("first"))

        assertEquals(MethodOutcome.Failed, sut.payment("first"))
        assertIs<MethodOutcome.Paid>(sut.payment("second"))
    }

    @Test
    fun `a signed payment a server may have had stays pending when this send stops`() = runTest {
        val signed = signedTransaction(SCRIPT to 1_000uL)
        rails.signedError = PaykitRailNotSent("no record")
        for (mayBeOut in listOf(true, false)) {
            rails.plan = signedPlan(signed.copy(mayBeOut = mayBeOut))

            val outcome = sut.pay(payment(onchain, ADDRESS, attemptId = "attempt $mayBeOut"))

            assertEquals(if (mayBeOut) MethodOutcome.Pending else MethodOutcome.Failed, outcome)
        }
    }

    private fun signedAttempt(signed: PaykitSignedTransaction, attemptId: String) = PaykitMethodAttempt(
        attemptId = attemptId,
        endpoint = onchain,
        payload = ADDRESS,
        amountValue = PaykitBitcoin.amount(1_000uL).value,
        rail = PaykitMethodAttempt.Rail.ONCHAIN,
        createdAtMs = 1L,
        signedTransaction = signed,
        isUnsent = true,
    )

    @Test
    fun `a signed transaction for another address, amount or id is not broadcast`() = runTest {
        val others = listOf(
            signedTransaction(OTHER_SCRIPT to 1_000uL),
            signedTransaction(SCRIPT to 999uL),
            signedTransaction(SCRIPT to 1_000uL, SCRIPT to 1uL),
            signedTransaction(SCRIPT to 1_000uL).copy(txid = TXID),
            signedTransaction(SCRIPT to 1_000uL).let { it.copy(bytes = it.bytes.dropLast(2)) },
        )

        others.forEachIndexed { index, signed ->
            rails.plan = signedPlan(signed)
            assertEquals(MethodOutcome.Failed, sut.pay(payment(onchain, ADDRESS, attemptId = "attempt$index")))
        }

        assertTrue(rails.signedSends.isEmpty())
    }

    @Test
    fun `an attempt is never broadcast with another signed transaction`() = runTest {
        val signed = signedTransaction(SCRIPT to 1_000uL)
        rails.signedError = PaykitRailInDoubt()
        rails.plan = signedPlan(signed)
        assertEquals(MethodOutcome.Pending, sut.pay(payment(onchain, ADDRESS)))

        rails.plan = signedPlan(signedTransaction(SCRIPT to 1_000uL, OTHER_SCRIPT to 1uL))
        assertEquals(MethodOutcome.Pending, sut.pay(payment(onchain, ADDRESS)))

        assertEquals(listOf(signed), rails.signedSends)
        assertEquals(signed, journal().attempt("attempt")?.signedTransaction)
        // After a restart the answer needs nothing but the attempt and the rail.
        rails.plan = null
        rails.onchainStatuses["attempt"] = PaykitRailOnchainStatus.Sent(signed.txid)
        assertIs<MethodOutcome.Paid>(method().payment("attempt"))
    }

    @Test
    fun `a preview offers every endpoint this wallet pays, also without the balance`() {
        rails.plan = null
        rails.preview = PaykitPreview()
        val candidates = listOf(
            endpoint(0u, onchain, ADDRESS),
            endpoint(1u, PaykitBitcoin.LIGHTNING_LNURL, "lnurl1"),
            endpoint(2u, PaykitBitcoin.LIGHTNING_BOLT11, INVOICE),
            endpoint(3u, "eur-sepa-iban", "DE00"),
            endpoint(4u, onchain, "no address"),
            endpoint(5u, PaykitUsdtProfile.IDENTIFIER, USDT_ADDRESS),
        )
        fun offered() = method(FakeUsdt()).selectEndpoints(candidates, PaykitBitcoin.amount(1_000uL))

        rails.spendable = PaykitSpendable(lightning = 1_000uL, onchain = 0uL)
        assertEquals(listOf(2u, 1u, 0u), offered().payable)

        rails.spendable = PaykitSpendable(lightning = 999uL, onchain = 0uL)
        assertEquals(listOf(0u, 2u, 1u), offered().payable)
        // A failure would keep Paykit from asking the payee for endpoints this wallet can pay.
        assertTrue(offered().undecided.isEmpty())
    }

    @Test
    fun `a preview puts usdt first for a usdt or dollar request its balance covers, else last`() {
        rails.plan = null
        rails.preview = PaykitPreview()
        rails.spendable = PaykitSpendable(lightning = 5_000uL, onchain = 0uL)
        rails.estimate = 5_000uL
        val usdt = FakeUsdt()
        val candidates = listOf(
            endpoint(0u, onchain, ADDRESS),
            endpoint(1u, PaykitBitcoin.LIGHTNING_BOLT11, INVOICE),
            endpoint(2u, PaykitUsdtProfile.IDENTIFIER, USDT_ADDRESS),
            endpoint(3u, PaykitUsdtProfile.IDENTIFIER, "no address"),
        )
        fun offered(amount: Amount) = method(usdt).selectEndpoints(candidates, amount).payable

        usdt.spendable = 5_000_000uL
        assertEquals(listOf(2u, 1u, 0u), offered(Amount("usd", "5.00")))
        assertEquals(listOf(2u), offered(PaykitUsdtProfile.amount(5_000_000uL)))

        usdt.spendable = 4_999_999uL
        assertEquals(listOf(1u, 0u, 2u), offered(Amount("usd", "5.00")))
        assertEquals(listOf(2u), offered(PaykitUsdtProfile.amount(5_000_000uL)))

        // Without a rate of its own the wallet can't tell whether spending covers it.
        rails.estimate = null
        assertEquals(listOf(0u, 1u, 2u), offered(Amount("eur", "5.00")))
    }

    @Test
    fun `a running preview pays nothing`() = runTest {
        rails.plan = null
        rails.preview = PaykitPreview()
        rails.spendable = PaykitSpendable(lightning = 5_000uL, onchain = 5_000uL)
        val usdt = FakeUsdt()

        listOf(
            payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE, attemptId = "lightning"),
            payment(onchain, ADDRESS, attemptId = "onchain"),
            usdtPayment("usdt"),
        ).forEach {
            assertFailsWith<MethodException.NotSubmitted>(it.attemptId) { method(usdt).pay(it) }
        }

        assertEquals(0, rails.lightningSends)
        assertEquals(0, rails.onchainSends)
        assertTrue(rails.signedSends.isEmpty())
        assertTrue(usdt.sent.isEmpty())
    }

    @Test
    fun `usdt is offered only on the rail the user chose with the fee cap covered`() {
        val usdt = FakeUsdt(spendable = 1_100_000uL)
        val sut = method(usdt)
        val candidates = listOf(endpoint(0u, PaykitUsdtProfile.IDENTIFIER, USDT_ADDRESS))
        val amount = PaykitUsdtProfile.amount(1_000_000uL)

        assertTrue(sut.selectEndpoints(candidates, amount).payable.isEmpty())
        rails.plan = usdtPlan(feeCap = 100_000uL)
        assertEquals(listOf(0u), sut.selectEndpoints(candidates, amount).payable)
        rails.plan = usdtPlan(feeCap = 100_001uL)
        assertTrue(sut.selectEndpoints(candidates, amount).payable.isEmpty())
        // A fee cap the amount can't be added to is refused, never wrapped round to a small sum.
        rails.plan = usdtPlan(feeCap = ULong.MAX_VALUE)
        assertTrue(method(FakeUsdt(spendable = ULong.MAX_VALUE)).selectEndpoints(candidates, amount).payable.isEmpty())
    }

    // Paykit names the sats the request asks for, and works out the USDT by its rate after this step.
    @Test
    fun `a request in bitcoin is paid in usdt only by a rate it agreed`() {
        val price = PaykitBitcoin.amount(1_500uL)
        val usdt = FakeUsdt(spendable = 1_000_020uL)
        val sut = method(usdt)
        rails.spendable = PaykitSpendable(lightning = 1_500uL, onchain = 1_500uL)
        val inUsdt = endpoint(0u, PaykitUsdtProfile.IDENTIFIER, USDT_ADDRESS)
        val candidates = listOf(inUsdt, candidate(1u, onchain), candidate(2u, PaykitBitcoin.LIGHTNING_BOLT11))

        rails.plan = null
        rails.preview = PaykitPreview()
        assertEquals(listOf(2u, 1u), sut.selectEndpoints(candidates, price).payable)
        assertTrue(sut.selectEndpoints(listOf(inUsdt), price).payable.isEmpty())

        rails.preview = PaykitPreview(hasRates = true)
        assertEquals(listOf(2u, 1u, 0u), sut.selectEndpoints(candidates, price).payable)
        assertEquals(listOf(0u), sut.selectEndpoints(listOf(inUsdt), price).payable)
        assertTrue(sut.selectEndpoints(candidates, PaykitBitcoin.amount(0uL)).payable.isEmpty())
        // Rates without one for USDT pay nothing in it.
        assertFailsWith<MethodException.NotSubmitted> {
            sut.transfer(PaykitUsdtProfile.IDENTIFIER, USDT_ADDRESS, price)
        }

        rails.preview = null
        rails.plan = usdtPlan(feeCap = 20uL)
        val covered = sut.selectEndpoints(candidates, price)
        assertEquals(listOf(0u), covered.payable)
        assertTrue(covered.undecided.isEmpty())

        usdt.spendable = 1_000_019uL
        val short = sut.selectEndpoints(candidates, price)
        assertTrue(short.payable.isEmpty())
        assertEquals(listOf(0u), short.undecided.map { it.id })

        usdt.spendable = 1_000_020uL
        rails.plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.ONCHAIN, amountSats = 1_500uL)
        assertEquals(listOf(1u), sut.selectEndpoints(candidates, price).payable)
        // Nobody approved an amount in USDT.
        rails.plan = null
        assertTrue(sut.selectEndpoints(listOf(inUsdt), price).undecided.isEmpty())
    }

    @Test
    fun `a request and a billing period are paid to a public endpoint only in USDT, which names its payer`() {
        val sut = method(FakeUsdt(spendable = 1_000_000uL))
        val identifiers = listOf(PaykitBitcoin.LIGHTNING_BOLT11, PaykitBitcoin.LIGHTNING_LNURL, onchain)
        rails.preview = PaykitPreview()
        for (paidFor in PaidFor.entries) {
            for (source in EndpointSource.entries) {
                val candidates = identifiers.mapIndexed { index, identifier -> candidate(index.toUInt(), identifier) }
                    .plus(endpoint(3u, PaykitUsdtProfile.IDENTIFIER, USDT_ADDRESS))
                    .map { it.copy(source = source, paidFor = paidFor) }
                val isUsdtOnly = source == EndpointSource.PUBLIC && paidFor != PaidFor.UNREQUESTED
                val payable = if (isUsdtOnly) listOf(3u) else listOf(0u, 1u, 2u, 3u)

                val selected = sut.selectEndpoints(candidates, Amount("usd", "0.01"))

                assertEquals(payable, selected.payable.sorted(), "$paidFor to $source")
                assertTrue(selected.undecided.isEmpty(), "$paidFor to $source")
            }
        }
    }

    @Test
    fun `no way to pay takes a payment of zero, whatever asset it is in`() {
        val sut = method(FakeUsdt(spendable = 1_000_000uL))
        val candidates = listOf(
            endpoint(0u, PaykitUsdtProfile.IDENTIFIER, USDT_ADDRESS),
            candidate(1u, PaykitBitcoin.LIGHTNING_BOLT11),
            candidate(2u, PaykitBitcoin.LIGHTNING_LNURL),
            candidate(3u, onchain),
        )
        val zeros = listOf(
            PaykitUsdtProfile.amount(0uL),
            PaykitBitcoin.amount(0uL),
            Amount("btc", "0.000"),
            Amount("usd", "0"),
            Amount("eur", "0.00"),
        )
        rails.plan = null
        for (preview in listOf(PaykitPreview(), null)) {
            rails.preview = preview
            for (amount in zeros) {
                val selected = sut.selectEndpoints(candidates, amount)
                assertTrue(selected.payable.isEmpty(), "$amount")
                assertTrue(selected.undecided.isEmpty(), "$amount")
            }
        }

        rails.preview = PaykitPreview()
        assertEquals(4, sut.selectEndpoints(candidates, Amount("usd", "0.01")).payable.size)
        // What a contact is asked about before the user enters an amount.
        assertEquals(listOf(0u), sut.selectEndpoints(candidates, PaykitUsdtProfile.amount(1uL)).payable)
        assertEquals(3, sut.selectEndpoints(candidates, PaykitBitcoin.amount(1uL)).payable.size)
    }

    @Test
    fun `a usdt payment sends the quote once and is paid with its proof once confirmed`() = runTest {
        val usdt = FakeUsdt()
        val sut = method(usdt)
        rails.plan = usdtPlan(feeCap = 100uL)
        val payment = usdtPayment("attempt")

        assertIs<MethodOutcome.Pending>(sut.pay(payment))
        assertEquals(listOf("attempt"), rails.begun)
        val sent = journal().attempt("attempt")
        assertEquals("quote", sent?.usdtTransferId)
        assertEquals(PAYER_ID to PAYEE_ID, sent?.usdtPayer to sent?.usdtPayee)
        usdt.transfer = PaykitUsdtTransfer(PaykitUsdtTransfer.Status.CONFIRMED, 7L)
        val paid = assertIs<MethodOutcome.Paid>(sut.pay(payment))

        assertEquals(listOf("quote"), usdt.sent)
        assertEquals(listOf(PAYER_ID to PAYEE_ID), usdt.signed)
        assertContentEquals(usdt.proof.json, paid.proofJson)
        assertEquals(7_000uL, paid.paidAtMs)
    }

    @Test
    fun `a usdt lookup while the pay sends answers pending without asking the rail`() = runTest {
        val usdt = FakeUsdt()
        val sut = method(usdt)
        rails.plan = usdtPlan(feeCap = 100uL)
        val payment = usdtPayment("attempt")
        var lookup: MethodOutcome? = null
        var isRailAsked = false
        usdt.transfer = null
        usdt.onTransfer = { isRailAsked = true }
        usdt.onSend = { lookup = sut.payment("attempt") }

        assertIs<MethodOutcome.Pending>(sut.pay(payment))

        // The rail may not know the transfer yet, so asking it could read a live send as never sent.
        assertEquals(MethodOutcome.Pending, lookup)
        assertFalse(isRailAsked)
        assertEquals(PaykitMethodAttempt.State.SUBMITTING, journal.attempt("attempt")?.state)
    }

    @Test
    fun `a lookup ends nothing when a whole pay ran between its sample and its read of the attempt`() = runTest {
        val usdt = FakeUsdt()
        val spied = spy(journal)
        val sut = PaykitWalletPaymentMethod(
            rails = rails,
            usdt = usdt,
            journal = spied,
            scope = scope,
            lightningWait = 50.milliseconds,
            lightningPoll = 10.milliseconds,
        )
        rails.plan = usdtPlan(feeCap = 100uL)
        val payment = usdtPayment("attempt")
        usdt.transfer = null
        var hasPaid = false
        // The pay saves its transfer ID, sends and ends after the lookup sampled the pays and before it reads.
        doAnswer {
            if (!hasPaid) {
                hasPaid = true
                runBlocking { sut.pay(payment) }
            }
            it.callRealMethod()
        }.whenever(spied).attempt("attempt")

        assertEquals(MethodOutcome.Pending, sut.payment("attempt"))
        assertEquals(listOf("quote"), usdt.sent)
        assertEquals(PaykitMethodAttempt.State.SUBMITTING, journal.attempt("attempt")?.state)
    }

    @Test
    fun `a fresh usdt attempt with USDT off is not sent, and a journaled one answers from the lookup`() = runTest {
        val usdt = FakeUsdt()
        var isUsdtOn = true
        val sut = method(usdt) { isUsdtOn }
        rails.plan = usdtPlan(feeCap = 100uL)
        val payment = usdtPayment("attempt")
        assertIs<MethodOutcome.Pending>(sut.pay(payment))

        isUsdtOn = false
        usdt.transfer = PaykitUsdtTransfer(PaykitUsdtTransfer.Status.CONFIRMED, 7L)
        assertIs<MethodOutcome.Paid>(sut.pay(payment))
        assertIs<MethodOutcome.Failed>(sut.pay(payment.copy(attemptId = "fresh")))

        assertEquals(listOf("quote"), usdt.sent)
        assertEquals(PaykitMethodAttempt.State.FAILED, journal.attempt("fresh")?.state)
    }

    @Test
    fun `a usdt payment whose payer or payee has no Pubky ID is refused before anything is sent`() = runTest {
        val usdt = FakeUsdt()
        val sut = method(usdt)
        rails.plan = usdtPlan(feeCap = 100uL)
        val payment = usdtPayment("attempt")
        val nameless = PAYER.copyOf(PAYER.size - 1)

        listOf(payment.copy(payer = nameless), payment.copy(payee = nameless)).forEach {
            assertFailsWith<MethodException.NotSubmitted> { sut.pay(it) }
        }

        assertTrue(usdt.sent.isEmpty())
        assertNull(journal.attempt("attempt"))
    }

    @Test
    fun `a usdt quote above the approved fee or to another address is not sent`() = runTest {
        val payment = usdtPayment("attempt")
        rails.plan = usdtPlan(feeCap = 99uL)
        val costly = FakeUsdt()
        assertIs<MethodOutcome.Failed>(method(costly).pay(payment))

        rails.plan = usdtPlan(feeCap = 100uL)
        val elsewhere = FakeUsdt(recipient = USDT_OWN)
        assertIs<MethodOutcome.Failed>(method(elsewhere).pay(payment.copy(attemptId = "other")))

        assertTrue(costly.sent.isEmpty())
        assertTrue(elsewhere.sent.isEmpty())
    }

    @Test
    fun `a usdt payment sends exactly the quote the user reviewed`() = runTest {
        val usdt = FakeUsdt()
        usdt.quotes["reviewed"] = usdt.quote(USDT_ADDRESS, 1_000_000uL).copy(id = "reviewed")
        rails.plan = usdtPlan(feeCap = 100uL).copy(usdtQuoteId = "reviewed")

        method(usdt).pay(usdtPayment("attempt"))

        assertEquals(listOf("reviewed"), usdt.sent)
        assertEquals("reviewed", journal().attempt("attempt")?.usdtQuoteId)
    }

    @Test
    fun `a reviewed usdt quote that is unknown, expired or for another payment sends nothing`() = runTest {
        val usdt = FakeUsdt()
        val quote = usdt.quote(USDT_ADDRESS, 1_000_000uL)
        usdt.quotes["expired"] = quote.copy(id = "expired", expiresAtSeconds = 1L)
        usdt.quotes["amount"] = quote.copy(id = "amount", units = 999_999uL)
        usdt.quotes["recipient"] = quote.copy(id = "recipient", recipient = USDT_OWN)
        usdt.quotes["fee"] = quote.copy(id = "fee", maximumFee = 101uL)

        listOf("unknown", "expired", "amount", "recipient", "fee").forEach {
            rails.plan = usdtPlan(feeCap = 100uL).copy(usdtQuoteId = it)
            assertEquals(MethodOutcome.Failed, method(usdt).pay(usdtPayment(it)), it)
        }

        assertTrue(usdt.sent.isEmpty())
    }

    @Test
    fun `a usdt proof is accepted only for this wallet's address, its identity, its payer and the full amount`() =
        runTest {
            val usdt = FakeUsdt()
            val sut = method(usdt)
            val proof = methodProof(
                PaykitUsdtProfile.IDENTIFIER,
                USDT_OWN,
                PaykitUsdtProfile.amount(1_000_000uL),
                "a",
                usdt.proof.json,
            )

            assertEquals(9_000uL, sut.verify(proof))
            assertEquals(9_000uL, sut.verify(proof.copy(payload = null)))
            assertNull(sut.verify(proof.copy(amount = PaykitUsdtProfile.amount(1_000_001uL))))
            assertNull(sut.verify(proof.copy(payload = USDT_ADDRESS)))
            // Someone else's transfer, and one made to another identity.
            assertNull(sut.verify(proof.copy(payer = PAYEE)))
            assertNull(sut.verify(proof.copy(payee = PAYER)))
        }

    @Test
    fun `a request or a period may be paid more in usdt, a payment without a request is exactly its amount`() =
        runTest {
            val usdt = FakeUsdt()
            val sut = method(usdt)
            fun proof(units: ULong, paidFor: PaidFor) = methodProof(
                PaykitUsdtProfile.IDENTIFIER,
                USDT_OWN,
                PaykitUsdtProfile.amount(units),
                "a",
                usdt.proof.json,
                paidFor,
            )

            for (paidFor in PaidFor.entries) {
                assertEquals(9_000uL, sut.verify(proof(1_000_000uL, paidFor)), "$paidFor")
                assertNull(sut.verify(proof(1_000_001uL, paidFor)), "$paidFor")
            }
            assertEquals(9_000uL, sut.verify(proof(999_999uL, PaidFor.REQUEST)))
            assertEquals(9_000uL, sut.verify(proof(999_999uL, PaidFor.BILLING_PERIOD)))
            assertNull(sut.verify(proof(999_999uL, PaidFor.UNREQUESTED)))
        }

    @Test
    fun `verify confirms no usdt payment of zero`() = runTest {
        val usdt = FakeUsdt()
        val sut = method(usdt)
        val nothing = PaykitUsdtProfile.amount(0uL)

        for (paidFor in PaidFor.entries) {
            for (sent in listOf(0uL, 1_000_000uL)) {
                usdt.verified = PaykitUsdtVerified("0xAB:17", USDT_OWN, sent, 9L)
                val proof =
                    methodProof(PaykitUsdtProfile.IDENTIFIER, USDT_OWN, nothing, "a", usdt.proof.json, paidFor)
                assertNull(sut.verify(proof), "$paidFor $sent")
            }
        }
    }

    @Test
    fun `only usdt says who paid, and that is who signed the proof`() = runTest {
        val sut = method(FakeUsdt())
        val stating = PaykitWalletPaymentMethod.endpoints(isUsdtEnabled = true).filter { it.statesPayer }
        val proof = methodProof(
            PaykitUsdtProfile.IDENTIFIER,
            USDT_OWN,
            PaykitUsdtProfile.amount(1_000_000uL),
            "a",
            FakeUsdt().proof.json,
            PaidFor.UNREQUESTED,
        )

        assertEquals(listOf(PaykitUsdtProfile.IDENTIFIER), stating.map { it.identifier })
        assertTrue(sut.paidBy(proof, PAYER))
        assertFalse(sut.paidBy(proof, PAYEE))
        // A refusal drops a proof for good, so an endpoint that doesn't show who paid never answers one.
        assertFailsWith<MethodException.Unknown> { sut.paidBy(onchainProof(ADDRESS), PAYER) }
    }

    @Test
    fun `a usdt proof is unproven while its transfer isn't found, and can't be checked while the chain is out`() =
        runTest {
            val usdt = FakeUsdt()
            val sut = method(usdt)
            val amount = PaykitUsdtProfile.amount(1_000_000uL)
            val proof = methodProof(PaykitUsdtProfile.IDENTIFIER, USDT_OWN, amount, "a", usdt.proof.json)

            usdt.verified = null
            assertNull(sut.verify(proof))

            usdt.readError = IllegalStateException("offline")
            assertFailsWith<MethodException.Unknown> { sut.verify(proof) }
        }

    @Test
    fun `every usdt transfer verified for an attempt is reported, whatever Paykit is answered`() = runTest {
        val usdt = FakeUsdt()
        val received = mutableListOf<Pair<String?, PaykitUsdtReceived>>()
        val sut = method(usdt, onUsdtReceived = { attemptId, proof, transfer ->
            assertContentEquals(PAYER, proof.payer)
            assertContentEquals(PAYEE, proof.payee)
            received += attemptId to transfer
        })
        val amount = PaykitUsdtProfile.amount(1_000_000uL)
        val proof = methodProof(PaykitUsdtProfile.IDENTIFIER, null, amount, "a", usdt.proof.json)

        usdt.verified = PaykitUsdtVerified("0xAB:17", USDT_OWN, 999_999uL, 9L)
        assertNull(sut.verify(proof))
        assertEquals("a" to PaykitUsdtReceived("0xab:17", 999_999uL, 9_000L), received.single())

        usdt.verified = PaykitUsdtVerified("0xAB:17", USDT_ADDRESS, 1_000_000uL, 9L)
        assertNull(sut.verify(proof))
        assertEquals(1, received.size)

        usdt.verified = PaykitUsdtVerified("0xAB:17", USDT_OWN, 1_000_000uL, 9L)
        assertEquals(9_000uL, sut.verify(proof))
        assertEquals("a" to PaykitUsdtReceived("0xab:17", 1_000_000uL, 9_000L), received.last())
    }

    @Test
    fun `verify tells what the payment it confirms is known by, and nothing while it confirms none`() = runTest {
        val usdt = FakeUsdt()
        val verified = mutableListOf<Triple<String, List<String>, PaykitUsdtReceived?>>()
        val sut = method(
            usdt,
            onVerified = { attemptId, payments, transfer -> verified += Triple(attemptId, payments, transfer) },
        )
        val amount = PaykitBitcoin.amount(1_000uL)
        val preimage = PaykitBitcoin.Proof.Lightning(PREIMAGE).json
        val lightning = methodProof(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE, amount, "lightning", preimage)
        fun usdtProof(units: ULong) =
            methodProof(PaykitUsdtProfile.IDENTIFIER, null, PaykitUsdtProfile.amount(units), "usdt", usdt.proof.json)

        assertNull(sut.verify(lightning))
        assertNull(sut.verify(onchainProof(ADDRESS)))
        assertNull(sut.verify(usdtProof(1_000_001uL)))
        assertTrue(verified.isEmpty())

        rails.received[HASH] = 3L
        rails.receivedOnchain[SCRIPT] = 1_000uL to PaykitOnchainReceived(3L, listOf(TXID))
        assertEquals(3uL, sut.verify(lightning))
        assertEquals(3uL, sut.verify(onchainProof(ADDRESS)))
        assertEquals(9_000uL, sut.verify(usdtProof(1_000_000uL)))
        assertEquals(
            listOf(
                Triple("lightning", listOf(HASH), null),
                Triple("a", listOf(TXID), null),
                Triple("usdt", listOf("0xab:17"), PaykitUsdtReceived("0xab:17", 1_000_000uL, 9_000L)),
            ),
            verified,
        )
    }

    @Test
    fun `a payment without a request is verified, but told for no attempt`() = runTest {
        val usdt = FakeUsdt()
        val verified = mutableListOf<String>()
        val transfers = mutableListOf<String?>()
        val sut = method(
            usdt,
            onUsdtReceived = { attemptId, _, _ -> transfers += attemptId },
            onVerified = { attemptId, _, _ -> verified += attemptId },
        )
        rails.received[HASH] = 3L
        rails.receivedOnchain[SCRIPT] = 1_000uL to PaykitOnchainReceived(3L, listOf(TXID))
        val sats = PaykitBitcoin.amount(1_000uL)
        val units = PaykitUsdtProfile.amount(1_000_000uL)
        val preimage = PaykitBitcoin.Proof.Lightning(PREIMAGE).json
        val script = PaykitBitcoin.Proof.Onchain(SCRIPT).json
        fun proofs(paidFor: PaidFor) = listOf(
            methodProof(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE, sats, "lightning", preimage, paidFor),
            methodProof(onchain, ADDRESS, sats, "onchain", script, paidFor),
            methodProof(PaykitUsdtProfile.IDENTIFIER, null, units, "usdt", usdt.proof.json, paidFor),
        )

        assertEquals(listOf<ULong?>(3uL, 3uL, 9_000uL), proofs(PaidFor.UNREQUESTED).map { sut.verify(it) })
        assertTrue(verified.isEmpty())
        assertEquals(listOf<String?>(null), transfers)

        assertEquals(listOf<ULong?>(3uL, 3uL, 9_000uL), proofs(PaidFor.REQUEST).map { sut.verify(it) })
        assertEquals(listOf("lightning", "onchain", "usdt"), verified)
        assertEquals(listOf(null, "usdt"), transfers)
    }

    @Test
    fun `a usdt transfer recorded before v0 2 pays nothing, and any other pays its request each time`() =
        runTest {
            val usdt = FakeUsdt()
            val verified = mutableListOf<String>()
            val told = mutableListOf<String?>()
            val recorded = mutableSetOf("42161:$USDT_HASH:1")
            val sut = method(
                usdt,
                onUsdtReceived = { attemptId, _, _ -> told += attemptId },
                onVerified = { attemptId, _, _ -> verified += attemptId },
                usdtRecordedBefore = { recorded },
            )
            fun proof(paidFor: PaidFor) = methodProof(
                PaykitUsdtProfile.IDENTIFIER,
                null,
                PaykitUsdtProfile.amount(1_000_000uL),
                "a",
                usdt.proof.json,
                paidFor,
            )

            PaidFor.entries.forEach { assertNull(sut.verify(proof(it)), "$it") }
            assertTrue(verified.isEmpty())
            assertTrue(told.isEmpty(), "It would show with the new request")

            // Another transfer of the same transaction.
            recorded.clear()
            recorded += "42161:$USDT_HASH:2"
            repeat(2) { assertEquals(9_000uL, sut.verify(proof(PaidFor.REQUEST))) }
            assertEquals(listOf("a", "a"), verified)
        }

    @Test
    fun `a usdt transfer is neither confirmed nor refused while nobody knows what v0 1 recorded`() = runTest {
        val usdt = FakeUsdt()
        val verified = mutableListOf<String>()
        val told = mutableListOf<String?>()
        var isCaptured = false
        val sut = method(
            usdt,
            onUsdtReceived = { attemptId, _, _ -> told += attemptId },
            onVerified = { attemptId, _, _ -> verified += attemptId },
            usdtRecordedBefore = {
                check(isCaptured) { "not captured yet" }
                emptySet()
            },
        )
        val amount = PaykitUsdtProfile.amount(1_000_000uL)
        val proof = methodProof(PaykitUsdtProfile.IDENTIFIER, null, amount, "a", usdt.proof.json)

        assertFailsWith<MethodException.Unknown> { sut.verify(proof) }
        assertTrue(verified.isEmpty())
        assertTrue(told.isEmpty())

        isCaptured = true
        assertEquals(9_000uL, sut.verify(proof))
        assertEquals(listOf<String?>("a"), told)
    }

    @Test
    fun `a report of a received usdt transfer that fails changes no answer`() = runTest {
        val usdt = FakeUsdt()
        val sut = method(usdt, onUsdtReceived = { _, _, _ -> error("full disk") })
        fun proof(units: ULong) =
            methodProof(PaykitUsdtProfile.IDENTIFIER, null, PaykitUsdtProfile.amount(units), "a", usdt.proof.json)

        assertEquals(9_000uL, sut.verify(proof(1_000_000uL)))
        assertNull(sut.verify(proof(1_000_001uL)))
    }

    @Test
    fun `a usdt payment transfers exactly the amount it reports`() = runTest {
        val usdt = FakeUsdt()
        rails.plan = usdtPlan(feeCap = 100uL)

        listOf(999_999uL, 1_000_001uL).forEach { units ->
            usdt.quotedUnits = units
            assertEquals(MethodOutcome.Failed, method(usdt).pay(usdtPayment("quoted $units")))
        }
        assertTrue(usdt.sent.isEmpty())

        usdt.quotedUnits = 1_000_000uL
        assertEquals(MethodOutcome.Pending, method(usdt).pay(usdtPayment("attempt")))
        assertEquals(listOf("quote"), usdt.sent)
    }

    private fun lnurlPlan(sats: ULong) =
        spendingPlan(sats = sats, onchainFeeCapSats = null).copy(lnurlInvoice = INVOICE)

    @Test
    fun `a usdt payment isn't submitted once its request or its quote ended while the transfer was prepared`() =
        runTest {
            var now = Instant.fromEpochSeconds(1_800_000_000)
            val clock = object : Clock { override fun now() = now }
            val start = now
            val usdt = FakeUsdt(clock = clock)
            val sut = method(usdt, clock = clock)
            suspend fun pay(attemptId: String, requestEnds: Duration?, quoteEnds: Duration): MethodOutcome {
                now = start
                usdt.quoteExpiresAt = start + quoteEnds
                usdt.onSend = { now += 10.seconds }
                val request = PaykitReviewedRequest(
                    "request",
                    requestEnds?.let { (start + it).toEpochMilliseconds() },
                    clock,
                )
                rails.plan = usdtPlan(feeCap = 100uL).copy(request = request)
                return sut.pay(usdtPayment(attemptId))
            }

            assertEquals(MethodOutcome.Failed, pay("request ended", requestEnds = 9.seconds, quoteEnds = 120.seconds))
            assertEquals(PaykitPaymentFailure.REQUEST_EXPIRED, journal.attempt("request ended")?.failure)
            assertEquals(MethodOutcome.Failed, pay("quote ended", requestEnds = null, quoteEnds = 9.seconds))
            assertEquals(PaykitPaymentFailure.USDT_QUOTE_EXPIRED, journal.attempt("quote ended")?.failure)
            assertTrue(usdt.sent.isEmpty())

            assertEquals(MethodOutcome.Pending, pay("in time", requestEnds = 10.seconds, quoteEnds = 10.seconds))
            assertEquals(listOf("quote"), usdt.sent)
        }

    // What the last run left open, each as its rail would end it if it was asked: a Lightning send that never left and
    // one that failed, an on-chain send that never left and a USDT transfer Core doesn't have.
    private fun leaveAttemptsOpen(): List<PaykitMethodAttempt> {
        fun attempt(id: String, endpoint: String, payload: String, rail: PaykitMethodAttempt.Rail) =
            PaykitMethodAttempt(id, endpoint, payload, PaykitBitcoin.amount(1_000uL).value, rail, createdAtMs = 1L)

        val open = listOf(
            attempt("unsent", PaykitBitcoin.LIGHTNING_BOLT11, "other", PaykitMethodAttempt.Rail.LIGHTNING),
            attempt("lightning", PaykitBitcoin.LIGHTNING_BOLT11, INVOICE, PaykitMethodAttempt.Rail.LIGHTNING)
                .copy(bolt11 = INVOICE, paymentHash = HASH, lightningRail = LightningRail.Ldk),
            attempt("onchain", onchain, ADDRESS, PaykitMethodAttempt.Rail.ONCHAIN),
            attempt("usdt", PaykitUsdtProfile.IDENTIFIER, USDT_ADDRESS, PaykitMethodAttempt.Rail.USDT)
                .copy(amountValue = PaykitUsdtProfile.amount(1_000_000uL).value, usdtTransferId = "quote"),
        )
        open.forEach { journal.begin(it) }
        rails.lightning = PaykitRailPayment(PaykitRailPayment.Status.FAILED, null, 5L)
        rails.onchainStatuses["onchain"] = PaykitRailOnchainStatus.NeverSent
        return open
    }

    private fun handedOver(attempt: PaykitMethodAttempt) = if (attempt.rail == PaykitMethodAttempt.Rail.USDT) {
        usdtPayment(attempt.attemptId)
    } else {
        payment(attempt.endpoint, attempt.payload, attemptId = attempt.attemptId)
    }

    // As after a restart: the journal is read again from its file.
    private fun coldStart(usdt: PaykitUsdtRail): PaykitWalletPaymentMethod {
        journal = journal()
        return method(usdt)
    }

    @Test
    fun `while the node never starts no attempt of the last run ends, nor is one paid again`() = runTest {
        val open = leaveAttemptsOpen()
        val saved = file.readText()
        val usdt = FakeUsdt().apply { transfer = null }
        rails.nodeRuns = false
        val sut = coldStart(usdt)

        open.forEach {
            assertFailsWith<MethodException.Unknown>(it.attemptId) { sut.payment(it.attemptId) }
            // It may have gone out, so nothing is said to be unsent.
            assertFailsWith<MethodException.Unknown>(it.attemptId) { sut.pay(handedOver(it)) }
        }
        // Not found would let Paykit pay it anew.
        assertFailsWith<MethodException.Unknown> { sut.payment("restored") }

        assertEquals(saved, file.readText())
        assertEquals(0, rails.lightningSends + rails.onchainSends + usdt.sent.size)
    }

    @Test
    fun `a new payment is refused before anything is saved while the node is off`() = runTest {
        val usdt = FakeUsdt(spendable = 9_000_000uL)
        rails.spendable = PaykitSpendable(lightning = 9_000uL, onchain = 9_000uL)
        rails.nodeRuns = false
        val sut = method(usdt)
        val payments = listOf(
            PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 1_000uL) to
                payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE),
            savingsPlan() to payment(onchain, ADDRESS),
            usdtPlan(feeCap = 100uL) to usdtPayment("attempt"),
        )

        payments.forEach { (plan, payment) ->
            rails.plan = plan
            val candidates = listOf(endpoint(1u, payment.endpoint, payment.payload))
            val selected = sut.selectEndpoints(candidates, payment.amount)
            assertTrue(selected.payable.isEmpty(), payment.endpoint)
            assertIs<MethodException.NotSubmitted>(selected.undecided.single().error, payment.endpoint)
            assertFailsWith<MethodException.NotSubmitted>(payment.endpoint) { sut.pay(payment) }
        }

        assertFalse(file.exists(), "Nothing is saved")
        assertTrue(rails.begun.isEmpty(), "The plan isn't taken, so the user can pay once the node runs")
        assertEquals(0, rails.lightningSends + rails.onchainSends + usdt.sent.size)
    }

    @Test
    fun `a payment handed over with the node off and an unreadable journal is unknown`() = runTest {
        rails.nodeRuns = false
        journal = spy(journal).also { doThrow(IllegalStateException("disk full")).whenever(it).attempt("attempt") }

        assertFailsWith<MethodException.Unknown> { method().pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)) }
    }

    @Test
    fun `a request is still previewed while the node is off`() {
        rails.nodeRuns = false
        rails.preview = PaykitPreview()
        val candidates = listOf(candidate(1u, PaykitBitcoin.LIGHTNING_BOLT11), candidate(2u, onchain))

        val selected = sut.selectEndpoints(candidates, PaykitBitcoin.amount(1_000uL))

        assertEquals(setOf(1u, 2u), selected.payable.toSet())
        assertTrue(selected.undecided.isEmpty())
    }

    @Test
    fun `a node that starts late settles the open attempts in the same wallet`() = runTest {
        val open = leaveAttemptsOpen()
        val usdt = FakeUsdt().apply { transfer = null }
        rails.nodeRuns = false
        val sut = coldStart(usdt)
        open.forEach { assertFailsWith<MethodException.Unknown> { sut.payment(it.attemptId) } }

        rails.nodeRuns = true

        // The rails can tell now.
        open.forEach { assertEquals(MethodOutcome.Failed, sut.payment(it.attemptId), it.attemptId) }
        assertNull(sut.payment("restored"))
        assertEquals(0, rails.lightningSends + rails.onchainSends + usdt.sent.size)
    }

    @Test
    fun `a node that stops while a lookup reads its rail ends no attempt`() = runTest {
        leaveAttemptsOpen()
        val usdt = FakeUsdt().apply { transfer = null }
        val saved = file.readText()
        val sut = coldStart(usdt)
        rails.onRead = { rails.nodeRuns = false }
        usdt.onTransfer = { rails.nodeRuns = false }

        // The rails said failed and unsent, but may have read a node that was stopping.
        listOf("lightning", "onchain", "usdt").forEach {
            rails.nodeRuns = true
            assertEquals(MethodOutcome.Pending, sut.payment(it), it)
        }
        assertEquals(saved, file.readText())
    }

    @Test
    fun `a node that stops in the middle of a payment leaves it open, and it is sent once`() = runTest {
        rails.lightning = PaykitRailPayment(PaykitRailPayment.Status.FAILED, null, 5L)
        rails.onPay = { rails.nodeRuns = false }
        val payment = payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)

        assertEquals(MethodOutcome.Pending, sut.pay(payment))
        assertFailsWith<MethodException.Unknown> { sut.pay(payment) }
        assertFailsWith<MethodException.Unknown> { sut.payment("attempt") }
        assertEquals(PaykitMethodAttempt.State.SUBMITTING, journal.attempt("attempt")?.state)

        rails.nodeRuns = true
        rails.lightning = PaykitRailPayment(PaykitRailPayment.Status.SUCCEEDED, PREIMAGE, 5L)
        assertIs<MethodOutcome.Paid>(sut.payment("attempt"))
        assertEquals(1, rails.lightningSends)
    }

    /** The node starts, and Spark alone can pay the request the user reviewed. */
    private fun startWithSparkAlone(request: PaykitReviewedRequest? = PaykitReviewedRequest("request", null)) {
        rails.nodeRuns = false
        rails.paidBySparkAlone = setOf(INVOICE)
        rails.lightningRail = LightningRail.Spark
        rails.plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 1_000uL, request = request)
    }

    private val paidBySpark = PaykitRailPayment(PaykitRailPayment.Status.SUCCEEDED, PREIMAGE, 5L)

    @Test
    fun `while the node is off a request goes only to the invoices spark alone can pay`() {
        startWithSparkAlone()
        rails.plan = spendingPlan(sats = 1_000uL, onchainFeeCapSats = 300uL)
            .copy(request = PaykitReviewedRequest("request", null))
        val candidates = listOf(
            endpoint(0u, PaykitBitcoin.LIGHTNING_BOLT11, INVOICE),
            endpoint(1u, PaykitBitcoin.LIGHTNING_BOLT11, "paid by the node before"),
            endpoint(2u, PaykitBitcoin.LIGHTNING_LNURL, INVOICE),
            endpoint(3u, onchain, ADDRESS),
        )

        val selected = sut.selectEndpoints(candidates, PaykitBitcoin.amount(1_000uL))

        assertEquals(listOf(0u), selected.payable)
        assertEquals(listOf(1u, 2u, 3u), selected.undecided.map { it.id })
    }

    @Test
    fun `spark alone pays a request before the node runs, once`() = runTest {
        startWithSparkAlone()
        rails.onPay = { rails.lightning = paidBySpark }
        val payment = payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)

        assertIs<MethodOutcome.Paid>(sut.pay(payment))

        assertEquals(PaykitMethodAttempt.State.PAID, journal.attempt("attempt")?.state)
        assertIs<MethodOutcome.Paid>(sut.pay(payment))
        assertIs<MethodOutcome.Paid>(sut.payment("attempt"))
        assertEquals(listOf(true), rails.sparkOnly)
        assertEquals(1, rails.lightningSends)
    }

    @Test
    fun `a node that comes up around spark's payment leaves it at the one`() = runTest {
        val moments = listOf<(suspend () -> Unit) -> Unit>(
            { rails.onLightning = it },
            { rails.beforeCheck = it },
            { rails.onPay = it },
            { rails.onRead = it },
        )
        moments.forEachIndexed { index, on ->
            startWithSparkAlone()
            rails.onLightning = {}
            rails.beforeCheck = {}
            rails.onPay = {}
            rails.onRead = {}
            on { rails.nodeRuns = true }
            rails.lightning = paidBySpark
            journal = PaykitMethodJournal(
                PaykitJsonFile(File(folder.root, "$index.json"), ListSerializer(PaykitMethodAttempt.serializer())) {
                    emptyList()
                },
            )

            assertIs<MethodOutcome.Paid>(method().pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)), "$index")

            assertEquals(index + 1, rails.lightningSends)
            assertTrue(rails.sparkOnly.all { it }, "The node was asked to pay")
        }
    }

    @Test
    fun `spark alone pays nothing but the invoice of a request`() = runTest {
        val request = PaykitReviewedRequest("request", null)
        val lightning = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 1_000uL, request = request)
        val invoice = payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)
        val cases = mapOf(
            "a contact without a request" to (lightning.copy(request = null) to invoice),
            "coins picked in savings" to (lightning.copy(coins = listOf(OutPoint(TXID, 0u))) to invoice),
            "an lnurl" to (
                lightning.copy(lnurlInvoice = INVOICE) to payment(PaykitBitcoin.LIGHTNING_LNURL, INVOICE)
                ),
            "savings" to (savingsPlan("request") to payment(onchain, ADDRESS)),
            "an address paid from spending" to (
                PaykitPaymentPlan(
                    rail = PaykitMethodAttempt.Rail.ONCHAIN,
                    amountSats = 1_000uL,
                    viaSpending = true,
                    spendingFeeCapSats = 300uL,
                    request = request,
                ) to payment(onchain, ADDRESS)
                ),
            "an invoice it can't pay" to (lightning to payment(PaykitBitcoin.LIGHTNING_BOLT11, "another")),
        )

        for ((case, reviewed) in cases) {
            val (plan, payment) = reviewed
            startWithSparkAlone()
            rails.plan = plan.copy(destination = destination(payment))
            val candidates = listOf(endpoint(1u, payment.endpoint, payment.payload))

            assertTrue(sut.selectEndpoints(candidates, payment.amount).payable.isEmpty(), case)
            assertFailsWith<MethodException.NotSubmitted>(case) { sut.pay(payment) }
        }

        assertFalse(file.exists(), "Nothing is saved")
        assertTrue(rails.begun.isEmpty(), "The plan isn't taken, so the user can pay once the node runs")
        assertEquals(0, rails.lightningSends + rails.onchainSends)
    }

    @Test
    fun `a payment spark alone can't make after all ends as not sent`() = runTest {
        startWithSparkAlone()
        rails.isRefusedBeforeSubmit = true
        rails.payError = PaykitRailNotSent("refused")

        assertEquals(MethodOutcome.Failed, sut.pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)))

        assertEquals(PaykitMethodAttempt.State.FAILED, journal.attempt("attempt")?.state)
        assertEquals(listOf(true), rails.sparkOnly)
        assertEquals(0, rails.lightningSends)
    }

    @Test
    fun `a payment handed to spark before the app ended isn't made again, and ends as paid without the node`() =
        runTest {
            startWithSparkAlone()
            rails.payError = IllegalStateException("the app ended")
            val payment = payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)
            assertFailsWith<MethodException.Unknown> { sut.pay(payment) }
            rails.payError = null

            val reopened = coldStart(FakeUsdt())
            assertFailsWith<MethodException.Unknown> { reopened.pay(payment) }
            rails.lightning = PaykitRailPayment(PaykitRailPayment.Status.PENDING, null, null)
            assertFailsWith<MethodException.Unknown> { reopened.payment("attempt") }
            assertEquals(PaykitMethodAttempt.State.SUBMITTING, journal.attempt("attempt")?.state)

            rails.lightning = paidBySpark
            assertIs<MethodOutcome.Paid>(reopened.payment("attempt"))
            assertIs<MethodOutcome.Paid>(reopened.pay(payment))
            assertEquals(1, rails.lightningSends)
        }

    @Test
    fun `an invoice another open attempt may pay isn't paid by spark alone too`() = runTest {
        for (rail in LightningRail.entries) {
            journal = PaykitMethodJournal(
                PaykitJsonFile(File(folder.root, "$rail.json"), ListSerializer(PaykitMethodAttempt.serializer())) {
                    listOf(lightningAttempt("earlier", rail))
                },
            )
            startWithSparkAlone()

            assertEquals(MethodOutcome.Failed, method().pay(payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE)))

            assertEquals(PaykitMethodAttempt.State.SUBMITTING, journal.attempt("earlier")?.state)
            assertEquals(0, rails.lightningSends)
        }
    }

    @Test
    fun `a request whose payment failed on the node is paid again by spark alone only by the check for that`() =
        runTest {
            journal.begin(lightningAttempt("first", LightningRail.Ldk, PaykitMethodAttempt.State.FAILED))
            startWithSparkAlone()
            rails.lightning = paidBySpark
            val again = payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE, attemptId = "again")
            val saved = file.readText()

            // The node may have paid the invoice, as far as can be told without it.
            rails.paidBySparkAlone = emptySet()
            assertFailsWith<MethodException.NotSubmitted> { sut.pay(again) }
            assertEquals(saved, file.readText())
            assertEquals(0, rails.lightningSends)

            startWithSparkAlone()
            assertIs<MethodOutcome.Paid>(sut.pay(again))
            assertEquals(listOf(true), rails.sparkOnly)
            assertEquals(1, rails.lightningSends)
            assertEquals(PaykitMethodAttempt.State.FAILED, journal.attempt("first")?.state)
        }

    private fun lightningAttempt(
        id: String,
        rail: LightningRail?,
        state: PaykitMethodAttempt.State = PaykitMethodAttempt.State.SUBMITTING,
    ) = PaykitMethodAttempt(
        attemptId = id,
        endpoint = PaykitBitcoin.LIGHTNING_BOLT11,
        payload = INVOICE,
        amountValue = PaykitBitcoin.amount(1_000uL).value,
        rail = PaykitMethodAttempt.Rail.LIGHTNING,
        state = state,
        createdAtMs = 1L,
        bolt11 = INVOICE,
        paymentHash = HASH,
        lightningRail = rail,
        preimage = PREIMAGE.takeIf { state == PaykitMethodAttempt.State.PAID },
    )

    @Test
    fun `an attempt the journal holds as ended needs no node, nor any rail`() = runTest {
        journal.begin(lightningAttempt("paid", LightningRail.Ldk, PaykitMethodAttempt.State.PAID))
        journal.begin(lightningAttempt("failed", LightningRail.Ldk, PaykitMethodAttempt.State.FAILED))
        val saved = file.readText()
        rails.nodeRuns = false
        var reads = 0
        rails.onRead = { reads++ }
        val sut = coldStart(FakeUsdt())

        assertIs<MethodOutcome.Paid>(sut.payment("paid"))
        assertEquals(MethodOutcome.Failed, sut.payment("failed"))

        assertEquals(saved, file.readText())
        assertEquals(0, reads)
    }

    @Test
    fun `without the node only spark's own success ends an open attempt`() = runTest {
        journal.begin(lightningAttempt("node", LightningRail.Ldk))
        journal.begin(lightningAttempt("unknown", rail = null))
        journal.begin(lightningAttempt("unsent", LightningRail.Spark).copy(paymentHash = null, lightningRail = null))
        journal.begin(lightningAttempt("spark", LightningRail.Spark))
        val saved = file.readText()
        rails.nodeRuns = false
        val sut = coldStart(FakeUsdt())
        val shown = listOf(
            null,
            PaykitRailPayment(PaykitRailPayment.Status.PENDING, null, null),
            PaykitRailPayment(PaykitRailPayment.Status.FAILED, null, 5L, rail = LightningRail.Spark),
            paidBySpark.copy(preimage = null),
            paidBySpark.copy(preimage = LATER_PREIMAGE),
        )

        for (payment in shown) {
            rails.lightning = payment
            assertFailsWith<MethodException.Unknown>("$payment") { sut.payment("spark") }
        }
        rails.lightning = paidBySpark
        listOf("node", "unknown", "unsent", "missing").forEach {
            assertFailsWith<MethodException.Unknown>(it) { sut.payment(it) }
        }
        assertEquals(saved, file.readText())

        assertIs<MethodOutcome.Paid>(sut.payment("spark"))
    }

    @Test
    fun `a journal that can't be read tells nothing while the node is off`() = runTest {
        rails.nodeRuns = false
        journal = spy(journal).also { doThrow(IllegalStateException("disk full")).whenever(it).attempt("attempt") }

        assertFailsWith<MethodException.Unknown> { method().payment("attempt") }
    }

    @Test
    fun `a running node whose payments can't be read ends no attempt`() = runTest {
        leaveAttemptsOpen()
        val usdt = FakeUsdt().apply { onTransfer = { throw PaykitRailUnavailable() } }
        val saved = file.readText()
        val sut = coldStart(usdt)
        rails.onRead = { throw PaykitRailUnavailable() }

        listOf("lightning", "onchain", "usdt").forEach {
            assertEquals(MethodOutcome.Pending, sut.payment(it), it)
        }
        assertEquals(saved, file.readText())
    }

    private fun savingsPlan(paysFor: String? = null) = PaykitPaymentPlan(
        rail = PaykitMethodAttempt.Rail.ONCHAIN,
        amountSats = 1_000uL,
        satsPerVbyte = 7u,
        request = paysFor?.let { PaykitReviewedRequest(it, expiresAtMs = null) },
    )

    private suspend fun payAddress(attemptId: String, paysFor: String?): MethodOutcome {
        rails.plan = savingsPlan(paysFor)
        return sut.pay(payment(onchain, ADDRESS, attemptId = attemptId))
    }

    private fun reviewedPayments() = listOf(
        lnurlPlan(sats = 1_000uL) to payment(PaykitBitcoin.LIGHTNING_LNURL, "lnurl1payee", attemptId = "lnurl"),
        spendingPlan(sats = 1_000uL, onchainFeeCapSats = null) to
            payment(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE, attemptId = "invoice"),
        savingsPlan() to payment(onchain, ADDRESS, attemptId = "savings"),
        signedPlan(signedTransaction(SCRIPT to 1_000uL)) to payment(onchain, ADDRESS, attemptId = "hardware"),
        usdtPlan(feeCap = 100uL) to usdtPayment("usdt"),
    )

    private fun signedPlan(signed: PaykitSignedTransaction) =
        PaykitPaymentPlan(PaykitMethodAttempt.Rail.ONCHAIN, amountSats = 1_000uL, signedTransaction = signed)

    private fun clockOf(scheduler: TestCoroutineScheduler) = object : Clock {
        override fun now() = Instant.fromEpochMilliseconds(scheduler.currentTime)
    }

    private fun usdtPayment(attemptId: String) =
        methodPayment(PaykitUsdtProfile.IDENTIFIER, USDT_ADDRESS, PaykitUsdtProfile.amount(1_000_000uL), attemptId)

    private fun usdtPlan(feeCap: ULong) = PaykitPaymentPlan(
        rail = PaykitMethodAttempt.Rail.USDT,
        usdtUnits = 1_000_000uL,
        usdtFeeCap = feeCap,
    )

    private class FakeUsdt(
        var spendable: ULong? = null,
        private val recipient: String = USDT_ADDRESS,
        private val clock: Clock = Clock.System,
    ) : PaykitUsdtRail {
        val sent = mutableListOf<String>()
        val signed = mutableListOf<Pair<String, String>>()
        val quotes = mutableMapOf<String, PaykitUsdtQuote>()
        var transfer: PaykitUsdtTransfer? = PaykitUsdtTransfer(PaykitUsdtTransfer.Status.PENDING, 0L)
        var onSend: suspend () -> Unit = {}
        var beforeCheck: suspend () -> Unit = {}
        var onTransfer: suspend (String) -> Unit = {}
        var onProof: suspend () -> Unit = {}
        val proof = PaykitUsdtProfile.Proof("42161", USDT_HASH, "1", "0x" + "ab".repeat(65))
        var quotedUnits: ULong? = null
        var quoteExpiresAt = Instant.DISTANT_FUTURE
        var verified: PaykitUsdtVerified? = PaykitUsdtVerified("0xAB:17", USDT_OWN, 1_000_000uL, 9L)
        var readError: Throwable? = null

        override fun spendableUnits() = spendable
        override suspend fun ownAddress() = USDT_OWN
        override suspend fun quote(recipient: String, units: ULong) = PaykitUsdtQuote(
            id = "quote",
            units = quotedUnits ?: units,
            maximumFee = 100uL,
            recipient = this.recipient,
            isArbitrum = true,
            expiresAtSeconds = quoteExpiresAt.epochSeconds,
        )

        override suspend fun quoted(quoteId: String) = quotes[quoteId]

        override suspend fun send(quoteId: String, deadline: Instant, beforeSubmit: () -> Unit) {
            beforeCheck()
            beforeSubmit()
            onSend()
            if (clock.now() > deadline) throw PaykitRailNotSent("late", PaykitPaymentFailure.USDT_QUOTE_EXPIRED)
            sent += quoteId
        }

        override suspend fun transfer(id: String): PaykitUsdtTransfer? {
            onTransfer(id)
            return transfer
        }

        override suspend fun proof(transferId: String, payer: String, payee: String): PaykitUsdtProfile.Proof {
            onProof()
            signed += payer to payee
            return proof
        }

        override suspend fun verify(
            payer: String,
            payee: String,
            proof: PaykitUsdtProfile.Proof,
        ): PaykitUsdtVerified? {
            readError?.let { throw it }
            return verified.takeIf { payer == PAYER_ID && payee == PAYEE_ID }
        }
    }

    private class FakeRails : PaykitPaymentRails {
        var nodeRuns = true

        /** The invoices Spark alone can pay while the node is off. */
        var paidBySparkAlone = emptySet<String>()
        var spendable = PaykitSpendable(0uL, 0uL)
        var preview: PaykitPreview? = null
        var estimate: ULong? = null
        var plan: PaykitPaymentPlan? = spendingPlan(sats = 1_000uL, onchainFeeCapSats = 300uL)

        /** Where the plan pays, unless it says so itself or is an allowance's. */
        var reviewed: PaykitDestination? = null
        var hash: String? = HASH

        /** Of the invoices that have another one than [hash]. */
        val hashes = mutableMapOf<String, String>()
        var lightning: PaykitRailPayment? = null
        var lightningRail = LightningRail.Ldk
        var nodeRecordMs: Long? = null
        var listsSparkPayments = true

        /** What the wallet knows of a payment of an invoice, whatever it was made for. */
        var onEarlierSend: suspend (String) -> PaykitRailPayment.Status? = { null }
        val invoiceRefusals = mutableMapOf<String, PaykitPaymentFailure>()
        val invoiceMsats = mutableMapOf<String, ULong>()
        var payError: Throwable? = null
        var isRefusedBeforeSubmit = false
        var onchainError: Throwable? = null
        var onPay: suspend () -> Unit = {}
        var lnurlAsked: Pair<String, ULong>? = null
        var lightningTags = emptyList<String>()
        val begun = mutableListOf<String>()
        var isLeaving = true
        var lightningSends = 0
        val lightningFeeCaps = mutableListOf<ULong?>()
        val sparkOnly = mutableListOf<Boolean>()
        var onchainSends = 0

        var onchainSent: Triple<String, ULong, UInt>? = null
        var onchainTxidBeforeError = true
        var onchainSpending: Pair<Boolean, ULong?>? = null
        var onchainSwapProvider: String? = null
        var onchainNote: String? = null
        var onchainSavings: PaykitSavingsChoice? = null
        val signedSends = mutableListOf<PaykitSignedTransaction>()
        var signedError: Throwable? = null
        val onchainStatuses = mutableMapOf<String, PaykitRailOnchainStatus>()

        /** What the chain shows of a signed transaction. */
        var signedStatus: PaykitRailOnchainStatus = PaykitRailOnchainStatus.Pending
        val sentTxids = mutableSetOf<String>()
        val received = mutableMapOf<String, Long>()
        var receivedMsats = ULong.MAX_VALUE
        var onLightning: suspend () -> Unit = {}
        var beforeCheck: suspend () -> Unit = {}

        /** Runs before an on-chain payment is on the rail's record. */
        var beforeRecord: suspend () -> Unit = {}

        /** Whether the transaction of a signed payment may be out from before, as the rail's record says. */
        var isSignedInDoubt = false
        var onOnchainSend: suspend () -> Unit = {}
        var onSignedSend: suspend () -> Unit = {}

        // By script, the sats received so far and when.
        val receivedOnchain = mutableMapOf<String, Pair<ULong, PaykitOnchainReceived>>()
        val lookedFor = mutableListOf<Pair<String, String>>()
        var receivedError: Throwable? = null
        val paidAddresses = mutableSetOf<String>()
        var historyError: Throwable? = null
        var onHasPaid: suspend () -> Unit = {}
        var onRead: suspend () -> Unit = {}
        override val paymentChanges = MutableSharedFlow<Unit>()

        override fun isNodeRunning() = nodeRuns
        override fun canPayWithSparkAlone(bolt11: String, sats: ULong) =
            !nodeRuns && bolt11 in paidBySparkAlone && sats == 1_000uL

        override fun spendableSats() = spendable
        override fun stagedPlan() = plan?.let {
            it.copy(
                payee = it.payee ?: PubkyPublicKeyFormat.fromBytes(PAYEE),
                destination = it.destination ?: reviewed.takeIf { _ -> it.request?.allowance == null },
            )
        }
        override fun preview() = preview
        override fun estimatedSats(amount: Amount) = estimate
        override fun began(plan: PaykitPaymentPlan, attemptId: String) = begun.add(attemptId)
        override fun paymentHash(bolt11: String) = hashes[bolt11] ?: hash

        override fun invoiceRefusal(bolt11: String, amountMsats: ULong?): PaykitPaymentFailure? {
            val isOtherAmount = amountMsats != null && invoiceMsats[bolt11]?.let { it != amountMsats } == true
            return invoiceRefusals[bolt11] ?: PaykitPaymentFailure.INVOICE_MISMATCH.takeIf { isOtherAmount }
        }

        override suspend fun invoice(lnurl: String, amountMsats: ULong, comment: String?): String {
            lnurlAsked = lnurl to amountMsats
            return INVOICE
        }

        override suspend fun payLightning(
            bolt11: String,
            amountMsats: ULong,
            maxRoutingFeeMsats: ULong?,
            tags: List<String>,
            sparkOnly: Boolean,
            beforeSubmit: (PaykitLightningSubmission) -> Unit,
        ) {
            this.sparkOnly += sparkOnly
            onLightning()
            if (isRefusedBeforeSubmit) throw requireNotNull(payError)
            beforeCheck()
            beforeSubmit(PaykitLightningSubmission(lightningRail, nodeRecordMs, isLeaving))
            onPay()
            lightningSends++
            lightningFeeCaps += maxRoutingFeeMsats
            lightningTags = tags
            payError?.let { throw it }
        }

        override suspend fun lightningPayment(paymentHash: String, rail: LightningRail?): PaykitRailPayment? {
            onRead()
            val listed = lightning?.let { it.copy(rail = it.rail ?: lightningRail) }
            return listed?.takeIf { it.status != PaykitRailPayment.Status.FAILED || it.rail == rail }
        }

        override suspend fun earlierSend(bolt11: String, paymentHash: String) = onEarlierSend(bolt11)

        override suspend fun listsSparkPayments(sinceMs: Long) = listsSparkPayments

        override suspend fun sendOnchain(
            address: String,
            sats: ULong,
            satsPerVbyte: UInt,
            viaSpending: Boolean,
            maxFeeSats: ULong?,
            attemptId: String,
            note: String,
            savings: PaykitSavingsChoice,
            payee: String?,
            swapProvider: String?,
            isWalletOpen: () -> Boolean,
            onBegun: () -> Unit,
            beforeSubmit: () -> Unit,
            onTxid: suspend (String) -> Unit,
        ): String {
            beginOnchain(isWalletOpen, onBegun)
            beforeCheck()
            beforeSubmit()
            onOnchainSend()
            onchainSends++
            onchainSpending = viaSpending to maxFeeSats
            onchainSwapProvider = swapProvider
            onchainNote = note
            onchainSavings = savings
            if (onchainTxidBeforeError) onTxid(TXID)
            onchainError?.let { throw it }
            onchainSent = Triple(address, sats, satsPerVbyte)
            return TXID
        }

        override suspend fun sendSigned(
            address: String,
            sats: ULong,
            transaction: PaykitSignedTransaction,
            attemptId: String,
            isWalletOpen: () -> Boolean,
            onBegun: () -> Unit,
            beforeSubmit: () -> Unit,
        ): String {
            if (isSignedInDoubt) {
                runCatching { beginOnchain(isWalletOpen, onBegun) }
                throw PaykitRailInDoubt()
            }
            beginOnchain(isWalletOpen, onBegun)
            beforeCheck()
            beforeSubmit()
            signedSends += transaction
            signedError?.let { throw it }
            return transaction.txid
        }

        private suspend fun beginOnchain(isWalletOpen: () -> Boolean, onBegun: () -> Unit) {
            beforeRecord()
            if (!isWalletOpen()) throw PaykitRailNotSent("not on record")
            onBegun()
        }

        override suspend fun hasPaid(address: String): Boolean {
            onHasPaid()
            historyError?.let { throw it }
            return address in paidAddresses
        }

        override suspend fun isOnchainSent(txid: String) = txid in sentTxids

        override suspend fun onchainSend(attemptId: String): PaykitRailOnchainStatus {
            onRead()
            return onchainStatuses[attemptId] ?: PaykitRailOnchainStatus.NoRecord
        }

        override suspend fun signedSend(address: String, transaction: PaykitSignedTransaction) =
            signedStatus.also { onSignedSend() }

        override suspend fun receivedLightning(paymentHash: String, msats: ULong): Long? {
            receivedError?.let { throw it }
            return received[paymentHash]?.takeIf { receivedMsats >= msats }
        }

        override suspend fun receivedOnchain(script: String, sats: ULong): PaykitOnchainReceived? {
            onRead()
            receivedError?.let { throw it }
            return receivedOnchain[script]?.takeIf { it.first >= sats }?.second
        }

        override fun lookForOnchain(script: String, attemptId: String, isWalletOpen: () -> Boolean) {
            lookedFor += script to if (isWalletOpen()) attemptId else "$attemptId, closed"
        }
    }
}

/** Spending as the source: any Lightning endpoint, or an on-chain one within [onchainFeeCapSats]. */
internal fun spendingPlan(sats: ULong, onchainFeeCapSats: ULong?) = PaykitPaymentPlan(
    rail = PaykitMethodAttempt.Rail.LIGHTNING,
    amountSats = sats,
    viaSpending = true,
    spendingFeeCapSats = onchainFeeCapSats,
)
