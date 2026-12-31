package to.bitkit.onchain

import android.os.SystemClock
import com.synonym.bitkitcore.AddressType
import com.synonym.bitkitcore.OnchainActivity
import com.synonym.bitkitcore.OnchainEventTransaction
import com.synonym.bitkitcore.OnchainWalletEvent
import com.synonym.bitkitcore.OnchainWalletEventKind
import com.synonym.bitkitcore.OnchainWalletInterface
import com.synonym.bitkitcore.PaymentType
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import to.bitkit.data.CacheStore
import to.bitkit.di.IoDispatcher
import to.bitkit.di.json
import to.bitkit.ext.nowMs
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.WalletScope
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.SparkRepo
import to.bitkit.services.CoreService
import to.bitkit.utils.Logger
import java.io.File
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlin.math.abs
import kotlin.time.AbstractLongTimeSource
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.DurationUnit
import kotlin.time.ExperimentalTime
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** What the app tells the user about an on-chain event. The pump decides it, the wiring shows it. */
sealed interface OnchainEventNotice {
    val txid: String

    /** An incoming payment that the user was not told about yet. */
    data class Received(override val txid: String, val sats: ULong) : OnchainEventNotice

    /** An incoming payment was replaced by its sender. */
    data class ReceivedReplaced(override val txid: String) : OnchainEventNotice

    /** A payment of this wallet was replaced by a transaction this wallet did not make. */
    data class SentReplaced(override val txid: String) : OnchainEventNotice

    /** A confirmed transaction lost its block. */
    data class Unconfirmed(override val txid: String) : OnchainEventNotice

    /** A transaction left the mempool and nothing replaced it. */
    data class Removed(override val txid: String) : OnchainEventNotice

    /** The addresses of [type] were turned on again, as the coins of a dropped payment are back there. */
    data class AddressTypeOn(override val txid: String, val type: AddressType) : OnchainEventNotice

    /** The addresses of [types] were turned on, as the look at the types that were off found something there. */
    data class AddressTypesFound(val types: Set<AddressType>) : OnchainEventNotice {
        override val txid = ""
    }
}

/** The rule for announcing an incoming payment. It has no state: everything it looks at is in [Receive]. */
object OnchainEventRules {
    /**
     * How far a block's time may be from the device clock for a payment told as confirmed to count as new, as in the
     * released app. A sync that reaches addresses it did not ask about before, or an address type that is shown again,
     * tells old payments without `history`, and those stay silent.
     */
    val MAX_CONFIRMED_AGE = 1.hours

    /**
     * @property amountSats Received minus sent, as the event has it.
     * @property history A full scan found the payment, or it has no block and the scan of a restore is still owed.
     * @property blockTime The block's time in seconds, for a `Confirmed` event.
     * @property activity The activity as it is after the events were applied. Null when there is none.
     * @property isBeforeRestore The payment was in a block before the wallet was restored, so it is no news whatever
     * found it and whatever address it pays.
     * @property replacesAnnounced The payment replaces one of the same value to the same address that was announced,
     * or that was kept silent for good.
     * @property paysShownAddress The payment is to an address the user was shown, so it is news although a full scan
     * found it: it came during that scan.
     * @property alreadyTold The part of the amount the receive screen told the user before the wallet listed it.
     */
    data class Receive(
        val amountSats: Long,
        val own: Boolean,
        val history: Boolean,
        val isBeforeRestore: Boolean = false,
        val blockTime: ULong? = null,
        val activity: ActivityFacts? = ActivityFacts(),
        val replacesAnnounced: Boolean = false,
        val paysShownAddress: Boolean = false,
        val alreadyTold: ULong = 0uL,
    )

    data class ActivityFacts(
        val isReceived: Boolean = true,
        val isTransfer: Boolean = false,
        val hasChannel: Boolean = false,
        val isSeen: Boolean = false,
        val doesExist: Boolean = true,
    )

    /**
     * Whether the user is told "payment received" now. `seenAt` of the activity is the one record that a payment was
     * announced, so the answer for an announced payment is no, whoever announced it. Every input is the same when an
     * event is read a second time.
     */
    fun announces(receive: Receive, nowSecs: Long): Boolean {
        val activity = receive.activity ?: return false
        if (receive.amountSats <= receive.alreadyTold.toLong() || receive.own || receive.replacesAnnounced) return false
        if (receive.isBeforeRestore || (receive.history && !receive.paysShownAddress)) return false
        if (!activity.isReceived || !activity.doesExist || activity.isSeen) return false
        if (activity.isTransfer || activity.hasChannel) return false
        val blockTime = receive.blockTime ?: return true
        return abs(nowSecs - blockTime.toLong()) <= MAX_CONFIRMED_AGE.inWholeSeconds
    }
}

/** A transaction the wallet lists, unconfirmed or in a block, as an event told it. */
data class OnchainListedTransaction(
    val txid: String,
    val isConfirmed: Boolean,
    /** Found by a full scan: work that must not run once per transaction of a first scan looks at this. */
    val isHistory: Boolean,
    val outputAddresses: List<String>,
)

/**
 * What the rest of the app does when the wallet's list of transactions changes. The switch to the bitkit-core wallet
 * sets these; until then they do nothing.
 *
 * They are called in the pump's turn and never wait there. They are plain functions so that none can suspend, and a
 * receiver must not block with a synchronous wait either: it launches a coroutine of its own, or sends to a channel,
 * and returns. A wipe and the look for unlisted activities hold the wallet's turn while they wait for the pump's, so
 * an effect that waited for the wallet would hang for ever.
 *
 * @property listed The transactions one read of events lists. Called at least once per event, so it must hold when
 * repeated: the send attempt that made a transaction and the address reservations follow it.
 * @property unlisted The transactions that left the list or lost their block. Called at least once per event.
 * @property notice Called at most once per notice.
 * @property activitiesChanged The stored activities changed; true when tags may have changed with them.
 * @property incomingApplied A drain applied incoming payments, which may be from contacts. Called once per drain,
 * for the look that gives received activities their contacts: it waits for other work, so it never runs in the turn.
 */
