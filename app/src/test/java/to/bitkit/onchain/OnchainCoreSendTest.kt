package to.bitkit.onchain

import com.synonym.bitkitcore.OnchainBroadcastKind
import com.synonym.bitkitcore.OnchainBroadcastRejection
import com.synonym.bitkitcore.OnchainBroadcastState
import com.synonym.bitkitcore.OnchainOutPoint
import com.synonym.bitkitcore.OnchainRebroadcastResult
import com.synonym.bitkitcore.OnchainSendResult
import com.synonym.bitkitcore.OnchainWalletException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import org.junit.Test
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.repositories.OnchainSendAbandonRefusedError
import to.bitkit.repositories.OnchainSendAttempt
import to.bitkit.repositories.OnchainSendEvidence
import to.bitkit.repositories.PaykitPaymentRequestId
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.ServiceError
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant
import com.synonym.bitkitcore.PreparedOnchainSend as CorePrepared

@OptIn(ExperimentalTime::class, ExperimentalCoroutinesApi::class)
@Suppress("LargeClass")
class OnchainCoreSendTest : BaseUnitTest() {
    private companion object {
        val COIN = OnchainOutpoint("11".repeat(32), 0u)
        val OTHER_COIN = OnchainOutpoint("22".repeat(32), 1u)
        val FIRST = "ab".repeat(32)
        val SECOND = "cd".repeat(32)
        val THIRD = "ef".repeat(32)
        val CANCEL = "77".repeat(32)
        val FOREIGN = "99".repeat(32)
        const val ADDRESS = "bcrt1qrecipient"
        const val OWN = "bcrt1qown"
    }

    private class FixedClock(var instant: Instant) : Clock {
        override fun now(): Instant = instant
    }

    private val wallet = FakeCoreWallet()
    private var isOpen = true
    private val open = OnchainOpenWallet(wallet) { isOpen }
    private val clock = FixedClock(Instant.fromEpochSeconds(1_800_000_000))
    private val storedDetails = mutableMapOf<String, OnchainStoredTransaction>()
    private val storedReads = mutableListOf<String>()
    private val sut = OnchainCoreSend(CoroutineScope(SupervisorJob() + testDispatcher), clock) {
        storedReads += it
        storedDetails[it.lowercase()]
    }

    private fun prepared(
        txid: String = FIRST,
        inputs: List<OnchainOutpoint> = listOf(COIN),
        amountSats: ULong = 1_000uL,
        feeSats: ULong = 141uL,
        weight: ULong = 564uL,
        broadcast: suspend () -> OnchainSendResult = { OnchainSendResult.Accepted(txid, feeSats) },
    ) = corePrepared(txid, inputs, amountSats, feeSats, weight, broadcast)

    private fun attempt(
        candidates: List<String> = listOf(FIRST),
        rates: Map<String, ULong> = emptyMap(),
        fees: Map<String, ULong> = mapOf(FIRST to 141uL),
    ) = OnchainSendAttempt(
        walletId = "wallet0", attemptId = "attempt-1", requestId = null, orderId = null, address = ADDRESS,
        amountSats = 1_000uL, isMaxAmount = false, feeRateSatsPerVByte = 3uL, isTransfer = false, channelId = null,
        tags = emptyList(), evidence = OnchainSendEvidence.Unknown, txid = candidates.lastOrNull(),
        originalInputs = listOf(COIN), candidateTxids = candidates, candidateFeeRates = rates,
        candidateMiningFees = fees,
    )

    // region D2: when nothing was sent

    @Test
    fun `an error before the wallet's broadcast is entered sent nothing and frees the coins`() = test {
        val core = prepared()
        val send = sut.wrap(open, core, ADDRESS, deadline = null)

        val error = assertFailsWith<PreparedOnchainSendRefused> { send.broadcast { error("declined") } }

        assertEquals("declined", error.cause?.message)
        verify(core, never()).broadcast()
        verify(core).cancel()
    }

    @Test
    fun `the server refusing the only copy sent nothing`() = test {
        val core = prepared { OnchainSendResult.Rejected(FIRST, OnchainBroadcastRejection.FEE_TOO_LOW) }
        val send = sut.wrap(open, core, ADDRESS, deadline = null)

        val error = assertFailsWith<PreparedOnchainSendRefused> { send.broadcast() }

        assertIs<OnchainSendRefusedByServer>(error.cause)
        assertEquals(OnchainError.Refused("FEE_TOO_LOW"), OnchainError.of(error))
    }

    @Test
    fun `a failed broadcast that left neither a record nor a transaction sent nothing`() = test {
        val failure = OnchainWalletException.Connection("refused")
        val core = prepared { throw failure }
        val send = sut.wrap(open, core, ADDRESS, deadline = null)

        val error = assertFailsWith<PreparedOnchainSendRefused> { send.broadcast() }

        assertSame(failure, error.cause)
        verify(core).cancel()
        // The answer is cached: a second call neither sends nor reads again.
        assertFailsWith<PreparedOnchainSendRefused> { send.broadcast() }
        verify(core, times(1)).broadcast()
    }

    @Test
    fun `a failed broadcast is not known to have sent nothing while the wallet holds any trace of it`() = test {
        val failure = OnchainWalletException.Connection("refused")
        val traces = listOf<() -> Unit>(
            { wallet.rows = listOf(coreRow(FIRST.uppercase(), OnchainBroadcastState.UNKNOWN)) },
            { wallet.listed = listOf(coreTx(FIRST)) },
            { wallet.rowsError = OnchainWalletException.Internal("read") },
            { wallet.listError = OnchainWalletException.Internal("read") },
            { isOpen = false },
        )
        for (trace in traces) {
            wallet.rows = emptyList()
            wallet.listed = emptyList()
            wallet.rowsError = null
            wallet.listError = null
            isOpen = true
            // The trace appears while the wallet's broadcast runs, as a transaction handed over would.
            val core = prepared {
                trace()
                throw failure
            }
            val send = sut.wrap(open, core, ADDRESS, deadline = null)
            val error = runCatching { send.broadcast() }.exceptionOrNull()

            assertSame(failure, error)
            verify(core, never()).cancel()
        }
    }

    @Test
    fun `a failed broadcast is not known to have sent nothing when the wallet closes during the reads after it`() =
        test {
            val failure = OnchainWalletException.Connection("refused")
            for (closedDuring in listOf("rows", "listed")) {
                isOpen = true
                // Both lists are empty, read before the close
                wallet.onRead = { if (it == closedDuring) isOpen = false }
                val core = prepared { throw failure }
                val send = sut.wrap(open, core, ADDRESS, deadline = null)
                val error = runCatching { send.broadcast() }.exceptionOrNull()

                assertFalse(isOpen, closedDuring)
                assertSame(failure, error, closedDuring)
                verify(core, never()).cancel()
            }
        }

    @Test
    fun `another call still handing the transaction over is never read as nothing sent`() = test {
        val failure = OnchainWalletException.PreparedSendAlreadyBroadcast()
        val core = prepared { throw failure }
        val send = sut.wrap(open, core, ADDRESS, deadline = null)

        // The wallet's own error reaches the caller (as a copy, across the coroutine's context), never as "refused".
        val error = runCatching { send.broadcast() }.exceptionOrNull()
        assertIs<OnchainWalletException.PreparedSendAlreadyBroadcast>(error)
        assertEquals(0, wallet.listReads)
        verify(core, never()).cancel()
    }

    @Test
    fun `a wallet that was closed before the broadcast sends nothing`() = test {
        val core = prepared()
        val send = sut.wrap(open, core, ADDRESS, deadline = null)
        isOpen = false

        assertFalse(send.isUsable)
        val error = assertFailsWith<PreparedOnchainSendRefused> { send.broadcast() }
        assertIs<OnchainWalletNotOpen>(error.cause)
        verify(core, never()).broadcast()
    }

    @Test
    fun `a passed deadline stops the send before the wallet is asked and frees the coins`() = test {
        val deadline = clock.instant
        val core = prepared()
        val send = sut.wrap(open, core, ADDRESS, deadline)
        clock.instant = Instant.fromEpochSeconds(1_800_000_001)

        assertFailsWith<ServiceError.PaymentDeadlineExpired> { send.broadcast() }
        verify(core, never()).broadcast()
        verify(core).cancel()
        assertFailsWith<ServiceError.PaymentDeadlineExpired> {
            sut.prepareSend(open, ADDRESS, 1_000uL, 3uL, null, deadline)
        }
        assertTrue(wallet.built.isEmpty())
    }

