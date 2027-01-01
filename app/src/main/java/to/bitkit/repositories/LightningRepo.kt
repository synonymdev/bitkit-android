package to.bitkit.repositories

import androidx.compose.runtime.Stable
import com.synonym.bitkitcore.AddressType
import com.synonym.bitkitcore.ClosedChannelDetails
import com.synonym.bitkitcore.FeeRates
import com.synonym.bitkitcore.LightningInvoice
import com.synonym.bitkitcore.LnurlException
import com.synonym.bitkitcore.LnurlPayData
import com.synonym.bitkitcore.OnchainWalletException
import com.synonym.bitkitcore.PreActivityMetadata
import com.synonym.bitkitcore.Scanner
import com.synonym.bitkitcore.createWithdrawCallbackUrl
import com.synonym.bitkitcore.lnurlAuth
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import org.lightningdevkit.ldknode.Address
import org.lightningdevkit.ldknode.BalanceDetails
import org.lightningdevkit.ldknode.BestBlock
import org.lightningdevkit.ldknode.Bolt11Invoice
import org.lightningdevkit.ldknode.ChannelDetails
import org.lightningdevkit.ldknode.ClosureReason
import org.lightningdevkit.ldknode.Event
import org.lightningdevkit.ldknode.NodeException
import org.lightningdevkit.ldknode.NodeStatus
import org.lightningdevkit.ldknode.PaymentDetails
import org.lightningdevkit.ldknode.PaymentDirection
import org.lightningdevkit.ldknode.PaymentHash
import org.lightningdevkit.ldknode.PaymentId
import org.lightningdevkit.ldknode.PaymentKind
import org.lightningdevkit.ldknode.PaymentStatus
import org.lightningdevkit.ldknode.PeerDetails
import org.lightningdevkit.ldknode.Txid
import to.bitkit.async.appScope
import to.bitkit.data.CacheStore
import to.bitkit.data.ProfileRemovalStore
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.backup.VssBackupClientLdk
import to.bitkit.data.backup.VssClientCoordinator
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.isWipePendingOrUnreadable
import to.bitkit.data.keychain.requireWalletRestoreComplete
import to.bitkit.data.withRequiredNativeSegwitMonitoring
import to.bitkit.di.BgDispatcher
import to.bitkit.env.Defaults
import to.bitkit.env.Env
import to.bitkit.ext.calculateRemoteBalance
import to.bitkit.ext.channelId
import to.bitkit.ext.getSatsPerVByteFor
import to.bitkit.ext.latestSpendingTxid
import to.bitkit.ext.nowMillis
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.totalNextOutboundHtlcLimitSats
import to.bitkit.models.ALL_ADDRESS_TYPE_STRINGS
import to.bitkit.models.CoinSelectionPreference
import to.bitkit.models.DEFAULT_ADDRESS_TYPE_STRING
import to.bitkit.models.ElectrumServer
import to.bitkit.models.NATIVE_WITNESS_TYPES
import to.bitkit.models.Network
import to.bitkit.models.NodeEvent
import to.bitkit.models.NodeLifecycleState
import to.bitkit.models.PaymentEvent
import to.bitkit.models.ReceiveLiquidityDecision
import to.bitkit.models.TransactionSpeed
import to.bitkit.models.WalletScope
import to.bitkit.models.addressTypeFromAddress
import to.bitkit.models.safe
import to.bitkit.models.satsToMsat
import to.bitkit.models.toAddressType
import to.bitkit.models.toCoinSelectAlgorithm
import to.bitkit.models.toCoreNetwork
import to.bitkit.models.toNodeEvent
import to.bitkit.models.toSettingsString
import to.bitkit.onchain.OnchainAccount
import to.bitkit.onchain.OnchainAddress
import to.bitkit.onchain.OnchainBackend
import to.bitkit.onchain.OnchainBalance
import to.bitkit.onchain.OnchainBalanceReading
import to.bitkit.onchain.OnchainBroadcastStatus
import to.bitkit.onchain.OnchainCoinSelection
import to.bitkit.onchain.OnchainError
import to.bitkit.onchain.OnchainHandedOn
import to.bitkit.onchain.OnchainKeychain
import to.bitkit.onchain.OnchainListing
import to.bitkit.onchain.OnchainOutpoint
import to.bitkit.onchain.OnchainPaymentNoLongerDropped
import to.bitkit.onchain.OnchainPendingBroadcastEntry
import to.bitkit.onchain.OnchainPreparedReceipt
import to.bitkit.onchain.OnchainReader
import to.bitkit.onchain.OnchainReadiness
import to.bitkit.onchain.OnchainRebroadcastOutcome
import to.bitkit.onchain.OnchainSendAllQuote
import to.bitkit.onchain.OnchainSendOutcome
import to.bitkit.onchain.OnchainSendWallet
import to.bitkit.onchain.OnchainSpender
import to.bitkit.onchain.OnchainSyncReason
import to.bitkit.onchain.OnchainTxidFollower
import to.bitkit.onchain.OnchainTypeUse
import to.bitkit.onchain.OnchainUtxo
import to.bitkit.onchain.OnchainWalletNotOpen
import to.bitkit.onchain.OnchainWalletStarter
import to.bitkit.onchain.PreparedOnchainSend
import to.bitkit.onchain.redacted
import to.bitkit.onchain.sameOnchainAddress
import to.bitkit.services.CoreService
import to.bitkit.services.ElectrumProbeService
import to.bitkit.services.LightningService
import to.bitkit.services.LnurlService
import to.bitkit.services.LnurlWithdrawResponse
import to.bitkit.services.NetworkGraphInfo
import to.bitkit.services.SparkError
import to.bitkit.utils.AppError
import to.bitkit.utils.LdkError
import to.bitkit.utils.Logger
import to.bitkit.utils.ServiceError
import to.bitkit.utils.UrlValidator
import to.bitkit.utils.isStoppedAtSubmission
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant
import breez_sdk_spark.PaymentStatus as SparkPaymentStatus

