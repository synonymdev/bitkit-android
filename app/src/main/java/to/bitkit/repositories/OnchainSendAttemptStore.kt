package to.bitkit.repositories

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import to.bitkit.data.keychain.Keychain
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.nowMillis
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.ActiveOnchainAttemptBackup
import to.bitkit.models.PaykitPaymentStateBackup
import to.bitkit.models.WalletScope
import to.bitkit.onchain.OnchainError
import to.bitkit.onchain.OnchainOutpoint
import to.bitkit.onchain.OnchainPreparedReceipt
import to.bitkit.onchain.OnchainSendOutcome
import to.bitkit.onchain.PreparedOnchainSendRefused
import to.bitkit.services.LightningService
import to.bitkit.utils.AppError
import to.bitkit.utils.ServiceError
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

@Serializable
enum class OnchainSendEvidence {
    Pending,
    Accepted,
    Rejected,
    Unknown,
    Observed,
}

@Serializable
data class OnchainTransferContext(
    val txTotalSats: ULong,
    val preTransferOnchainSats: ULong,
    val originalOrderClientBalanceSats: ULong? = null,
    val originalOrderFeeSats: ULong? = null,
)

@Serializable
data class OnchainSendAttempt(
    val walletId: String,
    val attemptId: String,
    val requestId: PaykitPaymentRequestId?,
    val orderId: String?,
    val address: String,
    val amountSats: ULong,
    val isMaxAmount: Boolean,
    val feeRateSatsPerVByte: ULong,
    val isTransfer: Boolean,
    val channelId: String?,
    val tags: List<String>,
    val evidence: OnchainSendEvidence = OnchainSendEvidence.Pending,
    val txid: String? = null,
    val refusalReason: String? = null,
    val localFollowupComplete: Boolean = false,
    val walletIndex: Int = 0,
    val transferContext: OnchainTransferContext? = null,
    val payerIdentity: String? = null,
    val originalInputs: List<OnchainOutpoint>? = null,
    val candidateTxids: List<String> = emptyList(),
    val candidateFeeRates: Map<String, ULong> = emptyMap(),
    val candidateMiningFees: Map<String, ULong> = emptyMap(),
    val backupFollowup: ActiveOnchainAttemptBackup.Followup? = null,
    val restoredFromBackup: Boolean = false,
    val preparationPending: Boolean = false,
    val verifiedWinningFeeSats: ULong? = null,
    // Write-ahead boundary: false is proof that this original prepared payment never dispatched.
    val initialDispatchAttempted: Boolean = true,
    // Set once its request was found ended, so a release cut short after its proof was removed can finish.
    val releaseApproved: Boolean = false,
    // The transaction spending the original's coins back to the wallet, saved before it is broadcast.
    val releaseTxid: String? = null,
    // The release spends only the coins that are left, while the request may still be open: the attempt stays until
    // the release or a version is in a block. Not in the backup: a restored attempt finds the release as a spender.
    val releaseWaitsForBlock: Boolean = false,
    // What the payment really pays, when it was found as a transaction the journal did not build and pays another
    // amount than asked. [amountSats] stays the asked amount: released versions compare a started proof with it.
    val paidAmountSats: ULong? = null,
    // Whether the recipient gets the asked amount or nothing. Null in an attempt that was made before this was kept.
    val isAmountFixed: Boolean? = null,
    // What each version the journal built pays and spends. Null in an attempt that was made before this was kept. In
    // one that keeps them, a version without an entry is unknown.
    val candidateAmounts: Map<String, ULong>? = null,
    val candidateInputs: Map<String, List<OnchainOutpoint>>? = null,
) {
    /**
     * What the payment pays the address: shown and stored as paid. A retry of a payment of everything can pay less than
     * asked. A proof compares with [amountSats].
     */
    val paidSats: ULong get() = paidAmountSats ?: txid?.let(::amountOf) ?: amountSats

    /**
     * What the newest version pays: the user approved it last, so the next one never pays more. Null when the journal
     * cannot tell.
     */
    val newestAmountSats: ULong?
        get() = if (candidateTxids.isEmpty()) amountSats else amountOf(candidateTxids.last())

    /**
     * Whether a version may never pay less than asked. A transfer to Spending counts as fixed: what is claimed there
     * for another amount is not known.
     */
    val hasFixedAmount: Boolean
        get() = isAmountFixed ?: !isMaxAmount || requestId != null || orderId != null || isTransfer

    /** An attempt that was made before the versions' amounts and inputs were kept. Every version pays the same then. */
    private val isWithoutVersionDetails: Boolean
        get() = candidateAmounts == null && candidateInputs == null

    /** What the version [txid] pays the address, or null when the journal cannot tell. */
    fun amountOf(txid: String): ULong? {
        val version = txid.lowercase()
        return candidateAmounts?.get(version)
            // Only a payment of everything has versions that pay less
            ?: amountSats.takeIf { (isWithoutVersionDetails || !isMaxAmount) && version in candidateTxids }
    }

    /**
     * The coins the version [txid] spends, or null when neither the journal nor [stored], the details the wallet keeps
     * of it, can tell, or when the two differ. In an attempt without version details every version spends all original
     * coins.
     */
    fun inputsOf(txid: String, stored: List<OnchainOutpoint>?): Set<OnchainOutpoint>? {
        val version = txid.lowercase()
        val kept = candidateInputs?.get(version)?.toSet()
        val told = stored?.toSet()?.takeIf { it.isNotEmpty() }
        if (kept != null && told != null && kept != told) return null
        return kept ?: told ?: originalInputs?.toSet()?.takeIf {
            isWithoutVersionDetails && version in candidateTxids
        }
    }

    /**
     * Adds what the version of [receipt] pays and spends. One that is already listed keeps what it has. The first time
     * this is kept in an older attempt its versions get the one amount they all pay, and the first its coins; what a
     * later one spends is read from the wallet.
     */
    fun withVersionOf(receipt: OnchainPreparedReceipt): OnchainSendAttempt {
        val version = receipt.txid.lowercase()
        if (version in candidateTxids) return this
        val amounts = candidateAmounts
            ?: if (isWithoutVersionDetails) candidateTxids.associateWith { amountSats } else emptyMap()
        val first = candidateTxids.firstOrNull()
        val inputs = candidateInputs
            ?: if (isWithoutVersionDetails && first != null && originalInputs != null) {
                mapOf(first to originalInputs)
            } else {
                emptyMap()
            }
        return copy(
            candidateAmounts = amounts + (version to receipt.amountSats),
            candidateInputs = inputs + (version to receipt.inputs),
        )
    }

    /**
     * A request's payment that pays less than was asked proves nothing to the payee: it is finished as an ordinary
     * send, and its started proof is left as it is.
     */
    val isPaidShort: Boolean get() = requestId != null && hasPositiveEvidence && paidSats < amountSats

    /** Finished without a proof step: no request, or a request that was paid short. */
    val finishesAsOrdinarySend: Boolean get() = requestId == null || isPaidShort

    /** The transactions the journal built: the first, and every later one, which is stored with its rate. */
    val ownCandidateTxids: List<String>
        get() = candidateTxids.filterIndexed { index, txid -> index == 0 || txid in candidateFeeRates }

    /** The payment was found as a transaction the journal did not build. */
    val hasForeignWinner: Boolean
        get() = hasPositiveEvidence && !originalInputs.isNullOrEmpty() && txid != null &&
            txid.lowercase() !in ownCandidateTxids

    /**
     * What goes into the wallet backup. A payment found as a transaction the journal did not build is written as
     * the attempt was before that: its own transactions, outcome unknown. Every version can read that, and the app
     * that restores it settles it again from its wallet.
     */
    fun forBackup(): OnchainSendAttempt {
        if (!hasForeignWinner) return this
        val own = ownCandidateTxids
        return copy(
            evidence = OnchainSendEvidence.Unknown,
            txid = own.last(),
            refusalReason = null,
            localFollowupComplete = false,
            candidateTxids = own,
            candidateMiningFees = candidateMiningFees.filterKeys { it in own },
            candidateAmounts = candidateAmounts?.filterKeys { it in own },
            candidateInputs = candidateInputs?.filterKeys { it in own },
            // The follow-up carries the first transaction's fee, or 0 for one that is not known; never the fee of
            // the transaction that was found.
            backupFollowup = backupFollowup?.copy(feeSats = (candidateMiningFees[own.first()] ?: 0uL).toString()),
            verifiedWinningFeeSats = null,
            paidAmountSats = null,
        )
    }

    /** Whether one of [proofs] is this request's and names the transaction the journal did not build. */
    fun isProvenByForeignWinner(proofs: List<PaykitPaymentStateBackup.Proof>): Boolean =
        hasForeignWinner && requestId != null && proofs.any {
            it.requestId == requestId && it.identity == payerIdentity && it.paymentIdentifier.equals(txid, true)
        }

    /** The rate the journal stored for the winning transaction, or null for a winner it did not build. */
    val knownWinningFeeRate: ULong? get() = rateOf(txid)

    /** The rate the journal stored for [txid], or null for a transaction it did not build. */
    fun rateOf(txid: String?): ULong? = candidateFeeRates[txid?.lowercase()] ?: feeRateSatsPerVByte.takeIf {
        candidateTxids.isEmpty() || txid.equals(candidateTxids.first(), ignoreCase = true)
    }

    val isUnresolved: Boolean
        get() = evidence == OnchainSendEvidence.Pending ||
            evidence == OnchainSendEvidence.Rejected ||
            evidence == OnchainSendEvidence.Unknown

    val hasPositiveEvidence: Boolean
        get() = evidence == OnchainSendEvidence.Accepted || evidence == OnchainSendEvidence.Observed

    val blocksNextSend: Boolean
        get() = isUnresolved || (hasPositiveEvidence && !localFollowupComplete)

    val highestCandidateFee: ULong
        get() = maxOf(candidateMiningFees.values.maxOrNull() ?: 0uL, verifiedWinningFeeSats ?: 0uL)

    /** A transfer from the node wallet to its Spark deposit address, which pays no order. */
    val isSparkFunding: Boolean
        get() = requestId == null && isTransfer && orderId == null

    /** A transfer to spending that pays a Blocktank order, which Bitkit no longer buys. */
    val isBlocktankFunding: Boolean
        get() = requestId == null && isTransfer && orderId != null

    /**
     * An ordinary savings send, which may pay a Spark exit's fee funding. It is released only once that exit no longer
     * needs it ([SparkExitFundingRelease]).
     */
    val mayFundSparkExit: Boolean
        get() = requestId == null && !isTransfer && orderId == null

    /**
     * A Shop payment, a Blocktank funding, or a savings send a Spark exit may no longer need, from the node wallet
     * that dispatched but never had its acceptance confirmed.
     */
    val canBeAbandoned: Boolean
        get() {
            val isShopPayment = requestId != null && !isTransfer && !payerIdentity.isNullOrBlank()
            return isUnresolved && (isShopPayment || isBlocktankFunding || mayFundSparkExit) &&
                walletId == WalletScope.default &&
                initialDispatchAttempted && txid != null && !originalInputs.isNullOrEmpty() &&
                candidateTxids.isNotEmpty()
        }

    /**
     * What the journal must hold before the coins that are left can cancel a payment of any kind. Not after a restore:
     * another phone can have made a version that spends only the missing coin.
     */
    val canCancelWithRemainingCoins: Boolean
        get() = isUnresolved && !restoredFromBackup && walletId == WalletScope.default && initialDispatchAttempted &&
            !originalInputs.isNullOrEmpty() && candidateTxids.isNotEmpty()
}

