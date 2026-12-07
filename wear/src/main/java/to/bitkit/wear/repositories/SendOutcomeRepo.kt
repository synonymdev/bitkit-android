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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import to.bitkit.wear.data.SendMonitor
import to.bitkit.wear.data.UncertainSendStore
import to.bitkit.wear.data.WatchedOutcome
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
 * screen that waits for it ([awaitLive]) or else into [outcomes], which the app shows once no screen is up that it
 * must not cover. The outcome stays remembered with the payment until it was shown ([consume]), so one that was
 * found while the app was off screen is still told after Android stopped the process.
 * A QuickPay payment that failed after all is taken out of its day's count, and the balance is synced again
 * ([WalletRepo.syncBalance]), so what a failed payment gives back shows at once.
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

    /**
     * The outcomes the wearer was not shown yet, the oldest first, also those an earlier run of the app found.
     * [consume] takes one out once it was shown.
     */
    val outcomes: StateFlow<List<SendOutcome>> = _outcomes.asStateFlow()

    private val restored = scope.launch { restore() }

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
     * a second count for it is taken out again; one whose outcome is known and still to be shown is left as it is.
     * Spark's list is compared at once, for an outcome that arrived meanwhile. A payment that cannot be remembered
     * is only not announced: Activity still shows how it ended. Nothing is remembered for a wallet that is being
     * wiped or is gone, whose settings the wipe already cleared.
     */
    suspend fun watch(id: String, reservation: QuickPayReservation?): Unit = withContext(ioDispatcher) {
        runSuspendCatching {
            mutex.withLock {
                val known = store.watched().firstOrNull { it.id == id }
                if (known?.outcome != null) return@withLock
                val day = known?.quickPayDay
                // A second count on the same day is the same payment counted twice. One on a later day stays, as
                // that day's cap is the one that applies now, and the entry follows it.
                if (day != null && (reservation == null || reservation.dayKey == day)) {
                    reservation?.let { quickPayRepo.release(it) }
                    return@withLock
                }
                store.watch(WatchedSend(id, reservation?.dayKey, reservation?.cents ?: 0L))
                if (isWalletGone()) store.unwatch(id)
            }
        }.onFailure { Logger.warn("Failed to watch the payment '$id'", it, context = TAG) }
        check()
    }

    /**
     * Notes how the payment [id] ended ([outcome]), as the send that just ended learned it: an earlier attempt watched
     * under the same id, of unknown outcome, is resolved with it. Its outcome is then told by whoever shows it first:
     * the send screen, which [consume]s it once its wearer read it, or else the overlay, as when the wearer left
     * during the retry. What QuickPay counted for the attempt is taken out when it failed. Returns the day QuickPay
     * counted the watched attempt on, if it did, so the caller takes out a second count on that same day.
     */
    suspend fun settle(id: String, outcome: WatchedOutcome): String? = withContext(ioDispatcher) {
        runSuspendCatching {
            mutex.withLock {
                if (sparkService.isWiping) return@withLock null
                val watched = store.watched().firstOrNull { it.id == id } ?: return@withLock null
                val day = watched.quickPayDay
                // An outcome found already had its count handled then, and is told from the queue.
                if (watched.outcome != null || !store.resolve(id, outcome)) return@withLock day
                releaseConnection(id)
                if (!outcome.isSent && day != null) {
                    quickPayRepo.release(QuickPayReservation(day, watched.quickPayCents))
                }
                Logger.info("Resolved watched payment '$id' from its retry", context = TAG)
                deliver(SendOutcome(id, outcome.amountSats, outcome.isSent))
                day
            }
        }.onFailure { Logger.warn("Failed to settle the payment '$id'", it, context = TAG) }.getOrNull()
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
     * it in place of [outcomes], also one that was found just before the caller waited. The caller shows it and
     * then calls [consume], or leaves it to [outcomes] with [enqueue]. A caller that stops waiting leaves the
     * outcome to [outcomes]: none is lost between the two.
     */
    suspend fun awaitLive(id: String): SendOutcome {
        val claim = CompletableDeferred<SendOutcome>()
        claims[id] = claim
        takeQueued(id)?.let { if (!claim.complete(it)) enqueue(it) }
        return try {
            claim.await().also { claims.remove(id, claim) }
        } catch (e: CancellationException) {
            claims.remove(id, claim)
            claim.cancel()
            // An outcome that arrived just as the caller stopped waiting is told by the overlay instead.
            if (!claim.isCancelled) withContext(NonCancellable) { enqueue(claim.await()) }
            throw e
        }
    }

    /**
     * Waits until the wearer was shown every outcome known by now: Spark's list is compared first, for a payment
     * that ended while the app was closed, and then [outcomes] has to empty. A send flow waits here before it shows
     * anything of its own, so the end of an earlier payment is always told before the next one's result.
     */
    suspend fun awaitTold() {
        restored.join()
        withContext(ioDispatcher) { check() }
        outcomes.first { it.isEmpty() }
    }

    /** Leaves [outcome] to [outcomes] after all, as when the screen that awaited it cannot show it now. */
    fun enqueue(outcome: SendOutcome) = _outcomes.update { queue ->
        if (queue.any { it.id == outcome.id }) queue else queue + outcome
    }

    /**
     * Forgets the outcome of the payment [id] once it was shown: it leaves [outcomes] and is not told again, also
     * after a restart. The caller cannot cancel it half way. An outcome that cannot be forgotten is at worst told
     * once more by the next run of the app.
     */
    suspend fun consume(id: String): Unit = withContext(ioDispatcher + NonCancellable) {
        mutex.withLock {
            runSuspendCatching { store.unwatch(id) }
                .onFailure { Logger.warn("Failed to forget the shown payment '$id'", it, context = TAG) }
            _outcomes.update { queue -> queue.filter { it.id != id } }
        }
    }

    private fun takeQueued(id: String): SendOutcome? {
        var taken: SendOutcome? = null
        _outcomes.update { queue ->
            taken = queue.firstOrNull { it.id == id }
            queue.filter { it.id != id }
        }
        return taken
    }

    private suspend fun restore() {
        runSuspendCatching {
            mutex.withLock {
                val resolved = store.watched().filter { it.outcome != null }
                if (isWalletGone()) return@withLock
                resolved.reversed().forEach { send ->
                    send.outcome?.let { enqueue(SendOutcome(send.id, it.amountSats, it.isSent)) }
                }
            }
        }.onFailure { Logger.warn("Failed to read the outcomes that were not shown", it, context = TAG) }
    }

    private fun isWalletGone(): Boolean {
        val status = walletRepo.walletState.value.status
        return sparkService.isWiping || status == WalletStatus.Missing || status == WalletStatus.Removed
    }

    private suspend fun onEvent(event: SdkEvent) = when (event) {
        is SdkEvent.PaymentSucceeded -> resolve(event.payment)
        is SdkEvent.PaymentFailed -> resolve(event.payment)
        is SdkEvent.Synced -> check()
        else -> Unit
    }

    private suspend fun check() {
        runSuspendCatching {
            if (sparkService.isWiping) return@runSuspendCatching
            val ids = store.watched().filter { it.outcome == null }.mapTo(HashSet()) { it.id }
            if (ids.isEmpty()) return@runSuspendCatching
            sparkService.listPayments().filter { it.id in ids }.forEach { resolve(it) }
        }.onFailure { Logger.warn("Failed to compare the watched payments with the list", it, context = TAG) }
    }

    private suspend fun resolve(payment: Payment) {
        if (payment.status == PaymentStatus.PENDING || sparkService.isWiping) return
        val isSent = payment.status == PaymentStatus.COMPLETED
        val amountSats = payment.amount.toLong().toULong()
        mutex.withLock {
            // A wipe that began meanwhile ends in the queue being emptied, which waits for this lock.
            if (sparkService.isWiping) return
            val watched = store.watched().firstOrNull { it.id == payment.id && it.outcome == null } ?: return
            // Noted before it is told, so an outcome is found once and a count is never taken out twice, and kept
            // until it was shown, so it is still told when the process ends before the wearer looks.
            if (!store.resolve(payment.id, WatchedOutcome(isSent, amountSats))) return
            releaseConnection(payment.id)
            val day = watched.quickPayDay
            if (!isSent && day != null) quickPayRepo.release(QuickPayReservation(day, watched.quickPayCents))
            Logger.info("Resolved watched payment '${payment.id}' as '${payment.status}'", context = TAG)
            deliver(SendOutcome(payment.id, amountSats, isSent))
        }
        // Off the caller, which is Spark's event stream or a wallet start: the outcome is told at once, and the
        // balance follows the sync.
        scope.launch {
            walletRepo.syncBalance()
                .onFailure { Logger.warn("Failed to refresh the balance after a watched payment", it, context = TAG) }
        }
    }

    private fun deliver(outcome: SendOutcome) {
        val claim = claims.remove(outcome.id)
        if (claim == null || !claim.complete(outcome)) enqueue(outcome)
    }

    private suspend fun clear() {
        mutex.withLock { _outcomes.update { emptyList() } }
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
