package to.bitkit.onchain

import com.synonym.bitkitcore.OnchainBroadcastKind
import com.synonym.bitkitcore.OnchainBroadcastState
import com.synonym.bitkitcore.OnchainFeeRate
import com.synonym.bitkitcore.OnchainKeychainKind
import com.synonym.bitkitcore.OnchainOutPoint
import com.synonym.bitkitcore.OnchainPendingBroadcast
import com.synonym.bitkitcore.OnchainRebroadcastResult
import com.synonym.bitkitcore.OnchainSendResult
import com.synonym.bitkitcore.OnchainWalletException
import com.synonym.bitkitcore.OnchainWalletInterface
import com.synonym.bitkitcore.OnchainWalletTransaction
import com.synonym.bitkitcore.PreparedOnchainSendInterface
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import to.bitkit.ext.runSuspendCatching
import to.bitkit.repositories.OnchainSendAbandonRefusedError
import to.bitkit.repositories.OnchainSendAttempt
import to.bitkit.repositories.conflictsWithEvery
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import to.bitkit.utils.ServiceError
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * The inputs and outputs the event pump stored for a transaction. bitkit-core's own list has neither.
 *
 * @property netSats What the wallet received minus what it spent, as the event told it.
 */
data class OnchainStoredTransaction(
    val inputs: List<OnchainOutpoint>,
    val outputs: List<OnchainSpender.Output>,
    val netSats: Long? = null,
)

/** The children of received payments, as (parent, child). A [dropped] one pays for nothing. */
data class OnchainCpfpLinks(val live: List<Pair<String, String>>, val dropped: List<Pair<String, String>>)

/** No cancel of the original coins pays more than the payment it must replace. */
class OnchainCancelCannotOutbid : AppError("The cancel cannot pay more than the payment it replaces")

/** A smaller amount for a payment the wallet may still find on the network has to wait until that is known. */
class OnchainRetryStillChecking : AppError("The payment is still being checked")

/** The payment sent all of its coins, so a higher fee needs a smaller amount, and its amount is fixed. */
class OnchainRetryAmountFixed : AppError("The amount of the payment cannot get smaller")

/** The payment was found again while its second copy waited for approval, so there is nothing to send again. */
class OnchainPaymentNoLongerDropped : AppError("The payment is no longer dropped")

/** The wallet object a transaction was prepared on, and whether it is still the open one. */
internal class OnchainOpenWallet(val wallet: OnchainWalletInterface, val isOpen: () -> Boolean)

/**
 * Sending on the bitkit-core wallet: the prepared transactions and what became of them. It holds no wallet; each
 * call is handed the open one by [OnchainWalletService], which checks first that the wallet is ready to send.
 */