class OnchainEventEffects(
    val listed: (List<OnchainListedTransaction>) -> Unit = {},
    val unlisted: (List<String>) -> Unit = {},
    val notice: (OnchainEventNotice) -> Unit = {},
    val activitiesChanged: (tagsChanged: Boolean) -> Unit = {},
    val incomingApplied: () -> Unit = {},
)

/** An event that could not be applied, kept on disk so that it is counted across restarts and not dropped unseen. */
@Serializable
data class OnchainEventFailures(
    /** The oldest pending event, while it fails on its own. */
    val failing: Failing? = null,
    /** The last events that were given up, newest last. */
    val skipped: List<Skipped> = emptyList(),
) {
    @Serializable
    data class Failing(val id: ULong, val txid: String, val attempts: Int)

    @Serializable
    data class Skipped(val id: ULong, val txid: String, val kind: String, val at: Long, val error: String)
}

/** The file of [OnchainEventFailures], beside the wallet's store. One that is missing or unreadable is no failure. */
@Singleton
class OnchainEventFailureStore internal constructor(
    private val ioDispatcher: CoroutineDispatcher,
    private val file: (walletIndex: Int) -> File,
) {
    private companion object {
        const val TAG = "OnchainEventFailureStore"
        const val FILE_PATH = "onchain-events/failures.json"
    }

    @Inject
    constructor(@IoDispatcher ioDispatcher: CoroutineDispatcher, core: OnchainWalletCore) :
        this(ioDispatcher, { File(core.storagePath(it), FILE_PATH) })

    suspend fun load(walletIndex: Int): OnchainEventFailures = withContext(ioDispatcher) {
        runCatching { json.decodeFromString<OnchainEventFailures>(file(walletIndex).readText()) }
            .getOrDefault(OnchainEventFailures())
    }

    /** False when the file could not be written. */
    suspend fun save(walletIndex: Int, failures: OnchainEventFailures): Boolean =
        withContext(ioDispatcher) {
            runCatching {
                val target = file(walletIndex)
                if (failures == OnchainEventFailures()) {
                    target.delete()
                } else {
                    target.parentFile?.mkdirs()
                    val pending = File(target.path + ".tmp")
                    pending.writeText(json.encodeToString(failures))
                    check(pending.renameTo(target)) { "Failed to replace the on-chain event failures" }
                }
            }.onFailure {
                Logger.error("Failed to store the on-chain event failures: ${redacted(it)}", context = TAG)
            }.isSuccess
        }
}

/**
 * What the wallet's record says of its restore. The defaults are those of a wallet that was not restored.
 *
 * @property historyUpTo See [OnchainWalletFloors.historyUpTo]. Null exactly when the wallet was not restored.
 * @property isScanOwed See [OnchainWalletFloors.isRestoreScanOwed].
 */
data class OnchainRestoreFacts(val historyUpTo: UInt? = null, val isScanOwed: Boolean = false)

/** Runs one read of a drain, see [OnchainEventPump.drain]. Returns what the read returns. */
fun interface OnchainEventTurn {
    suspend fun take(read: suspend (restore: OnchainRestoreFacts) -> Boolean): Boolean
}

/**
 * @property applied Events applied and acknowledged.
 * @property skippedTxids The transactions of events that were given up after [OnchainEventPump.MAX_ATTEMPTS].
 */
data class OnchainEventDrainResult(val applied: Int = 0, val skippedTxids: List<String> = emptyList())

/**
 * The activities as the pump needs them, behind an interface so that a test can stand in for the database. Each call
 * is one turn on the queue of the activity database, however many activities it is about.
 */
interface OnchainEventActivities {
    /** The wallet id the activities of the app's own wallet have. */
    val walletId: String

    /** bitkit-core's `applyOnchainWalletEvents`: one database transaction. */
    suspend fun apply(events: List<OnchainWalletEvent>)

    /**
     * Asks whether the database takes a write, and throws when it does not: the details row of [event]'s transaction
     * is written again as it is stored. When none is stored it is written from the event and deleted again, so that
     * no row stays that an apply left out on purpose. Dying between the two can leave that one row.
     */
    suspend fun writeDetails(event: OnchainWalletEvent)

    /** The on-chain activities of [txids], by txid. An activity's id can be another value than its txid. */
    suspend fun byTxid(txids: Collection<String>): Map<String, OnchainActivity>

    /** The received payments that pay [address], with what each pays to it. */
    suspend fun paidTo(address: String): List<OnchainPaidActivity>

    /** The inputs and outputs stored for a transaction, or null when no row holds them. */
    suspend fun storedTransaction(txid: String): OnchainStoredTransaction? = null

    /** Marks received payments as boosted by a child transaction, as (parent txid, child txid). */
    suspend fun markBoostedBy(links: List<Pair<String, String>>) = Unit

    /**
     * Takes child transactions out of the received payments they boosted, as (parent txid, child txid), and returns
     * whether that changed one.
     */
    suspend fun unmarkBoostedBy(links: List<Pair<String, String>>): Boolean = false

    /**
     * Stores that the payments were announced, or never will be, and returns the ids of the activities it marked. A
     * notice is given only for one of these. One write per activity: bitkit-core has no call that marks several in
     * one transaction. An activity that is gone or cannot be marked is left out and does not hold back the rest.
     */
    suspend fun markSeen(activities: List<OnchainActivity>): Set<String>

    /** Marks incoming payments as transfers, with the id of the channel a payment closes, by txid. */
    suspend fun markTransfers(channelIdByTxid: Map<String, String?>)