    @Test
    fun `a send is still built and handed over at its exact deadline`() = test {
        val deadline = clock.instant
        val core = prepared()
        wallet.send = { _, _, _ -> core }

        val send = sut.prepareSend(open, ADDRESS, 1_000uL, 3uL, null, deadline)

        assertEquals(OnchainSendOutcome.Accepted(FIRST, feeSats = 141uL), send.broadcast())
        verify(core).broadcast()
    }

    @Test
    fun `release frees a send that was never sent and never one that may have been`() = test {
        val unsent = prepared()
        sut.wrap(open, unsent, ADDRESS, deadline = null).release()
        verify(unsent).cancel()

        val unknown = prepared { OnchainSendResult.Unknown(FIRST, 141uL) }
        val send = sut.wrap(open, unknown, ADDRESS, deadline = null)
        assertEquals(OnchainSendOutcome.Unknown(FIRST, feeSats = 141uL), send.broadcast())
        send.release()
        verify(unknown, never()).cancel()

        val failed = prepared { throw OnchainWalletException.Connection("lost") }
        wallet.rows = listOf(coreRow(FIRST, OnchainBroadcastState.UNKNOWN))
        val pending = sut.wrap(open, failed, ADDRESS, deadline = null)
        assertFailsWith<OnchainWalletException.Connection> { pending.broadcast() }
        pending.release()
        verify(failed, never()).cancel()
    }

    @Test
    fun `a waited release returns once the coins are free, and at once for a send that is out`() = test {
        val isFree = CompletableDeferred<Unit>()
        val slow = prepared()
        whenever { slow.cancel() }.doSuspendableAnswer { isFree.await() }
        val send = sut.wrap(open, slow, ADDRESS, deadline = null)
        val waiting = async { send.releaseAndWait() }
        runCurrent()
        assertFalse(waiting.isCompleted)
        isFree.complete(Unit)
        waiting.await()

        val sent = sut.wrap(open, prepared(), ADDRESS, deadline = null)
        sent.broadcast()
        sent.releaseAndWait()
    }

    @Test
    fun `the wallet's answers keep their txid and fee`() = test {
        val accepted = sut.wrap(open, prepared(), ADDRESS, deadline = null)
        assertEquals(OnchainSendOutcome.Accepted(FIRST, feeSats = 141uL), accepted.broadcast())
        assertEquals(
            OnchainPreparedReceipt(FIRST, listOf(COIN), ADDRESS, 1_000uL, miningFeeSats = 141uL),
            accepted.receipt,
        )
    }

    // endregion

    // region building

    @Test
    fun `fee rates cross to the wallet as 250 sat per kwu for each sat per vbyte`() = test {
        wallet.send = { _, _, _ -> prepared() }
        wallet.sendAll = { _, _, _ -> prepared() }

        sut.prepareSend(open, ADDRESS, 1_000uL, 3uL, listOf(COIN), null)
        sut.prepareSend(open, ADDRESS, 1_000uL, 1uL, null, null)
        sut.prepareSendAll(open, ADDRESS, 2uL, null, null)

        assertEquals(
            listOf("send $ADDRESS 1000 750 1", "send $ADDRESS 1000 250 null", "all $ADDRESS 500 null"),
            wallet.built,
        )
    }

    @Test
    fun `a retry bumps the newest transaction the wallet tracks`() = test {
        wallet.rows = listOf(coreRow(FIRST, OnchainBroadcastState.DROPPED))
        wallet.listed = listOf(coreTx(SECOND))
        wallet.bump = { txid, _ -> prepared(txid = "ee".repeat(32)) }

        val retry = sut.prepareRetry(open, attempt(listOf(FIRST, SECOND.uppercase())), 5uL, null)

        assertEquals(listOf("bump ${SECOND.uppercase()} 1250"), wallet.built)
        assertEquals(ADDRESS, retry.receipt.address)
    }

    @Test
    fun `a retry of transactions the wallet does not track spends exactly the original coins`() = test {
        var coins: List<OnchainOutPoint>? = null
        wallet.send = { _, _, utxos ->
            coins = utxos
            prepared(txid = SECOND)
        }

        sut.prepareRetry(open, attempt(), 5uL, null)

        assertEquals(listOf("send $ADDRESS 1000 1250 1"), wallet.built)
        assertEquals(listOf(OnchainOutPoint(COIN.txid, COIN.vout)), coins)
    }

    @Test
    fun `a retry whose coins the wallet does not list is refused as it is`() = test {
        val errors = listOf(OnchainWalletException.UtxoNotSpendable(), OnchainWalletException.InsufficientFunds())
        errors.forEach { error ->
            wallet.built.clear()
            wallet.send = { _, _, _ -> throw error }

            assertSame(error, assertFailsWith<OnchainWalletException> { sut.prepareRetry(open, attempt(), 5uL, null) })

            assertEquals(1, wallet.built.size)
        }
    }

    @Test
    fun `a retry of a dropped payment at its own rate sends the stored transaction again`() = test {
        val bumped = attempt(listOf(FIRST, SECOND), rates = mapOf(FIRST to 3uL, SECOND to 7uL))
        val cases = listOf(
            Triple(attempt(), FIRST, 3uL),
            Triple(attempt().copy(isMaxAmount = true), FIRST, 3uL),
            Triple(bumped, SECOND, 7uL),
        )
        cases.forEach { (attempt, txid, rate) ->
            wallet.rebroadcasts.clear()
            wallet.rows = listOf(coreRow(txid.uppercase(), OnchainBroadcastState.DROPPED, feeSats = 321uL))
            wallet.rebroadcast = { OnchainRebroadcastResult.Accepted(it) }
            storedDetails[txid] = OnchainStoredTransaction(listOf(COIN, OTHER_COIN), emptyList())

            val retry = sut.prepareRetry(open, attempt, rate, null)

            assertEquals(
                OnchainPreparedReceipt(txid, listOf(COIN, OTHER_COIN), ADDRESS, 1_000uL, miningFeeSats = 321uL),
                retry.receipt,
            )
            assertEquals(emptyList(), wallet.rebroadcasts)
            assertEquals(OnchainSendOutcome.Accepted(txid, feeSats = 321uL), retry.broadcast())
            retry.broadcast()
            assertEquals(listOf(txid), wallet.rebroadcasts)
        }
        assertEquals(emptyList(), wallet.built)
    }

    @Test
    fun `a dropped payment without stored details is sent again with the original coins`() = test {
        wallet.rows = listOf(coreRow(FIRST, OnchainBroadcastState.DROPPED))

        assertEquals(listOf(COIN), sut.prepareRetry(open, attempt(), 3uL, null).receipt.inputs)
    }

    @Test
    fun `a dropped payment is bumped at a higher rate and refused at a lower one`() = test {
        wallet.rows = listOf(coreRow(FIRST, OnchainBroadcastState.DROPPED))
        wallet.bump = { _, _ -> prepared(txid = SECOND) }

        assertEquals(SECOND, sut.prepareRetry(open, attempt(), 4uL, null).receipt.txid)
        val error = assertFailsWith<OnchainWalletException.ReplacementFeeTooLow> {
            sut.prepareRetry(open, attempt(), 2uL, null)
        }

        assertEquals(listOf("bump $FIRST 1000"), wallet.built)
        assertEquals(OnchainError.ReplacementFeeTooLow(3uL, 750uL), OnchainError.of(error))
        assertEquals(emptyList(), wallet.rebroadcasts)
    }

    /** A payment of everything whose newest version, a smaller one, spends only the first of its two coins. */
    private fun smallerMax() = attemptOfTwoCoins().copy(isMaxAmount = true)

    private fun sendsAll(amountSats: ULong, vararg inputs: OnchainOutpoint) =
        prepared(txid = THIRD, inputs = inputs.toList(), amountSats = amountSats).also { core ->
            wallet.sendAll = { _, _, _ -> core }
        }