class OnchainSendBlockedError(val attempt: OnchainSendAttempt? = null) :
    AppError("A previous on-chain send is unresolved or this payment was already sent.")

class OnchainSendAbandonRefusedError(val requestOpen: Boolean) :
    AppError("This on-chain payment may still reach the network or its request is still open.")

class OnchainSendAbandonSyncError : AppError("The on-chain wallet could not sync before releasing a payment.")

class OnchainSendAbandonPendingError : AppError("The release transaction was sent but is not confirmed yet.")

/**
 * Whether a new version or a release that spends [inputs] shares a coin with every version of [attempt], so that only
 * one of them can confirm. [inputs] are those of the prepared transaction: a send of everything leaves out a coin that
 * is not worth its fee. [versions] are the coins of each version, null for one that is unknown. After a restore another
 * phone can have made one that is not even listed. Each spends at least one original coin, so only a transaction that
 * spends all of them is sure to conflict with those.
 */
fun conflictsWithEvery(
    versions: List<Set<OnchainOutpoint>?>,
    inputs: List<OnchainOutpoint>,
    attempt: OnchainSendAttempt,
): Boolean {
    val original = attempt.originalInputs.orEmpty()
    if (inputs.none { it in original }) return false
    val mustSpendAll = attempt.restoredFromBackup || versions.any { it == null }
    if (mustSpendAll && !inputs.containsAll(original)) return false
    return versions.filterNotNull().all { version -> inputs.any { it in version } }
}