@Singleton
class LightningRepo @Inject constructor(
    @BgDispatcher private val bgDispatcher: CoroutineDispatcher,
    private val lightningService: LightningService,
    private val onchainBackend: OnchainBackend,
    private val onchainReader: OnchainReader,
    private val onchainReadiness: OnchainReadiness,
    private val settingsStore: SettingsStore,
    private val coreService: CoreService,
    private val keychain: Keychain,
    private val lnurlService: LnurlService,
    private val cacheStore: CacheStore,
    private val preActivityMetadataRepo: PreActivityMetadataRepo,
    private val onchainSendAttemptStore: OnchainSendAttemptStore,
    private val connectivityRepo: ConnectivityRepo,
    private val vssBackupClientLdk: VssBackupClientLdk,
    private val vssClients: VssClientCoordinator,
    private val urlValidator: UrlValidator,
    private val electrumProbeService: ElectrumProbeService,
    private val profileRemovalStore: ProfileRemovalStore,
    private val sparkRepo: SparkRepo,
    private val onchainStarter: Provider<OnchainWalletStarter>,
    private val nodeStopWork: NodeStopWork,
) {
    private val _lightningState = MutableStateFlow(LightningState())
    val lightningState = _lightningState.asStateFlow()

    private val _nodeEventUpdates = MutableSharedFlow<NodeEventUpdate>(extraBufferCapacity = 64)
    val nodeEventUpdates = _nodeEventUpdates.asSharedFlow()
    val paymentEvents = nodeEventUpdates.mapNotNull { it.event as? PaymentEvent }

    /** Whether Spark is connected and can send and receive Lightning payments. */
    val isSparkReady: Flow<Boolean> get() = sparkRepo.state.map { it.isReady }.distinctUntilChanged()

    /** Whether Spark synced its payments since it connected, so its payment list is complete. */
    val isSparkSynced: Flow<Boolean> get() = sparkRepo.state.map { it.hasSynced }.distinctUntilChanged()

    /** How each journaled Spark contact withdrawal closed. */
    val sparkWithdrawalSettlements: Flow<SparkWithdrawalSettlement> get() = sparkRepo.withdrawalSettlements

    private val scope = appScope(bgDispatcher, TAG)

    private val _eventHandlers = ConcurrentHashMap.newKeySet<NodeEventHandler>()
    private val _isRecoveryMode = MutableStateFlow(false)
    val isRecoveryMode = _isRecoveryMode.asStateFlow()

    @Volatile
    private var isWiping = false

    /** The rail each Lightning send last went out on, by payment hash, so a retry settles only from its own rail. */
    private val sendRails = ConcurrentHashMap<String, LightningRail>()

    /**
     * Node sends under way, counted by send key, so a listing that shows only an earlier failed attempt doesn't drop
     * its hash while any send of the invoice is still under way.
     */
    private val ldkSendsInFlight = ConcurrentHashMap<String, Int>()

    /** Counts node sends recorded, so a listing drops a failed hash only when it was recorded before the listing. */
    private val ldkSendRecords = AtomicLong()
    private val ldkSendRecordedAt = ConcurrentHashMap<String, Long>()

    /** The rail holding each invoice's admitted sends and their count, by send key, guarded by itself. */
    private val admittedSends = HashMap<String, Pair<LightningRail, Int>>()

    @Volatile
    private var lastKnownNodeId: String? = null

    private val channelCache = ConcurrentHashMap<String, ChannelDetails>()
    private val sweepCache = ConcurrentHashMap<String, String>()
    private val probeOutcomeCache = ConcurrentHashMap<PaymentId, ProbeOutcome>()
    private val probeOutcomeSignal = MutableSharedFlow<ProbeOutcome>(extraBufferCapacity = 64)

    private val syncMutex = Mutex()
    private val syncPending = AtomicBoolean(false)
    private val syncRetryJob = AtomicReference<Job?>(null)
    private val ordinaryFollowupRetryJob = AtomicReference<Job?>(null)

    private val pendingStopJob = AtomicReference<Job?>(null)

    /** Counts [stop] calls, so a start can tell a stop ran since its caller checked. */
    private val stopRequestCount = AtomicLong(0)
    private val pendingStopLock = Any()

    /** The Electrum server the last node start reached, null while a start runs and after one fails. */
    @Volatile
    private var reachedChainSourceUrl: String? = null
    private val lifecycleMutex = Mutex()

    /** Starts called and not returned yet, also while one waits for a stop to finish or between its retries. */
    private val pendingStartCount = MutableStateFlow(0)

    /** Counts [wipeStorage] calls, so a send that waited for the node can tell the wallet was wiped meanwhile. */
    private val wipeCount = AtomicLong(0)

    /** The last VSS part of the legacy routing data cleanup, which a later start skips while it has not ended. */
    @Volatile
    private var legacyRoutingDataVssJob: Deferred<LegacyRoutingDataVssResult>? = null

    /** Dropped payments with a coin whose address type could not be read, each logged once. */
    private val unreadableReturns: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** The [wipeCount] at which this process counted a failed cleanup attempt: one outage counts once per process. */
    @Volatile
    private var legacyRoutingDataAttemptCountedAtWipe = NO_WIPE_COUNT

    /**
     * Serializes a whole server-change transaction (stop, start, persist) against the background
     * recovery a failed change launches. [lifecycleMutex] is taken separately by `stop()` and
     * `start()`, so without this a detached recovery can restart the previous config between a
     * request's stop and start, leaving the request to report and persist a config that never
     * started. Recovery skips the release gate, but while the stopped node's VSS writes keep the
     * store busy it can take up to [BUSY_STORE_START_ATTEMPTS] builds of up to 60 s each.
     */
    private val configChangeMutex = Mutex()
    private val isChangingAddressType = AtomicBoolean(false)

    /**
     * Held while a change of the address types is saved and told to the node, and while a start becomes `Running`: a
     * change is told either by the change itself or by the start, never by neither.
     */
    private val nodeAddressTypesTurn = Mutex()

    /** The address types the node was built with or was told since. Null while no node was built. */
    @Volatile
    private var nodeAddressTypes: NodeAddressTypes? = null

    /** The starts that wait for the on-chain wallet to open, and the state the first of them found. */
    private val openingStartsLock = Any()
    private var openingStarts = 0
    private var stateBeforeOpening: NodeLifecycleState? = null
    private val refreshFailureLogged = AtomicBoolean(false)

    init {
        observeConnectivityForSyncRetry()
        scope.launch { sparkRepo.paymentEvents.collect { onSparkEvent(it) } }
    }

    private fun observeConnectivityForSyncRetry() {
        scope.launch {
            connectivityRepo.isOnline
                .map { it == ConnectivityState.CONNECTED }
                .distinctUntilChanged()
                .collect { isConnected ->
                    if (!isConnected) {
                        // Cancel any pending retry when disconnected
                        syncRetryJob.getAndSet(null)?.cancel()
                        return@collect
                    }

                    if (restartStoppedNode()) return@collect

                    if (_lightningState.value.nodeLifecycleState.isRunning()) {
                        scheduleOrdinaryFollowupRetry()
                    }

                    // Start retry loop if sync is failing
                    startSyncRetryLoopIfNeeded()
                }
        }
    }

    private fun startSyncRetryLoopIfNeeded() {
        val state = _lightningState.value
        if (!state.nodeLifecycleState.isRunning() || state.lastSyncError == null) {
            return
        }

        // Don't start if already retrying
        if (syncRetryJob.get()?.isActive == true) {
            return
        }

        val job = scope.launch {
            // Don't start retry loop if offline
            if (connectivityRepo.isOnline.first() != ConnectivityState.CONNECTED) {
                return@launch
            }

            while (isActive) {
                val currentState = _lightningState.value
                // Stop if no longer running or sync is now healthy
                if (!currentState.nodeLifecycleState.isRunning() || currentState.isSyncHealthy) {
                    Logger.debug("Sync retry loop stopped: node not running or sync healthy", context = TAG)
                    break
                }

                delay(SYNC_RETRY_DELAY_MS)
                if (restartStoppedNode()) return@launch
                Logger.info("Retrying sync after failure", context = TAG)
                runSync().onSuccess {
                    when (it) {
                        SyncRun.Synced -> Logger.info("Sync retry succeeded", context = TAG)
                        // The sync in progress runs once more for it unless it fails; the next check sees its outcome
                        SyncRun.Deferred -> Logger.info("Sync retry deferred to the sync in progress", context = TAG)
                    }
                }.onFailure {
                    Logger.warn("Sync retry failed, will retry in ${SYNC_RETRY_DELAY_MS / 1000}s", it, context = TAG)
                }
            }
        }
        syncRetryJob.set(job)
    }

    /**
     * Replaces a node that stopped itself, which ldk-node does after a panic: the lifecycle still reads as running.
     *
     * @return true when the node had stopped and a new start was launched
     */
    private fun restartStoppedNode(): Boolean {
        // Read before the checks, so a stop that lands after them wins over this start.
        val stops = stopRequestCount.get()
        // A pending background stop takes care of the node.
        if (pendingStopJob.get()?.isActive == true) return false
        if (!_lightningState.value.nodeLifecycleState.isRunning() || !lightningService.hasStoppedNode) return false
        // Counted before launching, so neither a start in flight nor a second trigger gets another start.
        if (!pendingStartCount.compareAndSet(expect = 0, update = 1)) return false

        Logger.warn("LDK node stopped itself, restarting it", context = TAG)
        scope.launch {
            var attempt = 0
            // The stopped node's VSS writes can keep retrying for minutes, past one build's wait for them.
            do {
                attempt++
                if (attempt > 1) {
                    if (pendingStopJob.get()?.isActive == true || stopRequestCount.get() != stops) break
                    Logger.warn("Retrying stopped node restart '$attempt/$BUSY_STORE_START_ATTEMPTS'", context = TAG)
                }
                val result = startNode(
                    walletIndex = lightningService.currentWalletIndex,
                    // A retry would cancel a pending background stop.
                    shouldRetry = false,
                    shouldCancelPendingStop = false,
                    stopRequestsSeen = stops,
                )
            } while (result.exceptionOrNull().isKvStoreSetupFailure() && attempt < BUSY_STORE_START_ATTEMPTS)
        }.invokeOnCompletion { pendingStartCount.update { it - 1 } }
        return true
    }

    /**
     * Executes the provided operation only if the node is running.
     * If the node is not running, waits for it to be running for a specified timeout.
     *
     * @param operationName Name of the operation for logging
     * @param waitTimeout Duration to wait for the node to be running
     * @param operation Lambda to execute when the node is running
     * @return Result of the operation, or failure if node isn't running or operation fails
     */
    suspend fun <T> executeWhenNodeRunning(
        operationName: String,
        waitTimeout: Duration = NODE_RUN_WAIT_TIMEOUT,
        operation: suspend () -> Result<T>,
    ): Result<T> = withContext(bgDispatcher) {
        Logger.verbose("Operation called: '$operationName'", context = TAG)

        val nodeLifecycleState = _lightningState.value.nodeLifecycleState
        if (nodeLifecycleState.isRunning()) {
            return@withContext executeOperation(operationName, operation)
        }

        // If node is not in a state that can become running, fail fast
        if (!nodeLifecycleState.canRun()) {
            return@withContext Result.failure(
                NodeNotRunningError(operationName, nodeLifecycleState)
            )
        }

        val nodeRunning = withTimeoutOrNull(waitTimeout) {
            if (nodeLifecycleState.isRunning()) return@withTimeoutOrNull true

            // Otherwise, wait for it to transition to running state
            Logger.verbose("Waiting for node to run before executing '$operationName'", context = TAG)
            _lightningState.first { it.nodeLifecycleState.isRunning() }
            Logger.debug("Operation executed: '$operationName'", context = TAG)
            true
        } ?: false

        if (!nodeRunning) return@withContext Result.failure(NodeRunTimeoutError(operationName))

        return@withContext executeOperation(operationName, operation)
    }

    /** For a call of the on-chain wallet, which needs no node: it opens the wallet, or joins an open that runs. */
    private suspend fun <T> withOnchainWallet(
        operationName: String,
        operation: suspend () -> Result<T>,
    ): Result<T> = withContext(bgDispatcher) {
        onchainStarter.get().ensureOpen()
        executeOperation(operationName, operation)
    }

    private fun requireWalletRestoreComplete() {
        keychain.requireWalletRestoreComplete()
    }

    private suspend fun <T> executeOperation(
        operationName: String,
        operation: suspend () -> Result<T>,
    ): Result<T> = runCatching {
        operation().getOrThrow()
    }.onFailure {
        // Cancellation is expected during pull-to-refresh, rethrow per Kotlin best practices
        if (it is CancellationException) throw it
        if (it is PaymentAbortedBeforeSend || it.isStoppedAtSubmission()) {
            Logger.debug("Aborted '$operationName' before dispatch", context = TAG)
        } else if (it.cause is OnchainSendReviewEndedError) {
            Logger.info("Ended '$operationName' unsent at its fee review", context = TAG)
        } else {
            Logger.error("Error executing '$operationName'", it, context = TAG)
        }
    }

    private suspend fun setup(
        walletIndex: Int,
        customServerUrl: String? = null,
    ) = withContext(bgDispatcher) {
        runSuspendCatching {
            lightningService.setup(walletIndex, customServerUrl)
        }.onFailure {
            Logger.error("Node setup error", it, context = TAG)
        }
    }

    suspend fun start(
        walletIndex: Int = 0,
        timeout: Duration? = null,
        shouldRetry: Boolean = true,
        customServerUrl: String? = null,
        eventHandler: NodeEventHandler? = null,
        shouldValidateGraph: Boolean = true,
        shouldCancelPendingStop: Boolean = true,
        stopRequestsSeen: Long? = null,
    ): Result<Unit> = whileStartPending {
        // A caller that keeps pending stops yields to any stop requested from here on, or since its own reading.
        val stopRequests = if (shouldCancelPendingStop) null else stopRequestsAfterConfigChange(stopRequestsSeen)
        startNode(
            walletIndex = walletIndex,
            timeout = timeout,
            shouldRetry = shouldRetry,
            customServerUrl = customServerUrl,
            eventHandler = eventHandler,
            shouldValidateGraph = shouldValidateGraph,
            shouldCancelPendingStop = shouldCancelPendingStop,
            stopRequestsSeen = stopRequests,
            yieldsToPendingStop = !shouldCancelPendingStop,
        )
    }

    /** Waits for a server change in progress, which stops and starts the node itself, to end. */
    suspend fun awaitConfigChange() {
        if (configChangeMutex.isLocked) configChangeMutex.withLock { }
    }

    /** The count of stops requested so far, for a start that yields to any requested after its caller's checks. */
    fun stopRequests(): Long = stopRequestCount.get()

    /**
     * The count of stops requested so far, read while no server change runs, or [seen] when the caller read it. A
     * start that keeps pending stops could otherwise run between a change's stop and its start, which leaves the
     * change's config unapplied. A change that begins after this returns counts its stop, which that start then
     * yields to.
     */
    private suspend fun stopRequestsAfterConfigChange(seen: Long?): Long {
        while (true) {
            val stopRequests = stopRequestCount.get()
            if (!configChangeMutex.isLocked) return seen ?: stopRequests
            configChangeMutex.withLock { }
        }
    }

    private inline fun <T> whileStartPending(start: () -> T): T {
        pendingStartCount.update { it + 1 }
        try {
            return start()
        } finally {
            pendingStartCount.update { it - 1 }
        }
    }

    private suspend fun startNode(
        walletIndex: Int = 0,
        timeout: Duration? = null,
        shouldRetry: Boolean = true,
        customServerUrl: String? = null,
        eventHandler: NodeEventHandler? = null,
        shouldValidateGraph: Boolean = true,
        shouldCancelPendingStop: Boolean = true,
        stopRequestsSeen: Long? = null,
        yieldsToPendingStop: Boolean = false,
    ): Result<Unit> = withContext(bgDispatcher) {
        if (_isRecoveryMode.value) return@withContext Result.failure(RecoveryModeError())

        if (shouldCancelPendingStop) cancelPendingStop()
        val stopRequestsAtStart = stopRequestsSeen ?: stopRequestCount.get()
        val owner = vssClients.captureOwner()
        beginOpening()
        try {
            // Outside of the wallet turn: an open can wait for a restore, and a wipe takes that turn. The node starts
            // whatever became of the open.
            onchainStarter.get().ensureOpen(walletIndex)
            // The open can take long, so a stop that came meanwhile counts, also for a start that is held back by none
            val hasStopCome = stopRequestCount.get() != stopRequestsAtStart
            startOpenedNode(
                owner = owner,
                walletIndex = walletIndex,
                timeout = timeout,
                shouldRetry = shouldRetry,
                customServerUrl = customServerUrl,
                eventHandler = eventHandler,
                shouldValidateGraph = shouldValidateGraph,
                shouldCancelPendingStop = shouldCancelPendingStop,
                stopRequestsSeen = stopRequestsSeen ?: stopRequestsAtStart.takeIf { hasStopCome },
                stopRequestsAtStart = stopRequestsAtStart,
                yieldsToPendingStop = yieldsToPendingStop,
            )
        } finally {
            endOpening()
        }
    }

    // With the state still at `Stopped` a call would fail at once instead of waiting for this start. A running node, or
    // one that another start or a stop has in hand, keeps its state.
    private fun beginOpening() = synchronized(openingStartsLock) {
        openingStarts++
        val state = _lightningState.value.nodeLifecycleState
        if (state.isRunningOrStarting() || state is NodeLifecycleState.Stopping) return@synchronized
        if (stateBeforeOpening == null) stateBeforeOpening = state
        // A wallet that is being created or restored stays one
        if (state is NodeLifecycleState.Initializing) return@synchronized
        _lightningState.update {
            it.copy(nodeLifecycleState = NodeLifecycleState.Initializing, isOpeningForStart = true)
        }
    }

    // A start that was refused or cancelled before the node's own setup leaves the state it found
    private fun endOpening() = synchronized(openingStartsLock) {
        openingStarts--
        if (openingStarts > 0) return@synchronized
        val before = stateBeforeOpening ?: return@synchronized
        stateBeforeOpening = null
        _lightningState.update {
            val state = it.nodeLifecycleState
            it.copy(
                nodeLifecycleState = if (state is NodeLifecycleState.Initializing) before else state,
                isOpeningForStart = false,
            )
        }
    }

    private suspend fun startOpenedNode(
        owner: VssClientCoordinator.Owner,
        walletIndex: Int,
        timeout: Duration?,
        shouldRetry: Boolean,
        customServerUrl: String?,
        eventHandler: NodeEventHandler?,
        shouldValidateGraph: Boolean,
        shouldCancelPendingStop: Boolean,
        stopRequestsSeen: Long?,
        stopRequestsAtStart: Long,
        yieldsToPendingStop: Boolean,
    ): Result<Unit> = vssClients.withWallet(owner) {
        withContext(bgDispatcher) {
            if (_isRecoveryMode.value) return@withContext Result.failure(RecoveryModeError())

            val isConfigChange = customServerUrl != null

            // Track retry state outside mutex to avoid deadlock (Mutex is non-reentrant)
            var shouldRetryStart = false
            var isGraphValidated = shouldValidateGraph
            var shouldRestartForGraphReset = false
            var initialLifecycleState: NodeLifecycleState

            // The caller's handler joins before the lock, so it sees events while another start holds it,
            // and leaves again if this start is refused or cancelled before admission.
            val handlerAdded = eventHandler?.let { _eventHandlers.add(it) } == true
            var handlerAdmitted = false
            val result = try {
                lifecycleMutex.withLock {
                    startRefusal(stopRequestsSeen, yieldsToPendingStop)?.let {
                        return@withLock refuseStart(it, walletIndex)
                    }
                    handlerAdmitted = true
                    // Spark needs no node, so it starts alongside it and stays up while the node stops in background.
                    // Spark does not join a wallet that a pending reset keeps out.
                    scope.launch { sparkRepo.start(walletIndex) }
                    dropStoppedNode()
                    initialLifecycleState = _lightningState.value.nodeLifecycleState
                    existingNodeStartResult(initialLifecycleState, customServerUrl)?.let { return@withLock it }

                    // A changed config starts only a node it built itself, never a handle another start left behind.
                    if (isConfigChange && lightningService.node != null) {
                        releaseUnsavedConfigNode()
                        if (lightningService.node != null) return@withLock Result.failure(NodeConfigNotAppliedError())
                    }

                    val chainSourceUrl = chainSourceUrl(customServerUrl)
                    runCatching {
                        _lightningState.update { startingState(it, chainSourceUrl) }

                        // Setup if needed
                        if (lightningService.node == null) {
                            // The graph this start emptied on purpose is not stale.
                            val hasClearedLegacyRoutingData = clearLegacyRoutingDataIfNeeded(walletIndex)
                            isGraphValidated = shouldValidateGraph && !hasClearedLegacyRoutingData
                            nodeAddressTypes = settingsStore.data.first().nodeAddressTypes()
                            val setupResult = setup(walletIndex, customServerUrl)
                            if (setupResult.isFailure) {
                                _lightningState.update {
                                    it.copy(
                                        nodeLifecycleState = NodeLifecycleState.ErrorStarting(
                                            setupResult.exceptionOrNull() ?: NodeSetupError()
                                        )
                                    )
                                }
                                return@withLock setupResult
                            }
                        }

                        // A stop requested during a server change's or recovery's build wins. A foreground start can
                        // cancel that stop before it runs, so release the built node here, or that start would reuse
                        // it. An ordinary start, which cancels pending stops, is not held back by one.
                        val yieldsToStop = isConfigChange || !shouldCancelPendingStop
                        if (yieldsToStop && stopRequestsSeen != null && stopRequestCount.get() != stopRequestsSeen) {
                            Logger.info("Skipped start because a stop was requested during setup", context = TAG)
                            releaseUnsavedConfigNode()
                            _lightningState.update { it.copy(nodeLifecycleState = NodeLifecycleState.Stopped) }
                            return@withLock Result.failure(NodeStartYieldedToStopError(null))
                        }

                        // The app left the screen while this start built its node, and Android blocks a backgrounded
                        // app's network. The pending stop releases the node; a foreground that cancels that stop
                        // starts it.
                        yieldBuiltNodeToStop(yieldsToPendingStop, isConfigChange, initialLifecycleState)
                            ?.let { return@withLock it }

                        if (lightningService.status?.isRunning == true) {
                            Logger.info("LDK node already running", context = TAG)
                            return@withLock adoptRunningNode(chainSourceUrl)
                        }

                        reachedChainSourceUrl = null
                        _lightningState.update {
                            it.copy(isConnectingChainSource = true, hasChainSourceConnected = false)
                        }
                        // Before it: what the node stores from here on is this phone's
                        onchainStarter.get().beforeNodeStarts(walletIndex)
                        try {
                            lightningService.start(timeout, ::onEvent)
                            reachedChainSourceUrl = chainSourceUrl
                            _lightningState.update { it.copy(hasChainSourceConnected = true) }
                        } finally {
                            _lightningState.update { it.copy(isConnectingChainSource = false) }
                        }

                        nodeAddressTypesTurn.withLock {
                            tellNodeOfMissedAddressTypes()
                            _lightningState.update { it.copy(nodeLifecycleState = NodeLifecycleState.Running) }
                        }
                        // It reads what the node handed out, in its own time
                        onchainStarter.get().afterNodeStarted()
                        listPaymentsKeepingSendHashes()

                        // Initial state sync
                        syncState()
                        logNodeSupportSummary("node started")
                        refreshChannelCache()

                        if (isGraphValidated && !lightningService.aresRequiredPeersInNetworkGraph()) {
                            Logger.warn("Network graph is stale, resetting and restarting...", context = TAG)

                            lightningService.stop()
                            clearNetworkGraph(walletIndex)

                            _lightningState.update { it.copy(nodeLifecycleState = NodeLifecycleState.Stopped) }
                            shouldRestartForGraphReset = true
                            return@withLock Result.success(Unit)
                        }

                        // Post-startup tasks (non-blocking)
                        disconnectIdlePeers().onFailure {
                            Logger.error("Failed to disconnect idle peers", it, context = TAG)
                        }
                        logNodeSupportSummary("idle peers disconnected")
                        sync().onFailure { e ->
                            Logger.warn("Initial sync failed, event-driven sync will retry", e, context = TAG)
                        }
                        Result.success(Unit)
                    }.getOrElse { e ->
                        if (e is CancellationException) {
                            withContext(NonCancellable) {
                                if (isConfigChange) {
                                    // The change was never saved, so neither keep nor adopt a node built with
                                    // its server.
                                    stopLocked()
                                    Logger.info("Released the node of a cancelled config change", context = TAG)
                                } else {
                                    reconcileCancelledStart(initialLifecycleState)
                                }
                            }
                            throw e
                        }

                        val currentState = _lightningState.value.nodeLifecycleState
                        if (currentState.isRunning()) {
                            Logger.warn("Start error but node is $currentState, skipping retry", e, context = TAG)
                            return@withLock Result.success(Unit)
                        }

                        if (lightningService.status?.isRunning == true) {
                            Logger.warn("Start error but LDK node is running, adopting it", e, context = TAG)
                            return@withLock adoptRunningNode(chainSourceUrl)
                        }

                        if (shouldRetry) {
                            Logger.warn("Start error, will retry...", e, context = TAG)
                            _lightningState.update { it.copy(nodeLifecycleState = initialLifecycleState) }
                            shouldRetryStart = true
                            Result.failure(e)
                        } else {
                            // A node built with a changed server must not outlive its failed start: the next start
                            // would reuse it although the change was never saved.
                            if (isConfigChange) releaseUnsavedConfigNode()
                            _lightningState.update { it.copy(nodeLifecycleState = NodeLifecycleState.ErrorStarting(e)) }
                            Result.failure(e)
                        }
                    }
                }
            } finally {
                if (handlerAdded && !handlerAdmitted) _eventHandlers.remove(eventHandler)
            }

            // Retry OUTSIDE the mutex to avoid deadlock (Kotlin Mutex is non-reentrant)
            if (shouldRetryStart) {
                delay(START_RETRY_DELAY)
                // A stop requested after this start began means the app left the screen, so it wins over the retry: the
                // retry would rebuild the node without network. A foreground start cancels that stop and starts again.
                if (pendingStopJob.get() != null) {
                    Logger.info("Skipped start retry because a stop was requested", context = TAG)
                    return@withContext Result.failure(NodeStartYieldedToStopError(result.exceptionOrNull()))
                }
                return@withContext startOpenedNode(
                    owner = owner,
                    walletIndex = walletIndex,
                    timeout = timeout,
                    shouldRetry = false,
                    customServerUrl = customServerUrl,
                    eventHandler = null,
                    shouldValidateGraph = isGraphValidated,
                    shouldCancelPendingStop = false,
                    // A stop that ran during the wait wins too, also one that was not deferred.
                    stopRequestsSeen = stopRequestsAtStart,
                    stopRequestsAtStart = stopRequestsAtStart,
                    yieldsToPendingStop = true,
                )
            }

            // Restart after graph reset OUTSIDE the mutex to avoid deadlock
            if (shouldRestartForGraphReset) {
                if (shouldCancelPendingStop) cancelPendingStop()
                return@withContext startOpenedNode(
                    owner = owner,
                    walletIndex = walletIndex,
                    timeout = timeout,
                    shouldRetry = shouldRetry,
                    customServerUrl = customServerUrl,
                    eventHandler = eventHandler,
                    shouldValidateGraph = false, // Prevent infinite loop
                    shouldCancelPendingStop = shouldCancelPendingStop,
                    stopRequestsSeen = stopRequestsAtStart,
                    stopRequestsAtStart = stopRequestsAtStart,
                    yieldsToPendingStop = yieldsToPendingStop,
                )
            }

            result
        }
    }

    private fun isStopRequestedSince(stopRequestsSeen: Long?, yieldsToPendingStop: Boolean): Boolean {
        if (stopRequestsSeen != null && stopRequestCount.get() != stopRequestsSeen) return true
        return yieldsToPendingStop && pendingStopJob.get() != null
    }

    private suspend fun yieldBuiltNodeToStop(
        yieldsToPendingStop: Boolean,
        isConfigChange: Boolean,
        initialLifecycleState: NodeLifecycleState,
    ): Result<Unit>? {
        if (!yieldsToPendingStop || pendingStopJob.get() == null) return null
        Logger.info("Skipped start because a stop was requested during setup", context = TAG)
        if (isConfigChange) releaseUnsavedConfigNode()
        _lightningState.update { it.copy(nodeLifecycleState = initialLifecycleState) }
        return Result.failure(NodeStartYieldedToStopError(null))
    }

    // A node that panicked stopped itself and refuses to start again, so drop it and build a new one.
    private suspend fun dropStoppedNode() {
        if (lightningService.hasStoppedNode) stopLocked()
    }

    /** Spark needs no node, so a start that yields to a stop still connects it, unless a pending reset keeps it out. */
    private suspend fun refuseStart(refusal: Throwable, walletIndex: Int): Result<Unit> {
        if (refusal is NodeStartYieldedToStopError && isWalletAvailable()) {
            scope.launch { sparkRepo.start(walletIndex) }
        }
        return Result.failure(refusal)
    }

    private suspend fun isWalletAvailable(): Boolean =
        runSuspendCatching { profileRemovalStore.requireWalletAvailable() }.isSuccess

    private suspend fun startRefusal(stopRequestsSeen: Long?, yieldsToPendingStop: Boolean): Throwable? {
        if (isWipeGateUp()) return WipeInProgressError()
        // A stop that ran since the caller checked wins, including one that found the node already stopped.
        if (isStopRequestedSince(stopRequestsSeen, yieldsToPendingStop)) {
            Logger.info("Skipped start because a stop was requested", context = TAG)
            return NodeStartYieldedToStopError(null)
        }
        return runSuspendCatching { profileRemovalStore.requireWalletAvailable() }.exceptionOrNull()
    }

    private suspend fun adoptRunningNode(chainSourceUrl: String? = null): Result<Unit> {
        chainSourceUrl?.let { reachedChainSourceUrl = it }
        nodeAddressTypesTurn.withLock {
            tellNodeOfMissedAddressTypes()
            _lightningState.update {
                it.copy(nodeLifecycleState = NodeLifecycleState.Running, hasChainSourceConnected = true)
            }
        }
        onchainStarter.get().afterNodeStarted()
        scheduleOrdinaryFollowupRetry()
        return lightningService.startEventListener(::onEvent).onFailure {
            Logger.warn("Failed to start event listener", it, context = TAG)
        }
    }

    /**
     * What the user changed while this start was already under way: the node was built with the types of before. Only
     * inside [nodeAddressTypesTurn]. A call that fails is logged, and the next build of the node reads the setting.
     */
    private suspend fun tellNodeOfMissedAddressTypes() {
        val built = nodeAddressTypes ?: return
        val wanted = runSuspendCatching { settingsStore.data.first().nodeAddressTypes() }.getOrNull() ?: return
        if (wanted == built) return
        suspend fun tell(change: suspend () -> Unit) = runSuspendCatching { change() }
            .onFailure { Logger.warn("Failed to tell the node of a changed address type", it, context = TAG) }
        (wanted.monitored - built.monitored).filter { it != wanted.primary }
            .forEach { type -> tell { lightningService.addAddressTypeToMonitor(type) } }
        if (wanted.primary != built.primary) tell { lightningService.setPrimaryAddressType(wanted.primary) }
        (built.monitored - wanted.monitored).filter { it != wanted.primary }.forEach { type ->
            // The wallet always has the types the node has, or a payment to the node's would be missed
            tell { lightningService.removeAddressTypeFromMonitor(type) }.onFailure { keepAddressType(type) }
        }
        nodeAddressTypes = wanted
    }

    /** The node still has [type], or it may hold coins: so do the setting and the wallet have it. */
    private suspend fun keepAddressType(type: AddressType, isSameWallet: () -> Boolean = { true }) {
        runSuspendCatching {
            settingsStore.update {
                if (!isSameWallet()) return@update it
                it.copy(addressTypesToMonitor = (it.addressTypesToMonitor + type.toSettingsString()).distinct())
            }
            if (isSameWallet()) addToWallet(type)
        }.onFailure { Logger.error("Failed to keep an address type", it, context = TAG) }
    }

    private suspend fun releaseUnsavedConfigNode() {
        runSuspendCatching { lightningService.stop() }
            .onFailure { Logger.warn("Failed to release node built with an unsaved config", it, context = TAG) }
    }

    private suspend fun reconcileCancelledStart(initialLifecycleState: NodeLifecycleState) {
        if (lightningService.status?.isRunning == true) {
            if (_lightningState.value.nodeLifecycleState.isRunning()) {
                // This start already installed the event listener. Re-arming it would cancel and join
                // the live listener, aborting an in-flight handler for an event LDK already acknowledged.
                Logger.info("Kept running LDK node and its event listener after start cancellation", context = TAG)
                return
            }
            Logger.info("Adopted running LDK node after start cancellation", context = TAG)
            adoptRunningNode()
            return
        }
        Logger.info("Restored lifecycle state '$initialLifecycleState' after start cancellation", context = TAG)
        _lightningState.update { it.copy(nodeLifecycleState = initialLifecycleState) }
    }

    private suspend fun existingNodeStartResult(
        lifecycleState: NodeLifecycleState,
        customServerUrl: String?,
    ): Result<Unit>? {
        if (!lifecycleState.isRunningOrStarting()) return null
        if (customServerUrl != null) {
            // A node that is already up was not built with this config, so reporting success would
            // let the caller persist a server that never started.
            Logger.warn("Skipped LDK node start with custom config, state: $lifecycleState", context = TAG)
            return Result.failure(NodeConfigNotAppliedError())
        }

        Logger.info("LDK node start skipped, lifecycle state: $lifecycleState", context = TAG)
        lightningService.startEventListener(::onEvent)
        return Result.success(Unit)
    }

    fun removeEventHandler(handler: NodeEventHandler) {
        _eventHandlers.remove(handler)
    }

    private suspend fun onEvent(event: Event) {
        // An earlier channel attempt's failure never fails a retry Spark is paying.
        if (event is Event.PaymentFailed && event.paymentHash?.let { isSparkSend(it) } == true) {
            Logger.info("Skipped node failure of '${event.paymentHash}', its retry went over Spark", context = TAG)
            return
        }
        // The savings are bitkit-core's: it tells of each payment itself, and the node would tell of it once more
        if (event.isOnchainPayment()) return
        handleLdkEvent(event)
        recordProbeOutcome(event)
        val settledReceiveInvoice = when (event) {
            is Event.PaymentReceived -> {
                val invoice = invalidateSettledReceiveInvoice(event.paymentHash)
                val paymentId = event.paymentId ?: event.paymentHash
                runCatching { coreService.activity.handlePaymentEvent(paymentId) }
                    .onFailure {
                        if (it is CancellationException) {
                            // Receipt admission can be revoked without cancelling the node listener.
                            currentCoroutineContext().ensureActive()
                            Logger.debug("Receipt admission ended for '$paymentId'", context = TAG)
                        } else {
                            Logger.error("Failed to record received payment", it, context = TAG)
                        }
                    }
                invoice
            }

            else -> null
        }
        val nodeEvent = event.toNodeEvent()
        _eventHandlers.toList().forEach {
            runCatching { it.invoke(nodeEvent) }
        }
        _nodeEventUpdates.emit(NodeEventUpdate(event = nodeEvent, settledReceiveInvoice = settledReceiveInvoice))
    }

    private fun Event.isOnchainPayment() = this is Event.OnchainTransactionReceived ||
        this is Event.OnchainTransactionConfirmed || this is Event.OnchainTransactionReplaced ||
        this is Event.OnchainTransactionReorged || this is Event.OnchainTransactionEvicted

    /**
     * For when the wallet's list of transactions changed: asks what became of the open attempt, and finishes an
     * ordinary payment that turns out accepted. It can wait as long as a send that runs, so an event is never made to
     * wait for it.
     */
    suspend fun settleAfterWalletChange() {
        runSuspendCatching {
            // The journal asks the wallet what became of its transactions; the event only says when to ask.
            val attempt = recoveryCoordinator.settle()
            // The payment may be another of the attempt's transactions than the one an event names.
            if (attempt != null && attempt.hasPositiveEvidence && !attempt.localFollowupComplete &&
                attempt.finishesAsOrdinarySend
            ) {
                completeLocalFollowup(attempt)
            }
        }.onFailure {
            Logger.warn("Failed to record exact on-chain transaction observation", it, context = TAG)
            scheduleOrdinaryFollowupRetry()
        }
    }

    private suspend fun onSparkEvent(event: PaymentEvent) {
        // An earlier Spark attempt's failure never fails a retry the node is paying.
        if (event is PaymentEvent.Failed && event.paymentHash?.let { isLdkSend(it) } == true) {
            Logger.info("Skipped Spark failure of '${event.paymentHash}', its retry went over a channel", context = TAG)
            return
        }
        val settledReceiveInvoice = (event as? PaymentEvent.Received)?.let {
            invalidateSettledReceiveInvoice(it.paymentHash)
        }
        _eventHandlers.toList().forEach {
            runCatching { it.invoke(event) }
        }
        _nodeEventUpdates.emit(NodeEventUpdate(event = event, settledReceiveInvoice = settledReceiveInvoice))
    }

    private suspend fun invalidateSettledReceiveInvoice(paymentHash: String): SettledReceiveInvoice? {
        val cachedReceive = runSuspendCatching {
            cacheStore.data.first()
        }.onFailure {
            Logger.error("Failed to read cached receive invoice", it, context = TAG)
        }.getOrNull() ?: return null
        val cachedBolt11 = cachedReceive.bolt11
        if (cachedBolt11.isEmpty()) return null

        val cachedPaymentHash = cachedReceive.bolt11PaymentHash.takeIf { it.isNotEmpty() } ?: runCatching {
            Bolt11Invoice.fromStr(cachedBolt11).paymentHash()
        }.onFailure {
            Logger.error("Failed to parse cached receive invoice", it, context = TAG)
        }.getOrNull()
        if (cachedPaymentHash != paymentHash) return null

        val invalidated = runSuspendCatching {
            cacheStore.invalidateReceiveLightningInvoice(expectedBolt11 = cachedBolt11)
        }.onFailure {
            Logger.error("Failed to invalidate settled receive invoice", it, context = TAG)
        }.getOrDefault(false)

        return if (invalidated) {
            SettledReceiveInvoice(
                bolt11 = cachedBolt11,
            )
        } else {
            null
        }
    }

    /**
     * Forgets the saved receive address when it is one of [paidAddresses], and returns it then. One the user was told
     * about stays saved: it is shown until there is another one.
     */
    suspend fun invalidatePaidReceiveAddress(paidAddresses: Collection<String>): String? {
        val cache = runSuspendCatching {
            cacheStore.data.first()
        }.onFailure {
            Logger.error("Failed to read cached receive address", it, context = TAG)
        }.getOrNull() ?: return null
        val cachedAddress = cache.onchainAddress
        if (cachedAddress.isEmpty() || cachedAddress !in paidAddresses) return null
        if (cache.isToldPaid(cachedAddress)) return cachedAddress

        val invalidated = runSuspendCatching {
            cacheStore.invalidateReceiveOnchainAddress(expectedAddress = cachedAddress)
        }.onFailure {
            Logger.error("Failed to invalidate settled receive address", it, context = TAG)
        }.getOrDefault(false)

        return cachedAddress.takeIf { invalidated }
    }

    fun setRecoveryMode(enabled: Boolean) = _isRecoveryMode.update { enabled }

    fun setWiping(enabled: Boolean) = run {
        isWiping = enabled
        sparkRepo.setWiping(enabled)
    }

    /**
     * Answers whether the app still has the wallet of now. A change of the address types asks it before each write: a
     * wipe does not wait for the change, and the types of the wiped wallet could hide coins of the next one. The list
     * of the open payments asks it too, as it must not name a payment of the wiped wallet.
     */
    fun notWipedSinceNow(): () -> Boolean {
        val wipesBefore = wipeCount.get().takeUnless { isWiping }
        return { !isWiping && wipeCount.get() == wipesBefore }
    }

    private fun isWipeGateUp(): Boolean = isWiping || keychain.isWipePendingOrUnreadable()

    fun setInitNodeLifecycleState() {
        _lightningState.update {
            it.copy(nodeLifecycleState = NodeLifecycleState.Initializing, isOpeningForStart = false)
        }
    }

    /**
     * Defers [stop] so a brief background/foreground cycle does not tear the node down and rebuild it.
     * Runs on the repo scope so a cancelled ViewModel cannot drop the pending stop.
     *
     * Scheduling and cancelling are atomic: [cancelPendingStop] runs on the repo dispatcher while this
     * runs on the caller thread, so an interleaved cancel could otherwise miss the job being installed
     * and stop the node after the app is back in the foreground.
     *
     * [BACKGROUND_STOP_DELAY] must stay under the cached-app freezer debounce (~10s once the process
     * drops to `oom_adj` 900) so [stop] is at least entered before the process can be frozen. Past
     * that the process freezes mid-delay and the stop only fires on unfreeze, racing
     * [cancelPendingStop] to tear the node down just as the user returns — and [stop] runs
     * `NonCancellable`, so losing that race is unrecoverable.
     *
     * Android blocks a backgrounded app's network about as long after it leaves the screen as this
     * delay, and a stop that cannot reach VSS runs into ldk_node's 30s deadlines. [NodeStopWork] keeps
     * the network open until the stop ends, so a user returning mid-stop waits for a stop of a few
     * seconds, not for one stuck on the network.
     */
    fun stopDebounced() = synchronized(pendingStopLock) {
        val job = scope.launch {
            delay(BACKGROUND_STOP_DELAY)
            stop()
        }
        pendingStopJob.getAndSet(job)?.cancel()
        nodeStopWork.schedule()
        // Work that never ran, without quota or network, must not start the app later for a stop long done.
        job.invokeOnCompletion {
            synchronized(pendingStopLock) { if (pendingStopJob.get() === job) nodeStopWork.cancel() }
        }
    }

    /** Waits for the stop [stopDebounced] deferred to end, also when a foreground start cancels it. */
    suspend fun awaitPendingStop() {
        pendingStopJob.get()?.join()
    }

    fun cancelPendingStop() = synchronized(pendingStopLock) {
        val job = pendingStopJob.getAndSet(null) ?: return@synchronized
        job.cancel()
        nodeStopWork.cancel()
    }

    suspend fun stop(): Result<Unit> = withContext(bgDispatcher) {
        stopRequestCount.incrementAndGet()
        lifecycleMutex.withLock { stopLocked() }
    }

    private suspend fun stopLocked(): Result<Unit> {
        if (_lightningState.value.nodeLifecycleState.isStoppedOrStopping() && lightningService.node == null) {
            clearProbeOutcomes()
            return Result.success(Unit)
        }

        return runCatching {
            withContext(NonCancellable) {
                _lightningState.update { it.copy(nodeLifecycleState = NodeLifecycleState.Stopping) }
                lightningService.stop()
                clearProbeOutcomes()
                _lightningState.update { stoppedState(it) }
            }
        }.onFailure {
            Logger.error("Node stop error", it, context = TAG)
            // On failure, check actual node state and update accordingly
            // If node is still running, revert to Running state to allow retry
            if (lightningService.node != null && lightningService.status?.isRunning == true) {
                Logger.warn("Stop failed but node is still running, reverting to Running state", context = TAG)
                _lightningState.update { s -> s.copy(nodeLifecycleState = NodeLifecycleState.Running) }
            } else {
                // Node appears stopped, update state
                _lightningState.update { stoppedState(it) }
            }
        }
    }

    private suspend fun chainSourceUrl(customServerUrl: String?): String? =
        customServerUrl ?: runSuspendCatching { settingsStore.data.first().electrumServer }.getOrNull()

    // A server other than the one the last start reached has not been reached yet.
    private fun startingState(previous: LightningState, chainSourceUrl: String?) = previous.copy(
        nodeLifecycleState = NodeLifecycleState.Starting,
        hasChainSourceConnected = previous.hasChainSourceConnected &&
            chainSourceUrl != null && chainSourceUrl == reachedChainSourceUrl,
    )

    private fun stoppedState(previous: LightningState) = LightningState(
        nodeLifecycleState = NodeLifecycleState.Stopped,
        hasChainSourceConnected = previous.hasChainSourceConnected,
    )

    suspend fun resetNetworkGraph(walletIndex: Int = 0): Result<Unit> = vssClients.withWallet {
        withContext(bgDispatcher) {
            Logger.warn("Resetting network graph (manual)", context = TAG)
            runSuspendCatching {
                if (lightningService.node != null) {
                    lightningService.stop()
                }
                // Propagate VSS failures: a manual reset that leaves the graph in VSS is ineffective.
                clearNetworkGraph(walletIndex).getOrThrow()
            }
        }
    }

    private suspend fun clearLegacyRoutingDataIfNeeded(walletIndex: Int): Boolean {
        val startedAtMs = nowMillis()
        val wipesBefore = wipeCount.get()
        val isSameWallet = { !isWiping && wipeCount.get() == wipesBefore }
        var vssJob: Deferred<LegacyRoutingDataVssResult>? = null
        var hasDeletedGraph = false
        try {
            runSuspendCatching {
                if (lightningService.isLegacyRoutingDataCleared(walletIndex)) return@runSuspendCatching
                if (!vssBackupClientLdk.isAuthConfigured) return@runSuspendCatching
                if (legacyRoutingDataAttemptCountedAtWipe == wipesBefore) return@runSuspendCatching
                if (legacyRoutingDataVssJob?.isCompleted == false) {
                    Logger.warn(
                        "Skipped clearing legacy routing data while an earlier attempt still runs",
                        context = TAG,
                    )
                    return@runSuspendCatching
                }
                if (isOfflineForLegacyRoutingDataCleanup()) {
                    Logger.debug("Skipped clearing legacy routing data while offline", context = TAG)
                    return@runSuspendCatching
                }
                if (lightningService.isNodeReleasePending) {
                    Logger.debug("Skipped clearing legacy routing data while a node release is pending", context = TAG)
                    return@runSuspendCatching
                }
                // Bound to this wallet, so a wipe cancels it and it never reaches the next wallet's store.
                val owner = vssClients.captureOwner()
                val job = scope.async {
                    // A changed owner throws a cancellation of its own, which fails only this attempt.
                    runCatching {
                        vssClients.withWallet(owner) { deleteLegacyRoutingDataFromVss(walletIndex, isSameWallet) }
                    }.getOrElse {
                        currentCoroutineContext().ensureActive()
                        LegacyRoutingDataVssResult.Failed
                    }
                }
                vssJob = job
                legacyRoutingDataVssJob = job
                when (withTimeoutOrNull(LEGACY_ROUTING_DATA_CLEANUP_TIMEOUT) { job.await() }) {
                    null -> {
                        val elapsedMs = nowMillis() - startedAtMs
                        Logger.warn("Timed out clearing legacy routing data after '${elapsedMs}ms'", context = TAG)
                        noteFailedLegacyRoutingDataAttempt(walletIndex, wipesBefore)
                    }

                    LegacyRoutingDataVssResult.Failed -> noteFailedLegacyRoutingDataAttempt(walletIndex, wipesBefore)

                    LegacyRoutingDataVssResult.UnsupportedSchema -> {
                        check(isSameWallet()) { "Wallet is being wiped" }
                        lightningService.markLegacyRoutingDataCleared(walletIndex)
                        Logger.info("Kept legacy routing data of a VSS store without schema version 1", context = TAG)
                    }

                    LegacyRoutingDataVssResult.Deleted -> {
                        check(isSameWallet()) { "Wallet is being wiped" }
                        lightningService.resetNetworkGraph(walletIndex)
                        hasDeletedGraph = true
                        lightningService.markLegacyRoutingDataCleared(walletIndex)
                        Logger.info("Cleared legacy routing data in '${nowMillis() - startedAtMs}ms'", context = TAG)
                    }
                }
            }.onFailure {
                Logger.warn("Failed to clear legacy routing data", it, context = TAG)
            }
        } finally {
            vssJob?.cancel()
        }
        return hasDeletedGraph
    }

    private fun noteFailedLegacyRoutingDataAttempt(walletIndex: Int, wipesBefore: Long) {
        if (isWiping || wipeCount.get() != wipesBefore) return
        legacyRoutingDataAttemptCountedAtWipe = wipesBefore
        val attempts = lightningService.recordLegacyRoutingDataAttempt(walletIndex)
        if (attempts < LEGACY_ROUTING_DATA_CLEANUP_MAX_ATTEMPTS) return
        lightningService.markLegacyRoutingDataCleared(walletIndex)
        Logger.warn("Gave up clearing legacy routing data after '$attempts' attempts", context = TAG)
    }

    private suspend fun isOfflineForLegacyRoutingDataCleanup(): Boolean {
        withTimeoutOrNull(LEGACY_ROUTING_DATA_CONNECTIVITY_WAIT) {
            connectivityRepo.isOnline.first { it == ConnectivityState.CONNECTED }
        }
        return connectivityRepo.isOnline.value == ConnectivityState.DISCONNECTED
    }

    private suspend fun deleteLegacyRoutingDataFromVss(
        walletIndex: Int,
        isSameWallet: () -> Boolean,
    ): LegacyRoutingDataVssResult {
        return runCatching {
            check(isSameWallet()) { "Wallet is being wiped" }
            val startedAtMs = nowMillis()
            vssBackupClientLdk.setup(walletIndex).getOrThrow()
            val setupMs = nowMillis() - startedAtMs
            check(isSameWallet()) { "Wallet is being wiped" }
            val schemaVersion = vssBackupClientLdk.getObject(VSS_KEY_SCHEMA_VERSION).getOrThrow()
            if (schemaVersion?.value?.firstOrNull() != VSS_SCHEMA_VERSION_V1) {
                return@runCatching LegacyRoutingDataVssResult.UnsupportedSchema
            }
            val schemaReadMs = nowMillis() - startedAtMs - setupMs
            currentCoroutineContext().ensureActive()
            check(isSameWallet()) { "Wallet is being wiped" }
            coroutineScope {
                listOf(VSS_KEY_NETWORK_GRAPH, VSS_KEY_SCORER)
                    .map { key -> async { vssBackupClientLdk.deleteObject(key).getOrThrow() } }
                    .awaitAll()
            }
            val deletesMs = nowMillis() - startedAtMs - setupMs - schemaReadMs
            Logger.debug(
                "Deleted legacy routing data from VSS setup='${setupMs}ms' schema='${schemaReadMs}ms' " +
                    "deletes='${deletesMs}ms'",
                context = TAG,
            )
            LegacyRoutingDataVssResult.Deleted
        }.getOrElse {
            currentCoroutineContext().ensureActive()
            Logger.warn("Failed to delete legacy routing data from VSS", it, context = TAG)
            LegacyRoutingDataVssResult.Failed
        }
    }

    /** A wallet created now has no earlier routing data, so its starts skip the deletion. Best effort. */
    fun markLegacyRoutingDataCleared(walletIndex: Int = 0) {
        runCatching { lightningService.markLegacyRoutingDataCleared(walletIndex) }
            .onFailure { Logger.warn("Failed to note a new wallet as free of legacy routing data", it, context = TAG) }
    }

    private suspend fun clearNetworkGraph(walletIndex: Int): Result<Unit> {
        runSuspendCatching {
            lightningService.resetNetworkGraph(walletIndex)
        }.onFailure {
            Logger.warn("Failed to clear local network graph", it, context = TAG)
            return Result.failure(it)
        }

        return runSuspendCatching {
            vssBackupClientLdk.deleteObjects(listOf(VSS_KEY_NETWORK_GRAPH), walletIndex).getOrThrow()
            Logger.info("Cleared network graph from VSS", context = TAG)
        }.onFailure {
            Logger.warn("Failed to clear network graph from VSS", it, context = TAG)
        }
    }

    suspend fun sync(): Result<Unit> = runSync().map { }

    private enum class SyncRun { Synced, Deferred }

    private suspend fun runSync(): Result<SyncRun> = executeWhenNodeRunning("sync") {
        // If sync is in progress, mark pending and skip
        if (!syncMutex.tryLock()) {
            syncPending.set(true)
            Logger.verbose("Sync in progress, pending sync marked", context = TAG)
            return@executeWhenNodeRunning Result.success(SyncRun.Deferred)
        }

        runCatching {
            do {
                syncPending.set(false)
                _lightningState.update { it.copy(isSyncingWallet = true) }
                lightningService.sync()
                refreshChannelCache()
                syncState()
                _lightningState.update {
                    it.copy(
                        lastSyncError = null,
                        lastSuccessfulSyncAt = System.currentTimeMillis(),
                    )
                }
                if (syncPending.get()) delay(MS_SYNC_LOOP_DEBOUNCE)
            } while (syncPending.getAndSet(false))
            SyncRun.Synced
        }.also { result ->
            // A failure is recorded before the lock is released, so a send waiting on the lock sees it
            val error = result.exceptionOrNull()?.takeUnless { it is CancellationException }
            _lightningState.update { state ->
                state.copy(isSyncingWallet = false, lastSyncError = error ?: state.lastSyncError)
            }
            syncMutex.unlock()
        }.onFailure {
            if (it is CancellationException) {
                // A cancellation is not a sync failure, but a sync requested meanwhile must still run
                if (syncPending.getAndSet(false)) syncAsync()
                throw it
            }
            startSyncRetryLoopIfNeeded()
        }
    }

    fun syncAsync() = scope.launch {
        sync().onFailure {
            Logger.warn("Sync failed", it, context = TAG)
        }
    }

    /** Clear pending sync flag. Called when manual pull-to-refresh takes priority. */
    fun clearPendingSync() = syncPending.set(false)

    private suspend fun refreshChannelCache() = withContext(bgDispatcher) {
        lightningService.channels?.forEach {
            channelCache[it.channelId] = it
        }
    }

    private fun handleLdkEvent(event: Event) {
        when (event) {
            is Event.ChannelPending, is Event.ChannelReady -> scope.launch {
                refreshChannelCache()
                syncState()
            }

            is Event.ChannelClosed -> scope.launch { registerClosedChannel(event.channelId, event.reason) }
            else -> Unit
        }
    }

    private suspend fun recordProbeOutcome(event: Event) {
        val outcome = when (event) {
            is Event.ProbeSuccessful -> ProbeOutcome.Success(event.paymentId, event.paymentHash, event.routeFeeMsat)
            is Event.ProbeFailed -> ProbeOutcome.Failure(
                event.paymentId,
                event.paymentHash,
                event.shortChannelId?.toString(),
                event.routeFeeMsat,
            )
            else -> return
        }

        probeOutcomeCache[outcome.paymentId] = outcome
        probeOutcomeSignal.emit(outcome)
    }

    private fun clearProbeOutcomes() {
        probeOutcomeCache.clear()
    }

    /** The funding outputs of the channels the node had open in this run, with their channel ids. */
    fun knownChannelFundings(): Map<OnchainOutpoint, String> = channelCache.values.mapNotNull { channel ->
        channel.fundingTxo?.let { OnchainOutpoint(it.txid, it.vout) to channel.channelId }
    }.toMap()

    /**
     * The sweeps of closed channels the node told of in this run, by txid, each with a channel it pays. From memory:
     * the event pump asks while it holds its turn, so the node is not asked here. See [getNodeBalances].
     */
    fun knownSweepChannels(): Map<String, String> = sweepCache.toMap()

    private fun rememberSweeps(balances: BalanceDetails) =
        balances.pendingBalancesFromChannelClosures.forEach { sweep ->
            val channelId = sweep.channelId() ?: return@forEach
            sweep.latestSpendingTxid()?.let { sweepCache[it.lowercase()] = channelId }
        }

    private suspend fun registerClosedChannel(channelId: String, reason: ClosureReason?) = withContext(bgDispatcher) {
        runCatching {
            val channel = channelCache[channelId] ?: run {
                Logger.error("Could not find details for closed channel: channelId='$channelId'", context = TAG)
                return@withContext
            }

            val fundingTxo = channel.fundingTxo
            if (fundingTxo == null) {
                Logger.error(
                    "Channel has no funding transaction, cannot persist closed channel: channelId='$channelId'",
                    context = TAG,
                )
                return@withContext
            }

            val channelName = channel.inboundScidAlias?.toString()
                ?: (channel.channelId.take(LENGTH_CHANNEL_ID_PREVIEW) + "…")

            val closedAt = (System.currentTimeMillis() / 1000L).toULong()

            val closedChannel = ClosedChannelDetails(
                channelId = channel.channelId,
                counterpartyNodeId = channel.counterpartyNodeId,
                fundingTxoTxid = fundingTxo.txid,
                fundingTxoIndex = fundingTxo.vout,
                channelValueSats = channel.channelValueSats,
                closedAt = closedAt,
                outboundCapacityMsat = channel.outboundCapacityMsat,
                inboundCapacityMsat = channel.inboundCapacityMsat,
                counterpartyUnspendablePunishmentReserve = channel.counterpartyUnspendablePunishmentReserve,
                unspendablePunishmentReserve = channel.unspendablePunishmentReserve ?: 0u,
                forwardingFeeProportionalMillionths = channel.config.forwardingFeeProportionalMillionths,
                forwardingFeeBaseMsat = channel.config.forwardingFeeBaseMsat,
                channelName = channelName,
                channelClosureReason = reason?.toString().orEmpty(),
            )

            coreService.activity.upsertClosedChannelList(listOf(closedChannel))

            channelCache.remove(channelId)

            Logger.info("Registered closed channel: ${channel.userChannelId}", context = TAG)
        }.onFailure {
            Logger.error("Failed to register closed channel", it, context = TAG)
        }
    }

    suspend fun wipeStorage(walletIndex: Int): Result<Unit> = withContext(bgDispatcher) {
        Logger.debug("wipeStorage called, stopping node first", context = TAG)
        wipeCount.incrementAndGet()
        lifecycleMutex.withLock {
            stopLocked().mapCatching {
                Logger.debug("node stopped, calling wipeStorage", context = TAG)
                lastKnownNodeId = null
                lightningService.wipeStorage(walletIndex)
                sparkRepo.wipe(walletIndex).getOrThrow()
                clearProbeOutcomes()
                _lightningState.update {
                    LightningState(
                        nodeStatus = it.nodeStatus,
                        nodeLifecycleState = it.nodeLifecycleState,
                    )
                }
                setRecoveryMode(false)
            }
        }.onFailure {
            Logger.error("wipeStorage error", it, context = TAG)
        }
    }

    suspend fun restartWithElectrumServer(newServerUrl: String): Result<Unit> = withContext(bgDispatcher) {
        Logger.info("Changing ldk-node electrum server to: '$newServerUrl'", context = TAG)

        validateElectrumServer(newServerUrl).onFailure {
            Logger.warn("Rejected electrum server '$newServerUrl'", it, context = TAG)
            return@withContext Result.failure(it)
        }

        configChangeMutex.withLock {
            waitForNodeToStop().onFailure { return@withContext Result.failure(it) }
            // The on-chain wallet goes first: when it cannot use the server, the node is not touched
            onchainStarter.get().changeServer(newServerUrl) { restartNodeWithElectrumServer(newServerUrl) }
        }
    }

    private suspend fun restartNodeWithElectrumServer(newServerUrl: String): Result<Unit> {
        var stopRequests: Long? = null
        return recoverOnCancellation(stopRequestsSeen = { stopRequests }) {
            whileStartPending {
                stop().onFailure {
                    Logger.error("Failed to stop node during electrum server change", it, context = TAG)
                    return Result.failure(it)
                }
                // A stop requested from here on, during the change's first build included, wins over every start.
                stopRequests = stopRequestCount.get()

                Logger.debug("Starting node with new electrum server: '$newServerUrl'", context = TAG)

                startConfigChange(stopRequests = stopRequests, customServerUrl = newServerUrl)
            }
        }.onFailure {
            // Recover in the background: a wedged node's release can gate the rebuild for tens of
            // seconds, and the caller must surface this failure now rather than block on recovery.
            Logger.warn("Failed ldk-node config change, recovering in background…", context = TAG)
            scope.launch { restartWithPreviousConfig(stopRequests) }
        }.onSuccess {
            runSuspendCatching { settingsStore.update { it.copy(electrumServer = newServerUrl) } }
                .onFailure {
                    Logger.error("Failed to persist electrum server '$newServerUrl'", it, context = TAG)
                    // The on-chain wallet goes back to the server the settings name, and so does the node
                    scope.launch { restartWithPreviousConfig(stopRequests) }
                    return Result.failure(it)
                }

            Logger.info("Successfully changed electrum server", context = TAG)
        }
    }

    /**
     * Starts the node with a changed server, retrying while the build fails because the stopped node's VSS
     * writes keep the store busy, which has nothing to do with the new server. A stop requested meanwhile wins.
     */
    private suspend fun startConfigChange(
        stopRequests: Long?,
        customServerUrl: String? = null,
    ): Result<Unit> {
        var result = startNode(
            shouldRetry = false,
            customServerUrl = customServerUrl,
            stopRequestsSeen = stopRequests,
        )
        var attempt = 1
        // The stopped node's VSS writes can keep retrying for minutes, past one build's wait for them.
        while (result.exceptionOrNull().isKvStoreSetupFailure() && attempt < BUSY_STORE_START_ATTEMPTS) {
            if (pendingStopJob.get() != null) {
                Logger.info("Skipped server change retry because a stop was requested", context = TAG)
                return result
            }
            attempt++
            Logger.warn("Retrying server change start '$attempt/$BUSY_STORE_START_ATTEMPTS'", context = TAG)
            result = startNode(
                shouldRetry = false,
                customServerUrl = customServerUrl,
                shouldCancelPendingStop = false,
                stopRequestsSeen = stopRequests,
            )
        }
        return result
    }

    private inline fun <T> recoverOnCancellation(stopRequestsSeen: () -> Long?, block: () -> T): T {
        try {
            return block()
        } catch (e: CancellationException) {
            // The caller is route-scoped: leaving the screen cancels the change mid-rebuild. stop()
            // and start() rethrow the cancellation instead of reporting a failure, so the onFailure
            // recovery never runs and the node would stay down until the next ON_START. Hand the
            // recovery to the repo scope, which outlives the caller, then preserve the cancellation.
            // A stop requested since the change's own stop still wins over that recovery.
            Logger.warn("Cancelled ldk-node config change, recovering in background…", context = TAG)
            val stopRequests = stopRequestsSeen()
            scope.launch { restartWithPreviousConfig(stopRequests) }
            throw e
        }
    }

    suspend fun validateRgsUrl(url: String): Result<Unit> = withContext(bgDispatcher) {
        val initialTimestamp = 0
        val testUrl = "${url.trimEnd('/')}/$initialTimestamp"
        urlValidator.validate(testUrl)
    }

    suspend fun validateElectrumServer(url: String): Result<Unit> = withContext(bgDispatcher) {
        runSuspendCatching { ElectrumServer.parse(url) }
            .fold(
                onSuccess = { electrumProbeService.probe(it) },
                onFailure = { Result.failure(it) },
            )
    }

    suspend fun getBalanceForAddressType(addressType: AddressType): Result<ULong> =
        withOnchainWallet("getBalanceForAddressType") {
            runSuspendCatching { onchainBackend.balance(OnchainAccount(addressType)).totalSats }
        }

    suspend fun updateAddressType(
        selectedType: String,
        monitoredTypes: List<String>,
    ): Result<Unit> = withContext(bgDispatcher) {
        if (!isChangingAddressType.compareAndSet(false, true)) {
            return@withContext Result.failure(AddressTypeChangeRunningError())
        }
        val isSameWallet = notWipedSinceNow()
        try {
            changeAddressType(selectedType, monitoredTypes).orWalletReplaced(isSameWallet)
        } finally {
            isChangingAddressType.set(false)
        }
    }

    /**
     * The wallet goes first, then the setting, then the node, which is told while it runs and else reads the setting
     * at its next start. It waits for no node. When the node refuses, the old type is selected again, and the new one
     * stays monitored, see [keepBothTypes]. A caller that leaves ends nothing in between.
     */
    private suspend fun changeAddressType(selectedType: String, monitoredTypes: List<String>): Result<Unit> {
        val isSameWallet = notWipedSinceNow()
        val oldSelected = settingsStore.data.first().selectedAddressType
        val oldType = oldSelected.toAddressType() ?: AddressType.P2WPKH
        val addressType = selectedType.toAddressType() ?: AddressType.P2WPKH
        // The old one too: its coins count on
        val required = monitoredTypes + DEFAULT_ADDRESS_TYPE_STRING + selectedType + oldType.toSettingsString()
        var isTouched = false

        return changeInWallet(
            operationName = "updateAddressType",
            isSameWallet = isSameWallet,
            onFailed = {
                if (isTouched) {
                    keepBothTypes(oldSelected, addressType, isSameWallet)
                    runSuspendCatching { if (isSameWallet()) onchainBackend.setPrimaryAddressType(oldType) }
                        .onFailure { logAddressTypeLeft(it) }
                }
            },
        ) {
            val isAdded = addressType !in onchainBackend.monitoredAddressTypes()
            isTouched = true
            onchainBackend.setPrimaryAddressType(addressType)
            val loaded = onchainBackend.monitoredAddressTypes().map { it.toSettingsString() }
            saveAndTellNode(
                isSameWallet = isSameWallet,
                save = {
                    // Never one less than before: it may hold coins, whether the wallet has it or not
                    val types = inOrder(it.addressTypesToMonitor + required + loaded)
                    it.copy(selectedAddressType = selectedType, addressTypesToMonitor = types)
                },
                tell = { lightningService.setPrimaryAddressType(addressType) },
            ).getOrThrow()
            isAdded
        }
    }

    /** What fails once a wipe began failed because of it, and is no error to tell. */
    private fun Result<Unit>.orWalletReplaced(isSameWallet: () -> Boolean): Result<Unit> =
        if (isFailure && !isSameWallet()) Result.failure(WalletReplacedError()) else this

    private fun inOrder(types: Collection<String>): List<String> = ALL_ADDRESS_TYPE_STRINGS.filter { it in types }

    /**
     * Runs [change], which says whether it added a type to the wallet, and [onFailed] when it fails. Once a wipe began
     * nothing is written any more, neither the change nor what was before it: [onFailed] asks before each of its steps.
     */
    private suspend fun changeInWallet(
        operationName: String,
        isSameWallet: () -> Boolean,
        onFailed: suspend () -> Unit,
        change: suspend () -> Boolean,
    ): Result<Unit> = withContext(NonCancellable) {
        withOnchainWallet(operationName) {
            runSuspendCatching {
                if (!isSameWallet()) throw WalletReplacedError()
                val hasAdded = change()
                // The node can take long, and nothing of this change is for the next wallet
                if (!isSameWallet()) throw WalletReplacedError()
                hasAdded
            }
        }.onSuccess { hasAdded ->
            // An address of the new type is given out after its scan
            if (hasAdded) onchainStarter.get().scanSoon()
        }.onFailure {
            onFailed()
        }.map { }
    }

    /**
     * Saves a change of the address types and tells the node, unless it does not run: then it reads the setting. It
     * throws when nothing was saved, and answers with a failure when only the node refused.
     */
    private suspend fun saveAndTellNode(
        isSameWallet: () -> Boolean,
        save: (SettingsData) -> SettingsData,
        tell: suspend () -> Unit,
    ): Result<Unit> = nodeAddressTypesTurn.withLock {
        settingsStore.update { if (isSameWallet()) save(it) else it }
        if (!isSameWallet()) throw WalletReplacedError()
        if (!_lightningState.value.nodeLifecycleState.isRunning()) return@withLock Result.success(Unit)
        runSuspendCatching {
            tell()
            nodeAddressTypes = settingsStore.data.first().nodeAddressTypes()
        }
    }

    /**
     * After a change to [newType] that failed: [oldSelected] is selected again. [newType] stays monitored unless the
     * wallet surely does not have it. A payment sent meanwhile could have left its change there, and those coins would
     * be missing after the next open. Its balance is no proof: a payment can be under way.
     */
    private suspend fun keepBothTypes(oldSelected: String, newType: AddressType, isSameWallet: () -> Boolean) {
        val kept = listOfNotNull(oldSelected, newType.toSettingsString().takeIf { mayBeInWallet(newType) })
        runSuspendCatching {
            settingsStore.update {
                if (!isSameWallet()) return@update it
                it.copy(
                    selectedAddressType = oldSelected,
                    addressTypesToMonitor = inOrder(it.addressTypesToMonitor + kept),
                )
            }
        }.onFailure { Logger.error("Failed to restore the address types", it, context = TAG) }
        if (isSameWallet() && newType.toSettingsString() in kept) onchainStarter.get().scanSoon()
    }

    private suspend fun mayBeInWallet(type: AddressType): Boolean =
        runSuspendCatching { type in onchainBackend.monitoredAddressTypes() }.getOrDefault(true)

    // It costs sync time and hides nothing. The next open loads what the setting names.
    private fun logAddressTypeLeft(error: Throwable) {
        if (error !is OnchainWalletNotOpen) {
            Logger.warn("Failed to set the on-chain wallet's address types back: ${redacted(error)}", context = TAG)
        }
    }

    private suspend fun addToWallet(type: AddressType) {
        if (type !in onchainBackend.monitoredAddressTypes()) onchainBackend.addMonitoredAddressType(type)
    }

    suspend fun setMonitoring(addressType: AddressType, enabled: Boolean): Result<Unit> = withContext(bgDispatcher) {
        if (!isChangingAddressType.compareAndSet(false, true)) {
            return@withContext Result.failure(AddressTypeChangeRunningError())
        }
        val isSameWallet = notWipedSinceNow()
        try {
            changeMonitoring(addressType, enabled).orWalletReplaced(isSameWallet)
        } finally {
            isChangingAddressType.set(false)
        }
    }

    private suspend fun changeMonitoring(addressType: AddressType, enabled: Boolean): Result<Unit> =
        if (enabled) startMonitoring(addressType) else stopMonitoring(addressType)

    /**
     * The order of [changeAddressType]. The type stays on when only the node refuses: the wallet may have found coins
     * there by then, and the node reads the setting at its next start.
     */
    private suspend fun startMonitoring(addressType: AddressType): Result<Unit> {
        val isSameWallet = notWipedSinceNow()
        var isTouched = false
        return changeInWallet(
            operationName = "setMonitoring",
            isSameWallet = isSameWallet,
            onFailed = {
                // Loaded although it failed, or not saved
                if (isTouched && mayBeInWallet(addressType)) keepAddressType(addressType, isSameWallet)
            },
        ) {
            val isAdded = addressType !in onchainBackend.monitoredAddressTypes()
            isTouched = true
            if (isAdded) onchainBackend.addMonitoredAddressType(addressType)
            saveAndTellNode(
                isSameWallet = isSameWallet,
                save = {
                    val types = (it.addressTypesToMonitor + addressType.toSettingsString()).distinct()
                    it.copy(addressTypesToMonitor = types)
                },
                tell = { lightningService.addAddressTypeToMonitor(addressType) },
            ).onFailure { Logger.warn("Failed to tell the node of a monitored address type", it, context = TAG) }
            isAdded
        }
    }

    private suspend fun stopMonitoring(addressType: AddressType): Result<Unit> {
        suspend fun refusal(): AppError? {
            val settings = settingsStore.data.first()
            return validateDisableMonitoring(addressType, settings, settings.addressTypesToMonitor)
        }
        val isSameWallet = notWipedSinceNow()
        refusal()?.let { return Result.failure(it) }
        // Nothing is written yet, so there is nothing to take back
        if (!awaitNodeNotStarting()) return Result.failure(NodeStillStartingError())
        refusal()?.let { return Result.failure(it) }
        return dropAddressType(addressType.toSettingsString(), isSameWallet)
    }

    /**
     * Takes a type away: the setting, the node, the wallet last, so that the wallet always has the types the node has.
     * What the node keeps stays everywhere, and so does a type that got money meanwhile: the node can take long.
     */
    private suspend fun dropAddressType(
        typeStr: String,
        isSameWallet: () -> Boolean,
    ): Result<Unit> = withContext(NonCancellable) {
        val type = typeStr.toAddressType() ?: return@withContext Result.failure(AppError("Unknown address type"))
        val dropped = nodeAddressTypesTurn.withLock {
            runSuspendCatching {
                settingsStore.update {
                    if (isSameWallet()) it.copy(addressTypesToMonitor = it.addressTypesToMonitor - typeStr) else it
                }
                if (!isSameWallet()) throw WalletReplacedError()
                if (_lightningState.value.nodeLifecycleState.isRunning()) {
                    removeFromNode(type)
                    nodeAddressTypes = settingsStore.data.first().nodeAddressTypes()
                }
            }
        }
        dropped.onFailure {
            keepAddressType(type, isSameWallet)
            Logger.error("Failed to stop monitoring '$typeStr'", it, context = TAG)
            return@withContext Result.failure(it)
        }
        val refusal = when (getBalanceForAddressType(type).getOrNull()) {
            0uL -> openPaymentRefusal(type)
            null -> AppError("Cannot disable monitoring: failed to verify balance")
            else -> AppError("Cannot disable monitoring: address type has balance")
        }
        if (refusal != null) {
            keepAddressType(type, isSameWallet)
            return@withContext Result.failure(refusal)
        }
        if (!isSameWallet()) return@withContext Result.failure(WalletReplacedError())
        runSuspendCatching { onchainBackend.removeMonitoredAddressType(type) }.onFailure { logAddressTypeLeft(it) }
        Result.success(Unit)
    }

    /** A node that does not have [type], as when it refused to add it, has nothing to take away. */
    private suspend fun removeFromNode(type: AddressType) {
        runSuspendCatching { lightningService.removeAddressTypeFromMonitor(type) }.onFailure { error ->
            val causes = generateSequence(error) { it.cause }
            if (causes.none { it is NodeException.AddressTypeNotMonitored }) throw error
        }
    }

    /** False when the node still starts after [NODE_START_LIMIT]. With a stopped or failed node it ends at once. */
    private suspend fun awaitNodeNotStarting(): Boolean = withTimeoutOrNull(NODE_START_LIMIT) {
        _lightningState.first {
            val state = it.nodeLifecycleState
            !state.isStarting() && state !is NodeLifecycleState.Initializing
        }
    } != null

    private suspend fun validateDisableMonitoring(
        addressType: AddressType,
        settings: SettingsData,
        monitoredTypes: List<String>,
    ): AppError? {
        val configurationError = when {
            addressType == AddressType.P2WPKH ->
                AppError("Cannot disable monitoring: Native SegWit is required for Blocktank refunds")
            addressType == settings.selectedAddressType.toAddressType() ->
                AppError("Cannot disable monitoring: address type is currently selected")
            isLastRequiredNativeWitnessWallet(addressType, monitoredTypes) -> AppError(
                "Cannot disable monitoring: at least one Native SegWit or Taproot wallet required for Lightning"
            )
            else -> null
        }
        if (configurationError != null) return configurationError

        // A payment to the type can still be missing in the balance
        if (!onchainStarter.get().isHistoryComplete()) return OnchainHistoryNotCompleteError()
        val balance = getBalanceForAddressType(addressType).getOrElse {
            return AppError("Cannot disable monitoring: failed to verify balance")
        }
        if (balance > 0uL) return AppError("Cannot disable monitoring: address type has balance")
        return openPaymentRefusal(addressType)
    }

    /** Until a payment is confirmed its coins can come back to [type], where a wallet without the type loses them. */
    private suspend fun openPaymentRefusal(type: AddressType): AppError? {
        // The amounts in the list are net of the loaded types, so all that were used have to be loaded or looked at
        if (runSuspendCatching { onchainBackend.isTypeLookOwed() }.getOrDefault(true)) {
            return OnchainHistoryNotCompleteError()
        }
        val listed = runSuspendCatching {
            // A sync that runs has listed payments whose coins are not stored yet
            onchainBackend.listedTransactions() ?: run {
                onchainStarter.get().sync(OnchainSyncReason.RETRY)
                onchainBackend.listedTransactions()
            }
        }.getOrNull()
        return when (typeUse(listOf(type), listed).getValue(type)) {
            OnchainTypeUse.NONE -> null
            OnchainTypeUse.COINS -> AppError("Cannot disable monitoring: address type has balance")
            OnchainTypeUse.OPEN_PAYMENT -> AddressTypeInOpenPaymentError()
            OnchainTypeUse.UNKNOWN -> AppError("Cannot disable monitoring: failed to verify open payments")
        }
    }

    /**
     * What each of [types] is needed for, with the wallet's [listed] transactions, null when they cannot be told. An
     * unconfirmed payment to a type needs no look of its own: it is in the balance until another one spends it.
     */
    private suspend fun typeUse(
        types: Collection<AddressType>,
        listed: Map<String, OnchainListing>?,
    ): Map<AddressType, OnchainTypeUse> {
        val spent = runSuspendCatching { typesOfRecordedPayments() + typesOfListedPayments(listed) }.onFailure {
            Logger.warn("Failed to read the open payments: ${redacted(it)}", context = TAG)
        }.getOrDefault(setOf(null))
        return types.associateWith { type ->
            val balance = getBalanceForAddressType(type).getOrNull()
            when {
                balance != null && balance > 0uL -> OnchainTypeUse.COINS
                type in spent -> OnchainTypeUse.OPEN_PAYMENT
                balance == null || null in spent -> OnchainTypeUse.UNKNOWN
                else -> OnchainTypeUse.NONE
            }
        }
    }

    /** The types the wallet's broadcast records and the open attempt spend from, with null when one cannot be told. */
    private suspend fun typesOfRecordedPayments(): Set<AddressType?> {
        val attempt = onchainSendAttemptStore.current()?.takeIf { it.isUnresolved }
        val coins = onchainBackend.pendingBroadcasts().map { coinsOf(it.txid) } +
            listOfNotNull(attempt?.let { coinsOf(it) })
        return coins.flatMap { spent -> addressTypesOf(spent).ifEmpty { setOf(null) } }.toSet()
    }

    /**
     * The same for the unconfirmed transactions among [listed], whoever sent them: the wallet has no record of what a
     * released version or another phone sent. One is a payment of this wallet when its [OnchainListing.netSats] is
     * negative. A listed parent does not tell that: who pays the wallet twice can spend the change of the first
     * payment.
     */
    private suspend fun typesOfListedPayments(listed: Map<String, OnchainListing>?): Set<AddressType?> {
        if (listed == null) return setOf(null)
        return listed.filterValues { it.height == 0u && it.netSats < 0 }.keys
            .flatMap { addressTypesOf(coinsOf(it)).ifEmpty { setOf(null) } }.toSet()
    }

    private suspend fun coinsOf(txid: String): List<OnchainOutpoint> =
        coreService.activity.storedOnchainTransaction(txid)?.inputs.orEmpty()

    private suspend fun coinsOf(attempt: OnchainSendAttempt): List<OnchainOutpoint> =
        attempt.originalInputs?.takeIf { it.isNotEmpty() } ?: attempt.txid?.let { coinsOf(it) }.orEmpty()

    /**
     * Whether a coin of the dropped payment [txid] was spent or is held by another one. False when that cannot be
     * told: a coin of an address type that is off is missing in the list too.
     */
    suspend fun hasLostCoin(txid: Txid): Boolean = withContext(bgDispatcher) {
        runSuspendCatching {
            val spendable = onchainBackend.spendableOutputs().map { it.outpoint }.toSet()
            val settings = settingsStore.data.first()
            val typesOn = settings.addressTypesToMonitor + settings.selectedAddressType
            coinsOf(txid).filter { it !in spendable }
                .any { coin -> addressTypesOf(listOf(coin)).any { it != null && it.toSettingsString() in typesOn } }
        }.onFailure {
            Logger.warn("Failed to read the coins of a payment: ${redacted(it)}", context = TAG)
        }.getOrDefault(false)
    }

    /** The address types [coins] were paid to, with null for a coin whose stored transaction does not tell it. */
    private suspend fun addressTypesOf(coins: List<OnchainOutpoint>): Set<AddressType?> = coins.map { coin ->
        val paidBy = runSuspendCatching { coreService.activity.storedOnchainTransaction(coin.txid) }.getOrNull()
        paidBy?.outputs?.find { it.vout == coin.vout }?.address?.addressTypeFromAddress()?.toAddressType()
    }.toSet()

    /**
     * Turns the address types on again that are off and that a payment returned coins to: a dropped one, or the open
     * attempt when the wallet has no record of it. Returns the types it turned on, each with the payment's txid. A
     * coin whose type cannot be read does not hold back the others. What fails here is tried again after the next sync.
     */
    suspend fun monitorTypesOfReturnedCoins(): Map<AddressType, String> = withContext(bgDispatcher) {
        val isSameWallet = notWipedSinceNow()
        val entries = onchainBackend.pendingBroadcasts()
        val payments = entries.filter { it.state == OnchainPendingBroadcastEntry.State.DROPPED }
            .map { it.txid to coinsOf(it.txid) }.toMutableList()
        val attempt = onchainSendAttemptStore.current()?.takeIf { it.isUnresolved }
        val versions = attempt?.let { it.candidateTxids + listOfNotNull(it.txid) }.orEmpty()
        val hasEntry = entries.any { entry -> versions.any { it.equals(entry.txid, ignoreCase = true) } }
        if (attempt != null && versions.isNotEmpty() && !hasEntry) payments += versions.last() to coinsOf(attempt)

        val turnedOn = mutableMapOf<AddressType, String>()
        for ((txid, coins) in payments) {
            val types = addressTypesOf(coins)
            if ((types.isEmpty() || null in types) && unreadableReturns.add(txid)) {
                Logger.warn("Failed to read the address type of each coin of a payment", context = TAG)
            }
            for (type in types.filterNotNull()) {
                val settings = settingsStore.data.first()
                if (type.toSettingsString() in settings.addressTypesToMonitor + settings.selectedAddressType) continue
                if (!isSameWallet()) return@withContext emptyMap()
                setMonitoring(type, enabled = true).onSuccess { turnedOn[type] = txid }.onFailure {
                    Logger.warn("Failed to turn on '$type' for a returned coin: ${redacted(it)}", context = TAG)
                }
            }
        }
        turnedOn
    }

    /**
     * Ends the look at the address types that were off when this wallet was first scanned: those with coins or an open
     * payment are turned on and the others are taken away again. It does nothing while there is no look to end. What
     * fails, or meets another change of a type, is done after the next sync, and by the next start if the app dies.
     */
    suspend fun endTypeLook(): Unit = withContext(bgDispatcher) {
        if (!isChangingAddressType.compareAndSet(false, true)) return@withContext
        val isSameWallet = notWipedSinceNow()
        try {
            val look = onchainBackend.typeLook() ?: return@withContext
            val typesOn = typesOn()
            val uses = typeUse(look.types.filter { it !in typesOn }, look.listed)
            val used = uses.filterValues { it != OnchainTypeUse.NONE }.keys
            if (!isSameWallet()) return@withContext
            if (used.isNotEmpty()) onchainBackend.addTypesToTell(used)
            used.forEach { startMonitoring(it).getOrThrow() }
            if (!isSameWallet()) return@withContext
            if (!onchainBackend.endTypeLook(unused = uses.keys - used)) return@withContext
            val types = look.types.joinToString { it.toSettingsString() }
            val outcome = uses.entries.joinToString { "${it.key.toSettingsString()}=${it.value}" }
            val tookMs = nowMillis() - look.startedAtMs
            Logger.info("Looked at address types '$types' in '$tookMs' ms: '$outcome'", context = TAG)
        } finally {
            isChangingAddressType.set(false)
        }
    }

    /** The types [endTypeLook] turned on, that are still on, until [toldTypes]. */
    suspend fun typesToTell(): Set<AddressType> = withContext(bgDispatcher) {
        onchainBackend.typesToTell().takeIf { it.isNotEmpty() }?.intersect(typesOn()).orEmpty()
    }

    suspend fun toldTypes(types: Set<AddressType>): Unit = withContext(bgDispatcher) {
        runSuspendCatching { onchainBackend.toldTypes(types) }
            .onFailure { Logger.warn("Failed to write that types were told: ${redacted(it)}", context = TAG) }
    }

    private suspend fun typesOn(): Set<AddressType> = settingsStore.data.first().withRequiredNativeSegwitMonitoring()
        .let { it.addressTypesToMonitor + it.selectedAddressType }.mapNotNull { it.toAddressType() }.toSet()

    fun isChangingAddressType(): Boolean = isChangingAddressType.get()

    /**
     * Takes the address types without a balance away that a restore added. False when it could not look: while a type
     * is being changed, the history of the wallet is not complete, no sync works, or the node has a channel or money of
     * a closed one, or does not tell, and when it kept a type for an open payment. The caller asks again later then.
     *
     * The node pays a closed channel to the address type that was selected when the channel was opened, and savings
     * would not show that money without the type. So the balances are read after a sync that began when the node had
     * nothing left of any channel.
     */
    suspend fun pruneEmptyAddressTypesAfterRestore(): Boolean = withContext(bgDispatcher) {
        val isSameWallet = notWipedSinceNow()
        // Before the list is taken: it can stay so for months, and the user can change the types meanwhile
        if (!isDoneWithChannels() || !onchainStarter.get().isHistoryComplete()) return@withContext false
        // The first one can be a sync that already ran, the second one began after it
        onchainStarter.get().sync(OnchainSyncReason.CHANNELS_GONE)
        if (onchainStarter.get().sync(OnchainSyncReason.CHANNELS_GONE).isFailure) return@withContext false
        // A change by the user has the list for itself, and so has this
        if (!isChangingAddressType.compareAndSet(false, true)) return@withContext false
        try {
            // Asked again right before the balances are read: the wait can have been long
            awaitNodeNotStarting() && isDoneWithChannels() &&
                onchainStarter.get().isHistoryComplete() && removeEmptyAddressTypes(isSameWallet)
        } finally {
            isChangingAddressType.set(false)
        }
    }

    /** True when the node has no channel and nothing of a closed one on its way. False also when it does not tell. */
    private fun isDoneWithChannels(): Boolean {
        val balances = if (getChannels()?.isEmpty() == true) lightningService.balances else null
        return balances != null && balances.lightningBalances.isEmpty() &&
            balances.pendingBalancesFromChannelClosures.isEmpty()
    }

    private suspend fun removeEmptyAddressTypes(isSameWallet: () -> Boolean): Boolean {
        val settings = settingsStore.data.first()
        val selectedType = settings.selectedAddressType.toAddressType() ?: AddressType.P2WPKH
        val monitored = settings.addressTypesToMonitor

        val empty = monitored.filter { typeStr ->
            if (typeStr == DEFAULT_ADDRESS_TYPE_STRING) return@filter false
            if (typeStr == settings.selectedAddressType) return@filter false
            val type = typeStr.toAddressType() ?: return@filter false
            val balance = getBalanceForAddressType(type).getOrNull() ?: return@filter false
            if (balance != 0uL) return@filter false
            val wouldLeaveNativeWitness = (selectedType in NATIVE_WITNESS_TYPES) ||
                monitored.any { it != typeStr && it.toAddressType() in NATIVE_WITNESS_TYPES }
            wouldLeaveNativeWitness
        }
        var isDone = true
        for (typeStr in empty) {
            // The settings can have changed while the balances were read, as by a restore
            val current = settingsStore.data.first()
            if (typeStr in current.addressTypesToMonitor && typeStr != current.selectedAddressType) {
                // One that an open payment needs can go once that is confirmed
                val error = dropAddressType(typeStr, isSameWallet).exceptionOrNull()
                if (error is AddressTypeInOpenPaymentError || error is OnchainHistoryNotCompleteError) isDone = false
            }
        }
        return isDone
    }

    private fun isLastRequiredNativeWitnessWallet(addressType: AddressType, monitoredTypes: List<String>): Boolean {
        if (addressType !in NATIVE_WITNESS_TYPES) return false
        val monitored = monitoredTypes.mapNotNull { it.toAddressType() }
        val remaining = monitored.filter { it != addressType && it in NATIVE_WITNESS_TYPES }
        return remaining.isEmpty()
    }

    /** [stopRequestsSeen] is the failed change's reading: a stop requested since then wins over recovery. */
    private suspend fun restartWithPreviousConfig(
        stopRequestsSeen: Long? = null,
    ): Result<Unit> = withContext(bgDispatcher) {
        // Runs detached from the failed change, so it takes the same transaction lock: without it
        // this recovery can restart the previous config between a later change's stop and start.
        configChangeMutex.withLock {
            if (stopRequestsSeen != null && stopRequestCount.get() != stopRequestsSeen) {
                Logger.info("Skipped recovery because a stop was requested", context = TAG)
                return@withContext Result.failure(NodeStartYieldedToStopError(null))
            }
            Logger.debug("Stopping node for recovery attempt", context = TAG)

            whileStartPending {
                stop().onFailure { e ->
                    Logger.error("Failed to stop node during recovery", e, context = TAG)
                    return@withContext Result.failure(e)
                }

                Logger.debug("Starting node with previous config for recovery", context = TAG)
                val stopRequests = stopRequestCount.get()

                var result: Result<Unit>
                var attempt = 0
                // The stopped node's VSS writes can keep retrying for minutes, past one build's wait for them.
                do {
                    // A stop requested since the app went to the background wins over recovery.
                    if (pendingStopJob.get() != null) {
                        Logger.info("Skipped recovery start because a stop was requested", context = TAG)
                        return@withContext Result.failure(NodeStartYieldedToStopError(null))
                    }
                    attempt++
                    if (attempt > 1) {
                        Logger.warn("Retrying recovery start '$attempt/$BUSY_STORE_START_ATTEMPTS'", context = TAG)
                    }
                    // A direct stop since recovery's own stop wins over every attempt.
                    result = startNode(
                        shouldRetry = false,
                        shouldCancelPendingStop = false,
                        stopRequestsSeen = stopRequests,
                    )
                } while (result.exceptionOrNull().isKvStoreSetupFailure() && attempt < BUSY_STORE_START_ATTEMPTS)
                result.onSuccess {
                    Logger.debug("Successfully started node with previous config", context = TAG)
                }.onFailure {
                    Logger.error("Failed starting node with previous config", it, context = TAG)
                }
            }
        }
    }

    private suspend fun waitForNodeToStop(): Result<Unit> = withContext(bgDispatcher) {
        if (_lightningState.value.nodeLifecycleState == NodeLifecycleState.Stopping) {
            Logger.debug("Waiting for node to stop…", context = TAG)
            val stopped = withTimeoutOrNull(30.seconds) {
                _lightningState.first { it.nodeLifecycleState == NodeLifecycleState.Stopped }
            }
            if (stopped == null) {
                val error = NodeStopTimeoutError()
                Logger.warn(error.message, context = TAG)
                return@withContext Result.failure(error)
            }
        }
        return@withContext Result.success(Unit)
    }

    suspend fun disconnectIdlePeers(): Result<Unit> = executeWhenNodeRunning("disconnectIdlePeers") {
        runSuspendCatching { lightningService.disconnectIdlePeers() }.also {
            syncState()
        }
    }

    /** Signs [message] with the node key as a Lightning signed message, zbase32 encoded. */
    suspend fun signMessage(message: String): Result<String> = executeWhenNodeRunning("signMessage") {
        runSuspendCatching { lightningService.sign(message) }
    }

    suspend fun newAddress(): Result<String> = withOnchainWallet("newAddress") {
        requireWalletRestoreComplete()
        runCatching { onchainBackend.newAddress().address }
    }

    suspend fun newAddressInfoForType(
        addressType: AddressType,
        isForContact: Boolean = false,
    ): Result<OnchainAddress> = withOnchainWallet("newAddressInfoForType") {
        requireWalletRestoreComplete()
        runSuspendCatching { onchainBackend.newAddress(OnchainAccount(addressType), isForContact) }
    }

    suspend fun addressInfoForType(addressType: AddressType, receiveIndex: Int): Result<OnchainAddress> =
        withOnchainWallet("addressInfoForType") {
            runSuspendCatching {
                onchainBackend.addressAt(OnchainAccount(addressType), OnchainKeychain.RECEIVE, receiveIndex.toUInt())
            }
        }

    suspend fun addressInfosForType(
        addressType: AddressType,
        isChange: Boolean,
        startIndex: Int,
        count: Int,
    ): Result<List<OnchainAddress>> =
        withOnchainWallet("addressInfosForType") {
            runCatching {
                onchainBackend.addresses(
                    account = OnchainAccount(addressType),
                    keychain = if (isChange) OnchainKeychain.CHANGE else OnchainKeychain.RECEIVE,
                    start = startIndex.toUInt(),
                    count = count.toUInt(),
                )
            }
        }

    suspend fun revealReceiveAddresses(toReceiveIndex: Int, forType: AddressType): Result<Unit> =
        withOnchainWallet("revealReceiveAddresses") {
            runSuspendCatching {
                onchainBackend.revealReceiveAddresses(OnchainAccount(forType), toReceiveIndex.toUInt())
            }
        }

    /**
     * Creates an invoice on the node or on Spark. A [isContactEndpoint] invoice is published to Paykit contacts, who
     * pay it any amount, so it prefers Spark unless the node's inbound covers [AMOUNTLESS_NODE_INBOUND_SATS].
     */
    suspend fun createInvoice(
        amountSats: ULong? = null,
        description: String,
        expirySeconds: UInt = Defaults.bolt11ExpirySec,
        isContactEndpoint: Boolean = false,
    ): Result<String> {
        val createOnSpark = suspend {
            requireWalletRestoreComplete()
            sparkRepo.createInvoice(amountSats, description, expirySeconds)
        }
        // Spark needs no node, so its invoice is made at once. Before the node runs its channels can't take it, even
        // ones a stopped node left in the state, so Spark takes the invoice whenever it can receive.
        if (isReceivedOnSparkBeforeNodeRuns()) {
            return executeWithoutNode("createInvoice", createOnSpark)
        }
        return executeWhenNodeRunning("createInvoice") {
            if (shouldReceiveWithSpark(amountSats, isContactEndpoint)) return@executeWhenNodeRunning createOnSpark()
            requireWalletRestoreComplete()
            runCatching { lightningService.receive(amountSats, description, expirySeconds) }
        }
    }

    suspend fun createInvoiceMsats(
        amountMsats: ULong,
        description: String,
        expirySeconds: UInt = Defaults.bolt11ExpirySec,
    ): Result<String> {
        // An LNURL withdrawal is paid at exactly this amount, which a whole-sat Spark invoice can't hold unless it
        // has no sub-sat part; the channels take such an amount when they can, else it is refused before the callback.
        val amountSats = (amountMsats.safe() + (MSATS_PER_SAT - 1uL).safe()) / MSATS_PER_SAT
        val createOnSpark = suspend {
            requireWalletRestoreComplete()
            if (amountMsats % MSATS_PER_SAT != 0uL) {
                Result.failure(SubSatAmountUnsupportedError(amountMsats))
            } else {
                sparkRepo.createInvoice(amountSats.takeIf { it > 0uL }, description, expirySeconds)
            }
        }
        // A sub-sat amount waits for the node's channels, which take it exactly
        val isWholeSat = amountMsats % MSATS_PER_SAT == 0uL
        if (isWholeSat && isReceivedOnSparkBeforeNodeRuns()) {
            return executeWithoutNode("createInvoiceMsats", createOnSpark)
        }
        return executeWhenNodeRunning("createInvoiceMsats") {
            if (shouldReceiveWithSpark(amountSats)) return@executeWhenNodeRunning createOnSpark()
            requireWalletRestoreComplete()
            runCatching { lightningService.receiveMsats(amountMsats, description, expirySeconds) }
        }
    }

    private fun isReceivedOnSparkBeforeNodeRuns(): Boolean =
        !_lightningState.value.nodeLifecycleState.isRunning() && sparkRepo.canReceive()

    /** While Spark receives in the node's place, an invoice the node made can't be paid and needs one from Spark. */
    suspend fun needsSparkInvoice(bolt11: String, paymentHash: String): Boolean =
        isReceivedOnSparkBeforeNodeRuns() && !sparkRepo.madeInvoice(bolt11, paymentHash)

    private suspend fun <T> executeWithoutNode(
        operationName: String,
        operation: suspend () -> Result<T>,
    ): Result<T> = withContext(bgDispatcher) {
        Logger.verbose("Operation called without the node: '$operationName'", context = TAG)
        executeOperation(operationName, operation)
    }

    /**
     * Receives on Spark when no ready channel has the inbound capacity for [amountSats]. An amountless contact endpoint
     * stays on the node only when its inbound covers [AMOUNTLESS_NODE_INBOUND_SATS].
     */
    private fun shouldReceiveWithSpark(amountSats: ULong?, isContactEndpoint: Boolean = false): Boolean {
        if (!sparkRepo.canReceive()) return false
        val readyChannels = _lightningState.value.channels.filter { it.isChannelReady }
        val neededSats = amountSats?.takeIf { it > 0uL } ?: AMOUNTLESS_NODE_INBOUND_SATS.takeIf { isContactEndpoint }
        return !ReceiveLiquidityDecision.canCreateLightningInvoice(
            hasReadyChannels = readyChannels.isNotEmpty(),
            inboundCapacitySats = readyChannels.calculateRemoteBalance(),
            invoiceAmountSats = neededSats,
        )
    }

    /** Pays with Spark when no channel has the outbound capacity for the invoice amount. */
    private fun shouldPayWithSpark(bolt11: String, sats: ULong?): Boolean {
        val amountSats = invoiceAmountSats(bolt11, sats) ?: return false
        return !canChannelsSend(amountSats) && sparkRepo.canSend(amountSats)
    }

    private fun canChannelsSend(amountSats: ULong): Boolean {
        val state = _lightningState.value
        return state.nodeLifecycleState.canRun() && state.channels.totalNextOutboundHtlcLimitSats() >= amountSats
    }

    private fun invoiceAmountSats(bolt11: String, sats: ULong?): ULong? =
        sats ?: runCatching { Bolt11Invoice.fromStr(bolt11).amountMilliSatoshis() }.getOrNull()
            ?.let { it / MSATS_PER_SAT }

    suspend fun fetchLnurlInvoice(
        data: LnurlPayData,
        amountMsats: ULong,
        comment: String? = null,
    ): Result<LightningInvoice> {
        return runCatching {
            val bolt11 = coreService.getLnurlInvoiceForPayData(data, amountMsats, comment)
            val decoded = (coreService.decode(bolt11) as Scanner.Lightning).invoice
            return@runCatching decoded
        }.recoverCatching {
            throw it.toLnurlPayInvoiceError()
        }.onFailure {
            Logger.error(
                "Failed to fetch LNURL invoice, uri: '${data.uri}', amountMsats: '$amountMsats', comment: '$comment'",
                it,
                context = TAG,
            )
        }
    }

    suspend fun requestLnurlWithdraw(
        k1: String,
        callback: String,
        paymentRequest: String,
    ): Result<LnurlWithdrawResponse> = executeWithoutNode("requestLnurlWithdraw") {
        // Only calls the service back, so a withdrawal into a Spark invoice needs no node.
        requireWalletRestoreComplete()
        val callbackUrl = createWithdrawCallbackUrl(k1, callback, paymentRequest)
        Logger.debug("handleLnurlWithdraw callbackUrl generated: '$callbackUrl'", context = TAG)
        lnurlService.requestLnurlWithdraw(callbackUrl)
    }

    suspend fun requestLnurlAuth(
        k1: String,
        callback: String,
        domain: String,
    ): Result<String> = runCatching {
        val mnemonic = keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name) ?: throw ServiceError.MnemonicNotFound()
        val passphrase = keychain.loadString(Keychain.Key.BIP39_PASSPHRASE.name)

        lnurlAuth(
            k1 = k1,
            callback = callback,
            domain = domain,
            network = Env.network.toCoreNetwork(),
            bip32Mnemonic = mnemonic,
            bip39Passphrase = passphrase,
        ).also {
            Logger.debug("LNURL auth result: '$it'", context = TAG)
        }
    }.onFailure {
        Logger.error("requestLnurlAuth error, k1: $k1, callback: $callback, domain: $domain", it, context = TAG)
    }

    suspend fun payInvoice(
        bolt11: String,
        sats: ULong? = null,
    ): Result<PaymentId> = payInvoice(bolt11, sats, onBeforeSend = { true })

    suspend fun payInvoice(
        bolt11: String,
        sats: ULong? = null,
        onBeforeSend: suspend () -> Boolean,
    ): Result<PaymentId> = payInvoice(bolt11, sats, null, onBeforeSend)

    suspend fun payInvoice(
        bolt11: String,
        sats: ULong?,
        paymentDeadlineAt: Instant?,
        onBeforeSend: suspend () -> Boolean,
    ): Result<PaymentId> = payInvoice(bolt11, sats, paymentDeadlineAt, maxTotalRoutingFeeMsat = null, onBeforeSend)

    /**
     * Like [payInvoice], with [isAuthorizedAtSubmission] checked again where the send is submitted: on the node's
     * queue, or right before Spark sends. When it is false, nothing is sent and the result fails with
     * [ServiceError.PaymentStoppedAtSubmission].
     */
    suspend fun payInvoiceAuthorizedAtSubmission(
        bolt11: String,
        sats: ULong?,
        isAuthorizedAtSubmission: () -> Boolean,
        onBeforeSend: suspend () -> Boolean,
    ): Result<PaymentId> = payInvoiceChecked(
        bolt11 = bolt11,
        sats = sats,
        paymentDeadlineAt = null,
        maxTotalRoutingFeeMsat = null,
        isAuthorizedAtSubmission = isAuthorizedAtSubmission,
        onBeforeSend = onBeforeSend,
    )

    /**
     * Like [payInvoice], with [onBeforeSend] run again right before the send is submitted, after the last journal
     * write on either rail, for a check with no side effects such as a payment request's authorization. When it is
     * false there, nothing is sent and the result fails with [ServiceError.PaymentStoppedAtSubmission].
     */
    suspend fun payInvoiceRecheckedAtSubmission(
        bolt11: String,
        sats: ULong?,
        paymentDeadlineAt: Instant?,
        maxTotalRoutingFeeMsat: ULong? = null,
        onBeforeSend: suspend () -> Boolean,
    ): Result<PaymentId> = payInvoiceChecked(
        bolt11 = bolt11,
        sats = sats,
        paymentDeadlineAt = paymentDeadlineAt,
        maxTotalRoutingFeeMsat = maxTotalRoutingFeeMsat,
        isAuthorizedAtSubmission = null,
        rechecksBeforeSend = true,
        onBeforeSend = onBeforeSend,
    )

    suspend fun payInvoice(
        bolt11: String,
        sats: ULong?,
        paymentDeadlineAt: Instant?,
        maxTotalRoutingFeeMsat: ULong?,
        onBeforeSend: suspend () -> Boolean,
    ): Result<PaymentId> = payInvoiceChecked(
        bolt11 = bolt11,
        sats = sats,
        paymentDeadlineAt = paymentDeadlineAt,
        maxTotalRoutingFeeMsat = maxTotalRoutingFeeMsat,
        isAuthorizedAtSubmission = null,
        onBeforeSend = onBeforeSend,
    )

    @Suppress("LongParameterList")
    private suspend fun payInvoiceChecked(
        bolt11: String,
        sats: ULong?,
        paymentDeadlineAt: Instant?,
        maxTotalRoutingFeeMsat: ULong?,
        isAuthorizedAtSubmission: (() -> Boolean)?,
        rechecksBeforeSend: Boolean = false,
        isRetryAfterNodeStart: Boolean = false,
        onBeforeSend: suspend () -> Boolean,
    ): Result<PaymentId> {
        // The rail is picked again on every attempt, so each one checks the other holds no live send of the invoice.
        val paymentHash = runCatching { Bolt11Invoice.fromStr(bolt11).paymentHash() }.getOrNull()
        if (shouldPayWithSpark(bolt11, sats)) {
            runCatching { requireWalletRestoreComplete() }.onFailure { return Result.failure(it) }
            val key = ldkSendKey(bolt11, paymentHash)
            val wipesBefore = wipeCount.get()
            // Read before the checks, so a send of either rail recorded after them refuses this one at submission.
            val ldkRecordsBefore = ldkSendRecords.get()
            val sparkRecordsBefore = sparkRepo.sendRecordMark()
            runSuspendCatching { earlierNodeSend(bolt11, paymentHash) }
                .getOrElse {
                    // Nothing is authorized or admitted yet, so the payment starts over once the node can list its
                    // sends: the rail is picked again, and an earlier node send of the invoice is found.
                    val canRetry = it is ServiceError.NodeNotStarted && !isRetryAfterNodeStart
                    if (!canRetry || !awaitNodeListing(wipesBefore)) return Result.failure(it)
                    return payInvoiceChecked(
                        bolt11 = bolt11,
                        sats = sats,
                        paymentDeadlineAt = paymentDeadlineAt,
                        maxTotalRoutingFeeMsat = maxTotalRoutingFeeMsat,
                        isAuthorizedAtSubmission = isAuthorizedAtSubmission,
                        rechecksBeforeSend = rechecksBeforeSend,
                        isRetryAfterNodeStart = true,
                        onBeforeSend = onBeforeSend,
                    )
                }
                ?.let {
                    // The node paid it, so its caller settles from the node's payment, as its event already fired.
                    if (it is EarlierSend.Paid) recordSendRail(it.paymentHash, LightningRail.Ldk)
                    return it.toResult()
                }
            var isAdmitted = false
            var isRefused = false
            var railBefore: LightningRail? = null
            var isChecked = false
            val authorizeSend: suspend () -> Boolean = authorize@{
                // Spark's check right before it sends, and its retry of a send whose leaves it couldn't select, keep
                // the send's admission and recheck only the caller's check at submission, which has no side effects:
                // the whole check for a caller that rechecks it, else its check at submission.
                if (isChecked) {
                    if (rechecksBeforeSend) return@authorize onBeforeSend()
                    return@authorize isAuthorizedAtSubmission?.invoke() ?: true
                }
                isChecked = true
                val isAuthorized = onBeforeSend().also { if (it) requireWalletRestoreComplete() }
                if (isAuthorized) {
                    isAdmitted = admitSend(key, LightningRail.Spark) {
                        (ldkSendRecordedAt[key] ?: 0L) > ldkRecordsBefore ||
                            sparkRepo.hasRecordedSendSince(sparkRecordsBefore, paymentHash)
                    }
                    isRefused = !isAdmitted
                    if (isRefused) throw PaymentPendingException(paymentHash ?: key)
                    // Recorded at admission, so a node failure arriving while Spark sends reads as an older attempt's.
                    railBefore = sendRails[key]
                    recordSendRail(key, LightningRail.Spark)
                }
                isAuthorized
            }
            // Without a caller's limit Spark keeps to the node's default, so a re-quote cannot raise the fee past it.
            val maxTotalFeeMsat = maxTotalRoutingFeeMsat ?: invoiceAmountSats(bolt11, sats)?.let {
                (it.safe() * MSATS_PER_SAT.safe() / DEFAULT_ROUTING_FEE_DIVISOR).safe() +
                    DEFAULT_ROUTING_FEE_BASE_MSAT.safe()
            }
            return try {
                sparkRepo.payInvoice(bolt11, sats, paymentDeadlineAt, maxTotalFeeMsat, authorizeSend)
                    .onSuccess { recordSendRail(it, LightningRail.Spark) }
                    .onFailure {
                        if (it is PaymentPendingException && !isRefused) {
                            recordSendRail(it.paymentHash, LightningRail.Spark)
                        } else if (isAdmitted) {
                            // Spark sent nothing, so the node's attempt stays the latest.
                            railBefore?.let { rail -> recordSendRail(key, rail) } ?: sendRails.remove(key)
                        }
                    }
                    .let {
                        // Refused for a Spark send recorded since the checks, whose completion its caller may miss.
                        val isOverlapped = isRefused && sparkRepo.hasRecordedSendSince(sparkRecordsBefore, paymentHash)
                        if (!isOverlapped) return@let it
                        settledSparkSendOutcome(paymentHash ?: key, key, ldkRecordsBefore) ?: it
                    }
            } finally {
                if (isAdmitted) releaseSend(key)
            }
        }
        return payInvoiceWithLdk(
            bolt11,
            sats,
            paymentHash,
            paymentDeadlineAt,
            maxTotalRoutingFeeMsat,
            isAuthorizedAtSubmission = isAuthorizedAtSubmission,
            rechecksBeforeSend = rechecksBeforeSend,
            onBeforeSend = onBeforeSend,
        )
    }

    /**
     * Waits, up to [NODE_RUN_WAIT_TIMEOUT], until the node runs and lists its payments. A node stopping, or stopped
     * with a start called, is waited for, also across a start's retry or its restart for a stale graph. The wait
     * ends without it when the node cannot run and no start is left pending, as after a failed start, or when the
     * wallet was wiped since [wipesBefore], as the node that runs next can be another wallet's.
     */
    private suspend fun awaitNodeListing(wipesBefore: Long): Boolean {
        val isWiped = { isWiping || wipeCount.get() != wipesBefore }
        // The two flows only wake the wait. What it decides on is read then, the count before the state: read as a
        // pair they can show a failed start beside a count another start has left since, which never was the case.
        val changes = combine(_lightningState, pendingStartCount) { _, _ -> }
        var isListing = false
        withTimeoutOrNull(NODE_RUN_WAIT_TIMEOUT) {
            while (!isListing) {
                var wasRunning = false
                changes.first {
                    val starts = pendingStartCount.value
                    val lifecycle = _lightningState.value.nodeLifecycleState
                    val canStillRun = lifecycle.canRun() || lifecycle is NodeLifecycleState.Stopping || starts > 0
                    wasRunning = lifecycle.isRunning()
                    wasRunning || isWiped() || !canStillRun
                }
                // Decided on what woke the wait: a node that stopped again since is asked for its listing and waited.
                if (!wasRunning || isWiped()) return@withTimeoutOrNull
                // A listing that fails is asked again, so the wait ends with the hold's own error, never a throw.
                isListing = runSuspendCatching { listPaymentsKeepingSendHashes() }.getOrNull() != null
                if (!isListing) delay(NODE_LISTING_POLL_DELAY)
            }
        }
        if (!isListing || isWiped()) return false
        // The node is marked running before its channels are published, and the rail is picked from them.
        refreshChannelsAndPeers()
        return !isWiped()
    }

    /**
     * The node's pending or paid send of [bolt11]. While the node can't list its payments (stopped or not started yet),
     * a send it started for the invoice may be live or paid, and its event may never come, so the node not started yet
     * is thrown rather than a Pending nothing resolves. Before the node first listed its payments, the sends it made
     * earlier are unknown, so the same is thrown, as it is after a restore, until the node lists them, for an invoice
     * created before the restore.
     */
    private suspend fun earlierNodeSend(bolt11: String, paymentHash: String?): EarlierSend? {
        val key = ldkSendKey(bolt11, paymentHash)
        val recordsBefore = ldkSendRecords.get()
        val inFlightBefore = ldkSendsInFlight.keys.toSet()
        val payments = listPaymentsKeepingSendHashes()
        if (payments == null) {
            val cache = cacheStore.data.first()
            if (key in cache.ldkSendHashes) {
                Logger.warn("Refused a Spark send of '$key' until the node lists its earlier send", context = TAG)
                throw ServiceError.NodeNotStarted()
            }
            if (!cache.ldkSendHashesSeeded) {
                Logger.warn("Refused a Spark send until the node lists its earlier payments once", context = TAG)
                throw ServiceError.NodeNotStarted()
            }
            // Restored hashes can lack a send the node made before the restore, never one of a newer invoice.
            val unseededSince = cache.ldkHistoryUnseededSince
            if (unseededSince != null && (invoiceCreatedAt(bolt11) ?: 0L) < unseededSince) {
                Logger.warn("Refused a Spark send until the node lists its payments since the restore", context = TAG)
                throw ServiceError.NodeNotStarted()
            }
            return null
        }
        val send = payments.firstOrNull {
            val kind = it.kind as? PaymentKind.Bolt11 ?: return@firstOrNull false
            it.direction == PaymentDirection.OUTBOUND &&
                (kind.bolt11.equals(bolt11, ignoreCase = true) || kind.hash.equals(paymentHash, ignoreCase = true))
        }
        // A retry in flight, also one that ended while the listing was read, or recorded meanwhile, holds the invoice.
        val isRetried = {
            ldkSendsInFlight.containsKey(key) || key in inFlightBefore ||
                (ldkSendRecordedAt[key] ?: 0L) > recordsBefore
        }
        if (send == null || send.status == PaymentStatus.FAILED) {
            if (isRetried()) return EarlierSend.Pending(key)
            // Checked again inside the release and after it, so a node send recorded meanwhile keeps its hash.
            cacheStore.removeLdkSendHash(key, isKept = isRetried)
            if (isRetried()) return EarlierSend.Pending(key)
        }
        if (send == null) return null
        val hash = (send.kind as PaymentKind.Bolt11).hash
        return when (send.status) {
            PaymentStatus.PENDING -> EarlierSend.Pending(hash)
            PaymentStatus.SUCCEEDED -> EarlierSend.Paid(hash)
            PaymentStatus.FAILED -> null
        }
    }

    private suspend fun settledSparkSendOutcome(
        paymentHash: String,
        key: String,
        ldkRecordsBefore: Long,
    ): Result<PaymentId>? {
        // Read before the row too, so a send that ends while it is read still counts as live. The mark comes first,
        // so a send it counts as recorded is already admitted or in flight when liveness is read.
        val sparkRecordsBefore = sparkRepo.sendRecordMark()
        val wasLive = isSendLive(paymentHash, key, ldkRecordsBefore)
        val send = sparkRepo.lightningSend(paymentHash) as? SparkLightningSend.Found ?: return null
        val isLive = wasLive || isSendLive(paymentHash, key, ldkRecordsBefore) ||
            sparkRepo.hasRecordedSendSince(sparkRecordsBefore, paymentHash)
        return when (send.status) {
            SparkPaymentStatus.COMPLETED -> Result.success(paymentHash)
            // A failed row can be an earlier attempt's while a retry of the invoice on either rail can still pay it.
            SparkPaymentStatus.FAILED if isLive -> null
            SparkPaymentStatus.FAILED -> Result.failure(SparkError.SendRefused("Spark's earlier send of it failed"))
            SparkPaymentStatus.PENDING -> null
        }?.also { Logger.info("Settled the refused Spark send '$paymentHash' as '${send.status}'", context = TAG) }
    }

    private fun isSendLive(paymentHash: String, key: String, ldkRecordsBefore: Long): Boolean =
        sparkRepo.isSendInFlight(paymentHash) || synchronized(admittedSends) { admittedSends[key] != null } ||
            (ldkSendRecordedAt[key] ?: 0L) > ldkRecordsBefore

    private fun EarlierSend.toResult(): Result<PaymentId> = when (this) {
        is EarlierSend.Pending -> Result.failure(PaymentPendingException(paymentHash))
        is EarlierSend.Paid -> Result.success(paymentHash)
    }

    private suspend fun payInvoiceWithLdk(
        bolt11: String,
        sats: ULong?,
        paymentHash: String?,
        paymentDeadlineAt: Instant?,
        maxTotalRoutingFeeMsat: ULong?,
        isAuthorizedAtSubmission: (() -> Boolean)? = null,
        rechecksBeforeSend: Boolean = false,
        onBeforeSend: suspend () -> Boolean,
    ): Result<PaymentId> = executeWhenNodeRunning("payInvoice") {
        requireWalletRestoreComplete()
        waitForUsableChannels()
        requireWalletRestoreComplete()
        // Read before the checks, so a Spark send admitted after them refuses this one at submission.
        val sparkRecordsBefore = sparkRepo.sendRecordMark()
        // Only a restore hold needs the invoice's times.
        val invoice = if (sparkRepo.holdsRestoredInvoices()) decodedInvoice(bolt11) else null
        sparkRepo.earlierLightningSend(
            bolt11,
            paymentHash,
            invoice?.timestampSeconds?.toEpochSeconds(),
            invoice?.let { (it.timestampSeconds.safe() + it.expirySeconds.safe()).toEpochSeconds() },
        )
            ?.let { return@executeWhenNodeRunning it.toResult() }
        if (!onBeforeSend()) return@executeWhenNodeRunning Result.failure(PaymentAbortedBeforeSend())
        requireWalletRestoreComplete()
        val key = ldkSendKey(bolt11, paymentHash)
        if (!admitSend(key, LightningRail.Ldk) { sparkRepo.hasRecordedSendSince(sparkRecordsBefore, paymentHash) }) {
            Logger.warn("Refused a node send of '$key', Spark sent it meanwhile", context = TAG)
            return@executeWhenNodeRunning Result.failure(PaymentPendingException(paymentHash ?: key))
        }
        // Counted until the send returns, also when the hash write before it fails or is cancelled.
        var isCounted = false
        val uncount = { ldkSendsInFlight.computeIfPresent(key) { _, count -> (count - 1).takeIf { it > 0 } } }
        try {
            ldkSendsInFlight.merge(key, 1, Int::plus)
            isCounted = true
            val wasRecorded = key in cacheStore.data.first().ldkSendHashes
            val recordedAt = ldkSendRecords.incrementAndGet()
            val recordedAtBefore = ldkSendRecordedAt.put(key, recordedAt)
            cacheStore.addLdkSendHash(key, invoiceExpiresAt(bolt11))
            // After the hash write, the last step that suspends before the node's queue.
            if (rechecksBeforeSend && !onBeforeSend()) {
                // Nothing was sent, so only this send's record goes: one another send of the invoice made before or
                // after it, or still has in flight, stays.
                ldkSendRecordedAt.computeIfPresent(key) { _, at ->
                    if (at == recordedAt) recordedAtBefore else at
                }
                // This send's record is gone by now, so a record left is another send's, whatever its order.
                val isHeldElsewhere = { (ldkSendsInFlight[key] ?: 0) > 1 || ldkSendRecordedAt.containsKey(key) }
                if (!wasRecorded && recordedAtBefore == null) {
                    // The refusal reaches the caller even when this write fails: a hash left behind only holds a
                    // Spark retry until the node's payments show no send.
                    runSuspendCatching { cacheStore.removeLdkSendHash(key, isKept = isHeldElsewhere) }
                        .onFailure { Logger.warn("Failed to drop refused node send '$key'", it, context = TAG) }
                }
                return@executeWhenNodeRunning Result.failure(ServiceError.PaymentStoppedAtSubmission())
            }
            runCatching {
                if (isAuthorizedAtSubmission == null) {
                    lightningService.send(bolt11, sats, paymentDeadlineAt, maxTotalRoutingFeeMsat)
                } else {
                    lightningService.send(
                        bolt11,
                        sats,
                        paymentDeadlineAt,
                        maxTotalRoutingFeeMsat,
                        isAuthorizedAtSubmission,
                    )
                }
            }
                .also {
                    isCounted = false
                    uncount()
                }
                .onSuccess { recordSendRail(it, LightningRail.Ldk) }
                .also { syncState() }
        } finally {
            if (isCounted) uncount()
            releaseSend(key)
        }
    }

    /**
     * The last check before a send of [key] leaves on [rail], so of two sends of one invoice only the first admitted
     * goes out: refused while the other rail holds one, or Spark does, as it doesn't refuse a repeat, or
     * [isSentSinceChecks] says a send was recorded since the checks. The node refuses its own repeats.
     */
    private fun admitSend(key: String, rail: LightningRail, isSentSinceChecks: () -> Boolean): Boolean =
        synchronized(admittedSends) {
            val held = admittedSends[key]
            val isFree = (held == null || held.first == rail && rail == LightningRail.Ldk) && !isSentSinceChecks()
            if (isFree) admittedSends[key] = rail to (held?.second ?: 0) + 1
            isFree
        }

    private fun releaseSend(key: String) = synchronized(admittedSends) {
        val held = admittedSends[key]
        when {
            held == null -> Unit
            held.second <= 1 -> admittedSends.remove(key)
            else -> admittedSends[key] = held.first to held.second - 1
        }
    }

    /** The node's payments after keeping its send hashes from them, or null while it can't list them. */
    private suspend fun listPaymentsKeepingSendHashes(): List<PaymentDetails>? {
        // Read after the records, as a send counts as in flight before it is recorded, so one of the two shows it.
        val recordsBefore = ldkSendRecords.get()
        val inFlightBefore = ldkSendsInFlight.keys.toSet()
        return listPaymentsOrNull()?.also { keepLdkSendHashes(it, recordsBefore, inFlightBefore) }
    }

    /**
     * Keeps the node's pending and paid sends once, so those made before sends were kept hold Spark too, then trims
     * the ones listed failed only or paid with an expired invoice. A send that may still be pending always holds Spark:
     * one in flight, also one in flight before the listing ([inFlightBefore]) that ended while it was read, or recorded
     * after [recordsBefore] meanwhile, can show an earlier failed attempt.
     */
    private suspend fun keepLdkSendHashes(
        payments: List<PaymentDetails>,
        recordsBefore: Long,
        inFlightBefore: Set<String>,
    ) {
        val outbound = payments.filter { it.direction == PaymentDirection.OUTBOUND }
        val sends = outbound.filter { it.status != PaymentStatus.FAILED }.sortedBy { it.latestUpdateTimestamp }
        val sendHashes = sends.mapNotNull { (it.kind as? PaymentKind.Bolt11)?.hash }
        cacheStore.seedLdkSendHashes(sendHashes)
        cacheStore.seedRestoredLdkSendHashes(sendHashes)
        val hashes = { status: PaymentStatus ->
            outbound.filter { it.status == status }
                .mapNotNullTo(mutableSetOf()) { (it.kind as? PaymentKind.Bolt11)?.hash?.lowercase() }
        }
        val recordedSince = ldkSendRecordedAt.filterValues { it > recordsBefore }.keys
        val live = hashes(PaymentStatus.PENDING) + ldkSendsInFlight.keys + inFlightBefore + recordedSince
        val paid = hashes(PaymentStatus.SUCCEEDED)
        val failed = hashes(PaymentStatus.FAILED) - paid - live
        val listed = outbound.mapNotNullTo(mutableSetOf()) { (it.kind as? PaymentKind.Bolt11)?.hash?.lowercase() }
        // A send recorded while the listing was read or trimmed keeps its hash and its record.
        cacheStore.trimLdkSendHashes(paid = paid - live, failed = failed, listed = listed, live = live) {
            ldkSendsInFlight.containsKey(it) || (ldkSendRecordedAt[it] ?: 0L) > recordsBefore
        }
        failed.forEach { hash ->
            ldkSendRecordedAt.computeIfPresent(hash) { _, at -> at.takeIf { at > recordsBefore } }
        }
    }

    /** When [bolt11] expires, in epoch seconds, or null when it can't be parsed. */
    private fun invoiceExpiresAt(bolt11: String): Long? = runCatching {
        val invoice = Bolt11Invoice.fromStr(bolt11)
        (invoice.secondsSinceEpoch().safe() + invoice.expiryTimeSeconds().safe())
            .coerceAtMost(Long.MAX_VALUE.toULong()).toLong()
    }.getOrNull()

    /** When [bolt11] was created, in epoch seconds, or null when it can't be decoded. */
    private suspend fun invoiceCreatedAt(bolt11: String): Long? =
        decodedInvoice(bolt11)?.timestampSeconds?.toEpochSeconds()

    private suspend fun decodedInvoice(bolt11: String) =
        runSuspendCatching { (coreService.decode(bolt11) as? Scanner.Lightning)?.invoice }.getOrNull()

    private fun ULong.toEpochSeconds(): Long = coerceAtMost(Long.MAX_VALUE.toULong()).toLong()

    /** The payment hash a node send is kept under, or the invoice itself when it can't be parsed. */
    private fun ldkSendKey(bolt11: String, paymentHash: String?): String = (paymentHash ?: bolt11).lowercase()

    private fun recordSendRail(paymentHash: String, rail: LightningRail) {
        sendRails[paymentHash.lowercase()] = rail
    }

    /** Whether the latest send of [paymentHash] went out on Spark, so the node's record of it is an older attempt. */
    fun isSparkSend(paymentHash: String): Boolean = sendRails[paymentHash.lowercase()] == LightningRail.Spark

    private fun isLdkSend(paymentHash: String): Boolean = sendRails[paymentHash.lowercase()] == LightningRail.Ldk

    /**
     * Confirmations of an on-chain transaction this wallet sent or received, 0 while unconfirmed. Null when they are
     * not known, as before the wallet's first sync.
     */
    suspend fun onchainConfirmations(txid: String): UInt? = withContext(bgDispatcher) {
        if (!onchainReadiness.state.value.syncedOnce) return@withContext null
        val height = onchainReader.confirmationHeights(listOf(txid))?.get(txid) ?: return@withContext null
        if (height == 0u) return@withContext 0u
        val tip = onchainReader.tipHeight() ?: return@withContext null
        if (tip < height) 0u else tip - height + 1u
    }

    /**
     * The transactions the on-chain wallet lists, in lower case. Null when it has no list: before its first sync an
     * empty one says nothing, and a sweep would count as missing from savings.
     */
    suspend fun walletTxids(): Set<String>? = withContext(bgDispatcher) {
        if (onchainReadiness.state.value.syncedOnce) onchainReader.walletTxids() else null
    }

    suspend fun listPaymentsOrNull(): List<PaymentDetails>? = withContext(bgDispatcher) {
        lightningService.listPayments()
    }

    /**
     * Publishes current channels and, with [awaitUsable], waits for one to become usable. Without it the call returns
     * once the channels are published, for a payment another rail (Spark) already covers.
     */
    suspend fun waitForUsableChannels(awaitUsable: Boolean = true) = withContext(bgDispatcher) {
        var state = _lightningState.value
        if (!state.nodeLifecycleState.canRun()) {
            delayNoUsableChannelsFeedback()
            return@withContext
        }
        state = waitForChannelsToLoadIfNeeded(state) ?: return@withContext
        if (!state.nodeLifecycleState.canRun()) {
            delayNoUsableChannelsFeedback()
            return@withContext
        }

        // Usability can stay true while a payment changes the outbound HTLC limit.
        // Publish current channels before callers derive send capacity from them.
        refreshChannelsAndPeers()
        if (!awaitUsable) return@withContext
        state = _lightningState.value
        if (!state.nodeLifecycleState.canRun()) {
            delayNoUsableChannelsFeedback()
            return@withContext
        }
        if (state.hasUsableChannels()) return@withContext

        if (state.channels.isEmpty()) {
            delayNoUsableChannelsFeedback()
            return@withContext
        }

        Logger.info("Waiting for usable channels before sending payment", context = TAG)

        val finalState = awaitUsableChannels() ?: run {
            Logger.warn("Timed out waiting for usable channels", context = TAG)
            return@withContext
        }

        if (!finalState.nodeLifecycleState.canRun() || finalState.channels.isEmpty()) {
            delayNoUsableChannelsFeedback()
        }
    }

    private suspend fun awaitUsableChannels(): LightningState? = withTimeoutOrNull(CHANNELS_USABLE_TIMEOUT) {
        while (!_lightningState.value.shouldStopWaitingForUsableChannels()) {
            delay(CHANNELS_USABLE_POLL_DELAY)
            refreshChannelsAndPeers()
        }
        _lightningState.value
    }

    private suspend fun waitForChannelsToLoadIfNeeded(state: LightningState): LightningState? {
        if (state.channels.isNotEmpty() || state.nodeLifecycleState.isRunning()) return state

        Logger.info("Waiting for node to load channels before sending payment", context = TAG)
        return withTimeoutOrNull(CHANNELS_USABLE_TIMEOUT) {
            _lightningState.first { it.shouldStopWaitingForLoadedChannels() }
        } ?: run {
            Logger.warn("Timed out waiting for node to load channels", context = TAG)
            null
        }
    }

    private fun LightningState.hasUsableChannels() = channels.any { it.isUsable }

    private fun LightningState.shouldStopWaitingForLoadedChannels() =
        !nodeLifecycleState.canRun() || nodeLifecycleState.isRunning() || channels.isNotEmpty()

    private fun LightningState.shouldStopWaitingForUsableChannels() =
        !nodeLifecycleState.canRun() || channels.isEmpty() || hasUsableChannels()

    private suspend fun delayNoUsableChannelsFeedback() {
        delay(NO_USABLE_CHANNELS_FEEDBACK_DELAY)
    }

    suspend fun sendOnChain(
        address: Address,
        sats: ULong,
        speed: TransactionSpeed? = null,
        utxosToSpend: List<OnchainUtxo>? = null,
        feeRates: FeeRates? = null,
        isTransfer: Boolean = false,
        channelId: String? = null,
        isMaxAmount: Boolean = false,
        tags: List<String> = emptyList(),
        beforeSendAttempt: suspend () -> Unit = {},
        onBroadcast: suspend (Txid) -> Unit = {},
        requestId: PaykitPaymentRequestId? = null,
        orderId: String? = null,
        transferContext: OnchainTransferContext? = null,
        payerIdentity: String? = null,
        paymentDeadlineAt: Instant? = null,
        contactPublicKey: String? = null,
        approvedMiningFeeSats: ULong? = null,
        reviewHigherFee: (suspend (OnchainPreparedReceipt) -> Unit)? = null,
        recheckBeforeSubmission: suspend (OnchainPreparedReceipt) -> Unit = {},
    ): Result<OnchainSendOutcome> = withOnchainWallet("sendOnChain") {
        val result = OnchainSendWork.run {
            sendOnChainLive(
                address, sats, speed, utxosToSpend, feeRates, isTransfer, channelId, isMaxAmount, tags, onBroadcast,
                beforeSendAttempt, requestId, orderId, transferContext, payerIdentity, paymentDeadlineAt,
                contactPublicKey, approvedMiningFeeSats, reviewHigherFee, recheckBeforeSubmission,
            )
        }
        tellWalletOfSend(result)
        // What the wallet told while the send ran was not written. After an outcome that is not known it is read.
        val isUnknown = result.getOrNull() is OnchainSendOutcome.Unknown ||
            result.exceptionOrNull() is OnchainSendPendingError
        if (isUnknown) runSuspendCatching { settleOnchainSend() }
        result
    }

    /** After a cancel, once its work on the attempt is over. */
    suspend fun tellWalletOfCancel() = onchainStarter.get().afterOwnTransaction()

    /** After a send or a retry, once the journal is free: the wallet knows more now, or its coins were not current. */
    private suspend fun tellWalletOfSend(result: Result<OnchainSendOutcome>) {
        if (result.isSuccess || result.exceptionOrNull() is OnchainSendPendingError) {
            onchainStarter.get().afterOwnTransaction()
        } else {
            onchainStarter.get().requestSync(OnchainSyncReason.SEND_REFUSED)
        }
    }

    @Suppress("LongParameterList", "LongMethod", "CyclomaticComplexMethod")
    private suspend fun sendOnChainLive(
        address: Address,
        sats: ULong,
        speed: TransactionSpeed?,
        utxosToSpend: List<OnchainUtxo>?,
        feeRates: FeeRates?,
        isTransfer: Boolean,
        channelId: String?,
        isMaxAmount: Boolean,
        tags: List<String>,
        onBroadcast: suspend (Txid) -> Unit,
        beforeSendAttempt: suspend () -> Unit,
        requestId: PaykitPaymentRequestId?,
        orderId: String?,
        transferContext: OnchainTransferContext?,
        payerIdentity: String?,
        paymentDeadlineAt: Instant?,
        contactPublicKey: String?,
        approvedMiningFeeSats: ULong?,
        reviewHigherFee: (suspend (OnchainPreparedReceipt) -> Unit)?,
        recheckBeforeSubmission: suspend (OnchainPreparedReceipt) -> Unit,
    ): Result<OnchainSendOutcome> {
        requireWalletRestoreComplete()
        require(address.isNotEmpty()) { "Send address cannot be empty" }

        // Recovery must remain reachable when observing the original transaction makes sync fail.
        val retainedAttempt = runSuspendCatching { onchainSendAttemptStore.current() }.getOrElse {
            return Result.failure(it)
        }
        if (retainedAttempt?.blocksNextSend == true) {
            return Result.failure(OnchainSendBlockedError(retainedAttempt))
        }

        val transactionSpeed = speed ?: settingsStore.data.first().defaultTransactionSpeed
        val satsPerVByte = getFeeRateForSpeed(transactionSpeed, feeRates).getOrThrow()

        Logger.debug(
            "sendOnChain: sats=$sats, isTransfer=$isTransfer, isMaxAmount=$isMaxAmount, satsPerVByte=$satsPerVByte",
            context = TAG,
        )

        // The coins of a maximum are those its quote was made of, see [quoteMaxSend]
        val maximumCoins = if (isMaxAmount) coinsOfMaximum(utxosToSpend, isTransfer) else null
        val maximumSats = if (isMaxAmount) maxSendOnchainAt(address, satsPerVByte, maximumCoins) else null
        if (maximumSats != null && maximumSats < sats) {
            val changed = OnchainSendChangedError(newAmountSats = maximumSats)
            return Result.failure(OnchainSendNotDispatchedError(changed))
        }
        // A drain delivers whatever is there, so a send only drains while that is what was confirmed
        val isDrain = maximumSats == sats

        val utxosForSend = when {
            isDrain || (isTransfer && isMaxAmount) -> null
            utxosToSpend == null -> determineUtxosToSpend(sats, satsPerVByte, address)
            // Coins picked automatically on a review may be spent by now, so they are picked again; coins the user
            // picked stay as picked
            settingsStore.data.first().coinSelectAuto && !areStillSpendable(utxosToSpend) ->
                determineUtxosToSpend(sats, satsPerVByte, address)
            else -> utxosToSpend
        }

        Logger.debug("UTXOs selected to spend: $utxosForSend", context = TAG)

        val attempt = runSuspendCatching {
            requireWalletRestoreComplete()
            onchainSendAttemptStore.admit(
                walletId = WalletScope.default,
                requestId = requestId,
                orderId = orderId,
                address = address,
                amountSats = sats,
                isMaxAmount = isDrain,
                feeRateSatsPerVByte = satsPerVByte,
                isTransfer = isTransfer,
                channelId = channelId,
                tags = tags,
                transferContext = transferContext,
                beforeSendAttempt = beforeSendAttempt,
                payerIdentity = payerIdentity,
                contactPublicKey = contactPublicKey,
            )
        }.getOrElse {
            val error = if (it is OnchainSendBlockedError || it is OnchainSendAttemptUnreadableError) {
                it
            } else {
                OnchainSendNotDispatchedError(it)
            }
            return Result.failure(error)
        }
        val preparedResult = try {
            runSuspendCatching {
                requireWalletRestoreComplete()
                prepareInitialSend(
                    address = address,
                    sats = sats,
                    satsPerVByte = satsPerVByte,
                    coins = if (isDrain) maximumCoins else utxosForSend?.map { it.outpoint },
                    isDrain = isDrain,
                    attempt = attempt,
                    paymentDeadlineAt = paymentDeadlineAt,
                )
                    .also { prepared ->
                        var isKept = false
                        try {
                            checkPreparedSpend(prepared.receipt, sats, isDrain, utxosForSend)
                            if (approvedMiningFeeSats != null) {
                                checkApprovedSpend(prepared, sats, satsPerVByte, approvedMiningFeeSats, reviewHigherFee)
                            }
                            // Preparing suspends, so a payment request is authorized again before its receipt is
                            // kept.
                            recheckBeforeSubmission(prepared.receipt)
                            onchainSendAttemptStore.retainPreparedReceipt(
                                attempt.attemptId,
                                attempt.walletIndex,
                                prepared.receipt.copy(feeRateSatsPerVByte = satsPerVByte),
                                isRecovery = false,
                            )
                            isKept = true
                        } finally {
                            // A send that is not kept frees its inputs and change now, not when its handle is
                            // collected.
                            if (!isKept) prepared.release()
                        }
                    }
            }
        } catch (cancelled: CancellationException) {
            // Release only the exact empty pre-dispatch guard. A retained receipt remains protected.
            withContext(NonCancellable) {
                runSuspendCatching {
                    onchainSendAttemptStore.releaseBeforeDispatch(attempt.attemptId, attempt.walletIndex)
                }.onFailure { Logger.warn("Failed to release cancelled preparation", it, context = TAG) }
            }
            throw cancelled
        }
        val prepared = preparedResult.getOrElse {
            // Preparation and receipt persistence never dispatch. A failed save leaves the preguard if cleanup fails.
            runSuspendCatching { onchainSendAttemptStore.releaseBeforeDispatch(attempt.attemptId, attempt.walletIndex) }
            return Result.failure(OnchainSendNotDispatchedError(it))
        }
        var outcomePersisted = true
        var dispatchStarted = false
        val outcome = runSuspendCatching {
            onchainSendAttemptStore.broadcastPreparedCandidate(
                attempt.attemptId,
                attempt.walletIndex,
                prepared.receipt.txid,
                broadcast = { beforeDispatch ->
                    prepared.broadcast {
                        requireWalletRestoreComplete()
                        beforeDispatch()
                        requireWalletRestoreComplete()
                        dispatchStarted = true
                    }
                },
            )
        }.getOrElse { error ->
            // Frees the coins of a transaction whose broadcast was never entered, or was refused; no other.
            prepared.release()
            if (error is OnchainSendNotDispatchedError) {
                runSuspendCatching {
                    onchainSendAttemptStore.releaseBeforeDispatch(attempt.attemptId, attempt.walletIndex)
                }.onFailure { Logger.warn("Failed to clear unsubmitted preparation", it, context = TAG) }
                return Result.failure(error)
            }
            val winnerResult = runSuspendCatching { onchainSendAttemptStore.current() }
            val winner = winnerResult.getOrNull()
            val releasedWithoutDispatch = !dispatchStarted && winnerResult.isSuccess && winner == null
            if (winner?.attemptId == attempt.attemptId && winner.walletId == attempt.walletId &&
                winner.hasPositiveEvidence
            ) {
                outcomePersisted = false
                OnchainSendOutcome.Accepted(requireNotNull(winner.txid))
            } else if (releasedWithoutDispatch &&
                lightningService.currentWalletIndex == attempt.walletIndex
            ) {
                // current() released the exact local preparation whose dispatch marker was never written.
                return Result.failure(OnchainSendNotDispatchedError(error))
            } else {
                return Result.failure(OnchainSendPendingError(error, prepared.receipt.txid))
            }
        }
        val recorded = runSuspendCatching {
            onchainSendAttemptStore.recordOutcome(attempt.attemptId, outcome, attempt.walletIndex)
        }.getOrElse { error ->
            outcomePersisted = false
            val winner = runSuspendCatching { onchainSendAttemptStore.current() }.getOrNull()
            if (winner?.attemptId == attempt.attemptId && winner.walletId == attempt.walletId &&
                winner.hasPositiveEvidence
            ) {
                winner
            } else {
                // Native acceptance is not durable local completion. Preserve the signed receipt
                // and Pending until the exact winner can be persisted or independently observed.
                return Result.failure(OnchainSendPendingError(error, prepared.receipt.txid))
            }
        }
        val winningOutcome = if (recorded.hasPositiveEvidence) {
            OnchainSendOutcome.Accepted(requireNotNull(recorded.txid))
        } else {
            outcome
        }
        if (winningOutcome !is OnchainSendOutcome.Accepted) return Result.success(winningOutcome)
        val txId = winningOutcome.txid
        runSuspendCatching { onBroadcast(txId) }
            .onFailure { Logger.warn("Failed to continue accepted on-chain send", it, context = TAG) }

        runSuspendCatching { finishOnchainSendLocally(recorded) }
            .onFailure { Logger.warn("Failed to finish accepted on-chain send locally", it, context = TAG) }
        if (!outcomePersisted) {
            runSuspendCatching {
                val durable = requireNotNull(onchainSendAttemptStore.currentDurable())
                check(
                    durable.attemptId == recorded.attemptId && durable.walletId == recorded.walletId &&
                        durable.hasPositiveEvidence && durable.txid.equals(txId, true)
                ) {
                    "Accepted on-chain outcome repair is not durable"
                }
            }.getOrElse {
                return Result.failure(OnchainSendPendingError(it, txId))
            }
        }
        runSuspendCatching { syncState() }
            .onFailure { Logger.warn("Failed to sync after accepted on-chain send", it, context = TAG) }
        return Result.success(winningOutcome.copy(amountSats = recorded.amountSats.takeIf { recorded.isMaxAmount }))
    }

    private suspend fun prepareInitialSend(
        address: Address,
        sats: ULong,
        satsPerVByte: ULong,
        coins: List<OnchainOutpoint>?,
        isDrain: Boolean,
        attempt: OnchainSendAttempt,
        paymentDeadlineAt: Instant?,
    ): PreparedOnchainSend = if (isDrain) {
        onchainBackend.prepareSendAll(address, satsPerVByte, coins, attempt.walletIndex, paymentDeadlineAt)
    } else {
        onchainBackend.prepareSend(address, sats, satsPerVByte, coins, attempt.walletIndex, paymentDeadlineAt)
    }

    /**
     * The coins a maximum spends: those the user picked, else null for all of them. Coins an automatic selection put
     * together are no choice, and a transfer names none.
     */
    private suspend fun coinsOfMaximum(picked: List<OnchainUtxo>?, isTransfer: Boolean): List<OnchainOutpoint>? =
        if (isTransfer || settingsStore.data.first().coinSelectAuto) null else picked?.map { it.outpoint }

    /** What a send of everything delivers now. Null when it cannot be told: then the amount is sent as a fixed one. */
    private suspend fun maxSendOnchainAt(
        address: Address,
        satsPerVByte: ULong,
        coins: List<OnchainOutpoint>?,
    ): ULong? = runSuspendCatching {
        onchainBackend.quoteSendAll(address, satsPerVByte, coins).recipientAmountSats
    }.getOrNull()

    private suspend fun checkApprovedSpend(
        prepared: PreparedOnchainSend,
        sats: ULong,
        satsPerVByte: ULong,
        approvedMiningFeeSats: ULong,
        reviewHigherFee: (suspend (OnchainPreparedReceipt) -> Unit)?,
    ) {
        val receipt = prepared.receipt.copy(feeRateSatsPerVByte = satsPerVByte)
        val miningFee = receipt.miningFeeSats
        if (receipt.amountSats != sats || miningFee == null) throw OnchainSendChangedError(miningFee)
        if (miningFee <= approvedMiningFeeSats) return
        reviewHigherFee ?: throw OnchainSendChangedError(miningFee)
        // Returns once this exact prepared send is approved again, throws to send nothing. A wallet that closes
        // meanwhile, or a send that expired, can no longer submit it, so the review ends there. Whoever prepared the
        // send frees it when this throws.
        val isApproved = coroutineScope {
            val review = async { reviewHigherFee(receipt) }
            val end = async { while (prepared.isUsable) delay(REVIEW_POLL_DELAY) }
            select {
                review.onAwait { true }
                end.onAwait { false }
            }.also {
                review.cancel()
                end.cancel()
            }
        }
        // Nothing of a send that cannot be submitted is persisted.
        if (!isApproved || !prepared.isUsable) throw OnchainSendReviewInterruptedError()
    }

    private fun checkPreparedSpend(
        receipt: OnchainPreparedReceipt,
        sats: ULong,
        isDrain: Boolean,
        utxosForSend: List<OnchainUtxo>?,
    ) {
        when {
            // Coins can come and go between the quote and this, and the recipient gets what was confirmed or nothing
            isDrain -> if (receipt.amountSats != sats) {
                throw OnchainSendChangedError(receipt.miningFeeSats, newAmountSats = receipt.amountSats)
            }

            utxosForSend != null -> check(
                receipt.inputs.toSet() == utxosForSend.map { it.outpoint }.toSet()
            )
        }
    }

    /**
     * The wallet behind the send journal. A cancel is built and sent only once a restore of the wallet is complete,
     * as every other send is.
     */
    val onchainSendWallet: OnchainSendWallet = object : OnchainSendWallet by onchainBackend {
        override suspend fun prepareRetry(
            attempt: OnchainSendAttempt,
            satsPerVByte: ULong,
            deadline: Instant?,
        ): PreparedOnchainSend {
            requireWalletRestoreComplete()
            return guardPreparedBroadcast(onchainBackend.prepareRetry(attempt, satsPerVByte, deadline))
        }

        override suspend fun prepareCancel(attempt: OnchainSendAttempt): PreparedOnchainSend {
            requireWalletRestoreComplete()
            return guardPreparedBroadcast(onchainBackend.prepareCancel(attempt))
        }

        override suspend fun prepareCancelWithRemainingCoins(attempt: OnchainSendAttempt): PreparedOnchainSend {
            requireWalletRestoreComplete()
            return guardPreparedBroadcast(onchainBackend.prepareCancelWithRemainingCoins(attempt))
        }
    }

    private val recoveryCoordinator by lazy {
        OnchainSendCoordinator(
            onchainSendAttemptStore,
            OnchainPreparedSenderAdapter(onchainSendWallet),
            onchainSendWallet,
            bgDispatcher,
            isCatchingUp = { !onchainReadiness.state.value.canSend },
        )
    }

    /**
     * Asks the wallet what became of the open attempt's transactions, writes what it tells, and finishes an ordinary
     * payment it found accepted. Returns the attempt as it stands afterwards. See [OnchainSendCoordinator.settle].
     */
    suspend fun settleOnchainSend(): OnchainSendAttempt? {
        val attempt = recoveryCoordinator.settle() ?: return null
        if (attempt.hasPositiveEvidence && !attempt.localFollowupComplete && attempt.finishesAsOrdinarySend) {
            completeAcceptedOrdinaryFollowup(requireNotNull(attempt.txid))
        }
        return attempt
    }

    /** The confirmed transaction, none of [attempt]'s own, that spent one of its coins, or null. */
    suspend fun confirmedOnchainSpender(attempt: OnchainSendAttempt): OnchainSpender? =
        recoveryCoordinator.confirmedSpender(attempt)

    /**
     * Whether a coin of [attempt] is gone for good, see [OnchainSendWallet.isCoinGone]. Only the view of a sync that
     * succeeded in this run of the app can tell: a height that was stored before a reorg cannot.
     */
    suspend fun isOnchainCoinGone(attempt: OnchainSendAttempt): Boolean =
        onchainReadiness.state.value.isViewFresh &&
            runSuspendCatching { onchainSendWallet.isCoinGone(attempt) }.getOrDefault(false)

    /**
     * Whether the coins that are left can cancel [attempt] while others are missing, for every kind of send and while
     * its request is still open. Only with a complete view of a sync of this run that knows none of its transactions,
     * when the address type of each missing coin is on, and when nothing else ends the attempt.
     */
    suspend fun canCancelWithRemainingCoins(attempt: OnchainSendAttempt, syncsFirst: Boolean = false): Boolean {
        if (!onchainReadiness.state.value.isViewComplete) return false
        val missing = onchainSendWallet.missingCoins(attempt, syncsFirst) ?: return false
        return areTypesOn(missing) && onchainReadiness.state.value.isViewComplete &&
            confirmedOnchainSpender(attempt) == null && !isOnchainCoinGone(attempt)
    }

    private suspend fun areTypesOn(coins: Collection<OnchainOutpoint>): Boolean {
        val settings = settingsStore.data.first()
        val typesOn = settings.addressTypesToMonitor + settings.selectedAddressType
        return addressTypesOf(coins.toList()).all { it != null && it.toSettingsString() in typesOn }
    }

    suspend fun closeOnchainSendSpentElsewhere(
        expected: OnchainSendAttempt,
        removeOriginalProof: suspend (OnchainSendAttempt) -> Boolean,
    ): Boolean {
        if (!onchainSendAttemptStore.closeSpentElsewhere(expected, removeOriginalProof)) return false
        // None of its transactions can confirm now: what was staged for their activities is not kept.
        expected.candidateTxids.forEach { preActivityMetadataRepo.deletePreActivityMetadata(it) }
        return true
    }

    /** See [OnchainSendCoordinator.namedRetryFeeRate]. Null as well when the wallet cannot tell now. */
    suspend fun namedRetryFeeRate(attempt: OnchainSendAttempt, feeRateSatsPerVByte: ULong): ULong? =
        runSuspendCatching { recoveryCoordinator.namedRetryFeeRate(attempt, feeRateSatsPerVByte) }.getOrNull()

    suspend fun retryOriginalOnchainSend(
        attemptId: String,
        walletId: String,
        feeRateSatsPerVByte: ULong,
        follower: OnchainTxidFollower,
        paymentDeadlineAt: Instant? = null,
        mayPayLess: Boolean = false,
        approvePrepared: suspend (OnchainPreparedReceipt) -> Unit = {},
        authorizeOriginal: suspend (OnchainSendAttempt) -> Unit,
    ): Result<OnchainSendOutcome> = withOnchainWallet("retryOriginalOnchainSend") {
        requireWalletRestoreComplete()
        val result = recoveryCoordinator.retryOriginal(
            attemptId,
            walletId,
            feeRateSatsPerVByte,
            paymentDeadlineAt,
            mayPayLess,
            approvePrepared,
            follower,
            authorizeOriginal,
        )
        tellWalletOfSend(result)
        val accepted = result.getOrNull() as? OnchainSendOutcome.Accepted
        if (accepted != null) {
            runSuspendCatching {
                onchainSendAttemptStore.current()?.takeIf { it.hasPositiveEvidence }?.let {
                    finishOnchainSendLocally(
                        it
                    )
                }
            }.onFailure { Logger.warn("Failed to finish recovered on-chain send locally", it, context = TAG) }
            runSuspendCatching {
                val durable = requireNotNull(onchainSendAttemptStore.currentDurable())
                check(
                    durable.attemptId == attemptId && durable.walletId == walletId &&
                        durable.hasPositiveEvidence && durable.txid.equals(accepted.txid, true)
                ) {
                    "Recovered on-chain outcome is not durable"
                }
            }.getOrElse {
                return@withOnchainWallet Result.failure(OnchainSendPendingError(it, accepted.txid))
            }
        }
        result
    }

    private suspend fun finishOnchainSendLocally(attempt: OnchainSendAttempt) {
        val originalFollowup = attempt.backupFollowup
        check(
            !attempt.restoredFromBackup || originalFollowup != null
        ) { "Original local follow-up context is unavailable" }
        val originalContact = originalFollowup?.contact?.let {
            require(it is JsonPrimitive && it.isString && it.content.isNotBlank()) { "Invalid original contact" }
            it.content
        }
        val txId = requireNotNull(attempt.txid) { "On-chain send has no transaction id" }
        // A winner the journal did not build, found by the wallet: its rate is not known, and its fee only when the
        // wallet could tell it. Nothing of the original's is written in their place.
        val feeRate = attempt.knownWinningFeeRate ?: return finishForeignWinnerLocally(attempt, txId, originalContact)
        val isSuccessor = attempt.candidateTxids.isNotEmpty() && !txId.equals(attempt.candidateTxids.first(), true)
        val needsExactFee = attempt.verifiedWinningFeeSats == null && (
            isSuccessor ||
                (attempt.candidateTxids.isNotEmpty() && originalFollowup?.feeSats?.toULongOrNull() == 0uL)
            )
        val fee = attempt.verifiedWinningFeeSats ?: if (needsExactFee) {
            requireNotNull(winningCandidateFee(attempt)) {
                "Winning transaction fee is unavailable"
            }.also { onchainSendAttemptStore.retainWinningFee(attempt.attemptId, attempt.walletIndex, txId, it) }
        } else {
            originalFollowup?.feeSats?.toULong() ?: 0uL
        }
        val preActivityMetadata = PreActivityMetadata(
            walletId = attempt.walletId,
            paymentId = txId,
            createdAt = originalFollowup?.createdAtMillis?.toULong() ?: nowMillis().toULong(),
            tags = attempt.tags,
            paymentHash = null,
            txId = txId,
            address = attempt.address,
            isReceive = false,
            feeRate = feeRate,
            isTransfer = attempt.isTransfer,
            channelId = attempt.channelId ?: "",
        )
        preActivityMetadataRepo.addPreActivityMetadata(preActivityMetadata).getOrThrow()
        coreService.activity.createSentOnchainActivityFromSendResult(
            txid = txId,
            address = attempt.address,
            amount = attempt.paidSats,
            fee = fee,
            feeRate = feeRate,
            isTransfer = attempt.isTransfer,
            channelId = attempt.channelId,
            walletId = attempt.walletId,
        )
        if (originalContact != null) {
            coreService.activity.restoreSentOnchainContact(txId, attempt.walletId, originalContact)
        }
        if (needsExactFee || attempt.verifiedWinningFeeSats != null) {
            coreService.activity.repairVerifiedSentOnchainFee(
                txId,
                attempt.walletId,
                fee,
                feeRate
            )
        }
        check(coreService.activity.getOnchainActivityByTxId(txId, attempt.walletId) != null) {
            "Accepted on-chain transaction has no durable local activity"
        }
    }

    /**
     * The follow-up of a payment that is a transaction the journal did not build. The activity the wallet's event
     * wrote keeps its fee and rate; one that does not exist yet is created with the fee the wallet told, or none.
     */
    private suspend fun finishForeignWinnerLocally(attempt: OnchainSendAttempt, txId: String, contact: String?) {
        val fee = attempt.verifiedWinningFeeSats ?: attempt.candidateMiningFees[txId.lowercase()]
        preActivityMetadataRepo.addPreActivityMetadata(
            PreActivityMetadata(
                walletId = attempt.walletId,
                paymentId = txId,
                createdAt = attempt.backupFollowup?.createdAtMillis?.toULong() ?: nowMillis().toULong(),
                tags = attempt.tags,
                paymentHash = null,
                txId = txId,
                address = attempt.address,
                isReceive = false,
                feeRate = 0uL,
                isTransfer = attempt.isTransfer,
                channelId = attempt.channelId ?: "",
            )
        ).getOrThrow()
        coreService.activity.createSentOnchainActivityFromSendResult(
            txid = txId,
            address = attempt.address,
            amount = attempt.paidSats,
            fee = fee ?: 0uL,
            feeRate = 0uL,
            isTransfer = attempt.isTransfer,
            channelId = attempt.channelId,
            walletId = attempt.walletId,
        )
        if (contact != null) coreService.activity.restoreSentOnchainContact(txId, attempt.walletId, contact)
        check(coreService.activity.getOnchainActivityByTxId(txId, attempt.walletId) != null) {
            "Accepted on-chain transaction has no durable local activity"
        }
    }

    private suspend fun winningCandidateFee(attempt: OnchainSendAttempt): ULong? {
        val txid = requireNotNull(attempt.txid).lowercase()
        return attempt.candidateMiningFees[txid]
            ?: (onchainBackend.broadcastStatus(listOf(txid)) as? OnchainBroadcastStatus.Accepted)?.feeSats
    }

    private fun scheduleOrdinaryFollowupRetry() {
        val previous = ordinaryFollowupRetryJob.get()
        if (previous?.isActive == true) return
        val retry = scope.launch(start = CoroutineStart.LAZY) {
            repeat(3) {
                delay(1.seconds)
                val attempt = runSuspendCatching { onchainSendAttemptStore.current() }.getOrNull() ?: return@launch
                val isOwed = attempt.hasPositiveEvidence && !attempt.localFollowupComplete &&
                    attempt.finishesAsOrdinarySend
                if (!isOwed) return@launch
                completeAcceptedOrdinaryFollowup(requireNotNull(attempt.txid))
            }
        }
        if (ordinaryFollowupRetryJob.compareAndSet(previous, retry)) retry.start() else retry.cancel()
    }

    suspend fun completeAcceptedOrdinaryFollowup(txid: String) {
        val attempt = onchainSendAttemptStore.current()
        if (attempt != null && attempt.finishesAsOrdinarySend &&
            attempt.txid.equals(txid, ignoreCase = true) && attempt.hasPositiveEvidence
        ) {
            // The allowance ledger needs no call here: its recovery records the request's attempt as succeeded
            // from this accepted attempt (`PaykitAllowanceExecutor.onchainPaymentOutcome`), whatever value was
            // paid, so no capacity stays reserved and the request is not paid again automatically.
            if (attempt.isPaidShort) {
                Logger.warn("A request's payment pays less than was asked; finished as an ordinary send", context = TAG)
            }
            runSuspendCatching {
                completeLocalFollowup(attempt)
            }.onFailure { Logger.warn("Failed to finish accepted ordinary send locally", it, context = TAG) }
        }
    }

    /**
     * The end of every accepted send. A Spark funding is handed to Spark first, so that one whose app died in between
     * is followed whichever path finishes it. A funding screen that follows it only decides the speed of the claim.
     */
    private suspend fun completeLocalFollowup(attempt: OnchainSendAttempt) {
        finishOnchainSendLocally(attempt)
        followRecoveredSparkFunding(attempt)
        onchainSendAttemptStore.markLocalFollowupComplete(attempt.attemptId, attempt.walletIndex)
    }

    /** Finishes an accepted transfer locally; [orderId] is null for a transfer that funds the Spark wallet. */
    suspend fun completeAcceptedTransferFollowup(orderId: String?, txid: String) {
        val attempt = onchainSendAttemptStore.current() ?: return
        if (attempt.isTransfer && attempt.orderId == orderId && attempt.txid.equals(txid, ignoreCase = true) &&
            attempt.hasPositiveEvidence
        ) {
            completeLocalFollowup(attempt)
        }
    }

    private val fundingsFollowedOnScreen = ConcurrentHashMap.newKeySet<String>()

    /** The funding screen settles the kept Spark funding [attemptId] itself while it stays open. */
    fun followFundingOnScreen(attemptId: String, isFollowed: Boolean) {
        if (isFollowed) fundingsFollowedOnScreen.add(attemptId) else fundingsFollowedOnScreen.remove(attemptId)
    }

    /** Whether the funding screen settles the kept Spark funding [attemptId], so its recovery leaves it alone. */
    fun isFundingFollowedOnScreen(attemptId: String): Boolean = attemptId in fundingsFollowedOnScreen

    /** Hands an accepted Spark funding recovered from Payment Pending to Spark, which claims it once it matures. */
    suspend fun followRecoveredSparkFunding(attempt: OnchainSendAttempt) {
        if (!attempt.isSparkFunding || !attempt.hasPositiveEvidence) return
        val txid = attempt.txid ?: return
        // An older version can still confirm in place of the accepted one
        val versions = attempt.candidateTxids.takeIf { it.size > 1 }.orEmpty()
        runSuspendCatching { sparkRepo.handOverDeposit(txid, attempt.paidSats, versions) }
            .onFailure { Logger.warn("Failed to hand a funding to Spark", it, context = TAG) }
    }

    // A change signal only: consumers must reread and validate the original attempt.
    val onchainSendAttemptUpdates get() = onchainSendAttemptStore.backupStateVersion

    suspend fun currentOnchainSendAttempt(): OnchainSendAttempt? = onchainSendAttemptStore.current()

    /** The wallet whose send journal [currentOnchainSendAttempt] reads. */
    val currentWalletIndex: Int get() = lightningService.currentWalletIndex

    /** The wallet-restore check before and around a broadcast. A send it stops frees its coins at once. */
    private fun guardPreparedBroadcast(prepared: PreparedOnchainSend): PreparedOnchainSend =
        PreparedOnchainSend(
            receipt = prepared.receipt,
            isCurrent = { prepared.isUsable },
            discard = prepared::release,
            awaitFreed = prepared::releaseAndWait,
        ) { beforeDispatch ->
            runCatching { requireWalletRestoreComplete() }.onFailure {
                prepared.release()
                throw it
            }
            prepared.broadcast {
                requireWalletRestoreComplete()
                beforeDispatch()
                requireWalletRestoreComplete()
            }
        }

    suspend fun recordOnchainRelease(
        expected: OnchainSendAttempt,
        txid: String,
        waitsForBlock: Boolean = false,
    ): OnchainSendAttempt? = onchainSendAttemptStore.recordRelease(expected, txid, waitsForBlock)

    suspend fun forgetOnchainRelease(expected: OnchainSendAttempt) = onchainSendAttemptStore.forgetRelease(expected)

    suspend fun approveOnchainRelease(expected: OnchainSendAttempt): OnchainSendAttempt? =
        onchainSendAttemptStore.approveRelease(expected)

    suspend fun abandonUnbroadcastOnchainSend(
        expected: OnchainSendAttempt,
        removeOriginalProof: suspend (OnchainSendAttempt) -> Boolean,
    ): Boolean = onchainSendAttemptStore.abandonUnbroadcast(expected, removeOriginalProof)

    suspend fun releaseInterruptedShopPreparation(
        removeOriginalProof: suspend (OnchainSendAttempt) -> Boolean,
    ): Boolean = onchainSendAttemptStore.releaseInterruptedShopPreparation(removeOriginalProof)

    suspend fun finishAcceptedShopActivity(requestId: PaykitPaymentRequestId, txid: String) {
        val attempt = onchainSendAttemptStore.current()
        if (attempt?.requestId == requestId && attempt.txid.equals(txid, ignoreCase = true) &&
            attempt.hasPositiveEvidence
        ) {
            finishOnchainSendLocally(attempt)
        }
    }

    suspend fun completeAcceptedShopFollowup(requestId: PaykitPaymentRequestId, txid: String) {
        val attempt = onchainSendAttemptStore.current()
        if (attempt?.requestId == requestId && attempt.txid.equals(txid, ignoreCase = true) &&
            attempt.hasPositiveEvidence
        ) {
            completeLocalFollowup(attempt)
        }
    }

    private suspend fun areStillSpendable(utxos: List<OnchainUtxo>): Boolean {
        val spendable = runSuspendCatching { onchainBackend.spendableOutputs() }.getOrElse {
            // Only a failed listing keeps the picked coins: with a closed wallet the send stops here.
            if (it is OnchainWalletNotOpen) throw it
            return true
        }.map { it.outpoint }.toSet()
        return (utxos.isNotEmpty() && utxos.all { it.outpoint in spendable }).also {
            if (!it) Logger.info("Picked UTXOs were spent meanwhile, picking again", context = TAG)
        }
    }

    /** Picks the coins of a send, null to let the wallet choose. [toReplace] are those of a payment it replaces. */
    suspend fun determineUtxosToSpend(
        sats: ULong,
        satsPerVByte: ULong,
        address: Address? = null,
        toReplace: List<OnchainOutpoint> = emptyList(),
    ): List<OnchainUtxo>? = withContext(bgDispatcher) {
        return@withContext runSuspendCatching {
            val settings = settingsStore.data.first()
            if (settings.coinSelectAuto) {
                val coinSelectionPreference = settings.coinSelectPreference
                if (toReplace.isNotEmpty()) {
                    val usesAll = coinSelectionPreference == CoinSelectionPreference.Consolidate
                    coinsReplacing(toReplace.toSet(), sats, satsPerVByte, address, usesAll)?.let {
                        return@runSuspendCatching it
                    }
                }
                val others = coinsBesidesDropped(address)
                if (coinSelectionPreference == CoinSelectionPreference.Consolidate) {
                    return@runSuspendCatching coinsToConsolidate(sats, satsPerVByte, address, others)
                }

                val coinSelectionAlgorithm = coinSelectionPreference.toCoinSelectAlgorithm().getOrThrow()

                Logger.debug("Selecting UTXOs with algorithm: $coinSelectionAlgorithm for sats: $sats", context = TAG)
                val picked = others?.let { coins ->
                    // They do not cover the amount and its fee, or one was spent meanwhile
                    runSuspendCatching {
                        val from = coins.map { it.outpoint }
                        onchainBackend.selectUtxos(sats, satsPerVByte, coinSelectionAlgorithm, from)
                    }.getOrNull()
                } ?: onchainBackend.selectUtxos(
                    targetSats = sats,
                    satsPerVByte = satsPerVByte,
                    algorithm = coinSelectionAlgorithm,
                    // The wallet leaves out what it could not spend; coins that are named it has to spend
                    from = null,
                )
                picked.also { Logger.debug("Selected ${it.size} UTXOs", context = TAG) }
            } else {
                null // let the wallet choose
            }
        }.onFailure {
            Logger.warn("Failed to pick UTXOs, the wallet picks them: ${redacted(it)}", context = TAG)
        }.getOrNull()
    }

    /**
     * The spendable ones of [toReplace] whatever they cost, then confirmed coins, then the others, as many as the
     * amount and its fee need. A node that has the replaced payment refuses one with an unconfirmed coin that was not
     * in it. Null when none of [toReplace] is spendable.
     */
    private suspend fun coinsReplacing(
        toReplace: Set<OnchainOutpoint>,
        sats: ULong,
        satsPerVByte: ULong,
        address: Address?,
        usesAll: Boolean,
    ): List<OnchainUtxo>? {
        val payTo = address ?: cacheStore.data.first().onchainAddress
        val (named, others) = onchainBackend.spendableOutputs().partition { it.outpoint in toReplace }
        if (named.isEmpty()) return null

        suspend fun covers(coins: List<OnchainUtxo>): Boolean {
            val refusal = runSuspendCatching {
                onchainBackend.totalFee(payTo, sats, satsPerVByte, coins.map { it.outpoint })
            }.exceptionOrNull() ?: return true
            return when (OnchainError.of(refusal)) {
                // The amount fits, only the rate has to be higher
                is OnchainError.ReplacementFeeTooLow -> true
                OnchainError.InsufficientFunds -> false
                else -> throw refusal
            }
        }

        val (confirmed, unconfirmed) = others.sortedByDescending { it.valueSats }.partition { it.isConfirmed }
        // All of them can be too many for one transaction
        if (usesAll && runSuspendCatching { covers(named + confirmed) }.getOrDefault(false)) return named + confirmed
        val coins = named.toMutableList()
        for (coin in confirmed + unconfirmed) {
            if (covers(coins)) break
            coins += coin
        }
        return coins
    }

    /**
     * The spendable coins without those of a dropped payment, which can be sent again only while it has them. Null when
     * there is none to leave out, and when [address] is the one it pays: bitkit-core then takes only a payment that
     * spends one of its coins.
     */
    private suspend fun coinsBesidesDropped(address: Address?): List<OnchainUtxo>? = runSuspendCatching {
        val dropped = onchainBackend.pendingBroadcasts()
            .filter { it.state == OnchainPendingBroadcastEntry.State.DROPPED }
            .map { coreService.activity.storedOnchainTransaction(it.txid) ?: return@runSuspendCatching null }
        val paysOneAgain = address != null && dropped.any { payment ->
            payment.outputs.any { it.address != null && sameOnchainAddress(it.address, address) }
        }
        val coins = dropped.flatMap { it.inputs }.toSet()
        if (coins.isEmpty() || paysOneAgain) return@runSuspendCatching null
        val all = onchainBackend.spendableOutputs()
        all.filterNot { it.outpoint in coins }.takeIf { it.isNotEmpty() && it.size < all.size }
    }.onFailure {
        Logger.warn("Failed to read the coins of dropped payments: ${redacted(it)}", context = TAG)
    }.getOrNull()

    /**
     * All coins, or [others] while they cover the amount and its fee. Null when they do not fit one transaction: the
     * wallet then pays with those it can spend.
     */
    private suspend fun coinsToConsolidate(
        sats: ULong,
        satsPerVByte: ULong,
        address: Address?,
        others: List<OnchainUtxo>?,
    ): List<OnchainUtxo>? {
        val payTo = address ?: cacheStore.data.first().onchainAddress
        if (others != null) {
            val fee = runSuspendCatching {
                onchainBackend.totalFee(payTo, sats, satsPerVByte, others.map { it.outpoint })
            }.getOrNull()
            val held = others.fold(0uL) { sum, coin -> sum.safe() + coin.valueSats.safe() }
            if (fee != null && held >= sats.safe() + fee.safe()) return others
        }
        val all = onchainBackend.spendableOutputs()
        val refusal = runSuspendCatching {
            onchainBackend.totalFee(payTo, sats, satsPerVByte, all.map { it.outpoint })
        }.exceptionOrNull()
        val areTooMany = refusal is OnchainWalletException.TransactionTooLarge ||
            refusal is OnchainWalletException.TooManyUnconfirmedAncestors
        Logger.debug("Consolidating '${all.size}' UTXOs, too many for one transaction: '$areTooMany'", context = TAG)
        return all.takeUnless { areTooMany }
    }

    suspend fun getPayments(): Result<List<PaymentDetails>> = executeWhenNodeRunning("getPayments") {
        val payments = lightningService.listPayments()
            ?: return@executeWhenNodeRunning Result.failure(GetPaymentsError())
        Result.success(payments)
    }

    suspend fun getAddressBalance(address: String): Result<ULong> = withOnchainWallet("getAddressBalance") {
        runCatching {
            onchainBackend.addressBalanceSats(address)
        }
    }

    /**
     * Up to which receive index the wallet has seen each payment of an address type, as of its last sync in this run.
     * An address up to it needs no question to the server. Empty while the wallet cannot tell.
     */
    suspend fun watchedReceiveIndexes(): Map<AddressType, UInt> = withContext(bgDispatcher) {
        val state = onchainReadiness.state.value
        if (state.lastSyncAt == null || state.isLastSyncFailed) return@withContext emptyMap()
        runSuspendCatching { onchainBackend.watchedReceiveIndexes() }
            .onFailure { Logger.warn("Failed to read the watched indexes: ${redacted(it)}", context = TAG) }
            .getOrDefault(emptyMap())
    }

    suspend fun listSpendableOutputs(): Result<List<OnchainUtxo>> = withOnchainWallet("listSpendableOutputs") {
        Result.success(onchainBackend.spendableOutputs())
    }

    suspend fun selectUtxosWithAlgorithm(
        targetAmountSats: ULong,
        satsPerVByte: ULong,
        algorithm: OnchainCoinSelection = OnchainCoinSelection.LARGEST_FIRST,
        utxos: List<OnchainUtxo>? = null,
    ): Result<List<OnchainUtxo>> = withOnchainWallet("selectUtxosWithAlgorithm") {
        Result.success(
            onchainBackend.selectUtxos(
                targetSats = targetAmountSats,
                satsPerVByte = satsPerVByte,
                algorithm = algorithm,
                from = utxos?.map { it.outpoint },
            )
        )
    }

    suspend fun calculateTotalFee(
        amountSats: ULong,
        address: Address? = null,
        speed: TransactionSpeed? = null,
        utxosToSpend: List<OnchainUtxo>? = null,
        feeRates: FeeRates? = null,
        /** False when a placeholder fee would be shown as the real one: any error then fails the call. */
        allowFallback: Boolean = true,
    ): Result<ULong> = withContext(bgDispatcher) {
        runCatching {
            val transactionSpeed = speed ?: settingsStore.data.first().defaultTransactionSpeed
            val satsPerVByte = getFeeRateForSpeed(transactionSpeed, feeRates).getOrThrow()
            val addressOrDefault = address ?: cacheStore.data.first().onchainAddress

            val fee = onchainBackend.totalFee(
                address = addressOrDefault,
                amountSats = amountSats,
                satsPerVByte = satsPerVByte,
                utxos = utxosToSpend?.map { it.outpoint },
            )
            return@runCatching fee
        }.recoverCatching {
            if (it is CancellationException || !allowFallback) throw it
            val fallbackFee = 1000uL
            Logger.warn("calculateTotalFee error, using fallback of '$fallbackFee'", it, context = TAG)
            return@recoverCatching fallbackFee
        }
    }

    /**
     * What a send of everything at [speed] would deliver and cost, from one quote: `recipientAmountSats` is the maximum
     * and `feeSats` its fee. The balance less the fee is more than that when a coin costs more than it holds.
     * [picked] are the coins on the send's screen; only those the user chose count, and never for a transfer. The send
     * itself uses the same ones.
     */
    suspend fun quoteMaxSend(
        address: Address? = null,
        speed: TransactionSpeed? = null,
        feeRates: FeeRates? = null,
        picked: List<OnchainUtxo>? = null,
        isTransfer: Boolean = false,
    ): Result<OnchainSendAllQuote> = withContext(bgDispatcher) {
        runSuspendCatching {
            val transactionSpeed = speed ?: settingsStore.data.first().defaultTransactionSpeed
            val satsPerVByte = getFeeRateForSpeed(transactionSpeed, feeRates).getOrThrow()
            val payTo = address ?: cacheStore.data.first().onchainAddress
            // Nothing can be sent while the wallet refuses every send
            if (!onchainReadiness.state.value.canSend) return@runSuspendCatching NOTHING_TO_SEND
            runSuspendCatching { onchainBackend.quoteSendAll(payTo, satsPerVByte, coinsOfMaximum(picked, isTransfer)) }
                .getOrElse { if (it.leavesNothingToSend()) NOTHING_TO_SEND else throw it }
        }
    }

    private fun Throwable.leavesNothingToSend(): Boolean = when (OnchainError.of(this)) {
        is OnchainError.InsufficientFunds, is OnchainError.CoinsNotWorthFee, is OnchainError.AmountBelowDust -> true
        else -> false
    }

    suspend fun getFeeRates(): Result<FeeRates> = withContext(bgDispatcher) {
        coreService.blocktank.getFees()
    }

    suspend fun getFeeRateForSpeed(
        speed: TransactionSpeed,
        feeRates: FeeRates? = null,
    ): Result<ULong> = withContext(bgDispatcher) {
        runCatching {
            val fees = feeRates ?: coreService.blocktank.getFees().getOrThrow()
            val satsPerVByte = fees.getSatsPerVByteFor(speed)
            satsPerVByte.toULong()
        }.onFailure {
            if (it !is CancellationException) {
                Logger.error("getFeeRateForSpeed error: speed: '$speed'", it, context = TAG)
            }
        }
    }

    /**
     * When the server has no estimate, the app's own fast rate counts, as in a boost by replacement. When the wallet
     * does not know what the parent paid, no rate can be worked out for both, and the child pays the fast rate.
     */
    suspend fun calculateCpfpFeeRate(
        parentTxId: Txid,
    ): Result<ULong> = withOnchainWallet("calculateCpfpFeeRate") {
        val rate = try {
            try {
                onchainBackend.cpfpFeeRate(parentTxId)
            } catch (e: OnchainWalletException.FeeEstimateUnavailable) {
                onchainBackend.cpfpFeeRateForTarget(parentTxId, fastRateInsteadOf(e))
            }
        } catch (e: OnchainWalletException.TransactionFeeUnknown) {
            fastRateInsteadOf(e)
        }
        Result.success(rate)
    }

    private suspend fun fastRateInsteadOf(error: OnchainWalletException): ULong {
        val fastRate = getFeeRateForSpeed(TransactionSpeed.Fast)
            .onFailure { if (it is CancellationException) throw it }
            .getOrNull()?.takeIf { it > 0uL } ?: throw error
        Logger.info("Using the app's rate '$fastRate' for a child: ${error::class.simpleName}", context = TAG)
        return fastRate
    }

    suspend fun closeChannel(
        channel: ChannelDetails,
        force: Boolean = false,
        forceCloseReason: String? = null,
    ): Result<Unit> = executeWhenNodeRunning("closeChannel") {
        requireWalletRestoreComplete()
        runCatching { lightningService.closeChannel(channel, force, forceCloseReason) }.also {
            syncState()
        }
    }

    /**
     * Re-reads channels and peers from the running node, leaving balances as they are (see [syncState]).
     * A peer reconnecting makes a channel usable again without any node event, so callers poll this.
     * [onRefreshed] runs right after the new channels are published, in the same uninterruptible block,
     * so state derived from them cannot fall behind them.
     */
    suspend fun refreshChannelsAndPeers(onRefreshed: () -> Unit = {}): Result<Unit> = withContext(bgDispatcher) {
        if (!_lightningState.value.nodeLifecycleState.isRunning()) return@withContext Result.success(Unit)
        runCatching {
            _lightningState.update {
                it.copy(
                    peers = getPeers().orEmpty().toImmutableList(),
                    channels = getChannels().orEmpty().toImmutableList(),
                )
            }
            onRefreshed()
        }.onSuccess {
            refreshFailureLogged.set(false)
        }.onFailure {
            if (refreshFailureLogged.compareAndSet(false, true)) {
                Logger.warn("Failed to re-read channels and peers", it, context = TAG)
            }
        }
    }

    fun syncState() {
        _lightningState.update {
            it.copy(
                nodeId = getNodeId().orEmpty(),
                nodeStatus = getStatus(),
                peers = getPeers().orEmpty().toImmutableList(),
                channels = getChannels().orEmpty().toImmutableList(),
            )
        }
        if (_lightningState.value.nodeLifecycleState.isRunning()) scheduleOrdinaryFollowupRetry()
    }

    private fun logNodeSupportSummary(reason: String) {
        val state = _lightningState.value
        val connectedPeers = state.peers.count { it.isConnected }
        val persistedPeers = state.peers.count { it.isPersisted }
        val readyChannels = state.channels.count { it.isChannelReady }
        val usableChannels = state.channels.count { it.isUsable }

        Logger.info(
            "Collected node support summary for '$reason': " +
                "nodeId='${state.nodeId}', " +
                "lifecycle='${state.nodeLifecycleState}', " +
                "peers='${state.peers.size}', " +
                "connectedPeers='$connectedPeers', " +
                "persistedPeers='$persistedPeers', " +
                "channels='${state.channels.size}', " +
                "readyChannels='$readyChannels', " +
                "usableChannels='$usableChannels'",
            context = TAG,
        )

        state.peers.forEach {
            Logger.info(
                "Collected peer support summary for '$reason': " +
                    "nodeId='${it.nodeId}', " +
                    "address='${it.address}', " +
                    "connected='${it.isConnected}', " +
                    "persisted='${it.isPersisted}'",
                context = TAG,
            )
        }

        state.channels.forEach {
            Logger.info(
                "Collected channel support summary for '$reason': " +
                    "channelId='${it.channelId}', " +
                    "counterparty='${it.counterpartyNodeId}', " +
                    "ready='${it.isChannelReady}', " +
                    "usable='${it.isUsable}', " +
                    "announced='${it.isAnnounced}', " +
                    "outboundMsat='${it.outboundCapacityMsat}', " +
                    "inboundMsat='${it.inboundCapacityMsat}'",
                context = TAG,
            )
        }
    }

    suspend fun awaitPeerConnected(timeout: Duration = 30.seconds) = withContext(bgDispatcher) {
        if (lightningService.peers?.any { it.isConnected } == true) return@withContext
        Logger.debug("Waiting for peer to reconnect (timeout='$timeout')...", context = TAG)
        withTimeoutOrNull(timeout) {
            while (lightningService.peers?.any { it.isConnected } != true) {
                delay(1.seconds)
            }
        }
    }

    /** What became of a Spark withdrawal attempt of exactly [amountSats] to [address], from Spark's payment list. */
    suspend fun sparkWithdrawalOutcome(
        address: String,
        amountSats: ULong,
        earlierTxids: Set<String>,
    ): SparkWithdrawalOutcome = sparkRepo.withdrawalOutcome(address, amountSats, earlierTxids)

    /** Txids of the Spark withdrawals to [address] so far, which a new attempt to it never counts as its own. */
    suspend fun sparkWithdrawalTxidsTo(address: String): Set<String> = sparkRepo.withdrawalTxidsTo(address)

    /** Whether Spark alone can pay [amountSats], which it does whenever the node cannot. */
    fun canSendWithSpark(amountSats: ULong): Boolean = sparkRepo.canSend(amountSats)

    /** Whether Spark can receive, which it does without the node. */
    fun canReceiveWithSpark(): Boolean = sparkRepo.canReceive()

    /**
     * Waits, up to [NODE_RUN_WAIT_TIMEOUT], until the node runs while it is starting, stopping or has a start queued,
     * so a caller that then checks channels sees the running node rather than a start the channel wait gives up on.
     * Returns at once when the node runs or no start is coming.
     */
    suspend fun awaitPendingNodeStart() {
        val changes = combine(_lightningState, pendingStartCount) { _, _ -> }
        withTimeoutOrNull(NODE_RUN_WAIT_TIMEOUT) {
            changes.first {
                val lifecycle = _lightningState.value.nodeLifecycleState
                val isStopping = lifecycle is NodeLifecycleState.Stopping
                val isComing = lifecycle.canRun() || isStopping || pendingStartCount.value > 0
                lifecycle.isRunning() || !isComing
            }
        }
    }

    /** Whether [bolt11], with [paymentHash] in hex, pays this wallet's Spark balance, see [SparkRepo.isOwnInvoice]. */
    suspend fun isOwnSparkInvoice(bolt11: String, paymentHash: String): Boolean =
        sparkRepo.isOwnInvoice(bolt11, paymentHash)

    /** Whether Spark's whole balance covers a withdrawal debiting [debitSats], its fees included. */
    fun canWithdrawWithSpark(debitSats: ULong): Boolean = sparkRepo.canWithdraw(debitSats)

    /** Whether the channels or Spark can send [amountSats] now, before fees. */
    fun canSend(amountSats: ULong): Boolean {
        val state = _lightningState.value
        if (sparkRepo.canSend(amountSats)) return true
        if (!state.nodeLifecycleState.canRun()) return false
        return state.channels.totalNextOutboundHtlcLimitSats() >= amountSats
    }

    fun getNodeId(): String? =
        if (_lightningState.value.nodeLifecycleState.isRunning()) {
            lightningService.nodeId?.also { lastKnownNodeId = it }
        } else {
            null
        }

    /**
     * Node id of the current node, falling back to the one observed while it last ran.
     * The id is derived from the wallet mnemonic and only cleared on storage wipe, which is the
     * single path to another mnemonic, so it always belongs to the active wallet.
     */
    fun getLastKnownNodeId(): String? = getNodeId() ?: lastKnownNodeId

    suspend fun awaitNodeId(): String? = lastKnownNodeId
        ?: executeWhenNodeRunning("awaitNodeId", NODE_ID_WAIT_TIMEOUT) {
            runCatching { requireNotNull(lightningService.nodeId) { "Node id not available" } }
        }.getOrNull()?.also { lastKnownNodeId = it }

    /** The balances for a support log. Null when neither the node nor the wallet tells any. */
    suspend fun getSupportBalances(): OnchainBalanceReading? = withContext(bgDispatcher) {
        onchainReader.balanceReading().takeIf { it.node != null || it.onchain != null }
    }

    /** The on-chain balance as the wallet has it now. It waits for no sync. Null while the wallet cannot be read. */
    suspend fun getSavingsReading(): OnchainBalance? = withContext(bgDispatcher) {
        runSuspendCatching { onchainBackend.balance().sendable() }.onFailure {
            if (it !is OnchainWalletNotOpen) Logger.warn("Failed to read savings: ${redacted(it)}", context = TAG)
        }.getOrNull()
    }

    /** What the node tells of Lightning and of closed channels. Null while it does not run: it waits for no start. */
    suspend fun getNodeBalances(): BalanceDetails? = withContext(bgDispatcher) {
        if (!_lightningState.value.nodeLifecycleState.isRunning()) return@withContext null
        runSuspendCatching { lightningService.balances?.also(::rememberSweeps) }
            .onFailure { Logger.warn("Failed to read the node's balances", it, context = TAG) }
            .getOrNull()
    }

    suspend fun getBalancesAsync(): Result<BalanceDetails> = executeWhenNodeRunning("getBalancesAsync") {
        lightningService.balances?.let { Result.success(it) }
            ?: Result.failure(AppError("Balances not available"))
    }

    suspend fun getOnchainBalance(): Result<OnchainBalance> = withOnchainWallet("getOnchainBalance") {
        Result.success(onchainBackend.balance().sendable())
    }

    /** Nothing can be spent while the wallet refuses every send, see [OnchainReadinessState.canSend]. */
    private fun OnchainBalance.sendable() =
        if (onchainReadiness.state.value.canSend) this else copy(spendableSats = 0uL)

    suspend fun getChannelsAsync(): Result<List<ChannelDetails>> = executeWhenNodeRunning("getChannelsAsync") {
        lightningService.channels?.let { Result.success(it) }
            ?: Result.failure(AppError("Channels not available"))
    }

    fun getStatus(): NodeStatus? =
        if (_lightningState.value.nodeLifecycleState.isRunning()) lightningService.status else null

    fun getPeers(): List<PeerDetails>? =
        if (_lightningState.value.nodeLifecycleState.isRunning()) lightningService.peers else null

    fun getChannels(): List<ChannelDetails>? =
        if (_lightningState.value.nodeLifecycleState.isRunning()) lightningService.channels else null

    /**
     * The completion event of a send that settled before its caller started watching for it, read from the rail it
     * last went out on: a node send once it succeeded, or with [includeNodeFailure] once it failed with no attempt of
     * it live. The node lists no failure reason, so a caller that can still get the node's failure event leaves it out.
     */
    suspend fun settledSparkSendEvent(paymentHash: String, includeNodeFailure: Boolean = true): PaymentEvent? =
        if (isLdkSend(paymentHash)) {
            settledNodeSendEvent(paymentHash, includeNodeFailure)
        } else {
            sparkRepo.settledSendEvent(paymentHash)
        }

    private suspend fun settledNodeSendEvent(paymentHash: String, includeFailure: Boolean): PaymentEvent? {
        val key = paymentHash.lowercase()
        // Read before the row too, so a retry that ends while it is read still counts as live. The marks come first,
        // so a send they count as recorded is already admitted or in flight when liveness is read.
        val ldkRecordsBefore = ldkSendRecordedAt[key] ?: 0L
        val sparkRecordsBefore = sparkRepo.sendRecordMark()
        val wasLive = isSendLive(paymentHash, key, ldkRecordsBefore)
        val payments = runSuspendCatching { lightningService.listPayments() }
            .onFailure { Logger.warn("Failed to list node payments", it, context = TAG) }
            .getOrNull()
        val payment = payments?.firstOrNull {
            it.direction == PaymentDirection.OUTBOUND &&
                (it.kind as? PaymentKind.Bolt11)?.hash.equals(paymentHash, ignoreCase = true)
        } ?: return null
        val kind = payment.kind as PaymentKind.Bolt11
        return when (payment.status) {
            PaymentStatus.SUCCEEDED -> PaymentEvent.Successful(
                payment.id,
                kind.hash,
                kind.preimage,
                payment.feePaidMsat,
            )
            PaymentStatus.FAILED -> {
                // A failed row can be an earlier attempt's while a retry of it on either rail can still pay it.
                val isLive = wasLive || isSendLive(paymentHash, key, ldkRecordsBefore) ||
                    sparkRepo.hasRecordedSendSince(sparkRecordsBefore, paymentHash)
                PaymentEvent.Failed(payment.id, kind.hash, null).takeIf { includeFailure && !isLive }
            }
            PaymentStatus.PENDING -> null
        }
    }

    /** Spark's record of the Lightning send with [paymentHash], for recovery after its completion event was missed. */
    suspend fun sparkLightningSend(paymentHash: String): SparkLightningSend = sparkRepo.lightningSend(paymentHash)

    /** False while Spark is supported but its payment list is not complete yet, so a missing payment proves nothing. */
    fun canListSparkPayments(): Boolean = sparkRepo.canListPayments()

    /**
     * Whether Lightning can be received, through Spark, which needs no node, or a usable channel; Paykit publishes a
     * Lightning endpoint only then.
     */
    fun canReceive(): Boolean {
        if (sparkRepo.canReceive()) return true
        return _lightningState.value.nodeLifecycleState.isRunning() && lightningService.canReceive()
    }

    /**
     * A transaction of the send that is still unresolved is not boosted: Payment Pending has the retry, which
     * keeps the send's record.
     */
    private suspend fun requireNoOpenSendCandidate(txid: String) {
        val attempt = onchainSendAttemptStore.current() ?: return
        val isCandidate = attempt.isUnresolved && attempt.candidateTxids.any { it.equals(txid, ignoreCase = true) }
        if (isCandidate) throw OnchainSendBlockedError(attempt)
    }

    /** Replaces [originalTxId] at a higher fee. [handOn] gets the new transaction id right before the broadcast. */
    suspend fun bumpFeeByRbf(
        originalTxId: Txid,
        satsPerVByte: ULong,
        handOn: suspend (Txid) -> OnchainHandedOn,
    ): Result<OnchainSendOutcome> = withOnchainWallet("bumpFeeByRbf") {
        requireWalletRestoreComplete()
        runCatching {
            require(originalTxId.isNotBlank()) { "originalTxId is empty" }
            require(satsPerVByte > 0u) { "satsPerVByte invalid: $satsPerVByte" }
            requireNoOpenSendCandidate(originalTxId)

            val outcome = onchainBackend.bumpFeeByRbf(
                txid = originalTxId,
                satsPerVByte = satsPerVByte,
                handOn = handOn,
            )
            Logger.debug(
                "bumpFeeByRbf ${outcome::class.simpleName}, " +
                    "replacementTxId: ${outcome.txid} " +
                    "originalTxId: $originalTxId, " +
                    "satsPerVByte: $satsPerVByte",
                context = TAG,
            )
            return@runCatching outcome
        }.onFailure {
            Logger.error(
                "Failed to raise the fee to '$satsPerVByte': ${redacted(it)}",
                context = TAG,
            )
        }
    }

    /**
     * Sends the dropped payment [txid] again unchanged, only ever after a tap, and lets the wallet sync after it.
     * [authorize] throws when it may not be sent. A refusal is no proof that no node has the transaction. A failure
     * means that it was not handed over, or not known to be.
     */
    suspend fun rebroadcastOnchain(
        txid: Txid,
        authorize: suspend () -> Unit,
    ): Result<OnchainRebroadcastOutcome> =
        withOnchainWallet("rebroadcastOnchain") {
            requireWalletRestoreComplete()
            runSuspendCatching {
                authorize()
                // Last, as a sync can have found it while the user approved
                val isDropped = onchainBackend.pendingBroadcasts().any {
                    it.txid.equals(txid, ignoreCase = true) && it.state == OnchainPendingBroadcastEntry.State.DROPPED
                }
                if (!isDropped) throw OnchainPaymentNoLongerDropped()
                onchainBackend.rebroadcast(txid)
            }
                .onSuccess { onchainStarter.get().afterOwnTransaction() }
                .onFailure {
                    Logger.error("Failed to send a payment again: ${redacted(it)}", context = TAG)
                    onchainStarter.get().requestSync(OnchainSyncReason.SEND_REFUSED)
                }
        }

    suspend fun accelerateByCpfp(
        originalTxId: Txid,
        satsPerVByte: ULong,
        destinationAddress: Address?,
    ): Result<OnchainSendOutcome> = withOnchainWallet("accelerateByCpfp") {
        requireWalletRestoreComplete()
        runCatching {
            require(originalTxId.isNotBlank()) { "originalTxId is empty" }
            require(destinationAddress?.isBlank() != true) { "destinationAddress is empty" }
            require(satsPerVByte > 0u) { "satsPerVByte invalid: $satsPerVByte" }
            requireNoOpenSendCandidate(originalTxId)

            val outcome = onchainBackend.accelerateByCpfp(
                txid = originalTxId,
                satsPerVByte = satsPerVByte,
                destination = destinationAddress,
            )
            Logger.debug(
                "accelerateByCpfp ${outcome::class.simpleName}, " +
                    "newDestinationTxId: ${outcome.txid} " +
                    "originalTxId: $originalTxId, " +
                    "satsPerVByte: $satsPerVByte " +
                    "destinationAddress: $destinationAddress"
            )
            return@runCatching outcome
        }.onFailure {
            Logger.error(
                "Failed to send a child at '$satsPerVByte': ${redacted(it)}",
                context = TAG,
            )
        }
    }

    suspend fun estimateRoutingFees(bolt11: String): Result<ULong> {
        // Spark quotes without the node, so a payment it makes never waits for the node to run.
        if (shouldPayWithSpark(bolt11, null)) return sparkRepo.estimateFeeSats(bolt11, null)
        return estimateNodeRoutingFees(bolt11)
    }

    private suspend fun estimateNodeRoutingFees(bolt11: String): Result<ULong> = executeWhenNodeRunning(
        "estimateRoutingFees"
    ) {
        Logger.info("Estimating routing fees for bolt11: $bolt11", context = TAG)
        lightningService.estimateRoutingFees(bolt11).onSuccess {
            Logger.info("Routing fees estimated: '$it'", context = TAG)
        }.onFailure {
            Logger.error("estimateRoutingFees error", it, context = TAG)
        }
    }

    suspend fun estimateRoutingFeesForAmount(bolt11: String, amountSats: ULong): Result<ULong> {
        if (shouldPayWithSpark(bolt11, amountSats)) return sparkRepo.estimateFeeSats(bolt11, amountSats)
        return estimateNodeRoutingFeesForAmount(bolt11, amountSats)
    }

    private suspend fun estimateNodeRoutingFeesForAmount(bolt11: String, amountSats: ULong): Result<ULong> =
        executeWhenNodeRunning("estimateRoutingFeesForAmount") {
            Logger.info("Estimating routing fees for amount: '$amountSats'", context = TAG)
            lightningService.estimateRoutingFeesForAmount(bolt11, amountSats).onSuccess {
                Logger.info("Routing fees estimated: '$it'", context = TAG)
            }.onFailure {
                Logger.error("estimateRoutingFeesForAmount error", it, context = TAG)
            }
        }

    /**
     * What a Max send of the amountless [bolt11] keeps below [maxSendSats] for its fees: Spark's quote for sending its
     * whole balance when Spark pays it, otherwise the routing fee for [maxSendSats] with a small buffer.
     */
    suspend fun estimateMaxSendFee(bolt11: String, maxSendSats: ULong): Result<ULong> {
        if (shouldPayWithSpark(bolt11, maxSendSats)) {
            sparkRepo.maxSendReserveSats(bolt11)
                .onSuccess { return Result.success(it) }
                .onFailure { Logger.warn("Failed to price a Max Spark send", it, context = TAG) }
        }
        val amountSats = maxSendSats.safe() - MAX_SEND_FEE_BUFFER_SATS.safe()
        return estimateRoutingFeesForAmount(bolt11, amountSats).map { it.safe() + MAX_SEND_FEE_BUFFER_SATS.safe() }
    }

    /**
     * Whether a payment can reach [nodeId] without route hints. While the node isn't running or has no ready channel,
     * Spark pays, and it routes with its own graph; otherwise only a channel of [nodeId] in the synced network graph
     * lets the node route to it. A node without a channel syncs no graph, so its graph says nothing about the payee.
     * Says nothing about funds: [canSend] does.
     */
    suspend fun canRouteWithoutHints(nodeId: String): Boolean {
        val state = _lightningState.value
        val canNodeSend = state.nodeLifecycleState.isRunning() && state.channels.any { it.isChannelReady }
        if (!canNodeSend && sparkRepo.state.value.isUsable) return true
        return hasPublicChannels(nodeId).getOrDefault(false)
    }

    /** Whether [nodeId] has a channel in the synced network graph, so a payment can route to it without hints. */
    suspend fun hasPublicChannels(nodeId: String): Result<Boolean> =
        executeWhenNodeRunning("hasPublicChannels") {
            runCatching { lightningService.hasPublicChannels(nodeId) }
        }

    // region probing
    suspend fun sendProbeForInvoice(bolt11: String, amountSats: ULong? = null): Result<ProbeDispatch> =
        executeWhenNodeRunning("sendProbeForInvoice") {
            Logger.debug(
                "sendProbeForInvoice: amountSats='${amountSats ?: "null (using invoice amount)"}'",
                context = TAG,
            )
            val result = if (amountSats != null) {
                val amountMsat = satsToMsat(amountSats)
                lightningService.sendProbesUsingAmount(bolt11, amountMsat)
            } else {
                lightningService.sendProbes(bolt11)
            }

            result.map { ProbeDispatch(paymentIds = it) }
        }

    suspend fun sendProbeForNode(nodeId: String, amountSats: ULong): Result<ProbeDispatch> =
        executeWhenNodeRunning("sendProbeForNode") {
            Logger.debug(
                "Sending keysend probe to nodeId='$nodeId' amountSats='$amountSats'",
                context = TAG,
            )
            val amountMsat = satsToMsat(amountSats)
            lightningService.sendKeysendProbe(nodeId, amountMsat).map {
                ProbeDispatch(paymentIds = it)
            }
        }

    suspend fun waitForProbeOutcome(
        paymentIds: Set<PaymentId>,
        timeout: Duration = PROBE_TIMEOUT,
    ): Result<ProbeOutcome> = withContext(bgDispatcher) {
        if (paymentIds.isEmpty()) {
            return@withContext Result.failure(ProbeError.NoProbeHandles())
        }

        val trackedIds = paymentIds.toSet()
        val outcome = withTimeoutOrNull(timeout) {
            val pending = trackedIds.toMutableSet()
            var lastFailure: ProbeOutcome.Failure? = null

            probeOutcomeSignal
                .onSubscription {
                    trackedIds.forEach { id ->
                        probeOutcomeCache[id]?.let { emit(it) }
                    }
                }
                .filter { it.paymentId in trackedIds }
                .mapNotNull { probeOutcome ->
                    if (!pending.remove(probeOutcome.paymentId)) return@mapNotNull null

                    probeOutcomeCache.remove(probeOutcome.paymentId)
                    when (probeOutcome) {
                        is ProbeOutcome.Success -> probeOutcome
                        is ProbeOutcome.Failure -> {
                            lastFailure = probeOutcome
                            if (pending.isEmpty()) lastFailure else null
                        }
                    }
                }
                .first()
        }

        trackedIds.forEach { probeOutcomeCache.remove(it) }

        outcome?.let { Result.success(it) }
            ?: Result.failure(ProbeError.TimedOut())
    }

    fun probeReadiness(): ProbeReadiness {
        val state = _lightningState.value
        val graph = lightningService.getNetworkGraphInfo()
        return ProbeReadiness(
            nodeRunning = state.nodeLifecycleState.isRunning(),
            nodeId = state.nodeId.takeIf { it.isNotBlank() },
            lifecycle = state.nodeLifecycleState.toString(),
            peers = state.peers.size,
            connectedPeers = state.peers.count { it.isConnected },
            channels = state.channels.size,
            readyChannels = state.channels.count { it.isChannelReady },
            usableChannels = state.channels.count { it.isUsable },
            outboundCapacitySats = state.channels.totalNextOutboundHtlcLimitSats(),
            graphNodeCount = graph?.nodeCount,
            graphChannelCount = graph?.channelCount,
            latestRgsSyncTimestamp = graph?.latestRgsSyncTimestamp,
            latestPathfindingScoresSyncTimestamp = state.nodeStatus?.latestPathfindingScoresSyncTimestamp,
            syncHealthy = state.isSyncHealthy,
        )
    }

    /**
     * Returns the device epoch seconds captured after the VSS deletes and before the node restart,
     * so callers can require any scores sync timestamp to be strictly newer to prove a post-reset download.
     */
    @OptIn(ExperimentalTime::class)
    suspend fun resetPathfindingScores(walletIndex: Int = 0): Result<Long> = vssClients.withWallet {
        withContext(bgDispatcher) {
            Logger.info("Resetting pathfinding scores", context = TAG)

            waitForNodeToStop().onFailure { return@withContext Result.failure(it) }
            stop().onFailure {
                Logger.error("Failed to stop node during pathfinding scores reset", it, context = TAG)
                return@withContext Result.failure(it)
            }

            runSuspendCatching {
                val lifecycleState = _lightningState.value.nodeLifecycleState
                check(lifecycleState == NodeLifecycleState.Stopped) {
                    "Node lifecycle changed to '$lifecycleState' during pathfinding scores reset"
                }
                // Gate the destructive VSS deletes on the previous node's release, so the old node cannot
                // re-persist scores over the delete while it is still draining.
                lightningService.awaitNodeRelease()
                vssBackupClientLdk.deleteObjects(
                    listOf(VSS_KEY_SCORER, VSS_KEY_EXTERNAL_SCORES_CACHE),
                    walletIndex,
                ).getOrThrow()
            }.onFailure {
                Logger.error("Failed to delete pathfinding scores from VSS", it, context = TAG)
                start(walletIndex = walletIndex, shouldRetry = false, shouldValidateGraph = false)
                    .onFailure { startError ->
                        Logger.error(
                            "Failed to restart node after pathfinding scores reset failure",
                            startError,
                            context = TAG,
                        )
                    }
                return@withContext Result.failure(it)
            }

            val resetAtSecs = nowMillis() / 1000

            start(walletIndex = walletIndex, shouldRetry = false, shouldValidateGraph = false)
                .map { resetAtSecs }
                .onSuccess {
                    Logger.info("Pathfinding scores reset at '$resetAtSecs'", context = TAG)
                }
        }
    }

    suspend fun resetPaymentRoutingCachesAndWait(walletIndex: Int = 0): Result<Unit> = vssClients.withWallet {
        withContext(bgDispatcher) {
            val refreshStartedAtMs = nowMillis()
            val refreshStartedAtSecs = (refreshStartedAtMs / 1000).toULong()
            val requiresRgsRefresh = Env.network != Network.REGTEST &&
                !settingsStore.data.first().rgsServerUrl.isNullOrEmpty()
            val requiresScorerRefresh = Env.ldkScorerUrl != null
            val resetErrors = mutableListOf<Throwable>()

            Logger.info(
                "Started payment routing refresh rgs='$requiresRgsRefresh' scorer='$requiresScorerRefresh'",
                context = TAG,
            )

            val resetResult = withContext(NonCancellable) reset@{
                stop().onFailure {
                    start(
                        walletIndex = walletIndex,
                        shouldRetry = false,
                        shouldValidateGraph = false,
                    ).onFailure { startError ->
                        Logger.error(
                            "Failed to restart node after payment routing refresh stop failure",
                            startError,
                            context = TAG,
                        )
                    }
                    return@reset Result.failure(it)
                }

                clearNetworkGraph(walletIndex).onFailure {
                    resetErrors.add(it)
                }

                resetPathfindingScores(walletIndex).onFailure {
                    resetErrors.add(it)
                }

                resetErrors.firstOrNull()?.let {
                    Result.failure(it)
                } ?: Result.success(Unit)
            }
            resetResult.onFailure {
                return@withContext Result.failure(it)
            }

            val result = waitForPaymentRoutingDataRefresh(
                walletIndex = walletIndex,
                refreshStartedAtMs = refreshStartedAtMs,
                refreshStartedAtSecs = refreshStartedAtSecs,
                requiresRgsRefresh = requiresRgsRefresh,
                requiresScorerRefresh = requiresScorerRefresh,
            )
            result.onSuccess {
                Logger.info(
                    "Finished payment routing refresh elapsedMs='${nowMillis() - refreshStartedAtMs}'",
                    context = TAG,
                )
            }
        }
    }

    private suspend fun waitForPaymentRoutingDataRefresh(
        walletIndex: Int,
        refreshStartedAtMs: Long,
        refreshStartedAtSecs: ULong,
        requiresRgsRefresh: Boolean,
        requiresScorerRefresh: Boolean,
    ): Result<Unit> = withContext(bgDispatcher) {
        if (!requiresRgsRefresh && !requiresScorerRefresh) {
            Logger.info(
                "Skipped payment routing refresh wait because no routing sources are required",
                context = TAG,
            )
            return@withContext Result.success(Unit)
        }

        var lastStatus: PaymentRoutingRefreshStatus? = null
        val refreshed = withTimeoutOrNull(PAYMENT_ROUTING_REFRESH_TIMEOUT) {
            while (isActive) {
                syncState()
                val status = _lightningState.value.paymentRoutingRefreshStatus(
                    graphCacheModificationDate = lightningService.networkGraphCacheModificationDate(walletIndex),
                    networkGraphInfo = lightningService.getNetworkGraphInfo(),
                    refreshStartedAtSecs = refreshStartedAtSecs,
                    requiresRgsRefresh = requiresRgsRefresh,
                    requiresScorerRefresh = requiresScorerRefresh,
                )
                lastStatus = status
                if (status.isFresh) {
                    return@withTimeoutOrNull true
                }
                delay(PAYMENT_ROUTING_REFRESH_POLL_DELAY)
            }
            false
        } == true

        if (refreshed) {
            Result.success(Unit)
        } else {
            Logger.warn(
                "Timed out payment routing refresh elapsedMs='${nowMillis() - refreshStartedAtMs}' " +
                    lastStatus?.toLogFields().orEmpty(),
                context = TAG,
            )
            Result.failure(PaymentRoutingRefreshTimeoutError())
        }
    }
    // endregion

    suspend fun restartNode(
        walletIndex: Int = 0,
        shouldCancelPendingStop: Boolean = true,
        stopRequestsSeen: Long? = null,
    ): Result<Unit> = vssClients.withWallet {
        withContext(bgDispatcher) {
            whileStartPending {
                Logger.info("Restarting node", context = TAG)
                var stopRequests: Long? = null
                val stopResult = if (shouldCancelPendingStop) {
                    stop()
                } else {
                    // Outside a server change, so none can begin between this reading and the stop it counts.
                    configChangeMutex.withLock {
                        // A stop since the caller's reading wins before this restart stops anything: the node may be
                        // one a server change started since.
                        if (stopRequestsSeen != null && stopRequestCount.get() != stopRequestsSeen) {
                            Logger.info("Skipped restart because a stop was requested", context = TAG)
                            return@withContext Result.failure(NodeStartYieldedToStopError(null))
                        }
                        // One more than the reading is this restart's own stop; any other count means another was
                        // requested. The caller's reading is kept, so a stop right after the check above is seen too.
                        stopRequests = (stopRequestsSeen ?: stopRequestCount.get()) + 1
                        stop()
                    }
                }
                stopResult.onFailure {
                    Logger.error("Failed to stop node during restart", it, context = TAG)
                    return@withContext Result.failure(it)
                }
                startNode(
                    walletIndex = walletIndex,
                    shouldCancelPendingStop = shouldCancelPendingStop,
                    stopRequestsSeen = stopRequests,
                    yieldsToPendingStop = !shouldCancelPendingStop,
                ).onFailure {
                    if (it is NodeStartYieldedToStopError) {
                        Logger.info("Deferred node restart to a requested stop", context = TAG)
                    } else {
                        Logger.error("Failed to start node during restart", it, context = TAG)
                    }
                    return@withContext Result.failure(it)
                }.onSuccess {
                    Logger.info("Node restarted successfully", context = TAG)
                }
            }
        }
    }

    private fun SettingsData.nodeAddressTypes(): NodeAddressTypes {
        val primary = selectedAddressType.toAddressType() ?: AddressType.P2WPKH
        val monitored = addressTypesToMonitor.mapNotNull { it.toAddressType() }
        return NodeAddressTypes(primary, (monitored + primary + AddressType.P2WPKH).toSet())
    }

    private data class NodeAddressTypes(val primary: AddressType, val monitored: Set<AddressType>)

    companion object {
        private const val TAG = "LightningRepo"
        private val NOTHING_TO_SEND = OnchainSendAllQuote(0uL, 0uL, leftOutInputs = 0u, leftOutSats = 0uL)
        private const val LENGTH_CHANNEL_ID_PREVIEW = 10
        private const val VSS_KEY_NETWORK_GRAPH = "network_graph"
        private const val VSS_KEY_SCORER = "scorer"
        private const val VSS_KEY_SCHEMA_VERSION = "vss_schema_version"
        private const val VSS_SCHEMA_VERSION_V1: Byte = 1
        private const val VSS_KEY_EXTERNAL_SCORES_CACHE = "external_pathfinding_scores_cache"
        private const val MS_SYNC_LOOP_DEBOUNCE = 500L
        private const val SYNC_RETRY_DELAY_MS = 15_000L
        private const val MSATS_PER_SAT = 1_000uL

        /** Starts while a stopped node's VSS writes keep the store busy; each build waits up to 60 s. */
        private const val BUSY_STORE_START_ATTEMPTS = 5

        /** LDK's default routing fee limit is 1% of the amount, this divisor, plus [DEFAULT_ROUTING_FEE_BASE_MSAT]. */
        private const val DEFAULT_ROUTING_FEE_DIVISOR = 100uL

        /** The flat 50 sats in LDK's default routing fee limit. */
        private const val DEFAULT_ROUTING_FEE_BASE_MSAT = 50_000uL

        /** Inbound the node's ready channels need before an amountless contact endpoint goes to the node, not Spark. */
        private const val AMOUNTLESS_NODE_INBOUND_SATS = 1_000_000uL

        /** Sats a Max Lightning send keeps beyond its estimated routing fee, as routes can price slightly higher. */
        private const val MAX_SEND_FEE_BUFFER_SATS = 2uL
        private val BACKGROUND_STOP_DELAY = 5.seconds

        /** Wait before a failed start is tried again. */
        private val START_RETRY_DELAY = 2.seconds

        /** The most a start waits for the one-time deletion of the routing data earlier versions stored. */
        private val LEGACY_ROUTING_DATA_CLEANUP_TIMEOUT = 5.seconds
        private val LEGACY_ROUTING_DATA_CONNECTIVITY_WAIT = 1.seconds
        private const val LEGACY_ROUTING_DATA_CLEANUP_MAX_ATTEMPTS = 3
        private const val NO_WIPE_COUNT = -1L
        private val CHANNELS_USABLE_TIMEOUT = 15.seconds

        private val CHANNELS_USABLE_POLL_DELAY = 1.seconds
        private val NO_USABLE_CHANNELS_FEEDBACK_DELAY = 2_500.milliseconds

        /** Max time an operation waits for a starting node to run. */
        private val NODE_RUN_WAIT_TIMEOUT = 1.minutes

        /** How long taking an address type away waits for a node that starts. */
        private val NODE_START_LIMIT = 30.seconds

        /** How often the review of a higher fee looks whether its send can still be submitted. */
        private val REVIEW_POLL_DELAY = 500.milliseconds
        private val NODE_LISTING_POLL_DELAY = 500.milliseconds

        /** Max time to wait for a starting node before its id is treated as unavailable. */
        private val NODE_ID_WAIT_TIMEOUT = 15.seconds

        val SEND_LN_TIMEOUT = 10.seconds
        private val PROBE_TIMEOUT = 60.seconds
        private val PAYMENT_ROUTING_REFRESH_TIMEOUT = 20.seconds
        private val PAYMENT_ROUTING_REFRESH_POLL_DELAY = 500.milliseconds
    }
}

