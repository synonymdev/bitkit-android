package to.bitkit.repositories

import com.synonym.bitkitcore.OnchainBroadcastState
import com.synonym.bitkitcore.OnchainWalletException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.Json
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.data.keychain.Keychain
import to.bitkit.models.ActiveOnchainAttemptBackup
import to.bitkit.models.WalletScope
import to.bitkit.onchain.FakeCoreWallet
import to.bitkit.onchain.FakeOnchainSendWallet
import to.bitkit.onchain.OnchainBroadcastStatus
import to.bitkit.onchain.OnchainCoreSend
import to.bitkit.onchain.OnchainOpenWallet
import to.bitkit.onchain.OnchainOutpoint
import to.bitkit.onchain.OnchainSendOutcome
import to.bitkit.onchain.OnchainSendWallet
import to.bitkit.onchain.OnchainSpender
import to.bitkit.onchain.OnchainStoredTransaction
import to.bitkit.onchain.corePrepared
import to.bitkit.onchain.coreRow
import to.bitkit.onchain.coreTx
import to.bitkit.services.LightningService
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * The way out of every open attempt, on the bitkit-core wallet: which of settle, retry and cancel really ends an
 * attempt of each kind in each state. The ways are found by running the journal, the store and the send code on a
 * wallet whose answers follow bitkit-core's rules; the expected table is written out by hand below. Whether a request
 * has ended and whether its retry is authorized are inputs here: the proof code that decides them has its own tests.
 */
@OptIn(ExperimentalTime::class)
class OnchainSendWaysOutTest : BaseUnitTest() {
    private companion object {
        val COIN = OnchainOutpoint("11".repeat(32), 0u)
        val FIRST = "ab".repeat(32)
        val SECOND = "cd".repeat(32)
        val CANCEL = "77".repeat(32)
        val FOREIGN = "99".repeat(32)
        const val ADDRESS = "bcrt1qrecipient"
        const val STORED_RATE = 3uL
        const val RETRY_RATE = 5uL
    }

    private enum class Kind {
        ORDINARY, SEND_MAX, REQUEST, REQUEST_WITH_PROOF, REQUEST_ENDED, SPARK_DEPOSIT, EXIT_NEEDED,
        EXIT_NOT_NEEDED, BLOCKTANK
    }

    /** U: a row without an outcome. D: a dropped row. N: nothing. R: stored as rejected by a released version. */
    private enum class State { U, D, N, R }

    private enum class Way { SETTLES, RETRY, CANCEL }

    private class CoreSendWallet(
        private val send: OnchainCoreSend,
        private val core: FakeCoreWallet,
    ) : OnchainSendWallet {
        private val open = OnchainOpenWallet(core) { true }

        override suspend fun prepareSend(
            address: String,
            amountSats: ULong,
            satsPerVByte: ULong,
            utxos: List<OnchainOutpoint>?,
            walletIndex: Int,
            deadline: Instant?,
        ) = send.prepareSend(open, address, amountSats, satsPerVByte, utxos, deadline)

        override suspend fun prepareSendAll(
            address: String,
            satsPerVByte: ULong,
            utxos: List<OnchainOutpoint>?,
            walletIndex: Int,
            deadline: Instant?,
        ) = send.prepareSendAll(open, address, satsPerVByte, utxos, deadline)

        override suspend fun prepareRetry(attempt: OnchainSendAttempt, satsPerVByte: ULong, deadline: Instant?) =
            send.prepareRetry(open, attempt, satsPerVByte, deadline) {}

        override suspend fun prepareCancel(attempt: OnchainSendAttempt) =
            send.prepareCancel(open, attempt) { "bcrt1qown" }

        override suspend fun broadcastStatus(txids: List<String>) = send.broadcastStatus(core, txids)

        override suspend fun candidatesNeverReachedNetwork(attempt: OnchainSendAttempt) =
            send.candidatesNeverReachedNetwork(core, attempt)

        override suspend fun confirmedSpender(coins: List<OnchainOutpoint>, notIn: List<String>) =
            send.confirmedSpender(core, coins, notIn)
    }