/**
 * A release must conflict with every version ([conflictsWithEvery]) and pay more than any, so it replaces a version a
 * node may still hold. Only the journal is read here: next to a version it cannot tell, every original coin is needed.
 */
fun releaseOutbids(receipt: OnchainPreparedReceipt, attempt: OnchainSendAttempt): Boolean {
    val fee = receipt.miningFeeSats ?: return false
    val versions = attempt.candidateTxids.map { attempt.inputsOf(it, stored = null) }
    return conflictsWithEvery(versions, receipt.inputs, attempt) && fee > attempt.highestCandidateFee
}

/**
 * The sends, retries and cancels this process is running on the wallet's open attempt. While one runs, nothing the
 * wallet tells of the attempt's transactions is written: the operation records its own outcome. One attempt is open
 * at a time, so one count serves the process.
 */
object OnchainSendWork {
    private val running = AtomicInteger(0)

    val isRunning: Boolean get() = running.get() > 0

    suspend fun <T> run(block: suspend () -> T): T {
        running.incrementAndGet()
        try {
            return block()
        } finally {
            running.decrementAndGet()
        }
    }
}

class OnchainSendAttemptUnreadableError(cause: Throwable) : AppError("Failed to read on-chain send attempt", cause)

class OnchainSendNotDispatchedError(cause: Throwable) : AppError("On-chain send did not reach the backend", cause)

/** Nothing was sent, because the server could not be reached. */
val Throwable.isUnsentWithoutServer: Boolean
    get() = this is OnchainSendNotDispatchedError && OnchainError.of(this) == OnchainError.Connection

/**
 * A send refused before broadcast because it would send another amount, or pay more mining fee, than approved, a
 * fixed amount as well as a max one. [preparedFeeSats] is the mining fee of the refused prepared send, null when it
 * was unknown. [newAmountSats] is what a send of everything would deliver now, null when the amount did not change.
 */
class OnchainSendChangedError(val preparedFeeSats: ULong? = null, val newAmountSats: ULong? = null) :
    AppError("On-chain send changed after it was approved")

/** A prepared send that ended unsent at the review of its higher mining fee, which is an expected outcome. */
open class OnchainSendReviewEndedError(message: String) : AppError(message)

/** A prepared send whose wallet closed, or that expired, while its higher mining fee waited for approval. */
class OnchainSendReviewInterruptedError :
    OnchainSendReviewEndedError("The on-chain wallet closed before the send was approved")

class OnchainSendPendingError(cause: Throwable, val txid: String? = null) :
    AppError("On-chain send outcome is unknown; do not send again", cause)