    /** The funding outputs of the closed channels on record, with their channel ids. */
    suspend fun closedChannelFundings(): Map<OnchainOutpoint, String>

    /** The funding outputs of the open channels the node told of in this run. Whatever spends one closes it. */
    suspend fun openChannelFundings(): Map<OnchainOutpoint, String> = emptyMap()

    /** The sweeps of closed channels the app or the node knows, by txid, each with a channel it pays. */
    suspend fun sweepChannels(): Map<String, String> = emptyMap()

    /** The newest received payments, for a look whether one closed a channel. */
    suspend fun newestReceived(): List<OnchainActivity> = emptyList()

    /** The transactions Spark made to pay out of Spending, as far as the app knows them now. */
    suspend fun sparkWithdrawalTxids(): Set<String>

    /** The deposits to Spending this app sent that Spark has not claimed. */
    suspend fun sparkDepositTxids(): Set<String>

    /** The on-chain activities of the wallet that are unconfirmed and exist. */
    suspend fun unconfirmed(): List<OnchainActivity>

    /** Sets `doesExist` to false and leaves the rest of each activity as it is. Returns the txids it changed. */
    suspend fun markRemoved(activities: List<OnchainActivity>): List<String>
}

/** [OnchainEventActivities] on the activity database of bitkit-core and on what Spark knows. */
@Singleton
class CoreOnchainEventActivities @Inject constructor(
    private val coreService: Provider<CoreService>,
    private val sparkRepo: Provider<SparkRepo>,
    private val lightningRepo: Provider<LightningRepo>,
    private val cacheStore: CacheStore,
) : OnchainEventActivities {
    private val activity get() = coreService.get().activity

    override val walletId: String get() = WalletScope.default

    override suspend fun apply(events: List<OnchainWalletEvent>) = activity.applyOnchainWalletEvents(events, walletId)

    override suspend fun writeDetails(event: OnchainWalletEvent) = activity.rewriteOnchainEventDetails(event, walletId)

    override suspend fun byTxid(txids: Collection<String>) = activity.onchainActivitiesByTxId(txids, walletId)

    override suspend fun paidTo(address: String) = activity.onchainPaymentsTo(address, walletId)

    override suspend fun storedTransaction(txid: String) = activity.storedOnchainTransaction(txid, walletId)

    override suspend fun markBoostedBy(links: List<Pair<String, String>>) =
        activity.markReceivedBoostedBy(links, walletId)

    override suspend fun unmarkBoostedBy(links: List<Pair<String, String>>) =
        activity.unmarkReceivedBoostedBy(links, walletId)

    override suspend fun markSeen(activities: List<OnchainActivity>) = activity.markOnchainActivitiesSeen(activities)

    override suspend fun markTransfers(channelIdByTxid: Map<String, String?>) =
        activity.markOnchainTransfers(channelIdByTxid, walletId)

    override suspend fun closedChannelFundings() = activity.closedChannelFundings()

    override suspend fun openChannelFundings() = lightningRepo.get().knownChannelFundings()

    override suspend fun sweepChannels(): Map<String, String> {
        // The saved ones are there without the node
        val saved = cacheStore.data.first().balance?.closesToSavings.orEmpty()
            .mapNotNull { (it.txid?.lowercase() ?: return@mapNotNull null) to (it.channelId ?: return@mapNotNull null) }
        return lightningRepo.get().knownSweepChannels() + saved
    }

    override suspend fun newestReceived() = activity.newestReceivedOnchain(walletId)

    override suspend fun sparkWithdrawalTxids() = sparkRepo.get().knownWithdrawalTxids()

    override suspend fun sparkDepositTxids() = sparkRepo.get().sentDepositTxids()

    override suspend fun unconfirmed() = activity.unconfirmedOnchainActivities(walletId)

    override suspend fun markRemoved(activities: List<OnchainActivity>) =
        activity.markOnchainActivitiesRemoved(activities)
}

/**
 * Turns the events of the bitkit-core wallet into activities and notices. The only code that reads, applies and
 * acknowledges them, one batch at a time and in the order they were read.
 *
 * bitkit-core decides what an event means for an activity: id, amount, fee, state, the link from a replacement to
 * what it replaced, and the tags and contact that go with it. The pump adds what core cannot know: the mark of a
 * transfer, and whether the user is told.
 *
 * Dying anywhere repeats the events that were not acknowledged. Applying them again changes nothing, a payment that
 * was announced has `seenAt` and is not announced again, and the other notices are given after the acknowledgement.
 * Its own notice is given when the read of events ends, so dying before that loses it.
 * A batch is not given up half way when its caller is cancelled, which happens far more often than dying.
 *
 * Its turn waits for no network and for nothing on the main thread: it reads the wallet's store and the activity
 * database, and the effects cannot wait.
 */
