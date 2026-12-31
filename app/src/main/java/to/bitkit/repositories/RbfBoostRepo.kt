package to.bitkit.repositories

import com.synonym.bitkitcore.OnchainActivity
import com.synonym.bitkitcore.PaymentType
import com.synonym.bitkitcore.PreActivityMetadata
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.async.appScope
import to.bitkit.data.WalletConnectionRecovery
import to.bitkit.di.BgDispatcher
import to.bitkit.ext.nowMillis
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.scopedActivityId
import to.bitkit.models.WalletScope
import to.bitkit.onchain.OnchainBroadcastStatus
import to.bitkit.onchain.OnchainHandedOn
import to.bitkit.onchain.OnchainReplacement
import to.bitkit.onchain.OnchainSendOutcome
import to.bitkit.onchain.OnchainSyncReason
import to.bitkit.onchain.OnchainWalletStarter
import to.bitkit.onchain.PreparedOnchainSend
import to.bitkit.onchain.redacted
import to.bitkit.utils.Logger
import to.bitkit.utils.RbfOriginalConfirmed
import to.bitkit.utils.RbfReplacementNotListed
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

@Singleton
class RbfBoostRepo @Inject constructor(
    @BgDispatcher dispatcher: CoroutineDispatcher,
    private val lightningRepo: LightningRepo,
    private val activityRepo: ActivityRepo,
    private val connectionRecovery: WalletConnectionRecovery,
    private val timeSource: TimeSource,
    private val onchainStarter: OnchainWalletStarter,
    private val followers: OnchainPaymentFollowers,
    private val preActivityMetadataRepo: PreActivityMetadataRepo,
) {
    private val scope = appScope(dispatcher, TAG)
    private val lock = Any()
    private var generation: Long? = null
    private val attempts = mutableMapOf<String, Attempt>()
    private val changes = MutableStateFlow(0L)

    fun walletGeneration(): Long? = connectionRecovery.currentGeneration()

    fun isCurrentWallet(expected: Long?): Boolean = connectionRecovery.isCurrentGeneration(expected)

    fun find(activity: OnchainActivity, expectedGeneration: Long?): Attempt? = synchronized(lock) {
        if (!admit(activity, expectedGeneration)) return@synchronized null
        findAttempt(activity)
    }

    fun observePending(activity: OnchainActivity) = changes.map {
        val attempt = find(activity, walletGeneration())
        attempt != null && attempt.state.value != Status.Published &&
            (!activity.confirmed || activity.txId == attempt.replacementTxId)
    }

    /**
     * Whether [txid] is a transaction of the on-chain send that is still unresolved. Such a transaction is not
     * boosted from its activity: Payment Pending has the retry, which keeps the send's record.
     */
    suspend fun isOpenSendCandidate(txid: String): Boolean {
        val attempt = runSuspendCatching { lightningRepo.currentOnchainSendAttempt() }.getOrNull() ?: return false
        return attempt.isUnresolved && attempt.candidateTxids.any { it.equals(txid, ignoreCase = true) }
    }

    /**
     * Forgets the boost that made the transaction of [activity], so that its fee can be raised in turn. False while
     * that boost still runs.
     */
    fun forgetEnded(activity: OnchainActivity, expectedGeneration: Long?): Boolean = synchronized(lock) {
        if (!admit(activity, expectedGeneration)) return@synchronized false
        val ended = findAttempt(activity) ?: return@synchronized true
        val status = ended.state.value
        if (status != Status.Published && status !is Status.Pending) return@synchronized false
        attempts.values.remove(ended)
        notifyChanged()
        true
    }

    /**
     * Sends [prepared], the replacement whose fee [quote] shows, or goes on with the attempt that exists. [prepared]
     * belongs to this repo from here on: it is sent or released. Null when nothing may be sent. [raised] has every
     * transaction of a payment that no server is known to have, else it is null. [authorize] throws when the
     * replacement may not be sent, and is asked right before that.
     */
    fun confirm(
        activity: OnchainActivity,
        expectedGeneration: Long?,
        quote: Quote,
        prepared: PreparedOnchainSend?,
        raised: List<String>? = null,
        authorize: suspend () -> Unit = {},
    ): Attempt? {
        var isTaken = false
        try {
            val attempt = synchronized(lock) {
                if (!admit(activity, expectedGeneration)) return null
                val existing = findAttempt(activity)
                if (activity.confirmed && activity.txId != existing?.replacementTxId) return null
                if (existing != null && existing.state.value !is Status.Pending) return existing
                if (existing == null && (prepared == null || !canStart(activity, quote, raised != null))) return null
                val started = existing ?: Attempt(activity, quote, prepared, raised, authorize).also {
                    attempts[key(activity)] = it
                    isTaken = true
                }
                started.also {
                    it.update(if (it.replacementTxId == null) Status.Broadcasting else Status.Publishing())
                    notifyChanged()
                }
            }
            scope.launch { runAttempt(key(attempt.original), attempt, checkNotNull(expectedGeneration)) }
            return attempt
        } finally {
            if (!isTaken) prepared?.release()
        }
    }

    private fun key(activity: OnchainActivity) = scopedActivityId(activity.walletId, activity.txId)

    private fun canStart(activity: OnchainActivity, quote: Quote, isRaise: Boolean): Boolean {
        val isBoostable = activity.doesExist && !activity.isBoosted && !activity.isTransfer
        return quote.feeRate > 0uL && (isRaise || isBoostable)
    }

    private fun findAttempt(activity: OnchainActivity): Attempt? = attempts[key(activity)]
        ?: attempts.values.firstOrNull {
            it.original.walletId == activity.walletId && it.replacementTxId == activity.txId
        }

    private fun admit(original: OnchainActivity, expectedGeneration: Long?): Boolean {
        val current = walletGeneration()
        if (generation != current) {
            generation = current
            attempts.clear()
        }
        return current != null && current == expectedGeneration && original.walletId == WalletScope.default &&
            original.txType == PaymentType.SENT
    }

    private suspend fun runAttempt(key: String, attempt: Attempt, expectedGeneration: Long) {
        try {
            requireCurrent(expectedGeneration)
            val owner = connectionRecovery.captureRuntimeOwner()
            requireCurrent(expectedGeneration)
            connectionRecovery.withOperation(owner) { session ->
                requireCurrent(expectedGeneration)
                val sent = attempt.replacementTxId
                if (sent == null) {
                    val outcome = broadcast(attempt, expectedGeneration)
                    synchronized(lock) {
                        attempt.replacementTxId = outcome.txid
                        attempt.isOutcomeUnknown = outcome is OnchainSendOutcome.Unknown
                        notifyChanged()
                    }
                } else if (attempt.isOutcomeUnknown) {
                    // Confirming again asks the wallet; nothing is published without knowing more.
                    val status = lightningRepo.onchainSendWallet.broadcastStatus(listOf(sent))
                    synchronized(lock) { attempt.isOutcomeUnknown = status !is OnchainBroadcastStatus.Accepted }
                }
                // The wallet's events write the replacement and link it to the original
                onchainStarter.afterOwnTransaction()
                val isUnknown = attempt.isOutcomeUnknown
                val replacement = checkNotNull(attempt.replacementTxId)
                requireCurrent(expectedGeneration)
                // A replacement whose outcome is not known is shown as pending.
                if (!isUnknown) publish(attempt, replacement, expectedGeneration)
                session.commitCurrentState {
                    attempt.update(if (isUnknown) Status.Pending(cancelled = false) else Status.Published)
                }
                synchronized(lock) { notifyChanged() }
            }
        } catch (error: CancellationException) {
            finishFailure(key, attempt, expectedGeneration, cancelled = true)
            throw error
        } catch (error: RbfOriginalConfirmed) {
            Logger.warn("RBF attempt failed", error, context = TAG)
            finishFailure(key, attempt, expectedGeneration, cancelled = false, originalConfirmed = true)
        } catch (error: Exception) {
            Logger.warn("RBF attempt failed", error, context = TAG)
            attempt.failure = error
            // Whoever sees the failure may prepare again at once, and needs the coins free for that
            withContext(NonCancellable) { attempt.prepared?.releaseAndWait() }
            val originalConfirmed = error.cause is RbfOriginalConfirmed
            finishFailure(key, attempt, expectedGeneration, cancelled = false, originalConfirmed = originalConfirmed)
        } finally {
            // Does nothing once its broadcast was entered
            attempt.prepared?.release()
        }
    }

    private suspend fun broadcast(attempt: Attempt, expectedGeneration: Long): OnchainSendOutcome {
        val original = attempt.original
        val current = checkNotNull(activityRepo.getOnchainActivityByTxId(original.txId, original.walletId))
        requireCurrent(expectedGeneration)
        check(current.id == original.id && current.txType == PaymentType.SENT && !current.confirmed)
        check(canStart(current, attempt.quote, attempt.raised != null)) { "Activity is no longer eligible for Boost" }
        val prepared = checkNotNull(attempt.prepared) { "No replacement was prepared" }
        val outcome = lightningRepo.sendBoost(original.txId, prepared) { replacementTxId ->
            // Nothing cancels this part, so a check that waits too long refuses
            val isAuthorized = withTimeoutOrNull(AUTHORIZE_TIMEOUT) {
                attempt.authorize()
                true
            }
            checkNotNull(isAuthorized) { "The checks before the replacement took too long" }
            requireCurrent(expectedGeneration)
            handOn(attempt, current, replacementTxId.lowercase())
        }.getOrThrow()
        // Refused while the original stays as it was: the boost failed.
        check(outcome !is OnchainSendOutcome.Rejected) { "The replacement was refused" }
        return outcome
    }

    private suspend fun handOn(attempt: Attempt, original: OnchainActivity, txid: String): OnchainHandedOn {
        if (original.isTransfer) markAsTransfer(original, txid, attempt.quote.feeRate)
        val handedOn = try {
            followers.handOn(
                OnchainReplacement(
                    txid = txid,
                    earlierTxids = attempt.raised ?: listOf(original.txId),
                    address = original.address,
                    walletIndex = lightningRepo.currentWalletIndex,
                    mayFundSpending = true,
                )
            )
        } catch (error: Throwable) {
            if (original.isTransfer) unmarkTransfer(txid)
            throw error
        }
        if (!original.isTransfer) return handedOn
        return object : OnchainHandedOn {
            override suspend fun onNotSent() {
                unmarkTransfer(txid)
                handedOn.onNotSent()
            }

            // Another node can still have it, and its activity is a transfer then: the mark stays
            override suspend fun onRefused() = handedOn.onRefused()
        }
    }

    // bitkit-core links a replacement to what it replaced, and does not take over that it is a transfer
    private suspend fun markAsTransfer(original: OnchainActivity, txid: String, feeRate: ULong) =
        preActivityMetadataRepo.addPreActivityMetadata(
            PreActivityMetadata(
                walletId = original.walletId,
                paymentId = txid,
                createdAt = nowMillis().toULong(),
                tags = emptyList(),
                paymentHash = null,
                txId = txid,
                address = original.address,
                isReceive = false,
                feeRate = feeRate,
                isTransfer = true,
                channelId = original.channelId.orEmpty(),
            )
        ).getOrThrow()

    private suspend fun unmarkTransfer(txid: String) = withContext(NonCancellable) {
        preActivityMetadataRepo.deletePreActivityMetadata(txid)
            .onFailure { Logger.warn("Failed to take back the mark of a transfer: ${redacted(it)}", context = TAG) }
    }

    private suspend fun publish(attempt: Attempt, replacement: String, expectedGeneration: Long) = coroutineScope {
        val started = timeSource.markNow()
        attempt.update(Status.Publishing())
        val pendingFeedback = launch {
            delay(PENDING_FEEDBACK_DELAY)
            requireCurrent(expectedGeneration)
            attempt.update(Status.Publishing(slow = true))
            Logger.debug("RBF replacement publication still pending after ${started.elapsedNow()}", context = TAG)
        }
        try {
            activityRepo.publishRbfBoost(attempt.original.txId, replacement).recoverCatching {
                if (it !is RbfReplacementNotListed && it.cause !is RbfReplacementNotListed) throw it
                // The wallet's events took longer than the wait for them. After a second one the boost shows as
                // pending, and the events link the replacement when they are applied.
                onchainStarter.afterOwnTransaction()
                requireCurrent(expectedGeneration)
                activityRepo.publishRbfBoost(attempt.original.txId, replacement).getOrThrow()
            }.getOrThrow()
            requireCurrent(expectedGeneration)
            Logger.debug("RBF replacement published in ${started.elapsedNow()}", context = TAG)
        } finally {
            pendingFeedback.cancel()
        }
    }

    private suspend fun requireCurrent(expectedGeneration: Long) {
        currentCoroutineContext().ensureActive()
        if (!isCurrentWallet(expectedGeneration)) throw CancellationException("RBF wallet changed")
    }

    private fun finishFailure(
        key: String,
        attempt: Attempt,
        expectedGeneration: Long,
        cancelled: Boolean,
        originalConfirmed: Boolean = false,
    ) {
        synchronized(lock) {
            if (attempts[key] !== attempt) return
            if (!isCurrentWallet(expectedGeneration) || attempt.replacementTxId == null || originalConfirmed) {
                attempts.remove(key)
                attempt.update(if (cancelled) Status.Cancelled else Status.Failed)
            } else {
                attempt.update(Status.Pending(cancelled))
            }
            notifyChanged()
        }
        val canSync = attempt.replacementTxId != null && isCurrentWallet(expectedGeneration)
        if (!cancelled && !originalConfirmed && canSync) {
            onchainStarter.requestSync(OnchainSyncReason.SENT)
        }
    }

    // Call under lock so observers can see the matching attempt and replacement identity.
    private fun notifyChanged() {
        changes.value += 1
    }

    data class Quote(val feeRate: ULong, val totalFeeSats: ULong, val isCustom: Boolean)

    class Attempt internal constructor(
        internal val original: OnchainActivity,
        val quote: Quote,
        internal val prepared: PreparedOnchainSend?,
        internal val raised: List<String>? = null,
        internal val authorize: suspend () -> Unit = {},
    ) {
        private val _state = MutableStateFlow<Status>(Status.Broadcasting)
        val state = _state.asStateFlow()
        internal var replacementTxId: String? = null

        /** Why it is [Status.Failed], when that is known. */
        @Volatile
        internal var failure: Throwable? = null

        @Volatile
        internal var isOutcomeUnknown: Boolean = false

        internal fun update(status: Status) {
            _state.value = status
        }
    }

    sealed interface Status {
        data object Broadcasting : Status
        data class Publishing(val slow: Boolean = false) : Status
        data class Pending(val cancelled: Boolean) : Status
        data object Published : Status
        data object Failed : Status
        data object Cancelled : Status
    }

    companion object {
        private const val TAG = "RbfBoostRepo"
        internal val PENDING_FEEDBACK_DELAY = 2.seconds
        internal val AUTHORIZE_TIMEOUT = 30.seconds
    }
}
