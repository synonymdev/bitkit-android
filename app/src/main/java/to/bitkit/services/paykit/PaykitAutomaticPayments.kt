package to.bitkit.services.paykit

import androidx.annotation.VisibleForTesting
import com.synonym.paykit.NativeWallet
import dagger.Lazy
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import to.bitkit.App
import to.bitkit.async.appScope
import to.bitkit.data.SettingsStore
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.nowMs
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.LightningState
import to.bitkit.utils.Logger
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/** What the user hears of a request an Allowance covers. */
sealed interface PaykitAllowanceEvent {
    data class PaidAutomatically(val counterparty: String, val amountSats: ULong) : PaykitAllowanceEvent

    /** The request is above what the Allowance still pays, so it asks. */
    data class LimitReached(val counterparty: String, val amountSats: ULong) : PaykitAllowanceEvent
}

/** The keys of the requests an Allowance covers that nothing has paid yet. */
data class PaykitCoveredRequests(
    /** Paid now, or waiting a moment for the payee's payment details, so there is nothing to show. */
    val beingPaid: Set<String> = emptySet(),
    /** Shown while they can't be paid yet, but still paid without asking once they can. */
    val waiting: Set<String> = emptySet(),
)

/**
 * Pays the one-time requests an Allowance covers without asking, over Lightning only, and says which ones it does.
 * A subscription's periods are always paid by hand. A payment starts only while the app is on screen. A request also
 * waits for the payee's payment details, the node, the balance and an Allowance that Paykit doesn't pay under yet. One
 * that was refused is the user's until the app restarts or the Allowances change; one that failed, is above the limits
 * or whose payee's details changed is the user's for good, and one that may have gone out is never tried again. Paykit
 * checks the limits and that nothing is paid twice.
 */