    private inner class Fixture(val kind: Kind, val state: State, cancelWorthFee: Boolean = true) {
        var saved: String? = null
        val keychain = mock<Keychain>()
        val service = mock<LightningService>()
        val core = FakeCoreWallet()
        val details = mutableMapOf<String, OnchainStoredTransaction>()
        val wallet = CoreSendWallet(
            OnchainCoreSend(CoroutineScope(SupervisorJob() + testDispatcher), Clock.System) { details[it.lowercase()] },
            core,
        )
        val store: OnchainSendAttemptStore
        val coordinator: OnchainSendCoordinator
        val attempt = attempt(kind, state)

        /** What the proof code decides before a cancel is built: the request, order or exit has ended. */
        val hasEnded = kind in setOf(Kind.REQUEST_ENDED, Kind.EXIT_NOT_NEEDED, Kind.BLOCKTANK)

        init {
            whenever(service.currentWalletIndex).thenReturn(0)
            whenever(keychain.loadString(eq(Keychain.Key.ONCHAIN_SEND_ATTEMPT.name), any())).thenAnswer { saved }
            whenever { keychain.upsertString(eq(Keychain.Key.ONCHAIN_SEND_ATTEMPT.name), any(), any()) }
                .doSuspendableAnswer { saved = it.getArgument(1) }
            whenever { keychain.delete(eq(Keychain.Key.ONCHAIN_SEND_ATTEMPT.name), any()) }
                .doSuspendableAnswer { saved = null }
            saved = Json.encodeToString(attempt)
            store = OnchainSendAttemptStore(testDispatcher, keychain, service, Clock.System)
            coordinator = OnchainSendCoordinator(store, OnchainPreparedSenderAdapter(wallet), wallet, testDispatcher)

            // The coin's own transaction is confirmed and listed; the coin is spent in the wallet's view only while
            // a transaction of the attempt is held without an outcome.
            core.listed = listOf(coreTx(COIN.txid, height = 90u))
            core.spendable = if (state == State.U) emptyList() else listOf(COIN)
            core.rows = when (state) {
                State.U -> listOf(coreRow(FIRST, OnchainBroadcastState.UNKNOWN))
                State.D -> listOf(coreRow(FIRST, OnchainBroadcastState.DROPPED))
                State.N, State.R -> emptyList()
            }
            // A send of everything has no change: bitkit-core cannot bump it, and the stored amount no longer fits
            // its coins at a higher rate.
            core.bump = { _, _ ->
                if (kind == Kind.SEND_MAX) throw OnchainWalletException.NoChangeOutput()
                corePrepared(SECOND, listOf(COIN), feeSats = 235uL)
            }
            core.send = { _, kwu, _ ->
                if (kind == Kind.SEND_MAX && kwu > STORED_RATE * 250uL) throw OnchainWalletException.InsufficientFunds()
                corePrepared(SECOND, listOf(COIN), feeSats = 235uL)
            }
            core.sendAll = { _, kwu, _ ->
                if (!cancelWorthFee) throw OnchainWalletException.UneconomicalOutputs()
                corePrepared(CANCEL, listOf(COIN), 500uL, feeSats = (kwu * 440uL + 999uL) / 1_000uL, weight = 440uL)
            }
        }

        /** What the screen and the proof code decide before a retry is sent. */
        fun authorizeRetry() {
            val isRefused = kind in setOf(
                // The request's record already carries a proof.
                Kind.REQUEST_WITH_PROOF,
                // The request's deadline has passed.
                Kind.REQUEST_ENDED,
                Kind.EXIT_NOT_NEEDED,
                Kind.BLOCKTANK,
            )
            check(!isRefused) { "retry refused" }
        }
    }

    private fun attempt(kind: Kind, state: State): OnchainSendAttempt {
        val isRequest = kind in setOf(Kind.REQUEST, Kind.REQUEST_WITH_PROOF, Kind.REQUEST_ENDED)
        return OnchainSendAttempt(
            walletId = WalletScope.default,
            attemptId = "attempt-1",
            requestId = PaykitPaymentRequestId("request", "payer", "receiver").takeIf { isRequest },
            orderId = "order-1".takeIf { kind == Kind.BLOCKTANK },
            address = ADDRESS,
            amountSats = 1_000uL,
            isMaxAmount = kind == Kind.SEND_MAX,
            feeRateSatsPerVByte = STORED_RATE,
            isTransfer = kind == Kind.SPARK_DEPOSIT || kind == Kind.BLOCKTANK,
            channelId = null,
            tags = emptyList(),
            evidence = if (state == State.R) OnchainSendEvidence.Rejected else OnchainSendEvidence.Unknown,
            txid = FIRST,
            refusalReason = "refused".takeIf { state == State.R },
            transferContext = OnchainTransferContext(1_141uL, 2_000uL, 0uL, 1_000uL).takeIf { kind == Kind.BLOCKTANK },
            payerIdentity = "payer".takeIf { isRequest },
            originalInputs = listOf(COIN),
            candidateTxids = listOf(FIRST),
            candidateFeeRates = mapOf(FIRST to STORED_RATE),
            candidateMiningFees = mapOf(FIRST to 141uL),
        )
    }