private fun LightningState.paymentRoutingRefreshStatus(
    graphCacheModificationDate: Long?,
    networkGraphInfo: NetworkGraphInfo?,
    refreshStartedAtSecs: ULong,
    requiresRgsRefresh: Boolean,
    requiresScorerRefresh: Boolean,
): PaymentRoutingRefreshStatus {
    val status = nodeStatus
    val nodeRunning = nodeLifecycleState.isRunning()
    val graphNodeCount = networkGraphInfo?.nodeCount
    val graphChannelCount = networkGraphInfo?.channelCount
    val hasInMemoryGraph = (graphNodeCount ?: 0) > 0 && (graphChannelCount ?: 0) > 0

    val hasFreshRgs = !requiresRgsRefresh ||
        graphCacheModificationDate != null && (graphCacheModificationDate / 1000).toULong() >= refreshStartedAtSecs ||
        hasInMemoryGraph

    val latestScoresTimestamp = status?.latestPathfindingScoresSyncTimestamp
    val hasFreshScores = !requiresScorerRefresh ||
        latestScoresTimestamp != null && latestScoresTimestamp >= refreshStartedAtSecs

    return PaymentRoutingRefreshStatus(
        nodeRunning = nodeRunning,
        graphFresh = hasFreshRgs,
        scorerFresh = hasFreshScores,
        graphCacheModificationDate = graphCacheModificationDate,
        graphNodeCount = graphNodeCount,
        graphChannelCount = graphChannelCount,
        latestPathfindingScoresSyncTimestamp = latestScoresTimestamp,
        refreshStartedAtSecs = refreshStartedAtSecs,
    )
}

