package to.bitkit.services.paykit

import androidx.annotation.VisibleForTesting
import com.synonym.paykit.AllowanceStatus
import com.synonym.paykit.AllowanceUsage
import com.synonym.paykit.Amount
import com.synonym.paykit.KeptPeer
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.WalletReceiveReport
import dagger.Lazy
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.retry
import kotlinx.coroutines.flow.runningFold
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import to.bitkit.App
import to.bitkit.async.appScope
import to.bitkit.data.PubkyStore
import to.bitkit.data.SettingsStore
import to.bitkit.data.entities.TransferEntity
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.fromHex
import to.bitkit.ext.nowMs
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.totalNextOutboundHtlcLimitSats
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.models.TransferType
import to.bitkit.models.safe
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.LightningState
import to.bitkit.repositories.SparkExitRepo
import to.bitkit.repositories.TransferRepo
import to.bitkit.utils.Logger
import java.lang.ref.WeakReference
import java.time.YearMonth
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** What the user hears of a request an Allowance covers. */
sealed interface PaykitAllowanceEvent {
    data class PaidAutomatically(val attemptId: String, val counterparty: String, val amountSats: ULong) :
        PaykitAllowanceEvent

    /** The request is above what the Allowance still pays, so it asks. */
    data class LimitReached(val counterparty: String, val amountSats: ULong) : PaykitAllowanceEvent
}

/** An [event] with the number of the sign-in it is of, the only one that may hear of it. */
data class PaykitAllowanceNotice(val signIn: Long, val event: PaykitAllowanceEvent)

/** The keys of a wake's requests that an Allowance [covers], and of those that one Paykit can't read now [mayCover]. */
data class PaykitCoveredOnWake(val covers: Set<String> = emptySet(), val mayCover: Set<String> = emptySet())

/** The keys of the requests an Allowance covers that nothing has paid yet. */
data class PaykitCoveredRequests(
    /** Paid now, or waiting a moment for the payee's payment details, so there is nothing to show. */
    val beingPaid: Set<String> = emptySet(),
    /** Shown while they can't be paid yet or their payment sheet is open, but still paid without asking after that. */
    val waiting: Set<String> = emptySet(),
)

