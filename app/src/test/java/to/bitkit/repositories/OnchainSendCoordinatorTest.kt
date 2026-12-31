package to.bitkit.repositories

import com.synonym.bitkitcore.OnchainWalletException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.Json
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.data.keychain.Keychain
import to.bitkit.onchain.FakeOnchainSendWallet
import to.bitkit.onchain.OnchainBroadcastStatus
import to.bitkit.onchain.OnchainHandedOn
import to.bitkit.onchain.OnchainOutpoint
import to.bitkit.onchain.OnchainPreparedReceipt
import to.bitkit.onchain.OnchainReplacement
import to.bitkit.onchain.OnchainSendOutcome
import to.bitkit.onchain.OnchainTxidFollower
import to.bitkit.onchain.PreparedOnchainSend
import to.bitkit.onchain.PreparedOnchainSendRefused
import to.bitkit.services.LightningService
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

@OptIn(kotlin.time.ExperimentalTime::class)
class OnchainSendCoordinatorTest : BaseUnitTest() {
    private val input = OnchainOutpoint("11".repeat(32), 0u)
    private val firstTxid = "ab".repeat(32)
    private val nextTxid = "cd".repeat(32)

    private inner class Fixture {
        var saved: String? = null
        var failWrite = false
        var walletIndex = 0
        val keychain = mock<Keychain>()
        val service = mock<LightningService>()
        val wallet = FakeOnchainSendWallet()
        val store: OnchainSendAttemptStore

        init {
            whenever(service.currentWalletIndex).thenAnswer { walletIndex }
            whenever(keychain.loadString(eq(Keychain.Key.ONCHAIN_SEND_ATTEMPT.name), any())).thenAnswer { saved }
            whenever { keychain.upsertString(eq(Keychain.Key.ONCHAIN_SEND_ATTEMPT.name), any(), any()) }
                .doSuspendableAnswer {
                    if (failWrite) error("storage unavailable")
                    saved = it.getArgument(1)
                }
            store = OnchainSendAttemptStore(testDispatcher, keychain, service, kotlin.time.Clock.System)
        }

        suspend fun admit(isMax: Boolean = false): OnchainSendAttempt = store.admit(
            walletId = "wallet-1",
            requestId = if (isMax) {
                null
            } else {
                PaykitPaymentRequestId(
                    "request",
                    "payer",
                    "receiver"
                )
            },
            orderId = "order-1", address = "bcrt1qrecipient", amountSats = 1_000uL,
            isMaxAmount = isMax, feeRateSatsPerVByte = 1uL, isTransfer = true,
            channelId = "channel-1", tags = listOf("tag"),
            transferContext = OnchainTransferContext(1_100uL, 2_000uL, 900uL, 1_000uL), beforeSendAttempt = {},
            payerIdentity = "original-payer",
        )

        fun receipt(txid: String = firstTxid, amount: ULong = 1_000uL) =
            OnchainPreparedReceipt(txid, listOf(input), "bcrt1qrecipient", amount, miningFeeSats = 50uL)

        suspend fun unresolved(): OnchainSendAttempt {
            val attempt = admit()
            store.retainPreparedReceipt(attempt.attemptId, 0, receipt(), false)
            return store.recordOutcome(attempt.attemptId, OnchainSendOutcome.Unknown(firstTxid), 0)
        }
    }

    @Test
    fun `retry fee approval uses the exact prepared object before retention and dispatch`() = test {
        val f = Fixture()
        val original = f.unresolved()
        var preparations = 0
        var broadcasts = 0
        val receipt = f.receipt(nextTxid)
        val sender = object : OnchainPreparedSender {
            override suspend fun prepareInitial(attempt: OnchainSendAttempt): PreparedOnchainSend = error("unused")
            override suspend fun prepareRecovery(
                attempt: OnchainSendAttempt,
                feeRateSatsPerVByte: ULong,
                paymentDeadlineAt: Instant?
            ): PreparedOnchainSend {
                preparations++
                return PreparedOnchainSend(receipt) {
                    it()
                    broadcasts++
                    OnchainSendOutcome.Unknown(nextTxid)
                }
            }
        }
        val coordinator = OnchainSendCoordinator(f.store, sender, f.wallet, testDispatcher)
        var approved = false
        coordinator.retryOriginal(
            original.attemptId,
            original.walletId,
            4uL,
            approvePrepared = { preview ->
                assertEquals(receipt.copy(feeRateSatsPerVByte = 4uL), preview)
                assertEquals(listOf(firstTxid), f.store.current()?.candidateTxids)
                assertEquals(0, broadcasts)
                approved = true
            }
        ) { assertTrue(approved) }.getOrThrow()
        assertEquals(1, preparations)
        assertEquals(1, broadcasts)
    }

