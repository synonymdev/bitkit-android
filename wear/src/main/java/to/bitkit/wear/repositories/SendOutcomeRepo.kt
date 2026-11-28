package to.bitkit.wear.repositories

import breez_sdk_spark.Payment
import breez_sdk_spark.PaymentStatus
import breez_sdk_spark.SdkEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import to.bitkit.wear.data.SendMonitor
import to.bitkit.wear.data.UncertainSendStore
import to.bitkit.wear.data.WatchedSend
import to.bitkit.wear.di.IoDispatcher
import to.bitkit.wear.ext.runSuspendCatching
import to.bitkit.wear.services.WatchSparkService
import to.bitkit.wear.utils.Logger
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.minutes

/**
 * Tells the wearer how a payment ended that the watch reported as pending or of unknown outcome. Such a payment is
 * remembered in [UncertainSendStore], across restarts, until Spark shows it completed or failed: by a payment event
 * while the app is open, or by Spark's list, which is compared after every sync and whenever the wallet becomes
 * ready, since the first sync after a reconnect updates the list without an event. Its outcome then goes to the
 * screen that waits for it ([awaitLive]) or else into [outcomes], which the app shows over whatever screen is up.
 * A QuickPay payment that failed after all is taken out of its day's count.
 *
 * It also keeps Spark connected for a payment that is settling: see [holdConnection].
 */
