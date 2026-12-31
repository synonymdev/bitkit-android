package to.bitkit.repositories

import com.synonym.bitkitcore.OnchainActivity
import com.synonym.bitkitcore.PaymentType
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.data.AppCacheData
import to.bitkit.data.CacheStore
import to.bitkit.di.json
import to.bitkit.ext.create
import to.bitkit.models.ActiveOnchainAttemptBackup
import to.bitkit.models.WalletScope
import to.bitkit.onchain.OnchainOutpoint
import to.bitkit.onchain.OnchainPendingBroadcastEntry
import to.bitkit.onchain.OnchainPendingBroadcastEntry.Kind
import to.bitkit.onchain.OnchainPendingBroadcastEntry.State
import to.bitkit.onchain.OnchainStoredTransaction
import to.bitkit.onchain.OnchainWalletNotOpen
import to.bitkit.onchain.OnchainWalletService
import to.bitkit.services.ActivityService
import to.bitkit.services.CoreService
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.InMemoryDataStore
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Instant

class OnchainOpenPaymentsRepoTest : BaseUnitTest() {
    private companion object {
        const val ADDRESS = "bcrt1qrecipient"
        const val OTHER_ADDRESS = "bcrt1qsomebody"
        val ALICE = "pubky" + "y".repeat(52)
        val BOB = "pubky" + "b".repeat(52)
        val REQUEST = PaykitPaymentRequestId("request", ALICE)
    }

    private val entries = mutableListOf<OnchainPendingBroadcastEntry>()
    private var entriesError: Throwable? = null
    private var attempt: OnchainSendAttempt? = null
    private var attemptError: Throwable? = null
    private val activities = mutableMapOf<String, OnchainActivity>()
    private var activitiesError: Throwable? = null
    private val details = mutableMapOf<String, OnchainStoredTransaction>()
    private var proofs = emptyList<PendingPaykitPaymentProof>()
    private var exit: SparkExitFundingRelease.Exit? = SparkExitFundingRelease.Exit(null, emptyList())
    private val drains = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private val attemptChanges = MutableStateFlow(0L)
    private val cache = CacheStore(InMemoryDataStore(AppCacheData()))

    private val wallet = mock<OnchainWalletService> {
        on { drains } doReturn drains
        onBlocking { pendingBroadcasts() } doSuspendableAnswer {
            entriesError?.let { throw it }
            entries.toList()
        }
    }
    private val attemptStore = mock<OnchainSendAttemptStore> {
        on { backupStateVersion } doReturn attemptChanges
        onBlocking { current() } doSuspendableAnswer {
            attemptError?.let { throw it }
            attempt
        }
    }
    private val activityService = mock<ActivityService>()
    private val coreService = mock<CoreService> { on { activity } doReturn activityService }
    private val proofStore = mock<PaykitPaymentProofStore>()
    private var wipes = 0
    private val lightningRepo = mock<LightningRepo> {
        on { notWipedSinceNow() } doAnswer {
            val before = wipes
            val isSameWallet = { wipes == before }
            isSameWallet
        }
    }
    private lateinit var sut: OnchainOpenPaymentsRepo

    @Before
    fun setUp() {
        whenever(proofStore.load()).thenAnswer { proofs }
        whenever { activityService.onchainActivitiesByTxId(any(), anyOrNull()) }.doSuspendableAnswer {
            activitiesError?.let { throw it }
            activities.filterKeys { key -> key in it.getArgument<Collection<String>>(0) }
        }
        whenever { activityService.storedOnchainTransaction(any(), anyOrNull()) }.doSuspendableAnswer {
            details[it.getArgument<String>(0)]
        }
        sut = repo()
    }

    /** The repo as the app has it after a restart: the same cache, nothing in memory. */
    private fun repo() = OnchainOpenPaymentsRepo(
        testDispatcher,
        wallet,
        attemptStore,
        proofStore,
        coreService,
        cache,
        lightningRepo,
    ).also { it.sparkExit = { exit } }

    private fun entry(
        txid: String,
        state: State = State.DROPPED,
        kind: Kind = Kind.SEND,
        replaces: String? = null,
    ) = OnchainPendingBroadcastEntry(txid, state, kind, 141uL, replaces, Instant.fromEpochSeconds(1))