    @Test
    fun `asking for the lowest rate builds a retry, frees it and changes nothing`() = test {
        val f = Fixture()
        val original = f.unresolved()
        val before = f.store.current()
        var freed = 0
        var broadcasts = 0
        val sender = object : OnchainPreparedSender {
            override suspend fun prepareInitial(attempt: OnchainSendAttempt): PreparedOnchainSend = error("unused")
            override suspend fun prepareRecovery(
                attempt: OnchainSendAttempt,
                feeRateSatsPerVByte: ULong,
                paymentDeadlineAt: Instant?,
            ): PreparedOnchainSend = when (feeRateSatsPerVByte) {
                2uL -> throw OnchainWalletException.ReplacementFeeTooLow(501uL)
                4uL -> throw OnchainWalletException.ReplacementFeeTooLow(1_001uL)
                6uL -> throw OnchainWalletException.InsufficientFunds()
                7uL -> throw OnchainWalletException.FeeRateTooLow(2_001uL)
                else -> PreparedOnchainSend(f.receipt(nextTxid), discard = { freed++ }) {
                    broadcasts++
                    OnchainSendOutcome.Unknown(nextTxid)
                }
            }
        }
        val coordinator = OnchainSendCoordinator(f.store, sender, f.wallet, testDispatcher)

        assertEquals(3uL, coordinator.namedRetryFeeRate(original, 2uL))
        assertEquals(5uL, coordinator.namedRetryFeeRate(original, 4uL))
        assertNull(coordinator.namedRetryFeeRate(original, 5uL))
        assertEquals(1, freed)
        assertNull(coordinator.namedRetryFeeRate(original, 6uL))
        // The lowest rate a node takes counts as well
        assertEquals(9uL, coordinator.namedRetryFeeRate(original, 7uL))
        assertNull(coordinator.namedRetryFeeRate(original.copy(attemptId = "another"), 2uL))

        coordinator.retryOriginal(
            original.attemptId,
            original.walletId,
            5uL,
            approvePrepared = {
                // The open approval holds the coins, so nothing is built beside it
                assertNull(coordinator.namedRetryFeeRate(original, 2uL))
                error("declined")
            },
        ) {}
        assertEquals(0, broadcasts)
        assertEquals(before, f.store.current())
    }

    @Test
    fun `accepted retry without durable acceptance stays pending after restart`() = test {
        val f = Fixture()
        val original = f.unresolved()
        val sender = object : OnchainPreparedSender {
            override suspend fun prepareInitial(attempt: OnchainSendAttempt): PreparedOnchainSend = error("unused")
            override suspend fun prepareRecovery(
                attempt: OnchainSendAttempt,
                feeRateSatsPerVByte: ULong,
                paymentDeadlineAt: Instant?,
            ) = PreparedOnchainSend(f.receipt(nextTxid)) {
                it()
                f.failWrite = true
                OnchainSendOutcome.Accepted(nextTxid)
            }
        }
        val result = OnchainSendCoordinator(f.store, sender, f.wallet, testDispatcher)
            .retryOriginal(original.attemptId, original.walletId, 2uL) {}
        assertTrue(result.exceptionOrNull() is OnchainSendPendingError)
        val restarted = OnchainSendAttemptStore(testDispatcher, f.keychain, f.service, kotlin.time.Clock.System)
        assertTrue(restarted.current()?.blocksNextSend == true)
        assertTrue(restarted.current()?.hasPositiveEvidence == false)
        assertEquals(listOf(firstTxid, nextTxid), restarted.current()?.candidateTxids)
    }

    @Test
    fun `retry retains deadline through authorization and rejects expired queued broadcast`() = test {
        for (expired in listOf(false, true)) {
            val f = Fixture()
            val original = f.unresolved()
            val deadline = Instant.fromEpochSeconds(1_800_000_000)
            var dispatchTime = deadline
            var broadcasts = 0
            val sender = object : OnchainPreparedSender {
                override suspend fun prepareInitial(attempt: OnchainSendAttempt): PreparedOnchainSend = error("unused")
                override suspend fun prepareRecovery(
                    attempt: OnchainSendAttempt,
                    feeRateSatsPerVByte: ULong,
                    paymentDeadlineAt: Instant?,
                ) = PreparedOnchainSend(f.receipt(nextTxid)) {
                    if (paymentDeadlineAt != null && dispatchTime > paymentDeadlineAt) {
                        throw PaykitPaymentRequestError.RequestExpired
                    }
                    it()
                    broadcasts++
                    OnchainSendOutcome.Unknown(nextTxid)
                }
            }
            val result = OnchainSendCoordinator(f.store, sender, f.wallet, testDispatcher).retryOriginal(
                original.attemptId,
                original.walletId,
                2uL,
                deadline,
            ) { dispatchTime = if (expired) deadline + 1.milliseconds else deadline }
            assertEquals(if (expired) 0 else 1, broadcasts, "Expired retry must not broadcast")
            assertEquals(expired, result.isFailure)
            val retained = requireNotNull(f.store.current())
            assertEquals(original.attemptId, retained.attemptId)
            assertEquals(original.amountSats, retained.amountSats)
            assertEquals(original.originalInputs, retained.originalInputs)
            assertTrue(retained.blocksNextSend)
            assertEquals(!expired, nextTxid in retained.candidateTxids)
            if (expired) {
                assertEquals(original.candidateTxids, retained.candidateTxids)
                assertEquals(original.candidateMiningFees, retained.candidateMiningFees)
                assertEquals(original.txid, retained.txid)
                assertEquals(original.evidence, retained.evidence)
            }
        }
    }

    @Test
    fun `receipt is durable before first broadcast and restart retains candidate`() = test {
        val f = Fixture()
        val attempt = f.admit()
        var sends = 0
        val sender = object : OnchainPreparedSender {
            override suspend fun prepareInitial(attempt: OnchainSendAttempt) = PreparedOnchainSend(f.receipt()) {
                it()
                assertTrue(requireNotNull(f.saved).contains(firstTxid))
                val durable = Json.decodeFromString<OnchainSendAttempt>(
                    requireNotNull(f.saved),
                )
                assertEquals(mapOf(firstTxid to 50uL), durable.candidateMiningFees)
                sends++
                OnchainSendOutcome.Unknown(firstTxid)
            }
            override suspend fun prepareRecovery(
                attempt: OnchainSendAttempt,
                feeRateSatsPerVByte: ULong,
                paymentDeadlineAt: Instant?,
            ): PreparedOnchainSend =
                error("not requested")
        }
        assertTrue(OnchainSendCoordinator(f.store, sender, f.wallet, testDispatcher).sendInitial(attempt).isSuccess)
        val reopened = OnchainSendAttemptStore(testDispatcher, f.keychain, f.service, kotlin.time.Clock.System)
        assertEquals(listOf(firstTxid), reopened.current()?.candidateTxids)
        assertEquals(listOf(input), reopened.current()?.originalInputs)
        assertEquals(mapOf(firstTxid to 50uL), reopened.current()?.candidateMiningFees)
        assertTrue(reopened.current()?.isUnresolved == true)
        assertEquals(1, sends)
    }

