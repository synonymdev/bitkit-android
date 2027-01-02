package to.bitkit.services.paykit

import android.content.Context
import com.synonym.bitkitcore.LightningActivity
import com.synonym.bitkitcore.PaymentState
import com.synonym.bitkitcore.PaymentType
import com.synonym.paykit.Amount
import com.synonym.paykit.PaymentEntry
import com.synonym.paykit.PaymentOutcome
import dagger.Lazy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.R
import to.bitkit.data.paykit.PaykitWalletStore
import to.bitkit.ext.create
import to.bitkit.ext.toHex
import to.bitkit.models.BitcoinDisplayUnit
import to.bitkit.models.PubkyProfile
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.models.Toast
import to.bitkit.models.WalletScope
import to.bitkit.repositories.PendingPaymentRepo
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.utils.AppError
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PaykitPaymentOutcomesTest {
    private companion object {
        val IDENTITY = requireNotNull(PubkyPublicKeyFormat.fromBytes(ByteArray(32) { 4 }))
        val KEY = ByteArray(32) { 4 }.toHex()
    }

    @get:Rule
    val folder = TemporaryFolder()

    private val applied = mutableListOf<PaymentOutcome>()
    private val acknowledged = mutableListOf<PaymentOutcome>()
    private var applyError: Throwable? = null
    private var applyErrors = emptyMap<PaymentOutcome, Throwable>()

    private val ledger by lazy {
        PaykitJsonFile(
            File(folder.root, "outcomes.json"),
            MapSerializer(String.serializer(), PaykitOutcomeRank.serializer()),
        ) { emptyMap() }
    }

    private val sut by lazy {
        PaykitPaymentOutcomes(
            ledger = ledger,
            apply = { outcome ->
                (applyErrors[outcome] ?: applyError)?.let { throw it }
                applied += outcome
            },
            acknowledge = { acknowledged += it },
        )
    }

    @Test
    fun `an outcome is acted on then acknowledged`() = runTest {
        val paid = PaymentOutcome.Paid("a", "message")

        sut.handle(listOf(paid))

        assertEquals(listOf<PaymentOutcome>(paid), applied)
        assertEquals(listOf<PaymentOutcome>(paid), acknowledged)
        assertEquals(mapOf("a" to PaykitOutcomeRank.PAID), ledger.load())
    }

    @Test
    fun `a weaker or equal repeat is only acknowledged`() = runTest {
        sut.handle(listOf(PaymentOutcome.Paid("a", "message")))
        applied.clear()

        sut.handle(
            listOf(PaymentOutcome.Paid("a", "message"), PaymentOutcome.Failed("a", "late"), PaymentOutcome.Pending("a"))
        )

        assertTrue(applied.isEmpty())
        assertEquals(4, acknowledged.size)
    }

    @Test
    fun `paid after failed is acted on and acknowledged again, as after an upgrade`() = runTest {
        val failed = PaymentOutcome.Failed("a", "no route")
        val paid = PaymentOutcome.Paid("a", "message")

        sut.handle(listOf(failed))
        sut.handle(listOf(paid))

        assertEquals(listOf(failed, paid), applied)
        assertEquals(listOf(failed, paid), acknowledged)
        assertEquals(PaykitOutcomeRank.PAID, ledger.load()["a"])
    }

    @Test
    fun `restored duplicates are acted on once`() = runTest {
        val paid = PaymentOutcome.Paid("a", "message")

        sut.handle(listOf(paid, paid, PaymentOutcome.Pending("b"), PaymentOutcome.Pending("b")))

        assertEquals(listOf(paid, PaymentOutcome.Pending("b")), applied)
        assertEquals(4, acknowledged.size)
    }

    @Test
    fun `an outcome whose effect fails is neither acknowledged nor remembered`() = runTest {
        applyError = IllegalStateException("activity")

        assertFailsWith<IllegalStateException> { sut.handle(listOf(PaymentOutcome.Paid("a", "message"))) }

        assertTrue(acknowledged.isEmpty())
        assertTrue(ledger.load().isEmpty())
    }

    @Test
    fun `an outcome that can't be handled keeps no other back, and the first error is thrown`() = runTest {
        val pending = PaymentOutcome.Pending("a")
        val failed = PaymentOutcome.Failed("b", "expired")
        val paid = PaymentOutcome.Paid("c", "message")
        applyErrors = mapOf(pending to IllegalStateException("activity"), paid to IOException("full"))

        assertFailsWith<IllegalStateException> { sut.handle(listOf(pending, failed, paid)) }

        assertEquals(listOf<PaymentOutcome>(failed), applied)
        assertEquals(listOf<PaymentOutcome>(failed), acknowledged)
        assertEquals(mapOf("b" to PaykitOutcomeRank.FAILED), ledger.load(), "Paykit names the others again")
    }

    @Test
    fun `an outcome whose rank can't be kept stays without one as the next is kept`() = runTest {
        // A directory in the temporary file's place fails the first save.
        val blocker = File(folder.root, "outcomes.json.tmp").also { assertTrue(it.mkdir()) }
        val paid = PaymentOutcome.Paid("a", "message")
        val failed = PaymentOutcome.Failed("b", "expired")
        val outcomes = PaykitPaymentOutcomes(
            ledger = ledger,
            apply = { if (it == failed) blocker.delete() },
            acknowledge = { acknowledged += it },
        )

        assertFailsWith<IOException> { outcomes.handle(listOf(paid, failed)) }

        assertEquals(listOf<PaymentOutcome>(failed), acknowledged)
        assertEquals(mapOf("b" to PaykitOutcomeRank.FAILED), ledger.load())
    }

    @Test
    fun `a cancelled pass handles nothing more`() = runTest {
        val pending = PaymentOutcome.Pending("a")
        applyErrors = mapOf(pending to CancellationException("closed"))

        assertFailsWith<CancellationException> {
            sut.handle(listOf(pending, PaymentOutcome.Paid("b", "message")))
        }

        assertTrue(applied.isEmpty())
        assertTrue(ledger.load().isEmpty())
    }

    @Test
    fun `ranks order open, needs check, failed, paid`() {
        assertEquals(PaykitOutcomeRank.OPEN, PaykitOutcomeRank.of(PaymentOutcome.Pending("a")))
        assertEquals(PaykitOutcomeRank.NEEDS_CHECK, PaykitOutcomeRank.of(PaymentOutcome.Uncertain("a")))
        assertEquals(
            PaykitOutcomeRank.NEEDS_CHECK,
            PaykitOutcomeRank.of(PaymentOutcome.RecordDivergent("a", byteArrayOf(1))),
        )
        assertEquals(PaykitOutcomeRank.PAID, PaykitOutcomeRank.of(PaymentOutcome.PaidOutcomeUnwritten("a")))
        assertEquals(PaykitOutcomeRank.FAILED, PaykitOutcomeRank.of(PaymentOutcome.Failed("a", "r")))
        assertEquals(PaykitOutcomeRank.PAID, PaykitOutcomeRank.of(PaymentOutcome.PaidUnreported("a")))
        assertEquals(PaykitOutcomeRank.PAID, PaykitOutcomeRank.of(PaymentOutcome.RecordHeld("a")))
        assertTrue(PaykitOutcomeRank.OPEN < PaykitOutcomeRank.NEEDS_CHECK)
        assertTrue(PaykitOutcomeRank.NEEDS_CHECK < PaykitOutcomeRank.FAILED)
        assertTrue(PaykitOutcomeRank.FAILED < PaykitOutcomeRank.PAID)
        assertEquals("a", PaykitOutcomeRank.attemptId(PaymentOutcome.Resolved("a")))
    }

    @Test
    fun `a ledger saved before needs check still decodes`() {
        File(folder.root, "outcomes.json").writeText("""{"a":"PAID","b":"FAILED","c":"OPEN"}""")

        assertEquals(
            mapOf("a" to PaykitOutcomeRank.PAID, "b" to PaykitOutcomeRank.FAILED, "c" to PaykitOutcomeRank.OPEN),
            ledger.load(),
        )
    }

    @Test
    fun `a payment that may have paid stays a check until a conclusive outcome`() = runTest {
        val checks = PaykitPaymentChecks(
            PaykitJsonFile(File(folder.root, "payment-checks.json"), ListSerializer(PaykitPaymentCheck.serializer())) {
                emptyList()
            },
        )
        val notices = mutableListOf<Pair<PaykitAppOutcomeEffects.Notice, PaykitPaymentFailure?>>()
        val effects = PaykitAppOutcomeEffects(
            checks,
            linkContact = { _, _ -> },
            notify = { notice, ended -> notices += notice to ended.failure },
        )
        val attempt = PaykitMethodAttempt(
            attemptId = "a1",
            endpoint = PaykitBitcoin.LIGHTNING_BOLT11,
            payload = "lnbcrt1",
            amountValue = "0.00001",
            rail = PaykitMethodAttempt.Rail.LIGHTNING,
            createdAtMs = 1,
            paymentHash = "abcd",
        )

        effects.apply(PaymentOutcome.Uncertain("a1"), payment = null, attempt = attempt)
        assertEquals("a1", checks.all().single { it.isFor("ABCD") }.attemptId)
        assertEquals(listOf(checks.all()), checks.checks.take(1).toList())

        val failed = attempt.copy(failure = PaykitPaymentFailure.ROUTE_NOT_FOUND)
        effects.apply(PaymentOutcome.Failed("a1", "no route"), payment = null, attempt = failed)
        assertTrue(checks.all().isEmpty())
        assertEquals(
            listOf(
                PaykitAppOutcomeEffects.Notice.NEEDS_CHECK to null,
                PaykitAppOutcomeEffects.Notice.FAILED to PaykitPaymentFailure.ROUTE_NOT_FOUND,
            ),
            notices,
        )
    }

    @Test
    fun `an open lightning payment goes into the activity as pending, with its amount and contact`() = runTest {
        val added = mutableListOf<LightningActivity>()
        val effects = PaykitAppOutcomeEffects(
            checks = mock(),
            linkContact = { _, _ -> },
            notify = { _, _ -> },
            addMissing = { added += it },
        )
        val attempt = PaykitMethodAttempt(
            attemptId = "a1",
            endpoint = PaykitBitcoin.LIGHTNING_LNURL,
            payload = "lnurl1",
            amountValue = "0.000010001",
            rail = PaykitMethodAttempt.Rail.LIGHTNING,
            createdAtMs = 5_999,
            payee = KEY,
            bolt11 = "lnbcrt1",
            paymentHash = "abcd",
        )

        WalletScope.pushTestOverride("wallet0").use {
            effects.showOpen(attempt)
            effects.showOpen(attempt.copy(bolt11 = null, paymentHash = null))
        }

        val expected = LightningActivity.create(
            walletId = "wallet0",
            id = "abcd",
            txType = PaymentType.SENT,
            status = PaymentState.PENDING,
            value = 1_001uL,
            invoice = "lnbcrt1",
            timestamp = 5uL,
            contact = IDENTITY,
        )
        assertEquals(listOf(expected), added)
    }

    @Test
    fun `payments that end in the same way are each told`() = runTest(UnconfinedTestDispatcher()) {
        val checks = PaykitPaymentChecks(
            PaykitJsonFile(File(folder.root, "payment-checks.json"), ListSerializer(PaykitPaymentCheck.serializer())) {
                emptyList()
            },
        )
        val context = mock<Context>()
        whenever(context.getString(any())).thenReturn("text")
        val effects = PaykitAppOutcomeEffects(
            context = context,
            activityRepo = mock(),
            checks = checks,
            usdtContacts = mock(),
            rails = { mock() },
            requests = { mock() },
            pendingPaymentRepo = PendingPaymentRepo(),
            automaticPayments = { mock() },
        )
        val outcomes = listOf<(String) -> PaymentOutcome>(
            { PaymentOutcome.PaidUnreported(it) },
            { PaymentOutcome.Failed(it, "message") },
            { PaymentOutcome.Uncertain(it) },
        )
        for ((index, outcome) in outcomes.withIndex()) {
            for (isInJournal in listOf(true, false)) {
                val told = mutableListOf<Toast>()
                val collected = backgroundScope.launch { ToastEventBus.events.collect { told += it } }

                for (attemptId in listOf("$index $isInJournal a", "$index $isInJournal b")) {
                    val attempt = attempt(attemptId).takeIf { isInJournal }
                    effects.apply(outcome(attemptId), payment = null, attempt = attempt)
                }

                assertEquals(2, told.size, "$told")
                assertEquals(2, told.distinct().size, "$told")
                assertEquals(1, told.distinctBy { it.description to it.testTag }.size, "$told")
                collected.cancel()
            }
        }
    }

    @Test
    fun `the message about a payment that ended names a request only when there was one`() =
        runTest(UnconfinedTestDispatcher()) {
            val context = mock<Context>()
            whenever(context.getString(any())).thenAnswer { "${it.getArgument<Int>(0)}" }
            val effects = PaykitAppOutcomeEffects(
                context = context,
                activityRepo = mock(),
                checks = mock(),
                usdtContacts = mock(),
                rails = { mock() },
                requests = { mock() },
                pendingPaymentRepo = PendingPaymentRepo(),
                automaticPayments = { mock() },
            )
            val titles = mutableListOf<String>()
            backgroundScope.launch { ToastEventBus.events.collect { titles += it.title } }

            for ((index, hash) in listOf(null, ByteArray(32)).withIndex()) {
                val payment = mock<PaymentEntry> { on { requestHash } doReturn hash }
                effects.apply(PaymentOutcome.Paid("paid $index", "message"), payment, attempt = null)
                effects.apply(PaymentOutcome.Failed("failed $index", "not sent"), payment, attempt = null)
            }

            val request = R.string.wallet__payment_request
            val contact = listOf(R.string.wallet__toast_payment_sent_title, R.string.slashtags__error_pay_title)
            assertEquals((contact + request + request).map { "$it" }, titles)
        }

    @Test
    fun `earlier payment details come from the original entry and can be hidden while the toast is visible`() =
        runTest(UnconfinedTestDispatcher()) {
            val context = mock<Context>()
            whenever(context.getString(any())).thenReturn("text")
            val effects = PaykitAppOutcomeEffects(
                context = context,
                activityRepo = mock(),
                checks = mock(),
                usdtContacts = mock(),
                rails = { mock() },
                requests = { mock() },
                pendingPaymentRepo = PendingPaymentRepo(),
                automaticPayments = { mock() },
            )
            val told = mutableListOf<Toast>()
            backgroundScope.launch { ToastEventBus.events.collect { told += it } }
            val payment = mock<PaymentEntry> {
                on { payee } doReturn ByteArray(32) { 4 }
                // A fraction of a sat short of the 1 000 sats that were reviewed and paid.
                on { amount } doReturn Amount("btc", "0.00000999001")
            }
            effects.apply(PaymentOutcome.Paid("one", "message"), payment, attempt = null)
            effects.apply(PaymentOutcome.Failed("two", "failure"), payment, attempt = null)
            effects.apply(PaymentOutcome.Uncertain("unsure"), payment, attempt = null)
            // Told by the journal alone, where Paykit's list lacks the payment.
            effects.tellPaid(attempt("journal").copy(amountValue = "0.00000999001", payee = KEY))
            assertEquals(
                listOf(
                    Toast.ToastType.SUCCESS,
                    Toast.ToastType.ERROR,
                    Toast.ToastType.WARNING,
                    Toast.ToastType.SUCCESS,
                ),
                told.map { it.type },
            )
            for (toast in told) {
                val earlier = requireNotNull(toast.earlierPayment)
                assertEquals(Toast.EarlierPayment(IDENTITY, 1_000u), earlier)
                val name = { key: String -> if (key == IDENTITY) "Pia" else null }
                assertEquals("₿ 1 000 · Pia", earlier.label(BitcoinDisplayUnit.MODERN, Locale.US, name))
                val offline = PubkyProfile.forDisplay(IDENTITY, name = null, imageUrl = null)
                assertEquals("₿ 1 000", earlier.label(BitcoinDisplayUnit.MODERN, Locale.US) { offline.name })
                assertEquals("₿ 0.00001000 · Pia", earlier.label(BitcoinDisplayUnit.CLASSIC, Locale.US, name))
                assertEquals(null, earlier.label(null) { error("Hidden payments must not look up a name") })
            }

            whenever(payment.amount).thenReturn(Amount("usdt", "1"))
            effects.apply(PaymentOutcome.Failed("three", "failure"), payment, attempt = null)
            assertEquals(null, told.last().earlierPayment?.sats)
            assertEquals(null, told.last().earlierPayment?.label(BitcoinDisplayUnit.MODERN) { null })
        }

    @Test
    fun `earlier payment details come from the journal where the entry is missing`() = runTest {
        val told = mutableListOf<Toast.EarlierPayment?>()
        val effects = PaykitAppOutcomeEffects(
            checks = mock(),
            linkContact = { _, _ -> },
            notify = { _, ended -> told += ended.earlierPayment },
        )
        val outcomes = listOf<(String) -> PaymentOutcome>(
            { PaymentOutcome.PaidUnreported(it) },
            { PaymentOutcome.Failed(it, "message") },
            { PaymentOutcome.Uncertain(it) },
        )

        for ((index, outcome) in outcomes.withIndex()) {
            val attempt = attempt("$index").copy(amountValue = "0.00000999001", payee = KEY)
            effects.apply(outcome("$index"), payment = null, attempt = attempt)
        }

        assertEquals(List(outcomes.size) { Toast.EarlierPayment(IDENTITY, 1_000u) }, told.toList())
    }

    @Test
    fun `a paid transfer of USDT is told without an amount in bitcoin`() = runTest {
        val told = mutableListOf<Toast.EarlierPayment?>()
        val effects = PaykitAppOutcomeEffects(
            checks = mock(),
            linkContact = { _, _ -> },
            notify = { _, ended -> told += ended.earlierPayment },
        )

        effects.tellPaid(attempt("usdt").copy(rail = PaykitMethodAttempt.Rail.USDT, amountValue = "1", payee = KEY))

        assertEquals(listOf<Toast.EarlierPayment?>(Toast.EarlierPayment(IDENTITY, sats = null)), told.toList())
    }

    @Test
    fun `a payment that paid is told without its contact when the journal's can't be read`() = runTest {
        val told = mutableListOf<Toast.EarlierPayment?>()
        val effects = PaykitAppOutcomeEffects(
            checks = mock(),
            linkContact = { _, _ -> },
            notify = { _, ended -> told += ended.earlierPayment },
        )

        effects.tellPaid(attempt("paid").copy(payee = "not hex"))

        assertEquals(listOf<Toast.EarlierPayment?>(Toast.EarlierPayment(null, 1_000u)), told.toList())
    }

    private fun attempt(attemptId: String) = PaykitMethodAttempt(
        attemptId = attemptId,
        endpoint = PaykitBitcoin.LIGHTNING_BOLT11,
        payload = "lnbcrt1",
        amountValue = "0.00001",
        rail = PaykitMethodAttempt.Rail.LIGHTNING,
        createdAtMs = 1,
        paymentHash = attemptId,
    )

    @Test
    fun `a payment that was made counts as paid from then on, also before its outcome is written`() = runTest {
        val checks = PaykitPaymentChecks(
            PaykitJsonFile(File(folder.root, "payment-checks.json"), ListSerializer(PaykitPaymentCheck.serializer())) {
                emptyList()
            },
        )
        val notices = mutableListOf<PaykitAppOutcomeEffects.Notice>()
        val effects = PaykitAppOutcomeEffects(
            checks,
            linkContact = { _, _ -> },
            notify = { notice, _ -> notices += notice },
        )
        val outcomes = PaykitPaymentOutcomes(ledger, apply = { effects.apply(it, null, null) }, acknowledge = {})

        outcomes.handle(listOf(PaymentOutcome.Uncertain("a1"), PaymentOutcome.Failed("a2", "no route")))
        assertEquals(listOf("a1"), checks.all().map { it.attemptId })
        notices.clear()

        val attempts = listOf("a1", "a2")
        outcomes.handle(attempts.map { PaymentOutcome.PaidOutcomeUnwritten(it) })
        assertTrue(checks.all().isEmpty())
        assertEquals(attempts.map { PaykitAppOutcomeEffects.Notice.PAID }, notices)

        outcomes.handle(
            attempts.flatMap {
                listOf(
                    PaymentOutcome.Uncertain(it),
                    PaymentOutcome.Failed(it, "no route"),
                    PaymentOutcome.PaidOutcomeUnwritten(it),
                    PaymentOutcome.Paid(it, "message"),
                )
            },
        )
        assertTrue(checks.all().isEmpty())
        assertEquals(attempts.size, notices.size)
    }

    @Test
    fun `a payment the app knows as paid is checked without a warning until paykit has it as paid`() = runTest {
        val sent = PaykitMethodAttempt(
            attemptId = "a1",
            endpoint = PaykitBitcoin.LIGHTNING_BOLT11,
            payload = "lnbcrt1",
            amountValue = "0.00001",
            rail = PaykitMethodAttempt.Rail.LIGHTNING,
            createdAtMs = 1,
            paysFor = "request",
        )
        val warned = listOf(PaykitAppOutcomeEffects.Notice.NEEDS_CHECK)
        val cases = listOf(
            Triple(PaykitMethodAttempt.State.PAID, false, emptyList()),
            Triple(PaykitMethodAttempt.State.SUBMITTING, true, emptyList()),
            Triple(PaykitMethodAttempt.State.SUBMITTING, false, warned),
        )
        for ((index, case) in cases.withIndex()) {
            val (state, isTold, warnings) = case
            val checks = PaykitPaymentChecks(
                PaykitJsonFile(File(folder.root, "$index.json"), ListSerializer(PaykitPaymentCheck.serializer())) {
                    emptyList()
                },
            )
            val notices = mutableListOf<PaykitAppOutcomeEffects.Notice>()
            val effects = PaykitAppOutcomeEffects(
                checks,
                linkContact = { _, _ -> },
                notify = { notice, _ -> notices += notice },
                isToldPaid = { isTold && it == "a1" },
            )
            val attempt = sent.copy(state = state)

            effects.apply(PaymentOutcome.Uncertain("a1"), payment = null, attempt = attempt)
            assertEquals(warnings, notices, "$state, told $isTold")
            assertEquals(listOf("a1"), checks.all().map { it.attemptId }, "$state, told $isTold")

            effects.apply(PaymentOutcome.Paid("a1", "message"), payment = null, attempt = attempt)
            assertEquals(warnings + PaykitAppOutcomeEffects.Notice.PAID, notices, "$state, told $isTold")
            assertTrue(checks.all().isEmpty(), "$state, told $isTold")
        }
    }

    @Test
    fun `a payment that ended is told as the contact's when it was for no request`() = runTest {
        val checks = PaykitPaymentChecks(
            PaykitJsonFile(File(folder.root, "payment-checks.json"), ListSerializer(PaykitPaymentCheck.serializer())) {
                emptyList()
            },
        )
        val notices = mutableListOf<PaykitAppOutcomeEffects.Notice>()
        val effects = PaykitAppOutcomeEffects(
            checks,
            linkContact = { _, _ -> },
            notify = { notice, _ -> notices += notice },
        )
        val contact = mock<PaymentEntry> { on { requestHash } doReturn null }
        val request = mock<PaymentEntry> { on { requestHash } doReturn ByteArray(32) }

        for (payment in listOf(contact, request, null)) {
            effects.apply(PaymentOutcome.Failed("a1", "not sent"), payment, attempt = null)
        }

        val failed = PaykitAppOutcomeEffects.Notice.FAILED
        assertEquals(listOf(PaykitAppOutcomeEffects.Notice.CONTACT_FAILED, failed, failed), notices)
        notices.clear()

        for (payment in listOf(contact, request, null)) {
            effects.apply(PaymentOutcome.Paid("a1", "message"), payment, attempt = null)
        }

        val paid = PaykitAppOutcomeEffects.Notice.PAID
        assertEquals(listOf(PaykitAppOutcomeEffects.Notice.CONTACT_PAID, paid, paid), notices)
        notices.clear()

        for (known in listOf(attempt("a1"), attempt("a1").copy(paysFor = "request"))) {
            effects.apply(PaymentOutcome.Paid("a1", "message"), payment = null, attempt = known)
        }

        assertEquals(listOf(PaykitAppOutcomeEffects.Notice.CONTACT_PAID, paid), notices)
    }

    @Test
    fun `a payment a restore brought back is left to its request to tell`() = runTest {
        val hash = ByteArray(32) { 1 }
        val needsCheck = listOf(PaykitAppOutcomeEffects.Notice.NEEDS_CHECK)
        // A payment to a contact has no request that could tell.
        val cases = listOf(
            Triple(true, hash, emptyList()),
            Triple(true, null, needsCheck),
            Triple(false, hash, needsCheck),
        )
        for ((index, case) in cases.withIndex()) {
            val (isRestored, request, told) = case
            val checks = PaykitPaymentChecks(
                PaykitJsonFile(File(folder.root, "$index.json"), ListSerializer(PaykitPaymentCheck.serializer())) {
                    emptyList()
                },
            )
            val notices = mutableListOf<PaykitAppOutcomeEffects.Notice>()
            val effects = PaykitAppOutcomeEffects(
                checks,
                linkContact = { _, _ -> },
                notify = { notice, _ -> notices += notice },
            )
            val payment = mock<PaymentEntry> {
                on { restored } doReturn isRestored
                on { requestHash } doReturn request
            }

            effects.apply(PaymentOutcome.Uncertain("a1"), payment = payment, attempt = null)

            assertEquals(told, notices, "restored $isRestored, request ${request != null}")
            assertEquals(listOf("a1"), checks.all().map { it.attemptId }, "the request shows the check either way")
        }
    }

    @Test
    fun `an automatic payment tells whom it paid, and nothing when it failed`() = runTest {
        val checks = PaykitPaymentChecks(
            PaykitJsonFile(File(folder.root, "payment-checks.json"), ListSerializer(PaykitPaymentCheck.serializer())) {
                emptyList()
            },
        )
        val notices = mutableListOf<PaykitAppOutcomeEffects.Notice>()
        val paid = mutableListOf<Pair<String, ULong>>()
        val effects = PaykitAppOutcomeEffects(
            checks,
            linkContact = { _, _ -> },
            notify = { notice, _ -> notices += notice },
            onPaidAutomatically = { _, publicKey, sats -> paid += publicKey to sats },
        )
        val attempt = PaykitMethodAttempt(
            attemptId = "a1",
            endpoint = PaykitBitcoin.LIGHTNING_BOLT11,
            payload = "lnbcrt1",
            amountValue = "0.00001",
            rail = PaykitMethodAttempt.Rail.LIGHTNING,
            createdAtMs = 1,
            allowance = "0303",
        )
        val payee = ByteArray(32) { 2 }
        val payment = mock<PaymentEntry> {
            on { this.payee } doReturn payee
            on { allowance } doReturn ByteArray(2) { 3 }
            on { amount } doReturn PaykitBitcoin.amount(1_000uL)
        }

        // Also while the journal can't be read.
        for (known in listOf(attempt, null)) {
            paid.clear()
            effects.apply(PaymentOutcome.Failed("a1", "no route"), payment = payment, attempt = known)
            assertEquals(emptyList(), paid)
            effects.apply(PaymentOutcome.Paid("a1", "proof"), payment = payment, attempt = known)

            assertEquals(listOf(PubkyPublicKeyFormat.fromBytes(payee) to 1_000uL), paid, "Read: ${known != null}")
            assertEquals(emptyList(), notices, "Read: ${known != null}")
        }
    }

    @Test
    fun `an automatic payment saved as told is told no more`() = runTest {
        val payee = ByteArray(32) { 2 }
        val payment = mock<PaymentEntry> { on { this.payee } doReturn payee }
        val told = mutableListOf<String>()
        val effects = PaykitAppOutcomeEffects(
            mock(),
            linkContact = { _, _ -> },
            notify = { _, _ -> },
            onPaidAutomatically = { attemptId, _, _ -> told += attemptId },
        )
        val attempt = PaykitMethodAttempt(
            attemptId = "a1",
            endpoint = PaykitBitcoin.LIGHTNING_BOLT11,
            payload = "lnbcrt1",
            amountValue = "0.00001",
            rail = PaykitMethodAttempt.Rail.LIGHTNING,
            createdAtMs = 1,
            allowance = "0303",
        )
        val publicKey = requireNotNull(PubkyPublicKeyFormat.fromBytes(payee))

        listOf(attempt.copy(isToldPaid = true), attempt).forEach {
            effects.tellPaidAutomatically(it, publicKey)
            effects.apply(PaymentOutcome.Paid("a1", "proof"), payment, it)
        }

        assertEquals(listOf("a1", "a1"), told, "By both ways, while it isn't saved")
    }

    @Test
    fun `a swap-routed on-chain payment is checked and linked on its lightning hold payment`() = runTest {
        val checks = PaykitPaymentChecks(
            PaykitJsonFile(File(folder.root, "payment-checks.json"), ListSerializer(PaykitPaymentCheck.serializer())) {
                emptyList()
            },
        )
        val linked = mutableListOf<PaykitAppOutcomeEffects.Activity>()
        val effects = PaykitAppOutcomeEffects(
            checks,
            linkContact = { _, activity -> linked += activity },
            notify = { _, _ -> },
            onchainSend = {
                PaykitRailOnchainSend(
                    route = PaykitRailOnchainSend.Route.SWAP,
                    address = "bcrt1qpayee",
                    sats = 1_000uL,
                    startedAtMs = 1,
                    holdHash = "holdhash",
                ).takeIf { _ -> it == "a1" }
            },
        )
        val attempt = PaykitMethodAttempt(
            attemptId = "a1",
            endpoint = "btc-regtest-p2wpkh",
            payload = "bcrt1qpayee",
            amountValue = "0.00001",
            rail = PaykitMethodAttempt.Rail.ONCHAIN,
            createdAtMs = 1,
            txid = "claimtxid",
            viaSpending = true,
        )
        val payment = mock<PaymentEntry> { on { payee } doReturn ByteArray(32) { 2 } }

        effects.apply(PaymentOutcome.Uncertain("a1"), payment = payment, attempt = attempt)
        assertTrue(checks.all().single().isFor("holdhash"))

        effects.apply(PaymentOutcome.Paid("a1", "proof"), payment = payment, attempt = attempt)
        val hold: PaykitAppOutcomeEffects.Activity = PaykitAppOutcomeEffects.Activity.Wallet("holdhash")
        assertEquals(listOf(hold), linked)
    }

    @Test
    fun `a savings payment nobody answered for is checked on the transaction that may have gone out`() = runTest {
        val checks = PaykitPaymentChecks(
            PaykitJsonFile(File(folder.root, "payment-checks.json"), ListSerializer(PaykitPaymentCheck.serializer())) {
                emptyList()
            },
        )
        val effects = PaykitAppOutcomeEffects(
            checks,
            linkContact = { _, _ -> },
            notify = { _, _ -> },
            onchainSend = {
                PaykitRailOnchainSend(
                    route = PaykitRailOnchainSend.Route.SAVINGS,
                    address = "bcrt1qpayee",
                    sats = 1_000uL,
                    startedAtMs = 1,
                    candidateTxid = "prepared",
                )
            },
        )
        val attempt = PaykitMethodAttempt(
            attemptId = "a1",
            endpoint = "btc-regtest-p2wpkh",
            payload = "bcrt1qpayee",
            amountValue = "0.00001",
            rail = PaykitMethodAttempt.Rail.ONCHAIN,
            createdAtMs = 1,
        )

        effects.apply(PaymentOutcome.Uncertain("a1"), payment = null, attempt = attempt)
        assertTrue(checks.all().single().isFor("prepared"))

        effects.apply(PaymentOutcome.Uncertain("a1"), payment = null, attempt = attempt.copy(txid = "sent"))
        assertTrue(checks.all().single().isFor("sent"))
    }

    @Test
    fun `a paid request's note is shown on its lightning payment, also when the payee can't be linked`() = runTest {
        val checks = PaykitPaymentChecks(
            PaykitJsonFile(File(folder.root, "payment-checks.json"), ListSerializer(PaykitPaymentCheck.serializer())) {
                emptyList()
            },
        )
        var note = "a long note"
        val shown = mutableListOf<Pair<String, String>>()
        val effects = PaykitAppOutcomeEffects(
            checks,
            linkContact = { _, _ -> throw AppError("no activity") },
            notify = { _, _ -> },
            requestNote = { note },
            showNote = { paymentHash, text -> shown += paymentHash to text },
        )
        val attempt = PaykitMethodAttempt(
            attemptId = "a1",
            endpoint = PaykitBitcoin.LIGHTNING_BOLT11,
            payload = "lnbcrt1",
            amountValue = "0.00001",
            rail = PaykitMethodAttempt.Rail.LIGHTNING,
            createdAtMs = 1,
            paymentHash = "abcd",
        )
        val payment = mock<PaymentEntry> { on { payee } doReturn ByteArray(32) { 2 } }

        effects.apply(PaymentOutcome.Paid("a1", "proof"), payment, attempt)
        assertEquals(listOf("abcd" to "a long note"), shown)

        effects.apply(PaymentOutcome.Failed("a1", "no route"), payment, attempt)
        note = ""
        effects.apply(PaymentOutcome.Paid("a1", "proof"), payment, attempt)
        val onchain = attempt.copy(rail = PaykitMethodAttempt.Rail.ONCHAIN, txid = "txid")
        effects.apply(PaymentOutcome.Paid("a1", "proof"), payment, onchain)
        assertEquals(1, shown.size)
    }

    @Test
    fun `a restore adds a backup's usdt contacts and keeps the ones this wallet has`() = runTest {
        val file = File(folder.root, "usdt-contacts.json")
        fun contacts() = usdtContacts(file)
        val sut = contacts()
        sut.set("transfer-1", "newer")

        val restored = mapOf("transfer-1" to "older", "transfer-2" to "restored")
        sut.restore(mapOf(KEY to restored, "other" to mapOf("transfer-1" to "theirs"), "none" to emptyMap()))

        val expected = mapOf(
            KEY to mapOf("transfer-1" to "newer", "transfer-2" to "restored"),
            "other" to mapOf("transfer-1" to "theirs"),
        )
        assertEquals(expected, sut.backup())
        assertEquals(expected[KEY], sut.contacts(flowOf(IDENTITY)).first())
        assertEquals(expected, contacts().backup())
        sut.restore(emptyMap())
        assertEquals(expected, sut.backup())
    }

    @Test
    fun `checks and usdt contacts kept on screen go once their store is deleted`() = runTest {
        val checksFile = File(folder.root, "payment-checks.json")
        val checks = PaykitPaymentChecks(
            PaykitJsonFile(checksFile, ListSerializer(PaykitPaymentCheck.serializer())) { emptyList() },
        )
        val contactsFile = File(folder.root, "usdt-contacts.json")
        val contacts = usdtContacts(contactsFile)
        checks.save(PaykitPaymentCheck(attemptId = "a1"))
        contacts.set("quote-1", "pk1")

        checksFile.delete()
        contactsFile.delete()
        checks.reload()
        contacts.reload()

        assertEquals(listOf(emptyList<PaykitPaymentCheck>()), checks.checks.take(1).toList())
        assertEquals(emptyMap(), contacts.contacts(flowOf(IDENTITY)).first())
    }

    @Test
    fun `a usdt payment links its transfer`() {
        val attempt = PaykitMethodAttempt(
            attemptId = "a1",
            endpoint = PaykitUsdtProfile.IDENTIFIER,
            payload = "0xabc",
            amountValue = "1",
            rail = PaykitMethodAttempt.Rail.USDT,
            createdAtMs = 1,
            usdtTransferId = "quote-1",
        )
        assertEquals(PaykitAppOutcomeEffects.Activity.Usdt("quote-1"), PaykitAppOutcomeEffects.activity(attempt))

        val file = File(folder.root, "usdt-contacts.json")
        usdtContacts(file).set("quote-1", "pk1")
        assertFailsWith<PaykitWalletClosedError>("Nothing says whose it is") {
            usdtContacts(file, identity = null).set("quote-2", "pk2")
        }

        assertEquals(mapOf(KEY to mapOf("quote-1" to "pk1")), usdtContacts(file).backup())
    }

    @Test
    fun `a failed journal attempt clears its payment check while pending, paid and uncertain attempts stay blocked`() =
        runTest {
            val store = PaykitWalletStore(folder.root, mock())
            val journal = PaykitMethodJournal(
                PaykitJsonFile(
                    store.file("method-journal.json"),
                    ListSerializer(PaykitMethodAttempt.serializer()),
                    store = store,
                ) { emptyList() },
            )
            val requests = mock<PaykitWalletRequests> { on { this.journal } doReturn journal }
            val checks = PaykitPaymentChecks(store, Lazy { requests })

            fun attempt(id: String, state: PaykitMethodAttempt.State) = PaykitMethodAttempt(
                attemptId = id,
                endpoint = PaykitBitcoin.LIGHTNING_BOLT11,
                payload = "lnbcrt1",
                amountValue = "0.00001",
                rail = PaykitMethodAttempt.Rail.LIGHTNING,
                createdAtMs = 1,
                state = state,
            )

            journal.begin(attempt("failed-later", PaykitMethodAttempt.State.SUBMITTING))
            journal.begin(attempt("still-pending", PaykitMethodAttempt.State.SUBMITTING))
            journal.begin(attempt("already-paid", PaykitMethodAttempt.State.PAID))
            // "uncertain-other-app" is absent from the local journal, as after a lost store or another app.
            val allIds = listOf("failed-later", "still-pending", "already-paid", "uncertain-other-app")
            allIds.forEach { checks.save(PaykitPaymentCheck(attemptId = it)) }

            val observed = mutableListOf<Set<String>>()
            val collector = launch(UnconfinedTestDispatcher(testScheduler)) {
                checks.checks.collect { list -> observed += list.map { it.attemptId }.toSet() }
            }

            assertEquals(allIds.toSet(), checks.all().map { it.attemptId }.toSet())
            assertEquals(listOf(allIds.toSet()), observed)

            journal.update("failed-later") { it.copy(state = PaykitMethodAttempt.State.FAILED) }

            val remaining = setOf("still-pending", "already-paid", "uncertain-other-app")
            assertEquals(remaining, checks.all().map { it.attemptId }.toSet())
            assertEquals(remaining, checks.checks.first().map { it.attemptId }.toSet())
            assertEquals(listOf(allIds.toSet(), remaining), observed)

            // A pending attempt that settles as paid stays blocked and is never cleared as failed.
            journal.update("still-pending") { it.copy(state = PaykitMethodAttempt.State.PAID) }
            assertEquals(remaining, checks.all().map { it.attemptId }.toSet())
            assertEquals(remaining, checks.checks.first().map { it.attemptId }.toSet())
            assertEquals(listOf(allIds.toSet(), remaining), observed)
            collector.cancel()

            val reopened = PaykitPaymentChecks(store, Lazy { requests })
            assertEquals(remaining, reopened.all().map { it.attemptId }.toSet())
            assertEquals(remaining, reopened.checks.first().map { it.attemptId }.toSet())
        }

    @Test
    fun `an unreadable method journal keeps every saved payment check active and empty checks skip journal reads`() =
        runTest {
            var reads = 0
            val checks = PaykitPaymentChecks(
                PaykitJsonFile(
                    File(folder.root, "payment-checks.json"),
                    ListSerializer(PaykitPaymentCheck.serializer()),
                ) { emptyList() },
                failedAttempts = {
                    reads += 1
                    throw IOException("journal unreadable")
                },
            )

            assertEquals(emptyList(), checks.all())
            assertEquals(emptyList(), checks.checks.first())
            assertEquals(0, reads)

            checks.save(PaykitPaymentCheck(attemptId = "a1"))
            checks.save(PaykitPaymentCheck(attemptId = "a2"))

            assertEquals(listOf("a1", "a2"), checks.all().map { it.attemptId })
            assertEquals(1, reads)
            assertEquals(listOf("a1", "a2"), checks.checks.first().map { it.attemptId })
            assertEquals(2, reads)
        }

    private fun usdtContacts(file: File, identity: String? = IDENTITY) =
        PaykitUsdtContacts(PaykitJsonFile(file, PaykitUsdtContacts.serializer) { emptyMap() }, { identity })
}