    private fun attempt(vararg txids: String, isTransfer: Boolean = false, contact: String? = null) =
        OnchainSendAttempt(
            walletId = "wallet0", attemptId = "attempt", requestId = null, orderId = null, address = ADDRESS,
            amountSats = 1_000uL, isMaxAmount = false, feeRateSatsPerVByte = 3uL, isTransfer = isTransfer,
            channelId = null, tags = emptyList(), evidence = OnchainSendEvidence.Unknown, txid = txids.last(),
            originalInputs = listOf(OnchainOutpoint("11", 0u)), candidateTxids = txids.toList(),
            backupFollowup = ActiveOnchainAttemptBackup.Followup(
                feeSats = "0",
                tags = emptyList(),
                createdAtMillis = "1",
                channelId = null,
                contact = contact?.let(::JsonPrimitive),
            ),
        )

    private fun activity(
        txid: String,
        address: String = ADDRESS,
        contact: String? = null,
        isTransfer: Boolean = false,
    ) {
        activities[txid] = OnchainActivity.create(
            walletId = WalletScope.default, id = txid, txId = txid, txType = PaymentType.SENT, value = 1_000uL,
            fee = 141uL, address = address, timestamp = 1uL, contact = contact, isTransfer = isTransfer,
        )
    }

    private fun proof(txid: String, requestId: PaykitPaymentRequestId = REQUEST) = PendingPaykitPaymentProof(
        identity = BOB,
        requestId = requestId,
        paymentEndpointIdentifier = "onchain",
        kind = PaykitPaymentProofKind.Onchain,
        paymentStarted = true,
        paymentIdentifier = txid,
    )

    private suspend fun listed(): List<String> {
        sut.refresh()
        return sut.openPayments.value.map { it.txid }
    }

    @Test
    fun `the note of another payment stays at every version, also after a restart`() = test {
        entries += entry("aa")
        entries += entry("bb", replaces = "aa", kind = Kind.FEE_BUMP)
        entries += entry("xx")
        listed()

        assertTrue(sut.markPaidOtherwise(listOf("aa")))
        assertFalse(sut.markPaidOtherwise(listOf("aa")))
        assertEquals(listOf(true, false), sut.openPayments.value.map { it.isPaidOtherwise })

        sut = repo()
        listed()
        assertEquals(listOf(true, false), sut.openPayments.value.map { it.isPaidOtherwise })

        // Taken back, as that payment was not made
        assertTrue(sut.markPaidOtherwise(listOf("aa"), isPaidOtherwise = false))
        assertEquals(listOf(false, false), sut.openPayments.value.map { it.isPaidOtherwise })
        sut = repo()
        listed()
        assertEquals(listOf(false, false), sut.openPayments.value.map { it.isPaidOtherwise })
    }

    @Test
    fun `a replaced payment does not count while the newer one can go through`() = test {
        entries += entry("aa")
        activity("aa", contact = ALICE)
        listed()
        sut.markReplaced(listOf("aa"), "CC")

        // Its send is open, it has a record, a server has it, and its fee was raised
        attempt = attempt("cc", contact = BOB)
        assertEquals("other", conflict(contact = ALICE))
        attempt = null
        for (state in listOf(State.UNKNOWN, State.ACCEPTED)) {
            entries.removeAll { it.txid != "aa" }
            entries += entry("cc", state)
            listed()
            assertTrue(sut.openPayments.value.first { it.txid == "aa" }.isReplaced, "$state")
            assertEquals(emptyList(), sut.droppedToSame(OnchainPaymentEvidence(contactPublicKey = ALICE)))
        }
        entries.removeAll { it.txid != "aa" }
        entries += entry("dd", State.ACCEPTED, Kind.FEE_BUMP, replaces = "cc")
        assertEquals("none", conflict(contact = ALICE))

        // Not before the wallet is open after a restart: nothing tells then that the newer one is out
        sut = repo()
        entriesError = OnchainWalletNotOpen()
        val new = OnchainPaymentEvidence(contactPublicKey = ALICE)
        assertEquals("same aa", conflict(contact = ALICE))
        assertIs<OnchainOpenPaymentsUnreadable>(sut.unattendedPaymentConflict(new).exceptionOrNull())

        // The note stayed
        entriesError = null
        assertEquals(OnchainOpenPaymentConflict.None, sut.unattendedPaymentConflict(new).getOrThrow())
    }