    @Test
    fun `receipt storage failure prevents broadcast`() = test {
        val f = Fixture()
        val attempt = f.admit()
        var sends = 0
        f.failWrite = true
        val sender = object : OnchainPreparedSender {
            override suspend fun prepareInitial(attempt: OnchainSendAttempt) = PreparedOnchainSend(f.receipt()) {
                it()
                sends++
                OnchainSendOutcome.Accepted(firstTxid)
            }
            override suspend fun prepareRecovery(
                attempt: OnchainSendAttempt,
                feeRateSatsPerVByte: ULong,
                paymentDeadlineAt: Instant?,
            ): PreparedOnchainSend =
                error("not requested")
        }
        assertTrue(OnchainSendCoordinator(f.store, sender, f.wallet, testDispatcher).sendInitial(attempt).isFailure)
        assertEquals(0, sends)
        assertTrue(f.store.current()?.blocksNextSend == true)
        assertTrue(f.store.current()?.candidateMiningFees.isNullOrEmpty())
    }

    @Test
    fun `initial Max actual amount becomes fixed recovery amount with original context`() = test {
        val f = Fixture()
        val attempt = f.admit(isMax = true)
        var authorizations = 0
        val sender = object : OnchainPreparedSender {
            override suspend fun prepareInitial(attempt: OnchainSendAttempt) = PreparedOnchainSend(
                f.receipt(amount = 1_050uL)
            ) {
                it()
                OnchainSendOutcome.Unknown(firstTxid)
            }
            override suspend fun prepareRecovery(
                attempt: OnchainSendAttempt,
                feeRateSatsPerVByte: ULong,
                paymentDeadlineAt: Instant?,
            ): PreparedOnchainSend {
                assertEquals(1_050uL, attempt.amountSats)
                assertEquals(listOf(input), attempt.originalInputs)
                assertEquals("order-1", attempt.orderId)
                assertEquals("wallet-1", attempt.walletId)
                assertEquals(null, attempt.requestId)
                assertEquals("channel-1", attempt.channelId)
                assertEquals(OnchainTransferContext(1_100uL, 2_000uL, 900uL, 1_000uL), attempt.transferContext)
                return PreparedOnchainSend(f.receipt(nextTxid, 1_050uL)) {
                    it()
                    OnchainSendOutcome.Unknown(nextTxid)
                }
            }
        }
        val coordinator = OnchainSendCoordinator(f.store, sender, f.wallet, testDispatcher)
        coordinator.sendInitial(attempt).getOrThrow()
        coordinator.retryOriginal(attempt.attemptId, attempt.walletId, 2uL) { authorizations++ }.getOrThrow()
        assertEquals(listOf(firstTxid, nextTxid), f.store.current()?.candidateTxids)
        assertEquals(1, authorizations)
    }

    @Test
    fun `recovery rejects changed inputs amount or wallet before broadcasting`() = test {
        for (mode in listOf("input", "amount", "wallet")) {
            val f = Fixture()
            val attempt = f.unresolved()
            var sends = 0
            val sender = object : OnchainPreparedSender {
                override suspend fun prepareInitial(attempt: OnchainSendAttempt): PreparedOnchainSend = error(
                    "not requested",
                )
                override suspend fun prepareRecovery(
                    attempt: OnchainSendAttempt,
                    feeRateSatsPerVByte: ULong,
                    paymentDeadlineAt: Instant?,
                ): PreparedOnchainSend {
                    if (mode == "wallet") f.walletIndex = 1
                    val receipt = when (mode) {
                        "input" -> f.receipt(nextTxid).copy(inputs = listOf(OnchainOutpoint("22".repeat(32), 1u)))
                        "amount" -> f.receipt(nextTxid, 999uL)
                        else -> f.receipt(nextTxid)
                    }
                    return PreparedOnchainSend(receipt) {
                        it()
                        sends++
                        OnchainSendOutcome.Accepted(nextTxid)
                    }
                }
            }
            val result = OnchainSendCoordinator(
                f.store,
                sender,
                f.wallet,
                testDispatcher
            ).retryOriginal(attempt.attemptId, attempt.walletId, 2uL) {}
            assertTrue(result.isFailure)
            assertEquals(0, sends)
        }
    }