@OptIn(ExperimentalTime::class)
@Suppress("TooManyFunctions")
internal class OnchainCoreSend(
    private val scope: CoroutineScope,
    private val clock: Clock,
    private val stored: suspend (txid: String) -> OnchainStoredTransaction?,
) {
    // One address per attempt: a cancel that is built again, or asked for again, reveals no further address.
    private val cancelAddresses = ConcurrentHashMap<String, String>()

    // The confirmed transactions already read and found to spend none of these coins.
    @Volatile
    private var unrelated: Pair<Set<OnchainOutpoint>, Set<String>> = emptySet<OnchainOutpoint>() to emptySet()

    /**
     * Wraps a prepared transaction of bitkit-core. Its broadcast says that nothing was sent, by throwing
     * [PreparedOnchainSendRefused], in three cases only: the wallet's broadcast was not entered; the wallet answered
     * that the server refused the only copy; the broadcast threw and a read right after it, on this wallet while it
     * is still the open one, finds neither a broadcast record nor a transaction with the id. The error's own case is
     * never taken as proof. Every such exit frees the coins.
     */
    fun wrap(
        open: OnchainOpenWallet,
        prepared: PreparedOnchainSendInterface,
        address: String,
        deadline: Instant?,
    ): PreparedOnchainSend = wrapWithFree(open, prepared, address, deadline).first

    /** [wrap], with a call that frees the coins and returns once bitkit-core has freed them. */
    private fun wrapWithFree(
        open: OnchainOpenWallet,
        prepared: PreparedOnchainSendInterface,
        address: String,
        deadline: Instant?,
    ): Pair<PreparedOnchainSend, suspend () -> Unit> {
        val txid = prepared.txid()
        val fee = prepared.miningFeeSats()
        val receipt = OnchainPreparedReceipt(
            txid = txid,
            inputs = prepared.inputs().map { OnchainOutpoint(it.txid, it.vout) },
            address = address,
            amountSats = prepared.recipientAmountSats(),
            miningFeeSats = fee,
        )
        // The coins are freed once: by the broadcast that sent nothing, or by a release.
        val isFreed = AtomicBoolean(false)
        val freed = CompletableDeferred<Unit>()
        suspend fun freeOnce() {
            if (!isFreed.compareAndSet(false, true)) return
            try {
                withContext(NonCancellable) { free(prepared) }
            } finally {
                freed.complete(Unit)
            }
        }
        val wrapped = PreparedOnchainSend(
            receipt = receipt,
            isCurrent = open.isOpen,
            discard = { scope.launch { freeOnce() } },
            awaitFreed = { freed.await() },
        ) { beforeDispatch ->
            runSuspendCatching {
                if (!open.isOpen()) throw OnchainWalletNotOpen()
                // Before the wallet's own connection check, which can take 20 seconds.
                ensureDeadline(deadline)
                beforeDispatch()
                if (!open.isOpen()) throw OnchainWalletNotOpen()
            }.onFailure {
                freeOnce()
                throw if (it is ServiceError.PaymentDeadlineExpired) it else PreparedOnchainSendRefused(it)
            }
            val result = runSuspendCatching { prepared.broadcast() }.getOrElse {
                if (!nothingWasStored(open, txid, it)) throw it
                freeOnce()
                throw PreparedOnchainSendRefused(it)
            }
            when (result) {
                is OnchainSendResult.Accepted -> OnchainSendOutcome.Accepted(result.txid, feeSats = result.feeSats)
                is OnchainSendResult.Unknown -> OnchainSendOutcome.Unknown(result.txid, feeSats = result.feeSats)
                // bitkit-core answers this only for the only copy it sent, after it removed the transaction and
                // freed its coins.
                is OnchainSendResult.Rejected -> {
                    isFreed.set(true)
                    freed.complete(Unit)
                    throw PreparedOnchainSendRefused(OnchainSendRefusedByServer(result.reason.toString()))
                }
            }
        }
        val freeNow: suspend () -> Unit = { freeOnce() }
        return wrapped to freeNow
    }

    private suspend fun nothingWasStored(open: OnchainOpenWallet, txid: String, error: Throwable): Boolean {
        // Another call on the same object may still be handing the transaction over.
        if (error is OnchainWalletException.PreparedSendAlreadyBroadcast || !open.isOpen()) return false
        val isAbsent = runSuspendCatching {
            open.wallet.listPendingBroadcasts().none { it.txid.equals(txid, ignoreCase = true) } &&
                open.wallet.listTransactions().none { it.txid.equals(txid, ignoreCase = true) }
        }.getOrDefault(false)
        return isAbsent && open.isOpen()
    }

    private suspend fun free(prepared: PreparedOnchainSendInterface) {
        runSuspendCatching { prepared.cancel() }
            .onFailure { Logger.warn("Failed to free a prepared send: ${redacted(it)}", context = TAG) }
    }

    private fun ensureDeadline(deadline: Instant?) {
        if (deadline != null && clock.now() > deadline) throw ServiceError.PaymentDeadlineExpired()
    }

    suspend fun prepareSend(
        open: OnchainOpenWallet,
        address: String,
        amountSats: ULong,
        satsPerVByte: ULong,
        utxos: List<OnchainOutpoint>?,
        deadline: Instant?,
    ): PreparedOnchainSend {
        ensureDeadline(deadline)
        val prepared = open.wallet.prepareSendToAddress(
            address = address,
            amountSats = amountSats,
            feeRate = satsPerVByte.toFeeRate(),
            utxosToSpend = utxos?.map { it.toCore() },
        )
        return wrap(open, prepared, address, deadline)
    }

    suspend fun prepareSendAll(
        open: OnchainOpenWallet,
        address: String,
        satsPerVByte: ULong,
        utxos: List<OnchainOutpoint>?,
        deadline: Instant?,
    ): PreparedOnchainSend {
        ensureDeadline(deadline)
        val prepared = open.wallet.prepareSendAllToAddress(
            address = address,
            feeRate = satsPerVByte.toFeeRate(),
            utxosToSpend = utxos?.map { it.toCore() },
        )
        return wrap(open, prepared, address, deadline)
    }

    /**
     * A fee bump of the newest transaction of [attempt] the wallet tracks, by a broadcast record or its list. One that
     * was dropped is sent again unchanged at its own rate, and a lower rate is refused with that rate. When it tracks
     * none, the amount of the newest version from exactly the original coins, which conflicts with every earlier one.
     * Coins the wallet does not list are refused as they are: it waits for no sync, and the attempt stays.
     *
     * A payment of everything has nothing left for a higher fee. When its amount is not fixed, it is then built anew
     * with a smaller one ([prepareSmaller]).
     */
    suspend fun prepareRetry(
        open: OnchainOpenWallet,
        attempt: OnchainSendAttempt,
        satsPerVByte: ULong,
        deadline: Instant?,
    ): PreparedOnchainSend {
        ensureDeadline(deadline)
        val view = WalletView.read(open.wallet)
        val tracked = attempt.candidateTxids.lastOrNull { view.isTracked(it) }
        if (tracked != null) {
            val dropped = view.rows[tracked.lowercase()]?.takeIf { it.state == OnchainBroadcastState.DROPPED }
            val ownRate = attempt.rateOf(tracked)
            if (dropped != null && ownRate != null && satsPerVByte <= ownRate) {
                if (satsPerVByte < ownRate) {
                    throw OnchainWalletException.ReplacementFeeTooLow(ownRate.toFeeRate().satPerKwu)
                }
                return sendAgain(open, attempt, dropped, deadline)
            }
        }
        val versions = view.withReplacements(attempt.candidateTxids).map { inputsOf(attempt, it) }
        // A bump keeps the amount of what it bumps, and the user approved the newest amount last
        val last = attempt.candidateTxids.lastOrNull()
        val newestAmount = attempt.newestAmountSats ?: last?.let { amountOf(attempt, it) }
        val bumped = tracked?.takeIf { it == last || (newestAmount != null && amountOf(attempt, it) == newestAmount) }
        val prepared = runSuspendCatching {
            if (bumped != null) {
                open.wallet.prepareBumpFeeByRbf(bumped, satsPerVByte.toFeeRate())
            } else {
                open.wallet.prepareSendToAddress(
                    address = attempt.address,
                    // The user agrees to the whole amount anew when nothing tells what was approved last
                    amountSats = newestAmount ?: attempt.amountSats,
                    feeRate = satsPerVByte.toFeeRate(),
                    utxosToSpend = requireNotNull(attempt.originalInputs).map { it.toCore() },
                )
            }
        }.getOrElse { error ->
            val hasNothingLeft = error is OnchainWalletException.NoChangeOutput ||
                error is OnchainWalletException.InsufficientFunds
            if (!attempt.isMaxAmount || !hasNothingLeft) throw error
            if (attempt.hasFixedAmount) throw OnchainRetryAmountFixed()
            // Its coins count as spent until it is known to be off the network
            if (tracked != null && !view.isDropped(tracked)) throw OnchainRetryStillChecking()
            // Without it nothing tells whether the amount would get smaller
            if (newestAmount == null) throw OnchainRetryStillChecking()
            return prepareSmaller(open, attempt, versions, satsPerVByte, newestAmount, deadline)
        }
        val (candidate, freeNow) = wrapWithFree(open, prepared, attempt.address, deadline)
        if (!conflictsWithEvery(versions, candidate.receipt.inputs, attempt)) {
            freeNow()
            error("A retry must share a coin with every version")
        }
        return candidate
    }

    /**
     * Everything the original coins hold to the same address, so the recipient gets less than from the newest version.
     * It spends no other coin and shares one with every version. The wallet leaves out coins that are not worth their
     * fee; when that takes the shared one, the rate is too high for these coins.
     */
    private suspend fun prepareSmaller(
        open: OnchainOpenWallet,
        attempt: OnchainSendAttempt,
        versions: List<Set<OnchainOutpoint>?>,
        satsPerVByte: ULong,
        newestAmountSats: ULong,
        deadline: Instant?,
    ): PreparedOnchainSend {
        val original = requireNotNull(attempt.originalInputs)
        val prepared = open.wallet.prepareSendAllToAddress(
            address = attempt.address,
            feeRate = satsPerVByte.toFeeRate(),
            utxosToSpend = original.map { it.toCore() },
        )
        val (candidate, freeNow) = wrapWithFree(open, prepared, attempt.address, deadline)
        val inputs = candidate.receipt.inputs
        val isSafe = original.containsAll(inputs) && conflictsWithEvery(versions, inputs, attempt)
        if (isSafe && candidate.receipt.amountSats < newestAmountSats) return candidate
        freeNow()
        throw OnchainWalletException.UneconomicalOutputs()
    }

    /**
     * The transaction of [entry] as the journal holds it. It holds no coins, so its release does nothing. A refusal is
     * `Unknown`: the transaction went out before, and only a sync settles what became of it.
     */
    private suspend fun sendAgain(
        open: OnchainOpenWallet,
        attempt: OnchainSendAttempt,
        entry: OnchainPendingBroadcast,
        deadline: Instant?,
    ): PreparedOnchainSend {
        val txid = entry.txid.lowercase()
        val receipt = OnchainPreparedReceipt(
            txid = txid,
            inputs = inputsOf(attempt, txid)?.toList() ?: requireNotNull(attempt.originalInputs),
            address = attempt.address,
            amountSats = amountOf(attempt, txid) ?: throw OnchainRetryStillChecking(),
            miningFeeSats = entry.feeSats,
        )
        return PreparedOnchainSend(receipt, isCurrent = open.isOpen) { beforeDispatch ->
            runSuspendCatching {
                if (!open.isOpen()) throw OnchainWalletNotOpen()
                ensureDeadline(deadline)
                beforeDispatch()
                if (!open.isOpen()) throw OnchainWalletNotOpen()
                // Last, as a sync can have found it while the user approved. One that finds it from here on does no
                // harm: what is handed over is the same signed transaction
                if (!isDropped(open.wallet, txid)) throw OnchainPaymentNoLongerDropped()
            }.onFailure {
                throw if (it is ServiceError.PaymentDeadlineExpired) it else PreparedOnchainSendRefused(it)
            }
            val outcome = runSuspendCatching { rebroadcast(open.wallet, txid) }.getOrElse {
                // bitkit-core throws its own errors before the hand-over; an internal one can come later
                val isBefore = it is OnchainWalletException && it !is OnchainWalletException.Internal
                throw if (isBefore) PreparedOnchainSendRefused(it) else it
            }
            when (outcome) {
                OnchainRebroadcastOutcome.Accepted -> OnchainSendOutcome.Accepted(txid, feeSats = entry.feeSats)
                OnchainRebroadcastOutcome.Unknown -> OnchainSendOutcome.Unknown(txid, entry.feeSats)
                is OnchainRebroadcastOutcome.Refused ->
                    OnchainSendOutcome.Unknown(txid, entry.feeSats, refusal = outcome.reason)
            }
        }
    }

    private suspend fun isDropped(wallet: OnchainWalletInterface, txid: String): Boolean =
        wallet.listPendingBroadcasts()
            .any { it.txid.equals(txid, ignoreCase = true) && it.state == OnchainBroadcastState.DROPPED }

    suspend fun rebroadcast(wallet: OnchainWalletInterface, txid: String): OnchainRebroadcastOutcome =
        when (val result = wallet.rebroadcastTransaction(txid)) {
            is OnchainRebroadcastResult.Accepted -> OnchainRebroadcastOutcome.Accepted
            is OnchainRebroadcastResult.Unknown -> OnchainRebroadcastOutcome.Unknown
            is OnchainRebroadcastResult.Refused -> OnchainRebroadcastOutcome.Refused(result.reason.toString())
        }

    suspend fun pendingBroadcasts(wallet: OnchainWalletInterface): List<OnchainPendingBroadcastEntry> =
        wallet.listPendingBroadcasts().map { it.toEntry() }

    /**
     * A send of everything the original coins hold to one own address, so it conflicts with every transaction of
     * [attempt]. The address is a [newAddress], or the one of an original coin while the wallet hands out none. It
     * must pay more than each of them. bitkit-core never raises a rate by itself: when it names the lowest rate that
     * replaces what a node may still hold, the cancel is built again at that rate; when the coins are not worth the
     * fee, once more at the lowest rate that still pays more. The rounds are bounded, and a rate that was not worth
     * the fee is never asked for again.
     *
     * It must share a coin with every version, those of the journal and those bitkit-core made of them. When it does
     * not, or when nothing tells what a version spends, the cancel is refused: that version could confirm beside it.
     * With [onlyRemaining] it spends those of the original coins that can be spent now ([missingCoins]).
     */
    suspend fun prepareCancel(
        open: OnchainOpenWallet,
        attempt: OnchainSendAttempt,
        onlyRemaining: Boolean = false,
        newAddress: suspend () -> String,
    ): PreparedOnchainSend {
        val all = requireNotNull(attempt.originalInputs).toSet()
        val original = if (onlyRemaining) all intersect spendable(open.wallet) else all
        if (original.isEmpty()) throw OnchainWalletException.UtxoNotSpendable()
        val view = WalletView.read(open.wallet)
        val versions = view.withReplacements(attempt.candidateTxids)
        val spentByVersions = versions.map { inputsOf(attempt, it) ?: throw OnchainSendAbandonRefusedError(false) }
        val highestFee = maxOf(attempt.highestCandidateFee, versions.maxOfOrNull { view.feeOf(it) ?: 0uL } ?: 0uL)
        // A wallet has one open attempt: the address of an earlier one is not kept.
        cancelAddresses.keys.retainAll(setOf(attempt.attemptId))
        // Two cancels at once may each take an address; both use the one that was stored first.
        val address = cancelAddresses[attempt.attemptId]
            ?: ownAddress(open.wallet, original, newAddress).let {
                // The new address is asked of the wallet that is open by then: one of another wallet is never kept.
                if (!open.isOpen()) throw OnchainWalletNotOpen()
                cancelAddresses.putIfAbsent(attempt.attemptId, it) ?: it
            }
        val highestRate = maxOf(attempt.feeRateSatsPerVByte, attempt.candidateFeeRates.values.maxOrNull() ?: 0uL)
        // The lowest rate still worth asking: above every transaction of the attempt, then what the wallet names.
        var floor = highestRate.toFeeRate().satPerKwu + 1uL
        var rate = (highestRate + CANCEL_RATE_STEP).toFeeRate().satPerKwu
        var notWorthFee: Pair<ULong, Throwable>? = null
        var lastError: Throwable = OnchainWalletNotOpen()
        repeat(CANCEL_ROUNDS) {
            val built = runSuspendCatching {
                open.wallet.prepareSendAllToAddress(address, OnchainFeeRate(rate), original.map { it.toCore() })
            }
            val prepared = built.getOrElse { error ->
                lastError = error
                rate = when (error) {
                    is OnchainWalletException.ReplacementFeeTooLow -> {
                        val named = error.minSatPerKwu
                        if (named <= rate) throw error
                        // A rate at or above one the coins are not worth is never asked again.
                        notWorthFee?.let { (refused, coinsError) -> if (named >= refused) throw coinsError }
                        floor = named
                        named
                    }

                    is OnchainWalletException.UneconomicalOutputs -> {
                        notWorthFee = minOf(notWorthFee?.first ?: rate, rate) to error
                        if (floor >= rate) throw error
                        floor
                    }

                    else -> throw error
                }
                return@repeat
            }
            val (candidate, freeNow) = wrapWithFree(open, prepared, address, deadline = null)
            val spendsOnlyOriginals = candidate.receipt.inputs.all { it in original }
            val conflicts = conflictsWithEvery(spentByVersions, candidate.receipt.inputs, attempt)
            if (spendsOnlyOriginals && conflicts && prepared.miningFeeSats() > highestFee) return candidate
            // The next build names the same coins: bitkit-core refuses them until this one is freed.
            freeNow()
            check(spendsOnlyOriginals) { "A cancel may only spend the original coins" }
            // A higher rate only leaves out more coins
            if (!conflicts) throw OnchainSendAbandonRefusedError(requestOpen = false)
            lastError = OnchainCancelCannotOutbid()
            // The lowest rate at which this transaction pays one sat more than the highest fee paid so far.
            val weight = prepared.weightUnits().coerceAtLeast(1uL)
            val next = ((highestFee + 1uL) * KWU + weight - 1uL) / weight
            if (next <= rate) throw lastError
            notWorthFee?.let { (refused, coinsError) -> if (next >= refused) throw coinsError }
            rate = next
        }
        throw lastError
    }

    /** What the version [txid] of [attempt] spends, or null when neither the journal nor the wallet tells it. */
    private suspend fun inputsOf(attempt: OnchainSendAttempt, txid: String): Set<OnchainOutpoint>? =
        attempt.inputsOf(txid, runSuspendCatching { stored(txid) }.getOrNull()?.inputs)

    /** What the version [txid] pays, from the journal or else the stored details; null when neither tells. */
    private suspend fun amountOf(attempt: OnchainSendAttempt, txid: String): ULong? = attempt.amountOf(txid)
        ?: runSuspendCatching { stored(txid) }.getOrNull()?.let { details ->
            OnchainSpender(txid, feeSats = null, details.outputs).paidSats(attempt.address)
        }

    /**
     * An address of the wallet that nobody else was given to pay to, as far as there is one: a new one, else the one
     * of a coin in [coins], a change coin first. Such an address is revealed and the wallet's own by definition. A
     * coin that is not listed cannot be spent by the cancel either, and that is the error then.
     */
    private suspend fun ownAddress(
        wallet: OnchainWalletInterface,
        coins: Set<OnchainOutpoint>,
        newAddress: suspend () -> String,
    ): String = runSuspendCatching { newAddress() }.getOrElse { error ->
        if (error !is OnchainWalletScanOwed && error !is OnchainReservedIndexesUnreadable) throw error
        wallet.listSpendableOutputs()
            .filter { OnchainOutpoint(it.txid, it.vout) in coins }
            .minByOrNull { if (it.keychain == OnchainKeychainKind.INTERNAL) 0 else 1 }
            ?.address ?: throw OnchainWalletException.UtxoNotSpendable()
    }

    /** Broadcasts a prepared bump or child at once. An outcome that cannot be told is `Unknown` with its txid. */
    suspend fun broadcastNow(prepared: PreparedOnchainSend): OnchainSendOutcome =
        runSuspendCatching { prepared.broadcast() }.getOrElse {
            if (it !is PreparedOnchainSendRefused) {
                return OnchainSendOutcome.Unknown(prepared.receipt.txid, prepared.receipt.miningFeeSats)
            }
            prepared.release()
            throw it.cause ?: it
        }

    /**
     * [broadcastNow] for a transaction whose id is handed on first. If that fails, nothing is sent. Not cancelled in
     * between, so that what follows the payment is told how it ended. Both parts end by a time limit of their own.
     */
    suspend fun broadcastReplacement(
        prepared: PreparedOnchainSend,
        handOn: suspend (txid: String) -> OnchainHandedOn,
    ): OnchainSendOutcome = withContext(NonCancellable) {
        var isBroadcastEntered = false
        try {
            val handedOn = handOn(prepared.receipt.txid)
            isBroadcastEntered = true
            val outcome = runSuspendCatching { broadcastNow(prepared) }.getOrElse {
                handedOn.onNotSent()
                throw it
            }
            if (outcome is OnchainSendOutcome.Rejected) handedOn.onRefused()
            outcome
        } finally {
            if (!isBroadcastEntered) prepared.release()
        }
    }

    suspend fun feePaidBy(wallet: OnchainWalletInterface, txid: String): ULong? = WalletView.read(wallet).feeOf(txid)

    /** What became of the transactions of an attempt, [txids]. It never says that nothing was sent. */
    suspend fun broadcastStatus(wallet: OnchainWalletInterface, txids: List<String>): OnchainBroadcastStatus {
        val view = WalletView.read(wallet)
        val candidates = view.withReplacements(txids)
        if (candidates.isEmpty()) return OnchainBroadcastStatus.Unlisted
        val confirmed = candidates.firstOrNull { view.listed[it]?.isConfirmed == true }
        val only = candidates.singleOrNull()
        val winner = confirmed ?: only?.takeIf {
            val row = view.rows[it]
            row?.state == OnchainBroadcastState.ACCEPTED || (row == null && it in view.listed)
        }
        return when {
            winner != null -> OnchainBroadcastStatus.Accepted(
                winner,
                view.rows[winner]?.feeSats ?: view.listed[winner]?.feeSats,
                isConfirmed = confirmed != null,
            )

            candidates.any { view.rows[it]?.state == OnchainBroadcastState.UNKNOWN } -> OnchainBroadcastStatus.Unknown
            only == null && candidates.any { view.isLive(it) } -> OnchainBroadcastStatus.Unknown
            candidates.all { view.rows[it]?.state == OnchainBroadcastState.DROPPED && it !in view.listed } ->
                OnchainBroadcastStatus.Dropped
            only != null && only in view.listed -> OnchainBroadcastStatus.Unknown
            else -> OnchainBroadcastStatus.Unlisted
        }
    }

    /** Read after a sync: no transaction of [attempt] is listed or has a live record, and its coins' parents are. */
    suspend fun candidatesNeverReachedNetwork(wallet: OnchainWalletInterface, attempt: OnchainSendAttempt): Boolean {
        val coins = attempt.originalInputs.orEmpty()
        if (coins.isEmpty()) return false
        val view = WalletView.read(wallet)
        return view.withReplacements(attempt.candidateTxids).none { view.isLive(it) } &&
            coins.all { it.txid.lowercase() in view.listed }
    }

    /**
     * Looks through the confirmed transactions for one outside [notIn] that spends one of [coins]. Only when a coin
     * is no longer spendable. Not read: a transaction in a block below the lowest block of the coins' own
     * transactions (no bound when no such block is known), and one an earlier call read and found to spend none of
     * them. A transaction whose stored inputs
     * and outputs cannot be read is skipped, so nothing is named by it.
     */
    suspend fun confirmedSpender(
        wallet: OnchainWalletInterface,
        coins: List<OnchainOutpoint>,
        notIn: List<String>,
    ): OnchainSpender? {
        val wanted = coins.toSet()
        if (wanted.isEmpty()) return null
        if (spendable(wallet).containsAll(wanted)) return null
        val listed = wallet.listTransactions()
        // A confirmed transaction whose height is not told counts as the newest: it is read whatever the bound.
        val heights = listed.filter { it.isConfirmed }.map { it to (it.confirmationHeight ?: UInt.MAX_VALUE) }
        val heightByTxid = listed.mapNotNull { tx -> tx.confirmationHeight?.let { tx.txid.lowercase() to it } }.toMap()
        // A spender cannot be in a block below the one that holds the coin it spends. No bound when that is unknown.
        val lowest = wanted.mapNotNull { heightByTxid[it.txid.lowercase()] }.minOrNull() ?: 0u
        val excluded = notIn.map { it.lowercase() }.toSet()
        val known = unrelated.takeIf { it.first == wanted }?.second.orEmpty()
        val read = mutableSetOf<String>()
        val spender = heights.filter { (tx, height) ->
            val txid = tx.txid.lowercase()
            height >= lowest && txid !in excluded && txid !in known
        }.sortedByDescending { it.second }.firstNotNullOfOrNull { (tx, _) ->
            val details = runSuspendCatching { stored(tx.txid) }.getOrNull() ?: return@firstNotNullOfOrNull null
            if (details.inputs.none { it in wanted }) {
                read += tx.txid.lowercase()
                return@firstNotNullOfOrNull null
            }
            OnchainSpender(tx.txid.lowercase(), tx.feeSats, details.outputs)
        }
        unrelated = wanted to (known + read)
        return spender
    }

    /** See [OnchainSendWallet.missingCoins]. A coin that a transaction of this wallet spends is not missing. */
    suspend fun missingCoins(wallet: OnchainWalletInterface, attempt: OnchainSendAttempt): Set<OnchainOutpoint>? {
        val original = attempt.originalInputs.orEmpty().toSet()
        if (!attempt.canCancelWithRemainingCoins) return null
        val view = WalletView.read(wallet)
        val versions = view.withReplacements(attempt.candidateTxids)
        // One the wallet dropped can be sent again as it is, which is the way out then
        if (versions.any { view.isTracked(it) }) return null
        val spent = versions.map { inputsOf(attempt, it) ?: return null }
        val left = original intersect spendable(wallet)
        val missing = original - left
        if (left.isEmpty() || missing.isEmpty() || spent.any { (it intersect left).isEmpty() }) return null
        // What cannot be read may be what spends the coin, so it is waited for too
        val isHeld = view.live().any { txid -> storedInputs(txid)?.any { it in missing } ?: true }
        return missing.takeUnless { isHeld }
    }

    /**
     * Looks one level behind the coins of [attempt]: at the transaction that paid a missing one. When another
     * transaction spent a coin of that parent, the parent cannot confirm any more and its coin does not come back.
     * That ends the attempt only when every version spends the coin, those bitkit-core made included, and when nothing
     * is left open: not for one restored from a backup, for which another phone can have made a version without the
     * coin, nor with a version whose coins are unknown. The other transaction must be [GONE_DEPTH] blocks deep, since
     * nothing is sent here that would exclude the payment after a reorg.
     */
    suspend fun isCoinGone(wallet: OnchainWalletInterface, attempt: OnchainSendAttempt): Boolean {
        val original = attempt.originalInputs.orEmpty().toSet()
        if (attempt.restoredFromBackup || original.isEmpty() || attempt.candidateTxids.isEmpty()) return false
        val tip = wallet.status()
        val view = WalletView.read(wallet)
        val versions = view.withReplacements(attempt.candidateTxids)
        if (versions.any { view.isLive(it) }) return false
        val spent = versions.map { inputsOf(attempt, it) ?: return false }
        val missing = spent.reduce { shared, coins -> shared intersect coins } - spendable(wallet)
        val isGone = missing.any { coin -> view.hasLost(coin.txid.lowercase(), versions, tip.tipHeight) }
        // The heights are compared with the tip they were read with, or not at all
        return isGone && wallet.status().tipHash == tip.tipHash
    }

    // Whether a transaction that is none of the versions spent a coin of the parent, and is deep enough below the tip
    private suspend fun WalletView.hasLost(parent: String, versions: List<String>, tip: UInt): Boolean {
        if (listed[parent]?.isConfirmed == true) return false
        val coins = storedInputs(parent) ?: return false
        return listed.any { (txid, transaction) ->
            val height = transaction.confirmationHeight?.takeIf { transaction.isConfirmed && it > 0u && it <= tip }
            txid != parent && txid !in versions && height != null && tip - height + 1u >= GONE_DEPTH &&
                storedInputs(txid).orEmpty().any { it in coins }
        }
    }

    private suspend fun storedInputs(txid: String): Set<OnchainOutpoint>? =
        runSuspendCatching { stored(txid) }.getOrNull()?.inputs?.toSet()?.takeIf { it.isNotEmpty() }

    private suspend fun spendable(wallet: OnchainWalletInterface): Set<OnchainOutpoint> =
        wallet.listSpendableOutputs().map { OnchainOutpoint(it.txid, it.vout) }.toSet()

    /**
     * The received transactions a child transaction of the wallet pays for, as (parent, child), read from the child's
     * stored inputs. bitkit-core builds a child from its parent's outputs and nothing else (`draft_child_at`), so a
     * child is linked only when all its stored inputs name one transaction; one with inputs of several is linked to
     * none. A child whose inputs were not stored yet is left for a later call.
     */
    suspend fun cpfpLinks(wallet: OnchainWalletInterface): OnchainCpfpLinks {
        val (dropped, live) = wallet.listPendingBroadcasts().filter { it.kind == OnchainBroadcastKind.CPFP }
            .partition { it.state == OnchainBroadcastState.DROPPED }
        return OnchainCpfpLinks(live = live.mapNotNull { linkOf(it) }, dropped = dropped.mapNotNull { linkOf(it) })
    }

    private suspend fun linkOf(child: OnchainPendingBroadcast): Pair<String, String>? {
        val details = runSuspendCatching { stored(child.txid) }.getOrNull() ?: return null
        val parent = details.inputs.map { it.txid.lowercase() }.distinct().singleOrNull() ?: return null
        return parent to child.txid.lowercase()
    }

    private class WalletView(
        val rows: Map<String, OnchainPendingBroadcast>,
        val listed: Map<String, OnchainWalletTransaction>,
    ) {
        /** Tracked: the wallet has a broadcast record for it or lists it. */
        fun isTracked(txid: String) = txid.lowercase().let { it in rows || it in listed }

        /** Listed, or handed over with a record that is not dropped. */
        fun isLive(txid: String) = txid.lowercase().let {
            it in listed || rows[it]?.state?.let { state -> state != OnchainBroadcastState.DROPPED } == true
        }

        /** Every transaction that has an outcome to wait for: not confirmed and not dropped. */
        fun live(): List<String> =
            (rows.keys + listed.keys).filter { isLive(it) && listed[it]?.isConfirmed != true }

        fun isDropped(txid: String) = rows[txid.lowercase()]?.state == OnchainBroadcastState.DROPPED

        fun feeOf(txid: String): ULong? = txid.lowercase().let { rows[it]?.feeSats ?: listed[it]?.feeSats }

        /** [txids] and every record that replaces one of them, or one of those. */
        fun withReplacements(txids: List<String>): List<String> {
            val all = txids.map { it.lowercase() }.distinct().toMutableList()
            do {
                val more = rows.values.filter { it.replacesTxid?.lowercase() in all && it.txid.lowercase() !in all }
                all += more.map { it.txid.lowercase() }
            } while (more.isNotEmpty())
            return all
        }

        companion object {
            suspend fun read(wallet: OnchainWalletInterface) = WalletView(
                rows = wallet.listPendingBroadcasts().associateBy { it.txid.lowercase() },
                listed = wallet.listTransactions().associateBy { it.txid.lowercase() },
            )
        }
    }

    private companion object {
        const val TAG = "OnchainCoreSend"
        const val CANCEL_ROUNDS = 5
        const val CANCEL_RATE_STEP = 2uL
        const val KWU = 1_000uL

        /** As deep as bitkit-core asks before it forgets a transaction that lost. */
        const val GONE_DEPTH = 6u
    }
}

private fun OnchainOutpoint.toCore() = OnchainOutPoint(txid, vout)

private fun OnchainPendingBroadcast.toEntry() = OnchainPendingBroadcastEntry(
    txid = txid.lowercase(),
    state = when (state) {
        OnchainBroadcastState.UNKNOWN -> OnchainPendingBroadcastEntry.State.UNKNOWN
        OnchainBroadcastState.ACCEPTED -> OnchainPendingBroadcastEntry.State.ACCEPTED
        OnchainBroadcastState.DROPPED -> OnchainPendingBroadcastEntry.State.DROPPED
    },
    kind = when (kind) {
        OnchainBroadcastKind.SEND -> OnchainPendingBroadcastEntry.Kind.SEND
        OnchainBroadcastKind.SEND_ALL -> OnchainPendingBroadcastEntry.Kind.SEND_ALL
        OnchainBroadcastKind.FEE_BUMP -> OnchainPendingBroadcastEntry.Kind.FEE_BUMP
        OnchainBroadcastKind.CPFP -> OnchainPendingBroadcastEntry.Kind.CPFP
    },
    feeSats = feeSats,
    replacesTxid = replacesTxid?.lowercase(),
    createdAt = Instant.fromEpochSeconds(createdAt.toLong()),
)