    @Test
    fun `a payment that was to be replaced by one that was never sent stays open`() = test {
        val new = OnchainPaymentEvidence(contactPublicKey = ALICE)
        entries += entry("aa")
        activity("aa", contact = ALICE)
        attempt = attempt("cc").copy(txid = null, originalInputs = null, candidateTxids = emptyList())
        listed()
        sut.markReplaced(listOf("aa"), "cc")

        // The app ended after the note, and starts again before the wallet is open
        sut = repo()
        entriesError = OnchainWalletNotOpen()
        assertEquals("same aa", conflict(contact = ALICE))
        assertIs<OnchainOpenPaymentsUnreadable>(sut.unattendedPaymentConflict(new).exceptionOrNull())
        entriesError = null
        assertEquals("same aa", conflict(contact = ALICE))

        // Once its send is released the note is forgotten, so the next start needs no records
        attempt = null
        assertIs<OnchainOpenPaymentConflict.Same>(sut.unattendedPaymentConflict(new).getOrThrow())
        assertEquals(listOf(StoredOnchainOpenPayment(listOf("aa"))), cache.data.first().openPayments)
        sut = repo()
        entriesError = OnchainWalletNotOpen()
        assertIs<OnchainOpenPaymentConflict.Same>(sut.unattendedPaymentConflict(new).getOrThrow())
    }

    @Test
    fun `a replaced payment does not count while a retry of the newer one, built anew, is out`() = test {
        entries += entry("aa")
        activity("aa", contact = ALICE)
        listed()
        sut.markReplaced(listOf("aa"), "cc")
        attempt = attempt("cc", contact = BOB)
        assertEquals("other", conflict(contact = ALICE))

        // Its record names no earlier version, with and without the record of that one
        attempt = attempt("cc", "dd", contact = BOB)
        entries += entry("cc")
        entries += entry("dd", State.UNKNOWN)
        assertEquals("other", conflict(contact = ALICE))
        entries.removeAll { it.txid == "cc" }
        assertEquals("other", conflict(contact = ALICE))

        // Also when the journal is done with it
        attempt = null
        entries.removeAll { it.txid == "dd" }
        entries += entry("dd", State.ACCEPTED)
        assertEquals("none", conflict(contact = ALICE))
    }

    @Test
    fun `the note of a newer payment stays while that one is prepared`() = test {
        val prepared = attempt("cc", contact = BOB)
        entries += entry("aa")
        activity("aa", contact = ALICE)
        attempt = prepared.copy(txid = null, originalInputs = null, candidateTxids = emptyList())
        listed()
        sut.markReplaced(listOf("aa"), "cc")

        // It can still end before anything is sent
        assertEquals("same aa", conflict(contact = ALICE))

        attempt = prepared
        assertEquals("other", conflict(contact = ALICE))
    }

    @Test
    fun `before the first read with the wallet's records a payment no user sees fails`() = test {
        val new = OnchainPaymentEvidence(contactPublicKey = ALICE)
        entriesError = OnchainWalletNotOpen()
        assertIs<OnchainOpenPaymentsUnreadable>(sut.unattendedPaymentConflict(new).exceptionOrNull())
        assertEquals("none", conflict(contact = ALICE))

        entriesError = null
        assertEquals(OnchainOpenPaymentConflict.None, sut.unattendedPaymentConflict(new).getOrThrow())

        sut = repo()
        entriesError = OnchainWalletNotOpen()
        assertEquals(OnchainOpenPaymentConflict.None, sut.unattendedPaymentConflict(new).getOrThrow())

        // As a restore and a new wallet do
        cache.update { it.withoutDeviceOnlyFields() }
        assertTrue(sut.unattendedPaymentConflict(new).isFailure)
    }

    @Test
    fun `a payment is open again once the newer one is dropped or was never sent`() = test {
        entries += entry("aa")
        activity("aa", contact = ALICE)
        listed()
        sut.markReplaced(listOf("aa"), "cc")

        assertEquals("same aa", conflict(contact = ALICE))
        assertFalse(sut.openPayments.value.single().isReplaced)

        // Both can be sent again, and the newer one is the one to ask about
        entries += entry("cc")
        activity("cc", contact = ALICE)
        assertEquals("same cc", conflict(contact = ALICE))
        assertEquals(listOf(false, false), sut.openPayments.value.map { it.isReplaced })
        val dropped = sut.droppedToSame(OnchainPaymentEvidence(contactPublicKey = ALICE)).map { it.txid }
        assertEquals(listOf("cc", "aa"), dropped)
    }