    @Test
    fun `older candidate found accepted during successor broadcast wins over Unknown`() = test {
        val f = Fixture()
        val attempt = f.unresolved()
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val sender = object : OnchainPreparedSender {
            override suspend fun prepareInitial(attempt: OnchainSendAttempt): PreparedOnchainSend = error(
                "not requested",
            )
            override suspend fun prepareRecovery(
                attempt: OnchainSendAttempt,
                feeRateSatsPerVByte: ULong,
                paymentDeadlineAt: Instant?
            ) =
                PreparedOnchainSend(f.receipt(nextTxid)) {
                    it()
                    entered.complete(Unit)
                    finish.await()
                    OnchainSendOutcome.Unknown(nextTxid)
                }
        }
        val coordinator = OnchainSendCoordinator(f.store, sender, f.wallet, testDispatcher)
        val retry = async { coordinator.retryOriginal(attempt.attemptId, attempt.walletId, 2uL) {} }
        entered.await()
        // The wallet learns of the older payment while the retry broadcasts. Nothing is written meanwhile.
        f.wallet.status = { OnchainBroadcastStatus.Accepted(firstTxid, 50uL) }
        // Read from what is stored: the retry holds the store's lock over the broadcast.
        val duringBroadcast = requireNotNull(f.saved)
        assertNull(coordinator.settle())
        assertEquals(duringBroadcast, f.saved)
        assertTrue(!Json.decodeFromString<OnchainSendAttempt>(duringBroadcast).hasPositiveEvidence)
        finish.complete(Unit)
        // It is read once the retry ended with an outcome that is not known.
        assertEquals(OnchainSendOutcome.Accepted(firstTxid), retry.await().getOrThrow())
        assertEquals(firstTxid, f.store.current()?.txid)
        assertEquals(OnchainSendEvidence.Observed, f.store.current()?.evidence)
        assertFailsWith<OnchainSendBlockedError> { f.admit() }
    }

    @Test
    fun `payment the wallet already holds is settled before a retry builds anything`() = test {
        val f = Fixture()
        val attempt = f.unresolved()
        var sends = 0
        val sender = object : OnchainPreparedSender {
            override suspend fun prepareInitial(attempt: OnchainSendAttempt): PreparedOnchainSend = error(
                "not requested",
            )
            override suspend fun prepareRecovery(
                attempt: OnchainSendAttempt,
                feeRateSatsPerVByte: ULong,
                paymentDeadlineAt: Instant?,
            ): PreparedOnchainSend {
                sends++
                return PreparedOnchainSend(f.receipt(nextTxid)) {
                    it()
                    sends++
                    OnchainSendOutcome.Accepted(nextTxid)
                }
            }
        }
        f.wallet.status = { OnchainBroadcastStatus.Accepted(firstTxid, 50uL) }
        assertTrue(
            OnchainSendCoordinator(
                f.store,
                sender,
                f.wallet,
                testDispatcher
            ).retryOriginal(attempt.attemptId, attempt.walletId, 2uL) {}.getOrThrow() ==
                OnchainSendOutcome.Accepted(firstTxid)
        )
        assertEquals(0, sends)
        assertEquals(firstTxid, f.store.current()?.txid)
    }

    @Test
    fun `preexisting readable guard without receipt cannot retry`() = test {
        val f = Fixture()
        val attempt = f.admit()
        f.store.recordOutcome(attempt.attemptId, OnchainSendOutcome.Unknown(firstTxid), 0)
        val sender = mock<OnchainPreparedSender>()
        assertTrue(
            OnchainSendCoordinator(
                f.store,
                sender,
                f.wallet,
                testDispatcher
            ).retryOriginal(attempt.attemptId, attempt.walletId, 2uL) {}.isFailure
        )
        assertEquals(OnchainSendEvidence.Unknown, f.store.current()?.evidence)
    }

    @Test
    fun `adapter uses native Max only initially and exact fixed inputs for every recovery`() = test {
        val f = Fixture()
        val initial = f.admit(isMax = true)
        val calls = mutableListOf<String>()
        f.wallet.sendAll = { address, rate ->
            calls += "all $address $rate"
            PreparedOnchainSend(f.receipt(amount = 1_050uL)) {
                it()
                OnchainSendOutcome.Unknown(firstTxid)
            }
        }
        f.wallet.retry = { attempt, rate, _ ->
            calls += "retry ${attempt.amountSats} ${attempt.originalInputs} $rate"
            PreparedOnchainSend(f.receipt(nextTxid, 1_050uL)) {
                it()
                OnchainSendOutcome.Unknown(nextTxid)
            }
        }
        val coordinator =
            OnchainSendCoordinator(f.store, OnchainPreparedSenderAdapter(f.wallet), f.wallet, testDispatcher)
        coordinator.sendInitial(initial).getOrThrow()
        coordinator.retryOriginal(initial.attemptId, initial.walletId, 2uL) {}.getOrThrow()
        assertEquals(listOf("all ${initial.address} 1", "retry 1050 ${listOf(input)} 2"), calls)
    }

    @Test
    fun `original authorization failure drops only unsent retry candidate`() = test {
        val f = Fixture()
        val unknown = f.unresolved()
        val attempt = f.store.recordOutcome(
            unknown.attemptId,
            OnchainSendOutcome.Rejected(firstTxid, "mempool min fee not met"),
            0,
        )
        var prepares = 0
        var broadcasts = 0
        val sender = object : OnchainPreparedSender {
            override suspend fun prepareInitial(attempt: OnchainSendAttempt): PreparedOnchainSend = error(
                "not requested",
            )
            override suspend fun prepareRecovery(
                attempt: OnchainSendAttempt,
                feeRateSatsPerVByte: ULong,
                paymentDeadlineAt: Instant?,
            ): PreparedOnchainSend {
                prepares++
                return PreparedOnchainSend(f.receipt(nextTxid)) {
                    it()
                    broadcasts++
                    OnchainSendOutcome.Accepted(nextTxid)
                }
            }
        }
        val result = OnchainSendCoordinator(
            f.store,
            sender,
            f.wallet,
            testDispatcher
        ).retryOriginal(attempt.attemptId, attempt.walletId, 2uL) { retained ->
            assertEquals(f.store.current(), retained)
            error("original order unavailable")
        }
        assertTrue(result.isFailure)
        assertEquals(1, prepares)
        assertEquals(0, broadcasts)
        assertEquals(listOf(firstTxid), f.store.current()?.candidateTxids)
        assertEquals(firstTxid, f.store.current()?.txid)
        assertEquals(OnchainSendEvidence.Rejected, f.store.current()?.evidence)
        assertEquals("mempool min fee not met", f.store.current()?.refusalReason)
    }