@Singleton
class SendOutcomeRepo @Inject constructor(
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val sparkService: WatchSparkService,
    private val walletRepo: WalletRepo,
    private val store: UncertainSendStore,
    private val quickPayRepo: QuickPayRepo,
    private val sendMonitor: SendMonitor,
) {
    companion object {
        private const val TAG = "SendOutcomeRepo"

        /**
         * How long after Spark took a payment the connection is held for it to settle: the time the SDK itself keeps
         * checking a Lightning payment for, about three minutes.
         */
        val SETTLE_HOLD = 3.minutes
    }

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)

    private val mutex = Mutex()

    private val holds = HashMap<String, Job>()

    private val claims = ConcurrentHashMap<String, CompletableDeferred<SendOutcome>>()

    private val _outcomes = MutableStateFlow<List<SendOutcome>>(emptyList())

    /** The outcomes the wearer was not shown yet, the oldest first. [consume] takes one out once it was shown. */
    val outcomes: StateFlow<List<SendOutcome>> = _outcomes.asStateFlow()

    init {
        scope.launch {
            sparkService.events.collect { event ->
                runSuspendCatching { onEvent(event) }
                    .onFailure { Logger.warn("Failed to follow a watched payment", it, context = TAG) }
            }
        }
        scope.launch {
            walletRepo.walletState.map { it.status }.distinctUntilChanged().collect { status ->
                when (status) {
                    WalletStatus.Ready -> check()
                    WalletStatus.Missing, WalletStatus.Removed -> clear()
                    else -> Unit
                }
            }
        }
    }

    /**
     * Remembers the payment Spark lists under [id], which the wearer is told is pending or of unknown outcome, with
     * what QuickPay counted for it ([reservation]). A payment already remembered keeps what was counted for it, and
     * a second count for it is taken out again. Spark's list is compared at once, for an outcome that arrived
     * meanwhile. A payment that cannot be remembered is only not announced: Activity still shows how it ended.
     */
    suspend fun watch(id: String, reservation: QuickPayReservation?): Unit = withContext(ioDispatcher) {
        runSuspendCatching {
            mutex.withLock {
                val counted = store.watched().firstOrNull { it.id == id }?.takeIf { it.quickPayDay != null }
                if (counted != null) {
                    reservation?.let { quickPayRepo.release(it) }
                    return@withLock
                }
                store.watch(WatchedSend(id, reservation?.dayKey, reservation?.cents ?: 0L))
            }
        }.onFailure { Logger.warn("Failed to watch the payment '$id'", it, context = TAG) }
        check()
    }

    /**
     * Keeps Spark connected for the payment [id], which Spark took from this watch and has not settled, also after
     * the app left the screen: until [releaseConnection], which follows its outcome, or for [SETTLE_HOLD] at most.
     * A lock of the watch still disconnects at once.
     */
    fun holdConnection(id: String) = synchronized(holds) {
        if (id in holds) return@synchronized
        sendMonitor.holdSettling()
        holds[id] = scope.launch {
            delay(SETTLE_HOLD)
            releaseConnection(id)
        }
    }

    fun releaseConnection(id: String) = synchronized(holds) {
        val hold = holds.remove(id) ?: return@synchronized
        sendMonitor.releaseSettling()
        hold.cancel()
    }

    /**
     * Waits for the outcome of the watched payment [id] for as long as the caller shows it as pending, and returns
     * it in place of [outcomes]. A caller that stops waiting leaves the outcome to [outcomes]: none is lost between
     * the two.
     */
    suspend fun awaitLive(id: String): SendOutcome {
        val claim = CompletableDeferred<SendOutcome>()
        claims[id] = claim
        return try {
            claim.await()
        } catch (e: CancellationException) {
            claims.remove(id, claim)
            claim.cancel()
            // An outcome that arrived just as the caller stopped waiting is told by the overlay instead.
            if (!claim.isCancelled) withContext(NonCancellable) { enqueue(claim.await()) }
            throw e
        }
    }

    /** Leaves [outcome] to [outcomes] after all, as when the screen that awaited it cannot show it now. */
    fun enqueue(outcome: SendOutcome) = _outcomes.update { queue ->
        if (queue.any { it.id == outcome.id }) queue else queue + outcome
    }

    /** Takes the outcome of the payment [id] out of [outcomes], once it was shown. */
    fun consume(id: String) = _outcomes.update { queue -> queue.filter { it.id != id } }

    private suspend fun onEvent(event: SdkEvent) = when (event) {
        is SdkEvent.PaymentSucceeded -> resolve(event.payment)
        is SdkEvent.PaymentFailed -> resolve(event.payment)
        is SdkEvent.Synced -> check()
        else -> Unit
    }

    private suspend fun check() {
        runSuspendCatching {
            if (sparkService.isWiping) return@runSuspendCatching
            val ids = store.watched().mapTo(HashSet()) { it.id }
            if (ids.isEmpty()) return@runSuspendCatching
            sparkService.listPayments().filter { it.id in ids }.forEach { resolve(it) }
        }.onFailure { Logger.warn("Failed to compare the watched payments with the list", it, context = TAG) }
    }

    private suspend fun resolve(payment: Payment) {
        if (payment.status == PaymentStatus.PENDING || sparkService.isWiping) return
        val isSent = payment.status == PaymentStatus.COMPLETED
        mutex.withLock {
            val watched = store.watched().firstOrNull { it.id == payment.id } ?: return
            // Forgotten before it is told, so an outcome is never told twice, nor a count taken out twice.
            if (!store.unwatch(payment.id)) return
            releaseConnection(payment.id)
            val day = watched.quickPayDay
            if (!isSent && day != null) quickPayRepo.release(QuickPayReservation(day, watched.quickPayCents))
            Logger.info("Resolved watched payment '${payment.id}' as '${payment.status}'", context = TAG)
            deliver(SendOutcome(payment.id, payment.amount.toLong().toULong(), isSent))
        }
    }

    private fun deliver(outcome: SendOutcome) {
        val claim = claims.remove(outcome.id)
        if (claim == null || !claim.complete(outcome)) enqueue(outcome)
    }

    private fun clear() {
        _outcomes.update { emptyList() }
        val held = synchronized(holds) { holds.keys.toList() }
        held.forEach { releaseConnection(it) }
    }
}

/** How the payment [id] ended that the watch reported as pending or unknown: sent ([isSent]) or failed. */
data class SendOutcome(
    val id: String,
    val amountSats: ULong,
    val isSent: Boolean,
)