    @Test
    fun `a transfer is one by its activity or its attempt, not by the address of an exit`() = test {
        entries += entry("aa")
        exit = SparkExitFundingRelease.Exit(null, listOf(mock { on { address } doReturn ADDRESS }))
        activity("aa")
        listed()
        assertTrue(sut.openPayments.value.single().isTransfer)
        assertEquals(null, sut.openTransfer())

        activity("aa", isTransfer = true)
        listed()
        assertEquals("aa", sut.openTransfer()?.txid)

        entries.clear()
        activities.clear()
        attempt = attempt("bb", isTransfer = true)
        listed()
        assertEquals("bb", sut.openTransfer()?.txid)
    }

    // region the list

    @Test
    fun `dropped and unknown payments are open, accepted ones and children are not`() = test {
        for (state in listOf(State.DROPPED, State.UNKNOWN)) {
            entries.clear()
            entries += listOf(
                entry("aa", state),
                entry("bb", state, Kind.SEND_ALL),
                entry("cc", state, Kind.FEE_BUMP, replaces = "gone"),
                entry("dd", state, Kind.CPFP),
                entry("ee", State.ACCEPTED),
            )
            assertEquals(listOf("aa", "bb", "cc"), listed())
            val expected = if (state == State.DROPPED) {
                OnchainOpenPayment.State.DROPPED
            } else {
                OnchainOpenPayment.State.UNKNOWN
            }
            assertTrue(sut.openPayments.value.all { it.state == expected && it.attempt == null })
        }
    }

    @Test
    fun `an unknown bump is left out while any version before it is accepted, a dropped one is not`() = test {
        entries += entry("aa", State.ACCEPTED)
        entries += entry("bb", State.UNKNOWN, Kind.FEE_BUMP, replaces = "aa")
        entries += entry("cc", State.UNKNOWN, Kind.FEE_BUMP, replaces = "bb")
        assertEquals(emptyList(), listed())

        entries[2] = entry("cc", State.DROPPED, Kind.FEE_BUMP, replaces = "bb")
        assertEquals(listOf("cc"), listed())
    }

    @Test
    fun `linked entries are one payment with the state of the newest and the ids of all`() = test {
        entries += entry("aa", State.DROPPED)
        entries += entry("xx", State.DROPPED)
        entries += entry("bb", State.UNKNOWN, Kind.FEE_BUMP, replaces = "aa")
        sut.refresh()

        val payment = sut.openPayments.value.first()
        assertEquals("bb", payment.txid)
        assertEquals(OnchainOpenPayment.State.UNKNOWN, payment.state)
        assertEquals(listOf("aa", "bb"), payment.txids)
        assertEquals(2, sut.openPayments.value.size)

        // The older version keeps its place when the wallet no longer has a record of it
        entries.removeAt(0)
        entries[1] = entry("bb", State.DROPPED, Kind.FEE_BUMP)
        sut.refresh()
        assertEquals(listOf("aa", "bb"), sut.openPayments.value.last().txids)
    }

    @Test
    fun `the newest version is the one no other replaces, also when the wallet lists it first`() = test {
        // The wallet sorts by second and id, so a bump in the same second can come before what it replaces
        entries += entry("aa", State.DROPPED, Kind.FEE_BUMP, replaces = "zz")
        entries += entry("zz", State.UNKNOWN)
        sut.refresh()

        val payment = sut.openPayments.value.single()
        assertEquals("aa", payment.txid)
        assertEquals(OnchainOpenPayment.State.DROPPED, payment.state)
        assertEquals(listOf("zz", "aa"), payment.txids)

        // Before the wallet is open, the last id of the copy is the newest one
        sut = repo()
        entriesError = OnchainWalletNotOpen()
        assertEquals(listOf("aa"), listed())
    }

    @Test
    fun `a version the journal lacks has its place before the one that replaced it`() = test {
        attempt = attempt("zz", "aa")
        entries += entry("aa", State.DROPPED, Kind.FEE_BUMP, replaces = "mm")
        entries += entry("mm", State.UNKNOWN, Kind.FEE_BUMP, replaces = "zz")
        entries += entry("zz", State.UNKNOWN)
        sut.refresh()

        val payment = sut.openPayments.value.single()
        assertEquals("aa", payment.txid)
        assertEquals(OnchainOpenPayment.State.DROPPED, payment.state)
        assertEquals(listOf("zz", "mm", "aa"), payment.txids)
    }

