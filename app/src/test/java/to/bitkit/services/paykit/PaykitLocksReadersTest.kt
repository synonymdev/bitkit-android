package to.bitkit.services.paykit

import com.synonym.paykit.AllowList
import com.synonym.paykit.AllowedPeer
import com.synonym.paykit.Amount
import com.synonym.paykit.ListEndpoint
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.PayeeRequest
import com.synonym.paykit.PayeeStatus
import com.synonym.paykit.RequestDestination
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import to.bitkit.data.backup.PaykitWalletBackupStore
import to.bitkit.ext.toHex
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.repositories.PubkyContactError
import to.bitkit.test.memoryKeychain
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class PaykitLocksReadersTest {
    private companion object {
        val SELLER = ByteArray(32) { 4 }
        val READER = ByteArray(32) { 5 }
        val OTHER = ByteArray(32) { 6 }
        const val ADDRESS = "bcrt1qw508d6qejxtdg4y5r3zarvary0c5xw7kygt080"
        const val SHOP_REFERENCE = "639767d3e38fe93aa1a384814d92aa2d"
        const val DEADLINE_MS = 1_500L
    }

    private val wallet = mock<NativeWallet>()
    private val backup = PaykitWalletBackupStore(memoryKeychain(), Json)
    private val paidAtMs = mutableMapOf<String, Long>()
    private val lookedFor = mutableListOf<PaykitSentRequest>()
    private val imported = mutableListOf<String>()
    private var importFailure: Throwable? = null
    private var onLookUp: suspend () -> Unit = {}
    private var canImport = true
    private var isRestorePending = false
    private var nowMs = 2_000L
    private var paymentsVersion = 0
    private var syncedAtMs: Long? = null
    private val unanswered = mutableSetOf<String>()
    private val sut = createSut()

    @Before
    fun setUp() {
        whenever { wallet.identity() }.thenReturn(SELLER)
        stubAllowList()
    }

    // As the real one: it tells a payment it found again only after the wallet took one in.
    private fun orderPayments(): PaykitOrderPayments {
        val told = mutableSetOf<Pair<Int, String>>()
        val payments = mock<PaykitOrderPayments>()
        whenever { payments.search(any()) }.thenAnswer { call ->
            val orders = call.getArgument<List<PaykitSentRequest>>(0)
            lookedFor += orders
            val found = orders.filter { it.id in paidAtMs && told.add(paymentsVersion to it.id) }.associate {
                it.id to PaykitOrderPayment(PaykitMethodAttempt.Rail.ONCHAIN, paidAtMs.getValue(it.id))
            }
            PaykitPaymentSearch(found, orders.map { it.id }.toSet() - unanswered)
        }
        return payments
    }

    private fun createSut() = PaykitLocksReaders(
        orderPayments = ::orderPayments,
        backup = backup,
        importReader = { seller, reader, isHandled ->
            assertEquals(publicKey(SELLER), seller)
            onLookUp()
            if (!isHandled()) imported += reader
            importFailure?.let { throw it }
            canImport
        },
        isRestorePending = { isRestorePending },
        syncedAtMs = { syncedAtMs },
        clock = object : Clock {
            override fun now() = Instant.fromEpochMilliseconds(nowMs)
        },
    )

    private fun stubAllowList(contacts: List<ByteArray> = emptyList(), blocked: List<ByteArray> = emptyList()) {
        val peers = contacts.map { AllowedPeer(it, kept = true, reply = null) }
        whenever { wallet.allowList() }.thenReturn(AllowList(peers, blocked, emptyList(), emptyList()))
    }

    private fun publicKey(bytes: ByteArray) = checkNotNull(PubkyPublicKeyFormat.fromBytes(bytes))

    private fun handled() = backup.load().locksReaders(SELLER)

    private fun pay(hash: Byte = 1, at: Long = 1_000) {
        paidAtMs[byteArrayOf(hash).toHex()] = at
        paymentsVersion++
    }

    /** Opens the wallet, checks [records] and closes it again. */
    private fun TestScope.check(
        vararg records: PayeeRequest,
        sut: PaykitLocksReaders = this@PaykitLocksReadersTest.sut,
    ) {
        val running = launch(UnconfinedTestDispatcher(testScheduler)) { sut.run(wallet) }
        sut.check(records.toList(), wallet)
        running.cancel()
    }

    @Test
    fun `a reader who paid in full and in time is saved once, also after a relaunch`() = runTest {
        pay()
        check(purchase())

        assertEquals(listOf(publicKey(READER)), imported)
        assertEquals(setOf(READER.toHex()), handled())
        assertEquals(1_500uL, lookedFor.single().sats)
        assertEquals(ADDRESS, lookedFor.single().address)

        pay(2)
        check(purchase(), purchase(hash = 2))
        check(purchase(), purchase(hash = 2), sut = createSut())
        assertEquals(1, imported.size)
    }

    @Test
    fun `a payment that looked late and shows as on time after a sync saves the reader`() = runTest {
        val running = launch(UnconfinedTestDispatcher(testScheduler)) { sut.run(wallet) }
        pay(at = DEADLINE_MS + 1)
        sut.check(listOf(purchase()), wallet)
        assertEquals(emptyList(), imported)

        pay(at = DEADLINE_MS)
        sut.check(listOf(purchase()), wallet)
        running.cancel()

        assertEquals(listOf(publicKey(READER)), imported)
    }

    @Test
    fun `a purchase that is not paid or too late saves nobody, and a later one counts`() = runTest {
        pay(2, at = DEADLINE_MS + 1)
        check(purchase(), purchase(hash = 2))

        assertEquals(emptyList(), imported)
        assertEquals(emptySet(), handled())

        pay(3, at = DEADLINE_MS)
        check(purchase(), purchase(hash = 2), purchase(hash = 3))
        assertEquals(listOf(publicKey(READER)), imported)
    }

    @Test
    fun `a reader whose payment the service credited is saved, also one this wallet can't see`() = runTest {
        val usdt = RequestDestination.Endpoints(listOf(ListEndpoint(PaykitUsdtProfile.IDENTIFIER, "0x11")))
        val inUsdt = purchase().copy(destination = usdt, amount = Amount("usdt", "5"))

        check(inUsdt.copy(status = PayeeStatus.ACCEPTED))
        check(inUsdt.copy(status = PayeeStatus.PROOF_RECEIVED))
        assertEquals(emptyList(), imported)

        check(
            inUsdt.copy(status = PayeeStatus.RECEIPTED),
            purchase(OTHER, hash = 2).copy(status = PayeeStatus.RECEIPTED),
        )
        assertEquals(listOf(READER, OTHER).map(::publicKey), imported)
        assertEquals(setOf(READER.toHex(), OTHER.toHex()), handled())
    }

    @Test
    fun `a credited request of a shop saves nobody`() = runTest {
        check(purchase().copy(paymentReference = SHOP_REFERENCE, status = PayeeStatus.RECEIPTED))

        assertEquals(emptyList(), imported)
    }

    @Test
    fun `a reader who can't be saved yet is tried again at the next receive`() = runTest {
        pay()
        canImport = false
        check(purchase())
        assertEquals(emptySet(), handled())

        canImport = true
        check(purchase())
        assertEquals(2, imported.size)
        assertEquals(setOf(READER.toHex()), handled())
    }

    @Test
    fun `only a connected service's Locks requests are looked at`() = runTest {
        pay()
        check(
            purchase().copy(paymentReference = SHOP_REFERENCE),
            purchase().copy(paymentReference = null),
            purchase().copy(label = null),
            purchase().copy(recurring = true),
        )

        verifyNoInteractions(wallet)
        assertEquals(emptyList(), lookedFor)
        assertEquals(emptyList(), imported)
    }

    @Test
    fun `a failed look-up is tried again later and holds nobody else up`() = runTest {
        pay()
        pay(2)
        importFailure = IllegalStateException("offline")
        val purchases = listOf(purchase(), purchase(OTHER, hash = 2))
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sut.run(wallet) }

        sut.check(purchases, wallet)
        assertEquals(listOf(READER, OTHER).map(::publicKey), imported)
        assertEquals(emptySet(), handled())

        importFailure = null
        nowMs += PaykitLocksReaders.RETRY_PAUSE.inWholeMilliseconds - 1
        sut.check(purchases, wallet)
        assertEquals(2, imported.size, "Each receive would ask again")

        nowMs += 1
        sut.check(purchases, wallet)
        assertEquals(4, imported.size)
        assertEquals(setOf(READER.toHex(), OTHER.toHex()), handled())
    }

    @Test
    fun `a look-up that failed for a closed wallet holds nobody up in the next one`() = runTest {
        pay()
        importFailure = IllegalStateException("offline")
        check(purchase())
        assertEquals(emptySet(), handled())

        importFailure = null
        check(purchase())

        assertEquals(2, imported.size)
        assertEquals(setOf(READER.toHex()), handled())
    }

    @Test
    fun `a reader paid before the sign-in is known is tried again at the next receive`() = runTest {
        pay()
        importFailure = PubkyContactError.SignInChanged
        check(purchase())
        importFailure = null
        check(purchase())

        assertEquals(2, imported.size)
        assertEquals(setOf(READER.toHex()), handled())
    }

    @Test
    fun `the user, a contact and a blocked person are handled without a look-up`() = runTest {
        stubAllowList(contacts = listOf(READER), blocked = listOf(OTHER))
        listOf<Byte>(1, 2, 3).forEach(::pay)

        check(purchase(), purchase(OTHER, hash = 2), purchase(SELLER, hash = 3))

        assertEquals(emptyList(), imported)
        assertEquals(listOf(READER, OTHER, SELLER).map { it.toHex() }.toSet(), handled())
    }

    @Test
    fun `nothing happens while a restore is pending or for a wallet that closed`() = runTest {
        pay()
        isRestorePending = true
        check(purchase())
        isRestorePending = false

        sut.check(listOf(purchase()), mock())
        val running = launch(UnconfinedTestDispatcher(testScheduler)) { sut.run(wallet) }
        running.cancel()

        assertEquals(emptyList(), lookedFor)
        assertEquals(emptyList(), imported)
        assertEquals(emptySet(), handled())
    }

    @Test
    fun `an unpaid request is searched for until the node synced well after its deadline`() = runTest {
        val purchases = listOf(purchase(), purchase(OTHER, hash = 2))
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sut.run(wallet) }
        fun searchedFor(): List<String> {
            lookedFor.clear()
            sut.check(purchases, wallet)
            return lookedFor.map { it.id }
        }
        val both = listOf("01", "02")
        val overAtMs = DEADLINE_MS + PaykitLocksReaders.LATE_BLOCKS.inWholeMilliseconds
        nowMs = overAtMs * 2

        assertEquals(both, searchedFor())
        syncedAtMs = overAtMs
        assertEquals(both, searchedFor(), "A block mined in time can still come in")

        syncedAtMs = overAtMs + 1
        unanswered += "02"
        assertEquals(both, searchedFor())
        assertEquals(listOf("02"), searchedFor(), "Its search didn't go through")
        pay(2, at = DEADLINE_MS)
        assertEquals(listOf("02"), searchedFor())

        assertEquals(listOf(publicKey(OTHER)), imported)
    }

    @Test
    fun `a reader another phone handled during the look-up isn't saved again`() = runTest {
        pay()
        onLookUp = { backup.update { it.withLocksReader(SELLER, READER) } }

        check(purchase())

        assertEquals(emptyList(), imported)
        assertEquals(setOf(READER.toHex()), handled())
    }

    private fun purchase(payer: ByteArray = READER, hash: Byte = 1) = PayeeRequest(
        record = byteArrayOf(hash),
        payer = payer,
        requestHash = byteArrayOf(hash),
        paymentReference = "locks-639767d3e38fe93aa1a384814d92aa2d",
        destination = RequestDestination.Endpoints(
            listOf(ListEndpoint(PaykitBitcoin.onchainIdentifiers().first(), ADDRESS)),
        ),
        amount = PaykitBitcoin.amount(1_500uL),
        label = "locks",
        attemptId = null,
        status = PayeeStatus.REQUESTED,
        stopReason = null,
        stoppedBy = null,
        divergent = false,
        recurring = false,
        recurrence = null,
        perPeriodEndpoints = false,
        createdAtMs = null,
        acceptanceCreatedAtMs = null,
        proposalExpiresAtMs = null,
        paymentDeadlineMs = DEADLINE_MS.toULong(),
        periodDeadlineS = null,
        acceptedEndpointIdentifiers = null,
        conversion = null,
        metadataJson = null,
        periods = emptyList(),
    )
}