@Singleton
class PaykitAutomaticPayments internal constructor(
    private val wallet: () -> NativeWallet?,
    private val requests: () -> PaykitWalletRequests,
    private val allowances: PaykitWalletAllowances,
    private val journal: PaykitAllowanceJournal,
    private val lightning: PayingWallet,
    private val ioDispatcher: CoroutineDispatcher,
    /** Whether Allowances are on, see `SettingsStore.areAllowancesEnabled`. */
    private val isEnabled: Flow<Boolean>,
    /** Whether the open wallet has accounted for what was paid before it opened, which its feed read asks Paykit. */
    private val reconciliation: (NativeWallet) -> PaykitReconciliation,
    private val isAppOnScreen: Flow<Boolean>,
    private val clock: Clock = Clock.System,
) {
    companion object {
        private const val TAG = "PaykitAutomaticPayments"

        /** How many events wait to be told, the latest ones. */
        private const val EVENTS_KEPT = 16

        /** How long a request that waits for its contact's payment details or the end of the feed stays hidden. */
        private val HIDDEN_WAIT = 1.minutes

        /** How far a payee's clock may be ahead of this phone's: Paykit's own tolerance. */
        private val CLOCK_TOLERANCE = 5.minutes

        /** The requests that are over: none of them is paid any more. */
        private val ENDED = setOf(
            PaykitIncomingRequest.Status.PAID,
            PaykitIncomingRequest.Status.DECLINED,
            PaykitIncomingRequest.Status.CANCELLED,
            PaykitIncomingRequest.Status.EXPIRED,
        )
    }

    /** What the Lightning wallet can pay. */
    interface PayingWallet {
        /** Emits when a payment that had to wait can go out. */
        val becameReady: Flow<Unit>

        /** Whether a payment sent now can go out: a node that just started reconnects its channels first. */
        fun isReady(sats: ULong): Boolean
        fun canSend(sats: ULong): Boolean
    }

    private class LightningPayingWallet(private val lightningRepo: Lazy<LightningRepo>) : PayingWallet {
        override val becameReady: Flow<Unit> = flow {
            emitAll(
                lightningRepo.get().lightningState.map { it.nodeLifecycleState.isRunning() to canNodePay(it) }
                    .distinctUntilChanged()
                    .filter { (isRunning) -> isRunning }
                    .map { },
            )
        }

        // Spark pays whenever the node can't, so it needs no usable channel. The payment method pays nothing before the
        // node runs, also from Spark, and a payment it refuses then would be the user's.
        override fun isReady(sats: ULong): Boolean {
            val state = lightningRepo.get().lightningState.value
            return canNodePay(state) ||
                state.nodeLifecycleState.isRunning() && lightningRepo.get().canSendWithSpark(sats)
        }

        override fun canSend(sats: ULong): Boolean = lightningRepo.get().canSend(sats)

        private fun canNodePay(state: LightningState): Boolean = state.nodeLifecycleState.isRunning() &&
            (state.channels.isEmpty() || state.channels.any { it.isUsable })
    }

    @Inject
    constructor(
        walletService: Lazy<PaykitWalletService>,
        requests: Lazy<PaykitWalletRequests>,
        allowances: PaykitWalletAllowances,
        journal: PaykitAllowanceJournal,
        lightningRepo: Lazy<LightningRepo>,
        settingsStore: SettingsStore,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ) : this(
        wallet = { walletService.get().nativeWallet },
        requests = { requests.get() },
        allowances = allowances,
        journal = journal,
        lightning = LightningPayingWallet(lightningRepo),
        ioDispatcher = ioDispatcher,
        isEnabled = settingsStore.areAllowancesEnabled,
        reconciliation = { walletService.get().reconciliation(it) },
        isAppOnScreen = flow { emitAll(App.currentActivity?.isOnScreen ?: flowOf(false)) },
    )

    // Kept until told: a payment can end while no screen is left to hear of it, and the app still runs.
    private val _events = Channel<PaykitAllowanceEvent>(EVENTS_KEPT, BufferOverflow.DROP_OLDEST)

    /** What the user is told, once and by one listener. */
    val events: Flow<PaykitAllowanceEvent> = _events.receiveAsFlow()

    private val scope = appScope(ioDispatcher, TAG)

    // One pass pays at a time. It can take minutes, so the feed never waits for it.
    private val passMutex = Mutex()

    // Held only while the Allowances are looked at, by the feed and by a pass before it pays.
    private val reviewMutex = Mutex()

    // The feed was read to its end, so [follow] pays what it brought.
    private val reads = Channel<Unit>(Channel.CONFLATED)

    /**
     * Pays whenever the feed was read to its end, an Allowance changed, the node can pay, Allowances were turned on or
     * off, or the app is back on screen. It runs beside the feed for as long as the wallet is open.
     */
    suspend fun follow() = merge(
        reads.receiveAsFlow(),
        allowances.changes,
        lightning.becameReady,
        isEnabled.distinctUntilChanged(),
        isAppOnScreen.filter { it },
    ).conflate().collect { pay() }

    // The requests never tried again, by key: that holds until the app restarts also when it can't be written down.
    private val settled = ConcurrentHashMap.newKeySet<String>()

    // The Allowances that paid when a request was refused, by its key: it is tried once more when those change.
    private val refusedUnder = ConcurrentHashMap<String, Set<String>>()

    // Since when each request waits for its contact's payment details or the end of the feed, by key.
    private val waitingSince = ConcurrentHashMap<String, Instant>()

    /**
     * After each `receive`, which first settled what a restore left open: [follow] pays. Which Allowances pay is noted
     * here, so a request that comes while an earlier payment runs is covered as well. Nothing is paid before the feed
     * was read to its end, as the payee can cancel a request further on in it. A feed that stopped may not get there,
     * so what an Allowance would pay is shown once it waited long enough.
     */
    suspend fun onReceived(isAtEnd: Boolean) {
        withContext(ioDispatcher) {
            logged {
                reviewMutex.withLock {
                    val active = if (wallet() == null) emptyList() else review()
                    if (!isAtEnd) awaitEnd(active)
                }
            }
        }
        if (isAtEnd) reads.trySend(Unit)
    }

    private suspend fun awaitEnd(active: List<PaykitAllowance>) =
        unanswered(requests().receivedRequests().requests, active).filter { active.anyCovers(it) }.forEach(::startWait)

    private fun isReconciled(wallet: NativeWallet) = reconciliation(wallet) == PaykitReconciliation.DONE

    @VisibleForTesting
    internal suspend fun pay() = withContext(ioDispatcher) {
        passMutex.withLock {
            logged {
                val wallet = wallet() ?: return@logged
                val active = reviewMutex.withLock { review() }
                if (active.isNotEmpty() && isReconciled(wallet)) payCovered(active, wallet)
            }
        }
    }

    private suspend fun logged(block: suspend () -> Unit) {
        runSuspendCatching { block() }.onFailure {
            if (it is PaykitWalletClosedError) return@onFailure
            Logger.warn("Failed to pay automatically: '${PaykitWalletService.describe(it)}'", context = TAG)
        }
    }

    /**
     * The Allowances this wallet pays under now. When one starts to pay, or goes on after a pause, the requests of its
     * contact that are already there stay the user's: they may have been shown for a decision. While the Allowances
     * can't be read nothing is noted, or the ones that paid before would count as new after it. For the same reason one
     * that is missing hasn't ended, and a missing request is still whose it was: Paykit may only be unable to open its
     * record right now. One that turns up later is the user's as well when it was made before the Allowance started.
     */
    private suspend fun review(): List<PaykitAllowance> {
        val listed = listedAllowances()
        val active = listed.orEmpty().active()
        val stopped = listed?.let { it.ids - active.ids }
        journal.update { it.copy(paying = if (stopped == null) emptySet() else it.paying - stopped) }
        // Until the feed is read whole, a request from before the Allowance could still turn up.
        if (!requests().isSynced) return emptyList()
        val received = requests().receivedRequests()
        val (ended, open) = received.requests.partition { it.status in ENDED }
        val nowMs = clock.nowMs()
        journal.update { kept ->
            val started = active.filter { it.id !in kept.paying }
            val startedAtMs = kept.startedAtMs.filterKeys { it in active.ids } + started.ids.associateWith { nowMs }
            val earlier = open.filter { request ->
                started.any { it.isFrom(request) } || active.anyStartedAfter(request, startedAtMs)
            }.map { it.key }
            kept.copy(
                paying = kept.paying + active.ids,
                manualRequests = kept.manualRequests - ended.map { it.key }.toSet() + earlier,
                startedAtMs = if (received.hasUnread) startedAtMs else emptyMap(),
            )
        }
        return active
    }

    // The payee's clock says when a request was made, so one from just after the start counts as earlier too.
    private fun List<PaykitAllowance>.anyStartedAfter(
        request: PaykitIncomingRequest,
        startedAtMs: Map<String, Long>,
    ): Boolean = filter { it.isFrom(request) }.mapNotNull { startedAtMs[it.id] }
        .any { request.createdAtMs < it + CLOCK_TOLERANCE.inWholeMilliseconds }

    /** The Allowances as last read, null while this wallet pays under none of them. */
    private suspend fun listedAllowances(): List<PaykitAllowance>? {
        val wallet = wallet()
        if (wallet == null || !isEnabled.first()) return null
        // It can't tell what was paid before it opened, so every request asks the user.
        if (reconciliation(wallet) == PaykitReconciliation.NEEDS_USER) return null
        return allowances.current()
    }

    private fun List<PaykitAllowance>.active(): List<PaykitAllowance> {
        val now = clock.now()
        return filter {
            it.isAllower && it.canPayHere && !it.isPaused && it.status(now) == PaykitAllowance.Status.ACTIVE
        }
    }

    private fun PaykitAllowance.isFrom(request: PaykitIncomingRequest): Boolean =
        PubkyPublicKeyFormat.matches(counterparty, request.payee)

    private fun PaykitAllowance.fits(sats: ULong): Boolean = perPaymentMaxSats != null && sats <= perPaymentMaxSats

    private fun List<PaykitAllowance>.anyCovers(request: PaykitIncomingRequest): Boolean =
        request.sats?.let { sats -> any { it.isFrom(request) && it.fits(sats) } } == true

    /** Which of the [incoming] requests an Allowance pays. [tried] are the ones a payment was already begun for. */
    suspend fun covered(incoming: List<PaykitIncomingRequest>, tried: Set<String>): PaykitCoveredRequests {
        val kept = journal.load()
        val active = listedAllowances().orEmpty().active()
        val paying = active.filter { it.id in kept.paying }
        val covered = incoming.filter { isUnanswered(it, tried, kept, active) && paying.anyCovers(it) }
        val isPaying = requests().isSynced && wallet()?.let(::isReconciled) == true
        val ready = paying.filter { it.isReadyToPay }
        val (beingPaid, waiting) = covered.partition { request ->
            isPaying && !request.isUnread && request.sats?.let(::canPay) == true && ready.anyCovers(request) &&
                !hasWaitedLong(request)
        }
        return PaykitCoveredRequests(
            beingPaid = beingPaid.map { it.key }.toSet(),
            waiting = waiting.map { it.key }.toSet(),
        )
    }

    private fun canPay(sats: ULong): Boolean = lightning.isReady(sats) && lightning.canSend(sats)

    private fun hasWaitedLong(request: PaykitIncomingRequest): Boolean =
        waitingSince[request.key]?.let { clock.now() - it >= HIDDEN_WAIT } == true

    private fun isUnanswered(
        request: PaykitIncomingRequest,
        tried: Set<String>,
        kept: PaykitAllowanceState,
        active: List<PaykitAllowance>,
    ): Boolean = request.status == PaykitIncomingRequest.Status.PAYABLE && !request.manualOnly &&
        request.key !in tried && request.key !in kept.manualRequests && request.key !in settled &&
        refusedUnder[request.key] != active.ids && !active.anyStartedAfter(request, kept.startedAtMs)

    private suspend fun unanswered(
        requests: List<PaykitIncomingRequest>,
        active: List<PaykitAllowance>,
    ): List<PaykitIncomingRequest> {
        val tried = requests().triedRequests()
        val kept = journal.load()
        return requests.filter { !it.isUnread && isUnanswered(it, tried, kept, active) }
    }

    private val List<PaykitAllowance>.ids: Set<String> get() = map { it.id }.toSet()

    private suspend fun payCovered(active: List<PaykitAllowance>, wallet: NativeWallet) {
        // Allowances pay only bitcoin amounts.
        val unanswered = unanswered(requests().receivedRequests().requests, active)
            .mapNotNull { request -> request.sats?.let { request to it } }
        var hasStarted = false
        for ((request, sats) in unanswered) {
            // A payment can take a while, and Allowances can be turned off meanwhile.
            if (!isEnabled.first()) break
            val payers = active.filter { it.isFrom(request) }
            val fitting = payers.filter { it.fits(sats) }
            when {
                payers.isEmpty() -> Unit
                // The feed is read meanwhile, and the user can answer the request.
                unanswered(listOf(request), active).isEmpty() -> Unit
                fitting.isEmpty() -> onLimitReached(request, sats)
                // It is shown meanwhile, and paid once the node, the balance and the Allowance can.
                !canPay(sats) || fitting.none { it.isReadyToPay } -> Unit
                // Off screen the node may stop, or the process end, in the middle of it.
                !isAppOnScreen.first() -> Unit
                pay(request, sats, fitting, active) -> hasStarted = true
            }
        }
        if (!hasStarted) return
        // The Allowances show what they paid.
        allowances.refresh()
        // The read that brought the requests has sent its messages already, so what the payee gets of a payment that
        // couldn't be sent with it would wait for the next one.
        runSuspendCatching { wallet.flush() }.onFailure {
            Logger.warn("Failed to send Paykit messages: '${PaykitWalletService.describe(it)}'", context = TAG)
        }
    }

    /** Whether a payment was begun, so Paykit may have messages for the payee. */
    private suspend fun pay(
        request: PaykitIncomingRequest,
        sats: ULong,
        fitting: List<PaykitAllowance>,
        active: List<PaykitAllowance>,
    ): Boolean {
        val result = payUnderFirst(request, sats, fitting)
        Logger.info("Decided '$result' for a request an allowance covers", context = TAG)
        when (result) {
            PaykitAutomaticPayResult.WAITING -> startWait(request)
            PaykitAutomaticPayResult.LIMIT_REACHED -> onLimitReached(request, sats)
            PaykitAutomaticPayResult.STARTED, PaykitAutomaticPayResult.LEFT_TO_USER -> settle(request)
            PaykitAutomaticPayResult.REFUSED -> {
                refusedUnder[request.key] = active.ids
                waitingSince -= request.key
                requests().notifyChanged()
            }
        }
        return result == PaykitAutomaticPayResult.STARTED || result == PaykitAutomaticPayResult.LEFT_TO_USER
    }

    // Nothing else tells the lists when a request has waited long enough to be shown, as while no read goes through.
    private fun startWait(request: PaykitIncomingRequest) {
        if (waitingSince.putIfAbsent(request.key, clock.now()) != null) return
        scope.launch {
            delay(HIDDEN_WAIT)
            requests().notifyChanged()
        }
    }

    /** Pays under the first of the [fitting] Allowances whose limits still allow it, or waits for one not ready yet. */
    private suspend fun payUnderFirst(
        request: PaykitIncomingRequest,
        sats: ULong,
        fitting: List<PaykitAllowance>,
    ): PaykitAutomaticPayResult {
        val (ready, notReady) = fitting.partition { it.isReadyToPay }
        for (allowance in ready) {
            val result = requests().payUnderAllowance(request.id, allowance.id, sats)
            if (result != PaykitAutomaticPayResult.LIMIT_REACHED) return result
        }
        return if (notReady.isEmpty()) PaykitAutomaticPayResult.LIMIT_REACHED else PaykitAutomaticPayResult.WAITING
    }

    // For good: a limit that frees up later never pays a request the user was asked about.
    private fun onLimitReached(request: PaykitIncomingRequest, sats: ULong) {
        settle(request)
        _events.trySend(PaykitAllowanceEvent.LimitReached(request.payee, sats))
    }

    /** Never tries [request] again, also after a restart. */
    private fun settle(request: PaykitIncomingRequest) {
        settled += request.key
        waitingSince -= request.key
        runCatching { journal.update { it.copy(manualRequests = it.manualRequests + request.key) } }
            .onFailure { Logger.warn("Failed to note a request that isn't paid automatically", it, context = TAG) }
        requests().notifyChanged()
    }

    /** An automatic payment of [sats] to [counterparty] went through. */
    fun onPaid(counterparty: String, sats: ULong) {
        _events.trySend(PaykitAllowanceEvent.PaidAutomatically(counterparty, sats))
    }
}
