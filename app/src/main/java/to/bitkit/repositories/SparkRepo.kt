package to.bitkit.repositories

import breez_sdk_spark.AutoOptimizationEvent
import breez_sdk_spark.Bolt11InvoiceDetails
import breez_sdk_spark.ClaimDeferredReason
import breez_sdk_spark.ClaimDepositOutcome
import breez_sdk_spark.ConversionInfo
import breez_sdk_spark.ConversionStatus
import breez_sdk_spark.CrossChainRoutePair
import breez_sdk_spark.FeePolicy
import breez_sdk_spark.FetchClaimDepositQuoteResponse
import breez_sdk_spark.ImportUnilateralExitStateResponse
import breez_sdk_spark.InputType
import breez_sdk_spark.Payment
import breez_sdk_spark.PaymentDetails
import breez_sdk_spark.PaymentMethod
import breez_sdk_spark.PaymentStatus
import breez_sdk_spark.PrepareSendPaymentResponse
import breez_sdk_spark.SdkEvent
import breez_sdk_spark.SdkException
import breez_sdk_spark.SendOnchainFeeQuote
import breez_sdk_spark.SendPaymentMethod
import breez_sdk_spark.SyncError
import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.LightningActivity
import com.synonym.bitkitcore.OnchainActivity
import com.synonym.bitkitcore.PaykitEndpoint
import com.synonym.bitkitcore.PaymentState
import com.synonym.bitkitcore.PaymentType
import com.synonym.bitkitcore.ServiceRouteLeg
import com.synonym.bitkitcore.UsdtDestination
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import org.lightningdevkit.ldknode.Event
import org.lightningdevkit.ldknode.PaymentFailureReason
import org.lightningdevkit.ldknode.PaymentId
import to.bitkit.async.appScope
import to.bitkit.data.AppCacheData
import to.bitkit.data.CacheStore
import to.bitkit.data.SettingsStore
import to.bitkit.data.SparkPayoutChain
import to.bitkit.data.SparkSendAttempt
import to.bitkit.data.WalletConnectionRecovery
import to.bitkit.data.WatchGuardState
import to.bitkit.di.BgDispatcher
import to.bitkit.env.Defaults
import to.bitkit.env.Env
import to.bitkit.ext.create
import to.bitkit.ext.isSameAddress
import to.bitkit.ext.nowMillis
import to.bitkit.ext.paykitSats
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.SparkExitBackupV1
import to.bitkit.models.WalletScope
import to.bitkit.models.safe
import to.bitkit.services.CoreService
import to.bitkit.services.NodeServiceFgState
import to.bitkit.services.SparkError
import to.bitkit.services.SparkService
import to.bitkit.services.withPendingMessage
import to.bitkit.services.withRequestNote
import to.bitkit.services.withSwapHold
import to.bitkit.utils.Logger
import to.bitkit.utils.ServiceError
import to.bitkit.wearlink.LinkGuards
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import breez_sdk_spark.PaymentType as SparkPaymentType

/**
 * Lightning without channels, through the Breez SDK on Spark. Savings to Spending funds this wallet,
 * receives fall back to it when no channel has the inbound capacity, and sends fall back to it when no
 * channel has the outbound capacity. Its payments surface as ldk-node [Event]s through [nodeEvents], so the
 * receive and send flows built on node events work for both rails.
 */