private data class PaymentRoutingRefreshStatus(
    val nodeRunning: Boolean,
    val graphFresh: Boolean,
    val scorerFresh: Boolean,
    val graphCacheModificationDate: Long?,
    val graphNodeCount: Int?,
    val graphChannelCount: Int?,
    val latestPathfindingScoresSyncTimestamp: ULong?,
    val refreshStartedAtSecs: ULong,
) {
    val isFresh: Boolean = nodeRunning && graphFresh && scorerFresh

    fun toLogFields(): String {
        return "nodeRunning='$nodeRunning' graphFresh='$graphFresh' scorerFresh='$scorerFresh' " +
            "graphMtime='${graphCacheModificationDate ?: "-"}' " +
            "graphMtimeSecs='${graphCacheModificationDate?.let { it / 1000 } ?: "-"}' " +
            "graphNodes='${graphNodeCount ?: "-"}' " +
            "graphChannels='${graphChannelCount ?: "-"}' " +
            "scorerTs='${latestPathfindingScoresSyncTimestamp ?: "-"}' " +
            "refreshStartedAtSecs='$refreshStartedAtSecs'"
    }
}

class RecoveryModeError : AppError("App in recovery mode, skipping node start")

class AddressTypeInOpenPaymentError : AppError("An unconfirmed payment uses coins of this address type")
class AddressTypeChangeRunningError : AppError("Address type change already in progress")