    @Test
    fun `a version without a record does not split its payment`() = test {
        entries += entry("aa", State.DROPPED)
        entries += entry("bb", State.UNKNOWN, Kind.FEE_BUMP, replaces = "aa")
        entries += entry("cc", State.UNKNOWN, Kind.FEE_BUMP, replaces = "bb")
        assertEquals(listOf("cc"), listed())

        entries.removeAt(1)
        for (open in listOf(null, attempt("aa"))) {
            attempt = open
            sut.refresh()
            val payment = sut.openPayments.value.single()
            assertEquals("cc", payment.txid)
            assertEquals(OnchainOpenPayment.State.UNKNOWN, payment.state)
            assertEquals(listOf("aa", "bb", "cc"), payment.txids)
        }
        assertEquals(1, cache.data.first().openPayments.size)
    }

    @Test
    fun `an attempt and its entries are one payment, and the newest version with an entry decides`() = test {
        attempt = attempt("AA", "bb")
        entries += entry("aa", State.UNKNOWN)
        entries += entry("bb", State.DROPPED, Kind.FEE_BUMP, replaces = "aa")
        sut.refresh()

        val payment = sut.openPayments.value.single()
        assertEquals("bb", payment.txid)
        assertEquals(listOf("aa", "bb"), payment.txids)
        assertEquals(OnchainOpenPayment.State.DROPPED, payment.state)
        assertEquals(attempt, payment.attempt)
    }

    @Test
    fun `an open attempt without an entry is listed, also after a restart, and a closed one is not`() = test {
        attempt = attempt("aa")
        assertEquals(listOf("aa"), listed())

        sut = repo()
        entriesError = OnchainWalletNotOpen()
        assertEquals(listOf("aa"), listed())
        assertEquals(OnchainOpenPayment.State.UNKNOWN, sut.openPayments.value.single().state)

        entriesError = null
        attempt = attempt("aa").copy(evidence = OnchainSendEvidence.Accepted)
        assertEquals(emptyList(), listed())
    }

    @Test
    fun `the cancel of an attempt is no payment, by its id or by what it cost`() = test {
        attempt = attempt("aa").copy(releaseTxid = "CC")
        entries += entry("cc", State.UNKNOWN, Kind.SEND_ALL)
        assertEquals(listOf("aa"), listed())

        // After the attempt closed, only the stored details tell: the wallet lost exactly the fee
        attempt = null
        assertEquals(listOf("cc"), listed())
        details["cc"] = OnchainStoredTransaction(emptyList(), emptyList(), netSats = -142)
        assertEquals(listOf("cc"), listed())
        details["cc"] = OnchainStoredTransaction(emptyList(), emptyList(), netSats = -141)
        assertEquals(emptyList(), listed())
    }

    @Test
    fun `transfers and exit funding stay in the list with a mark`() = test {
        entries += listOf(entry("aa"), entry("bb"), entry("cc"))
        activity("aa", isTransfer = true)
        activity("bb", address = "exit")
        activity("cc")
        attempt = attempt("dd", isTransfer = true)
        exit = SparkExitFundingRelease.Exit(null, listOf(mock { on { address } doReturn "exit" }))
        sut.refresh()

        assertEquals(listOf(true, true, false, true), sut.openPayments.value.map { it.isTransfer })
    }

    @Test
    fun `a payment stays until the wallet removes its entry`() = test {
        entries += entry("aa")
        assertEquals(listOf("aa"), listed())
        // Another payment that spent its coin
        entries += entry("bb", State.ACCEPTED)
        assertEquals(listOf("aa"), listed())
        entries.removeAt(0)
        assertEquals(emptyList(), listed())
    }

    @Test
    fun `a failed read keeps the last list`() = test {
        entries += entry("aa")
        listed()
        entries.clear()

        entriesError = IllegalStateException("store")
        assertEquals(listOf("aa"), listed())
        assertEquals(OnchainOpenPayment.State.DROPPED, sut.openPayments.value.single().state)

        entriesError = null
        attemptError = IllegalStateException("keychain")
        assertEquals(listOf("aa"), listed())
    }