    private suspend fun settles(kind: Kind, state: State): Boolean {
        val f = Fixture(kind, state)
        // As the attempt stands, settling ends nothing and removes nothing.
        assertEquals(f.attempt, f.coordinator.settle())
        assertEquals(f.attempt, f.store.current())
        if (state != State.U) return false
        // A row without an outcome gets one at the wallet's next sync.
        f.core.rows = listOf(coreRow(FIRST, OnchainBroadcastState.ACCEPTED))
        val after = requireNotNull(f.coordinator.settle())
        assertEquals(FIRST, after.txid)
        return after.hasPositiveEvidence
    }

    private suspend fun retries(kind: Kind, state: State): Boolean {
        val f = Fixture(kind, state)
        val result = f.coordinator.retryOriginal(f.attempt.attemptId, f.attempt.walletId, RETRY_RATE) {
            f.authorizeRetry()
        }
        val current = requireNotNull(f.store.current())
        if (result.getOrNull() == OnchainSendOutcome.Accepted(SECOND)) {
            assertTrue(current.hasPositiveEvidence)
            assertEquals(listOf(FIRST, SECOND), current.candidateTxids)
            assertEquals(f.attempt.amountSats, current.amountSats)
            return true
        }
        // A retry that sent nothing leaves the attempt as it found it.
        assertTrue(result.isFailure)
        assertEquals(f.attempt, current)
        assertFalse(OnchainSendWork.isRunning)
        return false
    }

    private suspend fun cancels(kind: Kind, state: State, cancelWorthFee: Boolean): Boolean {
        val f = Fixture(kind, state, cancelWorthFee)
        if (!f.attempt.canBeAbandoned || !f.hasEnded) return false
        if (!f.wallet.candidatesNeverReachedNetwork(f.attempt)) return false
        val prepared = runCatching { f.wallet.prepareCancel(f.attempt) }.getOrElse { return false }
        assertEquals(listOf(COIN), prepared.receipt.inputs)
        assertTrue(releaseOutbids(prepared.receipt, f.attempt))
        return prepared.broadcast() == OnchainSendOutcome.Accepted(CANCEL, feeSats = prepared.receipt.miningFeeSats)
    }

    private suspend fun waysOut(kind: Kind, state: State, cancelWorthFee: Boolean = true): Set<Way> = buildSet {
        if (settles(kind, state)) add(Way.SETTLES)
        if (retries(kind, state)) add(Way.RETRY)
        if (cancels(kind, state, cancelWorthFee)) add(Way.CANCEL)
    }

    private val settlesOrRetries = setOf(Way.SETTLES, Way.RETRY)
    private val retry = setOf(Way.RETRY)
    private val cancel = setOf(Way.CANCEL)
    private val settlesOnly = setOf(Way.SETTLES)
    private val none = emptySet<Way>()

    /** Columns U, D, N, R. Null: the cell is not reachable, since no order is funded through this wallet. */
    private val expected: Map<Kind, List<Set<Way>?>> = mapOf(
        Kind.ORDINARY to listOf(settlesOrRetries, retry, retry, retry),
        // No change output to bump from, and the stored amount no longer fits its coins at a higher rate.
        Kind.SEND_MAX to listOf(settlesOnly, none, none, none),
        Kind.REQUEST to listOf(settlesOrRetries, retry, retry, retry),
        Kind.REQUEST_WITH_PROOF to listOf(settlesOnly, none, none, none),
        Kind.REQUEST_ENDED to listOf(settlesOnly, cancel, cancel, cancel),
        Kind.SPARK_DEPOSIT to listOf(settlesOrRetries, retry, retry, retry),
        Kind.EXIT_NEEDED to listOf(settlesOrRetries, retry, retry, retry),
        Kind.EXIT_NOT_NEEDED to listOf(settlesOnly, cancel, cancel, cancel),
        Kind.BLOCKTANK to listOf(null, null, cancel, cancel),
    )