    @Test
    fun `a payment of everything that has nothing left for the fee pays less from the original coins`() = test {
        val max = attempt().copy(isMaxAmount = true, isAmountFixed = false)
        sendsAll(800uL, COIN)
        val errors = listOf(OnchainWalletException.NoChangeOutput(), OnchainWalletException.InsufficientFunds())
        for (error in errors) {
            wallet.built.clear()
            wallet.rows = listOf(coreRow(FIRST, OnchainBroadcastState.DROPPED))
            wallet.bump = { _, _ -> throw error }
            assertEquals(800uL, sut.prepareRetry(open, max, 5uL, null).receipt.amountSats)
            assertEquals(listOf("bump $FIRST 1250", "all $ADDRESS 1250 1"), wallet.built)
        }

        wallet.built.clear()
        wallet.rows = emptyList()
        wallet.send = { _, _, _ -> throw OnchainWalletException.InsufficientFunds() }
        assertEquals(THIRD, sut.prepareRetry(open, max, 5uL, null).receipt.txid)
        assertEquals(listOf("send $ADDRESS 1000 1250 1", "all $ADDRESS 1250 1"), wallet.built)
    }

    @Test
    fun `a fixed amount never gets smaller`() = test {
        val max = attempt().copy(isMaxAmount = true)
        wallet.send = { _, _, _ -> throw OnchainWalletException.InsufficientFunds() }
        val fixed = listOf(
            max.copy(isAmountFixed = true),
            max.copy(isTransfer = true),
            max.copy(orderId = "order"),
            max.copy(requestId = PaykitPaymentRequestId("request", "payee")),
        )
        for (attempt in fixed) {
            assertFailsWith<OnchainRetryAmountFixed> { sut.prepareRetry(open, attempt, 5uL, null) }
        }
        assertTrue(wallet.built.none { it.startsWith("all") })
    }

    @Test
    fun `a payment of everything waits while the wallet may still find it on the network`() = test {
        val max = attempt().copy(isMaxAmount = true, isAmountFixed = false)
        wallet.rows = listOf(coreRow(FIRST, OnchainBroadcastState.UNKNOWN))
        wallet.bump = { _, _ -> throw OnchainWalletException.NoChangeOutput() }

        assertFailsWith<OnchainRetryStillChecking> { sut.prepareRetry(open, max, 5uL, null) }

        assertEquals(listOf("bump $FIRST 1250"), wallet.built)
    }

    @Test
    fun `a smaller payment that leaves out the shared coin or spends another is refused and frees its coins`() = test {
        wallet.send = { _, _, _ -> throw OnchainWalletException.InsufficientFunds() }
        val foreignCoin = OnchainOutpoint("33".repeat(32), 0u)
        // Of its two coins the wallet can leave out the one that is not worth its fee
        val refused = listOf(sendsAll(700uL, OTHER_COIN) to smallerMax()) + listOf(
            sendsAll(700uL, COIN, foreignCoin) to smallerMax(),
            // Never the amount of the newest version again, nor more
            sendsAll(900uL, COIN, OTHER_COIN) to smallerMax(),
            // Another phone can have made a version from the coin that is left out
            sendsAll(700uL, COIN) to smallerMax().copy(restoredFromBackup = true),
        )
        for ((core, attempt) in refused) {
            wallet.sendAll = { _, _, _ -> core }
            assertFailsWith<OnchainWalletException.UneconomicalOutputs> { sut.prepareRetry(open, attempt, 9uL, null) }
            verify(core).cancel()
        }

        sendsAll(700uL, COIN)
        assertEquals(listOf(COIN), sut.prepareRetry(open, smallerMax(), 9uL, null).receipt.inputs)
        sendsAll(700uL, COIN, OTHER_COIN)
        val restored = smallerMax().copy(restoredFromBackup = true)
        assertEquals(700uL, sut.prepareRetry(open, restored, 9uL, null).receipt.amountSats)
    }

    @Test
    fun `a payment that got smaller is built anew with its newest amount`() = test {
        wallet.send = { amount, _, _ -> prepared(txid = THIRD, inputs = listOf(COIN, OTHER_COIN), amountSats = amount) }

        assertEquals(900uL, sut.prepareRetry(open, smallerMax(), 5uL, null).receipt.amountSats)

        // The wallet only tracks the first version, which pays more than the user approved last
        wallet.rows = listOf(coreRow(FIRST, OnchainBroadcastState.DROPPED))
        assertEquals(900uL, sut.prepareRetry(open, smallerMax(), 5uL, null).receipt.amountSats)
        assertEquals(List(2) { "send $ADDRESS 900 1250 2" }, wallet.built)
    }

    @Test
    fun `a newest amount the journal lost is read from the stored details, or agreed to anew`() = test {
        val lost = smallerMax().copy(candidateAmounts = mapOf(FIRST to 1_000uL))
        wallet.send = { amount, _, _ -> prepared(txid = THIRD, inputs = listOf(COIN, OTHER_COIN), amountSats = amount) }
        assertEquals(1_000uL, sut.prepareRetry(open, lost, 5uL, null).receipt.amountSats)

        // No smaller amount, and no second copy, of something nobody can name
        wallet.send = { _, _, _ -> throw OnchainWalletException.InsufficientFunds() }
        assertFailsWith<OnchainRetryStillChecking> { sut.prepareRetry(open, lost, 5uL, null) }
        wallet.rows = listOf(coreRow(SECOND, OnchainBroadcastState.DROPPED, feeSats = 100uL))
        assertFailsWith<OnchainRetryStillChecking> { sut.prepareRetry(open, lost, 3uL, null) }
        assertTrue(wallet.built.none { it.startsWith("all") })

        val paid = listOf(OnchainSpender.Output(ADDRESS, 900uL))
        storedDetails[SECOND] = OnchainStoredTransaction(listOf(COIN), paid)
        assertEquals(900uL, sut.prepareRetry(open, lost, 3uL, null).receipt.amountSats)
        wallet.rows = emptyList()
        wallet.send = { amount, _, _ -> prepared(txid = THIRD, inputs = listOf(COIN, OTHER_COIN), amountSats = amount) }
        assertEquals(900uL, sut.prepareRetry(open, lost, 5uL, null).receipt.amountSats)
    }

    @Test
    fun `a smaller version is sent again with its own amount and coins`() = test {
        wallet.rows = listOf(coreRow(SECOND, OnchainBroadcastState.DROPPED, feeSats = 100uL))

        val receipt = sut.prepareRetry(open, smallerMax(), 3uL, null).receipt

        assertEquals(OnchainPreparedReceipt(SECOND, listOf(COIN), ADDRESS, 900uL, miningFeeSats = 100uL), receipt)
    }

    @Test
    fun `a payment that is not dropped is never sent again unchanged`() = test {
        wallet.bump = { _, _ -> prepared(txid = SECOND) }
        listOf(OnchainBroadcastState.UNKNOWN, OnchainBroadcastState.ACCEPTED).forEach { state ->
            wallet.rows = listOf(coreRow(FIRST, state))
            sut.prepareRetry(open, attempt(), 3uL, null).broadcast()
        }
        // The newest one counts, not an earlier one that was dropped
        wallet.rows = listOf(
            coreRow(FIRST, OnchainBroadcastState.DROPPED),
            coreRow(SECOND, OnchainBroadcastState.UNKNOWN),
        )
        sut.prepareRetry(open, attempt(listOf(FIRST, SECOND), rates = mapOf(SECOND to 5uL)), 3uL, null).broadcast()

        assertEquals(emptyList(), wallet.rebroadcasts)
        assertEquals(listOf("bump $FIRST 750", "bump $FIRST 750", "bump $SECOND 750"), wallet.built)
    }

    @Test
    fun `a refused or unanswered second copy is unknown and never counts as unsent`() = test {
        wallet.rows = listOf(coreRow(FIRST, OnchainBroadcastState.DROPPED))
        wallet.rebroadcast = { OnchainRebroadcastResult.Refused(it, OnchainBroadcastRejection.FEE_TOO_LOW) }
        assertEquals(
            OnchainSendOutcome.Unknown(FIRST, 141uL, refusal = "FEE_TOO_LOW"),
            sut.prepareRetry(open, attempt(), 3uL, null).broadcast(),
        )

        wallet.rebroadcast = { OnchainRebroadcastResult.Unknown(it) }
        assertEquals(
            OnchainSendOutcome.Unknown(FIRST, 141uL),
            sut.prepareRetry(open, attempt(), 3uL, null).broadcast(),
        )

        val failure = OnchainWalletException.Internal("after the hand-over")
        wallet.rebroadcast = { throw failure }
        assertSame(failure, assertFailsWith { sut.prepareRetry(open, attempt(), 3uL, null).broadcast() })
    }