    @Test
    fun `payer switch during suspended preparation denies dispatch and retains candidate guard`() = test {
        val f = Fixture()
        val original = f.unresolved()
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var currentPayer = original.payerIdentity
        var broadcasts = 0
        var authorizations = 0
        var authorizedRecord: OnchainSendAttempt? = null
        val sender = object : OnchainPreparedSender {
            override suspend fun prepareInitial(attempt: OnchainSendAttempt): PreparedOnchainSend = error("unused")
            override suspend fun prepareRecovery(
                attempt: OnchainSendAttempt,
                feeRateSatsPerVByte: ULong,
                paymentDeadlineAt: Instant?,
            ): PreparedOnchainSend {
                entered.complete(Unit)
                finish.await()
                return PreparedOnchainSend(f.receipt(nextTxid)) {
                    it()
                    broadcasts++
                    OnchainSendOutcome.Accepted(nextTxid)
                }
            }
        }
        val coordinator = OnchainSendCoordinator(f.store, sender, f.wallet, testDispatcher)
        val result = async {
            coordinator.retryOriginal(original.attemptId, original.walletId, 2uL) { retained ->
                authorizations++
                authorizedRecord = retained
                check(currentPayer == original.payerIdentity) { "original payer changed" }
            }
        }
        entered.await()
        currentPayer = "different-payer"
        finish.complete(Unit)
        assertTrue(result.await().isFailure)
        assertEquals(0, broadcasts)
        assertEquals(1, authorizations)
        val retained = f.store.current()
        assertEquals(retained?.attemptId, authorizedRecord?.attemptId)
        assertEquals(listOf(firstTxid, nextTxid), authorizedRecord?.candidateTxids)
        assertEquals(listOf(firstTxid), retained?.candidateTxids)
        assertEquals(original.payerIdentity, retained?.payerIdentity)
        assertEquals(original.requestId, retained?.requestId)
        assertEquals(original.orderId, retained?.orderId)
        assertEquals(original.originalInputs, retained?.originalInputs)
        assertEquals(original.evidence, retained?.evidence)
        val restarted = OnchainSendAttemptStore(testDispatcher, f.keychain, f.service, kotlin.time.Clock.System)
        assertEquals(retained, restarted.current())
        assertFailsWith<OnchainSendBlockedError> { f.admit() }
    }

    @Test
    fun `concurrent explicit retries never prepare or broadcast in parallel`() = test {
        val f = Fixture()
        val attempt = f.unresolved()
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var prepares = 0
        var broadcasts = 0
        var active = 0
        val sender = object : OnchainPreparedSender {
            override suspend fun prepareInitial(attempt: OnchainSendAttempt): PreparedOnchainSend = error(
                "not requested",
            )
            override suspend fun prepareRecovery(
                attempt: OnchainSendAttempt,
                feeRateSatsPerVByte: ULong,
                paymentDeadlineAt: Instant?,
            ): PreparedOnchainSend {
                assertEquals(0, active)
                prepares++
                val txid = if (prepares == 1) nextTxid else "ef".repeat(32)
                return PreparedOnchainSend(f.receipt(txid)) {
                    it()
                    active++
                    assertEquals(1, active)
                    broadcasts++
                    if (broadcasts == 1) {
                        entered.complete(Unit)
                        finish.await()
                    }
                    active--
                    OnchainSendOutcome.Unknown(txid)
                }
            }
        }
        val coordinator = OnchainSendCoordinator(f.store, sender, f.wallet, testDispatcher)
        val first = async { coordinator.retryOriginal(attempt.attemptId, attempt.walletId, 2uL) {} }
        entered.await()
        val second = async { coordinator.retryOriginal(attempt.attemptId, attempt.walletId, 3uL) {} }
        assertEquals(1, prepares)
        finish.complete(Unit)
        first.await().getOrThrow()
        second.await().getOrThrow()
        assertEquals(2, broadcasts)
        assertEquals(listOf(firstTxid, nextTxid, "ef".repeat(32)), f.store.current()?.candidateTxids)
    }

    @Test
    fun `known older positive survives persistence failure and late successor outcome`() = test {
        val f = Fixture()
        val attempt = f.unresolved()
        f.store.retainPreparedReceipt(attempt.attemptId, 0, f.receipt(nextTxid), true)
        f.failWrite = true
        assertFailsWith<IllegalStateException> { f.store.observeForTest(firstTxid) }
        val retained = f.store.recordOutcome(attempt.attemptId, OnchainSendOutcome.Unknown(nextTxid), 0)
        assertEquals(firstTxid, retained.txid)
        assertEquals(OnchainSendEvidence.Observed, retained.evidence)
        f.failWrite = false
        f.store.markLocalFollowupComplete(attempt.attemptId, 0)
        val reopened = OnchainSendAttemptStore(testDispatcher, f.keychain, f.service, kotlin.time.Clock.System)
        assertEquals(firstTxid, reopened.current()?.txid)
        assertTrue(reopened.current()?.localFollowupComplete == true)
    }