@OptIn(ExperimentalTime::class)
@Singleton
class OnchainEventPump internal constructor(
    private val activities: OnchainEventActivities,
    private val failureStore: OnchainEventFailureStore,
    private val shownAddresses: OnchainShownAddresses,
    private val clock: Clock,
    // Time that passed, for the wait before a failure is counted again: the wall clock can be set
    private val elapsed: TimeSource,
) {
    @Inject
    constructor(
        activities: OnchainEventActivities,
        failureStore: OnchainEventFailureStore,
        shownAddresses: OnchainShownAddresses,
        clock: Clock,
    ) : this(activities, failureStore, shownAddresses, clock, ElapsedRealtime)

    companion object {
        private const val TAG = "OnchainEventPump"

        /** The most events bitkit-core returns in one read. */
        const val BATCH_SIZE = 1_000u

        /** Reads per drain. A drain that still finds events after this many leaves them to the next one. */
        const val MAX_BATCHES = 100

        /** How often a failure of an event is counted, while the database takes a write, before it is given up. */
        const val MAX_ATTEMPTS = 3

        /**
         * A failure is counted once per start of the app, and again after this long in the same process, by time
         * that passed, sleep included, and not by the wall clock.
         */
        val RECOUNT_AFTER = 24.hours

        /** How many given-up events the failure record keeps. */
        const val MAX_SKIPPED_KEPT = 50

        private const val MAX_ERROR_LENGTH = 200
    }

    // One read of events at a time, and none beside the look for unlisted activities or the end of a failure record.
    // Two drains at once take turns read by read: each read takes what is pending then, so no event is applied twice.
    private val turn = Mutex()

    @Volatile
    private var effects = OnchainEventEffects()

    // The failures counted since the app started, with a mark of when. An event is counted once per start, so that
    // the syncs of one session do not give it up, and again after RECOUNT_AFTER, because a process with the
    // foreground service can live for days and the event holds back every later one. Guarded by turn.
    private val counted = mutableMapOf<Counted, TimeMark>()

    // The closed channels whose payment was looked for among the stored ones. Guarded by turn.
    private val lookedAtCloses = mutableSetOf<String>()

    fun setEffects(effects: OnchainEventEffects) {
        this.effects = effects
    }

    /** The inputs and outputs stored for a transaction of the app's own wallet, or null when no row holds them. */
    suspend fun storedTransaction(txid: String): OnchainStoredTransaction? = activities.storedTransaction(txid)

    /** Marks received payments as boosted by a child transaction, as (parent txid, child txid). */
    suspend fun markBoostedBy(links: List<Pair<String, String>>) = activities.markBoostedBy(links)

    /** Takes child transactions out of the received payments they boosted, as (parent txid, child txid). */
    suspend fun unmarkBoostedBy(links: List<Pair<String, String>>) {
        if (activities.unmarkBoostedBy(links)) tell { it.activitiesChanged(false) }
    }

    /**
     * For the receive screen, which sees [sats] at [address] before the wallet lists the payment: returns the part the
     * user does not know of, 0 for none, and has stored that they are told about it. The caller shows it then, also
     * when it is cancelled meanwhile.
     *
     * It is decided and stored in the pump's turn, so a payment is told here or announced there and never both. When
     * it cannot be stored nothing is told: the pump announces the payment once the wallet lists it.
     */
    suspend fun tellShown(address: String, sats: ULong): ULong {
        if (sats == 0uL) return 0uL
        return turn.withLock {
            runSuspendCatching { shownAddresses.tell(address, sats, activities.paidTo(address)) }
                .onFailure { Logger.error("Failed to store what is told: ${redacted(it)}", context = TAG) }
                .getOrDefault(0uL)
        }
    }

    /**
     * For a wallet whose store is deleted: a new store counts its events from the start again. Waits for a read of
     * events that is running, which could otherwise write the record back; the wallet's owner gives a drain of that
     * store no further read. With a [limit] it waits no longer, see [withTurn].
     */
    suspend fun forgetFailures(walletIndex: Int, limit: Duration? = null) {
        turn.withTurn(limit) {
            failureStore.save(walletIndex, OnchainEventFailures())
            counted.keys.removeAll { it.walletIndex == walletIndex }
        }
    }

    /**
     * Applies every pending event of [wallet] and acknowledges it. Needs no network.
     *
     * Each read of events runs in [inTurn], which is where the wallet's owner takes its own turn and looks whether
     * the wallet is still the open one: whatever waits for that turn waits for one read at most, and an error from
     * it ends the drain between two reads. A caller that is cancelled is noticed there too.
     *
     * The received payments of a read are told when it ends, in any way and still in its turn, so while the wallet is
     * the open one: the oldest first, and one to a shown address last, because each sheet replaces the one before it.
     *
     * Throws when the wallet cannot be read or acknowledged, and when an event cannot be applied yet. What was
     * acknowledged before stays done, and the next drain goes on from there.
     */
    suspend fun drain(
        wallet: OnchainWalletInterface,
        walletIndex: Int,
        inTurn: OnchainEventTurn = OnchainEventTurn { it(OnchainRestoreFacts()) },
    ): OnchainEventDrainResult {
        val drain = Drain(wallet, walletIndex)
        try {
            repeat(MAX_BATCHES) {
                currentCoroutineContext().ensureActive()
                val hasMore = inTurn.take { turn.withLock { read(drain, restore = it) } }
                if (!hasMore) return drain.result()
            }
            return drain.result()
        } finally {
            if (drain.hasIncoming) tell { it.incomingApplied() }
        }
    }

    // One read of events with all that follows from it. False when nothing is pending.
    private suspend fun read(drain: Drain, restore: OnchainRestoreFacts): Boolean {
        drain.restore = restore
        val events = drain.wallet.listPendingEvents(BATCH_SIZE)
        if (events.isEmpty()) return false
        // Local work with an end, so it is finished also when the caller stops waiting: a read cut off between the
        // record of an announcement and its notice would lose the notice
        withContext(NonCancellable) {
            try {
                applyBatch(drain, events)
            } finally {
                drain.takeReceived().forEach { notice -> tell { it.notice(notice) } }
            }
        }
        return true
    }

    /**
     * Hides the unconfirmed activities whose transactions [wallet] does not list, for after the first full scan of a
     * store of a seed that was used before. An activity a released version made for a transaction that was replaced
     * or dropped before this store existed gets no event, and would stay pending beside its replacement.
     *
     * Only activities made before the list was read, no transfer and nothing Spark sent or pays out: those have
     * records of their own, and a payout may not have reached the server yet. Nothing but `doesExist` changes, and an
     * event that lists the transaction later sets it back. No drain runs between the read of the list and the last
     * write. Returns the transactions it hid.
     */
    suspend fun hideUnlisted(wallet: OnchainWalletInterface): List<String> = turn.withLock {
        val readAtSecs = (clock.nowMs() / MS_PER_SECOND).toULong()
        // Matched on the txid, never on the id: ldk-node's ids were not txids
        val listed = wallet.listTransactions().mapTo(mutableSetOf()) { it.txid }
        val candidates = activities.unconfirmed()
            .filter { !it.isTransfer && (it.createdAt ?: it.timestamp) < readAtSecs }
        if (candidates.isEmpty()) return@withLock emptyList()
        val spark = activities.sparkWithdrawalTxids() + activities.sparkDepositTxids()
        val unlisted = candidates.filter { it.txId !in listed && it.txId !in spark }
        if (unlisted.isEmpty()) return@withLock emptyList()
        val hidden = withContext(NonCancellable) { activities.markRemoved(unlisted) }
        if (hidden.isNotEmpty()) {
            Logger.info("Hid '${hidden.size}' unconfirmed activities the wallet does not list", context = TAG)
            tell { it.unlisted(hidden) }
            tell { it.activitiesChanged(false) }
        }
        hidden
    }

    /**
     * Marks the incoming payments of [txids] as transfers from Spending, for the withdrawals Spark told after their
     * events were applied. A payment that was announced meanwhile still leaves the payments.
     */
    suspend fun markSparkWithdrawals(txids: Collection<String>) = turn.withLock {
        if (txids.isEmpty()) return@withLock
        withContext(NonCancellable) { activities.markTransfers(txids.associateWith { null }) }
        tell { it.activitiesChanged(false) }
    }

    /**
     * Marks the received payments that turn out to come from a closed channel: a sweep whose txid the app learned, or a
     * channel that was recorded as closed, after the wallet listed the payment.
     */
    suspend fun markChannelCloses() = turn.withLock {
        val marks = activities.sweepChannels().toMutableMap()
        val fundings = activities.closedChannelFundings().filterValues { it !in lookedAtCloses }
        if (fundings.isNotEmpty()) {
            activities.newestReceived().filter { !it.isTransfer && it.txId !in marks }.forEach { payment ->
                val inputs = activities.storedTransaction(payment.txId)?.inputs.orEmpty()
                inputs.firstNotNullOfOrNull { fundings[it] }?.let { marks[payment.txId] = it }
            }
        }
        val unmarked = if (marks.isEmpty()) {
            emptySet()
        } else {
            activities.byTxid(marks.keys).filterValues {
                it.txType == PaymentType.RECEIVED && (!it.isTransfer || it.channelId == null)
            }.keys
        }
        if (unmarked.isNotEmpty()) {
            withContext(NonCancellable) { activities.markTransfers(marks.filterKeys { it in unmarked }) }
            tell { it.activitiesChanged(false) }
        }
        lookedAtCloses += fundings.values
    }

    /**
     * Runs [block] while no event is applied, for work on activities that must not meet one half way. It has to be
     * short and to call nothing of the on-chain wallet: a drain holds the wallet's turn when it waits for this one.
     */
    suspend fun <T> whileNothingIsApplied(block: suspend () -> T): T = turn.withLock { block() }

    private suspend fun applyBatch(drain: Drain, events: List<OnchainWalletEvent>) {
        val failure = runSuspendCatching { activities.apply(events) }.exceptionOrNull()
        if (failure != null) {
            Logger.warn("Failed to apply '${events.size}' events at once: ${redacted(failure)}", context = TAG)
            applyOneByOne(drain, events)
            return
        }
        afterApply(drain, events, read = events)
        acknowledge(drain, events)
    }

    // One event per database transaction, so that the one that fails is known and the ones before it are done. The
    // first event that cannot be applied stops the drain, because a later event of the same transaction must not be
    // applied before it. After MAX_ATTEMPTS drains it is written down, logged and acknowledged unapplied.
    private suspend fun applyOneByOne(drain: Drain, events: List<OnchainWalletEvent>) {
        events.forEach { event ->
            val failure = runSuspendCatching { activities.apply(listOf(event)) }.exceptionOrNull()
            if (failure == null) {
                afterApply(drain, listOf(event), read = events)
                acknowledge(drain, listOf(event))
            } else {
                if (!giveUp(drain, event, failure)) throw failure
                drain.wallet.acknowledgeEvents(event.id)
                drain.skippedTxids += event.txid
            }
        }
    }

    private suspend fun acknowledge(drain: Drain, events: List<OnchainWalletEvent>) {
        val lastId = events.last().id
        drain.wallet.acknowledgeEvents(lastId)
        drain.applied += events.size
        forgetFailure(drain.walletIndex, lastId)
        giveNotices(events)
    }

    // Counts a failure of `event` and says whether it is given up now
    private suspend fun giveUp(drain: Drain, event: OnchainWalletEvent, error: Throwable): Boolean {
        val walletIndex = drain.walletIndex
        val count = Counted(walletIndex, event.id, event.txid)
        if (counted[count]?.let { it.elapsedNow() < RECOUNT_AFTER } == true) return false
        // Only when the database takes a real write now is the event at fault and not the database: no event is
        // given up for a full disk. The details row of the event's transaction is written for that. An apply
        // proves nothing: bitkit-core commits one that changes nothing without touching the disk.
        if (runSuspendCatching { activities.writeDetails(event) }.isFailure) return false
        val failures = failureStore.load(walletIndex)
        val attempts = 1 + (failures.failing?.takeIf { it.id == event.id && it.txid == event.txid }?.attempts ?: 0)
        if (attempts < MAX_ATTEMPTS) {
            // An attempt that cannot be written down is not counted: the next drain reads the old count
            val failing = OnchainEventFailures.Failing(event.id, event.txid, attempts)
            if (failureStore.save(walletIndex, failures.copy(failing = failing))) counted[count] = elapsed.markNow()
            Logger.warn("Failed to apply event '${event.id}', attempt '$attempts': ${redacted(error)}", context = TAG)
            return false
        }
        val skipped = OnchainEventFailures.Skipped(
            id = event.id,
            txid = event.txid,
            kind = event.kind.name(),
            at = clock.nowMs() / MS_PER_SECOND,
            error = redacted(error).take(MAX_ERROR_LENGTH),
        )
        val given = failures.copy(failing = null, skipped = (failures.skipped + skipped).takeLast(MAX_SKIPPED_KEPT))
        // Not given up without its record
        if (!failureStore.save(walletIndex, given)) return false
        Logger.error(
            "Gave up event '${event.id}' of kind '${skipped.kind}' after '$attempts' attempts: ${skipped.error}",
            context = TAG,
        )
        return true
    }

    // An event that was applied after all is not counted any more
    private suspend fun forgetFailure(walletIndex: Int, upToId: ULong) {
        val failures = failureStore.load(walletIndex)
        val failing = failures.failing ?: return
        if (failing.id <= upToId) failureStore.save(walletIndex, failures.copy(failing = null))
    }

    // The app's own part. It runs before the acknowledgement, so it runs again when the app dies in between: every
    // step reads the state it would write and leaves it alone when it is there.
    //
    // `read` is everything read with `events`. It differs when the events are applied one by one: a replacement is
    // told before the event that links it to what it replaced, and the link is taken from there.
    private suspend fun afterApply(drain: Drain, events: List<OnchainWalletEvent>, read: List<OnchainWalletEvent>) {
        val found = events.mapNotNull { it.found() }
        val unlisted = events.filter { it.found() == null }.map { it.txid }
        // Before the effects run: the app moves on to its next address once this one is paid
        if (found.any { it.isIncoming }) noteShown(drain)
        if (found.isNotEmpty()) tell { it.listed(found.map(Found::listed)) }
        if (unlisted.isNotEmpty()) tell { it.unlisted(unlisted) }
        val incoming = found.filter { it.transaction.amountSats >= 0 }
        if (incoming.isNotEmpty()) {
            drain.hasIncoming = true
            runSuspendCatching { followIncoming(drain, incoming, read) }
                .onFailure { Logger.error("Failed to follow up incoming events: ${redacted(it)}", context = TAG) }
        }
        // A replacement takes over the tags of what it replaced
        val tagsChanged = events.any { it.kind is OnchainWalletEventKind.Replaced }
        tell { it.activitiesChanged(tagsChanged) }
    }

    // Kept for the drain, because its first read can make the app leave an address that its next read pays
    private suspend fun noteShown(drain: Drain) {
        drain.isShownKnown = false
        runSuspendCatching { shownAddresses.shown() }
            .onSuccess {
                drain.isShownKnown = true
                drain.shown += it.addresses
                drain.told = it.told.mapTo(mutableSetOf()) { told -> told.address }
            }
            .onFailure { Logger.error("Failed to read the shown addresses: ${redacted(it)}", context = TAG) }
    }

    private suspend fun followIncoming(drain: Drain, incoming: List<Found>, read: List<OnchainWalletEvent>) {
        val transfers = markTransfers(incoming)
        // The others have no block and are no news: nothing to decide, which is most of a first scan after an update
        val candidates = incoming.filter {
            it.isNews(drain) || it.blockTime != null || it.isUnconfirmedHistory(drain)
        }
        if (candidates.isEmpty()) return
        val batch = Batch(
            transfers = transfers,
            replaces = replacements(read),
            byTxid = activities.byTxid(candidates.map { it.event.txid }),
        )
        candidates.forEach { announce(drain, it, batch) }
        if (batch.neverNews.isEmpty()) return
        // Best effort: one that is not marked is looked at again with its next block
        runSuspendCatching { activities.markSeen(batch.neverNews.values.toList()) }
            .onFailure { Logger.error("Failed to mark silent payments as seen: ${redacted(it)}", context = TAG) }
    }

    // A withdrawal from Spending, the sweep of a closed channel and what spends a channel's funding output are
    // transfers. The lists are read once per read of events, and only an event that matches one costs a look at its
    // activity. Returns the txids it matched.
    private suspend fun markTransfers(incoming: List<Found>): Set<String> {
        val spark = runSuspendCatching { activities.sparkWithdrawalTxids() }
            .onFailure { Logger.warn("Failed to read the withdrawals from Spending: ${redacted(it)}", context = TAG) }
            .getOrDefault(emptySet())
        val sweeps = runSuspendCatching { activities.sweepChannels() }
            .onFailure { Logger.warn("Failed to read the channel sweeps: ${redacted(it)}", context = TAG) }
            .getOrDefault(emptyMap())
        val fundings = if (incoming.any { it.transaction.inputs.isNotEmpty() }) {
            // An open channel too: its close can reach the wallet before the node tells it
            runSuspendCatching { activities.openChannelFundings() + activities.closedChannelFundings() }
                .onFailure { Logger.warn("Failed to read the channels: ${redacted(it)}", context = TAG) }
                .getOrDefault(emptyMap())
        } else {
            emptyMap()
        }
        val marks = mutableMapOf<String, String?>()
        incoming.forEach { found ->
            val txid = found.event.txid
            // A sweep spends the closing transaction, not the funding output
            val channelId = sweeps[txid]
                ?: found.transaction.inputs.firstNotNullOfOrNull { fundings[OnchainOutpoint(it.txid, it.vout)] }
            if (txid in spark || channelId != null) marks[txid] = channelId
        }
        if (marks.isEmpty()) return emptySet()
        runSuspendCatching { activities.markTransfers(marks) }
            .onFailure { Logger.error("Failed to mark '${marks.size}' transfers: ${redacted(it)}", context = TAG) }
        return marks.keys.toSet()
    }

    private fun replacements(read: List<OnchainWalletEvent>): Map<String, List<String>> {
        val replaces = mutableMapOf<String, MutableList<String>>()
        read.forEach { event ->
            (event.kind as? OnchainWalletEventKind.Replaced)?.conflicts?.forEach {
                replaces.getOrPut(it) { mutableListOf() } += event.txid
            }
        }
        return replaces
    }

    /**
     * How much of a payment the receive screen told already, taken off what it told. Every payment to that address
     * takes its part, also a silent one, so that what is left never hides a later payment. One that was announced
     * before the screen told anything takes nothing. Null when that cannot be written: the payment is then neither
     * told nor marked, and its next event decides.
     */
    private suspend fun takeTold(drain: Drain, found: Found, isAnnounced: Boolean): ULong? {
        if (!found.isIncoming) return 0uL
        val paid = drain.told.associateWith { OnchainPaidActivity(found.event.txid, found.paidTo(it), isAnnounced) }
            .filterValues { it.sats > 0uL }
        if (paid.isEmpty()) return 0uL
        return runSuspendCatching { shownAddresses.takeTold(paid) }
            .onFailure { Logger.error("Failed to store what was told: ${redacted(it)}", context = TAG) }
            .getOrNull()
    }

    private suspend fun announce(drain: Drain, found: Found, batch: Batch) {
        val txid = found.event.txid
        val activity = batch.byTxid[txid]
        val isAnnounced = activity != null && (activity.seenAt != null || activity.id in batch.seen)
        val alreadyTold = takeTold(drain, found, isAnnounced) ?: return
        if (activity == null) return
        // A payment whose own inputs were turned off since stays a payment, and the entry React Native made for the
        // CPFP of an incoming payment stays incoming: core decided, so the activity says which it is
        val facts = OnchainEventRules.ActivityFacts(
            isReceived = activity.txType == PaymentType.RECEIVED,
            isTransfer = activity.isTransfer || txid in batch.transfers,
            hasChannel = activity.channelId != null,
            isSeen = isAnnounced,
            doesExist = activity.doesExist,
        )
        val canBeMarked = facts.isReceived && !facts.isSeen
        val replacesAnnounced = canBeMarked && found.isNews(drain) && replacesAnnounced(found, activity, batch)
        val receive = OnchainEventRules.Receive(
            amountSats = found.transaction.amountSats,
            own = found.event.own,
            history = found.isHistory(drain),
            isBeforeRestore = found.isBeforeRestore(drain),
            blockTime = found.blockTime,
            activity = facts,
            replacesAnnounced = replacesAnnounced,
            paysShownAddress = found.pays(drain.shown),
            alreadyTold = alreadyTold,
        )
        val announces = OnchainEventRules.announces(receive, nowSecs = clock.nowMs() / MS_PER_SECOND)
        val isTold = canBeMarked && alreadyTold > 0uL && found.transaction.amountSats <= alreadyTold.toLong()
        if (!announces && !replacesAnnounced && !isTold) {
            // A payment in a block was either announced or is never news: without the record a later block of the
            // same payment would announce it
            if (canBeMarked && found.blockTime != null) batch.neverNews[activity.id] = activity
            // One without a block that is history counts as seen from here on: its block can be in the same read
            if (canBeMarked && found.isUnconfirmedHistory(drain)) {
                batch.neverNews[activity.id] = activity
                batch.seen += activity.id
            }
            return
        }
        // First the record, then the notice, at the end of the read: dying between the two loses the notice and never
        // gives it twice. The user was told about a replacement of the same value under its first txid.
        val marked = runSuspendCatching { activities.markSeen(listOf(activity)) }
            .onFailure { Logger.error("Failed to mark a payment as seen: ${redacted(it)}", context = TAG) }
            .getOrDefault(emptySet())
        if (activity.id !in marked) return
        batch.seen += activity.id
        batch.neverNews -= activity.id
        if (announces) {
            val notice = OnchainEventNotice.Received(txid, found.transaction.amountSats.toULong() - alreadyTold)
            drain.announce(found, notice)
        }
    }

    private suspend fun replacesAnnounced(found: Found, activity: OnchainActivity, batch: Batch): Boolean {
        val replacedTxids = activity.boostTxIds + batch.replaces[activity.txId].orEmpty()
        if (replacedTxids.isEmpty()) return false
        return activities.byTxid(replacedTxids).values.any {
            (it.seenAt != null || it.id in batch.seen) && it.value == activity.value &&
                (it.address in UNKNOWN_ADDRESSES || found.pays(setOf(it.address)))
        }
    }

    // The notices that have no record of their own. They are given after the acknowledgement, so a repeated event
    // cannot give one twice, and they tell the state the activity is in now, not one a later event already undid.
    private suspend fun giveNotices(events: List<OnchainWalletEvent>) {
        val told = events.filter { !it.own && !it.history && it.found() == null }
        if (told.isEmpty()) return
        val byTxid = runSuspendCatching { activities.byTxid(told.map { it.txid }) }
            .onFailure { Logger.warn("Failed to read the activities of events: ${redacted(it)}", context = TAG) }
            .getOrDefault(emptyMap())
        told.forEach { event ->
            val activity = byTxid[event.txid] ?: return@forEach
            val kind = event.kind
            val txid = event.txid
            val isReceived = activity.txType == PaymentType.RECEIVED
            val notice = when {
                kind is OnchainWalletEventKind.Replaced && activity.doesExist -> null
                kind is OnchainWalletEventKind.Replaced && isReceived -> OnchainEventNotice.ReceivedReplaced(txid)
                kind is OnchainWalletEventKind.Replaced -> OnchainEventNotice.SentReplaced(txid)
                kind is OnchainWalletEventKind.Reorged && !activity.confirmed -> OnchainEventNotice.Unconfirmed(txid)
                kind is OnchainWalletEventKind.Evicted && !activity.doesExist -> OnchainEventNotice.Removed(txid)
                else -> null
            }
            if (notice != null) tell { it.notice(notice) }
        }
    }

    private fun tell(effect: (OnchainEventEffects) -> Unit) {
        runCatching { effect(effects) }
            .onFailure { Logger.error("Failed to run an event effect: ${redacted(it)}", context = TAG) }
    }
}

