package to.bitkit.services.paykit

import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.LightningActivity
import com.synonym.bitkitcore.OnchainActivity
import com.synonym.bitkitcore.PaymentState
import com.synonym.bitkitcore.PaymentType
import com.synonym.paykit.PaymentEntry
import com.synonym.paykit.PaymentOutcome
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.ext.create
import to.bitkit.models.WalletScope
import to.bitkit.repositories.ActivityRepo
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PaykitPaymentOutcomesTest {
    companion object {
        private const val WALLET = "wallet"
        private const val PAYEE = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
    }

    @get:Rule
    val folder = TemporaryFolder()

    private val applied = mutableListOf<PaymentOutcome>()
    private val acknowledged = mutableListOf<PaymentOutcome>()
    private var applyError: Throwable? = null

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
                applyError?.let { throw it }
                applied += outcome
            },
            acknowledge = { acknowledged += it },
        )
    }

    @Test
    fun `a paid payment whose activity is recorded later is still linked to its contact`() = runTest {
        WalletScope.pushTestOverride(WALLET).use {
            val changes = MutableStateFlow(0L)
            var recorded: Activity? = null
            val activityRepo = mock<ActivityRepo> {
                on { activitiesChanged } doReturn changes
                onBlocking { setContact(any(), any(), any(), any()) } doReturn Result.success(Unit)
                onBlocking { getActivityByPaymentId(any(), any()) } doSuspendableAnswer { recorded }
            }

            val linking = launch { activityRepo.setContactOnceRecorded(PAYEE, "hash") }
            runCurrent()
            verify(activityRepo, never()).setContact(PAYEE, "hash", syncLdkPayments = false)
            recorded = Activity.Lightning(
                LightningActivity.create(
                    id = "hash",
                    txType = PaymentType.SENT,
                    status = PaymentState.SUCCEEDED,
                    value = 1uL,
                    invoice = "",
                    timestamp = 0uL,
                )
            )
            changes.value = 1L
            linking.join()

            verify(activityRepo).setContact(PAYEE, "hash", syncLdkPayments = false)
        }
    }

    @Test
    fun `an on-chain payment found by its txid is linked without waiting`() = runTest {
        WalletScope.pushTestOverride(WALLET).use {
            val activityRepo = mock<ActivityRepo>()
            whenever(activityRepo.setContact(any(), any(), any(), any())).thenReturn(Result.success(Unit))
            val onchain = OnchainActivity.create(
                id = "ldk-payment-id",
                txType = PaymentType.SENT,
                txId = "txid",
                value = 1uL,
                fee = 1uL,
                address = "address",
                timestamp = 0uL,
            )
            whenever(activityRepo.getActivityByPaymentId("txid")).thenReturn(Activity.Onchain(onchain))

            activityRepo.setContactOnceRecorded(PAYEE, "txid")

            assertEquals(0L, testScheduler.currentTime)
            verify(activityRepo).setContact(PAYEE, "txid")
            verify(activityRepo, never()).setContact(PAYEE, "txid", syncLdkPayments = false)
        }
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
    fun `ranks order open, needs check, failed, paid`() {
        assertEquals(PaykitOutcomeRank.OPEN, PaykitOutcomeRank.of(PaymentOutcome.Pending("a")))
        assertEquals(PaykitOutcomeRank.NEEDS_CHECK, PaykitOutcomeRank.of(PaymentOutcome.Uncertain("a")))
        assertEquals(
            PaykitOutcomeRank.NEEDS_CHECK,
            PaykitOutcomeRank.of(PaymentOutcome.RecordDivergent("a", byteArrayOf(1))),
        )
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
            notify = { notice, failure -> notices += notice to failure },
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
            swapHoldHash = { if (it == "a1") "holdhash" else null },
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
    fun `checks and usdt contacts kept on screen go once their store is deleted`() = runTest {
        val checksFile = File(folder.root, "payment-checks.json")
        val checks = PaykitPaymentChecks(
            PaykitJsonFile(checksFile, ListSerializer(PaykitPaymentCheck.serializer())) { emptyList() },
        )
        val contactsFile = File(folder.root, "usdt-contacts.json")
        val contacts = PaykitUsdtContacts(
            PaykitJsonFile(contactsFile, MapSerializer(String.serializer(), String.serializer())) { emptyMap() },
        )
        checks.save(PaykitPaymentCheck(attemptId = "a1"))
        contacts.set("quote-1", "pk1")

        checksFile.delete()
        contactsFile.delete()
        checks.reload()
        contacts.reload()

        assertEquals(listOf(emptyList<PaykitPaymentCheck>()), checks.checks.take(1).toList())
        assertEquals(listOf(emptyMap<String, String>()), contacts.contacts.take(1).toList())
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
        val serializer = MapSerializer(String.serializer(), String.serializer())
        PaykitUsdtContacts(PaykitJsonFile(file, serializer) { emptyMap() }).set("quote-1", "pk1")

        assertEquals("pk1", PaykitUsdtContacts(PaykitJsonFile(file, serializer) { emptyMap() }).contact("quote-1"))
    }
}