    @Test
    fun `an error before the hand-over ends a second copy that did not go out`() = test {
        wallet.rows = listOf(coreRow(FIRST, OnchainBroadcastState.DROPPED))
        val failure = OnchainWalletException.Connection("offline")
        wallet.rebroadcast = { throw failure }

        val error = assertFailsWith<PreparedOnchainSendRefused> {
            sut.prepareRetry(open, attempt(), 3uL, null).broadcast()
        }

        assertSame(failure, error.cause)
    }

    @Test
    fun `a second copy is not handed over past the deadline, from a closed wallet or after a declined check`() = test {
        wallet.rows = listOf(coreRow(FIRST, OnchainBroadcastState.DROPPED))
        val late = sut.prepareRetry(open, attempt(), 3uL, clock.instant)
        clock.instant += 1.seconds
        assertFailsWith<ServiceError.PaymentDeadlineExpired> { late.broadcast() }

        val declined = sut.prepareRetry(open, attempt(), 3uL, null)
        assertFailsWith<PreparedOnchainSendRefused> { declined.broadcast { error("declined") } }

        val released = sut.prepareRetry(open, attempt(), 3uL, null)
        released.release()
        assertFailsWith<PreparedOnchainSendRefused> { released.broadcast() }

        val closed = sut.prepareRetry(open, attempt(), 3uL, null)
        isOpen = false
        assertFailsWith<PreparedOnchainSendRefused> { closed.broadcast() }

        assertEquals(emptyList(), wallet.rebroadcasts)
    }

    @Test
    fun `a payment a sync found again before the hand-over is not sent again`() = test {
        wallet.rows = listOf(coreRow(FIRST, OnchainBroadcastState.DROPPED))
        val retry = sut.prepareRetry(open, attempt(), 3uL, null)
        val found = listOf(coreRow(FIRST, OnchainBroadcastState.ACCEPTED))
        for (rows in listOf(found, listOf(coreRow(FIRST, OnchainBroadcastState.UNKNOWN)), emptyList())) {
            wallet.rows = rows

            val error = assertFailsWith<PreparedOnchainSendRefused> { retry.broadcast() }

            assertIs<OnchainPaymentNoLongerDropped>(error.cause)
        }
        assertEquals(emptyList(), wallet.rebroadcasts)
    }

    @Test
    fun `a rebroadcast gives each answer and each error of the wallet`() = test {
        val answers = listOf(
            OnchainRebroadcastResult.Accepted(FIRST) to OnchainRebroadcastOutcome.Accepted,
            OnchainRebroadcastResult.Unknown(FIRST) to OnchainRebroadcastOutcome.Unknown,
            OnchainRebroadcastResult.Refused(FIRST, OnchainBroadcastRejection.FEE_TOO_LOW) to
                OnchainRebroadcastOutcome.Refused("FEE_TOO_LOW"),
        )
        answers.forEach { (result, expected) ->
            wallet.rebroadcast = { result }
            assertEquals(expected, sut.rebroadcast(wallet, FIRST))
        }
        val errors = listOf(
            OnchainWalletException.Connection("offline"),
            OnchainWalletException.ParentTransactionDropped(SECOND),
            OnchainWalletException.InputsAlreadySpent(),
            OnchainWalletException.TransactionNotFound(),
        )
        errors.forEach { error ->
            wallet.rebroadcast = { throw error }
            assertSame(error, assertFailsWith<OnchainWalletException> { sut.rebroadcast(wallet, FIRST) })
        }
    }

    @Test
    fun `the broadcast records are read with their ids in lower case`() = test {
        wallet.rows = listOf(
            coreRow(
                SECOND.uppercase(),
                OnchainBroadcastState.DROPPED,
                FIRST.uppercase(),
                OnchainBroadcastKind.FEE_BUMP,
            ),
        )

        assertEquals(
            listOf(
                OnchainPendingBroadcastEntry(
                    txid = SECOND,
                    state = OnchainPendingBroadcastEntry.State.DROPPED,
                    kind = OnchainPendingBroadcastEntry.Kind.FEE_BUMP,
                    feeSats = 141uL,
                    replacesTxid = FIRST,
                    createdAt = Instant.fromEpochSeconds(0),
                )
            ),
            sut.pendingBroadcasts(wallet),
        )
    }

    // endregion

    // region cancel

    private fun cancelAt(kwu: ULong, weight: ULong = 440uL, inputs: List<OnchainOutpoint> = listOf(COIN)) =
        prepared(CANCEL, inputs, amountSats = 500uL, feeSats = (kwu * weight + 999uL) / 1_000uL, weight = weight)

    @Test
    fun `a cancel spends the original coins to one own address above the highest rate`() = test {
        var addresses = 0
        var coins: List<OnchainOutPoint>? = null
        wallet.sendAll = { _, kwu, utxos ->
            coins = utxos
            cancelAt(kwu)
        }
        val attempt = attempt(listOf(FIRST, SECOND), rates = mapOf(FIRST to 3uL, SECOND to 7uL))

        val first = sut.prepareCancel(open, attempt) { "$OWN${addresses++}" }
        val again = sut.prepareCancel(open, attempt) { "$OWN${addresses++}" }

        // (7 + 2) sat/vB.
        assertEquals(listOf("all ${OWN}0 2250 1", "all ${OWN}0 2250 1"), wallet.built)
        assertEquals(1, addresses)
        assertEquals(listOf(OnchainOutPoint(COIN.txid, COIN.vout)), coins)
        assertEquals(listOf(COIN), first.receipt.inputs)
        assertEquals(first.receipt, again.receipt)

        // Another attempt takes its own address, and the earlier one's is not kept.
        sut.prepareCancel(open, attempt.copy(attemptId = "later")) { "$OWN${addresses++}" }
        assertEquals(2, addresses)
        sut.prepareCancel(open, attempt) { "$OWN${addresses++}" }
        assertEquals(3, addresses)
    }

    @Test
    fun `a cancel keeps no address that another wallet handed out while it was replaced`() = test {
        wallet.sendAll = { _, kwu, _ -> cancelAt(kwu) }

        // The service asks whatever wallet is open by then, which is another one here.
        assertFailsWith<OnchainWalletNotOpen> {
            sut.prepareCancel(open, attempt()) { "bcrt1qother".also { isOpen = false } }
        }
        assertEquals(emptyList(), wallet.built)

        isOpen = true
        assertEquals(OWN, sut.prepareCancel(open, attempt()) { OWN }.receipt.address)
        assertEquals(listOf("all $OWN 1250 1"), wallet.built)
    }

    @Test
    fun `a cancel while no address is handed out goes to one of its own coins, a change coin first`() = test {
        wallet.sendAll = { _, kwu, inputs ->
            cancelAt(kwu, inputs = inputs.orEmpty().map { OnchainOutpoint(it.txid, it.vout) })
        }
        val received = OnchainOutpoint("a1".repeat(32), 0u)
        val change = OnchainOutpoint("a2".repeat(32), 1u)
        val foreign = OnchainOutpoint("a3".repeat(32), 0u)
        wallet.spendable = listOf(foreign, received, change)
        wallet.change = setOf(foreign, change)
        val attempt = attempt().copy(originalInputs = listOf(received, change))
        var asked = 0

        val cancel = sut.prepareCancel(open, attempt) {
            asked++
            throw OnchainWalletScanOwed()
        }
        // The same address when the cancel is asked for again, also once a new one could be had
        sut.prepareCancel(open, attempt) { "new".also { asked++ } }

        assertEquals("address of a2:1", cancel.receipt.address)
        assertEquals(2, wallet.built.size)
        assertTrue(wallet.built.all { it.startsWith("all address of a2:1 ") })
        assertEquals(1, asked)

        sut.prepareCancel(open, attempt.copy(attemptId = "later", originalInputs = listOf(received))) {
            throw OnchainWalletScanOwed()
        }
        assertTrue(wallet.built.last().startsWith("all address of a1:0 "))
    }

