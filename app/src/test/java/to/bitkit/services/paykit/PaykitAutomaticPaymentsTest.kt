package to.bitkit.services.paykit

import com.synonym.paykit.AllowList
import com.synonym.paykit.AllowancePeriodUsage
import com.synonym.paykit.AllowanceRole
import com.synonym.paykit.AllowanceStatus
import com.synonym.paykit.AllowanceTotals
import com.synonym.paykit.AllowanceUsage
import com.synonym.paykit.AllowanceView
import com.synonym.paykit.AllowedPeer
import com.synonym.paykit.Amount
import com.synonym.paykit.DeliveryEvent
import com.synonym.paykit.EntryReceipt
import com.synonym.paykit.InboxEvent
import com.synonym.paykit.KeptPeer
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.NotNowKind
import com.synonym.paykit.OneTimeRequest
import com.synonym.paykit.OneTimeRequestStatus
import com.synonym.paykit.PaymentDecision
import com.synonym.paykit.PaymentEntry
import com.synonym.paykit.PaymentOutcome
import com.synonym.paykit.PaymentRefusal
import com.synonym.paykit.PaymentResult
import com.synonym.paykit.PriorPaymentDoubt
import com.synonym.paykit.RefusalKind
import com.synonym.paykit.RequestId
import com.synonym.paykit.RequestLists
import com.synonym.paykit.StorageException
import com.synonym.paykit.WalletEvent
import com.synonym.paykit.WalletEventData
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletFailure
import com.synonym.paykit.WalletReceiveReport
import com.synonym.paykit.WalletRestoreState
import dagger.Lazy
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.lightningdevkit.ldknode.ChannelDetails
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.App
import to.bitkit.CurrentActivity
import to.bitkit.data.PubkyStoreData
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.backup.PaykitWalletBackupStore
import to.bitkit.data.entities.TransferEntity
import to.bitkit.ext.fromHex
import to.bitkit.ext.toHex
import to.bitkit.ext.totalNextOutboundHtlcLimitSats
import to.bitkit.models.NodeLifecycleState
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.models.TransferType
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.LightningState
import to.bitkit.repositories.SparkExitFixtures
import to.bitkit.repositories.SparkExitRecord
import to.bitkit.repositories.SparkExitRepo
import to.bitkit.repositories.SparkExitState
import to.bitkit.repositories.TransferRepo
import to.bitkit.test.memoryKeychain
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class PaykitAutomaticPaymentsTest {
    companion object {
        private val PAYEE_BYTES = ByteArray(32) { 1 }
        private val PAYEE = checkNotNull(PubkyPublicKeyFormat.fromBytes(PAYEE_BYTES))
        private val OTHER_PAYEE_BYTES = ByteArray(32) { 2 }
        private val OTHER_PAYEE = checkNotNull(PubkyPublicKeyFormat.fromBytes(OTHER_PAYEE_BYTES))
        private const val ALLOWANCE = "0303"
        private const val PER_PAYMENT = 5_000uL
        private const val MINUTE = 60_000L

        /** The calls of the wallet that wait for a payment under an Allowance, and the list a screen gets by one. */
        private val REST = setOf("recurringForLists", "payments", "resumePayments")
    }

    @get:Rule
    val folder = TemporaryFolder()

    private val nativeWallet = mock<NativeWallet>()
    private val received = mutableListOf<OneTimeRequest>()
    private var leftOut = 0uL
    private var isListComplete = true
    private var openWallet: () -> NativeWallet? = { nativeWallet }
    private val payments = mutableListOf<PaymentEntry>()
    private val plans = PaykitPaymentPlans()
    private val entries = MutableStateFlow<List<PaykitAllowance>?>(listOf(allowance()))
    private var allowances = mock<PaykitWalletAllowances> {
        onBlocking { current() } doAnswer { entries.value.orEmpty() }
        onBlocking { allowances() } doAnswer { entries.value.orEmpty() }
        onBlocking { listed(any(), any()) } doAnswer {
            onListed()
            PaykitListedAllowances(entries.value.orEmpty(), hasAll = isListWhole)
        }
        on { this.entries } doReturn entries
        on { changes } doReturn MutableSharedFlow()
        onBlocking { refresh() } doReturn Result.success(Unit)
    }
    private var onListed: () -> Unit = {}
    private var isListWhole = true
    private val payingWallet = FakePayingWallet()
    private val insufficientNotifications = FakeInsufficientBalanceNotifications()
    private val noticeBackups = mock<PaykitStoreBackups>()
    private var allowanceUsageReads = 0
    private var allowanceUsage: suspend (NativeWallet, String) -> AllowanceUsage? = { _, _ ->
        AllowanceUsage(
            lifetime = "0",
            periods = listOf(AllowancePeriodUsage(amount = "0", count = 0uL)),
            reserved = 0uL,
            spent = 0uL,
            released = 0uL,
        )
    }
    private val isEnabled = MutableStateFlow(true)
    private val enabledAtMs = MutableStateFlow(0L)
    private val isAppOnScreen = MutableStateFlow(true)
    private val notificationsAllowed = MutableStateFlow(true)
    private var ioDispatcher: CoroutineDispatcher = Dispatchers.Unconfined
    private var nowMs = 1L
    private val clock = object : Clock {
        override fun now() = Instant.fromEpochMilliseconds(nowMs)
    }
    private val paid = mutableListOf<Triple<String, String, PaykitPaymentPlan?>>()
    private var isReconciled = true

    /** How often Paykit was asked how its open payments ended, and what comes of it: whether it could tell. */
    private var lookUps = 0
    private var onLookUp: () -> Boolean = { true }

    // The payments a look can't tell of.
    private var uncertain = emptySet<String>()
    private var isSessionRefused = false
    private var isPaused = false
    private var isInUse = true

    /** The wallet is open without paying by itself, as for a push message alone. */
    private var isOpenAside = false

    /** The number of the sign-in, null once it ended. */
    private var signIn: Long? = 1
    private var keptPeer = KeptPeer.KEPT

    /** The contacts of whom a message waits to be judged. */
    private val unjudged = mutableSetOf<String?>()
    private var onUnjudgedAsked: () -> Unit = {}
    private var deleted = emptySet<String>()
    private var readContacts: () -> List<String> = { listOf(PAYEE, OTHER_PAYEE) }
    private var isRemovalPending = false
    private var isDeletingProfile = false

    /** The contact the user is deleting now. */
    private var leaving: String? = null
    private var checks: () -> List<PaykitPaymentCheck> = { emptyList() }
    private var pay: suspend (RequestId) -> PaymentResult = { paidResult(it) }

    /** The attempt that [paidResult] and [failedResult] tell of. */
    private var attemptId = "attempt"
    private var onReceive: suspend () -> WalletReceiveReport = { report() }
    private var onEnd: suspend () -> String = { "message" }
    private var onRequests: () -> Unit = {}
    private val passing by lazy {
        listOf(
            WalletException.NeedsUser(failure("identity_unconfirmed")),
            WalletException.NotSent(failure("no_destination")),
            WalletException.NotSent(failure("unsupported_endpoint")),
            WalletException.RetryLater(failure("being_handled_by_other_wallet")),
        )
    }
    private val journal by lazy {
        PaykitAllowanceJournal(
            PaykitJsonFile(file("allowances"), PaykitAllowanceState.serializer(), canWrite = { !isOpenAside }) {
                PaykitAllowanceState()
            },
        )
    }
    private var requestsDispatcher: CoroutineDispatcher = Dispatchers.Unconfined
    private var running = Running()
    private val requests get() = running.requests
    private val sut get() = running.sut

    /** What the app holds in memory, which a restart ends. */
    private inner class Running(create: () -> PaykitAutomaticPayments = { createSut() }) {
        val requests by lazy { createRequests() }
        val sut by lazy { create() }
    }

    private class FakePayingWallet : PaykitAutomaticPayments.PayingWallet {
        var isReady = true
        var nodeRuns = true
        var funds = 1_000_000uL
        var sparkBalance = 0uL
        var onAsked: () -> Unit = {}
        override val becameReady = MutableSharedFlow<Unit>()
        override val balanceSettled = MutableSharedFlow<Unit>()
        override fun isNodeRunning() = nodeRuns
        override fun isReady(sats: ULong) = isReady
        override fun canSend(sats: ULong) = (sats <= funds).also { onAsked() }
        override fun holdsInSpark(totalSats: ULong) = totalSats <= sparkBalance
        var isReading = false
        var onRead: suspend () -> Unit = {}
        var confirmedInsufficient = false
        var onConfirm: () -> Unit = {}
        var railsSettled = true
        var onRailsRead: () -> Unit = {}
        override fun isReadingBalance() = isReading
        override suspend fun awaitBalance() {
            if (isReading) onRead()
            isReading = false
        }
        override suspend fun areSpendingRailsSettled() = railsSettled.also { onRailsRead() }
        var waitingForSync: Flow<Boolean>? = null
        override suspend fun isConfirmedInsufficient(sats: ULong, onSyncHold: ((Flow<Boolean>) -> Unit)?): Boolean {
            waitingForSync?.let {
                onSyncHold?.invoke(it)
                return false
            }
            onConfirm()
            return railsSettled && confirmedInsufficient && sats > funds
        }
    }

    private class FakeInsufficientBalanceNotifications :
        PaykitAutomaticPayments.InsufficientBalanceNotifications {
        var allowed = true
        var allowPost = true
        var onIsAllowed: suspend () -> Unit = {}
        var onPost: (String) -> Unit = {}
        var onPosted: () -> Unit = {}
        var onRemove: (Set<String>) -> Unit = {}
        var postedEnumerations = 0
        val active = linkedSetOf<String>()
        val postedCalls = mutableListOf<String>()
        val removedCalls = mutableListOf<Set<String>>()

        override suspend fun isAllowed(): Boolean {
            onIsAllowed()
            return allowed
        }

        override fun post(key: String, expiresAtMs: Long?, isSignedIn: () -> Boolean): Boolean {
            onPost(key)
            if (!allowPost || !isSignedIn()) return false
            postedCalls += key
            active += key
            return true
        }

        override fun posted(): Set<String> {
            postedEnumerations++
            onPosted()
            return active.toSet()
        }

        override fun remove(keys: Set<String>) {
            onRemove(keys)
            removedCalls += keys
            active.removeAll(keys)
        }
    }

    @After
    fun tearDown() {
        App.currentActivity = null
    }

    @Before
    fun setUp() = runTest {
        whenever(nativeWallet.requests()).doSuspendableAnswer {
            onRequests()
            requestList(*received.toTypedArray(), leftOut = leftOut, complete = isListComplete)
        }
        whenever(nativeWallet.request(any())).doSuspendableAnswer {
            onRequests()
            if (!isListComplete) throw WalletException.RetryLater(failure("records_not_listed"))
            val id = it.getArgument<RequestId>(0)
            received.firstOrNull { request -> request.id == id }
                ?: throw WalletException.Permanent(failure("not_found"))
        }
        whenever(nativeWallet.recurringRequests()).thenReturn(recurringRequestList())
        whenever(nativeWallet.payments()).doSuspendableAnswer { payments.toList() }
        nativeWallet.stubFromLists()
        whenever(nativeWallet.paymentOutcomes()).thenReturn(emptyList())
        whenever(nativeWallet.blockedCounterparties()).thenReturn(emptyList())
        whenever(nativeWallet.hasUnjudgedMessageFrom(any())).thenReturn(false)
        whenever(nativeWallet.keptPeer(PAYEE_BYTES)).doSuspendableAnswer { keptPeer }
        whenever(nativeWallet.keptPeer(OTHER_PAYEE_BYTES)).thenReturn(KeptPeer.KEPT)
        whenever(nativeWallet.receive()).doSuspendableAnswer { onReceive() }
        whenever(nativeWallet.endAllowance(any())).doSuspendableAnswer { onEnd() }
        whenever(nativeWallet.payUnderAllowance(any(), any(), anyOrNull())).doSuspendableAnswer {
            val id = it.getArgument<RequestId>(0)
            paid += Triple(PaykitIncomingRequest.key(id), it.getArgument(2), plans.current)
            pay(id)
        }
    }

    @Test
    fun `a request the allowance covers is paid once, over Lightning, for at most one percent in fees`() = runTest {
        startPaying()
        val request = receive(1, sats = 1_000uL)

        sut.afterReceive()
        sut.afterReceive()

        val plan = PaykitPaymentPlan(
            rail = PaykitMethodAttempt.Rail.LIGHTNING,
            amountSats = 1_000uL,
            lightningFeeCapMsats = 10_000uL,
            payee = PAYEE,
        )
        val (key, endpoint, staged) = paid.single()
        assertEquals(request to PaykitBitcoin.LIGHTNING_BOLT11, key to endpoint)
        assertEquals(plan, staged?.copy(request = null))
        val shown = requests.incomingRequests().single()
        assertEquals(PaykitIncomingRequest.Status.PAID, shown.status)
        assertTrue(shown.isAutoPaid)
    }

    @Test
    fun `a request open to pay holds back no automatic payment`() = runTest {
        startPaying()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            requests.whileOpen(MutableStateFlow(Unit), flowOf(true)) { true }
        }
        val request = receive(1)

        sut.afterReceive()

        assertEquals(listOf(request), paid.map { it.first })
    }

    @Test
    fun `requests that were open before the allowance paid stay the user's`() = runTest {
        val earlier = receive(1, createdAtMs = 0L)
        startPaying()
        val later = receive(2)

        sut.afterReceive()

        assertEquals(listOf(later), paid.map { it.first })
        assertEquals(PaykitIncomingRequest.Status.PAYABLE, status(earlier))
    }

    @Test
    fun `a request that a saved warning names is the user's, wherever the warning came from`() = runTest {
        startPaying()
        val named = receive(1)
        val warning = PaykitPaymentCheck("earlier", requestHash = received.single().id.requestHash.toHex())
        checks = { listOf(warning) }
        val other = receive(2)

        sut.afterReceive()

        assertEquals(listOf(other), paid.map { it.first })
        assertLeftToUser(named)
    }

    @Test
    fun `nothing is paid while the saved warnings can't be read, and the requests show`() = runTest {
        startPaying()
        checks = { throw IOException() }
        val request = receive(1)

        sut.afterReceive()

        assertEquals(emptyList(), paid)
        assertLeftToUser(request)

        checks = { emptyList() }
        sut.afterReceive()
        assertEquals(listOf(request), paid.map { it.first })
    }

    @Test
    fun `nothing is paid from a wallet that is out of use, as while it closes`() = runTest {
        val contactLists = mock<PaykitContactLists> { onBlocking { contacts(any()) } doReturn listOf(PAYEE) }
        whenever(nativeWallet.identity()).thenReturn(ByteArray(32) { 3 })
        running = Running { createInjected(contactLists) }
        App.currentActivity = CurrentActivity().also { it.onActivityStarted(mock()) }
        startPaying()
        nowMs += MINUTE
        isInUse = false
        val request = receive(1)
        sut.afterReceive()
        assertEquals(emptyList(), paid)

        isInUse = true
        sut.afterReceive()
        assertEquals(listOf(request), paid.map { it.first })
    }

    @Test
    fun `nothing is paid once its wallet stopped paying, also while the contact is asked for`() = runTest {
        deleted = setOf(PAYEE)
        // The last thing asked of the wallet, about a deleted contact that is back.
        val contactsNow: suspend (NativeWallet) -> List<String> = {
            openWallet = { null }
            listOf(PAYEE)
        }
        running = Running { createSut(contactsNow = contactsNow) }
        startPaying()
        receive(1)

        sut.afterReceive()

        assertNull(openWallet())
        assertEquals(emptyList(), paid)
    }

    // The wallet of an identity that is back opens also when what it left couldn't be brought back, as on a full phone.
    @Test
    fun `nothing is paid until all an identity left is back, and the requests show`() = runTest {
        val identity = ByteArray(32) { 3 }
        whenever(nativeWallet.identity()).thenReturn(identity)
        var writes = 1
        val warnings = PaykitPaymentChecks(
            PaykitJsonFile(
                file("checks"),
                ListSerializer(PaykitPaymentCheck.serializer()),
                canWrite = { writes-- > 0 },
            ) { emptyList() },
        )
        val leftFile = PaykitJsonFile(file("left"), PaykitLeftRecords.serializer) { emptyMap() }
        val leftRecords = PaykitLeftRecords(leftFile, { requests }, warnings, { mock() }, { sut })
        val contactLists = mock<PaykitContactLists> { onBlocking { contacts(any()) } doReturn listOf(PAYEE) }
        running = Running { createInjected(contactLists, leftRecords) }
        App.currentActivity = CurrentActivity().also { it.onActivityStarted(mock()) }
        startPaying()
        nowMs += MINUTE
        val unfinished = listOf(receive(1), receive(2))
        val payments = received.map {
            val hash = it.id.requestHash.toHex()
            PaykitLeft.Payment(PaykitPaymentCheck("payment of $hash", hash), PaykitIncomingRequest.key(it.id))
        }
        leftFile.save(mapOf(identity.toHex() to PaykitLeft(payments = payments)))
        val publicKey = PubkyPublicKeyFormat.fromBytes(identity)
        val app = PaykitEnrollmentState("ref", "key", "auth", "0102", PaykitEnrollmentState.SCOPES, publicKey)

        assertFailsWith<PaykitWalletClosedError> { leftRecords.bringBack(app) }
        val other = receive(3)
        sut.afterReceive()

        assertEquals(emptyList(), paid)
        (unfinished + other).forEach { assertLeftToUser(it) }

        writes = Int.MAX_VALUE
        leftRecords.bringBack(app)
        sut.afterReceive()

        assertEquals(payments.map { it.check }.toSet(), warnings.all().toSet())
        assertEquals(listOf(other), paid.map { it.first })
        unfinished.forEach { assertLeftToUser(it) }
    }

    @Test
    fun `whoever has to keep that a request is the user's hears when it can't be`() = runTest {
        startPaying()
        val request = receive(1)

        sut.leaveToUser("another") { false }
        assertFailsWith<PaykitWalletClosedError> { sut.keepForUser(request) { false } }
        assertEquals(emptySet(), journal.read().manualRequests)

        sut.keepForUser(request) { true }
        restart()
        sut.afterReceive()

        assertEquals(emptyList(), paid)
        assertLeftToUser(request)
    }

    @Test
    fun `a request left to the user stays theirs after its payee was blocked for a while`() = runTest {
        startPaying()
        entries.value = listOf(allowance(isPaused = true))
        sut.afterReceive()
        val earlier = receive(1)
        entries.value = listOf(allowance())
        sut.afterReceive()
        val open = received.single()

        received[0] = open.copy(status = OneTimeRequestStatus.BLOCKED)
        sut.afterReceive()
        received[0] = open
        sut.afterReceive()

        assertEquals(emptyList(), paid)
        assertLeftToUser(earlier)
    }

    // Another phone can have deleted them, and a message to them has the wallet admit them all the same.
    @Test
    fun `an allowance pays nobody the wallet doesn't keep as a contact, and starts over once it does`() = runTest {
        startPaying()
        for ((index, answer) in listOf(KeptPeer.BLOCKED, KeptPeer.NOT_KEPT).withIndex()) {
            nowMs += MINUTE
            keptPeer = answer
            val request = receive(2 * index + 1)
            sut.afterReceive()
            assertLeftToUser(request)

            nowMs += MINUTE
            keptPeer = KeptPeer.KEPT
            sut.afterReceive()
            assertLeftToUser(request)

            nowMs += MINUTE
            val later = receive(2 * index + 2)
            sut.afterReceive()
            assertEquals(later, paid.lastOrNull()?.first, "$answer")
            assertEquals(index + 1, paid.size, "$answer")
        }
    }

    // Another phone can have added one who isn't kept, until a read got to the end of the feed.
    @Test
    fun `a request waits while the wallet can't tell whether its payee is a contact, and is paid once`() = runTest {
        startPaying()
        val answers = listOf(
            KeptPeer.UNKNOWN to report(),
            KeptPeer.NOT_KEPT to report(more = true),
            KeptPeer.NOT_KEPT to report(stopped = true),
        )
        for ((index, answer) in answers.withIndex()) {
            val (kept, report) = answer
            val isAtEnd = !report.more && !report.stopped
            val case = "$kept, more ${report.more}, stopped ${report.stopped}"
            val request = receive(index + 1)
            val started = journal.read().startedAtMs
            onReceive = {
                keptPeer = kept
                report
            }
            repeat(2) {
                requests.onRead(nativeWallet, requests.receive(nativeWallet))
                sut.onReceived(isAtEnd = isAtEnd, mayStart = isAtEnd)
                sut.pay()
            }
            assertEquals(index, paid.size, case)
            assertPaidByAllowance(request)
            nowMs += MINUTE
            assertAwaited(request)
            assertEquals(started, journal.read().startedAtMs, case)
            assertEquals(emptySet(), journal.read().manualRequests, case)

            keptPeer = KeptPeer.KEPT
            onReceive = { report() }
            repeat(2) { sut.afterReceive() }
            assertEquals(request, paid.lastOrNull()?.first, case)
            assertEquals(index + 1, paid.size, case)
        }
    }

    @Test
    fun `a contact removed elsewhere is gone by a read to the end of the feed, also while a key is awaited`() =
        runTest {
            startPaying()
            nowMs += MINUTE
            keptPeer = KeptPeer.NOT_KEPT
            onReceive = { report(scopeKeysAwaited = true) }
            requests.onRead(nativeWallet, requests.receive(nativeWallet))
            sut.onReceived(isAtEnd = true, mayStart = false)
            val meanwhile = receive(1)
            sut.pay()
            assertLeftToUser(meanwhile)

            keptPeer = KeptPeer.KEPT
            onReceive = { report() }
            assertStartsOver(meanwhile)
        }

    @Test
    fun `a request under an allowance that can't start yet is shown while the wallet can't tell of its contact`() =
        runTest {
            entries.value = emptyList()
            startPaying()
            nowMs += MINUTE
            keptPeer = KeptPeer.UNKNOWN
            entries.value = listOf(allowance(acceptedAtMs = nowMs))
            val request = receive(1)
            sut.afterReceive()
            assertNull(journal.read().startedAtMs[ALLOWANCE])
            assertAwaited(request)

            keptPeer = KeptPeer.KEPT
            repeat(2) { sut.afterReceive() }
            assertEquals(listOf(request), paid.map { it.first })
        }

    @Test
    fun `no limit is told while the wallet can't tell whether the payee is a contact`() = runTest {
        val events = events()
        startPaying()
        keptPeer = KeptPeer.UNKNOWN
        receive(1, sats = PER_PAYMENT + 1uL)
        repeat(2) { sut.afterReceive() }
        assertEquals(emptyList(), events)
        assertEquals(emptySet(), journal.read().manualRequests)

        keptPeer = KeptPeer.KEPT
        sut.afterReceive()
        assertEquals(listOf<PaykitAllowanceEvent>(PaykitAllowanceEvent.LimitReached(PAYEE, PER_PAYMENT + 1uL)), events)
    }

    @Test
    fun `an allowance starts only with a contact the wallet keeps, and has the feed read again only then`() = runTest {
        entries.value = emptyList()
        startPaying()
        var reads = 0
        onReceive = { report().also { reads++ } }
        for (answer in listOf(KeptPeer.UNKNOWN, KeptPeer.NOT_KEPT, KeptPeer.BLOCKED)) {
            keptPeer = answer
            entries.value = listOf(allowance())
            repeat(3) { sut.afterReceive() }
            assertNull(journal.read().startedAtMs[ALLOWANCE], "$answer")
            assertEquals(0, reads, "$answer")
        }

        keptPeer = KeptPeer.KEPT
        repeat(2) { sut.afterReceive() }
        assertNotNull(journal.read().startedAtMs[ALLOWANCE])
    }

    @Test
    fun `a payment whose contact is removed by its own read of the feed doesn't go out`() = runTest {
        startPaying()
        nowMs += MINUTE
        val request = receive(1)
        onReceive = {
            keptPeer = KeptPeer.NOT_KEPT
            report()
        }

        sut.afterReceive()
        assertEquals(emptyList(), paid)
        assertLeftToUser(request)

        sut.afterReceive()
        assertEquals(emptyList(), paid)
        assertLeftToUser(request)
    }

    @Test
    fun `a contact removed by a payment's own read and back before the next one starts over`() = runTest {
        startPaying()
        nowMs += MINUTE
        val request = receive(1)
        onReceive = {
            keptPeer = KeptPeer.NOT_KEPT
            report()
        }
        sut.afterReceive()

        nowMs += MINUTE
        keptPeer = KeptPeer.KEPT
        onReceive = { report() }
        sut.afterReceive()
        assertEquals(emptyList(), paid)
        assertLeftToUser(request)

        val later = receive(2)
        sut.afterReceive()
        assertEquals(listOf(later), paid.map { it.first })
    }

    @Test
    fun `no limit is told for a request whose contact is removed by the read of the payment before it`() = runTest {
        val events = events()
        startPaying()
        nowMs += MINUTE
        val asked = listOf(receive(1), receive(2, sats = PER_PAYMENT + 1uL))
        onReceive = {
            keptPeer = KeptPeer.NOT_KEPT
            report()
        }

        sut.afterReceive()

        assertEquals(emptyList(), paid)
        assertEquals(emptyList(), events)
        asked.forEach { assertLeftToUser(it) }
    }

    @Test
    fun `a payment whose contact is removed while its request is looked at again doesn't go out`() = runTest {
        startPaying()
        val request = receive(1)
        onRequests = { if (plans.current != null) keptPeer = KeptPeer.NOT_KEPT }

        sut.afterReceive()

        assertEquals(KeptPeer.NOT_KEPT, keptPeer)
        assertEquals(emptyList(), paid)
        assertLeftToUser(request)
    }

    @Test
    fun `no limit is told for a request whose contact is removed while it is looked at again`() = runTest {
        val events = events()
        startPaying()
        val request = receive(1, sats = PER_PAYMENT + 1uL)
        var reads = 0
        // After the feed, as the pass begins, and once more for the request before it is decided.
        onRequests = { if (++reads == 3) keptPeer = KeptPeer.NOT_KEPT }

        sut.afterReceive()

        assertEquals(KeptPeer.NOT_KEPT, keptPeer)
        assertEquals(emptyList(), events)
        assertLeftToUser(request)
    }

    @Test
    fun `a contact removed while a request above the limit is looked at, and back, starts over`() = runTest {
        startPaying()
        val above = receive(1, sats = PER_PAYMENT + 1uL)
        val request = receive(2)
        var reads = 0
        // After the feed, as the pass begins, and once more for the request before it is decided.
        onRequests = { if (++reads == 3) keptPeer = KeptPeer.NOT_KEPT }
        sut.afterReceive()
        assertEquals(KeptPeer.NOT_KEPT, keptPeer)
        assertEquals(emptyList(), paid)

        keptPeer = KeptPeer.KEPT
        sut.afterReceive()

        assertEquals(emptyList(), paid)
        listOf(above, request).forEach { assertLeftToUser(it) }
    }

    @Test
    fun `a contact removed as the monthly limit is reached, and back, starts over`() = runTest {
        val events = events()
        startPaying()
        val request = receive(1)
        val next = receive(2)
        pay = { refused(WalletException.RetryLater(failure("allowance_limit"))) }
        onRequests = { if (paid.isNotEmpty()) keptPeer = KeptPeer.NOT_KEPT }
        sut.afterReceive()
        assertEquals(KeptPeer.NOT_KEPT, keptPeer)

        keptPeer = KeptPeer.KEPT
        onRequests = {}
        pay = { paidResult(it) }
        sut.afterReceive()

        assertEquals(listOf(request), paid.map { it.first })
        assertLeftToUser(next)
        assertEquals(emptyList(), events)
    }

    @Test
    fun `a contact blocked during a payment, and back, starts over however that ended`() = runTest {
        val events = events()
        startPaying()
        val ends = listOf<(RequestId) -> PaymentResult>(
            ::paidResult,
            ::failedResult,
            { refused(WalletException.NotSent(failure("blocked"))) },
            { refused(WalletException.NotSent(failure("counterparty_blocked"))) },
            { refused(WalletException.RetryLater(failure("waiting_for_list"))) },
            { refused(WalletException.RetryLater(failure("allowance_limit"))) },
        )
        ends.forEachIndexed { index, end ->
            nowMs += MINUTE
            val request = receive(3 * index + 1)
            val older = receive(3 * index + 2)
            pay = {
                setBlocked(true)
                end(it)
            }
            sut.afterReceive()
            assertEquals(request, paid.last().first, "$index")
            pay = { paidResult(it) }

            nowMs += MINUTE
            setBlocked(false)
            sut.afterReceive()
            assertEquals(request, paid.last().first, "$index")
            assertLeftToUser(older)

            val later = receive(3 * index + 3)
            sut.afterReceive()
            assertEquals(listOf(request, later), paid.takeLast(2).map { it.first }, "$index")
        }
        assertEquals(emptyList(), events)
    }

    @Test
    fun `a contact saved again before the next review starts over`() = runTest {
        startPaying()
        nowMs += MINUTE
        val request = receive(1)

        sut.noteGone(listOf(PAYEE)) { true }
        nowMs += MINUTE
        sut.afterReceive()
        assertEquals(emptyList(), paid)
        assertLeftToUser(request)

        val later = receive(2)
        sut.afterReceive()
        assertEquals(listOf(later), paid.map { it.first })
    }

    @Test
    fun `a deleted contact isn't paid by itself after the user paid an earlier request of theirs`() = runTest {
        startPaying()
        payingWallet.isReady = false
        val request = receive(1)
        sut.afterReceive()
        assertAwaited(request)

        deleteContact()
        payingWallet.isReady = true
        sut.afterReceive()
        assertEquals(emptyList(), paid)
        assertLeftToUser(request)
        whenever(nativeWallet.payRequest(any(), any())).doSuspendableAnswer {
            paidResult(it.getArgument(0))
        }
        payByHand().join()

        assertEquals(PaykitIncomingRequest.Status.PAID, status(request))
        assertNoneOfTheirRequestsIsPaid()
    }

    @Test
    fun `a deleted contact isn't paid by itself after another allowance with them ended`() = runTest {
        entries.value = listOf(allowance(), allowance().copy(id = "0505"))
        startPaying()
        deleteContact()

        entries.value = listOf(allowance())

        assertNoneOfTheirRequestsIsPaid()
    }

    @Test
    fun `a deleted contact isn't paid by itself after an earlier payment to them`() = runTest {
        startPaying()
        val request = receive(1)
        sut.afterReceive()
        assertEquals(listOf(request), paid.map { it.first })
        deleteContact()

        assertNoneOfTheirRequestsIsPaid()
    }

    @Test
    fun `a payment doesn't go out when its contact is deleted while its request is looked at again`() = runTest {
        startPaying()
        val request = receive(1)
        // The wallet knows of it once the server was asked.
        onRequests = {
            if (plans.current != null) {
                deleted = setOf(PAYEE)
                readContacts = { emptyList<String>().also { keptPeer = KeptPeer.NOT_KEPT } }
            }
        }

        sut.afterReceive()

        assertEquals(setOf(PAYEE), deleted)
        assertEquals(emptyList(), paid)
        assertLeftToUser(request)
    }

    @Test
    fun `a deleted contact isn't paid while Paykit still keeps a removal, and only they wait for it`() = runTest {
        val events = events()
        startPaying()
        isRemovalPending = true
        val first = receive(1)
        sut.afterReceive()
        assertEquals(listOf(first), paid.map { it.first })

        // The wallet has them until the removal arrives.
        deleted = setOf(PAYEE)
        val second = receive(2)
        repeat(2) { sut.afterReceive() }
        assertEquals(listOf(first), paid.map { it.first })
        assertPaidByAllowance(second)
        nowMs += MINUTE
        sut.afterReceive()
        assertAwaited(second)

        // They had been saved again, so the wallet still has them once all that was kept went out.
        isRemovalPending = false
        sut.afterReceive()
        assertEquals(listOf(first, second), paid.map { it.first })
        assertEquals(emptyList(), events)
    }

    @Test
    fun `a request over the limit isn't decided while its contact is deleted and Paykit keeps a removal`() = runTest {
        val events = events()
        startPaying()
        deleted = setOf(PAYEE)
        isRemovalPending = true
        receive(1, sats = PER_PAYMENT + 1uL)
        repeat(2) { sut.afterReceive() }
        assertEquals(emptyList(), events)
        assertEquals(emptySet(), journal.load().manualRequests)

        // They had been saved again.
        isRemovalPending = false
        sut.afterReceive()
        assertEquals(listOf<PaykitAllowanceEvent>(PaykitAllowanceEvent.LimitReached(PAYEE, PER_PAYMENT + 1uL)), events)
    }

    @Test
    fun `a payment doesn't go out when its contact is deleted meanwhile and Paykit keeps the removal`() = runTest {
        startPaying()
        val request = receive(1)
        onRequests = {
            if (plans.current != null) {
                deleted = setOf(PAYEE)
                isRemovalPending = true
            }
        }
        sut.afterReceive()
        assertTrue(isRemovalPending)
        assertEquals(emptyList(), paid)

        onRequests = {}
        sut.afterReceive()
        assertEquals(emptyList(), paid)

        // The removal arrives.
        keptPeer = KeptPeer.NOT_KEPT
        readContacts = { listOf(OTHER_PAYEE) }
        isRemovalPending = false
        sut.afterReceive()
        assertEquals(emptyList(), paid)
        assertLeftToUser(request)
        assertNoneOfTheirRequestsIsPaid()
    }

    @Test
    fun `a deleted contact saved again is paid only what they ask for after that`() = runTest {
        val events = events()
        startPaying()
        payingWallet.isReady = false
        val before = receive(1)
        sut.afterReceive()
        deleteContact()
        payingWallet.isReady = true
        sut.afterReceive()
        nowMs += MINUTE
        val meanwhile = listOf(receive(2), receive(3, sats = PER_PAYMENT + 1uL))
        sut.afterReceive()

        // As a save does: they are noted as gone, the wallet keeps them, and they are off the list of the deleted.
        sut.noteGone(listOf(PAYEE)) { true }
        nowMs += MINUTE
        keptPeer = KeptPeer.KEPT
        readContacts = { listOf(PAYEE) }
        sut.afterReceive()
        deleted = emptySet()
        sut.afterReceive()
        assertEquals(emptyList(), paid)
        (meanwhile + before).forEach { assertLeftToUser(it) }

        val later = receive(4)
        sut.afterReceive()
        assertEquals(listOf(later), paid.map { it.first })
        assertEquals(emptyList(), events)
    }

    @Test
    fun `a contact saved again is paid as before when an older backup still has them as deleted`() = runTest {
        var reads = 0
        readContacts = { listOf(PAYEE).also { reads++ } }
        startPaying()
        val first = receive(1)
        sut.afterReceive()
        assertEquals(0, reads, "The allow list is asked about a deleted contact only")

        deleted = setOf(PAYEE)
        val second = receive(2)
        sut.afterReceive()

        assertEquals(listOf(first, second), paid.map { it.first })
    }

    @Test
    fun `the server is asked for a deleted contact only right before a payment, and one it hasn't starts over`() =
        runTest {
            whenever(nativeWallet.identity()).thenReturn(ByteArray(32) { 3 })
            val identity = checkNotNull(PubkyPublicKeyFormat.fromBytes(ByteArray(32) { 3 }))
            // Another identity's list of the deleted says nothing here.
            var stored = PubkyStoreData(deletedContacts = mapOf(OTHER_PAYEE to setOf(PAYEE)))
            var kept = emptyList<ByteArray>()
            var asked = 0
            val contactLists = mock<PaykitContactLists> {
                onBlocking { allowList(any()) } doAnswer {
                    asked++
                    AllowList(
                        peers = kept.map { peer -> AllowedPeer(peer, kept = true, reply = null) },
                        deny = emptyList(),
                        flagged = emptyList(),
                        inviteCodes = emptyList(),
                    )
                }
            }
            val sut = createInjected(contactLists) { stored }
            App.currentActivity = CurrentActivity().also { it.onActivityStarted(mock()) }
            requests.onSynced()
            sut.afterReceive()
            nowMs += MINUTE
            val first = receive(1)
            sut.afterReceive()
            assertEquals(listOf(first), paid.map { it.first })

            stored = PubkyStoreData(deletedContacts = mapOf(identity to setOf(PAYEE)))
            nowMs += MINUTE
            repeat(2) { sut.afterReceive() }
            assertEquals(0, asked)

            // The wallet's own copy still has them, the server hasn't.
            val second = receive(2)
            sut.afterReceive()
            assertEquals(listOf(first), paid.map { it.first })
            assertTrue(asked > 0)

            kept = listOf(PAYEE_BYTES)
            nowMs += MINUTE
            repeat(2) { sut.afterReceive() }
            assertEquals(listOf(first), paid.map { it.first })
            assertTrue(second in journal.load().manualRequests)

            // This one goes by the phone's clock.
            val third = receive(3, createdAtMs = System.currentTimeMillis())
            sut.afterReceive()
            assertEquals(listOf(first, third), paid.map { it.first })
        }

    @Test
    fun `requests wait while the server can't tell whether a deleted contact is one, and hold up no other`() = runTest {
        var isOffline = true
        val sut = createSut(
            contactsNow = {
                if (isOffline) throw WalletException.RetryLater(failure("transport"))
                listOf(PAYEE)
            },
        )
        val events = events(sut)
        requests.onSynced()
        sut.afterReceive()
        entries.value = entries.value.orEmpty() + allowance().copy(id = "0404", counterparty = OTHER_PAYEE)
        sut.afterReceive()
        deleted = setOf(PAYEE)
        val fitting = receive(1)
        val overLimit = receive(2, sats = PER_PAYMENT + 1uL)
        val ofOther = receive(3, payee = OTHER_PAYEE_BYTES)
        suspend fun covered() = sut.covered(requests.receivedRequests(), emptySet())

        sut.afterReceive()
        assertEquals(listOf(ofOther), paid.map { it.first })
        assertEquals(emptyList(), events)
        assertEquals(emptySet(), journal.load().manualRequests - ofOther)
        // Shown for the user to pay after a while, and still paid by itself.
        assertEquals(setOf(fitting), covered().beingPaid)
        nowMs += MINUTE
        assertEquals(setOf(fitting), covered().waiting)

        isOffline = false
        sut.afterReceive()
        assertEquals(listOf(ofOther, fitting), paid.map { it.first })
        assertEquals(listOf<PaykitAllowanceEvent>(PaykitAllowanceEvent.LimitReached(PAYEE, PER_PAYMENT + 1uL)), events)
        assertTrue(overLimit in journal.load().manualRequests)
    }

    @Test
    fun `a request over the monthly limit is shown when nothing can tell whether its payee is a contact`() = runTest {
        ioDispatcher = UnconfinedTestDispatcher(testScheduler)
        var isOffline = false
        val sut = createSut(
            contactsNow = {
                if (isOffline) throw WalletException.RetryLater(failure("transport"))
                listOf(PAYEE)
            },
        )
        val events = events(sut)
        requests.onSynced()
        sut.afterReceive()
        deleted = setOf(PAYEE)
        pay = {
            // The connection drops right after Paykit said no.
            isOffline = true
            refused(WalletException.RetryLater(failure("allowance_limit")))
        }
        val request = receive(1)
        suspend fun covered() = sut.covered(requests.receivedRequests(), emptySet())

        sut.afterReceive()
        assertEquals(emptyList(), events)
        assertEquals(setOf(request), covered().beingPaid)
        var changes = 0
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { requests.changes.collect { changes++ } }
        nowMs += MINUTE
        advanceTimeBy(61.seconds)
        assertEquals(1, changes)
        assertEquals(setOf(request), covered().waiting)

        isOffline = false
        pay = { refused(WalletException.RetryLater(failure("allowance_limit"))) }
        sut.afterReceive()
        assertEquals(listOf<PaykitAllowanceEvent>(PaykitAllowanceEvent.LimitReached(PAYEE, 1_000uL)), events)
        assertTrue(request in journal.load().manualRequests)
    }

    @Test
    fun `a contact deleted before a restore isn't paid by itself, also once the user resumed`() = runTest {
        deleted = setOf(PAYEE)
        keptPeer = KeptPeer.NOT_KEPT
        entries.value = listOf(allowance(isPaused = true))
        startPaying()

        entries.value = listOf(allowance())

        assertNoneOfTheirRequestsIsPaid()
    }

    @Test
    fun `nothing is paid while the wallet can't read its contacts, and the allowance goes on once it can`() = runTest {
        startPaying()
        var isReadable = false
        whenever(nativeWallet.keptPeer(PAYEE_BYTES)).doSuspendableAnswer {
            if (isReadable) keptPeer else throw WalletException.RetryLater(failure("store"))
        }
        val request = receive(1)
        repeat(2) { sut.afterReceive() }
        assertEquals(emptyList(), paid)
        assertLeftToUser(request)

        isReadable = true
        sut.afterReceive()

        assertEquals(listOf(request), paid.map { it.first })
    }

    // As when the feed was read for a payment by hand, which nothing but the next look follows.
    @Test
    fun `an allowance starts over when only the look before a read saw its contact gone`() = runTest {
        assertStartsOverAfterLook(AllowanceStatus.ACCEPTED)
    }

    @Test
    fun `an allowance whose acceptance Paykit checks as its contact is gone starts over too`() = runTest {
        assertStartsOverAfterLook(AllowanceStatus.AWAITING_CONFLICT_CHECK)
    }

    @Test
    fun `an allowance starts over also when the look that saw its contact gone failed for another one`() = runTest {
        nowMs = 60 * MINUTE
        val accepted = allowance(acceptedAtMs = nowMs)
        entries.value = listOf(accepted.copy(id = "0404", counterparty = OTHER_PAYEE), accepted)
        startPaying()
        read()
        nowMs += MINUTE
        keptPeer = KeptPeer.NOT_KEPT
        val error = WalletException.RetryLater(failure("storage"))
        doAnswer { throw error }.whenever(nativeWallet).keptPeer(OTHER_PAYEE_BYTES)
        val meanwhile = receiveAsTheyAreBack(accepted)

        assertPaysOnlyLater(meanwhile, later = 2)
    }

    @Test
    fun `an allowance the list lacks while its contact is gone starts over too`() = runTest {
        nowMs = 60 * MINUTE
        val lacking = allowance(acceptedAtMs = nowMs).copy(id = "0404")
        val listed = allowance(acceptedAtMs = nowMs)
        val gone = { keptPeer = KeptPeer.NOT_KEPT }
        val ways = listOf<Pair<String, suspend () -> Unit>>(
            "a look before a read" to {
                gone()
                requests.receive(nativeWallet)
            },
            "a review" to {
                gone()
                sut.onReceived(isAtEnd = true, mayStart = true)
            },
            "a payment" to {
                receive(1)
                pay = { id ->
                    pay = { paidResult(it) }
                    entries.value = listOf(listed)
                    gone()
                    paidResult(id)
                }
                sut.afterReceive()
            },
        )
        requests.onSynced()
        for ((index, way) in ways.withIndex()) {
            val (name, seeGone) = way
            entries.value = listOf(listed, lacking)
            keptPeer = KeptPeer.KEPT
            repeat(2) { sut.afterReceive() }
            read()
            nowMs += MINUTE
            if (name != "a payment") entries.value = listOf(listed)
            seeGone()
            val earlier = paid.map { it.first }
            nowMs += MINUTE
            val meanwhile = receive(2 * index + 2)

            entries.value = listOf(lacking)
            keptPeer = KeptPeer.KEPT
            sut.afterReceive()
            assertEquals(earlier, paid.map { it.first }, name)
            assertLeftToUser(meanwhile)

            nowMs += MINUTE
            val later = receive(2 * index + 3)
            sut.afterReceive()
            assertEquals(earlier + later, paid.map { it.first }, name)
        }
    }

    @Test
    fun `an allowance the list lacks starts over also when no other one with its contact pays here`() = runTest {
        nowMs = 60 * MINUTE
        val lacking = allowance(acceptedAtMs = nowMs).copy(id = "0404")
        val others = mapOf(
            "paused" to allowance(isPaused = true),
            "of another app" to allowance().copy(canPayHere = false, isPaidByOtherApp = true),
            "proposed" to allowance(acceptedAtMs = null).copy(lifecycle = AllowanceStatus.PROPOSED),
        )
        requests.onSynced()
        others.entries.forEachIndexed { index, (name, other) ->
            entries.value = listOf(other, lacking)
            keptPeer = KeptPeer.KEPT
            repeat(2) { sut.afterReceive() }
            read()
            nowMs += MINUTE
            entries.value = listOf(other)
            keptPeer = KeptPeer.NOT_KEPT
            requests.receive(nativeWallet)
            nowMs += MINUTE
            val meanwhile = receive(2 * index + 1)

            entries.value = listOf(other, lacking)
            keptPeer = KeptPeer.KEPT
            sut.afterReceive()
            assertEquals(index, paid.size, name)
            assertLeftToUser(meanwhile)

            nowMs += MINUTE
            val later = receive(2 * index + 2)
            sut.afterReceive()
            assertEquals(later, paid.lastOrNull()?.first, name)
        }
    }

    @Test
    fun `a contact is noted as gone once, until the wallet keeps them again`() = runTest {
        startPaying()
        read()
        nowMs = 60 * MINUTE
        keptPeer = KeptPeer.NOT_KEPT
        read()
        val noted = journal.read()
        assertEquals(mapOf(PAYEE to nowMs), noted.goneAtMs)

        // Each file is first written beside itself.
        val inTheWay = File(folder.root, "allowances.json.tmp").also { it.mkdir() }
        repeat(2) {
            nowMs += MINUTE
            read()
            sut.pay()
        }
        inTheWay.delete()
        assertEquals(noted, journal.read())

        keptPeer = KeptPeer.KEPT
        read()
        nowMs += MINUTE
        keptPeer = KeptPeer.NOT_KEPT
        read()
        assertEquals(mapOf(PAYEE to nowMs), journal.read().goneAtMs, "Gone again")
    }

    @Test
    fun `what a contact accepts while they are gone starts only once they are back`() = runTest {
        nowMs = 60 * MINUTE
        entries.value = listOf(allowance(acceptedAtMs = null).copy(lifecycle = AllowanceStatus.PROPOSED))
        startPaying()
        read()
        keptPeer = KeptPeer.NOT_KEPT
        read()
        // Longer than a clock may be ahead.
        nowMs += 10 * MINUTE
        val accepted = allowance(acceptedAtMs = nowMs)
        entries.value = listOf(accepted.copy(lifecycle = AllowanceStatus.AWAITING_CONFLICT_CHECK))
        requests.receive(nativeWallet)
        // Each file is first written beside itself, and nothing new is written.
        val inTheWay = File(folder.root, "allowances.json.tmp").also { it.mkdir() }
        requests.receive(nativeWallet)
        inTheWay.delete()

        val meanwhile = receiveAsTheyAreBack(accepted)

        assertPaysOnlyLater(meanwhile, later = 2)
    }

    // The read can have them back, and nothing would tell after a restart that they were gone.
    @Test
    fun `no read is made while it can't be kept that a contact is gone`() = runTest {
        startPaying()
        for (hasMissed in listOf(false, true)) {
            // A look misses something while Paykit can't read every Allowance.
            isListWhole = !hasMissed
            keptPeer = KeptPeer.KEPT
            read()
            assertEquals(hasMissed, journal.read().hasMissedLook)
            nowMs += MINUTE
            clearInvocations(nativeWallet)
            // Each file is first written beside itself.
            val inTheWay = File(folder.root, "allowances.json.tmp").also { it.mkdir() }

            for (answer in listOf(KeptPeer.NOT_KEPT, KeptPeer.NOT_KEPT, KeptPeer.KEPT)) {
                keptPeer = answer
                assertFailsWith<IOException>("$answer, missed $hasMissed") { requests.receive(nativeWallet) }
            }
            verify(nativeWallet, never()).receive()

            inTheWay.delete()
            requests.receive(nativeWallet)
            assertEquals(mapOf(PAYEE to nowMs), journal.read().goneAtMs, "missed $hasMissed")
        }
    }

    @Test
    fun `an allowance that can't be read as its contact is saved again starts over`() = runTest {
        startPaying()
        nowMs += MINUTE
        val request = receive(1)

        restart()
        var isListed = false
        whenever { allowances.current() }.doSuspendableAnswer {
            if (!isListed) throw WalletException.RetryLater(failure("records_not_listed"))
            entries.value.orEmpty()
        }
        sut.noteGone(listOf(PAYEE)) { true }
        nowMs += MINUTE
        sut.afterReceive()
        assertEquals(emptyList(), paid)

        isListed = true
        sut.afterReceive()
        assertEquals(emptyList(), paid)
        assertLeftToUser(request)

        val later = receive(2)
        sut.afterReceive()
        assertEquals(listOf(later), paid.map { it.first })
    }

    @Test
    fun `a removal that couldn't be noted is noted before anything is paid, also after the wallet closed`() = runTest {
        startPaying()
        nowMs += MINUTE
        val request = receive(1)
        // Each file is first written beside itself.
        val inTheWay = File(folder.root, "allowances.json.tmp").also { it.mkdir() }
        assertFailsWith<IOException> { sut.noteGone(listOf(PAYEE)) { true } }
        sut.reset()

        // Another app of the identity saved them again.
        sut.afterReceive()
        assertEquals(emptyList(), paid)

        inTheWay.delete()
        nowMs += MINUTE
        assertPaysOnlyLater(request, later = 2)
    }

    @Test
    fun `a removal that couldn't be noted never takes the place of a later one`() = runTest {
        startPaying()
        nowMs = 60 * MINUTE
        // Each file is first written beside itself.
        val inTheWay = File(folder.root, "allowances.json.tmp").also { it.mkdir() }
        assertFailsWith<IOException> { sut.noteGone(listOf(PAYEE)) { true } }
        inTheWay.delete()
        nowMs = 70 * MINUTE
        sut.noteGone(listOf(PAYEE)) { true }
        sut.afterReceive()
        assertEquals(mapOf(PAYEE to 70 * MINUTE), journal.read().goneAtMs)

        // The clock can be set back too.
        inTheWay.mkdir()
        for (minutes in listOf(90, 80)) {
            nowMs = minutes * MINUTE
            assertFailsWith<IOException> { sut.noteGone(listOf(PAYEE)) { true } }
        }
        inTheWay.delete()
        sut.afterReceive()
        assertEquals(mapOf(PAYEE to 90 * MINUTE), journal.read().goneAtMs)
    }

    @Test
    fun `a removal that couldn't be noted counts at once, also between two payments`() = runTest {
        entries.value = listOf(allowance(), allowance().copy(id = "0404", counterparty = OTHER_PAYEE))
        startPaying()
        nowMs += MINUTE
        receive(1)
        receive(2, payee = OTHER_PAYEE_BYTES)
        pay = { id ->
            pay = { paidResult(it) }
            val removed = if (id.payee.contentEquals(PAYEE_BYTES)) OTHER_PAYEE else PAYEE
            // Each file is first written beside itself.
            val inTheWay = File(folder.root, "allowances.json.tmp").also { it.mkdir() }
            assertFailsWith<IOException> { sut.noteGone(listOf(removed)) { true } }
            // Another app of the identity saved them again.
            inTheWay.delete()
            paidResult(id)
        }

        sut.afterReceive()

        val left = received.map { PaykitIncomingRequest.key(it.id) }.single { it != paid.single().first }
        nowMs += MINUTE
        repeat(2) { sut.afterReceive() }
        assertEquals(1, paid.size)
        assertLeftToUser(left)

        nowMs += MINUTE
        val payee = if (left == PaykitIncomingRequest.key(received.first().id)) PAYEE_BYTES else OTHER_PAYEE_BYTES
        val later = receive(3, payee = payee)
        sut.afterReceive()
        assertEquals(later, paid.last().first)
    }

    @Test
    fun `nothing is paid to a contact who is removed while the last look asks for them`() = runTest {
        // One the user deleted before, who is a contact again.
        deleted = setOf(PAYEE)
        val contactsNow: suspend (NativeWallet) -> List<String> = {
            sut.noteGone(listOf(PAYEE)) { true }
            listOf(PAYEE)
        }
        running = Running { createSut(contactsNow = contactsNow) }
        startPaying()
        nowMs += MINUTE
        val request = receive(1)

        sut.afterReceive()

        assertEquals(emptyList(), paid)
        repeat(2) { sut.afterReceive() }
        assertLeftToUser(request)
    }

    @Test
    fun `a removal that couldn't be noted isn't noted in the file of the next store`() = runTest {
        startPaying()
        // Each file is first written beside itself.
        val inTheWay = File(folder.root, "allowances.json.tmp").also { it.mkdir() }
        assertFailsWith<IOException> { sut.noteGone(listOf(PAYEE)) { true } }
        inTheWay.delete()

        sut.reset()
        sut.forgetRemovals()
        file("allowances").delete()
        nowMs += MINUTE
        val request = receive(1)
        sut.afterReceive()

        assertEquals(emptyMap(), journal.read().goneAtMs)
        repeat(2) { sut.afterReceive() }
        assertEquals(listOf(request), paid.map { it.first })
    }

    @Test
    fun `a contact isn't noted as gone once their wallet closed, as the file is the next identity's`() = runTest {
        startPaying()
        val kept = journal.read()

        assertFailsWith<PaykitWalletClosedError> { sut.noteGone(listOf(PAYEE)) { false } }
        sut.afterReceive()

        assertEquals(kept, journal.read())
    }

    @Test
    fun `an allowance the list lacks until the feed is read starts over after its contact was gone`() = runTest {
        whenever(nativeWallet.allowances()).thenReturn(allowanceList())
        allowances = createAllowances { nativeWallet }
        startPaying()
        nowMs += MINUTE
        val request = receive(1)
        sut.noteGone(listOf(PAYEE)) { true }

        // The screens read the list, and so does what follows a read that isn't at the end yet.
        allowances.refresh()
        allowances.afterReceive(nativeWallet, isAtEnd = false)

        // The proposal got no answer, and was accepted before they were gone.
        doReturn(allowanceList(view())).whenever(nativeWallet).allowances()
        val gone = allowances.onReading()
        assertEquals(setOf(PAYEE), gone.atMs.keys)
        allowances.afterReceive(nativeWallet, gone = gone)

        assertStartsOver(request)
    }

    @Test
    fun `an allowance accepted after its contact was saved pays from its acceptance`() = runTest {
        entries.value = emptyList()
        startPaying()
        sut.noteGone(listOf(PAYEE)) { true }
        nowMs += 6 * MINUTE
        entries.value = listOf(allowance(acceptedAtMs = nowMs))
        nowMs += MINUTE
        val request = receive(1)

        sut.afterReceive()

        assertEquals(listOf(request), paid.map { it.first })
    }

    @Test
    fun `an acceptance the contact's clock can have put after their removal starts over`() = runTest {
        entries.value = emptyList()
        startPaying()
        sut.noteGone(listOf(PAYEE)) { true }
        entries.value = listOf(allowance(acceptedAtMs = nowMs + 4 * MINUTE))
        val request = receive(1, createdAtMs = nowMs + 5 * MINUTE)

        assertStartsOver(request)
    }

    @Test
    fun `a start kept from the contact's clock, ahead of their removal, starts over`() = runTest {
        entries.value = listOf(allowance(acceptedAtMs = nowMs + 4 * MINUTE))
        startPaying()
        val request = receive(1, createdAtMs = nowMs + 5 * MINUTE)
        sut.noteGone(listOf(PAYEE)) { true }

        assertStartsOver(request)
    }

    @Test
    fun `an app that leaves the screen while the contact is asked for pays once it is back`() = runTest {
        startPaying()
        val request = receive(1)
        var isLookedAtAgain = false
        onRequests = { if (plans.current != null) isLookedAtAgain = true }
        whenever(nativeWallet.keptPeer(PAYEE_BYTES)).doSuspendableAnswer {
            if (isLookedAtAgain) isAppOnScreen.value = false
            KeptPeer.KEPT
        }

        sut.afterReceive()
        assertTrue(isLookedAtAgain)
        assertEquals(emptyList(), paid)

        whenever(nativeWallet.keptPeer(PAYEE_BYTES)).thenReturn(KeptPeer.KEPT)
        isAppOnScreen.value = true
        sut.afterReceive()
        assertEquals(listOf(request), paid.map { it.first })
    }

    // The screen is what a payment asks for last.
    @Test
    fun `a payment doesn't go out once its contact is gone or the user began to delete them, however late`() = runTest {
        // Each file is first written beside itself.
        val inTheWay = File(folder.root, "allowances.json.tmp")
        val removals = mapOf(
            "noted" to { sut.noteGone(listOf(PAYEE)) { true } },
            "couldn't be noted" to {
                inTheWay.mkdir()
                assertFailsWith<IOException> { sut.noteGone(listOf(PAYEE)) { true } }
                inTheWay.delete()
            },
            "begun" to { leaving = PAYEE },
        )
        var onLastLook: (() -> Unit)? = null
        val screen = flow {
            if (plans.current != null) onLastLook?.also { onLastLook = null }?.invoke()
            emit(true)
        }
        running = Running { createSut(isAppOnScreen = screen) }
        startPaying()
        var seed = 0
        for ((name, remove) in removals) {
            nowMs += MINUTE
            val earlier = paid.toList()
            receive(++seed)
            onLastLook = { remove() }

            sut.afterReceive()

            assertNull(onLastLook, name)
            assertEquals(earlier, paid, name)
            leaving = null
            nowMs += MINUTE
            repeat(2) { sut.afterReceive() }
        }
    }

    @Test
    fun `a contact whose deletion failed is paid once that ended`() = runTest {
        startPaying()
        leaving = PAYEE
        val request = receive(1)
        sut.afterReceive()
        assertEquals(emptyList(), paid)
        assertPaidByAllowance(request)

        leaving = null
        sut.afterReceive()
        assertEquals(listOf(request), paid.map { it.first })
    }

    @Test
    fun `an allowance starts to pay only once the feed was read to its end, and leaves what that read brings`() =
        runTest {
            entries.value = emptyList()
            startPaying()
            entries.value = listOf(allowance())
            onReceive = { report(stopped = true) }

            read(stopped = true)
            sut.pay()
            val earlier = receive(1, createdAtMs = 0L)
            onReceive = { report() }
            read()
            sut.pay()
            assertEquals(emptyList(), paid)
            assertLeftToUser(earlier)

            val later = receive(2)
            sut.afterReceive()
            assertEquals(listOf(later), paid.map { it.first })
        }

    @Test
    fun `an allowance that goes on after a pause leaves what the rest of the feed brings to the user`() = runTest {
        startPaying()
        entries.value = listOf(allowance(isPaused = true))
        sut.afterReceive()
        entries.value = listOf(allowance())
        onReceive = { report(stopped = true) }

        read(stopped = true)
        sut.pay()
        val earlier = receive(1)
        onReceive = { report() }
        sut.afterReceive()

        assertEquals(emptyList(), paid)
        assertLeftToUser(earlier)
    }

    @Test
    fun `an allowance that starts between two reads reads the feed first, so the next request is paid`() = runTest {
        entries.value = emptyList()
        startPaying()
        entries.value = listOf(allowance())
        var earlier: String? = null
        onReceive = {
            if (earlier == null) earlier = receive(1, createdAtMs = 0L)
            report()
        }

        sut.pay()
        val later = receive(2)
        sut.afterReceive()

        assertEquals(listOf(later), paid.map { it.first })
        assertLeftToUser(checkNotNull(earlier))
    }

    @Test
    fun `a read that began before the user's yes starts no allowance`() = runTest {
        val proposal = view().copy(status = AllowanceStatus.PROPOSED, proposedHere = false)
        whenever(nativeWallet.allowances()).thenReturn(allowanceList(proposal))
        allowances = createAllowances { nativeWallet }
        startPaying()
        whenever(nativeWallet.acceptExecutableAllowance(any(), any())).doSuspendableAnswer {
            doReturn(allowanceList(view())).whenever(nativeWallet).allowances()
            "message"
        }

        assertTrue(allowances.accept(ALLOWANCE).isSuccess)
        sut.onReceived(isAtEnd = true, mayStart = true)
        val earlier = receive(1, createdAtMs = 0L)
        sut.afterReceive()
        assertEquals(emptyList(), paid)
        assertLeftToUser(earlier)

        val later = receive(2)
        sut.afterReceive()
        assertEquals(listOf(later), paid.map { it.first })
    }

    // What the contact asked for before can come with a later read otherwise, also when only its record isn't written.
    @Test
    fun `an allowance the user accepted starts only after a read that left nothing waiting`() = runTest {
        val kept = WalletEventData.Delivery(DeliveryEvent.KeptBatchesWaiting(1uL, "code"))
        val deferred = WalletEventData.Inbox(InboxEvent.ProtocolDeferred(1uL, null, "paykit", "allowance"))
        val reads = listOf(
            report(scopeKeysAwaited = true),
            report(deferred),
            report(deferred, kept),
            report(kept),
        )
        reads.forEachIndexed { index, read ->
            paid.clear()
            received.clear()
            restart()
            nowMs += 60 * MINUTE
            entries.value = listOf(allowance(acceptedAtMs = nowMs).copy(id = "0$index", isProposedByMe = false))
            var feedReads = 0
            onReceive = { read.also { feedReads++ } }
            repeat(2) { sut.pay() }
            assertEquals(1, feedReads, "$index")

            // As far ahead as a clock may be.
            val earlier = receive(seed = 2 * index + 1, createdAtMs = nowMs + 5 * MINUTE)
            onReceive = { report() }
            assertPaysOnlyLater(earlier, later = 2 * index + 2)
        }
    }

    // The Dispatch can refuse a record for good, as over a quota, and Paykit writes it once there is room.
    @Test
    fun `a request whose record is still owed as an allowance starts stays the user's`() = runTest {
        startPaying()
        val accepted = allowance(acceptedAtMs = 60 * MINUTE).copy(id = "04", isProposedByMe = false)
        for ((index, before) in listOf(emptyList(), listOf(allowance(isPaused = true))).withIndex()) {
            paid.clear()
            received.clear()
            nowMs += 60 * MINUTE
            entries.value = before
            sut.afterReceive()
            // As far ahead as a clock may be.
            val owed = receive(
                seed = 2 * index + 1,
                status = OneTimeRequestStatus.UNRECORDED,
                createdAtMs = nowMs + 5 * MINUTE,
            )
            entries.value = listOf(if (before.isEmpty()) accepted else allowance())
            sut.afterReceive()

            received[0] = received.single().copy(status = OneTimeRequestStatus.OPEN)
            requests.notifyChanged()
            assertPaysOnlyLater(owed, later = 2 * index + 2)
        }
    }

    @Test
    fun `a new allowance reads the feed itself again after a sign-out, a whole read or another start`() = runTest {
        requests.onSynced()
        var feedReads = 0
        var isWhole = false
        var meanwhile: suspend () -> Unit = {}
        onReceive = {
            feedReads++
            meanwhile()
            report(scopeKeysAwaited = !isWhole)
        }
        val first = allowance(acceptedAtMs = nowMs).copy(isProposedByMe = false)
        entries.value = listOf(first)
        repeat(2) { sut.pay() }
        assertEquals(1, feedReads)

        sut.reset()
        // The next read is overtaken by one that brings all there is.
        meanwhile = { sut.onReceived(isAtEnd = true, mayStart = true) }
        sut.pay()
        meanwhile = {}
        assertEquals(2, feedReads, "After a sign-out")
        repeat(2) { sut.pay() }
        assertEquals(3, feedReads, "After a whole read")

        isWhole = true
        entries.value = listOf(first, first.copy(id = "04"))
        sut.pay()
        // The user pauses the first and resumes it.
        entries.value = listOf(first.copy(isPaused = true), first.copy(id = "04"))
        sut.pay()
        assertEquals(4, feedReads)
        entries.value = listOf(first, first.copy(id = "04"))
        sut.pay()
        assertEquals(5, feedReads, "After another start")
    }

    @Test
    fun `a read that began before the last look at the allowances starts none seen then`() = runTest {
        requests.onSynced()
        sut.onReceived(isAtEnd = true, mayStart = true)

        sut.onReceived(isAtEnd = true, mayStart = false)
        assertFalse(journal.load().isPaying(allowance()))

        sut.onReceived(isAtEnd = true, mayStart = true)
        assertTrue(journal.load().isPaying(allowance()))
    }

    @Test
    fun `nothing is paid before the feed is read whole and the restore check is done`() = runTest {
        isReconciled = false
        startPaying()
        val request = receive(1)

        sut.afterReceive()
        assertEquals(emptyList(), paid)
        assertAwaited(request)

        requests.onReset()
        isReconciled = true
        sut.afterReceive()
        assertEquals(emptyList(), paid)

        requests.onSynced()
        sut.afterReceive()
        assertEquals(listOf(request), paid.map { it.first })
    }

    @Test
    fun `nothing is paid after a read cut off in the middle, and never what the rest of the feed cancels`() = runTest {
        suspend fun readPage(more: Boolean) {
            onReceive = { report(more = more) }
            requests.onRead(nativeWallet, requests.receive(nativeWallet))
            if (!more) requests.onSynced()
            sut.onReceived(isAtEnd = !more, mayStart = !more)
        }
        for ((index, isStart) in listOf(true, false).withIndex()) {
            received.clear()
            startPaying()
            nowMs += MINUTE
            running = Running()
            if (!isStart) requests.onSynced()
            val following = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sut.follow() }
            val canceled = receive(10 * index + 1)
            readPage(more = true)
            onReceive = { throw WalletException.RetryLater(failure("transport")) }
            repeat(2) {
                isAppOnScreen.value = false
                isAppOnScreen.value = true
            }
            assertEquals(emptyList(), paid, "At the start: $isStart")

            received[0] = received[0].copy(status = OneTimeRequestStatus.CANCELLED)
            val open = receive(10 * index + 2)
            readPage(more = false)

            assertEquals(listOf(open), paid.map { it.first }, "At the start: $isStart")
            assertEquals(PaykitIncomingRequest.Status.CANCELLED, status(canceled))
            following.cancel()
            paid.clear()
        }
    }

    @Test
    fun `a request above the per-payment limit asks at once and tells the user once`() = runTest {
        val events = events()
        startPaying()
        payingWallet.isReady = false
        val request = receive(1, sats = PER_PAYMENT + 1uL)
        assertEquals(PaykitIncomingRequest.Status.PAYABLE, status(request))

        repeat(2) { sut.afterReceive() }

        assertEquals(emptyList(), paid)
        assertEquals(listOf<PaykitAllowanceEvent>(PaykitAllowanceEvent.LimitReached(PAYEE, PER_PAYMENT + 1uL)), events)
    }

    @Test
    fun `what the user hears while nothing listens waits, and is told once`() = runTest {
        startPaying()
        receive(1, sats = PER_PAYMENT + 1uL)
        sut.afterReceive()
        sut.onPaid("a1", PAYEE, 1_000uL)

        val expected = listOf(
            PaykitAllowanceEvent.LimitReached(PAYEE, PER_PAYMENT + 1uL),
            PaykitAllowanceEvent.PaidAutomatically("a1", PAYEE, 1_000uL),
        )
        assertEquals(expected, events())
        assertEquals(emptyList(), events())
    }

    @Test
    fun `a payment that a listener couldn't tell goes to the next one`() = runTest {
        sut.onPaid("a1", PAYEE, 1_000uL)
        val notice = sut.events.first()

        sut.tellLater(notice)

        val heard = events()
        assertEquals(listOf(notice.event), heard)

        // Handed back only once the next identity is signed in.
        signIn = 2
        sut.tellLater(notice)
        assertEquals(1, heard.size)
    }

    @Test
    fun `a payment given to a listener that leaves at that moment goes to the next one`() = runTest {
        val left = mutableListOf<PaykitAllowanceNotice>()
        val leaving = launch(StandardTestDispatcher(testScheduler)) { sut.events.collect { left += it } }
        runCurrent()

        sut.onPaid("a1", PAYEE, 1_000uL)
        leaving.cancelAndJoin()

        assertEquals(emptyList(), left)
        val next: List<PaykitAllowanceEvent> = events()
        assertEquals(listOf(PaykitAllowanceEvent.PaidAutomatically("a1", PAYEE, 1_000uL)), next)
    }

    @Test
    fun `only the latest payments wait for a listener, with one that comes back from one who left`() = runTest {
        val leaving = launch(StandardTestDispatcher(testScheduler)) { sut.events.collect {} }
        runCurrent()

        for (id in 1..18) sut.onPaid("a$id", PAYEE, 1_000uL)
        leaving.cancelAndJoin()

        // The listener was given the first one.
        assertEquals(
            (4..18).map { "a$it" } + "a1",
            events().map { (it as PaykitAllowanceEvent.PaidAutomatically).attemptId },
        )
    }

    @Test
    fun `what the user didn't hear before a sign-out is never told`() = runTest {
        sut.onPaid("a1", PAYEE, 1_000uL)
        sut.onPaid("a2", PAYEE, 2_000uL)

        sut.reset()

        val heard = events()
        assertEquals(emptyList(), heard)
        // The same identity signs in again, and Paykit's outcome comes only now.
        sut.onPaid("a1", PAYEE, 1_000uL)
        assertEquals(1, heard.size)
    }

    @Test
    fun `what comes once the sign-in ended is told to nobody, though the wallet is still open`() = runTest {
        val heard = events()
        sut.onPaid("a1", PAYEE, 1_000uL)
        assertEquals(1, heard.size)

        signIn = null
        sut.onPaid("a2", PAYEE, 2_000uL)

        assertEquals(1, heard.size)

        // The wallet closed, and the next identity's opens.
        sut.reset()
        signIn = 2
        sut.onPaid("a3", PAYEE, 3_000uL)

        assertEquals(PaykitAllowanceEvent.PaidAutomatically("a3", PAYEE, 3_000uL), heard.last())
        assertEquals(2, heard.size)
    }

    @Test
    fun `what a busy listener gets late is told only while its sign-in is still there`() = runTest {
        val heard = mutableListOf<PaykitAllowanceEvent>()
        backgroundScope.launch(StandardTestDispatcher(testScheduler)) { sut.events.collect { heard += it.event } }
        runCurrent()

        // Handed to the listener, who gets to it only after the next sign-in began.
        sut.onPaid("a1", PAYEE, 1_000uL)
        signIn = null
        sut.reset()
        signIn = 2
        sut.onPaid("a2", PAYEE, 2_000uL)
        runCurrent()

        assertEquals(listOf<PaykitAllowanceEvent>(PaykitAllowanceEvent.PaidAutomatically("a2", PAYEE, 2_000uL)), heard)
    }

    @Test
    fun `an automatic payment is told once, and saved as told only after that`() = runTest {
        val attempt = PaykitMethodAttempt(
            attemptId = "a1",
            endpoint = PaykitBitcoin.LIGHTNING_BOLT11,
            payload = "lnbcrt1",
            amountValue = "0.00001",
            rail = PaykitMethodAttempt.Rail.LIGHTNING,
            createdAtMs = 1,
            allowance = "0303",
        )
        requests.journal.begin(attempt)

        repeat(2) { sut.onPaid("a1", PAYEE, 1_000uL) }

        assertEquals(1, events().size)
        assertEquals(listOf(false), requests.journal.attempts().map { it.isToldPaid }, "The app can still close")
        sut.onPaidTold("a1")
        assertEquals(listOf(true), requests.journal.attempts().map { it.isToldPaid })
        // One that went with its wallet is none to save.
        sut.onPaidTold("gone")
        assertEquals(1, requests.journal.attempts().size)
    }

    @Test
    fun `over the monthly limit a request stays manual for good and tells the user once`() = runTest {
        val events = events()
        startPaying()
        pay = { refused(WalletException.RetryLater(failure("allowance_limit"))) }
        val request = receive(1)

        sut.afterReceive()
        pay = { paidResult(it) }
        changeAllowances()
        sut.afterReceive()
        createSut().afterReceive()

        assertEquals(1, paid.size)
        assertEquals(PaykitIncomingRequest.Status.PAYABLE, status(request))
        assertEquals(listOf<PaykitAllowanceEvent>(PaykitAllowanceEvent.LimitReached(PAYEE, 1_000uL)), events)
    }

    @Test
    fun `a request above the monthly limit is never given to paykit, and the user is told once`() = runTest {
        val events = events()
        startPaying()
        entries.value = listOf(allowance().copy(monthlyLimitSats = 999uL))
        val request = receive(1)

        repeat(2) { sut.afterReceive() }

        assertEquals(emptyList(), paid)
        assertEquals(PaykitIncomingRequest.Status.PAYABLE, status(request))
        assertEquals(listOf<PaykitAllowanceEvent>(PaykitAllowanceEvent.LimitReached(PAYEE, 1_000uL)), events)
    }

    @Test
    fun `a covered request the node can't pay yet is shown, and paid once it can`() = runTest {
        startPaying()
        payingWallet.isReady = false
        val request = receive(1)

        sut.afterReceive()
        assertEquals(emptyList(), paid)
        assertAwaited(request)

        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sut.follow() }
        payingWallet.isReady = true
        payingWallet.becameReady.emit(Unit)

        assertEquals(listOf(request), paid.map { it.first })
    }

    @Test
    fun `a covered request is shown while bitkit waits for ring's approval, and paid after it`() = runTest {
        startPaying()
        isSessionRefused = true
        val request = receive(1)

        repeat(2) { sut.afterReceive() }
        assertEquals(emptyList(), paid)
        assertAwaited(request)

        isSessionRefused = false
        sut.afterReceive()
        assertEquals(listOf(request), paid.map { it.first })
    }

    @Test
    fun `nothing is paid once ring ended bitkit's sign-in, also while the contact is asked for`() = runTest {
        deleted = setOf(PAYEE)
        // The last thing asked of the wallet, about a deleted contact that is back.
        val contactsNow: suspend (NativeWallet) -> List<String> = {
            isSessionRefused = true
            listOf(PAYEE)
        }
        running = Running { createSut(contactsNow = contactsNow) }
        startPaying()
        receive(1)

        sut.afterReceive()

        assertTrue(isSessionRefused)
        assertEquals(emptyList(), paid)
    }

    @Test
    fun `a covered request the balance can't pay yet is shown, and paid once it can`() = runTest {
        startPaying()
        payingWallet.funds = 10uL
        val request = receive(1)

        repeat(2) { sut.afterReceive() }
        assertEquals(emptyList(), paid)
        assertAwaited(request)

        payingWallet.funds = 1_000uL
        assertEquals(PaykitIncomingRequest.Status.BEING_PAID, status(request))
        sut.afterReceive()

        assertEquals(listOf(request), paid.map { it.first })
        assertEquals(PaykitIncomingRequest.Status.PAID, status(request))
    }

    @Test
    fun `the next payment waits until the balance that the one before it left is read, and goes by that`() = runTest {
        val contactLists = mock<PaykitContactLists> { onBlocking { contacts(any()) } doReturn listOf(PAYEE) }
        whenever(nativeWallet.identity()).thenReturn(ByteArray(32) { 3 })
        var funds = 1_000uL
        val read = CompletableDeferred<Unit>()
        val awaitBalance: suspend () -> Unit = {
            if (paid.isNotEmpty()) {
                read.await()
                funds = 10uL
            }
        }
        running = Running { createInjected(contactLists, awaitBalance = awaitBalance, covers = { it <= funds }) }
        App.currentActivity = CurrentActivity().also { it.onActivityStarted(mock()) }
        startPaying()
        nowMs += MINUTE
        val covered = listOf(receive(1), receive(2))

        val pass = launchNow { sut.afterReceive() }
        val isWaiting = pass.isActive
        val isNextBegun = requests.isPayingAutomatically(covered.last())
        read.complete(Unit)
        pass.join()

        assertTrue(isWaiting)
        assertFalse(isNextBegun)
        assertEquals(covered.take(1), paid.map { it.first })
        assertAwaited(covered.last())
    }

    @Test
    fun `a covered request that can't be paid yet has the wallet asked for it alone besides the list`() = runTest {
        startPaying()
        payingWallet.isReady = false
        receive(1)
        // The first read since the allowance pays looks for what came before that.
        sut.afterReceive()
        clearInvocations(nativeWallet)

        sut.afterReceive()
        requests.incomingRequests()

        // One read for all who list it, and one of it alone just before it would be paid.
        verify(nativeWallet, times(1)).requests()
        verify(nativeWallet, times(1)).request(received.single().id)
    }

    @Test
    fun `the whole list is read as often for several payments as for one`() = runTest {
        startPaying()
        var lists = 0
        whenever(nativeWallet.requests()).doSuspendableAnswer {
            lists++
            requestList(*received.toTypedArray())
        }
        suspend fun listsReadFor(vararg seeds: Int): Int {
            val keys = seeds.map { receive(it) }
            val before = lists
            sut.afterReceive()
            assertEquals(keys, paid.map { it.first }.takeLast(keys.size))
            return lists - before
        }

        listsReadFor(1)
        val forOne = listsReadFor(2)

        assertEquals(forOne, listsReadFor(3, 4, 5))
    }

    @Test
    fun `a request Paykit can't open just before its payment waits, and is paid once it can`() = runTest {
        startPaying()
        val request = receive(1)
        val listed = received.toList()
        whenever(nativeWallet.request(any())).doSuspendableAnswer {
            throw WalletException.Permanent(failure("not_found"))
        }

        sut.afterReceive()
        assertEquals(emptyList(), paid)
        assertPaidByAllowance(request)

        whenever(nativeWallet.request(any())).doSuspendableAnswer { listed.single() }
        sut.afterReceive()
        assertEquals(listOf(request), paid.map { it.first })
    }

    @Test
    fun `nothing is paid once another phone goes on with the wallet, though every record is listed`() = runTest {
        startPaying()
        receive(1)
        whenever(nativeWallet.request(any())).doSuspendableAnswer {
            isPaused = true
            received.single()
        }

        sut.afterReceive()

        verify(nativeWallet).request(received.single().id)
        assertEquals(emptyList(), paid)
    }

    @Test
    fun `a request another app paid since the pass began isn't paid`() = runTest {
        startPaying()
        val first = receive(1)
        receive(2)
        pay = {
            received[1] = received[1].copy(status = OneTimeRequestStatus.PAID)
            paidResult(it)
        }

        sut.afterReceive()

        assertEquals(listOf(first), paid.map { it.first })
    }

    @Test
    fun `a request the user declined since the pass began isn't paid, though its record is still open`() = runTest {
        startPaying()
        val first = receive(1)
        receive(2)
        val failure = failure("transport_no_answer")
        whenever(failure.keptBatch()).thenReturn(ByteArray(1))
        whenever(nativeWallet.rejectRequest(any(), anyOrNull())).doSuspendableAnswer {
            throw WalletException.OutcomeUnknown(failure)
        }
        pay = {
            requests.decline(received[1].id)
            paidResult(it)
        }

        sut.afterReceive()

        assertEquals(OneTimeRequestStatus.OPEN, received[1].status)
        assertEquals(listOf(first), paid.map { it.first })
    }

    @Test
    fun `without an allowance that pays the wallet is asked once for all`() = runTest {
        requests.onSynced()
        entries.value = emptyList()
        receive(1)

        sut.afterReceive()
        requests.incomingRequests()

        verify(nativeWallet, times(1)).requests()
    }

    @Test
    fun `a covered request waits while Paykit doesn't pay under its allowance, and is paid once it does`() = runTest {
        val events = events()
        startPaying()
        entries.value = listOf(allowance().copy(isReadyToPay = false))
        val request = receive(1)

        repeat(2) { sut.afterReceive() }
        assertEquals(emptyList(), paid)
        assertAwaited(request)

        entries.value = listOf(allowance())
        assertEquals(PaykitIncomingRequest.Status.BEING_PAID, status(request))
        sut.afterReceive()

        assertEquals(listOf(request), paid.map { it.first })
        assertEquals(emptyList(), events)
    }

    @Test
    fun `a request over one allowance's limit waits for another that isn't ready yet`() = runTest {
        val events = events()
        startPaying()
        val other = allowance().copy(id = "0404")
        entries.value = listOf(allowance(), other.copy(isReadyToPay = false))
        sut.afterReceive()
        pay = { refused(WalletException.RetryLater(failure("allowance_limit"))) }
        val request = receive(1)

        sut.afterReceive()
        nowMs += 60.seconds.inWholeMilliseconds
        assertAwaited(request)

        pay = { paidResult(it) }
        entries.value = listOf(allowance().copy(isReadyToPay = false), other)
        sut.afterReceive()

        assertEquals(listOf(request, request), paid.map { it.first })
        assertEquals(PaykitIncomingRequest.Status.PAID, status(request))
        assertEquals(emptyList(), events)
    }

    @Test
    fun `a request of an allowance this wallet can't pay under comes to the user like any other`() = runTest {
        val events = events()
        startPaying()
        val waiting = receive(1)
        entries.value = listOf(allowance().copy(isReadyToPay = false, canPayHere = false))
        assertLeftToUser(waiting)
        sut.afterReceive()
        val later = receive(2)

        sut.afterReceive()

        assertEquals(emptyList(), paid)
        assertLeftToUser(later)
        assertEquals(emptyList(), events)
    }

    @Test
    fun `what an earlier app of this pubky left open is never paid by the next one, by itself or by hand`() = runTest {
        startPaying()
        val codes = listOf("being_handled_by_other_wallet", "may_be_paid_reconcile")
        for ((index, code) in codes.withIndex()) {
            paid.clear()
            // The Allowance names the earlier app, so nothing is even tried.
            entries.value = listOf(allowance().copy(canPayHere = false))
            sut.afterReceive()
            val open = receive(2 * index + 1)
            sut.afterReceive()
            assertEquals(emptyList(), paid, code)
            assertLeftToUser(open)

            // One given to this app pays only what comes after it, and Paykit refuses that while the other app's
            // payment is open at the Dispatch.
            nowMs += MINUTE
            entries.value = listOf(allowance(acceptedAtMs = nowMs).copy(id = "050$index"))
            val refusal = WalletException.NeedsUser(failure(code))
            pay = { refused(refusal) }
            sut.afterReceive()
            val later = receive(2 * index + 2)
            sut.afterReceive()
            changeAllowances()
            sut.afterReceive()
            createSut().afterReceive()
            assertEquals(setOf(later), paid.map { it.first }.toSet(), code)
            assertLeftToUser(open)
            assertLeftToUser(later)

            whenever(nativeWallet.payRequest(any(), any())).thenReturn(refused(refusal))
            for (request in received.takeLast(2)) {
                val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING)
                assertEquals(
                    PaykitPayResult.Refused(code),
                    requests.pay(request.id, plan, destination) { true }.result,
                )
            }
        }
        assertEquals(emptySet(), requests.paying.value)
    }

    @Test
    fun `an allowance this wallet can't pay under holds up no request over the limit of another`() = runTest {
        val events = events()
        startPaying()
        entries.value = listOf(allowance(), allowance().copy(id = "0404", isReadyToPay = false, canPayHere = false))
        pay = { refused(WalletException.RetryLater(failure("allowance_limit"))) }
        val request = receive(1)

        sut.afterReceive()

        assertLeftToUser(request)
        assertEquals(listOf<PaykitAllowanceEvent>(PaykitAllowanceEvent.LimitReached(PAYEE, 1_000uL)), events)
    }

    @Test
    fun `a payment still being submitted when the app stopped is never tried again`() = runTest {
        startPaying()
        val request = receive(1)
        attempt(received.single().id, PaykitMethodAttempt.State.SUBMITTING)

        sut.afterReceive()

        assertEquals(emptyList(), paid)
        assertEquals(setOf(request), requests.triedRequests())
    }

    @Test
    fun `a request the user is paying isn't paid automatically as well`() = runTest {
        startPaying()
        val request = receive(1)
        val userPays = CompletableDeferred<Unit>()
        whenever(nativeWallet.payRequest(any(), any())).doSuspendableAnswer {
            userPays.await()
            refused(WalletException.Permanent(failure("already_paid")))
        }
        val byHand = launch(UnconfinedTestDispatcher(testScheduler)) {
            val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING)
            // Its screen is gone, as nothing is paid automatically before that.
            requests.pay(received.single().id, plan, destination) { false }
        }
        assertEquals(setOf(request), requests.paying.value)

        sut.afterReceive()

        assertEquals(emptyList(), paid)
        assertEquals(setOf(request), requests.paying.value, "It is still the user's payment")
        userPays.complete(Unit)
        byHand.join()
        sut.afterReceive()

        assertEquals(emptyList(), paid, "What the user began stays theirs")
        assertEquals(PaykitIncomingRequest.Status.PAYABLE, status(request))
    }

    @Test
    fun `a request isn't paid automatically while its payment sheet is open, and is after it closed`() = runTest {
        startPaying()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sut.follow() }
        payingWallet.isReady = false
        val request = receive(1)
        sut.afterReceive()

        sut.setOpenRequest(request)
        payingWallet.isReady = true
        payingWallet.becameReady.emit(Unit)
        sut.afterReceive()
        assertEquals(emptyList(), paid)
        assertAwaited(request)
        val other = receive(2)
        sut.afterReceive()
        assertEquals(listOf(other), paid.map { it.first })

        sut.setOpenRequest(null)
        sut.afterReceive()
        assertEquals(listOf(other, request), paid.map { it.first })
    }

    @Test
    fun `a payment sheet that opens while an automatic payment gets ready stops it until that closes`() = runTest {
        startPaying()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sut.follow() }
        val request = receive(1)
        // The payment reads the feed itself, which can take a while.
        requests.onReset()
        requests.onSynced()
        onReceive = { report().also { sut.setOpenRequest(request) } }

        sut.pay()
        assertEquals(emptyList(), paid)
        assertEquals(emptySet(), journal.load().manualRequests, "The user hasn't answered it")

        onReceive = { report() }
        sut.setOpenRequest(null)
        assertEquals(listOf(request), paid.map { it.first })
    }

    @Test
    fun `a payment by hand that fails while an automatic one gets ready is the only one made`() = runTest {
        startPaying()
        requests.onReset()
        requests.onSynced()
        val request = receive(1)
        val isRead = CompletableDeferred<Unit>()
        onReceive = {
            onReceive = { report() }
            isRead.await()
            report()
        }
        whenever(nativeWallet.payRequest(any(), any())).doSuspendableAnswer {
            refused(WalletException.NotSent(failure("no_destination")))
        }
        val automatic = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sut.pay() }

        val byHand = payByHand()
        isRead.complete(Unit)
        automatic.join()
        byHand.join()
        sut.afterReceive()

        verify(nativeWallet).payRequest(any(), any())
        assertEquals(emptyList(), paid)
        assertLeftToUser(request)
        assertEquals(emptySet(), requests.paying.value)
        assertEquals(setOf(request), journal.load().manualRequests, "It holds after a restart too")
    }

    @Test
    fun `nothing is paid while the profile is deleted, and what the user tried stays theirs after that`() = runTest {
        startPaying()
        isDeletingProfile = true
        val byHand = receive(1)
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING)
        assertFailsWith<PaykitWalletClosedError> { requests.pay(received.last().id, plan, destination) { true } }
        val automatic = receive(2)

        sut.afterReceive()
        assertEquals(emptyList(), paid)

        isDeletingProfile = false
        sut.afterReceive()

        verify(nativeWallet, never()).payRequest(any(), any())
        assertEquals(listOf(automatic), paid.map { it.first })
        assertLeftToUser(byHand)
        assertTrue(byHand in journal.load().manualRequests, "It holds after a restart too")
    }

    @Test
    fun `a request the user tried to pay while the profile is deleted is kept as theirs with the refusal`() = runTest {
        startPaying()
        isDeletingProfile = true
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING)
        val byHand = receive(1)

        assertFailsWith<PaykitWalletClosedError> { requests.pay(received.last().id, plan, destination) { true } }
        assertEquals(setOf(byHand), journal.load().manualRequests)

        isDeletingProfile = false
        restart()
        sut.afterReceive()
        assertEquals(emptyList(), paid)
        assertLeftToUser(byHand)

        // Refused all the same when that can't be kept.
        isDeletingProfile = true
        receive(2)
        File(folder.root, "allowances.json.tmp").mkdir()
        assertFailsWith<PaykitWalletClosedError> { requests.pay(received.last().id, plan, destination) { true } }
        assertEquals(setOf(byHand), journal.load().manualRequests)
    }

    @Test
    fun `a payment by hand waits for the automatic one, which lets go only of its own`() = runTest {
        startPaying()
        val request = receive(1)
        val automaticEnds = CompletableDeferred<Unit>()
        pay = {
            automaticEnds.await()
            refused(WalletException.NotSent(failure("no_destination")))
        }
        val byHandEnds = CompletableDeferred<Unit>()
        whenever(nativeWallet.payRequest(any(), any())).doSuspendableAnswer {
            byHandEnds.await()
            refused(WalletException.NotSent(failure("no_destination")))
        }
        val automatic = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sut.pay() }

        val byHand = payByHand()
        verify(nativeWallet, never()).payRequest(any(), any())
        automaticEnds.complete(Unit)
        automatic.join()

        verify(nativeWallet).payRequest(any(), any())
        assertEquals(setOf(request), requests.paying.value, "The user's payment still runs")
        assertFalse(requests.isPayingAutomatically(request))
        byHandEnds.complete(Unit)
        byHand.join()
        assertEquals(emptySet(), requests.paying.value)
    }

    @Test
    fun `a payment by hand goes before the automatic ones that haven't begun, and each is paid once`() = runTest {
        startPaying()
        val covered = (1..10).map { receive(it) }
        val order = mutableListOf<String>()
        val isRead = CompletableDeferred<Unit>()
        var reads = 0
        val byHand = received[6].id
        whenever(nativeWallet.payRequest(any(), any())).doSuspendableAnswer {
            order += PaykitIncomingRequest.key(byHand)
            paidResult(byHand)
        }
        pay = { id ->
            order += PaykitIncomingRequest.key(id)
            if (order.size == 3) {
                // The user pays the seventh now, for which the feed is read first.
                nowMs += MINUTE
                onReceive = {
                    reads++
                    isRead.await()
                    report()
                }
                payByHand(byHand)
            }
            paidResult(id)
        }

        val pass = startPass()
        assertEquals(covered.take(3), order)
        assertEquals(1, reads, "The next automatic payment waits before it reads anything")
        assertTrue(pass.isActive)

        isRead.complete(Unit)
        pass.join()
        assertEquals(covered.take(3) + covered[6] + covered.subList(3, 6) + covered.drop(7), order)
    }

    @Test
    fun `automatic payments read and pay nothing while the user waits for one by hand, and go on by themselves`() =
        runTest {
            startPaying()
            val request = receive(1)
            val answer = CompletableDeferred<Unit>()
            val byHand = payOtherByHand { answer.await() }
            clearInvocations(nativeWallet)

            val pass = startPass()
            assertTrue(pass.isActive)
            verify(nativeWallet, never()).requests()
            assertEquals(emptyList(), paid)

            answer.complete(Unit)
            byHand.join()
            pass.join()
            assertEquals(listOf(request), paid.map { it.first })
        }

    @Test
    fun `automatic payments go on once the screen of the payment by hand is gone, whose answer is still to come`() =
        runTest {
            requestsDispatcher = UnconfinedTestDispatcher(testScheduler)
            startPaying()
            val request = receive(1)
            var isShown = true
            val byHand = payOtherByHand({ isShown }) { awaitCancellation() }
            val pass = startPass()
            advanceTimeBy(5.seconds)
            assertEquals(emptyList(), paid)

            isShown = false
            advanceTimeBy(1.seconds)
            runCurrent()
            assertTrue(pass.isCompleted)
            assertEquals(listOf(request), paid.map { it.first })
            assertFalse(byHand.isCancelled)
        }

    @Test
    fun `what ends while automatic payments wait for one by hand isn't paid after it`() = runTest {
        startPaying()
        val ends = listOf<Pair<() -> Unit, () -> Unit>>(
            { entries.value = listOf(allowance().copy(lifecycle = AllowanceStatus.ENDED)) } to
                { entries.value = listOf(allowance()) },
            { isEnabled.value = false } to { isEnabled.value = true },
            { received[received.lastIndex] = received.last().copy(status = OneTimeRequestStatus.CANCELLED) } to {},
        )
        ends.forEachIndexed { index, (end, undo) ->
            receive(index + 1)
            val answer = CompletableDeferred<Unit>()
            val byHand = payOtherByHand { answer.await() }
            val pass = startPass()
            assertTrue(pass.isActive, "$index")

            end()
            answer.complete(Unit)
            byHand.join()
            pass.join()

            assertEquals(emptyList(), paid, "$index")
            received.clear()
            undo()
        }
    }

    @Test
    fun `an automatic payment waits for one by hand that began during its checks, and goes by what that left`() =
        runTest {
            val byHand = payByHandDuringChecks()
            startPaying()
            val changes = listOf<Pair<() -> Unit, () -> Unit>>(
                { payingWallet.funds = 10uL } to { payingWallet.funds = 1_000_000uL },
                { isReconciled = false } to { isReconciled = true },
                { entries.value = listOf(allowance().copy(lifecycle = AllowanceStatus.ENDED)) } to
                    { entries.value = listOf(allowance()) },
                { received[received.lastIndex] = received.last().copy(status = OneTimeRequestStatus.CANCELLED) } to {},
            )
            changes.forEachIndexed { index, (change, undo) ->
                receive(index + 1)
                val answer = byHand.begin()
                val pass = startPass()
                assertTrue(pass.isActive, "$index")
                assertEquals(emptyList(), paid, "$index")

                change()
                answer.complete(Unit)
                pass.join()

                assertEquals(emptyList(), paid, "$index")
                received.clear()
                undo()
            }

            val request = receive(changes.size + 1)
            val answer = byHand.begin()
            val pass = startPass()
            answer.complete(Unit)
            pass.join()
            assertEquals(listOf(request), paid.map { it.first })
        }

    /** The user pays another contact once each time after [begin], as the next automatic payment is about to go out. */
    private inner class PaymentDuringChecks(private val scope: TestScope) {
        private var answer: CompletableDeferred<Unit>? = null

        fun begin() = CompletableDeferred<Unit>().also { answer = it }

        suspend fun onChecked() {
            val answer = answer ?: return
            this.answer = null
            val isUnderWay = CompletableDeferred<Unit>()
            scope.payOtherByHand {
                isUnderWay.complete(Unit)
                answer.await()
            }
            isUnderWay.await()
        }
    }

    private fun TestScope.payByHandDuringChecks(): PaymentDuringChecks {
        val byHand = PaymentDuringChecks(this)
        // The screen is looked at last.
        val isOnScreen = flow {
            byHand.onChecked()
            emit(true)
        }
        running = Running { createSut(isAppOnScreen = isOnScreen) }
        return byHand
    }

    @Test
    fun `nothing is paid automatically after a payment by hand during which the restore check came due`() = runTest {
        startPaying()
        val request = receive(1)
        val look = CompletableDeferred<Unit>()
        whenever(allowances.current()).doSuspendableAnswer {
            look.await()
            entries.value.orEmpty()
        }
        val pass = startPass()
        val answer = CompletableDeferred<Unit>()
        val byHand = payOtherByHand { answer.await() }
        look.complete(Unit)
        assertTrue(pass.isActive)

        isReconciled = false
        answer.complete(Unit)
        byHand.join()
        pass.join()
        assertEquals(emptyList(), paid)

        isReconciled = true
        sut.pay()
        assertEquals(listOf(request), paid.map { it.first })
    }

    @Test
    fun `a pass that waits for a payment by hand ends with its wallet, and the next one pays`() = runTest {
        startPaying()
        val request = receive(1)
        val answer = CompletableDeferred<Unit>()
        val byHand = payOtherByHand { answer.await() }
        val pass = startPass()
        // As at a sign-out or a wipe, which waits for nothing here.
        pass.cancelAndJoin()

        val ofClosed = startPass()
        val open = openWallet
        openWallet = { null }
        answer.complete(Unit)
        byHand.join()
        ofClosed.join()
        assertEquals(emptyList(), paid)

        openWallet = open
        sut.pay()
        assertEquals(listOf(request), paid.map { it.first })
    }

    @Test
    fun `a request that waited for a payment by hand isn't paid once its payee is no contact any more`() = runTest {
        startPaying()
        val byHandEnds = CompletableDeferred<Unit>()
        whenever(nativeWallet.payRequest(any(), any())).doSuspendableAnswer {
            byHandEnds.await()
            refused(WalletException.NotSent(failure("no_destination")))
        }
        receive(1)
        val byHand = payByHand()
        val request = receive(2)
        val automatic = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sut.pay() }
        assertTrue(automatic.isActive)

        // Another device removed them, which only the next read tells.
        nowMs += MINUTE
        onReceive = { report().also { keptPeer = KeptPeer.NOT_KEPT } }
        byHandEnds.complete(Unit)
        byHand.join()
        automatic.join()

        assertEquals(emptyList(), paid)
        assertLeftToUser(request)
    }

    @Test
    fun `a request says that an allowance pays it until it is paid, and not when the user pays it`() = runTest {
        startPaying()
        val request = receive(1)
        val ends = CompletableDeferred<Unit>()
        pay = {
            attempt(it, PaykitMethodAttempt.State.SUBMITTING)
            plans.began("attempt")
            ends.await()
            throw WalletException.OutcomeUnknown(failure("timeout"))
        }
        val automatic = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sut.pay() }

        assertTrue(requests.isPayingAutomatically(request))
        assertPaidByAllowance(request)
        ends.complete(Unit)
        automatic.join()
        assertFalse(requests.isPayingAutomatically(request))
        assertPaidByAllowance(request)

        val byHand = receive(2)
        whenever(nativeWallet.payRequest(any(), any())).doSuspendableAnswer { awaitCancellation() }
        payByHand()
        assertEquals(PaykitIncomingRequest.Status.BEING_PAID, status(byHand))
        assertFalse(shown(byHand).awaitsAutomaticPayment)
        assertFalse(requests.isPayingAutomatically(byHand))
    }

    @Test
    fun `what changed since an automatic payment was decided stops it, and it goes out once that is over`() = runTest {
        startPaying()
        val changes = listOf<Pair<() -> Unit, () -> Unit>>(
            { isEnabled.value = false } to { isEnabled.value = true },
            { isAppOnScreen.value = false } to { isAppOnScreen.value = true },
            { entries.value = listOf(allowance(isPaused = true)) } to { entries.value = listOf(allowance()) },
            { entries.value = listOf(allowance().copy(lifecycle = AllowanceStatus.ENDED)) } to
                { entries.value = listOf(allowance()) },
            { entries.value = listOf(allowance().copy(isReadyToPay = false)) } to
                { entries.value = listOf(allowance()) },
        )

        changes.forEachIndexed { index, (change, undo) ->
            paid.clear()
            val request = receive(index + 1)
            // The payment reads the feed itself, which can take a while.
            requests.onReset()
            requests.onSynced()
            onReceive = { report().also { change() } }
            sut.pay()
            assertEquals(emptyList(), paid, "Change $index")

            undo()
            onReceive = { report() }
            sut.pay()
            assertEquals(listOf(request), paid.map { it.first }, "Change $index")
        }
    }

    @Test
    fun `no limit is told of a request that is over by then`() = runTest {
        val events = events()
        startPaying()
        fun withdraw(index: Int) {
            received[index] = received[index].copy(status = OneTimeRequestStatus.CANCELLED)
        }
        pay = {
            withdraw(1)
            paidResult(it)
        }
        receive(1)
        receive(2, sats = PER_PAYMENT + 1uL)
        sut.afterReceive()

        pay = {
            withdraw(2)
            refused(WalletException.RetryLater(failure("allowance_limit")))
        }
        receive(3)
        sut.afterReceive()

        assertEquals(2, paid.size)
        assertEquals(emptyList(), events)
    }

    @Test
    fun `nothing is paid automatically while what is kept of the allowances can't be read`() = runTest {
        startPaying()
        val first = receive(1)
        val second = receive(2)
        pay = {
            file("allowances").writeText("{")
            paidResult(it)
        }

        sut.afterReceive()

        assertEquals(listOf(first), paid.map { it.first })
        assertLeftToUser(second)
    }

    @Test
    fun `a limit that couldn't be noted is noted with the next read`() = runTest {
        startPaying()
        val blocker = File(folder.root, "allowances.json.tmp")
        pay = {
            blocker.mkdir()
            refused(WalletException.RetryLater(failure("allowance_limit")))
        }
        val request = receive(1)
        sut.afterReceive()
        blocker.delete()

        sut.afterReceive()
        pay = { paidResult(it) }
        createSut().afterReceive()

        assertEquals(1, paid.size)
        assertLeftToUser(request)
    }

    @Test
    fun `a request whose decline Paykit kept isn't paid when a restart finds it open again`() = runTest {
        startPaying()
        payingWallet.isReady = false
        val request = receive(1)
        sut.afterReceive()
        assertAwaited(request)

        declineKept()
        sut.afterReceive()
        assertEquals(PaykitIncomingRequest.Status.DECLINED, status(request))
        restart()
        payingWallet.isReady = true
        repeat(2) { sut.afterReceive() }

        assertEquals(emptyList(), paid)
        assertLeftToUser(request)
    }

    @Test
    fun `a request over the monthly limit stays the user's though Paykit kept its decline`() = runTest {
        startPaying()
        pay = { refused(WalletException.RetryLater(failure("allowance_limit"))) }
        val request = receive(1)
        sut.afterReceive()
        assertEquals(setOf(request), journal.load().manualRequests)

        declineKept()
        sut.afterReceive()
        restart()
        pay = { paidResult(it) }
        repeat(2) { sut.afterReceive() }

        assertEquals(1, paid.size)
        assertLeftToUser(request)
    }

    @Test
    fun `a request over the monthly limit is forgotten once the user's decline of it went out`() = runTest {
        startPaying()
        pay = { refused(WalletException.RetryLater(failure("allowance_limit"))) }
        for (isRestarted in listOf(false, true)) {
            received.clear()
            val request = receive(1)
            sut.afterReceive()
            declineKept()
            if (isRestarted) restart()
            sut.afterReceive()
            assertEquals(setOf(request), journal.load().manualRequests)

            received[0] = received.single().copy(status = OneTimeRequestStatus.REJECTED)
            read()

            assertEquals(PaykitIncomingRequest.Status.DECLINED, status(request))
            assertEquals(emptySet(), journal.load().manualRequests)
        }
    }

    /** As one over the monthly limit, which only this phone keeps from being paid. */
    @Test
    fun `a request left to the user stays theirs after a clock that was ahead had it expired`() = runTest {
        for (isLeftOut in listOf(false, true)) {
            received.clear()
            paid.clear()
            restart()
            startPaying()
            pay = { refused(WalletException.RetryLater(failure("allowance_limit"))) }
            val request = receive(if (isLeftOut) 2 else 1)
            received[0] = received.single().copy(proposalExpiresAtMs = (nowMs + 10 * MINUTE).toULong())
            sut.afterReceive()
            assertEquals(1, paid.size)
            assertLeftToUser(request)

            restart()
            nowMs += 60 * MINUTE
            assertEquals(PaykitIncomingRequest.Status.EXPIRED, status(request))
            val unread = received.toList()
            if (isLeftOut) {
                received.clear()
                leftOut = 1uL
            }
            sut.afterReceive()
            assertEquals(PaykitIncomingRequest.Status.EXPIRED, status(request))
            nowMs -= 60 * MINUTE
            if (isLeftOut) {
                received += unread
                leftOut = 0uL
            }
            pay = { paidResult(it) }
            repeat(2) { sut.afterReceive() }

            assertEquals(1, paid.size, "Left out: $isLeftOut")
            assertLeftToUser(request)
        }
    }

    @Test
    fun `a request the user declined stays theirs after a restart`() = runTest {
        startPaying()
        payingWallet.isReady = false
        val request = receive(1)
        sut.afterReceive()
        assertAwaited(request)

        whenever(nativeWallet.rejectRequest(any(), anyOrNull())).doSuspendableAnswer { awaitCancellation() }
        val declined = shown(request)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { requests.dismiss(declined) }
        verify(nativeWallet).rejectRequest(any(), anyOrNull())
        restart()
        payingWallet.isReady = true
        repeat(2) { sut.afterReceive() }

        assertEquals(emptyList(), paid)
        assertLeftToUser(request)
    }

    @Test
    fun `a request whose decline failed stays the user's`() = runTest {
        startPaying()
        payingWallet.isReady = false
        val request = receive(1)
        sut.afterReceive()
        val error = WalletException.RetryLater(failure("dispatch_unavailable"))
        whenever(nativeWallet.rejectRequest(any(), anyOrNull())).doSuspendableAnswer { throw error }

        assertFailsWith<WalletException.RetryLater> { requests.dismiss(shown(request)) }
        payingWallet.isReady = true

        assertPaysOnlyLater(request, later = 2)
    }

    @Test
    fun `an allowance the user ended stays ended after a restart, and ends again until Paykit lists it so`() =
        runTest {
            startPayingUnder(view())
            endWithoutAnswer()
            restartWithAllowances()

            assertNothingIsPaid(seed = 1)
            assertEquals(listOf(AllowanceStatus.ENDED), allowances.current().map { it.lifecycle })

            val error = WalletException.RetryLater(failure("dispatch_unavailable"))
            onEnd = { throw error }
            allowances.afterReceive(nativeWallet)
            verify(nativeWallet, times(2)).endAllowance(any())
            assertNothingIsPaid(seed = 2)

            list(view().copy(status = AllowanceStatus.ENDED))
            repeat(2) { allowances.afterReceive(nativeWallet) }
            verify(nativeWallet, times(2)).endAllowance(any())
        }

    @Test
    fun `a proposal the user withdrew stays withdrawn, also once its contact accepted it`() = runTest {
        startPayingUnder(view().copy(status = AllowanceStatus.PROPOSED, acceptanceCreatedAtMs = null))
        endWithoutAnswer()
        restartWithAllowances()

        nowMs += MINUTE
        list(view().copy(acceptanceCreatedAtMs = nowMs.toULong()))
        assertNothingIsPaid(seed = 1)
        onEnd = { "message" }
        allowances.afterReceive(nativeWallet)

        verify(nativeWallet, times(2)).endAllowance(ALLOWANCE.fromHex())
        assertNothingIsPaid(seed = 2)
    }

    @Test
    fun `a payment that waits for the feed doesn't go out once the user ends its allowance`() = runTest {
        startPayingUnder(view())
        nowMs += MINUTE
        val request = receive(1)
        onReceive = {
            onReceive = { report() }
            endWithoutAnswer()
            report()
        }

        sut.afterReceive()

        verify(nativeWallet).endAllowance(any())
        assertEquals(emptyList(), paid)
        assertLeftToUser(request)
    }

    @Test
    fun `a payment Paykit prepares sends nothing once the user ends its allowance`() = runTest {
        startPayingUnder(view())
        receive(1)
        val refusals = mutableListOf<PaykitPaymentFailure?>()
        pay = {
            val request = checkNotNull(plans.current?.request)
            refusals += request.refusal
            endWithoutAnswer()
            refusals += request.refusal
            failedResult(it)
        }

        sut.afterReceive()

        assertEquals(listOf(null, PaykitPaymentFailure.REQUEST_UNAVAILABLE), refusals)
    }

    @Test
    fun `an allowance whose end failed never pays what came before, also when that couldn't be kept first`() = runTest {
        startPayingUnder(view())
        payingWallet.isReady = false
        val earlier = receive(1)
        sut.afterReceive()
        val kept = file("allowances").readBytes()
        file("allowances").writeText("not a state")
        val error = WalletException.RetryLater(failure("dispatch_unavailable"))
        onEnd = {
            file("allowances").writeBytes(kept)
            throw error
        }

        assertEquals<Throwable?>(error, allowances.end(ALLOWANCE).exceptionOrNull())
        payingWallet.isReady = true

        assertEquals(emptySet(), journal.read().endingAllowances)
        assertPaysOnlyLater(earlier, later = 2)
    }

    @Test
    fun `an allowance whose end failed goes on with what comes after that`() = runTest {
        startPayingUnder(view())
        payingWallet.isReady = false
        val earlier = receive(1)
        sut.afterReceive()
        assertAwaited(earlier)
        val error = WalletException.RetryLater(failure("dispatch_unavailable"))
        onEnd = { throw error }

        assertEquals<Throwable?>(error, allowances.end(ALLOWANCE).exceptionOrNull())
        payingWallet.isReady = true

        assertPaysOnlyLater(earlier, later = 2)
        assertEquals(listOf(AllowanceStatus.ACCEPTED), allowances.current().map { it.lifecycle })
        allowances.afterReceive(nativeWallet)
        verify(nativeWallet).endAllowance(any())
    }

    @Test
    fun `a setting that can't be read for a moment ends no automatic payment after it`() = runTest {
        startPaying()
        var isFailing = true
        val following = createSut(
            isEnabled = flow {
                if (isFailing) throw IOException("settings")
                emitAll(isEnabled)
            },
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { following.follow() }
        val request = receive(1)
        isFailing = false
        advanceTimeBy(1.minutes)

        following.onReceived(isAtEnd = true, mayStart = true)

        assertEquals(listOf(request), paid.map { it.first })
    }

    @Test
    fun `a request the user began to pay is never paid automatically, also when nothing was tried`() = runTest {
        startPaying()
        payingWallet.isReady = false
        val request = receive(1)
        sut.afterReceive()
        whenever(nativeWallet.payRequest(any(), any())).doSuspendableAnswer {
            refused(WalletException.NotSent(failure("no_destination")))
        }

        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING)
        requests.pay(received.single().id, plan, destination) { true }
        payingWallet.isReady = true
        changeAllowances()
        sut.afterReceive()

        assertEquals(emptyList(), paid)
        assertLeftToUser(request)
    }

    @Test
    fun `a failed automatic payment is the user's to pay for good`() = runTest {
        startPaying()
        pay = ::failedResult
        val request = receive(1)

        repeat(2) { sut.afterReceive() }
        changeAllowances()
        sut.afterReceive()
        createSut().afterReceive()

        assertEquals(1, paid.size)
        assertLeftToUser(request)
    }

    @Test
    fun `a payment that may have gone out is never tried again`() = runTest {
        startPaying()
        val doubt = refusal(RefusalKind.MayBePaid(mock<PriorPaymentDoubt>()))
        val unclear = listOf(
            WalletException.OutcomeUnknown(failure("transport_answer_too_large")),
            WalletException.NeedsUser(failure("may_be_paid", doubt)),
        )

        unclear.forEachIndexed { index, error ->
            pay = {
                plans.began("attempt")
                refused(error)
            }
            val request = receive(index + 1)
            sut.afterReceive()
            pay = { paidResult(it) }
            changeAllowances()
            sut.afterReceive()
            createSut().afterReceive()

            assertEquals(1, paid.count { it.first == request }, "$error")
        }
    }

    @Test
    fun `a request whose payment details are on their way is paid once they arrive`() = runTest {
        startPaying()
        pay = { refused(WalletException.RetryLater(failure("waiting_for_list"))) }
        val request = receive(1)

        sut.afterReceive()
        assertEquals(PaykitIncomingRequest.Status.BEING_PAID, status(request))
        nowMs += 59.seconds.inWholeMilliseconds
        pay = { paidResult(it) }
        repeat(2) { sut.afterReceive() }

        assertEquals(2, paid.size)
        assertEquals(PaykitIncomingRequest.Status.PAID, status(request))
    }

    @Test
    fun `a request refused because another phone goes on with the wallet stays for later and isn't shown`() = runTest {
        startPaying()
        pay = { refused(WalletException.Recovery(failure("paused"))) }
        val request = receive(1)

        sut.afterReceive()

        assertEquals(PaykitIncomingRequest.Status.BEING_PAID, status(request))
        pay = { paidResult(it) }
        sut.afterReceive()
        assertEquals(PaykitIncomingRequest.Status.PAID, status(request))
    }

    @Test
    fun `a request waits while the account is lost or out of reach, or its records aren't all listed yet`() = runTest {
        startPaying()
        val waits = listOf(
            "client_not_now",
            "scope_keys_awaited",
            "value_awaits_key",
            "records_unlisted",
            "records_not_listed",
            "floor_unreadable",
            "identity_unavailable",
            "dispatch_unavailable",
            "homeserver",
            "transport",
        ).associateWith { WalletException.RetryLater(failure(it)) }
        val losses = listOf(
            "stopped",
            "alarm",
            "chain",
            "recovery_required",
            "own_recovery_required",
            "dispatch_recovery_required",
            "dispatch_not_current",
            "gone",
        ).associateWith { WalletException.Recovery(failure(it)) }
        val answers = mapOf(
            "dispatch_not_found" to WalletException.Permanent(failure("dispatch_not_found")),
            "transport_no_answer" to WalletException.OutcomeUnknown(failure("transport_no_answer")),
            "dispatch_stale_generation" to WalletException.NotSent(failure("dispatch_stale_generation")),
        )

        val handedBack = (waits + losses + answers).entries.mapIndexedNotNull { index, (code, refusal) ->
            pay = { refused(refusal) }
            val request = receive(index + 1)
            sut.afterReceive()
            val isWaiting = status(request) == PaykitIncomingRequest.Status.BEING_PAID

            pay = { paidResult(it) }
            sut.afterReceive()
            code.takeUnless { isWaiting && status(request) == PaykitIncomingRequest.Status.PAID }
        }

        assertEquals(emptyList<String>(), handedBack)
    }

    @Test
    fun `a request waits for as long as Paykit can't read its allowance, and is paid once after that`() = runTest {
        val events = events()
        startPaying()
        val request = receive(1)
        pay = { refused(WalletException.RetryLater(failure("dispatch_unavailable"))) }

        repeat(4) {
            sut.afterReceive()
            assertEquals(it + 1, paid.size, "The same call goes out again")
            nowMs += MINUTE
            assertAwaited(request)
        }
        assertEquals(emptySet(), journal.read().manualRequests)
        assertEquals(emptyList(), events)
        verify(nativeWallet, never()).payRequest(any(), any())

        pay = { paidResult(it) }
        repeat(2) { sut.afterReceive() }
        assertEquals(5, paid.size)
        assertEquals(PaykitIncomingRequest.Status.PAID, status(request))
    }

    @Test
    fun `a payment that is still open is made once, and shows as paid once Paykit resumed it`() = runTest {
        startPaying()
        val request = receive(1)
        pay = {
            attempt(it, PaykitMethodAttempt.State.SUBMITTING)
            PaymentResult(PaymentDecision.Outcome(PaymentOutcome.Pending("attempt")), emptyList())
        }

        repeat(3) { sut.afterReceive() }
        assertEquals(1, paid.size)
        assertEquals(PaykitIncomingRequest.Status.BEING_PAID, status(request))

        paidResult(received.single().id)
        requests.handleOutcomes(listOf(PaymentOutcome.Paid("attempt", "message")), nativeWallet)
        sut.afterReceive()
        assertEquals(1, paid.size)
        assertEquals(PaykitIncomingRequest.Status.PAID, status(request))
    }

    @Test
    fun `payment details that take longer than a minute show the request, and still pay it once they arrive`() =
        runTest {
            startPaying()
            pay = { refused(WalletException.RetryLater(failure("waiting_for_list"))) }
            val request = receive(1)

            sut.afterReceive()
            nowMs += 60.seconds.inWholeMilliseconds
            repeat(2) { sut.afterReceive() }
            assertEquals(3, paid.size)
            assertAwaited(request)
            pay = { paidResult(it) }
            repeat(2) { sut.afterReceive() }

            assertEquals(4, paid.size)
            assertEquals(PaykitIncomingRequest.Status.PAID, status(request))
        }

    @Test
    fun `a request whose payment details take longer than a minute is shown without another read`() = runTest {
        ioDispatcher = UnconfinedTestDispatcher(testScheduler)
        startPaying()
        pay = { refused(WalletException.RetryLater(failure("waiting_for_list"))) }
        val request = receive(1)
        sut.afterReceive()
        var changes = 0
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { requests.changes.collect { changes++ } }

        nowMs += 59.seconds.inWholeMilliseconds
        advanceTimeBy(59.seconds)
        assertEquals(0, changes)
        assertEquals(PaykitIncomingRequest.Status.BEING_PAID, status(request))
        nowMs += 1.seconds.inWholeMilliseconds
        advanceTimeBy(2.seconds)

        assertEquals(1, changes)
        assertAwaited(request)
        assertEquals(1, paid.size)
    }

    @Test
    fun `a request refused while a server didn't answer is paid once with the next read`() = runTest {
        startPaying()

        listOf("identity_unavailable", "dispatch_unavailable").forEachIndexed { index, code ->
            pay = { refused(WalletException.RetryLater(failure(code))) }
            val request = receive(index + 1)
            sut.afterReceive()
            assertPaidByAllowance(request)

            pay = { paidResult(it) }
            repeat(2) { sut.afterReceive() }
            assertEquals(2, paid.count { it.first == request }, code)
            assertEquals(PaykitIncomingRequest.Status.PAID, status(request), code)
        }

        // Whether to pay an identity nobody confirms only the user decides.
        pay = { refused(WalletException.NeedsUser(failure("identity_unconfirmed"))) }
        val unconfirmed = receive(3)
        sut.afterReceive()
        pay = { paidResult(it) }
        repeat(2) { sut.afterReceive() }
        assertEquals(1, paid.count { it.first == unconfirmed })
        assertLeftToUser(unconfirmed)
    }

    @Test
    fun `a covered request is paid once spark alone can, and not again as the node runs`() = runTest {
        val contactLists = mock<PaykitContactLists> { onBlocking { contacts(any()) } doReturn listOf(PAYEE) }
        whenever(nativeWallet.identity()).thenReturn(ByteArray(32) { 3 })
        val node = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Starting))
        val sparkAlone = MutableStateFlow(0uL)
        running = Running { createInjected(contactLists, node = node, spark = sparkAlone) }
        App.currentActivity = CurrentActivity().also { it.onActivityStarted(mock()) }
        startPaying()
        nowMs += MINUTE
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sut.follow() }
        val request = receive(1)
        sut.afterReceive()
        assertEquals(emptyList(), paid)
        assertAwaited(request)

        // Spark gets ready with less than the request asks for, and more comes while the node still starts.
        sparkAlone.value = 10uL
        assertEquals(emptyList(), paid)
        assertAwaited(request)
        sparkAlone.value = 5_000uL
        assertEquals(listOf(request), paid.map { it.first })

        // What it paid leaves less, which starts nothing.
        clearInvocations(allowances)
        sparkAlone.value = 3_990uL
        verify(allowances, never()).current()

        node.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running)
        sut.afterReceive()
        assertEquals(listOf(request), paid.map { it.first })
    }

    @Test
    fun `what waits for more from spark is paid once as it comes while the node runs`() = runTest {
        val contactLists = mock<PaykitContactLists> { onBlocking { contacts(any()) } doReturn listOf(PAYEE) }
        whenever(nativeWallet.identity()).thenReturn(ByteArray(32) { 3 })
        val node = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Starting))
        val spark = MutableStateFlow(10uL)
        running = Running {
            createInjected(contactLists, node = node, spark = spark, paysAlone = false, covers = { it <= spark.value })
        }
        App.currentActivity = CurrentActivity().also { it.onActivityStarted(mock()) }
        startPaying()
        nowMs += MINUTE
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sut.follow() }
        val request = receive(1)
        sut.afterReceive()
        node.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running)
        spark.value = 20uL
        assertEquals(emptyList(), paid)
        assertAwaited(request)

        spark.value = 5_000uL
        assertEquals(listOf(request), paid.map { it.first })

        spark.value = 6_000uL
        assertEquals(listOf(request), paid.map { it.first })
    }

    @Test
    fun `a node that starts and each growth of what spark can pay start one pass each`() = runTest {
        val node = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Starting))
        val spark = MutableStateFlow(10uL)
        val passes = countPasses(lightning(node, spark, paysAlone = false))
        assertEquals(0, passes.value)

        // Spark can pay from then on too.
        node.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running)
        assertEquals(1, passes.value)
        spark.value = 20uL
        assertEquals(2, passes.value)
        spark.value = 5uL
        assertEquals(2, passes.value, "Less starts nothing")
        spark.value = 6uL
        assertEquals(3, passes.value)
    }

    @Test
    fun `a node that starts starts one pass also when spark is heard of first`() = runTest {
        for (paysAlone in listOf(true, false)) {
            val node = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Starting))
            val sparkChanges = MutableSharedFlow<Unit>()
            var isRunning = false
            val passes = countPasses(
                lightning(node, MutableStateFlow(10uL), paysAlone, sparkChanges, isNodeRunning = { isRunning }),
            )
            val before = passes.value

            isRunning = true
            sparkChanges.emit(Unit)
            node.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running)

            assertEquals(before + 1, passes.value, "Spark pays alone: '$paysAlone'")
        }
    }

    @Test
    fun `a node whose channel gets usable starts a pass, also when an earlier state is still looked at`() = runTest {
        val node = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Starting))
        val isLookedAt = MutableStateFlow(false)
        val passes = countPasses(lightning(node, spark = MutableStateFlow(0uL))) { isLookedAt.first { it } }
        val runs = LightningState(nodeLifecycleState = NodeLifecycleState.Running)
        node.value = runs
        assertEquals(1, passes.value)

        for (isUsable in listOf(false, true)) {
            node.value = runs.copy(channels = persistentListOf(channel(isUsable)))
        }
        isLookedAt.value = true

        assertEquals(2, passes.value)
    }

    @Test
    fun `each channel more that gets usable starts one pass, also one that is new`() = runTest {
        val runs = LightningState(nodeLifecycleState = NodeLifecycleState.Running)
        val node = MutableStateFlow(runs)
        val passes = countPasses(lightning(node, spark = MutableStateFlow(0uL)))
        assertEquals(1, passes.value)

        node.value = runs.copy(channels = persistentListOf(channel(isUsable = true)))
        assertEquals(2, passes.value)
        node.value = runs.copy(channels = persistentListOf(channel(isUsable = true), channel(isUsable = false)))
        assertEquals(2, passes.value)
        node.value = runs.copy(channels = persistentListOf(channel(isUsable = true), channel(isUsable = true)))
        assertEquals(3, passes.value)
        node.value = runs
        assertEquals(3, passes.value, "Fewer start nothing")
    }

    private fun channel(isUsable: Boolean) = mock<ChannelDetails> { on { this.isUsable } doReturn isUsable }

    /** Counts the passes that what [lightning] can pay starts, each taken [onPass]. */
    private fun TestScope.countPasses(lightning: LightningRepo, onPass: suspend () -> Unit = {}): StateFlow<Int> {
        val passes = MutableStateFlow(0)
        val wallet = PaykitAutomaticPayments.LightningPayingWallet(Lazy { lightning })
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            wallet.becameReady.collect {
                passes.value++
                onPass()
            }
        }
        return passes
    }

    @Test
    fun `a covered request canceled while it waits for spark is never paid, and one beside it is paid once`() =
        runTest {
            val contactLists = mock<PaykitContactLists> { onBlocking { contacts(any()) } doReturn listOf(PAYEE) }
            whenever(nativeWallet.identity()).thenReturn(ByteArray(32) { 3 })
            val node = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Starting))
            val sparkAlone = MutableStateFlow(0uL)
            running = Running { createInjected(contactLists, node = node, spark = sparkAlone) }
            App.currentActivity = CurrentActivity().also { it.onActivityStarted(mock()) }
            startPaying()
            nowMs += MINUTE
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sut.follow() }
            val canceled = List(2) { receive(it) }
            val open = receive(canceled.size)
            fun cancel(index: Int) {
                received[index] = received[index].copy(status = OneTimeRequestStatus.CANCELLED)
            }
            sut.afterReceive()
            (canceled + open).forEach { assertAwaited(it) }

            cancel(0)
            sut.afterReceive()
            assertEquals(PaykitIncomingRequest.Status.CANCELLED, status(canceled.first()))
            assertAwaited(open)

            // That the other one is canceled comes only with the read made before a payment.
            nowMs += MINUTE
            onReceive = { report().also { cancel(1) } }
            sparkAlone.value = 5_000uL
            assertEquals(listOf(open), paid.map { it.first })

            node.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running)
            repeat(2) { sut.afterReceive() }
            assertEquals(listOf(open), paid.map { it.first })
            assertEquals(canceled.map { PaykitIncomingRequest.Status.CANCELLED }, canceled.map { status(it) })
        }

    @Test
    fun `a payment under an allowance goes before the lists and old payments that wait for the wallet too`() = runTest {
        val turn = Mutex()
        val calls = queueCalls(turn)
        launchNow { sut.follow() }
        startPaying()
        requests.readLists(nativeWallet)
        nowMs += MINUTE
        // Another call has the wallet.
        turn.lock()
        calls.clear()
        val request = receive(1, isTold = false)

        arriveInPart(report(message()))
        val waiting = askForTheRest(calls)
        launchNow {
            showArrived()
            requests.readLists(nativeWallet)
            sut.onReceived(isAtEnd = true, mayStart = true)
        }
        assertEquals(emptyList(), calls)
        turn.unlock()
        waiting.joinAll()

        assertPaidBeforeTheRest(request, calls)
    }

    @Test
    fun `a request in an early part of the feed is paid before what waits, once its last part is read`() = runTest {
        val calls = queueCalls(Mutex())
        launchNow { sut.follow() }
        startPaying()
        requests.readLists(nativeWallet)
        nowMs += MINUTE
        calls.clear()
        val request = receive(1, isTold = false)

        arriveInPart(report(message(), more = true))
        val waiting = askForTheRest(calls)
        repeat(2) { arriveInPart(report(more = true)) }
        arrive(report())
        assertEquals(emptySet(), REST.intersect(calls.toSet()))
        sut.onReceived(isAtEnd = true, mayStart = true)
        waiting.joinAll()

        assertPaidBeforeTheRest(request, calls)
    }

    @Test
    fun `a pass between two parts of the feed that can't pay yet leaves the rest waiting for the next one`() = runTest {
        startPaying()
        val request = receive(1)
        arriveInPart(report(message(), more = true))
        pay = { refused(WalletException.RetryLater(failure("read_again"))) }
        sut.pay()
        assertFalse(requests.isAutomaticPaymentFirst)

        arrive(report())
        assertTrue(requests.isAutomaticPaymentFirst)
        pay = { paidResult(it) }
        sut.onReceived(isAtEnd = true, mayStart = true)
        sut.pay()
        assertEquals(PaykitIncomingRequest.Status.PAID, status(request))

        arrive(report())
        assertFalse(requests.isAutomaticPaymentFirst, "That feed is over")
    }

    @Test
    fun `what can wait does so until a payment under an allowance begins`() = runTest {
        startPaying()
        val waits = mutableListOf<Boolean>()
        pay = {
            waits += requests.isAutomaticPaymentFirst
            plans.began(attemptId)
            waits += requests.isAutomaticPaymentFirst
            paidResult(it)
        }
        val request = receive(1)
        arrive()
        assertTrue(requests.isAutomaticPaymentFirst)

        sut.onReceived(isAtEnd = true, mayStart = true)
        sut.pay()

        assertEquals(listOf(true, false), waits)
        assertEquals(listOf(request), paid.map { it.first })
        assertFalse(requests.isAutomaticPaymentFirst)
    }

    @Test
    fun `nothing comes between the payments of a pass, and the rest goes on as the last one begins`() = runTest {
        startPaying()
        val waits = mutableListOf<Boolean>()
        pay = {
            plans.began(attemptId)
            waits += requests.isAutomaticPaymentFirst
            paidResult(it).also { attemptId = "attempt${waits.size}" }
        }
        val covered = listOf(receive(1), receive(2))
        receive(3, sats = PER_PAYMENT + 1uL)
        arrive()

        sut.onReceived(isAtEnd = true, mayStart = true)
        sut.pay()

        assertEquals(covered, paid.map { it.first })
        assertEquals(listOf(true, false), waits)
        assertFalse(requests.isAutomaticPaymentFirst)
    }

    @Test
    fun `the rest doesn't wait for a request of the pass that the user has open`() = runTest {
        startPaying()
        val waits = mutableListOf<Boolean>()
        pay = {
            plans.began(attemptId)
            waits += requests.isAutomaticPaymentFirst
            paidResult(it)
        }
        val covered = listOf(receive(1), receive(2))
        sut.setOpenRequest(covered[1])
        arrive()

        sut.onReceived(isAtEnd = true, mayStart = true)
        sut.pay()

        assertEquals(covered.take(1), paid.map { it.first })
        assertEquals(listOf(false), waits)
    }

    @Test
    fun `the rest also waits for a payment of the pass that could be made only as the one before it began`() = runTest {
        startPaying()
        val waits = mutableListOf<Boolean>()
        pay = {
            payingWallet.funds = 500uL
            plans.began(attemptId)
            waits += requests.isAutomaticPaymentFirst
            paidResult(it).also { attemptId = "attempt${waits.size}" }
        }
        val covered = listOf(receive(1, sats = 100uL), receive(2, sats = 500uL))
        payingWallet.funds = 100uL
        arrive()

        sut.onReceived(isAtEnd = true, mayStart = true)
        sut.pay()

        assertEquals(covered, paid.map { it.first })
        assertEquals(listOf(true, false), waits)
    }

    @Test
    fun `what can wait goes on once nothing is paid under an allowance after all`() = runTest {
        startPaying()
        pay = { refused(WalletException.NotSent(failure("no_destination"))) }
        val reasons = mapOf<String, () -> Unit>(
            "refused" to {},
            "canceled" to {
                received[received.lastIndex] = received.last().copy(status = OneTimeRequestStatus.CANCELLED)
                requests.notifyChanged()
            },
            "can't pay" to { payingWallet.isReady = false },
            "app left" to { isAppOnScreen.value = false },
        )
        reasons.entries.forEachIndexed { index, (reason, happens) ->
            nowMs += MINUTE
            receive(index + 1)
            arrive()
            happens()
            sut.onReceived(isAtEnd = true, mayStart = true)
            assertTrue(requests.isAutomaticPaymentFirst, reason)

            sut.pay()
            assertFalse(requests.isAutomaticPaymentFirst, reason)
            payingWallet.isReady = true
        }
        assertEquals(1, paid.size)
    }

    @Test
    fun `what can wait does so for ten seconds at most, and the payment is made once all the same`() = runTest {
        requestsDispatcher = UnconfinedTestDispatcher(testScheduler)
        startPaying()
        val isPrepared = CompletableDeferred<Unit>()
        pay = {
            isPrepared.await()
            paidResult(it)
        }
        val request = receive(1)
        arrive()
        advanceTimeBy(4.seconds)
        val pass = launchNow {
            sut.onReceived(isAtEnd = true, mayStart = true)
            sut.pay()
        }

        advanceTimeBy(6.seconds - 1.milliseconds)
        assertTrue(requests.isAutomaticPaymentFirst)
        advanceTimeBy(1.milliseconds)
        runCurrent()
        assertFalse(requests.isAutomaticPaymentFirst)

        isPrepared.complete(Unit)
        pass.join()
        assertEquals(listOf(request), paid.map { it.first })
        assertEquals(PaykitIncomingRequest.Status.PAID, status(request))
    }

    @Test
    fun `a long feed in parts keeps what can wait waiting only once before each pass`() = runTest {
        requestsDispatcher = UnconfinedTestDispatcher(testScheduler)
        startPaying()
        pay = { refused(WalletException.NotSent(failure("no_destination"))) }
        for (seed in 1..2) {
            nowMs += MINUTE
            val request = receive(seed)
            arriveInPart(report(message(), more = true))
            assertTrue(requests.isAutomaticPaymentFirst, "$seed")
            advanceTimeBy(11.seconds)
            assertFalse(requests.isAutomaticPaymentFirst, "$seed")

            arriveInPart(report(message(), more = true))
            arrive()
            assertFalse(requests.isAutomaticPaymentFirst, "$seed")
            sut.onReceived(isAtEnd = true, mayStart = true)
            sut.pay()
            assertEquals(request, paid.last().first)
        }
        assertEquals(2, paid.size)
    }

    @Test
    fun `a request no allowance pays shows while a long feed goes on, and one that is paid keeps the rest waiting`() =
        runTest {
            startPaying()
            suspend fun arriveAndShow(isShown: Boolean) {
                arriveInPart(report(message(), more = true))
                assertTrue(requests.isAutomaticPaymentFirst)
                requests.showRead(nativeWallet, hasEvents = true)
                sut.onListed(follows = true)
                assertEquals(!isShown, requests.isAutomaticPaymentFirst)
            }
            receive(1, sats = PER_PAYMENT + 1uL)
            arriveAndShow(isShown = true)
            arriveInPart(report(more = true))
            assertFalse(requests.isAutomaticPaymentFirst)

            receive(2)
            arriveAndShow(isShown = false)
            arrive(report())
            assertTrue(requests.isAutomaticPaymentFirst)
        }

    @Test
    fun `the rest doesn't wait for a pass while it finds nothing to pay`() = runTest {
        startPaying()
        val reasons = mapOf<String, () -> Unit>(
            "a request above the limit" to { receive(1, sats = PER_PAYMENT + 1uL) },
            "a request the node can't pay yet" to {
                receive(2)
                payingWallet.isReady = false
            },
            "an allowance that can't pay yet" to {
                payingWallet.isReady = true
                entries.value = listOf(allowance().copy(isReadyToPay = false))
            },
            "nothing asked for" to { received.clear() },
        )
        for ((reason, happens) in reasons) {
            happens()
            arrive()
            sut.onReceived(isAtEnd = true, mayStart = true)
            assertFalse(requests.isAutomaticPaymentFirst, reason)
            val review = CompletableDeferred<Unit>()
            whenever(nativeWallet.keptPeer(PAYEE_BYTES)).doSuspendableAnswer {
                review.await()
                keptPeer
            }

            val pass = startPass()
            assertTrue(pass.isActive, reason)
            assertFalse(requests.isAutomaticPaymentFirst, reason)
            review.complete(Unit)
            pass.join()
            assertFalse(requests.isAutomaticPaymentFirst, reason)
        }
        assertEquals(emptyList(), paid)
    }

    @Test
    fun `the rest waits again for no pass that the user's own payment went before`() = runTest {
        startPaying()
        receive(1)
        val waits = mutableListOf<Boolean>()
        pay = {
            waits += requests.isAutomaticPaymentFirst
            paidResult(it)
        }
        val review = CompletableDeferred<Unit>()
        whenever(nativeWallet.keptPeer(PAYEE_BYTES)).doSuspendableAnswer {
            review.await()
            keptPeer
        }

        val pass = startPass()
        assertFalse(requests.isAutomaticPaymentFirst)
        requests.endAutomaticPayment()
        review.complete(Unit)
        pass.join()

        assertEquals(1, paid.size)
        assertEquals(listOf(false), waits)
    }

    @Test
    fun `nothing waits for a payment under an allowance any more once its wallet closes`() = runTest {
        startPaying()
        val following = launchNow { sut.follow() }
        receive(1)
        arrive()
        assertTrue(requests.isAutomaticPaymentFirst)

        following.cancelAndJoin()

        assertFalse(requests.isAutomaticPaymentFirst)
        assertEquals(emptyList(), paid)
    }

    @Test
    fun `nothing waits for a request before the node can pay it, which then goes first`() = runTest {
        startPaying()
        launchNow { sut.follow() }
        payingWallet.isReady = false
        val waits = mutableListOf<Boolean>()
        pay = {
            waits += requests.isAutomaticPaymentFirst
            paidResult(it)
        }
        val request = receive(1)
        arrive()
        assertFalse(requests.isAutomaticPaymentFirst)
        sut.onReceived(isAtEnd = true, mayStart = true)
        assertFalse(requests.isAutomaticPaymentFirst)
        assertAwaited(request)

        payingWallet.isReady = true
        payingWallet.becameReady.emit(Unit)

        assertEquals(listOf(request), paid.map { it.first })
        assertEquals(listOf(true), waits)
        assertFalse(requests.isAutomaticPaymentFirst)
    }

    @Test
    fun `the lists wait for nothing that no allowance pays after the read`() = runTest {
        startPaying()
        val reads = mapOf<String, () -> WalletReceiveReport>(
            "a message that asks for nothing" to { report(message()) },
            "a request above the limit" to { report(message()).also { receive(1, sats = PER_PAYMENT + 1uL) } },
            "a feed that stopped" to { report(message(), stopped = true).also { receive(2) } },
        )
        for ((case, read) in reads) {
            val report = read()
            sut.onArrived(report)
            assertTrue(requests.isAutomaticPaymentFirst, case)
            sut.onListed(follows = !report.stopped)
            assertFalse(requests.isAutomaticPaymentFirst, case)
        }

        sut.onArrived(report(message(OTHER_PAYEE_BYTES)))
        assertFalse(requests.isAutomaticPaymentFirst, "Somebody without an allowance")
        assertEquals(emptyList(), paid)
    }

    @Test
    fun `a request canceled while the rest waits for its payment is never paid, and the rest goes on`() = runTest {
        startPaying()
        val request = receive(1)
        arrive()
        assertTrue(requests.isAutomaticPaymentFirst)

        received[0] = received[0].copy(status = OneTimeRequestStatus.CANCELLED)
        arrive()
        assertFalse(requests.isAutomaticPaymentFirst)
        sut.onReceived(isAtEnd = true, mayStart = true)
        sut.pay()

        assertEquals(emptyList(), paid)
        assertEquals(PaykitIncomingRequest.Status.CANCELLED, status(request))
    }

    @Test
    fun `a payment by hand waits for no allowance, whose own payment follows it`() = runTest {
        startPaying()
        val byHand = receive(1, payee = OTHER_PAYEE_BYTES)
        val covered = receive(2)
        arrive()
        assertTrue(requests.isAutomaticPaymentFirst)
        val answer = CompletableDeferred<Unit>()
        whenever(nativeWallet.payRequest(any(), any())).doSuspendableAnswer {
            answer.await()
            refused(WalletException.Permanent(failure("already_paid")))
        }

        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING)
        val paying = launchNow { requests.pay(received.first().id, plan, destination) { true } }
        assertEquals(setOf(byHand), requests.paying.value)
        verify(nativeWallet).payRequest(any(), any())
        val pass = startPass()
        assertEquals(emptyList(), paid)
        answer.complete(Unit)
        joinAll(paying, pass)

        assertEquals(listOf(covered), paid.map { it.first })
    }

    /**
     * The feed is read, for four seconds, as each of the next [checks] right before a payment asks the wallet, and
     * [ends] as each of these reads does.
     */
    private suspend fun TestScope.readAtChecks(checks: Int, ends: () -> Unit = {}) {
        requestsDispatcher = UnconfinedTestDispatcher(testScheduler)
        ioDispatcher = requestsDispatcher
        var left = checks
        var isReading = false
        whenever(nativeWallet.keptPeer(PAYEE_BYTES)).doSuspendableAnswer {
            if (requests.paying.value.isNotEmpty() && left > 0 && !isReading) {
                left--
                isReading = true
                onReceive = {
                    onReceive = { report() }
                    delay(4.seconds)
                    nowMs += 4.seconds.inWholeMilliseconds
                    ends()
                    isReading = false
                    report()
                }
                launchNow { requests.receive(nativeWallet) }
            }
            keptPeer
        }
    }

    /** The feed is read, start to end, whenever a payment of [request] asks the wallet, until that is put off. */
    private suspend fun TestScope.readWithinChecks(request: () -> String?) {
        requestsDispatcher = UnconfinedTestDispatcher(testScheduler)
        ioDispatcher = requestsDispatcher
        var isReading = false
        fun Set<String>.hasIt() = request()?.let { it in this } == true
        val tries = launchNow {
            requests.paying.first { it.hasIt() }
            requests.paying.first { !it.hasIt() }
        }
        whenever(nativeWallet.keptPeer(PAYEE_BYTES)).doSuspendableAnswer {
            if (tries.isActive && requests.paying.value.hasIt() && !isReading) {
                isReading = true
                requests.receive(nativeWallet)
                isReading = false
            }
            keptPeer
        }
    }

    @Test
    fun `a request whose last check meets a read of the feed is paid right after that, before the next one`() =
        runTest {
            readAtChecks(1)
            startPaying()
            val covered = listOf(receive(1), receive(2))

            val pass = startPass()
            advanceTimeBy(1.seconds)
            assertTrue(requests.isAutomaticPaymentFirst, "What can wait goes after it")
            pass.join()

            assertEquals(covered, paid.map { it.first })
            assertEquals(4.seconds.inWholeMilliseconds, currentTime)
        }

    @Test
    fun `an allowance pays while a push call gets no answer, unless Paykit owes its first read`() = runTest {
        startPaying()
        whenever(nativeWallet.restoreState()).thenReturn(WalletRestoreState(true, cursor = null, alarm = null))
        val first = launchNow { requests.callingPush(nativeWallet) { awaitCancellation() } }
        val covered = mutableListOf(receive(1))

        val pass = startPass()
        advanceTimeBy(1.seconds)
        assertEquals(emptyList(), paid.map { it.first }, "Paykit can read the feed by itself in that call")
        first.cancel()
        pass.join()
        assertEquals(covered, paid.map { it.first })

        whenever(nativeWallet.restoreState()).thenReturn(WalletRestoreState(false, cursor = null, alarm = null))
        val second = launchNow { requests.callingPush(nativeWallet) { awaitCancellation() } }
        covered += receive(2)
        sut.pay()

        assertEquals(covered, paid.map { it.first })
        assertTrue(second.isActive)
        second.cancel()
    }

    @Test
    fun `a request canceled by the read its payment waits for is never paid`() = runTest {
        readAtChecks(1) { received[0] = received[0].copy(status = OneTimeRequestStatus.CANCELLED) }
        startPaying()
        val canceled = receive(1)
        val other = receive(2)

        sut.pay()

        assertEquals(listOf(other), paid.map { it.first })
        assertEquals(PaykitIncomingRequest.Status.CANCELLED, status(canceled))
    }

    @Test
    fun `a request whose payment waits for a read goes by what a payment by hand meanwhile left`() = runTest {
        val changes = listOf<Pair<() -> Unit, () -> Unit>>(
            { payingWallet.funds = 10uL } to { payingWallet.funds = 1_000_000uL },
            // What it left is read only after its end.
            {
                payingWallet.isReading = true
                payingWallet.onRead = { payingWallet.funds = 10uL }
            } to { payingWallet.funds = 1_000_000uL },
            { isReconciled = false } to { isReconciled = true },
        )
        changes.forEachIndexed { index, (change, undo) ->
            readAtChecks(1)
            startPaying()
            val following = launchNow { sut.follow() }
            val request = receive(index + 1)
            sut.onReceived(isAtEnd = true, mayStart = true)
            advanceTimeBy(1.seconds)
            payOtherByHand { change() }.join()
            assertTrue(requests.isPayingAutomatically(request), "$index")
            advanceTimeBy(4.seconds)
            assertFalse(requests.isPayingAutomatically(request), "$index")
            assertEquals(emptyList(), paid, "$index")

            undo()
            read()
            runCurrent()

            assertEquals(listOf(request), paid.map { it.first }, "$index")
            following.cancel()
            paid.clear()
            received.clear()
        }
    }

    @Test
    fun `previews and payments by hand don't wait for the balance that an automatic payment waits for`() = runTest {
        // Another payment ends before this one has its turn, or as it is asked for the last time, once it is staged.
        var endsWhileStaged: Boolean? = null
        val isOnScreen = flow {
            if ((plans.current != null) == endsWhileStaged) {
                endsWhileStaged = null
                payingWallet.isReading = true
            }
            emit(true)
        }
        running = Running { createSut(isAppOnScreen = isOnScreen) }
        startPaying()
        listOf(false, true).forEachIndexed { index, isStaged ->
            val balance = CompletableDeferred<Unit>()
            payingWallet.onRead = { balance.await() }
            val request = receive(index + 1)
            endsWhileStaged = isStaged

            val pass = startPass()
            val isWaiting = payingWallet.isReading && pass.isActive
            val preview = launchNow { plans.previewing(PaykitPreview()) {} }
            val byHand = payOtherByHand {}
            val arePast = listOf(preview, byHand).map { it.isCompleted }
            // A sign-out waits for a payment without an answer.
            val holdsSignOut = requests.hasUnansweredPayment
            val atFirst = runCatching { assertPaidByAllowance(request) }
            nowMs += MINUTE
            val afterMinute = runCatching { assertAwaited(request) }
            val paidBefore = paid.toList()
            balance.complete(Unit)
            pass.join()

            assertTrue(isWaiting, "$isStaged")
            assertEquals(listOf(true, true), arePast, "$isStaged")
            assertFalse(holdsSignOut, "$isStaged")
            atFirst.getOrThrow()
            afterMinute.getOrThrow()
            assertEquals(emptyList(), paidBefore, "$isStaged")
            assertEquals(listOf(request), paid.map { it.first }, "$isStaged")
            paid.clear()
        }
    }

    @Test
    fun `a request whose checks all meet a read is paid once the last one ends, and the others go on`() = runTest {
        readAtChecks(3)
        startPaying()
        val following = launchNow { sut.follow() }
        val request = receive(1)
        val other = receive(2)
        sut.onReceived(isAtEnd = true, mayStart = true)
        assertPaidByAllowance(request)

        advanceTimeBy(13.seconds)
        runCurrent()

        assertEquals(listOf(other, request), paid.map { it.first })
        following.cancel()
    }

    @Test
    fun `a request whose checks all had a read within them is taken up again at once`() = runTest {
        var request: String? = null
        readWithinChecks { request }
        startPaying()
        val following = launchNow { sut.follow() }
        advanceTimeBy(1.seconds)

        request = receive(1)
        val other = receive(2)
        sut.onReceived(isAtEnd = true, mayStart = true)
        advanceTimeBy(1.seconds)
        runCurrent()

        assertEquals(listOf(other, request), paid.map { it.first })
        following.cancel()
    }

    @Test
    fun `a payment stops waiting for a read once the app leaves, the wallet closes or the user pays by hand`() =
        runTest {
            var following: Job? = null
            val reasons = mapOf<String, TestScope.() -> Unit>(
                "app left" to { isAppOnScreen.value = false },
                "closed" to { following?.cancel() },
                "by hand" to { payByHand() },
            )
            whenever(nativeWallet.payRequest(any(), any())).doSuspendableAnswer {
                refused(WalletException.NotSent(failure("no_destination")))
            }
            reasons.entries.forEachIndexed { index, (reason, happens) ->
                readAtChecks(1)
                startPaying()
                following = launchNow { sut.follow() }
                val request = receive(index + 1)
                sut.onReceived(isAtEnd = true, mayStart = true)
                advanceTimeBy(1.seconds)
                assertTrue(requests.isPayingAutomatically(request), reason)

                happens()
                runCurrent()

                assertFalse(requests.isPayingAutomatically(request), reason)
                verify(nativeWallet, times(if (reason == "by hand") 1 else 0)).payRequest(any(), any())
                assertEquals(emptyList(), paid, reason)
                following.cancel()
                isAppOnScreen.value = true
                advanceTimeBy(4.seconds)
                received.clear()
            }
        }

    /** As Paykit answers while it can't tell how an earlier payment under the Allowance ended. */
    private val heldByEarlier get() = refused(WalletException.NeedsUser(failure("allowance_execution_held")))

    /** The Allowance while [sats] of its payments have no end that Paykit knows. */
    private fun unfinished(sats: ULong) = listOf(allowance().copy(unfinishedSats = sats))

    @Test
    fun `an earlier payment that was cut off is looked up before the next one, which is made once`() = runTest {
        startPaying()
        val answers = listOf(heldByEarlier, refused(WalletException.RetryLater(failure("allowance_limit"))))
        answers.forEachIndexed { index, answer ->
            attemptId = "attempt$index"
            entries.value = unfinished(700uL)
            pay = { if (entries.value == unfinished(700uL)) answer else paidResult(it) }
            val request = receive(index + 1)
            onLookUp = {
                assertEquals(index, paid.size, "It pays nothing by itself")
                entries.value = unfinished(0uL)
                true
            }

            sut.afterReceive()

            assertEquals(index + 1, lookUps)
            assertEquals(index + 1, paid.size)
            assertEquals(PaykitIncomingRequest.Status.PAID, status(request))
        }
    }

    @Test
    fun `an earlier payment is looked up again once the read before the next one brought the rest`() = runTest {
        val overLimit = refused(WalletException.RetryLater(failure("allowance_limit")))
        for (isDecidedThen in listOf(true, false)) {
            running = Running()
            startPaying()
            // The read that started the Allowance is too old to pay by.
            nowMs += MINUTE
            lookUps = 0
            paid.clear()
            received.clear()
            attemptId = "attempt$isDecidedThen"
            entries.value = unfinished(700uL)
            uncertain = setOf("earlier")
            onLookUp = {
                if (lookUps == 2 && isDecidedThen) entries.value = unfinished(0uL)
                true
            }
            pay = { if (entries.value == unfinished(700uL)) overLimit else paidResult(it) }
            val request = receive(if (isDecidedThen) 1 else 2)

            repeat(2) { sut.afterReceive() }

            assertEquals(2 to 2, lookUps to paid.size, "Decided then: $isDecidedThen")
            if (isDecidedThen) {
                assertEquals(PaykitIncomingRequest.Status.PAID, status(request))
            } else {
                assertLeftToUser(request)
            }
        }
    }

    @Test
    fun `an earlier payment isn't looked up again by the read that was there before`() = runTest {
        startPaying()
        entries.value = unfinished(700uL)
        uncertain = setOf("earlier")
        pay = { refused(WalletException.RetryLater(failure("allowance_limit"))) }
        val request = receive(1)
        requests.receive(nativeWallet)

        sut.afterReceive()

        assertEquals(1 to 1, lookUps to paid.size)
        assertLeftToUser(request)
    }

    @Test
    fun `a payment by hand goes before the second look at an earlier payment`() = runTest {
        startPaying()
        nowMs += MINUTE
        entries.value = unfinished(700uL)
        uncertain = setOf("earlier")
        val answer = CompletableDeferred<Unit>()
        // Made here, as no mock can be set up while the payment by hand asks another.
        val overLimit = refused(WalletException.RetryLater(failure("allowance_limit")))
        pay = {
            if (paid.size == 1) {
                payOtherByHand { answer.await() }
                // It begins only once this gives way.
                yield()
            }
            overLimit
        }
        receive(1)

        val pass = startPass()
        assertEquals(1 to 1, lookUps to paid.size)
        assertTrue(pass.isActive)

        answer.complete(Unit)
        pass.join()
        assertEquals(2 to 2, lookUps to paid.size)
    }

    @Test
    fun `an earlier payment paykit could tell of is looked up once, and a limit after that is the user's`() = runTest {
        startPaying()
        // As above: the payment takes a read of its own, newer than the look-up's.
        nowMs += MINUTE
        entries.value = unfinished(700uL)
        pay = { refused(WalletException.RetryLater(failure("allowance_limit"))) }
        val request = receive(1)

        repeat(2) { sut.afterReceive() }

        assertEquals(1 to 1, lookUps to paid.size)
        assertLeftToUser(request)
    }

    @Test
    fun `what stays unfinished is looked up once, not before each payment`() = runTest {
        startPaying()
        payingWallet.nodeRuns = false
        fun payNext(seed: Int) {
            attemptId = "attempt$seed"
            receive(seed)
        }
        payNext(1)
        sut.afterReceive()
        assertEquals(0, lookUps, "Nothing is unfinished")

        entries.value = unfinished(700uL)
        sut.afterReceive()
        assertEquals(0, lookUps, "Nothing is there to pay")

        for (seed in 2..4) {
            payNext(seed)
            sut.afterReceive()
        }
        assertEquals(1, lookUps)

        payingWallet.nodeRuns = true
        for (seed in 5..6) {
            payNext(seed)
            sut.afterReceive()
        }
        assertEquals(2, lookUps, "The node can tell of more")

        entries.value = unfinished(900uL)
        for (seed in 7..8) {
            payNext(seed)
            sut.afterReceive()
        }
        assertEquals(3, lookUps, "Another one is unfinished")
        assertEquals(8, paid.size)
    }

    @Test
    fun `another payment that holds the same amount is looked up as well`() = runTest {
        startPaying()
        entries.value = unfinished(700uL)
        for ((index, attempt) in listOf("first", "second").withIndex()) {
            attemptId = attempt
            val earlier = RequestId(PAYEE_BYTES, ByteArray(32) { (index + 7).toByte() })
            attempt(earlier, PaykitMethodAttempt.State.SUBMITTING)
            receive(index + 1)
            attemptId = "paid$index"
            repeat(2) { sut.afterReceive() }
            assertEquals(index + 1, lookUps, attempt)
        }
        assertEquals(2, paid.size)
    }

    @Test
    fun `a look the node stopped during is made again once it runs`() = runTest {
        startPaying()
        entries.value = unfinished(700uL)
        onLookUp = {
            payingWallet.nodeRuns = false
            true
        }
        receive(1)
        sut.afterReceive()
        assertEquals(1, lookUps)

        onLookUp = { true }
        payingWallet.nodeRuns = true
        for (seed in 2..3) {
            attemptId = "attempt$seed"
            receive(seed)
            sut.afterReceive()
        }
        assertEquals(2, lookUps)
    }

    @Test
    fun `the next identity waits for no message the last one's feed brought`() = runTest {
        startPaying()
        receive(1)
        arriveInPart(report(message(), more = true))
        assertTrue(requests.isAutomaticPaymentFirst)
        requests.endAutomaticPayment()

        sut.reset()

        sut.onArrived(report(message(OTHER_PAYEE_BYTES)))
        assertFalse(requests.isAutomaticPaymentFirst)
    }

    @Test
    fun `a payment held also after the look at earlier ones is made twice at most, then its request is the user's`() =
        runTest {
            startPaying()
            entries.value = unfinished(700uL)
            pay = { heldByEarlier }
            // It says whether Paykit could be asked.
            for ((index, isAnswered) in listOf(true, false).withIndex()) {
                running = Running()
                startPaying()
                onLookUp = { isAnswered }
                lookUps = 0
                paid.clear()
                val request = receive(index + 1)
                sut.afterReceive()
                assertEquals(1 to 1, lookUps to paid.size)
                assertPaidByAllowance(request)

                sut.afterReceive()
                assertEquals(2 to 2, lookUps to paid.size)
                assertLeftToUser(request)

                sut.afterReceive()
                assertEquals(2 to 2, lookUps to paid.size)
                received.clear()
            }
        }

    @Test
    fun `a request canceled during the look at earlier payments isn't paid`() = runTest {
        startPaying()
        entries.value = unfinished(700uL)
        val request = receive(1)
        onLookUp = {
            received[0] = received[0].copy(status = OneTimeRequestStatus.CANCELLED)
            requests.notifyChanged()
            true
        }

        sut.afterReceive()

        assertEquals(1, lookUps)
        assertEquals(emptyList(), paid)
        assertEquals(PaykitIncomingRequest.Status.CANCELLED, status(request))
    }

    @Test
    fun `a payment held only because the node is off stays the allowance's, and is made once that runs`() = runTest {
        val events = events()
        startPaying()
        payingWallet.nodeRuns = false
        pay = { heldByEarlier }
        val request = receive(1)
        repeat(3) { sut.afterReceive() }
        assertPaidByAllowance(request)
        assertEquals(1, paid.size, "Nothing tells more before the node runs")
        nowMs += MINUTE
        assertAwaited(request)

        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sut.follow() }
        pay = { paidResult(it) }
        payingWallet.nodeRuns = true
        payingWallet.becameReady.emit(Unit)
        repeat(2) { sut.afterReceive() }

        assertEquals(listOf(request, request), paid.map { it.first })
        assertEquals(PaykitIncomingRequest.Status.PAID, status(request))
        assertEquals(emptyList(), events)
        assertEquals(emptySet(), journal.load().manualRequests)
    }

    @Test
    fun `an invoice spark alone can't pay stays the allowance's until the node runs`() = runTest {
        startPaying()
        payingWallet.nodeRuns = false
        pay = { refused(WalletException.NotSent(failure("method_not_submitted"))) }
        val request = receive(1)
        repeat(2) { sut.afterReceive() }
        assertPaidByAllowance(request)
        assertEquals(1, paid.size)

        payingWallet.nodeRuns = true
        sut.afterReceive()

        assertEquals(2, paid.size)
        assertLeftToUser(request)
    }

    @Test
    fun `a payment that wasn't made as the node stopped stays the allowance's, and is made once that runs`() = runTest {
        startPaying()
        val answers = listOf(heldByEarlier, refused(WalletException.NotSent(failure("method_not_submitted"))))
        answers.forEachIndexed { index, answer ->
            attemptId = "attempt$index"
            pay = {
                payingWallet.nodeRuns = false
                answer
            }
            val request = receive(index + 1)
            sut.afterReceive()
            assertPaidByAllowance(request)
            sut.afterReceive()
            assertEquals(1, paid.count { it.first == request }, "Nothing tells more before the node runs")

            pay = { paidResult(it) }
            payingWallet.nodeRuns = true
            sut.afterReceive()

            assertEquals(2, paid.count { it.first == request }, "$index")
            assertEquals(PaykitIncomingRequest.Status.PAID, status(request))
        }
    }

    @Test
    fun `any other refusal is the user's also when the node stops with it`() = runTest {
        startPaying()
        val answers = listOf<(RequestId) -> PaymentResult>(
            { refused(WalletException.RetryLater(failure("allowance_limit"))) },
            { refused(WalletException.NotSent(failure("no_destination"))) },
            ::failedResult,
        )
        answers.forEachIndexed { index, answer ->
            payingWallet.nodeRuns = true
            pay = {
                payingWallet.nodeRuns = false
                answer(it)
            }
            val request = receive(index + 1)
            sut.afterReceive()

            pay = { paidResult(it) }
            payingWallet.nodeRuns = true
            sut.afterReceive()

            assertEquals(1, paid.count { it.first == request }, "$index")
            assertFalse(shown(request).awaitsAutomaticPayment, "$index")
        }
    }

    @Test
    fun `a payment held also with the node is the user's as ever`() = runTest {
        startPaying()
        payingWallet.nodeRuns = false
        pay = { heldByEarlier }
        val request = receive(1)
        repeat(2) { sut.afterReceive() }
        payingWallet.nodeRuns = true
        sut.afterReceive()
        assertPaidByAllowance(request)

        sut.afterReceive()

        assertEquals(3, paid.size)
        assertLeftToUser(request)
    }

    @Test
    fun `another allowance pays while one is held because the node is off`() = runTest {
        startPaying()
        entries.value = entries.value.orEmpty() + allowance().copy(id = "0404", counterparty = OTHER_PAYEE)
        sut.afterReceive()
        payingWallet.nodeRuns = false
        pay = { if (it.payee.contentEquals(PAYEE_BYTES)) heldByEarlier else paidResult(it) }
        val held = receive(1)
        val other = receive(2, payee = OTHER_PAYEE_BYTES)

        repeat(2) { sut.afterReceive() }

        assertEquals(listOf(held, other), paid.map { it.first })
        assertPaidByAllowance(held)
        assertEquals(PaykitIncomingRequest.Status.PAID, status(other))
    }

    @Test
    fun `a pause, a closed wallet and a cancelled pass go their own way also while the node is off`() = runTest {
        startPaying()
        var received = 0
        for (code in listOf("paused", "closed", "cancelled")) {
            val ways = listOf(true, false).map { nodeRuns ->
                payingWallet.nodeRuns = nodeRuns
                val answers = CompletableDeferred<Unit>()
                pay = {
                    answers.await()
                    when (code) {
                        "paused" -> refused(WalletException.Recovery(failure(code)))
                        "closed" -> refused(WalletException.Closed())
                        else -> heldByEarlier
                    }
                }
                val request = receive(++received)
                val pass = launch(UnconfinedTestDispatcher(testScheduler)) { runCatching { sut.afterReceive() } }
                if (code == "cancelled") pass.cancel()
                answers.complete(Unit)
                pass.join()
                val after = status(request)
                pay = { paidResult(it) }
                sut.afterReceive()
                Triple(after, paid.count { it.first == request }, status(request))
            }

            assertEquals(ways.first(), ways.last(), code)
        }
    }

    @Test
    fun `a payment Paykit holds back is made again after the next read, before its request is the user's`() = runTest {
        startPaying()
        // Paykit answers the same where it couldn't read a record and where it no longer pays under the allowance.
        val held = WalletException.NeedsUser(failure("allowance_execution_held"))
        pay = { refused(held) }
        val unread = receive(1)
        sut.afterReceive()
        val waits = mutableListOf<Boolean>()
        payingWallet.onAsked = { waits += requests.isAutomaticPaymentFirst }
        repeat(2) { sut.pay() }
        payingWallet.onAsked = {}
        assertPaidByAllowance(unread)
        assertEquals(1, paid.count { it.first == unread }, "Nothing was read since")
        assertEquals(setOf(false), waits.toSet(), "Nothing waits for it")

        pay = { paidResult(it) }
        sut.afterReceive()
        assertEquals(PaykitIncomingRequest.Status.PAID, status(unread))

        pay = { refused(held) }
        val stopped = receive(2)
        repeat(3) { sut.afterReceive() }
        assertEquals(2, paid.count { it.first == stopped })
        assertLeftToUser(stopped)

        changeAllowances()
        repeat(3) { sut.afterReceive() }
        assertEquals(4, paid.count { it.first == stopped }, "Changed allowances begin anew")
        assertLeftToUser(stopped)
    }

    @Test
    fun `a read that ends while Paykit holds a payment back doesn't make the request the user's`() = runTest {
        startPaying()
        val held = WalletException.NeedsUser(failure("allowance_execution_held"))
        // The call began before this read, so it says nothing of what the read brought.
        pay = {
            sut.onRead()
            refused(held)
        }
        val request = receive(1)
        sut.afterReceive()
        sut.pay()
        assertPaidByAllowance(request)
        assertEquals(1, paid.size)

        pay = { paidResult(it) }
        sut.afterReceive()
        assertEquals(PaykitIncomingRequest.Status.PAID, status(request))
    }

    @Test
    fun `a payment held back is made again also after a read that a payment by hand waited for`() = runTest {
        startPaying()
        val held = WalletException.NeedsUser(failure("allowance_execution_held"))
        pay = { refused(held) }
        val request = receive(1)
        repeat(2) { sut.pay() }
        assertEquals(1, paid.size)

        pay = { paidResult(it) }
        requests.catchUp(nativeWallet)
        sut.pay()
        assertEquals(PaykitIncomingRequest.Status.PAID, status(request))
    }

    @Test
    fun `a payment held once a read had ended is made again after another one, not once that one is looked at`() =
        runTest {
            startPaying()
            val held = WalletException.NeedsUser(failure("allowance_execution_held"))
            pay = { refused(held) }
            val request = receive(1)
            sut.onRead()
            sut.pay()

            sut.onReceived(isAtEnd = true, mayStart = true)
            sut.pay()
            assertPaidByAllowance(request)
            assertEquals(1, paid.size)

            pay = { paidResult(it) }
            sut.afterReceive()
            assertEquals(PaykitIncomingRequest.Status.PAID, status(request))
        }

    @Test
    fun `an attempt that failed for what passes by itself is made again, and any other leaves it to the user`() =
        runTest {
            startPaying()
            val causes = listOf(
                RefusalKind.DispatchUnavailable to true,
                RefusalKind.IdentityUnavailable to true,
                RefusalKind.WaitingForList(deviceClockBehind = false) to true,
                RefusalKind.NotNow(NotNowKind.RecordReadOwed) to true,
                RefusalKind.NotNow(NotNowKind.WaitEnded) to true,
                RefusalKind.WaitingForList(deviceClockBehind = true) to false,
                RefusalKind.NotNow(NotNowKind.EarlierWriteUnresolved) to false,
                RefusalKind.IdentityUnconfirmed to false,
            )

            causes.forEachIndexed { index, (cause, isPassing) ->
                val failed = refusal(RefusalKind.AttemptFailed, attempted = refusal(cause))
                pay = { refused(WalletException.RetryLater(failure("attempt_failed", failed))) }
                val request = receive(index + 1)
                sut.afterReceive()
                pay = { paidResult(it) }
                repeat(2) { sut.afterReceive() }

                assertEquals(if (isPassing) 2 else 1, paid.count { it.first == request }, "$cause")
                if (!isPassing) assertLeftToUser(request)
            }
        }

    @Test
    fun `a request the user pays while it waits for a server isn't paid again`() = runTest {
        startPaying()
        whenever(nativeWallet.payRequest(any(), any())).doSuspendableAnswer { paidResult(it.getArgument(0)) }

        listOf("identity_unavailable", "dispatch_unavailable").forEachIndexed { index, code ->
            pay = { refused(WalletException.RetryLater(failure(code))) }
            val request = receive(index + 1)
            sut.afterReceive()
            nowMs += MINUTE
            assertAwaited(request)

            payByHand().join()
            pay = { paidResult(it) }
            repeat(2) { sut.afterReceive() }

            assertEquals(1, paid.count { it.first == request }, code)
            assertEquals(PaykitIncomingRequest.Status.PAID, status(request), code)
        }
        verify(nativeWallet, times(2)).payRequest(any(), any())
    }

    @Test
    fun `a request refused for a reason that may pass is tried once more when the allowances change`() = runTest {
        startPaying()

        passing.forEachIndexed { index, refusal ->
            pay = { refused(refusal) }
            val request = receive(index + 1)
            repeat(2) { sut.afterReceive() }
            assertEquals(1, paid.count { it.first == request }, "$refusal")
            assertLeftToUser(request)

            changeAllowances()
            repeat(2) { sut.afterReceive() }
            assertEquals(2, paid.count { it.first == request }, "$refusal")
            assertLeftToUser(request)

            changeAllowances()
            pay = { paidResult(it) }
            sut.afterReceive()
            assertEquals(PaykitIncomingRequest.Status.PAID, status(request), "$refusal")
        }
    }

    @Test
    fun `a request refused for a reason that may pass is tried once more when the app restarts`() = runTest {
        startPaying()

        passing.forEachIndexed { index, refusal ->
            pay = { refused(refusal) }
            val request = receive(index + 1)
            sut.afterReceive()

            val restarted = createSut()
            repeat(2) { restarted.afterReceive() }

            assertEquals(2, paid.count { it.first == request }, "$refusal")
            pay = { paidResult(it) }
            createSut().afterReceive()
            assertEquals(PaykitIncomingRequest.Status.PAID, status(request), "$refusal")
        }
    }

    @Test
    fun `a payment that ends in an error leaves its request to the user and the next one is paid`() = runTest {
        startPaying()
        val first = receive(1)
        val second = receive(2)
        whenever(nativeWallet.payUnderAllowance(any(), any(), anyOrNull())).doSuspendableAnswer {
            val id = it.getArgument<RequestId>(0)
            paid += Triple(PaykitIncomingRequest.key(id), it.getArgument(2), plans.current)
            if (PaykitIncomingRequest.key(id) == first) throw WalletException.NotSent(failure("no_destination"))
            paidResult(id)
        }

        repeat(2) { sut.afterReceive() }

        assertEquals(listOf(first, second), paid.map { it.first })
        assertLeftToUser(first)
        assertEquals(PaykitIncomingRequest.Status.PAID, status(second))
    }

    @Test
    fun `a request whose payee's details changed is the user's for good`() = runTest {
        startPaying()
        val changed = refusal(RefusalKind.Destination)
        val refusals = listOf(
            WalletException.NotSent(failure("destination", changed)),
            WalletException.NotSent(failure("attempt_failed", refusal(RefusalKind.AttemptFailed, attempted = changed))),
        )

        refusals.forEachIndexed { index, refusal ->
            pay = { refused(refusal) }
            val request = receive(index + 1)
            sut.afterReceive()
            pay = { paidResult(it) }
            changeAllowances()
            sut.afterReceive()
            createSut().afterReceive()

            assertEquals(1, paid.count { it.first == request }, "$refusal")
            assertLeftToUser(request)
        }
    }

    @Test
    fun `a request the user tried to pay is never paid automatically after`() = runTest {
        startPaying()
        val request = receive(1)
        attempt(received.single().id, PaykitMethodAttempt.State.FAILED, allowance = null)

        repeat(2) { sut.afterReceive() }

        assertEquals(emptyList(), paid)
        assertEquals(PaykitIncomingRequest.Status.PAYABLE, status(request))
    }

    @Test
    fun `a request left to the user for good stays theirs also when that can't be written down`() = runTest {
        startPaying()
        // The state file can't be written while a folder takes the place of its temporary one.
        val blocker = File(folder.root, "allowances.json.tmp")
        pay = {
            blocker.mkdir()
            refused(WalletException.NotSent(failure("destination")))
        }
        val request = receive(1)

        sut.afterReceive()
        blocker.delete()
        pay = { paidResult(it) }
        changeAllowances()
        repeat(2) { sut.afterReceive() }

        assertEquals(1, paid.size)
        assertLeftToUser(request)
    }

    @Test
    fun `requests that came while the allowance was paused stay the user's once it resumes`() = runTest {
        startPaying()
        entries.value = listOf(allowance(isPaused = true))
        val paused = receive(1)
        sut.afterReceive()
        assertEquals(PaykitIncomingRequest.Status.PAYABLE, status(paused))

        entries.value = listOf(allowance())
        sut.afterReceive()
        val later = receive(2)
        sut.afterReceive()

        assertEquals(listOf(later), paid.map { it.first })
    }

    @Test
    fun `requests that came while the allowance couldn't be read are paid once it can, also after a restart`() =
        runTest {
            startPaying()
            entries.value = emptyList()
            isListWhole = false
            val request = receive(1)
            sut.afterReceive()
            assertLeftToUser(request)
            val restarted = createSut()
            restarted.afterReceive()
            assertEquals(emptyList(), paid)

            entries.value = listOf(allowance())
            isListWhole = true
            restarted.afterReceive()

            assertEquals(listOf(request), paid.map { it.first })
        }

    @Test
    fun `a request is paid once its allowance can be read, though after a restart only an ended one was`() = runTest {
        val ended = allowance().copy(id = "0404", lifecycle = AllowanceStatus.ENDED, isReadyToPay = false)
        entries.value = listOf(ended, allowance())
        startPaying()
        entries.value = listOf(ended)
        isListWhole = false
        val restarted = createSut()
        val request = receive(1)
        restarted.afterReceive()
        assertEquals(emptyList(), paid)

        entries.value = listOf(ended, allowance())
        isListWhole = true
        restarted.afterReceive()

        assertEquals(listOf(request), paid.map { it.first })
    }

    @Test
    fun `a request that is the user's stays theirs when it couldn't be read for a while`() = runTest {
        val request = receive(1, createdAtMs = 0L)
        startPaying()
        val unread = received.toList()
        received.clear()
        sut.afterReceive()

        received += unread
        sut.afterReceive()

        assertLeftToUser(request)
        assertEquals(emptyList(), paid)
    }

    @Test
    fun `a request Paykit can't open right now is listed meanwhile, and paid once it opens`() = runTest {
        startPaying()
        payingWallet.isReady = false
        val request = receive(1)
        sut.afterReceive()
        val unread = received.toList()

        received.clear()
        leftOut = 1uL
        payingWallet.isReady = true
        sut.afterReceive()
        assertAwaited(request)
        assertFalse(shown(request).isPayable)
        assertEquals(emptyList(), paid)

        received += unread
        leftOut = 0uL
        sut.afterReceive()

        assertEquals(listOf(request), paid.map { it.first })
    }

    @Test
    fun `nothing is paid by a list that isn't complete, and once by the first one that is`() = runTest {
        startPaying()
        val request = receive(1)
        isListComplete = false
        repeat(2) { sut.afterReceive() }
        assertEquals(emptyList(), paid)

        isListComplete = true
        repeat(2) { sut.afterReceive() }
        assertEquals(listOf(request), paid.map { it.first })
    }

    @Test
    fun `a request from before the allowance that Paykit opens only later stays the user's, also after a restart`() =
        runTest {
            nowMs = 60 * MINUTE
            leftOut = 1uL
            entries.value = listOf(allowance(acceptedAtMs = nowMs))
            startPaying()
            val restarted = createSut()

            nowMs += MINUTE
            val earlier = receive(1, createdAtMs = 10 * MINUTE)
            assertLeftToUser(earlier)
            restarted.afterReceive()
            leftOut = 0uL
            val lastEarlier = receive(2, createdAtMs = 60 * MINUTE - 1)
            restarted.afterReceive()
            restarted.afterReceive()

            listOf(earlier, lastEarlier).forEach { assertLeftToUser(it) }
            assertEquals(emptyList(), paid)
        }

    @Test
    fun `a request Paykit couldn't open when the allowance went on after a pause stays the user's once it can`() =
        runTest {
            nowMs = 60 * MINUTE
            startPaying()
            entries.value = listOf(allowance(isPaused = true))
            sut.afterReceive()

            nowMs = 120 * MINUTE
            leftOut = 1uL
            entries.value = listOf(allowance())
            sut.afterReceive()
            leftOut = 0uL
            val paused = receive(1, createdAtMs = 90 * MINUTE)
            sut.afterReceive()
            val later = receive(2, createdAtMs = 130 * MINUTE)
            sut.afterReceive()

            assertLeftToUser(paused)
            assertEquals(listOf(later), paid.map { it.first })
        }

    @Test
    fun `a request made during a pause that arrives after it stays the user's`() = runTest {
        nowMs = 60 * MINUTE
        startPaying()
        entries.value = listOf(allowance(isPaused = true))
        sut.afterReceive()
        nowMs = 120 * MINUTE
        entries.value = listOf(allowance())
        sut.afterReceive()

        val paused = receive(1, createdAtMs = 120 * MINUTE - 1)
        val later = receive(2, createdAtMs = 120 * MINUTE)
        sut.afterReceive()

        assertLeftToUser(paused)
        assertEquals(listOf(later), paid.map { it.first })
    }

    // Its date alone doesn't tell: the contact's clock can be ahead.
    @Test
    fun `an allowance goes on after a pause only once no message of its contact waits to be judged`() = runTest {
        startPaying()
        entries.value = listOf(allowance(isPaused = true))
        sut.afterReceive()
        entries.value = listOf(allowance())
        unjudged += PAYEE
        repeat(2) { sut.afterReceive() }
        val shown = receive(1)
        sut.afterReceive()
        assertLeftToUser(shown)

        restart()
        sut.afterReceive()
        assertFalse(journal.load().isPaying(allowance()), "Also after a restart")

        unjudged.clear()
        val paused = receive(2, createdAtMs = nowMs + MINUTE)
        sut.afterReceive()
        assertEquals(emptyList(), paid)
        listOf(shown, paused).forEach { assertLeftToUser(it) }

        val later = receive(3)
        sut.afterReceive()
        assertEquals(listOf(later), paid.map { it.first })
    }

    @Test
    fun `a new allowance starts once no message of its contact waits to be judged, and pays only what comes after`() =
        runTest {
            unjudged += PAYEE
            startPaying()
            val request = receive(1)
            sut.afterReceive()
            assertEquals(emptyList(), paid)
            assertLeftToUser(request)

            unjudged.clear()
            sut.afterReceive()
            assertEquals(emptyList(), paid)
            assertLeftToUser(request)

            val later = receive(2)
            sut.afterReceive()
            assertEquals(listOf(later), paid.map { it.first })
        }

    @Test
    fun `a request from before a new allowance that had to wait stays the user's, also with a clock ahead`() = runTest {
        nowMs = 60 * MINUTE
        entries.value = listOf(allowance(acceptedAtMs = nowMs))
        unjudged += PAYEE
        startPaying()
        restart()

        unjudged.clear()
        val earlier = receive(1, createdAtMs = nowMs + 5 * MINUTE)
        sut.afterReceive()
        assertEquals(emptyList(), paid)
        assertLeftToUser(earlier)

        nowMs += MINUTE
        val later = receive(2)
        sut.afterReceive()
        assertEquals(listOf(later), paid.map { it.first })
    }

    @Test
    fun `a new allowance had to wait also when no payment pass looked at it before its contact's message was judged`() =
        runTest {
            requests.onSynced()
            unjudged += PAYEE
            sut.onReceived(isAtEnd = false, mayStart = false)

            unjudged.clear()
            val earlier = receive(1, createdAtMs = nowMs + 5 * MINUTE)
            sut.afterReceive()

            assertEquals(emptyList(), paid)
            assertLeftToUser(earlier)
        }

    // The last read brought the allowance and left the message waiting, and nothing followed it yet.
    @Test
    fun `a new allowance had to wait also when the next read judges its contact's message before anything looked`() =
        runTest {
            whenever(nativeWallet.allowances()).thenReturn(allowanceList())
            allowances = createAllowances { nativeWallet }
            allowances.refresh()
            requests.onSynced()
            whenever(nativeWallet.allowances()).thenReturn(allowanceList(view()))
            unjudged += PAYEE
            onReceive = { report().also { unjudged.clear() } }
            requests.receive(nativeWallet)
            val earlier = receive(1, createdAtMs = nowMs + 5 * MINUTE)
            allowances.refresh()
            sut.afterReceive()
            assertEquals(emptyList(), paid)
            assertLeftToUser(earlier)

            val later = receive(2)
            sut.afterReceive()
            assertEquals(listOf(later), paid.map { it.first })
        }

    // A push wake can have read the feed since, and looks at no allowance.
    @Test
    fun `an allowance the user accepted before the wallet opened pays only what comes after it starts`() = runTest {
        requests.onSynced()
        nowMs = 60 * MINUTE
        entries.value = listOf(allowance(acceptedAtMs = nowMs).copy(isProposedByMe = false))
        nowMs += MINUTE
        val earlier = receive(1)
        requests.receive(nativeWallet)
        sut.afterReceive()
        assertEquals(emptyList(), paid)
        assertLeftToUser(earlier)

        nowMs += MINUTE
        val later = receive(2)
        sut.afterReceive()
        assertEquals(listOf(later), paid.map { it.first })
    }

    @Test
    fun `an allowance the contact accepted while the app was closed pays what came since`() = runTest {
        requests.onSynced()
        nowMs = 60 * MINUTE
        entries.value = listOf(allowance(acceptedAtMs = nowMs))
        nowMs += MINUTE
        val request = receive(1)
        requests.receive(nativeWallet)
        sut.afterReceive()

        assertEquals(listOf(request), paid.map { it.first })
    }

    // Its contact's request waited unseen before the read that judged it.
    @Test
    fun `an allowance the contact accepted starts anew after a look that missed something`() = runTest {
        val looks = listOf(
            { onListed = { throw WalletException.Storage(StorageException.Unavailable()) } },
            { isListWhole = false },
            // As while another phone goes on with the wallet.
            { openWallet = { null } },
        )
        for ((index, miss) in looks.withIndex()) {
            paid.clear()
            received.clear()
            restart()
            nowMs += 60 * MINUTE
            entries.value = listOf(allowance(acceptedAtMs = nowMs).copy(id = "0$index"))
            miss()
            requests.receive(nativeWallet)
            val earlier = receive(seed = 2 * index + 1, createdAtMs = nowMs + 5 * MINUTE)
            onListed = {}
            isListWhole = true
            openWallet = { nativeWallet }

            assertPaysOnlyLater(earlier, later = 2 * index + 2)
        }
    }

    @Test
    fun `a look before a read doesn't count a paid request as open, and none that is being paid is paid again`() =
        runTest {
            startPaying()
            nowMs += MINUTE
            receive(1, status = OneTimeRequestStatus.PAID)
            val unsettled = listOf(OneTimeRequestStatus.BEING_PAID_HERE, OneTimeRequestStatus.MAY_BE_PAID)
                .mapIndexed { index, status -> receive(seed = index + 2, status = status) }

            requests.receive(nativeWallet)

            assertEquals(unsettled.toSet(), journal.read().run { coveredBefore.keys + manualRequests })
            sut.afterReceive()
            assertEquals(emptyList(), paid)
        }

    @Test
    fun `neither the look before a read nor a pass after it reads the payments`() = runTest {
        startPaying()
        receive(1, status = OneTimeRequestStatus.PAID)

        requests.receive(nativeWallet)
        sut.afterReceive()

        verify(nativeWallet, atLeastOnce()).requests()
        verify(nativeWallet, never()).payments()
    }

    @Test
    fun `an incomplete look before a wake keeps the earlier request manual across restarts`() = runTest {
        nowMs = 60 * MINUTE
        openWallet = { null }
        isOpenAside = true
        isListWhole = false
        var earlier: String? = null
        onReceive = {
            onReceive = { report() }
            assertTrue(journal.read().hasMissedLook)
            entries.value = listOf(allowance(acceptedAtMs = nowMs))
            earlier = receive(1, createdAtMs = nowMs + 5 * MINUTE)
            report()
        }
        requests.receiveAside(nativeWallet)
        // So the user is told of it, once every allowance can be read.
        val incoming = received.map { PaykitIncomingRequest.from(it, PAYEE, nowMs) }
        val unsure = PaykitCoveredOnWake(mayCover = setOf(checkNotNull(earlier)))
        assertEquals(unsure, sut.coveredOnWake(nativeWallet, incoming))
        isListWhole = true
        assertEquals(PaykitCoveredOnWake(), sut.coveredOnWake(nativeWallet, incoming))
        openWallet = { nativeWallet }
        isOpenAside = false
        restart()
        assertTrue(journal.read().hasMissedLook)
        sut.onReading(nativeWallet) { false }
        restart()
        assertTrue(journal.read().hasMissedLook)
        sut.onReading(nativeWallet) { true }
        assertFalse(journal.read().hasMissedLook)
        assertPaysOnlyLater(checkNotNull(earlier), later = 2)
    }

    @Test
    fun `a wake leaves a request under an active allowance quiet but can name a manual one`() = runTest {
        startPaying()
        nowMs += MINUTE
        val covered = receive(1)
        receive(2, manualOnly = true)
        val incoming = received.map { PaykitIncomingRequest.from(it, PAYEE, nowMs) }
        assertEquals(PaykitCoveredOnWake(setOf(covered)), sut.coveredOnWake(nativeWallet, incoming))
        keptPeer = KeptPeer.BLOCKED
        assertEquals(PaykitCoveredOnWake(), sut.coveredOnWake(nativeWallet, incoming))
        keptPeer = KeptPeer.KEPT
        isEnabled.value = false
        assertEquals(PaykitCoveredOnWake(), sut.coveredOnWake(nativeWallet, incoming))
        assertTrue(paid.isEmpty())
    }

    @Test
    fun `a wake holds back what an allowance that can't be read may pay, and nothing else`() = runTest {
        startPaying()
        nowMs += MINUTE
        val covered = receive(1)
        val tried = receive(2)
        receive(3, manualOnly = true)
        val incoming = received.map { PaykitIncomingRequest.from(it, PAYEE, nowMs) }
        val other = incoming.first().copy(id = RequestId(ByteArray(32), ByteArray(32)), payee = OTHER_PAYEE)
        suspend fun onWake() = sut.coveredOnWake(nativeWallet, incoming + other, tried = setOf(tried))
        assertEquals(PaykitCoveredOnWake(setOf(covered)), onWake())

        isListWhole = false
        assertEquals(PaykitCoveredOnWake(setOf(covered), mayCover = setOf(other.key)), onWake())
        onListed = { throw PaykitRequestsError.RecordsNotListed() }
        assertEquals(PaykitCoveredOnWake(mayCover = setOf(covered, other.key)), onWake())
        onListed = { throw PaykitRequestsError.WalletPaused() }
        assertFailsWith<PaykitRequestsError.WalletPaused> { onWake() }
        onListed = {}
        whenever(allowances.listed(any(), any())).doSuspendableAnswer { awaitCancellation() }
        val startedAt = currentTime
        val held = withTimeoutOrNull(1.minutes) { onWake() }
        assertEquals(PaykitCoveredOnWake(mayCover = setOf(covered, other.key)), held)
        assertEquals(PaykitWakeRead.REST_TIMEOUT, (currentTime - startedAt).milliseconds)
        isEnabled.value = false
        assertEquals(PaykitCoveredOnWake(), onWake())
    }

    @Test
    fun `a wake waits for no allowance that can't pay a request, but for one that may once it goes on`() = runTest {
        startPaying()
        nowMs += MINUTE
        val above = receive(1, sats = PER_PAYMENT + 1uL)
        val within = receive(2)
        val incoming = received.map { PaykitIncomingRequest.from(it, PAYEE, nowMs) }
        suspend fun onWake() = sut.coveredOnWake(nativeWallet, incoming)
        isListWhole = false
        assertEquals(PaykitCoveredOnWake(setOf(within), mayCover = setOf(above)), onWake())

        // Noted once with every allowance there is.
        isListWhole = true
        sut.onReading(nativeWallet) { true }
        assertEquals(setOf(above, within).associateWith { setOf(ALLOWANCE) }, journal.read().coveredBefore)
        isListWhole = false
        assertEquals(PaykitCoveredOnWake(setOf(within)), onWake())

        // The one that may pay them is the one that can't be read.
        entries.value = emptyList()
        assertEquals(PaykitCoveredOnWake(mayCover = setOf(above, within)), onWake())
        entries.value = listOf(allowance().copy(lifecycle = AllowanceStatus.ENDED))
        assertEquals(PaykitCoveredOnWake(), onWake())
        val checked = allowance().copy(lifecycle = AllowanceStatus.AWAITING_CONFLICT_CHECK, isReadyToPay = false)
        for (waiting in listOf(checked, allowance(isPaused = true).copy(canPayHere = false))) {
            entries.value = listOf(waiting)
            assertEquals(PaykitCoveredOnWake(mayCover = setOf(within)), onWake(), "$waiting")
        }

        // One that Paykit only refuses for now.
        entries.value = listOf(allowance())
        pay = { refused(WalletException.NotSent(failure("no_destination"))) }
        sut.afterReceive()
        assertEquals(listOf(within), paid.map { it.first })
        assertEquals(PaykitCoveredOnWake(mayCover = setOf(within)), onWake())
    }

    @Test
    fun `a push message is read only once the look before it is done, however long that takes`() = runTest {
        ioDispatcher = UnconfinedTestDispatcher(testScheduler)
        openWallet = { null }
        isOpenAside = true
        whenever(allowances.listed(any(), any())).doSuspendableAnswer { awaitCancellation() }

        assertNull(withTimeoutOrNull(PaykitWakeRead.TIMEOUT) { requests.receiveAside(nativeWallet) })

        verify(nativeWallet, never()).receive()
        assertTrue(journal.read().hasMissedLook)
    }

    @Test
    fun `a wake goes by the allowances the wallet has by then, and leaves a tried request to the user`() = runTest {
        startPaying()
        nowMs += MINUTE
        val covered = receive(1)
        receive(2)
        attempt(received.last().id, PaykitMethodAttempt.State.FAILED)
        val shown = entries.value.orEmpty()
        suspend fun onWake() = sut.coveredOnWake(nativeWallet, requests.receivedRequests(), requests.triedRequests())

        // A read since the ones shown brought the allowance, or its end.
        whenever(allowances.current()).thenReturn(emptyList())
        assertEquals(PaykitCoveredOnWake(setOf(covered)), onWake())
        whenever(allowances.current()).thenReturn(shown)
        entries.value = emptyList()
        assertEquals(PaykitCoveredOnWake(), onWake())
    }

    @Test
    fun `what a contact asked for by the look that has their new allowance wait is the user's at once`() = runTest {
        requests.onSynced()
        isListWhole = false
        requests.receive(nativeWallet)
        isListWhole = true
        nowMs = 60 * MINUTE
        entries.value = listOf(allowance(acceptedAtMs = nowMs))
        val request = receive(1, createdAtMs = nowMs + 5 * MINUTE)

        requests.receive(nativeWallet)

        assertEquals(setOf(request), journal.read().manualRequests)
        assertPaysOnlyLater(request, later = 2)
    }

    @Test
    fun `a new allowance starts also while paykit leaves out another one that may still open`() = runTest {
        isListWhole = false
        nowMs = 60 * MINUTE
        entries.value = listOf(allowance(acceptedAtMs = nowMs))
        requests.onSynced()
        nowMs += MINUTE
        val earlier = receive(1)

        assertPaysOnlyLater(earlier, later = 2)
    }

    // One of them can judge what the other brought.
    @Test
    fun `a new allowance starts anew after two reads at once, whichever of them looked first`() = runTest {
        var onDispatch = {}
        ioDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                val meanwhile = onDispatch
                onDispatch = {}
                meanwhile()
                block.run()
            }
        }
        for ((index, isSecondFirst) in listOf(false, true).withIndex()) {
            paid.clear()
            received.clear()
            entries.value = emptyList()
            restart()
            nowMs += 60 * MINUTE
            val answer = CompletableDeferred<Unit>()
            onReceive = {
                answer.await()
                report()
            }
            val reads = mutableListOf<Job>()
            fun read() {
                reads += backgroundScope.launch(UnconfinedTestDispatcher(testScheduler), CoroutineStart.UNDISPATCHED) {
                    requests.receive(nativeWallet)
                }
            }
            if (isSecondFirst) onDispatch = ::read
            read()
            if (!isSecondFirst) read()
            assertEquals(2, reads.size)
            entries.value = listOf(allowance(acceptedAtMs = nowMs).copy(id = "0$index"))
            val earlier = receive(seed = 2 * index + 1, createdAtMs = nowMs + 5 * MINUTE)
            answer.complete(Unit)
            reads.joinAll()

            assertPaysOnlyLater(earlier, later = 2 * index + 2)
        }
    }

    @Test
    fun `an allowance had to wait also when the read that judges the message ends the check of its acceptance`() =
        runTest {
            requests.onSynced()
            nowMs = 60 * MINUTE
            val accepted = allowance(acceptedAtMs = nowMs)
            entries.value = listOf(accepted.copy(lifecycle = AllowanceStatus.AWAITING_CONFLICT_CHECK))
            unjudged += PAYEE
            requests.receive(nativeWallet)
            unjudged.clear()
            entries.value = listOf(accepted)
            val earlier = receive(1, createdAtMs = nowMs + 5 * MINUTE)

            assertPaysOnlyLater(earlier, later = 2)
        }

    @Test
    fun `what was there before its contact had an allowance stays the user's, also with a clock ahead`() = runTest {
        requests.onSynced()
        val proposed = allowance(acceptedAtMs = null).copy(lifecycle = AllowanceStatus.PROPOSED)
        val before = listOf(
            emptyList(),
            listOf(proposed),
            listOf(allowance().copy(lifecycle = AllowanceStatus.ENDED)),
            // Both stay as they are, and only another one pays.
            listOf(allowance().copy(lifecycle = AllowanceStatus.CONFLICTED)),
            listOf(allowance().copy(canPayHere = false)),
        )
        // A message of another contact that waits, and leaves the read incomplete, changes nothing.
        unjudged += OTHER_PAYEE
        for ((index, listed) in before.withIndex()) {
            paid.clear()
            received.clear()
            nowMs += 60 * MINUTE
            entries.value = listed
            // As far ahead as a clock may be.
            val earlier = receive(seed = 2 * index + 1, createdAtMs = nowMs + 5 * MINUTE)
            sut.onReceived(isAtEnd = true, mayStart = false)
            restart()

            entries.value = listed + allowance(acceptedAtMs = nowMs).copy(id = "0$index")
            assertPaysOnlyLater(earlier, later = 2 * index + 2)
        }
    }

    @Test
    fun `what a clock that was ahead had expired stays the user's once its contact has an allowance`() = runTest {
        requests.onSynced()
        entries.value = emptyList()
        val earlier = receive(1, createdAtMs = nowMs + 5 * MINUTE)
        received[0] = received.single().copy(proposalExpiresAtMs = (nowMs + 120 * MINUTE).toULong())
        nowMs += 180 * MINUTE
        sut.onReceived(isAtEnd = true, mayStart = false)
        nowMs -= 180 * MINUTE
        restart()

        entries.value = listOf(allowance(acceptedAtMs = nowMs))
        assertPaysOnlyLater(earlier, later = 2)
    }

    @Test
    fun `what was stored as the app closed stays the user's, also when an allowance comes first`() = runTest {
        val proposed = allowance(acceptedAtMs = null).copy(lifecycle = AllowanceStatus.PROPOSED)
        for ((index, isStored) in listOf(true, false).withIndex()) {
            paid.clear()
            received.clear()
            nowMs += 60 * MINUTE
            entries.value = listOf(proposed.copy(id = "0$index"))
            // As far ahead as a clock may be.
            fun ask() = receive(seed = index, createdAtMs = nowMs + 5 * MINUTE)
            var request = if (isStored) ask() else null
            restart()

            onReceive = {
                entries.value = listOf(allowance(acceptedAtMs = nowMs).copy(id = "0$index"))
                request = request ?: ask()
                report()
            }
            requests.receive(nativeWallet)
            sut.afterReceive()

            assertEquals(listOfNotNull(request.takeUnless { isStored }), paid.map { it.first })
            if (isStored) assertLeftToUser(checkNotNull(request))
        }
    }

    @Test
    fun `what was stored as the app closed stays the user's also after a first look that failed`() = runTest {
        val failure = WalletException.Storage(StorageException.Unavailable())
        val looks = listOf(
            { onListed = { throw failure.also { onListed = {} } } },
            { onRequests = { throw failure.also { onRequests = {} } } },
        )
        // The acceptance comes with the read that follows the look, after which the app can close again, or with the
        // one after it.
        val reads = listOf(true to false, true to true, false to false)
        val cases = looks.flatMap { look -> reads.map { (isFirst, closes) -> Triple(look, isFirst, closes) } }
        for ((index, case) in cases.withIndex()) {
            val (failLook, isFirstRead, closesAfter) = case
            paid.clear()
            received.clear()
            nowMs += 60 * MINUTE
            entries.value = listOf(allowance(acceptedAtMs = null).copy(lifecycle = AllowanceStatus.PROPOSED))
            // As far ahead as a clock may be.
            val earlier = receive(seed = 2 * index + 1, createdAtMs = nowMs + 5 * MINUTE)
            restart()
            failLook()
            if (!isFirstRead) {
                onReceive = { throw failure }
                assertFailsWith<WalletException> { requests.receive(nativeWallet) }
            }
            onReceive = {
                entries.value = listOf(allowance(acceptedAtMs = nowMs).copy(id = "0$index"))
                report()
            }
            requests.receive(nativeWallet)
            if (closesAfter) restart()

            assertPaysOnlyLater(earlier, later = 2 * index + 2)
        }
    }

    @Test
    fun `what came before the acceptance stays the user's, also after a review that couldn't tell`() = runTest {
        requests.onSynced()
        nowMs = 60 * MINUTE
        entries.value = listOf(allowance(acceptedAtMs = null).copy(lifecycle = AllowanceStatus.PROPOSED))
        requests.receive(nativeWallet)
        // As far ahead as a clock may be.
        val earlier = receive(1, createdAtMs = nowMs + 5 * MINUTE)
        isListWhole = false
        sut.onReceived(isAtEnd = true, mayStart = true)
        assertEquals(emptySet(), journal.load().manualRequests)
        isListWhole = true
        onReceive = {
            entries.value = listOf(allowance(acceptedAtMs = nowMs))
            report()
        }
        requests.receive(nativeWallet)

        assertPaysOnlyLater(earlier, later = 2)
    }

    @Test
    fun `what a read stored before it failed stays the user's`() = runTest {
        requests.onSynced()
        nowMs = 60 * MINUTE
        entries.value = listOf(allowance(acceptedAtMs = null).copy(lifecycle = AllowanceStatus.PROPOSED))
        var earlier: String? = null
        onReceive = {
            // As far ahead as a clock may be.
            earlier = receive(1, createdAtMs = nowMs + 5 * MINUTE, isTold = false)
            throw WalletException.Storage(StorageException.Unavailable())
        }
        assertFailsWith<WalletException> { requests.receive(nativeWallet) }
        onReceive = {
            entries.value = listOf(allowance(acceptedAtMs = nowMs))
            report()
        }
        requests.receive(nativeWallet)

        assertPaysOnlyLater(checkNotNull(earlier), later = 2)
    }

    @Test
    fun `what came while a message of its contact waited stays the user's, also when that was the acceptance`() =
        runTest {
            val looks = listOf<suspend () -> Unit>(
                { sut.onReceived(isAtEnd = true, mayStart = false) },
                { requests.receive(nativeWallet) },
            )
            unjudged += PAYEE
            for ((index, look) in looks.withIndex()) {
                paid.clear()
                received.clear()
                restart()
                nowMs += 60 * MINUTE
                entries.value = listOf(allowance(acceptedAtMs = null).copy(lifecycle = AllowanceStatus.PROPOSED))
                // As far ahead as a clock may be.
                val earlier = receive(seed = 2 * index + 1, createdAtMs = nowMs + 5 * MINUTE)
                look()

                unjudged.clear()
                entries.value = listOf(allowance(acceptedAtMs = nowMs).copy(id = "0$index"))
                restart()
                assertPaysOnlyLater(earlier, later = 2 * index + 2)
                unjudged += PAYEE
            }
        }

    @Test
    fun `what came on a page before the contact's acceptance stays the user's`() = runTest {
        val news = WalletEventData.Inbox(InboxEvent.ProtocolDeferred(1uL, null, "paykit", "allowance"))
        for ((index, wasSynced) in listOf(false, true).withIndex()) {
            paid.clear()
            received.clear()
            running = Running()
            nowMs += 60 * MINUTE
            entries.value = listOf(allowance(acceptedAtMs = null).copy(lifecycle = AllowanceStatus.PROPOSED))
            onReceive = { report() }
            if (wasSynced) {
                requests.receive(nativeWallet)
                requests.onSynced()
            }
            assertEquals(wasSynced, requests.isSynced)
            var earlier: String? = null
            onReceive = {
                if (earlier == null) {
                    // As far ahead as a clock may be.
                    earlier = receive(seed = 2 * index + 1, createdAtMs = nowMs + 5 * MINUTE)
                    report(news, more = true)
                } else {
                    entries.value = listOf(allowance(acceptedAtMs = nowMs).copy(id = "0$index"))
                    report()
                }
            }
            assertTrue(requests.readToEnd(nativeWallet))
            requests.onSynced()

            assertPaysOnlyLater(checkNotNull(earlier), later = 2 * index + 2)
        }
    }

    @Test
    fun `what a read left off with stays the user's when the next one begins at once`() = runTest {
        val news = WalletEventData.Inbox(InboxEvent.ProtocolDeferred(1uL, null, "paykit", "allowance"))
        restart()
        nowMs = 60 * MINUTE
        entries.value = listOf(allowance(acceptedAtMs = null).copy(lifecycle = AllowanceStatus.PROPOSED))
        requests.receive(nativeWallet)
        var earlier: String? = null
        onReceive = {
            // As far ahead as a clock may be.
            earlier = receive(1, createdAtMs = nowMs + 5 * MINUTE)
            // A list read before the answer lacks it.
            val brought = received.removeAt(0)
            assertEquals(emptyList(), requests.receivedRequests())
            received += brought
            report(news, more = true)
        }
        requests.receive(nativeWallet)
        onReceive = {
            entries.value = listOf(allowance(acceptedAtMs = nowMs))
            report()
        }
        requests.receive(nativeWallet)

        assertPaysOnlyLater(checkNotNull(earlier), later = 2)
    }

    @Test
    fun `what a read brought stays the user's, however many more end before it is looked at`() = runTest {
        for ((index, readsBetween) in listOf(0, 1, 3).withIndex()) {
            paid.clear()
            received.clear()
            restart()
            nowMs += 60 * MINUTE
            entries.value = listOf(allowance(acceptedAtMs = null).copy(lifecycle = AllowanceStatus.PROPOSED))
            onReceive = { report() }
            requests.receive(nativeWallet)
            var earlier: String? = null
            onReceive = {
                // As far ahead as a clock may be.
                earlier = receive(seed = 2 * index + 1, createdAtMs = nowMs + 5 * MINUTE)
                report()
            }
            requests.receive(nativeWallet)
            onReceive = { report() }
            repeat(readsBetween) { requests.receive(nativeWallet) }
            onReceive = {
                entries.value = listOf(allowance(acceptedAtMs = nowMs).copy(id = "0$index"))
                report()
            }
            requests.receive(nativeWallet)

            assertPaysOnlyLater(checkNotNull(earlier), later = 2 * index + 2)
        }
    }

    @Test
    fun `what came before the acceptance stays the user's, also when nothing could be kept as it came`() = runTest {
        requests.onSynced()
        nowMs = 60 * MINUTE
        entries.value = listOf(allowance(acceptedAtMs = null).copy(lifecycle = AllowanceStatus.PROPOSED))
        requests.receive(nativeWallet)
        // As far ahead as a clock may be.
        val earlier = receive(1, createdAtMs = nowMs + 5 * MINUTE)
        // It can't be decided while Paykit can't read every Allowance.
        isListWhole = false
        onReceive = {
            entries.value = listOf(allowance(acceptedAtMs = nowMs))
            report()
        }
        // Each file is first written beside itself.
        val inTheWay = File(folder.root, "allowances.json.tmp").also { it.mkdir() }
        val reads = List(2) { runCatching { requests.receive(nativeWallet) } }
        inTheWay.delete()
        isListWhole = true
        restart()
        requests.receive(nativeWallet)

        assertPaysOnlyLater(earlier, later = 2)
        reads.forEach { assertIs<IOException>(it.exceptionOrNull()) }
    }

    @Test
    fun `what came before the acceptance stays the user's, also when that came with payments or allowances off`() =
        runTest {
            val ways = mapOf(
                "payments" to { openWallet = { null } },
                "allowances" to { isEnabled.value = false },
            ).flatMap { way -> listOf(true, false).map { way to it } }
            for ((index, way) in ways.withIndex()) {
                val (off, canKeep) = way
                paid.clear()
                received.clear()
                restart()
                nowMs += 60 * MINUTE
                entries.value = listOf(allowance(acceptedAtMs = null).copy(lifecycle = AllowanceStatus.PROPOSED))
                onReceive = { report() }
                requests.receive(nativeWallet)
                // As far ahead as a clock may be.
                val earlier = receive(seed = 2 * index + 1, createdAtMs = nowMs + 5 * MINUTE)
                onReceive = {
                    entries.value = listOf(allowance(acceptedAtMs = nowMs).copy(id = "0$index"))
                    report()
                }
                off.value()
                // Each file is first written beside itself.
                val inTheWay = File(folder.root, "allowances.json.tmp")
                if (!canKeep) inTheWay.mkdir()
                val read = runCatching { requests.receive(nativeWallet) }
                inTheWay.delete()
                openWallet = { nativeWallet }
                isEnabled.value = true
                restart()
                requests.receive(nativeWallet)

                assertPaysOnlyLater(earlier, later = 2 * index + 2)
                assertEquals(canKeep, read.isSuccess, off.key)
            }
        }

    @Test
    fun `a wallet that is open for a push message or a withdrawal alone looks before its read as well`() = runTest {
        nowMs = 60 * MINUTE
        entries.value = listOf(allowance(acceptedAtMs = null).copy(lifecycle = AllowanceStatus.PROPOSED))
        // As far ahead as a clock may be.
        val earlier = receive(1, createdAtMs = nowMs + 5 * MINUTE)
        var together: String? = null
        onReceive = {
            entries.value = listOf(allowance(acceptedAtMs = nowMs))
            together = receive(2)
            report()
        }
        openWallet = { null }
        isOpenAside = true
        requests.receiveAside(nativeWallet)
        // Nobody is told of the one that is paid once the app opens.
        val incoming = received.map { PaykitIncomingRequest.from(it, PAYEE, nowMs) }
        val expected = PaykitCoveredOnWake(setOf(checkNotNull(together)))
        assertEquals(expected, sut.coveredOnWake(nativeWallet, incoming))
        openWallet = { nativeWallet }
        isOpenAside = false
        restart()

        sut.afterReceive()

        assertEquals(listOf(together), paid.map { it.first })
        assertLeftToUser(earlier)
    }

    @Test
    fun `an allowance pays nothing that Paykit read by itself for a withdrawal, nor what was there before`() = runTest {
        nowMs = 60 * MINUTE
        entries.value = listOf(allowance(acceptedAtMs = null).copy(lifecycle = AllowanceStatus.PROPOSED))
        // As far ahead as a clock may be.
        val earlier = receive(1, createdAtMs = nowMs + 5 * MINUTE)
        openWallet = { null }
        isOpenAside = true
        val between = requests.editingRecord(nativeWallet) {
            // One read each.
            val request = receive(2, createdAtMs = nowMs + 5 * MINUTE)
            entries.value = listOf(allowance(acceptedAtMs = nowMs))
            request
        }
        openWallet = { nativeWallet }
        isOpenAside = false
        restart()

        assertPaysOnlyLater(earlier, later = 3)
        assertLeftToUser(between)
    }

    @Test
    fun `a wallet that is open for a push message alone doesn't read when its look can't be kept`() = runTest {
        // Paykit can't read every Allowance, so the look misses something.
        isListWhole = false
        openWallet = { null }
        isOpenAside = true
        // Each file is first written beside itself.
        File(folder.root, "allowances.json.tmp").mkdir()

        assertFailsWith<IOException> { requests.receiveAside(nativeWallet) }

        verify(nativeWallet, never()).receive()
    }

    @Test
    fun `a look while allowances were off for a moment doesn't count`() = runTest {
        nowMs = 60 * MINUTE
        entries.value = listOf(allowance(acceptedAtMs = null).copy(lifecycle = AllowanceStatus.PROPOSED))
        // Switched off and on again.
        onListed = { enabledAtMs.value = nowMs }
        var earlier: String? = null
        onReceive = {
            onReceive = { report() }
            // As far ahead as a clock may be.
            earlier = receive(1, createdAtMs = nowMs + 5 * MINUTE)
            entries.value = listOf(allowance(acceptedAtMs = nowMs))
            report()
        }
        requests.receive(nativeWallet)
        restart()

        assertPaysOnlyLater(checkNotNull(earlier), later = 2)
    }

    @Test
    fun `what a contact asks for before their acceptance came stays the user's, also while Paykit checks it`() =
        runTest {
            requests.onSynced()
            nowMs = 60 * MINUTE
            val checked = AllowanceStatus.AWAITING_CONFLICT_CHECK
            entries.value = listOf(allowance(acceptedAtMs = null).copy(lifecycle = checked))
            // As far ahead as a clock may be.
            val earlier = receive(1, createdAtMs = nowMs + 5 * MINUTE)
            onReceive = {
                entries.value = listOf(allowance(acceptedAtMs = nowMs))
                report()
            }
            requests.receive(nativeWallet)

            assertPaysOnlyLater(earlier, later = 2)
        }

    @Test
    fun `a request an allowance covers isn't paid under another whose acceptance came in later`() = runTest {
        nowMs = 60 * MINUTE
        val first = allowance(acceptedAtMs = nowMs)
        entries.value = listOf(first)
        startPaying()
        payingWallet.isReady = false
        nowMs += MINUTE
        val request = receive(1)
        sut.afterReceive()
        assertAwaited(request)
        onReceive = {
            entries.value = listOf(first.copy(lifecycle = AllowanceStatus.ENDED), first.copy(id = "0505"))
            report()
        }
        requests.receive(nativeWallet)
        payingWallet.isReady = true

        assertPaysOnlyLater(request, later = 2)
    }

    @Test
    fun `a request stays its allowance's as another one with the contact starts, also during a new check of it`() =
        runTest {
            for ((index, isChecked) in listOf(false, true).withIndex()) {
                paid.clear()
                received.clear()
                nowMs += 60 * MINUTE
                val first = allowance(acceptedAtMs = nowMs).copy(id = "0$index")
                // One the user accepts pays only what comes after that.
                val second = first.copy(id = "1$index", isProposedByMe = false)
                entries.value = listOf(first)
                startPaying()
                payingWallet.isReady = false
                nowMs += MINUTE
                val request = receive(2 * index + 1)
                sut.afterReceive()
                val checked = first.copy(lifecycle = AllowanceStatus.AWAITING_CONFLICT_CHECK)
                entries.value = listOf(if (isChecked) checked else first, second)
                repeat(2) { sut.afterReceive() }
                assertNotNull(journal.read().startedAtMs[second.id])

                entries.value = listOf(first, second)
                payingWallet.isReady = true
                sut.afterReceive()

                assertEquals(listOf(request), paid.map { it.first }, "checked $isChecked")
                verify(nativeWallet).payUnderAllowance(any(), eq(first.id.fromHex()), anyOrNull())
            }
        }

    @Test
    fun `a request isn't the user's for its amount while Paykit checks an allowance again that can pay it`() = runTest {
        val events = events()
        nowMs = 60 * MINUTE
        val first = allowance(acceptedAtMs = nowMs)
        val small = first.copy(id = "0505", perPaymentMaxSats = 500uL)
        entries.value = listOf(first, small)
        startPaying()
        entries.value = listOf(first.copy(lifecycle = AllowanceStatus.AWAITING_CONFLICT_CHECK), small)
        nowMs += MINUTE
        val request = receive(1)
        repeat(2) { sut.afterReceive() }
        assertEquals(emptyList(), paid)
        assertEquals(emptyList(), events)

        entries.value = listOf(first, small)
        sut.afterReceive()

        assertEquals(listOf(request), paid.map { it.first })
    }

    @Test
    fun `a request isn't the user's for its amount whenever Paykit ends the check of an allowance`() = runTest {
        val events = events()
        // At each look at the list of one pass.
        for (atLook in 1..10) {
            nowMs += 60 * MINUTE
            val first = allowance(acceptedAtMs = nowMs).copy(id = "05%02d".format(atLook))
            val small = first.copy(id = "06%02d".format(atLook), perPaymentMaxSats = 500uL)
            entries.value = listOf(first, small)
            repeat(2) { startPaying() }
            nowMs += MINUTE
            entries.value = listOf(first.copy(lifecycle = AllowanceStatus.AWAITING_CONFLICT_CHECK), small)
            val request = receive(atLook)
            var looks = 0
            whenever { allowances.current() }.doSuspendableAnswer {
                entries.value.orEmpty().also { if (++looks == atLook) entries.value = listOf(first, small) }
            }

            repeat(3) { sut.afterReceive() }

            assertTrue(looks >= atLook)
            assertEquals(request, paid.lastOrNull()?.first, "ended at look $atLook")
            assertEquals(emptyList(), events, "ended at look $atLook")
        }
    }

    @Test
    fun `a request over the limit of an allowance isn't the user's when another one that covers it came`() = runTest {
        val events = events()
        nowMs = 60 * MINUTE
        startPaying()
        val other = allowance(acceptedAtMs = nowMs).copy(id = "0505")
        nowMs += MINUTE
        val request = receive(1)
        // They came together, and the lists the payments and the looks before a read go by were read before that.
        entries.value = listOf(allowance(), other)
        whenever { allowances.current() } doReturn listOf(allowance())
        whenever { allowances.listed(any(), eq(true)) } doReturn PaykitListedAllowances(listOf(allowance()), true)
        pay = {
            pay = { paidResult(it) }
            refused(WalletException.RetryLater(failure("allowance_limit")))
        }

        sut.afterReceive()
        assertEquals(emptyList(), events)
        whenever { allowances.current() } doAnswer { entries.value.orEmpty() }
        entries.value = listOf(allowance().copy(isReadyToPay = false), other)
        repeat(2) { sut.afterReceive() }

        verify(nativeWallet).payUnderAllowance(any(), eq(other.id.fromHex()), anyOrNull())
        assertEquals(listOf(request), paid.map { it.first }.distinct())
        assertEquals(PaykitIncomingRequest.Status.PAID, status(request))
        assertEquals(emptyList(), events)
    }

    // The count stands still here, as if nothing told of what came.
    @Test
    fun `who a stored request is for is decided by allowances listed after it was read`() = runTest {
        var listed = allowanceList()
        whenever(nativeWallet.allowances()).doSuspendableAnswer { listed }
        allowances = createAllowances(storeWrites = { 0L }) { nativeWallet }
        allowances.refresh()
        // Both came since that list.
        onRequests = { listed = allowanceList(view()) }
        val request = receive(1)

        sut.onReading(nativeWallet) { true }

        assertEquals(mapOf(request to setOf(ALLOWANCE)), journal.read().coveredBefore)
        assertEquals(emptySet(), journal.read().manualRequests)
    }

    @Test
    fun `a request over the limit of an allowance waits while paykit can't read another one`() = runTest {
        val events = events()
        startPaying()
        val request = receive(1)
        pay = {
            isListWhole = false
            refused(WalletException.RetryLater(failure("allowance_limit")))
        }
        sut.afterReceive()
        assertEquals(emptyList(), events)
        assertEquals(emptySet(), journal.read().manualRequests)

        isListWhole = true
        pay = { refused(WalletException.RetryLater(failure("allowance_limit"))) }
        sut.afterReceive()

        assertEquals(listOf(PaykitAllowanceEvent.LimitReached(PAYEE, 1_000uL)), events)
        assertLeftToUser(request)
    }

    @Test
    fun `a request over the limit waits while the allowances can't be listed, though it reads as open`() = runTest {
        val events = events()
        startPaying()
        val request = receive(1, sats = PER_PAYMENT + 1uL)
        onListed = { throw PaykitRequestsError.RecordsNotListed() }
        sut.afterReceive()
        verify(nativeWallet).request(received.single().id)
        assertEquals(emptyList(), events)
        assertEquals(emptySet(), journal.read().manualRequests)

        onListed = {}
        repeat(2) { sut.afterReceive() }

        assertEquals(listOf(PaykitAllowanceEvent.LimitReached(PAYEE, PER_PAYMENT + 1uL)), events)
        assertLeftToUser(request)
        assertEquals(emptyList(), paid)
    }

    @Test
    fun `a look that can't be kept ends the read only of a wallet that could pay by itself`() = runTest {
        val proposed = allowance(acceptedAtMs = null).copy(lifecycle = AllowanceStatus.PROPOSED)
        val paymentsOff = { openWallet = { null } }
        val allowancesOff = { isEnabled.value = false }
        val none = { entries.value = emptyList() }
        val wallets = listOf(
            "none" to listOf(none),
            "none, payments off" to listOf(none, paymentsOff),
            "none, allowances off" to listOf(none, allowancesOff),
            "all over" to listOf({ entries.value = listOf(allowance().copy(lifecycle = AllowanceStatus.ENDED)) }),
        ).map { it to true } + listOf(
            "accepted" to emptyList(),
            "accepted, payments off" to listOf(paymentsOff),
            "accepted, allowances off" to listOf(allowancesOff),
            "proposed" to listOf({ entries.value = listOf(proposed) }),
            "not all listed" to listOf(none, { isListWhole = false }),
        ).map { it to false }
        // Each file is first written beside itself.
        File(folder.root, "allowances.json.tmp").mkdir()
        for ((wallet, isReadOn) in wallets) {
            val (name, changes) = wallet
            isEnabled.value = true
            openWallet = { nativeWallet }
            entries.value = listOf(allowance())
            isListWhole = true
            received.clear()
            restart()
            // Of a contact without an allowance, so it can't be noted either.
            receive(1, payee = OTHER_PAYEE_BYTES)
            changes.forEach { it() }

            val read = runCatching { requests.receive(nativeWallet) }
            assertEquals(isReadOn, read.isSuccess, name)
            if (!isReadOn) assertIs<IOException>(read.exceptionOrNull(), name)
        }
    }

    @Test
    fun `the feed is read on without a journal that makes sense, and nothing is paid`() = runTest {
        requests.onSynced()
        file("allowances").writeText("{")

        requests.receive(nativeWallet)
        nowMs += MINUTE
        val request = receive(1)
        sut.afterReceive()

        verify(nativeWallet).receive()
        assertEquals(emptyList(), paid)
        assertLeftToUser(request)
    }

    @Test
    fun `what a contact asks for while their acceptance may still wait is paid once it is there`() = runTest {
        val accepted = allowance(acceptedAtMs = nowMs)
        val waits = mapOf(
            "record" to { isListWhole = false },
            "look" to { onListed = { entries.value = listOf(accepted) } },
        )
        requests.onSynced()
        for ((index, wait) in waits.entries.withIndex()) {
            paid.clear()
            received.clear()
            entries.value = emptyList()
            wait.value()
            val request = receive(index)
            sut.onReceived(isAtEnd = true, mayStart = false)

            isListWhole = true
            onListed = {}
            entries.value = listOf(accepted)
            restart()
            sut.afterReceive()
            assertEquals(listOf(request), paid.map { it.first }, wait.key)
        }
    }

    // By a clock ahead of this phone's, which made the acceptance.
    @Test
    fun `what a contact asked for before the user accepted stays the user's, also when it comes later`() = runTest {
        var listed = allowanceList()
        whenever(nativeWallet.allowances()).doSuspendableAnswer { listed }
        for ((index, isReading) in listOf(false, true).withIndex()) {
            paid.clear()
            received.clear()
            val offer = view().copy(
                record = "0$index".fromHex(),
                proposedHere = false,
                acceptanceCreatedAtMs = null,
                status = AllowanceStatus.PROPOSED,
            )
            listed = allowanceList(offer)
            allowances = createAllowances { nativeWallet }
            restart()
            allowances.refresh()
            requests.receive(nativeWallet)
            nowMs += 60 * MINUTE
            whenever(nativeWallet.acceptExecutableAllowance(any(), any())).doSuspendableAnswer {
                val accepted = offer.copy(status = AllowanceStatus.ACCEPTED, acceptanceCreatedAtMs = nowMs.toULong())
                listed = allowanceList(accepted)
                "message"
            }
            val answer = CompletableDeferred<Unit>()
            var earlier: String? = null
            onReceive = {
                answer.await()
                if (earlier == null) earlier = receive(seed = 2 * index + 1, createdAtMs = nowMs + 5 * MINUTE)
                report()
            }
            val read = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler), CoroutineStart.LAZY) {
                requests.receive(nativeWallet)
            }
            if (isReading) read.start()
            assertTrue(allowances.accept("0$index").isSuccess)
            answer.complete(Unit)
            read.join()

            assertPaysOnlyLater(checkNotNull(earlier), later = 2 * index + 2)
        }
    }

    @Test
    fun `a read of the feed, which a payment by hand can wait for, waits for no review`() = runTest {
        requests.onSynced()
        val answer = CompletableDeferred<Unit>()
        var isAsked = false
        whenever(allowances.current()).doSuspendableAnswer {
            isAsked = true
            answer.await()
            emptyList()
        }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            sut.onReceived(isAtEnd = true, mayStart = true)
        }
        assertTrue(isAsked)

        val reading = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { requests.receive(nativeWallet) }
        assertTrue(reading.isCompleted, "The read waits")
        answer.complete(Unit)
    }

    @Test
    fun `paykit is asked whether a message of a new allowance's contact waits`() = runTest {
        whenever(nativeWallet.identity()).thenReturn(ByteArray(32) { 3 })
        whenever(nativeWallet.hasUnjudgedMessageFrom(PAYEE_BYTES)).thenReturn(true)
        val sut = createInjected()
        requests.onSynced()
        val request = receive(1)

        val covered = sut.covered(requests.receivedRequests(), tried = emptySet())

        assertEquals(PaykitCoveredRequests(waiting = setOf(request)), covered)
        verify(nativeWallet).hasUnjudgedMessageFrom(PAYEE_BYTES)
    }

    @Test
    fun `an allowance waits for no other contact's message, and one that pays for none`() = runTest {
        unjudged += OTHER_PAYEE
        startPaying()
        assertTrue(journal.load().isPaying(allowance()))
        val request = receive(1)
        unjudged += PAYEE
        sut.afterReceive()

        assertEquals(listOf(request), paid.map { it.first })
        assertTrue(journal.load().isPaying(allowance()), "Paykit itself pays nothing by itself while one waits")
    }

    @Test
    fun `an allowance that waits for a contact's message has the feed read no more often, nor the lists`() = runTest {
        startPaying()
        var changes = 0
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { requests.changes.collect { changes++ } }
        entries.value = listOf(allowance(), allowance().copy(id = "04", counterparty = OTHER_PAYEE))
        unjudged += OTHER_PAYEE
        var reads = 0
        onReceive = { report().also { reads++ } }

        repeat(3) { sut.pay() }
        assertEquals(0, reads)
        assertEquals(1, changes, "Its requests are the user's until it starts")

        unjudged.clear()
        sut.pay()
        assertEquals(1, reads)
        assertTrue(journal.load().isPaying(allowance().copy(id = "04")))
    }

    @Test
    fun `an allowance doesn't start while it can't be told whether a message waits, and others pay on`() = runTest {
        startPaying()
        entries.value = listOf(allowance(), allowance().copy(id = "04", counterparty = OTHER_PAYEE))
        onUnjudgedAsked = { throw WalletException.Storage(StorageException.Unavailable()) }
        val request = receive(1)
        val other = receive(2, payee = OTHER_PAYEE_BYTES)
        sut.afterReceive()

        assertEquals(listOf(request), paid.map { it.first })
        assertLeftToUser(other)

        onUnjudgedAsked = {}
        sut.afterReceive()
        assertLeftToUser(other)
        val later = receive(3, payee = OTHER_PAYEE_BYTES)
        sut.afterReceive()
        assertEquals(listOf(request, later), paid.map { it.first })
    }

    @Test
    fun `a request made before the allowance that arrives after it stays the user's, also after a restart`() =
        runTest {
            nowMs = 60 * MINUTE
            entries.value = listOf(allowance(acceptedAtMs = nowMs))
            startPaying()
            val restarted = createSut()

            nowMs += MINUTE
            val earlier = receive(1, createdAtMs = 60 * MINUTE - 1)
            assertLeftToUser(earlier)
            val later = receive(2, createdAtMs = 60 * MINUTE)
            repeat(2) { restarted.afterReceive() }

            assertLeftToUser(earlier)
            assertEquals(listOf(later), paid.map { it.first })
        }

    @Test
    fun `a request made after the contact accepted is paid though both came while the app was closed`() = runTest {
        entries.value = listOf(allowance(acceptedAtMs = null).copy(lifecycle = AllowanceStatus.PROPOSED))
        startPaying()

        nowMs = 120 * MINUTE
        entries.value = listOf(allowance(acceptedAtMs = 60 * MINUTE))
        val earlier = receive(1, createdAtMs = 60 * MINUTE - 1)
        val later = receive(2, createdAtMs = 60 * MINUTE)
        assertEquals(PaykitIncomingRequest.Status.BEING_PAID, status(later), "It never opens for a decision")
        sut.afterReceive()

        assertLeftToUser(earlier)
        assertEquals(listOf(later), paid.map { it.first })
    }

    @Test
    fun `what a contact asked for while the app was closed is paid, also when the wallet closed during a pass`() =
        runTest {
            startPaying()
            var checks = 0
            openWallet = { nativeWallet.takeIf { checks++ == 0 } }
            sut.pay()

            openWallet = { nativeWallet }
            val request = receive(1)
            sut.afterReceive()

            assertEquals(listOf(request), paid.map { it.first })
        }

    @Test
    fun `waiting for the first grant or for the check of the acceptance doesn't move the start`() = runTest {
        nowMs = 60 * MINUTE
        val accepted = allowance(acceptedAtMs = nowMs)
        entries.value = listOf(accepted.copy(lifecycle = AllowanceStatus.AWAITING_CONFLICT_CHECK))
        startPaying()
        nowMs += MINUTE
        entries.value = listOf(accepted.copy(isReadyToPay = false))
        val first = receive(1)
        sut.afterReceive()
        assertAwaited(first)
        entries.value = listOf(accepted.copy(lifecycle = AllowanceStatus.AWAITING_CONFLICT_CHECK))
        nowMs += MINUTE
        val second = receive(2)
        sut.afterReceive()
        assertEquals(emptyList(), paid)

        entries.value = listOf(accepted)
        sut.afterReceive()

        assertEquals(listOf(first, second), paid.map { it.first })
    }

    @Test
    fun `what a contact asks for while allowances are off stays the user's, also under one accepted meanwhile`() =
        runTest {
            entries.value = listOf(allowance(acceptedAtMs = null).copy(lifecycle = AllowanceStatus.PROPOSED))
            startPaying()
            isEnabled.value = false
            entries.value = listOf(allowance())
            val request = receive(1)
            sut.afterReceive()

            isEnabled.value = true
            sut.afterReceive()
            val later = receive(2)
            sut.afterReceive()

            assertLeftToUser(request)
            assertEquals(listOf(later), paid.map { it.first })
        }

    @Test
    fun `what a contact asks for while allowances are off stays the user's, also when nothing was read meanwhile`() =
        runTest {
            listOf(allowance(), allowance(acceptedAtMs = null).copy(lifecycle = AllowanceStatus.PROPOSED)).forEach {
                paid.clear()
                journal.update { PaykitAllowanceState() }
                entries.value = listOf(it)
                startPaying()
                nowMs += MINUTE
                val during = receive(received.size + 1)
                nowMs += MINUTE
                enabledAtMs.value = nowMs

                entries.value = listOf(allowance())
                val later = receive(received.size + 1)
                assertLeftToUser(during)
                sut.afterReceive()

                assertLeftToUser(during)
                assertEquals(listOf(later), paid.map { payment -> payment.first }, "${it.lifecycle}")
            }
        }

    @Test
    fun `what is open as allowances are turned off stays the user's, also under one whose acceptance is checked`() =
        runTest {
            val checked = AllowanceStatus.AWAITING_CONFLICT_CHECK
            for ((index, hasStarted) in listOf(true, false).withIndex()) {
                paid.clear()
                nowMs += 60 * MINUTE
                val accepted = allowance(acceptedAtMs = nowMs).copy(id = "0$index")
                entries.value = listOf(if (hasStarted) accepted else accepted.copy(lifecycle = checked))
                startPaying()
                assertEquals(hasStarted, journal.read().startedAtMs[accepted.id] != null)
                entries.value = listOf(accepted.copy(lifecycle = checked))
                // As far ahead as a clock may be.
                val open = receive(2 * index + 1, createdAtMs = nowMs + 5 * MINUTE)
                sut.pay()

                isEnabled.value = false
                sut.pay()
                nowMs += MINUTE
                enabledAtMs.value = nowMs
                isEnabled.value = true
                sut.pay()
                entries.value = listOf(accepted)

                assertPaysOnlyLater(open, later = 2 * index + 2)
            }
        }

    @Test
    fun `what a contact asks for after the allowance started is paid while Paykit can't open another request`() =
        runTest {
            leftOut = 1uL
            startPaying()

            val later = receive(1)
            sut.afterReceive()

            assertEquals(listOf(later), paid.map { it.first })
        }

    @Test
    fun `requests that came while the wallet was closed are paid once it is open again`() = runTest {
        whenever(nativeWallet.allowances()).thenReturn(allowanceList(view()))
        var open: NativeWallet? = nativeWallet
        allowances = createAllowances { open }
        startPaying()

        open = null
        allowances.reload()
        requests.onReset()
        val request = receive(1)
        open = nativeWallet
        allowances.reload()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sut.follow() }
        allowances.refresh()
        requests.onSynced()
        sut.afterReceive()

        assertEquals(listOf(request), paid.map { it.first })
    }

    @Test
    fun `requests that came while the app was closed are paid although the first read of the allowances fails`() =
        runTest {
            whenever(nativeWallet.allowances()).thenReturn(allowanceList(view()))
            allowances = createAllowances { nativeWallet }
            startPaying()

            val request = receive(1)
            val unread = WalletException.RetryLater(failure("transport"))
            whenever(nativeWallet.allowances()).thenThrow(unread)
            allowances = createAllowances { nativeWallet }
            allowances.refresh()
            val restarted = createSut()
            restarted.afterReceive()
            assertEquals(emptyList(), paid)

            doReturn(allowanceList(view())).whenever(nativeWallet).allowances()
            allowances.refresh()
            restarted.afterReceive()

            assertEquals(listOf(request), paid.map { it.first })
        }

    @Test
    fun `turning allowances off leaves the requests that are there to the user for good`() = runTest {
        startPaying()
        payingWallet.isReady = false
        val waiting = receive(1)
        sut.afterReceive()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sut.follow() }

        isEnabled.value = false
        assertEquals(PaykitIncomingRequest.Status.PAYABLE, status(waiting))
        payingWallet.isReady = true
        isEnabled.value = true
        val later = receive(2)
        sut.afterReceive()

        assertEquals(listOf(later), paid.map { it.first })
    }

    @Test
    fun `turning allowances off during a payment leaves the next request to the user`() = runTest {
        startPaying()
        val first = receive(1)
        val second = receive(2)
        pay = {
            isEnabled.value = false
            paidResult(it)
        }

        sut.afterReceive()

        assertEquals(listOf(first), paid.map { it.first })
        assertEquals(PaykitIncomingRequest.Status.PAYABLE, status(second))
    }

    @Test
    fun `no limit is told once allowances are off, and the request stays the user's`() = runTest {
        val events = events()
        startPaying()
        val overMonth = receive(1)
        pay = {
            isEnabled.value = false
            refused(WalletException.RetryLater(failure("allowance_limit")))
        }
        sut.afterReceive()

        isEnabled.value = true
        sut.afterReceive()
        val overPayment = receive(2, sats = PER_PAYMENT + 1uL)
        var reads = 0
        // As the pass begins, and once more for the request before it is decided.
        onRequests = { if (++reads == 2) isEnabled.value = false }
        sut.pay()
        assertFalse(isEnabled.value)

        onRequests = {}
        isEnabled.value = true
        sut.afterReceive()

        assertEquals(listOf(overMonth), paid.map { it.first })
        listOf(overMonth, overPayment).forEach { assertLeftToUser(it) }
        assertEquals(emptyList(), events)
    }

    @Test
    fun `a request that comes while the app is off screen is paid once it is back`() = runTest {
        startPaying()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sut.follow() }
        isAppOnScreen.value = false
        val request = receive(1)

        sut.afterReceive()
        assertEquals(emptyList(), paid)
        assertEquals(PaykitIncomingRequest.Status.BEING_PAID, status(request))

        isAppOnScreen.value = true
        assertEquals(listOf(request), paid.map { it.first })
    }

    @Test
    fun `an app that leaves the screen during a payment starts no other until it is back`() = runTest {
        startPaying()
        val first = receive(1)
        val second = receive(2)
        pay = {
            isAppOnScreen.value = false
            paidResult(it)
        }

        sut.afterReceive()
        assertEquals(listOf(first), paid.map { it.first })

        isAppOnScreen.value = true
        sut.afterReceive()
        assertEquals(listOf(first, second), paid.map { it.first })
    }

    @Test
    fun `the feed goes on while a payment is under way, and what it brings is paid after it`() = runTest {
        startPaying()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sut.follow() }
        val ends = CompletableDeferred<Unit>()
        pay = { ends.await().run { paidResult(it) } }
        val first = receive(1)

        readOn()
        entries.value = entries.value.orEmpty() + allowance().copy(id = "0404", counterparty = OTHER_PAYEE)
        // One starts to pay with the read after the one that showed it.
        repeat(2) { readOn() }
        val second = receive(2)
        val ofOther = receive(3, payee = OTHER_PAYEE_BYTES)
        readOn()
        assertEquals(listOf(first), paid.map { it.first })

        ends.complete(Unit)
        assertEquals(listOf(first, second, ofOther), paid.map { it.first })
    }

    @Test
    fun `what became the user's during a payment isn't paid after it`() = runTest {
        startPaying()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sut.follow() }
        val ends = CompletableDeferred<Unit>()
        pay = { ends.await().run { paidResult(it) } }
        val first = receive(1)
        val second = receive(2)
        readOn()

        entries.value = listOf(allowance(isPaused = true))
        readOn()
        entries.value = listOf(allowance())
        readOn()
        ends.complete(Unit)

        assertEquals(listOf(first), paid.map { it.first })
        assertLeftToUser(second)
    }

    @Test
    fun `a wallet that closes during a payment starts no other`() = runTest {
        startPaying()
        val following = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sut.follow() }
        val ends = CompletableDeferred<Unit>()
        pay = { ends.await().run { paidResult(it) } }
        val first = receive(1)
        receive(2)
        readOn()

        following.cancel()
        ends.complete(Unit)
        following.join()
        readOn()

        assertEquals(listOf(first), paid.map { it.first })
    }

    @Test
    fun `no payment waits for what another one leaves to send`() = runTest {
        startPaying()
        val covered = listOf(receive(1), receive(2))

        sut.pay()

        assertEquals(covered, paid.map { it.first })
        verify(nativeWallet, never()).flush()
    }

    @Test
    fun `a request is shown to pay by hand when the feed stays stopped, and paid once it is read on`() = runTest {
        ioDispatcher = UnconfinedTestDispatcher(testScheduler)
        startPaying()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sut.follow() }
        val request = receive(1)

        read(stopped = true)
        assertEquals(PaykitIncomingRequest.Status.BEING_PAID, status(request))
        var changes = 0
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { requests.changes.collect { changes++ } }
        nowMs += 1.minutes.inWholeMilliseconds
        advanceTimeBy(61.seconds)
        assertEquals(1, changes)
        assertAwaited(request)
        read(stopped = true)
        assertAwaited(request)
        assertEquals(emptyList(), paid)

        read()
        assertEquals(listOf(request), paid.map { it.first })
    }

    @Test
    fun `only the allowance's contact, bitcoin and requests Paykit lets pay automatically are covered`() = runTest {
        startPaying()
        receive(1, payee = OTHER_PAYEE_BYTES)
        receive(2, amount = Amount("usd", "1"))
        receive(3, manualOnly = true)
        receive(4, status = OneTimeRequestStatus.HELD)

        sut.afterReceive()

        assertEquals(emptyList(), paid)
        assertTrue(requests.incomingRequests().none { it.status == PaykitIncomingRequest.Status.BEING_PAID })
    }

    @Test
    fun `a request under limits Bitkit can't show comes to the user like any other`() = runTest {
        val events = events()
        entries.value = listOfNotNull(PaykitAllowance.from(view()))
        startPaying()
        val terms = checkNotNull(view().terms).copy(lifetimeAmountLimit = PaykitBitcoin.amount(100_000uL))
        entries.value = listOfNotNull(PaykitAllowance.from(view().copy(terms = terms)))
        val request = receive(1)

        sut.afterReceive()

        assertEquals(emptyList(), paid)
        assertLeftToUser(request)
        assertEquals(emptyList(), events)
    }

    @Test
    fun `an allowance this wallet is paid under, or that ended, covers nothing`() = runTest {
        startPaying()
        val request = receive(1)

        listOf(
            allowance().copy(role = PaykitAllowance.Role.ALLOWEE),
            allowance().copy(lifecycle = AllowanceStatus.ENDED),
        ).forEach {
            entries.value = listOf(it)
            assertEquals(PaykitIncomingRequest.Status.PAYABLE, status(request))
        }
        sut.afterReceive()

        assertEquals(emptyList(), paid)
    }

    private fun report(
        vararg events: WalletEventData,
        more: Boolean = false,
        stopped: Boolean = false,
        scopeKeysAwaited: Boolean = false,
    ) = mock<WalletReceiveReport> {
        on { this.events } doReturn events.map { WalletEvent(ByteArray(1), emptyList(), it) }
        on { this.more } doReturn more
        on { this.stopped } doReturn stopped
        on { this.scopeKeysAwaited } doReturn scopeKeysAwaited
    }

    private suspend fun read(stopped: Boolean = false) {
        onReceive = { report(stopped = stopped) }
        requests.onRead(nativeWallet, requests.receive(nativeWallet))
        sut.onReceived(isAtEnd = !stopped, mayStart = !stopped)
    }

    /** The user pays the request that came last. */
    private fun TestScope.payByHand(
        id: RequestId = received.last().id,
        screen: PaykitPaymentScreen = PaykitPaymentScreen { true },
    ) = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
        val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING)
        requests.pay(id, plan, destination, screen = screen)
    }

    /** The user pays another contact by hand, and Paykit answers with what [answer] gives. */
    private suspend fun TestScope.payOtherByHand(
        screen: PaykitPaymentScreen = PaykitPaymentScreen { true },
        answer: suspend () -> Unit,
    ): Job {
        val id = RequestId(OTHER_PAYEE_BYTES, ByteArray(32) { 99 })
        whenever(nativeWallet.payRequest(any(), any())).doSuspendableAnswer {
            // Another payment can be staged from now on.
            plans.began("attempt")
            answer()
            refused(WalletException.NotSent(failure("no_destination")))
        }
        return payByHand(id, screen)
    }

    private fun TestScope.startPass() = launchNow { sut.pay() }

    private fun TestScope.launchNow(block: suspend () -> Unit): Job =
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { block() }

    /** Has the wallet take one call at a time, by [turn], in the order they come. Returns those it began. */
    private suspend fun queueCalls(turn: Mutex): MutableList<String> {
        val calls = mutableListOf<String>()
        suspend fun <T> called(name: String, answer: suspend () -> T): T = turn.withLock {
            calls += name
            answer()
        }
        doSuspendableAnswer {
            called("requestLists") { RequestLists(requestList(*received.toTypedArray()), recurringRequestList()) }
        }.whenever(nativeWallet).requestLists()
        whenever(nativeWallet.payments()).doSuspendableAnswer { called("payments") { payments.toList() } }
        whenever(nativeWallet.resumePayments()).doSuspendableAnswer { called("resumePayments") { emptyList() } }
        pay = { id ->
            called("payUnderAllowance") {
                plans.began(attemptId)
                paidResult(id)
            }
        }
        return calls
    }

    private fun message(sender: ByteArray = PAYEE_BYTES) = WalletEventData.Inbox(
        InboxEvent.MessageReceived(
            receipt = EntryReceipt(byteArrayOf(1), null, byteArrayOf(2), 1uL),
            seq = 1uL,
            kind = "paykit.payment_request",
            msgId = "m1",
            sender = sender,
        ),
    )

    /**
     * Asks for the [REST] of what the wallet does, which goes after a payment under an Allowance. The payment asks for
     * the lists too, so [calls] tells when the screen has its own.
     */
    private fun TestScope.askForTheRest(calls: MutableList<String>) = listOf(
        launchNow {
            readingForList { requests.recurringForLists() }
            calls += "recurringForLists"
        },
        launchNow { readingForList { requests.incomingRequests() } },
        launchNow {
            requests.awaitAutomaticPayment()
            nativeWallet.resumePayments()
        },
    )

    private fun assertPaidBeforeTheRest(request: String, calls: List<String>) {
        assertEquals(listOf(request), paid.map { it.first })
        assertEquals("payUnderAllowance", calls.first { it in REST || it == "payUnderAllowance" })
        assertEquals(REST, REST.intersect(calls.toSet()))
    }

    /** A part of the feed, whose rest is read at once. */
    private suspend fun arriveInPart(report: WalletReceiveReport) {
        sut.onRead()
        sut.onArrived(report)
        requests.onRead(nativeWallet, report)
    }

    /** The end of the feed, by default with a message of the payee, up to where the lists are read. */
    private suspend fun arrive(report: WalletReceiveReport = report(message())) {
        arriveInPart(report)
        showArrived()
    }

    private suspend fun showArrived() {
        requests.showRead(nativeWallet, hasEvents = true)
        sut.onListed(follows = true)
    }

    /** A read of the feed, which must not wait for a payment. */
    private fun TestScope.readOn() {
        val reading = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            requests.showRead(nativeWallet, hasEvents = false)
            sut.onReceived(isAtEnd = true, mayStart = true)
        }
        assertTrue(reading.isCompleted, "The feed waits")
    }

    /** A read of the feed and the payments that follow it. */
    private suspend fun PaykitAutomaticPayments.afterReceive() {
        onRead()
        requests.showRead(nativeWallet, hasEvents = false)
        onReceived(isAtEnd = true, mayStart = true)
        pay()
    }

    /** The allowance paid before, so what arrives from now on is covered. */
    private suspend fun startPaying() {
        requests.onSynced()
        sut.afterReceive()
    }

    /** The user declines the request that came last, which Paykit keeps to send it later and leaves to them. */
    private suspend fun declineKept() {
        val failure = failure("transport_no_answer")
        whenever(failure.keptBatch()).thenReturn(ByteArray(1))
        whenever(nativeWallet.rejectRequest(any(), anyOrNull())).doSuspendableAnswer {
            received[received.lastIndex] = received.last().copy(manualOnly = true)
            throw WalletException.OutcomeUnknown(failure)
        }
        requests.decline(received.last().id)
    }

    /** The allowance, read as the app reads it, paid before if it was accepted. */
    private suspend fun startPayingUnder(allowance: AllowanceView) {
        allowances = createAllowances { nativeWallet }
        list(allowance)
        startPaying()
    }

    private suspend fun list(allowance: AllowanceView) {
        doReturn(allowanceList(allowance)).whenever(nativeWallet).allowances()
        allowances.refresh()
    }

    /** The user ends the allowance, and Paykit gives no answer. */
    private suspend fun TestScope.endWithoutAnswer() {
        val asked = CompletableDeferred<Unit>()
        onEnd = {
            asked.complete(Unit)
            awaitCancellation()
        }
        backgroundScope.launch { allowances.end(ALLOWANCE).onFailure { asked.completeExceptionally(it) } }
        asked.await()
    }

    private suspend fun restartWithAllowances() {
        allowances = createAllowances { nativeWallet }
        restart()
        allowances.refresh()
    }

    /** The contact asks for more within the limits, which is left to the user. */
    private suspend fun assertNothingIsPaid(seed: Int) {
        nowMs += MINUTE
        val request = receive(seed)
        repeat(2) { sut.afterReceive() }
        assertEquals(emptyList(), paid)
        assertLeftToUser(request)
    }

    private suspend fun restart() {
        running = Running()
        requests.onSynced()
    }

    private fun TestScope.events(from: PaykitAutomaticPayments = sut): List<PaykitAllowanceEvent> {
        val seen = mutableListOf<PaykitAllowanceEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { from.events.collect { seen += it.event } }
        return seen
    }

    private suspend fun shown(key: String) = requests.incomingRequests().single { it.key == key }

    private suspend fun status(key: String) = shown(key).status

    /** The user can pay it, while it is still paid automatically once it can, so it doesn't open on its own. */
    private suspend fun assertAwaited(key: String) {
        val request = shown(key)
        assertEquals(PaykitIncomingRequest.Status.PAYABLE, request.status)
        assertTrue(request.awaitsAutomaticPayment)
    }

    private suspend fun assertPaidByAllowance(key: String) {
        val request = shown(key)
        assertEquals(PaykitIncomingRequest.Status.BEING_PAID, request.status)
        assertTrue(request.awaitsAutomaticPayment)
    }

    private suspend fun assertLeftToUser(key: String) {
        val request = shown(key)
        assertEquals(PaykitIncomingRequest.Status.PAYABLE, request.status)
        assertFalse(request.awaitsAutomaticPayment)
    }

    /** The Allowance leaves the [open] request to the user, and pays one that comes later. */
    private suspend fun assertStartsOver(open: String) {
        nowMs += MINUTE
        sut.afterReceive()
        assertEquals(emptyList(), paid)
        assertLeftToUser(open)

        nowMs += 5 * MINUTE
        val later = receive(2)
        sut.afterReceive()
        assertEquals(listOf(later), paid.map { it.first })
    }

    /** The contact is gone at the look before a read, which has them back. The Allowance is at [lifecycle] by then. */
    private suspend fun assertStartsOverAfterLook(lifecycle: AllowanceStatus) {
        nowMs = 60 * MINUTE
        val accepted = allowance(acceptedAtMs = nowMs)
        entries.value = listOf(accepted.copy(lifecycle = lifecycle))
        startPaying()
        read()
        nowMs += MINUTE
        keptPeer = KeptPeer.NOT_KEPT
        val meanwhile = receiveAsTheyAreBack(accepted)

        assertPaysOnlyLater(meanwhile, later = 2)
    }

    /** Reads the feed, which has the contact back with [accepted] and brings what they asked for meanwhile. */
    private suspend fun receiveAsTheyAreBack(accepted: PaykitAllowance): String {
        var meanwhile: String? = null
        onReceive = {
            nowMs += MINUTE
            meanwhile = receive(1)
            entries.value = listOf(accepted)
            keptPeer = KeptPeer.KEPT
            report()
        }
        requests.receive(nativeWallet)
        onReceive = { report() }
        return checkNotNull(meanwhile)
    }

    /** The Allowance leaves the [earlier] request to the user, and pays the next one, which has the seed [later]. */
    private suspend fun assertPaysOnlyLater(earlier: String, later: Int) {
        sut.afterReceive()
        assertEquals(emptyList(), paid)
        assertLeftToUser(earlier)

        nowMs += MINUTE
        val next = receive(later)
        sut.afterReceive()
        assertEquals(listOf(next), paid.map { it.first })
    }

    /** The user deletes the contact, which is noted before the wallet removes them. */
    private suspend fun deleteContact() {
        deleted = setOf(PAYEE)
        readContacts = { listOf(OTHER_PAYEE) }
        keptPeer = KeptPeer.NOT_KEPT
        sut.afterReceive()
    }

    /** The deleted contact asks for more within the limits, also after a restart. */
    private suspend fun assertNoneOfTheirRequestsIsPaid() {
        assertEquals(KeptPeer.NOT_KEPT, keptPeer)
        val earlier = paid.map { it.first }
        repeat(2) {
            sut.afterReceive()
            nowMs += MINUTE
            val request = receive(10 + it)
            sut.afterReceive()
            assertEquals(earlier, paid.map { (key) -> key })
            assertLeftToUser(request)
            restart()
            read()
        }
    }

    /** Another contact's Allowance starts to pay, so the ones that pay aren't the same any more. */
    private fun changeAllowances() {
        val allowances = entries.value.orEmpty()
        entries.value = allowances + allowance().copy(id = "04%02d".format(allowances.size), counterparty = OTHER_PAYEE)
    }

    private fun receive(
        seed: Int,
        sats: ULong = 1_000uL,
        payee: ByteArray = PAYEE_BYTES,
        amount: Amount = PaykitBitcoin.amount(sats),
        manualOnly: Boolean = false,
        status: OneTimeRequestStatus = OneTimeRequestStatus.OPEN,
        createdAtMs: Long = nowMs,
        isTold: Boolean = true,
        acceptedEndpointIdentifiers: List<String>? = null,
    ): String {
        val id = RequestId(payee, ByteArray(32) { seed.toByte() })
        received += OneTimeRequest(
            id = id,
            record = ByteArray(8),
            amount = amount,
            paymentReference = "note",
            label = null,
            proposalExpiresAtMs = null,
            createdAtMs = createdAtMs.toULong(),
            paymentDeadlineMs = null,
            acceptedEndpointIdentifiers = acceptedEndpointIdentifiers,
            conversion = null,
            metadataJson = null,
            status = status,
            stopReason = null,
            stoppedBy = null,
            held = null,
            manualOnly = manualOnly,
            divergent = false,
            receipt = null,
            allowance = null,
            proofJson = null,
        )
        // What the feed brings expires what the lists last read.
        if (isTold) requests.notifyChanged()
        return PaykitIncomingRequest.key(id)
    }

    // As the payment method and Paykit leave it once the payment went through.
    private fun paidResult(id: RequestId): PaymentResult {
        attempt(id, PaykitMethodAttempt.State.PAID)
        val index = received.indexOfFirst { it.id == id }
        received[index] = received[index].copy(status = OneTimeRequestStatus.PAID, allowance = ALLOWANCE.fromHex())
        return PaymentResult(PaymentDecision.Outcome(PaymentOutcome.Paid(attemptId, "message")), emptyList())
    }

    private fun failedResult(id: RequestId): PaymentResult = failedResult(id, failure = null)

    private fun failedResult(id: RequestId, failure: PaykitPaymentFailure?): PaymentResult {
        attempt(id, PaykitMethodAttempt.State.FAILED, failure = failure)
        return PaymentResult(PaymentDecision.Outcome(PaymentOutcome.Failed(attemptId, "no route")), emptyList())
    }

    /** As by another app of the identity, which starts no review here. Open requests read as blocked meanwhile. */
    private fun setBlocked(isBlocked: Boolean) {
        keptPeer = if (isBlocked) KeptPeer.BLOCKED else KeptPeer.KEPT
        val from = if (isBlocked) OneTimeRequestStatus.OPEN else OneTimeRequestStatus.BLOCKED
        val to = if (isBlocked) OneTimeRequestStatus.BLOCKED else OneTimeRequestStatus.OPEN
        received.replaceAll { if (it.status == from) it.copy(status = to) else it }
        requests.notifyChanged()
    }

    private fun attempt(
        id: RequestId,
        state: PaykitMethodAttempt.State,
        allowance: String? = ALLOWANCE,
        failure: PaykitPaymentFailure? = null,
    ) {
        val attemptId = this.attemptId
        requests.journal.begin(
            PaykitMethodAttempt(
                attemptId = attemptId,
                endpoint = PaykitBitcoin.LIGHTNING_BOLT11,
                payload = "lnbcrt1",
                amountValue = PaykitBitcoin.amount(1_000uL).value,
                rail = PaykitMethodAttempt.Rail.LIGHTNING,
                createdAtMs = 0L,
                state = state,
                paysFor = PaykitIncomingRequest.key(id),
                allowance = allowance,
                failure = failure,
            ),
        )
        payments += mock<PaymentEntry> {
            on { this.attemptId } doReturn attemptId
            on { payee } doReturn id.payee
            on { requestHash } doReturn id.requestHash
        }
    }

    private fun refused(error: WalletException) = PaymentResult(PaymentDecision.Error(error), emptyList())

    private fun failure(code: String, refusal: PaymentRefusal? = null) = mock<WalletFailure> {
        on { code() } doReturn code
        on { refusal() } doReturn refusal
    }

    private fun refusal(kind: RefusalKind, attempted: PaymentRefusal? = null) = mock<PaymentRefusal> {
        on { kind() } doReturn kind
        on { attemptedFailure() } doReturn attempted
    }

    private fun allowance(
        isPaused: Boolean = false,
        acceptedAtMs: Long? = 1L,
        paidSats: ULong? = 0uL,
        unfinishedSats: ULong = 0uL,
    ) = PaykitAllowance(
        id = ALLOWANCE,
        counterparty = PAYEE,
        role = PaykitAllowance.Role.ALLOWER,
        lifecycle = AllowanceStatus.ACCEPTED,
        isProposedByMe = true,
        acceptedAtMs = acceptedAtMs,
        perPaymentMaxSats = PER_PAYMENT,
        monthlyLimitSats = 50_000uL,
        paidSats = paidSats,
        unfinishedSats = unfinishedSats,
        isPaused = isPaused,
        isReadyToPay = true,
    )

    private fun view() = AllowanceView(
        record = ALLOWANCE.fromHex(),
        counterparty = PAYEE_BYTES,
        allowanceId = "id",
        role = AllowanceRole.ALLOWER,
        proposedHere = true,
        terms = PaykitWalletAllowances.terms(PER_PAYMENT, monthlySats = 50_000uL),
        acceptanceCreatedAtMs = 1uL,
        status = AllowanceStatus.ACCEPTED,
        endNotRecorded = false,
        executorAppId = null,
        consented = true,
        confirmationNeeded = false,
        hold = mock(),
        resumeNeeded = false,
        blocked = null,
        totals = AllowanceTotals(paid = PaykitBitcoin.amount(0uL), reserved = PaykitBitcoin.amount(0uL)),
    )

    private val destination = PaykitDestination(
        appId = "aa",
        endpoint = PaykitBitcoin.LIGHTNING_BOLT11,
        payload = "lnbcrt1",
        payloadHash = "bb",
        amount = PaykitBitcoin.amount(1_000uL),
    )

    private fun createAllowances(
        storeWrites: () -> Long = AtomicLong()::incrementAndGet,
        wallet: () -> NativeWallet?,
    ) = PaykitWalletAllowances(
        wallet = wallet,
        journal = journal,
        walletBackup = PaykitWalletBackupStore(memoryKeychain(), Json),
        ioDispatcher = Dispatchers.Unconfined,
        isEnabled = isEnabled,
        onEnding = { requests.closeAllowance(it) },
        storeWrites = storeWrites,
    )

    private fun createSut(
        lightning: PaykitAutomaticPayments.PayingWallet = payingWallet,
        isEnabled: Flow<Boolean> = this.isEnabled,
        isAppOnScreen: Flow<Boolean> = this.isAppOnScreen,
        contactsNow: suspend (NativeWallet) -> List<String> = { readContacts() },
    ) = PaykitAutomaticPayments(
        wallet = { openWallet() },
        requests = { requests },
        allowances = allowances,
        journal = journal,
        lightning = lightning,
        ioDispatcher = ioDispatcher,
        isEnabled = isEnabled,
        enabledAtMs = enabledAtMs,
        isReconciled = { isReconciled },
        lookUpPayments = {
            lookUps++
            if (onLookUp()) PaykitUncertainPayments(uncertain, wholeReads = 0L) else null
        },
        hasUnjudgedMessage = { _, payee ->
            onUnjudgedAsked()
            PubkyPublicKeyFormat.fromBytes(payee) in unjudged
        },
        isAppOnScreen = isAppOnScreen,
        isSessionRefused = { isSessionRefused },
        deletedContacts = { deleted },
        contactsNow = contactsNow,
        hasPendingRemoval = { isRemovalPending },
        isBeingDeleted = { it == leaving },
        checks = { checks() },
        isOpenHere = { isOpenAside || it === openWallet() },
        signIn = { signIn },
        clock = clock,
        allowanceUsage = { wallet, id ->
            allowanceUsageReads++
            allowanceUsage(wallet, id)
        },
        insufficientBalanceNotifications = insufficientNotifications,
        notificationsAllowed = notificationsAllowed,
        storeBackups = noticeBackups,
    )

    /** As the app makes it. */
    /** A Lightning wallet whose [spark] pays beside the node, and with [paysAlone] before it runs. */
    private fun lightning(
        node: StateFlow<LightningState>,
        spark: StateFlow<ULong>,
        paysAlone: Boolean = true,
        sparkChanges: Flow<Unit> = merge(node.map {}, spark.map {}),
        isNodeRunning: () -> Boolean = { node.value.nodeLifecycleState.isRunning() },
        awaitBalance: suspend () -> Unit = {},
        covers: (ULong) -> Boolean = { true },
    ): LightningRepo = mock {
        onBlocking { awaitSparkBalanceAfterSend() } doSuspendableAnswer { awaitBalance() }
        on { lightningState } doReturn node
        on { canSend(any()) } doAnswer { covers(it.getArgument<Long>(0).toULong()) }
        on { sparkAloneChanges } doReturn sparkChanges
        // As a Long, which an unsigned number is to the mock.
        on { sparkPayableSats(any()) }.thenAnswer {
            val canPay = it.getArgument<Boolean>(0) || paysAlone && !isNodeRunning()
            (if (canPay) spark.value else 0uL).toLong()
        }
        on { canPayWithSparkAlone(any(), anyOrNull()) } doAnswer {
            paysAlone && !isNodeRunning() && spark.value >= it.getArgument<Long>(0).toULong()
        }
    }

    private fun createInjected(
        contactLists: PaykitContactLists = mock(),
        leftRecords: PaykitLeftRecords = mock(),
        node: MutableStateFlow<LightningState> =
            MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running)),
        spark: MutableStateFlow<ULong> = MutableStateFlow(0uL),
        paysAlone: Boolean = true,
        awaitBalance: suspend () -> Unit = {},
        covers: (ULong) -> Boolean = { true },
        stored: () -> PubkyStoreData = { PubkyStoreData() },
    ): PaykitAutomaticPayments {
        val lightning = lightning(node, spark, paysAlone, awaitBalance = awaitBalance, covers = covers)
        return PaykitAutomaticPayments(
            walletService = Lazy {
                mock {
                    on { allowanceWallet } doAnswer { nativeWallet.takeIf { isInUse } }
                    on { isOpenHere(any()) } doReturn true
                    on { isReconciled(any()) } doReturn true
                    onBlocking { mayBeSessionRefused() } doSuspendableAnswer { isSessionRefused }
                    onBlocking { warnedPayments() } doSuspendableAnswer {
                        leftRecords.paymentChecks(nativeWallet.identity())
                    }
                }
            },
            requests = Lazy { requests },
            allowances = allowances,
            journal = journal,
            lightningRepo = Lazy { lightning },
            transferRepo = Lazy { mock { on { activeTransfers } doReturn flowOf(emptyList()) } },
            sparkExitRepo = Lazy { mock { on { state } doReturn MutableStateFlow(SparkExitState()) } },
            settingsStore = mock {
                on { areAllowancesEnabled } doReturn isEnabled
                on { allowancesEnabledAtMs } doReturn enabledAtMs
                on { data } doReturn flowOf(SettingsData())
            },
            pubkyStore = mock { on { data } doAnswer { flowOf(stored()) } },
            contactLists = Lazy { contactLists },
            requestNotifications = mock(),
            storeBackups = mock(),
            ioDispatcher = ioDispatcher,
        )
    }

    @Test
    fun `confirmed insufficient balance posts once across repeated passes and restart, and clears when funded`() =
        runTest {
            startPaying()
            payingWallet.funds = 200uL
            payingWallet.confirmedInsufficient = true
            nowMs += MINUTE
            val key = receive(seed = 201, sats = 1_000uL)

            sut.afterReceive()
            assertEquals(1, allowanceUsageReads)
            assertEquals(listOf(key), insufficientNotifications.postedCalls)
            assertEquals(setOf(key), insufficientNotifications.active)
            assertEquals(emptyList(), paid)

            // Repeated pass and restart do not duplicate the notice.
            sut.afterReceive()
            restart()
            read()
            sut.afterReceive()
            assertEquals(listOf(key), insufficientNotifications.postedCalls)
            assertEquals(setOf(key), insufficientNotifications.active)

            // Funding clears the stale notice and allows automatic payment.
            payingWallet.funds = 5_000uL
            payingWallet.confirmedInsufficient = false
            sut.afterReceive()
            assertEquals(listOf(key), paid.map { it.first })
            assertTrue(insufficientNotifications.active.isEmpty())
        }

    @Test
    fun `unconfirmed shortfall, pending state, non-lightning request, or opt-out never posts insufficient balance`() =
        runTest {
            startPaying()
            payingWallet.funds = 200uL
            payingWallet.confirmedInsufficient = false
            nowMs += MINUTE
            val unsettled = receive(seed = 202, sats = 1_000uL)
            sut.afterReceive()
            assertEquals(0, allowanceUsageReads)
            assertTrue(insufficientNotifications.postedCalls.isEmpty())

            // Non-Lightning-only and explicit empty accepted endpoints must not notify insufficient Lightning balance.
            payingWallet.confirmedInsufficient = true
            received.clear()
            receive(seed = 203, sats = 1_000uL, acceptedEndpointIdentifiers = listOf("btc-bitcoin-p2wpkh"))
            sut.afterReceive()
            assertTrue(insufficientNotifications.postedCalls.isEmpty())

            received.clear()
            receive(seed = 213, sats = 1_000uL, acceptedEndpointIdentifiers = emptyList())
            sut.afterReceive()
            assertTrue(insufficientNotifications.postedCalls.isEmpty())

            // Pending / warned payment state must not notify insufficient balance.
            received.clear()
            val pending = receive(seed = 204, sats = 1_000uL)
            checks = {
                listOf(
                    PaykitPaymentCheck(
                        attemptId = "open",
                        requestHash = received.single().id.requestHash.toHex(),
                    ),
                )
            }
            sut.afterReceive()
            assertTrue(insufficientNotifications.postedCalls.isEmpty())
            checks = { emptyList() }

            // Opted-out notifications must stay silent and skip reconcileAllowance durable ledger checks.
            insufficientNotifications.allowed = false
            received.clear()
            receive(seed = 205, sats = 1_000uL)
            sut.afterReceive()
            assertTrue(insufficientNotifications.postedCalls.isEmpty())
            assertEquals(0, allowanceUsageReads)
            assertTrue(unsettled != pending)
        }

    @Test
    fun `monthly cap check via reconcileAllowance suppresses over-cap or unknown and allows confirmed room`() =
        runTest {
            startPaying()
            payingWallet.funds = 200uL
            payingWallet.confirmedInsufficient = true
            // Even when display paidSats is 0 (e.g. failed attempts consumed the cap), reconcileAllowance decides.
            entries.value = listOf(allowance(paidSats = 0uL))
            nowMs += MINUTE
            val key = receive(seed = 206, sats = 1_000uL)

            // Unknown usage (null) fails closed.
            allowanceUsage = { _, _ -> null }
            sut.afterReceive()
            assertTrue(insufficientNotifications.postedCalls.isEmpty())

            // Current-period spend already at monthly cap -> not waiting for funds.
            var overLimitCalls = 0
            allowanceUsage = { _, _ ->
                overLimitCalls++
                AllowanceUsage(
                    lifetime = "0.00060000",
                    periods = listOf(AllowancePeriodUsage(amount = "0.00049500", count = 5uL)),
                    reserved = 0uL,
                    spent = 5uL,
                    released = 0uL,
                )
            }
            sut.afterReceive()
            assertTrue(insufficientNotifications.postedCalls.isEmpty())

            sut.afterReceive()
            assertEquals(1, overLimitCalls, "Do not queue another wallet call for the same over-limit request")

            // Changed usage invalidates the previous refusal. Recheck instead of using the display total.
            entries.value = listOf(allowance(paidSats = 500uL))
            var reconcileCalls = 0
            allowanceUsage = { _, _ ->
                reconcileCalls++
                AllowanceUsage(
                    lifetime = "0.00060000",
                    periods = listOf(AllowancePeriodUsage(amount = "0.00010000", count = 1uL)),
                    reserved = 0uL,
                    spent = 1uL,
                    released = 0uL,
                )
            }
            sut.afterReceive()
            assertEquals(listOf(key), insufficientNotifications.postedCalls)
            // Subsequent pass skips redundant reconcileAllowance calls for already-notified request.
            sut.afterReceive()
            assertEquals(1, reconcileCalls)
        }

    @Test
    fun `a covered request loses its notice on verified loss of consent or monthly room`() = runTest {
        startPaying()
        payingWallet.funds = 200uL
        payingWallet.confirmedInsufficient = true
        val eligible = allowance()
        val changed = listOf(
            eligible.copy(isReadyToPay = false),
            eligible.copy(isPaused = true),
            eligible.copy(paidSats = 49_500uL),
        )
        val unused = allowanceUsage
        for ((index, next) in changed.withIndex()) {
            received.clear()
            entries.value = listOf(eligible)
            allowanceUsage = unused
            nowMs += MINUTE
            val key = receive(seed = 245 + index, sats = 1_000uL)
            sut.afterReceive()
            assertEquals(setOf(key), insufficientNotifications.active)

            entries.value = listOf(next)
            if (next.isReadyToPay) {
                allowanceUsage = { _, _ ->
                    AllowanceUsage(
                        lifetime = "0.00049500",
                        periods = listOf(AllowancePeriodUsage(amount = "0.00049500", count = 1uL)),
                        reserved = 0uL,
                        spent = 1uL,
                        released = 0uL,
                    )
                }
            }
            sut.checkInsufficientBalanceNotices()
            assertTrue(insufficientNotifications.active.isEmpty())
            entries.value = listOf(eligible)
            allowanceUsage = unused
            sut.checkInsufficientBalanceNotices()
            assertEquals(1, insufficientNotifications.postedCalls.count { it == key })
        }
        assertTrue(paid.isEmpty())
    }

    @Test
    fun `unknown coverage, usage or funding preserves an alert until funds settle`() = runTest {
        startPaying()
        nowMs += MINUTE
        payingWallet.funds = 200uL
        payingWallet.confirmedInsufficient = true
        val key = receive(seed = 249)
        insufficientNotifications.onPost = { payingWallet.railsSettled = false }
        sut.afterReceive()
        assertEquals(setOf(key), insufficientNotifications.active)

        val eligible = allowance()
        isListWhole = false
        entries.value = listOf(eligible.copy(isReadyToPay = false))
        sut.checkInsufficientBalanceNotices()
        assertEquals(setOf(key), insufficientNotifications.active)

        isListWhole = true
        payingWallet.railsSettled = true
        entries.value = listOf(eligible.copy(isReadyToPay = false, paidSats = null))
        sut.checkInsufficientBalanceNotices()
        assertEquals(setOf(key), insufficientNotifications.active)

        entries.value = listOf(eligible.copy(paidSats = 500uL))
        allowanceUsage = { _, _ -> null }
        sut.checkInsufficientBalanceNotices()
        assertEquals(2, allowanceUsageReads)
        assertEquals(setOf(key), insufficientNotifications.active)

        payingWallet.funds = 5_000uL
        payingWallet.railsSettled = false
        sut.checkInsufficientBalanceNotices()
        assertEquals(setOf(key), insufficientNotifications.active)
        payingWallet.railsSettled = true
        sut.checkInsufficientBalanceNotices()
        assertTrue(insufficientNotifications.active.isEmpty())
        assertEquals(listOf(key), insufficientNotifications.postedCalls)
        assertTrue(paid.isEmpty())
    }

    @Test
    fun `a blocked request loses its notice with another allowance or none left`() = runTest {
        val other = allowance().copy(id = "0404", counterparty = OTHER_PAYEE)
        entries.value = listOf(allowance(), other)
        startPaying()
        nowMs += MINUTE
        payingWallet.funds = 200uL
        payingWallet.confirmedInsufficient = true
        val first = receive(251)
        val second = receive(252, payee = OTHER_PAYEE_BYTES)
        sut.afterReceive()
        assertEquals(setOf(first, second), insufficientNotifications.active)

        received[0] = received[0].copy(status = OneTimeRequestStatus.BLOCKED)
        entries.value = listOf(other)
        requests.notifyChanged()
        sut.checkInsufficientBalanceNotices()
        assertEquals(setOf(second), insufficientNotifications.active)

        received[1] = received[1].copy(status = OneTimeRequestStatus.BLOCKED)
        entries.value = emptyList()
        requests.notifyChanged()
        sut.checkInsufficientBalanceNotices()
        assertTrue(insufficientNotifications.active.isEmpty())
        assertTrue(paid.isEmpty())
    }

    @Test
    fun `a block during posting retracts the notice without forgetting delivery`() = runTest {
        startPaying()
        nowMs += MINUTE
        payingWallet.funds = 200uL
        payingWallet.confirmedInsufficient = true
        val key = receive(253)
        insufficientNotifications.onPost = { setBlocked(true) }
        sut.afterReceive()
        assertEquals(listOf(key), insufficientNotifications.postedCalls)
        assertTrue(insufficientNotifications.active.isEmpty())
        assertTrue(key in journal.read().insufficientBalanceNotified)
        assertTrue(paid.isEmpty())
    }

    @Test
    fun `a manual handoff keeps a notice only for a balance refusal or an unknown attempt`() = runTest {
        val other = allowance().copy(id = "0404")
        entries.value = listOf(allowance(), other)
        startPaying()
        nowMs += MINUTE
        payingWallet.funds = 200uL
        payingWallet.confirmedInsufficient = true
        val untouched = receive(301)
        val route = receive(302)
        val short = receive(303)
        sut.afterReceive()
        val keys = setOf(untouched, route, short)
        assertEquals(keys, insufficientNotifications.active)
        keys.forEach { sut.leaveToUser(it) { true } }
        attemptId = "no-route"
        failedResult(received[1].id)
        attemptId = "short"
        failedResult(received[2].id, failure = PaykitPaymentFailure.BALANCE_TOO_LOW)
        val saved = file("journal").readBytes()
        file("journal").writeText("{")
        sut.checkInsufficientBalanceNotices()
        assertEquals(keys, insufficientNotifications.active)

        file("journal").writeBytes(saved)
        sut.checkInsufficientBalanceNotices()
        assertEquals(setOf(short), insufficientNotifications.active)
        entries.value = listOf(other)
        sut.checkInsufficientBalanceNotices()
        assertTrue(insufficientNotifications.active.isEmpty())
        assertTrue(paid.isEmpty())
    }

    @Test
    fun `a fee shortage can wait for a Spark sync after a payment screen closes`() = runTest {
        startPaying()
        nowMs += MINUTE
        payingWallet.funds = 1_000uL
        payingWallet.confirmedInsufficient = true
        val synced = CompletableDeferred<Unit>()
        var waiting = false
        payingWallet.waitingForSync = flow {
            waiting = true
            synced.await()
            emit(true)
        }
        val closed = CompletableDeferred<Unit>()
        whenever(noticeBackups.hasPayScreen).thenAnswer { !closed.isCompleted }
        whenever(noticeBackups.awaitPayScreenClosed()).doSuspendableAnswer { closed.await() }
        val key = receive(seed = 310, sats = 1_000uL)
        pay = { failedResult(it, failure = PaykitPaymentFailure.BALANCE_TOO_LOW) }
        sut.afterReceive()
        closed.complete(Unit)
        runCurrent()
        assertTrue(waiting)
        assertTrue(insufficientNotifications.postedCalls.isEmpty())
        payingWallet.waitingForSync = null
        synced.complete(Unit)
        sut.awaitInsufficientBalanceNotices()
        assertEquals(listOf(key), insufficientNotifications.postedCalls)
        assertEquals(1, paid.size)
    }

    @Test
    fun `a fee refusal waits for the pay screen and checks once without another payment`() = runTest {
        startPaying()
        nowMs += MINUTE
        payingWallet.funds = 1_000uL
        payingWallet.confirmedInsufficient = true
        val closed = CompletableDeferred<Unit>()
        whenever(noticeBackups.hasPayScreen).thenAnswer { !closed.isCompleted }
        whenever(noticeBackups.awaitPayScreenClosed()).doSuspendableAnswer { closed.await() }
        val key = receive(seed = 308, sats = 1_000uL)
        pay = { failedResult(it, failure = PaykitPaymentFailure.BALANCE_TOO_LOW) }
        sut.afterReceive()
        assertLeftToUser(key)
        sut.checkInsufficientBalanceNotices()
        assertTrue(insufficientNotifications.postedCalls.isEmpty())
        closed.complete(Unit)
        sut.awaitInsufficientBalanceNotices()
        assertEquals(listOf(key), insufficientNotifications.postedCalls)
        assertEquals(1, paid.size)
        verify(noticeBackups).awaitPayScreenClosed()
    }

    @Test
    fun `an unfinished payment can also be holding monthly room`() = runTest {
        startPaying()
        nowMs += MINUTE
        payingWallet.funds = 200uL
        payingWallet.confirmedInsufficient = true
        val key = receive(309)
        val free = allowanceUsage
        entries.value = listOf(allowance(unfinishedSats = 100uL))
        sut.afterReceive()
        assertTrue(insufficientNotifications.postedCalls.isEmpty())
        entries.value = listOf(allowance())
        allowanceUsage = { wallet, id -> free(wallet, id)?.copy(reserved = 1uL) }
        sut.checkInsufficientBalanceNotices()
        assertTrue(insufficientNotifications.postedCalls.isEmpty())
        allowanceUsage = free
        sut.checkInsufficientBalanceNotices()
        assertEquals(listOf(key), insufficientNotifications.postedCalls)
        assertTrue(paid.isEmpty())
    }

    @Test
    fun `usage waits for payment screens and marks a possibly updated ledger for backup`() = runTest {
        startPaying()
        nowMs += MINUTE
        payingWallet.funds = 200uL
        payingWallet.confirmedInsufficient = true
        val key = receive(304)
        val closed = CompletableDeferred<Unit>()
        whenever(noticeBackups.hasPayScreen).thenAnswer { !closed.isCompleted }
        whenever(noticeBackups.awaitPayScreenClosed()).doSuspendableAnswer { closed.await() }
        sut.afterReceive()
        assertEquals(0, allowanceUsageReads)
        verify(noticeBackups, never()).onChanged()
        sut.setOpenRequest("another")
        closed.complete(Unit)
        sut.checkInsufficientBalanceNotices()
        assertEquals(0, allowanceUsageReads)

        requests.expectAutomaticPayment()
        sut.setOpenRequest(null)
        sut.checkInsufficientBalanceNotices()
        assertEquals(0, allowanceUsageReads)
        val allowed = allowanceUsage
        allowanceUsage = { _, _ -> error("no reply") }
        requests.endAutomaticPayment()
        sut.awaitInsufficientBalanceNotices()
        verify(noticeBackups).onChanged()
        assertTrue(insufficientNotifications.active.isEmpty())
        allowanceUsage = allowed
        sut.checkInsufficientBalanceNotices()
        verify(noticeBackups, times(2)).onChanged()
        assertEquals(setOf(key), insufficientNotifications.active)
        assertTrue(paid.isEmpty())
    }

    @Test
    fun `payment uncertainty preserves the notice until the request ends`() = runTest {
        startPaying()
        nowMs += MINUTE
        payingWallet.funds = 200uL
        payingWallet.confirmedInsufficient = true
        val key = receive(seed = 250)
        sut.afterReceive()
        checks = { error("check unavailable") }
        sut.checkInsufficientBalanceNotices()
        assertEquals(setOf(key), insufficientNotifications.active)
        checks = { emptyList() }
        received[0] = received[0].copy(status = OneTimeRequestStatus.BEING_PAID_HERE)
        requests.notifyChanged()
        sut.checkInsufficientBalanceNotices()
        assertEquals(setOf(key), insufficientNotifications.active)
        received[0] = received[0].copy(status = OneTimeRequestStatus.REJECTED)
        requests.notifyChanged()
        sut.checkInsufficientBalanceNotices()
        assertTrue(insufficientNotifications.active.isEmpty())
        assertEquals(listOf(key), insufficientNotifications.postedCalls)
        assertTrue(paid.isEmpty())
    }

    @Test
    fun `a 571 sat request with five more sats available covers the largest allowed whole sat fee`() = runTest {
        startPaying()
        payingWallet.confirmedInsufficient = true
        payingWallet.funds = 571uL
        pay = { failedResult(it, failure = PaykitPaymentFailure.BALANCE_TOO_LOW) }
        nowMs += MINUTE
        val key = receive(seed = 248, sats = 571uL)
        sut.afterReceive()
        assertEquals(5_710uL, paid.single().third?.lightningFeeCapMsats)
        assertEquals(setOf(key), insufficientNotifications.active)

        payingWallet.funds = 576uL
        sut.checkInsufficientBalanceNotices()
        assertTrue(insufficientNotifications.active.isEmpty())
        assertEquals(listOf(key), insufficientNotifications.postedCalls)
        assertEquals(listOf(key), paid.map { it.first })
    }

    @Test
    fun `generic LEFT_TO_USER never posts insufficient balance, while typed BALANCE_TOO_LOW posts once and clears`() =
        runTest {
            startPaying()
            payingWallet.funds = 1_000uL
            nowMs += MINUTE
            val routeFailed = receive(seed = 207, sats = 1_000uL)
            pay = { failedResult(it, failure = PaykitPaymentFailure.ROUTE_NOT_FOUND) }
            sut.afterReceive()
            assertLeftToUser(routeFailed)
            assertTrue(insufficientNotifications.postedCalls.isEmpty())

            // Typed BALANCE_TOO_LOW while rails are unsettled (reconnecting channel or active transfer) stays silent.
            nowMs += MINUTE
            attemptId = "attempt-unsettled"
            payingWallet.confirmedInsufficient = true
            payingWallet.railsSettled = false
            val unsettledFeeShort = receive(seed = 214, sats = 1_000uL)
            pay = { failedResult(it, failure = PaykitPaymentFailure.BALANCE_TOO_LOW) }
            sut.afterReceive()
            assertLeftToUser(unsettledFeeShort)
            assertEquals(0, allowanceUsageReads)
            assertTrue(insufficientNotifications.postedCalls.isEmpty())
            payingWallet.railsSettled = true

            // Typed BALANCE_TOO_LOW fails closed when warnedPayments cannot be read (throws -> null) after attempt.
            nowMs += MINUTE
            attemptId = "attempt-unknown-warnings"
            val unknownWarnings = receive(seed = 215, sats = 1_000uL)
            pay = { id ->
                val result = failedResult(id, failure = PaykitPaymentFailure.BALANCE_TOO_LOW)
                checks = { error("checks unavailable") }
                result
            }
            sut.afterReceive()
            assertLeftToUser(unknownWarnings)
            assertTrue(insufficientNotifications.postedCalls.isEmpty())
            checks = { emptyList() }

            // Typed BALANCE_TOO_LOW does not post when fresh request became HELD or manualOnly, or funds arrived.
            nowMs += MINUTE
            attemptId = "attempt-became-held"
            val becameHeld = receive(seed = 216, sats = 1_000uL)
            pay = { id ->
                val result = failedResult(id, failure = PaykitPaymentFailure.BALANCE_TOO_LOW)
                val idx = received.indexOfFirst { it.id == id }
                received[idx] = received[idx].copy(held = refusal(RefusalKind.AttemptFailed))
                requests.notifyChanged()
                result
            }
            sut.afterReceive()
            assertLeftToUser(becameHeld)
            assertTrue(insufficientNotifications.postedCalls.isEmpty())

            nowMs += MINUTE
            attemptId = "attempt-funds-arrived"
            val fundsArrived = receive(seed = 217, sats = 1_000uL)
            pay = { id ->
                val result = failedResult(id, failure = PaykitPaymentFailure.BALANCE_TOO_LOW)
                payingWallet.funds = 2_000uL
                result
            }
            sut.afterReceive()
            assertLeftToUser(fundsArrived)
            assertTrue(insufficientNotifications.postedCalls.isEmpty())
            payingWallet.funds = 1_000uL

            nowMs += MINUTE
            attemptId = "attempt-low"
            val feeShort = receive(seed = 208, sats = 1_000uL)
            pay = { failedResult(it, failure = PaykitPaymentFailure.BALANCE_TOO_LOW) }
            sut.afterReceive()
            assertLeftToUser(feeShort)
            assertEquals(1, allowanceUsageReads)
            assertEquals(listOf(feeShort), insufficientNotifications.postedCalls)
            assertEquals(setOf(feeShort), insufficientNotifications.active)

            // Still at 1_000 sats (not enough for 1_000 + fee cap): next pass keeps the alert without duplicating.
            sut.afterReceive()
            assertEquals(listOf(feeShort), insufficientNotifications.postedCalls)
            assertEquals(setOf(feeShort), insufficientNotifications.active)

            // Funding above request + fee cap clears the alert.
            payingWallet.funds = 2_000uL
            sut.afterReceive()
            assertTrue(insufficientNotifications.active.isEmpty())
        }

    @Test
    fun `resolved request, disabled allowances, and opening sheet clear stale insufficient balance notice`() = runTest {
        startPaying()
        payingWallet.funds = 200uL
        payingWallet.confirmedInsufficient = true
        nowMs += MINUTE
        val first = receive(seed = 209, sats = 1_000uL)
        sut.afterReceive()
        assertEquals(setOf(first), insufficientNotifications.active)

        // Resolved (expired) clears alert and prunes persisted key.
        received[0] = received[0].copy(status = OneTimeRequestStatus.EXPIRED)
        requests.notifyChanged()
        sut.afterReceive()
        assertTrue(insufficientNotifications.active.isEmpty())
        assertFalse(first in journal.read().insufficientBalanceNotified)

        // Turning allowances off clears active alert.
        nowMs += MINUTE
        val second = receive(seed = 210, sats = 1_000uL)
        sut.afterReceive()
        assertEquals(setOf(second), insufficientNotifications.active)
        isEnabled.value = false
        sut.afterReceive()
        assertTrue(insufficientNotifications.active.isEmpty())

        // Opening the request sheet clears active alert immediately (restart allowance first after re-enabling).
        isEnabled.value = true
        sut.afterReceive()
        nowMs += MINUTE
        val third = receive(seed = 211, sats = 1_000uL)
        sut.afterReceive()
        assertEquals(setOf(third), insufficientNotifications.active)
        sut.setOpenRequest(third)
        assertTrue(insufficientNotifications.active.isEmpty())
    }

    @Test
    fun `LightningPayingWallet fails closed when a transfer to spending is active`() = runTest {
        val repo = mock<LightningRepo> {
            on { areSpendingRailsSettled() } doReturn true
            on { isSpendingBalanceConfirmedShort(1_000uL) } doReturn true
        }
        val activeToSpending = mock<TransferEntity> {
            on { type } doReturn TransferType.TO_SPENDING
        }
        val transfers = MutableStateFlow(listOf(activeToSpending))
        val transferRepo = mock<TransferRepo> {
            on { activeTransfers } doReturn transfers
        }
        val wallet = PaykitAutomaticPayments.LightningPayingWallet(Lazy { repo }, Lazy { transferRepo })

        assertFalse(wallet.areSpendingRailsSettled())
        assertFalse(wallet.isConfirmedInsufficient(1_000uL))

        transfers.value = emptyList()
        assertTrue(wallet.areSpendingRailsSettled())
        assertTrue(wallet.isConfirmedInsufficient(1_000uL))
    }

    @Test
    fun `a spark exit holds payments back only until it ends, though its transfer stays open`() = runTest {
        val repo = mock<LightningRepo> { on { areSpendingRailsSettled() } doReturn true }
        val record = SparkExitFixtures.record(SparkExitRecord.Phase.Running)
        val transfer = mock<TransferEntity> {
            on { id } doReturn requireNotNull(record.transferId)
            on { type } doReturn TransferType.SPARK_EXIT
        }
        val transferRepo = mock<TransferRepo> { on { activeTransfers } doReturn flowOf(listOf(transfer)) }
        val exitState = MutableStateFlow(SparkExitState(record = record))
        val exits = mock<SparkExitRepo> { on { state } doReturn exitState }
        whenever(exits.load(anyOrNull())).thenReturn(Result.success(record))
        val wallet = PaykitAutomaticPayments.LightningPayingWallet(
            Lazy { repo },
            Lazy { transferRepo },
            Lazy { exits },
        )
        assertFalse(wallet.areSpendingRailsSettled())

        exitState.value = SparkExitState(record = record.copy(phase = SparkExitRecord.Phase.Done))
        assertTrue(wallet.areSpendingRailsSettled())
    }

    @Test
    fun `a pending force close holds the notice and its end has it checked again`() = runTest {
        val repo = lightning(MutableStateFlow(LightningState()), MutableStateFlow(0uL))
        whenever(repo.areSpendingRailsSettled()).thenReturn(true)
        whenever(repo.isSpendingBalanceConfirmedShort(1_000uL)).thenReturn(true)
        val closing = mock<TransferEntity> { on { type } doReturn TransferType.FORCE_CLOSE }
        val transfers = MutableStateFlow(listOf(closing))
        val transferRepo = mock<TransferRepo> { on { activeTransfers } doReturn transfers }
        val wallet = PaykitAutomaticPayments.LightningPayingWallet(Lazy { repo }, Lazy { transferRepo })
        var checks = 0
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { wallet.balanceSettled.collect { checks++ } }
        runCurrent()
        val before = checks

        assertFalse(wallet.areSpendingRailsSettled())
        assertFalse(wallet.isConfirmedInsufficient(1_000uL))
        transfers.value = emptyList()
        runCurrent()

        assertEquals(before + 1, checks)
        assertTrue(wallet.isConfirmedInsufficient(1_000uL))
    }

    @Test
    fun `a failed read of the notification setting is no opt-out`() = runTest {
        val settingsStore = mock<SettingsStore> { on { data } doReturn flow { throw IOException("unreadable") } }
        val notifications = mock<PaykitRequestNotifications> { on { areSystemNotificationsEnabled() } doReturn true }
        val live = PaykitAutomaticPayments.InsufficientBalanceNotifications.Live(settingsStore, notifications)

        assertFailsWith<IOException> { live.isAllowed() }
    }

    @Test
    fun `a Spark balance of exactly the amount and the fee cap raises no notice and clears one`() = runTest {
        startPaying()
        payingWallet.confirmedInsufficient = true
        payingWallet.funds = 1_007uL
        payingWallet.sparkBalance = 1_009uL
        pay = { failedResult(it, failure = PaykitPaymentFailure.BALANCE_TOO_LOW) }
        nowMs += MINUTE
        val short = receive(seed = 313, sats = 1_000uL)
        sut.afterReceive()
        assertEquals(setOf(short), insufficientNotifications.active)

        payingWallet.sparkBalance = 1_010uL
        sut.checkInsufficientBalanceNotices()
        assertTrue(insufficientNotifications.active.isEmpty())

        nowMs += MINUTE
        receive(seed = 314, sats = 1_000uL)
        sut.afterReceive()
        assertEquals(listOf(short), insufficientNotifications.postedCalls)
        assertEquals(2, paid.size)
    }

    @Test
    fun `a 20 sat request may pay 5 sats in fees, so it is short until Spark holds both`() = runTest {
        startPaying()
        payingWallet.confirmedInsufficient = true
        payingWallet.funds = 20uL
        payingWallet.sparkBalance = 24uL
        pay = { failedResult(it, failure = PaykitPaymentFailure.BALANCE_TOO_LOW) }
        nowMs += MINUTE
        val key = receive(seed = 315, sats = 20uL)
        sut.afterReceive()
        sut.checkInsufficientBalanceNotices()

        assertEquals(5_000uL, paid.single().third?.lightningFeeCapMsats)
        assertEquals(setOf(key), insufficientNotifications.active)

        payingWallet.sparkBalance = 25uL
        sut.checkInsufficientBalanceNotices()
        assertTrue(insufficientNotifications.active.isEmpty())
    }

    @Test
    fun `a Spark balance that rises while it sends no more has the notice checked again`() = runTest {
        startPaying()
        payingWallet.confirmedInsufficient = true
        payingWallet.funds = 1_200uL
        pay = { failedResult(it, failure = PaykitPaymentFailure.BALANCE_TOO_LOW) }
        nowMs += MINUTE
        val key = receive(seed = 316, sats = 1_193uL)
        sut.afterReceive()
        assertEquals(setOf(key), insufficientNotifications.active)

        val balance = MutableStateFlow(1_203uL)
        val repo = lightning(
            node = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running)),
            spark = MutableStateFlow(1_200uL),
            sparkChanges = balance.map {},
            covers = { it <= 1_200uL },
        )
        whenever(repo.isSparkBalanceSettled).thenReturn(true)
        whenever(repo.areSpendingRailsSettled()).thenReturn(true)
        whenever(repo.isSpendingBalanceConfirmedShort(1_204uL)).thenReturn(true)
        // As a Long, which an unsigned number is to the mock.
        whenever(repo.sparkSpendingSats).thenAnswer { balance.value.toLong() }
        whenever(repo.isCoveredBySparkBalance(1_204uL)).thenAnswer { balance.value >= 1_204uL }
        val transferRepo = mock<TransferRepo> { on { activeTransfers } doReturn MutableStateFlow(emptyList()) }
        val wallet = PaykitAutomaticPayments.LightningPayingWallet(Lazy { repo }, Lazy { transferRepo })
        val watching = createSut(lightning = wallet)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { watching.follow() }
        runCurrent()
        assertEquals(setOf(key), insufficientNotifications.active)

        balance.value = 1_204uL
        runCurrent()

        assertTrue(insufficientNotifications.active.isEmpty())
        assertEquals(1, paid.size)
    }

    @Test
    fun `a payment that starts during a check has the notice checked again after it`() = runTest {
        startPaying()
        payingWallet.confirmedInsufficient = true
        payingWallet.funds = 200uL
        nowMs += MINUTE
        val key = receive(317)
        sut.afterReceive()
        sut.awaitInsufficientBalanceNotices()
        assertEquals(setOf(key), insufficientNotifications.active)

        payingWallet.funds = 1_000_000uL
        var started = false
        insufficientNotifications.onPosted = {
            if (!started) requests.journal.note { it.copy(begun = it.begun + 1) }
            started = true
        }
        sut.checkInsufficientBalanceNotices()
        assertEquals(setOf(key), insufficientNotifications.active)
        requests.journal.note { it.copy(ended = it.ended + 1) }
        sut.awaitInsufficientBalanceNotices()

        assertTrue(insufficientNotifications.active.isEmpty())
    }

    @Test
    fun `a payment under way has the notice after a failure checked again after it`() = runTest {
        startPaying()
        payingWallet.confirmedInsufficient = true
        payingWallet.funds = 1_200uL
        pay = { failedResult(it, failure = PaykitPaymentFailure.BALANCE_TOO_LOW) }
        nowMs += MINUTE
        val key = receive(seed = 318, sats = 1_193uL)
        sut.afterReceive()
        sut.awaitInsufficientBalanceNotices()
        assertEquals(setOf(key), insufficientNotifications.active)

        payingWallet.funds = 1_000_000uL
        var started = false
        insufficientNotifications.onPosted = {
            if (!started) startPayment()
            started = true
        }
        sut.checkInsufficientBalanceNotices()
        assertEquals(setOf(key), insufficientNotifications.active)
        endPayment()
        sut.awaitInsufficientBalanceNotices()

        assertTrue(insufficientNotifications.active.isEmpty())
        assertEquals(1, paid.size)
    }

    @Test
    fun `a payment that starts while the rails are read has the notice checked again after it`() = runTest {
        startPaying()
        payingWallet.confirmedInsufficient = true
        payingWallet.funds = 200uL
        nowMs += MINUTE
        val key = receive(319)
        sut.afterReceive()
        sut.awaitInsufficientBalanceNotices()
        assertEquals(setOf(key), insufficientNotifications.active)

        payingWallet.funds = 1_000_000uL
        var started = false
        payingWallet.onRailsRead = {
            if (!started) startPayment()
            started = true
        }
        sut.checkInsufficientBalanceNotices()
        assertEquals(setOf(key), insufficientNotifications.active)
        endPayment()
        sut.awaitInsufficientBalanceNotices()

        assertTrue(insufficientNotifications.active.isEmpty())
    }

    @Test
    fun `a payment that starts during the check made again has the notice checked once more`() = runTest {
        startPaying()
        payingWallet.confirmedInsufficient = true
        payingWallet.funds = 200uL
        nowMs += MINUTE
        val key = receive(320)
        sut.afterReceive()
        sut.awaitInsufficientBalanceNotices()
        assertEquals(setOf(key), insufficientNotifications.active)

        payingWallet.funds = 1_000_000uL
        var starts = 0
        insufficientNotifications.onPosted = {
            if (starts < 2) {
                starts++
                startPayment()
            }
        }
        sut.checkInsufficientBalanceNotices()
        endPayment()
        runCurrent()
        assertEquals(2, starts)
        assertEquals(setOf(key), insufficientNotifications.active)
        endPayment()
        sut.awaitInsufficientBalanceNotices()

        assertTrue(insufficientNotifications.active.isEmpty())
    }

    private fun startPayment() = requests.journal.note { it.copy(begun = it.begun + 1) }

    private fun endPayment() = requests.journal.note { it.copy(ended = it.ended + 1) }

    @Test
    fun `a payment that fails for fees during a force close is told once the sweep ends`() = runTest {
        startPaying()
        pay = { failedResult(it, failure = PaykitPaymentFailure.BALANCE_TOO_LOW) }
        val repo = lightning(
            node = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running)),
            spark = MutableStateFlow(1_200uL),
            covers = { it <= 1_200uL },
        )
        whenever(repo.isSpendingBalanceConfirmedShort(eq(1_204uL), anyOrNull())).thenReturn(true)
        whenever(repo.sparkSpendingSats).thenAnswer { 1_200L }
        val closing = mock<TransferEntity> { on { type } doReturn TransferType.FORCE_CLOSE }
        val transfers = MutableStateFlow(listOf(closing))
        val transferRepo = mock<TransferRepo> { on { activeTransfers } doReturn transfers }
        val wallet = PaykitAutomaticPayments.LightningPayingWallet(Lazy { repo }, Lazy { transferRepo })
        val watching = createSut(lightning = wallet)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { watching.follow() }
        nowMs += MINUTE
        val key = receive(seed = 321, sats = 1_193uL)
        watching.afterReceive()
        runCurrent()
        assertEquals(1, paid.size)
        assertTrue(insufficientNotifications.postedCalls.isEmpty())

        transfers.value = emptyList()
        watching.awaitInsufficientBalanceNotices()

        assertEquals(listOf(key), insufficientNotifications.postedCalls)
        assertEquals(1, paid.size)
    }

    @Test
    fun `a failure waiting for a transfer holds no other notice back`() = runTest {
        startPaying()
        pay = {
            startPayment()
            failedResult(it, failure = PaykitPaymentFailure.BALANCE_TOO_LOW)
        }
        val held = HeldNotices()
        held.synced.value = true
        held.transfers.value = held.closing
        val watching = held.follow(this)
        runCurrent()
        // Only now, as what runs at the start removes it as well.
        insufficientNotifications.active += "gone"
        nowMs += MINUTE
        val key = receive(seed = 322, sats = 1_193uL)
        watching.afterReceive()
        runCurrent()
        endPayment()
        runCurrent()

        assertFalse("gone" in insufficientNotifications.active)
        assertTrue(insufficientNotifications.postedCalls.isEmpty())

        held.transfers.value = emptyList()
        watching.awaitInsufficientBalanceNotices()
        assertEquals(listOf(key), insufficientNotifications.postedCalls)
    }

    @Test
    fun `a failure held by a transfer and one held by a sync are each told after their own wait`() = runTest {
        startPaying()
        pay = { failedResult(it, failure = PaykitPaymentFailure.BALANCE_TOO_LOW) }
        val held = HeldNotices()
        val watching = held.follow(this)
        nowMs += MINUTE
        val bySync = receive(seed = 323, sats = 1_193uL)
        // The journal keeps one attempt per ID.
        attemptId = "by-sync"
        watching.afterReceive()
        runCurrent()
        held.transfers.value = held.closing
        nowMs += MINUTE
        val byTransfer = receive(seed = 324, sats = 1_192uL)
        attemptId = "by-transfer"
        watching.afterReceive()
        runCurrent()
        assertEquals(listOf("by-sync", "by-transfer"), requests.journal.attempts().map { it.attemptId })
        assertTrue(insufficientNotifications.postedCalls.isEmpty())

        held.transfers.value = emptyList()
        runCurrent()
        assertEquals(listOf(byTransfer), insufficientNotifications.postedCalls)

        held.synced.value = true
        watching.awaitInsufficientBalanceNotices()
        assertEquals(listOf(byTransfer, bySync), insufficientNotifications.postedCalls)
        assertEquals(2, paid.size)
    }

    @Test
    fun `a failed sync drops no failure that a transfer holds`() = runTest {
        startPaying()
        pay = { failedResult(it, failure = PaykitPaymentFailure.BALANCE_TOO_LOW) }
        val held = HeldNotices()
        val watching = held.follow(this)
        nowMs += MINUTE
        receive(seed = 325, sats = 1_193uL)
        // The journal keeps one attempt per ID.
        attemptId = "by-sync"
        watching.afterReceive()
        runCurrent()
        held.transfers.value = held.closing
        nowMs += MINUTE
        val byTransfer = receive(seed = 326, sats = 1_192uL)
        attemptId = "by-transfer"
        watching.afterReceive()
        runCurrent()
        assertEquals(listOf("by-sync", "by-transfer"), requests.journal.attempts().map { it.attemptId })

        held.synced.value = false
        runCurrent()
        held.transfers.value = emptyList()
        watching.awaitInsufficientBalanceNotices()

        assertEquals(listOf(byTransfer), insufficientNotifications.postedCalls)
    }

    @Test
    fun `a failure that needs both a sync and the end of a transfer is told once`() = runTest {
        startPaying()
        pay = { failedResult(it, failure = PaykitPaymentFailure.BALANCE_TOO_LOW) }
        val held = HeldNotices()
        held.transfers.value = held.closing
        val watching = held.follow(this)
        nowMs += MINUTE
        val key = receive(seed = 327, sats = 1_193uL)
        watching.afterReceive()
        runCurrent()

        // The transfer ends while Spark's balance isn't confirmed, which names no sync to wait for.
        held.isSparkUnconfirmed = true
        held.transfers.value = emptyList()
        runCurrent()
        assertTrue(insufficientNotifications.postedCalls.isEmpty())

        held.isSparkUnconfirmed = false
        held.synced.value = true
        watching.awaitInsufficientBalanceNotices()

        assertEquals(listOf(key), insufficientNotifications.postedCalls)
        assertEquals(1, paid.size)
    }

    @Test
    fun `a failure whose transfer starts while it waits for a sync is told once after both`() = runTest {
        startPaying()
        pay = { failedResult(it, failure = PaykitPaymentFailure.BALANCE_TOO_LOW) }
        val held = HeldNotices()
        val watching = held.follow(this)
        nowMs += MINUTE
        val key = receive(seed = 334, sats = 1_193uL)
        watching.afterReceive()
        runCurrent()

        held.transfers.value = held.closing
        held.synced.value = true
        runCurrent()
        assertTrue(insufficientNotifications.postedCalls.isEmpty())

        held.transfers.value = emptyList()
        watching.awaitInsufficientBalanceNotices()

        assertEquals(listOf(key), insufficientNotifications.postedCalls)
        assertEquals(1, paid.size)
    }

    @Test
    fun `a Spark balance that went stale as the transfer ended is waited for`() = runTest {
        startPaying()
        pay = { failedResult(it, failure = PaykitPaymentFailure.BALANCE_TOO_LOW) }
        val held = HeldNotices()
        held.synced.value = true
        held.transfers.value = held.closing
        val watching = held.follow(this)
        nowMs += MINUTE
        val key = receive(seed = 329, sats = 1_193uL)
        watching.afterReceive()
        runCurrent()

        // As when the app comes back to the foreground: nothing names a sync to wait for.
        held.isSparkUnconfirmed = true
        held.synced.value = null
        held.transfers.value = emptyList()
        runCurrent()
        assertTrue(insufficientNotifications.postedCalls.isEmpty())

        held.isSparkUnconfirmed = false
        held.synced.value = true
        watching.awaitInsufficientBalanceNotices()

        assertEquals(listOf(key), insufficientNotifications.postedCalls)
        assertEquals(1, paid.size)
    }

    @Test
    fun `a Spark balance that looks high enough but is not current is waited for`() = runTest {
        startPaying()
        pay = { failedResult(it, failure = PaykitPaymentFailure.BALANCE_TOO_LOW) }
        val held = HeldNotices()
        held.isSparkUnconfirmed = true
        held.isShownCovering = true
        val watching = held.follow(this)
        nowMs += MINUTE
        val key = receive(seed = 332, sats = 1_193uL)
        watching.afterReceive()
        runCurrent()
        assertTrue(insufficientNotifications.postedCalls.isEmpty())

        // The sync shows less than was shown.
        held.isSparkUnconfirmed = false
        held.isShownCovering = false
        held.synced.value = true
        watching.awaitInsufficientBalanceNotices()

        assertEquals(listOf(key), insufficientNotifications.postedCalls)
        assertEquals(1, paid.size)
    }

    @Test
    fun `a request opened and closed during the check after its failure gets no notice`() = runTest {
        startPaying()
        payingWallet.confirmedInsufficient = true
        payingWallet.funds = 1_200uL
        pay = { failedResult(it, failure = PaykitPaymentFailure.BALANCE_TOO_LOW) }
        nowMs += MINUTE
        val key = receive(seed = 333, sats = 1_193uL)
        var isOpened = false
        payingWallet.onConfirm = {
            if (!isOpened) {
                isOpened = true
                sut.setOpenRequest(key)
                sut.setOpenRequest(null)
            }
        }
        sut.afterReceive()
        sut.awaitInsufficientBalanceNotices()

        assertTrue(isOpened)
        assertTrue(insufficientNotifications.postedCalls.isEmpty())
        assertEquals(1, paid.size)
    }

    @Test
    fun `a request opened and closed between its failure and the check gets no notice`() = runTest {
        startPaying()
        payingWallet.confirmedInsufficient = true
        payingWallet.funds = 1_200uL
        var first: String? = null
        pay = {
            val key = PaykitIncomingRequest.key(it)
            // The journal keeps one attempt per ID.
            attemptId = key
            // The one that failed is opened while the pass still pays the next.
            val failed = first
            if (failed == null) first = key else sut.setOpenRequest(failed)
            failedResult(it, failure = PaykitPaymentFailure.BALANCE_TOO_LOW)
        }
        nowMs += MINUTE
        val keys = listOf(receive(seed = 330, sats = 1_193uL), receive(seed = 331, sats = 1_193uL))
        sut.afterReceive()
        runCurrent()
        sut.setOpenRequest(null)
        sut.awaitInsufficientBalanceNotices()

        assertEquals(keys - listOfNotNull(first).toSet(), insufficientNotifications.postedCalls)
        assertEquals(2, paid.size)
    }

    @Test
    fun `a request the user opened while it was paid gets no notice once closed`() = runTest {
        startPaying()
        payingWallet.confirmedInsufficient = true
        payingWallet.funds = 1_200uL
        pay = {
            sut.setOpenRequest(PaykitIncomingRequest.key(it))
            failedResult(it, failure = PaykitPaymentFailure.BALANCE_TOO_LOW)
        }
        nowMs += MINUTE
        receive(seed = 328, sats = 1_193uL)
        sut.afterReceive()
        runCurrent()
        sut.setOpenRequest(null)
        sut.awaitInsufficientBalanceNotices()

        assertTrue(insufficientNotifications.postedCalls.isEmpty())
        assertEquals(1, paid.size)
    }

    /** The real wallet with 1,200 sats: 1,193 sats await a sync that [synced] ends, 1,192 sats only funds. */
    private inner class HeldNotices {
        val closing = listOf(mock<TransferEntity> { on { type } doReturn TransferType.FORCE_CLOSE })
        val transfers = MutableStateFlow(emptyList<TransferEntity>())
        val synced = MutableStateFlow<Boolean?>(null)
        var isSparkUnconfirmed = false
        var isShownCovering = false

        suspend fun follow(test: TestScope): PaykitAutomaticPayments {
            val repo = lightning(
                node = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running)),
                spark = MutableStateFlow(1_200uL),
                sparkChanges = synced.map {},
                covers = { it <= 1_200uL },
            )
            whenever(repo.sparkSpendingSats).thenAnswer { 1_200L }
            whenever(repo.isSparkBalanceAwaited).thenAnswer { isSparkUnconfirmed }
            whenever(repo.isCoveredBySparkBalance(any())).thenAnswer { isShownCovering }
            whenever(repo.isSpendingBalanceConfirmedShort(any(), anyOrNull())).doSuspendableAnswer {
                val isShort = it.getArgument<Long>(0) != 1_204L || synced.value == true
                if (!isShort && !isSparkUnconfirmed) {
                    it.getArgument<((Flow<Boolean>) -> Unit)?>(1)?.invoke(synced.filterNotNull())
                }
                isShort
            }
            val transferRepo = mock<TransferRepo> { on { activeTransfers } doReturn transfers }
            val wallet = PaykitAutomaticPayments.LightningPayingWallet(Lazy { repo }, Lazy { transferRepo })
            val watching = createSut(lightning = wallet)
            test.backgroundScope.launch(UnconfinedTestDispatcher(test.testScheduler)) { watching.follow() }
            return watching
        }
    }

    @Test
    fun `more capacity on the same channel and the last transfer ending clear notices without paying`() = runTest {
        startPaying()
        payingWallet.funds = 200uL
        payingWallet.confirmedInsufficient = true
        nowMs += MINUTE
        val first = receive(seed = 311, sats = 1_000uL)
        val second = receive(seed = 312, sats = 2_000uL)
        sut.afterReceive()
        assertEquals(setOf(first, second), insufficientNotifications.active)

        fun state(sats: ULong) = LightningState(
            nodeLifecycleState = NodeLifecycleState.Running,
            channels = persistentListOf(
                mock<ChannelDetails> {
                    on { isUsable } doReturn true
                    on { nextOutboundHtlcLimitMsat } doReturn sats * 1_000uL
                },
            ),
        )
        val node = MutableStateFlow(state(200uL))
        val repo = lightning(node, MutableStateFlow(0uL)) { node.value.channels.totalNextOutboundHtlcLimitSats() >= it }
        whenever(repo.areSpendingRailsSettled()).thenReturn(true)
        whenever(repo.isSpendingBalanceConfirmedShort(1_000uL)).thenAnswer {
            node.value.channels.totalNextOutboundHtlcLimitSats() < 1_000uL
        }
        whenever(repo.isSpendingBalanceConfirmedShort(2_000uL)).thenAnswer {
            node.value.channels.totalNextOutboundHtlcLimitSats() < 2_000uL
        }
        val incoming = mock<TransferEntity> { on { type } doReturn TransferType.TO_SPENDING }
        val transfers = MutableStateFlow(emptyList<TransferEntity>())
        val transferRepo = mock<TransferRepo> { on { activeTransfers } doReturn transfers }
        val wallet = PaykitAutomaticPayments.LightningPayingWallet(Lazy { repo }, Lazy { transferRepo })
        val watching = createSut(lightning = wallet)
        val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { watching.follow() }
        runCurrent()
        node.value = state(1_000uL)
        runCurrent()
        assertEquals(setOf(second), insufficientNotifications.active)

        transfers.value = listOf(incoming)
        runCurrent()
        node.value = state(2_000uL)
        runCurrent()
        assertEquals(setOf(second), insufficientNotifications.active)
        transfers.value = emptyList()
        runCurrent()
        assertTrue(insufficientNotifications.active.isEmpty())
        assertEquals(2, insufficientNotifications.postedCalls.size)
        assertTrue(paid.isEmpty())
        job.cancel()
    }

    @Test
    fun `permission toggles and Spark settlement never trigger automatic payments for a funded eligible request`() =
        runTest {
            startPaying()
            val following = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sut.follow() }
            nowMs += MINUTE
            receive(seed = 220, sats = 1_000uL)
            // Request is eligible and funded without firing a feed read or becameReady trigger.
            payingWallet.funds = 5_000uL
            payingWallet.confirmedInsufficient = false

            // Toggle notifications OFF and ON, and emit balanceSettled without increased funds.
            notificationsAllowed.value = false
            notificationsAllowed.value = true
            payingWallet.balanceSettled.emit(Unit)

            assertEquals(emptyList(), paid, "Notification-only triggers must never start payments")
            assertTrue(insufficientNotifications.postedCalls.isEmpty())
            following.cancel()

            // Verify LightningPayingWallet.becameReady ignores Spark settlement without increased funds,
            // while balanceSettled emits on the rising edge.
            val node = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running))
            val sparkChanges = MutableSharedFlow<Unit>()
            var sparkSettled = false
            val repo = mock<LightningRepo> {
                on { lightningState } doReturn node
                on { sparkAloneChanges } doReturn sparkChanges
                on { sparkPayableSats(any()) }.thenAnswer { 5_000L }
                on { isSparkBalanceSettled } doAnswer { sparkSettled }
            }
            val liveWallet = PaykitAutomaticPayments.LightningPayingWallet(Lazy { repo })
            val becameReadyEmissions = mutableListOf<Unit>()
            val settledEmissions = mutableListOf<Unit>()
            val readyJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                liveWallet.becameReady.collect { becameReadyEmissions += it }
            }
            val settledJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                liveWallet.balanceSettled.collect { settledEmissions += it }
            }
            val readyBefore = becameReadyEmissions.size
            val settledBefore = settledEmissions.size
            sparkSettled = true
            sparkChanges.emit(Unit)
            assertEquals(readyBefore, becameReadyEmissions.size, "Spark settlement alone must not emit becameReady")
            assertEquals(settledBefore + 1, settledEmissions.size)
            readyJob.cancel()
            settledJob.cancel()
        }

    @Test
    fun `insufficient balance persists before post, fails closed on write error, and rolls back if not posted`() =
        runTest {
            startPaying()
            payingWallet.funds = 200uL
            payingWallet.confirmedInsufficient = true
            nowMs += MINUTE
            val key = receive(seed = 221, sats = 1_000uL)

            // 1. Journal contains key BEFORE post() runs, so process death immediately after post() never duplicates.
            var persistedBeforePost = false
            insufficientNotifications.onPost = { postedKey ->
                persistedBeforePost = postedKey in journal.read().insufficientBalanceNotified
            }
            sut.afterReceive()
            assertTrue(persistedBeforePost, "Dedup key must be persisted before platform post()")
            assertEquals(listOf(key), insufficientNotifications.postedCalls)

            // Simulate user dismissing the notification + cold process restart: still deduped via journal.
            insufficientNotifications.active.clear()
            restart()
            read()
            sut.afterReceive()
            assertEquals(listOf(key), insufficientNotifications.postedCalls)

            // 2. If platform post() refuses (returns false without posting), journal key is rolled back.
            nowMs += MINUTE
            val refusedKey = receive(seed = 222, sats = 1_000uL)
            insufficientNotifications.onPost = {}
            val anotherKey = receive(seed = 224, sats = 1_000uL)
            insufficientNotifications.allowPost = false
            insufficientNotifications.postedEnumerations = 0
            sut.afterReceive()
            assertEquals(1, insufficientNotifications.postedEnumerations)
            assertFalse(anotherKey in journal.read().insufficientBalanceNotified)
            assertFalse(refusedKey in journal.read().insufficientBalanceNotified)
            insufficientNotifications.allowPost = true
            sut.afterReceive()
            assertTrue(refusedKey in insufficientNotifications.postedCalls)

            // 3. Failed journal persistence fails closed (never posts an unrecorded notice).
            val failingJournal = mock<PaykitAllowanceJournal> {
                on { canWrite } doReturn { true }
                on { read() } doReturn PaykitAllowanceState(startedAtMs = mapOf(ALLOWANCE to 1L))
                on { update(any(), any()) } doAnswer { throw IllegalStateException("disk full") }
            }
            val closedSut = PaykitAutomaticPayments(
                wallet = { openWallet() },
                requests = { requests },
                allowances = allowances,
                journal = failingJournal,
                lightning = payingWallet,
                ioDispatcher = ioDispatcher,
                isEnabled = isEnabled,
                enabledAtMs = enabledAtMs,
                isReconciled = { isReconciled },
                lookUpPayments = { null },
                hasUnjudgedMessage = { _, _ -> false },
                isAppOnScreen = isAppOnScreen,
                isSessionRefused = { isSessionRefused },
                deletedContacts = { deleted },
                contactsNow = { readContacts() },
                hasPendingRemoval = { isRemovalPending },
                isBeingDeleted = { false },
                checks = { emptyList() },
                isOpenHere = { true },
                signIn = { signIn },
                clock = clock,
                allowanceUsage = { wallet, id -> allowanceUsage(wallet, id) },
                insufficientBalanceNotifications = insufficientNotifications,
                notificationsAllowed = notificationsAllowed,
            )
            nowMs += MINUTE
            received.clear()
            val unpersistedKey = receive(seed = 223, sats = 1_000uL)
            val postsBefore = insufficientNotifications.postedCalls.size
            closedSut.checkInsufficientBalanceNotices()
            verify(failingJournal, times(1)).update(any(), any())
            assertEquals(postsBefore, insufficientNotifications.postedCalls.size)
            assertFalse(unpersistedKey in insufficientNotifications.postedCalls)
        }

    @Test
    fun `historical ended requests do not issue platform cancellations when no notice is active`() = runTest {
        startPaying()
        payingWallet.funds = 200uL
        payingWallet.confirmedInsufficient = true
        nowMs += MINUTE
        val historical = receive(seed = 224, sats = 1_000uL)
        received[0] = received[0].copy(status = OneTimeRequestStatus.PAID)
        requests.notifyChanged()
        insufficientNotifications.removedCalls.clear()

        sut.afterReceive()
        assertTrue(
            insufficientNotifications.removedCalls.isEmpty(),
            "Historical ended keys without an active notice must not issue platform cancellations",
        )
        assertFalse(historical in insufficientNotifications.active)
    }

    @Test
    fun `notification list, cancel, post, and open-request failures isolate cleanly and bound enumeration`() =
        runTest {
            startPaying()
            payingWallet.funds = 5_000uL
            payingWallet.confirmedInsufficient = false
            nowMs += MINUTE
            val firstFunded = receive(seed = 230, sats = 1_000uL)
            val secondFunded = receive(seed = 231, sats = 1_000uL)

            // 1a. Throwing posted() must never abort payment execution or throw from setOpenRequest().
            insufficientNotifications.active += firstFunded
            insufficientNotifications.onPosted = { error("notification manager unavailable") }
            sut.setOpenRequest(firstFunded)
            sut.setOpenRequest(null)
            sut.afterReceive()
            sut.awaitInsufficientBalanceNotices()
            assertEquals(listOf(firstFunded, secondFunded), paid.map { it.first })

            // 1b. Throwing remove() (with working posted()) must also be isolated in both setOpenRequest and passes.
            insufficientNotifications.onPosted = {}
            var removeAttempts = 0
            insufficientNotifications.onRemove = {
                removeAttempts++
                error("cancel failed")
            }
            nowMs += MINUTE
            val thirdFunded = receive(seed = 237, sats = 1_000uL)
            insufficientNotifications.active += thirdFunded
            sut.setOpenRequest(thirdFunded)
            sut.setOpenRequest(null)
            sut.afterReceive()
            sut.awaitInsufficientBalanceNotices()
            assertTrue(removeAttempts >= 2, "Throwing remove() must be exercised in both setOpenRequest and pass")
            assertEquals(listOf(firstFunded, secondFunded, thirdFunded), paid.map { it.first })

            // Thrown post() on request A must not break request B, and retains dedup across restart without duplicates.
            insufficientNotifications.onPosted = {}
            insufficientNotifications.onRemove = {}
            insufficientNotifications.active.clear()
            received.clear()
            payingWallet.funds = 200uL
            payingWallet.confirmedInsufficient = true
            nowMs += MINUTE
            val throwsOnPost = receive(seed = 232, sats = 1_000uL)
            val succeedsAfterThrow = receive(seed = 233, sats = 1_000uL)
            val paidBefore = paid.size
            insufficientNotifications.onPost = { key ->
                if (key == throwsOnPost) error("platform post threw")
            }
            insufficientNotifications.postedEnumerations = 0
            sut.afterReceive()
            sut.awaitInsufficientBalanceNotices()
            assertEquals(paidBefore, paid.size, "Notice failure must not add extra payment triggers")
            assertEquals(listOf(succeedsAfterThrow), insufficientNotifications.postedCalls)
            assertTrue(throwsOnPost in journal.read().insufficientBalanceNotified)
            assertEquals(1, insufficientNotifications.postedEnumerations, "Pass must bound activeNotifications read")

            // Restart must NOT duplicate the ambiguous thrown post.
            insufficientNotifications.onPost = {}
            restart()
            startPaying()
            sut.afterReceive()
            sut.awaitInsufficientBalanceNotices()
            assertEquals(listOf(succeedsAfterThrow), insufficientNotifications.postedCalls)
        }

    @Test
    fun `a post that inserts then throws still withdraws a stale alert and keeps its dedup record`() = runTest {
        startPaying()
        nowMs += MINUTE
        payingWallet.funds = 200uL
        payingWallet.confirmedInsufficient = true
        val key = receive(seed = 237, sats = 1_000uL)
        insufficientNotifications.onPost = {
            insufficientNotifications.active += setOf(it, "other")
            entries.value = listOf(allowance(isPaused = true))
            error("delivery result unavailable")
        }

        sut.afterReceive()
        sut.awaitInsufficientBalanceNotices()

        assertEquals(setOf("other"), insufficientNotifications.active)
        assertEquals(listOf(setOf(key)), insufficientNotifications.removedCalls)
        assertTrue(key in journal.read().insufficientBalanceNotified)
    }

    @Test
    fun `opening a request cannot clear the next session's alert while the platform list is read`() = runTest {
        insufficientNotifications.active += "same-key"
        insufficientNotifications.onPosted = {
            signIn = 2L
            sut.reset()
        }

        sut.setOpenRequest("same-key")
        sut.awaitInsufficientBalanceNotices()

        assertTrue(insufficientNotifications.removedCalls.isEmpty())
        assertEquals(setOf("same-key"), insufficientNotifications.active)
    }

    @Test
    fun `suspended notification IO does not block funded payments across passes`() = runTest {
        startPaying()
        val gate = CompletableDeferred<Unit>()
        insufficientNotifications.onIsAllowed = { gate.await() }
        payingWallet.funds = 5_000uL
        payingWallet.confirmedInsufficient = false

        nowMs += MINUTE
        val first = receive(seed = 234, sats = 1_000uL)
        sut.afterReceive()
        assertEquals(listOf(first), paid.map { it.first })

        // A second funded pass also runs immediately while the first pass's notification I/O stays suspended.
        nowMs += MINUTE
        val second = receive(seed = 235, sats = 1_000uL)
        sut.afterReceive()
        assertEquals(listOf(first, second), paid.map { it.first })

        gate.complete(Unit)
        sut.awaitInsufficientBalanceNotices()
    }

    @Test
    fun `notice evaluation uses pure contact check without mutating journal goneAtMs`() = runTest {
        startPaying()
        payingWallet.funds = 200uL
        payingWallet.confirmedInsufficient = true
        deleted = setOf(PAYEE)
        readContacts = { emptyList() }
        nowMs += MINUTE
        receive(seed = 236, sats = 1_000uL)

        sut.checkInsufficientBalanceNotices()
        assertTrue(insufficientNotifications.postedCalls.isEmpty())
        assertTrue(journal.read().goneAtMs.isEmpty(), "Notice-only contact check must never mutate goneAtMs")
    }

    @Test
    fun `funding, opening, or state changes during persistence or onPost abort or withdraw stale notices`() =
        runTest {
            startPaying()
            payingWallet.funds = 200uL
            payingWallet.confirmedInsufficient = true

            // 1. Ordinary shortage: funds arrive during onPost -> notice withdrawn immediately.
            nowMs += MINUTE
            val fundedDuringPost = receive(seed = 240, sats = 1_000uL)
            insufficientNotifications.onPost = {
                payingWallet.funds = 5_000uL
                payingWallet.confirmedInsufficient = false
            }
            sut.afterReceive()
            sut.awaitInsufficientBalanceNotices()
            assertEquals(listOf(fundedDuringPost), insufficientNotifications.postedCalls)
            assertTrue(insufficientNotifications.active.isEmpty())

            // 2. Ordinary shortage: request opened during onPost -> notice withdrawn immediately.
            received.clear()
            payingWallet.funds = 200uL
            payingWallet.confirmedInsufficient = true
            nowMs += MINUTE
            val openedDuringPost = receive(seed = 241, sats = 1_000uL)
            insufficientNotifications.onPost = { key -> sut.setOpenRequest(key) }
            sut.afterReceive()
            sut.awaitInsufficientBalanceNotices()
            assertEquals(1, insufficientNotifications.postedCalls.count { it == openedDuringPost })
            assertTrue(insufficientNotifications.active.isEmpty())
            sut.setOpenRequest(null)

            // 3. Ordinary shortage: request declined during onPost -> notice withdrawn immediately.
            received.clear()
            nowMs += MINUTE
            receive(seed = 242, sats = 1_000uL)
            insufficientNotifications.onPost = {
                received[0] = received[0].copy(status = OneTimeRequestStatus.REJECTED)
                requests.notifyChanged()
            }
            sut.afterReceive()
            sut.awaitInsufficientBalanceNotices()
            assertTrue(insufficientNotifications.active.isEmpty())

            // 4. Fee-inclusive Site 3: funds above sats + fee cap arrive during onPost -> withdrawn immediately.
            received.clear()
            payingWallet.funds = 1_000uL
            payingWallet.confirmedInsufficient = true
            nowMs += MINUTE
            attemptId = "attempt-fee-post-race"
            val feeShort = receive(seed = 243, sats = 1_000uL)
            pay = { failedResult(it, failure = PaykitPaymentFailure.BALANCE_TOO_LOW) }
            insufficientNotifications.onPost = {
                payingWallet.funds = 2_000uL
                payingWallet.confirmedInsufficient = false
            }
            sut.afterReceive()
            sut.awaitInsufficientBalanceNotices()
            assertLeftToUser(feeShort)
            assertTrue(insufficientNotifications.active.isEmpty())

            // 5. Funding during journal persistence aborts before post() and rolls back persisted dedup key.
            received.clear()
            insufficientNotifications.onPost = {}
            payingWallet.funds = 200uL
            payingWallet.confirmedInsufficient = true
            var state = PaykitAllowanceState(startedAtMs = mapOf(ALLOWANCE to 1L))
            val raceJournal = mock<PaykitAllowanceJournal> {
                on { canWrite } doReturn { true }
                on { read() } doAnswer { state }
                on { update(any(), any()) } doAnswer { invocation ->
                    val transform = invocation.getArgument<(PaykitAllowanceState) -> PaykitAllowanceState>(1)
                    val next = transform(state)
                    if (next.insufficientBalanceNotified.size > state.insufficientBalanceNotified.size) {
                        payingWallet.funds = 5_000uL
                        payingWallet.confirmedInsufficient = false
                    }
                    state = next
                    state
                }
            }
            val raceSut = PaykitAutomaticPayments(
                wallet = { openWallet() },
                requests = { requests },
                allowances = allowances,
                journal = raceJournal,
                lightning = payingWallet,
                ioDispatcher = ioDispatcher,
                isEnabled = isEnabled,
                enabledAtMs = enabledAtMs,
                isReconciled = { isReconciled },
                lookUpPayments = { null },
                hasUnjudgedMessage = { _, _ -> false },
                isAppOnScreen = isAppOnScreen,
                isSessionRefused = { isSessionRefused },
                deletedContacts = { deleted },
                contactsNow = { readContacts() },
                hasPendingRemoval = { isRemovalPending },
                isBeingDeleted = { false },
                checks = { emptyList() },
                isOpenHere = { true },
                signIn = { signIn },
                clock = clock,
                allowanceUsage = { wallet, id -> allowanceUsage(wallet, id) },
                insufficientBalanceNotifications = insufficientNotifications,
                notificationsAllowed = notificationsAllowed,
            )
            nowMs += MINUTE
            val persistedRaceKey = receive(seed = 244, sats = 1_000uL)
            val postsBeforeRace = insufficientNotifications.postedCalls.size
            raceSut.checkInsufficientBalanceNotices()
            assertEquals(postsBeforeRace, insufficientNotifications.postedCalls.size)
            assertFalse(persistedRaceKey in state.insufficientBalanceNotified)
        }

    private fun createRequests(): PaykitWalletRequests = PaykitWalletRequests(
        wallet = { nativeWallet },
        orders = PaykitJsonFile(file("orders"), ListSerializer(PaykitSentRequest.serializer())) { emptyList() },
        journal = PaykitMethodJournal(
            PaykitJsonFile(file("journal"), ListSerializer(PaykitMethodAttempt.serializer())) { emptyList() },
        ),
        ledger = PaykitJsonFile(
            file("outcomes"),
            MapSerializer(String.serializer(), PaykitOutcomeRank.serializer()),
        ) { emptyMap() },
        walletBackup = PaykitWalletBackupStore(memoryKeychain(), Json),
        plans = plans,
        effects = { null },
        usdtAddress = { "" },
        orderPayments = mock(),
        receipts = mock(),
        rails = { mock() },
        ioDispatcher = requestsDispatcher,
        clock = clock,
        isPaused = { isPaused },
        covered = { incoming, tried -> sut.covered(incoming, tried) },
        isDeletingProfile = { isDeletingProfile },
        onReading = { wallet, isAlone -> sut.onReading(wallet, isAlone) },
        onReadAnswered = { sut.onRead() },
        leaveToUser = { key, canWrite -> sut.leaveToUser(key, canWrite) },
    )

    private fun file(name: String) = File(folder.root, "$name.json")
}