    /** The cells without a way out, each a known case with what ends it. Any other blocked cell fails the test. */
    private val knownBlocked: Map<Pair<Kind, State>, String> = mapOf(
        (Kind.SEND_MAX to State.D) to "needs the send-all fallback of the retry, which is not in this change",
        (Kind.SEND_MAX to State.N) to "needs the send-all fallback of the retry, which is not in this change",
        (Kind.SEND_MAX to State.R) to "needs the send-all fallback of the retry, which is not in this change",
        (Kind.REQUEST_WITH_PROOF to State.D) to "the cancel, once the request's deadline has passed",
        (Kind.REQUEST_WITH_PROOF to State.N) to "the cancel, once the request's deadline has passed",
        (Kind.REQUEST_WITH_PROOF to State.R) to "the cancel, once the request's deadline has passed",
    )

    @Test
    fun `every open attempt has the way out the table names, and only the known cases are blocked`() = test {
        val blocked = mutableSetOf<Pair<Kind, State>>()
        for (kind in Kind.entries) {
            for (state in State.entries) {
                val want = requireNotNull(expected[kind])[state.ordinal] ?: continue
                val found = waysOut(kind, state)
                assertEquals(want, found, "$kind in $state")
                if (found.isEmpty()) blocked += kind to state
            }
        }
        assertEquals(knownBlocked.keys, blocked)
    }

    @Test
    fun `a cancel that cannot be built leaves its attempt blocked, and nothing else`() = test {
        val canCancel = listOf(Kind.REQUEST_ENDED, Kind.EXIT_NOT_NEEDED, Kind.BLOCKTANK)
        for (kind in Kind.entries) {
            for (state in listOf(State.D, State.N, State.R)) {
                val want = requireNotNull(expected[kind])[state.ordinal] ?: continue
                val found = waysOut(kind, state, cancelWorthFee = false)
                // The coins cost more than they hold at the lowest rate that pays more than the payment.
                assertEquals(if (kind in canCancel) none else want, found, "$kind in $state")
            }
        }
    }

    @Test
    fun `a send of everything is retried at its stored rate while its coins still cover it`() = test {
        val f = Fixture(Kind.SEND_MAX, State.N)
        val result = f.coordinator.retryOriginal(f.attempt.attemptId, f.attempt.walletId, STORED_RATE) {}
        assertEquals(OnchainSendOutcome.Accepted(SECOND), result.getOrThrow())
        assertEquals(listOf("send $ADDRESS 1000 750 1"), f.core.built)
    }

    @Test
    fun `a confirmed spender that pays the address is the payment for every kind and state`() = test {
        for (kind in Kind.entries) {
            for (state in State.entries) {
                for (paid in listOf(400uL, 1_000uL, 1_500uL)) {
                    val f = Fixture(kind, state)
                    f.core.spendable = emptyList()
                    f.core.listed = f.core.listed + coreTx(FOREIGN, height = 95u, feeSats = 300uL)
                    f.details[FOREIGN] = OnchainStoredTransaction(
                        inputs = listOf(COIN),
                        outputs = listOf(OnchainSpender.Output(ADDRESS.uppercase(), paid)),
                    )

                    val settled = requireNotNull(f.coordinator.settle())

                    assertEquals(OnchainSendEvidence.Observed, settled.evidence, "$kind in $state")
                    assertEquals(FOREIGN, settled.txid)
                    // The asked amount stays; what the transaction really pays is kept beside it.
                    assertEquals(1_000uL, settled.amountSats)
                    assertEquals(paid, settled.paidSats)
                    assertEquals(paid.takeIf { it != 1_000uL }, settled.paidAmountSats)
                    assertEquals(listOf(FIRST, FOREIGN), settled.candidateTxids)
                    // The fee the wallet tells is kept. No rate is known for a transaction the journal did not build.
                    assertEquals(300uL, settled.candidateMiningFees[FOREIGN])
                    assertNull(settled.knownWinningFeeRate)
                    assertEquals(settled, f.store.current())
                }
            }
        }
    }

    @Test
    fun `a confirmed spender that does not pay the address, or cannot be read, settles nothing`() = test {
        for (kind in Kind.entries) {
            for (state in State.entries) {
                for (outputs in listOf(listOf(OnchainSpender.Output("bcrt1qelsewhere", 900uL)), null)) {
                    val f = Fixture(kind, state)
                    f.core.spendable = emptyList()
                    f.core.listed = f.core.listed + coreTx(FOREIGN, height = 95u)
                    if (outputs != null) f.details[FOREIGN] = OnchainStoredTransaction(listOf(COIN), outputs)

                    assertEquals(f.attempt, f.coordinator.settle(), "$kind in $state")

                    // Settling never removes an attempt: the close is the user's, on Payment Pending.
                    assertEquals(f.attempt, f.store.current())
                    val spender = f.coordinator.confirmedSpender(f.attempt)
                    assertEquals(outputs != null, spender != null)
                    assertNull(spender?.paidSats(ADDRESS))
                }
            }
        }
    }

