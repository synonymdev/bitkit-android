package to.bitkit.repositories

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.runSuspendCatching
import to.bitkit.utils.AppError
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Instant

/** Rust converts sat/vB to sat/kwu by multiplying by 250; validate before the unchecked FFI factory. */
object OnchainRecoveryFeeRate {
    // Match the normal custom-fee field and iOS ceiling.
    const val maximum: ULong = 999uL

    fun isValid(rate: ULong): Boolean = rate > 0uL && rate <= maximum

    fun parse(input: String): ULong? = input.toULongOrNull()?.takeIf(::isValid)
}

/** The prepared native handle refused this invocation before calling native broadcast. */
internal class PreparedOnchainSendRefused(cause: Throwable) : AppError(cause)

/** One native prepared transaction; its direct submission is cached even if it fails. */
class PreparedOnchainSend(
    val receipt: OnchainPreparedReceipt,
    private val isCurrent: () -> Boolean = { true },
    private val discard: () -> Unit = {},
    private val submit: suspend (beforeDispatch: suspend () -> Unit) -> OnchainSendOutcome,
) {
    private val mutex = Mutex()
    private var result: Result<OnchainSendOutcome>? = null
    private val isReleased = AtomicBoolean(false)

    /** Whether the node and wallet that signed this transaction can still submit it. */
    val isUsable: Boolean get() = !isReleased.get() && isCurrent()

    /** Drops the native transaction of a send that was never submitted, while its node can still cancel it. */
    fun release() {
        if (isReleased.compareAndSet(false, true)) discard()
    }

    /** Runs [block], what comes before this send is submitted, and drops the send when that fails. */
    internal inline fun <T> orRelease(block: () -> T): T {
        var isDone = false
        try {
            return block().also { isDone = true }
        } finally {
            // Its change address is free again now, not when its handle is collected.
            if (!isDone) release()
        }
    }

    suspend fun broadcast(beforeDispatch: suspend () -> Unit = {}): OnchainSendOutcome = withContext(NonCancellable) {
        mutex.withLock {
            if (isReleased.get()) throw PreparedOnchainSendRefused(OnchainSendReviewInterruptedError())
            val cached = result ?: runSuspendCatching { submit(beforeDispatch) }.also { result = it }
            cached.getOrThrow()
        }
    }
}

/** Recovery always uses the original actual recipient amount and exact inputs, including an initial Max send. */
interface OnchainPreparedSender {
    suspend fun prepareInitial(attempt: OnchainSendAttempt): PreparedOnchainSend
    suspend fun prepareRecovery(
        attempt: OnchainSendAttempt,
        feeRateSatsPerVByte: ULong,
        paymentDeadlineAt: Instant? = null
    ): PreparedOnchainSend
}

/** Thin boundary for the additive native prepare API, implemented in LightningService once matching bindings exist. */
interface OnchainPreparationProtocol {
    suspend fun prepareFixed(
        address: String,
        amountSats: ULong,
        feeRateSatsPerVByte: ULong,
        inputs: List<OnchainSendInput>?,
        walletIndex: Int,
        paymentDeadlineAt: Instant? = null,
    ): PreparedOnchainSend

    suspend fun prepareMax(
        address: String,
        retainReserves: Boolean,
        feeRateSatsPerVByte: ULong,
        walletIndex: Int,
        paymentDeadlineAt: Instant? = null,
    ): PreparedOnchainSend
}