@OptIn(ExperimentalTime::class)
@Singleton
class OnchainSendAttemptStore @Inject constructor(
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val keychain: Keychain,
    private val lightningService: LightningService,
    private val clock: Clock,
) {
    companion object {
        private val KEY = Keychain.Key.ONCHAIN_SEND_ATTEMPT.name
    }

    private val mutex = Mutex()
    private val _backupStateVersion = MutableStateFlow(0L)
    val backupStateVersion = _backupStateVersion.asStateFlow()

    // One known positive result per existing wallet guard; entries disappear after a successful durable write.
    private val retainedPositive = mutableMapOf<Int, OnchainSendAttempt>()
    private val inFlightPreparations = mutableSetOf<String>()

    private val hasLiveOperation: Boolean get() = OnchainSendWork.isRunning

    suspend fun current(): OnchainSendAttempt? = withContext(ioDispatcher) {
        mutex.withLock {
            releaseInterruptedUnsubmittedPreparation(loadWithRetainedAccepted(lightningService.currentWalletIndex))
        }
    }

    /** Read only restart-safe evidence, excluding a positive result retained after a failed write. */
    suspend fun currentDurable(): OnchainSendAttempt? = withContext(ioDispatcher) {
        mutex.withLock { releaseInterruptedUnsubmittedPreparation(load(lightningService.currentWalletIndex)) }
    }

    suspend fun admit(
        walletId: String,
        requestId: PaykitPaymentRequestId?,
        orderId: String?,
        address: String,
        amountSats: ULong,
        isMaxAmount: Boolean,
        feeRateSatsPerVByte: ULong,
        isTransfer: Boolean,
        channelId: String?,
        tags: List<String>,
        transferContext: OnchainTransferContext? = null,
        beforeSendAttempt: suspend () -> Unit,
        payerIdentity: String? = null,
        contactPublicKey: String? = null,
    ): OnchainSendAttempt = withContext(ioDispatcher) {
        mutex.withLock {
            val walletIndex = lightningService.currentWalletIndex
            val previous = releaseInterruptedUnsubmittedPreparation(load(walletIndex))
            if (previous != null && (
                    previous.walletId != walletId ||
                        previous.blocksNextSend ||
                        (requestId != null && previous.requestId == requestId) ||
                        (orderId != null && previous.orderId == orderId)
                    )
            ) {
                throw OnchainSendBlockedError(loadWithRetainedAccepted(walletIndex) ?: previous)
            }
            val attempt = OnchainSendAttempt(
                walletId = walletId,
                attemptId = UUID.randomUUID().toString(),
                requestId = requestId,
                orderId = orderId,
                address = address,
                amountSats = amountSats,
                isMaxAmount = isMaxAmount,
                feeRateSatsPerVByte = feeRateSatsPerVByte,
                isTransfer = isTransfer,
                channelId = channelId,
                tags = tags,
                walletIndex = walletIndex,
                transferContext = transferContext,
                payerIdentity = payerIdentity,
                preparationPending = requestId != null,
                initialDispatchAttempted = false,
                // An amount from a code is never sent as everything, see [hasFixedAmount]
                isAmountFixed = !isMaxAmount || requestId != null || orderId != null || isTransfer,
                backupFollowup = ActiveOnchainAttemptBackup.Followup(
                    feeSats = "0",
                    tags = tags,
                    createdAtMillis = nowMillis(clock).toString(),
                    channelId = channelId,
                    contact = contactPublicKey?.let(::JsonPrimitive),
                ),
            )
            persist(attempt)
            inFlightPreparations += attempt.attemptId
            var callbackCompleted = false
            try {
                beforeSendAttempt()
                callbackCompleted = true
            } finally {
                if (!callbackCompleted) inFlightPreparations -= attempt.attemptId
            }
            attempt
        }
    }

    private suspend fun releaseInterruptedUnsubmittedPreparation(current: OnchainSendAttempt?): OnchainSendAttempt? {
        if (current == null || current.attemptId in inFlightPreparations || current.restoredFromBackup ||
            current.walletId != WalletScope.default || current.requestId != null ||
            current.evidence != OnchainSendEvidence.Pending || current.initialDispatchAttempted
        ) {
            return current
        }
        keychain.delete(KEY, current.walletIndex)
        _backupStateVersion.update { it + 1 }
        return null
    }

    suspend fun releaseInterruptedShopPreparation(
        removeOriginalProof: suspend (OnchainSendAttempt) -> Boolean,
    ): Boolean = withContext(ioDispatcher + NonCancellable) {
        mutex.withLock {
            val current = loadWithRetainedAccepted(lightningService.currentWalletIndex) ?: return@withLock false
            if (current.attemptId in inFlightPreparations) return@withLock false
            if (current.initialDispatchAttempted || current.restoredFromBackup || current.requestId == null) {
                return@withLock false
            }
            if (current.walletId != WalletScope.default || current.payerIdentity.isNullOrBlank()) return@withLock false
            if (current.evidence != OnchainSendEvidence.Pending) return@withLock false
            if (!removeOriginalProof(current)) return@withLock false
            keychain.delete(KEY, current.walletIndex)
            _backupStateVersion.update { it + 1 }
            true
        }
    }

    /** Records that the payment's request has ended before its original proof is removed. */
    suspend fun approveRelease(expected: OnchainSendAttempt): OnchainSendAttempt? =
        withContext(ioDispatcher + NonCancellable) {
            mutex.withLock {
                val current = loadWithRetainedAccepted(expected.walletIndex)
                val approved = expected.copy(releaseApproved = true)
                when {
                    current == approved -> current
                    current != expected || !current.canBeAbandoned || current.attemptId in inFlightPreparations -> null
                    else -> approved.also { persist(it) }
                }
            }
        }

    /**
     * Saves the release transaction before it is broadcast, so a later cancel can find it in the wallet. One that
     * [waitsForBlock] needs no ended request and no approval: nothing is removed before it is confirmed.
     */
    suspend fun recordRelease(
        expected: OnchainSendAttempt,
        txid: String,
        waitsForBlock: Boolean = false,
    ): OnchainSendAttempt? =
        withContext(ioDispatcher + NonCancellable) {
            mutex.withLock {
                val current = loadWithRetainedAccepted(expected.walletIndex)
                val isCandidate = current?.candidateTxids?.any { it.equals(txid, ignoreCase = true) } == true
                val isAllowed = if (waitsForBlock) {
                    current?.canCancelWithRemainingCoins == true && current.attemptId !in inFlightPreparations
                } else {
                    current?.canBeAbandoned == true && current.releaseApproved
                }
                if (current == null || current != expected || !isAllowed || isCandidate) return@withLock null
                current.copy(releaseTxid = txid.lowercase(), releaseWaitsForBlock = waitsForBlock)
                    .also { persist(it) }
            }
        }

    /** Takes back what [recordRelease] saved of a release that waits for a block, when it was not sent after all. */
    suspend fun forgetRelease(expected: OnchainSendAttempt) = withContext(ioDispatcher + NonCancellable) {
        mutex.withLock {
            val current = loadWithRetainedAccepted(expected.walletIndex)
            if (current != expected || !current.releaseWaitsForBlock) return@withLock
            persist(current.copy(releaseTxid = null, releaseWaitsForBlock = false))
        }
    }

    /**
     * Releases a Shop payment whose request has ended once the caller has shown that none of its candidates
     * reached the network. The original proof is removed first, so a crash in between leaves an attempt that
     * a later call can still release.
     */
    suspend fun abandonUnbroadcast(
        expected: OnchainSendAttempt,
        removeOriginalProof: suspend (OnchainSendAttempt) -> Boolean,
    ): Boolean = withContext(ioDispatcher + NonCancellable) {
        mutex.withLock {
            val current = loadWithRetainedAccepted(expected.walletIndex) ?: return@withLock false
            if (current != expected || !current.canBeAbandoned || current.attemptId in inFlightPreparations) {
                return@withLock false
            }
            if (!removeOriginalProof(current)) return@withLock false
            keychain.delete(KEY, current.walletIndex)
            _backupStateVersion.update { it + 1 }
            true
        }
    }

    suspend fun retainPreparedReceipt(
        attemptId: String,
        walletIndex: Int,
        receipt: OnchainPreparedReceipt,
        isRecovery: Boolean,
    ): OnchainSendAttempt = withContext(ioDispatcher + NonCancellable) {
        mutex.withLock {
            val current = loadWithRetainedAccepted(walletIndex)
            if (current?.attemptId != attemptId || walletIndex != lightningService.currentWalletIndex ||
                current.hasPositiveEvidence
            ) {
                throw OnchainSendBlockedError(current)
            }
            require(receipt.txid.matches(Regex("[0-9a-fA-F]{64}")))
            require(receipt.inputs.isNotEmpty() && receipt.inputs.distinct().size == receipt.inputs.size)
            require(receipt.inputs.all { it.txid.matches(Regex("[0-9a-fA-F]{64}")) })
            require(receipt.address == current.address)
            if (current.requestId != null) require(!current.payerIdentity.isNullOrBlank())
            require(receipt.amountSats > 0uL)
            if (isRecovery) {
                requireRetryOf(current, receipt)
            } else {
                require(current.originalInputs == null && current.candidateTxids.isEmpty() && current.txid == null)
                require((current.isMaxAmount && current.requestId == null) || receipt.amountSats == current.amountSats)
                // Spark funding has no order, so only a Blocktank send-all is bound to its order's amounts.
                if (current.isBlocktankFunding && current.isMaxAmount) {
                    val context = requireNotNull(current.transferContext)
                    val originalFee = requireNotNull(context.originalOrderFeeSats)
                    val miningFee = requireNotNull(receipt.miningFeeSats)
                    require(miningFee <= context.txTotalSats)
                    require(receipt.amountSats >= originalFee && receipt.amountSats <= context.txTotalSats - miningFee)
                }
            }
            val feeRate = receipt.feeRateSatsPerVByte ?: current.feeRateSatsPerVByte
            if (isRecovery) {
                require(OnchainRecoveryFeeRate.isValid(feeRate))
            } else {
                require(feeRate > 0uL && feeRate <= UInt.MAX_VALUE.toULong())
            }
            val existingFeeRate = current.candidateFeeRates[receipt.txid.lowercase()]
            require(existingFeeRate == null || existingFeeRate == feeRate)
            current.withVersionOf(receipt).copy(
                // What was asked for stays, also when a later version pays less
                amountSats = if (isRecovery) current.amountSats else receipt.amountSats,
                originalInputs = current.originalInputs ?: receipt.inputs,
                candidateTxids = (current.candidateTxids + receipt.txid.lowercase()).distinct(),
                candidateFeeRates = current.candidateFeeRates + (receipt.txid.lowercase() to feeRate),
                candidateMiningFees = retainedMiningFees(current, receipt),
                txid = if (isRecovery) current.txid else receipt.txid.lowercase(),
                evidence = if (isRecovery) current.evidence else OnchainSendEvidence.Pending,
                refusalReason = if (isRecovery) current.refusalReason else null,
                preparationPending = false,
            ).also {
                persist(it)
                // Keep a live initial preparation protected until its queued dispatch exits.
                if (isRecovery) inFlightPreparations -= attemptId
            }
        }
    }

    /**
     * A new version pays what the newest one pays, or less when the amount is not fixed; the user approved it either
     * way. When the journal cannot tell what the newest one pays, the asked amount or, when it is not fixed, less. The
     * sender compared its coins with the versions the wallet's details tell; here it is compared with the journal's.
     */
    private fun requireRetryOf(current: OnchainSendAttempt, receipt: OnchainPreparedReceipt) {
        val original = requireNotNull(current.originalInputs)
        require(current.candidateTxids.isNotEmpty())
        val version = receipt.txid.lowercase()
        if (version in current.candidateTxids) {
            return requireAmount(current, receipt, current.amountOf(version))
        }
        val versions = current.candidateTxids.map { current.inputsOf(it, stored = null) }
        require(conflictsWithEvery(versions, receipt.inputs, current))
        val newest = current.newestAmountSats ?: current.amountSats
        if (receipt.amountSats == newest) return
        require(!current.hasFixedAmount && receipt.amountSats < newest)
        // A fee bump may add a coin, a smaller amount pays its fee from the original ones
        require(original.containsAll(receipt.inputs))
    }

    private fun requireAmount(current: OnchainSendAttempt, receipt: OnchainPreparedReceipt, known: ULong?) {
        if (known != null) return require(receipt.amountSats == known)
        val isLess = !current.hasFixedAmount && receipt.amountSats < current.amountSats
        require(receipt.amountSats == current.amountSats || isLess)
    }

    private fun retainedMiningFees(current: OnchainSendAttempt, receipt: OnchainPreparedReceipt): Map<String, ULong> {
        val fee = receipt.miningFeeSats ?: return current.candidateMiningFees
        val txid = receipt.txid.lowercase()
        val existingFee = current.candidateMiningFees[txid]
        require(existingFee == null || existingFee == fee)
        return current.candidateMiningFees + (txid to fee)
    }

    suspend fun discardUnsubmittedRetryCandidate(original: OnchainSendAttempt, txid: String) =
        withContext(ioDispatcher + NonCancellable) {
            mutex.withLock {
                val candidate = txid.lowercase()
                val current = loadWithRetainedAccepted(original.walletIndex)
                if (current?.attemptId != original.attemptId || current.walletId != original.walletId) {
                    throw OnchainSendBlockedError(current)
                }
                val isWinner = current.hasPositiveEvidence && current.txid.equals(candidate, ignoreCase = true)
                if (candidate !in current.candidateTxids || isWinner) return@withLock
                if (current.hasPositiveEvidence && candidate in original.candidateTxids) return@withLock
                check(current.candidateTxids.containsAll(original.candidateTxids))
                // The attempt goes back to the state the retry found, unless a payment was found meanwhile. A
                // candidate stored before the retry stays, also when the retry built the same transaction again.
                val restored = if (current.hasPositiveEvidence) {
                    current
                } else {
                    current.copy(
                        txid = original.txid,
                        evidence = original.evidence,
                        refusalReason = original.refusalReason,
                    )
                }
                persist(
                    if (candidate in original.candidateTxids) {
                        restored
                    } else {
                        restored.copy(
                            candidateTxids = current.candidateTxids - candidate,
                            candidateFeeRates = current.candidateFeeRates - candidate,
                            candidateMiningFees = current.candidateMiningFees - candidate,
                            candidateAmounts = original.candidateAmounts,
                            candidateInputs = original.candidateInputs,
                        )
                    }
                )
            }
        }

    suspend fun broadcastPreparedCandidate(
        attemptId: String,
        walletIndex: Int,
        txid: String,
        broadcast: suspend (beforeDispatch: suspend () -> Unit) -> OnchainSendOutcome,
    ): OnchainSendOutcome = withContext(ioDispatcher + NonCancellable) {
        mutex.withLock {
            val current = loadWithRetainedAccepted(walletIndex)
            if (current?.attemptId != attemptId || walletIndex != lightningService.currentWalletIndex) {
                throw OnchainSendBlockedError(current)
            }
            if (current.hasPositiveEvidence) return@withLock OnchainSendOutcome.Accepted(requireNotNull(current.txid))
            require(txid.lowercase() in current.candidateTxids)
            val firstSubmission = !current.initialDispatchAttempted
            val localPreparation = attemptId in inFlightPreparations
            if (!firstSubmission) {
                persist(
                    current.copy(txid = txid.lowercase(), evidence = OnchainSendEvidence.Pending, refusalReason = null)
                )
            }
            try {
                runSuspendCatching {
                    broadcast {
                        // Called on the native queue after wallet/deadline validation, while this mutex is owned.
                        val live = loadWithRetainedAccepted(walletIndex)
                        check(live?.attemptId == attemptId && !live.hasPositiveEvidence)
                        persist(live.copy(initialDispatchAttempted = true))
                        inFlightPreparations -= attemptId
                    }
                }.getOrElse { error ->
                    val nativeRefused = error is PreparedOnchainSendRefused
                    if (!nativeRefused && error !is ServiceError.PaymentDeadlineExpired) throw error
                    val live = loadWithRetainedAccepted(walletIndex)
                    val samePreparation = live == current || nativeRefused &&
                        live == current.copy(initialDispatchAttempted = true)
                    // Only the native handle can acknowledge refusal after the dispatch write-ahead.
                    // Earlier submissions, imported backups and changed journals remain guarded.
                    if (!firstSubmission || !localPreparation || !samePreparation ||
                        walletIndex != lightningService.currentWalletIndex || current.restoredFromBackup ||
                        current.evidence != OnchainSendEvidence.Pending || current.candidateTxids.size != 1
                    ) {
                        throw error
                    }
                    persist(
                        current.copy(
                            txid = null,
                            originalInputs = null,
                            candidateTxids = emptyList(),
                            candidateFeeRates = emptyMap(),
                            candidateMiningFees = emptyMap(),
                            candidateAmounts = null,
                            candidateInputs = null,
                            preparationPending = current.requestId != null,
                            initialDispatchAttempted = false,
                        )
                    )
                    // Shop proof cleanup still precedes guard deletion through the existing preparation path.
                    throw OnchainSendNotDispatchedError(error)
                }
            } finally {
                inFlightPreparations -= attemptId
            }
        }
    }

    suspend fun recordOutcome(attemptId: String, outcome: OnchainSendOutcome, walletIndex: Int): OnchainSendAttempt =
        withContext(ioDispatcher + NonCancellable) {
            mutex.withLock {
                val current = loadWithRetainedAccepted(walletIndex)
                if (current?.attemptId != attemptId) throw OnchainSendBlockedError()
                if (current.candidateTxids.isNotEmpty() &&
                    outcome.txid.lowercase() !in current.candidateTxids
                ) {
                    throw OnchainSendBlockedError(current)
                }
                if (current.hasPositiveEvidence) return@withLock current
                val evidence = when (outcome) {
                    is OnchainSendOutcome.Accepted -> OnchainSendEvidence.Accepted
                    is OnchainSendOutcome.Rejected -> OnchainSendEvidence.Rejected
                    is OnchainSendOutcome.Unknown -> OnchainSendEvidence.Unknown
                }
                val recorded = current.copy(
                    evidence = evidence,
                    txid = outcome.txid,
                    refusalReason = (outcome as? OnchainSendOutcome.Rejected)?.reason,
                    initialDispatchAttempted = true,
                )
                if (outcome is OnchainSendOutcome.Accepted) retainedPositive[walletIndex] = recorded
                persist(recorded)
                retainedPositive.remove(walletIndex)
                recorded
            }
        }

    suspend fun releaseBeforeDispatch(attemptId: String, walletIndex: Int) = withContext(
        ioDispatcher + NonCancellable
    ) {
        mutex.withLock {
            inFlightPreparations -= attemptId
            val current = loadWithRetainedAccepted(walletIndex)
            if (current?.attemptId == attemptId && current.evidence == OnchainSendEvidence.Pending &&
                current.candidateTxids.isEmpty() && !current.preparationPending
            ) {
                keychain.delete(KEY, walletIndex)
                _backupStateVersion.update { it + 1 }
            }
        }
    }

    suspend fun retainWinningFee(attemptId: String, walletIndex: Int, txid: String, feeSats: ULong) =
        withContext(ioDispatcher + NonCancellable) {
            mutex.withLock {
                val current = loadWithRetainedAccepted(walletIndex)
                check(
                    current?.attemptId == attemptId && walletIndex == lightningService.currentWalletIndex &&
                        current.hasPositiveEvidence && current.txid.equals(txid, true)
                )
                val followup = requireNotNull(current.backupFollowup)
                persist(
                    current.copy(
                        backupFollowup = followup.copy(feeSats = feeSats.toString()),
                        verifiedWinningFeeSats = feeSats,
                    )
                )
            }
        }

    suspend fun markLocalFollowupComplete(attemptId: String, walletIndex: Int) = withContext(
        ioDispatcher + NonCancellable
    ) {
        mutex.withLock {
            val current = loadWithRetainedAccepted(walletIndex)
            if (current?.attemptId == attemptId && current.hasPositiveEvidence) {
                check(
                    !current.restoredFromBackup || current.backupFollowup != null
                ) {
                    "Original local follow-up context is unavailable"
                }
                persist(current.copy(localFollowupComplete = true))
                retainedPositive.remove(walletIndex)
            }
        }
    }

    /**
     * The wallet named [txid] as the payment of [expected]: the attempt is accepted with it. A transaction the
     * journal did not know joins its candidates, with [feeSats] when the wallet can tell it. [paidSats] is what a
     * transaction the journal did not build really pays the address; the asked amount stays as it is. Writes
     * nothing, and returns null, when the attempt changed since it was read or an operation of this process works
     * on it.
     */
    suspend fun settleAccepted(
        expected: OnchainSendAttempt,
        txid: String,
        feeSats: ULong?,
        paidSats: ULong? = null,
    ): OnchainSendAttempt? = withContext(ioDispatcher + NonCancellable) {
        mutex.withLock {
            if (hasLiveOperation) return@withLock null
            val current = loadWithRetainedAccepted(expected.walletIndex)
            if (current != expected || !current.isUnresolved) return@withLock null
            val winner = txid.lowercase()
            if (!winner.matches(Regex("[0-9a-f]{64}"))) return@withLock null
            // An attempt of a released version may hold no coins: only its own transactions can be its payment.
            val isOwn = winner in current.candidateTxids || current.txid.equals(winner, ignoreCase = true)
            if (!isOwn && current.originalInputs.isNullOrEmpty()) return@withLock null
            // An attempt without coins holds no list of transactions, and keeps none: the winner is its txid.
            if (current.originalInputs.isNullOrEmpty()) {
                val observed = current.copy(evidence = OnchainSendEvidence.Observed, txid = winner)
                retainedPositive[current.walletIndex] = observed
                persist(observed)
                retainedPositive.remove(current.walletIndex)
                return@withLock observed
            }
            val storedFee = current.candidateMiningFees[winner]
            val accepted = current.copy(
                evidence = OnchainSendEvidence.Observed,
                txid = winner,
                paidAmountSats = paidSats?.takeIf { it != current.amountSats },
                candidateTxids = (current.candidateTxids + winner).distinct(),
                candidateMiningFees = if (storedFee == null && feeSats != null) {
                    current.candidateMiningFees + (winner to feeSats)
                } else {
                    current.candidateMiningFees
                },
            )
            retainedPositive[current.walletIndex] = accepted
            persist(accepted)
            retainedPositive.remove(current.walletIndex)
            accepted
        }
    }

    /**
     * The wallet holds a record of a transaction of [expected] that has no outcome yet, or that left the network's
     * view: a pending attempt whose broadcast was entered becomes unknown. Nothing else is written. It never removes
     * an attempt and never says that nothing was sent.
     */
    suspend fun settleUnknown(expected: OnchainSendAttempt): OnchainSendAttempt? =
        withContext(ioDispatcher + NonCancellable) {
            mutex.withLock {
                if (hasLiveOperation) return@withLock null
                val current = loadWithRetainedAccepted(expected.walletIndex)
                val isPendingDispatch = current == expected && current.evidence == OnchainSendEvidence.Pending &&
                    current.initialDispatchAttempted && current.txid != null && current.candidateTxids.isNotEmpty()
                if (!isPendingDispatch) return@withLock null
                expected.copy(evidence = OnchainSendEvidence.Unknown).also { persist(it) }
            }
        }

    /**
     * Ends [expected] without a payment, for every kind of send: a confirmed transaction that is none of its own
     * spent one of its coins and does not pay its address, so none of its transactions can confirm. The original
     * proof is removed first, so a crash in between leaves an attempt that a later call can still end.
     */
    suspend fun closeSpentElsewhere(
        expected: OnchainSendAttempt,
        removeOriginalProof: suspend (OnchainSendAttempt) -> Boolean,
    ): Boolean = withContext(ioDispatcher + NonCancellable) {
        mutex.withLock {
            val current = loadWithRetainedAccepted(expected.walletIndex) ?: return@withLock false
            val isOpen = current == expected && current.isUnresolved && !current.originalInputs.isNullOrEmpty()
            if (!isOpen || hasLiveOperation || current.attemptId in inFlightPreparations) return@withLock false
            if (!removeOriginalProof(current)) return@withLock false
            keychain.delete(KEY, current.walletIndex)
            _backupStateVersion.update { it + 1 }
            true
        }
    }

    suspend fun backupSnapshot(walletIndex: Int): OnchainSendAttempt? = withContext(ioDispatcher) {
        mutex.withLock { loadWithRetainedAccepted(walletIndex)?.takeIf { it.blocksNextSend } }
    }

    // Admission and receipt retention take this mutex before the proof mutex. Capture both
    // under the same ordering so a pre-dispatch backup cannot mix an empty guard with a sent proof.
    suspend fun backupSnapshot(
        walletIndex: Int,
        captureProofs: suspend () -> List<PaykitPaymentStateBackup.Proof>,
    ): Pair<OnchainSendAttempt?, List<PaykitPaymentStateBackup.Proof>> = withContext(ioDispatcher) {
        mutex.withLock {
            val attempt = releaseInterruptedUnsubmittedPreparation(loadWithRetainedAccepted(walletIndex))
            attempt?.takeIf { it.blocksNextSend } to captureProofs()
        }
    }

    suspend fun restoreActive(attempt: OnchainSendAttempt) = withContext(ioDispatcher + NonCancellable) {
        mutex.withLock {
            val existing = loadWithRetainedAccepted(attempt.walletIndex)
            if (existing?.attemptId == attempt.attemptId) {
                // A restore retry may replay an older receipt after fee/activity persistence progressed.
                // Normalize only progress fields; recipient, payer, inputs and original context must match.
                val sameOperation = existing.copy(
                    evidence = attempt.evidence,
                    txid = attempt.txid,
                    refusalReason = attempt.refusalReason,
                    localFollowupComplete = attempt.localFollowupComplete,
                    candidateTxids = attempt.candidateTxids,
                    candidateFeeRates = attempt.candidateFeeRates,
                    candidateMiningFees = attempt.candidateMiningFees,
                    // An older app writes the attempt back without them, so they do not tell operations apart.
                    isAmountFixed = attempt.isAmountFixed,
                    candidateAmounts = attempt.candidateAmounts,
                    candidateInputs = attempt.candidateInputs,
                    backupFollowup = existing.backupFollowup?.copy(feeSats = attempt.backupFollowup?.feeSats.orEmpty()),
                    restoredFromBackup = attempt.restoredFromBackup,
                    preparationPending = attempt.preparationPending,
                    verifiedWinningFeeSats = attempt.verifiedWinningFeeSats,
                    // What the winner was found to pay is progress, not the operation's context.
                    paidAmountSats = attempt.paidAmountSats,
                    initialDispatchAttempted = attempt.initialDispatchAttempted,
                    // A local release approval and its transaction are not part of the shared backup record.
                    releaseApproved = attempt.releaseApproved,
                    releaseTxid = attempt.releaseTxid,
                    releaseWaitsForBlock = attempt.releaseWaitsForBlock,
                ) == attempt
                check(sameOperation && existing.candidateTxids.containsAll(attempt.candidateTxids)) {
                    "Cannot change a restored on-chain operation's original context"
                }
                persist(
                    if (existing.restoredFromBackup) {
                        existing
                    } else {
                        existing.copy(
                            restoredFromBackup = attempt.restoredFromBackup,
                            localFollowupComplete = false,
                            preparationPending = false,
                        )
                    }
                )
                return@withLock
            }
            check(existing == null || !existing.blocksNextSend) {
                "Cannot replace an existing active on-chain operation"
            }
            persist(attempt.copy(localFollowupComplete = false, preparationPending = false))
            retainedPositive.remove(attempt.walletIndex)
        }
    }

    private fun load(walletIndex: Int): OnchainSendAttempt? {
        val value = keychain.loadString(KEY, walletIndex) ?: return null
        return runCatching {
            Json.decodeFromString<OnchainSendAttempt>(value).also { attempt ->
                require(
                    attempt.walletId.isNotBlank() && attempt.attemptId.isNotBlank() &&
                        attempt.walletIndex == walletIndex
                )
                require(
                    attempt.evidence == OnchainSendEvidence.Pending ||
                        attempt.txid?.matches(Regex("[0-9a-fA-F]{64}")) == true
                )
                require(!attempt.localFollowupComplete || attempt.hasPositiveEvidence)
                require(attempt.candidateTxids.distinct().size == attempt.candidateTxids.size)
                require(attempt.candidateTxids.all { it.matches(Regex("[0-9a-f]{64}")) })
                require(attempt.candidateMiningFees.keys.all { it in attempt.candidateTxids })
                if (attempt.originalInputs != null) {
                    require(attempt.originalInputs.isNotEmpty())
                    require(attempt.originalInputs.distinct().size == attempt.originalInputs.size)
                    require(attempt.originalInputs.all { it.txid.matches(Regex("[0-9a-fA-F]{64}")) })
                    require(attempt.candidateTxids.isNotEmpty())
                    require(attempt.txid?.lowercase() in attempt.candidateTxids)
                } else {
                    require(attempt.candidateTxids.isEmpty())
                }
            }
        }
            .getOrElse { throw OnchainSendAttemptUnreadableError(it) }
    }

    private fun loadWithRetainedAccepted(walletIndex: Int): OnchainSendAttempt? {
        val persisted = load(walletIndex)
        val retained = retainedPositive[walletIndex] ?: return persisted
        if (persisted?.attemptId != retained.attemptId || persisted.walletId != retained.walletId ||
            (
                persisted.txid != null && !persisted.txid.equals(retained.txid, ignoreCase = true) &&
                    retained.txid?.lowercase() !in persisted.candidateTxids
                )
        ) {
            retainedPositive.remove(walletIndex)
            return persisted
        }
        if (persisted.hasPositiveEvidence) {
            retainedPositive.remove(walletIndex)
            return persisted
        }
        return retained
    }

    private suspend fun persist(attempt: OnchainSendAttempt) {
        keychain.upsertString(KEY, Json.encodeToString(attempt), attempt.walletIndex)
        _backupStateVersion.update { it + 1 }
    }
}