    @Test
    fun `an attempt whose coins went elsewhere is closed for every kind, proof first`() = test {
        for (kind in Kind.entries) {
            for (state in State.entries) {
                val f = Fixture(kind, state)
                // A proof that cannot be removed keeps the attempt, and so does an attempt that changed meanwhile.
                assertFalse(f.store.closeSpentElsewhere(f.attempt) { false }, "$kind in $state")
                assertFalse(f.store.closeSpentElsewhere(f.attempt.copy(txid = SECOND)) { true })
                assertEquals(f.attempt, f.store.current())

                var removedFor: OnchainSendAttempt? = null
                assertTrue(
                    f.store.closeSpentElsewhere(f.attempt) {
                        removedFor = it
                        assertEquals(f.attempt, f.store.current())
                        true
                    },
                    "$kind in $state",
                )
                assertEquals(f.attempt, removedFor)
                assertNull(f.store.current())
            }
        }
        // An accepted payment is never closed this way.
        val accepted = Fixture(Kind.ORDINARY, State.N)
        val paid = accepted.attempt.copy(evidence = OnchainSendEvidence.Observed)
        accepted.saved = Json.encodeToString(paid)
        assertFalse(accepted.store.closeSpentElsewhere(paid) { true })
    }

    @Test
    fun `settling writes nothing while a send, a retry or a cancel is at work`() = test {
        val f = Fixture(Kind.ORDINARY, State.U)
        f.core.rows = listOf(coreRow(FIRST, OnchainBroadcastState.ACCEPTED))

        OnchainSendWork.run {
            assertNull(f.coordinator.settle())
            assertNull(f.store.settleAccepted(f.attempt, FIRST, 141uL))
            assertNull(f.store.settleUnknown(f.attempt))
            assertFalse(f.store.closeSpentElsewhere(f.attempt) { true })
        }

        assertEquals(f.attempt, f.store.current())
        assertEquals(OnchainSendEvidence.Observed, f.coordinator.settle()?.evidence)
    }

    @Test
    fun `settling turns a pending attempt with a held transaction into an unknown one, and no other`() = test {
        val f = Fixture(Kind.ORDINARY, State.U)
        val pending = f.attempt.copy(evidence = OnchainSendEvidence.Pending)
        f.saved = Json.encodeToString(pending)
        assertEquals(OnchainSendEvidence.Unknown, f.coordinator.settle()?.evidence)
        assertEquals(OnchainSendEvidence.Unknown, f.store.current()?.evidence)

        // A send that never entered its broadcast is not touched.
        val unsent = pending.copy(initialDispatchAttempted = false)
        f.saved = Json.encodeToString(unsent)
        assertEquals(unsent, f.coordinator.settle())
        assertEquals(unsent, f.store.current())

        // A wallet that cannot be read settles nothing.
        f.core.rowsError = OnchainWalletException.Internal("read")
        f.saved = Json.encodeToString(pending)
        assertEquals(pending, f.coordinator.settle())
    }

    @Test
    fun `a wallet status names the payment the journal accepts`() = test {
        val f = Fixture(Kind.ORDINARY, State.N)
        val fake = FakeOnchainSendWallet()
        val coordinator = OnchainSendCoordinator(f.store, OnchainPreparedSenderAdapter(fake), fake, testDispatcher)
        val boost = "ee".repeat(32)
        fake.status = { OnchainBroadcastStatus.Accepted(boost.uppercase(), 500uL) }

        val settled = requireNotNull(coordinator.settle())

        // A boost the journal never recorded joins the candidates with the fee the wallet tells.
        assertEquals(boost, settled.txid)
        assertEquals(listOf(FIRST, boost), settled.candidateTxids)
        assertEquals(500uL, settled.candidateMiningFees[boost])
        assertEquals(1_000uL, settled.amountSats)
        assertNull(settled.paidAmountSats)
        assertEquals(listOf(listOf(FIRST)), fake.statusReads)
        // An accepted attempt is not read again.
        coordinator.settle()
        assertEquals(1, fake.statusReads.size)
    }