class WalletReplacedError : AppError("The wallet was replaced while its address types were changed")

class WipeInProgressError : AppError("Wallet wipe in progress, refusing node start")
class NodeSetupError : AppError("Unknown node setup error")
class NodeStopTimeoutError : AppError("Timeout waiting for node to stop")
class NodeStartYieldedToStopError(cause: Throwable?) :
    AppError("Node start retry skipped because a stop was requested", cause)

class NodeConfigNotAppliedError : AppError("Node already running, requested config was not applied")
class NodeRunTimeoutError(opName: String) : AppError("Timeout waiting for node to run and execute: '$opName'")
class NodeNotRunningError(opName: String, state: NodeLifecycleState) :
    AppError("Cannot execute '$opName': node is '$state' and not starting")
class GetPaymentsError : AppError("It wasn't possible get the payments")
class NodeStillStartingError : AppError("The node is still starting, nothing was changed")
class OnchainHistoryNotCompleteError : AppError("The wallet's history is not complete yet")
class PaymentAbortedBeforeSend : AppError("Payment aborted before send")
class LnurlPayInvoiceMismatchError : AppError("The invoice did not match the requested payment. Payment cancelled.")
class PaymentRoutingRefreshTimeoutError : AppError("Timeout waiting for payment routing data refresh")