    @Test
    fun `old positive write failure before a retry returns original winner without sending`() = test {
        val f = Fixture()
        val original = f.unresolved()
        var sends = 0
        val sender = object : OnchainPreparedSender {
            override suspend fun prepareInitial(attempt: OnchainSendAttempt): PreparedOnchainSend = error("unused")
            override suspend fun prepareRecovery(
                attempt: OnchainSendAttempt,
                feeRateSatsPerVByte: ULong,
                paymentDeadlineAt: Instant?
            ): PreparedOnchainSend {
                sends++
                return PreparedOnchainSend(f.receipt(nextTxid)) {
                    it()
                    sends++
                    error("must not broadcast after positive observation")
                }
            }
        }
        f.wallet.status = { OnchainBroadcastStatus.Accepted(firstTxid, 50uL) }
        f.failWrite = true
        val result = OnchainSendCoordinator(f.store, sender, f.wallet, testDispatcher)
            .retryOriginal(original.attemptId, original.walletId, 2uL) {}
        assertEquals(OnchainSendOutcome.Accepted(firstTxid), result.getOrThrow())
        assertEquals(0, sends)
        assertEquals(OnchainSendEvidence.Observed, f.store.current()?.evidence)
        f.failWrite = false
        f.store.markLocalFollowupComplete(original.attemptId, 0)
        val restarted = OnchainSendAttemptStore(testDispatcher, f.keychain, f.service, kotlin.time.Clock.System)
        assertEquals(firstTxid, restarted.current()?.txid)
        assertTrue(restarted.current()?.localFollowupComplete == true)
    }

    @Test
    fun `post dispatch fallback never returns another attempt or wallet winner`() = test {
        for (failBroadcast in listOf(true, false)) {
            for (changeWallet in listOf(true, false)) {
                val f = Fixture()
                val original = f.unresolved()
                var current = original
                val other = original.copy(
                    attemptId = if (changeWallet) original.attemptId else "different-attempt",
                    walletId = if (changeWallet) "different-wallet" else original.walletId,
                    txid = "ef".repeat(32),
                    evidence = OnchainSendEvidence.Accepted,
                    localFollowupComplete = true,
                )
                val store = mock<OnchainSendAttemptStore>()
                whenever { store.current() }.doSuspendableAnswer { current }
                whenever { store.retainPreparedReceipt(any(), any(), any(), any()) }.thenReturn(original)
                whenever { store.broadcastPreparedCandidate(any(), any(), any(), any()) }.doSuspendableAnswer {
                    current = other
                    if (failBroadcast) error("native dispatch result unavailable")
                    OnchainSendOutcome.Unknown(nextTxid)
                }
                whenever { store.recordOutcome(any(), any(), any()) }.doSuspendableAnswer {
                    error("original operation is no longer current")
                }
                val sender = object : OnchainPreparedSender {
                    override suspend fun prepareInitial(attempt: OnchainSendAttempt): PreparedOnchainSend = error(
                        "unused"
                    )
                    override suspend fun prepareRecovery(
                        attempt: OnchainSendAttempt,
                        feeRateSatsPerVByte: ULong,
                        paymentDeadlineAt: Instant?
                    ) =
                        PreparedOnchainSend(f.receipt(nextTxid)) {
                            it()
                            OnchainSendOutcome.Unknown(nextTxid)
                        }
                }
                val result = OnchainSendCoordinator(store, sender, FakeOnchainSendWallet(), testDispatcher)
                    .retryOriginal(original.attemptId, original.walletId, 2uL) {}
                assertTrue(result.isFailure, "A later winner must not satisfy the original retry")
                assertEquals(other, current)
            }
        }
    }

    @Test
    fun `candidate fees retain authorized successor rate and select the actual older winner`() = test {
        val f = Fixture()
        val original = f.unresolved()
        val sender = object : OnchainPreparedSender {
            override suspend fun prepareInitial(attempt: OnchainSendAttempt): PreparedOnchainSend = error("unused")
            override suspend fun prepareRecovery(
                attempt: OnchainSendAttempt,
                feeRateSatsPerVByte: ULong,
                paymentDeadlineAt: Instant?
            ) =
                PreparedOnchainSend(f.receipt(nextTxid).copy(miningFeeSats = 150uL)) {
                    it()
                    val saved = kotlinx.serialization.json.Json.decodeFromString<OnchainSendAttempt>(
                        requireNotNull(f.saved)
                    )
                    assertEquals(3uL, saved.candidateFeeRates[nextTxid])
                    assertEquals(mapOf(firstTxid to 50uL, nextTxid to 150uL), saved.candidateMiningFees)
                    OnchainSendOutcome.Unknown(nextTxid)
                }
        }
        val coordinator = OnchainSendCoordinator(f.store, sender, f.wallet, testDispatcher)
        coordinator.retryOriginal(original.attemptId, original.walletId, 3uL) {}.getOrThrow()
        val reopened = OnchainSendAttemptStore(testDispatcher, f.keychain, f.service, kotlin.time.Clock.System)
        assertEquals(3uL, reopened.current()?.knownWinningFeeRate)
        reopened.observeForTest(firstTxid)
        assertEquals(1uL, reopened.current()?.knownWinningFeeRate)
        assertEquals(mapOf(firstTxid to 1uL, nextTxid to 3uL), reopened.current()?.candidateFeeRates)
    }

    @Test
    fun `initial retention rejects zero and rates beyond the confirmed UInt32 range`() = test {
        val f = Fixture()
        val original = f.admit()
        for (feeRate in listOf(0uL, UInt.MAX_VALUE.toULong() + 1uL, ULong.MAX_VALUE)) {
            assertFailsWith<IllegalArgumentException> {
                f.store.retainPreparedReceipt(
                    original.attemptId,
                    0,
                    f.receipt().copy(feeRateSatsPerVByte = feeRate),
                    false,
                )
            }
            assertTrue(f.store.current()?.candidateTxids?.isEmpty() == true)
        }
    }

