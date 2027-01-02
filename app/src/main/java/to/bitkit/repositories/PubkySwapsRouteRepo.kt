package to.bitkit.repositories

import com.synonym.bitkitcore.PaykitEndpoint
import com.synonym.bitkitcore.PaykitRoute
import com.synonym.bitkitcore.PaykitRouteRequest
import com.synonym.bitkitcore.PubkySwapException
import com.synonym.bitkitcore.PubkySwapRoutePayment
import com.synonym.bitkitcore.PubkySwapRouteState
import com.synonym.bitkitcore.PubkySwapRouteStatus
import com.synonym.bitkitcore.PubkySwapSentPayment
import com.synonym.bitkitcore.pubkySwapsAdvance
import com.synonym.bitkitcore.pubkySwapsCommitRoute
import com.synonym.bitkitcore.pubkySwapsRestore
import com.synonym.bitkitcore.pubkySwapsRoutePaykitPayment
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.lightningdevkit.ldknode.Event
import org.lightningdevkit.ldknode.PaymentDirection
import org.lightningdevkit.ldknode.PaymentKind
import org.lightningdevkit.ldknode.PaymentStatus
import to.bitkit.async.appScope
import to.bitkit.data.CacheStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.isWipePendingOrUnreadable
import to.bitkit.di.IoDispatcher
import to.bitkit.env.Env
import to.bitkit.ext.awaitWipeDrain
import to.bitkit.ext.paykitBalances
import to.bitkit.ext.paykitSats
import to.bitkit.ext.runSuspendCatching
import to.bitkit.flags.PaykitFeatureFlags
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.models.toCoreNetwork
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import to.bitkit.utils.ServiceError
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import breez_sdk_spark.PaymentStatus as SparkPaymentStatus

/**
 * Routes a Paykit payment through a Pubky Swaps provider when no balance the wallet holds reaches the payee's on-chain
 * endpoint. bitkit-core picks the provider and checks its quote, contract and hold invoice; the wallet pays the hold
 * invoice from spending and bitkit-core claims the provider's lockup straight to the payee's address.
 */
