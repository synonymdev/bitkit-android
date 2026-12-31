package to.bitkit.repositories

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.runSuspendCatching
import to.bitkit.onchain.OnchainBroadcastStatus
import to.bitkit.onchain.OnchainError
import to.bitkit.onchain.OnchainHandedOn
import to.bitkit.onchain.OnchainOutpoint
import to.bitkit.onchain.OnchainPreparedReceipt
import to.bitkit.onchain.OnchainReplacement
import to.bitkit.onchain.OnchainSendOutcome
import to.bitkit.onchain.OnchainSendWallet
import to.bitkit.onchain.OnchainSpender
import to.bitkit.onchain.OnchainTxidFollower
import to.bitkit.onchain.PreparedOnchainSend
import to.bitkit.onchain.PreparedOnchainSendRefused
import kotlin.time.Instant

/** Rust converts sat/vB to sat/kwu by multiplying by 250; validate before the unchecked FFI factory. */
object OnchainRecoveryFeeRate {
    // Match the normal custom-fee field and iOS ceiling.
    const val maximum: ULong = 999uL

    fun isValid(rate: ULong): Boolean = rate > 0uL && rate <= maximum

    fun parse(input: String): ULong? = input.toULongOrNull()?.takeIf(::isValid)
}

/** Recovery pays the same recipient, never more than the newest version, and shares a coin with every version. */
interface OnchainPreparedSender {
    suspend fun prepareInitial(attempt: OnchainSendAttempt): PreparedOnchainSend
    suspend fun prepareRecovery(
        attempt: OnchainSendAttempt,
        feeRateSatsPerVByte: ULong,
        paymentDeadlineAt: Instant? = null
    ): PreparedOnchainSend
}

/** Prepares through the wallet behind the journal. */
class OnchainPreparedSenderAdapter(
    private val wallet: OnchainSendWallet,
    private val initialInputs: List<OnchainOutpoint>? = null,
) : OnchainPreparedSender {
    override suspend fun prepareInitial(attempt: OnchainSendAttempt): PreparedOnchainSend {
        val prepared = if (attempt.isMaxAmount) {
            wallet.prepareSendAll(attempt.address, attempt.feeRateSatsPerVByte, null, attempt.walletIndex, null)
        } else {
            wallet.prepareSend(
                attempt.address,
                attempt.amountSats,
                attempt.feeRateSatsPerVByte,
                initialInputs,
                attempt.walletIndex,
                null,
            )
        }
        if (!attempt.isMaxAmount && initialInputs != null) {
            require(initialInputs.isNotEmpty() && initialInputs.distinct().size == initialInputs.size)
            require(prepared.receipt.inputs.toSet() == initialInputs.toSet())
        }
        return prepared
    }

    override suspend fun prepareRecovery(
        attempt: OnchainSendAttempt,
        feeRateSatsPerVByte: ULong,
        paymentDeadlineAt: Instant?,
    ): PreparedOnchainSend {
        val inputs = requireNotNull(attempt.originalInputs)
        require(inputs.isNotEmpty() && inputs.distinct().size == inputs.size)
        return wallet.prepareRetry(attempt, feeRateSatsPerVByte, paymentDeadlineAt)
    }
}