typealias NodeEventHandler = suspend (NodeEvent) -> Unit

data class NodeEventUpdate(
    val event: NodeEvent,
    val settledReceiveInvoice: SettledReceiveInvoice? = null,
)

data class SettledReceiveInvoice(
    val bolt11: String,
)

sealed class ProbeError(message: String) : AppError(message) {
    class NoProbeHandles : ProbeError("No probe handles returned")
    class TimedOut : ProbeError("Probe timed out")
}

private fun Throwable.toLnurlPayInvoiceError(): Throwable {
    val lnurlPayValidationError = generateSequence(this) { it.cause }
        .firstOrNull { it.isLnurlPayValidationError() }

    return if (lnurlPayValidationError != null) LnurlPayInvoiceMismatchError() else this
}

private fun Throwable.isLnurlPayValidationError(): Boolean = when (this) {
    is LnurlException.InvalidAmount,
    is LnurlException.AmountMismatch -> true

    else -> false
}

@Stable
data class LightningState(
    val nodeId: String = "",
    val nodeStatus: NodeStatus? = null,
    val nodeLifecycleState: NodeLifecycleState = NodeLifecycleState.Stopped,
    val peers: ImmutableList<PeerDetails> = persistentListOf(),
    val channels: ImmutableList<ChannelDetails> = persistentListOf(),
    val isSyncingWallet: Boolean = false,

    /** Whether the node, built already, is starting: this is when it first connects to Electrum. */
    val isConnectingChainSource: Boolean = false,

    /** Whether the last start of a built node reached Electrum, kept while the node stops and is built again. */
    val hasChainSourceConnected: Boolean = false,
    val lastSyncError: Throwable? = null,
    val lastSuccessfulSyncAt: Long? = null,

    /** Whether a start of the node waits for the wallet to open, or to try again. Nothing is created or restored. */
    val isOpeningForStart: Boolean = false,
) {
    /** Whether a wallet is being created or restored, which has a screen of its own. */
    val isSettingUpWallet: Boolean
        get() = nodeLifecycleState is NodeLifecycleState.Initializing && !isOpeningForStart

    fun block(): BestBlock? = nodeStatus?.currentBestBlock

    /**
     * Returns true if the node has synced successfully at least once and the last sync didn't fail.
     * This is used to determine if critical operations like sending should be allowed.
     */
    val isSyncHealthy: Boolean
        get() = lastSyncError == null && lastSuccessfulSyncAt != null
}