/**
 * Pays the one-time requests an Allowance covers without asking, over Lightning only, and says which ones it does.
 * A subscription's periods are always paid by hand. A payment starts only while the app is on screen. A request also
 * waits for the payee's payment details, the balance, an Allowance that Paykit doesn't pay under yet, and the node
 * unless Spark alone can pay. One that was refused, or held back again after another read, is the user's until the app
 * restarts or the Allowances change; one that failed, is above the limits or whose payee's details changed is the
 * user's for good, and one that may have gone out is never tried again. Paykit checks the limits and that nothing is
 * paid twice.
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
    /** When they were last switched on, see `SettingsStore.allowancesEnabledAtMs`. */
    private val enabledAtMs: Flow<Long>,
    /** Whether the open wallet has accounted for what was paid before it opened, which its feed read asks Paykit. */
    private val isReconciled: (NativeWallet) -> Boolean,
    /** Has Paykit look up its open payments, and names those it can't tell of, see `PaykitWalletService`. */
    private val lookUpPayments: suspend (NativeWallet) -> PaykitUncertainPayments?,
    /** Whether a message of the contact with this key waits to be judged, as while its sender is looked up. */
    private val hasUnjudgedMessage: suspend (NativeWallet, ByteArray) -> Boolean,
    private val isAppOnScreen: Flow<Boolean>,
    /** Whether Pubky Ring ended Bitkit's sign-in, so that nothing is paid without asking until it approves Bitkit. */
    private val isSessionRefused: suspend () -> Boolean,
    /** Whom the user deleted from the contacts of the wallet's identity, see `PubkyStoreData.deletedContacts`. */
    private val deletedContacts: suspend (NativeWallet) -> Set<String>,
    /** Whether a contact is being deleted, or Paykit may still keep a removal, which goes with what is sent next. */
    private val hasPendingRemoval: () -> Boolean,
    /** Whether the user is deleting the contact with this key now, from before that is noted. */
    private val isBeingDeleted: (String) -> Boolean,
    /** The payments that may have paid. Throws while some can be missing. */
    private val checks: suspend () -> List<PaykitPaymentCheck>,
    /** The contacts of the wallet as the server has them now. */
    private val contactsNow: suspend (NativeWallet) -> List<String>,
    /**
     * Whether the wallet is open and no other phone goes on with it, also when it pays nothing by itself, as while it
     * is open for a push message or a withdrawal alone.
     */
    private val isOpenHere: (NativeWallet) -> Boolean = { it === wallet() },
    /** The number of the sign-in, null once it ended, though its wallet can still be open. */
    private val signIn: () -> Long? = { 0 },
    private val clock: Clock = Clock.System,
    /** Reads reconciled current-period usage for an Allowance to verify remaining monthly room. */
    private val allowanceUsage: suspend (NativeWallet, String) -> AllowanceUsage? = { w, id ->
        w.reconcileAllowance(id.fromHex())
    },
    private val insufficientBalanceNotifications: InsufficientBalanceNotifications =
        InsufficientBalanceNotifications.Noop,
    private val notificationsAllowed: Flow<Boolean> = flowOf(true),
    private val storeBackups: PaykitStoreBackups? = null,
) {
    companion object {
        private const val TAG = "PaykitAutomaticPayments"
        private const val MSATS_PER_SAT = 1000uL

        /** How many events wait to be told, the latest ones. */
        private const val EVENTS_KEPT = 16

        /** How long a request that waits, as for its contact's payment details or another read, stays hidden. */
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

        /** Emits when Spending rails settle, for notification-only reevaluation without starting payments. */
        val balanceSettled: Flow<Unit> get() = emptyFlow()

        /** Whether the node runs. Before that only what Spark alone can pay goes out. */
        fun isNodeRunning(): Boolean

        /** Whether a payment sent now can go out: a node that just started reconnects its channels first. */
        fun isReady(sats: ULong): Boolean
        fun canSend(sats: ULong): Boolean

        /** Whether Spark's balance covers [totalSats], an amount that holds the fees already. */
        fun holdsInSpark(totalSats: ULong): Boolean = false

        /** Whether what the last payment left is still being read, so that [canSend] doesn't go by it yet. */
        fun isReadingBalance(): Boolean

        /** Returns once [isReadingBalance] is over, however long that takes. */
        suspend fun awaitBalance()

        /**
         * Whether Spending rails are live and settled with no transfer under way.
         */
        suspend fun areSpendingRailsSettled(): Boolean = false

        /**
         * What [isConfirmedInsufficient] hands to its `onSyncHold` when a transfer, or a Spark balance that isn't
         * current, holds the answer: emits once no transfer is under way and the balance is current.
         */
        val holdEnd: Flow<Boolean>? get() = null

        /**
         * Whether Spending is live, settled, and confirmed unable to send [sats], with no transfer under way.
         */
        suspend fun isConfirmedInsufficient(sats: ULong, onSyncHold: ((Flow<Boolean>) -> Unit)? = null): Boolean =
            false
    }

    /** Posts and clears strictly informational notifications when insufficient balance is confirmed. */
    internal interface InsufficientBalanceNotifications {
        suspend fun isAllowed(): Boolean

        /** False means definitely skipped. A platform exception leaves delivery unknown. */
        fun post(key: String, expiresAtMs: Long?, isSignedIn: () -> Boolean): Boolean
        fun posted(): Set<String>
        fun remove(keys: Set<String>)
        fun clear() = remove(posted())

        object Noop : InsufficientBalanceNotifications {
            override suspend fun isAllowed(): Boolean = false
            override fun post(key: String, expiresAtMs: Long?, isSignedIn: () -> Boolean): Boolean = false
            override fun posted(): Set<String> = emptySet()
            override fun remove(keys: Set<String>) = Unit
        }

        class Live(
            private val settingsStore: SettingsStore,
            private val notifications: PaykitRequestNotifications,
        ) : InsufficientBalanceNotifications {
            override suspend fun isAllowed(): Boolean =
                settingsStore.data.first().notificationsGranted &&
                    notifications.areSystemNotificationsEnabled()

            override fun post(key: String, expiresAtMs: Long?, isSignedIn: () -> Boolean): Boolean =
                notifications.postInsufficientBalance(key, expiresAtMs, isSignedIn)

            override fun posted(): Set<String> = notifications.postedInsufficientBalance()

            override fun remove(keys: Set<String>) {
                if (keys.isNotEmpty()) notifications.removeInsufficientBalance(keys)
            }

            override fun clear() = notifications.clearInsufficientBalance()
        }
    }

    internal class LightningPayingWallet(
        private val lightningRepo: Lazy<LightningRepo>,
        private val transferRepo: Lazy<TransferRepo>? = null,
        private val sparkExitRepo: Lazy<SparkExitRepo>? = null,
    ) : PayingWallet {
        // The node and Spark are looked at together, so that a node that starts to run and Spark, which can pay beside
        // it then, start one pass, whichever is heard of first. Each state of the node counts, also one that the next
        // has replaced already.
        override val becameReady: Flow<Unit> = flow {
            val repo = lightningRepo.get()
            emitAll(
                merge(repo.lightningState, repo.sparkAloneChanges.map { null })
                    .runningFold(Funds() to Funds()) { (_, before), node ->
                        val isNodeRunning = node?.nodeLifecycleState?.isRunning() ?: before.isNodeRunning
                        before to Funds(
                            isNodeRunning = isNodeRunning,
                            usableChannels = node?.channels?.count { it.isUsable } ?: before.usableChannels,
                            sparkSats = repo.sparkPayableSats(isNodeRunning),
                        )
                    }
                    .filter { (before, now) -> now.isNews(before) }
                    .map { },
            )
        }

        // Notice checks alone follow changes that need not start a payment pass.
        override val balanceSettled: Flow<Unit> = merge(
            flow {
                val repo = lightningRepo.get()
                var settled = false
                var outbound = repo.lightningState.value.channels.totalNextOutboundHtlcLimitSats()
                var spark = repo.sparkSpendingSats
                merge(repo.lightningState, repo.sparkAloneChanges.map { null }).collect { node ->
                    val nowSettled = repo.isSparkBalanceSettled
                    val available = node?.channels?.totalNextOutboundHtlcLimitSats() ?: outbound
                    // The balance itself too: it can rise by a sat while what Spark can send stays.
                    val balance = repo.sparkSpendingSats
                    if (nowSettled && (!settled || balance > spark) || available > outbound) emit(Unit)
                    settled = nowSettled
                    outbound = available
                    spark = balance
                }
            },
            flow {
                val transfers = transfersUnderWay() ?: return@flow
                transfers.collect { active -> emit(active.isNotEmpty()) }
            }.retry {
                Logger.warn("Failed to follow transfers", it, context = TAG)
                delay(RETRY_DELAY)
                true
            }.distinctUntilChanged().drop(1).filter { !it }.map { },
        )

        private data class Funds(
            val isNodeRunning: Boolean = false,
            val usableChannels: Int = 0,
            val sparkSats: ULong = 0uL,
        ) {
            // Only more than before: a payment leaves Spark less, and mustn't start the next pass.
            fun isNews(before: Funds): Boolean = sparkSats > before.sparkSats ||
                isNodeRunning && (!before.isNodeRunning || usableChannels > before.usableChannels)
        }

        // Spark pays whenever the node can't, so it needs no usable channel. Before the node runs the payment method
        // pays only what Spark alone can, and a payment it refuses then would be the user's.
        override fun isReady(sats: ULong): Boolean {
            val state = lightningRepo.get().lightningState.value
            return canNodePay(state) ||
                state.nodeLifecycleState.isRunning() && lightningRepo.get().canSendWithSpark(sats) ||
                lightningRepo.get().canPayWithSparkAlone(sats)
        }

        override fun isNodeRunning(): Boolean =
            lightningRepo.get().lightningState.value.nodeLifecycleState.isRunning()

        override fun canSend(sats: ULong): Boolean = lightningRepo.get().canSend(sats)

        override fun holdsInSpark(totalSats: ULong): Boolean = lightningRepo.get().isCoveredBySparkBalance(totalSats)

        override fun isReadingBalance(): Boolean = lightningRepo.get().isReadingSparkBalanceAfterSend()

        override suspend fun awaitBalance() = lightningRepo.get().awaitSparkBalanceAfterSend()

        override suspend fun areSpendingRailsSettled(): Boolean {
            if (!lightningRepo.get().areSpendingRailsSettled()) return false
            return hasNoActiveTransfer()
        }

        override suspend fun isConfirmedInsufficient(sats: ULong, onSyncHold: ((Flow<Boolean>) -> Unit)?): Boolean {
            val wasTransferring = readTransferring() == true
            val wasSparkAwaited = lightningRepo.get().isSparkBalanceAwaited
            val isShort = lightningRepo.get().isSpendingBalanceConfirmedShort(sats, onSyncHold)
            val isTransferring = readTransferring()
            // A caller that can't wait again takes the answer as soon as no transfer is open.
            if (isShort && (!wasTransferring || onSyncHold == null) && isTransferring == false) return true
            val isSparkStale = !isShort && (wasSparkAwaited || lightningRepo.get().isSparkBalanceAwaited)
            // Also one that ended while the balance was read, which the caller would not hear of again.
            if (wasTransferring || isTransferring == true || isSparkStale) onSyncHold?.invoke(holdEnd)
            return false
        }

        override val holdEnd: Flow<Boolean> = flow {
            transfersUnderWay()?.first { it.isEmpty() }
            val repo = lightningRepo.get()
            repo.sparkAloneChanges.first { !repo.isSparkBalanceAwaited }
            emit(true)
        }

        // One to Savings counts too: after a force close its funds are on no rail until they are swept.
        private suspend fun hasNoActiveTransfer(): Boolean = readTransferring() == false

        /** Whether a transfer is under way, null when that can't be read. */
        private suspend fun readTransferring(): Boolean? = runSuspendCatching {
            transfersUnderWay()?.first()?.isNotEmpty()
        }.getOrNull()

        /** The open transfers. That of a Spark exit that ended only waits for Savings, so it holds no payment back. */
        private fun transfersUnderWay(): Flow<List<TransferEntity>>? {
            val open = transferRepo?.get()?.activeTransfers ?: return null
            val exits = sparkExitRepo?.get() ?: return open
            // Whether the exit ended is known only with its record loaded, which a payment in background can precede.
            val loaded = open.onEach { transfers ->
                if (transfers.any { it.type == TransferType.SPARK_EXIT }) exits.load()
            }
            return combine(loaded, exits.state) { transfers, exit -> exit.withoutEndedExit(transfers) }
        }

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
        transferRepo: Lazy<TransferRepo>,
        sparkExitRepo: Lazy<SparkExitRepo>,
        settingsStore: SettingsStore,
        pubkyStore: PubkyStore,
        contactLists: Lazy<PaykitContactLists>,
        requestNotifications: PaykitRequestNotifications,
        storeBackups: PaykitStoreBackups,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ) : this(
        wallet = { walletService.get().allowanceWallet },
        requests = { requests.get() },
        allowances = allowances,
        journal = journal,
        lightning = LightningPayingWallet(lightningRepo, transferRepo, sparkExitRepo),
        ioDispatcher = ioDispatcher,
        isEnabled = settingsStore.areAllowancesEnabled,
        enabledAtMs = settingsStore.allowancesEnabledAtMs,
        isReconciled = { walletService.get().isReconciled(it) },
        lookUpPayments = { walletService.get().lookUpPayments(it) },
        hasUnjudgedMessage = { wallet, counterparty -> wallet.hasUnjudgedMessageFrom(counterparty) },
        isSessionRefused = { walletService.get().mayBeSessionRefused() },
        isAppOnScreen = flow { emitAll(App.currentActivity?.isOnScreen ?: flowOf(false)) },
        deletedContacts = { pubkyStore.deletedContacts(it) },
        hasPendingRemoval = { contactLists.get().hasPendingRemoval() },
        isBeingDeleted = { contactLists.get().isBeingDeleted(it) },
        checks = { walletService.get().warnedPayments() },
        contactsNow = { contactLists.get().allowList(it).contacts() },
        isOpenHere = { walletService.get().isOpenHere(it) },
        signIn = { walletService.get().currentSignIn },
        insufficientBalanceNotifications = InsufficientBalanceNotifications.Live(settingsStore, requestNotifications),
        storeBackups = storeBackups,
        notificationsAllowed = flow { emitAll(settingsStore.data.map { it.notificationsGranted }) }
            .distinctUntilChanged(),
    )

    private val openRequest = MutableStateFlow<String?>(null)

    /**
     * Leaves the request with the key [key] to the user for as long as its payment sheet is open, null once none is.
     * One they close without paying is paid then, if an Allowance still covers it.
     */
    fun setOpenRequest(key: String?) {
        openRequest.update { key }
        if (key != null) {
            invalidateNoticeKey(key)
            val session = signIn() ?: return
            scheduleNoticeWork { epoch ->
                val posted = safePostedNotices().orEmpty()
                if (noticeEpoch.get() == epoch && session == signIn() && key in posted) {
                    safeRemoveNotices(setOf(key))
                }
            }
        }
    }

    // Kept until told: a payment can end while no screen is left to hear of it, and the app still runs. One comes back
    // that a listener was given just as it left.
    private val _events: Channel<PaykitAllowanceNotice> = Channel(EVENTS_KEPT, onUndeliveredElement = ::tellLater)

    /** What the user is told, once and by one listener, each with the sign-in it is of still there. */
    val events: Flow<PaykitAllowanceNotice> = _events.receiveAsFlow().filter { it.signIn == signIn() }

    private val scope = appScope(ioDispatcher, TAG)

    // One pass pays at a time. It can take minutes, so the feed never waits for it.
    private val passMutex = Mutex()

    // Held only while the Allowances are looked at, by the feed and by a pass before it pays.
    private val reviewMutex = Mutex()

    // Serializes off-path insufficient-balance notice evaluation without blocking [passMutex] or payments.
    private val noticeMutex = Mutex()
    private val noticeEpoch = AtomicLong(0L)
    private val noticeInvalidation = AtomicLong(0L)
    private val allNoticesInvalidation = AtomicLong(0L)
    private val keyInvalidation = ConcurrentHashMap<String, Long>()
    private val activeNoticeJobs = mutableSetOf<Job>()

    // Notice-only evidence. Never authorize a payment or post a new alert from cached room.
    private data class MonthlyCheck(
        val epoch: Long,
        val allowance: PaykitAllowance,
        val month: YearMonth,
        val endedPayments: Long,
        val periodUsed: ULong,
    )

    private val monthlyChecks = ConcurrentHashMap<String, MonthlyCheck>()

    // The feed was read to its end, so [follow] pays what it brought.
    private val reads = Channel<Unit>(Channel.CONFLATED)

    /**
     * Pays whenever the feed was read to its end, a read ended that put a payment off, an Allowance changed, the node
     * can pay, Allowances were turned on or off, a payment sheet closed, or the app is back on screen. It runs beside
     * the feed for as long as the wallet is open, also when one of those can't be read for a while.
     */
    suspend fun follow() = coroutineScope {
        val noticeObserver = launch {
            merge(
                notificationsAllowed.distinctUntilChanged()
                    .onEach { allowed ->
                        if (!allowed) {
                            invalidateAllNotices()
                            safeClearAllNotices()
                        }
                    }
                    .drop(1)
                    .filter { it }
                    .map { },
                lightning.balanceSettled,
            ).retry {
                Logger.warn("Failed to follow insufficient-balance notice triggers", it, context = TAG)
                delay(RETRY_DELAY)
                true
            }.conflate().collect { checkInsufficientBalanceNotices() }
        }
        try {
            merge(
                reads.receiveAsFlow(),
                requests().putOffEnds,
                allowances.changes,
                lightning.becameReady,
                isEnabled.distinctUntilChanged(),
                isAppOnScreen.filter { it },
                openRequest,
            ).retry {
                Logger.warn("Failed to follow what starts automatic payments", it, context = TAG)
                delay(RETRY_DELAY)
                true
            }.conflate().onCompletion { requests().endAutomaticPayment() }.collect { pay() }
        } finally {
            noticeObserver.cancel()
        }
    }

    // The requests never tried again, by key: that holds until the app restarts also when it can't be written down.
    private val settled = ConcurrentHashMap.newKeySet<String>()

    // The requests that the log names as left to the user, by key: once for each until the app restarts or signs out.
    private val loggedForUser = ConcurrentHashMap.newKeySet<String>()

    // The attempts [onPaid] was called for.
    private val paidAttempts = ConcurrentHashMap.newKeySet<String>()

    // The covered requests whose confirmed insufficient-balance notice was posted in this process, by key.
    private val notifiedInsufficientBalance = ConcurrentHashMap.newKeySet<String>()

    // The Allowances that paid when a request was refused, by its key: it is tried once more when those change.
    private val refusedUnder = ConcurrentHashMap<String, Set<String>>()

    // Since when each request waits for its contact's payment details, another read or the end of the feed, by key.
    private val waitingSince = ConcurrentHashMap<String, Instant>()

    // How many [endedReads] there were once Paykit first held back the payment of each request, by key.
    private val heldAfter = ConcurrentHashMap<String, Long>()

    // What was still unfinished after [endEarlier]. Only used under [passMutex].
    private var lookedUp: LookedUp? = null

    // Of [wallet] alone, which it doesn't keep once that closed. [isUncertain] says that Paykit couldn't tell of one,
    // and [wholeRead] is the read of the feed that had brought all there was by then, if any.
    private class LookedUp(
        val wallet: WeakReference<NativeWallet>,
        val unfinished: Set<Unfinished>,
        val isUncertain: Boolean = false,
        val wholeRead: Long? = null,
    )

    // By the attempts as well, as another one can hold the same amount.
    private data class Unfinished(
        val isNodeRunning: Boolean,
        val allowanceId: String,
        val sats: ULong,
        val attempts: Set<String>,
    )

    // The requests nothing was paid for while the node was off, by key, as only that can tell how an earlier payment
    // ended or pay their invoice. That says nothing of the Allowance, so they are tried again once it runs.
    private val awaitingNode = ConcurrentHashMap.newKeySet<String>()

    // Counts the reads of the feed, also those that left something to read, see [onRead].
    private val endedReads = AtomicLong()

    // The active Allowances that didn't pay yet as the last read was looked at, so the next one began after they were
    // there. Only used under [reviewMutex].
    private var unstarted = emptySet<String>()

    // Whether an earlier part of the feed now read brought a message of a contact whose Allowance pays.
    @Volatile
    private var hasArrived = false

    // The new Allowances [startNew] read the feed for in vain. They wait for the feed's next read that brings all, as
    // another one of their own would only find the same.
    @Volatile
    private var heldBack = emptySet<String>()

    // Counts the reads that brought all there is. Only used under [reviewMutex].
    private var wholeReads = 0L

    // Names the last look of [onReading] that wasn't complete, until a complete one that began after it. Once the app
    // restarted only the journal says that there was one, see [noteLook].
    private val missedLook = AtomicReference<Any?>()

    // The contacts whose removal couldn't be written down, and when it was, until that is written, see [noteGone]. They
    // are the store's, see [forgetRemovals].
    private val unnotedRemovals = ConcurrentHashMap<String, Long>()

    // The contacts noted as gone, until the wallet keeps them again, see [noteRemoved]. Only used under its own lock.
    private val notKept = mutableSetOf<String>()

    /**
     * Before each read of the feed of [wallet], which can judge a message that waits since the last one: a new
     * Allowance that has to wait counts as stopped, see [startable], also while Paykit still checks its acceptance.
     *
     * A look is complete when it saw every Allowance and noted what is stored, with Allowances on all the time, and
     * [isAlone] says at its end that its read is the only one. After any other, also one skipped while the wallet is
     * paused, a message can have been judged that no look saw waiting. So every new Allowance counts as stopped at the
     * next one, and starts only anew until then, see [review]. This fails, and the read isn't made, when a wallet that
     * could pay by itself can't keep that, or that a contact is gone, whom the read can bring back. One that is open
     * for the read alone looks as any other.
     *
     * A payment by hand can wait for this read, so this never waits for [reviewMutex], and only asks about new ones
     * whether a message waits. It waits for the stored requests as well, which the payment needs too, see [noteStored].
     */
    suspend fun onReading(wallet: NativeWallet, isAlone: () -> Boolean) = withContext(ioDispatcher) {
        val missed = missedLook.get()
        var isComplete = false
        try {
            if (!isOpenHere(wallet)) return@withContext
            logged("Failed to note which allowances have to wait") {
                val enabledSince = enabledAtMs.first()
                val listed = allowances.listed(wallet, isShared = true)
                noteRemoved(listed.entries, wallet)
                val kept = journal.read()
                val new = listed.entries.filter { it.isAllower && it.acceptedAtMs != null && kept.isNew(it) }
                startAnew(new.filter { missed != null || kept.hasMissedLook || it.awaitsMessage(wallet) }, wallet)
                // After that, as one that has to wait covers nothing that is stored.
                val isStoredNoted = noteStored(wallet)
                val wasEnabled = isEnabled.first() && enabledAtMs.first() == enabledSince
                isComplete = isStoredNoted && listed.hasAll && wasEnabled && isAlone()
            }
        } finally {
            noteLook(wallet, missed, isComplete)
        }
    }

    // Kept before the read goes on, as the app can close before the next look. [missed] is the one that wasn't complete
    // as this look began: another one can have ended since. Nothing is ever paid by a journal that makes no sense, nor
    // by a wallet without Allowances, so those don't end the read.
    private suspend fun noteLook(wallet: NativeWallet, missed: Any?, isComplete: Boolean) {
        if (isComplete) missedLook.compareAndSet(missed, null) else missedLook.set(Any())
        runCatching {
            updateWithRemovals(canNote(wallet)) { it.copy(hasMissedLook = missedLook.get() != null) }
        }.onFailure {
            val description = PaykitWalletService.describe(it)
            Logger.warn("Failed to note whether the allowances were looked at: '$description'", context = TAG)
            if (!isComplete && it !is SerializationException && couldPay(wallet)) throw it
        }
    }

    // While [wallet] is open for a read alone no other one is, so the file is its identity's.
    private fun canNote(wallet: NativeWallet): () -> Boolean = { journal.canWrite() || isOpenHere(wallet) }

    // Whether [wallet] has an Allowance that could pay by itself, now or once its contact accepts it. True as well
    // while that can't be told, and with payments or Allowances off, as they can be turned on again.
    private suspend fun couldPay(wallet: NativeWallet): Boolean {
        val listed = runSuspendCatching { allowances.listed(wallet) }.getOrNull()?.takeIf { it.hasAll } ?: return true
        return listed.entries.any { it.mayPay || it.isAllower && it.lifecycle == AllowanceStatus.PROPOSED }
    }

    // Any read can bring an Allowance, so what is stored before it is looked at first, see
    // [PaykitAllowanceState.withStored]: the review of what the last ones brought can still be to come, as while a
    // payment runs or after the app closed. False when this can't tell, or notes nothing as Allowances are off. One
    // whose record Paykit can't open doesn't count: it may never open, and no Allowance waits for that.
    private suspend fun noteStored(wallet: NativeWallet): Boolean {
        if (!isEnabled.first()) return false
        val isPaying = wallet === wallet()
        val stored = if (isPaying) requests().receivedRequests() else wallet.oneTimeRequests(clock.nowMs())
        val kept = journal.read()
        val open = stored.filterNot { it.hasEnded || it.key in kept.manualRequests }
        if (open.all { it.key in kept.coveredBefore }) return true
        // Read after the requests, as one can have come together with its Allowance.
        val listed = allowances.listed(wallet).takeIf { it.hasAll } ?: return false
        journal.update({ isOpenHere(wallet) }) { it.withStored(open, listed.entries) }
        return true
    }

    /**
     * A wake cannot promise the user needs to pay while an existing Allowance could cover the request. [tried] are the
     * ones a payment was already begun for. Allowances that take too long count as not read.
     */
    suspend fun coveredOnWake(
        wallet: NativeWallet,
        incoming: List<PaykitIncomingRequest>,
        tried: Set<String> = emptySet(),
    ): PaykitCoveredOnWake {
        if (!isEnabled.first()) return PaykitCoveredOnWake()
        val kept = journal.read()
        val listed = runSuspendCatching {
            withTimeoutOrNull(PaykitWakeRead.REST_TIMEOUT) { allowances.listed(wallet) }
        }.getOrElse {
            if (PaykitWalletService.isFromPause(it)) throw it
            Logger.warn("Failed to read Allowances for a wake: '${PaykitWalletService.describe(it)}'", context = TAG)
            null
        } ?: PaykitListedAllowances(emptyList(), hasAll = false)
        // Also a new one, which pays from its acceptance on once the app opens, unless a look missed something: it
        // starts anew then and leaves what is there to the user, see [onReading].
        val hasMissed = missedLook.get() != null || kept.hasMissedLook
        val covering = activeWhileEnabled(wallet, listed.entries).orEmpty()
            .filter { kept.startOf(it) != null && !(hasMissed && kept.isNew(it)) }
        val since = enabledAtMs.first()
        val (covered, others) = incoming.partition {
            isUnanswered(it, tried, kept, covering, since, emptyList()) && covering.anyCovers(it, kept)
        }
        val open = others.filter {
            !listed.hasAll && isLeftOpen(it, tried, kept, since) && kept.mayStillCover(it, listed.entries)
        }
        return PaykitCoveredOnWake(covered.keys, mayCover = open.keys)
    }

    /**
     * Counts a read of the feed as the wallet answers it. [onReceived] can come much later, and Paykit knows by the
     * answer all that the read brought: a payment it holds back after that needs another one.
     */
    fun onRead() {
        endedReads.incrementAndGet()
    }

    /**
     * What a read of the feed brought, before anything follows it. If it is of a contact whose Allowance pays, as read
     * last, the rest waits for the payment that can come of it, up to the feed's end if there is more to read. This
     * asks the wallet for nothing.
     */
    fun onArrived(report: WalletReceiveReport) {
        val senders = report.senders()
        val hasNew = allowances.entries.value.orEmpty().any { it.mayPay && it.counterparty in senders }
        // A pass that ran since an earlier part may have had to leave what that brought.
        val isExpected = hasNew || hasArrived
        if (isExpected) requests().expectAutomaticPayment()
        hasArrived = isExpected && report.more && !report.stopped
    }

    /**
     * Before the lists show what a read brought. They go on waiting for the payment of [onArrived] only if a pass
     * [follows], see [onReceived], as it does once the parts of the feed end, and an Allowance can pay something now.
     * This asks the wallet for what the pass asks for too.
     */
    suspend fun onListed(follows: Boolean) = requests().checkExpectedPayment {
        (follows && canPayNow()).also { hasArrived = hasArrived && it }
    }

    private suspend fun canPayNow(): Boolean = withContext(ioDispatcher) {
        runSuspendCatching { hasPayable(payingAllowances()) }.getOrDefault(false)
    }

    private suspend fun hasPayable(paying: List<PaykitAllowance>): Boolean {
        val kept = journal.read()
        return coveredBy(paying).any { request -> request.sats?.let { canPay(request, it, paying, kept) } == true }
    }

    /**
     * After each `receive`, which first settled what a restore left open: [follow] pays. Which Allowances pay is noted
     * here, so a request that comes while an earlier payment runs is covered as well: one that is new, or goes on after
     * a pause, starts once a read that began after that got to the end of the feed. Nothing is paid before the feed was
     * read to its end, as the payee can cancel a request further on in it. A feed that stopped may not get there, so
     * what an Allowance would pay is shown once it waited long enough. [mayStart] tells whether the read brought all
     * there is, with every record there, and began after the last one was looked at here.
     */
    suspend fun onReceived(isAtEnd: Boolean, mayStart: Boolean) {
        withContext(ioDispatcher) {
            logged {
                reviewMutex.withLock {
                    if (mayStart) {
                        heldBack = emptySet()
                        wholeReads++
                    }
                    review(if (mayStart) unstarted else emptySet())
                    val found = findUnstarted()
                    unstarted = found.ids
                    // What the contact of one that has to wait asks for is the user's now, not only at the next read.
                    wallet()?.let { found.startable(it) }
                    if (!isAtEnd) awaitEnd(coveringAllowances())
                }
            }
        }
        if (isAtEnd) reads.trySend(Unit)
    }

    private suspend fun awaitEnd(paying: List<PaykitAllowance>) = coveredBy(paying).forEach(::startWait)

    private suspend fun coveredBy(paying: List<PaykitAllowance>): List<PaykitIncomingRequest> {
        if (paying.isEmpty()) return emptyList()
        val kept = journal.read()
        return unanswered(requests().receivedRequests(), paying).filter { paying.anyCovers(it, kept) }
    }

    @VisibleForTesting
    internal suspend fun pay() = withContext(ioDispatcher) {
        var failedInsufficient: List<DeferredFailure> = emptyList()
        var scheduleNotices = false
        passMutex.withLock {
            logged {
                // A payment the user waits for goes first, and what is asked here is asked after it.
                requests().awaitPaymentsByHand()
                requests().duringAutomaticPass {
                    val result = payOpen()
                    failedInsufficient = result.first
                    scheduleNotices = result.second
                }
            }
        }
        // Notice I/O runs strictly off passMutex so throwing or suspended notification calls never delay payments.
        if (scheduleNotices) scheduleInsufficientBalanceNoticeWork(failedInsufficient)
    }

    private suspend fun payOpen(): Pair<List<DeferredFailure>, Boolean> {
        val wallet = wallet() ?: return emptyList<DeferredFailure>() to false
        val paying = startNew(wallet)
        if (paying.isEmpty()) {
            // Disabled allowances already triggered review()'s scheduleNoticeClear(); avoid a duplicate pass.
            return emptyList<DeferredFailure>() to isEnabled.first()
        }
        requests().awaitPaymentsByHand()
        // Only now, as the lists and what opens by itself would wait for each pass that has nothing to pay as well.
        if (!requests().isAutomaticPaymentFirst && hasPayable(paying)) requests().expectPaymentInPass()
        if (!isReconciled(wallet)) return emptyList<DeferredFailure>() to false
        return payCovered(endEarlier(wallet, paying)) to true
    }

    // An earlier payment that was cut off counts in the limits of its Allowance, or has Paykit hold back the next one,
    // until Paykit looks it up. So that goes first, once for what is unfinished as long as the wallet is open, and
    // again once the node runs, as only that can tell of some. Answers with the Allowances as they are after it.
    private suspend fun endEarlier(wallet: NativeWallet, paying: List<PaykitAllowance>): List<PaykitAllowance> {
        val wasNodeRunning = lightning.isNodeRunning()
        val known = lookedUp?.takeIf { it.wallet.get() === wallet }?.unfinished.orEmpty()
        val unfinished = paying.filter { it.unfinishedSats > 0uL && it.unfinished(wasNodeRunning) !in known }
        if (unfinished.isEmpty() && heldAfter.isEmpty()) return paying
        val kept = journal.read()
        val isOwed = coveredBy(paying).filter { it.sats?.let(::canPay) == true }
            .any { unfinished.anyCovers(it, kept) || heldAfter.containsKey(it.key) && !isHeldBack(it) }
        if (!isOwed) return paying
        val wholeRead = requests().lastWholeRead(wallet)
        val uncertain = lookUpPayments(wallet)?.attemptIds ?: return paying
        return payingAllowances(allowances.allowances()).also { now ->
            // The node can have stopped meanwhile, and then told of none.
            val isNodeRunning = wasNodeRunning && lightning.isNodeRunning()
            val left = now.filter { it.unfinishedSats > 0uL }.map { it.unfinished(isNodeRunning) }
            lookedUp = LookedUp(WeakReference(wallet), left.toSet(), uncertain.isNotEmpty(), wholeRead)
        }
    }

    // Paykit can't tell of a payment while the feed isn't read to its end, which the read right before the next one can
    // bring. Until it is asked again after that, the earlier one still counts in the limits. Once for each such look.
    private suspend fun looksUpAgain(): Boolean {
        val wallet = wallet() ?: return false
        val before = lookedUp?.takeIf { it.isUncertain && it.wallet.get() === wallet } ?: return false
        val wholeRead = requests().lastWholeRead(wallet)
        if (wholeRead == null || wholeRead == before.wholeRead) return false
        // The user can have begun to pay by hand meanwhile, which the wallet would answer only after this.
        requests().awaitPaymentsByHand()
        if (wallet !== wallet()) return false
        lookedUp = LookedUp(before.wallet, before.unfinished)
        return lookUpPayments(wallet) != null
    }

    private fun PaykitAllowance.unfinished(isNodeRunning: Boolean) =
        Unfinished(isNodeRunning, id, unfinishedSats, requests().openAttemptsUnder(id))

    // Paykit holds it back until another read brings what it lacks, so no try before that tells more.
    private fun isHeldBack(request: PaykitIncomingRequest): Boolean =
        heldAfter[request.key]?.let { it >= endedReads.get() } == true

    // One that became active between two reads needs a read of its own to start, or its first request would come with
    // the next one and be the user's.
    private suspend fun startNew(wallet: NativeWallet): List<PaykitAllowance> {
        val (paying, new, readsBefore) = reviewMutex.withLock {
            Triple(review(), findUnstarted().startable(wallet).ids, wholeReads)
        }
        if (new.isEmpty() || !requests().isSynced) return paying
        if (heldBack.containsAll(new) || !requests().readToEnd(wallet)) {
            // One that brought all meanwhile lets them read again.
            reviewMutex.withLock { if (wholeReads == readsBefore) heldBack = new }
            return paying.also { awaitEnd(coveringAllowances()) }
        }
        return reviewMutex.withLock { review(starting = new).also { heldBack = emptySet() } }
    }

    private suspend fun logged(failure: String = "Failed to pay automatically", block: suspend () -> Unit) {
        runSuspendCatching { block() }.onFailure {
            if (it is PaykitWalletClosedError) return@onFailure
            it.logListRead(TAG) {
                Logger.warn("$failure: '${PaykitWalletService.describe(it)}'", context = TAG)
            }
        }
    }

    /**
     * The Allowances this wallet pays under now. Each pays what its contact asks for after its acceptance or, where it
     * had stopped, after it goes on. What is already there then may have been shown for a decision, so it stays the
     * user's, or that of another Allowance that covers it. Only the ones in [starting] start, which a read to the end
     * of the feed began after, and only the [startable] ones. After a look that missed something, see [onReading], a
     * new one starts as if it had stopped. A request the user began to pay stays theirs as well, also after a restart,
     * and so does one that no Allowance covers, see [uncovered]. While the Allowances can't be read nothing is noted,
     * or the ones that paid before would count as stopped. For the same reason one that is missing hasn't stopped, and
     * a missing request is still whose it was: Paykit may only be unable to open its record right now. One stops while
     * its contact is gone, and starts only with one the wallet keeps, see [isContact].
     */
    private suspend fun review(starting: Set<String> = emptySet()): List<PaykitAllowance> {
        // One that closed meanwhile stopped nothing.
        val wallet = wallet() ?: return emptyList()
        // Both by one read, as one whose check ends between two would count as stopped.
        val listed = runSuspendCatching { allowances.current() }
            .getOrElse { if (isEnabled.first()) throw it else emptyList() }
        val active = activeWhileEnabled(wallet, listed)
        if (active != null) noteRemoved(listed, wallet)
        updateWithRemovals { kept ->
            // While they are off none covers anything, also one whose acceptance is checked.
            val stopped = active?.let { listed.filter { it.wasAccepted }.ids - it.ids }
                ?: (listed.filter { it.isAllower && it.acceptedAtMs != null }.ids + kept.startedAtMs.keys)
            kept.withStopped(stopped)
        }
        if (active == null) {
            invalidateAllNotices()
            scheduleNoticeClear()
            return emptyList()
        }
        if (!requests().isSynced) return emptyList()
        // Asked before the requests are read: they then hold what was judged until now.
        val ready = active.filter { it.id in starting && wallet.isContact(it.counterparty) == true }.startable(wallet)
        // What is there as one starts stays the user's, also what a feed read still under way has brought.
        val received = requests().receivedRequests(isShared = starting.isEmpty())
        // Asked after the requests are read: a read that judged one of them has had its look by then.
        val hasMissed = missedLook.get() != null || journal.read().hasMissedLook
        val (ended, open) = received.partition { it.hasEnded }
        val early = open.uncovered(wallet, listed)
        val answered = requests().triedRequests() + settled + early
        val over = ended.filterNot { it.isUnread }.keys
        if (over.isNotEmpty()) {
            notifiedInsufficientBalance.removeAll(over)
            over.forEach(::invalidateNoticeKey)
        }
        val nowMs = clock.nowMs()
        val kept = journal.update { kept ->
            val starts = ready.filter { !kept.isPaying(it) }.associateWith { kept.startOf(it).takeUnless { hasMissed } }
            val anew = starts.filterValues { it == null }.keys
            val stored = open.filter { request -> anew.any { it.isFrom(request) } }
            val noted = kept.withStored(stored, listed, startingAnew = anew.ids)
            noted.copy(
                startedAtMs = kept.startedAtMs + starts.map { (allowance, atMs) -> allowance.id to (atMs ?: nowMs) },
                // One that isn't listed, as while its payee is blocked, or that couldn't be read now, can come back.
                manualRequests = noted.manualRequests - over + open.keys.intersect(answered),
                coveredBefore = noted.coveredBefore - over,
                insufficientBalanceNotified = noted.insufficientBalanceNotified - over,
            )
        }
        return active.filter { kept.isPaying(it) }
    }

    /**
     * The requests that no Allowance covers, also none that pays only once it goes on, by key. They are shown for a
     * decision, also while a message of the contact waits, which can be their acceptance. Their date doesn't tell that
     * they were there before one: the contact's clock can be ahead. None while Paykit can't read every Allowance.
     * [listed] are the ones read last.
     */
    private suspend fun List<PaykitIncomingRequest>.uncovered(
        wallet: NativeWallet,
        listed: List<PaykitAllowance>,
    ): Set<String> {
        val kept = journal.read()
        val new = filter { it.key !in kept.manualRequests && !kept.isCovered(it, listed) }
        if (new.isEmpty()) return emptySet()
        // Read after the requests, as one can have come together with its Allowance since [listed] was read.
        val now = runSuspendCatching { allowances.listed(wallet) }.getOrNull()?.takeIf { it.hasAll }
            ?: return emptySet()
        return new.filterNot { kept.isCovered(it, now.entries) }.keys
    }

    // One whose end Paykit only kept can be open again, also after a restart, and one that expired only by this phone's
    // clock once that is set right.
    private val PaykitIncomingRequest.hasEnded: Boolean get() = status in ENDED && !isEndKept && !isExpiredHere

    private suspend fun findUnstarted(): List<PaykitAllowance> {
        val wallet = wallet() ?: return emptyList()
        val kept = journal.read()
        return activeAllowances().filter { !kept.isPaying(it) && wallet.isContact(it.counterparty) == true }
    }

    /**
     * The ones no message of their contact waits for: a request from before could still turn up otherwise. A new one
     * that has to wait counts as stopped until it starts, as its acceptance doesn't tell what came before: the
     * contact's clock can be ahead.
     */
    private suspend fun List<PaykitAllowance>.startable(wallet: NativeWallet): List<PaykitAllowance> {
        val (waiting, ready) = partition { it.awaitsMessage(wallet) }
        startAnew(waiting, wallet)
        return ready
    }

    // Those of [allowances] that are new count as stopped. One that starts meanwhile goes on.
    private fun startAnew(allowances: List<PaykitAllowance>, wallet: NativeWallet) {
        val kept = journal.read()
        if (allowances.none { kept.isNew(it) }) return
        journal.update(canNote(wallet)) { now -> now.withStopped(allowances.filter { now.isNew(it) }.ids) }
        // What their contact asked for so far is the user's now.
        requests().notifyChanged()
    }

    /**
     * Whether a message of its contact waits to be judged, also while that can't be told. A read that got to the end of
     * the feed leaves one behind while its sender is looked up.
     */
    private suspend fun PaykitAllowance.awaitsMessage(wallet: NativeWallet): Boolean = runSuspendCatching {
        PubkyPublicKeyFormat.toBytes(counterparty)?.let { hasUnjudgedMessage(wallet, it) } ?: true
    }.getOrElse {
        val description = PaykitWalletService.describe(it)
        Logger.warn("Failed to tell whether a contact's message waits: '$description'", context = TAG)
        true
    }

    private suspend fun payingAllowances(listed: List<PaykitAllowance>? = null): List<PaykitAllowance> {
        val kept = journal.read()
        return activeAllowances(listed).filter { kept.isPaying(it) }
    }

    /** The ones that pay, and the new ones that pay from their acceptance on, once the feed is read to its end. */
    private suspend fun coveringAllowances(listed: List<PaykitAllowance>? = null): List<PaykitAllowance> {
        val kept = journal.read()
        return activeAllowances(listed).filter { kept.startOf(it) != null }
    }

    // Those of [listed] that go on paying [request] once Paykit has checked their acceptance again. They aren't ready
    // until then.
    private fun checkedAgain(
        request: PaykitIncomingRequest,
        kept: PaykitAllowanceState,
        listed: List<PaykitAllowance>,
    ): List<PaykitAllowance> = listed.map { kept.asLeft(it) }
        .filter { it.lifecycle == AllowanceStatus.AWAITING_CONFLICT_CHECK && it.mayPay && !it.isPaused }
        .filter { kept.covers(it, request) }
        .map { it.copy(isReadyToPay = false) }

    private suspend fun activeAllowances(listed: List<PaykitAllowance>? = null): List<PaykitAllowance> =
        wallet()?.let { activeWhileEnabled(it, listed) }.orEmpty()

    /**
     * The Allowances [wallet] can pay under, as [listed] or as last read, without those the user ended since and those
     * of a contact who is gone, see [isContact]. Null while the user has automatic payments off.
     */
    private suspend fun activeWhileEnabled(
        wallet: NativeWallet,
        listed: List<PaykitAllowance>? = null,
    ): List<PaykitAllowance>? {
        if (!isEnabled.first()) return null
        val now = clock.now()
        val all = listed ?: allowances.current()
        val kept = journal.read()
        return all.filter {
            it.isAllower && it.canPayHere && !it.isPaused &&
                kept.asLeft(it).status(now) == PaykitAllowance.Status.ACTIVE &&
                wallet.isContact(it.counterparty) != false
        }
    }

    /**
     * Whether the wallet keeps [publicKey] as a contact, which alone lets it pay them by itself, and null while it
     * can't tell: their requests wait then, and nothing is noted. It answers from what it has read, so another device
     * can have added one it doesn't keep, until a read got to the end of the feed. This fails when the wallet does:
     * nothing is paid then, and no Allowance counts as stopped.
     */
    private suspend fun NativeWallet.isContact(publicKey: String): Boolean? {
        val peer = PubkyPublicKeyFormat.toBytes(publicKey) ?: return false
        // Before the wallet answers, as a read can end meanwhile.
        val isReadToEnd = this@PaykitAutomaticPayments.requests().wasLastReadToEnd(this)
        return when (keptPeer(peer)) {
            KeptPeer.KEPT -> true
            KeptPeer.BLOCKED -> false
            KeptPeer.NOT_KEPT -> if (isReadToEnd) false else null
            KeptPeer.UNKNOWN -> null
        }
    }

    /**
     * Pure read-only contact predicate for informational notice evaluation (never mutates journal via [noteGone]).
     */
    private suspend fun NativeWallet.isContactForNotice(publicKey: String): Boolean {
        if (paymentHasPriority() || isContact(publicKey) != true) return false
        if (publicKey in deletedContacts(this)) {
            if (paymentHasPriority() || publicKey !in contactsNow(this)) return false
        }
        return !awaitsRemoval(publicKey)
    }

    /**
     * [isContact] right before a payment or a decision for good, once no removal is awaited. The server is asked about
     * one the user deleted then: a read of the feed doesn't always read the contacts again, so another phone or app of
     * the user can have removed them since. One it doesn't have is noted as gone, as the wallet can still keep them.
     */
    private suspend fun NativeWallet.isContactNow(publicKey: String): Boolean? {
        val isContact = isContact(publicKey)
        if (isContact != true) return isContact
        // The deleted ones after it, as the user can delete them while the wallet answers.
        if (publicKey in deletedContacts(this) && publicKey !in contactsNow(this)) {
            noteGone(listOf(publicKey)) { isOpenHere(this) }
            return false
        }
        return !awaitsRemoval(publicKey)
    }

    /**
     * Whether [publicKey] was deleted and the removal is under way, or Paykit may still keep it. The wallet keeps them
     * until then, and a payment to them would go out with the removal, or right after it, to somebody who is no
     * contact any more. Also while the removal isn't written down, which is what has their Allowances start anew.
     */
    private suspend fun NativeWallet.awaitsRemoval(publicKey: String): Boolean =
        isLeaving(publicKey) || publicKey in deletedContacts(this) && hasPendingRemoval()

    // What of [awaitsRemoval] is known without waiting for anything.
    private fun isLeaving(publicKey: String): Boolean =
        unnotedRemovals.containsKey(publicKey) || isBeingDeleted(publicKey)

    // One that waits for its acceptance, or for the check of it, hasn't stopped: it starts with that.
    private val PaykitAllowance.wasAccepted: Boolean
        get() = isAllower && acceptedAtMs != null && lifecycle != AllowanceStatus.AWAITING_CONFLICT_CHECK

    private fun PaykitAllowance.isFrom(request: PaykitIncomingRequest): Boolean =
        PubkyPublicKeyFormat.matches(counterparty, request.payee)

    // Paykit refuses one above the monthly limit for good, without a look at the other Allowances.
    private fun PaykitAllowance.fits(sats: ULong): Boolean =
        perPaymentMaxSats != null && sats <= minOf(perPaymentMaxSats, monthlyLimitSats ?: perPaymentMaxSats)

    private fun List<PaykitAllowance>.anyCovers(request: PaykitIncomingRequest, kept: PaykitAllowanceState): Boolean =
        request.sats?.let { sats -> any { kept.covers(it, request) && it.fits(sats) } } == true

    // Whether one that isn't [listed] may pay [request], or one that is, now or once it goes on. Of a request noted
    // before only those that covered it by then pay it.
    private fun PaykitAllowanceState.mayStillCover(
        request: PaykitIncomingRequest,
        listed: List<PaykitAllowance>,
    ): Boolean {
        val sats = request.sats ?: return false
        val payers = coveredBefore[request.key] ?: return true
        val known = listed.associateBy { it.id }
        return payers.any { id -> known[id]?.let { asLeft(it).mayPay && it.fits(sats) } != false }
    }

    /** Which of the [incoming] requests an Allowance pays. [tried] are the ones a payment was already begun for. */
    suspend fun covered(incoming: List<PaykitIncomingRequest>, tried: Set<String>): PaykitCoveredRequests {
        val kept = journal.read()
        val covering = coveringAllowances()
        val sinceMs = enabledAtMs.first()
        val warned = warnedPayments()
        val covered = incoming.filter {
            isUnanswered(it, tried, kept, covering, sinceMs, warned) && covering.anyCovers(it, kept)
        }
        val wallet = wallet()?.takeIf { requests().isSynced && isReconciled(it) && !isSessionRefused() }
        val ready = covering.filter {
            wallet != null && it.isReadyToPay && (kept.isPaying(it) || it.canStart(wallet))
        }
        val (beingPaid, waiting) = covered.partition { request ->
            !request.isUnread && ready.anyCovers(request, kept) && request.sats?.let(::canPay) == true &&
                !hasWaitedLong(request) && request.key != openRequest.value
        }
        return PaykitCoveredRequests(
            beingPaid = beingPaid.map { it.key }.toSet(),
            waiting = waiting.map { it.key }.toSet(),
        )
    }

    private suspend fun PaykitAllowance.canStart(wallet: NativeWallet): Boolean =
        wallet.isContact(counterparty) == true && !awaitsMessage(wallet)

    private fun canPay(sats: ULong): Boolean = lightning.isReady(sats) && lightning.canSend(sats)

    // A required total above the request's amount holds the fees, so canSend's Spark fee isn't kept back once more.
    private fun isCovered(requestSats: ULong, requiredSats: ULong): Boolean =
        canPay(requiredSats) || requiredSats > requestSats && lightning.holdsInSpark(requiredSats)

    private fun hasWaitedLong(request: PaykitIncomingRequest): Boolean =
        waitingSince[request.key]?.let { clock.now() - it >= HIDDEN_WAIT } == true

    private fun isUnanswered(
        request: PaykitIncomingRequest,
        tried: Set<String>,
        kept: PaykitAllowanceState,
        paying: List<PaykitAllowance>,
        sinceMs: Long,
        warned: List<PaykitPaymentCheck>?,
    ): Boolean = isLeftOpen(request, tried, kept, sinceMs) &&
        refusedUnder[request.key] != paying.ids && kept.isCovered(request, paying) &&
        warned?.none { it.isFor(request) } == true

    // Whether an Allowance may pay [request] as far as that says, whichever there are.
    private fun isLeftOpen(
        request: PaykitIncomingRequest,
        tried: Set<String>,
        kept: PaykitAllowanceState,
        sinceMs: Long,
    ): Boolean = request.status == PaykitIncomingRequest.Status.PAYABLE && !request.manualOnly &&
        request.createdAtMs >= sinceMs &&
        request.key !in tried && request.key !in kept.manualRequests && request.key !in settled

    // The payments the user is told may have gone out, also what an earlier app of the identity left. Null while they
    // can't be read: an Allowance pays nothing then.
    private suspend fun warnedPayments(): List<PaykitPaymentCheck>? = runSuspendCatching { checks() }.onFailure {
        Logger.warn("Failed to read which payments may have gone out", it, context = TAG)
    }.getOrNull()

    private suspend fun unanswered(
        requests: List<PaykitIncomingRequest>,
        paying: List<PaykitAllowance>,
    ): List<PaykitIncomingRequest> {
        val tried = requests().triedRequests()
        val kept = journal.read()
        val sinceMs = enabledAtMs.first()
        val warned = warnedPayments()
        return requests.filter { !it.isUnread && isUnanswered(it, tried, kept, paying, sinceMs, warned) }
    }

    /**
     * Whether [request] is still there to be answered, as it is now: the feed is read on, and the user can answer. One
     * whose payment sheet is open is theirs.
     */
    private suspend fun isStillUnanswered(request: PaykitIncomingRequest, paying: List<PaykitAllowance>): Boolean {
        val current = requests().receivedRequest(request.id) ?: return false
        // The payment that asks this holds the request, so it reads as being paid.
        val isHeld = current.status == PaykitIncomingRequest.Status.BEING_PAID &&
            requests().isPayingAutomatically(current.key)
        val answerable = if (isHeld) current.copy(status = PaykitIncomingRequest.Status.PAYABLE) else current
        return unanswered(listOf(answerable), paying).isNotEmpty() && request.key != openRequest.value
    }

    private val Collection<PaykitAllowance>.ids: Set<String> get() = map { it.id }.toSet()

    private val List<PaykitIncomingRequest>.keys: Set<String> get() = map { it.key }.toSet()

    private suspend fun payCovered(atStart: List<PaykitAllowance>): List<DeferredFailure> {
        val received = requests().receivedRequests()
        val keptAtStart = journal.read()
        received.forEach { logLeftToUser(it, atStart, keptAtStart) }
        // Allowances pay only bitcoin amounts.
        val unanswered = unanswered(received, atStart)
            .mapNotNull { request -> request.sats?.let { request to it } }
        val failedInsufficient = mutableListOf<DeferredFailure>()
        var hasStarted = false
        for ((index, asked) in unanswered.withIndex()) {
            val (request, sats) = asked
            requests().awaitPaymentsByHand()
            // A payment can take a while, and Allowances can end, pause or be turned off meanwhile. All by one read, as
            // one whose check ends between two would be in neither.
            val listed = allowances.current()
            val paying = payingAllowances(listed)
            val kept = journal.read()
            val payers = paying.filter { kept.covers(it, request) }
            val fitting = (payers + checkedAgain(request, kept, listed)).filter { it.fits(sats) }
            val rest = unanswered.subList(index + 1, unanswered.size)
            requests().noteMoreInPass {
                rest.any { (next, nextSats) -> canPay(next, nextSats, paying, kept) }
            }
            when {
                payers.isEmpty() -> Unit
                !isStillUnanswered(request, paying) -> Unit
                fitting.isEmpty() -> onLimitReached(request, sats)
                // It is shown meanwhile, and paid once the node, the balance and the Allowance can.
                !canPay(sats) || fitting.none { it.isReadyToPay } -> Unit
                // It is shown meanwhile too.
                isSessionRefused() -> Unit
                // Off screen the node may stop, or the process end, in the middle of it.
                !isAppOnScreen.first() -> Unit
                !canPayNext(request, sats) -> Unit
                pay(request, sats, fitting, paying, failedInsufficient) -> hasStarted = true
            }
            // However it ended: while a payment runs, a contact can be gone and back before the next review.
            noteRemovedContacts()
        }
        if (hasStarted) {
            // The Allowances show what they paid.
            requests().awaitPaymentsByHand()
            allowances.refresh()
        }
        return failedInsufficient
    }

    // Not one the user has open, nor one that waits for the node or for another read: nothing has to wait for those.
    private fun canPay(
        request: PaykitIncomingRequest,
        sats: ULong,
        paying: List<PaykitAllowance>,
        kept: PaykitAllowanceState,
    ): Boolean = canPay(sats) && request.key != openRequest.value && !isHeldBack(request) &&
        (request.key !in awaitingNode || lightning.isNodeRunning()) &&
        paying.any { it.isReadyToPay && it.fits(sats) && kept.covers(it, request) }

    // The user can have begun to pay by hand during the checks. That goes first, and what it left is looked at anew.
    // All of that is asked again right before a payment goes out, see [stillPays].
    private suspend fun canPayNext(request: PaykitIncomingRequest, sats: ULong): Boolean {
        requests().awaitPaymentsByHand()
        awaitBalance(request)
        return canPay(sats) && wallet()?.let(isReconciled) == true
    }

    // The [request] whose turn it is gets shown when that takes long.
    private suspend fun awaitBalance(request: PaykitIncomingRequest) {
        if (lightning.isReadingBalance()) startWait(request)
        lightning.awaitBalance()
    }

    // The code of a refused one is logged where Paykit refuses it.
    private fun logLeftToUser(
        request: PaykitIncomingRequest,
        paying: List<PaykitAllowance>,
        kept: PaykitAllowanceState,
    ) {
        val reason = when {
            request.status == PaykitIncomingRequest.Status.HELD -> "held"
            request.status == PaykitIncomingRequest.Status.PAYABLE && request.manualOnly -> "manualOnly"
            else -> return
        }
        if (!paying.anyCovers(request, kept) || !loggedForUser.add(request.key)) return
        Logger.info("Left a request an allowance covers to the user as '$reason'", context = TAG)
    }

    /** Whether a payment was begun, which its Allowance then shows. */
    private suspend fun pay(
        request: PaykitIncomingRequest,
        sats: ULong,
        fitting: List<PaykitAllowance>,
        paying: List<PaykitAllowance>,
        failedInsufficient: MutableList<DeferredFailure>,
    ): Boolean {
        val isNodeRunning = lightning.isNodeRunning()
        if (isNodeRunning) awaitingNode -= request.key else if (request.key in awaitingNode) return false
        if (isHeldBack(request)) return false
        // In-memory invalidation only: notification I/O stays completely off the payment path.
        val noticeToken = invalidateNoticeKey(request.key)
        val result = payUnderFirst(request, sats, fitting).let {
            val isTriedAgain = it == PaykitAutomaticPayResult.LIMIT_REACHED && looksUpAgain()
            if (isTriedAgain) payUnderFirst(request, sats, fitting) else it
        }
        Logger.info("Decided '$result' for a request an allowance covers", context = TAG)
        // Also when it stopped before the answer.
        val wasNodeOff = !isNodeRunning || !lightning.isNodeRunning()
        when (result) {
            PaykitAutomaticPayResult.HELD if wasNodeOff -> awaitNode(request)
            PaykitAutomaticPayResult.NOT_SUBMITTED if wasNodeOff -> awaitNode(request)
            PaykitAutomaticPayResult.WAITING -> startWait(request)
            PaykitAutomaticPayResult.LIMIT_REACHED ->
                if (isStillUnanswered(request, paying)) onLimitReached(request, sats, tried = fitting.ids)

            PaykitAutomaticPayResult.STARTED, PaykitAutomaticPayResult.LEFT_TO_USER -> settle(request)
            PaykitAutomaticPayResult.INSUFFICIENT_BALANCE -> {
                settle(request)
                // Its token, so that a request the user opens from now on is told no more.
                failedInsufficient += DeferredFailure(request, sats, noticeToken)
            }

            PaykitAutomaticPayResult.NOT_SUBMITTED, PaykitAutomaticPayResult.REFUSED -> refuse(request, paying)
            PaykitAutomaticPayResult.HELD -> {
                val isFirst = heldAfter.putIfAbsent(request.key, endedReads.get()) == null
                if (isFirst) startWait(request) else refuse(request, paying)
            }

            // What stopped it says when to go on, such as the app that is back on screen.
            PaykitAutomaticPayResult.STOPPED -> Unit
        }
        return result == PaykitAutomaticPayResult.STARTED ||
            result == PaykitAutomaticPayResult.LEFT_TO_USER ||
            result == PaykitAutomaticPayResult.INSUFFICIENT_BALANCE
    }

    private fun isLightningAllowed(request: PaykitIncomingRequest): Boolean =
        (!request.hasExplicitAcceptedEndpoints && request.acceptedEndpointIdentifiers.isEmpty()) ||
            PaykitBitcoin.LIGHTNING_BOLT11 in request.acceptedEndpointIdentifiers

    private fun isExpiredNow(expiresAtMs: Long?): Boolean =
        expiresAtMs != null && clock.now().toEpochMilliseconds() >= expiresAtMs

    private fun currentMonth(): YearMonth =
        YearMonth.from(java.time.Instant.ofEpochMilli(clock.nowMs()).atZone(ZoneOffset.UTC))

    private fun paymentHasPriority(): Boolean {
        val busy = openRequest.value != null || storeBackups?.hasPayScreen == true || requests().paymentHasPriority
        if (busy) noticePutOff = true
        return busy
    }

    /** Whether a payment runs or began [since] then. A check that meets one is made again after the payments. */
    private fun meetsPayment(
        since: PaykitPaymentNews = requests().paymentNews.value,
        isBeingPaid: Boolean = false,
    ): Boolean {
        val news = requests().paymentNews.value
        val isMet = isBeingPaid || news.isPaying || news.begun != since.begun
        if (isMet) noticePutOff = true
        return isMet
    }

    /** Null means wait. Only a confirmed yes allows a new notice, and only a confirmed no retires one. */
    private suspend fun hasMonthlyRoom(
        wallet: NativeWallet,
        allowance: PaykitAllowance,
        sats: ULong,
        epoch: Long,
        alreadyPosted: Boolean = false,
    ): Boolean? {
        if (!allowance.isReadyToPay || allowance.paidSats == null || allowance.unfinishedSats > 0uL) return null
        val monthlyLimit = allowance.monthlyLimitSats ?: return true
        val month = currentMonth()
        val news = requests().paymentNews.value
        if (news.isPaying) {
            noticePutOff = true
            return null
        }
        val last = monthlyChecks[allowance.id]
        if (last?.epoch == epoch && last.allowance == allowance && last.month == month &&
            last.endedPayments == news.ended
        ) {
            val hasRoom = last.periodUsed.safe() + sats.safe() <= monthlyLimit
            if (!hasRoom || alreadyPosted) return hasRoom
        }
        // Reconciliation can persist a newer ledger even if the call ends without an answer.
        if (paymentHasPriority()) return null
        val usage = try {
            runSuspendCatching { allowanceUsage(wallet, allowance.id) }.getOrNull() ?: return null
        } finally {
            storeBackups?.onChanged()
        }
        if (paymentHasPriority()) return null
        if (usage.reserved > 0uL) return null
        val periodUsed = usage.periods.firstOrNull()?.amount?.let {
            PaykitBitcoin.satsRoundedUp(Amount(PaykitBitcoin.ASSET, it))
        } ?: return null
        if (noticeEpoch.get() != epoch || wallet !== wallet() || month != currentMonth()) return null
        if (requests().paymentNews.value.begun != news.begun) {
            noticePutOff = true
            return null
        }
        monthlyChecks[allowance.id] = MonthlyCheck(epoch, allowance, month, news.ended, periodUsed)
        return periodUsed.safe() + sats.safe() <= monthlyLimit
    }

    private fun invalidateNoticeKey(key: String): Long =
        noticeInvalidation.incrementAndGet().also { keyInvalidation[key] = it }

    private fun invalidateAllNotices() {
        allNoticesInvalidation.incrementAndGet()
        noticeInvalidation.incrementAndGet()
    }

    private fun scheduleNoticeWork(action: suspend (Long) -> Unit) {
        val epoch = noticeEpoch.get()
        val session = signIn()
        launchNoticeWork {
            noticeMutex.withLock {
                if (noticeEpoch.get() == epoch && session == signIn()) action(epoch)
            }
        }
    }

    private fun launchNoticeWork(action: suspend () -> Unit) {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            runNoticeCatching("maintenance", action)
        }
        synchronized(activeNoticeJobs) { activeNoticeJobs += job }
        job.invokeOnCompletion { synchronized(activeNoticeJobs) { activeNoticeJobs -= job } }
        job.start()
    }

    private suspend fun <T> runNoticeCatching(action: String, block: suspend () -> T): Result<T> =
        runSuspendCatching { block() }.onFailure {
            if (it is PaykitWalletClosedError) return@onFailure
            val detail = PaykitWalletService.describe(it)
            Logger.warn("Insufficient-balance notice $action failed: '$detail'", context = TAG)
        }

    private suspend fun safeIsNoticeAllowed(): Boolean? =
        runNoticeCatching("permission check") { insufficientBalanceNotifications.isAllowed() }.getOrNull()

    private suspend fun safePostedNotices(): Set<String>? =
        runNoticeCatching("active list read") { insufficientBalanceNotifications.posted() }.getOrNull()

    private suspend fun safeRemoveNotices(keys: Set<String>) {
        if (keys.isEmpty()) return
        runNoticeCatching("cancellation") { insufficientBalanceNotifications.remove(keys) }
    }

    private suspend fun safeClearAllNotices() {
        runNoticeCatching("clear") { insufficientBalanceNotifications.clear() }
    }

    private fun scheduleNoticeClear() = scheduleNoticeWork { safeClearAllNotices() }

    private fun scheduleInsufficientBalanceNoticeWork(
        failedInsufficient: List<DeferredFailure> = emptyList(),
    ) = scheduleNoticeWork { epoch -> evaluateInsufficientBalanceNotices(epoch, failedInsufficient) }

    @VisibleForTesting
    internal suspend fun awaitInsufficientBalanceNotices() {
        while (true) {
            val pending = synchronized(activeNoticeJobs) { activeNoticeJobs.toList() }
            if (pending.isEmpty()) return
            pending.forEach { it.join() }
        }
    }

    @VisibleForTesting
    internal suspend fun checkInsufficientBalanceNotices() = withContext(ioDispatcher) {
        val epoch = noticeEpoch.get()
        runNoticeCatching("check") {
            noticeMutex.withLock {
                if (noticeEpoch.get() == epoch) {
                    evaluateInsufficientBalanceNotices(epoch, emptyList())
                }
            }
        }
    }

    /**
     * Serialized evaluation of insufficient-balance notices kept off [passMutex] and payment
     * execution. Enumerates active notifications at most once per pass, isolates platform errors, and never starts
     * payments, limit-reached handoffs, or feed reads.
     */
    private suspend fun evaluateInsufficientBalanceNotices(
        epoch: Long,
        failedInsufficient: List<DeferredFailure>,
    ) {
        val session = signIn() ?: return
        val wallet = wallet() ?: return
        val allToken = allNoticesInvalidation.get()
        noticePutOff = false
        if (!paymentHasPriority()) checkNotices(epoch, failedInsufficient)
        if (!noticePutOff || session != signIn() || wallet !== wallet()) return
        if (epoch != noticeEpoch.get() || allToken != allNoticesInvalidation.get()) return
        val pending = deferredNotices.get()?.takeIf {
            it.epoch == epoch && it.session == session && it.wallet === wallet && it.allToken == allToken
        } ?: DeferredNotices(epoch, session, wallet, allToken)
        for (failure in failedInsufficient) pending.failures[failure.request.key] = failure
        if (deferredNotices.getAndSet(pending) !== pending) waitForPayments(pending)
    }

    // One waiter for all the checks that gave way. Only a typed refusal needs remembering, because
    // it has already left automatic payments and will no longer appear among unanswered requests.
    private class DeferredFailure(val request: PaykitIncomingRequest, val sats: ULong, val keyToken: Long)
    private class DeferredNotices(val epoch: Long, val session: Long, val wallet: NativeWallet, val allToken: Long) {
        val failures = mutableMapOf<String, DeferredFailure>()

        /** Keeps what [earlier] still holds, unless it belongs to another state or has a newer entry here. */
        fun takeOver(earlier: DeferredNotices) {
            if (epoch != earlier.epoch || session != earlier.session || wallet !== earlier.wallet) return
            if (allToken != earlier.allToken) return
            earlier.failures.forEach { (key, failure) -> failures.putIfAbsent(key, failure) }
        }
    }

    // Only noticeMutex holders record a deferral or change its contents. Reset can discard it.
    private var noticePutOff = false

    private val deferredNotices = AtomicReference<DeferredNotices?>()

    private val afterSync = AtomicReference<DeferredNotices?>()

    // Apart from the others, as a transfer can take days.
    private val afterTransfer = AtomicReference<DeferredNotices?>()

    private fun waitForPayments(pending: DeferredNotices, sync: Flow<Boolean>? = null) = launchNoticeWork {
        val queue = queueFor(sync)
        try {
            if (sync?.first() == false) return@launchNoticeWork
            while (queue.get() === pending) {
                openRequest.first { it == null }
                storeBackups?.awaitPayScreenClosed()
                requests().awaitNoticeTurn()
                noticeMutex.withLock {
                    if (pending.epoch != noticeEpoch.get() || pending.wallet !== wallet() ||
                        pending.session != signIn() || pending.allToken != allNoticesInvalidation.get()
                    ) {
                        return@launchNoticeWork
                    }
                    // A different payment may have started while this waiter acquired the lock.
                    if (paymentHasPriority()) return@withLock
                    if (!queue.compareAndSet(pending, null)) return@launchNoticeWork
                    val failures = pending.failures.values.filter {
                        isNoticeTokenFresh(it.request.key, pending.epoch, pending.allToken, it.keyToken)
                    }
                    noticePutOff = false
                    if (sync == null) {
                        checkNotices(pending.epoch, failures)
                    } else if (failures.isNotEmpty() && requests().isSynced && safeIsNoticeAllowed() == true) {
                        val active = safePostedNotices()
                        val paying = payingAllowances()
                        for (failure in failures) {
                            // A transfer can have started during either wait. After one Spark may still have to sync.
                            val asksForSync = queue === afterTransfer
                            checkFeeNotice(failure, paying, pending.epoch, active, asksForSync)
                        }
                    }
                    // This check can have met a payment too: the loop waits for it before the next one.
                    if (!noticePutOff) return@launchNoticeWork
                    if (!queue.compareAndSet(null, pending)) {
                        queue.get()?.takeOver(pending)
                        return@launchNoticeWork
                    }
                }
            }
        } finally {
            queue.compareAndSet(pending, null)
        }
    }

    private fun queueFor(sync: Flow<Boolean>?) = when {
        sync == null -> deferredNotices
        sync === lightning.holdEnd -> afterTransfer
        else -> afterSync
    }

    private suspend fun checkNotices(
        epoch: Long,
        failedInsufficient: List<DeferredFailure>,
    ) {
        val allowed = safeIsNoticeAllowed() ?: return
        if (noticeEpoch.get() != epoch) return
        if (!allowed) {
            safeClearAllNotices()
            return
        }
        val wallet = wallet() ?: return
        if (!isEnabled.first()) {
            safeClearAllNotices()
            return
        }
        if (!requests().isSynced || !isReconciled(wallet) || isSessionRefused()) return
        val activeAtStart = safePostedNotices()
        if (noticeEpoch.get() != epoch) return
        val listed = allowances.current()
        val paying = payingAllowances(listed)
        if (paying.isEmpty() && activeAtStart.isNullOrEmpty()) return
        val received = requests().receivedRead()
        if (paying.isEmpty()) {
            clearStaleInsufficientBalance(wallet, received, paying, emptySet(), epoch, activeAtStart)
            return
        }
        val unanswered = unanswered(received.requests, paying)
            .mapNotNull { request -> request.sats?.let { request to it } }
        val confirmedInsufficient = mutableSetOf<String>()
        val kept = journal.read()
        var revokedMidPass = false
        for ((request, sats) in unanswered) {
            if (noticeEpoch.get() != epoch) break
            val payers = paying.filter { kept.covers(it, request) }
            val fitting = (payers + checkedAgain(request, kept, listed)).filter { it.fits(sats) }
            val isUnfundedCandidate = !revokedMidPass && payers.isNotEmpty() && fitting.isNotEmpty() &&
                !canPay(sats) && fitting.any { it.isReadyToPay }
            if (isUnfundedCandidate) {
                if (safeIsNoticeAllowed() == false) {
                    revokedMidPass = true
                } else if (maybeNotifyInsufficientBalance(request, sats, fitting, paying, epoch, activeAtStart)) {
                    confirmedInsufficient += request.key
                }
            }
        }
        if (noticeEpoch.get() != epoch) return
        if (!revokedMidPass) {
            for (failure in failedInsufficient) {
                if (noticeEpoch.get() != epoch) break
                if (!revokedMidPass && safeIsNoticeAllowed() == false) {
                    revokedMidPass = true
                } else if (!revokedMidPass &&
                    checkFeeNotice(failure, paying, epoch, activeAtStart)
                ) {
                    confirmedInsufficient += failure.request.key
                }
            }
        }
        if (noticeEpoch.get() != epoch) return
        clearStaleInsufficientBalance(wallet, received, paying, confirmedInsufficient, epoch, activeAtStart)
    }

    // Only whole sats within the automatic cap can justify a low-funds notice.
    private fun feeCapSatsFor(sats: ULong): ULong = PaykitBitcoin.automaticFeeCapMsats(sats) / MSATS_PER_SAT

    private fun isEligibleForInsufficientNotice(request: PaykitIncomingRequest): Boolean =
        request.status == PaykitIncomingRequest.Status.PAYABLE &&
            !request.isUnread && !request.mayBeBehind && !request.isContradictory &&
            !request.manualOnly &&
            request.held == null &&
            !isExpiredNow(request.expiresAtMs)

    /**
     * Confirms that [request] is waiting strictly because Spending cannot cover [sats], never inferring from unsettled
     * balances, unknown caps, non-Lightning requests, pending payments, or session/contact uncertainty. Returns whether
     * [request] was freshly confirmed insufficient in this pass.
     */
    private suspend fun maybeNotifyInsufficientBalance(
        request: PaykitIncomingRequest,
        sats: ULong,
        fitting: List<PaykitAllowance>,
        paying: List<PaykitAllowance>,
        epoch: Long,
        activeAtStart: Set<String>?,
    ): Boolean {
        if (safeIsNoticeAllowed() != true) return false
        val wallet = wallet() ?: return false
        val key = request.key
        if (key in notifiedInsufficientBalance || key in journal.read().insufficientBalanceNotified) return false
        if (key == openRequest.value || !isEligibleForInsufficientNotice(request)) return false
        if (isSessionRefused() || !isReconciled(wallet)) return false
        if (!isLightningAllowed(request) || canPay(sats) || !lightning.isConfirmedInsufficient(sats)) return false
        val payer = fitting.firstOrNull { hasMonthlyRoom(wallet, it, sats, epoch) == true } ?: return false
        val isContact = runSuspendCatching { wallet.isContactForNotice(request.payee) }.getOrNull()
        if (isContact != true) return false
        if (!isEnabled.first() || wallet !== wallet() || !isStillUnanswered(request, paying)) return false
        if (canPay(sats) || !lightning.isConfirmedInsufficient(sats)) return false
        return notifyInsufficientBalance(
            request = request,
            requiredSats = sats,
            wallet = wallet,
            epoch = epoch,
            isAfterFailure = false,
            payer = payer,
            activeAtStart = activeAtStart,
        )
    }

    /** PaykitMethodJournal appends new attempts and updates them in place. */
    private fun lastNoticeAttempts(requestKeys: Set<String>): Map<String, PaykitMethodAttempt>? {
        if (requestKeys.isEmpty()) return emptyMap()
        return runCatching {
            buildMap<String, PaykitMethodAttempt> {
                for (attempt in requests().journal.attempts()) {
                    val key = attempt.paysFor ?: continue
                    if (key in requestKeys) put(key, attempt)
                }
            }
        }.getOrNull()
    }

    private val PaykitMethodAttempt.shortAllowance: String?
        get() = allowance?.takeIf {
            state == PaykitMethodAttempt.State.FAILED && failure == PaykitPaymentFailure.BALANCE_TOO_LOW
        }

    /** The check after a sync can't ask for another one, so only with [asksForSync]. Each can wait for a transfer. */
    private suspend fun checkFeeNotice(
        failure: DeferredFailure,
        paying: List<PaykitAllowance>,
        epoch: Long,
        activeAtStart: Set<String>?,
        asksForSync: Boolean = true,
    ): Boolean {
        val session = signIn() ?: return false
        val wallet = wallet() ?: return false
        val allToken = allNoticesInvalidation.get()
        val request = failure.request
        // The one of its payment: the user may have opened the request since.
        if (!isNoticeTokenFresh(request.key, epoch, allToken, failure.keyToken)) return false
        // A sync and a transfer can both hold it. Each has its own wait, and a notice is posted once.
        val holds = mutableListOf<Flow<Boolean>>()
        val posted = notifyInsufficientBalanceAfterFailure(failure, paying, epoch, activeAtStart) {
            if (asksForSync || it === lightning.holdEnd) holds += it
        }
        if (holds.isEmpty()) return posted
        val isCurrent = session == signIn() && wallet === wallet()
        if (!isCurrent || !isNoticeTokenFresh(request.key, epoch, allToken, failure.keyToken)) return false
        for (sync in holds) {
            val queue = queueFor(sync)
            val pending = queue.get()?.takeIf {
                it.epoch == epoch && it.session == session && it.wallet === wallet && it.allToken == allToken
            } ?: DeferredNotices(epoch, session, wallet, allToken)
            pending.failures[request.key] = failure
            if (queue.getAndSet(pending) !== pending) waitForPayments(pending, sync)
        }
        return false
    }

    private suspend fun notifyInsufficientBalanceAfterFailure(
        failure: DeferredFailure,
        paying: List<PaykitAllowance>,
        epoch: Long,
        activeAtStart: Set<String>?,
        onSyncHold: ((Flow<Boolean>) -> Unit)? = null,
    ): Boolean {
        if (safeIsNoticeAllowed() != true) return false
        val wallet = wallet() ?: return false
        val request = failure.request
        val sats = failure.sats
        val key = request.key
        if (key in notifiedInsufficientBalance || key in journal.read().insufficientBalanceNotified) return false
        if (key == openRequest.value || !isEnabled.first() || isSessionRefused() || !isReconciled(wallet)) return false
        // Require known-clear warnings; never post when warnedPayments() cannot be read (null).
        val warned = warnedPayments() ?: return false
        val current = runSuspendCatching { requests().receivedRequest(request.id) }.getOrNull() ?: return false
        if (current.key != key || current.sats != sats || !isLightningAllowed(current)) return false
        if (!isEligibleForInsufficientNotice(current) || warned.any { it.isFor(current) }) return false
        val requiredSats = sats.safe() + feeCapSatsFor(sats).safe()
        // The balance is asked first: one that isn't current can look high enough, and is waited for.
        if (!lightning.isConfirmedInsufficient(requiredSats, onSyncHold) || isCovered(sats, requiredSats)) {
            return false
        }
        val kept = journal.read()
        val record = lastNoticeAttempts(setOf(key))?.get(key)?.shortAllowance ?: return false
        val payer = paying.firstOrNull {
            it.id == record && kept.covers(it, current) && it.fits(sats) &&
                hasMonthlyRoom(wallet, it, sats, epoch) == true
        } ?: return false
        val isContact = runSuspendCatching { wallet.isContactForNotice(current.payee) }.getOrNull()
        if (isContact != true || !isEnabled.first() || isSessionRefused()) return false
        if (wallet !== wallet() || key == openRequest.value) return false
        if (!lightning.isConfirmedInsufficient(requiredSats, onSyncHold) || isCovered(sats, requiredSats)) {
            return false
        }
        return notifyInsufficientBalance(
            request = current,
            requiredSats = requiredSats,
            wallet = wallet,
            epoch = epoch,
            isAfterFailure = true,
            onSyncHold = onSyncHold,
            paymentToken = failure.keyToken,
            payer = payer,
            activeAtStart = activeAtStart,
        )
    }

    private suspend fun notifyInsufficientBalance(
        request: PaykitIncomingRequest,
        requiredSats: ULong,
        wallet: NativeWallet,
        epoch: Long,
        isAfterFailure: Boolean,
        payer: PaykitAllowance,
        activeAtStart: Set<String>?,
        onSyncHold: ((Flow<Boolean>) -> Unit)? = null,
        paymentToken: Long? = null,
    ): Boolean {
        if (safeIsNoticeAllowed() != true || noticeEpoch.get() != epoch) return false
        if (!isOpenHere(wallet)) return false
        val key = request.key
        if (key in notifiedInsufficientBalance || key in journal.read().insufficientBalanceNotified) return false
        val signInNow = signIn() ?: return false
        val isCurrentSignIn = {
            signIn() == signInNow && isOpenHere(wallet) && wallet === wallet() && noticeEpoch.get() == epoch
        }
        if (activeAtStart?.contains(key) == true) {
            if (isCurrentSignIn()) notifiedInsufficientBalance += key
            runCatching {
                journal.update(isCurrentSignIn) {
                    it.copy(insufficientBalanceNotified = it.insufficientBalanceNotified + key)
                }
            }
            return false
        }
        val allToken = allNoticesInvalidation.get()
        // After a failed payment its own, so that a request opened since is not told.
        val keyToken = paymentToken ?: noticeInvalidation.get()
        // Persist before posting so process death or thrown post() cannot duplicate on restart; fail closed on error.
        val saved = runCatching {
            journal.update(isCurrentSignIn) {
                it.copy(insufficientBalanceNotified = it.insufficientBalanceNotified + key)
            }
        }.onFailure {
            Logger.warn("Failed to save insufficient-balance notice for a request", it, context = TAG)
        }.isSuccess
        if (!saved) return false
        // Recheck eligibility, invalidation, and shortfall after journal persistence before posting.
        suspend fun stillValid() = isStillValidForInsufficientNotice(
            request = request,
            requiredSats = requiredSats,
            wallet = wallet,
            isCurrentSignIn = isCurrentSignIn,
            epoch = epoch,
            allToken = allToken,
            keyToken = keyToken,
            isAfterFailure = isAfterFailure,
            onSyncHold = onSyncHold,
            payer = payer,
        )
        val validBeforePost = runNoticeCatching("validation") { stillValid() }.getOrDefault(false)
        if (!validBeforePost) {
            rollbackPersistedNotice(key, isCurrentSignIn)
            return false
        }
        val postResult = runNoticeCatching("post") {
            insufficientBalanceNotifications.post(key, request.expiresAtMs, isCurrentSignIn)
        }
        if (postResult.getOrNull() == false) {
            rollbackPersistedNotice(key, isCurrentSignIn)
            return false
        }
        // A throw can follow insertion. Preserve dedup and recheck this key exactly as for a successful post.
        if (isCurrentSignIn()) notifiedInsufficientBalance += key
        // A payment can have started during post. Remove only on positive evidence, as for older notices.
        runNoticeCatching("revalidation") {
            if (noticeEpoch.get() != epoch) return@runNoticeCatching
            if (!isCurrentSignIn() || key == openRequest.value || allNoticesInvalidation.get() > allToken) {
                safeRemoveNotices(setOf(key))
            } else {
                val fresh = requests().receivedRequestRead(request.id)
                clearStaleInsufficientBalance(wallet, fresh, payingAllowances(), emptySet(), epoch, setOf(key))
            }
        }
        return true
    }

    private fun rollbackPersistedNotice(key: String, canWrite: () -> Boolean) {
        runCatching {
            journal.update(canWrite) {
                it.copy(insufficientBalanceNotified = it.insufficientBalanceNotified - key)
            }
        }
    }

    private fun isNoticeTokenFresh(
        key: String,
        epoch: Long,
        allToken: Long,
        keyToken: Long,
    ): Boolean = noticeEpoch.get() == epoch &&
        allNoticesInvalidation.get() <= allToken &&
        (keyInvalidation[key] ?: 0L) <= keyToken

    private suspend fun stillCovers(
        payer: PaykitAllowance,
        request: PaykitIncomingRequest,
        kept: PaykitAllowanceState,
    ): Boolean {
        val sats = request.sats ?: return false
        if (!isLightningAllowed(request) || !payer.fits(sats) || !kept.covers(payer, request)) return false
        // Check the exact terms and totals whose monthly room was confirmed, even after a typed failure.
        return payer in payingAllowances()
    }

    private suspend fun isStillValidForInsufficientNotice(
        request: PaykitIncomingRequest,
        requiredSats: ULong,
        wallet: NativeWallet,
        isCurrentSignIn: () -> Boolean,
        epoch: Long,
        allToken: Long,
        keyToken: Long,
        isAfterFailure: Boolean,
        payer: PaykitAllowance,
        onSyncHold: ((Flow<Boolean>) -> Unit)?,
    ): Boolean {
        val key = request.key
        if (!isNoticeTokenFresh(key, epoch, allToken, keyToken)) return false
        if (!isCurrentSignIn()) return false
        if (!isEnabled.first() || isSessionRefused() || !isReconciled(wallet) || key == openRequest.value) return false
        if (safeIsNoticeAllowed() != true || noticeEpoch.get() != epoch) return false
        val sats = request.sats ?: return false
        if (isCovered(sats, requiredSats)) return false
        val warned = warnedPayments() ?: return false
        val fresh = runSuspendCatching { requests().receivedRequest(request.id) }.getOrNull() ?: return false
        if (!isEligibleForInsufficientNotice(fresh) || warned.any { it.isFor(fresh) }) return false
        val kept = journal.read()
        if (fresh.key != key || fresh.sats != request.sats || !stillCovers(payer, fresh, kept)) return false
        if (!isAfterFailure) {
            val isAlreadyHandled = fresh.key in requests().triedRequests() ||
                fresh.key in settled ||
                fresh.key in kept.manualRequests
            if (isAlreadyHandled) return false
        }
        if (runSuspendCatching { wallet.isContactForNotice(fresh.payee) }.getOrNull() != true) return false
        if (!lightning.isConfirmedInsufficient(requiredSats, onSyncHold)) return false
        return isNoticeTokenFresh(key, epoch, allToken, keyToken) &&
            isCurrentSignIn() &&
            key != openRequest.value && !isExpiredNow(fresh.expiresAtMs) && !isCovered(sats, requiredSats)
    }

    private suspend fun isFundedOrOverLimit(
        request: PaykitIncomingRequest,
        wallet: NativeWallet,
        fitting: List<PaykitAllowance>,
        kept: PaykitAllowanceState,
        epoch: Long,
    ): Boolean {
        val sats = request.sats ?: return false
        val afterFailure = request.key in kept.manualRequests || request.key in settled
        val required = if (afterFailure) sats.safe() + feeCapSatsFor(sats).safe() else sats
        val news = requests().paymentNews.value
        if (meetsPayment(news)) return false
        if (isCovered(sats, required)) {
            val isStillCovered = lightning.areSpendingRailsSettled() && isCovered(sats, required)
            return !meetsPayment(news) && isStillCovered
        }
        if (!lightning.isConfirmedInsufficient(required)) return false
        return fitting.all { hasMonthlyRoom(wallet, it, sats, epoch, alreadyPosted = true) == false }
    }

    /** The requests the wallet lists, read only when a notice names one not [known]. Null if unread or not needed. */
    private suspend fun listedKeysFor(active: Set<String>, known: Set<String>): Set<String>? {
        if (active.all { it in known }) return null
        return runSuspendCatching { requests().listedKeys() }.getOrNull()
    }

    private suspend fun clearStaleInsufficientBalance(
        wallet: NativeWallet,
        received: PaykitReceivedRead,
        paying: List<PaykitAllowance>,
        confirmedInsufficient: Set<String>,
        epoch: Long,
        activeAtStart: Set<String>?,
    ) {
        val active = activeAtStart.orEmpty() - confirmedInsufficient
        if (active.isEmpty() || noticeEpoch.get() != epoch) return
        val allowed = safeIsNoticeAllowed() ?: return
        if (noticeEpoch.get() != epoch) return
        if (!allowed || !isEnabled.first()) {
            safeRemoveNotices(active)
            return
        }
        val byKey = received.requests.associateBy { it.key }
        val listedKeys = listedKeysFor(active, byKey.keys + received.blocked)
        val kept = journal.read()
        val warned = warnedPayments()
        val manual = active.filterTo(mutableSetOf()) { it in kept.manualRequests || it in settled }
        // A failed read is different from a readable journal without a balance refusal.
        val attempts = lastNoticeAttempts(manual)
        val uncovered = mutableListOf<PaykitIncomingRequest>()
        val stale = active.filterTo(mutableSetOf()) { key ->
            val req = byKey[key]
            when {
                key == openRequest.value || key in received.blocked -> true
                req == null -> listedKeys != null && key !in listedKeys
                req.endsBalanceNotice || isExpiredNow(req.expiresAtMs) -> true
                !isEligibleForInsufficientNotice(req) || warned == null || warned.any { it.isFor(req) } -> false
                else -> {
                    val sats = req.sats ?: return@filterTo false
                    val record = if (key in manual) {
                        if (attempts == null || meetsPayment(isBeingPaid = key in requests().paying.value)) {
                            return@filterTo false
                        }
                        val attempt = attempts[key] ?: return@filterTo true
                        if (attempt.state != PaykitMethodAttempt.State.FAILED) return@filterTo false
                        attempt.shortAllowance ?: return@filterTo true
                    } else {
                        null
                    }
                    val fitting = paying.filter {
                        (record == null || it.id == record) && kept.covers(it, req) && it.fits(sats)
                    }
                    if (fitting.none { it.isReadyToPay || it.paidSats == null }) {
                        uncovered += req
                        false
                    } else {
                        isFundedOrOverLimit(req, wallet, fitting, kept, epoch)
                    }
                }
            }
        }
        // A partial read can omit an Allowance or retain it with isReadyToPay turned off.
        if (uncovered.isNotEmpty()) stale += confirmedUncovered(wallet, uncovered, kept, attempts.orEmpty())
        if (stale.isNotEmpty() && noticeEpoch.get() == epoch) safeRemoveNotices(stale)
    }

    private suspend fun confirmedUncovered(
        wallet: NativeWallet,
        uncovered: List<PaykitIncomingRequest>,
        kept: PaykitAllowanceState,
        attempts: Map<String, PaykitMethodAttempt>,
    ): Set<String> {
        val listed = runSuspendCatching { allowances.listed(wallet) }.getOrNull() ?: return emptySet()
        if (!listed.isWhole) return emptySet()
        val available = payingAllowances(listed.entries).filter { it.isReadyToPay || it.paidSats == null }
        return uncovered.filterNot { request ->
            val record = attempts[request.key]?.shortAllowance
            val covering = if (record == null) available else available.filter { it.id == record }
            covering.anyCovers(request, kept) ||
                checkedAgain(request, kept, listed.entries).any { record == null || it.id == record }
        }.keys
    }

    private fun awaitNode(request: PaykitIncomingRequest) {
        awaitingNode += request.key
        startWait(request)
    }

    // The user's until the Allowances change from the [paying] ones.
    private fun refuse(request: PaykitIncomingRequest, paying: List<PaykitAllowance>) {
        refusedUnder[request.key] = paying.ids
        waitingSince -= request.key
        heldAfter -= request.key
        requests().notifyChanged()
    }

    // A removal that could be noted can have come after one that couldn't.
    private fun Map<String, Long>.withLater(others: Map<String, Long>): Map<String, Long> =
        this + others.mapValues { (contact, atMs) -> maxOf(atMs, this[contact] ?: atMs) }

    /**
     * Notes that the [contacts] are deleted or blocked: every Allowance with them starts anew once they are back. It
     * reads none of these, and throws when that can't be kept, as they mustn't come back then. Another app of the
     * identity can save them all the same, so nothing is paid to them before that is kept. It throws as well once
     * [canWrite] says no, as after their wallet closed: the file can be the next identity's by then.
     */
    fun noteGone(contacts: Collection<String>, canWrite: () -> Boolean) {
        if (contacts.isEmpty()) return
        val nowMs = clock.nowMs()
        val gone = contacts.associateWith { nowMs }
        runCatching { journal.update(canWrite) { it.copy(goneAtMs = it.goneAtMs + gone) } }
            .onFailure { error ->
                if (error is PaykitWalletClosedError) return@onFailure
                gone.forEach { (contact, atMs) -> unnotedRemovals.merge(contact, atMs, ::maxOf) }
            }
            .getOrThrow()
    }

    /**
     * Notes who of the contacts with one of the [listed] Allowances is gone, see [isContact]. Once they are back,
     * nothing tells that they were, and the list can lack an Allowance with them now. While the app runs, that is
     * written once for as long as they are gone, and again only for what they accept meanwhile. It throws when that
     * can't be kept, and, once it is, when the wallet failed for another contact.
     */
    private suspend fun noteRemoved(listed: List<PaykitAllowance>, wallet: NativeWallet) {
        val open = listed.filter { it.mayYetPay }
        val answers = open.map { it.counterparty }.toSet().associateWith { runSuspendCatching { wallet.isContact(it) } }
        val gone = answers.filterValues { it.getOrNull() == false }.keys
        synchronized(notKept) {
            notKept -= answers.filterValues { it.getOrNull() == true }.keys
            noteGone(gone - notKept, canNote(wallet))
            notKept += gone
        }
        updateWithRemovals(canNote(wallet)) { kept ->
            kept.withStopped(open.filter { it.counterparty in gone && kept.startOf(it) != null }.ids)
        }
        answers.values.forEach { it.getOrThrow() }
    }

    // Writes [change], with the removals that couldn't be written down before.
    private fun updateWithRemovals(
        canWrite: () -> Boolean = journal.canWrite,
        change: (PaykitAllowanceState) -> PaykitAllowanceState,
    ) {
        val unnoted = unnotedRemovals.toMap()
        journal.update(canWrite) { kept -> change(kept).copy(goneAtMs = kept.goneAtMs.withLater(unnoted)) }
        unnoted.forEach { (contact, goneAt) -> unnotedRemovals.remove(contact, goneAt) }
    }

    /** [noteRemoved] after a payment, as the next [review] can be a while off. */
    private suspend fun noteRemovedContacts() = withContext(ioDispatcher) {
        runSuspendCatching {
            // One that closed meanwhile stopped nothing.
            reviewMutex.withLock { wallet()?.let { noteRemoved(allowances.current(), it) } }
        }.onFailure {
            Logger.warn("Failed to note removed contacts: '${PaykitWalletService.describe(it)}'", context = TAG)
        }
        Unit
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
        // The next read of the feed sends what is kept, and tells whom the wallet keeps. Another pass follows it.
        val wallet = wallet() ?: return PaykitAutomaticPayResult.STOPPED
        if (wallet.awaitsRemoval(request.payee) || wallet.isContact(request.payee) == null) {
            return PaykitAutomaticPayResult.WAITING
        }
        val (ready, notReady) = fitting.partition { it.isReadyToPay }
        for (allowance in ready) {
            var isBalanceOld = false
            val result = requests().payUnderAllowance(request, allowance.id, sats, isAppOnScreen) { payer ->
                val isStillPaid = stillPays(allowance, request, sats, payer)
                isBalanceOld = isStillPaid == null
                isStillPaid == true
            }
            if (isBalanceOld) {
                // Only now that it gave up its turn, for which every other payment and preview waits.
                awaitBalance(request)
                return payUnderFirst(request, sats, fitting)
            }
            if (result != PaykitAutomaticPayResult.LIMIT_REACHED) return result
        }
        return if (notReady.isEmpty()) PaykitAutomaticPayResult.LIMIT_REACHED else PaykitAutomaticPayResult.WAITING
    }

    // Asked right before a payment goes out, which can be long after it was decided. The contact is asked for once the
    // rest has waited for the wallet, as a read can bring its removal meanwhile, and then the sign-in and the screen,
    // as Pubky Ring can end the one, and the user leave the other, while that takes. What doesn't wait comes last:
    // whether they were removed, or the user began to delete them or signed out, by the time of the answers, and what
    // a payment by hand left, as one can have ended since. Null while that is still being read, which isn't waited for
    // here: whatever else pays or previews waits for this answer.
    private suspend fun stillPays(
        allowance: PaykitAllowance,
        request: PaykitIncomingRequest,
        sats: ULong,
        wallet: NativeWallet,
    ): Boolean? {
        val paying = payingAllowances()
        val isStillCovered = paying.any { it.id == allowance.id && it.isReadyToPay } &&
            isStillUnanswered(request, paying) && wallet.isContactNow(allowance.counterparty) == true &&
            !isSessionRefused() && isAppOnScreen.first() && journal.read().covers(allowance, request) &&
            !isLeaving(allowance.counterparty) && wallet === wallet()
        if (isStillCovered && lightning.isReadingBalance()) return null
        return isStillCovered && canPay(sats) && isReconciled(wallet)
    }

    // For good: a limit that frees up later never pays a request the user was asked about.
    private suspend fun onLimitReached(request: PaykitIncomingRequest, sats: ULong, tried: Set<String> = emptySet()) {
        // Its contact can be removed while the request is looked at again, or was deleted and the removal is to come.
        // When that can't be told now, or an Allowance that wasn't [tried] pays it as they are listed by now, the next
        // pass decides, and this one goes on with the other requests. One within the limit of a payment is hidden until
        // it is decided, so it waits as any other.
        val wallet = wallet() ?: return
        val isContact = runSuspendCatching {
            if (isPaidByAnother(request, sats, tried, wallet)) null else wallet.isContactNow(request.payee)
        }.getOrElse {
            Logger.warn("Failed to look at a request again: '${PaykitWalletService.describe(it)}'", context = TAG)
            null
        }
        if (isContact == null) startWait(request)
        if (isContact != true) return
        // Allowances can be turned off meanwhile too: the user hears nothing more of them then.
        val isTold = isEnabled.first()
        settle(request)
        if (isTold) tell(PaykitAllowanceEvent.LimitReached(request.payee, sats))
    }

    // Whether an Allowance that isn't one of [tried] pays [request], now, once it starts or once it was checked again.
    // True as well while Paykit can't read every Allowance. One can have come since the ones that pay were listed.
    private suspend fun isPaidByAnother(
        request: PaykitIncomingRequest,
        sats: ULong,
        tried: Set<String>,
        wallet: NativeWallet,
    ): Boolean {
        val listed = allowances.listed(wallet).takeIf { it.hasAll }?.entries ?: return true
        val kept = journal.read()
        return (coveringAllowances(listed) + checkedAgain(request, kept, listed))
            .any { it.id !in tried && kept.covers(it, request) && it.fits(sats) }
    }

    private fun settle(request: PaykitIncomingRequest) {
        // The pass that settles it ends before the next wallet opens.
        leaveToUser(request.key, journal.canWrite)
        requests().notifyChanged()
    }

    /**
     * Never tries the request with the key [key] again, also after a restart unless [canWrite] says no, as after its
     * wallet closed: the file can be the next identity's by then.
     */
    fun leaveToUser(key: String, canWrite: () -> Boolean) {
        runCatching { keepForUser(key, canWrite) }
            .onFailure { Logger.warn("Failed to note a request that isn't paid automatically", it, context = TAG) }
    }

    /** As [leaveToUser], but throws when that can't be kept for after a restart. */
    fun keepForUser(key: String, canWrite: () -> Boolean) {
        settled += key
        waitingSince -= key
        heldAfter -= key
        journal.update(canWrite) { it.copy(manualRequests = it.manualRequests + key) }
    }

    /** The automatic payment [attemptId] of [sats] to [counterparty] went through. Only the first call counts. */
    fun onPaid(attemptId: String, counterparty: String, sats: ULong) {
        if (!paidAttempts.add(attemptId)) return
        tell(PaykitAllowanceEvent.PaidAutomatically(attemptId, counterparty, sats))
    }

    private fun tell(event: PaykitAllowanceEvent) {
        tellLater(PaykitAllowanceNotice(signIn() ?: return, event))
    }

    /** Keeps [notice] for the next listener of its sign-in, as this one left before the user could read it. */
    fun tellLater(notice: PaykitAllowanceNotice) {
        // The oldest makes way once too many wait.
        while (_events.trySend(notice).isFailure) _events.tryReceive()
    }

    /**
     * Saves that the user was told of [attemptId], so nobody tells it after a restart. Only once they were: when the
     * app closes before that, Paykit's outcome still tells it, unless it came already.
     */
    suspend fun onPaidTold(attemptId: String) = withContext(ioDispatcher) {
        runSuspendCatching { requests().journal.noteToldPaid(attemptId) }
            .onFailure { Logger.warn("Failed to save that an automatic payment was told", it, context = TAG) }
        Unit
    }

    /**
     * Forgets what the user wasn't told yet, as at a sign-out: the next identity never hears of it. No Allowance waits
     * for a read any more either. What is settled or was refused stays so, as the same identity can sign in again. So
     * does a removal that couldn't be written down, see [forgetRemovals].
     */
    fun reset() {
        heldBack = emptySet()
        hasArrived = false
        loggedForUser.clear()
        paidAttempts.clear()
        noticeEpoch.incrementAndGet()
        deferredNotices.set(null)
        afterSync.set(null)
        afterTransfer.set(null)
        invalidateAllNotices()
        keyInvalidation.clear()
        val jobs = synchronized(activeNoticeJobs) { activeNoticeJobs.toList() }
        jobs.forEach { it.cancel() }
        monthlyChecks.clear()
        notifiedInsufficientBalance.clear()
        while (_events.tryReceive().isSuccess) Unit
    }

    /** Forgets who is gone, noted or not: the file that is for went, or is the next identity's. */
    fun forgetRemovals() {
        unnotedRemovals.clear()
        synchronized(notKept) { notKept.clear() }
    }
}