class OnchainSendCoordinator(
    private val store: OnchainSendAttemptStore,
    private val sender: OnchainPreparedSender,
    private val wallet: OnchainSendWallet,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val isCatchingUp: () -> Boolean = { false },
) {
    private val mutex = Mutex()

    /**
     * Asks the wallet what became of the attempt's transactions and writes what it tells. Returns the attempt as
     * it stands afterwards, or null when there is none.
     * - A transaction the wallet names as the payment makes the attempt accepted, with its fee. One the journal did
     *   not know joins its candidates.
     * - A confirmed transaction that is none of the attempt's, spends one of its coins and pays its address is the
     *   payment, with the value it really pays. One that does not pay the address ends nothing here.
     * - A record without an outcome turns a pending attempt into an unknown one.
     * It never removes an attempt and never concludes that nothing was sent. While a send, a retry or a cancel of
     * this process works on the attempt it writes nothing: that operation records its own outcome.
     * While the wallet catches up it writes nothing either: a wallet that has not looked at its addresses yet does not
     * list a payment that is on the network.
     */
    suspend fun settle(): OnchainSendAttempt? = withContext(ioDispatcher) {
        if (OnchainSendWork.isRunning) return@withContext null
        val attempt = store.current() ?: return@withContext null
        if (isCatchingUp()) return@withContext attempt
        // An attempt of a released version may name its transaction without listing it.
        val txids = attempt.candidateTxids.ifEmpty { listOfNotNull(attempt.txid) }
        if (!attempt.isUnresolved || txids.isEmpty()) return@withContext attempt
        val status = runSuspendCatching { wallet.broadcastStatus(txids) }
            .getOrElse { return@withContext attempt }
        when (status) {
            // A cancel is out too, and either can win until one is in a block
            is OnchainBroadcastStatus.Accepted -> if (!status.isConfirmed && isReleaseWaiting(attempt)) {
                attempt
            } else {
                store.settleAccepted(attempt, status.txid, status.feeSats) ?: store.current()
            }

            OnchainBroadcastStatus.Unknown,
            OnchainBroadcastStatus.Dropped -> settleSpender(store.settleUnknown(attempt) ?: attempt)

            OnchainBroadcastStatus.Unlisted -> settleSpender(attempt)
        }
    }

    // One that cannot be read counts as out
    private suspend fun isReleaseWaiting(attempt: OnchainSendAttempt): Boolean =
        runSuspendCatching { wallet.isReleaseWaiting(attempt) }.getOrDefault(true)

    private suspend fun settleSpender(attempt: OnchainSendAttempt): OnchainSendAttempt? {
        val spender = confirmedSpender(attempt) ?: return attempt
        val paidSats = spender.paidSats(attempt.address)?.takeIf { it > 0uL } ?: return attempt
        return store.settleAccepted(attempt, spender.txid, spender.feeSats, paidSats) ?: store.current()
    }

    /**
     * The confirmed transaction, none of the attempt's own and not its cancel, that spent one of its coins. Null
     * when none can be named: a coin that is only missing from the spendable coins proves nothing. A cancel that
     * waits for its block is named: that block is what it waits for.
     */
    suspend fun confirmedSpender(attempt: OnchainSendAttempt): OnchainSpender? {
        val coins = attempt.originalInputs.orEmpty()
        if (coins.isEmpty()) return null
        return runSuspendCatching {
            val release = attempt.releaseTxid.takeUnless { attempt.releaseWaitsForBlock }
            wallet.confirmedSpender(coins, attempt.candidateTxids + listOfNotNull(release))
        }.getOrNull()
    }

    suspend fun sendInitial(attempt: OnchainSendAttempt): Result<OnchainSendOutcome> = withContext(ioDispatcher) {
        runSuspendCatching {
            mutex.withLock {
                OnchainSendWork.run { sendInitialLocked(attempt) }
            }
        }
    }

    private suspend fun sendInitialLocked(attempt: OnchainSendAttempt): OnchainSendOutcome {
        val original = store.current()
        if (original?.attemptId != attempt.attemptId || original.walletId != attempt.walletId) {
            throw OnchainSendBlockedError(original)
        }
        if (original.hasPositiveEvidence || original.candidateTxids.isNotEmpty()) {
            throw OnchainSendBlockedError(original)
        }
        val prepared = sender.prepareInitial(original)
        try {
            store.retainPreparedReceipt(
                original.attemptId,
                original.walletIndex,
                prepared.receipt.copy(feeRateSatsPerVByte = original.feeRateSatsPerVByte),
                isRecovery = false,
            )
            return submit(original, prepared)
        } finally {
            prepared.release()
        }
    }

    /**
     * The lowest whole rate in sat/vB the wallet names when it refuses a retry of [attempt] at [feeRateSatsPerVByte]
     * for paying too little, else null. Only the wallet knows it: it counts the fee and the size of every version, so
     * 1 sat/vB more than the last rate can be too little. The retry is built to ask and freed again, and nothing is
     * written or sent. While another call works on the attempt nothing is asked.
     */
    suspend fun namedRetryFeeRate(attempt: OnchainSendAttempt, feeRateSatsPerVByte: ULong): ULong? =
        withContext(ioDispatcher + NonCancellable) {
            if (!mutex.tryLock()) return@withContext null
            try {
                val current = store.current()
                if (current?.attemptId != attempt.attemptId || !current.isUnresolved) return@withContext null
                val refusal = runSuspendCatching {
                    sender.prepareRecovery(current, feeRateSatsPerVByte, paymentDeadlineAt = null).releaseAndWait()
                }.exceptionOrNull()
                when (val error = refusal?.let { OnchainError.of(it) }) {
                    is OnchainError.ReplacementFeeTooLow -> error.minSatsPerVByte
                    is OnchainError.FeeRateTooLow -> error.minSatsPerVByte
                    else -> null
                }
            } finally {
                mutex.unlock()
            }
        }

    suspend fun retryOriginal(
        attemptId: String,
        walletId: String,
        feeRateSatsPerVByte: ULong,
        paymentDeadlineAt: Instant? = null,
        mayPayLess: Boolean = false,
        approvePrepared: suspend (OnchainPreparedReceipt) -> Unit = {},
        follower: OnchainTxidFollower? = null,
        authorizeOriginal: suspend (OnchainSendAttempt) -> Unit,
    ): Result<OnchainSendOutcome> = withContext(ioDispatcher) {
        val result = runSuspendCatching {
            mutex.withLock {
                // Read before the retry counts as work on the attempt: a payment the wallet already holds is
                // settled, and then nothing is built.
                runSuspendCatching { settle() }
                OnchainSendWork.run {
                    retryLocked(
                        attemptId,
                        walletId,
                        feeRateSatsPerVByte,
                        paymentDeadlineAt,
                        mayPayLess,
                        approvePrepared,
                        follower,
                        authorizeOriginal,
                    )
                }
            }
        }
        // What the wallet told while the retry ran was not written, so it is read once the retry has ended: after
        // an outcome that is not known, and before an error is shown for coins that changed.
        val isUnknown = result.getOrNull() is OnchainSendOutcome.Unknown
        if (result.isFailure || isUnknown) runSuspendCatching { settle() }
        if (result.isFailure || isUnknown) {
            val winner = runSuspendCatching {
                if (result.exceptionOrNull() is OnchainSendPendingError) {
                    store.currentDurable()
                } else {
                    store.current()
                }
            }.getOrNull()
            if (winner?.attemptId == attemptId && winner.walletId == walletId && winner.hasPositiveEvidence) {
                return@withContext Result.success(OnchainSendOutcome.Accepted(requireNotNull(winner.txid)))
            }
        }
        result
    }

    private suspend fun retryLocked(
        attemptId: String,
        walletId: String,
        feeRateSatsPerVByte: ULong,
        paymentDeadlineAt: Instant?,
        mayPayLess: Boolean,
        approvePrepared: suspend (OnchainPreparedReceipt) -> Unit,
        follower: OnchainTxidFollower?,
        authorizeOriginal: suspend (OnchainSendAttempt) -> Unit,
    ): OnchainSendOutcome {
        val attempt = store.current()
        if (attempt?.attemptId != attemptId || attempt.walletId != walletId) {
            throw OnchainSendBlockedError(attempt)
        }
        if (attempt.hasPositiveEvidence) return OnchainSendOutcome.Accepted(requireNotNull(attempt.txid))
        if (!attempt.isUnresolved || attempt.originalInputs.isNullOrEmpty() || attempt.candidateTxids.isEmpty()) {
            throw OnchainSendBlockedError(attempt)
        }
        require(OnchainRecoveryFeeRate.isValid(feeRateSatsPerVByte))
        // The sender reads from the attempt whether its amount is fixed
        val asked = if (mayPayLess || attempt.hasFixedAmount) attempt else attempt.copy(isAmountFixed = true)
        val prepared = sender.prepareRecovery(asked, feeRateSatsPerVByte, paymentDeadlineAt)
        try {
            val newestAmount = attempt.newestAmountSats
            approvePrepared(
                prepared.receipt.copy(
                    feeRateSatsPerVByte = feeRateSatsPerVByte,
                    insteadOfSats = newestAmount?.takeIf { it != prepared.receipt.amountSats },
                    isAmountUnchecked = newestAmount == null,
                )
            )
            // The approval can take long. A payment the wallet holds by now is not paid again: the retry ends
            // here, and the settle after it records that payment.
            if (isPaidByNow(attempt)) throw OnchainSendBlockedError(attempt)
            val retained = store.retainPreparedReceipt(
                attempt.attemptId,
                attempt.walletIndex,
                prepared.receipt.copy(feeRateSatsPerVByte = feeRateSatsPerVByte),
                isRecovery = true,
            )
            suspend fun <T> orDiscard(block: suspend () -> T): T = try {
                block()
            } catch (error: Throwable) {
                store.discardUnsubmittedRetryCandidate(attempt, prepared.receipt.txid)
                throw error
            }
            orDiscard { authorizeOriginal(retained) }
            // Also when the user leaves meanwhile, what follows the payment is told how its replacement ended, and the
            // journal keeps the outcome. The hand-on and the wallet's broadcast each end by a time limit of their own.
            return withContext(NonCancellable) {
                val handedOn = orDiscard { handOn(attempt, prepared.receipt.txid, follower) }
                submit(retained, prepared, recoveryOriginal = attempt, handedOn = handedOn)
            }
        } finally {
            // Frees the coins on every exit that sent nothing. It does nothing once the transaction was handed over.
            prepared.release()
        }
    }

    /** Last before the broadcast. The same transaction sent again is followed already. */
    private suspend fun handOn(
        attempt: OnchainSendAttempt,
        txid: String,
        follower: OnchainTxidFollower?,
    ): OnchainHandedOn {
        if (follower == null || attempt.candidateTxids.any { it.equals(txid, ignoreCase = true) }) {
            return OnchainHandedOn.Nothing
        }
        return follower.handOn(
            OnchainReplacement(
                txid = txid.lowercase(),
                earlierTxids = attempt.candidateTxids,
                address = attempt.address,
                walletIndex = attempt.walletIndex,
                mayFundSpending = attempt.isSparkFunding,
            )
        )
    }

    /** What [settle] would accept, read without a write: this runs inside the retry's own work on the attempt. */
    private suspend fun isPaidByNow(attempt: OnchainSendAttempt): Boolean {
        val status = runSuspendCatching { wallet.broadcastStatus(attempt.candidateTxids) }.getOrNull()
        if (status is OnchainBroadcastStatus.Accepted) return true
        return confirmedSpender(attempt)?.paidSats(attempt.address)?.let { it > 0uL } == true
    }

    private suspend fun submit(
        attempt: OnchainSendAttempt,
        prepared: PreparedOnchainSend,
        recoveryOriginal: OnchainSendAttempt? = null,
        handedOn: OnchainHandedOn = OnchainHandedOn.Nothing,
    ): OnchainSendOutcome {
        var nativeDispatchEntered = false
        val outcome = runSuspendCatching {
            store.broadcastPreparedCandidate(
                attempt.attemptId,
                attempt.walletIndex,
                prepared.receipt.txid,
            ) { beforeDispatch ->
                prepared.broadcast {
                    beforeDispatch()
                    nativeDispatchEntered = true
                }
            }
        }.getOrElse { error ->
            // Nothing was sent: the wallet's broadcast was not entered, or the wallet says so by this error. Only
            // the candidate this retry added goes; the attempt and every earlier candidate stay.
            val nothingSent = !nativeDispatchEntered || error is PreparedOnchainSendRefused
            if (nothingSent && recoveryOriginal != null) {
                handedOn.onNotSent()
                store.discardUnsubmittedRetryCandidate(recoveryOriginal, prepared.receipt.txid)
            }
            val winner = runSuspendCatching { store.current() }.getOrNull()
            if (winner?.attemptId == attempt.attemptId && winner.walletId == attempt.walletId &&
                winner.hasPositiveEvidence
            ) {
                return OnchainSendOutcome.Accepted(requireNotNull(winner.txid))
            }
            if (recoveryOriginal != null && error is PreparedOnchainSendRefused) {
                throw OnchainSendNotDispatchedError(error)
            }
            throw OnchainSendPendingError(error, prepared.receipt.txid)
        }
        if (outcome is OnchainSendOutcome.Rejected) handedOn.onRefused()
        val recorded = runSuspendCatching {
            store.recordOutcome(attempt.attemptId, outcome, attempt.walletIndex)
        }.getOrElse { error ->
            val winner = runSuspendCatching { store.currentDurable() }.getOrNull()
            if (winner?.attemptId == attempt.attemptId && winner.walletId == attempt.walletId &&
                winner.hasPositiveEvidence
            ) {
                return OnchainSendOutcome.Accepted(requireNotNull(winner.txid))
            }
            throw OnchainSendPendingError(error, outcome.txid)
        }
        return if (recorded.hasPositiveEvidence) {
            OnchainSendOutcome.Accepted(requireNotNull(recorded.txid))
        } else {
            outcome
        }
    }
}

/** Whether the cancel of [attempt] that waits for a block is out. One that was refused or dropped holds nothing. */
suspend fun OnchainSendWallet.isReleaseWaiting(attempt: OnchainSendAttempt): Boolean {
    val release = attempt.releaseTxid?.takeIf { attempt.isUnresolved && attempt.releaseWaitsForBlock } ?: return false
    return when (broadcastStatus(listOf(release))) {
        is OnchainBroadcastStatus.Accepted, OnchainBroadcastStatus.Unknown -> true
        OnchainBroadcastStatus.Dropped, OnchainBroadcastStatus.Unlisted -> false
    }
}