    @Test
    fun `a reading of now has the present records and fails without them`() = test {
        entries += entry("aa", state = State.UNKNOWN)
        listed()
        entries[0] = entry("aa")
        assertEquals(listOf(OnchainOpenPayment.State.DROPPED), sut.readNow().map { it.state })
        assertTrue(sut.isDropped("AA"))
        assertFalse(sut.isDropped("bb"))

        attemptError = IllegalStateException("journal")
        assertIs<OnchainOpenPaymentsUnreadable>(runCatching { sut.readNow() }.exceptionOrNull())
        attemptError = null
        entriesError = OnchainWalletNotOpen()
        assertIs<OnchainWalletNotOpen>(runCatching { sut.readNow() }.exceptionOrNull())
        assertIs<OnchainWalletNotOpen>(runCatching { sut.isDropped("aa") }.exceptionOrNull())
    }

    @Test
    fun `a closed attempt is taken from its payment while the wallet's records cannot be read`() = test {
        val open = attempt("aa")
        attempt = open
        entries += entry("aa")
        listed()
        entriesError = IllegalStateException("store")

        attemptError = IllegalStateException("keychain")
        assertEquals(listOf("aa"), listed())
        assertEquals(open, sut.openPayments.value.single().attempt)

        attemptError = null
        assertEquals(listOf("aa"), listed())
        assertEquals(open, sut.openPayments.value.single().attempt)

        attempt = open.copy(evidence = OnchainSendEvidence.Accepted)
        assertEquals(listOf("aa"), listed())
        assertEquals(null, sut.openPayments.value.single().attempt)
    }

    @Test
    fun `the list follows each drain and each change of the journal`() = test {
        sut.start()
        entries += entry("aa")
        drains.emit(Unit)
        assertEquals(listOf("aa"), sut.openPayments.value.map { it.txid })

        attempt = attempt("bb")
        attemptChanges.value++
        assertEquals(listOf("aa", "bb"), sut.openPayments.value.map { it.txid })
    }

    // endregion

    // region the stored copy

    @Test
    fun `the stored copy is the list until the wallet is open, and the first read replaces it`() = test {
        val stored = listOf(StoredOnchainOpenPayment(listOf("aa", "bb"), isPaidOtherwise = true))
        cache.update { it.copy(openPayments = stored) }
        entriesError = OnchainWalletNotOpen()

        assertEquals(listOf("bb"), listed())
        assertTrue(sut.openPayments.value.single().isPaidOtherwise)

        entriesError = null
        entries += entry("bb")
        entries += entry("cc")
        assertEquals(listOf("bb", "cc"), listed())
        assertEquals(listOf(true, false), sut.openPayments.value.map { it.isPaidOtherwise })
        assertEquals(
            stored + StoredOnchainOpenPayment(listOf("cc")),
            cache.data.first().openPayments,
        )

        entries.clear()
        assertEquals(emptyList(), listed())
        assertEquals(emptyList(), cache.data.first().openPayments)
    }

    @Test
    fun `nothing is left of the list once the cache is cleared`() = test {
        sut.start()
        entries += entry("aa")
        drains.emit(Unit)
        assertEquals(1, sut.openPayments.value.size)

        cache.reset()
        assertEquals(emptyList(), sut.openPayments.value)

        entriesError = OnchainWalletNotOpen()
        assertEquals(emptyList(), listed())
    }

    @Test
    fun `a read that a wipe overtook writes nothing back`() = test {
        entries += entry("aa")
        listed()
        entries += entry("bb")
        whenever { wallet.pendingBroadcasts() }.doSuspendableAnswer {
            cache.reset()
            entries.toList()
        }

        sut.refresh()

        assertEquals(emptyList(), cache.data.first().openPayments)
    }

    @Test
    fun `a read that a wipe overtook writes nothing, also when no copy was stored before it`() = test {
        entries += entry("aa")
        whenever { wallet.pendingBroadcasts() }.doSuspendableAnswer {
            wipes++
            cache.reset()
            entries.toList()
        }

        assertEquals(emptyList(), listed())

        assertEquals(emptyList(), cache.data.first().openPayments)
    }