@Singleton
class PubkySwapsRouteRepo @Inject constructor(
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val keychain: Keychain,
    private val pubkyRepo: PubkyRepo,
    private val lightningRepo: LightningRepo,
    private val cacheStore: CacheStore,
    private val addressReservationRepo: PrivatePaykitAddressReservationRepo,
) {
    companion object {
        private const val TAG = "PubkySwapsRouteRepo"
        private const val CLAIM_FEE_RATE_SAT_VB = 2uL
        private val POLL_INTERVAL = 2.seconds
        private val CLAIM_TIMEOUT = 10.minutes

        /** How often a swap is advanced in the background, so bitkit-core rebroadcasts its claim until it confirms. */
        private val CONFIRMATION_POLL_INTERVAL = 30.seconds

        /** The most providers bitkit-core asks in one restore; it reports the others incomplete. */
        private const val MAX_RESTORE_PROVIDERS = 30

        /** How many times a restore asks the providers whose swap list it read only in part. */
        private const val RESTORE_ATTEMPTS = 3

        /** How long a restore waits before asking again the providers it read only in part. */
        private val RESTORE_RETRY_INTERVAL = 1.minutes

        /** How many intervals a restore waits for Spark to list its sends before it gives up on this contact list. */
        private const val SPARK_WAITS = 60
    }

    private val scope = appScope(ioDispatcher, TAG)

    /** Bumped by each wallet wipe, which ends the wiped wallet's restore. */
    private val wipes = MutableStateFlow(0L)

    /** Swaps a caller awaits the claim of, which no resume advances beside it. */
    private val claiming = ConcurrentHashMap.newKeySet<String>()

    /** The loop advancing each swap in the background, one per swap. */
    private val advancing = ConcurrentHashMap<String, Job>()

    /** The parent of this wallet's claim waits, which a wipe cancels, so a wait starting meanwhile stops too. */
    @Volatile
    private var walletJob = SupervisorJob()

    /** Swaps this session committed, which the send flow drives, so a restore listing them leaves them alone. */
    private val committed = ConcurrentHashMap.newKeySet<String>()

    /** Swaps whose hold payment failed this session, which nothing advances again. */
    private val dropped = ConcurrentHashMap.newKeySet<String>()

    /** The calls in which bitkit-core can write a swap's record. They go on when their caller is cancelled. */
    private val recordCalls = ConcurrentHashMap.newKeySet<Job>()

    private val isWatchingHolds = AtomicBoolean(false)

    val isEnabled: Boolean get() = PaykitFeatureFlags.arePaymentsAvailable && Env.isPubkySwapsRouteEnabled

    /** Asks every known provider for a quote, or only [provider] when the user already reviewed its swap. */
    suspend fun route(
        amountSats: ULong,
        endpoints: List<PaykitEndpoint>,
        lightningSpendableSats: ULong,
        onchainSpendableSats: ULong,
        provider: String? = null,
    ): Result<PaykitRoute> = withSecrets { mnemonic, passphrase, _ ->
        val candidates = provider?.let(::listOf) ?: candidates()
        Logger.debug("Routing Paykit payment via '${candidates.map(PubkyPublicKeyFormat::redacted)}'", context = TAG)
        pubkySwapsRoutePaykitPayment(
            request = PaykitRouteRequest(
                amount = paykitSats(amountSats),
                contactEndpoints = endpoints,
                balances = paykitBalances(lightningSpendableSats, onchainSpendableSats, Env.network),
                providers = candidates,
                feeRateSatVb = CLAIM_FEE_RATE_SAT_VB,
                serviceLegs = emptyList(),
            ),
            network = Env.network.toCoreNetwork(),
            mnemonic = mnemonic,
            bip39Passphrase = passphrase,
        )
    }

    /**
     * Rebuilds the swaps this wallet started from each provider's listing, after a restore from the seed, emitting the
     * swaps each restore found. It restores again whenever the contacts change, as a deferred Pubky session loads them
     * late, and a few times for providers whose list it read only in part; each restore asks only the providers not
     * yet read in full. It ends when the wallet is wiped.
     */
    fun restoredSwaps(): Flow<RestoredPubkySwaps> = channelFlow {
        val wallet = wipes.value
        val run = RestoreRun()
        val restore = launch {
            // A running restore finishes before the next contact list starts one, so none is cut short.
            val contactKeys = pubkyRepo.contacts.map { contacts -> contacts.map { it.publicKey }.toSet() }
            contactKeys.distinctUntilChanged().conflate().collect {
                var attempts = 0
                var sparkWaits = 0
                while (attempts < RESTORE_ATTEMPTS && sparkWaits < SPARK_WAITS) {
                    val swaps = restoreSwaps(run).getOrElse {
                        // Spark not listing its sends yet uses no attempt: the restore waits for it.
                        if (it is SparkSendsUnlistedError) {
                            Logger.info("Waiting for Spark before restoring Pubky Swaps routes", context = TAG)
                            sparkWaits++
                        } else {
                            Logger.warn("Failed to restore Pubky Swaps routes", it, context = TAG)
                            attempts++
                        }
                        null
                    }
                    if (swaps != null) {
                        if (swaps.restored.isNotEmpty() || swaps.known.isNotEmpty()) send(swaps)
                        if (swaps.incompleteProviders.isEmpty()) return@collect
                        attempts++
                    }
                    if (attempts < RESTORE_ATTEMPTS && sparkWaits < SPARK_WAITS) delay(RESTORE_RETRY_INTERVAL)
                }
            }
        }
        val wiped = launch {
            wipes.first { it != wallet }
            restore.cancel()
        }
        restore.join()
        wiped.cancel()
    }

    /** Stops the wiped wallet's restore and background swaps, so a wallet restored next starts from nothing. */
    fun resetForWipe() {
        wipes.update { it + 1 }
        walletJob.cancel()
        walletJob = SupervisorJob()
        advancing.values.forEach { it.cancel() }
        advancing.clear()
        committed.clear()
        dropped.clear()
    }

    /**
     * Waits after [resetForWipe] until bitkit-core ended the calls under way, as one can still write its swap's record.
     * None is cut short, as it can be broadcasting a claim. Throws when one takes too long.
     */
    suspend fun awaitStoppedWork() = awaitWipeDrain {
        // Never copied with toList(), which throws when the last call ends between its size check and its read.
        while (recordCalls.isNotEmpty()) for (call in recordCalls) call.join()
    }

    /**
     * The listing does not carry the contact's address, so a restored swap claims to a fresh Savings address.
     * bitkit-core checks each listed lockup against the Lightning payment this wallet sent for its hash. Swaps already
     * on record keep the destination they were committed with.
     */
    private suspend fun restoreSwaps(
        run: RestoreRun
    ): Result<RestoredPubkySwaps> = withSecrets { mnemonic, passphrase, wallet ->
        val providers = candidates().filterNot { bare(it) in run.restoredProviders }
        if (providers.isEmpty()) return@withSecrets RestoredPubkySwaps(emptyList(), emptyList())
        // One address for the whole run, so restores asked again reveal no unused addresses.
        val payoutAddress = run.payoutAddress
            ?: addressReservationRepo.nextSavingsAddress().getOrThrow().also { run.payoutAddress = it }
        val sentPayments = sentPayments()
        val restored = mutableListOf<String>()
        val known = mutableListOf<String>()
        val incomplete = mutableListOf<String>()
        val readInFull = mutableListOf<String>()
        // bitkit-core asks at most MAX_RESTORE_PROVIDERS providers at once, so a contact past them gets its own call.
        providers.chunked(MAX_RESTORE_PROVIDERS).forEach { chunk ->
            val report = runSuspendCatching {
                recording(wallet) {
                    pubkySwapsRestore(
                        providers = chunk,
                        sentPayments = sentPayments,
                        electrumUrl = Env.electrumServerUrl,
                        payoutAddress = payoutAddress,
                        feeRateSatVb = CLAIM_FEE_RATE_SAT_VB,
                        network = Env.network.toCoreNetwork(),
                        mnemonic = mnemonic,
                        bip39Passphrase = passphrase,
                    )
                }
            }.getOrElse {
                // Its providers are asked again, while the swaps earlier calls restored are tracked and reported now:
                // bitkit-core keeps them, so a later restore would only call them known.
                Logger.warn("Failed to restore Pubky Swaps routes from '${chunk.size}' providers", it, context = TAG)
                incomplete += chunk
                return@forEach
            }
            restored += report.restored
            known += report.known
            incomplete += report.incompleteProviders
            val incompleteBare = report.incompleteProviders.map(::bare).toSet()
            readInFull += chunk.map(::bare).filterNot { it in incompleteBare }
        }
        // Only a restore that returned its swaps marks their providers read, so a failed one asks them again.
        run.restoredProviders += readInFull
        if (incomplete.isNotEmpty()) {
            val providers = incomplete.map(PubkyPublicKeyFormat::redacted)
            Logger.warn("Swap lists incomplete from '$providers'", context = TAG)
        }
        // A swap committed or dropped this session is the send flow's, so a later restore pass never takes it up again.
        known.removeAll { it in committed || it in dropped }
        track(restored + known)
        RestoredPubkySwaps(
            restored = restored.filter(run.reportedSwaps::add),
            known = known.filter(run.reportedSwaps::add),
            incompleteProviders = incomplete,
        )
    }

    private fun bare(pubky: String): String {
        val key = pubky.trim().removePrefix("pubky://")
        return key.removePrefix("pubky").takeIf { it.length == PUBKY_KEY_LENGTH } ?: key
    }

    /**
     * The Lightning payments this wallet sent, pending or settled, by hash and the amount paid to the payee: the
     * node's and Spark's, as a swap's hold invoice may have gone out through either.
     */
    private suspend fun sentPayments(): List<PubkySwapSentPayment> {
        val spark = lightningRepo.sparkLightningSends() ?: throw SparkSendsUnlistedError()
        return nodeSentPayments() + spark.map {
            PubkySwapSentPayment(paymentHashHex = it.paymentHash, amountSat = it.sats, settled = it.settled)
        }
    }

    private suspend fun nodeSentPayments(): List<PubkySwapSentPayment> =
        lightningRepo.getPayments().getOrThrow().mapNotNull { payment ->
            val kind = payment.kind as? PaymentKind.Bolt11 ?: return@mapNotNull null
            val amountMsat = payment.amountMsat ?: return@mapNotNull null
            if (payment.direction != PaymentDirection.OUTBOUND || payment.status == PaymentStatus.FAILED) {
                return@mapNotNull null
            }
            PubkySwapSentPayment(
                paymentHashHex = kind.hash,
                amountSat = amountMsat / 1000u,
                settled = payment.status == PaymentStatus.SUCCEEDED,
            )
        }

    /** Providers come from the user's own graph: every contact is asked for its swap offer. */
    private fun candidates(): List<String> =
        (Env.pubkySwapsProviders + pubkyRepo.contacts.value.map { it.publicKey }).distinct()

    /** Commits the quote and keeps its swap until its claim confirms or it fails, so a later start resumes it. */
    suspend fun commit(quoteId: String): Result<PubkySwapRoutePayment> = withSecrets { mnemonic, passphrase, wallet ->
        recording(wallet) { pubkySwapsCommitRoute(quoteId, Env.electrumServerUrl, mnemonic, passphrase) }.also {
            committed.add(it.swapId)
            track(listOf(it.swapId))
        }
    }

    /** Records the hold payment of a committed swap, so its failure stops the swap, also after a restart. */
    suspend fun watchHold(swapId: String, holdPaymentHash: String) {
        runSuspendCatching {
            cacheStore.update { it.copy(pubkySwapHoldHashes = it.pubkySwapHoldHashes + (swapId to holdPaymentHash)) }
        }.onFailure { Logger.warn("Failed to record hold payment of Pubky Swaps route '$swapId'", it, context = TAG) }
    }

    /**
     * Advances each swap a closed app left unfinished until its claim confirms or it fails: the provider settles the
     * hold invoice once it sees the claim, so a claim that never confirms could leave the contact unpaid.
     */
    fun resumeUnfinishedSwaps() {
        watchHoldFailures()
        // Under the wallet's job, so a wipe meanwhile stops it and any swap of the wiped wallet it would advance.
        val job = walletJob
        scope.launch(job) {
            cacheStore.data.first().unfinishedPubkySwaps
                .filterNot { it in claiming }
                .forEach { advanceInBackground(it, job) }
        }
    }

    private fun watchHoldFailures() {
        if (!isWatchingHolds.compareAndSet(false, true)) return
        scope.launch {
            lightningRepo.nodeEvents.collect { event ->
                val hash = (event as? Event.PaymentFailed)?.paymentHash ?: return@collect
                val holds = cacheStore.data.first().pubkySwapHoldHashes
                // An earlier attempt failing says nothing of a retry still pending or paid, so the swap keeps going.
                holds.filterValues { it.equals(hash, ignoreCase = true) }.keys.filter { isHoldFailed(it) }.forEach {
                    Logger.info("Stopping Pubky Swaps route '$it' after its hold payment failed", context = TAG)
                    dropFailedSwap(it)
                }
            }
        }
    }

    private suspend fun isHoldFailed(swapId: String): Boolean {
        val hash = cacheStore.data.first().pubkySwapHoldHashes[swapId] ?: return false
        return isHoldPaymentFailed(hash)
    }

    /**
     * Whether the hold payment with [hash] failed on every rail: it goes out over the node or Spark, which shares its
     * hash and decides a send the node failed. Unknown reads as not failed.
     */
    suspend fun isHoldPaymentFailed(hash: String): Boolean {
        // A node that can't list its payments can't tell, so the hold is not called failed on Spark's word alone.
        val payments = lightningRepo.getPayments().getOrNull() ?: return false
        // The node lists payments in no order, so any pending or paid outbound attempt, such as a retry, keeps it.
        val attempts = payments.filter {
            it.direction == PaymentDirection.OUTBOUND &&
                (it.kind as? PaymentKind.Bolt11)?.hash.equals(hash, ignoreCase = true)
        }
        if (attempts.any { it.status == PaymentStatus.PENDING || it.status == PaymentStatus.SUCCEEDED }) return false
        return when (val spark = runSuspendCatching { lightningRepo.sparkLightningSend(hash) }.getOrNull()) {
            is SparkLightningSend.Found -> spark.status == SparkPaymentStatus.FAILED
            SparkLightningSend.NotFound -> attempts.isNotEmpty()
            SparkLightningSend.Unavailable, null -> false
        }
    }

    /**
     * Advance the swap until bitkit-core broadcasts the claim to the contact, returning the claim txid. The provider
     * settles the hold invoice once it sees the claim, so the payment is done; the claim is still advanced in the
     * background so bitkit-core rebroadcasts it until it confirms. [holdFailure] completing normally means the hold
     * payment failed: the provider never funds that swap, so advancing stops with [PubkySwapHoldFailedException].
     */
    // Runs on the app scope: the swap keeps advancing towards its claim when the caller, such as a cleared screen,
    // stops waiting.
    suspend fun awaitClaim(
        swapId: String,
        timeout: Duration = CLAIM_TIMEOUT,
        holdFailure: Job? = null,
    ): Result<String> = awaitClaim(swapId, timeout, holdFailure, walletJob)

    // [job] is the wallet's job when the claim was asked for: a wipe meanwhile replaces it, and this swap's loop stays
    // with the wiped wallet.
    private suspend fun awaitClaim(swapId: String, timeout: Duration, holdFailure: Job?, job: Job): Result<String> =
        scope.async(job) {
            if (swapId in dropped) return@async Result.failure(PubkySwapHoldFailedException(swapId))
            claiming.add(swapId)
            try {
                awaitClaimOnce(swapId, timeout, holdFailure, job)
            } finally {
                claiming.remove(swapId)
            }
        }.await()

    private suspend fun awaitClaimOnce(
        swapId: String,
        timeout: Duration,
        holdFailure: Job?,
        job: Job,
    ): Result<String> =
        coroutineScope {
            var lastFailure: Throwable? = null
            val poll = async {
                withTimeoutOrNull(timeout) {
                    pollClaim(swapId, POLL_INTERVAL, untilConfirmed = false) { lastFailure = it }
                }
            }
            // A cancelled watch, as on a cleared screen, says nothing about the hold payment, so the swap keeps
            // advancing.
            val holdFailed = CompletableDeferred<Unit>()
            val handle = holdFailure?.invokeOnCompletion { if (it == null) holdFailed.complete(Unit) }
            val isHoldFailed = select {
                poll.onJoin { false }
                holdFailed.onJoin { true }
            }
            handle?.dispose()
            if (isHoldFailed) {
                poll.cancel()
                untrack(swapId)
                return@coroutineScope Result.failure(PubkySwapHoldFailedException(swapId))
            }
            when (val claim = poll.await()) {
                null -> {
                    // The provider may still settle the hold payment, so the swap keeps advancing towards its claim.
                    advanceInBackground(swapId, job)
                    Result.failure(PubkySwapClaimTimeoutException(swapId, lastFailure))
                }
                else -> claim.onSuccess { advanceInBackground(swapId, job) }.onFailure {
                    if (it is PubkySwapHoldFailedException) dropped.add(swapId)
                    untrack(swapId)
                }
            }
        }

    /** Drives the swap to its claim on the app scope, so it advances while nobody awaits it, then runs [onClaim]. */
    fun claimInBackground(swapId: String, onClaim: suspend (String) -> Unit) {
        val job = walletJob
        scope.launch(job) { awaitClaim(swapId, CLAIM_TIMEOUT, holdFailure = null, job).onSuccess { onClaim(it) } }
    }

    /**
     * The claim txid once bitkit-core broadcast it, after advancing the swap once; null while it isn't claimed yet.
     * Fails with [PubkySwapFailedException] for a swap bitkit-core failed.
     */
    suspend fun claimTxid(swapId: String): Result<String?> =
        advance(swapId).mapCatching {
            when (val state = it.state) {
                is PubkySwapRouteState.Claimed -> state.txid
                is PubkySwapRouteState.ClaimBroadcast -> state.txid
                is PubkySwapRouteState.Failed -> throw PubkySwapFailedException(swapId, state.reason)
                else -> null
            }
        }

    private fun advanceInBackground(swapId: String, job: Job) {
        if (!job.isActive || advancing.containsKey(swapId) || swapId in dropped) return
        val loop = scope.launch(job, start = CoroutineStart.LAZY) { awaitConfirmation(swapId) }
        if (advancing.putIfAbsent(swapId, loop) != null) {
            loop.cancel()
            return
        }
        // Also clears a loop a wipe cancelled before it started, which never runs its body, so a restored wallet
        // advances that swap again.
        loop.invokeOnCompletion { advancing.remove(swapId, loop) }
        loop.start()
    }

    /**
     * Stops a swap whose hold payment failed or never went out: the provider never funds it, so advancing it would
     * only poll until bitkit-core gives up.
     */
    suspend fun dropFailedSwap(swapId: String) {
        dropped.add(swapId)
        advancing.remove(swapId)?.cancel()
        untrack(swapId)
    }

    private suspend fun awaitConfirmation(swapId: String) {
        pollClaim(swapId, CONFIRMATION_POLL_INTERVAL, untilConfirmed = true) {}
            .onFailure { if (it is PubkySwapHoldFailedException) dropped.add(swapId) }
            .onSuccess { Logger.info("Confirmed Pubky Swaps claim '$it' for '$swapId'", context = TAG) }
            .onFailure { Logger.warn("Failed to confirm Pubky Swaps claim for '$swapId'", it, context = TAG) }
        untrack(swapId)
    }

    // A failed write never fails the swap it records: the commit already happened.
    private suspend fun track(swapIds: List<String>) {
        if (swapIds.isEmpty()) return
        runSuspendCatching {
            cacheStore.update { it.copy(unfinishedPubkySwaps = (it.unfinishedPubkySwaps + swapIds).distinct()) }
        }.onFailure { Logger.warn("Failed to record unfinished Pubky Swaps routes '$swapIds'", it, context = TAG) }
    }

    private suspend fun untrack(swapId: String) {
        runSuspendCatching {
            cacheStore.update {
                it.copy(
                    unfinishedPubkySwaps = it.unfinishedPubkySwaps - swapId,
                    pubkySwapHoldHashes = it.pubkySwapHoldHashes - swapId,
                )
            }
        }.onFailure { Logger.warn("Failed to drop finished Pubky Swaps route '$swapId'", it, context = TAG) }
    }

    // A hold the send flow recorded is kept, and a swap finished, dropped or wiped since the advance gets none.
    // Returns whether this call recorded the hold.
    private suspend fun recordHold(swapId: String, holdPaymentHash: String, wallet: Long): Boolean {
        if (holdPaymentHash.isEmpty() || swapId in dropped) return false
        var isRecorded = false
        runSuspendCatching {
            cacheStore.update {
                isRecorded = false
                val isRecordable = swapId in it.unfinishedPubkySwaps && swapId !in it.pubkySwapHoldHashes
                if (!isRecordable || wipes.value != wallet) return@update it
                isRecorded = true
                it.copy(pubkySwapHoldHashes = it.pubkySwapHoldHashes + (swapId to holdPaymentHash))
            }
        }.onFailure {
            isRecorded = false
            Logger.warn("Failed to record hold payment of Pubky Swaps route '$swapId'", it, context = TAG)
        }
        return isRecorded
    }

    private suspend fun pollClaim(
        swapId: String,
        interval: Duration,
        untilConfirmed: Boolean,
        onPending: (Throwable) -> Unit,
    ): Result<String> {
        // The send flow watches the hold of a swap it committed, so its claim wait leaves the hold to it. Every other
        // wait checks the hold before each advance: an earlier lookup may have failed, or found it pending or Spark
        // not yet synced.
        val checksHold = untilConfirmed || swapId !in committed
        while (true) {
            // A swap whose hold failed, also while the app was closed or over Spark, is never funded. The lookup goes
            // first, so a drop that lands during it, as on the node's failure event, still stops the swap here.
            if (checksHold && isHoldFailed(swapId) || swapId in dropped) {
                return Result.failure(PubkySwapHoldFailedException(swapId))
            }
            val wallet = wipes.value
            // A failed advance, such as a transient Electrum error, is retried: the swap is already funded. A swap
            // bitkit-core has no record of, as one carried over by a metadata backup, never advances, so it ends here.
            val advance = advance(swapId)
            advance.exceptionOrNull()?.let { if (it is PubkySwapException.NotFound) return Result.failure(it) }
            // A restored swap has no hold payment on record, so the hash bitkit-core reports lets its failure stop it.
            val isNewHold = advance.getOrNull()?.let { recordHold(swapId, it.paymentHashHex, wallet) } == true
            val state = advance
                .onFailure {
                    Logger.warn("Failed to advance Pubky Swaps route '$swapId'", it, context = TAG)
                    onPending(it)
                }
                .getOrNull()?.state
            when (state) {
                is PubkySwapRouteState.Claimed -> return Result.success(state.txid)
                is PubkySwapRouteState.ClaimBroadcast if !untilConfirmed -> return Result.success(state.txid)
                is PubkySwapRouteState.Failed -> return Result.failure(AppError(state.reason))
                null -> Unit
                else -> {
                    Logger.debug("Pubky Swaps route '$swapId': $state", context = TAG)
                    onPending(AppError("Swap '$swapId' not claimed yet: '$state'"))
                }
            }
            // The node's failure event matched no swap while this hold was not on record, so it is checked now rather
            // than after the pause.
            if (isNewHold && checksHold && isHoldFailed(swapId)) {
                return Result.failure(PubkySwapHoldFailedException(swapId))
            }
            delay(interval)
        }
    }

    private suspend fun advance(swapId: String): Result<PubkySwapRouteStatus> =
        withSecrets { mnemonic, passphrase, wallet ->
            recording(wallet) { pubkySwapsAdvance(swapId, mnemonic, passphrase) }
        }

    // [wallet] is the value of [wipes] from before the secrets were read.
    // It runs at once on the caller's thread, so a wipe never finds a call listed here that has yet to start.
    private suspend fun <T> recording(wallet: Long, call: suspend () -> T): T =
        scope.async(start = CoroutineStart.UNDISPATCHED) {
            val running = coroutineContext.job
            recordCalls.add(running)
            running.invokeOnCompletion { recordCalls.remove(running) }
            // Only once it is listed: a wipe beginning now waits for the call, and one that began before is seen here.
            if (keychain.isWipePendingOrUnreadable() || wipes.value != wallet) throw PubkySwapWalletWipedException()
            call()
        }.await()

    private suspend fun <T> withSecrets(
        block: suspend (mnemonic: String, passphrase: String?, wallet: Long) -> T,
    ): Result<T> = withContext(ioDispatcher) {
        runSuspendCatching {
            val wallet = wipes.value
            // A wipe raises the count before it erases the secrets, and is pending until they are gone. So none read
            // here belong to a wallet the count already left behind.
            if (keychain.isWipePendingOrUnreadable()) throw PubkySwapWalletWipedException()
            val mnemonic = keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)
                ?: throw ServiceError.MnemonicNotFound()
            val passphrase = keychain.loadString(Keychain.Key.BIP39_PASSPHRASE.name)
            block(mnemonic, passphrase, wallet)
        }
    }
}