    @Test
    fun `overflowing authorized recovery fee never reaches native preparation`() = test {
        assertEquals(999uL, OnchainRecoveryFeeRate.maximum)
        assertEquals(null, OnchainRecoveryFeeRate.parse("4294967296"))
        assertEquals(
            OnchainRecoveryFeeRate.maximum,
            OnchainRecoveryFeeRate.parse(OnchainRecoveryFeeRate.maximum.toString()),
        )
        assertEquals(null, OnchainRecoveryFeeRate.parse((OnchainRecoveryFeeRate.maximum + 1uL).toString()))
        assertEquals(null, OnchainRecoveryFeeRate.parse("0"))
        val f = Fixture()
        val original = f.unresolved()
        var preparations = 0
        val sender = object : OnchainPreparedSender {
            override suspend fun prepareInitial(attempt: OnchainSendAttempt): PreparedOnchainSend = error("unused")
            override suspend fun prepareRecovery(
                attempt: OnchainSendAttempt,
                feeRateSatsPerVByte: ULong,
                paymentDeadlineAt: Instant?,
            ): PreparedOnchainSend {
                preparations++
                return PreparedOnchainSend(f.receipt(nextTxid)) {
                    it()
                    OnchainSendOutcome.Unknown(nextTxid)
                }
            }
        }
        for (invalidRate in listOf(0uL, 1_000uL, 4_294_967_296uL, ULong.MAX_VALUE)) {
            val result = OnchainSendCoordinator(f.store, sender, f.wallet, testDispatcher)
                .retryOriginal(original.attemptId, original.walletId, invalidRate) {}
            assertTrue(result.isFailure)
        }
        assertEquals(0, preparations)
        assertFailsWith<IllegalArgumentException> {
            f.store.retainPreparedReceipt(
                original.attemptId,
                0,
                f.receipt(nextTxid).copy(feeRateSatsPerVByte = 1_000uL),
                true,
            )
        }
        assertEquals(listOf(firstTxid), f.store.current()?.candidateTxids)
    }

    @Test
    fun `prepared broadcast success or error is cached once`() = test {
        for (fails in listOf(false, true)) {
            var sends = 0
            val prepared = PreparedOnchainSend(Fixture().receipt()) {
                it()
                sends++
                if (fails) error("native failed")
                OnchainSendOutcome.Unknown(firstTxid)
            }
            repeat(2) { runCatching { prepared.broadcast() } }
            assertEquals(1, sends)
        }
    }

    // region a dropped payment that is sent again unchanged

    private fun sendAgain(f: Fixture, outcome: suspend () -> OnchainSendOutcome) {
        f.wallet.retry = { attempt, _, _ ->
            PreparedOnchainSend(f.receipt(requireNotNull(attempt.txid))) {
                it()
                outcome()
            }
        }
    }

    private fun Fixture.coordinator() =
        OnchainSendCoordinator(store, OnchainPreparedSenderAdapter(wallet), wallet, testDispatcher)

    @Test
    fun `an accepted second copy closes the attempt with its one version and the next send is admitted`() = test {
        for (isMax in listOf(false, true)) {
            val f = Fixture()
            val attempt = f.admit(isMax)
            f.store.retainPreparedReceipt(attempt.attemptId, 0, f.receipt(), false)
            val open = f.store.recordOutcome(attempt.attemptId, OnchainSendOutcome.Unknown(firstTxid), 0)
            sendAgain(f) { OnchainSendOutcome.Accepted(firstTxid) }

            val outcome = f.coordinator().retryOriginal(open.attemptId, open.walletId, 1uL) {}.getOrThrow()

            assertEquals(OnchainSendOutcome.Accepted(firstTxid), outcome)
            val closed = requireNotNull(f.store.current())
            assertEquals(listOf(firstTxid), closed.candidateTxids)
            assertEquals(1_000uL, closed.amountSats)
            assertEquals(OnchainSendEvidence.Accepted, closed.evidence)
            f.store.markLocalFollowupComplete(closed.attemptId, 0)
            assertEquals(false, f.store.current()?.blocksNextSend)
        }
    }

    @Test
    fun `a refused second copy keeps the attempt and its versions and tells the reason`() = test {
        val f = Fixture()
        val open = f.unresolved()
        val refused = OnchainSendOutcome.Unknown(firstTxid, refusal = "FEE_TOO_LOW")
        sendAgain(f) { refused }

        assertEquals(refused, f.coordinator().retryOriginal(open.attemptId, open.walletId, 1uL) {}.getOrThrow())

        val kept = requireNotNull(f.store.current())
        assertEquals(OnchainSendEvidence.Unknown, kept.evidence)
        assertEquals(open.candidateTxids, kept.candidateTxids)
        assertTrue(kept.blocksNextSend)
    }

    @Test
    fun `a second copy that was not handed over leaves the attempt as it was`() = test {
        val f = Fixture()
        val open = f.unresolved()
        sendAgain(f) { throw PreparedOnchainSendRefused(OnchainWalletException.Connection("offline")) }

        val result = f.coordinator().retryOriginal(open.attemptId, open.walletId, 1uL) {}

        assertTrue(result.exceptionOrNull() is OnchainSendNotDispatchedError)
        val kept = requireNotNull(f.store.current())
        assertEquals(open.evidence, kept.evidence)
        assertEquals(open.txid, kept.txid)
        assertEquals(open.candidateTxids, kept.candidateTxids)
        assertEquals(open.candidateMiningFees, kept.candidateMiningFees)
        assertTrue(kept.blocksNextSend)
    }

