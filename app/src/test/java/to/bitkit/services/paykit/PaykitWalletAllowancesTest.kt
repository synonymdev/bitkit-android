package to.bitkit.services.paykit

import com.synonym.paykit.AllowanceHold
import com.synonym.paykit.AllowanceList
import com.synonym.paykit.AllowanceResume
import com.synonym.paykit.AllowanceResumeOffer
import com.synonym.paykit.AllowanceResumeToken
import com.synonym.paykit.AllowanceRole
import com.synonym.paykit.AllowanceStatus
import com.synonym.paykit.AllowanceTotals
import com.synonym.paykit.AllowanceView
import com.synonym.paykit.DispatchAlarm
import com.synonym.paykit.MessageDelivery
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.PeriodView
import com.synonym.paykit.RecurringRequest
import com.synonym.paykit.RecurringRequestStatus
import com.synonym.paykit.RequestId
import com.synonym.paykit.ResumeOutcome
import com.synonym.paykit.ResumeUnavailable
import com.synonym.paykit.SentAllowance
import com.synonym.paykit.StorageException
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletFailure
import com.synonym.paykit.WalletPause
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.backup.PaykitWalletBackupStore
import to.bitkit.ext.toHex
import to.bitkit.models.PaykitAllowanceLimits
import to.bitkit.models.PaykitWalletBackup
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.test.memoryKeychain
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class PaykitWalletAllowancesTest {
    companion object {
        private val RECORD = ByteArray(8) { 3 }
        private val CONTACT = checkNotNull(PubkyPublicKeyFormat.fromBytes(ByteArray(32) { 1 }))
        private val OTHER = checkNotNull(PubkyPublicKeyFormat.fromBytes(ByteArray(32) { 2 }))
        private val IDENTITY = ByteArray(32) { 5 }
        private val TERMS = PaykitWalletAllowances.terms(perPaymentSats = 5_000uL, monthlySats = 50_000uL)
        private val LIMITS = PaykitAllowanceLimits(perPaymentUsd = 5, monthlyUsd = 50)
        private val OTHER_LIMITS = PaykitAllowanceLimits(perPaymentUsd = 10, monthlyUsd = 100)
        private val ALREADY_SET = PaykitAllowanceError.AlreadySet(RECORD.toHex())
        private val OTHER_RECORD = ByteArray(8) { 4 }
        private val OTHER_ALREADY_SET = PaykitAllowanceError.AlreadySet(OTHER_RECORD.toHex())
    }

    @get:Rule
    val folder = TemporaryFolder()

    private val wallet = mock<NativeWallet> {
        onBlocking { identity() } doReturn IDENTITY
        onBlocking { allowanceResume(any()) } doReturn AllowanceResume.NotOffered(ResumeUnavailable.NOT_HELD)
    }
    private var openWallet: NativeWallet? = wallet

    /** Runs at each read of the file while nothing was written. */
    private var onEmptyRead: () -> Unit = {}

    /** Runs at each read of the file. */
    private var onFileRead: () -> Unit = {}
    private val journal by lazy {
        val file = object : File(folder.root, "allowances.json") {
            override fun exists(): Boolean = super.exists().also { onFileRead() }
        }
        PaykitAllowanceJournal(
            PaykitJsonFile(file, PaykitAllowanceState.serializer()) {
                PaykitAllowanceState().also { onEmptyRead() }
            },
        )
    }
    private val keychain = memoryKeychain()
    private val walletBackup = PaykitWalletBackupStore(keychain, Json)
    private val isEnabled = MutableStateFlow(true)
    private var storeChanges = 0

    /** How often the user changed an Allowance. */
    private var userChanges = 0

    /** Whether the feed is read at once, for each failed call that can have left a message. */
    private val messagesLeft = mutableListOf<Boolean>()

    /** The Allowances whose payments under way were told to stop. */
    private val ending = mutableListOf<String>()

    /** The Allowances about which Paykit answered what the user did. */
    private val answered = mutableListOf<String>()
    private var isSettingUnread = false
    private var isWalletExpected = false
    private var onReceive: suspend () -> Unit = {}

    /** Whether a read of the feed got to its end since the wallet opened, and whether the next one does. */
    private var wasReadWhole = true
    private var readsWhole = false
    private var requestsOf: (String) -> List<PaykitIncomingRequest> = { emptyList() }
    private val sut by lazy { create() }

    // Also as after the app was closed, when only the files are left.
    private fun create(
        ioDispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
        storeWrites: () -> Long = AtomicLong()::incrementAndGet,
    ) = PaykitWalletAllowances(
        wallet = { openWallet },
        journal = journal,
        walletBackup = walletBackup,
        ioDispatcher = ioDispatcher,
        isEnabled = isEnabled.onStart { if (isSettingUnread) throw IOException("settings") },
        receive = {
            onReceive()
            wasReadWhole = wasReadWhole || readsWhole
        },
        wasReadWhole = { wasReadWhole },
        onUnlisted = { wasReadWhole = false },
        requestsOf = { requestsOf(it) },
        onStoreChanged = { storeChanges++ },
        onChangedByUser = { userChanges++ },
        onMessageLeft = { messagesLeft += it },
        isWalletExpected = { isWalletExpected },
        onEnding = { ending += it },
        onAnswered = { answered += it },
        storeWrites = storeWrites,
    )

    @Test
    fun `a ledger alarm stands until Paykit or the wallet is done with it`() = runTest {
        assertFalse(sut.hasLedgerAlarm.value)

        whenever(wallet.ledgerAlarm()).thenReturn(DispatchAlarm.Rollback("fork"))
        sut.refreshLedgerAlarm(wallet)
        assertTrue(sut.hasLedgerAlarm.value)

        whenever(wallet.ledgerAlarm()).thenThrow(IllegalStateException())
        sut.refreshLedgerAlarm(wallet)
        assertTrue(sut.hasLedgerAlarm.value, "Unread, it still stands")

        openWallet = null
        sut.reload()
        assertFalse(sut.hasLedgerAlarm.value)
        openWallet = wallet

        doReturn(null).whenever(wallet).ledgerAlarm()
        sut.refreshLedgerAlarm(wallet)
        assertFalse(sut.hasLedgerAlarm.value)
    }

    // Whatever made it write: most calls that do say nothing of Allowances, and one that failed can have written too.
    @Test
    fun `allowances listed before are given again only until Paykit writes to its store`() = runTest {
        var writes = 0L
        val accepted = allowanceList(allowance(AllowanceStatus.ACCEPTED))
        var listed = allowanceList(offer())
        whenever(wallet.allowances()).doSuspendableAnswer { listed }
        val sut = create(storeWrites = { writes })
        sut.refresh()
        listed = accepted
        writes++

        assertEquals(AllowanceStatus.ACCEPTED, sut.listed(wallet, isShared = true).entries.single().lifecycle)

        sut.listed(wallet, isShared = true)
        sut.allowances(isShared = true)
        verify(wallet, times(2)).allowances()
    }

    @Test
    fun `allowances listed before aren't given while the wallet still makes a call that changes them`() = runTest {
        var writes = 0L
        var listed = allowanceList(offer())
        val answer = CompletableDeferred<Unit>()
        // The wallet makes one call at a time.
        val turn = Mutex()
        whenever(wallet.allowances()).doSuspendableAnswer { turn.withLock { listed } }
        whenever(wallet.ledgerAlarm()).doSuspendableAnswer { turn.withLock { null } }
        whenever(wallet.acceptAllowance(any())).doSuspendableAnswer {
            turn.withLock {
                answer.await()
                listed = allowanceList(allowance(AllowanceStatus.ACCEPTED))
                writes++
                "message"
            }
        }
        val sut = create(storeWrites = { writes })
        sut.refresh()
        val accepting = async { sut.accept(RECORD.toHex()) }
        runCurrent()

        val asked = async { sut.listed(wallet, isShared = true).entries.single().lifecycle }
        runCurrent()
        answer.complete(Unit)

        assertEquals(AllowanceStatus.ACCEPTED, asked.await())
        assertTrue(accepting.await().isSuccess)
    }

    @Test
    fun `allowances that weren't all listed, or by another wallet or a closed one, are given to nobody`() = runTest {
        val lacking = listOf(allowanceList(complete = false), allowanceList(leftOut = 2uL, neverOpen = 1uL))
        // The store of the wallet before can have had as many writes.
        val other = mock<NativeWallet>() to allowanceList()
        for ((earlier, list) in lacking.map { wallet to it } + other) {
            val sut = create(storeWrites = { 0L })
            openWallet = earlier
            doReturn(list).whenever(earlier).allowances()
            sut.refresh()
            openWallet = wallet
            doReturn(allowanceList(allowance(AllowanceStatus.ACCEPTED))).whenever(wallet).allowances()

            assertEquals(1, sut.listed(wallet, isShared = true).entries.size, "$list")
        }

        val sut = create(storeWrites = { 0L })
        sut.refresh()
        openWallet = null
        sut.reload()
        clearInvocations(wallet)
        sut.listed(wallet, isShared = true)
        verify(wallet).allowances()
    }

    @Test
    fun `propose sends the limits in sats and keeps the dollars picked for them`() = runTest {
        var listed = allowanceList()
        whenever(wallet.allowances()).doSuspendableAnswer { listed }
        whenever(wallet.proposeExecutableAllowance(any(), any(), any())).doSuspendableAnswer {
            listed = allowanceList(allowance(AllowanceStatus.PROPOSED).copy(proposedHere = true))
            SentAllowance(RECORD, "id", "message", mock())
        }

        assertEquals(Result.success(RECORD.toHex()), sut.propose(CONTACT, TERMS, LIMITS))

        verify(wallet).proposeExecutableAllowance(any(), eq(TERMS), eq(true))
        assertEquals(LIMITS, sut.entries.value?.single()?.limits)
        val limits = """{"${RECORD.toHex()}":{"limits":{"perPaymentUsd":5,"monthlyUsd":50}}}"""
        val expected = """{"allowances":{"${IDENTITY.toHex()}":$limits}}"""
        assertEquals(Json.decodeFromString<PaykitWalletBackup>(expected), walletBackup.load())
        whenever(wallet.identity()).thenReturn(ByteArray(32) { 6 })
        sut.refresh()
        assertNull(sut.entries.value?.single()?.limits, "They are that identity's")
    }

    @Test
    fun `a proposal Paykit keeps for later is no failure, and the feed is read at once to send it`() = runTest {
        whenever(wallet.allowances()).thenReturn(allowanceList())
        whenever(wallet.proposeExecutableAllowance(any(), any(), any()))
            .thenReturn(SentAllowance(RECORD, "id", "message", MessageDelivery.Kept(ByteArray(1))))

        assertEquals(Result.success(RECORD.toHex()), sut.propose(CONTACT, TERMS, LIMITS))

        assertEquals(listOf(true), messagesLeft, "No pass sends it before the feed was read")
    }

    @Test
    fun `what the user asked for is stopped after five seconds, then each second until it answers`() = runTest {
        val sut = create(StandardTestDispatcher(testScheduler))
        val waitEnded = WalletException.RetryLater(mock<WalletFailure> { on { code() } doReturn "wait_ended" })
        val offered = AllowanceResume.Offered(
            AllowanceResumeOffer(RECORD, mock(), confirmsAllowance = false, mock<AllowanceResumeToken>()),
        )
        whenever(wallet.allowanceResume(any())).doSuspendableAnswer { offered }
        var left = Channel<Unit>(Channel.UNLIMITED)

        // The second stop is the one that ends it, as the first can end another call.
        suspend fun end(): Nothing {
            repeat(2) { left.receive() }
            throw waitEnded
        }
        whenever(wallet.proposeExecutableAllowance(any(), any(), any())).doSuspendableAnswer { end() }
        whenever(wallet.acceptExecutableAllowance(any(), any())).doSuspendableAnswer { end() }
        whenever(wallet.acceptAllowance(any())).doSuspendableAnswer { end() }
        whenever(wallet.rejectAllowance(any())).doSuspendableAnswer { end() }
        whenever(wallet.endAllowance(any())).doSuspendableAnswer { end() }
        whenever(wallet.confirmAllowanceResume(any(), any())).doSuspendableAnswer { end() }
        val id = RECORD.toHex()
        val accepted = allowance(AllowanceStatus.ACCEPTED)
        val calls = listOf<Pair<List<AllowanceView>, suspend () -> Result<*>>>(
            emptyList<AllowanceView>() to { sut.propose(CONTACT, TERMS, LIMITS) },
            listOf(allowance(AllowanceStatus.PROPOSED)) to { sut.accept(id) },
            listOf(offer()) to { sut.accept(id) },
            listOf(offer()) to { sut.reject(id) },
            listOf(accepted) to { sut.end(id) },
            listOf(accepted.copy(resumeNeeded = true)) to {
                sut.resumeAutomaticPayments(sut.automaticPaymentPause.value?.allowances.orEmpty())
            },
        )
        for ((index, listedAndCall) in calls.withIndex()) {
            val (listed, call) = listedAndCall
            whenever(wallet.allowances()).doSuspendableAnswer { allowanceList(*listed.toTypedArray()) }
            sut.refresh()
            left = Channel(Channel.UNLIMITED)
            val stops = stopsOf(wallet) { left.trySend(Unit) }

            assertEquals(waitEnded, withTimeout(60.seconds) { call() }.exceptionOrNull(), "$index")

            advanceTimeBy(20.seconds)
            assertEquals(listOf(5L, 6L), stops, "$index")
            // Nothing of it goes out later, so nothing is looked for, noted or sent again.
            assertTrue(wasReadWhole, "$index")
            assertEquals(emptyList(), messagesLeft, "$index")
            assertEquals(emptyMap(), journal.read().openTries, "$index")
            assertEquals(emptySet(), journal.read().endingAllowances, "$index")
        }
    }

    @Test
    fun `each allowance the user resumes has five seconds of its own`() = runTest {
        val sut = create(StandardTestDispatcher(testScheduler))
        val paused = allowance(AllowanceStatus.ACCEPTED).copy(resumeNeeded = true)
        val offered = AllowanceResume.Offered(
            AllowanceResumeOffer(RECORD, mock(), confirmsAllowance = false, mock<AllowanceResumeToken>()),
        )
        val waitEnded = WalletException.RetryLater(mock())
        whenever(wallet.allowanceResume(any())).doSuspendableAnswer { offered }
        whenever(wallet.allowances()).thenReturn(allowanceList(paused, paused.copy(record = OTHER_RECORD)))
        val left = Channel<Unit>(Channel.UNLIMITED)
        whenever(wallet.confirmAllowanceResume(any(), any())).doSuspendableAnswer {
            left.receive()
            throw waitEnded
        }
        sut.refresh()
        val stops = stopsOf(wallet) { left.trySend(Unit) }

        withTimeout(60.seconds) {
            sut.resumeAutomaticPayments(sut.automaticPaymentPause.value?.allowances.orEmpty())
        }

        assertEquals(listOf(5L, 10L), stops)
    }

    @Test
    fun `a proposal stopped once it was saved goes out once, also when the user sets it again`() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val proposed = allowance(AllowanceStatus.PROPOSED).copy(proposedHere = true, terms = TERMS)
        val stopped = CompletableDeferred<Unit>()
        whenever(wallet.allowances()).thenReturn(allowanceList())
        whenever(wallet.proposeExecutableAllowance(any(), any(), any())).doSuspendableAnswer {
            stopped.await()
            SentAllowance(RECORD, "id", "message", MessageDelivery.Kept(ByteArray(1)))
        }
        val stops = stopsOf(wallet) { stopped.complete(Unit) }
        val sut = create(ioDispatcher)

        val saved = withTimeout(60.seconds) { sut.propose(CONTACT, TERMS, LIMITS) }
        assertEquals(Result.success(RECORD.toHex()), saved)
        assertEquals(listOf(5L), stops)
        assertEquals(listOf(true), messagesLeft, "The next read sends it")

        // While it isn't listed, also after a restart, it may still be on its way until the feed was read whole.
        val tries = listOf(sut, create(ioDispatcher))
        for (next in tries) {
            assertEquals(PaykitAllowanceError.Unavailable, next.propose(CONTACT, TERMS, LIMITS).exceptionOrNull())
        }
        readsWhole = true
        onReceive = { whenever(wallet.allowances()).thenReturn(allowanceList(proposed)) }
        for (next in tries) {
            wasReadWhole = false
            assertEquals(ALREADY_SET, next.propose(CONTACT, TERMS, LIMITS).exceptionOrNull())
        }
        verify(wallet).proposeExecutableAllowance(any(), any(), any())
    }

    @Test
    fun `an end stopped once it was kept is over all the same, and is made again until it is listed so`() = runTest {
        val sut = create(StandardTestDispatcher(testScheduler))
        val accepted = allowance(AllowanceStatus.ACCEPTED)
        val noAnswer = noAnswer()
        val stopped = CompletableDeferred<Unit>()
        whenever(wallet.allowances()).thenReturn(allowanceList(accepted))
        whenever(wallet.endAllowance(any())).doSuspendableAnswer {
            stopped.await()
            throw noAnswer
        }
        sut.refresh()
        val stops = stopsOf(wallet) { stopped.complete(Unit) }

        assertTrue(withTimeout(60.seconds) { sut.end(RECORD.toHex()) }.isSuccess)

        assertEquals(listOf(5L), stops)
        assertEquals(AllowanceStatus.ENDED, sut.entries.value?.single()?.lifecycle)
        sut.afterReceive(wallet)
        verify(wallet, times(2)).endAllowance(RECORD)
        whenever(wallet.allowances()).thenReturn(allowanceList(accepted.copy(status = AllowanceStatus.ENDED)))
        repeat(2) { sut.afterReceive(wallet) }
        verify(wallet, times(2)).endAllowance(RECORD)
    }

    @Test
    fun `an answer to the user counts before the Allowances are read again, and none counts without one`() = runTest {
        val id = RECORD.toHex()
        whenever(wallet.acceptAllowance(any())).thenReturn("message")
        whenever(wallet.rejectAllowance(any())).thenReturn("message")
        for (call in listOf<suspend () -> Result<Unit>>({ sut.accept(id) }, { sut.reject(id) })) {
            answered.clear()
            var known = emptyList<String>()
            whenever(wallet.allowances()).thenAnswer {
                known = answered.toList()
                allowanceList(offer())
            }
            assertTrue(call().isSuccess)
            assertEquals(listOf(id), known)
        }

        val noAnswer = noAnswer()
        whenever(wallet.allowances()).thenReturn(allowanceList(offer()))
        whenever(wallet.rejectAllowance(any())).thenAnswer { throw noAnswer }
        answered.clear()
        assertEquals<Throwable?>(noAnswer, sut.reject(id).exceptionOrNull())
        assertEquals(emptyList(), answered)
    }

    @Test
    fun `an end counts as answered only once Paykit lists it as recorded, whatever its call said`() = runTest {
        val accepted = allowance(AllowanceStatus.ACCEPTED)
        val ended = allowance(AllowanceStatus.ENDED).copy(acceptanceCreatedAtMs = 1uL)
        val lists = mapOf<String, Pair<() -> AllowanceList, Boolean>>(
            "recorded" to ({ allowanceList(ended) } to true),
            "not recorded" to ({ allowanceList(ended.copy(endNotRecorded = true)) } to false),
            "still open" to ({ allowanceList(accepted) } to false),
            "not listed" to ({ allowanceList() } to false),
            "not read" to ({ error("The store can't be read") } to false),
        )
        for ((name, case) in lists) {
            for (error in listOf(null, noAnswer())) {
                assertEquals(case.second, isAnsweredByEnd(accepted, error, case.first), "$name: $error")
            }
        }
    }

    @Test
    fun `an own offer taken back counts as answered once it is gone from a whole list, unless its call failed`() =
        runTest {
            val offered = allowance(AllowanceStatus.PROPOSED).copy(proposedHere = true)
            val lists = mapOf(
                "gone" to (allowanceList() to true),
                "ended" to (allowanceList(offered.copy(status = AllowanceStatus.ENDED)) to true),
                "only kept" to (allowanceList(offered) to false),
                "not whole yet" to (allowanceList(complete = false) to false),
                "one left out" to (allowanceList(leftOut = 1uL) to false),
            )
            for ((name, case) in lists) {
                assertEquals(case.second, isAnsweredByEnd(offered, error = null) { case.first }, name)
            }

            assertFalse(isAnsweredByEnd(offered, noAnswer()) { allowanceList() })
        }

    /** Whether the end of [view] counts as answered with what is [listed] after its call, which fails with [error]. */
    private suspend fun isAnsweredByEnd(
        view: AllowanceView,
        error: Throwable?,
        listed: () -> AllowanceList,
    ): Boolean {
        journal.update({ true }) { PaykitAllowanceState() }
        answered.clear()
        var isAsked = false
        // Not with `whenever`, which would ask what was set before.
        doAnswer { if (isAsked) listed() else allowanceList(view) }.whenever(wallet).allowances()
        doAnswer {
            isAsked = true
            error?.let { throw it }
            "message"
        }.whenever(wallet).endAllowance(any())

        assertTrue(sut.end(RECORD.toHex()).isSuccess)
        return answered == listOf(RECORD.toHex())
    }

    @Test
    fun `a stop that fails leaves the call to its own answer`() = runTest {
        val sut = create(StandardTestDispatcher(testScheduler))
        whenever(wallet.allowances()).thenReturn(allowanceList(offer()))
        whenever(wallet.rejectAllowance(any())).doSuspendableAnswer {
            delay(20.seconds)
            "message"
        }
        val stops = stopsOf(wallet) { error("object has already been destroyed") }

        assertTrue(sut.reject(RECORD.toHex()).isSuccess)

        assertEquals(listOf(5L), stops)
    }

    @Test
    fun `nothing is stopped once its answer came, or that goes on by itself`() = runTest {
        val sut = create(StandardTestDispatcher(testScheduler))
        val stops = stopsOf(wallet)
        whenever(wallet.allowances()).thenReturn(allowanceList(offer()))
        whenever(wallet.rejectAllowance(any())).doSuspendableAnswer {
            delay(4.seconds)
            "message"
        }
        assertTrue(sut.reject(RECORD.toHex()).isSuccess)
        advanceTimeBy(20.seconds)
        assertEquals(emptyList(), stops, "answered")

        // After a read of the feed: an offer, an accepted Allowance, and an end made again.
        val ended = ByteArray(8) { 6 }
        journal.update({ true }) { it.copy(endingAllowances = setOf(ended.toHex())) }
        whenever(wallet.allowances()).thenReturn(
            allowanceList(
                offer(),
                allowance(AllowanceStatus.ACCEPTED).copy(record = OTHER_RECORD),
                allowance(AllowanceStatus.ACCEPTED).copy(record = ended),
            ),
        )
        whenever(wallet.acceptAllowance(any())).doSuspendableAnswer {
            delay(20.seconds)
            "message"
        }
        whenever(wallet.resumeAllowanceExecutor(any())).doSuspendableAnswer { delay(20.seconds) }
        whenever(wallet.endAllowance(any())).doSuspendableAnswer {
            delay(20.seconds)
            "message"
        }
        sut.afterReceive(wallet)
        verify(wallet).acceptAllowance(RECORD)
        verify(wallet).resumeAllowanceExecutor(OTHER_RECORD)
        verify(wallet).endAllowance(ended)
        assertEquals(emptyList(), stops, "by itself")
    }

    @Test
    fun `a closing wallet waits until the limits of a proposal are kept`() = runTest {
        whenever(wallet.allowances()).thenReturn(allowanceList())
        whenever(wallet.proposeExecutableAllowance(any(), any(), any()))
            .thenReturn(SentAllowance(RECORD, "id", "message", mock()))
        val writing = CompletableDeferred<Unit>()
        val written = CompletableDeferred<Unit>()
        whenever(keychain.upsertString(any(), any())).doSuspendableAnswer {
            writing.complete(Unit)
            written.await()
        }
        val proposal = async { sut.propose(CONTACT, TERMS, LIMITS) }
        writing.await()

        val closing = async { sut.awaitLimits() }
        runCurrent()
        assertFalse(closing.isCompleted, "The wipe would clear the keychain before this write")

        written.complete(Unit)
        closing.await()
        assertTrue(proposal.await().isSuccess)
    }

    @Test
    fun `a restored wallet shows the picked dollars, and resumes and accepts nothing by itself`() = runTest {
        val limits = """{"${RECORD.toHex()}":{"limits":{"perPaymentUsd":5,"monthlyUsd":50}}}"""
        val restored = """{"allowances":{"${IDENTITY.toHex()}":$limits}}"""
        walletBackup.update { it + Json.decodeFromString<PaykitWalletBackup>(restored) }
        val asked = allowance(AllowanceStatus.PROPOSED).copy(record = ByteArray(8) { 4 })
        whenever(wallet.allowances())
            .thenReturn(allowanceList(allowance(AllowanceStatus.ACCEPTED).copy(resumeNeeded = true), asked))

        sut.afterReceive(wallet)

        assertEquals(listOf(LIMITS, null), sut.entries.value?.map { it.limits })
        verify(wallet, never()).resumeAllowanceExecutor(any())
        verify(wallet, never()).confirmAllowanceResume(any(), any())
        verify(wallet, never()).acceptExecutableAllowance(any(), any())
        assertEquals(0, storeChanges)
    }

    @Test
    fun `a proposal without an answer fails at once, and the next try finds the one that went out`() = runTest {
        val proposed = allowance(AllowanceStatus.PROPOSED).copy(proposedHere = true)
        val noAnswer = noAnswer()
        var reads = 0
        whenever(wallet.allowances()).thenReturn(allowanceList())
        whenever(wallet.proposeExecutableAllowance(any(), any(), any())).thenAnswer { throw noAnswer }
        readsWhole = true
        onReceive = {
            reads++
            whenever(wallet.allowances()).thenReturn(allowanceList(proposed))
        }

        assertEquals(noAnswer, sut.propose(CONTACT, TERMS, LIMITS).exceptionOrNull(), "The sheet stays open")
        assertEquals(0, reads, "Another read would wait as long for the server again")
        assertEquals(listOf(false), messagesLeft, "The feed isn't read at once either")

        assertEquals(ALREADY_SET, sut.propose(CONTACT, TERMS, LIMITS).exceptionOrNull(), "The sheet shows that one")

        assertEquals(1, reads)
        verify(wallet).proposeExecutableAllowance(any(), any(), any())
        assertEquals(listOf(RECORD.toHex()), sut.entries.value?.map { it.id })
    }

    @Test
    fun `an allowance found again keeps the dollars picked for it, also when the rate changed since`() = runTest {
        val proposed = allowance(AllowanceStatus.PROPOSED).copy(proposedHere = true, terms = TERMS)
        readsWhole = true
        onReceive = { whenever(wallet.allowances()).thenReturn(allowanceList(proposed)) }

        // Looked for at once after a failure that leaves it open.
        whenever(wallet.allowances()).thenReturn(allowanceList())
        val unknown = WalletException.OutcomeUnknown(mock())
        whenever(wallet.proposeExecutableAllowance(any(), any(), any())).thenAnswer { throw unknown }
        assertEquals(Result.success(RECORD.toHex()), sut.propose(CONTACT, TERMS, LIMITS))
        assertEquals(LIMITS, sut.entries.value?.single()?.limits)

        // Looked for by the next try after no answer.
        walletBackup.update { PaykitWalletBackup() }
        whenever(wallet.allowances()).thenReturn(allowanceList())
        val noAnswer = noAnswer()
        whenever(wallet.proposeExecutableAllowance(any(), any(), any())).thenAnswer { throw noAnswer }
        assertEquals(noAnswer, sut.propose(CONTACT, TERMS, LIMITS).exceptionOrNull())
        val nextTerms = PaykitWalletAllowances.terms(perPaymentSats = 5_010uL, monthlySats = 50_100uL)
        assertEquals(ALREADY_SET, sut.propose(CONTACT, nextTerms, OTHER_LIMITS).exceptionOrNull())
        assertEquals(LIMITS, sut.entries.value?.single()?.limits)
    }

    @Test
    fun `a found allowance takes no dollars of the try when its contact proposed it or it has its own`() = runTest {
        val theirs = allowance(AllowanceStatus.ACCEPTED).copy(terms = TERMS)
        val mine = theirs.copy(proposedHere = true)
        val noAnswer = noAnswer()
        whenever(wallet.allowances()).thenReturn(allowanceList())
        whenever(wallet.proposeExecutableAllowance(any(), any(), any())).thenAnswer { throw noAnswer }
        assertEquals(noAnswer, sut.propose(CONTACT, TERMS, OTHER_LIMITS).exceptionOrNull())
        whenever(wallet.allowances()).thenReturn(allowanceList(theirs))
        assertEquals(ALREADY_SET, sut.propose(CONTACT, TERMS, OTHER_LIMITS).exceptionOrNull())
        assertNull(sut.entries.value?.single()?.limits)

        walletBackup.update { it.withAllowanceLimits(IDENTITY, RECORD.toHex(), LIMITS) }
        whenever(wallet.allowances()).thenReturn(allowanceList(mine))
        assertEquals(ALREADY_SET, sut.propose(CONTACT, TERMS, OTHER_LIMITS).exceptionOrNull())
        assertEquals(LIMITS, sut.entries.value?.single()?.limits)
    }

    @Test
    fun `an allowance found without a try before takes no dollars, however often the user tries`() = runTest {
        val elsewhere = allowance(AllowanceStatus.PROPOSED).copy(proposedHere = true, terms = TERMS)
        val listed = listOf(RECORD.toHex())
        whenever(wallet.allowances()).thenReturn(allowanceList(elsewhere))

        assertEquals(ALREADY_SET, sut.propose(CONTACT, TERMS, LIMITS).exceptionOrNull())
        assertEquals(ALREADY_SET, sut.propose(CONTACT, TERMS, LIMITS, listed).exceptionOrNull())

        assertNull(sut.entries.value?.single()?.limits)
    }

    @Test
    fun `a try whose outcome nobody knew when the app was closed is still found before another goes out`() = runTest {
        val proposed = allowance(AllowanceStatus.PROPOSED).copy(proposedHere = true, terms = TERMS)
        val listed = listOf(RECORD.toHex())
        val noAnswer = noAnswer()
        val calls = mapOf<String, suspend () -> SentAllowance>(
            "without an answer" to { throw noAnswer },
            "during the call" to { awaitCancellation() },
            "as the wallet closed" to { throw WalletException.Closed() },
        )
        var reads = 0
        readsWhole = true
        onReceive = { reads++ }
        for ((name, call) in calls) {
            clearInvocations(wallet)
            walletBackup.update { PaykitWalletBackup() }
            whenever(wallet.allowances()).thenReturn(allowanceList())
            doSuspendableAnswer { call() }.whenever(wallet).proposeExecutableAllowance(any(), any(), any())
            wasReadWhole = true
            reads = 0
            val proposal = launch { create().propose(CONTACT, TERMS, LIMITS) }
            runCurrent()
            proposal.cancelAndJoin()
            assertEquals(0, reads, "Left to the next try: $name")

            // The list has it by the next start.
            whenever(wallet.allowances()).thenReturn(allowanceList(proposed))
            repeat(2) {
                val next = create()
                assertEquals(ALREADY_SET, next.propose(CONTACT, TERMS, OTHER_LIMITS, listed).exceptionOrNull(), name)
                assertEquals(LIMITS, next.entries.value?.single()?.limits, name)
            }
            verify(wallet).proposeExecutableAllowance(any(), any(), any())

            create().onShown(CONTACT, RECORD.toHex())
            doReturn(SentAllowance(ByteArray(8) { 4 }, "id", "message", mock()))
                .whenever(wallet).proposeExecutableAllowance(any(), any(), any())
            assertTrue(create().propose(CONTACT, TERMS, LIMITS, listed).isSuccess, "The user wants another: $name")
            assertTrue(create().propose(CONTACT, TERMS, LIMITS, listed).isSuccess, "The one before went out: $name")
            create().onShown(CONTACT, OTHER_RECORD.toHex())
        }
    }

    @Test
    fun `a proposal that surely didn't go out leaves an earlier try as it was, and none without one`() = runTest {
        val proposed = allowance(AllowanceStatus.PROPOSED).copy(proposedHere = true, terms = TERMS)
        val listed = listOf(RECORD.toHex())
        val refused = WalletException.Recovery(mock())
        readsWhole = true
        whenever(wallet.allowances()).thenReturn(allowanceList())
        whenever(wallet.proposeExecutableAllowance(any(), any(), any())).thenAnswer { throw refused }
        assertEquals(refused, create().propose(CONTACT, TERMS, LIMITS).exceptionOrNull())
        assertEquals(emptyMap(), journal.read().openTries)

        val noAnswer = noAnswer()
        whenever(wallet.proposeExecutableAllowance(any(), any(), any())).thenAnswer { throw noAnswer }
        assertEquals(noAnswer, create().propose(CONTACT, TERMS, LIMITS).exceptionOrNull())
        val open = journal.read().openTries
        whenever(wallet.proposeExecutableAllowance(any(), any(), any())).thenAnswer { throw refused }
        assertEquals(refused, create().propose(CONTACT, TERMS, OTHER_LIMITS).exceptionOrNull())
        assertEquals(open, journal.read().openTries)

        whenever(wallet.allowances()).thenReturn(allowanceList(proposed))
        val next = create()
        assertEquals(ALREADY_SET, next.propose(CONTACT, TERMS, OTHER_LIMITS, listed).exceptionOrNull())
        assertEquals(LIMITS, next.entries.value?.single()?.limits)
    }

    @Test
    fun `no proposal goes out that a next try couldn't look for`() = runTest {
        whenever(wallet.allowances()).thenReturn(allowanceList())
        File(folder.root, "allowances.json").writeText("no json")

        assertTrue(sut.propose(CONTACT, TERMS, LIMITS).isFailure)

        verify(wallet, never()).proposeExecutableAllowance(any(), any(), any())
    }

    @Test
    fun `a save that can't be written sends nothing, and one that went out is found all the same`() = runTest {
        val temporary = File(folder.root, "allowances.json.tmp")
        val sent = allowance(AllowanceStatus.PROPOSED).copy(proposedHere = true, terms = TERMS)
        journal.update { it.copy(manualRequests = setOf("request")) }
        whenever(wallet.allowances()).thenReturn(allowanceList())
        assertTrue(temporary.mkdir())

        assertTrue(sut.propose(CONTACT, TERMS, LIMITS).isFailure)

        verify(wallet, never()).proposeExecutableAllowance(any(), any(), any())
        assertEquals(setOf("request"), journal.read().manualRequests)

        assertTrue(temporary.delete())
        whenever(wallet.proposeExecutableAllowance(any(), any(), any())).doSuspendableAnswer {
            temporary.mkdir()
            SentAllowance(RECORD, "id", "message", mock())
        }
        assertEquals(Result.success(RECORD.toHex()), create().propose(CONTACT, TERMS, LIMITS))
        assertTrue(temporary.delete())
        whenever(wallet.allowances()).thenReturn(allowanceList(sent))
        val next = create().propose(CONTACT, TERMS, OTHER_LIMITS, listOf(RECORD.toHex()))
        assertEquals(ALREADY_SET, next.exceptionOrNull())
    }

    @Test
    fun `an allowance whose success wasn't shown is the one of the next save, with its dollars`() = runTest {
        val sent = allowance(AllowanceStatus.PROPOSED).copy(proposedHere = true, terms = TERMS)
        val listed = listOf(RECORD.toHex())
        readsWhole = true
        for (closesBeforeDollars in listOf(true, false)) {
            clearInvocations(wallet)
            walletBackup.update { PaykitWalletBackup() }
            // The next step after the proposal went out keeps the dollars.
            var closesNext = false
            whenever(wallet.identity()).doSuspendableAnswer {
                if (closesNext) {
                    closesNext = false
                    awaitCancellation()
                }
                IDENTITY
            }
            whenever(wallet.allowances()).thenReturn(allowanceList())
            whenever(wallet.proposeExecutableAllowance(any(), any(), any())).doSuspendableAnswer {
                closesNext = closesBeforeDollars
                SentAllowance(RECORD, "id", "message", mock())
            }
            val proposal = launch { create().propose(CONTACT, TERMS, LIMITS) }
            runCurrent()
            proposal.cancelAndJoin()

            // The list has it by the next start.
            whenever(wallet.allowances()).thenReturn(allowanceList(sent))
            doReturn(SentAllowance(OTHER_RECORD, "id", "message", mock()))
                .whenever(wallet).proposeExecutableAllowance(any(), any(), any())
            repeat(2) {
                val next = create()
                val result = next.propose(CONTACT, TERMS, OTHER_LIMITS, listed)
                assertEquals(ALREADY_SET, result.exceptionOrNull(), "$closesBeforeDollars")
                assertEquals(LIMITS, next.entries.value?.single()?.limits, "$closesBeforeDollars")
            }
            verify(wallet).proposeExecutableAllowance(any(), any(), any())

            create().onShown(CONTACT, RECORD.toHex())
            assertTrue(create().propose(CONTACT, TERMS, LIMITS, listed).isSuccess, "The user wants another")
            create().onShown(CONTACT, OTHER_RECORD.toHex())
        }
    }

    @Test
    fun `a save stays open, also once its allowance was shown, until the wallet backup has the dollars`() = runTest {
        val sent = allowance(AllowanceStatus.PROPOSED).copy(proposedHere = true, terms = TERMS)
        val listed = listOf(RECORD.toHex())
        var isFull = true
        var kept: String? = null
        whenever(keychain.upsertString(any(), any())).doSuspendableAnswer {
            if (isFull) throw IOException("full")
            kept = it.getArgument(1)
        }
        whenever(keychain.loadString(any())).thenAnswer { kept }
        whenever(wallet.allowances()).thenReturn(allowanceList())
        whenever(wallet.proposeExecutableAllowance(any(), any(), any()))
            .thenReturn(SentAllowance(RECORD, "id", "message", mock()))
        assertTrue(sut.propose(CONTACT, TERMS, LIMITS).isSuccess)
        whenever(wallet.allowances()).thenReturn(allowanceList(sent))

        repeat(2) {
            create().onShown(CONTACT, RECORD.toHex())
            val next = create().propose(CONTACT, TERMS, OTHER_LIMITS, listed)
            assertEquals(ALREADY_SET, next.exceptionOrNull(), "The dollars are kept nowhere else")
        }

        isFull = false
        create().onShown(CONTACT, RECORD.toHex())
        assertEquals(mapOf(RECORD.toHex() to LIMITS), walletBackup.load().allowanceLimits(IDENTITY))
        assertEquals(emptyMap(), journal.read().openTries)
    }

    @Test
    fun `a save that could keep neither its allowance nor its dollars stays open once that was shown`() = runTest {
        val temporary = File(folder.root, "allowances.json.tmp")
        val sent = allowance(AllowanceStatus.PROPOSED).copy(proposedHere = true, terms = TERMS)
        val listed = listOf(RECORD.toHex())
        for (isListed in listOf(false, true)) {
            clearInvocations(wallet)
            var isFull = false
            var kept: String? = null
            whenever(keychain.upsertString(any(), any())).doSuspendableAnswer {
                if (isFull) throw IOException("full")
                kept = it.getArgument(1)
            }
            whenever(keychain.loadString(any())).thenAnswer { kept }
            whenever(wallet.allowances()).thenReturn(allowanceList())
            whenever(wallet.proposeExecutableAllowance(any(), any(), any())).doSuspendableAnswer {
                isFull = temporary.mkdir()
                SentAllowance(RECORD, "id", "message", mock())
            }
            val shown = create()
            assertTrue(shown.propose(CONTACT, TERMS, LIMITS).isSuccess)
            isFull = !temporary.delete()
            whenever(wallet.allowances()).thenReturn(allowanceList(sent))
            if (isListed) shown.refresh()

            shown.onShown(CONTACT, RECORD.toHex())

            val next = create()
            assertEquals(ALREADY_SET, next.propose(CONTACT, TERMS, OTHER_LIMITS, listed).exceptionOrNull(), "$isListed")
            assertEquals(LIMITS, next.entries.value?.single()?.limits, "$isListed")
            verify(wallet).proposeExecutableAllowance(any(), any(), any())
            next.onShown(CONTACT, RECORD.toHex())
            assertEquals(emptyMap(), journal.read().openTries, "$isListed")
        }
    }

    @Test
    fun `a save stays open while it can't be read as its allowance is shown`() = runTest {
        var isFull = true
        whenever(keychain.upsertString(any(), any())).doSuspendableAnswer { if (isFull) throw IOException("full") }
        whenever(wallet.allowances()).thenReturn(allowanceList())
        whenever(wallet.proposeExecutableAllowance(any(), any(), any()))
            .thenReturn(SentAllowance(RECORD, "id", "message", mock()))
        assertTrue(sut.propose(CONTACT, TERMS, LIMITS).isSuccess)
        isFull = false

        onFileRead = {
            onFileRead = {}
            throw IOException("unreadable")
        }
        sut.onShown(CONTACT, RECORD.toHex())

        assertEquals(LIMITS, journal.read().openTries.values.single().limits)
    }

    @Test
    fun `an open save shows its own allowance before one the contact proposed, which doesn't end it`() = runTest {
        val mine = allowance(AllowanceStatus.PROPOSED).copy(proposedHere = true, terms = TERMS)
        val theirs = allowance(AllowanceStatus.ACCEPTED).copy(record = OTHER_RECORD, terms = TERMS)
        val listed = listOf(OTHER_RECORD.toHex(), RECORD.toHex())
        val noAnswer = noAnswer()
        readsWhole = true
        for (comesLater in listOf(false, true)) {
            clearInvocations(wallet)
            whenever(wallet.allowances()).thenReturn(allowanceList())
            whenever(wallet.proposeExecutableAllowance(any(), any(), any())).thenAnswer { throw noAnswer }
            assertEquals(noAnswer, sut.propose(CONTACT, TERMS, LIMITS).exceptionOrNull())

            if (comesLater) {
                whenever(wallet.allowances()).thenReturn(allowanceList(theirs))
                val result = sut.propose(CONTACT, TERMS, OTHER_LIMITS, listed.take(1))
                assertEquals(OTHER_ALREADY_SET, result.exceptionOrNull())
                sut.onShown(CONTACT, OTHER_RECORD.toHex())
            }
            whenever(wallet.allowances()).thenReturn(allowanceList(theirs, mine))
            val result = sut.propose(CONTACT, TERMS, OTHER_LIMITS, listed)
            assertEquals(ALREADY_SET, result.exceptionOrNull(), "$comesLater")
            assertEquals(listOf(null, LIMITS), sut.entries.value?.map { it.limits }, "$comesLater")
            verify(wallet).proposeExecutableAllowance(any(), any(), any())
            sut.onShown(CONTACT, RECORD.toHex())
        }
    }

    @Test
    fun `word that an allowance was shown never ends a newer save`() = runTest {
        readsWhole = true
        val second = allowance(AllowanceStatus.PROPOSED)
            .copy(record = OTHER_RECORD, proposedHere = true, terms = TERMS)
        for (status in listOf(AllowanceStatus.PROPOSED, AllowanceStatus.ENDED)) {
            for (isAnswered in listOf(true, false)) {
                val name = "The first one: $status, answered: $isAnswered"
                val first = allowance(status).copy(proposedHere = true, terms = TERMS)
                whenever(wallet.allowances()).thenReturn(allowanceList())
                doReturn(SentAllowance(RECORD, "id", "message", mock()))
                    .whenever(wallet).proposeExecutableAllowance(any(), any(), any())
                assertTrue(sut.propose(CONTACT, TERMS, LIMITS).isSuccess, name)
                whenever(wallet.allowances()).thenReturn(allowanceList(first))
                // Before that, none goes out beside an open one.
                if (status == AllowanceStatus.PROPOSED) sut.onShown(CONTACT, RECORD.toHex())
                val noAnswer = noAnswer()
                doSuspendableAnswer {
                    if (!isAnswered) throw noAnswer
                    SentAllowance(OTHER_RECORD, "id", "message", mock())
                }.whenever(wallet).proposeExecutableAllowance(any(), any(), any())
                val newer = sut.propose(CONTACT, TERMS, LIMITS, listOf(RECORD.toHex()))
                assertEquals(noAnswer.takeUnless { isAnswered }, newer.exceptionOrNull(), name)

                sut.onShown(CONTACT, RECORD.toHex())

                whenever(wallet.allowances()).thenReturn(allowanceList(first, second))
                val result = sut.propose(CONTACT, TERMS, LIMITS, listOf(RECORD.toHex(), OTHER_RECORD.toHex()))
                assertEquals(OTHER_ALREADY_SET, result.exceptionOrNull(), name)
                sut.onShown(CONTACT, OTHER_RECORD.toHex())
                assertTrue(journal.read().openTries.isEmpty(), name)
            }
        }
    }

    @Test
    fun `a save right after an allowance was shown waits until that is noted`() = runTest {
        readsWhole = true
        whenever(wallet.allowances()).thenReturn(allowanceList())
        whenever(wallet.proposeExecutableAllowance(any(), any(), any()))
            .thenReturn(SentAllowance(RECORD, "id", "message", mock()))
        assertTrue(sut.propose(CONTACT, TERMS, LIMITS).isSuccess)
        val first = allowance(AllowanceStatus.PROPOSED).copy(proposedHere = true, terms = TERMS)
        whenever(wallet.allowances()).thenReturn(allowanceList(first))
        val identity = wallet.identity()
        val noted = CompletableDeferred<Unit>()
        var asked = 0
        doSuspendableAnswer {
            if (++asked == 1) noted.await()
            identity
        }.whenever(wallet).identity()

        sut.onShown(CONTACT, RECORD.toHex())
        val second = async { sut.propose(CONTACT, TERMS, LIMITS, listOf(RECORD.toHex())) }
        runCurrent()
        noted.complete(Unit)

        assertTrue(second.await().isSuccess)
        verify(wallet, times(2)).proposeExecutableAllowance(any(), any(), any())
    }

    @Test
    fun `an allowance shown twice is noted as seen once`() = runTest {
        val noAnswer = noAnswer()
        whenever(wallet.allowances()).thenReturn(allowanceList())
        whenever(wallet.proposeExecutableAllowance(any(), any(), any())).thenAnswer { throw noAnswer }
        assertEquals(noAnswer, sut.propose(CONTACT, TERMS, LIMITS).exceptionOrNull())
        val another = allowance(AllowanceStatus.PROPOSED).copy(record = OTHER_RECORD)
        whenever(wallet.allowances()).thenReturn(allowanceList(another))
        sut.refresh()

        repeat(2) { sut.onShown(CONTACT, OTHER_RECORD.toHex()) }

        assertEquals(listOf(OTHER_RECORD.toHex()), journal.read().openTries.values.single().seen)
    }

    @Test
    fun `an answer that comes after a sign-out leaves no try to the identity that signs in next`() = runTest {
        val answer = CompletableDeferred<Unit>()
        whenever(wallet.allowances()).thenReturn(allowanceList())
        whenever(wallet.proposeExecutableAllowance(any(), any(), any())).doSuspendableAnswer {
            answer.await()
            throw noAnswer()
        }
        val proposal = launch { sut.propose(CONTACT, TERMS, LIMITS) }
        runCurrent()

        // The file stays, as beside a store that also holds the next identity's app.
        openWallet = null
        sut.reset()
        val theirs = allowance(AllowanceStatus.ACCEPTED).copy(terms = TERMS)
        val next = mock<NativeWallet> {
            onBlocking { identity() } doReturn ByteArray(32) { 6 }
            onBlocking { allowanceResume(any()) } doReturn AllowanceResume.NotOffered(ResumeUnavailable.NOT_HELD)
            onBlocking { allowances() } doReturn allowanceList(theirs)
            onBlocking { proposeExecutableAllowance(any(), any(), any()) } doReturn
                SentAllowance(ByteArray(8) { 4 }, "id", "message", mock())
        }
        openWallet = next
        answer.complete(Unit)
        proposal.join()

        wasReadWhole = true
        val listed = listOf(RECORD.toHex())
        assertTrue(sut.propose(CONTACT, TERMS, LIMITS, listed).isSuccess)

        // The identity it was made for finds it once it is back.
        openWallet = wallet
        whenever(wallet.allowances()).thenReturn(allowanceList(theirs.copy(proposedHere = true)))
        assertEquals(ALREADY_SET, sut.propose(CONTACT, TERMS, OTHER_LIMITS, listed).exceptionOrNull())
        assertEquals(LIMITS, sut.entries.value?.single()?.limits)
    }

    @Test
    fun `an allowance that isn't the one of the save never passes for it, and shows its own limits`() = runTest {
        val unknown = WalletException.OutcomeUnknown(mock())
        whenever(wallet.proposeExecutableAllowance(any(), any(), any())).thenAnswer { throw unknown }
        readsWhole = true
        val others = mapOf(
            "with other limits" to allowance(AllowanceStatus.PROPOSED).copy(proposedHere = true),
            "proposed by the contact" to allowance(AllowanceStatus.ACCEPTED).copy(terms = TERMS),
        )
        for ((name, other) in others) {
            whenever(wallet.allowances()).thenReturn(allowanceList())
            onReceive = { whenever(wallet.allowances()).thenReturn(allowanceList(other)) }

            assertEquals(unknown, sut.propose(CONTACT, TERMS, LIMITS).exceptionOrNull(), name)

            assertEquals(ALREADY_SET, sut.propose(CONTACT, TERMS, LIMITS).exceptionOrNull(), name)
            assertNull(sut.entries.value?.single()?.limits, name)
        }
    }

    @Test
    fun `a try after one that may have gone out finds that one, however the key of the contact is written`() = runTest {
        val withoutPrefix = CONTACT.removePrefix("pubky")
        val noAnswer = noAnswer()
        val listed = listOf(RECORD.toHex())
        whenever(wallet.allowances()).thenReturn(allowanceList())
        whenever(wallet.proposeExecutableAllowance(any(), any(), any())).thenAnswer { throw noAnswer }
        readsWhole = true
        onReceive = {
            val proposed = allowance(AllowanceStatus.PROPOSED).copy(proposedHere = true, terms = TERMS)
            whenever(wallet.allowances()).thenReturn(allowanceList(proposed))
        }
        assertEquals(noAnswer, sut.propose(CONTACT, TERMS, LIMITS).exceptionOrNull())

        assertEquals(ALREADY_SET, sut.propose(withoutPrefix, TERMS, LIMITS, listed).exceptionOrNull())
        verify(wallet).proposeExecutableAllowance(any(), any(), any())

        sut.onShown(withoutPrefix, RECORD.toHex())
        assertEquals(noAnswer, sut.propose(CONTACT, TERMS, LIMITS, listed).exceptionOrNull(), "The user wants another")
        verify(wallet, times(2)).proposeExecutableAllowance(any(), any(), any())
    }

    // The first one came with a regular read. The list has it by the next try, but nothing says that the user looked
    // at it.
    @Test
    fun `a try after one that may have gone out finds that one, also when it is listed and the limits differ`() =
        runTest {
            val first = allowance(AllowanceStatus.PROPOSED).copy(proposedHere = true, terms = TERMS)
            val other = allowance(AllowanceStatus.ACCEPTED).copy(record = ByteArray(8) { 5 })
            val lower = PaykitWalletAllowances.terms(perPaymentSats = 1_000uL, monthlySats = 10_000uL)
            val lowerLimits = PaykitAllowanceLimits(perPaymentUsd = 1, monthlyUsd = 10)
            val seen = listOf(other.record.toHex())
            readsWhole = true
            for (error in listOf(noAnswer(), WalletException.Storage(StorageException.Full()))) {
                clearInvocations(wallet)
                whenever(wallet.allowances()).thenReturn(allowanceList(other))
                whenever(wallet.proposeExecutableAllowance(any(), any(), any())).thenAnswer { throw error }
                assertEquals(error, sut.propose(CONTACT, TERMS, LIMITS, seen).exceptionOrNull())

                whenever(wallet.allowances()).thenReturn(allowanceList(other, first))
                doReturn(SentAllowance(OTHER_RECORD, "id", "message", mock()))
                    .whenever(wallet).proposeExecutableAllowance(any(), any(), any())
                sut.refresh()
                val listed = seen + RECORD.toHex()
                // The second time as after a sheet that was closed before it could show the first one.
                repeat(2) {
                    val result = sut.propose(CONTACT, lower, lowerLimits, listed)
                    assertEquals(ALREADY_SET, result.exceptionOrNull(), "$error")
                }
                verify(wallet).proposeExecutableAllowance(any(), any(), any())

                sut.onShown(CONTACT, RECORD.toHex())
                assertTrue(sut.propose(CONTACT, lower, lowerLimits, listed).isSuccess, "The user wants another: $error")
                verify(wallet, times(2)).proposeExecutableAllowance(any(), any(), any())
                sut.onShown(CONTACT, OTHER_RECORD.toHex())
            }
        }

    @Test
    fun `a proposal that failed says so before the list is read again, which can wait for another call`() = runTest {
        val listed = CompletableDeferred<Unit>()
        whenever(wallet.allowances()).thenReturn(allowanceList())
        whenever(wallet.proposeExecutableAllowance(any(), any(), any())).doSuspendableAnswer {
            whenever(wallet.allowances()).doSuspendableAnswer {
                listed.await()
                allowanceList(allowance(AllowanceStatus.ACCEPTED))
            }
            throw noAnswer()
        }

        val proposal = async { sut.propose(CONTACT, TERMS, LIMITS) }
        runCurrent()
        assertTrue(proposal.isCompleted, "The user would wait for that call too")
        assertTrue(proposal.await().isFailure)

        listed.complete(Unit)
        runCurrent()
        assertEquals(listOf(RECORD.toHex()), sut.entries.value?.map { it.id })
    }

    @Test
    fun `a proposal Paykit may have kept is looked for, and fails unless it is there`() = runTest {
        val proposed = allowance(AllowanceStatus.PROPOSED).copy(proposedHere = true, terms = TERMS)
        val keptBatch = mock<WalletFailure> { on { keptBatch() } doReturn ByteArray(1) }
        val errors = listOf(
            WalletException.OutcomeUnknown(mock()),
            WalletException.Recovery(keptBatch),
            WalletException.Storage(StorageException.Full()),
        )
        for (error in errors) {
            val looks = mapOf<String, suspend () -> Unit>(
                "there" to { whenever(wallet.allowances()).thenReturn(allowanceList(proposed)) },
                "not there" to {},
                "not readable" to { throw WalletException.RetryLater(mock()) },
            )
            for ((name, look) in looks) {
                clearInvocations(wallet)
                whenever(wallet.allowances()).thenReturn(allowanceList())
                whenever(wallet.proposeExecutableAllowance(any(), any(), any())).thenAnswer { throw error }
                wasReadWhole = true
                readsWhole = true
                onReceive = look

                val result = sut.propose(CONTACT, TERMS, LIMITS)

                val expected = if (name == "there") Result.success(RECORD.toHex()) else Result.failure(error)
                assertEquals(expected, result, "$name: $error")
                verify(wallet).proposeExecutableAllowance(any(), any(), any())
            }
        }

        onReceive = {}
        val refused = WalletException.Recovery(mock())
        wasReadWhole = true
        whenever(wallet.proposeExecutableAllowance(any(), any(), any())).thenAnswer { throw refused }
        assertEquals(refused, sut.propose(CONTACT, TERMS, LIMITS).exceptionOrNull(), "Nothing of it is kept")
        openWallet = null
        assertTrue(sut.propose(CONTACT, TERMS, LIMITS).isFailure, "Nothing was sent without a wallet")
    }

    @Test
    fun `an earlier proposal that the first feed read brings is the one, no second one goes out`() = runTest {
        val sent = allowance(AllowanceStatus.PROPOSED).copy(proposedHere = true)
        val accepted = allowance(AllowanceStatus.ACCEPTED)
        whenever(wallet.proposeExecutableAllowance(any(), any(), any()))
            .thenReturn(SentAllowance(ByteArray(8) { 4 }, "id", "message", mock()))
        readsWhole = true
        for (earlier in listOf(sent, accepted)) {
            wasReadWhole = false
            whenever(wallet.allowances()).thenReturn(allowanceList())
            sut.refresh()
            onReceive = { whenever(wallet.allowances()).thenReturn(allowanceList(earlier)) }

            assertEquals(ALREADY_SET, sut.propose(CONTACT, TERMS, LIMITS).exceptionOrNull(), "The sheet shows it")

            assertEquals(listOf(RECORD.toHex()), sut.entries.value?.map { it.id }, "The list shows it")
        }
        verify(wallet, never()).proposeExecutableAllowance(any(), any(), any())
    }

    @Test
    fun `an earlier proposal is the one also when the read that brings it fails before its end`() = runTest {
        val earlier = allowance(AllowanceStatus.PROPOSED).copy(proposedHere = true)
        for (failure in listOf(WalletException.RetryLater(mock()), null)) {
            wasReadWhole = false
            whenever(wallet.allowances()).thenReturn(allowanceList())
            sut.refresh()
            onReceive = {
                whenever(wallet.allowances()).thenReturn(allowanceList(earlier))
                failure?.let { throw it }
            }

            assertEquals(ALREADY_SET, sut.propose(CONTACT, TERMS, LIMITS).exceptionOrNull(), "$failure")
        }
        verify(wallet, never()).proposeExecutableAllowance(any(), any(), any())
    }

    @Test
    fun `an allowance goes out when the first read brings no proposal of this wallet for the contact`() = runTest {
        val sent = allowance(AllowanceStatus.PROPOSED).copy(proposedHere = true)
        val others = listOf(
            "one the user saw" to sent,
            "for another contact" to sent.copy(counterparty = ByteArray(32) { 2 }),
            "asked for by the contact" to allowance(AllowanceStatus.PROPOSED),
            "one the contact pays under" to sent.copy(role = AllowanceRole.ALLOWEE),
            "declined" to sent.copy(status = AllowanceStatus.REJECTED),
            "ended" to sent.copy(status = AllowanceStatus.ENDED),
        )
        whenever(wallet.proposeExecutableAllowance(any(), any(), any()))
            .thenReturn(SentAllowance(ByteArray(8) { 4 }, "id", "message", mock()))
        readsWhole = true
        for ((index, other) in others.withIndex()) {
            wasReadWhole = false
            val (name, view) = other
            whenever(wallet.allowances()).thenReturn(allowanceList())
            onReceive = { whenever(wallet.allowances()).thenReturn(allowanceList(view)) }
            val seen = if (index == 0) listOf(RECORD.toHex()) else emptyList()

            assertTrue(sut.propose(CONTACT, TERMS, LIMITS, seen).isSuccess, name)

            verify(wallet, times(index + 1)).proposeExecutableAllowance(any(), any(), any())
        }
    }

    @Test
    fun `an earlier proposal is the one also when the list showed it since the sheet opened`() = runTest {
        val earlier = allowance(AllowanceStatus.PROPOSED).copy(proposedHere = true)
        whenever(wallet.allowances()).thenReturn(allowanceList(earlier))
        // As after a save for another contact failed.
        sut.refresh()

        assertEquals(ALREADY_SET, sut.propose(CONTACT, TERMS, LIMITS).exceptionOrNull(), "The sheet shows it")

        verify(wallet, never()).proposeExecutableAllowance(any(), any(), any())
    }

    @Test
    fun `a list has all that counts when it lacks only what can never be read`() = runTest {
        val cases = mapOf(
            (0uL to 0uL) to (true to true),
            (1uL to 1uL) to (true to false),
            (2uL to 1uL) to (false to false),
        )
        for ((numbers, expected) in cases) {
            val (leftOut, neverOpen) = numbers
            whenever(wallet.allowances()).thenReturn(allowanceList(leftOut = leftOut, neverOpen = neverOpen))
            assertEquals(expected, sut.listed(wallet).let { it.hasAll to it.isWhole }, "$numbers")
        }
    }

    @Test
    fun `no allowance goes out while the list fails or lacks some, also after the feed was read whole`() = runTest {
        whenever(wallet.proposeExecutableAllowance(any(), any(), any()))
            .thenReturn(SentAllowance(RECORD, "id", "message", mock()))
        val failure = WalletException.RetryLater(mock())
        whenever(wallet.allowances()).thenThrow(failure)
        assertEquals(failure, sut.propose(CONTACT, TERMS, LIMITS).exceptionOrNull())
        for ((leftOut, neverOpen) in listOf(1uL to 0uL, 2uL to 1uL)) {
            doReturn(allowanceList(leftOut = leftOut, neverOpen = neverOpen)).whenever(wallet).allowances()
            assertEquals(PaykitAllowanceError.Unavailable, sut.propose(CONTACT, TERMS, LIMITS).exceptionOrNull())
        }
        verify(wallet, never()).proposeExecutableAllowance(any(), any(), any())

        doReturn(allowanceList()).whenever(wallet).allowances()
        assertTrue(sut.propose(CONTACT, TERMS, LIMITS).isSuccess)

        verify(wallet).proposeExecutableAllowance(any(), any(), any())
    }

    @Test
    fun `no second allowance goes out while the first try can be the one paykit can't read`() = runTest {
        val failure = WalletException.OutcomeUnknown(mock())
        readsWhole = true
        whenever(wallet.proposeExecutableAllowance(any(), any(), any())).thenAnswer { throw failure }
        whenever(wallet.allowances()).thenReturn(allowanceList())
        assertEquals(failure, sut.propose(CONTACT, TERMS, LIMITS).exceptionOrNull())

        doReturn(SentAllowance(RECORD, "id", "message", mock())).whenever(wallet)
            .proposeExecutableAllowance(any(), any(), any())
        // It can pay once its record is written again.
        whenever(wallet.allowances()).thenReturn(allowanceList(leftOut = 1uL, neverOpen = 1uL))
        repeat(2) {
            assertEquals(PaykitAllowanceError.Unavailable, sut.propose(CONTACT, TERMS, LIMITS).exceptionOrNull())
        }
        verify(wallet, times(1)).proposeExecutableAllowance(any(), any(), any())

        whenever(wallet.allowances()).thenReturn(allowanceList())
        assertTrue(sut.propose(CONTACT, TERMS, LIMITS).isSuccess)
        verify(wallet, times(2)).proposeExecutableAllowance(any(), any(), any())
    }

    @Test
    fun `an older allowance with the limits of a try isn't taken for its own while the list lacks some`() = runTest {
        val older = allowance(AllowanceStatus.ACCEPTED).copy(proposedHere = true, terms = TERMS)
        val noAnswer = noAnswer()
        readsWhole = true
        whenever(wallet.proposeExecutableAllowance(any(), any(), any())).thenAnswer { throw noAnswer }
        whenever(wallet.allowances()).thenReturn(allowanceList(leftOut = 1uL, neverOpen = 1uL))
        assertEquals(noAnswer, sut.propose(CONTACT, TERMS, LIMITS).exceptionOrNull())

        // The older one can be read by now, and the one of the try can't yet.
        val seen = listOf(RECORD.toHex())
        whenever(wallet.allowances()).thenReturn(allowanceList(older, leftOut = 1uL, neverOpen = 1uL))
        repeat(2) {
            assertEquals(ALREADY_SET, sut.propose(CONTACT, TERMS, LIMITS, seen).exceptionOrNull())
            assertNull(sut.entries.value?.single()?.limits)
            sut.onShown(CONTACT, RECORD.toHex())
        }

        whenever(wallet.allowances()).thenReturn(allowanceList(older, older.copy(record = OTHER_RECORD)))
        assertEquals(ALREADY_SET, sut.propose(CONTACT, TERMS, LIMITS, seen).exceptionOrNull())
        sut.onShown(CONTACT, RECORD.toHex())
        assertEquals(OTHER_ALREADY_SET, sut.propose(CONTACT, TERMS, LIMITS, seen).exceptionOrNull())
        verify(wallet).proposeExecutableAllowance(any(), any(), any())
    }

    @Test
    fun `an allowance that ended before it was shown keeps no other one from going out`() = runTest {
        val ended = allowance(AllowanceStatus.ENDED).copy(proposedHere = true, terms = TERMS)
        whenever(wallet.proposeExecutableAllowance(any(), any(), any()))
            .thenReturn(SentAllowance(RECORD, "id", "message", mock()))
        whenever(wallet.allowances()).thenReturn(allowanceList())
        assertTrue(sut.propose(CONTACT, TERMS, LIMITS).isSuccess)

        whenever(wallet.allowances()).thenReturn(allowanceList(leftOut = 1uL, neverOpen = 1uL))
        assertEquals(PaykitAllowanceError.Unavailable, sut.propose(CONTACT, TERMS, LIMITS).exceptionOrNull())

        whenever(wallet.allowances()).thenReturn(allowanceList(ended, leftOut = 1uL, neverOpen = 1uL))
        assertTrue(sut.propose(CONTACT, TERMS, LIMITS).isSuccess)
        verify(wallet, times(2)).proposeExecutableAllowance(any(), any(), any())
    }

    @Test
    fun `an allowance goes out beside one paykit can't read, when none was tried before`() = runTest {
        whenever(wallet.allowances()).thenReturn(allowanceList(leftOut = 1uL, neverOpen = 1uL))
        whenever(wallet.proposeExecutableAllowance(any(), any(), any()))
            .thenReturn(SentAllowance(RECORD, "id", "message", mock()))

        assertTrue(sut.propose(CONTACT, TERMS, LIMITS).isSuccess)

        verify(wallet).proposeExecutableAllowance(any(), any(), any())
    }

    @Test
    fun `no allowance goes out while the feed can't be read whole, and none is read for once it was`() = runTest {
        whenever(wallet.allowances()).thenReturn(allowanceList())
        whenever(wallet.proposeExecutableAllowance(any(), any(), any()))
            .thenReturn(SentAllowance(RECORD, "id", "message", mock()))
        val offline = WalletException.RetryLater(mock())
        wasReadWhole = false
        onReceive = { throw offline }
        assertEquals(offline, sut.propose(CONTACT, TERMS, LIMITS).exceptionOrNull())
        onReceive = {}
        assertEquals(PaykitAllowanceError.Unavailable, sut.propose(CONTACT, TERMS, LIMITS).exceptionOrNull())
        verify(wallet, never()).proposeExecutableAllowance(any(), any(), any())

        wasReadWhole = true
        assertTrue(sut.propose(CONTACT, TERMS, LIMITS).isSuccess)

        verify(wallet).proposeExecutableAllowance(any(), any(), any())
    }

    @Test
    fun `a contact that takes no message from this identity can't be asked yet`() = runTest {
        val refused = WalletException.NeedsUser(
            mock<WalletFailure> { on { code() } doReturn "dispatch_not_admitted" },
        )
        whenever(wallet.allowances()).thenReturn(allowanceList())
        whenever(wallet.proposeExecutableAllowance(any(), any(), any())).thenThrow(refused)

        val result = sut.propose(CONTACT, TERMS, LIMITS)

        assertEquals(PaykitAllowanceError.ContactNotLinked, result.exceptionOrNull())
    }

    @Test
    fun `only the payer's yes lets this wallet pay, and an answered allowance isn't answered again`() = runTest {
        val asked = allowance(AllowanceStatus.PROPOSED)
        whenever(wallet.allowances()).thenReturn(allowanceList(asked))
        sut.refresh()
        assertTrue(sut.accept(RECORD.toHex()).isSuccess)
        verify(wallet).acceptExecutableAllowance(RECORD, true)

        whenever(wallet.allowances()).thenReturn(allowanceList(asked.copy(role = AllowanceRole.ALLOWEE)))
        sut.refresh()
        assertTrue(sut.accept(RECORD.toHex()).isSuccess)
        verify(wallet).acceptAllowance(RECORD)

        whenever(wallet.allowances()).thenReturn(allowanceList(asked.copy(status = AllowanceStatus.ENDED)))
        sut.refresh()
        assertEquals(PaykitAllowanceError.Unavailable, sut.accept(RECORD.toHex()).exceptionOrNull())
        assertEquals(PaykitAllowanceError.Unavailable, sut.reject(RECORD.toHex()).exceptionOrNull())
        assertEquals(PaykitAllowanceError.Unavailable, sut.end(RECORD.toHex()).exceptionOrNull())
        verify(wallet, never()).endAllowance(any())
    }

    @Test
    fun `resuming confirms every allowance that waits for it, also when one fails`() = runTest {
        val other = ByteArray(8) { 4 }
        val hold = mock<AllowanceHold>()
        val failing = mock<AllowanceHold>()
        whenever(wallet.allowances()).thenReturn(
            allowanceList(
                allowance(AllowanceStatus.ACCEPTED, needsConfirmation = true).copy(record = other, hold = failing),
                allowance(AllowanceStatus.ACCEPTED, needsConfirmation = true).copy(hold = hold),
                allowance(AllowanceStatus.ACCEPTED).copy(record = ByteArray(8) { 5 }),
            ),
        )
        whenever(wallet.confirmAllowanceExecutor(failing, true)).thenThrow(WalletException.Closed())
        sut.refresh()

        assertTrue(sut.resumeAutomaticPayments(shownPause()).isFailure)

        verify(wallet).confirmAllowanceExecutor(hold, true)
        verify(wallet, times(2)).confirmAllowanceExecutor(any(), any())
    }

    @Test
    fun `what is open when the user accepts stays theirs, noted before the acceptance goes out`() = runTest {
        whenever(wallet.allowances()).thenReturn(allowanceList(allowance(AllowanceStatus.PROPOSED)))
        sut.refresh()
        val counterparty = checkNotNull(sut.entries.value).single().counterparty
        val open = request(1)
        val requests = mutableMapOf(counterparty to listOf(open))
        requestsOf = { requests[it].orEmpty() }
        whenever(wallet.acceptExecutableAllowance(any(), any())).doSuspendableAnswer {
            requests[counterparty] = listOf(open, request(2))
            "message"
        }

        assertTrue(sut.accept(RECORD.toHex()).isSuccess)

        assertEquals(setOf(open.key), journal.load().manualRequests)
    }

    @Test
    fun `what another allowance with the contact covers stays that one's when the user accepts`() = runTest {
        val other = allowance(AllowanceStatus.ACCEPTED, consented = true).copy(record = ByteArray(8) { 4 })
        whenever(wallet.allowances()).thenReturn(allowanceList(allowance(AllowanceStatus.PROPOSED), other))
        journal.update { it.copy(startedAtMs = mapOf(other.record.toHex() to 5L)) }
        sut.refresh()
        val before = request(1, createdAtMs = 4L)
        val covered = request(2, createdAtMs = 5L)
        requestsOf = { listOf(before, covered) }

        assertTrue(sut.accept(RECORD.toHex()).isSuccess)

        val kept = journal.load()
        assertEquals(setOf(before.key), kept.manualRequests)
        assertEquals(mapOf(covered.key to setOf(other.record.toHex())), kept.coveredBefore)
    }

    @Test
    fun `what an allowance accepted since the last read covers stays its when the user accepts another`() = runTest {
        val other = allowance(AllowanceStatus.PROPOSED).copy(record = ByteArray(8) { 4 }, proposedHere = true)
        whenever(wallet.allowances()).thenReturn(allowanceList(allowance(AllowanceStatus.PROPOSED), other))
        sut.refresh()
        val accepted = other.copy(status = AllowanceStatus.ACCEPTED, consented = true, acceptanceCreatedAtMs = 5uL)
        val covered = request(1, createdAtMs = 6L)
        requestsOf = {
            // One read of the feed brought both.
            whenever { wallet.allowances() }
                .thenReturn(allowanceList(allowance(AllowanceStatus.PROPOSED), accepted))
            listOf(covered)
        }

        assertTrue(sut.accept(RECORD.toHex()).isSuccess)

        val kept = journal.load()
        assertEquals(emptySet(), kept.manualRequests)
        assertEquals(mapOf(covered.key to setOf(other.record.toHex())), kept.coveredBefore)
    }

    @Test
    fun `accepting an allowance that Paykit has as accepted already is no error`() = runTest {
        val failure = mock<WalletFailure> { on { code() } doReturn "already_accepted" }
        whenever(wallet.acceptExecutableAllowance(any(), any())).thenAnswer { throw WalletException.NotSent(failure) }
        whenever(wallet.acceptAllowance(any())).thenAnswer { throw WalletException.NotSent(failure) }
        for (view in listOf(allowance(AllowanceStatus.PROPOSED), offer())) {
            whenever(wallet.allowances()).thenReturn(allowanceList(view))
            sut.refresh()
            storeChanges = 0

            assertTrue(sut.accept(RECORD.toHex()).isSuccess)

            assertEquals(1, storeChanges)
        }
        verify(wallet).acceptExecutableAllowance(any(), any())
        verify(wallet).acceptAllowance(any())
    }

    @Test
    fun `nothing is accepted or resumed while what was asked for before can't be noted`() = runTest {
        whenever(wallet.allowances()).thenReturn(allowanceList(allowance(AllowanceStatus.PROPOSED)))
        sut.refresh()
        requestsOf = { listOf(request(1)) }
        failWrites()
        assertTrue(sut.accept(RECORD.toHex()).isFailure)

        whenever(wallet.allowances())
            .thenReturn(allowanceList(allowance(AllowanceStatus.ACCEPTED, needsConfirmation = true)))
        sut.refresh()
        assertTrue(sut.resumeAutomaticPayments(shownPause()).isFailure)

        verify(wallet, never()).acceptExecutableAllowance(any(), any())
        verify(wallet, never()).confirmAllowanceExecutor(any(), any())
    }

    @Test
    fun `what one wallet notes never reaches the file of the next one`() = runTest {
        val next = mock<NativeWallet> { onBlocking { allowances() } doReturn allowanceList() }
        suspend fun whileNextOpens(view: AllowanceView, call: suspend () -> Unit) {
            onEmptyRead = {}
            openWallet = wallet
            whenever(wallet.allowances()).thenReturn(allowanceList(view))
            sut.refresh()
            // It opens as the call reads the file, before it writes.
            onEmptyRead = { openWallet = next }
            call()
            assertFalse(File(folder.root, "allowances.json").exists())
        }
        requestsOf = { listOf(request(1)) }

        whileNextOpens(allowance(AllowanceStatus.PROPOSED)) { assertTrue(sut.accept(RECORD.toHex()).isFailure) }
        whileNextOpens(allowance(AllowanceStatus.ACCEPTED, needsConfirmation = true)) {
            assertTrue(sut.resumeAutomaticPayments(shownPause()).isFailure)
        }
        whileNextOpens(offer()) { sut.afterReceive(wallet) }

        verify(wallet, never()).acceptExecutableAllowance(any(), any())
        verify(wallet, never()).confirmAllowanceExecutor(any(), any())
        verify(wallet, never()).acceptAllowance(any())
    }

    @Test
    fun `resuming starts an allowance anew, also when its pause wasn't noted yet`() = runTest {
        val running = ByteArray(8) { 5 }.toHex()
        journal.update { it.copy(startedAtMs = mapOf(RECORD.toHex() to 1L, running to 1L)) }
        whenever(wallet.allowances())
            .thenReturn(allowanceList(allowance(AllowanceStatus.ACCEPTED, needsConfirmation = true)))

        sut.refresh()
        assertTrue(sut.resumeAutomaticPayments(shownPause()).isSuccess)

        assertEquals(mapOf(RECORD.toHex() to null, running to 1L), journal.load().startedAtMs)
    }

    @Test
    fun `after a restore resuming confirms the offer of each allowance, and one that can't resume keeps none back`() =
        runTest {
            val (offered, own, ended) = List(3) { ByteArray(8) { _ -> (it + 4).toByte() } }
            val token = mock<AllowanceResumeToken>()
            val hold = mock<AllowanceHold>()
            whenever(wallet.allowanceResume(offered)).thenReturn(
                AllowanceResume.Offered(AllowanceResumeOffer(offered, mock(), confirmsAllowance = true, token)),
            )
            whenever(wallet.allowanceResume(own)).thenReturn(AllowanceResume.NotOffered(ResumeUnavailable.NOT_HELD))
            whenever(wallet.allowanceResume(ended)).thenReturn(AllowanceResume.NotOffered(ResumeUnavailable.INACTIVE))
            whenever(wallet.confirmAllowanceResume(any(), any())).thenReturn(ResumeOutcome.Resumed)
            val paused = allowance(AllowanceStatus.ACCEPTED, needsConfirmation = true).copy(resumeNeeded = true)
            val waiting = listOf(ended, own, offered).map { paused.copy(record = it, hold = hold) }
            whenever(wallet.allowances()).thenReturn(allowanceList(*waiting.toTypedArray()))
            sut.refresh()

            assertTrue(sut.resumeAutomaticPayments(shownPause()).isSuccess)

            verify(wallet).confirmAllowanceResume(token, true)
            verify(wallet).confirmAllowanceExecutor(hold, true)
            verify(wallet, times(1)).confirmAllowanceExecutor(any(), any())
        }

    @Test
    fun `an allowance that changed while it was resumed shows as it is now, and resumes with what stands now`() =
        runTest {
            val (seen, now) = List(2) { mock<AllowanceResumeToken>() }
            val offers = listOf(seen, now).map {
                AllowanceResume.Offered(AllowanceResumeOffer(RECORD, mock(), confirmsAllowance = false, it))
            }
            val paused = allowance(AllowanceStatus.ACCEPTED).copy(resumeNeeded = true)
            whenever(wallet.allowances()).thenReturn(allowanceList(paused))
            whenever(wallet.allowanceResume(any())).thenReturn(offers.first())
            whenever(wallet.confirmAllowanceResume(seen, true)).doSuspendableAnswer {
                doReturn(allowanceList(paused.copy(terms = PaykitWalletAllowances.terms(2_000uL, 60_000uL))))
                    .whenever(wallet).allowances()
                doReturn(offers.last()).whenever(wallet).allowanceResume(any())
                ResumeOutcome.Changed(offers.last())
            }
            sut.refresh()

            assertTrue(sut.resumeAutomaticPayments(shownPause()).isSuccess)

            assertEquals(2_000uL, sut.entries.value?.single()?.perPaymentMaxSats)
            assertEquals(PaykitAllowancePause.RESTORED, pauseReason(), "The user can still resume")
            whenever(wallet.confirmAllowanceResume(now, true)).doSuspendableAnswer {
                doReturn(allowanceList(allowance(AllowanceStatus.ACCEPTED, consented = true)))
                    .whenever(wallet).allowances()
                ResumeOutcome.Resumed
            }
            assertTrue(sut.resumeAutomaticPayments(shownPause()).isSuccess)
            assertNull(sut.automaticPaymentPause.value)
            verify(wallet, times(1)).confirmAllowanceResume(seen, true)
        }

    @Test
    fun `a confirmation under an older hold isn't repeated, the next one is for the hold in force`() = runTest {
        val (older, inForce) = List(2) { mock<AllowanceHold>() }
        val refused = WalletException.NeedsUser(
            mock<WalletFailure> { on { code() } doReturn "allowance_confirmation_needed" },
        )
        val paused = allowance(AllowanceStatus.ACCEPTED, needsConfirmation = true)
        whenever(wallet.allowances()).thenReturn(allowanceList(paused.copy(hold = older)))
        whenever(wallet.confirmAllowanceExecutor(older, true)).doSuspendableAnswer {
            doReturn(allowanceList(paused.copy(hold = inForce))).whenever(wallet).allowances()
            throw refused
        }
        sut.refresh()

        assertTrue(sut.resumeAutomaticPayments(shownPause()).isFailure)
        assertEquals(PaykitAllowancePause.LEDGER_BEHIND, pauseReason(), "The user can still resume")

        assertTrue(sut.resumeAutomaticPayments(shownPause()).isSuccess)
        verify(wallet, times(1)).confirmAllowanceExecutor(older, true)
        verify(wallet, times(1)).confirmAllowanceExecutor(inForce, true)
    }

    @Test
    fun `resuming confirms the offer and the hold the user saw, whatever was read since`() = runTest {
        val (seen, later) = List(2) { mock<AllowanceResumeToken>() }
        val (seenHold, laterHold) = List(2) { mock<AllowanceHold>() }
        val held = ByteArray(8) { 4 }
        fun offer(token: AllowanceResumeToken) =
            AllowanceResume.Offered(AllowanceResumeOffer(RECORD, mock(), confirmsAllowance = false, token))
        fun views(hold: AllowanceHold) = allowanceList(
            allowance(AllowanceStatus.ACCEPTED).copy(resumeNeeded = true),
            allowance(AllowanceStatus.ACCEPTED, needsConfirmation = true).copy(record = held, hold = hold),
        )
        whenever(wallet.confirmAllowanceResume(any(), any())).thenReturn(ResumeOutcome.Changed(offer(later)))
        whenever(wallet.allowances()).thenReturn(views(seenHold))
        whenever(wallet.allowanceResume(RECORD)).thenReturn(offer(seen))
        sut.refresh()
        val shown = shownPause()
        whenever(wallet.allowances()).thenReturn(views(laterHold))
        whenever(wallet.allowanceResume(RECORD)).thenReturn(offer(later))
        sut.refresh()

        assertTrue(sut.resumeAutomaticPayments(shown).isSuccess)

        verify(wallet).confirmAllowanceResume(seen, true)
        verify(wallet, never()).confirmAllowanceResume(later, true)
        verify(wallet).confirmAllowanceExecutor(seenHold, true)
        verify(wallet, never()).confirmAllowanceExecutor(laterHold, true)
        assertEquals(PaykitAllowancePause.RESTORED, pauseReason(), "The user can still resume")
    }

    @Test
    fun `a yes resumes neither an allowance that ended since it was shown nor one paused since then`() = runTest {
        val (seen, later) = List(2) { mock<AllowanceResumeToken>() }
        val other = ByteArray(8) { 4 }
        val paused = allowance(AllowanceStatus.ACCEPTED).copy(resumeNeeded = true)
        for ((record, token) in listOf(RECORD to seen, other to later)) {
            whenever(wallet.allowanceResume(record)).thenReturn(
                AllowanceResume.Offered(AllowanceResumeOffer(record, mock(), confirmsAllowance = false, token)),
            )
        }
        whenever(wallet.allowances()).thenReturn(allowanceList(paused))
        sut.refresh()
        val shown = shownPause()
        whenever(wallet.allowances())
            .thenReturn(allowanceList(allowance(AllowanceStatus.ENDED), paused.copy(record = other)))
        whenever(wallet.confirmAllowanceResume(any(), any()))
            .thenReturn(ResumeOutcome.Changed(AllowanceResume.NotOffered(ResumeUnavailable.INACTIVE)))
        sut.refresh()

        assertTrue(sut.resumeAutomaticPayments(shown).isSuccess)

        verify(wallet).confirmAllowanceResume(seen, true)
        verify(wallet, never()).confirmAllowanceResume(later, true)
        assertEquals(listOf(other.toHex()), shownPause().map { it.view.record.toHex() }, "It still waits for a yes")
    }

    @Test
    fun `an executor that doesn't resume can pay again only once the user's yes went through`() = runTest {
        val offer = AllowanceResume.Offered(
            AllowanceResumeOffer(RECORD, mock(), confirmsAllowance = false, mock<AllowanceResumeToken>()),
        )
        whenever(wallet.allowances()).thenReturn(allowanceList(allowance(AllowanceStatus.ACCEPTED)))
        whenever(wallet.resumeAllowanceExecutor(any())).thenThrow(WalletException.Permanent(mock()))
        sut.afterReceive(wallet)
        assertEquals(listOf(false), sut.entries.value?.map { it.canPayHere })
        whenever(wallet.allowances())
            .thenReturn(allowanceList(allowance(AllowanceStatus.ACCEPTED).copy(resumeNeeded = true)))
        whenever(wallet.allowanceResume(any())).thenReturn(offer)
        sut.refresh()

        whenever(wallet.confirmAllowanceResume(any(), any())).thenReturn(ResumeOutcome.Changed(offer))
        sut.resumeAutomaticPayments(shownPause())
        assertEquals(listOf(false), sut.entries.value?.map { it.canPayHere })

        whenever(wallet.confirmAllowanceResume(any(), any())).thenReturn(ResumeOutcome.Resumed)
        sut.resumeAutomaticPayments(shownPause())
        assertEquals(listOf(true), sut.entries.value?.map { it.canPayHere })
    }

    @Test
    fun `a yes given for one wallet resumes nothing on the next one`() = runTest {
        val paused = allowanceList(allowance(AllowanceStatus.ACCEPTED, needsConfirmation = true))
        whenever(wallet.allowances()).thenReturn(paused)
        sut.refresh()
        val shown = shownPause()
        val next = mock<NativeWallet> {
            onBlocking { allowanceResume(any()) } doReturn AllowanceResume.NotOffered(ResumeUnavailable.NOT_HELD)
            onBlocking { allowances() } doReturn paused
        }
        openWallet = next

        assertTrue(sut.resumeAutomaticPayments(shown).isFailure)

        verify(next, never()).confirmAllowanceExecutor(any(), any())
        verify(wallet, never()).confirmAllowanceExecutor(any(), any())
    }

    @Test
    fun `the pause says why, and offers to resume while one allowance can`() = runTest {
        val other = ByteArray(8) { 4 }
        val reasons = mutableMapOf<String, AllowanceResume>()
        whenever(wallet.allowanceResume(any())).thenAnswer {
            reasons.getValue(it.getArgument<ByteArray>(0).toHex())
        }
        val paused = allowance(AllowanceStatus.ACCEPTED).copy(resumeNeeded = true)
        whenever(wallet.allowances()).thenReturn(allowanceList(paused, paused.copy(record = other)))
        val refused = AllowanceResume.NotOffered(ResumeUnavailable.PROVIDER_LOSS)
        reasons += mapOf(RECORD.toHex() to refused, other.toHex() to refused)

        sut.refresh()
        assertEquals(PaykitAllowancePause.UNAVAILABLE, pauseReason())

        reasons[other.toHex()] =
            AllowanceResume.Offered(AllowanceResumeOffer(other, mock(), confirmsAllowance = false, mock()))
        sut.refresh()
        assertEquals(PaykitAllowancePause.RESTORED, pauseReason())
    }

    @Test
    fun `an allowance that may have ended after the backup resumes only once the pause said so`() = runTest {
        val token = mock<AllowanceResumeToken>()
        val offer = AllowanceResume.Offered(AllowanceResumeOffer(RECORD, mock(), confirmsAllowance = true, token))
        val restored = allowance(AllowanceStatus.ACCEPTED, needsConfirmation = true).copy(resumeNeeded = true)
        whenever(wallet.allowances()).thenReturn(allowanceList(restored))
        whenever(wallet.confirmAllowanceResume(any(), any())).thenReturn(ResumeOutcome.Resumed)
        whenever(wallet.allowanceResume(any())).thenThrow(WalletException.RetryLater(mock()))
        sut.refresh()
        assertEquals(PaykitAllowancePause.RESTORED, pauseReason())
        doReturn(offer).whenever(wallet).allowanceResume(any())

        assertTrue(sut.resumeAutomaticPayments(shownPause()).isSuccess)
        verify(wallet, never()).confirmAllowanceResume(any(), any())
        assertEquals(PaykitAllowancePause.RESTORED_MAYBE_ENDED, pauseReason())

        assertTrue(sut.resumeAutomaticPayments(shownPause()).isSuccess)
        verify(wallet).confirmAllowanceResume(token, true)
    }

    @Test
    fun `after a loss of the account the pause tells of no backup, and one yes still covers both`() = runTest {
        val token = mock<AllowanceResumeToken>()
        val offer = AllowanceResume.Offered(AllowanceResumeOffer(RECORD, mock(), confirmsAllowance = true, token))
        val beforeLoss = allowance(AllowanceStatus.ACCEPTED).copy(resumeNeeded = true)
        whenever(wallet.allowances()).thenReturn(allowanceList(beforeLoss))
        whenever(wallet.allowanceResume(any())).thenReturn(offer)
        whenever(wallet.confirmAllowanceResume(any(), any())).thenReturn(ResumeOutcome.Resumed)

        sut.refresh()
        assertEquals(PaykitAllowancePause.RESTORED, pauseReason())

        assertTrue(sut.resumeAutomaticPayments(shownPause()).isSuccess)
        verify(wallet).confirmAllowanceResume(token, true)
    }

    @Test
    fun `an executor waiting for the user after a restore isn't resumed by itself`() = runTest {
        whenever(wallet.allowanceResume(any())).thenReturn(AllowanceResume.NotOffered(ResumeUnavailable.NOT_HELD))
        whenever(wallet.allowances())
            .thenReturn(allowanceList(allowance(AllowanceStatus.ACCEPTED).copy(resumeNeeded = true)))

        sut.afterReceive(wallet)

        verify(wallet, never()).resumeAllowanceExecutor(any())
    }

    @Test
    fun `nothing is answered, resumed or confirmed under an allowance that isn't listed`() = runTest {
        val terms = PaykitWalletAllowances.terms(1_000uL, 50_000uL)
            .copy(lifetimeAmountLimit = PaykitBitcoin.amount(100_000uL))
        val accepted = allowance(AllowanceStatus.ACCEPTED).copy(terms = terms)
        whenever(wallet.allowances()).thenReturn(
            allowanceList(
                allowance(AllowanceStatus.PROPOSED).copy(terms = terms),
                offer().copy(terms = terms.copy(asset = "usd")),
                accepted,
                accepted.copy(confirmationNeeded = true),
                accepted.copy(resumeNeeded = true),
            ),
        )

        sut.afterReceive(wallet)
        sut.resumeAutomaticPayments(shownPause())

        assertEquals(emptyList(), sut.entries.value)
        assertNull(sut.automaticPaymentPause.value)
        verify(wallet, never()).acceptAllowance(any())
        verify(wallet, never()).resumeAllowanceExecutor(any())
        verify(wallet, never()).confirmAllowanceExecutor(any(), any())
        verify(wallet, never()).allowanceResume(any())
    }

    @Test
    fun `automatic payments show as paused while an allowance waits for the user's yes`() = runTest {
        whenever(wallet.allowances())
            .thenReturn(allowanceList(allowance(AllowanceStatus.ACCEPTED, needsConfirmation = true)))
        sut.refresh()
        assertEquals(PaykitAllowancePause.LEDGER_BEHIND, pauseReason())

        whenever(wallet.allowances()).thenReturn(allowanceList(allowance(AllowanceStatus.ACCEPTED)))
        sut.refresh()
        assertNull(sut.automaticPaymentPause.value)
    }

    @Test
    fun `offer from the allower is accepted without asking, whatever it limits, and announced once`() = runTest {
        val limited = offer().terms?.copy(lifetimeAmountLimit = PaykitBitcoin.amount(100_000uL))
        val offer = offer().copy(terms = limited)
        whenever(wallet.allowances()).thenReturn(allowanceList(offer))
        whenever(wallet.acceptAllowance(any())).doSuspendableAnswer {
            assertEquals(setOf(RECORD.toHex()), journal.load().unannouncedOffers, "Marked before the accept")
            whenever(wallet.allowances()).thenReturn(allowanceList(offer.copy(status = AllowanceStatus.ACCEPTED)))
            "message"
        }

        sut.afterReceive(wallet)

        val announced = sut.offersToAnnounce.value
        assertEquals(listOf(RECORD.toHex()), announced.map { it.id })
        sut.markOffersAnnounced(announced)
        sut.afterReceive(wallet)
        assertEquals(emptyList(), sut.offersToAnnounce.value)
        assertEquals(emptySet(), journal.load().unannouncedOffers)
        verify(wallet).acceptAllowance(any())
        verify(wallet, never()).acceptExecutableAllowance(any(), any())
    }

    @Test
    fun `no offer is accepted while allowances are off`() = runTest {
        whenever(wallet.allowances()).thenReturn(allowanceList(offer()))
        isEnabled.value = false

        sut.afterReceive(wallet)
        verify(wallet, never()).acceptAllowance(any())

        whenever(wallet.acceptAllowance(any())).thenReturn("message")
        isEnabled.value = true
        sut.afterReceive(wallet)
        verify(wallet).acceptAllowance(any())
    }

    @Test
    fun `a setting that can't be read leaves the offers to the next receive and doesn't stop this one`() = runTest {
        whenever(wallet.allowances()).thenReturn(allowanceList(offer()))
        whenever(wallet.acceptAllowance(any())).thenReturn("message")
        isSettingUnread = true

        sut.afterReceive(wallet)
        verify(wallet, never()).acceptAllowance(any())

        isSettingUnread = false
        sut.afterReceive(wallet)
        verify(wallet).acceptAllowance(any())
    }

    @Test
    fun `a failed accept is tried again after the next receive, and announced only then`() = runTest {
        val offer = offer()
        whenever(wallet.allowances()).thenReturn(allowanceList(offer))
        whenever(wallet.acceptAllowance(any())).thenThrow(WalletException.RetryLater(mock()))

        sut.afterReceive(wallet)
        assertEquals(emptyList(), sut.offersToAnnounce.value)
        assertEquals(AllowanceStatus.PROPOSED, sut.entries.value?.single()?.lifecycle)

        doReturn("message").whenever(wallet).acceptAllowance(any())
        sut.afterReceive(wallet)
        verify(wallet, times(2)).acceptAllowance(any())
    }

    @Test
    fun `an offer whose accept went through as the app stopped is announced by the next start`() = runTest {
        journal.update { it.copy(unannouncedOffers = setOf(RECORD.toHex())) }
        whenever(wallet.allowances()).thenReturn(allowanceList(offer().copy(status = AllowanceStatus.ACCEPTED)))

        sut.refresh()

        assertEquals(listOf(RECORD.toHex()), sut.offersToAnnounce.value.map { it.id })
        verify(wallet, never()).acceptAllowance(any())
    }

    @Test
    fun `an offer isn't accepted while its mark can't be saved`() = runTest {
        failWrites()
        whenever(wallet.allowances()).thenReturn(allowanceList(offer()))

        sut.afterReceive(wallet)

        verify(wallet, never()).acceptAllowance(any())
    }

    @Test
    fun `an ask from the allowee and an own offer wait for an answer`() = runTest {
        val ask = allowance(AllowanceStatus.PROPOSED)
        val sent = offer().copy(record = ByteArray(8) { 4 }, proposedHere = true)
        whenever(wallet.allowances()).thenReturn(allowanceList(ask, sent))

        sut.afterReceive(wallet)

        verify(wallet, never()).acceptAllowance(any())
        verify(wallet, never()).acceptExecutableAllowance(any(), any())
        assertEquals(emptyList(), sut.offersToAnnounce.value)
    }

    @Test
    fun `a closed wallet shows no allowances of the identity before`() = runTest {
        whenever(wallet.allowances())
            .thenReturn(allowanceList(allowance(AllowanceStatus.ACCEPTED, needsConfirmation = true)))
        sut.refresh()
        assertEquals(1, sut.entries.value?.size)

        openWallet = null
        sut.reload()

        assertTrue(sut.entries.value.orEmpty().isEmpty())
        assertNull(sut.automaticPaymentPause.value)
        assertTrue(sut.refresh().isFailure)
        assertEquals(emptyList(), sut.entries.value)
    }

    @Test
    fun `the allowances count as read only once the wallet gave them, unless no wallet opens`() = runTest {
        isWalletExpected = true
        openWallet = null
        sut.refresh()
        assertNull(sut.entries.value)

        openWallet = wallet
        doAnswer { throw notListedError() }.whenever(wallet).allowances()
        sut.refresh()
        assertNull(sut.entries.value)

        doReturn(allowanceList(allowance(AllowanceStatus.ACCEPTED))).whenever(wallet).allowances()
        sut.refresh()
        assertEquals(1, sut.entries.value?.size)

        doAnswer { throw WalletException.RetryLater(mock<WalletFailure>()) }.whenever(wallet).allowances()
        sut.refresh()
        assertEquals(1, sut.entries.value?.size, "What the wallet gave stays")

        openWallet = null
        sut.reload(keepsEntries = true)
        sut.refresh()
        assertEquals(1, sut.entries.value?.size, "The same wallet opens again")

        sut.reload()
        assertNull(sut.entries.value, "The next wallet's allowances aren't there yet")

        sut.reset()
        assertEquals(emptyList(), sut.entries.value, "No wallet opens after a sign-out")
    }

    @Test
    fun `a read of the allowances that fails for another reason ends the loading`() = runTest {
        isWalletExpected = true
        doAnswer { throw WalletException.RetryLater(mock<WalletFailure>()) }.whenever(wallet).allowances()

        sut.refresh()

        assertEquals(emptyList(), sut.entries.value)
    }

    @Test
    fun `a freshly accepted allowance resumes its executor until its consent is held`() = runTest {
        whenever(wallet.allowances()).thenReturn(allowanceList(allowance(AllowanceStatus.ACCEPTED)))
        sut.afterReceive(wallet)
        verify(wallet, times(1)).resumeAllowanceExecutor(RECORD)

        whenever(wallet.allowances()).thenReturn(allowanceList(allowance(AllowanceStatus.ACCEPTED, consented = true)))
        sut.afterReceive(wallet)
        verify(wallet, times(1)).resumeAllowanceExecutor(RECORD)
    }

    @Test
    fun `an allowance pays from the pass that writes its consent`() = runTest {
        val accepted = allowance(AllowanceStatus.ACCEPTED)
            .copy(totals = AllowanceTotals(PaykitBitcoin.amount(0uL), PaykitBitcoin.amount(0uL)))
        whenever(wallet.allowances())
            .thenReturn(allowanceList(accepted), allowanceList(accepted.copy(consented = true)))

        sut.afterReceive(wallet)

        assertEquals(true, sut.entries.value?.single()?.isReadyToPay)
    }

    @Test
    fun `an allowance Paykit can't open right now stays as last read, but pays nothing`() = runTest {
        val accepted = allowance(AllowanceStatus.ACCEPTED, consented = true)
            .copy(totals = AllowanceTotals(PaykitBitcoin.amount(0uL), PaykitBitcoin.amount(0uL)))
        whenever(wallet.allowances()).thenReturn(allowanceList(accepted))
        sut.afterReceive(wallet)
        val read = checkNotNull(sut.entries.value?.single())
        assertTrue(read.isReadyToPay)

        whenever(wallet.allowances()).thenReturn(allowanceList(leftOut = 1uL))
        sut.afterReceive(wallet)
        assertEquals(listOf(read.copy(isReadyToPay = false)), sut.entries.value)

        whenever(wallet.allowances()).thenReturn(allowanceList(accepted))
        sut.afterReceive(wallet)
        assertEquals(listOf(read), sut.entries.value)

        // With none left out, one that is missing is gone.
        whenever(wallet.allowances()).thenReturn(allowanceList())
        sut.afterReceive(wallet)
        assertEquals(emptyList(), sut.entries.value)
    }

    @Test
    fun `a restored wallet shows its allowances before its first read, and nothing is decided by them`() = runTest {
        isWalletExpected = true
        val restored = allowance(AllowanceStatus.ACCEPTED).copy(resumeNeeded = true)
        val offer = offer().copy(record = ByteArray(8) { 4 })
        journal.update { it.copy(goneAtMs = mapOf(OTHER to 1L)) }
        whenever(wallet.allowances()).thenReturn(allowanceList(restored, offer, complete = false))

        sut.refresh()
        sut.afterReceive(wallet, gone = sut.onReading())

        assertEquals(listOf(restored, offer).map { it.record.toHex() }, sut.entries.value?.map { it.id })
        assertNull(sut.automaticPaymentPause.value)
        assertEquals(mapOf(OTHER to 1L), journal.load().goneAtMs)
        verify(wallet, never()).acceptAllowance(any())
        for (read in listOf<suspend () -> Any>({ sut.current() }, { sut.allowances() }, { sut.listed(wallet) })) {
            assertFailsWith<PaykitRequestsError.RecordsNotListed> { read() }
        }

        whenever(wallet.allowances()).thenReturn(allowanceList(restored, offer))
        sut.afterReceive(wallet, gone = sut.onReading())

        assertEquals(listOf(restored.record.toHex()), shownPause().map { it.id })
        assertEquals(emptyMap(), journal.load().goneAtMs)
        verify(wallet).acceptAllowance(any())
        assertEquals(2, sut.current().size)
    }

    @Test
    fun `allowances stay loading while none are listed yet, unless another phone goes on with the wallet`() = runTest {
        isWalletExpected = true
        whenever(wallet.allowances()).thenReturn(allowanceList(complete = false))
        sut.refresh()
        assertNull(sut.entries.value)

        whenever(wallet.paused()).thenReturn(mock<WalletPause>())
        sut.refresh()
        assertEquals(emptyList(), sut.entries.value)
    }

    @Test
    fun `allowances listed before stay while the list isn't complete, also once the same wallet opens again`() =
        runTest {
            isWalletExpected = true
            val paused = allowance(AllowanceStatus.ACCEPTED).copy(resumeNeeded = true)
            val other = allowance(AllowanceStatus.ACCEPTED, consented = true).copy(record = ByteArray(8) { 4 })
            whenever(wallet.allowances()).thenReturn(allowanceList(paused, other))
            sut.refresh()
            val listed = checkNotNull(sut.entries.value)

            whenever(wallet.allowances()).thenReturn(allowanceList(other, complete = false))
            sut.refresh()
            assertEquals(listed.map { it.id }.toSet(), sut.entries.value?.map { it.id }?.toSet())
            assertEquals(listOf(paused.record.toHex()), shownPause().map { it.id })

            openWallet = null
            sut.reload(keepsEntries = true)
            openWallet = wallet
            sut.refresh()
            assertEquals(listed.map { it.id }.toSet(), sut.entries.value?.map { it.id }?.toSet())

            whenever(wallet.allowances()).thenReturn(allowanceList(other))
            sut.refresh()
            assertEquals(listOf(other.record.toHex()), sut.entries.value?.map { it.id })
        }

    @Test
    fun `a contact who was gone is forgotten once the feed was read and no allowance with them is left`() = runTest {
        val (other, goneAgain) = listOf(2, 3).map { seed ->
            checkNotNull(PubkyPublicKeyFormat.fromBytes(ByteArray(32) { seed.toByte() }))
        }
        journal.update { it.copy(goneAtMs = mapOf(CONTACT to 1L, other to 1L, goneAgain to 1L)) }
        val before = sut.onReading()
        journal.update { it.copy(goneAtMs = it.goneAtMs + (goneAgain to 2L)) }
        val noted = journal.load().goneAtMs

        whenever(wallet.allowances()).thenReturn(allowanceList(leftOut = 1uL))
        sut.afterReceive(wallet, gone = before)
        assertEquals(noted, journal.load().goneAtMs)

        // A screen reads the list at any time, and a read of the feed can end before it brought all there is.
        whenever(wallet.allowances()).thenReturn(allowanceList(allowance(AllowanceStatus.ACCEPTED)))
        sut.refresh()
        sut.afterReceive(wallet)
        assertEquals(noted, journal.load().goneAtMs)

        sut.afterReceive(wallet, gone = before)
        assertEquals(mapOf(CONTACT to 1L, goneAgain to 2L), journal.load().goneAtMs)
    }

    @Test
    fun `a contact who was gone isn't forgotten by a read a proposal ran beside`() = runTest {
        whenever(wallet.allowances()).thenReturn(allowanceList())
        val answer = CompletableDeferred<SentAllowance>()
        whenever(wallet.proposeExecutableAllowance(any(), any(), any())).doSuspendableAnswer { answer.await() }
        val noted = mapOf(CONTACT to 1L)
        journal.update { it.copy(goneAtMs = noted) }

        val before = sut.onReading()
        val proposal = async { sut.propose(CONTACT, TERMS, LIMITS) }
        runCurrent()
        sut.afterReceive(wallet, gone = before)
        assertEquals(noted, journal.load().goneAtMs)

        val meanwhile = sut.onReading()
        answer.completeExceptionally(WalletException.OutcomeUnknown(mock()))
        assertTrue(proposal.await().isFailure)
        // What follows a read can run once the next one began, which brings the proposal if it went out.
        val next = sut.onReading()
        for (read in listOf(before, meanwhile)) {
            sut.afterReceive(wallet, gone = read)
            assertEquals(noted, journal.load().goneAtMs)
        }

        sut.afterReceive(wallet, gone = next)
        assertEquals(emptyMap(), journal.load().goneAtMs)
    }

    @Test
    fun `automatic payments stay paused while the paused allowance can't be opened`() = runTest {
        val paused = allowance(AllowanceStatus.ACCEPTED).copy(resumeNeeded = true)
        whenever(wallet.allowanceResume(any())).thenThrow(WalletException.RetryLater(mock()))
        whenever(wallet.allowances()).thenReturn(allowanceList(paused))
        sut.refresh()
        assertEquals(PaykitAllowancePause.RESTORED, pauseReason())

        whenever(wallet.allowances()).thenReturn(allowanceList(leftOut = 1uL))
        sut.refresh()
        assertEquals(PaykitAllowancePause.RESTORED, pauseReason())

        whenever(wallet.allowances()).thenReturn(allowanceList(allowance(AllowanceStatus.ACCEPTED, consented = true)))
        sut.refresh()
        assertNull(sut.automaticPaymentPause.value)
    }

    @Test
    fun `an allowance of another wallet isn't kept for one that can't open its own`() = runTest {
        whenever(wallet.allowances()).thenReturn(allowanceList(allowance(AllowanceStatus.ACCEPTED, consented = true)))
        sut.refresh()

        val next = mock<NativeWallet> { onBlocking { allowances() } doReturn allowanceList(leftOut = 1uL) }
        openWallet = next
        sut.refresh()

        assertEquals(emptyList(), sut.entries.value)
    }

    @Test
    fun `an executor waiting for the user's confirmation isn't resumed`() = runTest {
        whenever(wallet.allowances())
            .thenReturn(allowanceList(allowance(AllowanceStatus.ACCEPTED, needsConfirmation = true)))

        sut.afterReceive(wallet)

        verify(wallet, never()).resumeAllowanceExecutor(any())
    }

    @Test
    fun `an executor that isn't resumed is left until a reset`() = runTest {
        val notResumed = WalletException.NeedsUser(
            mock<WalletFailure> { on { code() } doReturn "allowance_not_resumed_after_restore" },
        )
        whenever(wallet.allowances()).thenReturn(allowanceList(allowance(AllowanceStatus.ACCEPTED)))
        whenever(wallet.resumeAllowanceExecutor(any())).thenThrow(notResumed)

        sut.afterReceive(wallet)
        sut.afterReceive(wallet)
        verify(wallet, times(1)).resumeAllowanceExecutor(RECORD)

        sut.reset()
        sut.afterReceive(wallet)
        verify(wallet, times(2)).resumeAllowanceExecutor(RECORD)
    }

    @Test
    fun `this wallet can't pay under an allowance whose executor doesn't resume`() = runTest {
        whenever(wallet.allowances()).thenReturn(allowanceList(allowance(AllowanceStatus.ACCEPTED)))
        val notResumed = mock<WalletFailure> { on { code() } doReturn "allowance_not_resumed_after_restore" }
        val setUpBeforeLoss = mock<WalletFailure> { on { code() } doReturn "not_automatic" }
        listOf(WalletException.NeedsUser(notResumed), WalletException.Permanent(setUpBeforeLoss)).forEach {
            sut.reset()
            doThrow(it).whenever(wallet).resumeAllowanceExecutor(any())

            sut.afterReceive(wallet)

            assertEquals(false, sut.entries.value?.single()?.canPayHere, "$it")
            assertEquals(true, sut.listed(wallet).entries.single().needsNewOne, "$it")
        }
    }

    @Test
    fun `an allowance goes on after the server lost the account and it started again`() = runTest {
        val accountUnknown = mock<WalletFailure> { on { code() } doReturn "dispatch_not_found" }
        whenever(wallet.allowances()).thenReturn(allowanceList(allowance(AllowanceStatus.ACCEPTED)))
        doThrow(WalletException.Permanent(accountUnknown)).doReturn(Unit)
            .whenever(wallet).resumeAllowanceExecutor(any())
        sut.afterReceive(wallet)
        assertEquals(true, sut.entries.value?.single()?.canPayHere)

        sut.afterReceive(wallet)

        verify(wallet, times(2)).resumeAllowanceExecutor(RECORD)
        assertEquals(true, sut.entries.value?.single()?.canPayHere)
    }

    @Test
    fun `an allowance restored from before this wallet paid under it needs a new one once all is read`() = runTest {
        stubHeld(isExecutor = true, resume = { AllowanceResume.NotOffered(ResumeUnavailable.NO_EXECUTOR_STATE) })

        val shown = listOf(false, true, true).map {
            sut.afterReceive(wallet, isAtEnd = it)
            sut.entries.value?.single()
        }

        assertEquals(listOf<Boolean?>(false, true, true), shown.map { it?.needsNewOne })
        assertEquals(true, shown.last()?.canEnd)
        verify(wallet, times(2)).resumeAllowanceExecutor(RECORD)
    }

    @Test
    fun `an allowance held right after its acceptance is asked about until its executor resumes`() = runTest {
        var isHeld = true
        // Paykit keeps nothing of its executor before that, on a restored phone or any other.
        stubHeld(
            isExecutor = false,
            isHeld = { isHeld },
            resume = { AllowanceResume.NotOffered(ResumeUnavailable.NO_EXECUTOR_STATE) },
        )
        repeat(2) { sut.afterReceive(wallet) }
        assertEquals(listOf(false), sut.entries.value?.map { it.needsNewOne })
        isHeld = false

        sut.afterReceive(wallet)

        verify(wallet, times(3)).resumeAllowanceExecutor(RECORD)
        assertEquals(listOf(true), sut.entries.value?.map { it.canPayHere })
    }

    @Test
    fun `a held allowance needs a new one only for a reason that no later read changes`() = runTest {
        var answer: () -> AllowanceResume = { throw WalletException.RetryLater(mock()) }
        stubHeld(isExecutor = true, resume = { answer() })
        sut.afterReceive(wallet)
        assertEquals(listOf(false), sut.entries.value?.map { it.needsNewOne }, "Paykit couldn't tell")

        val reasons = ResumeUnavailable.entries.filter {
            sut.reset()
            answer = { AllowanceResume.NotOffered(it) }
            sut.afterReceive(wallet)
            sut.entries.value?.single()?.needsNewOne == true
        }

        val expected = setOf(
            ResumeUnavailable.NO_EXECUTOR_STATE,
            ResumeUnavailable.PROVIDER_LOSS,
            ResumeUnavailable.GRANT_CHANGED,
            ResumeUnavailable.LEDGER_NOT_ACCEPTED,
        )
        assertEquals(expected, reasons.toSet())
    }

    @Test
    fun `once the account started again an allowance that Paykit no longer resumes needs a new one`() = runTest {
        val notResumed = WalletException.NeedsUser(
            mock<WalletFailure> { on { code() } doReturn "allowance_not_resumed_after_restore" },
        )
        whenever(wallet.allowances()).thenReturn(allowanceList(allowance(AllowanceStatus.ACCEPTED, consented = true)))
        whenever(wallet.resumeAllowanceExecutor(any())).thenThrow(notResumed)
        for (generation in listOf(1uL, null)) sut.afterReceive(wallet, generation)
        verify(wallet, never()).resumeAllowanceExecutor(any())
        assertEquals(listOf(false), sut.entries.value?.map { it.needsNewOne })

        sut.afterReceive(wallet, generation = 2uL)
        sut.afterReceive(wallet, generation = 2uL)

        verify(wallet).resumeAllowanceExecutor(RECORD)
        assertEquals(listOf(true), sut.entries.value?.map { it.needsNewOne })
    }

    @Test
    fun `an allowance that goes on after the account started again is asked about once for each start`() = runTest {
        val offline = WalletException.RetryLater(mock())
        whenever(wallet.allowances()).thenReturn(allowanceList(allowance(AllowanceStatus.ACCEPTED, consented = true)))
        doThrow(offline).doReturn(Unit).whenever(wallet).resumeAllowanceExecutor(any())

        repeat(3) { sut.afterReceive(wallet, generation = 2uL) }
        verify(wallet, times(2)).resumeAllowanceExecutor(RECORD)
        assertEquals(listOf(false), sut.entries.value?.map { it.needsNewOne })

        repeat(2) { sut.afterReceive(wallet, generation = 3uL) }
        verify(wallet, times(3)).resumeAllowanceExecutor(RECORD)
    }

    @Test
    fun `after the account started again an answer that may still change is no answer`() = runTest {
        val held = mock<WalletFailure> { on { code() } doReturn "allowance_execution_held" }
        val ahead = mock<WalletFailure> { on { code() } doReturn "kept_batches_ahead" }
        val notResumed = mock<WalletFailure> { on { code() } doReturn "allowance_not_resumed_after_restore" }
        whenever(wallet.allowances()).thenReturn(allowanceList(allowance(AllowanceStatus.ACCEPTED, consented = true)))
        doThrow(WalletException.NeedsUser(held))
            .doThrow(WalletException.OutcomeUnknown(ahead))
            .doThrow(WalletException.NeedsUser(notResumed))
            .whenever(wallet).resumeAllowanceExecutor(any())

        val needsNewOne = List(3) {
            sut.afterReceive(wallet, generation = 2uL)
            sut.entries.value?.single()?.needsNewOne
        }

        assertEquals(listOf<Boolean?>(false, false, true), needsNewOne)
    }

    @Test
    fun `an allowance the user can resume after the account started again waits for that`() = runTest {
        whenever(wallet.allowanceResume(any())).thenThrow(WalletException.RetryLater(mock()))
        whenever(wallet.allowances()).thenReturn(
            allowanceList(allowance(AllowanceStatus.ACCEPTED, consented = true).copy(resumeNeeded = true)),
        )

        sut.afterReceive(wallet, generation = 2uL)

        verify(wallet, never()).resumeAllowanceExecutor(any())
        assertEquals(PaykitAllowancePause.RESTORED, pauseReason())
        assertEquals(listOf(false), sut.entries.value?.map { it.needsNewOne })
    }

    @Test
    fun `only the app that pays under an allowance resumes its executor`() = runTest {
        val own = ByteArray(16) { 7 }
        whenever(wallet.appId()).thenReturn(own)
        val accepted = allowance(AllowanceStatus.ACCEPTED)
        whenever(wallet.allowances()).thenReturn(allowanceList(accepted.copy(executorAppId = ByteArray(16) { 8 })))

        sut.afterReceive(wallet)

        assertEquals(false, sut.entries.value?.single()?.canPayHere)
        verify(wallet, never()).resumeAllowanceExecutor(any())

        whenever(wallet.allowances()).thenReturn(allowanceList(accepted.copy(executorAppId = own.copyOf())))
        sut.afterReceive(wallet)

        assertEquals(true, sut.entries.value?.single()?.canPayHere)
        verify(wallet).resumeAllowanceExecutor(RECORD)
    }

    @Test
    fun `an executor that needs confirming can still be ended`() {
        val view = allowance(AllowanceStatus.ACCEPTED, needsConfirmation = true)
        val allowance = checkNotNull(PaykitAllowance.from(view))

        assertTrue(allowance.canEnd)
    }

    @Test
    fun `an allowance that waits for its conflict check can still be ended`() = runTest {
        val accepted = allowance(AllowanceStatus.AWAITING_CONFLICT_CHECK).copy(acceptanceCreatedAtMs = 1uL)
        whenever(wallet.allowances()).thenReturn(allowanceList(accepted))
        sut.refresh()

        assertTrue(sut.end(RECORD.toHex()).isSuccess)
        verify(wallet).endAllowance(RECORD)

        // One asked of this wallet that it never accepted is declined, not ended.
        whenever(wallet.allowances()).thenReturn(allowanceList(accepted.copy(acceptanceCreatedAtMs = null)))
        sut.refresh()
        assertEquals(PaykitAllowanceError.Unavailable, sut.end(RECORD.toHex()).exceptionOrNull())
    }

    @Test
    fun `an end that may still take effect counts and is made again, any other that failed doesn't`() = runTest {
        val accepted = allowance(AllowanceStatus.ACCEPTED, needsConfirmation = true)
        val keptBatch = mock<WalletFailure> { on { keptBatch() } doReturn ByteArray(1) }
        val errors = mapOf(
            WalletException.OutcomeUnknown(mock()) to true,
            WalletException.NeedsUser(keptBatch) to true,
            WalletException.Storage(StorageException.Full()) to true,
            WalletException.Closed() to true,
            WalletException.NeedsUser(mock()) to false,
            WalletException.RetryLater(mock()) to false,
            WalletException.NotSent(mock()) to false,
        )
        for ((error, isMadeAgain) in errors) {
            whenever(wallet.allowances()).thenReturn(allowanceList(accepted))
            sut.refresh()
            assertTrue(sut.entries.value?.single()?.canEnd == true, "$error")
            clearInvocations(wallet)
            whenever(wallet.endAllowance(any())).thenAnswer { throw error }

            // What is made again anyway needs nothing of the user.
            assertEquals(isMadeAgain, sut.end(RECORD.toHex()).isSuccess, "$error")

            val status = if (isMadeAgain) AllowanceStatus.ENDED else AllowanceStatus.ACCEPTED
            assertEquals(status, sut.entries.value?.single()?.lifecycle, "$error")
            assertEquals(isMadeAgain, sut.automaticPaymentPause.value == null, "Nothing to resume: $error")
            sut.afterReceive(wallet)
            verify(wallet, times(if (isMadeAgain) 2 else 1)).endAllowance(RECORD)

            whenever(wallet.allowances()).thenReturn(allowanceList(accepted.copy(status = AllowanceStatus.ENDED)))
            sut.afterReceive(wallet)
        }
    }

    @Test
    fun `an end without an answer fails where another app of the identity pays, and is made again all the same`() =
        runTest {
            val own = ByteArray(16) { 7 }
            whenever(wallet.appId()).thenReturn(own)
            whenever(wallet.endAllowance(any())).thenAnswer { throw noAnswer() }
            val accepted = allowance(AllowanceStatus.ACCEPTED).copy(executorAppId = ByteArray(16) { 8 })
            val cases = listOf(
                accepted to false,
                accepted.copy(executorAppId = own.copyOf()) to true,
                // The app that pays is the contact's.
                accepted.copy(role = AllowanceRole.ALLOWEE) to true,
            )
            for ((view, isOver) in cases) {
                whenever(wallet.allowances()).thenReturn(allowanceList(view))
                sut.refresh()
                clearInvocations(wallet)

                assertEquals(isOver, sut.end(RECORD.toHex()).isSuccess)

                // The other app can pay until the end reached the server.
                val status = if (isOver) AllowanceStatus.ENDED else AllowanceStatus.ACCEPTED
                assertEquals(status, sut.entries.value?.single()?.lifecycle)
                assertEquals(status, sut.listed(wallet).entries.single().lifecycle)
                sut.afterReceive(wallet)
                assertEquals(status, sut.entries.value?.single()?.lifecycle)
                verify(wallet, times(2)).endAllowance(RECORD)
                whenever(wallet.allowances()).thenReturn(allowanceList(view.copy(status = AllowanceStatus.ENDED)))
                sut.afterReceive(wallet)
                assertEquals(AllowanceStatus.ENDED, sut.entries.value?.single()?.lifecycle)
                assertEquals(emptySet(), journal.read().endingAllowances)
            }
        }

    @Test
    fun `an allowance goes on as it is when the user ends it before the list is complete`() = runTest {
        val accepted = allowance(AllowanceStatus.ACCEPTED)
        whenever(wallet.allowances()).thenReturn(allowanceList(accepted, complete = false))
        sut.refresh()

        assertIs<PaykitRequestsError.RecordsNotListed>(sut.end(RECORD.toHex()).exceptionOrNull())
        assertEquals(PaykitAllowanceState(), journal.read())
        verify(wallet, never()).endAllowance(any())

        whenever(wallet.allowances()).thenReturn(allowanceList(accepted))
        assertTrue(sut.end(RECORD.toHex()).isSuccess)
        verify(wallet).endAllowance(RECORD)
    }

    @Test
    fun `an allowance goes on as it is when Paykit can't change it any more, also while it still shows`() = runTest {
        val accepted = allowance(AllowanceStatus.ACCEPTED)
        val offered = allowance(AllowanceStatus.PROPOSED).copy(proposedHere = false)
        for (complete in listOf(false, true)) {
            for ((view, act) in listOf(accepted to sut::end, offered to sut::accept, offered to sut::reject)) {
                whenever(wallet.allowances()).thenReturn(allowanceList(view))
                sut.refresh()
                assertEquals(view.status, sut.entries.value?.single()?.lifecycle)
                // One left out is there, and Paykit can't open it right now.
                whenever(wallet.allowances()).thenReturn(allowanceList(leftOut = 1uL, complete = complete))

                assertTrue(act(RECORD.toHex()).isFailure)

                assertEquals(PaykitAllowanceState(), journal.read())
            }
        }
        assertEquals(emptyList(), ending)
        verify(wallet, never()).endAllowance(any())
        verify(wallet, never()).acceptExecutableAllowance(any(), any())
        verify(wallet, never()).rejectAllowance(any())
    }

    @Test
    fun `an end that may have gone out is made again, also once the user's second one surely didn't`() = runTest {
        whenever(wallet.appId()).thenReturn(ByteArray(16) { 7 })
        val view = allowance(AllowanceStatus.ACCEPTED).copy(executorAppId = ByteArray(16) { 8 })
        whenever(wallet.allowances()).thenReturn(allowanceList(view))
        sut.refresh()
        val errors = listOf(noAnswer(), noAnswer(), WalletException.RetryLater(mock<WalletFailure>()))
        for (error in errors) {
            whenever(wallet.endAllowance(any())).thenAnswer { throw error }

            assertEquals(error, sut.end(RECORD.toHex()).exceptionOrNull())

            assertEquals(setOf(RECORD.toHex()), journal.read().endingAllowances, "$error")
        }
        verify(wallet, times(errors.size)).endAllowance(RECORD)
        sut.afterReceive(wallet)
        verify(wallet, times(errors.size + 1)).endAllowance(RECORD)
    }

    @Test
    fun `an end that surely didn't go out leaves an earlier one noted also while that can't be read`() = runTest {
        whenever(wallet.appId()).thenReturn(ByteArray(16) { 7 })
        val view = allowance(AllowanceStatus.ACCEPTED).copy(executorAppId = ByteArray(16) { 8 })
        whenever(wallet.allowances()).thenReturn(allowanceList(view))
        sut.refresh()
        whenever(wallet.endAllowance(any())).thenAnswer { throw noAnswer() }
        assertTrue(sut.end(RECORD.toHex()).isFailure)
        val file = File(folder.root, "allowances.json")
        val kept = file.readBytes()

        file.writeText("not a state")
        whenever(wallet.endAllowance(any())).thenAnswer {
            file.writeBytes(kept)
            throw WalletException.RetryLater(mock<WalletFailure>())
        }
        assertTrue(sut.end(RECORD.toHex()).isFailure)

        assertEquals(setOf(RECORD.toHex()), journal.read().endingAllowances)
    }

    @Test
    fun `an end paykit didn't record yet is over at once, except where another app of the identity pays`() = runTest {
        val own = ByteArray(16) { 7 }
        whenever(wallet.appId()).thenReturn(own)
        val ended = allowance(AllowanceStatus.ENDED)
            .copy(executorAppId = ByteArray(16) { 8 }, acceptanceCreatedAtMs = 1uL, endNotRecorded = true)
        val cases = listOf(
            ended to AllowanceStatus.ACCEPTED,
            ended.copy(executorAppId = own.copyOf()) to AllowanceStatus.ENDED,
            ended.copy(role = AllowanceRole.ALLOWEE) to AllowanceStatus.ENDED,
            ended.copy(acceptanceCreatedAtMs = null) to AllowanceStatus.ENDED,
        )
        for ((view, status) in cases) {
            whenever(wallet.allowances()).thenReturn(allowanceList(view))
            sut.refresh()

            assertEquals(status, sut.entries.value?.single()?.lifecycle)
            assertEquals(status, sut.listed(wallet).entries.single().lifecycle)
            assertEquals(status == AllowanceStatus.ACCEPTED, sut.end(RECORD.toHex()).isSuccess)

            whenever(wallet.allowances()).thenReturn(allowanceList(view.copy(endNotRecorded = false)))
            sut.afterReceive(wallet)
            assertEquals(AllowanceStatus.ENDED, sut.entries.value?.single()?.lifecycle)
        }
        verify(wallet).endAllowance(RECORD)
    }

    @Test
    fun `an allowance the user ended is neither shown as paused nor resumed, also while another app pays`() = runTest {
        whenever(wallet.appId()).thenReturn(ByteArray(16) { 7 })
        val view = allowance(AllowanceStatus.ACCEPTED).copy(executorAppId = ByteArray(16) { 8 }, resumeNeeded = true)
        val offer = AllowanceResumeOffer(RECORD, mock(), confirmsAllowance = false, mock<AllowanceResumeToken>())
        whenever(wallet.allowanceResume(any())).thenReturn(AllowanceResume.Offered(offer))
        whenever(wallet.allowances()).thenReturn(allowanceList(view))
        sut.refresh()
        val shown = shownPause()
        assertEquals(1, shown.size)
        whenever(wallet.endAllowance(any())).thenAnswer { throw noAnswer() }
        assertTrue(sut.end(RECORD.toHex()).isFailure)

        assertEquals(emptyList(), shownPause())
        assertTrue(sut.resumeAutomaticPayments(shown).isSuccess)

        verify(wallet, never()).confirmAllowanceResume(any(), any())
    }

    @Test
    fun `an allowance isn't resumed once the user ended it or signed out while another one resumed`() = runTest {
        val others = List(3) { index -> ByteArray(8) { (4 + index).toByte() } }
        val holds = List(2) { mock<AllowanceHold>() }
        val held = allowance(AllowanceStatus.ACCEPTED, needsConfirmation = true)
        val state = File(folder.root, "allowances.json")
        val changes = listOf<suspend (ByteArray) -> Unit>(
            { assertTrue(sut.end(it.toHex()).isSuccess) },
            { openWallet = null },
            { state.writeText("not a state") },
        )
        var onConfirm: suspend () -> Unit = {}
        whenever(wallet.confirmAllowanceExecutor(holds.first(), true)).doSuspendableAnswer { onConfirm() }
        for ((other, change) in others.zip(changes)) {
            clearInvocations(wallet)
            openWallet = wallet
            onConfirm = { change(other) }
            whenever(wallet.allowances()).thenReturn(
                allowanceList(held.copy(hold = holds.first()), held.copy(record = other, hold = holds.last())),
            )
            sut.refresh()

            val result = sut.resumeAutomaticPayments(shownPause())

            assertEquals(change === changes.first(), result.isSuccess, "Whether that is known")
            verify(wallet).confirmAllowanceExecutor(holds.first(), true)
            verify(wallet, never()).confirmAllowanceExecutor(holds.last(), true)
        }
    }

    @Test
    fun `no executor resumes by itself once the user ended its allowance or signed out while another one did`() =
        runTest {
            val others = List(2) { index -> ByteArray(8) { (4 + index).toByte() } }
            val accepted = allowance(AllowanceStatus.ACCEPTED)
            val changes = listOf<suspend (ByteArray) -> Unit>(
                { assertTrue(sut.end(it.toHex()).isSuccess) },
                { openWallet = null },
            )
            var onResume: suspend () -> Unit = {}
            whenever(wallet.resumeAllowanceExecutor(RECORD)).doSuspendableAnswer { onResume() }
            for ((other, change) in others.zip(changes)) {
                clearInvocations(wallet)
                onResume = { change(other) }
                whenever(wallet.allowances()).thenReturn(allowanceList(accepted, accepted.copy(record = other)))
                sut.refresh()

                sut.afterReceive(wallet)

                verify(wallet).resumeAllowanceExecutor(RECORD)
                verify(wallet, never()).resumeAllowanceExecutor(other)
            }
        }

    @Test
    fun `an end stays until Paykit lists the allowance as over`() = runTest {
        val accepted = allowance(AllowanceStatus.ACCEPTED)
        for (over in listOf(AllowanceStatus.ENDED, AllowanceStatus.REJECTED, AllowanceStatus.CONFLICTED)) {
            whenever(wallet.allowances()).thenReturn(allowanceList(accepted))
            sut.refresh()
            clearInvocations(wallet)
            assertTrue(sut.end(RECORD.toHex()).isSuccess)
            assertEquals(AllowanceStatus.ENDED, sut.entries.value?.single()?.lifecycle, "Paykit kept it")

            for (list in listOf(allowanceList(), allowanceList(accepted, leftOut = 1uL))) {
                whenever(wallet.allowances()).thenReturn(list)
                sut.afterReceive(wallet)
            }
            verify(wallet, times(2)).endAllowance(RECORD)
            verify(wallet, never()).resumeAllowanceExecutor(any())

            whenever(wallet.allowances()).thenReturn(allowanceList(accepted.copy(status = over)))
            sut.afterReceive(wallet)
            whenever(wallet.allowances()).thenReturn(allowanceList(accepted))
            sut.refresh()
            assertEquals(AllowanceStatus.ACCEPTED, sut.entries.value?.single()?.lifecycle, "$over")
        }
    }

    @Test
    fun `no allowance resumes while which ones the user ended can't be read`() = runTest {
        whenever(wallet.allowances()).thenReturn(allowanceList(allowance(AllowanceStatus.ACCEPTED)))
        val unreadable = File(folder.root, "allowances.json").apply { writeText("not a state") }

        sut.afterReceive(wallet)
        verify(wallet, never()).resumeAllowanceExecutor(any())

        assertTrue(unreadable.delete())
        sut.afterReceive(wallet)
        verify(wallet).resumeAllowanceExecutor(RECORD)
    }

    @Test
    fun `an allowance the user ended isn't taken for a new one with its contact`() = runTest {
        whenever(wallet.allowances()).thenReturn(allowanceList(allowance(AllowanceStatus.ACCEPTED)))
        whenever(wallet.proposeExecutableAllowance(any(), any(), any()))
            .thenReturn(SentAllowance(ByteArray(8) { 4 }, "id", "message", mock()))
        sut.refresh()
        assertTrue(sut.end(RECORD.toHex()).isSuccess)

        assertTrue(sut.propose(CONTACT, TERMS, LIMITS).isSuccess)

        verify(wallet).proposeExecutableAllowance(any(), any(), any())
    }

    @Test
    fun `an allowance is ended also when that can't be kept`() = runTest {
        val accepted = allowance(AllowanceStatus.ACCEPTED)
        whenever(wallet.allowances()).thenReturn(allowanceList(accepted))
        sut.refresh()
        failWrites()
        whenever(wallet.endAllowance(any())).thenAnswer { throw WalletException.OutcomeUnknown(mock()) }

        assertTrue(sut.end(RECORD.toHex()).isFailure)
        assertEquals(AllowanceStatus.ACCEPTED, sut.entries.value?.single()?.lifecycle)

        doReturn("message").whenever(wallet).endAllowance(any())
        assertTrue(sut.end(RECORD.toHex()).isSuccess)
        verify(wallet, times(2)).endAllowance(RECORD)
    }

    @Test
    fun `each change of an allowance is backed up, and only the user's own waits for no payment`() = runTest {
        val asked = allowance(AllowanceStatus.PROPOSED)
        val accepted = allowance(AllowanceStatus.ACCEPTED)
        val paused = allowance(AllowanceStatus.ACCEPTED, needsConfirmation = true).copy(hold = mock())
        val sent = SentAllowance(RECORD, "id", "message", mock())
        whenever(wallet.proposeExecutableAllowance(any(), any(), any())).thenReturn(sent)
        val changes = mapOf<String, Pair<AllowanceView, suspend () -> Unit>>(
            "an allowance proposed" to
                (accepted to { sut.propose(CONTACT, TERMS, LIMITS, listOf(RECORD.toHex())).getOrThrow() }),
            "an allowance accepted" to (asked to { sut.accept(RECORD.toHex()).getOrThrow() }),
            "an allowance rejected" to (asked to { sut.reject(RECORD.toHex()).getOrThrow() }),
            "an allowance resumed" to (paused to { sut.resumeAutomaticPayments(shownPause()).getOrThrow() }),
            "an offer accepted" to (offer() to { sut.afterReceive(wallet) }),
            "an executor resumed" to (accepted to { sut.afterReceive(wallet) }),
            // Last, as an allowance the user ended is shown for nothing else.
            "an allowance ended" to (accepted to { sut.end(RECORD.toHex()).getOrThrow() }),
        )
        val madeByFeed = setOf("an offer accepted", "an executor resumed")
        for ((name, change) in changes) {
            val (view, act) = change
            whenever(wallet.allowances()).thenReturn(allowanceList(view))
            sut.refresh()
            storeChanges = 0
            userChanges = 0
            act()
            assertTrue(storeChanges > 0, name)
            assertEquals(if (name in madeByFeed) 0 else 1, userChanges, name)
        }

        whenever(wallet.allowances()).thenReturn(allowanceList())
        storeChanges = 0
        sut.afterReceive(wallet)
        assertEquals(0, storeChanges)
    }

    @Test
    fun `a failed change of an allowance that can have left a message has the feed read before that is sent`() =
        runTest {
            val asked = allowance(AllowanceStatus.PROPOSED)
            val accepted = allowance(AllowanceStatus.ACCEPTED)
            val paused = allowance(AllowanceStatus.ACCEPTED, needsConfirmation = true).copy(hold = mock())
            val changes = mapOf<String, Pair<AllowanceView, suspend () -> Unit>>(
                "an allowance proposed" to
                    (accepted to { sut.propose(CONTACT, TERMS, LIMITS, listOf(RECORD.toHex())) }),
                "an allowance accepted" to (asked to { sut.accept(RECORD.toHex()) }),
                "an allowance rejected" to (asked to { sut.reject(RECORD.toHex()) }),
                "an allowance ended" to (accepted to { sut.end(RECORD.toHex()) }),
                "an allowance resumed" to (paused to { sut.resumeAutomaticPayments(shownPause()) }),
            )
            // The feed makes these again with its next read, which comes as usual.
            val repeated = mapOf<String, Pair<AllowanceView, suspend () -> Unit>>(
                "an offer accepted" to (offer() to { sut.afterReceive(wallet) }),
                "an executor resumed" to (accepted to { sut.afterReceive(wallet) }),
            )
            readsWhole = true
            val keptBatch = mock<WalletFailure> { on { keptBatch() } doReturn ByteArray(1) }
            val errors = mapOf(
                WalletException.OutcomeUnknown(mock()) to true,
                WalletException.NeedsUser(keptBatch) to true,
                WalletException.NotSent(mock()) to false,
            )
            for ((error, isLeft) in errors) {
                whenever(wallet.proposeExecutableAllowance(any(), any(), any())).thenAnswer { throw error }
                whenever(wallet.acceptExecutableAllowance(any(), any())).thenAnswer { throw error }
                whenever(wallet.rejectAllowance(any())).thenAnswer { throw error }
                whenever(wallet.endAllowance(any())).thenAnswer { throw error }
                whenever(wallet.confirmAllowanceExecutor(any(), any())).thenAnswer { throw error }
                whenever(wallet.acceptAllowance(any())).thenAnswer { throw error }
                whenever(wallet.resumeAllowanceExecutor(any())).thenAnswer { throw error }
                for ((name, change) in changes + repeated) {
                    val (view, act) = change
                    whenever(wallet.allowances()).thenReturn(allowanceList(view))
                    sut.refresh()
                    storeChanges = 0
                    messagesLeft.clear()

                    act()

                    val expected = listOf(name !in repeated).takeIf { isLeft }.orEmpty()
                    assertEquals(expected, messagesLeft, "$name: $error")
                    assertEquals(0, storeChanges, "$name: $error")

                    // One the user ended is ended again until it is over.
                    whenever(wallet.allowances())
                        .thenReturn(allowanceList(view.copy(status = AllowanceStatus.ENDED)))
                    sut.afterReceive(wallet)
                }
            }
        }

    @Test
    fun `subscribed covers every running status, and held ones only with a period record`() {
        val period = mock<PeriodView>()
        listOf(
            RecurringRequestStatus.SUBSCRIBED,
            RecurringRequestStatus.BEING_PAID_HERE,
            RecurringRequestStatus.BEING_HANDLED_BY_OTHER_WALLET,
            RecurringRequestStatus.MAY_BE_PAID,
            RecurringRequestStatus.PAID,
        ).forEach { assertTrue(PaykitIncomingRequest.isSubscribed(recurring(it, emptyList())), "$it") }
        listOf(RecurringRequestStatus.HELD, RecurringRequestStatus.BLOCKED, RecurringRequestStatus.DIVERGENT).forEach {
            assertFalse(PaykitIncomingRequest.isSubscribed(recurring(it, emptyList())), "$it")
            assertTrue(PaykitIncomingRequest.isSubscribed(recurring(it, listOf(period))), "$it")
        }
        assertFalse(PaykitIncomingRequest.isSubscribed(recurring(RecurringRequestStatus.OPEN, emptyList())))
    }

    private fun recurring(status: RecurringRequestStatus, periods: List<PeriodView>) = mock<RecurringRequest> {
        on { this.status } doReturn status
        on { this.periods } doReturn periods
    }

    /** An accepted Allowance Paykit holds while [isHeld], and what it answers when asked for its [resume]. */
    private suspend fun stubHeld(
        isExecutor: Boolean,
        isHeld: () -> Boolean = { true },
        resume: () -> AllowanceResume,
    ) {
        val own = ByteArray(16) { 7 }
        val held = WalletException.NeedsUser(
            mock<WalletFailure> { on { code() } doReturn "allowance_execution_held" },
        )
        val accepted = allowance(AllowanceStatus.ACCEPTED).copy(executorAppId = own.takeIf { isExecutor })
        whenever(wallet.appId()).thenReturn(own)
        whenever(wallet.allowances()).thenReturn(allowanceList(accepted))
        whenever(wallet.resumeAllowanceExecutor(any())).doSuspendableAnswer { if (isHeld()) throw held }
        whenever(wallet.allowanceResume(any())).doSuspendableAnswer { resume() }
    }

    /** Nothing can be saved any more, as on a full disk. */
    private fun noAnswer() =
        WalletException.OutcomeUnknown(mock<WalletFailure> { on { code() } doReturn "transport_no_answer" })

    private fun failWrites() = assertTrue(File(folder.root, "allowances.json.tmp").mkdir())

    private fun shownPause(): List<PaykitPausedAllowance> = sut.automaticPaymentPause.value?.allowances.orEmpty()

    private fun pauseReason(): PaykitAllowancePause? = sut.automaticPaymentPause.value?.reason

    private fun offer() = allowance(AllowanceStatus.PROPOSED).copy(role = AllowanceRole.ALLOWEE)

    private fun request(seed: Int, createdAtMs: Long = 1L) = PaykitIncomingRequest(
        id = RequestId(ByteArray(32) { 1 }, ByteArray(32) { seed.toByte() }),
        payee = CONTACT,
        amount = PaykitBitcoin.amount(1_000uL),
        note = "",
        createdAtMs = createdAtMs,
        expiresAtMs = null,
        status = PaykitIncomingRequest.Status.PAYABLE,
        manualOnly = false,
    )

    private fun allowance(
        status: AllowanceStatus,
        needsConfirmation: Boolean = false,
        consented: Boolean = false,
    ) = AllowanceView(
        record = RECORD,
        counterparty = ByteArray(32) { 1 },
        allowanceId = "id",
        role = AllowanceRole.ALLOWER,
        proposedHere = false,
        terms = PaykitWalletAllowances.terms(1_000uL, 50_000uL),
        acceptanceCreatedAtMs = null,
        status = status,
        endNotRecorded = false,
        executorAppId = null,
        consented = consented,
        confirmationNeeded = needsConfirmation,
        hold = mock(),
        resumeNeeded = false,
        blocked = null,
        totals = null,
    )
}