/** Length of a z-base-32 encoded pubky without its prefix. */
private const val PUBKY_KEY_LENGTH = 52

/**
 * The swaps a restore found: those rebuilt now claim to Savings, those already on record keep their destination. The
 * providers it read only in part are asked again.
 */
data class RestoredPubkySwaps(
    val restored: List<String>,
    val known: List<String>,
    val incompleteProviders: List<String> = emptyList(),
)

/** The wallet was wiped, or is being wiped, before the swap call started, so the call never starts. */
class PubkySwapWalletWipedException : AppError("Wallet wiped before the swap call started")

/** The swap's hold payment failed, so the provider never funds its lockup and the swap is not advanced further. */
class PubkySwapHoldFailedException(swapId: String) : AppError("Hold payment of swap '$swapId' failed")

/** bitkit-core failed the swap: it never pays its destination. */
class PubkySwapFailedException(swapId: String, reason: String) : AppError("Swap '$swapId' failed: '$reason'")

/** A claim wait that ran out with the swap still open: its hold payment may yet settle. */
class PubkySwapClaimTimeoutException(swapId: String, cause: Throwable?) :
    AppError("Swap '$swapId' not claimed yet", cause)

private class RestoreRun {
    val restoredProviders = mutableSetOf<String>()
    val reportedSwaps = mutableSetOf<String>()
    var payoutAddress: String? = null
}

private class SparkSendsUnlistedError : AppError("Spark can't list its sends yet")