internal const val MS_PER_SECOND = 1_000L

/** What an activity has for an address when none was found, the second one in a released version. */
private val UNKNOWN_ADDRESSES = setOf("", "Loading...")

/**
 * Time since the phone started, sleep included. `TimeSource.Monotonic` stops while the phone sleeps, so a day on an
 * idle phone could take several.
 */
private object ElapsedRealtime : AbstractLongTimeSource(DurationUnit.MILLISECONDS) {
    override fun read(): Long = SystemClock.elapsedRealtime()
}

private data class Counted(val walletIndex: Int, val id: ULong, val txid: String)

private class Drain(val wallet: OnchainWalletInterface, val walletIndex: Int) {
    var applied = 0
    var hasIncoming = false
    val skippedTxids = mutableListOf<String>()

    /** As it is at the present read. */
    var restore = OnchainRestoreFacts()

    /** The addresses the user was shown, at any read of this drain. */
    val shown = mutableSetOf<String>()

    /** Whether [shown] could be read at the present read. */
    var isShownKnown = false

    /** The addresses the receive screen told about. */
    var told: Set<String> = emptySet()

    /** What is announced, with the payments, until the read ends. */
    private val received = mutableListOf<Pair<Found, OnchainEventNotice.Received>>()

    fun announce(found: Found, notice: OnchainEventNotice.Received) {
        received += found to notice
    }