    @Test
    fun `a second copy is not sent without its approval or its checks`() = test {
        val f = Fixture()
        val open = f.unresolved()
        var sent = 0
        sendAgain(f) { OnchainSendOutcome.Accepted(firstTxid).also { sent++ } }

        f.coordinator().retryOriginal(
            open.attemptId,
            open.walletId,
            1uL,
            approvePrepared = { error("declined") },
        ) {}
        f.coordinator().retryOriginal(open.attemptId, open.walletId, 1uL) { error("request ended") }

        assertEquals(0, sent)
        assertEquals(open.candidateTxids, f.store.current()?.candidateTxids)
        assertEquals(open.evidence, f.store.current()?.evidence)
    }

    // endregion

    private inner class Follower(private val isSaved: Boolean = true) : OnchainTxidFollower {
        val steps = mutableListOf<String>()
        var replacement: OnchainReplacement? = null

        override suspend fun handOn(replacement: OnchainReplacement): OnchainHandedOn {
            this.replacement = replacement
            steps += "save"
            if (!isSaved) error("not saved")
            return object : OnchainHandedOn {
                override suspend fun onNotSent() {
                    steps += "not sent"
                }

                override suspend fun onRefused() {
                    steps += "refused"
                }
            }
        }
    }

    private fun Fixture.coordinatorOf(
        txid: String,
        broadcast: suspend () -> OnchainSendOutcome,
    ): OnchainSendCoordinator {
        val sender = object : OnchainPreparedSender {
            override suspend fun prepareInitial(attempt: OnchainSendAttempt): PreparedOnchainSend = error("unused")
            override suspend fun prepareRecovery(
                attempt: OnchainSendAttempt,
                feeRateSatsPerVByte: ULong,
                paymentDeadlineAt: Instant?,
            ) = PreparedOnchainSend(receipt(txid)) {
                it()
                broadcast()
            }
        }
        return OnchainSendCoordinator(store, sender, wallet, testDispatcher)
    }

    @Test
    fun `a replacement is handed on after its checks and before its broadcast`() = test {
        val f = Fixture()
        val open = f.unresolved()
        val follower = Follower()
        val coordinator = f.coordinatorOf(nextTxid) {
            follower.steps += "broadcast"
            OnchainSendOutcome.Unknown(nextTxid)
        }

        coordinator.retryOriginal(open.attemptId, open.walletId, 2uL, follower = follower) {
            follower.steps += "checks"
        }.getOrThrow()

        assertEquals(listOf("checks", "save", "broadcast"), follower.steps)
        val replacement = requireNotNull(follower.replacement)
        assertEquals(nextTxid, replacement.txid)
        assertEquals(listOf(firstTxid), replacement.earlierTxids)
        assertEquals("bcrt1qrecipient", replacement.address)
    }

    @Test
    fun `a replacement that could not be handed on is not sent and leaves the attempt as it was`() = test {
        val f = Fixture()
        val open = f.unresolved()
        val follower = Follower(isSaved = false)
        val coordinator = f.coordinatorOf(nextTxid) { error("must not be sent") }

        assertTrue(coordinator.retryOriginal(open.attemptId, open.walletId, 2uL, follower = follower) {}.isFailure)

        assertEquals(listOf("save"), follower.steps)
        assertEquals(open.candidateTxids, f.store.current()?.candidateTxids)
        assertEquals(open.txid, f.store.current()?.txid)
    }

    @Test
    fun `only a replacement that was not handed over is taken back`() = test {
        val refusal = OnchainWalletException.Connection("offline")
        val ends = listOf<Pair<suspend () -> OnchainSendOutcome, List<String>>>(
            suspend { throw PreparedOnchainSendRefused(refusal) } to listOf("save", "not sent"),
            suspend { OnchainSendOutcome.Rejected(nextTxid, "fee") } to listOf("save", "refused"),
            suspend { OnchainSendOutcome.Unknown(nextTxid) } to listOf("save"),
            suspend { error("connection lost") } to listOf("save"),
        )
        for ((broadcast, steps) in ends) {
            val f = Fixture()
            val open = f.unresolved()
            val follower = Follower()

            f.coordinatorOf(nextTxid, broadcast)
                .retryOriginal(open.attemptId, open.walletId, 2uL, follower = follower) {}

            assertEquals(steps, follower.steps)
            val isKept = nextTxid in requireNotNull(f.store.current()).candidateTxids
            assertEquals("not sent" !in steps, isKept)
        }
    }

    @Test
    fun `the same transaction sent again is not handed on`() = test {
        val f = Fixture()
        val open = f.unresolved()
        val follower = Follower()

        f.coordinatorOf(firstTxid) { OnchainSendOutcome.Unknown(firstTxid) }
            .retryOriginal(open.attemptId, open.walletId, 1uL, follower = follower) {}.getOrThrow()

        assertTrue(follower.steps.isEmpty())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a retry the user leaves during its broadcast records the outcome and tells what follows it`() = test {
        val f = Fixture()
        val open = f.unresolved()
        val follower = Follower()
        val answer = CompletableDeferred<Unit>()
        val coordinator = f.coordinatorOf(nextTxid) {
            answer.await()
            OnchainSendOutcome.Rejected(nextTxid, "fee")
        }
        val retry = launch {
            coordinator.retryOriginal(open.attemptId, open.walletId, 2uL, follower = follower) {}
        }
        runCurrent()

        retry.cancel()
        answer.complete(Unit)
        retry.join()

        assertEquals(listOf("save", "refused"), follower.steps)
        val kept = requireNotNull(f.store.current())
        assertEquals(OnchainSendEvidence.Rejected, kept.evidence)
        assertTrue(nextTxid in kept.candidateTxids)
    }
}
