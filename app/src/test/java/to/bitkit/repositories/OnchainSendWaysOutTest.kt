package to.bitkit.repositories

import com.synonym.bitkitcore.OnchainBroadcastState
import com.synonym.bitkitcore.OnchainSendResult
import com.synonym.bitkitcore.OnchainWalletException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.data.keychain.Keychain
import to.bitkit.models.ActiveOnchainAttemptBackup
import to.bitkit.models.PaykitPaymentStateBackup
import to.bitkit.models.WalletScope
import to.bitkit.onchain.FakeCoreWallet
import to.bitkit.onchain.FakeOnchainSendWallet
import to.bitkit.onchain.OnchainBroadcastStatus
import to.bitkit.onchain.OnchainCoreSend
import to.bitkit.onchain.OnchainOpenWallet
import to.bitkit.onchain.OnchainOutpoint
import to.bitkit.onchain.OnchainPreparedReceipt
import to.bitkit.onchain.OnchainRetryAmountFixed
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
import kotlin.test.assertNotNull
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
        const val ATTEMPT_ID = "0a1b2c3d-0000-4000-8000-00000000a771"
        const val PAYER = "pubkyzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz"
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
            send.prepareRetry(open, attempt, satsPerVByte, deadline)

        override suspend fun prepareCancel(attempt: OnchainSendAttempt) =
            send.prepareCancel(open, attempt) { "bcrt1qown" }

        override suspend fun prepareCancelWithRemainingCoins(attempt: OnchainSendAttempt) =
            send.prepareCancel(open, attempt, onlyRemaining = true) { "bcrt1qown" }

        override suspend fun missingCoins(attempt: OnchainSendAttempt, syncsFirst: Boolean) =
            send.missingCoins(core, attempt)

        override suspend fun broadcastStatus(txids: List<String>) = send.broadcastStatus(core, txids)

        override suspend fun candidatesNeverReachedNetwork(attempt: OnchainSendAttempt) =
            send.candidatesNeverReachedNetwork(core, attempt)

        override suspend fun confirmedSpender(coins: List<OnchainOutpoint>, notIn: List<String>) =
            send.confirmedSpender(core, coins, notIn)

        override suspend fun isCoinGone(attempt: OnchainSendAttempt) = send.isCoinGone(core, attempt)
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
            core.sendAll = { address, kwu, _ ->
                val isRetry = address == ADDRESS
                if (!isRetry && !cancelWorthFee) throw OnchainWalletException.UneconomicalOutputs()
                if (isRetry) {
                    corePrepared(SECOND, listOf(COIN), 800uL, feeSats = 341uL)
                } else {
                    corePrepared(CANCEL, listOf(COIN), 500uL, feeSats = (kwu * 440uL + 999uL) / 1_000uL, weight = 440uL)
                }
            }
        }

        /** The journal as a new process reads it from its stored bytes. Throws when they cannot be read. */
        suspend fun reread(): OnchainSendAttempt? =
            OnchainSendAttemptStore(testDispatcher, keychain, service, Clock.System).current()

        /** A confirmed transaction that is none of the attempt's spends its coin and pays its address [paid]. */
        fun spentByForeign(paid: ULong) {
            core.spendable = emptyList()
            core.listed = core.listed + coreTx(FOREIGN, height = 95u, feeSats = 300uL)
            details[FOREIGN] = OnchainStoredTransaction(
                inputs = listOf(COIN),
                outputs = listOf(OnchainSpender.Output(ADDRESS.uppercase(), paid)),
            )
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
            attemptId = ATTEMPT_ID,
            requestId = PaykitPaymentRequestId("request", PAYER, "receiver").takeIf { isRequest },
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
            payerIdentity = PAYER.takeIf { isRequest },
            backupFollowup = ActiveOnchainAttemptBackup.Followup("0", emptyList(), createdAtMillis = "0"),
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
        assertEquals(f.attempt, f.reread())
        if (state != State.U) return false
        // A row without an outcome gets one at the wallet's next sync.
        f.core.rows = listOf(coreRow(FIRST, OnchainBroadcastState.ACCEPTED))
        val after = requireNotNull(f.coordinator.settle())
        assertEquals(FIRST, after.txid)
        assertEquals(after, f.reread())
        return after.hasPositiveEvidence
    }

    private suspend fun retries(kind: Kind, state: State): Boolean {
        val f = Fixture(kind, state)
        // As the screens ask: only the retry of a Spark exit may never pay less
        val mayPayLess = kind != Kind.EXIT_NEEDED && kind != Kind.EXIT_NOT_NEEDED
        val result = f.coordinator.retryOriginal(
            f.attempt.attemptId,
            f.attempt.walletId,
            RETRY_RATE,
            mayPayLess = mayPayLess,
        ) {
            f.authorizeRetry()
        }
        val current = requireNotNull(f.reread())
        assertEquals(current, f.store.current())
        if (result.getOrNull() == OnchainSendOutcome.Accepted(SECOND)) {
            assertTrue(current.hasPositiveEvidence)
            assertEquals(listOf(FIRST, SECOND), current.candidateTxids)
            assertEquals(f.attempt.amountSats, current.amountSats)
            assertEquals(if (kind == Kind.SEND_MAX) 800uL else f.attempt.amountSats, current.paidSats)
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
        assertEquals(f.attempt, f.reread())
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
        // No change output to bump from, and the stored amount no longer fits its coins at a higher rate. A smaller
        // amount does, once the payment is known to be off the network.
        Kind.SEND_MAX to listOf(settlesOnly, retry, retry, retry),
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
    fun `a payment of everything gets smaller only for a caller that may pay less, who approves both amounts`() = test {
        val f = Fixture(Kind.SEND_MAX, State.N)
        val refused = f.coordinator.retryOriginal(f.attempt.attemptId, f.attempt.walletId, RETRY_RATE) {}
        assertTrue(refused.exceptionOrNull() is OnchainRetryAmountFixed)
        assertEquals(f.attempt, f.reread())

        val approved = mutableListOf<Pair<ULong, ULong?>>()
        f.coordinator.retryOriginal(
            f.attempt.attemptId,
            f.attempt.walletId,
            RETRY_RATE,
            mayPayLess = true,
            approvePrepared = { approved += it.amountSats to it.insteadOfSats },
        ) {}.getOrThrow()
        assertEquals(listOf<Pair<ULong, ULong?>>(800uL to 1_000uL), approved)
    }

    @Test
    fun `a retry names the whole amount as new when nothing tells what the newest version pays`() = test {
        val f = Fixture(Kind.SEND_MAX, State.N)
        f.saved = Json.encodeToString(f.attempt.copy(candidateAmounts = emptyMap()))
        val approved = mutableListOf<OnchainPreparedReceipt>()
        f.coordinator.retryOriginal(
            f.attempt.attemptId,
            f.attempt.walletId,
            STORED_RATE,
            mayPayLess = true,
            approvePrepared = { approved += it },
        ) {}.getOrThrow()
        assertEquals(1_000uL, approved.single().amountSats)
        assertTrue(approved.single().isAmountUnchecked)
        assertNull(approved.single().insteadOfSats)
    }

    @Test
    fun `a confirmed spender that pays the address is the payment for every kind and state`() = test {
        for (kind in Kind.entries) {
            for (state in State.entries) {
                for (paid in listOf(400uL, 1_000uL, 1_500uL)) {
                    val f = Fixture(kind, state)
                    f.spentByForeign(paid)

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
                    assertTrue(settled.hasForeignWinner)
                    assertEquals(settled, f.reread())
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
                    assertEquals(f.attempt, f.reread())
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
                assertEquals(f.attempt, f.reread())

                var removedFor: OnchainSendAttempt? = null
                assertTrue(
                    f.store.closeSpentElsewhere(f.attempt) {
                        removedFor = it
                        // Read from what is stored: the store holds its lock while it asks.
                        assertEquals(f.attempt, Json.decodeFromString<OnchainSendAttempt>(requireNotNull(f.saved)))
                        true
                    },
                    "$kind in $state",
                )
                assertEquals(f.attempt, removedFor)
                assertNull(f.reread())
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
        assertEquals(OnchainSendEvidence.Unknown, f.reread()?.evidence)

        // A send that never entered its broadcast is not made unknown. One restored from a backup stays as it is;
        // one of this phone is released when it is read, as before this change: nothing of it was sent.
        val restored = pending.copy(initialDispatchAttempted = false, restoredFromBackup = true)
        f.saved = Json.encodeToString(restored)
        assertEquals(restored, f.coordinator.settle())
        assertEquals(restored, f.reread())
        f.saved = Json.encodeToString(pending.copy(initialDispatchAttempted = false))
        assertNull(f.coordinator.settle())
        assertNull(f.saved)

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
        assertTrue(settled.hasForeignWinner)
        assertEquals(settled, f.reread())
        assertEquals(listOf(listOf(FIRST)), fake.statusReads)
        // An accepted attempt is not read again.
        coordinator.settle()
        assertEquals(1, fake.statusReads.size)
    }

    @Test
    fun `an attempt whose cancel waits for a block ends only by a transaction in a block`() = test {
        val f = Fixture(Kind.ORDINARY, State.N)
        val fake = FakeOnchainSendWallet()
        val coordinator = OnchainSendCoordinator(f.store, OnchainPreparedSenderAdapter(fake), fake, testDispatcher)
        val waiting = requireNotNull(f.store.recordRelease(f.attempt, CANCEL, waitsForBlock = true))
        var excluded = emptyList<String>()
        fake.spender = { _, notIn ->
            excluded = notIn
            null
        }

        // Another server took the payment, and the cancel can still win
        fake.status = { OnchainBroadcastStatus.Accepted(FIRST, 141uL) }
        assertEquals(waiting, coordinator.settle())
        assertEquals(waiting, f.reread())
        // Its own cancel is looked for among the confirmed transactions, unlike one that ended with its broadcast
        coordinator.confirmedSpender(waiting)
        assertEquals(listOf(FIRST), excluded)
        coordinator.confirmedSpender(waiting.copy(releaseWaitsForBlock = false))
        assertEquals(listOf(FIRST, CANCEL), excluded)

        fake.status = { OnchainBroadcastStatus.Accepted(FIRST, 141uL, isConfirmed = true) }
        assertEquals(OnchainSendEvidence.Observed, coordinator.settle()?.evidence)
    }

    @Test
    fun `an attempt whose cancel was dropped or never went out settles as usual`() = test {
        for (release in listOf(OnchainBroadcastStatus.Dropped, OnchainBroadcastStatus.Unlisted)) {
            val f = Fixture(Kind.ORDINARY, State.N)
            val fake = FakeOnchainSendWallet()
            val coordinator = OnchainSendCoordinator(f.store, OnchainPreparedSenderAdapter(fake), fake, testDispatcher)
            val waiting = requireNotNull(f.store.recordRelease(f.attempt, CANCEL, waitsForBlock = true))
            fake.status = { if (CANCEL in it) error("unreadable") else OnchainBroadcastStatus.Accepted(FIRST, 141uL) }
            assertEquals(waiting, coordinator.settle())

            fake.status = { if (CANCEL in it) release else OnchainBroadcastStatus.Accepted(FIRST, 141uL) }
            assertEquals(OnchainSendEvidence.Observed, coordinator.settle()?.evidence, "$release")
        }
    }

    @Test
    fun `a cancel that waits for a block is kept for every kind of send, and never after a restore`() = test {
        for (kind in Kind.entries) {
            val f = Fixture(kind, State.N)
            assertNull(f.store.recordRelease(f.attempt, FIRST, waitsForBlock = true), "$kind")
            val waiting = assertNotNull(f.store.recordRelease(f.attempt, CANCEL, waitsForBlock = true), "$kind")
            assertTrue(waiting.releaseWaitsForBlock)
            assertEquals(CANCEL, waiting.releaseTxid)
            assertEquals(waiting, f.reread())
            // It is this phone's own knowledge
            val wire = Json.encodeToString(ActiveOnchainAttemptBackup.from(waiting, "regtest", "11".repeat(32)))
            assertFalse(CANCEL in wire || "release" in wire, "$kind")
        }
        val f = Fixture(Kind.ORDINARY, State.N)
        val restored = f.attempt.copy(restoredFromBackup = true)
        f.saved = Json.encodeToString(restored)
        assertNull(f.store.recordRelease(restored, CANCEL, waitsForBlock = true))
    }

    @Test
    fun `nothing is settled while the wallet catches up, whatever it answers`() = test {
        val f = Fixture(Kind.ORDINARY, State.N)
        val fake = FakeOnchainSendWallet()
        var isCatchingUp = true
        val coordinator =
            OnchainSendCoordinator(f.store, OnchainPreparedSenderAdapter(fake), fake, testDispatcher) { isCatchingUp }
        val before = f.reread()

        // The wallet has not looked at the payment's address, so even a payment on the network reads as unlisted
        listOf(
            OnchainBroadcastStatus.Unlisted,
            OnchainBroadcastStatus.Dropped,
            OnchainBroadcastStatus.Accepted(FIRST, 500uL),
        ).forEach { status ->
            fake.status = { status }
            assertEquals(before, coordinator.settle())
            assertEquals(before, f.reread())
        }
        assertEquals(0, fake.statusReads.size)

        isCatchingUp = false
        assertEquals(FIRST, requireNotNull(coordinator.settle()).txid)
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
        // It still holds no list, which is what the journal's reader asks of an attempt without coins.
        assertEquals(emptyList<String>(), settled.candidateTxids)
        assertEquals(settled, f.reread())
        assertFalse(settled.hasForeignWinner)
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
        assertEquals(f.attempt, f.reread())

        // With a trace the outcome is not known: the transaction stays a candidate.
        f.core.send = { _, _, _ ->
            corePrepared(SECOND, listOf(COIN)) {
                f.core.rows = listOf(coreRow(SECOND, OnchainBroadcastState.UNKNOWN))
                throw OnchainWalletException.Connection("lost")
            }
        }
        val unknown = f.coordinator.retryOriginal(f.attempt.attemptId, f.attempt.walletId, RETRY_RATE) {}
        assertTrue(unknown.exceptionOrNull() is OnchainSendPendingError)
        assertEquals(listOf(FIRST, SECOND), f.reread()?.candidateTxids)
        assertTrue(f.reread()?.isUnresolved == true)
    }

    @Test
    fun `coins that were spent already leave a retried attempt open`() = test {
        val f = Fixture(Kind.ORDINARY, State.N)
        f.core.send = { _, _, _ ->
            corePrepared(SECOND, listOf(COIN)) { throw OnchainWalletException.InputsAlreadySpent() }
        }

        val result = f.coordinator.retryOriginal(f.attempt.attemptId, f.attempt.walletId, RETRY_RATE) {}

        // Another transaction may have paid: only the retry's own one is known not to be sent
        assertTrue(result.exceptionOrNull() is OnchainSendNotDispatchedError)
        assertEquals(f.attempt, f.reread())
        assertTrue(f.reread()?.isUnresolved == true)
        assertEquals(OnchainSendEvidence.Unknown, f.coordinator.settle()?.evidence)
    }

    @Test
    fun `a payment the wallet holds once the retry is approved is not paid again`() = test {
        val f = Fixture(Kind.ORDINARY, State.U)
        var broadcasts = 0
        f.core.bump = { _, _ ->
            corePrepared(SECOND, listOf(COIN), feeSats = 235uL) {
                broadcasts++
                OnchainSendResult.Accepted(SECOND, 235uL)
            }
        }

        val result = f.coordinator.retryOriginal(
            f.attempt.attemptId,
            f.attempt.walletId,
            RETRY_RATE,
            // While the approval is open the first transaction is accepted.
            approvePrepared = { f.core.rows = listOf(coreRow(FIRST, OnchainBroadcastState.ACCEPTED)) },
        ) {}

        assertEquals(OnchainSendOutcome.Accepted(FIRST), result.getOrThrow())
        assertEquals(0, broadcasts)
        val stored = requireNotNull(f.reread())
        assertEquals(FIRST, stored.txid)
        assertEquals(listOf(FIRST), stored.candidateTxids)
        assertTrue(stored.hasPositiveEvidence)
    }

    @Test
    fun `a journal written by a released version is read`() = test {
        val released = """
            {"walletId":"${WalletScope.default}","attemptId":"$ATTEMPT_ID","requestId":null,"orderId":null,
            "address":"$ADDRESS","amountSats":1000,"isMaxAmount":false,"feeRateSatsPerVByte":3,
            "isTransfer":false,"channelId":null,"tags":[],"evidence":"Rejected","txid":"$FIRST",
            "refusalReason":"refused","originalInputs":[{"txid":"${COIN.txid}","vout":0}],
            "candidateTxids":["$FIRST"],"candidateFeeRates":{"$FIRST":3},"candidateMiningFees":{"$FIRST":141},
            "backupFollowup":{"feeSats":"0","tags":[],"createdAtMillis":"0"}}
        """.trimIndent()
        val f = Fixture(Kind.ORDINARY, State.R)
        f.saved = released
        val read = requireNotNull(f.store.current())
        assertEquals(f.attempt, read)
        assertNull(read.paidAmountSats)
        assertEquals(1_000uL, read.paidSats)
    }

    /** Every state the store can hold for an attempt of [kind] in [state], with what led to it. */
    private suspend fun storedStates(kind: Kind, state: State): List<Pair<String, Fixture>> = buildList {
        suspend fun state(name: String, lead: suspend (Fixture) -> Unit) {
            val f = Fixture(kind, state)
            lead(f)
            add(name to f)
        }
        state("as it is") {}
        if (state == State.U) {
            state("settled by its own transaction") {
                it.core.rows = listOf(coreRow(FIRST, OnchainBroadcastState.ACCEPTED))
                assertTrue(requireNotNull(it.coordinator.settle()).hasPositiveEvidence)
            }
        }
        state("retried") { f ->
            f.core.bump = { _, _ -> corePrepared(SECOND, listOf(COIN), feeSats = 235uL) }
            f.core.send = { _, _, _ -> corePrepared(SECOND, listOf(COIN), feeSats = 235uL) }
            f.coordinator.retryOriginal(f.attempt.attemptId, f.attempt.walletId, RETRY_RATE) {}.getOrThrow()
            assertEquals(listOf(FIRST, SECOND), f.store.current()?.candidateTxids)
        }
        state("settled by a fee bump the journal did not record") {
            it.core.rows = listOf(
                coreRow(FIRST, OnchainBroadcastState.DROPPED),
                coreRow(FOREIGN, OnchainBroadcastState.ACCEPTED, replaces = FIRST, feeSats = 300uL),
            )
            it.core.listed = it.core.listed + coreTx(FOREIGN, height = 95u, feeSats = 300uL)
            assertEquals(FOREIGN, it.coordinator.settle()?.txid)
        }
        for (paid in listOf(400uL, 1_000uL, 1_500uL)) {
            state("found paid $paid by another transaction") {
                it.spentByForeign(paid)
                assertEquals(FOREIGN, it.coordinator.settle()?.txid)
            }
        }
    }

    @Test
    fun `every state the store can hold goes into a backup every version reads, and settles again`() = test {
        // The keys a released version reads; it ignores the ones after them.
        val releasedKeys = setOf(
            "version", "wallet", "attemptId", "requestId", "orderId", "payerIdentity", "address", "amountSats",
            "isMaxAmount", "status", "txid", "rejectionReason", "originalInputs", "candidateTxids",
            "feeRateSatsPerVByte", "candidateFeeRates", "candidateMiningFees", "followup", "transfer", "sparkFunding",
        )
        val laterKeys = setOf("isAmountFixed", "candidateAmounts", "candidateInputs")
        val binding = "11".repeat(32)
        for (kind in Kind.entries) {
            for (state in State.entries) {
                for ((how, f) in storedStates(kind, state)) {
                    val name = "$kind in $state, $how"
                    val stored = requireNotNull(f.reread())

                    val wire = runCatching { ActiveOnchainAttemptBackup.from(stored, "regtest", binding) }
                        .getOrElse { throw AssertionError("$name: the snapshot threw", it) }

                    val json = Json.encodeToJsonElement(wire).jsonObject
                    assertTrue((releasedKeys + laterKeys).containsAll(json.keys), "$name: ${json.keys - releasedKeys}")
                    val restored = Json.decodeFromJsonElement<ActiveOnchainAttemptBackup>(json)
                        .restored("regtest", binding, WalletScope.default, 0)
                    // A released reader refuses a later transaction without a rate, and an amount its proof does
                    // not match: the record holds only transactions the journal built, and the asked amount.
                    assertEquals(1_000uL, restored.amountSats, name)
                    assertNull(restored.paidAmountSats, name)
                    assertTrue(restored.candidateTxids.drop(1).all { it in restored.candidateFeeRates }, name)
                    assertTrue(restored.candidateMiningFees.keys.all { it in restored.candidateTxids }, name)
                    if (stored.hasForeignWinner) {
                        assertFalse(FOREIGN in restored.candidateTxids, name)
                        assertEquals(OnchainSendEvidence.Unknown, restored.evidence, name)
                        assertEquals(restored.candidateTxids.last(), restored.txid, name)
                        assertNull(restored.refusalReason, name)
                        // The first transaction's fee, never the found one's.
                        assertEquals("141", wire.followup?.feeSats, name)
                        // The app that restores it settles it again from its wallet.
                        f.saved = Json.encodeToString(restored)
                        val again = requireNotNull(f.coordinator.settle())
                        assertEquals(FOREIGN, again.txid, name)
                        assertEquals(stored.paidSats, again.paidSats, name)
                        assertEquals(again, f.reread(), name)
                    } else {
                        assertEquals(stored.txid, restored.txid, name)
                        assertEquals(stored.candidateTxids, restored.candidateTxids, name)
                        assertEquals(stored.hasPositiveEvidence, restored.hasPositiveEvidence, name)
                    }
                }
            }
        }
    }

    @Test
    fun `a first transaction whose fee is not known goes into the backup with no fee`() = test {
        val f = Fixture(Kind.ORDINARY, State.N)
        f.saved = Json.encodeToString(f.attempt.copy(candidateMiningFees = emptyMap()))
        f.spentByForeign(1_000uL)
        val settled = requireNotNull(f.coordinator.settle())
        assertEquals(mapOf(FOREIGN to 300uL), settled.candidateMiningFees)

        val wire = ActiveOnchainAttemptBackup.from(settled, "regtest", "11".repeat(32))

        assertEquals("0", wire.followup?.feeSats)
        assertNull(wire.candidateMiningFees)
        assertEquals(listOf(FIRST), wire.candidateTxids)
    }

    @Test
    fun `a request whose proof already names the found transaction is proven without its attempt`() = test {
        val f = Fixture(Kind.REQUEST, State.N)
        f.spentByForeign(1_000uL)
        val settled = requireNotNull(f.coordinator.settle())
        fun proof(txid: String?) = mock<PaykitPaymentStateBackup.Proof>().also {
            whenever(it.requestId).thenReturn(requireNotNull(settled.requestId))
            whenever(it.identity).thenReturn(PAYER)
            whenever(it.paymentIdentifier).thenReturn(txid)
        }

        assertTrue(settled.isProvenByForeignWinner(listOf(proof(FOREIGN.uppercase()))))
        // A started proof still names the journal's own transaction: the attempt goes into the backup with it.
        assertFalse(settled.isProvenByForeignWinner(listOf(proof(FIRST))))
        assertFalse(settled.isProvenByForeignWinner(listOf(proof(null))))
        assertFalse(settled.isProvenByForeignWinner(emptyList()))
        assertFalse(f.attempt.isProvenByForeignWinner(listOf(proof(FIRST))))
    }

    @Test
    fun `a request found paid short is finished as an ordinary send and later sends are admitted`() = test {
        for (paid in listOf(400uL, 1_000uL, 1_500uL)) {
            val f = Fixture(Kind.REQUEST, State.N)
            f.spentByForeign(paid)
            val settled = requireNotNull(f.coordinator.settle())

            // Only a payment below the asked amount is finished without its proof.
            assertEquals(paid < 1_000uL, settled.isPaidShort, "$paid")
            assertEquals(paid < 1_000uL, settled.finishesAsOrdinarySend, "$paid")
            assertTrue(settled.blocksNextSend)
            assertFalse(settled.canBeAbandoned)

            f.store.markLocalFollowupComplete(settled.attemptId, settled.walletIndex)
            assertFalse(requireNotNull(f.reread()).blocksNextSend)
            val next = f.store.admit(
                walletId = WalletScope.default, requestId = null, orderId = null, address = "bcrt1qnext",
                amountSats = 700uL, isMaxAmount = false, feeRateSatsPerVByte = 2uL, isTransfer = false,
                channelId = null, tags = emptyList(), beforeSendAttempt = {},
            )
            assertEquals("bcrt1qnext", next.address)
        }
        // An ordinary send and a transfer were always finished without a proof.
        assertTrue(Fixture(Kind.ORDINARY, State.N).attempt.finishesAsOrdinarySend)
        assertFalse(Fixture(Kind.REQUEST, State.N).attempt.finishesAsOrdinarySend)
    }
}