    @Test
    fun `a cancel whose coins are not listed is refused, and only a withheld address is replaced`() = test {
        wallet.spendable = listOf(OnchainOutpoint("a3".repeat(32), 0u))
        assertFailsWith<OnchainWalletException.UtxoNotSpendable> {
            sut.prepareCancel(open, attempt()) { throw OnchainWalletScanOwed() }
        }
        wallet.spendable = listOf(COIN)
        wallet.sendAll = { _, kwu, _ -> cancelAt(kwu) }
        val cancel = sut.prepareCancel(open, attempt().copy(attemptId = "no ledger")) {
            throw OnchainReservedIndexesUnreadable(OnchainWalletException.Persistence("disk full"))
        }
        assertTrue(cancel.receipt.address.startsWith("address of "))
        wallet.built.clear()
        assertFailsWith<OnchainWalletException.Persistence> {
            sut.prepareCancel(open, attempt()) { throw OnchainWalletException.Persistence("disk full") }
        }
        assertTrue(wallet.built.isEmpty())
    }

    @Test
    fun `a cancel is built again at the rate the wallet names as too low`() = test {
        wallet.sendAll = { _, kwu, _ ->
            if (kwu < 4_321uL) throw OnchainWalletException.ReplacementFeeTooLow(4_321uL)
            cancelAt(kwu)
        }

        val cancel = sut.prepareCancel(open, attempt()) { OWN }

        // (3 + 2) sat/vB first, then exactly the named rate, in sat/kwu.
        assertEquals(listOf("all $OWN 1250 1", "all $OWN 4321 1"), wallet.built)
        assertEquals(CANCEL, cancel.receipt.txid)
    }

    @Test
    fun `a cancel whose named rates keep rising stops after its bounded rounds`() = test {
        wallet.sendAll = { _, kwu, _ -> throw OnchainWalletException.ReplacementFeeTooLow(kwu + 1uL) }

        assertFailsWith<OnchainWalletException.ReplacementFeeTooLow> { sut.prepareCancel(open, attempt()) { OWN } }

        assertEquals(5, wallet.built.size)
    }

    @Test
    fun `a named rate that is not higher ends the cancel`() = test {
        wallet.sendAll = { _, kwu, _ -> throw OnchainWalletException.ReplacementFeeTooLow(kwu) }

        assertFailsWith<OnchainWalletException.ReplacementFeeTooLow> { sut.prepareCancel(open, attempt()) { OWN } }

        assertEquals(1, wallet.built.size)
    }

    @Test
    fun `coins not worth the fee get the lowest rate that still pays more, once`() = test {
        wallet.sendAll = { _, kwu, _ ->
            if (kwu > 751uL) throw OnchainWalletException.UneconomicalOutputs()
            cancelAt(kwu)
        }

        val cancel = sut.prepareCancel(open, attempt()) { OWN }

        // 3 sat/vB is 750 sat/kwu; one above it.
        assertEquals(listOf("all $OWN 1250 1", "all $OWN 751 1"), wallet.built)
        assertEquals(CANCEL, cancel.receipt.txid)
    }

    @Test
    fun `a cancel never goes back and forth between too low and not worth the fee`() = test {
        wallet.sendAll = { _, kwu, _ ->
            if (kwu >= 1_250uL) throw OnchainWalletException.UneconomicalOutputs()
            throw OnchainWalletException.ReplacementFeeTooLow(1_300uL)
        }

        // It ends with the error of the coins: a higher rate was already refused for them.
        assertFailsWith<OnchainWalletException.UneconomicalOutputs> { sut.prepareCancel(open, attempt()) { OWN } }

        assertEquals(listOf("all $OWN 1250 1", "all $OWN 751 1"), wallet.built)
    }

    @Test
    fun `after a named rate the cancel never asks below it again`() = test {
        wallet.sendAll = { _, kwu, _ ->
            if (kwu < 2_000uL) throw OnchainWalletException.ReplacementFeeTooLow(2_000uL)
            throw OnchainWalletException.UneconomicalOutputs()
        }

        assertFailsWith<OnchainWalletException.UneconomicalOutputs> { sut.prepareCancel(open, attempt()) { OWN } }

        // Not back to 751, which the wallet already called too low.
        assertEquals(listOf("all $OWN 1250 1", "all $OWN 2000 1"), wallet.built)
    }