    @Test
    fun `an attempt of a released version without coins or a list is settled by its own transaction only`() = test {
        val f = Fixture(Kind.ORDINARY, State.N)
        val fake = FakeOnchainSendWallet()
        val coordinator = OnchainSendCoordinator(f.store, OnchainPreparedSenderAdapter(fake), fake, testDispatcher)
        val old = f.attempt.copy(
            originalInputs = null,
            candidateTxids = emptyList(),
            candidateFeeRates = emptyMap(),
            candidateMiningFees = emptyMap(),
        )
        f.saved = Json.encodeToString(old)

        // Another transaction cannot be its payment: nothing says which coins it spent.
        fake.status = { OnchainBroadcastStatus.Accepted(FOREIGN, 500uL) }
        assertEquals(old, coordinator.settle())
        assertEquals(listOf(listOf(FIRST)), fake.statusReads)

        fake.status = { OnchainBroadcastStatus.Accepted(FIRST, null) }
        val settled = requireNotNull(coordinator.settle())
        assertEquals(OnchainSendEvidence.Observed, settled.evidence)
        assertEquals(FIRST, settled.txid)
        assertEquals(STORED_RATE, settled.knownWinningFeeRate)
    }

    @Test
    fun `a retry the wallet refuses loses only its own transaction`() = test {
        val f = Fixture(Kind.ORDINARY, State.N)
        f.core.send = { _, _, _ ->
            corePrepared(SECOND, listOf(COIN)) { throw OnchainWalletException.Connection("refused") }
        }

        val result = f.coordinator.retryOriginal(f.attempt.attemptId, f.attempt.walletId, RETRY_RATE) {}

        // The broadcast failed and the wallet holds no trace of it: nothing was sent.
        assertTrue(result.exceptionOrNull() is OnchainSendNotDispatchedError)
        assertEquals(f.attempt, f.store.current())

        // With a trace the outcome is not known: the transaction stays a candidate.
        f.core.send = { _, _, _ ->
            corePrepared(SECOND, listOf(COIN)) {
                f.core.rows = listOf(coreRow(SECOND, OnchainBroadcastState.UNKNOWN))
                throw OnchainWalletException.Connection("lost")
            }
        }
        val unknown = f.coordinator.retryOriginal(f.attempt.attemptId, f.attempt.walletId, RETRY_RATE) {}
        assertTrue(unknown.exceptionOrNull() is OnchainSendPendingError)
        assertEquals(listOf(FIRST, SECOND), f.store.current()?.candidateTxids)
        assertTrue(f.store.current()?.isUnresolved == true)
    }

    @Test
    fun `a journal written by a released version is read, and the paid amount survives a backup`() = test {
        val released = """
            {"walletId":"${WalletScope.default}","attemptId":"attempt-1","requestId":null,"orderId":null,
            "address":"$ADDRESS","amountSats":1000,"isMaxAmount":false,"feeRateSatsPerVByte":3,
            "isTransfer":false,"channelId":null,"tags":[],"evidence":"Rejected","txid":"$FIRST",
            "refusalReason":"refused","originalInputs":[{"txid":"${COIN.txid}","vout":0}],
            "candidateTxids":["$FIRST"],"candidateFeeRates":{"$FIRST":3},"candidateMiningFees":{"$FIRST":141}}
        """.trimIndent()
        val f = Fixture(Kind.ORDINARY, State.R)
        f.saved = released
        val read = requireNotNull(f.store.current())
        assertEquals(f.attempt, read)
        assertNull(read.paidAmountSats)
        assertEquals(1_000uL, read.paidSats)

        val paidMore = read.copy(
            evidence = OnchainSendEvidence.Unknown,
            refusalReason = null,
            paidAmountSats = 1_500uL,
            backupFollowup = ActiveOnchainAttemptBackup.Followup("0", emptyList(), createdAtMillis = "0"),
        )
        val wire = ActiveOnchainAttemptBackup.from(paidMore, "regtest", "11".repeat(32))
        // The amount a released version compares a started proof with is unchanged.
        assertEquals("1000", wire.amountSats)
        assertEquals("1500", wire.paidAmountSats)
        val restored = Json.decodeFromString<ActiveOnchainAttemptBackup>(Json.encodeToString(wire))
            .restored("regtest", wire.wallet.binding, WalletScope.default, 0)
        assertEquals(1_000uL, restored.amountSats)
        assertEquals(1_500uL, restored.paidSats)
        // A backup without the key reads as before.
        val old = wire.copy(paidAmountSats = null).restored("regtest", wire.wallet.binding, WalletScope.default, 0)
        assertNull(old.paidAmountSats)
    }
}