    @Test
    fun `the copy is in no backup and no log, and a cache without it reads`() {
        val data = AppCacheData(
            openPayments = listOf(StoredOnchainOpenPayment(listOf("aa"))),
            heldRequests = listOf(HeldPaymentRequest(REQUEST, "aa")),
            replacedRequests = listOf(ReplacedPaymentRequest(REQUEST, listOf("aa"), "bb")),
        )

        assertFalse(data.copy(isOpenPaymentsRead = true).withoutDeviceOnlyFields().isOpenPaymentsRead)
        for (copy in listOf(data.withoutDeviceOnlyFields(), data.withoutPaymentDetails())) {
            assertEquals(emptyList(), copy.openPayments)
            assertEquals(emptyList(), copy.heldRequests)
            assertEquals(emptyList(), copy.replacedRequests)
        }
        assertEquals(emptyList(), json.decodeFromString<AppCacheData>("{}").openPayments)
        assertEquals(data, json.decodeFromString<AppCacheData>(json.encodeToString(data)))
    }

    @Test
    fun `the note of a held request names its latest payment and goes with the request`() = test {
        val other = PaykitPaymentRequestId("other", BOB)
        val payments = listOf("aa", "bb").map { OnchainOpenPayment(it, listOf(it), OnchainOpenPayment.State.DROPPED) }
        payments.forEach { sut.noteHeldRequest(REQUEST, it) }
        sut.noteHeldRequest(other, payments.first())
        val held = listOf(HeldPaymentRequest(REQUEST, "bb"), HeldPaymentRequest(other, "aa"))
        assertEquals(held, cache.data.first().heldRequests)

        sut.keepHeldRequests(setOf(REQUEST), ended = emptySet())
        assertEquals(held.take(1), cache.data.first().heldRequests)
    }

    @Test
    fun `a request that Paykit could not mark is noted for its period until it ends`() = test {
        val period = REQUEST.copy(billingPeriodStartsAt = "2026-09-01T00:00:00Z")
        val payment = OnchainOpenPayment("aa", listOf("aa"), OnchainOpenPayment.State.DROPPED)
        sut.noteHeldRequest(period, payment)
        assertFalse(sut.isUnmarkedRequest(period))

        sut.noteUnmarkedRequest(period)
        assertTrue(sut.isUnmarkedRequest(period))
        assertFalse(sut.isUnmarkedRequest(period.copy(billingPeriodStartsAt = "2026-10-01T00:00:00Z")))
        assertFalse(sut.isUnmarkedRequest(REQUEST))
        assertEquals("aa", sut.heldRequestTxid(period))

        sut.forgetUnmarkedRequest(period)
        assertFalse(sut.isUnmarkedRequest(period))
        assertEquals("aa", sut.heldRequestTxid(period))
        sut.noteUnmarkedRequest(REQUEST)
        sut.forgetUnmarkedRequest(REQUEST)
        assertEquals(listOf(period), cache.data.first().heldRequests.map { it.requestId })
        sut.noteUnmarkedRequest(period)

        // It is being paid
        sut.keepHeldRequests(setOf(REQUEST), ended = emptySet())
        assertTrue(sut.isUnmarkedRequest(period))
        sut.keepHeldRequests(setOf(REQUEST), ended = setOf(period))
        assertFalse(sut.isUnmarkedRequest(period))
    }

    // endregion

    // region the comparison with a new payment

    @Test
    fun `a payment no user sees fails while the journal cannot be read, and not while the wallet is closed`() = test {
        val new = OnchainPaymentEvidence(ADDRESS)
        entries += entry("aa")
        assertIs<OnchainOpenPaymentConflict.Unknown>(
            sut.unattendedPaymentConflict(new.copy(address = "bcrt1qelse")).getOrThrow(),
        )

        entriesError = OnchainWalletNotOpen()
        activity("aa")
        assertIs<OnchainOpenPaymentConflict.Same>(sut.unattendedPaymentConflict(new).getOrThrow())

        attemptError = IllegalStateException("journal")
        assertIs<OnchainOpenPaymentsUnreadable>(sut.unattendedPaymentConflict(new).exceptionOrNull())
    }

    @Test
    fun `a payment no user sees fails while it cannot be read to whom an open one went`() = test {
        val new = OnchainPaymentEvidence(contactPublicKey = ALICE)
        entries += entry("aa")
        activity("aa", contact = BOB)
        assertEquals(OnchainOpenPaymentConflict.Other, sut.unattendedPaymentConflict(new).getOrThrow())

        activitiesError = IllegalStateException("activities")
        assertTrue(sut.unattendedPaymentConflict(new).isFailure)
        activitiesError = null

        // The proof can name another person than the activity
        whenever(proofStore.load()).thenThrow(IllegalStateException("proofs"))
        assertTrue(sut.unattendedPaymentConflict(new).isFailure)
        // With a user at the screen the rest still counts
        assertEquals(OnchainOpenPaymentConflict.Other, sut.openPaymentConflict(new))
    }