    @Test
    fun `a cancel that is built again waits until the wallet freed the coins of the build it dropped`() = test {
        // Nothing launched on this scope runs during the test: only a free the cancel waits for frees the coins.
        val lazy = OnchainCoreSend(CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)), clock) {
            storedDetails[it.lowercase()]
        }
        wallet.holdsCoins = true
        wallet.sendAll = { _, kwu, _ -> cancelAt(kwu) }
        val attempt = attempt(fees = mapOf(FIRST to 900uL))

        val cancel = lazy.prepareCancel(open, attempt) { OWN }

        assertEquals(listOf("all $OWN 1250 1", "all $OWN 2048 1"), wallet.built)
        assertTrue(requireNotNull(cancel.receipt.miningFeeSats) > 900uL)
        // The cancel that is returned still holds the coins.
        assertEquals(setOf(OnchainOutPoint(COIN.txid, COIN.vout)), wallet.held)
    }

    @Test
    fun `a cancel that does not pay more than every candidate is built again at the rate that does`() = test {
        val attempt = attempt(fees = mapOf(FIRST to 900uL))
        val builtCancels = mutableListOf<CorePrepared>()
        wallet.sendAll = { _, kwu, _ -> cancelAt(kwu).also { builtCancels += it } }

        val cancel = sut.prepareCancel(open, attempt) { OWN }

        // 1250 sat/kwu on 440 wu pays 550 sats. 901 sats need 2048 sat/kwu, rounded up.
        assertEquals(listOf("all $OWN 1250 1", "all $OWN 2048 1"), wallet.built)
        assertTrue(requireNotNull(cancel.receipt.miningFeeSats) > 900uL)
        verify(builtCancels.first()).cancel()
        verify(builtCancels.last(), never()).cancel()
    }

    @Test
    fun `a cancel that can never pay more is refused and frees its coins`() = test {
        val attempt = attempt(fees = mapOf(FIRST to 900uL))
        val builtCancels = mutableListOf<CorePrepared>()
        wallet.sendAll = { _, _, _ ->
            prepared(txid = CANCEL, amountSats = 500uL, feeSats = 900uL, weight = 440uL).also { builtCancels += it }
        }

        assertFailsWith<OnchainCancelCannotOutbid> { sut.prepareCancel(open, attempt) { OWN } }

        assertTrue(builtCancels.size in 2..5)
        builtCancels.forEach { verify(it).cancel() }
        assertEquals(OnchainError.CoinsNotWorthFee, OnchainError.of(OnchainCancelCannotOutbid()))
    }

    @Test
    fun `a cancel that would spend another coin is refused and frees its coins`() = test {
        val core = cancelAt(1_250uL, inputs = listOf(COIN, OTHER_COIN))
        wallet.sendAll = { _, _, _ -> core }

        assertFailsWith<IllegalStateException> { sut.prepareCancel(open, attempt()) { OWN } }

        verify(core).cancel()
        assertEquals(1, wallet.built.size)
    }

    /** The first version spends both coins, the second, a smaller one, only the first of them. */
    private fun attemptOfTwoCoins() = attempt(
        candidates = listOf(FIRST, SECOND),
        rates = mapOf(FIRST to 3uL, SECOND to 3uL),
        fees = mapOf(FIRST to 141uL, SECOND to 100uL),
    ).copy(
        originalInputs = listOf(COIN, OTHER_COIN),
        isAmountFixed = false,
        candidateAmounts = mapOf(FIRST to 1_000uL, SECOND to 900uL),
        candidateInputs = mapOf(FIRST to listOf(COIN, OTHER_COIN), SECOND to listOf(COIN)),
    )

    private suspend fun assertRefused(attempt: OnchainSendAttempt) {
        val error = assertFailsWith<OnchainSendAbandonRefusedError> { sut.prepareCancel(open, attempt) { OWN } }
        assertFalse(error.requestOpen)
    }

    @Test
    fun `a cancel that leaves out the coin of a smaller version is refused and frees its coins`() = test {
        // Both original coins are named, and the wallet leaves out the one that is not worth its fee
        val core = cancelAt(1_250uL, inputs = listOf(OTHER_COIN))
        wallet.sendAll = { _, _, _ -> core }

        assertRefused(attemptOfTwoCoins())

        verify(core).cancel()
        assertEquals(listOf("all $OWN 1250 2"), wallet.built)
        // The coin both versions spend is enough
        wallet.sendAll = { _, kwu, _ -> cancelAt(kwu, inputs = listOf(COIN)) }
        assertEquals(listOf(COIN), sut.prepareCancel(open, attemptOfTwoCoins()) { OWN }.receipt.inputs)
    }

    @Test
    fun `a cancel must share a coin with a replacement the journal does not know`() = test {
        val attempt = attemptOfTwoCoins().copy(
            candidateTxids = listOf(FIRST),
            candidateInputs = mapOf(FIRST to listOf(COIN, OTHER_COIN)),
        )
        wallet.rows = listOf(coreRow(THIRD, OnchainBroadcastState.DROPPED, replaces = FIRST, feeSats = 700uL))
        wallet.sendAll = { _, kwu, _ -> cancelAt(kwu, inputs = listOf(OTHER_COIN)) }

        // Nothing tells what it spends
        assertRefused(attempt)
        assertEquals(emptyList(), wallet.built)

        storedDetails[THIRD] = OnchainStoredTransaction(listOf(COIN), emptyList())
        assertRefused(attempt)

        storedDetails[THIRD] = OnchainStoredTransaction(listOf(OTHER_COIN), emptyList())
        val cancel = sut.prepareCancel(open, attempt) { OWN }
        assertTrue(requireNotNull(cancel.receipt.miningFeeSats) > 700uL)
    }

    @Test
    fun `after a restore a cancel spends every original coin`() = test {
        val attempt = attemptOfTwoCoins().copy(restoredFromBackup = true)
        // Enough for every version this phone knows, not for one another phone made
        wallet.sendAll = { _, kwu, _ -> cancelAt(kwu, inputs = listOf(COIN)) }
        assertRefused(attempt)

        wallet.sendAll = { _, kwu, _ -> cancelAt(kwu, inputs = listOf(COIN, OTHER_COIN)) }
        assertEquals(2, sut.prepareCancel(open, attempt) { OWN }.receipt.inputs.size)
    }

    @Test
    fun `a version whose journal and stored coins differ refuses the cancel`() = test {
        wallet.sendAll = { _, kwu, _ -> cancelAt(kwu, inputs = listOf(COIN, OTHER_COIN)) }
        storedDetails[SECOND] = OnchainStoredTransaction(listOf(OTHER_COIN), emptyList())

        assertRefused(attemptOfTwoCoins())

        assertEquals(emptyList(), wallet.built)
    }

    // endregion

    // region what became of the transactions

    private suspend fun status(vararg txids: String) = sut.broadcastStatus(wallet, txids.toList())

    @Test
    fun `a transaction with an accepted record or only listed is the payment`() = test {
        wallet.rows = listOf(coreRow(FIRST, OnchainBroadcastState.ACCEPTED, feeSats = 150uL))
        assertEquals(OnchainBroadcastStatus.Accepted(FIRST, 150uL), status(FIRST.uppercase()))

        // A transaction ldk-node made has no record: listed is all the wallet can tell.
        wallet.rows = emptyList()
        wallet.listed = listOf(coreTx(FIRST, feeSats = 141uL))
        assertEquals(OnchainBroadcastStatus.Accepted(FIRST, 141uL), status(FIRST))

        wallet.listed = listOf(coreTx(FIRST))
        assertEquals(OnchainBroadcastStatus.Accepted(FIRST, null), status(FIRST))
    }

    @Test
    fun `a confirmed transaction wins over every other, a replacement included`() = test {
        wallet.rows = listOf(
            coreRow(FIRST, OnchainBroadcastState.DROPPED),
            coreRow(SECOND, OnchainBroadcastState.ACCEPTED, replaces = FIRST, kind = OnchainBroadcastKind.FEE_BUMP),
        )
        wallet.listed = listOf(coreTx(FIRST, height = 100u, feeSats = 141uL), coreTx(SECOND))
        assertEquals(OnchainBroadcastStatus.Accepted(FIRST, 141uL, isConfirmed = true), status(FIRST))

        // A boost the journal never recorded is found through the record that replaces its transaction.
        wallet.listed = listOf(coreTx(SECOND, height = 101u))
        assertEquals(OnchainBroadcastStatus.Accepted(SECOND, 141uL, isConfirmed = true), status(FIRST))
    }

    @Test
    fun `several unconfirmed transactions name no payment yet`() = test {
        wallet.rows = listOf(
            coreRow(FIRST, OnchainBroadcastState.ACCEPTED),
            coreRow(SECOND, OnchainBroadcastState.ACCEPTED, replaces = FIRST),
        )
        wallet.listed = listOf(coreTx(SECOND))
        assertEquals(OnchainBroadcastStatus.Unknown, status(FIRST, SECOND))

        wallet.rows = emptyList()
        wallet.listed = listOf(coreTx(FIRST), coreTx(SECOND))
        assertEquals(OnchainBroadcastStatus.Unknown, status(FIRST, SECOND))
    }

    @Test
    fun `a record without an outcome is unknown and dropped records are dropped`() = test {
        wallet.rows = listOf(coreRow(FIRST, OnchainBroadcastState.UNKNOWN))
        assertEquals(OnchainBroadcastStatus.Unknown, status(FIRST))

        wallet.rows = listOf(coreRow(FIRST, OnchainBroadcastState.DROPPED))
        assertEquals(OnchainBroadcastStatus.Dropped, status(FIRST))

        wallet.rows = listOf(FIRST, SECOND).map { coreRow(it, OnchainBroadcastState.DROPPED) }
        assertEquals(OnchainBroadcastStatus.Dropped, status(FIRST, SECOND))

        // A dropped record whose transaction is listed again is not dropped.
        wallet.rows = listOf(coreRow(FIRST, OnchainBroadcastState.DROPPED))
        wallet.listed = listOf(coreTx(FIRST))
        assertEquals(OnchainBroadcastStatus.Unknown, status(FIRST))
    }

    @Test
    fun `transactions the wallet has never heard of are unlisted, never dropped`() = test {
        assertEquals(OnchainBroadcastStatus.Unlisted, status(FIRST))
        assertEquals(OnchainBroadcastStatus.Unlisted, status(FIRST, SECOND))
        assertEquals(OnchainBroadcastStatus.Unlisted, status())

        // One dropped and one the wallet does not know: not all are known to be gone.
        wallet.rows = listOf(coreRow(FIRST, OnchainBroadcastState.DROPPED))
        assertEquals(OnchainBroadcastStatus.Unlisted, status(FIRST, SECOND))
    }

    @Test
    fun `a cancel is allowed only when no transaction is live and the coins' parents are listed`() = test {
        val attempt = attempt(listOf(FIRST, SECOND))
        wallet.listed = listOf(coreTx(COIN.txid, height = 90u))
        assertTrue(sut.candidatesNeverReachedNetwork(wallet, attempt))

        wallet.rows = listOf(coreRow(FIRST, OnchainBroadcastState.DROPPED))
        assertTrue(sut.candidatesNeverReachedNetwork(wallet, attempt))

        wallet.rows = listOf(coreRow(SECOND, OnchainBroadcastState.UNKNOWN))
        assertFalse(sut.candidatesNeverReachedNetwork(wallet, attempt))

        wallet.rows = listOf(coreRow("ee".repeat(32), OnchainBroadcastState.ACCEPTED, replaces = SECOND))
        assertFalse(sut.candidatesNeverReachedNetwork(wallet, attempt))

        wallet.rows = emptyList()
        wallet.listed = listOf(coreTx(COIN.txid, height = 90u), coreTx(FIRST))
        assertFalse(sut.candidatesNeverReachedNetwork(wallet, attempt))

        // Without the coins' parents the wallet's view is not complete enough to tell.
        wallet.listed = emptyList()
        assertFalse(sut.candidatesNeverReachedNetwork(wallet, attempt))
        assertFalse(sut.candidatesNeverReachedNetwork(wallet, attempt.copy(originalInputs = null)))
    }

    // endregion

    // region the confirmed spender

    private fun stored(txid: String, spends: OnchainOutpoint, vararg outputs: Pair<String?, ULong>) {
        storedDetails[txid] = OnchainStoredTransaction(
            inputs = listOf(spends),
            outputs = outputs.map { OnchainSpender.Output(it.first, it.second) },
        )
    }

    @Test
    fun `coins that are all still spendable have no spender and nothing is read`() = test {
        wallet.spendable = listOf(COIN)
        wallet.listed = listOf(coreTx(COIN.txid, height = 90u), coreTx(FOREIGN, height = 95u))
        stored(FOREIGN, COIN, ADDRESS to 1_000uL)

        assertNull(sut.confirmedSpender(wallet, listOf(COIN), emptyList()))
        assertEquals(0, wallet.listReads)
        assertTrue(storedReads.isEmpty())
    }

    @Test
    fun `a confirmed transaction that spends a coin is named with what it pays`() = test {
        wallet.listed = listOf(coreTx(COIN.txid, height = 90u), coreTx(FOREIGN, height = 95u, feeSats = 300uL))
        stored(FOREIGN, COIN, "BCRT1QRECIPIENT" to 400uL, ADDRESS to 500uL, "bcrt1qchange" to 50uL)

        val spender = requireNotNull(sut.confirmedSpender(wallet, listOf(COIN), listOf(FIRST)))

        assertEquals(FOREIGN, spender.txid)
        assertEquals(300uL, spender.feeSats)
        // Bech32 is the same address in either case.
        assertEquals(900uL, spender.paidSats(ADDRESS))
        assertNull(spender.paidSats("bcrt1qother"))
        assertNull(OnchainSpender(FOREIGN, null, listOf(OnchainSpender.Output("3Abc", 1uL))).paidSats("3abc"))
    }

    @Test
    fun `the attempt's own transactions, unconfirmed ones and other coins' spenders are never named`() = test {
        wallet.listed = listOf(
            coreTx(COIN.txid, height = 90u),
            coreTx(FIRST, height = 95u),
            coreTx(SECOND),
            coreTx(FOREIGN, height = 96u),
        )
        stored(FIRST, COIN, ADDRESS to 1_000uL)
        stored(SECOND, COIN, ADDRESS to 1_000uL)
        stored(FOREIGN, OTHER_COIN, ADDRESS to 1_000uL)

        assertNull(sut.confirmedSpender(wallet, listOf(COIN), listOf(FIRST.uppercase())))
        assertEquals(listOf(COIN.txid, FOREIGN), storedReads.sorted())
    }

    @Test
    fun `the search is bounded by the coin's own block and remembers what it read`() = test {
        val below = "aa".repeat(32)
        val unrelated = "bb".repeat(32)
        wallet.listed =
            listOf(coreTx(COIN.txid, height = 90u), coreTx(below, height = 89u), coreTx(unrelated, height = 91u))
        stored(below, COIN, ADDRESS to 1_000uL)
        stored(unrelated, OTHER_COIN, ADDRESS to 1_000uL)
        stored(COIN.txid, OTHER_COIN, "bcrt1qmine" to 1_000uL)

        assertNull(sut.confirmedSpender(wallet, listOf(COIN), emptyList()))
        // A transaction in a block below the coin's own cannot spend it and is never read.
        assertFalse(below in storedReads)
        assertEquals(setOf(COIN.txid, unrelated), storedReads.toSet())

        storedReads.clear()
        wallet.listed = wallet.listed + coreTx(FOREIGN, height = 99u)
        stored(FOREIGN, COIN, "bcrt1qelsewhere" to 900uL)
        val spender = requireNotNull(sut.confirmedSpender(wallet, listOf(COIN), emptyList()))
        assertEquals(FOREIGN, spender.txid)
        // Only the new transaction is read.
        assertEquals(listOf(FOREIGN), storedReads)

        // Other coins start a new search.
        storedReads.clear()
        wallet.listed = listOf(coreTx(OTHER_COIN.txid, height = 90u), coreTx(unrelated, height = 91u))
        assertEquals(unrelated, sut.confirmedSpender(wallet, listOf(OTHER_COIN), emptyList())?.txid)
    }

    @Test
    fun `a coin whose own block is not known is searched without a bound`() = test {
        val old = "aa".repeat(32)
        // The coin's own transaction is not listed at all, or listed without a height.
        for (parent in listOf(emptyList(), listOf(coreTx(COIN.txid)))) {
            storedReads.clear()
            wallet.listed = parent + listOf(coreTx(old, height = 1u), coreTx(FOREIGN, height = 95u))
            stored(old, OTHER_COIN, ADDRESS to 1_000uL)
            stored(FOREIGN, COIN, ADDRESS to 1_000uL)
            assertEquals(FOREIGN, sut.confirmedSpender(wallet, listOf(COIN), emptyList())?.txid)
            assertEquals(listOf(FOREIGN), storedReads)
            wallet.listed = parent + listOf(coreTx(old, height = 1u))
            assertEquals(old, sut.confirmedSpender(wallet, listOf(OTHER_COIN), emptyList())?.txid)
        }
    }

    @Test
    fun `a transaction that cannot be read names nothing and is read again later`() = test {
        wallet.listed = listOf(coreTx(COIN.txid, height = 90u), coreTx(FOREIGN, height = 95u))
        storedDetails.clear()
        assertNull(sut.confirmedSpender(wallet, listOf(COIN), emptyList()))
        // Not remembered as unrelated: it is read again once its details are stored.
        stored(FOREIGN, COIN, ADDRESS to 1_000uL)
        assertEquals(FOREIGN, sut.confirmedSpender(wallet, listOf(COIN), emptyList())?.txid)
        assertNull(sut.confirmedSpender(wallet, emptyList(), emptyList()))
    }

    // endregion

    // region boosts

    /** Both versions share [COIN]; [OTHER_COIN] is missing, and the wallet knows none of the versions. */
    private fun givenOtherCoinMissing() {
        wallet.rows = emptyList()
        wallet.listed = listOf(coreTx(COIN.txid, height = 1u))
        wallet.spendable = listOf(COIN)
    }

    @Test
    fun `the coins that are left can cancel a payment the wallet knows nothing of`() = test {
        givenOtherCoinMissing()
        assertEquals(setOf(OTHER_COIN), sut.missingCoins(wallet, attemptOfTwoCoins()))

        wallet.sendAll = { _, kwu, _ -> cancelAt(kwu, inputs = listOf(COIN)) }
        val cancel = sut.prepareCancel(open, attemptOfTwoCoins(), onlyRemaining = true) { OWN }
        assertEquals(listOf(COIN), cancel.receipt.inputs)
        assertTrue(wallet.built.all { it.endsWith(" 1") }, "names only the coin that is left: ${wallet.built}")
    }

    @Test
    fun `a payment that could confirm beside the cancel, or that may come back by itself, is not cancelled`() = test {
        val attempt = attemptOfTwoCoins()
        suspend fun assertNone(attempt: OnchainSendAttempt, name: String) =
            assertNull(sut.missingCoins(wallet, attempt), name)

        givenOtherCoinMissing()
        assertNone(attempt.copy(restoredFromBackup = true), "restored")
        assertNone(attempt.copy(candidateInputs = mapOf(FIRST to listOf(COIN, OTHER_COIN))), "unknown coins")
        val elsewhere = mapOf(FIRST to listOf(COIN, OTHER_COIN), SECOND to listOf(OTHER_COIN))
        assertNone(attempt.copy(candidateInputs = elsewhere), "shares no coin with the second version")

        wallet.spendable = emptyList()
        assertNone(attempt, "no coin left")
        wallet.spendable = listOf(COIN, OTHER_COIN)
        assertNone(attempt, "no coin missing")

        for (state in OnchainBroadcastState.entries) {
            givenOtherCoinMissing()
            wallet.rows = listOf(coreRow(SECOND, state))
            assertNone(attempt, "a version is $state")
        }
        givenOtherCoinMissing()
        wallet.listed += coreTx(SECOND)
        assertNone(attempt, "a version is listed")

        // Another payment of this wallet spends the coin, or one whose coins cannot be read
        givenOtherCoinMissing()
        wallet.listed += coreTx(FOREIGN)
        assertNone(attempt, "unread")
        storedDetails[FOREIGN] = OnchainStoredTransaction(listOf(OTHER_COIN), emptyList())
        assertNone(attempt, "held")
        storedDetails[FOREIGN] = OnchainStoredTransaction(listOf(OnchainOutpoint("44".repeat(32), 0u)), emptyList())
        assertEquals(setOf(OTHER_COIN), sut.missingCoins(wallet, attempt))
    }

    @Test
    fun `a cancel with the coins that are left is refused when one is left out or it pays too little`() = test {
        val third = OnchainOutpoint("33".repeat(32), 0u)
        val attempt = attemptOfTwoCoins().copy(originalInputs = listOf(COIN, OTHER_COIN, third))
        givenOtherCoinMissing()
        wallet.spendable = listOf(COIN, third)
        // Of the two that are left the wallet leaves out the one the versions share
        wallet.sendAll = { _, kwu, _ -> cancelAt(kwu, inputs = listOf(third)) }
        assertFailsWith<OnchainSendAbandonRefusedError> { sut.prepareCancel(open, attempt, true) { OWN } }

        // No lower rate is tried when these coins cannot outbid
        wallet.sendAll = { _, _, _ -> throw OnchainWalletException.UneconomicalOutputs() }
        wallet.built.clear()
        assertFailsWith<OnchainWalletException.UneconomicalOutputs> { sut.prepareCancel(open, attempt, true) { OWN } }
        assertTrue(wallet.built.all { it.split(" ")[2].toULong() > 750uL }, "${wallet.built}")
    }

    /** The payment's coin is missing, and [FOREIGN] spent the coin of the transaction that paid it, [depth] deep. */
    private fun givenParentLost(depth: UInt = 6u) {
        wallet.rows = emptyList()
        wallet.spendable = listOf(OTHER_COIN)
        wallet.listed = listOf(coreTx(FOREIGN, height = wallet.tipHeight - depth + 1u))
        val spentByBoth = OnchainOutpoint("55".repeat(32), 3u)
        storedDetails[COIN.txid] = OnchainStoredTransaction(listOf(spentByBoth), emptyList())
        storedDetails[FOREIGN] = OnchainStoredTransaction(listOf(spentByBoth), emptyList())
    }

    @Test
    fun `a coin is gone once the transaction that replaced its parent is six blocks deep`() = test {
        givenParentLost()
        assertTrue(sut.isCoinGone(wallet, attempt()))

        givenParentLost(depth = 5u)
        assertFalse(sut.isCoinGone(wallet, attempt()))

        // A height that is not told, and one of a tip that changed while it was read
        givenParentLost()
        wallet.listed = listOf(coreTx(FOREIGN, height = 1u).copy(confirmationHeight = null))
        assertFalse(sut.isCoinGone(wallet, attempt()))
        givenParentLost()
        var reads = 0
        wallet.tipHash = { "tip ${reads++}" }
        assertFalse(sut.isCoinGone(wallet, attempt()))
    }

    @Test
    fun `a coin whose parent can still confirm, or that nothing tells about, is not gone`() = test {
        // The parent itself is confirmed: its own confirmation is no other spender
        givenParentLost()
        wallet.listed = listOf(coreTx(COIN.txid, height = 1u))
        assertFalse(sut.isCoinGone(wallet, attempt()))

        givenParentLost()
        storedDetails -= COIN.txid
        assertFalse(sut.isCoinGone(wallet, attempt()))

        givenParentLost()
        wallet.spendable = listOf(COIN)
        assertFalse(sut.isCoinGone(wallet, attempt()))

        givenParentLost()
        wallet.rows = listOf(coreRow(FIRST, OnchainBroadcastState.UNKNOWN))
        assertFalse(sut.isCoinGone(wallet, attempt()))
    }

    @Test
    fun `a coin that is gone ends the attempt only when every version spends it`() = test {
        givenParentLost()
        // Both versions spend the coin, the first another one too
        assertTrue(sut.isCoinGone(wallet, attemptOfTwoCoins()))

        // Another phone can have made a version without it
        assertFalse(sut.isCoinGone(wallet, attemptOfTwoCoins().copy(restoredFromBackup = true)))

        val second = mapOf(FIRST to listOf(COIN, OTHER_COIN), SECOND to listOf(OTHER_COIN))
        assertFalse(sut.isCoinGone(wallet, attemptOfTwoCoins().copy(candidateInputs = second)))
        assertFalse(sut.isCoinGone(wallet, attemptOfTwoCoins().copy(candidateInputs = second - SECOND)))

        // One that bitkit-core made and the journal does not know
        wallet.rows = listOf(coreRow(THIRD, OnchainBroadcastState.DROPPED, replaces = FIRST))
        assertFalse(sut.isCoinGone(wallet, attemptOfTwoCoins()))
        storedDetails[THIRD] = OnchainStoredTransaction(listOf(COIN), emptyList())
        assertTrue(sut.isCoinGone(wallet, attemptOfTwoCoins()))
    }

    @Test
    fun `a boost whose outcome cannot be told is unknown with its txid`() = test {
        wallet.rows = listOf(coreRow(SECOND, OnchainBroadcastState.UNKNOWN))
        val lost = prepared(txid = SECOND, feeSats = 300uL) { throw OnchainWalletException.Connection("lost") }

        val outcome = sut.broadcastNow(sut.wrap(open, lost, ADDRESS, deadline = null))

        assertEquals(OnchainSendOutcome.Unknown(SECOND, 300uL), outcome)
        verify(lost, never()).cancel()
    }

    @Test
    fun `a boost that sent nothing fails with the wallet's error and frees its coins`() = test {
        val failure = OnchainWalletException.Connection("refused")
        val unsent = prepared(txid = SECOND) { throw failure }

        val error = runCatching { sut.broadcastNow(sut.wrap(open, unsent, ADDRESS, deadline = null)) }.exceptionOrNull()

        assertSame(failure, error)
        verify(unsent).cancel()
        val accepted = sut.broadcastNow(sut.wrap(open, prepared(txid = SECOND), ADDRESS, deadline = null))
        assertEquals(OnchainSendOutcome.Accepted(SECOND, feeSats = 141uL), accepted)
    }

    @Test
    fun `a child transaction's record links the received payments it pays for`() = test {
        val child = "c1".repeat(32)
        val unreadable = "c2".repeat(32)
        val mixed = "c3".repeat(32)
        val dropped = "c4".repeat(32)
        wallet.rows = listOf(
            coreRow(child.uppercase(), OnchainBroadcastState.ACCEPTED, kind = OnchainBroadcastKind.CPFP),
            coreRow(unreadable, OnchainBroadcastState.UNKNOWN, kind = OnchainBroadcastKind.CPFP),
            coreRow(mixed, OnchainBroadcastState.ACCEPTED, kind = OnchainBroadcastKind.CPFP),
            coreRow(dropped, OnchainBroadcastState.DROPPED, kind = OnchainBroadcastKind.CPFP),
            coreRow(SECOND, OnchainBroadcastState.ACCEPTED, kind = OnchainBroadcastKind.SEND),
        )
        storedDetails[child] = OnchainStoredTransaction(
            inputs = listOf(COIN, OnchainOutpoint(COIN.txid, 1u)),
            outputs = emptyList(),
        )
        storedDetails[dropped] = OnchainStoredTransaction(inputs = listOf(OTHER_COIN), outputs = emptyList())
        // bitkit-core builds a child from one parent's outputs: one with inputs of several is linked to none.
        storedDetails[mixed] = OnchainStoredTransaction(inputs = listOf(COIN, OTHER_COIN), outputs = emptyList())
        stored(SECOND, COIN)

        assertEquals(
            OnchainCpfpLinks(live = listOf(COIN.txid to child), dropped = listOf(OTHER_COIN.txid to dropped)),
            sut.cpfpLinks(wallet),
        )
    }

    // endregion
}