    fun takeReceived(): List<OnchainEventNotice.Received> = received
        .sortedWith(compareBy({ (found, _) -> found.pays(shown) }, { (found, _) -> found.time }))
        .map { (_, notice) -> notice }
        .also { received.clear() }

    fun result() = OnchainEventDrainResult(applied, skippedTxids.toList())
}

/** A `Received` or `Confirmed` event with its transaction. */
private class Found(
    val event: OnchainWalletEvent,
    val transaction: OnchainEventTransaction,
    val blockTime: ULong? = null,
    val blockHeight: UInt? = null,
) {
    val isIncoming get() = transaction.amountSats > 0 && !event.own

    /** Its block's time, else when the wallet first saw it. */
    val time: ULong get() = blockTime ?: transaction.firstSeen

    /** Passes the lines of the rule that need no activity. */
    fun isNews(drain: Drain) = isIncoming && !isBeforeRestore(drain) && (!isHistory(drain) || pays(drain.shown))

    /**
     * A full scan found it, or it has no block and the scan of a restore is still owed: a sync that runs before that
     * scan tells old payments without `history`.
     */
    fun isHistory(drain: Drain) = event.history || (blockTime == null && drain.restore.isScanOwed)

    /**
     * In a restored wallet: has no block and is no news because of its history. Its block is none either. In a wallet
     * that was only updated the block is news, because the released app may not have told the payment. Without the
     * shown addresses it is not known whether it pays one, so its block decides.
     */
    fun isUnconfirmedHistory(drain: Drain) = drain.restore.historyUpTo != null && drain.isShownKnown &&
        isIncoming && blockTime == null && isHistory(drain) && !pays(drain.shown)

    fun isBeforeRestore(drain: Drain): Boolean {
        val upTo = drain.restore.historyUpTo ?: return false
        return blockHeight != null && blockHeight <= upTo
    }

    fun pays(addresses: Set<String>) = transaction.outputs.any { it.scriptpubkeyAddress in addresses }

    fun paidTo(address: String): ULong =
        transaction.outputs.filter { it.scriptpubkeyAddress == address }.sumOf { it.value }.toULong()

    fun listed() = OnchainListedTransaction(
        txid = event.txid,
        isConfirmed = blockTime != null,
        isHistory = event.history,
        outputAddresses = transaction.outputs.mapNotNull { it.scriptpubkeyAddress },
    )
}