data class ProbeDispatch(
    val paymentIds: Set<PaymentId>,
)

data class ProbeReadiness(
    val nodeRunning: Boolean,
    val nodeId: String?,
    val lifecycle: String,
    val peers: Int,
    val connectedPeers: Int,
    val channels: Int,
    val readyChannels: Int,
    val usableChannels: Int,
    val outboundCapacitySats: ULong,
    val graphNodeCount: Int?,
    val graphChannelCount: Int?,
    val latestRgsSyncTimestamp: ULong?,
    val latestPathfindingScoresSyncTimestamp: ULong?,
    val syncHealthy: Boolean,
) {
    val ready: Boolean
        get() = nodeRunning &&
            connectedPeers > 0 &&
            usableChannels > 0 &&
            outboundCapacitySats > 0u &&
            (graphChannelCount ?: 0) > 0 &&
            syncHealthy
}

sealed interface ProbeOutcome {
    val paymentId: PaymentId
    val paymentHash: PaymentHash

    data class Success(
        override val paymentId: PaymentId,
        override val paymentHash: PaymentHash,
        val routeFeeMsat: ULong?,
    ) : ProbeOutcome

    data class Failure(
        override val paymentId: PaymentId,
        override val paymentHash: PaymentHash,
        val shortChannelId: String?,
        val routeFeeMsat: ULong?,
    ) : ProbeOutcome
}

/** The Lightning rail a send went out on. */
enum class LightningRail { Ldk, Spark }

/** A pending or paid send of an invoice on one rail, which a retry routed to the other must not repeat. */
sealed interface EarlierSend {
    val paymentHash: String

    data class Pending(override val paymentHash: String) : EarlierSend

    data class Paid(override val paymentHash: String) : EarlierSend
}

/** Spark invoices hold whole sats, so an exact msat amount the channels can't receive has nowhere to go. */
class SubSatAmountUnsupportedError(amountMsats: ULong) :
    AppError("Spark can only receive whole sats, not '$amountMsats' msat, and the channels can't receive it")

private enum class LegacyRoutingDataVssResult { Deleted, UnsupportedSchema, Failed }

private fun Throwable?.isKvStoreSetupFailure() =
    generateSequence(this) { it.cause }.any { (it as? LdkError)?.isKvStoreSetupFailed == true }