@Singleton
class SparkRepo @Inject constructor(
    @BgDispatcher private val bgDispatcher: CoroutineDispatcher,
    private val sparkService: SparkService,
    private val activityRepo: Provider<ActivityRepo>,
    private val cacheStore: CacheStore,
    private val pendingPaymentRepo: PendingPaymentRepo,
    private val clock: Clock,
    private val coreService: Provider<CoreService>,
    private val settingsStore: SettingsStore,
    private val contactResolver: Provider<PrivatePaykitContactResolver>,
    private val payoutChain: SparkPayoutChain,
    private val watchGuards: WatchGuardState,
    private val nodeServiceFgState: NodeServiceFgState,
    private val connectionRecovery: WalletConnectionRecovery,
) {
    companion object {
        private const val TAG = "SparkRepo"
        private const val MSATS_PER_SAT = 1_000uL
        const val ROUTE_SERVICE = "spark"
        private const val ROUTE_ATOMICITY = "trusted"

        /** How often to look at a deposit until its Instant claim is decided. */
        private val CLAIM_POLL_INTERVAL = 5.seconds

        /** Looks for 5 minutes before telling the user Spark hasn't seen the deposit yet. */
        private const val CLAIM_POLL_ATTEMPTS = 60

        /** How long a sent deposit Spark never claimed is kept across relaunches: a mempool drops it after 2 weeks. */
        private val SENT_DEPOSIT_LIFETIME = 14.days

        private val SEND_STATUS_PRIORITY = listOf(PaymentStatus.COMPLETED, PaymentStatus.PENDING, PaymentStatus.FAILED)

        /** How long the SDK leaves the counter-swap of a leaf swap cut short unclaimed (its 300 s), plus a margin. */
        private val COUNTER_SWAP_GRACE = 330.seconds

        /** The longest an exit quote waits for a running leaf optimization to end. */
        private val OPTIMIZATION_WAIT = 2.minutes

        /** The longest a Lightning send waits for the one before it, or for the sync after that, as both can hang. */
        private val SEND_TURN_WAIT = 30.seconds

        /** How long a send's settlement waits for the send screen to track it as pending before it reports. */
        private val PENDING_TRACK_WAIT = 10.seconds

        /** Tries to learn the outcome of a send whose result was lost while Spark cannot list its payments. */
        private const val SETTLE_ATTEMPTS = 10

        /** How long a journaled withdrawal Spark doesn't list stays open before a sync closes it as never sent. */
        private val UNLISTED_WITHDRAWAL_GRACE = 10.minutes

        private val SETTLE_RETRY_INTERVAL = 30.seconds

        /** Sends again under the same key while Spark can't select the leaves, as after a payment to Spark lands. */
        private const val LEAF_SELECTION_RETRIES = 3

        private val LEAF_SELECTION_RETRY_DELAY = 2.seconds

        /** Seconds a withdrawal quote must still hold to be reused, so it can't expire mid-send. */
        private const val QUOTE_EXPIRY_MARGIN_SECS = 30uL

        /** Wait past the import millisecond so SQLite's strict timestamp pruning includes imported leaves. */
        private val EXIT_IMPORT_SYNC_GAP = 5.milliseconds

        /** Window after a reconciliation sync in which a queued SDK optimization event re-arms reconciliation. */
        private val QUEUED_OPTIMIZATION_WINDOW = 5.seconds

        /** Bounds reconciling imported exit state so slow operators never wedge the exit backup slot. */
        private val EXIT_IMPORT_SYNC_TIMEOUT = 30.seconds
    }

    private val scope = appScope(bgDispatcher, TAG)

    @Volatile
    private var preparedWithdrawal: PreparedWithdrawal? = null

    /** Withdrawals this app sent, by txid, known before Spark lists them so their arrival reads as a transfer. */
    private val withdrawalTxids = ConcurrentHashMap.newKeySet<String>()

    /**
     * When a withdrawal last failed, in seconds since 1970, until Spark reads a balance again or syncs after it: while
     * its operators stay down, Spark can read 0 with the funds still there, so the last balance stays shown.
     */
    @Volatile
    private var withdrawalFailedAtSecs: ULong? = null

    /** The kept balance when an exit's hold started, shown again should the exit pay nothing. */
    @Volatile
    private var keptBeforeExit: ULong? = null

    /**
     * When a withdrawal moved the whole balance, in epoch seconds, so a read of 0 is real until a sync after it reads
     * a balance again. A refresh that read its balance before the withdrawal can't clear it.
     */
    @Volatile
    private var withdrewAllAtSecs: ULong? = null

    /** Deposits this app broadcast that Spark hasn't listed yet, by txid, so they show as pending at once. */
    private val broadcastDeposits = ConcurrentHashMap<String, ULong>()

    /** Sends recorded before Spark knew their fee; its completion event reports 0 until a later sync. */
    private val sendsRecordedWithoutFee = ConcurrentHashMap.newKeySet<String>()

    /** Payments whose activity isn't saved yet or failed to save, written at the next refresh. */
    private val unsavedPayments = ConcurrentHashMap.newKeySet<String>()

    /** By payment hash, the Lightning sends Spark told as paid in this launch, see [toldSuccess]. */
    private val toldPaid = ConcurrentHashMap<String, ToldPaid>()

    /**
     * The sends that came back, by payment hash, until the next one of their invoice goes out. Spark lists them without
     * the invoice, so a caller that starts to wait after their end was told learns of it only here.
     */
    private val returnedSends = ConcurrentHashMap<String, ReturnedSend>()

    private val isCollectingEvents = AtomicBoolean(false)
    private val eventsSubscribed = CompletableDeferred<Unit>()

    private val refreshMutex = Mutex()

    /** Held while a USDT send's row is read and written, so a pending view never lands over a settled one. */
    private val usdtRowMutex = Mutex()

    /** The invoice of each send still inside Spark's send call, by lowercase payment hash. */
    private val sendsInFlight = ConcurrentHashMap<String, String>()

    /** Those of [sendsInFlight] that are about to go out or went out, and whose outcome isn't told yet. */
    private val sendsInCall = ConcurrentHashMap.newKeySet<String>()

    /** Sends taken back at start, whose outcome Spark settled while the app was closed, so none is reported again. */
    private val restoredAtStart = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var hasRestoredAtStart = false

    /** Spark payment ids of the sends whose outcome was reported, so the poll and Spark's event report it once. */
    private val reportedSendIds = ConcurrentHashMap.newKeySet<String>()

    /** Counts sends recorded, so a listing drops a failed hash only when it was recorded before the listing. */
    private val sendRecords = AtomicLong()
    private val sendRecordedAt = ConcurrentHashMap<String, Long>()

    /** The [sendRecordedAt] of the latest send of a payment hash that was handed to Spark, not stopped before. */
    private val sendSubmittedAt = ConcurrentHashMap<String, Long>()

    /** The [sendRecords] as Spark answered that no send of a payment hash is open, until it is asked for it again. */
    private val toldUnsentAt = ConcurrentHashMap<String, Long>()

    /** Sends whose outcome Spark didn't report, by payment hash. */
    private val uncertainSends = ConcurrentHashMap<String, UncertainSend>()

    /** Serialises the imports of staged exit data, so a restore and Spark's start never import it at once. */
    private val exitImportMutex = Mutex()

    /** Serialises reconciling imported exit data so concurrent callers share one operator sync. */
    private val exitReconcileMutex = Mutex()

    /** An exit-state import whose leaves have not yet been reconciled against the Spark operators. */
    private class UnreconciledExitImport(
        val atSecs: ULong,
        val walletGeneration: Long?,
        val retriedAfterOptimization: AtomicBoolean = AtomicBoolean(false),
    )

    /** Most recently cleared exit import, to re-arm if a queued optimization event drains right after sync. */
    private class ReconciledExitImport(val import: UnreconciledExitImport, val clearedAtSecs: ULong)

    /** Marks a balance read suppressed solely due to an overlapping import, so a 0-leaf completion refreshes once. */
    private class SuppressedImportRead(
        val walletGeneration: Long?,
        val uncleanGenerationBefore: Long,
        val fromCompletedPayment: Boolean = false,
    )

    private class OverlappedImportCredit(val walletGeneration: Long?)

    /** Atomic exit-state import batch and generation counters so reads and exports observe a single snapshot. */
    private data class ImportBatchState(
        val inFlight: Int = 0,
        val batchUnclean: Boolean = false,
        val generation: Long = 0,
        val uncleanGeneration: Long = 0,
        val cleanZeroLeafGeneration: Long = 0,
        val overlappedCredit: OverlappedImportCredit? = null,
    )

    private data class ConnectSyncResult(val hasSynced: Boolean, val reconciledExitImport: Boolean)

    private enum class ReconcileOutcome { AlreadyClean, Reconciled, Deferred }

    private val unreconciledExitImport = AtomicReference<UnreconciledExitImport?>(null)
    private val lastReconciledExitImport = AtomicReference<ReconciledExitImport?>(null)

    /** Active exit-state imports and monotonic counters so concurrent reads never publish pre-marker stale leaves. */
    private val exitImportBatch = AtomicReference(ImportBatchState())
    private val suppressedImportRead = AtomicReference<SuppressedImportRead?>(null)

    /** Coalesces background reconciliation requests while another reconciliation holds [exitReconcileMutex]. */
    private val hasQueuedExitReconcile = AtomicBoolean(false)

    /** Counts non-skipped optimization events and spend starts so overlapping leaf swaps reject a sync. */
    private val optimizationEvents = AtomicLong(0)
    private val spendStarts = AtomicLong(0)

    /** This wallet's sends under way. A wipe begins them anew, so nothing waits for the wiped wallet's. */
    private val walletSends = MutableStateFlow(WalletSends())
    private val spendsInFlight get() = walletSends.value.spendsInFlight

    /** What the sends on Spark's connection share. Another one for each connection, as no other answers them. */
    private val sendConnection = AtomicReference(SendConnection())

    /** Latest epoch second of leaf-swap activity (optimization or spend), to guard background syncs. */
    private val lastLeafSwapActivityAtSecs = AtomicLong(0)

    /** Held while saved holds are taken back and while a send leaves flight, so neither reads the other halfway. */
    private val holdRestoreMutex = Mutex()

    @Volatile
    private var hasSyncedActivities = false

    /** Whether [syncActivities] read Spark's list, so that what only a later read shows is left to the next refresh. */
    @Volatile
    private var hasListedActivities = false

    /** Counts withdrawal sends that ended, so a list read before one ended never settles its journal. */
    private val withdrawalSendsEnded = AtomicLong(0)

    private val _usdtSpendingPayments = MutableSharedFlow<UsdtSpendingPayment>(extraBufferCapacity = 16)

    /** Updates of payments from Spending to USDT addresses, as Spark reports them. */
    val usdtSpendingPayments: SharedFlow<UsdtSpendingPayment> = _usdtSpendingPayments.asSharedFlow()

    /** The remote exit data backup was merged in, or there was none, so an upload cannot drop what it held. */
    @Volatile
    var hasMergedRemoteExitState = false
        private set

    /** The SDK is swapping leaves with the operators; their value is in flight until it ends. */
    private val isOptimizing = MutableStateFlow(false)

    /** Only a terminal event of this run can put back its earlier notice cutoff. A restart loses that permission. */
    private class NoticeRun(val wallet: String, val generation: Long?, val previous: Long?) {
        var madeProgress = false
    }

    @Volatile
    private var noticeRun: NoticeRun? = null

    @Volatile
    private var noticeWallet: String? = null

    // Retain the last successful refresh. It can finish before a waiting notice starts collecting.
    private data class NoticeSync(val wallet: String, val generation: Long, val startedAt: ULong)
    private val noticeSync = MutableStateFlow<NoticeSync?>(null)

    /** Watchers of the claims of deposits this app sent, by txid; they outlive the screens that start them. */
    private val claimJobs = ConcurrentHashMap<String, Job>()

    /** Vouts of the deposits an early claim was attempted for, so Wait can clear the fee cap it left on them. */
    private val earlyClaimVouts = ConcurrentHashMap<String, UInt>()

    /**
     * The deposits the transfer flow sent that Spark has not claimed yet, by txid, saved with their claim so a relaunch
     * shows and follows each claim as before.
     */
    private val sentDeposits = ConcurrentHashMap<String, SparkSentDeposit>()

    private val sentDepositsMutex = Mutex()

    @Volatile
    private var hasRestoredSentDeposits = false

    @Volatile
    private var hasResumedSentDeposits = false

    private val _depositClaims = MutableStateFlow<Map<String, SparkDepositClaim>>(emptyMap())

    /** Where the claim of each deposit sent from the transfer flow stands, by txid. */
    val depositClaims: StateFlow<Map<String, SparkDepositClaim>> = _depositClaims.asStateFlow()

    private val _claimChoices = MutableStateFlow<Map<String, SparkClaimChoice>>(emptyMap())

    /** What the user chose over a changed fast transfer fee, by txid, so a reopened status screen keeps its step. */
    val claimChoices: StateFlow<Map<String, SparkClaimChoice>> = _claimChoices.asStateFlow()

    private val _state = MutableStateFlow(SparkState(isSupported = sparkService.isSupported))
    val state: StateFlow<SparkState> = _state.asStateFlow()

    /**
     * What [expectSync] waits for: over once Spark finished a sync that surely began later. Spark tells only the second
     * a sync began in, so one of the second [atSecs] can be older. Spark claimed the deposits [claimed] before it was
     * asked for, so it has their balance.
     */
    private class ExpectedSync(val atSecs: ULong, val claimed: Set<Pair<String, UInt>> = emptySet()) {
        @Volatile
        var isOver = false

        /** When the last sync before Spark connected for this began, 0 for none. Null unless it connected since. */
        @Volatile
        var syncedBeforeConnect: ULong? = null

        fun isMetBy(syncedAt: ULong): Boolean =
            syncedAt > atSecs || syncedBeforeConnect.let { it != null && it != syncedAt }
    }

    @Volatile
    private var expectedSync = ExpectedSync(atSecs = 0uL)

    /** The transaction and output of each deposit that still waited for its claim in the last read shown. */
    @Volatile
    private var unclaimedOutputs = emptySet<Pair<String, UInt>>()

    private val _nodeEvents = MutableSharedFlow<Event>(extraBufferCapacity = 64)
    val nodeEvents: SharedFlow<Event> = _nodeEvents.asSharedFlow()

    private val _syncs = MutableStateFlow(0L)

    /** Counts Spark's finished syncs, as each can change what its payment list shows. */
    val syncs: StateFlow<Long> = _syncs.asStateFlow()

    private val _exitStateGeneration = MutableStateFlow(0L)
    private val _withdrawalSettlements = MutableSharedFlow<SparkWithdrawalSettlement>(extraBufferCapacity = 8)

    /** How each journaled contact withdrawal closed, which a pending send screen waits on. */
    val withdrawalSettlements: SharedFlow<SparkWithdrawalSettlement> = _withdrawalSettlements.asSharedFlow()

    /**
     * Counts Spark's connections and changes to its unilateral exit data, so the exit data backup is redone whenever it
     * moved past the one last backed up, also when it moved while nothing observed it.
     */
    val exitStateGeneration: StateFlow<Long> = _exitStateGeneration.asStateFlow()

    /** The wallet Spark last started for. */
    @Volatile
    var walletIndex: Int = 0
        private set

    private val _walletWiped = MutableSharedFlow<Int>(extraBufferCapacity = 1)

    /** Fires with the wallet index once its Spark wallet, and any emergency exit of it, was wiped. */
    val walletWiped: SharedFlow<Int> = _walletWiped.asSharedFlow()

    /**
     * The app starts, comes back or connects Spark again, or Spark claimed a deposit. What Spark read before can have
     * changed, so it no longer counts as current until a sync that began after this, see
     * [SparkState.isBalanceCurrent].
     */
    fun expectSync() = expectSync(claimed = emptySet())

    private fun expectSync(claimed: Set<Pair<String, UInt>>) {
        expectedSync = ExpectedSync(clock.now().epochSeconds.toULong(), claimed)
        _state.update { it.copy(isBalanceCurrent = false) }
    }

    suspend fun start(walletIndex: Int): Result<Unit> = withContext(bgDispatcher) {
        // Until it connects, Spark records no payment.
        sparkService.runWhileDisconnected { activityRepo.get().dropSettledPaymentContacts() }
        if (!sparkService.isSupported) return@withContext Result.success(Unit)
        this@SparkRepo.walletIndex = walletIndex
        noticeWallet = SparkExitMath.walletKey(Env.network, walletIndex)
        // A retry reads as connecting until it fails again.
        _state.update { it.copy(hasStartFailed = false) }
        runSuspendCatching {
            collectEvents()
            // Only the first start of the process takes back holds that settled while the app was closed.
            restoreUncertainSends(atStart = !hasRestoredAtStart)
            hasRestoredAtStart = true
            // Before connecting, so the transfer banner opens a sent deposit's claim while Spark can't list it yet.
            restoreSentDeposits()
            val isExiting = exitStore(walletIndex).isActive()
            // Read again with each try, so a hold or a release meanwhile counts. A starting exit has no record yet.
            _state.update { it.copy(isExiting = it.isHeldForExit || exitStore(walletIndex).isActive()) }
            val connected = connect(walletIndex, isExiting)
            importRestoredExitState(walletIndex)
            val sync = syncAfterConnecting()
            val shouldSignalExitBackup = connected || sync.reconciledExitImport
            runSuspendCatching { refresh() }
                .also { if (shouldSignalExitBackup) _exitStateGeneration.update { it + 1 } }
                .getOrThrow()
            // Only a full sync settles a pending withdrawal journal, so the sync runs until the journal clears. Only a
            // sync that saved every write marks the activities synced, so a failed write is redone on the next start.
            if (!hasSyncedActivities || cacheStore.data.first().pendingSparkWithdrawal != null) {
                val walletGeneration = connectionRecovery.currentGeneration()
                val isSaved = syncActivities(settleJournal = sync.hasSynced)
                if (isSaved && connectionRecovery.isCurrentGeneration(walletGeneration)) hasSyncedActivities = true
            }
        }.onFailure {
            Logger.error("Failed to start Spark wallet", it, context = TAG)
            _state.update { it.copy(hasStartFailed = true) }
        }
    }

    private suspend fun connect(walletIndex: Int, isExiting: Boolean): Boolean {
        val expected = expectedSync
        if (!sparkService.connect(walletIndex, isExiting)) return false
        runSuspendCatching { expected.syncedBeforeConnect = sparkService.getInfo().lastSyncedAt ?: 0uL }
            .onFailure { Logger.warn("Failed to read Spark's last sync", it, context = TAG) }
        return true
    }

    /**
     * The SDK starts syncing inside build(), before the listener exists, so its first Synced can be missed. A sync that
     * never reached Spark still returns, so only one that did, for which this is true, may drop an unlisted withdrawal.
     */
    private suspend fun syncAfterConnecting(): ConnectSyncResult {
        // Spark begins the sync only once asked, also while another one runs.
        val expected = expectedSync
        val walletGeneration = connectionRecovery.currentGeneration()
        val pending = unreconciledExitImport.get()
        if (pending != null) delay(EXIT_IMPORT_SYNC_GAP)
        val optimizationBefore = optimizationEvents.get()
        val spendsBefore = spendStarts.get()
        val idleBefore = !isOptimizing.value && spendsInFlight.value == 0
        val hasSynced = runSuspendCatching { sparkService.syncWallet() }
            .onFailure { Logger.warn("Failed to sync Spark after connecting", it, context = TAG) }
            .isSuccess && keepSync(reconcileUnreconciled = false)
        var reconciled = false
        if (hasSynced) {
            expected.isOver = true
            if (pending != null &&
                idleBefore &&
                canClearReconciledExitImport(walletGeneration, optimizationBefore, spendsBefore) &&
                unreconciledExitImport.compareAndSet(pending, null)
            ) {
                recordReconciledExitImport(pending)
                reconciled = true
            }
        }
        return ConnectSyncResult(hasSynced = hasSynced, reconciledExitImport = reconciled)
    }

    /**
     * Asks for the sync that [expectSync] waits for once the deposits [claimed] were, so the balance is soon current
     * again. Nothing waits for it.
     */
    private fun syncAfterClaim(claimed: Set<Pair<String, UInt>>) {
        expectSync(claimed)
        val walletGeneration = connectionRecovery.currentGeneration()
        noteOverlappedExitImportCredit(walletGeneration)
        scope.launch {
            val sync = syncAfterConnecting()
            finishBackgroundConnectSync(sync)
            if (sync.hasSynced) reconcileImportedExitStateAfterCredit(walletGeneration)
        }
    }

    private suspend fun finishBackgroundConnectSync(sync: ConnectSyncResult) {
        if (!sync.hasSynced) return
        refreshState()
        if (sync.reconciledExitImport) _exitStateGeneration.update { it + 1 }
    }

    /**
     * Holds Spark's start off for the whole wallet wipe. One that failed before it disconnected Spark leaves the
     * wallet there, so what Spark told of it meanwhile, which isn't taken then, is read again.
     */
    fun setWiping(isWiping: Boolean) {
        sparkService.isWiping = isWiping
        if (isWiping || !sparkService.isConnected) return
        scope.launch {
            refreshState()
            bestEffort("record Spark's payments after a failed wipe") { syncActivities(settleJournal = false) }
        }
    }

    /**
     * Disconnects Spark and deletes its storage, its emergency exit records and its in-memory state. Spark stays
     * connected for the life of the process otherwise, so a node stopped in background keeps Lightning available.
     */
    suspend fun wipe(walletIndex: Int): Result<Unit> = withContext(bgDispatcher) {
        claimJobs.values.forEach { it.cancel() }
        claimJobs.clear()
        earlyClaimVouts.clear()
        // Under the lock, so a save already under way can't write the wiped wallet's deposits back after the wipe.
        sentDepositsMutex.withLock {
            sentDeposits.clear()
            hasRestoredSentDeposits = false
            hasResumedSentDeposits = false
        }
        preparedWithdrawal = null
        withdrawalTxids.clear()
        withdrawalFailedAtSecs = null
        keptBeforeExit = null
        withdrewAllAtSecs = null
        broadcastDeposits.clear()
        unclaimedOutputs = emptySet()
        sendsRecordedWithoutFee.clear()
        unsavedPayments.clear()
        toldPaid.clear()
        returnedSends.clear()
        toldUnsentAt.clear()
        walletSends.value = WalletSends()
        sendsInFlight.clear()
        sendsInCall.clear()
        uncertainSends.clear()
        restoredAtStart.clear()
        reportedSendIds.clear()
        hasRestoredAtStart = false
        hasSyncedActivities = false
        hasListedActivities = false
        hasMergedRemoteExitState = false
        unreconciledExitImport.set(null)
        lastReconciledExitImport.set(null)
        suppressedImportRead.set(null)
        exitImportBatch.updateAndGet { it.copy(batchUnclean = false, overlappedCredit = null) }
        lastLeafSwapActivityAtSecs.set(0L)
        endSendConnection()
        noticeRun = null
        noticeWallet = null
        noticeSync.value = null
        hasQueuedExitReconcile.set(false)
        isOptimizing.update { false }
        isLostForExit = false
        _depositClaims.update { emptyMap() }
        _claimChoices.update { emptyMap() }
        _state.update { SparkState(isSupported = sparkService.isSupported) }
        val storage = runSuspendCatching { sparkService.wipeStorage(walletIndex) }
        // Again, as in [setExiting]: Spark was connected until here.
        endSendConnection()
        val exitRecords = runSuspendCatching {
            exitStore(walletIndex).deleteWithCopies()
            SparkExitLostLeafStore(File(Env.sparkExitLostLeavesPath(walletIndex))).delete()
        }
        _walletWiped.emit(walletIndex)
        storage.mapCatching { exitRecords.getOrThrow() }
    }

    /** Set when a reconnect for an exit disconnected Spark and then failed, so [reconnectForExit] connects it again. */
    @Volatile
    private var isLostForExit = false

    /**
     * Takes Spark off the Lightning rail while an emergency exit runs, so no payment moves leaves the exit is
     * spending, and connects Spark again so its leaf optimization follows: off while exiting, on once it ends.
     */
    suspend fun setExiting(isExiting: Boolean, reconnect: Boolean = false): Result<Unit> = withContext(bgDispatcher) {
        val isCurrent = _state.value.isExiting == isExiting && sparkService.isConnected
        // An ended exit forgets the balance kept before it: a cancel already showed it again.
        if (!isExiting) keptBeforeExit = null
        if (isCurrent && !reconnect) return@withContext Result.success(Unit)
        _state.update {
            it.copy(
                isExiting = isExiting,
                isHeldForExit = false,
                keptBalanceSats = it.keptBalanceSats.takeUnless { isExiting },
            )
        }
        runSuspendCatching {
            onOptimizationCutShort()
            endSendConnection()
            try {
                sparkService.disconnect()
            } finally {
                // Again, as a payment made while it disconnected can hold the turn with a quote of the old SDK.
                endSendConnection()
            }
            expectSync()
            connect(walletIndex, isExiting)
            isLostForExit = false
            // The new connection's first Synced can be missed. Nothing has to wait for this one.
            if (!isExiting) scope.launch { finishBackgroundConnectSync(syncAfterConnecting()) }
            refresh()
        }.onFailure {
            Logger.error("Failed to reconnect Spark with exit '$isExiting'", it, context = TAG)
            // Without an SDK Spark neither sends nor receives, so it reads as failed until it connects again.
            if (!sparkService.isConnected) {
                isLostForExit = true
                _state.update { it.copy(isReady = false, hasStartFailed = true) }
            }
        }
    }

    /**
     * Connects Spark again when a reconnect for an exit disconnected it and then failed: Spark has no SDK, so neither
     * the exit's builds nor its leaf optimization would run, and it reads as not ready, until a background run or a
     * restart.
     */
    suspend fun reconnectForExit() = withContext(bgDispatcher) {
        if (!isLostForExit || sparkService.isConnected) return@withContext
        runSuspendCatching {
            expectSync()
            connect(walletIndex, _state.value.isExiting)
            isLostForExit = false
            refresh()
        }.onFailure { Logger.warn("Failed to connect Spark again for the exit", it, context = TAG) }
    }

    /**
     * Holds Spark for an exit about to start: no sends, receives, spending or kept balance, in the same step the exit's
     * transfer starts counting it. [setExiting] reconnects it for the exit afterwards. Until then, or until
     * [releaseExitHold], a start of Spark keeps the hold.
     */
    fun holdForExit() {
        keptBeforeExit = _state.value.keptBalanceSats
        _state.update { it.copy(isExiting = true, isHeldForExit = true, keptBalanceSats = null) }
    }

    /**
     * Releases the hold of an exit that paid nothing: its start failed before anything was saved, or it was cancelled.
     * The balance kept before it shows again while Spark still reads 0.
     */
    fun releaseExitHold() {
        val kept = keptBeforeExit
        keptBeforeExit = null
        _state.update {
            it.copy(
                isExiting = false,
                isHeldForExit = false,
                keptBalanceSats = if (it.balanceSats == 0uL) kept else null,
            )
        }
    }

    /** Whether an exit quote has to wait first: a leaf optimization runs, or one ran or was cut short recently. */
    suspend fun needsSettling(): Boolean =
        isOptimizing.value || cacheStore.data.first().sparkOptimizationActivityAt != null

    /**
     * Settles the leaves for an emergency exit quote, which exits the leaves listed then. The balance leaves out an
     * unclaimed counter-swap, and a leaf optimization cut short leaves its counter-swap unclaimed for the SDK's 300 s
     * grace. So: wait for a running optimization, then until the last one is [COUNTER_SWAP_GRACE] old, then sync,
     * which claims counter-swaps past the grace.
     */
    suspend fun settleForExit(): Result<Unit> = withContext(bgDispatcher) {
        runSuspendCatching {
            awaitOptimizationIdle()
            cacheStore.data.first().sparkOptimizationActivityAt?.let {
                delay(Instant.fromEpochMilliseconds(it) + COUNTER_SWAP_GRACE - clock.now())
            }
            sparkService.syncWallet()
            cacheStore.update { it.copy(sparkOptimizationActivityAt = null) }
            refresh()
        }
    }

    /** Waits, up to [OPTIMIZATION_WAIT], for a running leaf optimization to end. */
    suspend fun awaitOptimizationIdle() {
        if (withTimeoutOrNull(OPTIMIZATION_WAIT) { isOptimizing.first { !it } } == null) {
            Logger.warn("Gave up waiting for a Spark leaf optimization to end", context = TAG)
        }
    }

    /**
     * Waits for the sends that passed their exit check before [holdForExit] to finish, so an exit starting quotes the
     * leaves they leave. Fails with [SparkExitError] when one is still sending after [OPTIMIZATION_WAIT]: the exit must
     * not start while a send can still spend its leaves.
     */
    suspend fun awaitSpendsIdle() {
        if (withTimeoutOrNull(OPTIMIZATION_WAIT) { spendsInFlight.first { it == 0 } } == null) {
            Logger.warn("Gave up waiting for Spark sends in flight to end", context = TAG)
            throw SparkExitError("A Spark payment is still sending")
        }
    }

    private suspend fun <T> spending(send: suspend () -> T): T {
        val spends = spendsInFlight
        spends.update { it + 1 }
        spendStarts.incrementAndGet()
        noteLeafSwapActivity()
        try {
            return send()
        } finally {
            noteLeafSwapActivity()
            spends.update { it - 1 }
        }
    }

    private class WalletSends {
        val spendsInFlight = MutableStateFlow(0)

        /**
         * A withdrawal's send call is running or its returned payment is being recorded, so its journal entry must not
         * be settled before Spark lists it.
         */
        @Volatile
        var isWithdrawing = false

        /** A withdrawal to a contact holds the one journal slot, from before it prepares until its send returns. */
        val isClaimingWithdrawal = AtomicBoolean(false)

        /** A payment from Spending to a USDT address is sending, so a second one waits for it. */
        val isSendingUsdt = AtomicBoolean(false)

        /** A completed send is told before the balance it left is read. */
        val isReadingAfterSend = MutableStateFlow(false)

        /** The pending sends Spark's balance can still count, which the next send waits for as well. */
        val unsynced = MutableStateFlow(0)
    }

    private class SendConnection {
        /** Runs the syncs after pending sends. */
        val syncs = SupervisorJob()

        /** Held from before a Lightning send's quote until it ended, so no two pass on the same sats. */
        val turnMutex = Mutex()
    }

    /** [connection] is the one the payment is quoted on, and then goes out on or not at all. */
    private class SendTurn(val walletGeneration: Long?, val sends: WalletSends, var connection: SendConnection) {
        /** Set once Spark told the payment as pending, so only a sync makes its balance lack it. */
        var isPending = false
    }

    private suspend fun <T> inSendTurn(turn: SendTurn, send: suspend () -> T): T {
        val sends = turn.sends
        // Set once it is taken, as the wait can also end right then.
        var held: Mutex? = null
        try {
            withTimeoutOrNull(SEND_TURN_WAIT) {
                do {
                    held?.unlock()
                    held = null
                    val connection = sendConnection.get()
                    connection.turnMutex.lock()
                    held = connection.turnMutex
                    sends.unsynced.first { it == 0 }
                    // Spark can have connected again during the wait, and the turns are others then.
                } while (connection !== sendConnection.get())
            }
            turn.connection = sendConnection.get()
            return send()
        } finally {
            // Also of one that went on without the turn, and before the next one gets it.
            if (turn.isPending) syncPendingSend(sends, turn.connection.syncs)
            held?.unlock()
        }
    }

    /**
     * Spark's balance lacks a payment it told as pending only once a sync after that reached it, so without one the
     * next send waits [SEND_TURN_WAIT]. The payer doesn't wait.
     */
    private fun syncPendingSend(sends: WalletSends, syncs: Job) {
        sends.unsynced.update { it + 1 }
        // Cancelled at once when the connection in [syncs] ended meanwhile, and then it completes without a start.
        scope.launch(syncs) {
            withTimeoutOrNull(SEND_TURN_WAIT) { if (!hasSyncedNow()) awaitCancellation() }
        }.invokeOnCompletion { sends.unsynced.update { it - 1 } }
    }

    private fun endSendConnection() = sendConnection.getAndSet(SendConnection()).syncs.cancel()

    /** Syncs, and tells whether that reached Spark, which also answers a sync that failed. */
    private suspend fun hasSyncedNow(): Boolean = runSuspendCatching {
        sparkService.syncWallet()
        sparkService.getInfo().lastSyncError == null
    }.onFailure { Logger.warn("Failed to sync Spark after a pending send", it, context = TAG) }.getOrDefault(false)

    private fun ensureNotExiting() {
        if (_state.value.isExiting) throw SparkError.SendRefused("Spark is in an emergency exit")
    }

    /** Refuses a send quoted on a connection that ended since, as the sends of the next one don't wait for its turn. */
    private fun ensureSameConnection(turn: SendTurn) {
        if (turn.connection !== sendConnection.get()) throw SparkError.SendRefused("Spark reconnected before the send")
    }

    /** Refuses what the wallet of [walletGeneration] was to send once it was wiped, so the next one never does. */
    private fun ensureSameWallet(walletGeneration: Long?) {
        if (connectionRecovery.isCurrentGeneration(walletGeneration)) return
        throw SparkError.SendRefused("The wallet was wiped before its send")
    }

    private suspend fun onOptimization(event: AutoOptimizationEvent, generation: Long?) {
        val wasOptimizing = isOptimizing.value
        if (event != AutoOptimizationEvent.Skipped) {
            optimizationEvents.incrementAndGet()
            noteLeafSwapActivity()
            rearmExitImportIfQueuedOptimization()
        }
        when (event) {
            is AutoOptimizationEvent.Started, is AutoOptimizationEvent.RoundCompleted -> {
                isOptimizing.update { true }
                stampOptimizationActivity(generation, wasOptimizing, event)
            }
            AutoOptimizationEvent.Cancelled, is AutoOptimizationEvent.Failed -> {
                try {
                    stampOptimizationActivity(generation, wasOptimizing)
                } finally {
                    isOptimizing.update { false }
                }
            }
            AutoOptimizationEvent.Completed, AutoOptimizationEvent.Skipped -> {
                try {
                    finishOptimization(generation, wasOptimizing, completed = event == AutoOptimizationEvent.Completed)
                } finally {
                    isOptimizing.update { false }
                }
            }
        }
        if (event == AutoOptimizationEvent.Completed &&
            unreconciledExitImport.get()?.retriedAfterOptimization?.compareAndSet(false, true) == true
        ) {
            reconcileImportedExitStateInBackground()
        }
    }

    private fun rearmExitImportIfQueuedOptimization() {
        if (unreconciledExitImport.get() != null) return
        val recent = lastReconciledExitImport.getAndSet(null) ?: return
        val nowSecs = clock.now().epochSeconds.toULong()
        if (!connectionRecovery.isCurrentGeneration(recent.import.walletGeneration)) return
        if (nowSecs > recent.clearedAtSecs + QUEUED_OPTIMIZATION_WINDOW.inWholeSeconds.toULong()) return
        if (unreconciledExitImport.compareAndSet(null, recent.import)) {
            _state.update {
                if (!connectionRecovery.isCurrentGeneration(recent.import.walletGeneration)) return@update it
                it.copy(isBalanceCurrent = false)
            }
        }
    }

    private suspend fun onOptimizationCutShort() {
        if (!isOptimizing.value) return
        optimizationEvents.incrementAndGet()
        noteLeafSwapActivity()
        try {
            stampOptimizationActivity(connectionRecovery.currentGeneration(), wasOptimizing = true)
        } finally {
            isOptimizing.update { false }
        }
    }

    /**
     * When a leaf swap was last cut short, in epoch milliseconds. Activity saved while nothing is optimizing is that of
     * an optimization cut short, also with the app.
     */
    private fun AppCacheData.swapCutAt(isOptimizing: Boolean): Long? =
        listOfNotNull(sparkSwapCutAt, sparkOptimizationActivityAt.takeIf { !isOptimizing }).maxOrNull()

    /** Keeps a swap cut short earlier, or now at [cutAt], whatever a later optimization does. */
    private fun AppCacheData.keepingSwapCut(generation: Long?, wasOptimizing: Boolean, cutAt: Long?): AppCacheData {
        if (!connectionRecovery.isCurrentGeneration(generation)) return this
        return copy(sparkSwapCutAt = cutAt ?: swapCutAt(wasOptimizing))
    }

    /** Without an [event] the optimization was cut short. */
    private suspend fun stampOptimizationActivity(
        generation: Long?,
        wasOptimizing: Boolean,
        event: AutoOptimizationEvent? = null,
    ) {
        val now = clock.now().toEpochMilliseconds()
        val wallet = noticeWallet
        cacheStore.update { kept ->
            val cache = kept.keepingSwapCut(generation, wasOptimizing, cutAt = now.takeIf { event == null })
            if (wallet == null || wallet != noticeWallet || !connectionRecovery.isCurrentGeneration(generation)) {
                return@update cache.copy(sparkOptimizationActivityAt = now)
            }
            val saved = cache.sparkNoticeSyncAfter
            val current = noticeRun?.takeIf { it.wallet == wallet && it.generation == generation }
            noticeRun = event?.let {
                val run = current ?: NoticeRun(wallet, generation, saved[wallet])
                if (event is AutoOptimizationEvent.RoundCompleted) run.madeProgress = true
                run
            }
            val cutoff = now + COUNTER_SWAP_GRACE.inWholeMilliseconds
            cache.copy(
                sparkOptimizationActivityAt = now,
                sparkNoticeSyncAfter = saved + (wallet to maxOf(cutoff, saved[wallet] ?: cutoff)),
            )
        }
    }

    private suspend fun finishOptimization(generation: Long?, wasOptimizing: Boolean, completed: Boolean) {
        val now = clock.now().toEpochMilliseconds()
        val wallet = noticeWallet
        cacheStore.update { kept ->
            val cache = kept.keepingSwapCut(generation, wasOptimizing, cutAt = null)
            if (wallet == null || wallet != noticeWallet || !connectionRecovery.isCurrentGeneration(generation)) {
                return@update cache.copy(sparkOptimizationActivityAt = null)
            }
            val run = noticeRun?.takeIf { it.wallet == wallet && it.generation == generation }
            noticeRun = null
            val saved = cache.sparkNoticeSyncAfter
            // Only this run can release its grace. A mid-swap sync may have read a temporarily low balance.
            val previous = if (run == null) saved[wallet] else run.previous
            val restored = when {
                completed || run?.madeProgress == true -> saved + (wallet to maxOf(now, previous ?: now))
                previous == null -> saved - wallet
                else -> saved + (wallet to previous)
            }
            cache.copy(sparkOptimizationActivityAt = null, sparkNoticeSyncAfter = restored)
        }
    }

    private fun exitStore(walletIndex: Int) = SparkExitStore(File(Env.sparkExitRecordPath(walletIndex)))

    fun canReceive(): Boolean = _state.value.isReady && !_state.value.isExiting

    fun canSend(amountSats: ULong): Boolean = _state.value.canSend(amountSats)

    /** Whether the balance that a completed send left is still being read. */
    fun isReadingBalanceAfterSend(): Boolean = walletSends.value.isReadingAfterSend.value

    /** Waits while [isReadingBalanceAfterSend], also when that read then fails. */
    suspend fun awaitBalanceAfterSend() {
        walletSends.value.isReadingAfterSend.first { !it }
    }

    /**
     * A withdrawal's debit already holds its fees, so it is weighed against the whole balance. Nothing can be withdrawn
     * while an emergency exit spends that.
     */
    fun canWithdraw(debitSats: ULong): Boolean = _state.value.isUsable && _state.value.balanceSats >= debitSats

    /**
     * Creates a Spark invoice and remembers it as this wallet's own, which [isOwnInvoice] then recognises. An invoice
     * that cannot be read or remembered is not handed out.
     */
    suspend fun createInvoice(amountSats: ULong?, description: String, expirySecs: UInt): Result<String> =
        withContext(bgDispatcher) {
            runSuspendCatching {
                sparkService.receiveBolt11(amountSats, description, expirySecs).also { rememberOwnInvoice(it) }
            }
        }

    private suspend fun rememberOwnInvoice(bolt11: String) {
        val invoice = sparkService.invoiceDetails(bolt11) ?: throw SparkError.InvoiceUnreadable()
        val expiresAt = SparkService.invoiceExpiresAt(invoice.timestamp, invoice.expiry)
        cacheStore.addSparkOwnInvoice(invoice.paymentHash, expiresAt.toEpochSeconds(), clock.now().epochSeconds)
    }

    /**
     * Whether [bolt11], with [paymentHash] in hex, pays this Spark wallet: an unexpired invoice this wallet remembers
     * creating, or one that carries this wallet's Spark address. Remembered invoices that cannot be read count as
     * own, so the invoice is refused instead of paid unchecked. The second check needs Spark connected and is skipped
     * without it, as on a build or network without Spark. An invoice a paired watch created is own too, once the
     * watch said so; those are kept apart from the phone's own, and a set of them that cannot be read refuses
     * nothing, as without a watch.
     */
    suspend fun isOwnInvoice(bolt11: String, paymentHash: String): Boolean = withContext(bgDispatcher) {
        val now = clock.now().epochSeconds
        val isRemembered = runSuspendCatching { cacheStore.hasSparkOwnInvoice(paymentHash, now) }
            .onFailure { Logger.warn("Failed to read the wallet's own Spark invoices", it, context = TAG) }
            .getOrDefault(true)
        isRemembered || isWatchInvoice(paymentHash, now) || carriesOwnSparkAddress(bolt11)
    }

    private suspend fun carriesOwnSparkAddress(bolt11: String): Boolean =
        runSuspendCatching { sparkService.carriesOwnSparkAddress(bolt11) }
            .onFailure { Logger.debug("Skipped the Spark address check of an invoice: '${it.message}'", context = TAG) }
            .getOrDefault(false)

    private suspend fun isWatchInvoice(paymentHash: String, now: Long): Boolean =
        runSuspendCatching { watchGuards.hasWatchInvoice(paymentHash, now) }
            .onFailure { Logger.warn("Failed to read the watch's invoices", it, context = TAG) }
            .getOrDefault(false)

    /**
     * Whether this Spark wallet made [bolt11], with [paymentHash] in hex, so it can be paid without the node. Unlike
     * [isOwnInvoice], an unreadable cache counts as not made here, so a node invoice is never shown as payable.
     */
    suspend fun madeInvoice(bolt11: String, paymentHash: String): Boolean = withContext(bgDispatcher) {
        val isRemembered = runSuspendCatching { cacheStore.hasSparkOwnInvoice(paymentHash, clock.now().epochSeconds) }
            .onFailure { Logger.warn("Failed to read the wallet's own Spark invoices", it, context = TAG) }
            .getOrDefault(false)
        isRemembered || runSuspendCatching { sparkService.carriesOwnSparkAddress(bolt11) }.getOrDefault(false)
    }

    /** Returns the Lightning routing fee plus Spark's 0.25% service fee for paying [bolt11]. */
    suspend fun estimateFeeSats(bolt11: String, amountSats: ULong?): Result<ULong> = withContext(bgDispatcher) {
        runSuspendCatching {
            val method = sparkService.prepareSend(bolt11, amountSats).paymentMethod
            (method as SendPaymentMethod.Bolt11Invoice).feeSats()
        }
    }

    /**
     * How far a Max send of the amountless [bolt11] stays below [SparkState.sendableSats], which keeps only the
     * service fee: the SDK prices sending the whole balance with its fees included, so the amount plus its routing
     * and service fees fits the balance.
     */
    suspend fun maxSendReserveSats(bolt11: String): Result<ULong> = withContext(bgDispatcher) {
        runSuspendCatching {
            val balanceSats = sparkService.getInfo().balanceSats
            val method = sparkService.prepareSend(bolt11, balanceSats, FeePolicy.FEES_INCLUDED).paymentMethod
            val feeSats = (method as SendPaymentMethod.Bolt11Invoice).feeSats()
            val maxSats = balanceSats.safe() - feeSats.safe()
            SparkFees.sendableSats(balanceSats).safe() - maxSats.safe()
        }
    }

    private fun SendPaymentMethod.Bolt11Invoice.feeSats(): ULong =
        sparkTransferFeeSats?.takeIf { sparkService.prefersSpark } ?: lightningFeeSats

    /**
     * Pays [bolt11] and returns its payment hash, the id ldk-node payments use, so the send flow can match it.
     * Fails with [SparkError.SendRefused] when nothing left the wallet: Spark was not connected, could not prepare the
     * payment, could not list its payments while an older build's send of the invoice is kept, or its fee was over
     * [maxTotalFeeMsat]; with [SparkError.InvoiceExpired], a
     * [SparkError.SendRefused], when Spark refuses an expired invoice at prepare or send; and with
     * [ServiceError.PaymentDeadlineExpired] past [paymentDeadlineAt]. [onBeforeSend] runs once after the checks and
     * again right before the send; refused there, it fails with [ServiceError.PaymentStoppedAtSubmission]. A new send
     * that Spark's balance can't cover with its fee is refused as [SparkError.SendOverBalance]. A failure
     * inside the send is a [PaymentPendingException], as the payment may have been dispatched, and its event decides
     * it. An invoice this wallet already sends is not sent again: one in flight or
     * pending fails with [PaymentPendingException], and one Spark completed returns its hash, also when Spark tells so
     * only right before or during the send. So does one a paired
     * watch lists as an open send, until the watch drops it, Spark's list shows that attempt failed, or it is
     * [LinkGuards.OPEN_SEND_HOLD_SECS] old, when one Spark still does not list never reached it. A watch list that
     * cannot be read holds nothing; the two devices still derive the same keys for an invoice, which Spark pays once.
     * After a restore, a still-valid invoice created before it that the Spark
     * operators can't show unsent fails with [SparkError.RestoredInvoiceUnverified], under the same rule as the
     * node's send.
     */
    suspend fun payInvoice(
        bolt11: String,
        amountSats: ULong?,
        paymentDeadlineAt: Instant? = null,
        maxTotalFeeMsat: ULong? = null,
        onBeforeSend: suspend () -> Boolean = { true },
    ): Result<PaymentId> = withContext(bgDispatcher) {
        val turn = SendTurn(connectionRecovery.currentGeneration(), walletSends.value, sendConnection.get())
        val pay = suspend {
            payInvoiceInTurn(turn, bolt11, amountSats, paymentDeadlineAt, maxTotalFeeMsat, onBeforeSend)
        }
        // One that is refused or pending already sends nothing, so it needs no turn.
        val isSending = sendsInFlight.values.any { it.equals(bolt11, ignoreCase = true) }
        if (isSending || !sparkService.isConnected || _state.value.isExiting) pay() else inSendTurn(turn, pay)
    }

    @Suppress("LongParameterList")
    private suspend fun payInvoiceInTurn(
        turn: SendTurn,
        bolt11: String,
        amountSats: ULong?,
        paymentDeadlineAt: Instant?,
        maxTotalFeeMsat: ULong?,
        onBeforeSend: suspend () -> Boolean,
    ): Result<PaymentId> = withContext(bgDispatcher) {
        runSuspendCatching {
            val walletGeneration = turn.walletGeneration
            ensurePaymentDeadline(paymentDeadlineAt)
            if (!sparkService.isConnected) throw SparkError.SendRefused("Spark is not connected")
            ensureNotExiting()
            val (prepared, method) = prepareInvoice(bolt11, amountSats, maxTotalFeeMsat)
            val feeSats = method.feeSats()
            ensurePaymentDeadline(paymentDeadlineAt)
            val paymentHash = method.invoiceDetails.paymentHash
            val invoice = method.invoiceDetails
            val expiresAt = invoice.timestamp.safe() + invoice.expiry.safe()
            // A caller asking for the invoice again waits for its outcome, also for a send settled while closed. The
            // restore lock orders it against a settle taking the hold, which reads the marker under the same lock.
            holdRestoreMutex.withLock {
                ensureSendWallet(paymentHash, walletGeneration)
                restoredAtStart.remove(paymentHash.lowercase())
            }
            val earlier = sendBeforeRetry(paymentHash)
            // Read after the listing, so a first sync that lands during it counts, as the listing saw it synced.
            val canList = canListPayments()
            ensureSendWallet(paymentHash, walletGeneration)
            when (earlier) {
                is SparkLightningSend.Found if earlier.status == PaymentStatus.COMPLETED ->
                    return@runSuspendCatching alreadyPaid(paymentHash, walletGeneration)
                // A send held in doubt under this build's key is sent again under that key, which can't pay twice:
                // the operators return the transfer it committed, if any.
                is SparkLightningSend.Found if earlier.status == PaymentStatus.PENDING -> Unit
                // Spark's list, synced or unreadable, can lack a send it made before the restore, as on the node's
                // path, so the operators decide. Before Spark syncs, its list can lack an earlier attempt they show
                // failed, so that one is refused too.
                else -> refuseUnverifiedRestoredInvoice(
                    bolt11,
                    invoice.timestamp.toEpochSeconds(),
                    expiresAt.toEpochSeconds(),
                    isFailedUnsent = canList,
                )
            }
            // Spark's local list picks the attempt's key and, before Spark's first sync, shows the invoice's earlier
            // sends, as the synced list did above.
            val local = runSuspendCatching { listPayments() }.getOrNull()
            ensureSendWallet(paymentHash, walletGeneration)
            // Past the checks above, a pending send is a held one this build's key retries, whose outcome Spark's local
            // list may already show.
            val isKeyedRetry = earlier.isPending()
            val readsLocally = earlier == SparkLightningSend.Unavailable || isKeyedRetry
            // A list read since can also show a send the first one lacked.
            if ((readsLocally || local != null) && isPaidLocally(paymentHash, local, isKeyedRetry)) {
                return@runSuspendCatching alreadyPaid(paymentHash, walletGeneration)
            }
            // The paired watch may be paying the invoice under a key Spark does not list yet: it stays pending here.
            if (isOpenOnWatch(paymentHash, local)) {
                Logger.info("Skipped Spark send of '$paymentHash', open on the watch", context = TAG)
                throw PaymentPendingException(paymentHash)
            }
            // Only here, as the invoice can be paid by now, which then is this send's result too.
            ensureSameConnection(turn)
            // A cancel, block or identity change can land while Spark prepares, so the caller checks again here, and
            // once more right before the send.
            if (!onBeforeSend()) return@runSuspendCatching paidOrAborted(paymentHash, walletGeneration)
            val isEntered = holdRestoreMutex.withLock {
                ensureSendWallet(paymentHash, walletGeneration)
                sendsInFlight.putIfAbsent(paymentHash.lowercase(), bolt11) == null
            }
            if (!isEntered) throw PaymentPendingException(paymentHash)
            // Kept in flight until its result is handled, so a sync meanwhile never takes back its saved hold.
            try {
                // Spark keeps the key as this attempt's payment id, so only its own outcome settles the send. A retry
                // keeps the latest attempt's key, so Spark returns that attempt's payment instead of paying again, and
                // moves past each attempt Spark's list shows failed, as a failed key can't send again.
                // The key's secret comes with Spark's connection, so a send that lost it is refused before it goes.
                val key = runSuspendCatching {
                    nextSendAttempt(paymentHash, local).let { it to sparkService.sendKey(paymentHash, it) }
                }
                val previousAttempt = cacheStore.data.first().sparkSendAttempts[paymentHash.lowercase()]
                val wasHeld = sendHold(paymentHash.lowercase()) != null
                // Before the key or the amount is refused: an earlier attempt can be paid by now, also at another
                // amount, which then is this retry's result too.
                paidSend(paymentHash, walletGeneration)?.let {
                    settleSentResult(paymentHash, it, wasHeld, walletGeneration)
                    return@runSuspendCatching alreadyPaid(paymentHash, walletGeneration)
                }
                val (attempt, attemptId) = key.getOrElse { throw SparkError.SendRefused("Spark is not connected", it) }
                val isReusedKey = previousAttempt?.attempt == attempt
                // A held send whose attempt Spark lists failed is settled by the next listing, and a send after that
                // goes through the restore checks above, as a new key's send must. Once the hold ended, it waits too.
                if (isKeyedRetry && !(isReusedKey && wasHeld)) throw PaymentPendingException(paymentHash)
                // Spark returns the earlier attempt's payment for its key, so a retry at another amount is refused.
                val sendSats = sendAmountSats(amountSats, invoice)
                ensureKeptAmount(previousAttempt?.takeIf { isReusedKey }, sendSats)

                // A send refused before anything went out is taken as not having used its key, so a retry refuses the
                // same way. The hold of an earlier attempt under the same key stays, as it may have committed a
                // transfer. Under a new key every earlier attempt failed, so a hold one of them left ends too.
                // A failed write keeps the whole send held, and the refusal still reaches the caller.
                suspend fun dropUnsentSend() {
                    if (isReusedKey && wasHeld) return
                    // The next wallet can hold a send of the same invoice.
                    if (turn.sends !== walletSends.value) return
                    bestEffort("drop unsent Spark send '$paymentHash'") {
                        cacheStore.dropSparkUnsentSend(paymentHash, !isReusedKey, previousAttempt)
                        uncertainSends.remove(paymentHash.lowercase())
                    }
                }
                ensureSendWallet(paymentHash, walletGeneration)
                returnedSends.remove(paymentHash.lowercase())
                sendRecordedAt[paymentHash.lowercase()] = sendRecords.incrementAndGet()
                cacheStore.addSparkSendHash(paymentHash, expiresAt.toEpochSeconds())
                cacheStore.setSparkSendAttempt(
                    paymentHash,
                    attempt,
                    sendSats,
                    expiresAt.toEpochSeconds(),
                    clock.now().epochSeconds,
                )
                val sent = spending {
                    sendsInCall += paymentHash.lowercase()
                    // Kept until the call returns, so a send cut off by process death or cancellation stays held.
                    cacheStore.addSparkUncertainSend(paymentHash, clock.now().epochSeconds, attemptId)
                    // The checks above and both writes suspend, so the caller's authorization, the deadline and
                    // an exit that started meanwhile are checked last, before the send.
                    runSuspendCatching {
                        val balanceCheck = runSuspendCatching {
                            ensureBalanceCovers(sendSats, feeSats, isReusedKey, wasHeld)
                        }
                        // After the balance read, as the watch paying this invoice meanwhile can leave it short.
                        if (balanceCheck.isFailure) ensureNotOpenElsewhere(paymentHash, local)
                        balanceCheck.getOrThrow()
                        if (!onBeforeSend()) throw ServiceError.PaymentStoppedAtSubmission()
                        ensurePaymentDeadline(paymentDeadlineAt)
                        ensureNotExiting()
                        ensureSendWallet(paymentHash, walletGeneration)
                        ensureSameConnection(turn)
                    }.onFailure {
                        // An earlier attempt can be paid meanwhile, which then is this retry's result too.
                        val paid = paidSend(paymentHash, walletGeneration)
                        if (paid != null) return@spending Result.success(paid)
                        dropUnsentSend()
                        throw it
                    }
                    notingDoubt(walletGeneration, isReusedKey) {
                        sendRetryingLeafSelection(
                            paymentHash,
                            walletGeneration,
                            prepared,
                            attemptId,
                            paymentDeadlineAt,
                            onBeforeSend,
                        )
                    }
                }
                turn.isPending = sent.getOrNull()?.status == PaymentStatus.PENDING
                // An invoice Spark told this wallet as paid by now is paid, also when its call failed or is unclear.
                val paid = paidSend(paymentHash, walletGeneration)
                    ?.takeIf { sent.getOrNull()?.status != PaymentStatus.COMPLETED }
                val payment = paid ?: sent.getOrElse {
                    // The SDK checks the expiry again before anything goes out, so an expired invoice left nothing.
                    // Under a key an earlier attempt used, that attempt may have committed a transfer before the
                    // expiry, so the send stays held.
                    if (it.isInvoiceExpired() && !isReusedKey) {
                        dropUnsentSend()
                        throw SparkError.InvoiceExpired(it)
                    }
                    // Any other failure stays held until Spark settles it or its invoice expires. A short balance, or
                    // leaves Spark still can't select, prove nothing here: Spark selects leaves again after an operator
                    // error, so either can follow a transfer this send committed.
                    Logger.warn("Failed to learn the outcome of Spark send '$paymentHash'", it, context = TAG)
                    settleUncertainSend(paymentHash, expiresAt, attemptId, walletGeneration)
                    throw PaymentPendingException(paymentHash)
                }
                // A send Spark took stays held until Spark settles it or its invoice expires, as Spark's list may not
                // show it yet.
                if (payment.status == PaymentStatus.PENDING) {
                    settleUncertainSend(paymentHash, expiresAt, attemptId, walletGeneration)
                } else {
                    settleSentResult(paymentHash, payment, wasHeld, walletGeneration)
                }
                Logger.info("Sent Spark payment '${payment.id}' with status '${payment.status}'", context = TAG)
                paymentHash
            } finally {
                withContext(NonCancellable) {
                    holdRestoreMutex.withLock {
                        // A send cancelled in Spark's call left only its saved hold, which is taken back before the
                        // call counts as over, so an earlier attempt's late failure never ends it.
                        if (paymentHash.lowercase() in sendsInCall) takeBackSavedHold(paymentHash, walletGeneration)
                        // A wipe cleared this one, so an entry of the invoice now is the next wallet's.
                        if (turn.sends === walletSends.value) {
                            sendsInCall -= paymentHash.lowercase()
                            sendsInFlight.remove(paymentHash.lowercase())
                        }
                    }
                }
            }
        }.onFailure {
            if (it is PaymentAbortedBeforeSend || it is ServiceError.PaymentStoppedAtSubmission) {
                Logger.debug("Aborted Spark invoice pay before send", context = TAG)
            } else {
                Logger.error("Failed to pay invoice with Spark", it, context = TAG)
            }
        }
    }

    /** Spark's quote for [bolt11], refused when its fee is over [maxTotalFeeMsat]. */
    private suspend fun prepareInvoice(
        bolt11: String,
        amountSats: ULong?,
        maxTotalFeeMsat: ULong?,
    ): Pair<PrepareSendPaymentResponse, SendPaymentMethod.Bolt11Invoice> {
        val prepared = runSuspendCatching { sparkService.prepareSend(bolt11, amountSats) }.getOrElse {
            if (it.isInvoiceExpired()) throw SparkError.InvoiceExpired(it)
            throw SparkError.SendRefused("Spark could not prepare the payment", it)
        }
        val method = prepared.paymentMethod as? SendPaymentMethod.Bolt11Invoice
            ?: throw SparkError.SendRefused("Unexpected Spark payment method '${prepared.paymentMethod}'")
        val feeSats = method.feeSats()
        if (maxTotalFeeMsat != null && feeSats.safe() * MSATS_PER_SAT.safe() > maxTotalFeeMsat) {
            throw SparkError.SendRefused("Spark fee '$feeSats' sats is over the limit '$maxTotalFeeMsat' msat")
        }
        return prepared to method
    }

    /**
     * The earlier send of [paymentHash] that a new attempt at it goes by, pending only for a hold the attempt can send
     * again under its key; throws [PaymentPendingException] for any other pending one. One listed as paid needs no such
     * key.
     */
    private suspend fun sendBeforeRetry(paymentHash: String): SparkLightningSend {
        val send = lightningSend(paymentHash)
        if (!send.isPending()) return send
        // A send Spark itself listed as pending, which has its time, stays pending whatever a later list shows.
        if ((send as? SparkLightningSend.Found)?.timestampSeconds != null) throw PaymentPendingException(paymentHash)
        val listed = runSuspendCatching { listPayments() }.getOrNull().orEmpty().latestSend(paymentHash)
        if (listed?.status == PaymentStatus.COMPLETED) return listed.toFoundSend()
        if (listed?.status == PaymentStatus.PENDING) throw PaymentPendingException(paymentHash)
        if (!isKeyedHold(paymentHash.lowercase())) throw PaymentPendingException(paymentHash)
        return send
    }

    /** An unavailable list after a wipe says nothing about the old wallet's payment. Never retry it on the new one. */
    private fun ensureSendWallet(paymentHash: String, walletGeneration: Long?) {
        if (!connectionRecovery.isCurrentGeneration(walletGeneration)) throw PaymentPendingException(paymentHash)
    }

    private fun alreadyPaid(paymentHash: String, walletGeneration: Long?): PaymentId {
        ensureSendWallet(paymentHash, walletGeneration)
        Logger.info("Skipped Spark send of '$paymentHash', already paid", context = TAG)
        return paymentHash
    }

    /** How a send its caller stopped ends: an earlier attempt can be paid meanwhile, which then is its result too. */
    private fun paidOrAborted(paymentHash: String, walletGeneration: Long?): PaymentId {
        if (paidSend(paymentHash, walletGeneration) == null) throw PaymentAbortedBeforeSend()
        return alreadyPaid(paymentHash, walletGeneration)
    }

    private fun SparkLightningSend.isPending() =
        this is SparkLightningSend.Found && status == PaymentStatus.PENDING

    private suspend fun isOpenOnWatch(paymentHash: String, local: List<Payment>?): Boolean {
        val sends = runSuspendCatching { watchGuards.watchSends() }
            .onFailure { Logger.warn("Failed to read the watch's open sends", it, context = TAG) }
            .getOrDefault(emptyList())
        if (sends.isEmpty()) return false
        val failed = local.orEmpty().filter { it.status == PaymentStatus.FAILED }.mapTo(HashSet()) { it.id }
        val isOpen = LinkGuards.pendingSend(sends, paymentHash, failed, clock.now().epochSeconds) != null
        // What came back was this phone's send, and the watch's may still go through.
        if (isOpen) returnedSends.remove(paymentHash.lowercase())
        return isOpen
    }

    /** Reads Spark's list again, or goes by [local] when it can't, for a send of [paymentHash] begun since. */
    private suspend fun ensureNotOpenElsewhere(paymentHash: String, local: List<Payment>?) {
        val listed = runSuspendCatching { listPayments() }.getOrNull() ?: local
        if (listed.orEmpty().latestSend(paymentHash)?.status == PaymentStatus.PENDING ||
            isOpenOnWatch(paymentHash, listed)
        ) {
            throw PaymentPendingException(paymentHash)
        }
    }

    /**
     * Whether Spark's [local] list shows the send of [paymentHash] paid; throws while it shows the send pending, or,
     * unless it is a [isKeyedRetry], while the list can't be read and an older build sent the invoice.
     */
    private suspend fun isPaidLocally(
        paymentHash: String,
        local: List<Payment>?,
        isKeyedRetry: Boolean,
    ): Boolean {
        when (local.orEmpty().latestSend(paymentHash)?.status) {
            PaymentStatus.COMPLETED -> return true
            PaymentStatus.PENDING -> throw PaymentPendingException(paymentHash)
            else -> Unit
        }
        // A retry reuses its attempt's key, so Spark never pays an invoice twice under it, but an older build sent
        // under a random key, which a list that can't be read may hide.
        if (!isKeyedRetry && local == null && hasUnkeyedSend(paymentHash)) {
            throw SparkError.SendRefused("Spark could not list its payments to check the invoice")
        }
        return false
    }

    /**
     * Ends the hold of a send whose call returned its settled [payment]: a retry of a send held in doubt settles that
     * hold with its own result, which callers waiting on the held send learn from its event, as Spark may not report a
     * transfer it returned for the key again. So does a send that Spark's list showed as paid before its call ended,
     * which Spark may not report either. A failed one is refused. Once the wallet of [walletGeneration] is wiped, only
     * the caller hears of the result.
     */
    private suspend fun settleSentResult(
        paymentHash: String,
        payment: Payment,
        wasHeld: Boolean,
        walletGeneration: Long?,
    ) {
        val isFailed = payment.status == PaymentStatus.FAILED
        if (!connectionRecovery.isCurrentGeneration(walletGeneration)) {
            if (isFailed) throw SparkError.SendRefused("Spark send failed")
            return
        }
        val isPaid = payment.status == PaymentStatus.COMPLETED
        val wasToldPaid = isPaid && paidSend(paymentHash, walletGeneration) != null
        // Noted before the hold ends: until its event, the list can still show only an earlier try.
        if (isPaid) notePaidWithoutEvent(paymentHash, payment, walletGeneration)
        sendsInCall -= paymentHash.lowercase()
        uncertainSends.remove(paymentHash.lowercase())
        bestEffort("end the hold of Spark send '$paymentHash'") {
            cacheStore.removeSparkUncertainSend(paymentHash)
        }
        if ((wasHeld || wasToldPaid) && claimReport(payment.id, walletGeneration)) {
            // Its answer can lack the fee or the preimage that Spark told before.
            val told = if (isPaid) payment.asTold(paymentHash, walletGeneration) else payment
            bestEffort("save the outcome of Spark send '$paymentHash'") {
                recordActivity(told, walletGeneration, isOwnAttempt = true)
            }
            report(told.toNodeEvent() ?: toldSuccess(paymentHash), walletGeneration)
        }
        // Spark's failure event during its send call was left to this result, so the result reports it.
        if (isFailed) {
            // This attempt paid nothing, as when its outcome settles, so a retry isn't held as pending. A wipe can have
            // come as its row was saved.
            if (connectionRecovery.isCurrentGeneration(walletGeneration)) {
                bestEffort("drop the hash of Spark send '$paymentHash'") {
                    cacheStore.removeSparkSendHash(paymentHash)
                }
            }
            if (!wasHeld) recordActivity(payment, walletGeneration, isOwnAttempt = true)
            // The caller subscribes to events only once this returns, so the result reports the failure, once:
            // marked reported, Spark's event for it is not reported again, as a second error would be.
            claimReport(payment.id, walletGeneration)
            throw SparkError.SendRefused("Spark send failed")
        }
    }

    /**
     * Notes [payment] as paid where no event may follow that saves its activity, so the next refresh saves that one. At
     * launch the sync of all activities does.
     */
    private suspend fun notePaidWithoutEvent(paymentHash: String, payment: Payment, walletGeneration: Long?) {
        val isNew = paidSend(paymentHash, walletGeneration)?.details == null
        notePaid(paymentHash, payment, walletGeneration)
        if (isNew && hasListedActivities) noteUnsaved(payment.id, isOwn = false, walletGeneration)
    }

    private fun notePaid(paymentHash: String, payment: Payment, walletGeneration: Long?) {
        toldPaid.compute(paymentHash.lowercase()) { _, told ->
            // The next wallet can have paid the same invoice.
            if (!connectionRecovery.isCurrentGeneration(walletGeneration)) return@compute told
            val known = told?.takeIf { it.walletGeneration == walletGeneration }?.payment
            // One that Spark returned without Lightning details went through all the same, and loses none told before.
            if (known != null && payment.toNodeEvent() == null) return@compute told
            val paid = payment.keepingFeeAndPreimage(known)
            val success = paid.toNodeEvent() ?: Event.PaymentSuccessful(paymentHash, paymentHash, null, null)
            ToldPaid(paid, success, walletGeneration)
        }
    }

    /** This send with the fee and the preimage that Spark told of it before, as [known], where it lacks them now. */
    private fun Payment.keepingFeeAndPreimage(known: Payment?): Payment {
        val lightning = details as? PaymentDetails.Lightning
        if (lightning == null || known == null || known.id != id) return this
        val htlc = lightning.htlcDetails
        val knownPreimage = (known.details as? PaymentDetails.Lightning)?.htlcDetails?.preimage
        return copy(
            fees = if (fees.toLong() > 0) fees else known.fees,
            details = lightning.copy(htlcDetails = htlc.copy(preimage = htlc.preimage ?: knownPreimage)),
        )
    }

    /** The payment of [paymentHash] Spark told as paid to the wallet of [walletGeneration], unless that was wiped. */
    private fun paidSend(paymentHash: String, walletGeneration: Long?): Payment? = toldPaid[paymentHash.lowercase()]
        ?.takeIf { it.walletGeneration == walletGeneration && connectionRecovery.isCurrentGeneration(walletGeneration) }
        ?.payment

    /** This paid send of [paymentHash] with all that Spark told of it, as [notePaid] keeps it. */
    private fun Payment.asTold(paymentHash: String, walletGeneration: Long?): Payment =
        paidSend(paymentHash, walletGeneration)?.takeIf { it.id == id } ?: this

    /**
     * How a send of [paymentHash] by the wallet of [walletGeneration] ends without going out, as Spark told the invoice
     * as paid; null when it didn't. Once the next wallet paid it, this send stays pending, as that isn't its outcome.
     */
    private fun paidInstead(paymentHash: String, walletGeneration: Long?): Result<Payment>? {
        val paid = paidSend(paymentHash, walletGeneration)
        ensureSendWallet(paymentHash, walletGeneration)
        return paid?.let { Result.success(it) }
    }

    private fun currentToldPaid(paymentHash: String): ToldPaid? =
        toldPaid[paymentHash.lowercase()]?.takeIf { connectionRecovery.isCurrentGeneration(it.walletGeneration) }

    /** The success of the send of [paymentHash] if Spark told it as paid in this launch and to this wallet. */
    fun toldSuccess(paymentHash: String): Event? = currentToldPaid(paymentHash)?.event

    /** The sats, without the fee, of the send of [paymentHash] if Spark told it as paid, as for [toldSuccess]. */
    fun toldPaidSats(paymentHash: String): ULong? = currentToldPaid(paymentHash)?.payment?.amount?.toLong()?.toULong()

    /** Whether Spark told the send of [paymentHash] as paid in this launch. */
    fun isToldPaid(paymentHash: String): Boolean = toldSuccess(paymentHash) != null

    /**
     * Whether a send of [paymentHash] is in Spark's send call or held until Spark settles it. A send's own failure
     * ends both before it is told, so one told meanwhile is an earlier attempt's.
     */
    fun holdsSend(paymentHash: String): Boolean {
        val key = paymentHash.lowercase()
        // In this order, as a send is held before its call ends.
        return key in sendsInCall || uncertainSends.containsKey(key)
    }

    /** Notes a [send] that ends in doubt, also by its caller's cancel, as that can cut short the leaf swap it made. */
    private suspend fun notingDoubt(
        walletGeneration: Long?,
        isReusedKey: Boolean,
        send: suspend () -> Result<Payment>,
    ): Result<Payment> {
        var isInDoubt = true
        try {
            return send().also {
                val error = it.exceptionOrNull()
                isInDoubt = error != null && (isReusedKey || !error.isInvoiceExpired())
            }
        } finally {
            if (isInDoubt) {
                withContext(NonCancellable) {
                    bestEffort("note a Spark send in doubt") {
                        val now = clock.now().toEpochMilliseconds()
                        cacheStore.update { it.keepingSwapCut(walletGeneration, isOptimizing.value, cutAt = now) }
                    }
                }
            }
        }
    }

    /**
     * Sends [prepared] as [attemptId], and again while Spark can't select its leaves. An earlier attempt can be paid
     * while this one is authorized, so right before each try a payment Spark told as paid is returned instead.
     */
    private suspend fun sendRetryingLeafSelection(
        paymentHash: String,
        walletGeneration: Long?,
        prepared: PrepareSendPaymentResponse,
        attemptId: String,
        paymentDeadlineAt: Instant?,
        onBeforeSend: suspend () -> Boolean,
    ): Result<Payment> {
        paidInstead(paymentHash, walletGeneration)?.let { return it }
        sendRecordedAt[paymentHash.lowercase()]?.let { sendSubmittedAt[paymentHash.lowercase()] = it }
        var result = runSuspendCatching { sparkService.send(prepared, attemptId) }
        val canRetry = {
            runCatching {
                ensurePaymentDeadline(paymentDeadlineAt)
                ensureNotExiting()
                ensureSendWallet(paymentHash, walletGeneration)
            }.isSuccess
        }
        repeat(LEAF_SELECTION_RETRIES) {
            if (result.exceptionOrNull()?.isLeafSelectionFailure() != true || !canRetry()) return result
            Logger.info("Retrying Spark send '$attemptId' as Spark could not select its leaves", context = TAG)
            delay(LEAF_SELECTION_RETRY_DELAY)
            // A cancel, block or identity change can land during the delay, so each resend is checked again. The
            // authorization check can suspend, so the deadline and an exit hold are read after it.
            if (!onBeforeSend() || !canRetry()) return result
            paidInstead(paymentHash, walletGeneration)?.let { return it }
            val retried = runSuspendCatching { sparkService.send(prepared, attemptId) }
            // A failed try can have committed a transfer before Spark selected leaves again, so an expiry on a retry,
            // which would read as nothing sent, ends with the earlier leaf failure instead.
            if (retried.exceptionOrNull()?.isInvoiceExpired() == true) return result
            result = retried
        }
        return result
    }

    /** Logs a failed cache write on a send's settlement path, so a storage error never changes the send's outcome. */
    private suspend fun bestEffort(what: String, write: suspend () -> Unit) {
        runSuspendCatching { write() }.onFailure { Logger.warn("Failed to $what", it, context = TAG) }
    }

    private suspend fun nextSendAttempt(paymentHash: String, listing: List<Payment>?): Int {
        var attempt = cacheStore.data.first().sparkSendAttempts[paymentHash.lowercase()]?.attempt ?: 0
        val failed = listing?.filter { it.status == PaymentStatus.FAILED }?.mapTo(HashSet()) { it.id }
            ?: return attempt
        while (sparkService.sendKey(paymentHash, attempt) in failed) attempt++
        return attempt
    }

    private suspend fun hasUnkeyedSend(paymentHash: String): Boolean {
        val hash = paymentHash.lowercase()
        val cache = cacheStore.data.first()
        if (hash in cache.sparkSendAttempts) return false
        return hash in cache.sparkSendHashes || hash in cache.sparkUncertainSends
    }

    private suspend fun settleUncertainSend(
        paymentHash: String,
        expiresAt: ULong,
        attemptId: String,
        walletGeneration: Long?,
    ) {
        val failedAt = clock.now().epochSeconds
        val startedAt = runSuspendCatching { cacheStore.data.first().sparkUncertainSends[paymentHash.lowercase()] }
            .onFailure { Logger.warn("Failed to read the hold of Spark send '$paymentHash'", it, context = TAG) }
            .getOrNull() ?: failedAt
        // A wipe can be what cut the send off, and the next wallet has nothing to wait for.
        if (!connectionRecovery.isCurrentGeneration(walletGeneration)) return
        val hold = UncertainSend(attemptId, failedAt.toULong(), expiresAt)
        uncertainSends[paymentHash.lowercase()] = hold
        // Its caller now waits on the hold, so its outcome is reported, also when an earlier send under the key was.
        reportedSendIds.remove(attemptId)
        // Held in memory meanwhile, and the hash kept before the send still holds the invoice after a restart.
        bestEffort("keep the hold of Spark send '$paymentHash'") {
            cacheStore.addSparkUncertainSend(paymentHash, startedAt, attemptId)
        }
        scope.launch {
            // The send screen tracks the hash as pending only once the send returns, and resolves tracked ones.
            withTimeoutOrNull(PENDING_TRACK_WAIT) {
                pendingPaymentRepo.state.first { paymentHash in it.pendingPayments }
            }
            repeat(SETTLE_ATTEMPTS) {
                // A send its own payment event settled meanwhile needs no sync, and a later hold of it polls on
                // its own.
                if (uncertainSends[paymentHash.lowercase()] !== hold) return@launch
                runSuspendCatching { sparkService.syncWallet() }
                    .onFailure { Logger.warn("Failed to sync Spark after send '$paymentHash'", it, context = TAG) }
                if (trySettleUncertainSend(paymentHash, held = hold)) return@launch
                delay(SETTLE_RETRY_INTERVAL)
            }
            // Spark's next sync settles it, as a send it resumes then ends with its own payment event.
            Logger.warn("Stopped polling Spark send '$paymentHash' until Spark syncs again", context = TAG)
        }
    }

    /**
     * Settles an uncertain send once Spark shows its outcome; true once it is settled, also by another caller. A
     * [listing] just read from Spark is used instead of reading it again, and then only for the hold [held] taken
     * before it was read and for an outcome it shows, as Spark can have synced since.
     */
    private suspend fun trySettleUncertainSend(
        paymentHash: String,
        listing: List<Payment>? = null,
        held: UncertainSend? = null,
    ): Boolean {
        val key = paymentHash.lowercase()
        val walletGeneration = connectionRecovery.currentGeneration()
        val uncertain = uncertainSends[key] ?: return true
        if (held != null && uncertain !== held) return false
        // Spark finishes an interrupted send only on a later sync, and a sync that never reached it still returns.
        val isSynced = hasSyncedSince(uncertain.failedAt)
        if (isSynced) _state.update { it.copy(hasSynced = true) }
        // Spark keeps a send it committed but didn't finish in a cache no call exposes, and a sync that reached Spark
        // can still fail to resume it, so only a list read after a sync later than its invoice's expiry shows a missing
        // send will never go out.
        val isFinal = isSynced && listing == null && clock.now().epochSeconds.toULong() >= uncertain.expiresAt &&
            hasSyncedSince(uncertain.expiresAt)
        val listed = listedLightningSend(paymentHash, listing)
        val isUnpaid = listed == SparkLightningSend.NotFound ||
            (listed as? SparkLightningSend.Found)?.status == PaymentStatus.FAILED
        val failure = if (isUnpaid) listedFailure(paymentHash, uncertain.attemptId, listing) else null
        // Only the second look may have shown it paid, which ends it whatever the first one showed.
        val paid = paidSend(paymentHash, walletGeneration)?.toFoundSend()
        val isReturned = paid == null && failure == ListedFailure.RETURNED
        // It ends like a send Spark never listed, also beside an earlier attempt's failure, which isn't its own.
        val send = paid ?: if (isReturned) SparkLightningSend.NotFound else listed
        val isSettled = when (send) {
            SparkLightningSend.NotFound -> isReturned || isFinal && !isRecordedPaid(paymentHash)
            is SparkLightningSend.Found if send.status == PaymentStatus.COMPLETED -> true
            // A pending send ends with its own payment event, or at its invoice's expiry.
            is SparkLightningSend.Found if send.status == PaymentStatus.PENDING -> isFinal
            // Another attempt's failure is final only when a missing send would be.
            is SparkLightningSend.Found ->
                failure == ListedFailure.OWN || isFinal && !isRecordedPaid(paymentHash)
            SparkLightningSend.Unavailable -> false
        }
        // Only the caller that takes the hash off settles it, so its outcome is reported once.
        if (!isSettled) return false
        // A send Spark settled while the app was closed updates its row only, as nobody waits for it now. Its marker
        // stays until its payment is claimed, so Spark's event for it meanwhile claims it too.
        // A hold left to a retry in flight under its key stays polled, as the retry may leave it held.
        val isReported = takeUncertainSend(paymentHash, uncertain, send, isReturned, walletGeneration)
            ?: return uncertainSends[key] !== uncertain
        when (send) {
            // A send Spark never recorded settles only at its expiry, so it is reported, as a caller may wait for it.
            // One that came back is too, as it may have no row to show its end.
            SparkLightningSend.NotFound -> {
                // A retry that entered Spark's send call since the hold was taken reports its own outcome.
                if (!sendsInFlight.containsKey(key)) {
                    report(
                        Event.PaymentFailed(paymentHash, paymentHash, PaymentFailureReason.UNEXPECTED_ERROR),
                        walletGeneration,
                    )
                }
            }
            // Spark still runs a pending send past its invoice's expiry, so its own payment event reports it.
            is SparkLightningSend.Found if send.status == PaymentStatus.PENDING -> Unit
            is SparkLightningSend.Found ->
                reportListedSend(paymentHash, uncertain, listing, isReported, walletGeneration)
            SparkLightningSend.Unavailable -> Unit
        }
        if (connectionRecovery.isCurrentGeneration(walletGeneration)) restoredAtStart.remove(key)
        return true
    }

    private suspend fun reportListedSend(
        paymentHash: String,
        uncertain: UncertainSend,
        listing: List<Payment>?,
        isReported: Boolean,
        walletGeneration: Long?,
    ) {
        val payments = listing ?: runSuspendCatching { listPayments() }.getOrNull()
        // The wallet can be wiped as the hold ends too, and the next one has nothing to do with this send.
        if (!connectionRecovery.isCurrentGeneration(walletGeneration)) return
        // Asked also without a list, as a send told as paid stays so.
        val deciding = payments.orEmpty().latestSend(paymentHash)
        // The send's own failure decides its row and outcome, also when another attempt failed later.
        val own = payments?.firstOrNull { it.id == uncertain.attemptId }
        val listed = own?.takeIf { deciding?.status == PaymentStatus.FAILED } ?: deciding
        // Claimed before the write, so Spark's event for the same payment during it reports nothing either.
        if (!isReported) listed?.let { reportedSendIds.add(it.id) }
        // Its row stayed pending while held, so it takes the outcome now.
        // A retry that started since the hold was taken keeps its own row.
        listed?.let {
            bestEffort("save the outcome of Spark send '$paymentHash'") {
                recordActivity(it, walletGeneration, isOwnAttempt = it === own && !isHeldFrom(it))
            }
        }
        when {
            // Spark's event for the same payment, which can follow a reconnect, reports nothing either.
            !isReported -> Unit
            listed == null -> report(settledSendEvent(paymentHash), walletGeneration)
            // A retry started after the hold was taken reads as pending, and its own event reports it.
            listed.status == PaymentStatus.PENDING -> Unit
            // A retry that entered Spark's send call since the hold was taken reports its own outcome.
            listed.status == PaymentStatus.FAILED && isHeldFrom(listed) -> Unit
            // The send's own outcome is claimed, so Spark's event for the same payment reports nothing more.
            listed === own ->
                if (claimReport(own.id, walletGeneration)) {
                    report(own.toNodeEvent() ?: toldSuccess(paymentHash), walletGeneration)
                }
            // A paid attempt is claimed, so Spark's event for the same payment reports nothing more.
            listed.status == PaymentStatus.COMPLETED ->
                if (claimReport(listed.id, walletGeneration)) {
                    report(listed.toNodeEvent() ?: toldSuccess(paymentHash), walletGeneration)
                }
            // Another attempt's failure ends the send at its expiry, so it claims no payment.
            else -> report(listed.toNodeEvent(), walletGeneration)
        }
    }

    /** True for the first caller, which reports the send [id], unless the wallet of [walletGeneration] was wiped. */
    private fun claimReport(id: String, walletGeneration: Long?): Boolean =
        connectionRecovery.isCurrentGeneration(walletGeneration) && reportedSendIds.add(id)

    /** Reports [event], unless the wallet it belongs to, that of [walletGeneration], was wiped meanwhile. */
    private suspend fun report(event: Event?, walletGeneration: Long?) {
        if (event != null && connectionRecovery.isCurrentGeneration(walletGeneration)) _nodeEvents.emit(event)
    }

    /**
     * Takes the hold [uncertain] off [paymentHash]; null when another caller took it, else whether its outcome is
     * reported, which it is unless it was taken back at start and no caller has asked for the invoice since. One that
     * [isReturned] stays held, also null, while its end can't be saved.
     */
    private suspend fun takeUncertainSend(
        paymentHash: String,
        uncertain: UncertainSend,
        send: SparkLightningSend,
        isReturned: Boolean,
        walletGeneration: Long?,
    ): Boolean? {
        val key = paymentHash.lowercase()
        val isFailed = send == SparkLightningSend.NotFound ||
            send is SparkLightningSend.Found && send.status == PaymentStatus.FAILED
        // Both copies go under the restore lock, so a sync never takes back a hold settled here. A send enters Spark's
        // send call under the same lock, so a retry's saved send is never dropped here. A caller asking for the
        // invoice again clears its marker under the same lock, so it either sees the hold and gets its report, or
        // finds it settled.
        return holdRestoreMutex.withLock {
            // A retry in flight under the send's key settles the hold with its own outcome.
            if (sendsInFlight.containsKey(key)) return@withLock null
            // Its row ends before the hold and under the lock, so it is never the row of a later retry.
            if (isReturned && (uncertainSends[key] !== uncertain || !endReturnedSend(paymentHash))) return@withLock null
            if (!uncertainSends.remove(key, uncertain)) return@withLock null
            if (isReturned) returnedSends[key] = ReturnedSend(walletGeneration)
            bestEffort("end the hold of Spark send '$paymentHash'") { cacheStore.removeSparkUncertainSend(paymentHash) }
            if (isFailed) {
                bestEffort("drop the hash of Spark send '$paymentHash'") { cacheStore.removeSparkSendHash(paymentHash) }
            }
            key !in restoredAtStart
        }
    }

    /**
     * The completed [payment] of a send and its success [event], told to the wallet of [walletGeneration], as a wipe
     * can end while it is noted.
     */
    private class ToldPaid(val payment: Payment, val event: Event, val walletGeneration: Long?)

    /** A send that came back to the wallet of [walletGeneration]. */
    private class ReturnedSend(val walletGeneration: Long?)

    /**
     * A send whose outcome Spark didn't report: the payment id Spark knows its attempt by, null for a hold kept by an
     * older build, and when it failed and when its invoice expires, in epoch seconds.
     */
    private data class UncertainSend(val attemptId: String?, val failedAt: ULong, val expiresAt: ULong)

    /**
     * Takes back the sends whose outcome Spark didn't report before a restart, so a sync can still settle them. Those
     * taken back [atStart] settled, if at all, while the app was closed.
     */
    private suspend fun restoreUncertainSends(atStart: Boolean = false) = holdRestoreMutex.withLock {
        val cache = cacheStore.data.first()
        cache.sparkUncertainSends.forEach { (hash, startedAt) ->
            // A send still in Spark's send call is settled by its result.
            if (sendsInFlight.containsKey(hash)) return@forEach
            val restored = savedHold(cache, hash, startedAt)
            if (uncertainSends.putIfAbsent(hash, restored) == null && atStart) restoredAtStart.add(hash)
        }
    }

    private fun savedHold(cache: AppCacheData, hash: String, startedAt: Long) = UncertainSend(
        attemptId = cache.sparkSendAttemptIds[hash],
        failedAt = startedAt.toULong(),
        expiresAt = cache.sparkSendExpiries[hash]?.toULong() ?: ULong.MAX_VALUE,
    )

    /** Takes back the saved hold of [paymentHash], unless its attempt is held already or its wallet was wiped. */
    private suspend fun takeBackSavedHold(paymentHash: String, walletGeneration: Long?) {
        val hash = paymentHash.lowercase()
        bestEffort("take back the hold of Spark send '$paymentHash'") {
            val cache = cacheStore.data.first()
            val startedAt = cache.sparkUncertainSends[hash] ?: return@bestEffort
            val saved = savedHold(cache, hash, startedAt)
            val isHeld = uncertainSends[hash]?.let { it.attemptId == saved.attemptId } == true
            if (!isHeld && connectionRecovery.isCurrentGeneration(walletGeneration)) uncertainSends[hash] = saved
        }
    }

    /** Sends whose outcome Spark didn't report, also ones kept from before a restart not yet taken back. */
    private suspend fun uncertainSendHashes(): Set<String> =
        uncertainSends.keys + cacheStore.data.first().sparkUncertainSends.keys

    /** Whether Spark's last wallet sync reached it, and started after [seconds]. */
    private suspend fun hasSyncedSince(seconds: ULong): Boolean = lastSyncedAt()?.let { it > seconds } == true

    /**
     * When Spark's last wallet sync started, null unless that reached it. A sync time is required, as the SDK sets it
     * only on a wallet sync that succeeded and reports no error before any sync ends.
     */
    private suspend fun lastSyncedAt(): ULong? {
        val info = runSuspendCatching { sparkService.getInfo() }
            .onFailure { Logger.warn("Failed to read Spark's sync state", it, context = TAG) }
            .getOrNull() ?: return null
        info.lastSyncError?.let { logSyncError("Spark's last sync failed", it) }
        return info.lastSyncedAt.takeIf { info.lastSyncError == null }
    }

    /** Keeps that Spark synced, for the reads after it. False when its last sync didn't reach it. */
    private suspend fun keepSync(reconcileUnreconciled: Boolean = true): Boolean {
        val walletGeneration = connectionRecovery.currentGeneration()
        val expected = expectedSync
        val syncedAt = lastSyncedAt() ?: return false
        if (expected.isMetBy(syncedAt)) expected.isOver = true
        val reconciled = reconcileUnreconciled && !exitReconcileMutex.isLocked &&
            clearReconciledExitImport(syncedAt, walletGeneration)
        _state.update {
            if (!connectionRecovery.isCurrentGeneration(walletGeneration)) return@update it
            it.copy(hasSynced = true)
        }
        _syncs.update { it + 1 }
        if (reconciled && connectionRecovery.isCurrentGeneration(walletGeneration)) {
            _exitStateGeneration.update { it + 1 }
        }
        return true
    }

    private suspend fun clearReconciledExitImport(syncedAt: ULong, walletGeneration: Long?): Boolean {
        val recent = lastReconciledExitImport.get()
        if (recent != null && syncedAt > recent.clearedAtSecs && !isOptimizing.value && spendsInFlight.value == 0) {
            lastReconciledExitImport.compareAndSet(recent, null)
        }
        val pending = unreconciledExitImport.get() ?: return false
        if (!canReconcileImportedExitState(walletGeneration)) return false
        if (isOptimizing.value || spendsInFlight.value > 0 || hasRecentPersistedOptimization()) return false
        val leafSwapAt = lastLeafSwapActivityAtSecs.get().coerceAtLeast(0L).toULong()
        if (syncedAt <= maxOf(pending.atSecs, leafSwapAt)) return false
        if (!unreconciledExitImport.compareAndSet(pending, null)) return false
        recordReconciledExitImport(pending)
        return true
    }

    private fun logSyncError(message: String, error: SyncError) {
        if (nodeServiceFgState.isNetworkRestricted) {
            Logger.debug("$message in the background: '$error'", context = TAG)
        } else {
            Logger.warn("$message: '$error'", context = TAG)
        }
    }

    private fun sendAmountSats(amountSats: ULong?, invoice: Bolt11InvoiceDetails): ULong =
        amountSats ?: invoice.amountMsat?.div(MSATS_PER_SAT) ?: 0uL

    private fun ensureKeptAmount(previous: SparkSendAttempt?, sendSats: ULong) {
        val keptSats = previous?.amountSats ?: return
        if (keptSats != sendSats) throw SparkError.SendRefused("An earlier attempt at '$keptSats' sats may still pay")
    }

    /**
     * Refuses only a balance known to be short. One that can't be read, or that can still lack the leaves of a swap cut
     * short, refuses nothing. Spark's balance counts the leaves of a swap that runs.
     */
    private suspend fun ensureBalanceCovers(sendSats: ULong, feeSats: ULong, isReusedKey: Boolean, wasHeld: Boolean) {
        // A held or reused attempt can have committed its transfer, which the balance then lacks.
        if (isReusedKey || wasHeld) return
        val info = runSuspendCatching { sparkService.getInfo() }
            .onFailure { Logger.warn("Failed to read the Spark balance before a send", it, context = TAG) }
            .getOrNull() ?: return
        // Read after the balance, as a swap can be cut short meanwhile.
        val isOptimizingNow = isOptimizing.value
        val swapCutAt = cacheStore.data.first().swapCutAt(isOptimizingNow)?.let { Instant.fromEpochMilliseconds(it) }
        // Spark takes back the leaves of a swap cut short only on a sync that began after its grace.
        val settlesAtSecs = swapCutAt?.plus(COUNTER_SWAP_GRACE)?.epochSeconds?.toULong()
        val syncedAt = info.lastSyncedAt?.takeIf { info.lastSyncError == null } ?: 0uL
        if (settlesAtSecs != null && syncedAt <= settlesAtSecs) return
        val debitSats = sendSats.safe() + feeSats.safe()
        if (debitSats > info.balanceSats) throw SparkError.SendOverBalance()
    }

    private fun ensurePaymentDeadline(paymentDeadlineAt: Instant?) {
        if (paymentDeadlineAt != null && clock.now() > paymentDeadlineAt) throw ServiceError.PaymentDeadlineExpired()
    }

    /** The most an Instant claim of a deposit of [amountSats] may cost: the ceiling the user accepts. */
    suspend fun estimateDepositClaimFeeSats(amountSats: ULong): Result<ULong> = withContext(bgDispatcher) {
        runSuspendCatching { SparkService.maxDepositClaimFeeSats(sparkService.fastestFeeRate(), amountSats) }
    }

    /** What Spark keeps to claim a deposit at 3 confirmations, at the current half-hour fee rate. */
    suspend fun estimateMatureClaimFeeSats(): Result<ULong> = withContext(bgDispatcher) {
        runSuspendCatching { SparkService.matureDepositClaimFeeSats(sparkService.halfHourFeeRate()) }
    }

    /**
     * Follows the claim of the deposit in [txid] that the user sent at [speed]. Instant claims it early as soon as
     * Spark offers that within [ceilingSats], and asks the user when it costs more; Later leaves it to the claim at
     * maturity. Runs in the app scope, so leaving the transfer screens does not drop an Instant claim.
     */
    fun followDepositClaim(txid: String, speed: SparkClaimSpeed, ceilingSats: ULong) {
        claimJobs.remove(txid)?.cancel()
        sentDeposits.computeIfPresent(txid) { _, sent -> sent.copy(ceilingSats = ceilingSats) }
        when (speed) {
            SparkClaimSpeed.Later -> setDepositClaim(txid, SparkDepositClaim.Later)
            SparkClaimSpeed.Instant -> {
                setDepositClaim(txid, SparkDepositClaim.Looking)
                claimJobs[txid] = scope.launch { claimInstantly(txid, ceilingSats) }
            }
        }
    }

    /** Accepts the repriced Instant claim of [txid], at the fee the provider asks now. */
    fun payRepricedClaim(txid: String) {
        val repriced = _depositClaims.value[txid] as? SparkDepositClaim.Repriced ?: return
        _claimChoices.update { it + (txid to SparkClaimChoice.Approved) }
        followDepositClaim(txid, SparkClaimSpeed.Instant, repriced.offer.earlyFeeSats)
    }

    /**
     * Leaves the deposit in [txid] to the claim at 3 confirmations, clearing the fee cap an early claim attempt left on
     * it, so Spark doesn't still claim it early.
     */
    fun waitForMatureClaim(txid: String) {
        if (_depositClaims.value[txid] is SparkDepositClaim.Repriced) {
            _claimChoices.update { it + (txid to SparkClaimChoice.Waited) }
        }
        claimJobs.remove(txid)?.cancel()
        setDepositClaim(txid, SparkDepositClaim.Later)
        releaseEarlyClaimCap(txid)
    }

    private fun releaseEarlyClaimCap(txid: String) {
        // Kept until cleared, so a relaunch while it is tried again clears it then.
        val vout = earlyClaimVouts[txid] ?: return
        // Tried again while another claim of the deposit, such as Spark's own sync, leaves the cap in place.
        scope.launch {
            repeat(CLAIM_POLL_ATTEMPTS) { attempt ->
                runSuspendCatching { sparkService.releaseDepositClaimFee(txid, vout) }
                    .onSuccess {
                        if (earlyClaimVouts.remove(txid, vout)) saveSentDeposits()
                        return@launch
                    }
                    .onFailure {
                        Logger.warn("Failed to clear the early claim cap of Spark deposit '$txid'", it, context = TAG)
                    }
                if (attempt < CLAIM_POLL_ATTEMPTS - 1) delay(CLAIM_POLL_INTERVAL)
            }
        }
    }

    private suspend fun claimInstantly(txid: String, ceilingSats: ULong) {
        var isSeen = false
        // Once Spark waits for the early claim, the user's ceiling stays on the deposit as its cap and Spark claims it
        // by itself when the provider offers it within the cap, so the poll only watches for the claim and asks the
        // provider nothing more; an offer above the cap is never charged and the deposit is claimed at maturity.
        var isWaiting = false
        repeat(CLAIM_POLL_ATTEMPTS) {
            runSuspendCatching { refresh() }
                .onFailure { Logger.warn("Failed to refresh Spark state", it, context = TAG) }
            if (isClaimed(txid)) {
                setDepositClaim(txid, SparkDepositClaim.Claimed)
                return
            }
            if (isWaiting && _depositClaims.value[txid] != SparkDepositClaim.Adding) {
                if (isClaimStarted(txid)) setDepositClaim(txid, SparkDepositClaim.Adding)
            } else if (_depositClaims.value[txid] != SparkDepositClaim.Adding) {
                val offer = depositClaimOffer(txid)
                    .onFailure { Logger.warn("Failed to quote Spark deposit '$txid'", it, context = TAG) }
                    .getOrNull()
                if (offer != null) isSeen = true
                val claim = when (val step = SparkClaimStep.of(offer, ceilingSats)) {
                    SparkClaimStep.KeepLooking -> null
                    SparkClaimStep.Adding -> SparkDepositClaim.Adding
                    SparkClaimStep.Unavailable -> SparkDepositClaim.Unavailable
                    is SparkClaimStep.Ask -> SparkDepositClaim.Repriced(step.offer)
                    is SparkClaimStep.ClaimEarly -> claimEarly(step.offer, ceilingSats).getOrNull()
                        ?.also { isWaiting = it == SparkEarlyClaim.Waiting }
                        ?.toDepositClaim(step.offer)
                }
                if (claim != null) setDepositClaim(txid, claim)
                if (claim?.isFinal == true) return
            }
            delay(CLAIM_POLL_INTERVAL)
        }
        if (_depositClaims.value[txid] == SparkDepositClaim.Adding) return
        Logger.warn("Stopped looking for the Instant claim of Spark deposit '$txid'", context = TAG)
        // Shown at the normal speed from here, so Spark no longer claims it early within the user's ceiling.
        releaseEarlyClaimCap(txid)
        setDepositClaim(txid, if (isSeen) SparkDepositClaim.Unavailable else SparkDepositClaim.NotSeen)
    }

    /**
     * Follows the deposit in [txid] as claimed at 3 confirmations when no claim is followed for it, as after a
     * relaunch, so it turns to [SparkDepositClaim.Claimed] once Spark adds it.
     */
    fun followShownDeposit(txid: String) {
        _depositClaims.update { if (txid in it) it else it + (txid to SparkDepositClaim.Later) }
    }

    /** Whether Spark no longer lists the deposit in [txid] as unclaimed, so its claim is under way. */
    private suspend fun isClaimStarted(txid: String): Boolean = runSuspendCatching {
        sparkService.listUnclaimedDeposits().none { it.txid.equals(txid, ignoreCase = true) }
    }.onFailure { Logger.warn("Failed to list unclaimed Spark deposits", it, context = TAG) }.getOrDefault(false)

    private fun isClaimed(txid: String): Boolean =
        _state.value.deposits.any { it.isClaimed && it.txid.equals(txid, ignoreCase = true) }

    private fun setDepositClaim(txid: String, claim: SparkDepositClaim) {
        Logger.debug("Set claim of Spark deposit '$txid' to '$claim'", context = TAG)
        _depositClaims.update { it + (txid to claim) }
        if (claim == SparkDepositClaim.Claimed) sentDeposits.remove(txid)
        saveSentDeposits()
    }

    private fun saveSentDeposits() {
        scope.launch { writeSentDeposits() }
    }

    // Each write saves the claims as they stand then, so the latest state is written last.
    private suspend fun writeSentDeposits() = sentDepositsMutex.withLock {
        val claims = _depositClaims.value
        val choices = _claimChoices.value
        val saved = sentDeposits.mapValues { (txid, sent) ->
            sent.withClaim(claims[txid], choices[txid], earlyClaimVouts[txid])
        }
        runSuspendCatching { cacheStore.update { it.copy(sparkSentDeposits = saved) } }
            .onFailure { Logger.warn("Failed to save the sent Spark deposits", it, context = TAG) }
    }

    private suspend fun restoreSentDeposits() = sentDepositsMutex.withLock {
        if (hasRestoredSentDeposits) return@withLock
        val keptSince = clock.now().epochSeconds - SENT_DEPOSIT_LIFETIME.inWholeSeconds
        val saved = runSuspendCatching { cacheStore.data.first().sparkSentDeposits }
            .onFailure { Logger.warn("Failed to read the sent Spark deposits", it, context = TAG) }
            .getOrElse { return@withLock }
        hasRestoredSentDeposits = true
        saved.filterValues { it.sentAt >= keptSince }.forEach { (txid, sent) ->
            // A deposit sent in this process already follows its own claim.
            if (sentDeposits.putIfAbsent(txid, sent) != null) return@forEach
            broadcastDeposits.putIfAbsent(txid, sent.amountSats)
            sent.earlyClaimVout?.let { earlyClaimVouts.putIfAbsent(txid, it) }
            sent.choice?.let { choice -> _claimChoices.update { it + (txid to choice) } }
            // A deposit whose claim the transfer flow never saved shows as pending but isn't followed again.
            sent.toDepositClaim()?.let { claim -> _depositClaims.update { it + (txid to claim) } }
        }
        _state.update { it.withBroadcastDeposits() }
        if (saved.size != sentDeposits.size) saveSentDeposits()
    }

    // Instant claims a relaunch cut short start again at the approved ceiling; caps of those left to 3 confirmations
    // are cleared again.
    private fun resumeSentDeposits() {
        if (hasResumedSentDeposits || !hasRestoredSentDeposits) return
        hasResumedSentDeposits = true
        sentDeposits.forEach { (txid, sent) ->
            when (_depositClaims.value[txid]) {
                SparkDepositClaim.Looking if !claimJobs.containsKey(txid) ->
                    followDepositClaim(txid, SparkClaimSpeed.Instant, sent.ceilingSats)
                SparkDepositClaim.Later, SparkDepositClaim.Unavailable, SparkDepositClaim.NotSeen ->
                    releaseEarlyClaimCap(txid)
                else -> Unit
            }
        }
    }

    /** How the deposit in [txid] can be claimed, or null while Spark has not seen it yet. */
    suspend fun depositClaimOffer(txid: String): Result<SparkClaimOffer?> = withContext(bgDispatcher) {
        runSuspendCatching {
            val deposit = sparkService.listUnclaimedDeposits().firstOrNull { it.txid.equals(txid, ignoreCase = true) }
                ?: return@runSuspendCatching null
            SparkClaimOffer.from(deposit.txid, deposit.vout, sparkService.fetchClaimQuote(deposit.txid, deposit.vout))
        }
    }

    /**
     * Accepts the early claim of [offer] for at most [maxFeeSats], the fee the user accepted. Spark keeps it as the cap
     * when it waits, so a later offer within it is claimed too.
     */
    suspend fun claimEarly(
        offer: SparkClaimOffer.Choice,
        maxFeeSats: ULong = offer.earlyFeeSats,
    ): Result<SparkEarlyClaim> = withContext(bgDispatcher) {
        earlyClaimVouts[offer.txid] = offer.vout
        // Saved before the claim, so Wait after a relaunch mid-claim still clears the cap it sets.
        if (sentDeposits.containsKey(offer.txid)) writeSentDeposits()
        // Before the claim, as a refresh can see its payment first and end this call. The look-up for its offer can be
        // the only one that listed it. A refresh under way keeps what it listed itself, so that one ends first.
        refreshMutex.withLock { unclaimedOutputs += offer.txid.lowercase() to offer.vout }
        runSuspendCatching { sparkService.claimDeposit(offer.txid, offer.vout, maxFeeSats) }
            .map { SparkEarlyClaim.from(it) }
            .recoverCatching { if (it is SdkException.DepositClaimInProgress) SparkEarlyClaim.Claimed else throw it }
            .onSuccess {
                Logger.info("Early claim of Spark deposit '${offer.txid}': '$it'", context = TAG)
                // The claim can only be on its way, and its money come after this sync. So the deposit isn't named, and
                // gets another sync once it leaves the list.
                if (it == SparkEarlyClaim.Claimed) syncAfterClaim(claimed = emptySet())
                runSuspendCatching { refresh() }
                    .onFailure { Logger.warn("Failed to refresh Spark state", it, context = TAG) }
            }
            .onFailure { Logger.error("Failed to claim Spark deposit '${offer.txid}' early", it, context = TAG) }
    }

    suspend fun depositAddress(): Result<String> = withContext(bgDispatcher) {
        runSuspendCatching { sparkService.depositAddress() }
    }

    /**
     * Moves the whole Spark balance to the on-chain [address], fees included, for Spending to Savings. Fails with
     * [SparkError.WithdrawalFeeChanged] when its fee is above [confirmedFeeSats], the fee the user confirmed, and with
     * [SparkError.WithdrawalTooSmall] when what reaches [address] would be dust. [onSend] is called right before the
     * money goes out.
     */
    suspend fun withdrawAll(
        address: String,
        confirmedFeeSats: ULong,
        onSend: suspend () -> Unit = {},
    ): Result<Unit> = withContext(bgDispatcher) {
        val walletGeneration = connectionRecovery.currentGeneration()
        runSuspendCatching {
            ensureNotExiting()
            val prepared = prepareWithdrawAll(address)
            if (prepared.feeSats() > confirmedFeeSats) throw SparkError.WithdrawalFeeChanged()
            val payment = spending {
                // Preparing suspends, so an exit or a wipe can start meanwhile, and so does [onSend].
                ensureSameWallet(walletGeneration)
                ensureNotExiting()
                onSend()
                ensureSameWallet(walletGeneration)
                ensureNotExiting()
                sparkService.send(prepared.response)
            }
            preparedWithdrawal = null
            (payment.details as? PaymentDetails.Withdraw)?.txId?.let { withdrawalTxids += it }
            Unit
        }.onSuccess {
            if (!connectionRecovery.isCurrentGeneration(walletGeneration)) return@onSuccess
            withdrawalFailedAtSecs = null
            withdrewAllAtSecs = clock.now().epochSeconds.toULong()
            runSuspendCatching { refresh() }
                .onFailure { Logger.warn("Failed to refresh Spark after its withdrawal", it, context = TAG) }
        }.onFailure {
            Logger.error("Failed to withdraw from Spark", it, context = TAG)
            if (!connectionRecovery.isCurrentGeneration(walletGeneration)) return@onFailure
            withdrawalFailedAtSecs = clock.now().epochSeconds.toULong()
        }
    }

    /** The fee [withdrawAll] pays at its speed, which comes out of the balance it moves. */
    suspend fun estimateWithdrawAllFeeSats(address: String): Result<ULong> = withContext(bgDispatcher) {
        runSuspendCatching {
            ensureNotExiting()
            // An exit can start during the quote.
            prepareWithdrawAll(address).also { ensureNotExiting() }.feeSats()
        }
    }

    private suspend fun prepareWithdrawAll(address: String): PreparedWithdrawal {
        // A held quote is reused, as asking for a second one took minutes on regtest.
        val balanceSats = sparkService.getInfo().balanceSats
        val nowSecs = clock.now().epochSeconds.toULong()
        preparedWithdrawal
            ?.takeIf { it.address.isSameAddress(address) && it.balanceSats == balanceSats }
            ?.takeIf { it.response.withdrawalQuote().expiresAt > nowSecs.safe() + QUOTE_EXPIRY_MARGIN_SECS.safe() }
            ?.let { return it }
        val response = try {
            sparkService.prepareSend(address, balanceSats, FeePolicy.FEES_INCLUDED)
        } catch (e: SdkException.InvalidInput) {
            // Spark refuses to quote a balance that even its cheapest fee leaves as dust.
            if (e.isBelowMinimum()) throw SparkError.WithdrawalTooSmall()
            throw e
        }
        return PreparedWithdrawal(address, balanceSats, response).also { preparedWithdrawal = it }
    }

    private fun PreparedWithdrawal.feeSats(): ULong {
        val speed = response.withdrawalQuote().speedMedium
        val feeSats = speed.userFeeSat.safe() + speed.l1BroadcastFeeSat.safe()
        if (balanceSats < feeSats.safe() + Defaults.dustLimit.toULong().safe()) throw SparkError.WithdrawalTooSmall()
        return feeSats
    }

    /**
     * A Paykit route that withdraws exactly [amountSats] to the contact's on-chain [endpoint] at medium speed, with
     * Spark's fee on top, or null while Spark cannot send it. Fails with [SparkError.WithdrawalOverBalance] when the
     * balance covers the amount but not the fee on top, and with [SparkError.WithdrawalPending] while an earlier
     * contact withdrawal's journal is open, as [withdraw] would refuse it. bitkit-core weighs it against the Pubky
     * Swaps providers.
     */
    suspend fun withdrawalRouteLeg(endpoint: PaykitEndpoint, amountSats: ULong): Result<ServiceRouteLeg?> =
        withContext(bgDispatcher) {
            runSuspendCatching {
                if (cacheStore.data.first().pendingSparkWithdrawal != null) throw SparkError.WithdrawalPending()
                if (!canWithdraw(amountSats)) return@runSuspendCatching null
                val method = sparkService.prepareSend(endpoint.value, amountSats).paymentMethod
                val quote = (method as SendPaymentMethod.BitcoinAddress).feeQuote
                // Spark charges its fee and the L1 broadcast fee on top of what reaches the contact.
                val speed = quote.speedMedium
                val debitSats = amountSats.safe() + (speed.userFeeSat.safe() + speed.l1BroadcastFeeSat.safe()).safe()
                // An exit can have started during the quote, which can take minutes.
                if (quote.isEstimate || !_state.value.isUsable) return@runSuspendCatching null
                if (!canWithdraw(debitSats)) throw SparkError.WithdrawalOverBalance()
                ServiceRouteLeg(
                    service = ROUTE_SERVICE,
                    endpoint = endpoint,
                    delivered = paykitSats(amountSats),
                    debit = paykitSats(debitSats),
                    atomicity = ROUTE_ATOMICITY,
                    validUntilUnix = quote.expiresAt,
                )
            }
        }

    /**
     * Whether an earlier withdrawal to [address] or to [contact] may still arrive, so paying them another way could pay
     * them twice. One that is only starting may be to either.
     */
    suspend fun isWithdrawalSettling(address: String, contact: String?): Boolean = withContext(bgDispatcher) {
        val pending = cacheStore.data.first().pendingSparkWithdrawal
            ?: return@withContext walletSends.value.isClaimingWithdrawal.get()
        pending.address.isSameAddress(address) || contact != null && pending.contact == contact
    }

    /**
     * Txids of the withdrawals Spark lists or the app recorded as sent to [address], so a new attempt to it can tell
     * its own withdrawal apart, also while Spark's list lacks one after a restart.
     */
    suspend fun withdrawalTxidsTo(address: String): Set<String> = withContext(bgDispatcher) {
        val listed = listPayments().mapNotNull { payment ->
            (payment.details as? PaymentDetails.Withdraw)?.takeIf { it.destinationAddress.isSameAddress(address) }?.txId
        }
        val recorded = cacheStore.data.first().sentSparkWithdrawals
            .filter { it.address.isSameAddress(address) }
            .map { it.txid }
        (listed + recorded).toSet()
    }

    /**
     * Whether a withdrawal paid [address] or still may, by the app's own records alone while Spark can't be asked.
     * Null while a restored wallet has yet to read Spark's list, as its records can lack withdrawals until then.
     */
    suspend fun hasWithdrawnTo(address: String): Boolean? = withContext(bgDispatcher) {
        if (!sparkService.isSupported) return@withContext false
        val cache = cacheStore.data.first()
        if (cache.pendingSparkWithdrawal?.address.isSameAddress(address)) return@withContext true
        val payments = if (canListPayments()) {
            runSuspendCatching { listPayments() }
                .onFailure { Logger.warn("Failed to list Spark payments", it, context = TAG) }
                .getOrNull()
        } else {
            null
        }
        if (payments == null && cache.sparkHistoryUnseededSince != null) return@withContext null
        val (failed, sent) = payments.orEmpty()
            .filter { (it.details as? PaymentDetails.Withdraw)?.destinationAddress.isSameAddress(address) }
            .partition { it.status == PaymentStatus.FAILED }
        val failedTxids = failed.map { (it.details as? PaymentDetails.Withdraw)?.txId }
        sent.isNotEmpty() || cache.sentSparkWithdrawals.any {
            it.address.isSameAddress(address) && it.txid !in failedTxids
        }
    }

    /**
     * Whether [txid] is the sent side of a Spark withdrawal, which LDK never held and so cannot boost. Savings owns the
     * output a withdrawal to it pays, so its receipt, not [isSent], can be boosted.
     */
    suspend fun isWithdrawal(txid: String, isSent: Boolean): Boolean = withContext(bgDispatcher) {
        if (!isSent) return@withContext false
        if (cacheStore.data.first().sentSparkWithdrawals.any { it.txid == txid }) return@withContext true
        if (!_state.value.isReady) return@withContext false
        runSuspendCatching { listPayments() }
            .onFailure { Logger.warn("Failed to list Spark payments for '$txid'", it, context = TAG) }
            .getOrDefault(emptyList())
            .any { (it.details as? PaymentDetails.Withdraw)?.txId == txid }
    }

    /**
     * What became of an attempt to withdraw exactly [amountSats] to [address]: sent once Spark's synced list holds a
     * completed withdrawal to it that is not one of [earlierTxids], unsent once Spark synced and no journaled or
     * pending withdrawal to [address] is still settling, else unknown.
     */
    suspend fun withdrawalOutcome(
        address: String,
        amountSats: ULong,
        earlierTxids: Set<String>,
    ): SparkWithdrawalOutcome = withContext(bgDispatcher) {
        // A withdrawal recorded as sent stays sent, also once Spark's list lacks it after a restart.
        cacheStore.data.first().sentSparkWithdrawals.firstOrNull {
            !it.isPending && it.address.isSameAddress(address) && it.amountSats == amountSats &&
                it.txid !in earlierTxids
        }?.let { return@withContext SparkWithdrawalOutcome.Sent(it.txid) }
        if (!_state.value.hasSynced || walletSends.value.isWithdrawing) {
            return@withContext SparkWithdrawalOutcome.Unknown
        }
        val attempts = listPayments().filter { payment ->
            val withdraw = payment.details as? PaymentDetails.Withdraw ?: return@filter false
            withdraw.destinationAddress.isSameAddress(address) && payment.amount.toLong().toULong() == amountSats &&
                withdraw.txId !in earlierTxids
        }
        // Spark keeps a withdrawal pending until its provider accepts the payout, which can still fail it.
        val txid = attempts.firstOrNull { it.status == PaymentStatus.COMPLETED }
            ?.let { (it.details as PaymentDetails.Withdraw).txId }
        when {
            txid != null -> SparkWithdrawalOutcome.Sent(txid)
            attempts.any { it.status == PaymentStatus.PENDING } -> SparkWithdrawalOutcome.Unknown
            cacheStore.data.first().pendingSparkWithdrawal?.address.isSameAddress(address) ->
                SparkWithdrawalOutcome.Unknown

            else -> SparkWithdrawalOutcome.Unsent
        }
    }

    /**
     * Withdraws exactly [amountSats] to a Paykit [contact]'s on-chain [address] at medium speed and returns the
     * withdrawal's txid. A journal entry written before the send lets the next start settle a withdrawal the app was
     * killed during, from Spark's payment list, and refuses another withdrawal until then. Past [paymentDeadlineAt],
     * it sends nothing.
     */
    suspend fun withdraw(
        address: String,
        amountSats: ULong,
        contact: String?,
        maxDebitSats: ULong? = null,
        tags: List<String> = emptyList(),
        paymentDeadlineAt: Instant? = null,
        recheckBeforeSend: suspend () -> Boolean = { true },
        onBeforeSend: suspend () -> Boolean = { true },
    ): Result<String> =
        withContext(bgDispatcher) {
            runSuspendCatching {
                val walletGeneration = connectionRecovery.currentGeneration()
                ensureNotExiting()
                // Claimed before anything suspends, so a second withdrawal started while this one prepares is refused
                // instead of overwriting its journal.
                val sends = walletSends.value
                if (!sends.isClaimingWithdrawal.compareAndSet(false, true)) throw SparkError.WithdrawalPending()
                var journal: PendingSparkWithdrawal? = null
                var sendReturned = false
                val sent = try {
                    if (cacheStore.data.first().pendingSparkWithdrawal != null) throw SparkError.WithdrawalPending()
                    val prepared = sparkService.prepareSend(address, amountSats)
                    val speed = prepared.withdrawalQuote().speedMedium
                    val debitSats =
                        amountSats.safe() + (speed.userFeeSat.safe() + speed.l1BroadcastFeeSat.safe()).safe()
                    // The user confirmed the leg's debit; a quote that rose since then needs a new confirmation.
                    if (maxDebitSats != null && debitSats > maxDebitSats) throw SparkError.WithdrawalFeeChanged()
                    // A short balance inside the send can follow a transfer it committed, so it is refused up here.
                    if (sparkService.getInfo().balanceSats < debitSats) {
                        throw SparkError.SendRefused("Spark balance can't cover the withdrawal")
                    }
                    val earlierTxids = withdrawalTxidsTo(address)
                    ensureSameWallet(walletGeneration)
                    // The proof onBeforeSend starts has no journal yet, so the attempt reads as in flight from here on
                    // and a reconcile meanwhile never drops that proof as unsent.
                    sends.isWithdrawing = true
                    if (!onBeforeSend()) throw PaymentAbortedBeforeSend()
                    // A quote can expire while the request and its allowance are checked.
                    ensurePaymentDeadline(paymentDeadlineAt)
                    ensureSameWallet(walletGeneration)
                    val opened = PendingSparkWithdrawal(
                        address,
                        amountSats,
                        contact,
                        earlierTxids,
                        tags,
                        startedAt = clock.now().epochSeconds,
                        paymentId = UUID.randomUUID().toString(),
                    )
                    journal = opened
                    cacheStore.update { it.copy(pendingSparkWithdrawal = opened) }
                    // The proof and journal writes suspend, so the authorization is checked again after them.
                    var isAllowed = false
                    try {
                        isAllowed = runSuspendCatching { recheckBeforeSend() }.getOrDefault(false)
                    } finally {
                        // Nothing was sent, so a refusal or a cancel closes the journal at once, and the refusal
                        // reaches the caller even when that write fails.
                        if (!isAllowed) {
                            withContext(NonCancellable) {
                                bestEffort("close the refused Spark withdrawal's journal") { clearJournal(opened) }
                            }
                        }
                    }
                    if (!isAllowed) throw ServiceError.PaymentStoppedAtSubmission()
                    spending {
                        // Saving the journal suspends, so the deadline and an exit that started meanwhile are checked
                        // last, before the send.
                        runCatching {
                            ensurePaymentDeadline(paymentDeadlineAt)
                            ensureNotExiting()
                            ensureSameWallet(walletGeneration)
                        }.onFailure {
                            bestEffort("close Spark withdrawal journal") { clearJournal(opened) }
                            throw it
                        }
                        runSuspendCatching { sparkService.send(prepared, opened.paymentId) }
                            .also { sendReturned = true }
                    }
                } finally {
                    if (!sendReturned) endWithdrawalSend(sends)
                    sends.isClaimingWithdrawal.set(false)
                }
                val payment = sent.getOrElse {
                    endWithdrawalSend(sends)
                    // Spark refreshes an expiring quote and checks its fee against the prepared one before it
                    // withdraws, so a fee rise left nothing.
                    if (it.isWithdrawalFeeRise()) {
                        bestEffort("close Spark withdrawal journal") { clearJournal(journal) }
                        throw SparkError.SendRefused("Spark's withdrawal fee rose past its quote", it)
                    }
                    // Spark's synced list settles the journal: a listed withdrawal records, an unlisted one drops. A
                    // sync that never reached Spark still returns, so only one done after the failure drops it. A short
                    // balance settles this way too, as Spark selects leaves again after an operator error, so it can
                    // follow a transfer this send committed.
                    val failedAt = clock.now().epochSeconds.toULong()
                    runSuspendCatching { sparkService.syncWallet() }
                        .onSuccess { syncActivities(settleJournal = hasSyncedSince(failedAt)) }
                    throw it
                }
                Logger.info("Sent Spark withdrawal '${payment.id}' with status '${payment.status}'", context = TAG)
                // The withdrawal stays in flight until it is recorded, so a sync with an older list can't drop it.
                try {
                    recordActivity(payment, walletGeneration)
                } finally {
                    endWithdrawalSend(sends)
                }
                runSuspendCatching { refresh() }.onFailure {
                    Logger.warn("Failed to refresh Spark after withdrawal '${payment.id}'", it, context = TAG)
                }
                // A failed withdrawal paid nothing: its journal closed as recorded, so the caller sees it unsent and
                // releases the proof, private list and allowance attempt instead of showing success.
                if (payment.status == PaymentStatus.FAILED) throw SparkError.WithdrawalNotSent()
                // One still pending can fail until its provider accepts the payout, so its outcome stays unknown, on
                // the pending screen, until its journal settles.
                if (payment.status != PaymentStatus.COMPLETED) throw SparkError.WithdrawalNotCompleted()
                (payment.details as? PaymentDetails.Withdraw)?.txId ?: payment.id
            }.onFailure {
                Logger.error("Failed to withdraw to a Paykit contact with Spark", it, context = TAG)
            }
        }

    /**
     * Whether Spending can pay USDT addresses now: cross-chain sends are on, and Spark is usable and holds sats, all
     * of which a USDT payment can spend.
     */
    fun canPayUsdt(): Boolean =
        sparkService.isCrossChainEnabled && _state.value.isUsable && _state.value.spendingSats > 0uL

    /** Orchestra's route that pays [recipient] on [destination] from Spending, or null when none does. */
    suspend fun usdtRoute(recipient: String, destination: UsdtDestination): Result<CrossChainRoutePair?> =
        withContext(bgDispatcher) {
            runSuspendCatching {
                if (!sparkService.isCrossChainEnabled) return@runSuspendCatching null
                val details = (sparkService.parse(recipient) as? InputType.CrossChainAddress)?.v1
                    ?: return@runSuspendCatching null
                sparkService.crossChainRoutes(details).usdtRoute(destination)
            }
        }

    /**
     * Quotes paying [amountSats] from Spending to [recipient] over [route], for [usdtAmount] typed in USDT. The fees
     * are taken from [amountSats], so the payment never spends more than it: left to the SDK, a typed amount would
     * raise the deposit by Orchestra's fee.
     */
    suspend fun quoteUsdt(
        recipient: String,
        destination: UsdtDestination,
        route: CrossChainRoutePair,
        usdtAmount: ULong,
        amountSats: ULong,
        isMaximum: Boolean = false,
    ): Result<UsdtSpendingQuote> = withContext(bgDispatcher) {
        runSuspendCatching {
            val walletGeneration = connectionRecovery.currentGeneration()
            ensureNotExiting()
            val prepared = runSuspendCatching {
                sparkService.prepareCrossChain(recipient, route, amountSats, FeePolicy.FEES_INCLUDED)
            }
                .getOrElse { throw it.toUsdtSpendingError() }
            // An exit can have started during the quote.
            ensureNotExiting()
            ensureSameWallet(walletGeneration)
            val quote = prepared.toUsdtSpendingQuote(recipient, destination, usdtAmount, isMaximum)
            quote.copy(walletGeneration = walletGeneration).also {
                // A quote that takes more than asked, fees included, isn't what the user reviewed.
                if (it.debitSats > amountSats) throw UsdtSpendingError.RouteUnavailable()
            }
        }
    }

    /**
     * Pays [quote] once. A journal entry written before the send lets a later sync or send find a payment the app was
     * killed during, and refuses another send until then. The journal's id is the deposit's Spark id, so when the send
     * call fails, Spark's list is read first: a listed payment counts as submitted. Once the journal is written, the
     * send runs to its end even when the caller leaves, since a cancelled SDK call can stop between the deposit and
     * Orchestra's details.
     */
    suspend fun sendUsdt(quote: UsdtSpendingQuote): Result<UsdtSpendingPayment> = withContext(bgDispatcher) {
        runSuspendCatching {
            val walletGeneration = quote.walletGeneration ?: connectionRecovery.currentGeneration()
            ensureSameWallet(walletGeneration)
            ensureNotExiting()
            val nowSecs = clock.now().epochSeconds.toULong()
            quote.expiresAt?.let { if (it <= nowSecs) throw UsdtSpendingError.QuoteExpired() }
            val isSendingUsdt = walletSends.value.isSendingUsdt
            if (!isSendingUsdt.compareAndSet(false, true)) throw UsdtSpendingError.Pending()
            try {
                usdtSendHold(quote.recipient)?.let { throw it }
                // A caller that left before the journal is written sends nothing.
                currentCoroutineContext().ensureActive()
                withContext(NonCancellable) { sendJournaledUsdt(quote, walletGeneration) }
            } finally {
                isSendingUsdt.set(false)
            }
        }.onFailure {
            Logger.error("Failed to send USDT from Spending", it, context = TAG)
        }
    }

    private suspend fun sendJournaledUsdt(quote: UsdtSpendingQuote, walletGeneration: Long?): UsdtSpendingPayment {
        ensureSameWallet(walletGeneration)
        val journal = PendingUsdtSpendingSend(
            quoteId = quote.id,
            recipient = quote.recipient,
            debitSats = quote.debitSats,
            startedAt = clock.now().epochSeconds,
            transferId = UUID.randomUUID().toString(),
            invoice = usdtPaymentUri(quote.recipient, quote.destination),
        )
        cacheStore.update { it.copy(pendingUsdtSpendingSend = journal) }
        val sent = spending {
            runSuspendCatching {
                ensureNotExiting()
                ensureSameWallet(walletGeneration)
                sparkService.send(quote.prepared, idempotencyKey = journal.transferId)
            }
        }
        val payment = sent.getOrElse { error ->
            if (error.isRefusedBeforeSend()) {
                clearUsdtSendJournal(journal)
                throw error.toUsdtSpendingError()
            }
            // Unlisted, it may still have gone out: its journal stays, and no payment to this recipient,
            // from Spending or USDT, goes out until it settles.
            val listed = findUsdtSend(journal)
            listed.getOrNull()?.also {
                Logger.warn("Found USDT send '${it.id}' after its send call failed", error, context = TAG)
            } ?: run {
                // Spark checks the quote's expiry before the deposit, with this device's clock.
                if (listed.isSuccess && error.isExpiredQuote(quote)) {
                    clearUsdtSendJournal(journal)
                    throw UsdtSpendingError.QuoteExpired()
                }
                throw UsdtSpendingError.Pending(error)
            }
        }
        Logger.info("Sent USDT from Spending as '${payment.id}' with status '${payment.status}'", context = TAG)
        // The journal stays until the screen shows the outcome (finishUsdtSend), so a kill before that settles it later
        // with the retry hold.
        recordJournaledUsdtSend(payment, journal, walletGeneration)
        runSuspendCatching { refresh() }.onFailure {
            Logger.warn("Failed to refresh Spark after USDT send '${payment.id}'", it, context = TAG)
        }
        return payment.toUsdtSpendingPayment()
    }

    private fun Throwable.isExpiredQuote(quote: UsdtSpendingQuote): Boolean = this is SdkException.InvalidInput &&
        quote.expiresAt?.let { clock.now().epochSeconds.toULong() >= it } == true

    /**
     * Whether a payment from Spending to a USDT address is sending, or sent with an outcome still unknown, settling its
     * journal first. Any other USDT payment waits for it, so an unknown outcome is never paid twice.
     */
    suspend fun hasOpenUsdtSend(recipient: String): Boolean = heldUsdtSend(recipient) != null

    /** Why a payment to [recipient] waits, as in [hasOpenUsdtSend], or null when it can go. */
    suspend fun heldUsdtSend(recipient: String): UsdtSpendingError? = withContext(bgDispatcher) {
        val isSendingUsdt = walletSends.value.isSendingUsdt
        if (!isSendingUsdt.compareAndSet(false, true)) return@withContext UsdtSpendingError.Pending()
        try {
            usdtSendHold(recipient)
        } finally {
            isSendingUsdt.set(false)
        }
    }

    /**
     * Whether a payment to [recipient] waits: the journaled send's outcome is unknown, or it turned out sent to
     * [recipient] since the last payment, which then waits once so the user sees it before paying again.
     */
    private suspend fun usdtSendHold(recipient: String): UsdtSpendingError? {
        if (settleUsdtSendJournal()) return UsdtSpendingError.Pending()
        val key = recipient.lowercase()
        if (key !in cacheStore.data.first().heldUsdtSends) return null
        var isHeld = false
        cacheStore.update {
            isHeld = key in it.heldUsdtSends
            if (isHeld) it.copy(heldUsdtSends = it.heldUsdtSends - key) else it
        }
        return if (isHeld) UsdtSpendingError.SentEarlier() else null
    }

    /**
     * Called once the screen shows the outcome of the send [paymentId] to [recipient]: closes its journal when its row
     * is saved and final, else marks the outcome seen, so its later settle holds nothing. A settle that closed the
     * journal meanwhile held the recipient for this send, which this releases; a later send's hold on it stays.
     */
    suspend fun finishUsdtSend(paymentId: String, recipient: String) = withContext(bgDispatcher + NonCancellable) {
        runSuspendCatching {
            val walletGeneration = connectionRecovery.currentGeneration()
            val journal = cacheStore.data.first().pendingUsdtSpendingSend
            if (journal != null && journal.transferId == paymentId) {
                val payment = runSuspendCatching { sparkService.getPayment(paymentId) }.getOrNull()
                val isFinal = payment != null && recordJournaledUsdtSend(payment, journal, walletGeneration) &&
                    payment.isRecordedFinal()
                // Checked in the write: a settle meanwhile may have closed the journal, holding the recipient.
                var isOpen = false
                cacheStore.update {
                    isOpen = it.pendingUsdtSpendingSend == journal
                    when {
                        !isOpen -> it
                        isFinal -> it.copy(pendingUsdtSpendingSend = null)
                        else -> it.copy(pendingUsdtSpendingSend = journal.copy(isOutcomeSeen = true))
                    }
                }
                if (isOpen) return@runSuspendCatching
            }
            // Only the hold this send set: a later send to the same recipient may hold it since.
            val key = recipient.lowercase()
            cacheStore.update {
                if (it.heldUsdtSends[key] == paymentId) it.copy(heldUsdtSends = it.heldUsdtSends - key) else it
            }
        }.onFailure { Logger.warn("Failed to finish the USDT send '$paymentId'", it, context = TAG) }
        Unit
    }

    /** Spark's payment [id] to a USDT address, read again, as when one of its events was missed. */
    suspend fun usdtSpendingPayment(id: String): Result<UsdtSpendingPayment> = withContext(bgDispatcher) {
        runSuspendCatching {
            val walletGeneration = connectionRecovery.currentGeneration()
            val payment = sparkService.getPayment(id)
            recordActivity(payment, walletGeneration)
            payment.toUsdtSpendingPayment()
        }
    }

    /** The cross-chain record of Spark's payment [id], or null when it paid no USDT address. */
    suspend fun crossChainTransfer(id: String): Result<CrossChainTransferRecord?> = withContext(bgDispatcher) {
        runSuspendCatching {
            sparkService.getPayment(id).orchestraInfo()?.toCrossChainTransfer(sparkIdentity())
        }
    }

    /**
     * Settles the open USDT send journal: a send Spark lists is recorded, and one it doesn't list, in a list read after
     * a sync that started once [UNLISTED_WITHDRAWAL_GRACE] had passed since the send started, never went out. Returns
     * whether a journal is still open.
     */
    private suspend fun settleUsdtSendJournal(): Boolean {
        val walletGeneration = connectionRecovery.currentGeneration()
        val journal = cacheStore.data.first().pendingUsdtSpendingSend ?: return false
        // The sync is checked before the list is read, so a sync ending between the two never drops a listed send, and
        // only a sync started after the grace, when the send call has ended, counts.
        val graceEnd = journal.startedAt + UNLISTED_WITHDRAWAL_GRACE.inWholeSeconds
        val isSynced = clock.now().epochSeconds >= graceEnd && hasSyncedSince(graceEnd.toULong())
        val payment = findUsdtSend(journal).getOrElse { return true }
        if (payment != null) {
            if (!recordJournaledUsdtSend(payment, journal, walletGeneration) || !payment.isRecordedFinal()) return true
            // Held in the same write that clears the journal, so a payment checking in between or a relaunch is held
            // either way. A send that failed or was refunded paid no one, so it holds nothing.
            val paid = payment.status != PaymentStatus.FAILED && payment.orchestraInfo()?.status !in setOf(
                ConversionStatus.FAILED,
                ConversionStatus.REFUNDED,
            )
            // A failed write leaves the journal open, which holds every payment until the next settle.
            return !clearUsdtSendJournal(journal, holdRecipient = paid && !journal.isOutcomeSeen)
        }
        if (!isSynced) return true
        Logger.warn("Dropped USDT send '${journal.quoteId}' that Spark never listed", context = TAG)
        clearUsdtSendJournal(journal)
        return false
    }

    /** The send of [journal] in Spark's list, null when unlisted, or a failure when the list can't be read. */
    private suspend fun findUsdtSend(journal: PendingUsdtSpendingSend): Result<Payment?> =
        runSuspendCatching { listPayments() }
            .onFailure {
                Logger.warn("Failed to list Spark payments for USDT send '${journal.quoteId}'", it, context = TAG)
            }
            .map { payments -> payments.firstOrNull { journal.matches(it) } }

    /** Closes [journal], holding the next payment to its recipient once with [holdRecipient]; false when it failed. */
    private suspend fun clearUsdtSendJournal(
        journal: PendingUsdtSpendingSend,
        holdRecipient: Boolean = false,
    ): Boolean =
        runSuspendCatching {
            cacheStore.update {
                val current = it.pendingUsdtSpendingSend
                when {
                    current == journal && holdRecipient -> it.copy(
                        pendingUsdtSpendingSend = null,
                        // A journal with no transfer id is never finished by id, so its hold ends only on a refusal.
                        heldUsdtSends = it.heldUsdtSends +
                            (journal.recipient.lowercase() to journal.transferId.orEmpty()),
                    )
                    // The screen showed the outcome meanwhile (finishUsdtSend), so it closes without a hold.
                    current == journal || current == journal.copy(isOutcomeSeen = true) ->
                        it.copy(pendingUsdtSpendingSend = null)
                    else -> it
                }
            }
        }.onFailure { Logger.warn("Failed to close the USDT send journal", it, context = TAG) }.isSuccess

    /** This wallet's Spark identity key, which a cross-chain record keeps; null when Spark can't read it. */
    private suspend fun sparkIdentity(): String? = runSuspendCatching { sparkService.getInfo().identityPubkey }
        .onFailure { Logger.warn("Failed to read the Spark identity", it, context = TAG) }
        .getOrNull()

    private suspend fun Payment.toUsdtSpendingPayment() = UsdtSpendingPayment(
        id = id,
        isFailed = status == PaymentStatus.FAILED,
        transfer = orchestraInfo()?.toCrossChainTransfer(sparkIdentity()),
    )

    /**
     * Records the send of [journal] as its activity: from Orchestra's details when Spark has them, else from the
     * journal, as when the app was killed before Spark stored them.
     */
    private suspend fun recordJournaledUsdtSend(
        payment: Payment,
        journal: PendingUsdtSpendingSend,
        walletGeneration: Long?,
    ): Boolean {
        if (payment.orchestraInfo() != null) return recordActivity(payment, walletGeneration)
        // Spark has no Orchestra details for it, as when the app stopped between the deposit and their write, and
        // nothing else keeps its quote, so the log does, to trace its order.
        Logger.warn(
            "Found no Orchestra order for USDT send '${payment.id}', quote '${journal.quoteId}'",
            context = TAG,
        )
        return usdtRowMutex.withLock {
            val stored = activityRepo.get().getActivity(payment.id).getOrElse { return false }
            val existing = (stored as? Activity.Lightning)?.v1
            // A row Orchestra's details already settled never changes back to this older view.
            if (existing != null && existing.status != PaymentState.PENDING) return true
            val activity = usdtSpendingActivity(
                payment,
                transfer = null,
                existing = existing,
                invoice = journal.invoice ?: "ethereum:${journal.recipient}",
            )
            if (!connectionRecovery.isCurrentGeneration(walletGeneration)) return false
            activityRepo.get().upsertActivity(Activity.Lightning(activity)).isSavedOrDeleted()
        }
    }

    /**
     * Whether this payment's row needs no journal to stay current: Orchestra's details keep it current, while a row
     * from the journal is never written again once the journal closes, so it waits for Spark's transfer to settle and
     * then stays pending, as nothing tells its delivery.
     */
    private fun Payment.isRecordedFinal(): Boolean = orchestraInfo() != null || status != PaymentStatus.PENDING

    /** Records [payment] to a USDT address as a sent Lightning activity in Spending, and reports its update. */
    private suspend fun recordUsdtSend(
        payment: Payment,
        info: ConversionInfo.Orchestra,
        walletGeneration: Long?,
    ): Boolean {
        val transfer = info.toCrossChainTransfer(sparkIdentity())
        // Under the lock both USDT row writers share, so a read-then-write never lands over a settled row.
        val saved = usdtRowMutex.withLock {
            // A failed read would drop the stored contact and seen time, so the write waits for the next refresh.
            val stored = activityRepo.get().getActivity(payment.id).getOrElse {
                unsavedPayments.add(payment.id)
                return false
            }
            val existing = (stored as? Activity.Lightning)?.v1
            val activity = usdtSpendingActivity(payment, transfer, existing)
            // An older pending view never writes a settled row back to pending.
            val isSettled = existing != null && existing.status != PaymentState.PENDING
            if (isSettled && activity.status == PaymentState.PENDING) {
                unsavedPayments.remove(payment.id)
                return true
            }
            if (!connectionRecovery.isCurrentGeneration(walletGeneration)) return false
            val saved = activityRepo.get().upsertActivity(Activity.Lightning(activity)).isSavedOrDeleted()
            if (saved) unsavedPayments.remove(payment.id) else unsavedPayments.add(payment.id)
            saved
        }
        _usdtSpendingPayments.emit(UsdtSpendingPayment(payment.id, payment.status == PaymentStatus.FAILED, transfer))
        return saved
    }

    /**
     * Lists a deposit the app just broadcast as pending right away, then syncs so Spark sees it sooner than its
     * minute-long background sync; Spark's own deposit state replaces it once listed.
     */
    fun onDepositBroadcast(txid: String, amountSats: ULong, walletId: String? = null) {
        broadcastDeposits[txid] = amountSats
        // A recovered funding the transfer screen already follows keeps its ceiling and claim.
        sentDeposits.compute(txid) { _, sent ->
            sent?.copy(amountSats = amountSats)
                ?: SparkSentDeposit(amountSats, sentAt = clock.now().epochSeconds, walletId = walletId)
        }
        saveSentDeposits()
        _state.update { it.withBroadcastDeposits() }
        scope.launch {
            runSuspendCatching {
                sparkService.syncWallet()
                refresh()
            }.onFailure { Logger.warn("Failed to sync Spark after deposit '$txid'", it, context = TAG) }
        }
    }

    private fun SparkState.withBroadcastDeposits(): SparkState {
        val known = deposits.map { it.txid }.toSet()
        val local = broadcastDeposits.filterKeys { it !in known }
            .map { (txid, amount) ->
                SparkDeposit(txid = txid, amountSats = amount, isClaimed = false, isListed = false)
            }
        if (local.isEmpty()) return this
        val all = local + deposits
        return copy(
            deposits = all.toImmutableList(),
            pendingDepositSats = all.filterNot { it.isClaimed }.sumOf { it.amountSats },
        )
    }

    /**
     * The exit data backup, or null until Spark has connected and synced once, since an export taken before its
     * first sync can miss what the wallet holds, or while imported exit data still awaits operator reconciliation.
     * Also null while an emergency exit runs: the operators stop reporting the leaves it moves, so the backup from
     * before it is kept.
     */
    suspend fun exitBackup(): Result<SparkExitBackupV1?> = withContext(bgDispatcher) {
        runSuspendCatching {
            val walletGeneration = connectionRecovery.currentGeneration()
            val network = sparkService.networkName ?: return@runSuspendCatching null
            if (!canExportExitBackup(network, walletGeneration)) return@runSuspendCatching null
            if (unreconciledExitImport.get() != null && !reconcileImportedExitState()) {
                return@runSuspendCatching null
            }
            val importGenBefore = exitImportBatch.get().generation
            if (!canExportExitBackup(network, walletGeneration) || unreconciledExitImport.get() != null) {
                return@runSuspendCatching null
            }
            val exitState = sparkService.exportExitState()
            if (exitImportBatch.get().generation != importGenBefore ||
                !canExportExitBackup(network, walletGeneration) ||
                unreconciledExitImport.get() != null
            ) {
                return@runSuspendCatching null
            }
            SparkExitBackupV1(createdAt = nowMillis(), network = network, exitState = exitState)
        }
    }

    private fun canExportExitBackup(network: String, walletGeneration: Long?): Boolean {
        if (!connectionRecovery.isCurrentGeneration(walletGeneration)) return false
        if (exitImportBatch.get().inFlight > 0) return false
        if (!sparkService.isConnected || sparkService.networkName != network || !_state.value.hasSynced) return false
        if (_state.value.isExiting || exitStore(walletIndex).isActive()) {
            Logger.info("Skipped the Spark exit data backup while an exit runs", context = TAG)
            return false
        }
        return true
    }

    /**
     * Merges the exit data backup already stored, [remote], or none, into Spark before the first upload replaces it,
     * so that upload holds everything the stored one did. Spark must be connected. Imported leaves can include leaves
     * already spent on the operators, so a non-empty import is reconciled with a wallet sync before export.
     */
    suspend fun mergeRemoteExitBackup(remote: SparkExitBackupV1?): Result<Unit> = withContext(bgDispatcher) {
        runSuspendCatching {
            val walletGeneration = connectionRecovery.currentGeneration()
            if (remote != null && remote.network == sparkService.networkName) {
                val merged = runSuspendCatching {
                    importExitStateTracked(walletGeneration) { sparkService.importExitState(remote.exitState) }
                }.getOrElse {
                    // Spark checks the version and parses the payload without the operators, so this one never passes.
                    throw if (it is SdkException.InvalidInput) SparkError.ExitStateUnimportable(it) else it
                }
                Logger.info("Merged stored Spark exit data: '${merged.importedLeaves}' leaves", context = TAG)
            }
            if (!connectionRecovery.isCurrentGeneration(walletGeneration)) return@runSuspendCatching
            hasMergedRemoteExitState = true
            if (unreconciledExitImport.get() != null && !reconcileImportedExitState()) {
                throw SparkExitBackupDeferred()
            }
        }
    }

    /**
     * Stops merging stored exit data Spark can never import, which the caller kept apart, so the next upload replaces
     * it. A staged restore is dropped only when it holds that same [exitState]; other staged data still imports.
     */
    suspend fun skipUnimportableRemoteExitState(exitState: String?) {
        if (exitState != null) deleteStagedExitState(exitState)
        hasMergedRemoteExitState = true
    }

    /** Tries the import of restored exit data again while connected, and says what became of it. */
    suspend fun importStagedExitState(): StagedExitImport = withContext(bgDispatcher) {
        val file = File(Env.sparkExitRestorePath(walletIndex))
        if (!file.exists()) return@withContext StagedExitImport.NothingStaged
        val network = sparkService.networkName
        if (!sparkService.isConnected || network == null) return@withContext StagedExitImport.Pending
        val staged = file.readText()
        importRestoredExitState(walletIndex).fold(
            onSuccess = {
                if (unreconciledExitImport.get() != null && !reconcileImportedExitState()) {
                    StagedExitImport.Pending
                } else {
                    StagedExitImport.Imported
                }
            },
            onFailure = {
                if (it is SdkException.InvalidInput) {
                    StagedExitImport.Rejected(staged, network)
                } else {
                    StagedExitImport.Pending
                }
            },
        )
    }

    /**
     * Drops restored exit data Spark rejected, once the backup set a copy of it aside, unless newer data came. The
     * stored backup is merged again before the next upload, as that copy may be older than it.
     */
    suspend fun discardStagedExitState(exitState: String) {
        hasMergedRemoteExitState = false
        deleteStagedExitState(exitState)
    }

    /** Deletes staged exit data that still holds [exitState], under the lock staging and import take. */
    private suspend fun deleteStagedExitState(exitState: String) = exitImportMutex.withLock {
        val staged = File(Env.sparkExitRestorePath(walletIndex))
        if (staged.exists() && staged.readText() == exitState) staged.delete()
    }

    /**
     * Puts a restored exit data backup back: at once while Spark is connected, otherwise right after it connects,
     * before it is used, so a restored wallet can exit on-chain even while the Spark operators are unreachable. The
     * wallet's start waits for the restore, so the restore connects Spark itself and fails when Spark can't import the
     * data; one that can't connect keeps the data staged for Spark's start.
     */
    suspend fun restoreExitBackup(backup: SparkExitBackupV1, walletIndex: Int): Result<Unit> =
        withContext(bgDispatcher) {
            runSuspendCatching {
                if (backup.network != sparkService.networkName) {
                    Logger.warn("Skipped Spark exit data from network '${backup.network}'", context = TAG)
                    return@runSuspendCatching
                }
                exitImportMutex.withLock { File(Env.sparkExitRestorePath(walletIndex)).writeText(backup.exitState) }
                if (sparkService.isSupported && !sparkService.isConnected) connectForRestore(walletIndex)
                if (sparkService.isConnected) importRestoredExitState(walletIndex).getOrThrow()
            }
        }

    /** Collects Spark's events once and returns once subscribed, so no event of a connect made after it is lost. */
    private suspend fun collectEvents() {
        if (isCollectingEvents.compareAndSet(false, true)) {
            scope.launch {
                sparkService.events.onSubscription { eventsSubscribed.complete(Unit) }.collect {
                    if (connectionRecovery.isCurrentGeneration(it.walletGeneration)) {
                        onSdkEvent(it.event, it.walletGeneration)
                    }
                }
            }
        }
        eventsSubscribed.await()
    }

    private suspend fun connectForRestore(walletIndex: Int) {
        noticeWallet = SparkExitMath.walletKey(Env.network, walletIndex)
        // Spark's listener drops events no one collects, and the wallet's start collects them only after the restore.
        // The sends held before the restore are taken back first, so its events settle them.
        restoreUncertainSends()
        collectEvents()
        runSuspendCatching { sparkService.connect(walletIndex, exitStore(walletIndex).isActive()) }
            .onSuccess { if (it) _exitStateGeneration.update { generation -> generation + 1 } }
            .onFailure { Logger.warn("Failed to connect Spark to import restored exit data", it, context = TAG) }
    }

    private suspend fun importRestoredExitState(walletIndex: Int): Result<Unit> = exitImportMutex.withLock {
        val file = File(Env.sparkExitRestorePath(walletIndex))
        if (!file.exists()) return@withLock Result.success(Unit)
        val walletGeneration = connectionRecovery.currentGeneration()
        runSuspendCatching {
            val exitState = file.readText()
            importExitStateTracked(walletGeneration) { sparkService.importExitState(exitState) }
        }
            .onSuccess {
                file.delete()
                Logger.info(
                    "Imported Spark exit data: '${it.importedLeaves}' leaves, '${it.skippedForeignLeaves}' foreign, " +
                        "'${it.skippedConflictingLeaves}' conflicting, '${it.skippedChains}' already held",
                    context = TAG,
                )
            }
            .onFailure { Logger.error("Failed to import Spark exit data", it, context = TAG) }
            .map {}
    }

    private suspend fun importExitStateTracked(
        walletGeneration: Long?,
        import: suspend () -> ImportUnilateralExitStateResponse,
    ): ImportUnilateralExitStateResponse {
        exitImportBatch.updateAndGet {
            ImportBatchState(
                inFlight = it.inFlight + 1,
                batchUnclean = if (it.inFlight == 0) false else it.batchUnclean,
                generation = it.generation + 1,
                uncleanGeneration = it.uncleanGeneration,
                cleanZeroLeafGeneration = it.cleanZeroLeafGeneration,
                overlappedCredit = if (it.inFlight == 0) null else it.overlappedCredit,
            )
        }
        var isCleanNoOp = false
        return try {
            import().also {
                if (it.importedLeaves > 0u) {
                    noteUnreconciledExitImport(walletGeneration)
                } else {
                    isCleanNoOp = true
                }
            }
        } catch (e: SdkException.InvalidInput) {
            isCleanNoOp = true
            throw e
        } catch (e: SparkError.NotConnected) {
            isCleanNoOp = true
            throw e
        } catch (t: Throwable) {
            noteUnreconciledExitImport(walletGeneration)
            throw t
        } finally {
            val isStaleWallet = !connectionRecovery.isCurrentGeneration(walletGeneration)
            val isUnclean = !isCleanNoOp && !isStaleWallet
            val hasUnreconciled = unreconciledExitImport.get() != null
            var drainedOverlapped: OverlappedImportCredit? = null
            val after = exitImportBatch.updateAndGet {
                val remaining = it.inFlight - 1
                val unclean = it.batchUnclean || isUnclean
                val isCleanZeroLeaf = remaining == 0 && !unclean && !hasUnreconciled
                drainedOverlapped = if (remaining == 0) it.overlappedCredit else null
                ImportBatchState(
                    inFlight = remaining,
                    batchUnclean = unclean,
                    generation = it.generation + 1,
                    uncleanGeneration = if (isUnclean) it.uncleanGeneration + 1 else it.uncleanGeneration,
                    cleanZeroLeafGeneration = if (isCleanZeroLeaf) {
                        it.cleanZeroLeafGeneration + 1
                    } else {
                        it.cleanZeroLeafGeneration
                    },
                    overlappedCredit = if (remaining == 0) null else it.overlappedCredit,
                )
            }
            if (after.inFlight == 0) {
                val currentOverlapped = drainedOverlapped?.takeIf {
                    connectionRecovery.isCurrentGeneration(it.walletGeneration)
                }
                val isCleanZeroLeaf = !after.batchUnclean && !hasUnreconciled && unreconciledExitImport.get() == null
                if (isCleanZeroLeaf) {
                    scheduleRefreshAfterCleanImport(overlappedCredit = currentOverlapped)
                } else {
                    val suppressed = suppressedImportRead.getAndSet(null)
                    val pendingCredit = currentOverlapped ?: suppressed?.takeIf {
                        it.fromCompletedPayment && connectionRecovery.isCurrentGeneration(it.walletGeneration)
                    }?.let { OverlappedImportCredit(it.walletGeneration) }
                    val isPendingCurrent = pendingCredit != null &&
                        connectionRecovery.isCurrentGeneration(pendingCredit.walletGeneration)
                    if (isPendingCurrent) {
                        if (unreconciledExitImport.get() != null) {
                            reconcileImportedExitStateInBackground()
                        } else {
                            // A concurrent earlier import already reconciled while this clean import finished: refresh
                            // without another syncWallet() so the overlapped credit balance is surfaced promptly.
                            scope.launch { refreshStateAfterOverlappedCredit(pendingCredit.walletGeneration) }
                        }
                    }
                }
            }
        }
    }

    private suspend fun refreshStateAfterOverlappedCredit(walletGeneration: Long?) {
        if (!connectionRecovery.isCurrentGeneration(walletGeneration)) return
        val batchBefore = exitImportBatch.get()
        refreshState()
        if (isImportOverlapping(batchBefore) || unreconciledExitImport.get() != null) {
            reconcileImportedExitStateAfterCredit(walletGeneration)
        }
    }

    private fun noteSuppressedImportRead(
        walletGeneration: Long?,
        batchBefore: ImportBatchState,
        fromCompletedPayment: Boolean,
    ) {
        suppressedImportRead.updateAndGet { prev ->
            val preservePayment = prev != null && prev.fromCompletedPayment && prev.walletGeneration == walletGeneration
            SuppressedImportRead(
                walletGeneration = walletGeneration,
                uncleanGenerationBefore = batchBefore.uncleanGeneration,
                fromCompletedPayment = fromCompletedPayment || preservePayment,
            )
        }
        val batch = exitImportBatch.get()
        if (batch.inFlight == 0 &&
            batch.cleanZeroLeafGeneration != batchBefore.cleanZeroLeafGeneration &&
            !batch.batchUnclean &&
            batch.uncleanGeneration == batchBefore.uncleanGeneration &&
            unreconciledExitImport.get() == null
        ) {
            scheduleRefreshAfterCleanImport()
        }
    }

    private fun scheduleRefreshAfterCleanImport(overlappedCredit: OverlappedImportCredit? = null) {
        val suppressed = suppressedImportRead.getAndSet(null)
            ?.takeIf { connectionRecovery.isCurrentGeneration(it.walletGeneration) }
        val walletGeneration = when {
            suppressed != null -> suppressed.walletGeneration
            overlappedCredit != null -> overlappedCredit.walletGeneration
            else -> return
        }
        val uncleanGenerationBefore = suppressed?.uncleanGenerationBefore ?: exitImportBatch.get().uncleanGeneration
        val fromCompletedPayment = suppressed?.fromCompletedPayment == true || overlappedCredit != null
        if (!isCleanImportRefreshAllowed(walletGeneration, uncleanGenerationBefore)) {
            if (fromCompletedPayment) reconcileImportedExitStateAfterCredit(walletGeneration)
            return
        }
        scope.launch {
            refreshStateIfCleanImport(walletGeneration, uncleanGenerationBefore, fromCompletedPayment)
        }
    }

    private suspend fun refreshStateIfCleanImport(
        walletGeneration: Long?,
        uncleanGenerationBefore: Long,
        fromCompletedPayment: Boolean,
    ) {
        if (!isCleanImportRefreshAllowed(walletGeneration, uncleanGenerationBefore)) {
            if (fromCompletedPayment) reconcileImportedExitStateAfterCredit(walletGeneration)
            return
        }
        withContext(bgDispatcher) {
            runSuspendCatching {
                refreshMutex.withLock {
                    val batch = exitImportBatch.get()
                    if (!isCleanImportRefreshAllowed(walletGeneration, uncleanGenerationBefore, batch)) {
                        if (fromCompletedPayment) reconcileImportedExitStateAfterCredit(walletGeneration)
                        return@withLock
                    }
                    if (batch.inFlight > 0) {
                        noteSuppressedImportRead(walletGeneration, batch, fromCompletedPayment = fromCompletedPayment)
                        if (fromCompletedPayment) reconcileImportedExitStateAfterCredit(walletGeneration)
                        return@withLock
                    }
                    val read = runSuspendCatching {
                        readState(walletGeneration, fromCompletedPayment, batch)
                    }.onFailure {
                        _state.update { state ->
                            if (!connectionRecovery.isCurrentGeneration(walletGeneration)) return@update state
                            state.copy(isBalanceCurrent = false)
                        }
                    }
                    // Also after a failed read, as only a sync shows a payment that an import got in the way of.
                    if (fromCompletedPayment && (isImportOverlapping(batch) || unreconciledExitImport.get() != null)) {
                        reconcileImportedExitStateAfterCredit(walletGeneration)
                    }
                    read.getOrThrow()
                }
            }.onFailure { Logger.warn("Failed to refresh Spark state", it, context = TAG) }
        }
    }

    private fun isCleanImportBatch(batch: ImportBatchState, uncleanGenerationBefore: Long): Boolean =
        batch.uncleanGeneration == uncleanGenerationBefore &&
            !batch.batchUnclean &&
            unreconciledExitImport.get() == null

    private fun isCleanImportRefreshAllowed(
        walletGeneration: Long?,
        uncleanGenerationBefore: Long,
        batch: ImportBatchState = exitImportBatch.get(),
    ): Boolean = connectionRecovery.isCurrentGeneration(walletGeneration) &&
        sparkService.isConnected &&
        isCleanImportBatch(batch, uncleanGenerationBefore)

    private fun noteUnreconciledExitImport(walletGeneration: Long?) {
        if (!connectionRecovery.isCurrentGeneration(walletGeneration)) return
        val pending = UnreconciledExitImport(clock.now().epochSeconds.toULong(), walletGeneration)
        lastReconciledExitImport.set(null)
        unreconciledExitImport.set(pending)
        if (!connectionRecovery.isCurrentGeneration(walletGeneration)) {
            unreconciledExitImport.compareAndSet(pending, null)
            return
        }
        _state.update {
            if (!connectionRecovery.isCurrentGeneration(walletGeneration)) return@update it
            it.copy(isBalanceCurrent = false)
        }
    }

    private fun recordReconciledExitImport(pending: UnreconciledExitImport) {
        lastReconciledExitImport.set(ReconciledExitImport(pending, clock.now().epochSeconds.toULong()))
    }

    private fun noteLeafSwapActivity() {
        lastLeafSwapActivityAtSecs.accumulateAndGet(clock.now().epochSeconds, ::maxOf)
    }

    private fun hasLeafSwapActivity(optimizationBefore: Long, spendsBefore: Long): Boolean =
        isOptimizing.value || spendsInFlight.value > 0 ||
            optimizationEvents.get() != optimizationBefore || spendStarts.get() != spendsBefore

    private suspend fun hasRecentPersistedOptimization(): Boolean {
        val activityAt = cacheStore.data.first().sparkOptimizationActivityAt ?: return false
        return clock.now() - Instant.fromEpochMilliseconds(activityAt) < COUNTER_SWAP_GRACE
    }

    private suspend fun canClearReconciledExitImport(
        walletGeneration: Long?,
        optimizationBefore: Long,
        spendsBefore: Long,
    ): Boolean = canReconcileImportedExitState(walletGeneration) &&
        !hasLeafSwapActivity(optimizationBefore, spendsBefore) &&
        !hasRecentPersistedOptimization()

    private fun isImportOverlapping(batchBefore: ImportBatchState): Boolean {
        val current = exitImportBatch.get()
        return batchBefore.inFlight > 0 || current.inFlight > 0 || current.generation != batchBefore.generation
    }

    private fun isExitImportUnreconciled(
        suppressedByImport: Boolean,
        unreconciledBefore: UnreconciledExitImport?,
    ): Boolean = suppressedByImport || unreconciledBefore != null || unreconciledExitImport.get() != null

    private fun finishImportReadState(
        walletGeneration: Long?,
        suppressedByImport: Boolean,
        batchBefore: ImportBatchState,
        unreconciledBefore: UnreconciledExitImport?,
        isUnreconciled: Boolean,
        fromCompletedPayment: Boolean,
    ) {
        if (!isUnreconciled) {
            suppressedImportRead.set(null)
            return
        }
        val current = exitImportBatch.get()
        val overlappedUnclean = (batchBefore.inFlight > 0 && batchBefore.batchUnclean) ||
            current.uncleanGeneration != batchBefore.uncleanGeneration ||
            current.batchUnclean
        if (!suppressedByImport ||
            overlappedUnclean ||
            unreconciledBefore != null ||
            unreconciledExitImport.get() != null
        ) {
            return
        }
        noteSuppressedImportRead(walletGeneration, batchBefore, fromCompletedPayment)
    }

    private fun canReconcileImportedExitState(walletGeneration: Long?): Boolean =
        sparkService.isConnected &&
            connectionRecovery.isCurrentGeneration(walletGeneration) &&
            !_state.value.isExiting &&
            !exitStore(walletIndex).isActive()

    /**
     * Reconciles imported exit leaves against the Spark operators so spent leaves cannot remain in local storage,
     * inflate the displayed balance on the next payment, or be re-exported to backup storage. A single
     * [EXIT_IMPORT_SYNC_TIMEOUT] bounds mutex wait, idle wait, and operator sync outside [refreshMutex], so slow
     * operators never block wallet startup, payments, or other backup categories.
     */
    private suspend fun reconcileImportedExitState(
        signalExitBackup: Boolean = false,
        onLockAcquired: () -> Unit = {},
    ): Boolean {
        val walletGeneration = connectionRecovery.currentGeneration()
        val outcome = withTimeoutOrNull(EXIT_IMPORT_SYNC_TIMEOUT) {
            exitReconcileMutex.withLock {
                onLockAcquired()
                reconcileImportedExitStateLocked(walletGeneration)
            }
        } ?: run {
            Logger.warn("Timed out reconciling imported Spark exit data", context = TAG)
            ReconcileOutcome.Deferred
        }
        if (outcome == ReconcileOutcome.AlreadyClean) return canReconcileImportedExitState(walletGeneration)
        if (outcome != ReconcileOutcome.Reconciled || !canReconcileImportedExitState(walletGeneration)) return false
        runSuspendCatching { refresh() }.onFailure {
            Logger.warn("Failed to refresh Spark after reconciling imported exit data", it, context = TAG)
        }
        if (signalExitBackup && canReconcileImportedExitState(walletGeneration)) {
            _exitStateGeneration.update { it + 1 }
        }
        return true
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun reconcileImportedExitStateLocked(walletGeneration: Long?): ReconcileOutcome {
        val pending = unreconciledExitImport.get() ?: return ReconcileOutcome.AlreadyClean
        if (!canReconcileImportedExitState(walletGeneration)) return ReconcileOutcome.Deferred
        // Of the wallet there is, so a send that hangs as its wallet is wiped doesn't hold this up for the next one.
        val spends = walletSends.flatMapLatest { it.spendsInFlight }
        combine(isOptimizing, spends) { optimizing, inFlight -> !optimizing && inFlight == 0 }.first { it }
        if (!canReconcileImportedExitState(walletGeneration) || hasRecentPersistedOptimization()) {
            return ReconcileOutcome.Deferred
        }
        // Wait past the import millisecond so SQLite's strict `added_at < refresh_started_at` pruning hits it.
        delay(EXIT_IMPORT_SYNC_GAP)
        val optimizationBefore = optimizationEvents.get()
        val spendsBefore = spendStarts.get()
        val idleBefore = !isOptimizing.value && spendsInFlight.value == 0
        if (!idleBefore || hasRecentPersistedOptimization()) return ReconcileOutcome.Deferred
        if (!canReconcileImportedExitState(walletGeneration) ||
            hasLeafSwapActivity(optimizationBefore, spendsBefore)
        ) {
            return ReconcileOutcome.Deferred
        }
        val synced = runSuspendCatching { sparkService.syncWallet() }
            .onFailure { Logger.warn("Failed to reconcile imported Spark exit data", it, context = TAG) }
            .isSuccess
        if (!synced || !canReconcileImportedExitState(walletGeneration)) return ReconcileOutcome.Deferred
        if (hasLeafSwapActivity(optimizationBefore, spendsBefore) || hasRecentPersistedOptimization()) {
            Logger.info("Deferred Spark exit reconciliation while leaf activity overlapped sync", context = TAG)
            return ReconcileOutcome.Deferred
        }
        if (!keepSync(reconcileUnreconciled = false)) return ReconcileOutcome.Deferred
        if (unreconciledExitImport.compareAndSet(pending, null)) {
            recordReconciledExitImport(pending)
        }
        return if (unreconciledExitImport.get() == null) ReconcileOutcome.Reconciled else ReconcileOutcome.Deferred
    }

    suspend fun refreshState(): Result<Unit> = withContext(bgDispatcher) {
        if (!sparkService.isConnected) return@withContext Result.success(Unit)
        runSuspendCatching { refresh() }.onFailure { Logger.warn("Failed to refresh Spark state", it, context = TAG) }
    }

    private suspend fun refresh(completedPaymentWallet: Long? = null) = refreshMutex.withLock {
        val walletGeneration = connectionRecovery.currentGeneration()
        if (completedPaymentWallet != null && completedPaymentWallet != walletGeneration) return@withLock
        runSuspendCatching { readState(walletGeneration, fromCompletedPayment = completedPaymentWallet != null) }
            .onFailure { _state.update { it.copy(isBalanceCurrent = false) } }
            .getOrThrow()
    }

    private suspend fun readState(
        walletGeneration: Long?,
        fromCompletedPayment: Boolean,
        batchBefore: ImportBatchState = exitImportBatch.get(),
    ) {
        // Looked up first, as a sync that ends during this read may not be in what it reads.
        val hadSynced = _state.value.hasSynced
        val syncBefore = expectedSync.takeIf { it.isOver }
        val unreconciledBefore = unreconciledExitImport.get()
        val info = sparkService.getInfo()
        info.lastSyncError?.let { logSyncError("Failed to sync Spark, balances may be stale", it) }
        val unclaimed = sparkService.listUnclaimedDeposits()
        val payments = listPayments()
        // The balance and the payments have to be of the same moment, and no sync may have failed meanwhile.
        val infoAfter = runSuspendCatching { sparkService.getInfo() }.getOrNull()
        val suppressedByImport = isImportOverlapping(batchBefore)
        val isUnreconciled = isExitImportUnreconciled(suppressedByImport, unreconciledBefore)
        val isBalanceCurrent = !isUnreconciled && syncBefore != null && info.lastSyncError == null &&
            infoAfter?.lastSyncError == null && infoAfter?.balanceSats == info.balanceSats
        bestEffort("keep Spark's withdrawals") { keepWithdrawals(payments, walletGeneration) }
        val claimedPayments = payments
            .filter { it.method == PaymentMethod.DEPOSIT && it.status == PaymentStatus.COMPLETED }
        val claimed = claimedPayments
            .mapNotNull { payment ->
                val deposit = payment.details as? PaymentDetails.Deposit ?: return@mapNotNull null
                SparkDeposit(
                    txid = deposit.txId,
                    amountSats = payment.amount.toLong().toULong(),
                    isClaimed = true,
                    feeSats = payment.fees.toLong().toULong(),
                    claimedAt = payment.timestamp,
                )
            }
        // Spark can still list a deposit it already claimed early as unclaimed, so a claimed one is listed only once.
        // Keyed by output, as one transaction can hold several deposits.
        val claimedOutputs = claimedPayments.mapNotNullTo(mutableSetOf()) { payment ->
            (payment.details as? PaymentDetails.Deposit)?.let { it.txId.lowercase() to it.vout }
        }
        val pendingOutputs = unclaimed.mapTo(mutableSetOf()) { it.txid.lowercase() to it.vout } - claimedOutputs
        val pending = unclaimed
            .filter { (it.txid.lowercase() to it.vout) in pendingOutputs }
            .map { SparkDeposit(txid = it.txid, amountSats = it.amountSats, isClaimed = false) }
        (pending + claimed).forEach { broadcastDeposits.remove(it.txid) }
        dropReplacedSentDeposits(listed = (pending + claimed).mapTo(mutableSetOf()) { it.txid.lowercase() })
        // Spark claimed a deposit that no longer waits, also when it hasn't told of that yet. Its payment can be listed
        // before the balance has it.
        val goneOutputs = unclaimedOutputs - pendingOutputs
        // The open journal's withdrawal pays a contact, also before its send activity is written.
        val journal = cacheStore.data.first().pendingSparkWithdrawal
        val withdrawals = payments.filterNot { journal?.matches(it) == true }.toWithdrawals()
            .map { it to withdrawalActivity(it.txid) }
        // A withdrawal to a Paykit contact is recorded as an on-chain send: it is no Transfer to Savings.
        val transfers = withdrawals.filter { (_, activity) -> activity?.txType != PaymentType.SENT }
            .map { (withdrawal, _) -> withdrawal }.toImmutableList()
        clearWithdrawalMarkers(info.balanceSats, info.lastSyncedAt, info.lastSyncError, isUnreconciled)
        val isStale = withdrawalFailedAtSecs != null || info.lastSyncError != null
        _state.update {
            if (!connectionRecovery.isCurrentGeneration(walletGeneration)) return@update it
            val balanceSats = balanceForState(it, info.balanceSats, isUnreconciled)
            it.copy(
                // A refresh that read an SDK disconnected meanwhile leaves the readiness its reconnect set.
                isReady = sparkService.isConnected || it.isReady,
                hasReadState = it.hasReadState || !isUnreconciled,
                hasReadSinceSync = !isUnreconciled && hadSynced && it.hasSynced,
                isBalanceCurrent = isBalanceCurrent && syncBefore === expectedSync && goneOutputs.isEmpty(),
                balanceSats = balanceSats,
                // An exit moves the balance to savings, so a zero read during one keeps nothing.
                keptBalanceSats = keptBalanceForState(it, balanceSats, isStale),
                pendingDepositSats = pending.sumOf { deposit -> deposit.amountSats },
                deposits = (pending + claimed).toImmutableList(),
                withdrawals = transfers,
                recoverableFundsSats = info.recoverableFundsSats,
            ).withBroadcastDeposits()
        }
        if (!connectionRecovery.isCurrentGeneration(walletGeneration)) return
        val syncedAt = info.lastSyncedAt
        val wallet = noticeWallet
        val current = _state.value
        if (walletGeneration != null && wallet != null && syncedAt != null && isBalanceCurrent &&
            current.isBalanceSettled && current.balanceSats == info.balanceSats
        ) {
            noticeSync.value = NoticeSync(wallet, walletGeneration, syncedAt)
        }
        finishImportReadState(
            walletGeneration = walletGeneration,
            suppressedByImport = suppressedByImport,
            batchBefore = batchBefore,
            unreconciledBefore = unreconciledBefore,
            isUnreconciled = isUnreconciled,
            fromCompletedPayment = fromCompletedPayment,
        )
        unclaimedOutputs = pendingOutputs
        // A sync already waited for can have read the balance before the claim, unless that claim asked for it.
        val isAskedFor = syncBefore == null && expectedSync.claimed.containsAll(goneOutputs)
        if (goneOutputs.isNotEmpty() && !isAskedFor) syncAfterClaim(goneOutputs)
        markClaimedDeposits(claimed)
        recordUnsaved(payments, walletGeneration)
        // Off the refresh, so a slow Electrum server never holds a send that waits for it.
        scope.launch { confirmMinedPayouts(payments, walletGeneration) }
        markTransfers(
            payments,
            marked = withdrawals.filter { (_, activity) -> activity?.isMarked == true }
                .mapTo(mutableSetOf()) { (withdrawal, _) -> withdrawal.txid },
        )
        // After the first refresh that worked, as Spark's list then drops the deposits it claimed meanwhile.
        resumeSentDeposits()
    }

    private fun clearWithdrawalMarkers(
        reportedSats: ULong,
        lastSyncedAt: ULong?,
        lastSyncError: SyncError?,
        isUnreconciled: Boolean,
    ) {
        val syncedAt = lastSyncedAt ?: 0uL
        val failedAt = withdrawalFailedAtSecs
        val hasSyncedSince = failedAt != null && lastSyncError == null && syncedAt > failedAt
        if ((!isUnreconciled && reportedSats > 0uL) || hasSyncedSince) withdrawalFailedAtSecs = null
        val withdrewAllAt = withdrewAllAtSecs
        if (!isUnreconciled && withdrewAllAt != null && reportedSats > 0uL && syncedAt > withdrewAllAt) {
            withdrewAllAtSecs = null
        }
    }

    private fun balanceForState(previous: SparkState, reportedSats: ULong, isUnreconciled: Boolean): ULong =
        if (isUnreconciled && previous.hasReadState) minOf(previous.balanceSats, reportedSats) else reportedSats

    private fun keptBalanceForState(previous: SparkState, balanceSats: ULong, isStale: Boolean): ULong? =
        previous.shownBalanceSats.takeIf { kept ->
            balanceSats == 0uL && isStale && withdrewAllAtSecs == null && kept > 0uL && !previous.isExiting
        }

    /** Records the [payments] whose activity wasn't saved yet, or was saved without its fee. */
    private suspend fun recordUnsaved(payments: List<Payment>, walletGeneration: Long?) {
        // An own failure a write didn't save before a restart is kept in the cache, not in this process's list.
        val unsavedOwnFailures = cacheStore.data.first().sparkUnsavedOwnFailures
        val deciding = payments.decidingRows()
        // A kept failure that another attempt now decides has no row of its own left to save. One not listed yet is
        // kept, as its event can come before the list shows it.
        val decidingIds = deciding.mapTo(mutableSetOf()) { it.id }
        payments.filter { it.id in unsavedOwnFailures && it.id !in decidingIds }
            .forEach { markUnsavedOwnFailure(it.id, isUnsaved = false) }
        deciding
            .filter {
                it.id in unsavedPayments || it.id in unsavedOwnFailures ||
                    (it.id in sendsRecordedWithoutFee && it.fees.toLong() > 0)
            }
            .forEach {
                if (connectionRecovery.isCurrentGeneration(walletGeneration)) recordActivity(it, walletGeneration)
            }
    }

    // A sent deposit Spark doesn't list whose funding a fee bump replaced or the mempool dropped leaves the banner and
    // the pending amount: its activity no longer exists.
    private suspend fun dropReplacedSentDeposits(listed: Set<String>) {
        val replaced = sentDeposits.filter { (txid, sent) ->
            txid.lowercase() !in listed && !doesFundingExist(txid, sent.walletId ?: WalletScope.default)
        }.keys
        if (replaced.isEmpty()) return
        replaced.forEach { txid ->
            Logger.info("Dropped the replaced Spark deposit '$txid'", context = TAG)
            sentDeposits.remove(txid)
            broadcastDeposits.remove(txid)
        }
        saveSentDeposits()
    }

    private suspend fun doesFundingExist(txid: String, walletId: String) =
        runSuspendCatching { activityRepo.get().getOnchainActivityByTxId(txid, walletId) }
            .getOrNull()?.doesExist != false

    /**
     * Spark lists a withdrawal completed once its provider took the payout on, which can be before the payout
     * transaction is broadcast or mined, so a contact withdrawal's sent activity is confirmed only once its payout is
     * in a block. The payout address's unspent outputs show that first; an output missing there, such as one the
     * contact spent before Bitkit saw it mined, is looked up by its transaction instead.
     */
    private suspend fun confirmMinedPayouts(payments: List<Payment>, walletGeneration: Long?) {
        payments.filter { it.status == PaymentStatus.COMPLETED && it.paymentType == SparkPaymentType.SEND }
            .forEach { payment ->
                val withdraw = payment.details as? PaymentDetails.Withdraw ?: return@forEach
                unconfirmedSent(withdraw.txId) ?: return@forEach
                val outputs = runSuspendCatching {
                    coreService.get().onchain.unspentOutputs(
                        address = withdraw.destinationAddress,
                        electrumUrl = settingsStore.data.first().electrumServer,
                        network = Env.network,
                    )
                }.onFailure {
                    Logger.warn("Failed to look up Spark withdrawal payout '${withdraw.txId}'", it, context = TAG)
                }.getOrNull()
                // A failed Electrum lookup falls through to the transaction's status, as a missing output does.
                val payout = outputs?.firstOrNull { it.txid == withdraw.txId && it.vout == withdraw.vout }
                val isMined = payout?.let { it.confirmations > 0u } ?: (payoutChain.isMined(withdraw.txId) == true)
                if (!isMined) return@forEach
                // Read again after the lookups, so a seen time written meanwhile isn't written back over.
                val latest = unconfirmedSent(withdraw.txId) ?: return@forEach
                if (!connectionRecovery.isCurrentGeneration(walletGeneration)) return
                activityRepo.get().upsertActivity(Activity.Onchain(latest.copy(confirmed = true)))
            }
    }

    private suspend fun unconfirmedSent(txid: String) =
        (activityRepo.get().getActivity(txid).getOrNull() as? Activity.Onchain)?.v1
            ?.takeIf { it.txType == PaymentType.SENT && !it.confirmed }

    private fun markClaimedDeposits(claimed: List<SparkDeposit>) {
        val claimedTxids = claimed.map { it.txid.lowercase() }.toSet()
        _depositClaims.update { claims ->
            claims.mapValues { (txid, claim) ->
                if (txid.lowercase() in claimedTxids) SparkDepositClaim.Claimed else claim
            }
        }
        claimJobs.keys.filter { it.lowercase() in claimedTxids }.forEach { claimJobs.remove(it)?.cancel() }
        val settled = sentDeposits.keys.filter { it.lowercase() in claimedTxids }
        if (settled.isEmpty()) return
        settled.forEach { sentDeposits.remove(it) }
        saveSentDeposits()
    }

    private fun List<Payment>.toWithdrawals() = filter { it.status != PaymentStatus.FAILED }
        .mapNotNull { payment ->
            val withdraw = payment.details as? PaymentDetails.Withdraw ?: return@mapNotNull null
            SparkWithdrawal(
                txid = withdraw.txId,
                amountSats = payment.amount.toLong().toULong(),
                feeSats = payment.fees.toLong().toULong(),
            )
        }
        .toImmutableList()

    // By its transaction, as an arrival has the id that the node gave it.
    private suspend fun withdrawalActivity(txid: String): OnchainActivity? =
        runSuspendCatching { activityRepo.get().getOnchainActivityByTxId(txid) }.getOrNull()

    // A withdrawal to a Paykit contact is a send of its own; only an arrival in Savings is a transfer.
    private val OnchainActivity.isMarked: Boolean get() = isTransfer || txType == PaymentType.SENT

    /**
     * Marks the on-chain receive [txid] as a transfer from Spending when it is a Spark withdrawal, so it shows no
     * Received sheet and reads as a transfer in Activity. Returns whether it is one.
     */
    suspend fun markWithdrawalAsTransfer(txid: String): Boolean = withContext(bgDispatcher) {
        val isWithdrawal = txid in withdrawalTxids || _state.value.withdrawals.any { it.txid == txid }
        if (!isWithdrawal) return@withContext false
        val activities = activityRepo.get()
        activities.getOnchainActivityByTxId(txid)?.takeUnless { it.isMarked }?.let {
            activities.updateActivity(it.id, Activity.Onchain(it.copy(isTransfer = true)))
        }
        true
    }

    /**
     * Marks the arrivals of the withdrawals in [payments] as transfers. Those whose txid is in [marked] need no second
     * look. Any other is read again, as its arrival or its payment to a contact can have been recorded meanwhile.
     */
    private suspend fun markTransfers(payments: List<Payment>, marked: Set<String>) {
        val activities = activityRepo.get()
        payments.filter { it.status != PaymentStatus.FAILED }
            .mapNotNull { (it.details as? PaymentDetails.Withdraw)?.txId }
            .filter { it !in marked }
            .forEach { txid ->
                val activity = activities.getOnchainActivityByTxId(txid)?.takeUnless { it.isMarked } ?: return@forEach
                activities.updateActivity(activity.id, Activity.Onchain(activity.copy(isTransfer = true)))
            }
    }

    /**
     * The completion event of a Spark Lightning send that has already settled. A Spark-to-Spark payment settles inside
     * the send call, so its event can fire before the caller starts watching for it. So can the failure of a send that
     * came back while a retry of it was checked.
     */
    suspend fun settledSendEvent(paymentHash: String): Event? = withContext(bgDispatcher) {
        val walletGeneration = connectionRecovery.currentGeneration()
        // Read first: a success is noted before it ends the hold, and a hold that ends while the list is read, which
        // can still show only an earlier try, keeps the send pending.
        val held = sendHold(paymentHash.lowercase())
        // Once its wallet was wiped, what the next one made of the invoice isn't for this caller.
        val told = toldSuccess(paymentHash)
        if (!connectionRecovery.isCurrentGeneration(walletGeneration)) return@withContext null
        told?.let { return@withContext it }
        if (!sparkService.isConnected) return@withContext null
        val payments = runSuspendCatching { listPayments() }
            .onFailure { Logger.warn("Failed to list Spark payments", it, context = TAG) }
            .getOrNull()
        val latest = payments?.latestSend(paymentHash)
        val listed = latest
            // A send in doubt or in Spark's send call is pending until Spark settles it, so a listed failure, which
            // may be an earlier attempt's, settles nothing yet.
            ?.takeUnless { it.status == PaymentStatus.FAILED && isHeldFrom(it, held) }
        val returned = if (payments != null && latest == null) returnedFailure(paymentHash) else null
        // The paired watch may still pay the invoice, whatever became of this phone's sends of it.
        val outcome = (listed?.toNodeEvent() ?: returned)
            ?.takeUnless { it is Event.PaymentFailed && isOpenOnWatch(paymentHash, payments) }
        // Asked again and last, as a retry can go out and be paid while the list is read.
        val event = toldSuccess(paymentHash) ?: outcome
        event.takeIf { connectionRecovery.isCurrentGeneration(walletGeneration) }
    }

    /** The failure of the send of [paymentHash] if it came back and no later one of the invoice is out or in doubt. */
    private suspend fun returnedFailure(paymentHash: String): Event? {
        val key = paymentHash.lowercase()
        // Read first, as the next send is in flight before it takes this away, and held before its call ends.
        val returned = returnedSends[key] ?: return null
        if (sendsInFlight.containsKey(key) || sendHold(key) != null) return null
        if (!connectionRecovery.isCurrentGeneration(returned.walletGeneration)) return null
        return Event.PaymentFailed(paymentHash, paymentHash, PaymentFailureReason.UNEXPECTED_ERROR)
    }

    /**
     * Whether [failure] leaves its send pending: while it is in Spark's send call, whose result settles it, or in doubt
     * and the failure is not the held attempt's own, as told by its payment id. A hold [held] read earlier counts too.
     */
    private suspend fun isHeldFrom(failure: Payment, held: SendHold? = null): Boolean {
        val hash = failure.sendHash()?.lowercase() ?: return false
        if (sendsInFlight.containsKey(hash)) return true
        return listOfNotNull(held, sendHold(hash)).any { it.attemptId != failure.id }
    }

    /** How Spark lists an attempt as failed: with its invoice, or without it, as its transfer came back. */
    private enum class ListedFailure { OWN, RETURNED }

    /**
     * How Spark lists the attempt [attemptId] at [paymentHash] as failed, null unless it does and lists no live or paid
     * attempt at the invoice. One read decides both, so a retry Spark lists meanwhile can't read as either.
     *
     * A transfer that came back before its provider took it is listed without its invoice, so only the attempt's own id
     * tells it, and it isn't failed while the send reads paid. Spark never sends it again, so that is as final as a
     * failure listed with the invoice.
     */
    private suspend fun listedFailure(
        paymentHash: String,
        attemptId: String?,
        listing: List<Payment>?,
    ): ListedFailure? {
        attemptId ?: return null
        val payments = listing ?: runSuspendCatching { listPayments() }.getOrNull() ?: return null
        val decidingStatus = payments.latestSend(paymentHash)?.status
        if (decidingStatus != null && decidingStatus != PaymentStatus.FAILED) return null
        val own = payments.filter { it.id == attemptId }
        if (decidingStatus != null && own.any { it.status == PaymentStatus.FAILED && it.details != null }) {
            return ListedFailure.OWN
        }
        val isReturned = own.singleOrNull()?.isReturnedLightningSend() == true &&
            !sendsInFlight.containsKey(paymentHash.lowercase()) && !isRecordedPaid(paymentHash)
        return ListedFailure.RETURNED.takeIf { isReturned }
    }

    private fun Payment.isReturnedLightningSend(): Boolean =
        paymentType == SparkPaymentType.SEND && method == PaymentMethod.LIGHTNING &&
            status == PaymentStatus.FAILED && details == null

    /**
     * Ends the pending row of a send that came back, which its payment can't, and then its saved hold and hash at once,
     * as either alone would leave its invoice pending after a restart. False when it is paid or its end isn't saved.
     */
    private suspend fun endReturnedSend(paymentHash: String): Boolean {
        val status = activityRepo.get().failPendingLightningSend(paymentHash).getOrElse { return false }
        if (status == PaymentState.SUCCEEDED || isToldPaid(paymentHash)) return false
        return runSuspendCatching {
            cacheStore.dropSparkUnsentSend(paymentHash, restoresAttempt = false, previous = null)
        }.onFailure {
            Logger.warn("Failed to end the returned Spark send '$paymentHash'", it, context = TAG)
        }.isSuccess
    }

    /**
     * False while Spark is supported but not connected or not yet synced, since its payment list is read from local
     * storage that a restored wallet fills only on its first sync, so a missing payment proves nothing until then.
     */
    fun canListPayments(): Boolean =
        !sparkService.isSupported || (sparkService.isConnected && _state.value.hasSynced)

    private fun hasNoticeSync(
        wallet: String,
        generation: Long,
        cutoff: Instant,
        syncedAt: ULong?,
        onSyncHold: ((Flow<Boolean>) -> Unit)?,
    ): Boolean {
        val limit = cutoff.epochSeconds.toULong()
        if (clock.now() > cutoff && syncedAt != null && syncedAt > limit) return true
        onSyncHold?.invoke(
            // A wallet change retires the waiter even when the new clock is behind this cutoff.
            noticeSync.filterNotNull().filter {
                it.generation > generation ||
                    it.generation == generation && (it.wallet != wallet || it.startedAt > limit)
            }.map { it.generation == generation && it.wallet == wallet },
        )
        return false
    }

    /** An unsettled send can still return the funds. Never infer a shortage from a partial payment list. */
    internal suspend fun hasOnlySettledSends(
        onSyncHold: ((Flow<Boolean>) -> Unit)? = null,
    ): Boolean = withContext(bgDispatcher) {
        val generation = connectionRecovery.currentGeneration() ?: return@withContext false
        val wallet = noticeWallet ?: return@withContext false
        val starts = spendStarts.get()
        val swaps = optimizationEvents.get()
        if (!canListPayments() || spendsInFlight.value != 0 || sendsInFlight.isNotEmpty()) return@withContext false
        if (isOptimizing.value) return@withContext false
        val cache = cacheStore.data.first()
        if (cache.pendingSparkWithdrawal != null || cache.pendingUsdtSpendingSend != null ||
            cache.sparkUncertainSends.isNotEmpty() || uncertainSends.isNotEmpty()
        ) {
            return@withContext false
        }
        val unlisted = unexpiredStartedSends().toMutableSet()
        val payments = runSuspendCatching { listPayments() }.getOrNull() ?: return@withContext false
        for (payment in payments) {
            if (payment.paymentType != SparkPaymentType.SEND) continue
            if (payment.status == PaymentStatus.PENDING) return@withContext false
            payment.sendHash()?.let { unlisted.remove(it.lowercase()) }
        }
        // A sync that began before the grace ended can still omit the swapped leaves. See lastSyncedAt().
        val info = runSuspendCatching { sparkService.getInfo() }.getOrNull() ?: return@withContext false
        if (info.lastSyncError != null || info.balanceSats != _state.value.balanceSats) return@withContext false
        cache.sparkNoticeSyncAfter[wallet]?.let { timestamp ->
            val cutoff = Instant.fromEpochMilliseconds(timestamp)
            if (!hasNoticeSync(wallet, generation, cutoff, info.lastSyncedAt, onSyncHold)) return@withContext false
        }
        connectionRecovery.isCurrentGeneration(generation) && wallet == noticeWallet &&
            !isOptimizing.value && swaps == optimizationEvents.get() &&
            unlisted.isEmpty() && canListPayments() && spendStarts.get() == starts &&
            spendsInFlight.value == 0 && sendsInFlight.isEmpty() &&
            !walletSends.value.isSendingUsdt.get()
    }

    /**
     * Spark's listed Lightning sends that may have paid, the deciding attempt per invoice; empty where Spark is
     * unsupported and null while it can't list its payments.
     */
    suspend fun lightningSends(): List<SparkSentLightning>? = withContext(bgDispatcher) {
        if (!sparkService.isSupported) return@withContext emptyList()
        if (!canListPayments()) return@withContext null
        val uncertain = uncertainSendHashes()
        val payments = runSuspendCatching { listPayments() }
            .onFailure { Logger.warn("Failed to list Spark payments", it, context = TAG) }
            .getOrElse { return@withContext null }
        payments
            .mapNotNull { payment ->
                (payment.details as? PaymentDetails.Lightning)
                    ?.takeIf { payment.paymentType == SparkPaymentType.SEND }
                    ?.htlcDetails?.paymentHash
            }
            .distinct()
            .mapNotNull { hash ->
                val send = requireNotNull(payments.latestSend(hash))
                val isUncertain = hash.lowercase() in uncertain
                if (send.status == PaymentStatus.FAILED && !isUncertain) return@mapNotNull null
                SparkSentLightning(
                    paymentHash = hash,
                    sats = send.amount.toLong().toULong(),
                    settled = send.status == PaymentStatus.COMPLETED,
                )
            }
    }

    /**
     * The status that settles each of Spark's Lightning sends, by payment hash; empty where Spark is unsupported and
     * null while it can't list its payments, so a send it may hold is never read as one it never made.
     */
    suspend fun lightningSendStatuses(): Map<String, SparkSendStatus>? = withContext(bgDispatcher) {
        if (!sparkService.isSupported) return@withContext emptyMap()
        if (!canListPayments()) return@withContext null
        val unlisted = unexpiredStartedSends()
        val uncertain = uncertainSendHashes()
        val payments = runSuspendCatching { listPayments() }
            .onFailure { Logger.warn("Failed to list Spark payments", it, context = TAG) }
            .getOrElse { return@withContext null }
        val listed = payments
            .mapNotNull { payment ->
                (payment.details as? PaymentDetails.Lightning)
                    ?.takeIf { payment.paymentType == SparkPaymentType.SEND }
                    ?.htlcDetails?.paymentHash
            }
            .distinct()
            .associateWith { hash ->
                val send = requireNotNull(payments.latestSend(hash))
                // A failed row may be an earlier attempt's, while Spark may still finish the uncertain retry.
                val isOpen = send.status == PaymentStatus.FAILED && hash.lowercase() in uncertain
                if (isOpen) return@associateWith SparkSendStatus(PaymentStatus.PENDING)
                SparkSendStatus(send.status, feePaidMsat = send.fees.toLong().toULong() * MSATS_PER_SAT)
            }
        val listedHashes = listed.keys.mapTo(mutableSetOf()) { it.lowercase() }
        listed + (unlisted + uncertain - listedHashes)
            .associateWith { SparkSendStatus(if (isToldPaid(it)) PaymentStatus.COMPLETED else PaymentStatus.PENDING) }
    }

    /**
     * Spark's record of the Lightning send with [paymentHash], for recovery after its completion event was missed.
     * [SparkLightningSend.Unavailable] while Spark is supported but cannot list its payments, so a send it may hold
     * is never read as one it never made. One Spark told as paid in this launch reads as paid, whatever its list shows
     * or while it can't be read. A send Spark may still resume reads as pending: one whose outcome Spark
     * didn't report, unless a row settles it, and a started one with no row whose invoice is unexpired, also while
     * Spark can't list its payments, so a retry never sends it again. With [checksActivity], so does one the activity
     * list has as paid, until Spark lists it so. A send needs no such check, as it can't pay twice under its key.
     */
    suspend fun lightningSend(
        paymentHash: String,
        checksActivity: Boolean = false,
    ): SparkLightningSend = withContext(bgDispatcher) {
        val hash = paymentHash.lowercase()
        val walletGeneration = connectionRecovery.currentGeneration()
        val isUnlistedHeld = hash in unexpiredStartedSends()
        // Read before the list, so a hold its success event ends while the list is read still keeps it pending.
        val wasUncertain = sendHold(hash) != null
        val send = listedLightningSend(paymentHash)
        val isUncertain = wasUncertain || sendHold(hash) != null
        val isHeld = when (send) {
            SparkLightningSend.NotFound ->
                isUncertain || isUnlistedHeld || checksActivity && isRecordedPaid(paymentHash)
            SparkLightningSend.Unavailable -> isUncertain || isUnlistedHeld
            is SparkLightningSend.Found ->
                send.status == PaymentStatus.FAILED &&
                    (isUncertain || checksActivity && isRecordedPaid(paymentHash))
        }
        when {
            // Once its wallet was wiped, what the next one made of the invoice isn't for this caller.
            !connectionRecovery.isCurrentGeneration(walletGeneration) -> SparkLightningSend.Unavailable
            isHeld -> SparkLightningSend.Found(PaymentStatus.PENDING, null)
            else -> send
        }
    }

    /**
     * Whether Spark told the send of [paymentHash] as paid, or the activity list has it so, or can't tell. Spark's
     * success event can come before its list shows the payment, which then must not read as failed or never sent.
     */
    private suspend fun isRecordedPaid(paymentHash: String): Boolean {
        if (isToldPaid(paymentHash)) return true
        val stored = activityRepo.get().getActivity(paymentHash).getOrElse { return true }
        val activity = (stored as? Activity.Lightning)?.v1
        return activity?.txType == PaymentType.SENT && activity.status == PaymentState.SUCCEEDED
    }

    /** Whether the send of [hash] is held under this build's key, which a retry can reuse, and not in Spark's call. */
    private suspend fun isKeyedHold(hash: String): Boolean =
        !sendsInFlight.containsKey(hash) && sendHold(hash) != null &&
            hash in cacheStore.data.first().sparkSendAttempts

    /** The hold on the send of [hash] whose outcome Spark didn't report, null when none. */
    private suspend fun sendHold(hash: String): SendHold? {
        uncertainSends[hash]?.let { return SendHold(it.attemptId) }
        val cache = cacheStore.data.first()
        if (hash !in cache.sparkUncertainSends) return null
        return SendHold(cache.sparkSendAttemptIds[hash])
    }

    /** A send in doubt, held until the outcome of its attempt [attemptId], when known, settles it. */
    private data class SendHold(val attemptId: String?)

    /** Spark's listed record of the Lightning send with [paymentHash], as [lightningSend] reads it before its holds. */
    private suspend fun listedLightningSend(
        paymentHash: String,
        listing: List<Payment>? = null,
    ): SparkLightningSend = withContext(bgDispatcher) {
        if (!sparkService.isSupported) return@withContext SparkLightningSend.NotFound
        val payments = if (canListPayments()) {
            listing ?: runSuspendCatching { listPayments() }
                .onFailure { Logger.warn("Failed to list Spark payments", it, context = TAG) }
                .getOrNull()
        } else {
            null
        }
        // Asked also without a list, as a send told as paid stays so.
        payments.orEmpty().latestSend(paymentHash)
            ?.toFoundSend()
            ?: if (payments == null) SparkLightningSend.Unavailable else SparkLightningSend.NotFound
    }

    private fun Payment.toFoundSend() = SparkLightningSend.Found(
        status = status,
        preimage = (details as? PaymentDetails.Lightning)?.htlcDetails?.preimage,
        timestampSeconds = timestamp,
    )

    /**
     * Spark's pending or paid send of [bolt11], matched by the invoice or its [paymentHash], so the node never pays it
     * again; a send still inside Spark's send call is pending, and one Spark told as paid in this launch is paid,
     * whatever its list shows. Null when Spark's send failed or none is known.
     * While Spark can't list its payments, a send it started for [paymentHash] counts as pending, since it may be live.
     * After a restore, an invoice created before it ([invoiceCreatedAt] in epoch seconds, null when unknown) and not
     * yet expired ([invoiceExpiresAt], null when unknown) that Spark hasn't listed as pending or paid is refused with
     * [SparkError.RestoredInvoiceUnverified] unless the Spark operators show it unsent, as Spark's list can lack its
     * sends after a restore.
     */
    suspend fun earlierLightningSend(
        bolt11: String,
        paymentHash: String?,
        invoiceCreatedAt: Long? = null,
        invoiceExpiresAt: Long? = null,
    ): EarlierSend? =
        withContext(bgDispatcher) {
            val walletGeneration = connectionRecovery.currentGeneration()
            // Once its wallet was wiped, the next one paid it, so for this caller it stays pending.
            val paid = { hash: String ->
                if (connectionRecovery.isCurrentGeneration(walletGeneration)) {
                    EarlierSend.Paid(hash)
                } else {
                    EarlierSend.Pending(hash)
                }
            }
            val told = { paymentHash?.takeIf { isToldPaid(it) }?.let(paid) }
            told()?.let { return@withContext it }
            // A caller asking for the invoice again waits for its outcome, also for a send settled while closed.
            paymentHash?.lowercase()?.let { holdRestoreMutex.withLock { restoredAtStart.remove(it) } }
            paymentHash?.lowercase()?.let { toldUnsentAt.remove(it) }
            val recordsBefore = sendRecords.get()
            val keptUncertain = cacheStore.data.first().sparkUncertainSends.keys
            val isOfInvoice = { send: Map.Entry<String, String> ->
                send.value.equals(bolt11, ignoreCase = true) || send.key == paymentHash?.lowercase()
            }
            sendsInFlight.entries.firstOrNull(isOfInvoice)?.let { return@withContext EarlierSend.Pending(it.key) }
            // A retry started, or recorded, while the listing below is read may still be pending, as may a send whose
            // outcome Spark didn't report until a sync settles it.
            val retried = {
                sendsInFlight.entries.firstOrNull(isOfInvoice)?.key
                    ?: paymentHash?.lowercase()?.takeIf {
                        it in recordedSince(recordsBefore) || uncertainSends.containsKey(it) || it in keptUncertain
                    }
            }
            val unlisted = unexpiredStartedSends()
            // Before Spark's first sync its local list can be empty although a restored send is live.
            val payments = if (sparkService.isSupported && canListPayments()) {
                runSuspendCatching { listPayments() }
                    .onFailure { Logger.warn("Failed to list Spark payments", it, context = TAG) }
                    .getOrNull()
            } else {
                null
            }
            // Spark can tell it as paid while its list, which may lack it, is read.
            told()?.let { return@withContext it }
            if (payments == null) {
                (retried() ?: startedSend(paymentHash))?.let { return@withContext EarlierSend.Pending(it) }
                openOnWatch(paymentHash, local = null)?.let { return@withContext it }
                refuseUnverifiedRestoredInvoice(bolt11, invoiceCreatedAt, invoiceExpiresAt)
                return@withContext null
            }
            seedSendHashes(payments, walletGeneration)
            val send = payments
                .latestSend {
                    it.invoice.equals(bolt11, ignoreCase = true) ||
                        it.htlcDetails.paymentHash.equals(paymentHash, ignoreCase = true)
                }
            if (send == null) {
                (retried() ?: paymentHash?.lowercase()?.takeIf { it in unlisted })
                    ?.let { return@withContext EarlierSend.Pending(it) }
                openOnWatch(paymentHash, payments)?.let { return@withContext it }
                refuseUnverifiedRestoredInvoice(bolt11, invoiceCreatedAt, invoiceExpiresAt)
                paymentHash?.lowercase()?.let { toldUnsentAt[it] = recordsBefore }
                return@withContext null
            }
            if (send.status == PaymentStatus.FAILED) {
                retried()?.let { return@withContext EarlierSend.Pending(it) }
                openOnWatch(paymentHash, payments)?.let { return@withContext it }
                refuseUnverifiedRestoredInvoice(bolt11, invoiceCreatedAt, invoiceExpiresAt)
                paymentHash?.lowercase()?.let { toldUnsentAt[it] = recordsBefore }
            }
            val hash = (send.details as PaymentDetails.Lightning).htlcDetails.paymentHash
            when (send.status) {
                PaymentStatus.PENDING -> EarlierSend.Pending(hash)
                PaymentStatus.COMPLETED -> paid(hash)
                PaymentStatus.FAILED -> null
            }
        }

    /**
     * The paired watch's open send of [paymentHash] as pending, so the node does not pay an invoice the watch may be
     * paying under a key Spark does not list yet, as the Spark path refuses it too; null when the watch has none.
     */
    private suspend fun openOnWatch(paymentHash: String?, local: List<Payment>?): EarlierSend? {
        val hash = paymentHash?.takeIf { isOpenOnWatch(it, local) } ?: return null
        Logger.info("Skipped node send of '$hash', open on the watch", context = TAG)
        return EarlierSend.Pending(hash.lowercase())
    }

    /** Whether a node send needs its invoice's times for the checks after a restore in [earlierLightningSend]. */
    suspend fun holdsRestoredInvoices(): Boolean {
        return cacheStore.data.first().sparkRestoredAt != null
    }

    /**
     * Whether Spark's list can lack payments this wallet made before it was restored, for good: Spark also reports a
     * sync whose payment history failed, and tells the app nothing that sets the two apart. With [madeAt], in epoch
     * seconds, whether it can lack one made then.
     */
    suspend fun mayLackPayments(madeAt: Long? = null): Boolean {
        val restoredAt = cacheStore.data.first().sparkRestoredAt ?: return false
        return sparkService.isSupported && (madeAt == null || madeAt <= restoredAt)
    }

    /**
     * The rule both rails apply after a restore, as Spark's list can lack a send it made before it: [bolt11], when
     * created before the restore and not yet expired, or when its times are unknown, is refused with
     * [SparkError.RestoredInvoiceUnverified] unless the Spark operators show it unsent, see [isUnsent].
     */
    private suspend fun refuseUnverifiedRestoredInvoice(
        bolt11: String,
        invoiceCreatedAt: Long?,
        invoiceExpiresAt: Long?,
        isFailedUnsent: Boolean = true,
    ) {
        val restoredAt = cacheStore.data.first().sparkRestoredAt ?: return
        val isHeld = sparkService.isSupported &&
            (invoiceCreatedAt ?: 0L) < restoredAt &&
            (invoiceExpiresAt == null || clock.now().epochSeconds < invoiceExpiresAt)
        if (!isHeld) return
        val status = runSuspendCatching {
            if (!sparkService.isConnected) throw SparkError.SendRefused("Spark is not connected")
            sparkService.lightningSendStatus(bolt11)
        }.onFailure { Logger.warn("Failed to fetch Spark's send status", it, context = TAG) }
        if (status.isSuccess && isUnsent(bolt11, status.getOrNull(), isFailedUnsent)) return
        Logger.warn("Refused a send of a pre-restore invoice the Spark operators can't show unsent", context = TAG)
        throw SparkError.RestoredInvoiceUnverified(status.getOrNull())
    }

    /**
     * Whether [status] of the Spark operators confirms this wallet never sent [bolt11] over Lightning, and it can't
     * have been paid by a direct Spark transfer, which they don't see: false when they show a send completed or
     * pending. A failed one counts as unsent when [isFailedUnsent], as they show it failed only once every attempt at
     * the hash was returned.
     */
    private fun isUnsent(bolt11: String, status: PaymentStatus?, isFailedUnsent: Boolean): Boolean {
        if (status != null && (status != PaymentStatus.FAILED || !isFailedUnsent)) {
            Logger.info("Found a '$status' Spark operator send of the invoice", context = TAG)
            return false
        }
        // A send preferring Spark pays an invoice's Spark address as a direct transfer.
        if (!sparkService.prefersSpark) return true
        return runCatching { !sparkService.carriesSparkAddress(bolt11) }.getOrDefault(false)
    }

    private fun ULong.toEpochSeconds(): Long = coerceAtMost(Long.MAX_VALUE.toULong()).toLong()

    /** Whether a Spark send of [paymentHash] is inside its send call, before or after its records are written. */
    fun isSendInFlight(paymentHash: String): Boolean = sendsInFlight.containsKey(paymentHash.lowercase())

    /** The count of sends recorded so far, read before a node send's checks for [hasRecordedSendSince]. */
    fun sendRecordMark(): Long = sendRecords.get()

    /** Whether a send of [paymentHash] was recorded after [sendRecordMark] read [records]. */
    fun hasRecordedSendSince(records: Long, paymentHash: String?): Boolean =
        paymentHash != null && (sendRecordedAt[paymentHash.lowercase()] ?: 0L) > records

    /**
     * Whether Spark told [paymentHash] as paid while no send recorded after [sendRecordMark] read [records] was handed
     * to it, so an earlier send paid it.
     */
    fun isPaidByEarlierSend(paymentHash: String, records: Long): Boolean =
        isToldPaid(paymentHash) && (sendSubmittedAt[paymentHash.lowercase()] ?: 0L) <= records

    /**
     * Spark's started sends whose invoice is unexpired. A sync can still resume one Spark committed but lists no row
     * for, also after a restart, so it is pending until its invoice expires, the rule `trySettleUncertainSend` holds.
     */
    private suspend fun unexpiredStartedSends(): Set<String> {
        val now = clock.now().epochSeconds
        val cache = cacheStore.data.first()
        return cache.sparkSendHashes.filterTo(mutableSetOf()) { hash ->
            cache.sparkSendExpiries[hash]?.let { it > now } == true
        }
    }

    /**
     * Whether a send of [paymentHash] kept from before may still go through, also after a restart, for when the last
     * [earlierLightningSend] of it got no answer from Spark. One that Spark answered isn't open, or whose failure it
     * told before, doesn't count. When the kept ones can't be read, one may be open.
     */
    suspend fun isKeptSendOpen(paymentHash: String): Boolean = runSuspendCatching {
        val hash = paymentHash.lowercase()
        if (hash in uncertainSendHashes()) return@runSuspendCatching true
        val isToldUnsent = toldUnsentAt[hash]?.let { hash !in recordedSince(it) } == true
        !isToldUnsent && startedSend(hash) != null
    }
        .onFailure { Logger.warn("Failed to read the kept Spark sends", it, context = TAG) }
        .getOrDefault(true)

    /**
     * Whether Spark may have a send of [paymentHash] that can still go through, or did, for when it can't list its
     * own: one kept as open, or any while the kept ones can lack some, as after a restore, or can't be read.
     */
    suspend fun mayHaveSend(paymentHash: String): Boolean = isKeptSendOpen(paymentHash) ||
        runSuspendCatching { cacheStore.data.first().sparkHistoryUnseededSince != null }.getOrDefault(true)

    private suspend fun startedSend(paymentHash: String?): String? {
        val hash = paymentHash?.lowercase() ?: return null
        return hash.takeIf { it in cacheStore.data.first().sparkSendHashes }
    }

    /** The send that decides the invoice of [paymentHash]: once Spark told it as paid, no list takes that back. */
    private fun List<Payment>.latestSend(paymentHash: String): Payment? {
        val listed = latestSend { it.htlcDetails.paymentHash.equals(paymentHash, ignoreCase = true) }
        if (listed?.status == PaymentStatus.COMPLETED) return listed
        return paidSend(paymentHash, connectionRecovery.currentGeneration()) ?: listed
    }

    private fun List<Payment>.latestSend(matches: (PaymentDetails.Lightning) -> Boolean): Payment? = filter {
        val details = it.details as? PaymentDetails.Lightning
        it.paymentType == SparkPaymentType.SEND && details != null && matches(details)
    }
        // A retry of a failed send shares its hash, so the outcome that settles it wins, then the latest attempt.
        .minWithOrNull(compareBy({ SEND_STATUS_PRIORITY.indexOf(it.status) }, { -it.timestamp.toLong() }))

    /** Drops each send another attempt on its invoice decides, so one Activity row shows the deciding outcome. */
    private fun List<Payment>.decidingRows(): List<Payment> = filter {
        val hash = (it.details as? PaymentDetails.Lightning)?.htlcDetails?.paymentHash
        it.paymentType != SparkPaymentType.SEND || hash == null || latestSend(hash)?.id == it.id
    }

    /**
     * The sats of each Lightning payment Spark received, by lowercase payment hash; empty where Spark is unsupported
     * and null while it can't list its payments.
     */
    suspend fun receivedLightning(): Map<String, SparkReceivedLightning>? = withContext(bgDispatcher) {
        if (!sparkService.isSupported) return@withContext emptyMap()
        if (!sparkService.isConnected) return@withContext null
        runSuspendCatching { listPayments() }
            .onFailure { Logger.warn("Failed to list Spark payments", it, context = TAG) }
            .getOrNull()
            ?.filter { it.paymentType == SparkPaymentType.RECEIVE && it.status == PaymentStatus.COMPLETED }
            ?.mapNotNull { payment ->
                (payment.details as? PaymentDetails.Lightning)?.htlcDetails?.paymentHash?.lowercase()
                    ?.let { it to SparkReceivedLightning(payment.amount.toLong().toULong(), payment.timestamp) }
            }
            ?.toMap()
    }

    /**
     * Payment hashes of the Lightning payments Spark sent or is sending, or null while Spark runs here but can't list
     * them, so a send it may have made isn't read as never tried.
     */
    suspend fun attemptedLightningPaymentHashes(): Set<String>? {
        if (!sparkService.isSupported) return emptySet()
        val unlisted = unexpiredStartedSends()
        val uncertain = uncertainSendHashes()
        val sends = lightningPaymentStatuses { it.paymentType == SparkPaymentType.SEND } ?: return null
        return sends.filterValues { it.any { status -> status != PaymentStatus.FAILED } }.keys +
            (unlisted - sends.keys) + uncertain
    }

    /** The statuses of Spark's Lightning payments that match [filter], by lowercase payment hash. */
    private suspend fun lightningPaymentStatuses(filter: (Payment) -> Boolean): Map<String, Set<PaymentStatus>>? =
        withContext(bgDispatcher) {
            if (!sparkService.isConnected) return@withContext null
            runSuspendCatching { listPayments() }
                .onFailure { Logger.warn("Failed to list Spark payments", it, context = TAG) }
                .getOrNull()
                ?.filter(filter)
                ?.mapNotNull { payment ->
                    (payment.details as? PaymentDetails.Lightning)?.htlcDetails?.paymentHash?.lowercase()
                        ?.let { it to payment.status }
                }
                ?.groupBy({ it.first }, { it.second })
                ?.mapValues { it.value.toSet() }
        }

    /**
     * Seeds the restored send hashes from Spark's list once it has synced. An older invoice Spark hasn't listed is
     * still refused until the Spark operators show it unsent or failed, or it expires.
     */
    private suspend fun seedRestoredSendHashes() {
        if (cacheStore.data.first().sparkHistoryUnseededSince == null || !canListPayments()) return
        val walletGeneration = connectionRecovery.currentGeneration()
        runSuspendCatching { listPayments() }
            .onSuccess { seedSendHashes(it, walletGeneration) }
            .onFailure { Logger.warn("Failed to list Spark payments", it, context = TAG) }
    }

    /** Keeps Spark's pending and paid sends once, from a list read after it synced, so a restart holds the node off. */
    private suspend fun seedSendHashes(payments: List<Payment>, walletGeneration: Long?) {
        if (cacheStore.data.first().sparkHistoryUnseededSince == null) return
        // First, as the seeding ends the wait for this list, and nothing else may know a withdrawal from before the
        // restore.
        keepWithdrawals(payments, walletGeneration)
        val sends = payments
            .filter { it.status != PaymentStatus.FAILED && it.sendHash() != null }
            .sortedBy { it.timestamp }
        // A seeded send keeps its invoice's expiry, of several the latest, so it is held until then.
        val expiries = sends.mapNotNull { send ->
            val invoice = (send.details as PaymentDetails.Lightning).invoice
            val expiresAt = runSuspendCatching { sparkService.invoiceExpiresAt(invoice) }.getOrNull()
            val hash = requireNotNull(send.sendHash()).lowercase()
            expiresAt?.let { hash to it.coerceAtMost(Long.MAX_VALUE.toULong()).toLong() }
        }.sortedBy { (_, expiresAt) -> expiresAt }.toMap()
        cacheStore.seedSparkSendHashes(sends.mapNotNull { it.sendHash() }, expiries) {
            connectionRecovery.isCurrentGeneration(walletGeneration)
        }
    }

    /**
     * Keeps the withdrawals Spark lists, known then without Spark too, except the failed ones, which paid nothing. A
     * list asked for in [walletGeneration] is dropped once that wallet was wiped.
     */
    private suspend fun keepWithdrawals(payments: List<Payment>, walletGeneration: Long?) {
        val listed = payments.mapNotNull { payment ->
            val withdraw = payment.details as? PaymentDetails.Withdraw ?: return@mapNotNull null
            payment.status to SentSparkWithdrawal(
                address = withdraw.destinationAddress,
                amountSats = payment.amount.toLong().toULong(),
                txid = withdraw.txId,
                isPending = payment.status == PaymentStatus.PENDING,
            )
        }
        if (listed.isEmpty()) return
        val listedTxids = listed.mapTo(mutableSetOf()) { (_, withdrawal) -> withdrawal.txid }
        val sent = listed.filter { (status, _) -> status != PaymentStatus.FAILED }.map { (_, withdrawal) -> withdrawal }
        cacheStore.update { cache ->
            if (!connectionRecovery.isCurrentGeneration(walletGeneration)) return@update cache
            val unlisted = cache.sentSparkWithdrawals.filter { it.txid !in listedTxids }
            cache.copy(sentSparkWithdrawals = unlisted + sent)
        }
    }

    /**
     * Records Spark's payments as activity, returning whether all were saved, so a failed write leaves the sync to
     * redo. Once the wallet is wiped, nothing more of the list is recorded or settled. With [settleJournal], after a
     * sync that just succeeded, a journaled withdrawal the list still lacks never sent, unless it is still being sent
     * in this process or no sync succeeded since [UNLISTED_WITHDRAWAL_GRACE] passed.
     */
    private suspend fun syncActivities(settleJournal: Boolean): Boolean {
        // Read after the records, as a send counts as in flight before it is recorded, so one of the two shows it.
        val recordsBefore = sendRecords.get()
        val inFlightBefore = sendsInFlight.keys.toSet()
        // A list read while a withdrawal was in flight, or before one ended, may lack it, so it settles no journal.
        val sendsEndedBefore = withdrawalSendsEnded.get()
        val sends = walletSends.value
        val wasWithdrawing = sends.isWithdrawing
        // A send held after the list was read may be missing from it, so only the holds before it settle from it.
        val heldBefore = uncertainSends.toMap()
        // Spark may list a withdrawal it just sent only on a later sync, so an unlisted one stays open until one that
        // succeeded after the grace period, checked before the list is read.
        val journal = cacheStore.data.first().pendingSparkWithdrawal.takeIf { settleJournal }
        val isPastGrace = journal != null &&
            hasSyncedSince((journal.startedAt + UNLISTED_WITHDRAWAL_GRACE.inWholeSeconds).toULong())
        // Read before the list, as one read before Spark's first sync can lack its restored sends.
        val isSynced = canListPayments()
        val walletGeneration = connectionRecovery.currentGeneration()
        val payments = listPayments()
        hasListedActivities = connectionRecovery.isCurrentGeneration(walletGeneration)
        if (isSynced) seedSendHashes(payments, walletGeneration)
        val isSaved = payments.decidingRows()
            .map { connectionRecovery.isCurrentGeneration(walletGeneration) && recordActivity(it, walletGeneration) }
            .all { it }
        if (!connectionRecovery.isCurrentGeneration(walletGeneration)) return false
        // A held send that this list shows settled, as by its own failure, ends here, so its hold never waits on
        // another read of Spark's list.
        if (isSynced) {
            heldBefore.forEach { (hash, held) ->
                trySettleUncertainSend(
                    hash,
                    listing = payments,
                    held = held
                )
            }
        }
        releaseFailedSends(payments, recordsBefore, inFlightBefore)
        if (wasWithdrawing || sends.isWithdrawing || withdrawalSendsEnded.get() != sendsEndedBefore) return isSaved
        if (journal == null || !isPastGrace) return isSaved
        // A listed withdrawal whose activity failed to save keeps its journal for the next sync to retry; one Spark
        // failed before it had withdrawal details never pays out.
        val isListed = payments.any {
            journal.matches(it) && (it.details is PaymentDetails.Withdraw || it.status != PaymentStatus.FAILED)
        }
        if (isListed) return isSaved
        Logger.warn("Dropped Spark withdrawal to '${journal.address}' that Spark never sent", context = TAG)
        if (clearJournal(journal)) {
            _withdrawalSettlements.emit(SparkWithdrawalSettlement(journal.address, journal.amountSats, null))
        }
        return isSaved
    }

    private fun endWithdrawalSend(sends: WalletSends) {
        sends.isWithdrawing = false
        withdrawalSendsEnded.incrementAndGet()
    }

    /**
     * Clears [journal] only while it is still the open one, so a stale settle never drops a newer withdrawal's. Returns
     * whether it cleared it: only then is the settlement this attempt's to announce.
     */
    private suspend fun clearJournal(journal: PendingSparkWithdrawal, sentTxid: String? = null): Boolean {
        var cleared = false
        cacheStore.update {
            cleared = it.pendingSparkWithdrawal == journal
            if (!cleared) return@update it
            // The request's proof completes after the journal clears, so the sent withdrawal it records outlives it.
            val sent = sentTxid?.let { txid -> SentSparkWithdrawal(journal.address, journal.amountSats, txid) }
            it.copy(
                pendingSparkWithdrawal = null,
                sentSparkWithdrawals = it.sentSparkWithdrawals.filter { kept -> kept.txid != sentTxid } +
                    listOfNotNull(sent),
            )
        }
        return cleared
    }

    private suspend fun releaseFailedSends(
        payments: List<Payment>,
        recordsBefore: Long,
        inFlightBefore: Set<String>,
    ) {
        val sendHashes = { status: PaymentStatus ->
            payments.mapNotNullTo(mutableSetOf()) { it.sendHash(status)?.lowercase() }
        }
        // A send in flight, also one that ended while this list was read, or recorded after it was read while the
        // activities were recorded, may be missing from it or show only its earlier failed attempt, so it stays, as
        // does one whose outcome Spark didn't report, also from before a restart.
        val live = sendHashes(PaymentStatus.PENDING) + sendsInFlight.keys + inFlightBefore +
            recordedSince(recordsBefore) + uncertainSendHashes()
        val paid = sendHashes(PaymentStatus.COMPLETED) - live
        cacheStore.trimSparkSendHashes(
            paid = paid,
            failed = sendHashes(PaymentStatus.FAILED).filterNotTo(mutableSetOf()) { isToldPaid(it) } - paid - live,
            listed = payments.mapNotNullTo(mutableSetOf()) { it.sendHash()?.lowercase() },
            live = live,
        )
        // A send that failed, also while the app was closed, no longer holds the node off its invoice, unless a
        // retry of it is still live.
        val failed = payments.mapNotNull { it.sendHash(PaymentStatus.FAILED) }.distinct()
            .filter { payments.latestSend(it)?.status == PaymentStatus.FAILED }
        if (failed.isEmpty()) return
        // A retry can start while the list is recorded, so the release reads Spark's sends again first.
        val recordsBeforeCurrent = sendRecords.get()
        val inFlightBeforeCurrent = sendsInFlight.keys.toSet()
        val current = runSuspendCatching { listPayments() }.getOrNull() ?: return
        val liveCurrent = sendsInFlight.keys + inFlightBeforeCurrent + recordedSince(recordsBeforeCurrent) +
            uncertainSendHashes()
        failed
            .filter { it.lowercase() !in liveCurrent }
            .filter { current.latestSend(it)?.status == PaymentStatus.FAILED }
            .forEach { cacheStore.removeSparkSendHash(it) }
    }

    private fun recordedSince(records: Long): Set<String> = sendRecordedAt.filterValues { it > records }.keys

    /**
     * Spark's payments. Each send it lists as paid is noted for the wallet that asked, as a later list can lack it
     * again or show only an earlier try, and one noted before is added where this list lacks it as paid. One that it
     * lists without its fee or preimage has those noted before.
     */
    private suspend fun listPayments(): List<Payment> {
        val walletGeneration = connectionRecovery.currentGeneration()
        val paidIds = mutableSetOf<String>()
        val listed = sparkService.listPayments().map { payment ->
            val hash = payment.sendHash(PaymentStatus.COMPLETED) ?: return@map payment
            paidIds += payment.id
            notePaidWithoutEvent(hash, payment, walletGeneration)
            payment.asTold(hash, walletGeneration)
        }
        val unlisted = toldPaid.keys.mapNotNull { paidSend(it, walletGeneration) }.filter { it.id !in paidIds }
        if (unlisted.isEmpty()) return listed
        val unlistedIds = unlisted.mapTo(mutableSetOf()) { it.id }
        return listed.filter { it.id !in unlistedIds } + unlisted
    }

    /** The payment hash of this send, at [status] when given. */
    private fun Payment.sendHash(status: PaymentStatus? = null): String? = (details as? PaymentDetails.Lightning)
        ?.takeIf { paymentType == SparkPaymentType.SEND && (status == null || this.status == status) }
        ?.htlcDetails?.paymentHash

    private suspend fun onSdkEvent(event: SdkEvent, walletGeneration: Long?) {
        runSuspendCatching {
            when (event) {
                is SdkEvent.Synced -> {
                    // Spark also reports Synced for a partial or skipped sync, while its wallet sync still fails.
                    keepSync()
                    seedRestoredSendHashes()
                    refresh()
                    // A send whose outcome stayed unknown past its polling settles on a later sync, also one only
                    // saved, as when its caller was cancelled inside Spark's send call.
                    restoreUncertainSends()
                    uncertainSends.keys.toList().forEach { trySettleUncertainSend(it) }
                    // A journal left open past its grace period would block every later withdrawal until a restart.
                    if (cacheStore.data.first().pendingSparkWithdrawal != null) syncActivities(settleJournal = true)
                    // Under the send lock, so a send going out now is never settled from under it.
                    val hasUsdtJournal = cacheStore.data.first().pendingUsdtSpendingSend != null
                    val isSendingUsdt = walletSends.value.isSendingUsdt
                    if (hasUsdtJournal && isSendingUsdt.compareAndSet(false, true)) {
                        try {
                            settleUsdtSendJournal()
                        } finally {
                            isSendingUsdt.set(false)
                        }
                    }
                }
                is SdkEvent.PaymentSucceeded -> onPayment(event.payment, walletGeneration)
                is SdkEvent.PaymentFailed -> onPayment(event.payment, walletGeneration)
                is SdkEvent.PaymentPending -> recordActivity(event.payment, walletGeneration, settlesJournal = false)
                // Orchestra's delivered amount and transaction land on its payment after Spark's own transfer.
                is SdkEvent.PaymentMetadataUpdated if event.payment.orchestraInfo() != null ->
                    recordActivity(event.payment, walletGeneration)
                is SdkEvent.UnclaimedDeposits -> Logger.warn(
                    "Found '${event.unclaimedDeposits.size}' unclaimed Spark deposits",
                    context = TAG,
                )
                is SdkEvent.NewDeposits -> refresh()
                is SdkEvent.UnilateralExitStateChanged -> _exitStateGeneration.update { it + 1 }
                is SdkEvent.ClaimedDeposits -> {
                    syncAfterClaim(event.claimedDeposits.mapTo(mutableSetOf()) { it.txid.lowercase() to it.vout })
                    refresh()
                }
                is SdkEvent.AutoOptimization -> onOptimization(event.optimizationEvent, walletGeneration)
                else -> Unit
            }
        }.onFailure {
            // An event's payment can carry an Orchestra read token, so only its type is logged.
            Logger.error("Failed to handle Spark event '${event::class.simpleName}'", it, context = TAG)
        }
    }

    private suspend fun onPayment(payment: Payment, walletGeneration: Long?) {
        if (payment.sendHash(PaymentStatus.COMPLETED) == null) {
            refreshAfter(payment, walletGeneration)
            settlePayment(payment, walletGeneration)
            if (payment.status == PaymentStatus.COMPLETED) reconcileImportedExitStateAfterCredit(walletGeneration)
            return
        }
        // Nothing about a completed send depends on the refresh, so whoever waits for the send hears of it first. What
        // goes by the balance after it waits, see [awaitBalanceAfterSend].
        val isReadingAfterSend = walletSends.value.isReadingAfterSend
        isReadingAfterSend.value = true
        try {
            runSuspendCatching { settlePayment(payment, walletGeneration) }
                .also { refreshAfter(payment, walletGeneration) }
                .getOrThrow()
        } finally {
            isReadingAfterSend.value = false
        }
        reconcileImportedExitStateAfterCredit(walletGeneration)
    }

    private fun noteOverlappedExitImportCredit(walletGeneration: Long?): ImportBatchState {
        if (!connectionRecovery.isCurrentGeneration(walletGeneration)) return exitImportBatch.get()
        return exitImportBatch.updateAndGet { batch ->
            if (batch.inFlight > 0 && connectionRecovery.isCurrentGeneration(walletGeneration)) {
                batch.copy(overlappedCredit = OverlappedImportCredit(walletGeneration))
            } else {
                batch
            }
        }
    }

    private fun reconcileImportedExitStateAfterCredit(walletGeneration: Long?) {
        if (!connectionRecovery.isCurrentGeneration(walletGeneration)) return
        val snapshot = noteOverlappedExitImportCredit(walletGeneration)
        // Defer reconciliation until active imports drain so we neither race an in-flight import nor arm a stale flag.
        if (snapshot.inFlight > 0) return
        if (connectionRecovery.isCurrentGeneration(walletGeneration) && unreconciledExitImport.get() != null) {
            reconcileImportedExitStateInBackground()
        }
    }

    private fun reconcileImportedExitStateInBackground() {
        if (unreconciledExitImport.get() == null) return
        if (!hasQueuedExitReconcile.compareAndSet(false, true)) return
        scope.launch {
            var lockAcquired = false
            try {
                reconcileImportedExitState(
                    signalExitBackup = true,
                    onLockAcquired = {
                        lockAcquired = true
                        hasQueuedExitReconcile.set(false)
                    },
                )
            } finally {
                if (!lockAcquired) hasQueuedExitReconcile.set(false)
            }
        }
    }

    // The event carries its outcome, so a failed balance read never holds back its settlement.
    private suspend fun refreshAfter(payment: Payment, walletGeneration: Long?) {
        val completedPaymentWallet = walletGeneration.takeIf { payment.status == PaymentStatus.COMPLETED }
        runSuspendCatching { refresh(completedPaymentWallet) }
            .onFailure { Logger.warn("Failed to refresh Spark after payment '${payment.id}'", it, context = TAG) }
    }

    // Once the wallet of [walletGeneration] is wiped, nothing more of the payment is recorded, released or reported.
    private suspend fun settlePayment(payment: Payment, walletGeneration: Long?) {
        if (!connectionRecovery.isCurrentGeneration(walletGeneration)) return
        // An earlier attempt's failure, or one during Spark's send call, leaves the send pending until its own outcome,
        // its call's result or its invoice's expiry settles it.
        payment.sendHash(PaymentStatus.FAILED)?.takeIf { isHeldFrom(payment) }?.let {
            trySettleUncertainSend(it)
            return
        }
        // A failure of an attempt that Spark's list shows another attempt deciding, as pending, paid or a later
        // failure, settles nothing.
        payment.sendHash(PaymentStatus.FAILED)?.let { hash ->
            val deciding = runSuspendCatching { listPayments() }.getOrNull()?.latestSend(hash)
            if (isToldPaid(hash) || deciding != null && deciding.id != payment.id) return
            if (!connectionRecovery.isCurrentGeneration(walletGeneration)) return
        }
        val isOwnAttempt = payment.sendHash()?.let { sendHold(it.lowercase())?.attemptId == payment.id } == true
        recordActivity(payment, walletGeneration, settlesJournal = false, isOwnAttempt = isOwnAttempt)
        val isRetried = payment.sendHash()?.let { hash ->
            val isFailed = payment.status == PaymentStatus.FAILED
            val isReleased = isFailed && listedLightningSend(hash).let {
                it == SparkLightningSend.NotFound || (it as? SparkLightningSend.Found)?.status == PaymentStatus.FAILED
            }
            // The event settles a send whose outcome was unknown, so retries of its invoice are no longer held. A send
            // enters Spark's send call under the same lock, so a retry started since the checks above keeps its hold
            // and saved send, and reports its own outcome.
            holdRestoreMutex.withLock {
                if (isFailed && isHeldFrom(payment)) return@withLock true
                // The look above can be the first to show another attempt paid, whose outcome a hold then ends with.
                if (isFailed && isToldPaid(hash)) return@withLock true
                if (!connectionRecovery.isCurrentGeneration(walletGeneration)) return
                uncertainSends.remove(hash.lowercase())
                if (restoredAtStart.remove(hash.lowercase())) reportedSendIds.add(payment.id)
                bestEffort("end the hold of Spark send '$hash'") { cacheStore.removeSparkUncertainSend(hash) }
                if (isReleased) {
                    bestEffort("drop the hash of Spark send '$hash'") { cacheStore.removeSparkSendHash(hash) }
                }
                false
            }
        } ?: false
        if (isRetried) return
        // The poll may have reported this payment's outcome already.
        if (payment.sendHash() != null && !claimReport(payment.id, walletGeneration)) return
        report(payment.toNodeEvent(), walletGeneration)
    }

    /**
     * Records [payment] as activity and returns whether it is saved; a failed write is kept in [unsavedPayments]. Once
     * the wallet of [walletGeneration] is wiped, also while its row is put together, nothing is written. Only
     * Spark's list or its send response [settlesJournal]: a payment event can come before the list holds the
     * withdrawal, which recovery reads, so its journal stays open until the list shows it. A failure of the send's own
     * attempt [isOwnAttempt] writes its details, which another attempt's failure leaves as they are.
     */
    private suspend fun recordActivity(
        payment: Payment,
        walletGeneration: Long?,
        settlesJournal: Boolean = true,
        isOwnAttempt: Boolean = false,
    ): Boolean {
        (payment.details as? PaymentDetails.Withdraw)?.let {
            return recordWithdrawal(payment, it, walletGeneration, settlesJournal)
        }
        payment.orchestraInfo()?.let { return recordUsdtSend(payment, it, walletGeneration) }
        val lightning = payment.details as? PaymentDetails.Lightning ?: return true
        if (payment.status == PaymentStatus.PENDING && payment.paymentType == SparkPaymentType.RECEIVE) {
            return true
        }
        val id = lightning.htlcDetails.paymentHash
        // Noted before anyone hears of it: the list can still show only an earlier try, and the row may not save.
        if (payment.status == PaymentStatus.COMPLETED && payment.paymentType == SparkPaymentType.SEND) {
            notePaid(id, payment, walletGeneration)
        }
        val isOwn = payment.status == PaymentStatus.FAILED &&
            (isOwnAttempt || payment.id in cacheStore.data.first().sparkUnsavedOwnFailures)
        // A send in doubt or in Spark's send call shows as pending until Spark settles it, whatever another attempt on
        // its invoice failed with.
        if (payment.status == PaymentStatus.FAILED && !isOwnAttempt && isHeldFrom(payment)) {
            return true
        }
        // Read before the row: once Send sets the comment on the row it drops it here, so one of the two reads has it.
        val comment = pendingComment(payment, id)
        // A failed read would drop the stored note, contact and seen time, so the write waits for the next refresh.
        val stored = activityRepo.get().getActivity(id).getOrElse {
            noteUnsaved(payment.id, isOwn, walletGeneration)
            return false
        }
        val existing = (stored as? Activity.Lightning)?.v1
        // Another attempt of the same invoice, on either rail, already paid it.
        if (existing?.status == PaymentState.SUCCEEDED && payment.status != PaymentStatus.COMPLETED) {
            markUnsavedOwnFailure(payment.id, isUnsaved = false)
            return true
        }
        // A failure, possibly an earlier attempt's, only fails the send's row, which keeps its own details.
        val failedRow = existing?.takeIf {
            payment.status == PaymentStatus.FAILED && it.txType == PaymentType.SENT && !isOwn
        }
        if (failedRow?.status == PaymentState.FAILED) return true
        val activity = failedRow?.copy(status = PaymentState.FAILED) ?: LightningActivity.create(
            id = id,
            txType = when (payment.paymentType) {
                SparkPaymentType.SEND -> PaymentType.SENT
                SparkPaymentType.RECEIVE -> PaymentType.RECEIVED
            },
            status = when (payment.status) {
                PaymentStatus.COMPLETED -> PaymentState.SUCCEEDED
                PaymentStatus.PENDING -> PaymentState.PENDING
                PaymentStatus.FAILED -> PaymentState.FAILED
            },
            value = payment.amount.toLong().toULong(),
            invoice = lightning.invoice,
            timestamp = payment.timestamp,
            fee = payment.fees.toLong().toULong(),
            // A note stored on the activity, such as an LNURL comment, outlives the invoice's description.
            message = existing?.message?.takeIf { it.isNotEmpty() } ?: lightning.description.orEmpty(),
            preimage = lightning.htlcDetails.preimage,
            contact = existing?.contact ?: paykitContact(payment, id),
            seenAt = existing?.seenAt,
        ).withPendingMessage(comment, lightning.description)
            .withSwapHold(cacheStore.data.first().paykitSwapHolds[id.lowercase()], lightning.description)
            .withRequestNote(cacheStore.data.first().paykitRequestNotes[id.lowercase()])
        if (!connectionRecovery.isCurrentGeneration(walletGeneration)) return false
        val saved = activityRepo.get().upsertActivity(Activity.Lightning(activity)).isSavedOrDeleted()
        if (!saved) {
            noteUnsaved(payment.id, isOwn, walletGeneration)
            return false
        }
        if (!connectionRecovery.isCurrentGeneration(walletGeneration)) return false
        unsavedPayments.remove(payment.id)
        markUnsavedOwnFailure(payment.id, isUnsaved = false)
        dropPendingComment(id, saved = comment.takeIf { failedRow == null })
        if (activity.contact == null) linkContactKeptSince(payment, id)
        if (payment.paymentType == SparkPaymentType.SEND && payment.fees.toLong() == 0L) {
            sendsRecordedWithoutFee.add(payment.id)
        } else {
            sendsRecordedWithoutFee.remove(payment.id)
        }
        return true
    }

    /** Whether an activity needs no other write: it is saved, or the user deleted it. */
    private fun Result<Unit>.isSavedOrDeleted() = isSuccess || exceptionOrNull() is ActivityDeletedError

    /** Keeps [paymentId] for the next refresh to save, unless the wallet of [walletGeneration] was wiped meanwhile. */
    private suspend fun noteUnsaved(paymentId: String, isOwn: Boolean, walletGeneration: Long?) {
        if (!connectionRecovery.isCurrentGeneration(walletGeneration)) return
        unsavedPayments.add(paymentId)
        if (isOwn) markUnsavedOwnFailure(paymentId, isUnsaved = true)
    }

    /**
     * Keeps [paymentId] as an own failure whose row is still to save, or drops it. A failed cache write only loses
     * that detail, so it never stops the settlement, hold release or report around it.
     */
    private suspend fun markUnsavedOwnFailure(paymentId: String, isUnsaved: Boolean) {
        runSuspendCatching {
            if (isUnsaved) {
                cacheStore.addSparkUnsavedOwnFailure(paymentId)
            } else {
                cacheStore.removeSparkUnsavedOwnFailure(paymentId)
            }
        }.onFailure { Logger.warn("Failed to update Spark own failure '$paymentId'", it, context = TAG) }
    }

    /**
     * Records a withdrawal to a Paykit contact as an on-chain send, settling the journal entry it matches. Transfers to
     * Savings have no row here: the node lists their arrival as the transfer.
     */
    private suspend fun recordWithdrawal(
        payment: Payment,
        withdraw: PaymentDetails.Withdraw,
        walletGeneration: Long?,
        settlesJournal: Boolean,
    ): Boolean {
        val txid = withdraw.txId
        // A failed read would drop the stored contact and seen time, so the write waits for the next refresh.
        val stored = activityRepo.get().getActivity(txid).getOrElse {
            unsavedPayments.add(payment.id)
            return false
        }
        val existing = (stored as? Activity.Onchain)?.v1?.takeIf { it.txType == PaymentType.SENT }
        val cache = cacheStore.data.first()
        val journal = cache.pendingSparkWithdrawal?.takeIf { it.matches(payment) }
        if (existing == null && journal == null) return true
        // A Paykit payment's withdrawal carries no contact: its payee is kept once Paykit reports it.
        val payee = cache.paidContact(txid).takeUnless { cache.isContactDetached(txid, WalletScope.default) }
        val activity = OnchainActivity.create(
            id = txid,
            txType = PaymentType.SENT,
            txId = txid,
            value = payment.amount.toLong().toULong(),
            fee = payment.fees.toLong().toULong(),
            address = withdraw.destinationAddress,
            timestamp = payment.timestamp,
            // Spark completes a withdrawal before its payout is mined, so only the chain confirms it.
            confirmed = existing?.confirmed == true,
            doesExist = payment.status != PaymentStatus.FAILED,
            contact = existing?.contact ?: journal?.contact ?: payee,
            seenAt = existing?.seenAt,
        )
        if (!connectionRecovery.isCurrentGeneration(walletGeneration)) return false
        // The journal stays until the activity is saved, so a failed save is retried from Spark's list and on refresh.
        val upserted = activityRepo.get().upsertActivity(Activity.Onchain(activity))
            .onFailure { Logger.warn("Failed to record Spark withdrawal '$txid'", it, context = TAG) }
        val isDeleted = upserted.exceptionOrNull() is ActivityDeletedError
        val saved = upserted.isSuccess || isDeleted
        if (!saved) {
            unsavedPayments.add(payment.id)
            return false
        }
        unsavedPayments.remove(payment.id)
        if (activity.contact == null) linkContactKeptSince(payment, txid)
        // A pending withdrawal can still fail, so only a completed or failed one closes its journal.
        if (journal != null && settlesJournal && payment.status != PaymentStatus.PENDING) {
            // The tags picked on Confirm travel with the journal, so a recovered withdrawal keeps them too.
            // A failed tag write keeps the journal, so the next refresh tags it again; a deleted activity takes none.
            if (journal.tags.isNotEmpty() && !isDeleted) {
                activityRepo.get().addTagsToActivity(txid, journal.tags).onFailure {
                    Logger.warn("Failed to tag Spark withdrawal '$txid'", it, context = TAG)
                    unsavedPayments.add(payment.id)
                    return false
                }
            }
            val sentTxid = txid.takeIf { payment.status == PaymentStatus.COMPLETED }
            if (clearJournal(journal, sentTxid)) {
                _withdrawalSettlements.emit(SparkWithdrawalSettlement(journal.address, journal.amountSats, sentTxid))
            }
        }
        return true
    }

    /**
     * Links the send just saved as [activityId] without a contact to the one it paid, if Paykit reported that only
     * while the activity was written from an earlier read.
     */
    private suspend fun linkContactKeptSince(payment: Payment, activityId: String) {
        if (payment.paymentType != SparkPaymentType.SEND) return
        val contact = paykitContact(payment, activityId) ?: return
        activityRepo.get().setContactIfNone(contact, activityId)
    }

    private suspend fun pendingComment(payment: Payment, paymentHash: String): String? =
        paymentHash.takeIf { payment.paymentType == SparkPaymentType.SEND }
            ?.let { cacheStore.data.first().pendingLightningMessages[it] }

    private suspend fun dropPendingComment(paymentHash: String, saved: String?) {
        if (saved == null) return
        bestEffort("drop the comment of Spark send '$paymentHash'") {
            cacheStore.removePendingLightningMessage(paymentHash)
        }
    }

    private suspend fun paykitContact(payment: Payment, paymentHash: String): String? {
        val cache = cacheStore.data.first()
        if (payment.status == PaymentStatus.FAILED || cache.isContactDetached(paymentHash, WalletScope.default)) {
            return null
        }
        if (payment.paymentType == SparkPaymentType.SEND) return cache.paidContact(paymentHash)
        return runSuspendCatching { contactResolver.get().contactPublicKeyForPrivateInvoicePaymentHash(paymentHash) }
            .onFailure { Logger.warn("Failed to resolve contact of Spark receive '$paymentHash'", it, context = TAG) }
            .getOrNull()
    }

    private fun Payment.toNodeEvent(): Event? {
        val lightning = details as? PaymentDetails.Lightning ?: return null
        val hash = lightning.htlcDetails.paymentHash
        val amountMsat = amount.toLong().toULong() * MSATS_PER_SAT
        return when (paymentType to status) {
            SparkPaymentType.RECEIVE to PaymentStatus.COMPLETED ->
                Event.PaymentReceived(hash, hash, amountMsat, emptyList())
            SparkPaymentType.SEND to PaymentStatus.COMPLETED ->
                Event.PaymentSuccessful(
                    hash,
                    hash,
                    lightning.htlcDetails.preimage,
                    fees.toLong().toULong() * MSATS_PER_SAT
                )
            SparkPaymentType.SEND to PaymentStatus.FAILED ->
                Event.PaymentFailed(hash, hash, PaymentFailureReason.UNEXPECTED_ERROR)
            else -> null
        }
    }
}

private fun PrepareSendPaymentResponse.withdrawalQuote(): SendOnchainFeeQuote =
    (paymentMethod as SendPaymentMethod.BitcoinAddress).feeQuote

/** A withdrawal to a Paykit contact that started and that Spark's payment list has not settled yet. */
@Serializable
data class PendingSparkWithdrawal(
    val address: String,
    val amountSats: ULong,
    val contact: String?,
    /** Withdrawals to [address] listed before this attempt, which never settle it. */
    val earlierTxids: Set<String> = emptySet(),
    val tags: List<String> = emptyList(),
    /** Epoch seconds the attempt started, which keeps it open while Spark may still list it. */
    val startedAt: Long = 0,
    /** The idempotency key the send passed, which Spark keeps as the payment's id. */
    val paymentId: String? = null,
) {
    /**
     * Whether Spark lists [payment] for this attempt: by [paymentId], also while Spark lists it without withdrawal
     * details, or by address and amount.
     */
    fun matches(payment: Payment): Boolean {
        if (paymentId != null && payment.id == paymentId) return true
        val withdraw = payment.details as? PaymentDetails.Withdraw ?: return false
        return address.isSameAddress(withdraw.destinationAddress) && amountSats == payment.amount.toLong().toULong() &&
            withdraw.txId !in earlierTxids
    }
}

/**
 * A deposit the transfer flow sent, kept until Spark claims it: its amount, when it was sent in epoch seconds, the
 * Instant fee ceiling the user approved, and where its claim stood with the user's choice over a changed fee.
 */
@Serializable
data class SparkSentDeposit(
    val amountSats: ULong,
    val sentAt: Long,
    /** The hardware wallet that sent it, whose activity says when a fee bump replaced it; null for Savings. */
    val walletId: String? = null,
    val ceilingSats: ULong = 0uL,
    /** Null until the transfer flow follows its claim: such a deposit shows as pending but isn't followed again. */
    val step: Step? = null,
    /** The offer whose early fee the user is asked to approve when [step] is [Step.Repriced]. */
    val repricedOffer: SparkClaimOffer.Choice? = null,
    val choice: SparkClaimChoice? = null,
    /** The output an early claim was attempted for, whose fee cap Wait clears. */
    val earlyClaimVout: UInt? = null,
) {
    /** Where a saved claim stood; a claimed deposit is no longer kept. */
    enum class Step { Looking, Adding, Repriced, Unavailable, Later, NotSeen }

    fun withClaim(claim: SparkDepositClaim?, choice: SparkClaimChoice?, earlyClaimVout: UInt?) = copy(
        step = when (claim) {
            null -> null
            SparkDepositClaim.Looking, SparkDepositClaim.Claimed -> Step.Looking
            SparkDepositClaim.Adding -> Step.Adding
            is SparkDepositClaim.Repriced -> Step.Repriced
            SparkDepositClaim.Unavailable -> Step.Unavailable
            SparkDepositClaim.Later -> Step.Later
            SparkDepositClaim.NotSeen -> Step.NotSeen
        },
        repricedOffer = (claim as? SparkDepositClaim.Repriced)?.offer,
        choice = choice,
        earlyClaimVout = earlyClaimVout,
    )

    fun toDepositClaim(): SparkDepositClaim? = when (step) {
        null -> null
        Step.Looking -> SparkDepositClaim.Looking
        Step.Adding -> SparkDepositClaim.Adding
        Step.Repriced -> repricedOffer?.let { SparkDepositClaim.Repriced(it) } ?: SparkDepositClaim.Looking
        Step.Unavailable -> SparkDepositClaim.Unavailable
        Step.Later -> SparkDepositClaim.Later
        Step.NotSeen -> SparkDepositClaim.NotSeen
    }
}

/** A withdrawal that Spark sent as [txid]. */
@Serializable
data class SentSparkWithdrawal(
    val address: String,
    val amountSats: ULong,
    val txid: String,
    /** Whether Spark listed it as pending when last asked, so it can still fail. */
    val isPending: Boolean = false,
)

/** A journaled withdrawal to [address] closed: sent as [txid], or never sent when [txid] is null. */
data class SparkWithdrawalSettlement(
    val address: String,
    val amountSats: ULong,
    val txid: String?,
)

/** What became of a Spark withdrawal attempt, from Spark's payment list. */
sealed interface SparkWithdrawalOutcome {
    data class Sent(val txid: String) : SparkWithdrawalOutcome

    /** Spark synced, holds no withdrawal for the attempt and has none settling: it never sent. */
    data object Unsent : SparkWithdrawalOutcome

    data object Unknown : SparkWithdrawalOutcome
}

private class PreparedWithdrawal(
    val address: String,
    val balanceSats: ULong,
    val response: PrepareSendPaymentResponse,
)

data class SparkState(
    val isSupported: Boolean = false,
    val isReady: Boolean = false,
    /** Spark synced its payments at least once since it connected, so its payment list is complete. */
    val hasSynced: Boolean = false,
    /** Spark read its balance and payments at least once, so they stay shown while it cannot connect. */
    val hasReadState: Boolean = false,
    /** It has read them since it [hasSynced]: before that the balance can read 0 with the funds still there. */
    val hasReadSinceSync: Boolean = false,
    /** It read [balanceSats] after a sync since the app started or came back, and no sync or read failed since. */
    val isBalanceCurrent: Boolean = false,
    /** The last start failed; the next start clears it when it begins. */
    val hasStartFailed: Boolean = false,
    /** What Spark read, which sends and withdrawals use. */
    val balanceSats: ULong = 0uL,
    /**
     * The balance shown while Spark reads 0 after a failed withdrawal or a failed sync, with the funds likely still
     * there; null once Spark reads a balance again or syncs after the failure, and after a full withdrawal, whose 0 is
     * real. Never offered to a send.
     */
    val keptBalanceSats: ULong? = null,
    /** Deposits seen on-chain that Spark claims into [balanceSats] after 3 confirmations. */
    val pendingDepositSats: ULong = 0uL,
    val deposits: ImmutableList<SparkDeposit> = persistentListOf(),
    val withdrawals: ImmutableList<SparkWithdrawal> = persistentListOf(),
    val recoverableFundsSats: ULong = 0uL,
    /** An emergency exit is moving the balance on-chain: Spark then neither sends nor receives. */
    val isExiting: Boolean = false,
    /** An emergency exit is starting, which [isExiting] says too, and its record isn't saved or taken over yet. */
    val isHeldForExit: Boolean = false,
) {
    /** The most Spark can send once its service fee is paid, so a payment near the full balance isn't offered. */
    val sendableSats: ULong get() = if (isExiting) 0uL else SparkFees.sendableSats(balanceSats)

    /** Spark can take payments and transfers: connected, and no emergency exit runs. */
    val isUsable: Boolean get() = isReady && !isExiting

    /** The balance Spending counts; during an emergency exit it is in transfer to Savings instead. */
    val spendingSats: ULong get() = if (isExiting) 0uL else balanceSats

    /** Whether Spark is ready and can send [amountSats] once its service fee is paid. */
    fun canSend(amountSats: ULong): Boolean = isReady && sendableSats >= amountSats

    /** Whether [balanceSats] is what Spark holds now, and no deposit or exit under way still changes it. */
    val isBalanceSettled: Boolean
        get() = isUsable && isBalanceCurrent && keptBalanceSats == null && pendingDepositSats == 0uL &&
            deposits.all { it.isClaimed }

    /** The balance shown in Spending and on the Spark connection, which [keptBalanceSats] stands in for. */
    val shownBalanceSats: ULong get() = keptBalanceSats ?: balanceSats

    /** The [spendingSats] shown in Spending, which [keptBalanceSats] stands in for. */
    val shownSpendingSats: ULong get() = if (isExiting) 0uL else shownBalanceSats

    /** The deposit whose progress the transfer banner opens: the first one Spark has not claimed yet. */
    val inProgressDepositTxid: String? get() = deposits.firstOrNull { !it.isClaimed }?.txid
}

object SparkFees {
    /** Spark keeps 0.25% of a Lightning send as its service fee, on top of routing. */
    const val SERVICE_FEE_PPM = 2_500uL

    private const val PPM = 1_000_000uL

    /** The largest amount whose fee, rounded up, fits beside it: `amount + ceil(amount * ppm / 1e6) <= balance`. */
    fun sendableSats(balanceSats: ULong): ULong {
        val sendable = balanceSats.safe() * PPM.safe() / (PPM + SERVICE_FEE_PPM)
        return if (sendable == 0uL || sendable.safe() + serviceFeeSats(sendable).safe() <= balanceSats) {
            sendable
        } else {
            sendable - 1uL
        }
    }

    fun serviceFeeSats(amountSats: ULong): ULong = (amountSats.safe() * SERVICE_FEE_PPM.safe() + (PPM - 1uL)) / PPM
}

/** Spark's record of a Lightning send. */
sealed interface SparkLightningSend {
    /** Spark is supported but cannot list its payments yet. */
    data object Unavailable : SparkLightningSend

    data object NotFound : SparkLightningSend

    /** [timestampSeconds] is when Spark listed the payment; a send it holds back has none yet. */
    data class Found(
        val status: PaymentStatus,
        val preimage: String?,
        val timestampSeconds: ULong? = null,
    ) : SparkLightningSend
}

/** How a Lightning send of Spark's stands, and the fee Spark lists for it, if it lists one. */
data class SparkSendStatus(val status: PaymentStatus, val feePaidMsat: ULong? = null)

/** A Lightning payment Spark sent or is sending, by its invoice's hash and the amount paid to the payee. */
data class SparkSentLightning(val paymentHash: String, val sats: ULong, val settled: Boolean)

/** A Lightning payment Spark received: its amount, and when Spark listed it, in epoch seconds. */
data class SparkReceivedLightning(val sats: ULong, val timestampSeconds: ULong)

/** A Transfer to Savings out of Spark, with what Spark kept for it. */
data class SparkWithdrawal(
    val txid: String,
    val amountSats: ULong,
    val feeSats: ULong,
)

/** An on-chain deposit into Spark: pending until Spark claims it after 3 confirmations. */
data class SparkDeposit(
    val txid: String,
    val amountSats: ULong,
    val isClaimed: Boolean,
    val feeSats: ULong = 0uL,
    val claimedAt: ULong? = null,
    /** Whether Spark lists it, rather than only the app that just broadcast it. */
    val isListed: Boolean = true,
)

/**
 * How a deposit into Spark can be claimed. The provider decides per deposit whether to credit it early, at 0
 * confirmations or 1-2, for a fee above the standard claim's at 3 confirmations.
 */
sealed interface SparkClaimOffer {
    val txid: String
    val vout: UInt

    /** No early claim is offered, so Spark claims it at [confirmations] for [feeSats]. */
    data class Standard(
        override val txid: String,
        override val vout: UInt,
        val feeSats: ULong,
        val confirmations: UInt,
    ) : SparkClaimOffer

    /** The early claim fits this wallet's fee cap, so Spark claims it at [confirmations] by itself. */
    data class Automatic(
        override val txid: String,
        override val vout: UInt,
        val feeSats: ULong,
        val confirmations: UInt,
    ) : SparkClaimOffer

    /** The early claim costs more than the cap, so it waits for the user to accept [earlyFeeSats]. */
    @Serializable
    data class Choice(
        override val txid: String,
        override val vout: UInt,
        val earlyFeeSats: ULong,
        val earlyConfirmations: UInt,
        val standardFeeSats: ULong,
        val standardConfirmations: UInt,
    ) : SparkClaimOffer

    companion object {
        fun from(txid: String, vout: UInt, quote: FetchClaimDepositQuoteResponse): SparkClaimOffer {
            val mature = quote.mature
            val early = quote.instant
                ?: return Standard(txid, vout, mature.feeSats, mature.confirmationsRequired)
            val cap = early.maxFeeSats
            if (cap != null && early.feeSats <= cap) {
                return Automatic(txid, vout, early.feeSats, early.confirmationsRequired)
            }
            return Choice(
                txid = txid,
                vout = vout,
                earlyFeeSats = early.feeSats,
                earlyConfirmations = early.confirmationsRequired,
                standardFeeSats = mature.feeSats,
                standardConfirmations = mature.confirmationsRequired,
            )
        }
    }
}

/** What accepting an early claim did. */
sealed interface SparkEarlyClaim {
    /** The claim is submitted and the deposit reaches the balance shortly. */
    data object Claimed : SparkEarlyClaim

    /** Not offered at this depth yet; Spark claims it early once a confirmation brings the offer. */
    data object Waiting : SparkEarlyClaim

    /** The provider now asks [requiredFeeSats], more than was accepted. */
    data class Repriced(val requiredFeeSats: ULong) : SparkEarlyClaim

    /** The provider declined it, so Spark claims the deposit at 3 confirmations. */
    data object Declined : SparkEarlyClaim

    companion object {
        fun from(outcome: ClaimDepositOutcome): SparkEarlyClaim = when (outcome) {
            is ClaimDepositOutcome.Settled, ClaimDepositOutcome.Submitted -> Claimed
            is ClaimDepositOutcome.Deferred -> when (val reason = outcome.reason) {
                ClaimDeferredReason.NoEarlyClaimAvailable -> Waiting
                is ClaimDeferredReason.MaxFeeExceeded -> Repriced(reason.requiredFeeSats)
                is ClaimDeferredReason.ProviderDeclined -> Declined
            }
        }
    }
}

/** How fast the user wants a deposit in the spending balance. */
enum class SparkClaimSpeed {
    /** Pays the provider to add it before confirmations, up to the ceiling the user accepted. */
    Instant,

    /** Waits for 3 confirmations, at the lower fee of the claim at maturity. */
    Later,
}

/** What the user chose over a changed fast transfer fee. */
@Serializable
enum class SparkClaimChoice { Approved, Waited }

/** Where the claim of a deposit the user sent stands. */
sealed interface SparkDepositClaim {
    /** Spark has not listed the deposit yet, or offers no early claim at this depth. */
    data object Looking : SparkDepositClaim

    /** The early claim is under way and the deposit reaches the balance shortly. */
    data object Adding : SparkDepositClaim

    /** The deposit is in the spending balance. */
    data object Claimed : SparkDepositClaim

    /** The early claim now costs more than the user accepted; it waits for the user to pay it or wait. */
    data class Repriced(val offer: SparkClaimOffer.Choice) : SparkDepositClaim

    /** No early claim for this deposit, so Spark adds it after 3 confirmations. */
    data object Unavailable : SparkDepositClaim

    /** The user chose to wait for 3 confirmations. */
    data object Later : SparkDepositClaim

    /** Spark did not list the deposit in time; it still adds it after 3 confirmations. */
    data object NotSeen : SparkDepositClaim

    /** Whether nothing more is asked of the provider for this deposit. */
    val isFinal: Boolean get() = this !is Looking && this !is Adding
}

/** What an Instant transfer does with the claim [SparkClaimOffer] Spark has for its deposit. */
sealed interface SparkClaimStep {
    /** Not listed yet: look again. */
    data object KeepLooking : SparkClaimStep

    /** The early claim fits the user's cap, so Spark makes it by itself. */
    data object Adding : SparkClaimStep

    /** No early claim on offer. */
    data object Unavailable : SparkClaimStep

    /** Within the ceiling the user accepted: claim it now. */
    data class ClaimEarly(val offer: SparkClaimOffer.Choice) : SparkClaimStep

    /** Above the ceiling: ask the user. */
    data class Ask(val offer: SparkClaimOffer.Choice) : SparkClaimStep

    companion object {
        fun of(offer: SparkClaimOffer?, ceilingSats: ULong): SparkClaimStep = when (offer) {
            null -> KeepLooking
            is SparkClaimOffer.Automatic -> Adding
            is SparkClaimOffer.Standard -> Unavailable
            is SparkClaimOffer.Choice if offer.earlyFeeSats <= ceilingSats -> ClaimEarly(offer)
            is SparkClaimOffer.Choice -> Ask(offer)
        }
    }
}

internal fun SdkException.InvalidInput.isBelowMinimum(): Boolean =
    v1.startsWith("Amount is below the minimum", ignoreCase = true)

/**
 * Spark refuses a withdrawal whose refreshed fee quote costs more than the prepared one, even at its slowest speed,
 * with this input error before it withdraws (`affordable_speed` in the 0.28.0 SDK's `send/bitcoin_address.rs`).
 */
internal fun Throwable.isWithdrawalFeeRise(): Boolean =
    this is SdkException.InvalidInput && v1.contains("onchain fee rose to", ignoreCase = true)

/**
 * Spark fails a send with this error when it holds the balance but can't select leaves to spend, for instance right
 * after a payment to Spark lands (`select_leaves_with_retry` in the 0.28.3 SDK's `spark-wallet/src/wallet.rs`). The SDK
 * selects leaves again after an operator error, so the error can follow a transfer the send committed.
 */
internal fun Throwable.isLeafSelectionFailure(): Boolean =
    this is SdkException.SparkException && v1.contains("Failed to select leaves after all retries", ignoreCase = true)

/** Spark refuses an expired Lightning invoice with this input error, at prepare and again at send. */
internal fun Throwable.isInvoiceExpired(): Boolean =
    this is SdkException.InvalidInput && v1.contains("invoice has expired", ignoreCase = true)

/** What accepting the early claim of [offer] leaves the deposit at. */
fun SparkEarlyClaim.toDepositClaim(offer: SparkClaimOffer.Choice): SparkDepositClaim = when (this) {
    SparkEarlyClaim.Claimed -> SparkDepositClaim.Adding
    SparkEarlyClaim.Waiting -> SparkDepositClaim.Looking
    is SparkEarlyClaim.Repriced -> SparkDepositClaim.Repriced(offer.copy(earlyFeeSats = requiredFeeSats))
    SparkEarlyClaim.Declined -> SparkDepositClaim.Unavailable
}

/** What became of restored exit data waiting for Spark to import it. */
sealed interface StagedExitImport {
    data object NothingStaged : StagedExitImport
    data object Imported : StagedExitImport

    /** Spark is not connected, or the import failed for a reason that may pass. */
    data object Pending : StagedExitImport

    /** Spark can never import [exitState], restored for [network]. */
    data class Rejected(val exitState: String, val network: String) : StagedExitImport
}