    private suspend fun conflict(
        address: String? = null,
        contact: String? = null,
        requestId: PaykitPaymentRequestId? = null,
    ): String {
        sut.refresh()
        return when (val it = sut.openPaymentConflict(OnchainPaymentEvidence(address, contact, requestId))) {
            OnchainOpenPaymentConflict.None -> "none"
            OnchainOpenPaymentConflict.Other -> "other"
            is OnchainOpenPaymentConflict.Same -> "same ${it.payment.txid}"
            is OnchainOpenPaymentConflict.Unknown -> "unknown ${it.payment.txid}"
        }
    }

    @Test
    fun `without an open payment to a person there is no conflict`() = test {
        assertEquals("none", conflict(ADDRESS, ALICE))

        entries += entry("aa")
        activity("aa", isTransfer = true)
        assertEquals("none", conflict(ADDRESS, ALICE))
    }

    @Test
    fun `the same request, address or contact is the same, two contacts are others, the rest is unknown`() = test {
        entries += entry("aa")
        activity("aa", contact = ALICE)
        assertEquals("same aa", conflict(ADDRESS))
        assertEquals("same aa", conflict(ADDRESS.uppercase(), BOB))
        assertEquals("same aa", conflict(OTHER_ADDRESS, ALICE))
        assertEquals("other", conflict(OTHER_ADDRESS, BOB))
        assertEquals("unknown aa", conflict(OTHER_ADDRESS))
        assertEquals("unknown aa", conflict())

        activity("aa")
        assertEquals("unknown aa", conflict(OTHER_ADDRESS, BOB))

        activities.clear()
        assertEquals("unknown aa", conflict(ADDRESS, ALICE))
        activitiesError = IllegalStateException("database")
        assertEquals("unknown aa", conflict(ADDRESS, ALICE))
    }

    @Test
    fun `a proof tells the request and its payee`() = test {
        entries += entry("aa")
        proofs = listOf(proof("AA"))
        assertEquals("same aa", conflict(requestId = REQUEST, contact = BOB))
        assertEquals("same aa", conflict(contact = ALICE))
        assertEquals("other", conflict(contact = BOB))

        // The proof of another payment tells nothing about this one
        proofs = listOf(proof("bb"))
        assertEquals("unknown aa", conflict(requestId = REQUEST))
    }

    @Test
    fun `an attempt tells its address, contact and request without an activity`() = test {
        attempt = attempt("aa", contact = ALICE)
        assertEquals("same aa", conflict(ADDRESS.uppercase()))
        assertEquals("same aa", conflict(contact = ALICE))
        assertEquals("other", conflict(OTHER_ADDRESS, BOB))

        attempt = attempt("aa").copy(requestId = REQUEST)
        assertEquals("same aa", conflict(requestId = REQUEST))
    }

    @Test
    fun `what hangs on an older version counts`() = test {
        entries += entry("aa")
        entries += entry("bb", kind = Kind.FEE_BUMP, replaces = "aa")
        activity("aa", contact = ALICE)

        assertEquals("same bb", conflict(contact = ALICE))
    }

    @Test
    fun `of several payments the same one goes before an unknown one, and the newest before older ones`() = test {
        entries += listOf(entry("aa"), entry("bb"), entry("cc"), entry("dd"))
        activity("aa", contact = ALICE)
        activity("bb", address = OTHER_ADDRESS)
        activity("cc", address = OTHER_ADDRESS)
        activity("dd", address = OTHER_ADDRESS, contact = BOB)

        assertEquals("same aa", conflict(contact = ALICE))
        assertEquals("same dd", conflict(contact = BOB))
        assertEquals("unknown cc", conflict("bcrt1qnew", "pubky" + "o".repeat(52)))
    }

    @Test
    fun `a closed wallet answers from the stored copy`() = test {
        cache.update { it.copy(openPayments = listOf(StoredOnchainOpenPayment(listOf("aa")))) }
        entriesError = OnchainWalletNotOpen()
        activity("aa", contact = ALICE)

        val answer = sut.openPaymentConflict(OnchainPaymentEvidence(contactPublicKey = ALICE))

        assertEquals("aa", (answer as OnchainOpenPaymentConflict.Same).payment.txid)
        assertFalse(answer.payment.isTransfer)
    }

    // endregion
}