class OnchainPreparedSenderAdapter(
    private val native: OnchainPreparationProtocol,
    private val initialInputs: List<OnchainSendInput>? = null,
) : OnchainPreparedSender {
    override suspend fun prepareInitial(attempt: OnchainSendAttempt): PreparedOnchainSend {
        val prepared = if (attempt.isMaxAmount) {
            native.prepareMax(attempt.address, true, attempt.feeRateSatsPerVByte, attempt.walletIndex)
        } else {
            native.prepareFixed(
                attempt.address,
                attempt.amountSats,
                attempt.feeRateSatsPerVByte,
                initialInputs,
                attempt.walletIndex,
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
        return native.prepareFixed(
            attempt.address,
            attempt.amountSats,
            feeRateSatsPerVByte,
            inputs,
            attempt.walletIndex,
            paymentDeadlineAt,
        )
    }
}

class OnchainSendCoordinator(
    private val store: OnchainSendAttemptStore,
    private val sender: OnchainPreparedSender,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    private val mutex = Mutex()

    suspend fun sendInitial(attempt: OnchainSendAttempt): Result<OnchainSendOutcome> = withContext(ioDispatcher) {
        runSuspendCatching {
            mutex.withLock {
                val original = store.current()
                if (original?.attemptId != attempt.attemptId || original.walletId != attempt.walletId) {
                    throw OnchainSendBlockedError(original)
                }
                if (original.hasPositiveEvidence || original.candidateTxids.isNotEmpty()) {
                    throw OnchainSendBlockedError(original)
                }
                val prepared = sender.prepareInitial(original)
                store.retainPreparedReceipt(
                    original.attemptId,
                    original.walletIndex,
                    prepared.receipt.copy(feeRateSatsPerVByte = original.feeRateSatsPerVByte),
                    isRecovery = false,
                )
                submit(original, prepared)
            }
        }
    }

    /** Tells [onAccepted] of an accepted send, with its txid, before this returns. */
    suspend fun retryOriginal(
        attemptId: String,
        walletId: String,
        feeRateSatsPerVByte: ULong,
        recheckBeforeSubmission: suspend () -> Unit = {},
        approvePrepared: suspend (OnchainPreparedReceipt) -> Unit = {},
        onAccepted: (String, OnchainSendAttempt) -> Unit = { _, _ -> },
        authorizeOriginal: suspend (OnchainSendAttempt) -> Unit,
    ): Result<OnchainSendOutcome> = withContext(ioDispatcher) {
        val result = runSuspendCatching {
            mutex.withLock {
                val attempt = store.current()
                if (attempt?.attemptId != attemptId || attempt.walletId != walletId) {
                    throw OnchainSendBlockedError(attempt)
                }
                if (attempt.hasPositiveEvidence) {
                    return@withLock OnchainSendOutcome.Accepted(requireNotNull(attempt.txid))
                        .also { onAccepted(it.txid, attempt) }
                }
                if (!attempt.isUnresolved || attempt.originalInputs.isNullOrEmpty() ||
                    attempt.candidateTxids.isEmpty()
                ) {
                    throw OnchainSendBlockedError(attempt)
                }
                require(OnchainRecoveryFeeRate.isValid(feeRateSatsPerVByte))
                val prepared = sender.prepareRecovery(attempt, feeRateSatsPerVByte)
                val retained = prepared.orRelease {
                    approvePrepared(prepared.receipt.copy(feeRateSatsPerVByte = feeRateSatsPerVByte))
                    store.retainPreparedReceipt(
                        attempt.attemptId,
                        attempt.walletIndex,
                        prepared.receipt.copy(feeRateSatsPerVByte = feeRateSatsPerVByte),
                        isRecovery = true,
                    ).also {
                        try {
                            authorizeOriginal(it)
                        } catch (error: Throwable) {
                            store.discardUnsubmittedRetryCandidate(attempt, prepared.receipt.txid)
                            throw error
                        }
                    }
                }
                // What comes of its broadcast is saved and told though the caller leaves meanwhile.
                withContext(NonCancellable) {
                    submit(retained, prepared, attempt, recheckBeforeSubmission).also {
                        if (it is OnchainSendOutcome.Accepted) onAccepted(it.txid, retained)
                    }
                }
            }
        }
        if (result.isFailure) {
            val winner = runSuspendCatching {
                if (result.exceptionOrNull() is OnchainSendPendingError) {
                    store.currentDurable()
                } else {
                    store.current()
                }
            }.getOrNull()
            if (winner?.attemptId == attemptId && winner.walletId == walletId && winner.hasPositiveEvidence) {
                val accepted = OnchainSendOutcome.Accepted(requireNotNull(winner.txid))
                onAccepted(accepted.txid, winner)
                return@withContext Result.success(accepted)
            }
        }
        result
    }

    private suspend fun submit(
        attempt: OnchainSendAttempt,
        prepared: PreparedOnchainSend,
        recoveryOriginal: OnchainSendAttempt? = null,
        recheckBeforeSubmission: suspend () -> Unit = {},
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
                    // Saving and the wait for the node's queue suspend, so the caller is asked once more, last.
                    recheckBeforeSubmission()
                    nativeDispatchEntered = true
                }
            }
        }.getOrElse { error ->
            if (!nativeDispatchEntered && recoveryOriginal != null) {
                prepared.release()
                store.discardUnsubmittedRetryCandidate(recoveryOriginal, prepared.receipt.txid)
            }
            val winner = runSuspendCatching { store.current() }.getOrNull()
            if (winner?.attemptId == attempt.attemptId && winner.walletId == attempt.walletId &&
                winner.hasPositiveEvidence
            ) {
                return OnchainSendOutcome.Accepted(requireNotNull(winner.txid))
            }
            throw OnchainSendPendingError(error, prepared.receipt.txid)
        }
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