/**
 * What one read of events shares between its events.
 *
 * @property transfers The transactions of the read that were matched as transfers.
 * @property replaces The transactions each transaction replaced, by the `Replaced` events of the read.
 * @property byTxid The activities of the incoming payments, as they are after the read was applied.
 */
private class Batch(
    val transfers: Set<String>,
    val replaces: Map<String, List<String>>,
    val byTxid: Map<String, OnchainActivity>,
) {
    /** The ids of the activities marked as seen in this read, or to be marked at its end for good. */
    val seen = mutableSetOf<String>()

    /** Incoming payments that were not announced, by activity id. They are marked as seen when the read ends. */
    val neverNews = mutableMapOf<String, OnchainActivity>()
}

private fun OnchainWalletEvent.found(): Found? = when (val kind = kind) {
    is OnchainWalletEventKind.Received -> Found(this, kind.transaction)
    is OnchainWalletEventKind.Confirmed -> Found(this, kind.transaction, kind.blockTime, kind.blockHeight)
    is OnchainWalletEventKind.Replaced, OnchainWalletEventKind.Reorged, OnchainWalletEventKind.Evicted -> null
}

private fun OnchainWalletEventKind.name(): String = when (this) {
    is OnchainWalletEventKind.Received -> "received"
    is OnchainWalletEventKind.Confirmed -> "confirmed"
    is OnchainWalletEventKind.Replaced -> "replaced"
    OnchainWalletEventKind.Reorged -> "reorged"
    OnchainWalletEventKind.Evicted -> "evicted"
}
