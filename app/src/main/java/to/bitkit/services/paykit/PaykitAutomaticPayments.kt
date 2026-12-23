package to.bitkit.services.paykit

import androidx.annotation.VisibleForTesting
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.ReconciliationFinish
import com.synonym.paykit.WalletException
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
import kotlinx.coroutines.flow.retry
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import to.bitkit.App
import to.bitkit.async.appScope
import to.bitkit.data.SettingsStore
import to.bitkit.di.IoDispatcher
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
import kotlin.time.Duration.Companion.seconds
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
    private val isAppOnScreen: Flow<Boolean>,
    private val clock: Clock = Clock.System,
) {
    companion object {
        private const val TAG = "PaykitAutomaticPayments"

        /** How many events wait to be told, the latest ones. */
        private const val EVENTS_KEPT = 16

        /** How long a request that waits for its contact's payment details or the end of the feed stays hidden. */
        private val HIDDEN_WAIT = 1.minutes

        /** How long until what couldn't be followed, such as a setting that couldn't be read, is followed again. */
        private val RETRY_DELAY = 10.seconds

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
            emitAll(lightningRepo.get().lightningState.map(::canNodePay).distinctUntilChanged().filter { it }.map { })
        }

        // Spark pays whenever the node can't, so it needs neither a running node nor a usable channel.
        override fun isReady(sats: ULong): Boolean =
            canNodePay(lightningRepo.get().lightningState.value) || lightningRepo.get().canSendWithSpark(sats)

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

    // The wallet whose payments from before it opened are all accounted for.
    @Volatile
    private var reconciled: NativeWallet? = null

    // The wallet that can't tell what was paid before it opened, so every request asks the user.
    @Volatile
    private var unreconciled: NativeWallet? = null

    /**
     * Pays whenever the feed was read to its end, an Allowance changed, the node can pay, Allowances were turned on or
     * off, or the app is back on screen. It runs beside the feed for as long as the wallet is open, also when one of
     * those can't be read for a while.
     */
    suspend fun follow() = merge(
        reads.receiveAsFlow(),
        allowances.changes,
        lightning.becameReady,
        isEnabled.distinctUntilChanged(),
        isAppOnScreen.filter { it },
    ).retry {
        Logger.warn("Failed to follow what starts automatic payments", it, context = TAG)
        delay(RETRY_DELAY)
        true
    }.conflate().collect { pay() }

    // The requests never tried again, by key: that holds until the app restarts also when it can't be written down.
    private val settled = ConcurrentHashMap.newKeySet<String>()

    // The Allowances that paid when a request was refused, by its key: it is tried once more when those change.
    private val refusedUnder = ConcurrentHashMap<String, Set<String>>()

    // Since when each request waits for its contact's payment details or the end of the feed, by key.
    private val waitingSince = ConcurrentHashMap<String, Instant>()

    // The active Allowances that didn't pay yet as the last read was looked at, so the next one began after they were
    // there. Only used under [reviewMutex].
    private var unstarted = emptySet<String>()

    /**
     * After each `receive`: Paykit first settles what a restore left open, which can take several, then [follow] pays.
     * Which Allowances pay is noted here, so a request that comes while an earlier payment runs is covered as well: one
     * that is new, or goes on after a pause, starts once a read that began after that got to the end of the feed.
     * Nothing is paid before the feed was read to its end, as the payee can cancel a request further on in it. A feed
     * that stopped may not get there, so what an Allowance would pay is shown once it waited long enough.
     */
    suspend fun onReceived(isAtEnd: Boolean) {
        withContext(ioDispatcher) {
            logged {
                reviewMutex.withLock {
                    finishReconciliation()
                    val paying = if (wallet() == null) emptyList() else review(if (isAtEnd) unstarted else emptySet())
                    unstarted = findUnstarted()
                    if (!isAtEnd) awaitEnd(paying)
                }
            }
        }
        if (isAtEnd) reads.trySend(Unit)
    }

    private suspend fun awaitEnd(paying: List<PaykitAllowance>) =
        unanswered(requests().receivedRequests(), paying).filter { paying.anyCovers(it) }.forEach(::startWait)

    private suspend fun finishReconciliation() {
        val wallet = wallet()?.takeIf { it !== reconciled } ?: return
        val finish = runSuspendCatching { wallet.finishReconciliation() }
        val error = finish.exceptionOrNull()?.also {
            Logger.warn("Failed to finish reconciling: '${PaykitWalletService.describe(it)}'", context = TAG)
        }
        val needsUser = finish.getOrNull() is ReconciliationFinish.NeedsUser ||
            error != null && error !is WalletException.RetryLater
        reconciled = wallet.takeIf { finish.getOrNull() is ReconciliationFinish.Done }
        unreconciled = wallet.takeIf { needsUser }
    }

    @VisibleForTesting
    internal suspend fun pay() = withContext(ioDispatcher) {
        passMutex.withLock {
            logged {
                val wallet = wallet() ?: return@logged
                val paying = startNew(wallet)
                if (paying.isNotEmpty() && wallet === reconciled) payCovered(paying, wallet)
            }
        }
    }

    // One that became active between two reads needs a read of its own to start, or its first request would come with
    // the next one and be the user's.
    private suspend fun startNew(wallet: NativeWallet): List<PaykitAllowance> {
        val (paying, new) = reviewMutex.withLock { review() to findUnstarted() }
        if (new.isEmpty() || !requests().isSynced || !requests().readToEnd(wallet)) return paying
        return reviewMutex.withLock { review(starting = new) }
    }

    private suspend fun logged(block: suspend () -> Unit) {
        runSuspendCatching { block() }.onFailure {
            if (it is PaykitWalletClosedError) return@onFailure
            Logger.warn("Failed to pay automatically: '${PaykitWalletService.describe(it)}'", context = TAG)
        }
    }

    /**
     * The Allowances this wallet pays under now. When one starts to pay, or goes on after a pause, the requests of its
     * contact that are already there stay the user's: they may have been shown for a decision. Only the ones in
     * [starting] do, which a read to the end of the feed began after, as a request from before could still turn up
     * otherwise. A request the user began to pay stays theirs as well, also after a restart. While the Allowances can't
     * be read nothing is noted, or the ones that paid before would count as new after it.
     */
    private suspend fun review(starting: Set<String> = emptySet()): List<PaykitAllowance> {
        val active = activeAllowances()
        journal.update { it.copy(paying = it.paying intersect active.ids) }
        if (!requests().isSynced) return emptyList()
        val (ended, open) = requests().receivedRequests().partition { it.status in ENDED }
        val answered = requests().triedRequests() + settled
        val kept = journal.update { kept ->
            val started = active.filter { it.id in starting && it.id !in kept.paying }
            val manual = open.filter { request -> request.key in answered || started.any { it.isFrom(request) } }
            kept.copy(
                paying = kept.paying + started.ids,
                // One that isn't listed, as while its payee is blocked, can come back.
                manualRequests = kept.manualRequests - ended.keys + manual.keys,
            )
        }
        return active.filter { it.id in kept.paying }
    }

    private suspend fun findUnstarted(): Set<String> = activeAllowances().ids - journal.read().paying

    private suspend fun payingAllowances(): List<PaykitAllowance> {
        val kept = journal.read()
        return activeAllowances().filter { it.id in kept.paying }
    }

    private suspend fun activeAllowances(): List<PaykitAllowance> {
        val wallet = wallet()
        if (wallet == null || wallet === unreconciled || !isEnabled.first()) return emptyList()
        val now = clock.now()
        return allowances.current().filter {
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
        val kept = journal.read()
        val paying = activeAllowances().filter { it.id in kept.paying }
        val covered = incoming.filter { isUnanswered(it, tried, kept, paying) && paying.anyCovers(it) }
        val isPaying = requests().isSynced && wallet().let { it != null && it === reconciled }
        val ready = paying.filter { it.isReadyToPay }
        val (beingPaid, waiting) = covered.partition { request ->
            isPaying && request.sats?.let(::canPay) == true && ready.anyCovers(request) && !hasWaitedLong(request)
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
        paying: List<PaykitAllowance>,
    ): Boolean = request.status == PaykitIncomingRequest.Status.PAYABLE && !request.manualOnly &&
        request.key !in tried && request.key !in kept.manualRequests && request.key !in settled &&
        refusedUnder[request.key] != paying.ids

    private suspend fun unanswered(
        requests: List<PaykitIncomingRequest>,
        paying: List<PaykitAllowance>,
    ): List<PaykitIncomingRequest> {
        val tried = requests().triedRequests()
        val kept = journal.read()
        return requests.filter { isUnanswered(it, tried, kept, paying) }
    }

    /** Whether [request] is still there to be answered, as it is now: the feed is read on, and the user can answer. */
    private suspend fun isStillUnanswered(request: PaykitIncomingRequest, paying: List<PaykitAllowance>): Boolean {
        val current = requests().receivedRequests().firstOrNull { it.key == request.key } ?: return false
        // The payment that asks this holds the request, so it reads as being paid.
        val isHeld = current.status == PaykitIncomingRequest.Status.BEING_PAID &&
            requests().isPayingAutomatically(current.key)
        val answerable = if (isHeld) current.copy(status = PaykitIncomingRequest.Status.PAYABLE) else current
        return unanswered(listOf(answerable), paying).isNotEmpty()
    }

    private val List<PaykitAllowance>.ids: Set<String> get() = map { it.id }.toSet()

    private val List<PaykitIncomingRequest>.keys: Set<String> get() = map { it.key }.toSet()

    private suspend fun payCovered(atStart: List<PaykitAllowance>, wallet: NativeWallet) {
        // Allowances pay only bitcoin amounts.
        val unanswered = unanswered(requests().receivedRequests(), atStart)
            .mapNotNull { request -> request.sats?.let { request to it } }
        var hasStarted = false
        for ((request, sats) in unanswered) {
            // A payment can take a while, and Allowances can end, pause or be turned off meanwhile.
            val paying = payingAllowances()
            val payers = paying.filter { it.isFrom(request) }
            val fitting = payers.filter { it.fits(sats) }
            when {
                payers.isEmpty() -> Unit
                !isStillUnanswered(request, paying) -> Unit
                fitting.isEmpty() -> onLimitReached(request, sats)
                // It is shown meanwhile, and paid once the node, the balance and the Allowance can.
                !canPay(sats) || fitting.none { it.isReadyToPay } -> Unit
                // Off screen the node may stop, or the process end, in the middle of it.
                !isAppOnScreen.first() -> Unit
                pay(request, sats, fitting, paying) -> hasStarted = true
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
        paying: List<PaykitAllowance>,
    ): Boolean {
        val result = payUnderFirst(request, sats, fitting)
        Logger.info("Decided '$result' for a request an allowance covers", context = TAG)
        when (result) {
            PaykitAutomaticPayResult.WAITING -> startWait(request)
            PaykitAutomaticPayResult.LIMIT_REACHED ->
                if (isStillUnanswered(request, paying)) onLimitReached(request, sats)

            PaykitAutomaticPayResult.STARTED, PaykitAutomaticPayResult.LEFT_TO_USER -> settle(request)
            PaykitAutomaticPayResult.REFUSED -> {
                refusedUnder[request.key] = paying.ids
                waitingSince -= request.key
                requests().notifyChanged()
            }

            // What stopped it says when to go on, such as the app that is back on screen.
            PaykitAutomaticPayResult.STOPPED -> Unit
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
            val result = requests().payUnderAllowance(request.id, allowance.id, sats) { stillPays(allowance, request) }
            if (result != PaykitAutomaticPayResult.LIMIT_REACHED) return result
        }
        return if (notReady.isEmpty()) PaykitAutomaticPayResult.LIMIT_REACHED else PaykitAutomaticPayResult.WAITING
    }

    // Asked right before a payment goes out, which can be long after it was decided.
    private suspend fun stillPays(allowance: PaykitAllowance, request: PaykitIncomingRequest): Boolean {
        val paying = payingAllowances()
        return paying.any { it.id == allowance.id && it.isReadyToPay } && isStillUnanswered(request, paying) &&
            isAppOnScreen.first()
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

    /** Forgets what the user wasn't told yet, as at a sign-out: the next identity never hears of it. */
    fun reset() {
        while (_events.tryReceive().isSuccess) Unit
    }
}
