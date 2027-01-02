package to.bitkit.repositories

import androidx.compose.runtime.Stable
import com.synonym.bitkitcore.AddressType
import com.synonym.bitkitcore.ClosedChannelDetails
import com.synonym.bitkitcore.FeeRates
import com.synonym.bitkitcore.LightningInvoice
import com.synonym.bitkitcore.LnurlException
import com.synonym.bitkitcore.LnurlPayData
import com.synonym.bitkitcore.PreActivityMetadata
import com.synonym.bitkitcore.Scanner
import com.synonym.bitkitcore.createChannelRequestUrl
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
import kotlinx.coroutines.cancelAndJoin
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
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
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
import org.lightningdevkit.ldknode.ChannelConfig
import org.lightningdevkit.ldknode.ChannelDataMigration
import org.lightningdevkit.ldknode.ChannelDetails
import org.lightningdevkit.ldknode.ClosureReason
import org.lightningdevkit.ldknode.CoinSelectionAlgorithm
import org.lightningdevkit.ldknode.ConfirmationStatus
import org.lightningdevkit.ldknode.Event
import org.lightningdevkit.ldknode.Network
import org.lightningdevkit.ldknode.NodeException
import org.lightningdevkit.ldknode.NodeStatus
import org.lightningdevkit.ldknode.OutPoint
import org.lightningdevkit.ldknode.PaymentDetails
import org.lightningdevkit.ldknode.PaymentDirection
import org.lightningdevkit.ldknode.PaymentHash
import org.lightningdevkit.ldknode.PaymentId
import org.lightningdevkit.ldknode.PaymentKind
import org.lightningdevkit.ldknode.PaymentStatus
import org.lightningdevkit.ldknode.PeerDetails
import org.lightningdevkit.ldknode.SpendableUtxo
import org.lightningdevkit.ldknode.Txid
import to.bitkit.async.appScope
import to.bitkit.data.AppCacheData
import to.bitkit.data.CacheStore
import to.bitkit.data.ListedLdkSends
import to.bitkit.data.ProfileRemovalStore
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.backup.VssBackupClientLdk
import to.bitkit.data.backup.VssClientCoordinator
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.WalletBackupRestorePendingError
import to.bitkit.data.keychain.isWipePendingOrUnreadable
import to.bitkit.data.keychain.requireWalletRestoreComplete
import to.bitkit.di.BgDispatcher
import to.bitkit.env.Defaults
import to.bitkit.env.Env
import to.bitkit.ext.awaitsUsable
import to.bitkit.ext.calculateRemoteBalance
import to.bitkit.ext.getSatsPerVByteFor
import to.bitkit.ext.nowMillis
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.totalNextOutboundHtlcLimitSats
import to.bitkit.models.CoinSelectionPreference
import to.bitkit.models.DEFAULT_ADDRESS_TYPE_STRING
import to.bitkit.models.ElectrumServer
import to.bitkit.models.NATIVE_WITNESS_TYPES
import to.bitkit.models.NodeLifecycleState
import to.bitkit.models.OpenChannelResult
import to.bitkit.models.ReceiveLiquidityDecision
import to.bitkit.models.TransactionSpeed
import to.bitkit.models.WalletScope
import to.bitkit.models.msatFloorOf
import to.bitkit.models.safe
import to.bitkit.models.satsToMsat
import to.bitkit.models.toAddressType
import to.bitkit.models.toCoinSelectAlgorithm
import to.bitkit.models.toCoreNetwork
import to.bitkit.models.toSettingsString
import to.bitkit.services.AddressDerivationInfo
import to.bitkit.services.CoreService
import to.bitkit.services.ElectrumProbeService
import to.bitkit.services.FetchedFeeRates
import to.bitkit.services.LightningService
import to.bitkit.services.LnurlChannelResponse
import to.bitkit.services.LnurlService
import to.bitkit.services.LnurlWithdrawResponse
import to.bitkit.services.NetworkGraphInfo
import to.bitkit.services.NodeEventHandler
import to.bitkit.services.SparkError
import to.bitkit.utils.AppError
import to.bitkit.utils.LdkError
import to.bitkit.utils.Logger
import to.bitkit.utils.ServiceError
import to.bitkit.utils.UrlValidator
import to.bitkit.utils.asNodeException
import to.bitkit.utils.isStoppedAtSubmission
import java.io.File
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
    private val watchOnlyAccountsWork: WatchOnlyAccountsWork,
    private val nodeStopWork: NodeStopWork,
    private val addressReservationRepo: Provider<PrivatePaykitAddressReservationRepo>,
) : OnchainReleasing {
    private val _lightningState = MutableStateFlow(LightningState())
    val lightningState = _lightningState.asStateFlow()

    private val _monitoredTypesVersion = MutableStateFlow(0L)

    /** Moves on each time the running node was told to watch other address types. */
    val monitoredTypesVersion = _monitoredTypesVersion.asStateFlow()

    private val _nodeEventUpdates = MutableSharedFlow<NodeEventUpdate>(extraBufferCapacity = 64)
    val nodeEventUpdates = _nodeEventUpdates.asSharedFlow()
    val nodeEvents = nodeEventUpdates.map { it.event }

    /** Whether Spark is connected and can send and receive Lightning payments. */
    val isSparkReady: Flow<Boolean> get() = sparkRepo.state.map { it.isReady }.distinctUntilChanged()

    /** Counts Spark's syncs, beginning with the first since it connected, which completes its payment list. */
    val sparkSyncs: Flow<Long>
        get() = sparkRepo.state.map { it.hasSynced }.distinctUntilChanged()
            .combine(sparkRepo.syncs) { hasSynced, syncs -> syncs.takeIf { hasSynced } }
            .filterNotNull()

    /** How each journaled Spark contact withdrawal closed. */
    val sparkWithdrawalSettlements: Flow<SparkWithdrawalSettlement> get() = sparkRepo.withdrawalSettlements

    private val scope = appScope(bgDispatcher, TAG)

    private val _eventHandlers = ConcurrentHashMap.newKeySet<NodeEventHandler>()
    private val _isRecoveryMode = MutableStateFlow(false)
    val isRecoveryMode = _isRecoveryMode.asStateFlow()

    private val _lastKnownChannels = MutableStateFlow<ImmutableList<ChannelDetails>>(persistentListOf())

    /** Channels from the last read of a running node, kept while the node stops and restarts. */
    val lastKnownChannels = _lastKnownChannels.asStateFlow()

    /** How many channels the running node listed last, null until it did and after a wipe. */
    private val listedChannelCount = MutableStateFlow<ListedChannelCount?>(null)

    /** Whether channels were listed in the current running node instance, cleared on stop, restart, wipe, or null. */
    @Volatile
    private var channelsListedInRun = false

    /** The cache as read last, null until the first read, for what can't wait for one, as [canPayWithSparkAlone]. */
    private val cached = MutableStateFlow<AppCacheData?>(null)

    @Volatile
    private var isWiping = false

    /** The rail each Lightning send last went out on, by payment hash, so a retry settles only from its own rail. */
    private val sendRails = ConcurrentHashMap<String, LightningRail>()

    /**
     * Node sends under way, counted by send key, so a listing that shows only an earlier failed attempt doesn't drop
     * its hash while any send of the invoice is still under way.
     */
    private val ldkSendsInFlight = ConcurrentHashMap<String, Int>()

    /** Counts [ldkSendsInFlight] that ended, to wake who waits for one. */
    private val ldkSendEnds = MutableStateFlow(0L)

    /** Counts node sends recorded, so a listing drops a failed hash only when it was recorded before the listing. */
    private val ldkSendRecords = AtomicLong()
    private val ldkSendRecordedAt = ConcurrentHashMap<String, Long>()

    /** Held while the node's payments are listed and its sends kept from them, so an older list never comes last. */
    private val ldkSendListingMutex = Mutex()

    /** The invoices an admitted send holds on either rail, by send key, guarded by itself. */
    private val admittedSends = HashSet<String>()

    private val lastKnownNodeId = MutableStateFlow<String?>(null)

    private val channelCache = ConcurrentHashMap<String, ChannelDetails>()
    private val probeOutcomeCache = ConcurrentHashMap<PaymentId, ProbeOutcome>()
    private val probeOutcomeSignal = MutableSharedFlow<ProbeOutcome>(extraBufferCapacity = 64)

    private val syncMutex = Mutex()
    private val _syncRuns = MutableStateFlow(SyncRuns())

    /** Tells whether a sync that began after something succeeded since, whoever asked for it. */
    val syncRuns = _syncRuns.asStateFlow()
    private val syncPending = AtomicBoolean(false)
    private val syncRetryJob = AtomicReference<Job?>(null)
    private val ordinaryFollowupRetryJob = AtomicReference<Job?>(null)

    // The prepared send held while its higher mining fee is reviewed, released before its node stops.
    private val reviewedPreparedSend = AtomicReference<PreparedOnchainSend?>(null)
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
    private val refreshFailureLogged = AtomicBoolean(false)
    private val startedChannels = AtomicReference<Job?>()

    init {
        observeConnectivityForSyncRetry()
        scope.launch { sparkRepo.nodeEvents.collect { onSparkEvent(it) } }
        scope.launch { listedChannelCount.filterNotNull().collect { keepChannelCount(it) } }
        scope.launch { lastKnownNodeId.filterNotNull().collect { keepNodeId(it) } }
        scope.launch { cacheStore.data.collect { data -> cached.update { data } } }
    }

    private suspend fun keepChannelCount(listed: ListedChannelCount) {
        runSuspendCatching { cacheStore.setKnownChannelCount(listed.count) { listedChannelCount.value === listed } }
            .onFailure { Logger.warn("Failed to keep the number of channels '${listed.count}'", it, context = TAG) }
    }

    /** Keeps [nodeId] for later launches, unless the wallet is wiped before it is written. */
    private suspend fun keepNodeId(nodeId: String) {
        runSuspendCatching { cacheStore.setNodeId(nodeId) { lastKnownNodeId.value == nodeId } }
            .onFailure { Logger.warn("Failed to keep the node id", it, context = TAG) }
    }

    /** The number of channels in one listing. No two are equal, so a count that failed to be kept comes again. */
    private class ListedChannelCount(val count: Int)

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
                sync().onSuccess {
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
        customRgsServerUrl: String? = null,
        channelMigration: ChannelDataMigration? = null,
    ) = withContext(bgDispatcher) {
        runSuspendCatching {
            lightningService.setup(
                walletIndex,
                customServerUrl,
                customRgsServerUrl,
                channelMigration,
            )
        }.onFailure {
            Logger.error("Node setup error", it, context = TAG)
        }
    }

    suspend fun start(
        walletIndex: Int = 0,
        timeout: Duration? = null,
        shouldRetry: Boolean = true,
        customServerUrl: String? = null,
        customRgsServerUrl: String? = null,
        eventHandler: NodeEventHandler? = null,
        channelMigration: ChannelDataMigration? = null,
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
            customRgsServerUrl = customRgsServerUrl,
            eventHandler = eventHandler,
            channelMigration = channelMigration,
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
        customRgsServerUrl: String? = null,
        eventHandler: NodeEventHandler? = null,
        channelMigration: ChannelDataMigration? = null,
        shouldValidateGraph: Boolean = true,
        shouldCancelPendingStop: Boolean = true,
        stopRequestsSeen: Long? = null,
        yieldsToPendingStop: Boolean = false,
    ): Result<Unit> = vssClients.withWallet {
        withContext(bgDispatcher) {
            if (_isRecoveryMode.value) {
                return@withContext Result.failure(RecoveryModeError())
            }

            if (shouldCancelPendingStop) cancelPendingStop()
            val stopRequestsAtStart = stopRequestsSeen ?: stopRequestCount.get()
            val isConfigChange = customServerUrl != null || customRgsServerUrl != null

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
                    startSpark(walletIndex)
                    dropStoppedNode()
                    initialLifecycleState = _lightningState.value.nodeLifecycleState
                    existingNodeStartResult(
                        initialLifecycleState,
                        channelMigration,
                        customServerUrl,
                        customRgsServerUrl,
                    )?.let { return@withLock it }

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
                            val setupResult =
                                setup(walletIndex, customServerUrl, customRgsServerUrl, channelMigration)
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
                        try {
                            lightningService.start(timeout, ::onEvent)
                            reachedChainSourceUrl = chainSourceUrl
                            _lightningState.update { it.copy(hasChainSourceConnected = true) }
                        } finally {
                            _lightningState.update { it.copy(isConnectingChainSource = false) }
                        }

                        channelsListedInRun = false
                        _lightningState.update { it.copy(nodeLifecycleState = NodeLifecycleState.Running) }
                        // Queued as soon as the node runs, so no later step that fails or is cancelled leaves the
                        // accounts unloaded.
                        queueWatchOnlyAccountsLoad()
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

                        followStartedChannels()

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
                return@withContext startNode(
                    walletIndex = walletIndex,
                    timeout = timeout,
                    shouldRetry = false,
                    customServerUrl = customServerUrl,
                    customRgsServerUrl = customRgsServerUrl,
                    channelMigration = channelMigration,
                    shouldValidateGraph = isGraphValidated,
                    shouldCancelPendingStop = false,
                    // A stop that ran during the wait wins too, also one that was not deferred.
                    stopRequestsSeen = stopRequestsAtStart,
                    yieldsToPendingStop = true,
                )
            }

            // Restart after graph reset OUTSIDE the mutex to avoid deadlock
            if (shouldRestartForGraphReset) {
                return@withContext startNode(
                    walletIndex = walletIndex,
                    timeout = timeout,
                    shouldRetry = shouldRetry,
                    customServerUrl = customServerUrl,
                    customRgsServerUrl = customRgsServerUrl,
                    eventHandler = eventHandler,
                    channelMigration = channelMigration,
                    shouldValidateGraph = false, // Prevent infinite loop
                    shouldCancelPendingStop = shouldCancelPendingStop,
                    stopRequestsSeen = stopRequestsAtStart,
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
        if (refusal is NodeStartYieldedToStopError && isWalletAvailable()) startSpark(walletIndex)
        return Result.failure(refusal)
    }

    private fun startSpark(walletIndex: Int) {
        // Before the node counts as starting, as [isShortWithSparkAlone] goes by what Spark read until then.
        sparkRepo.expectSync()
        scope.launch { sparkRepo.start(walletIndex) }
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
        _lightningState.update {
            it.copy(nodeLifecycleState = NodeLifecycleState.Running, hasChainSourceConnected = true)
        }
        queueWatchOnlyAccountsLoad()
        scheduleOrdinaryFollowupRetry()
        // The start that ran it can have been cut short before it read them.
        refreshChannelsAndPeers()
        followStartedChannels()
        return lightningService.startEventListener(::onEvent).onFailure {
            Logger.warn("Failed to start event listener", it, context = TAG)
        }
    }

    /** Queues the load of the Paykit Server accounts, which the node is built without, when the wallet tracks any. */
    private suspend fun queueWatchOnlyAccountsLoad() {
        // On a failed read the worker is queued anyway; it does nothing when no account is tracked.
        val hasTracked = runSuspendCatching { lightningService.hasTrackedWatchOnlyAccounts() }
            .onFailure { Logger.warn("Failed to read tracked Paykit Server accounts", it, context = TAG) }
            .getOrDefault(true)
        if (hasTracked) watchOnlyAccountsWork.schedule()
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
        channelMigration: ChannelDataMigration?,
        customServerUrl: String?,
        customRgsServerUrl: String?,
    ): Result<Unit>? {
        // A successful migration start acknowledges receipt of the only local channel files.
        if (channelMigration != null && (lifecycleState.isRunningOrStarting() || lightningService.node != null)) {
            return Result.failure(ChannelMigrationNotAppliedError())
        }
        if (!lifecycleState.isRunningOrStarting()) return null
        if (customServerUrl != null || customRgsServerUrl != null) {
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
        if (event is Event.PaymentFailed) event.paymentHash?.let { keepFailedNodeSend(it) }
        if (event is Event.PaymentFailed && isOfEarlierAttempt(event)) {
            Logger.info("Skipped node failure of '${event.paymentHash}', it was tried again", context = TAG)
            return
        }
        val observedTxid = when (event) {
            is Event.OnchainTransactionReceived -> event.txid
            is Event.OnchainTransactionConfirmed -> event.txid
            else -> null
        }
        if (observedTxid != null) {
            runSuspendCatching {
                val observed = onchainSendAttemptStore.observeExactTransaction(
                    observedTxid,
                    isConfirmed = event is Event.OnchainTransactionConfirmed,
                )
                val attempt = observed ?: onchainSendAttemptStore.current()
                if (attempt != null && attempt.txid.equals(observedTxid, ignoreCase = true) &&
                    attempt.hasPositiveEvidence && !attempt.localFollowupComplete
                ) {
                    finishOnchainSendLocally(attempt)
                    onchainSendAttemptStore.markLocalFollowupComplete(attempt.attemptId, attempt.walletIndex)
                }
            }
                .onFailure {
                    Logger.warn("Failed to record exact on-chain transaction observation", it, context = TAG)
                    scheduleOrdinaryFollowupRetry()
                }
        }
        handleLdkEvent(event)
        recordProbeOutcome(event)
        val settledReceiveInvoice: SettledReceiveInvoice?
        val settledReceiveAddress: SettledReceiveAddress?
        when (event) {
            is Event.PaymentReceived -> {
                settledReceiveInvoice = invalidateSettledReceiveInvoice(event)
                settledReceiveAddress = null
                val paymentId = event.paymentId ?: event.paymentHash
                runCatching { coreService.activity.handlePaymentEvent(paymentId) }
                    .onFailure {
                        if (it is CancellationException) {
                            // Receipt admission can be revoked without cancelling the node listener.
                            currentCoroutineContext().ensureActive()
                            Logger.debug("Receipt admission ended for '$paymentId'", context = TAG)
                        } else {
                            Logger.error("Failed to record received payment '$paymentId'", it, context = TAG)
                        }
                    }
            }

            is Event.OnchainTransactionReceived -> {
                settledReceiveInvoice = null
                settledReceiveAddress = invalidateSettledReceiveAddress(event)
            }

            else -> {
                settledReceiveInvoice = null
                settledReceiveAddress = null
            }
        }
        _eventHandlers.toList().forEach {
            runCatching { it.invoke(event) }
        }
        _nodeEventUpdates.emit(
            NodeEventUpdate(
                event = event,
                settledReceiveInvoice = settledReceiveInvoice,
                settledReceiveAddress = settledReceiveAddress,
            ),
        )
    }

    /**
     * Whether a failure that the node, or with [isOfSpark] Spark, tells of is an earlier attempt's, which never fails a
     * retry, or can be, as the last one may be out. One read later than it was told can have become that meanwhile.
     */
    suspend fun isOfEarlierAttempt(event: Event.PaymentFailed, isOfSpark: Boolean = false): Boolean {
        val paymentHash = event.paymentHash ?: return false
        // Spark can still tell of the failure once it has returned the retry as paid, or took it and holds it.
        if (isOfSpark) {
            return isLdkSend(paymentHash) || hasSparkRetry(paymentHash) || mayNodePaySince(paymentHash)
        }
        if (isSparkSend(paymentHash)) return true
        val key = paymentHash.lowercase()
        val recordedBefore = ldkSendRecordedAt[key]
        val wasInFlight = ldkSendsInFlight.containsKey(key)
        // The node records a failure before it tells of it, so a payment it has as pending or paid was tried again.
        val sent = lightningService.sentPayment(paymentHash)
        // Spark can send the retry while the node is asked.
        if (sent != null && sent.status != PaymentStatus.FAILED || isSparkSend(paymentHash)) return true
        // A send still counts as under way, and as uncertain, while its end is saved, and can have failed by then.
        if (ldkSendsInFlight.containsKey(key)) {
            withTimeoutOrNull(NODE_SEND_END_TIMEOUT) { awaitNodeSendEnd(key) } ?: return true
            return isOfEarlierAttempt(event)
        }
        // So can the node, which then no longer has the failure it was read with.
        if (wasInFlight || ldkSendRecordedAt[key] != recordedBefore) return isOfEarlierAttempt(event)
        return isNodeSendUncertain(paymentHash, sent)
    }

    /** Waits until the node has no send of [key] under way, and how the last one ended is saved. */
    private suspend fun awaitNodeSendEnd(key: String) {
        ldkSendEnds.first { !ldkSendsInFlight.containsKey(key) }
    }

    /** Whether the last send of [paymentHash] may be out, so that the failure the node has, [sent], isn't its own. */
    private suspend fun isNodeSendUncertain(paymentHash: String, sent: PaymentDetails?): Boolean = runSuspendCatching {
        val failedAt = sent?.latestUpdateTimestamp?.toEpochSeconds()
        cacheStore.data.first().isLdkSendUncertain(paymentHash.lowercase(), failedAt)
    }
        .onFailure { Logger.warn("Failed to read whether a node send is uncertain", it, context = TAG) }
        .getOrDefault(true)

    /**
     * Whether the node was given [paymentHash] after Spark failed it, and can still pay it or did. After a restart only
     * the kept sends tell, and Spark sends an invoice only once the node's failed send of it isn't kept any more.
     */
    private suspend fun mayNodePaySince(paymentHash: String): Boolean =
        isNodeSendUncertain(paymentHash, sent = null) || isNodeSendOpen(paymentHash)

    private suspend fun onSparkEvent(event: Event) {
        if (event is Event.PaymentFailed && isOfEarlierAttempt(event, isOfSpark = true)) {
            Logger.info("Skipped Spark failure of '${event.paymentHash}', its retry has the payment", context = TAG)
            return
        }
        val settledReceiveInvoice = (event as? Event.PaymentReceived)?.let { invalidateSettledReceiveInvoice(it) }
        _eventHandlers.toList().forEach {
            runCatching { it.invoke(event) }
        }
        _nodeEventUpdates.emit(
            NodeEventUpdate(event = event, settledReceiveInvoice = settledReceiveInvoice, isOfSpark = true),
        )
    }

    private suspend fun invalidateSettledReceiveInvoice(event: Event.PaymentReceived): SettledReceiveInvoice? {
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
        if (cachedPaymentHash != event.paymentHash) return null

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

    private suspend fun invalidateSettledReceiveAddress(
        event: Event.OnchainTransactionReceived,
    ): SettledReceiveAddress? {
        val cachedAddress = runSuspendCatching {
            cacheStore.data.first().onchainAddress
        }.onFailure {
            Logger.error("Failed to read cached receive address", it, context = TAG)
        }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return null
        if (event.details.outputs.none { it.scriptpubkeyAddress == cachedAddress }) return null

        val invalidated = runSuspendCatching {
            cacheStore.invalidateReceiveOnchainAddress(expectedAddress = cachedAddress)
        }.onFailure {
            Logger.error("Failed to invalidate settled receive address", it, context = TAG)
        }.getOrDefault(false)

        return if (invalidated) SettledReceiveAddress(cachedAddress) else null
    }

    fun setRecoveryMode(enabled: Boolean) = _isRecoveryMode.update { enabled }

    fun setWiping(enabled: Boolean) = run {
        isWiping = enabled
        sparkRepo.setWiping(enabled)
    }

    private fun isWipeGateUp(): Boolean = isWiping || keychain.isWipePendingOrUnreadable()

    fun setInitNodeLifecycleState() {
        _lightningState.update { it.copy(nodeLifecycleState = NodeLifecycleState.Initializing) }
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
     * seconds, not for one stuck on the network. While that work runs the process isn't frozen either,
     * so the stop leaves a USDT payment just made time to send its proof, but only then.
     */
    fun stopDebounced() = synchronized(pendingStopLock) {
        val job = scope.launch {
            delay(BACKGROUND_STOP_DELAY)
            nodeStopWork.finishRecentPayments()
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
                // Its native handle cancels the unsent transaction through the wallet of the node about to stop,
                // so it is dropped before the state change that ends its review.
                reviewedPreparedSend.getAndSet(null)?.release()
                stopFollowingStartedChannels()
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

    private fun stoppedState(previous: LightningState): LightningState {
        channelsListedInRun = false
        return LightningState(
            nodeLifecycleState = NodeLifecycleState.Stopped,
            hasChainSourceConnected = previous.hasChainSourceConnected,
        )
    }

    suspend fun resetNetworkGraph(walletIndex: Int = 0): Result<Unit> = vssClients.withWallet {
        withContext(bgDispatcher) {
            Logger.warn("Resetting network graph (manual)", context = TAG)
            runSuspendCatching {
                if (lightningService.node != null) {
                    stopFollowingStartedChannels()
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

    /** How a [sync] that didn't fail went: it ran, or was left to one in progress, which can have begun long before. */
    enum class SyncRun { Synced, Deferred }

    /** How many runs of [sync] [began], one at a time, and which of them was the last that succeeded, 0 for none. */
    data class SyncRuns(val began: Long = 0, val lastSucceeded: Long = 0)

    suspend fun sync(): Result<SyncRun> = executeWhenNodeRunning("sync") {
        // If sync is in progress, mark pending and skip
        while (!syncMutex.tryLock()) {
            syncPending.set(true)
            // It can have ended before the mark, which nobody would look for then
            if (!syncMutex.isLocked) continue
            Logger.verbose("Sync in progress, pending sync marked", context = TAG)
            return@executeWhenNodeRunning Result.success(SyncRun.Deferred)
        }

        runCatching {
            do {
                syncPending.set(false)
                _lightningState.update { it.copy(isSyncingWallet = true) }
                val run = _syncRuns.updateAndGet { it.copy(began = it.began + 1) }.began
                lightningService.sync()
                refreshChannelCache()
                syncState()
                _lightningState.update {
                    it.copy(
                        lastSyncError = null,
                        lastSuccessfulSyncAt = System.currentTimeMillis(),
                    )
                }
                _syncRuns.update { it.copy(lastSucceeded = run) }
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
            // A sync requested until here must still run, also after a cancellation. One that failed is retried anyway.
            if (error == null && syncPending.get()) syncIfPending()
        }.onFailure {
            if (it is CancellationException) throw it
            startSyncRetryLoopIfNeeded()
        }
    }

    /** Runs the requested sync, unless one that began meanwhile, as a send's own, already is it. */
    private fun syncIfPending() = scope.launch {
        if (syncPending.getAndSet(false)) sync().onFailure { Logger.warn("Sync failed", it, context = TAG) }
    }

    fun syncAsync() = scope.launch {
        sync().onFailure {
            Logger.warn("Sync failed", it, context = TAG)
        }
    }

    private suspend fun ensureSyncedBeforeSend(): Result<Unit> {
        Logger.debug("Ensuring wallet is synced before send", context = TAG)
        val syncedBefore = syncRuns.value.lastSucceeded
        while (true) {
            // The send's node calls do not queue behind a sync, so the send waits here for the one in progress, without
            // asking for another, and goes ahead once a sync that ended after its request succeeded, else syncs itself.
            if (syncMutex.isLocked) {
                syncMutex.withLock { }
            } else {
                val run = sync().getOrElse { return Result.failure(SyncUnhealthyError()) }
                if (run == SyncRun.Synced) return Result.success(Unit)
                syncMutex.withLock { }
            }
            val state = _lightningState.value
            val syncedSinceRequest = state.lastSyncError == null && syncRuns.value.lastSucceeded > syncedBefore
            if (state.nodeLifecycleState.isRunning() && syncedSinceRequest) {
                // A sync requested while this send held the lock still runs
                if (syncPending.getAndSet(false)) syncAsync()
                return Result.success(Unit)
            }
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
                // First here, so one still being kept isn't written after the kept one is gone.
                lastKnownNodeId.update { null }
                cacheStore.setNodeId(null)
                cached.update { it?.copy(nodeId = null) }
                _lastKnownChannels.update { persistentListOf() }
                listedChannelCount.update { null }
                channelsListedInRun = false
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

            var stopRequests: Long? = null
            recoverOnCancellation(stopRequestsSeen = { stopRequests }) {
                whileStartPending {
                    stop().onFailure {
                        Logger.error("Failed to stop node during electrum server change", it, context = TAG)
                        return@withContext Result.failure(it)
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
                        return@withContext Result.failure(it)
                    }

                Logger.info("Successfully changed electrum server", context = TAG)
            }
        }
    }

    suspend fun restartWithRgsServer(newRgsUrl: String): Result<Unit> = withContext(bgDispatcher) {
        Logger.info("Changing ldk-node RGS server to: '$newRgsUrl'", context = TAG)

        validateRgsUrl(newRgsUrl).onFailure {
            Logger.warn("RGS server unreachable at '$newRgsUrl'", it, context = TAG)
            return@withContext Result.failure(it)
        }

        configChangeMutex.withLock {
            waitForNodeToStop().onFailure { return@withContext Result.failure(it) }

            var stopRequests: Long? = null
            recoverOnCancellation(stopRequestsSeen = { stopRequests }) {
                whileStartPending {
                    stop().onFailure {
                        Logger.error("Failed to stop node during RGS server change", it, context = TAG)
                        return@withContext Result.failure(it)
                    }
                    // A stop requested from here on, during the change's first build included, wins over every start.
                    stopRequests = stopRequestCount.get()

                    Logger.debug("Starting node with new RGS server: '$newRgsUrl'", context = TAG)

                    startConfigChange(stopRequests = stopRequests, customRgsServerUrl = newRgsUrl)
                }
            }.onFailure {
                // Recover in the background: a wedged node's release can gate the rebuild for tens of
                // seconds, and the caller must surface this failure now rather than block on recovery.
                Logger.warn("Failed ldk-node config change, recovering in background…", context = TAG)
                scope.launch { restartWithPreviousConfig(stopRequests) }
            }.onSuccess {
                settingsStore.update { it.copy(rgsServerUrl = newRgsUrl) }

                Logger.info("Successfully changed RGS server", context = TAG)
            }
        }
    }

    /**
     * Starts the node with a changed server, retrying while the build fails because the stopped node's VSS
     * writes keep the store busy, which has nothing to do with the new server. A stop requested meanwhile wins.
     */
    private suspend fun startConfigChange(
        stopRequests: Long?,
        customServerUrl: String? = null,
        customRgsServerUrl: String? = null,
    ): Result<Unit> {
        var result = startNode(
            shouldRetry = false,
            customServerUrl = customServerUrl,
            customRgsServerUrl = customRgsServerUrl,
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
                customRgsServerUrl = customRgsServerUrl,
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

    suspend fun getBalanceForAddressType(addressType: AddressType): Result<ULong> = withContext(bgDispatcher) {
        executeWhenNodeRunning("getBalanceForAddressType") {
            runCatching {
                lightningService.getBalanceForAddressType(addressType).totalSats
            }
        }
    }

    suspend fun getChannelFundableBalance(): ULong = withContext(bgDispatcher) {
        val settings = settingsStore.data.first()
        val selectedType = settings.selectedAddressType.toAddressType()
        val monitoredTypes = settings.addressTypesToMonitor.mapNotNull { it.toAddressType() }
        val typesToSum = (listOfNotNull(selectedType) + monitoredTypes).distinct().filter { it != AddressType.P2PKH }

        if (typesToSum.isEmpty()) {
            return@withContext getBalancesAsync().getOrNull()?.spendableOnchainBalanceSats ?: 0uL
        }

        var total = 0uL
        for (type in typesToSum) {
            val balance = executeWhenNodeRunning("getBalanceForAddressType") {
                runCatching { lightningService.getBalanceForAddressType(type).spendableSats }
            }.getOrNull()
            if (balance == null) {
                return@withContext getBalancesAsync().getOrNull()?.spendableOnchainBalanceSats ?: 0uL
            }
            total = total.safe() + balance.safe()
        }
        total
    }

    suspend fun updateAddressType(
        selectedType: String,
        monitoredTypes: List<String>,
    ): Result<Unit> = withContext(bgDispatcher) {
        if (!isChangingAddressType.compareAndSet(false, true)) {
            return@withContext Result.failure(AppError("Address type change already in progress"))
        }
        try {
            changeAddressType(selectedType, monitoredTypes)
        } finally {
            isChangingAddressType.set(false)
        }
    }

    // The node takes a change before the settings do, so one it refuses leaves them alone, with the types a merged
    // backup adds meanwhile. Both are done, and announced, also when the screen that asked is closed by then.
    private suspend fun changeAddressType(selectedType: String, monitoredTypes: List<String>): Result<Unit> =
        runSuspendCatching {
            withContext(NonCancellable) {
                lightningService.setPrimaryAddressType(selectedType.toAddressType() ?: AddressType.P2WPKH)
                settingsStore.update {
                    // The node goes on watching the type selected before.
                    val watched = it.addressTypesToMonitor + it.selectedAddressType + monitoredTypes
                    it.copy(
                        selectedAddressType = selectedType,
                        addressTypesToMonitor = (watched + selectedType + DEFAULT_ADDRESS_TYPE_STRING).distinct(),
                    )
                }
                _monitoredTypesVersion.update { it + 1 }
            }
            sync().onFailure { Logger.warn("Sync after address type change failed", it, context = TAG) }
            Unit
        }.onFailure { Logger.error("updateAddressType failed", it, context = TAG) }

    suspend fun setMonitoring(addressType: AddressType, enabled: Boolean): Result<Unit> = withContext(bgDispatcher) {
        if (!isChangingAddressType.compareAndSet(false, true)) {
            return@withContext Result.failure(AppError("Address type change already in progress"))
        }
        try {
            changeMonitoring(addressType, enabled)
        } finally {
            isChangingAddressType.set(false)
        }
    }

    /**
     * Has the running node watch the types the settings gained since its start, as from a merged backup. One it doesn't
     * take now, as during another change, stops no other and is tried again a few times. The next node start takes
     * those left over from the settings.
     */
    suspend fun watchMonitoredTypes(): Result<Unit> {
        val wipesBefore = wipeCount.get()
        return executeWhenNodeRunning("watchMonitoredTypes") {
            runSuspendCatching {
                var missing = emptyList<AddressType>()
                repeat(WATCH_TYPES_ATTEMPTS) { attempt ->
                    if (attempt > 0) delay(WATCH_TYPES_RETRY_DELAY)
                    // Read for each try, as the user may have switched one off since.
                    val settings = settingsStore.data.first()
                    val watched = lightningService.listMonitoredAddressTypes() +
                        listOfNotNull(settings.selectedAddressType.toAddressType())
                    val wanted = settings.addressTypesToMonitor.mapNotNull { it.toAddressType() }
                    missing = (wanted - watched.toSet()).filter {
                        check(!isWiping && wipeCount.get() == wipesBefore) { "Wallet wiped" }
                        setMonitoring(it, enabled = true).isFailure
                    }
                    if (missing.isEmpty()) return@runSuspendCatching
                }
                throw AppError("Failed to watch address types '$missing'")
            }
        }
    }

    private suspend fun changeMonitoring(addressType: AddressType, enabled: Boolean): Result<Unit> {
        if (!enabled) {
            val settings = settingsStore.data.first()
            validateDisableMonitoring(addressType, settings, settings.addressTypesToMonitor)
                ?.let { return Result.failure(it) }
        }
        return runSuspendCatching {
            withContext(NonCancellable) {
                if (enabled) startMonitoring(addressType) else stopMonitoring(addressType)
                _monitoredTypesVersion.update { it + 1 }
            }
            sync().onFailure { Logger.warn("Sync after monitoring change failed", it, context = TAG) }
            Unit
        }.onFailure { Logger.error("setMonitoring failed", it, context = TAG) }
    }

    // As with the selected type, the node comes first.
    private suspend fun startMonitoring(addressType: AddressType) {
        runSuspendCatching { lightningService.addAddressTypeToMonitor(addressType) }.onFailure {
            // Refused also when it watches the type already.
            if (addressType !in lightningService.listMonitoredAddressTypes()) throw it
        }
        updateMonitoredTypes { it + addressType.toSettingsString() }
    }

    // The settings come first here: a type a merged backup brings back meanwhile stays in them.
    private suspend fun stopMonitoring(addressType: AddressType) {
        updateMonitoredTypes { it - addressType.toSettingsString() }
        runSuspendCatching { lightningService.removeAddressTypeFromMonitor(addressType) }.onFailure {
            updateMonitoredTypes { types -> types + addressType.toSettingsString() }
            throw it
        }
        // The node lets go of it only after a sync, and until then the merge finds it watched.
        val isBack = addressType.toSettingsString() in settingsStore.data.first().addressTypesToMonitor
        if (isBack) startMonitoring(addressType)
    }

    private suspend fun updateMonitoredTypes(change: (List<String>) -> List<String>) = settingsStore.update {
        it.copy(addressTypesToMonitor = change(it.addressTypesToMonitor).distinct())
    }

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

        val balance = getBalanceForAddressType(addressType).getOrElse {
            return AppError("Cannot disable monitoring: failed to verify balance")
        }
        return if (balance > 0uL) AppError("Cannot disable monitoring: address type has balance") else null
    }

    fun isChangingAddressType(): Boolean = isChangingAddressType.get()

    /** Whether the node tracks wallets besides the primary one, which sync in their own pass. */
    suspend fun hasAdditionalWallets(): Result<Boolean> = runSuspendCatching {
        lightningService.listOnchainWalletAccounts().size > 1
    }

    /**
     * Stops watching the types a restore found empty. [stopWatching] takes them out of the settings, but for those that
     * can still be paid, and the node then lets go of the ones that are out.
     */
    suspend fun pruneEmptyAddressTypesAfterRestore(
        stopWatching: suspend (Set<String>) -> Unit,
    ): Result<Unit> = withContext(bgDispatcher) {
        if (isChangingAddressType.get()) return@withContext Result.success(Unit)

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

        if (empty.isEmpty()) return@withContext Result.success(Unit)

        runSuspendCatching { stopWatching(empty.toSet()) }.onFailure { return@withContext Result.failure(it) }
        for (type in empty.mapNotNull { it.toAddressType() }) {
            // Read for each, as letting go of one waits for a sync, and a merged backup can bring back another.
            if (type.toSettingsString() in settingsStore.data.first().addressTypesToMonitor) continue
            runSuspendCatching { lightningService.removeAddressTypeFromMonitor(type) }.onFailure {
                Logger.error("Failed to remove address type '$type' from monitor", it, context = TAG)
            }
        }
        // One that came back while the node was letting go of it.
        watchMonitoredTypes().onFailure { Logger.warn("Failed to watch types after prune", it, context = TAG) }
        sync().onFailure { Logger.warn("Sync after prune failed", it, context = TAG) }
        Result.success(Unit)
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

    suspend fun connectPeer(peer: PeerDetails): Result<Unit> = executeWhenNodeRunning("connectPeer") {
        lightningService.connectPeer(peer).map {
            syncState()
        }
    }

    suspend fun disconnectPeer(peer: PeerDetails): Result<Unit> = executeWhenNodeRunning("disconnectPeer") {
        lightningService.disconnectPeer(peer).map {
            syncState()
        }
    }

    /** Signs [message] with the node key as a Lightning signed message, zbase32 encoded. */
    suspend fun signMessage(message: String): Result<String> = executeWhenNodeRunning("signMessage") {
        runSuspendCatching { lightningService.sign(message) }
    }

    suspend fun newAddress(): Result<String> = executeWhenNodeRunning("newAddress") {
        requireWalletRestoreComplete()
        runCatching { lightningService.newAddress() }
    }

    suspend fun newAddressForType(addressType: AddressType): Result<String> =
        executeWhenNodeRunning("newAddressForType") {
            requireWalletRestoreComplete()
            runCatching { lightningService.newAddressForType(addressType) }
        }

    suspend fun newAddressInfoForType(addressType: AddressType): Result<AddressDerivationInfo> =
        executeWhenNodeRunning("newAddressInfoForType") {
            requireWalletRestoreComplete()
            runSuspendCatching { lightningService.newAddressInfoForType(addressType) }
        }

    suspend fun addressInfoForType(addressType: AddressType, receiveIndex: Int): Result<AddressDerivationInfo> =
        executeWhenNodeRunning("addressInfoForType") {
            runSuspendCatching { lightningService.addressInfoForType(addressType, receiveIndex) }
        }

    suspend fun addressInfosForType(
        addressType: AddressType,
        isChange: Boolean,
        startIndex: Int,
        count: Int,
    ): Result<List<AddressDerivationInfo>> =
        executeWhenNodeRunning("addressInfosForType") {
            runCatching { lightningService.addressInfosForType(addressType, isChange, startIndex, count) }
        }

    suspend fun revealReceiveAddresses(toReceiveIndex: Int, forType: AddressType): Result<Unit> =
        executeWhenNodeRunning("revealReceiveAddresses") {
            runSuspendCatching { lightningService.revealReceiveAddresses(toReceiveIndex, forType) }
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
        isReceivedOnSparkBeforeNodeRuns() && !isSparkInvoice(bolt11, paymentHash)

    suspend fun isSparkInvoice(bolt11: String, paymentHash: String): Boolean =
        sparkRepo.madeInvoice(bolt11, paymentHash)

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
    private fun shouldReceiveWithSpark(amountSats: ULong?, isContactEndpoint: Boolean = false): Boolean =
        sparkRepo.canReceive() && !canChannelsReceive(amountSats, isContactEndpoint)

    /**
     * Whether a contact endpoint's invoice made now goes to Spark. Null while that can't be told: before the node runs,
     * and while Spark isn't ready, unless the channels take it whatever Spark's state.
     */
    fun contactEndpointGoesToSpark(): Boolean? {
        val channels = getChannels() ?: return null
        return when {
            canChannelsReceive(amountSats = null, isContactEndpoint = true, channels) -> false
            sparkRepo.canReceive() -> true
            else -> null
        }
    }

    private fun canChannelsReceive(
        amountSats: ULong?,
        isContactEndpoint: Boolean,
        // Goes by what the channels hold now, not at the last sync: a payment brings inbound with no channel event.
        channels: List<ChannelDetails> = getChannels().orEmpty(),
    ): Boolean {
        val readyChannels = channels.filter { it.isChannelReady }
        val neededSats = amountSats?.takeIf { it > 0uL } ?: AMOUNTLESS_NODE_INBOUND_SATS.takeIf { isContactEndpoint }
        return ReceiveLiquidityDecision.canCreateLightningInvoice(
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

    /**
     * Whether Spark alone can make a Paykit payment of [amountSats] while the node isn't running: the wallet is known
     * to have no channel, Spark covers the payment with its fee, and the node is known not to have sent [bolt11]
     * before. Without an invoice the last only means that it could be told of one. False whenever something isn't
     * known, so that the payment waits for the node.
     */
    fun canPayWithSparkAlone(amountSats: ULong, bolt11: String? = null): Boolean =
        isSparkAlone(bolt11) { sparkRepo.canSend(amountSats) }

    /**
     * Whether Spending surely can't make a Paykit payment of [amountSats], also once the node runs: the wallet is
     * known to have no channel, Spark doesn't cover the payment with its fee and nothing on its way changes that, and
     * the node is known not to have sent [bolt11] before. An LNURL has no invoice yet. False whenever something isn't
     * known, as in [canPayWithSparkAlone].
     */
    fun isShortWithSparkAlone(amountSats: ULong, bolt11: String?): Boolean {
        // As the app comes back, Spark is asked what it holds now only once the node starts again.
        val isStopped = _lightningState.value.nodeLifecycleState.isStoppedOrStopping()
        // The number kept can be older, when keeping the last one failed.
        val hasListedChannel = (listedChannelCount.value?.count ?: 0) > 0
        return !isStopped && !hasListedChannel && isSparkAlone(bolt11) {
            sparkRepo.state.value.let { it.isBalanceSettled && !it.canSend(amountSats) }
        }
    }

    /** Whether a payment to [bolt11] is only a matter of Spark, as [spark] answers, while the node isn't running. */
    private inline fun isSparkAlone(bolt11: String?, spark: () -> Boolean): Boolean {
        val isNodeRunning = _lightningState.value.nodeLifecycleState.isRunning()
        if (isWiping || isNodeRunning || !spark()) return false
        val cache = cached.value ?: return false
        val isHistoryKnown = cache.ldkSendHashesCompleteAt != null && cache.ldkHistoryUnseededSince == null
        if (cache.knownChannelCount != 0 || !isHistoryKnown) return false
        val key = bolt11?.let { ldkSendKey(it, paymentHash(it)) } ?: return true
        return key !in cache.ldkSendHashes && !ldkSendsInFlight.containsKey(key)
    }

    /**
     * Emits at first, and whenever [canPayWithSparkAlone], [isShortWithSparkAlone] or [sparkPayableSats] may answer
     * something else.
     */
    val sparkAloneChanges: Flow<Unit>
        get() = combine(
            _lightningState.map { it.nodeLifecycleState.run { isRunning() to isStoppedOrStopping() } }
                .distinctUntilChanged(),
            sparkRepo.state,
            cached,
        ) { _, _, _ -> }

    /**
     * How much Spark can pay now: all it can send when [isNodeRunning], as the caller knows the node, else what it can
     * pay alone, see [canPayWithSparkAlone]. 0 while it can't pay.
     */
    fun sparkPayableSats(isNodeRunning: Boolean): ULong {
        val canPay = if (isNodeRunning) sparkRepo.canSend(1uL) else canPayWithSparkAlone(1uL)
        return if (canPay) sparkRepo.state.value.sendableSats else 0uL
    }

    private fun paymentHash(bolt11: String): String? =
        runCatching { Bolt11Invoice.fromStr(bolt11).paymentHash() }.getOrNull()

    private fun canSparkSend(bolt11: String, sats: ULong?): Boolean =
        invoiceAmountSats(bolt11, sats)?.let { sparkRepo.canSend(it) } == true

    private fun canChannelsSend(amountSats: ULong): Boolean {
        val state = _lightningState.value
        return state.nodeLifecycleState.canRun() && state.channels.totalNextOutboundHtlcLimitSats() >= amountSats
    }

    private fun invoiceAmountSats(bolt11: String, sats: ULong?): ULong? =
        sats ?: runCatching { Bolt11Invoice.fromStr(bolt11).amountMilliSatoshis() }.getOrNull()
            ?.let { it / MSATS_PER_SAT }

    /**
     * Asks the service behind [data] for an invoice, for up to [LNURL_INVOICE_TIMEOUT]. One that comes later is
     * dropped, so nothing is paid.
     */
    suspend fun fetchLnurlInvoice(
        data: LnurlPayData,
        amountMsats: ULong,
        comment: String? = null,
    ): Result<LightningInvoice> {
        return runCatching {
            // On a job of its own, as the call itself doesn't end with its caller.
            val answer = scope.async {
                runSuspendCatching { coreService.getLnurlInvoiceForPayData(data, amountMsats, comment) }
            }
            val bolt11 = withTimeoutOrNull(LNURL_INVOICE_TIMEOUT) { answer.await() }?.getOrThrow()
                ?: throw LnurlInvoiceTimeoutError()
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

    suspend fun requestLnurlChannel(
        k1: String,
        callback: String,
        nodeId: String,
    ): Result<LnurlChannelResponse> = executeWhenNodeRunning("requestLnurlChannel") {
        requireWalletRestoreComplete()
        val url = createChannelRequestUrl(
            k1 = k1,
            callback = callback,
            localNodeId = nodeId,
            isPrivate = true,
            cancel = false,
        )
        lnurlService.requestLnurlChannel(url)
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
        onBeforeSend = { onBeforeSend() },
    )

    /**
     * Like [payInvoice], with [onBeforeSend] run again where the send is submitted, after the last journal write: on
     * the node's queue, or right before Spark sends. It is for a check such as a payment request's authorization, and
     * is told the rail the send leaves on. When it is false there, nothing is sent and the result fails with
     * [ServiceError.PaymentStoppedAtSubmission]. With [sparkOnly] it leaves on Spark or not at all, and never waits for
     * a node that isn't running: what only the node could tell fails it with [ServiceError.NodeNotStarted]. When that
     * node lists a send of the invoice before Spark sends, nothing is sent and the result fails with
     * [PaymentPendingException].
     */
    suspend fun payInvoiceRecheckedAtSubmission(
        bolt11: String,
        sats: ULong?,
        paymentDeadlineAt: Instant?,
        maxTotalRoutingFeeMsat: ULong? = null,
        sparkOnly: Boolean = false,
        onBeforeSend: suspend (LightningRail) -> Boolean,
    ): Result<PaymentId> = payInvoiceChecked(
        bolt11 = bolt11,
        sats = sats,
        paymentDeadlineAt = paymentDeadlineAt,
        maxTotalRoutingFeeMsat = maxTotalRoutingFeeMsat,
        isAuthorizedAtSubmission = null,
        rechecksBeforeSend = true,
        sparkOnly = sparkOnly,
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
        onBeforeSend = { onBeforeSend() },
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
        sparkOnly: Boolean = false,
        onBeforeSend: suspend (LightningRail) -> Boolean,
    ): Result<PaymentId> {
        // The rail is picked again on every attempt, so each one checks the other holds no live send of the invoice.
        val paymentHash = paymentHash(bolt11)
        if (sparkOnly && !canSparkSend(bolt11, sats)) return Result.failure(ServiceError.NodeNotStarted())
        if (sparkOnly || shouldPayWithSpark(bolt11, sats)) {
            runCatching { requireWalletRestoreComplete() }.onFailure { return Result.failure(it) }
            val key = ldkSendKey(bolt11, paymentHash)
            val wipesBefore = wipeCount.get()
            // Read before the checks, so a send of either rail recorded after them refuses this one at submission.
            val ldkRecordsBefore = ldkSendRecords.get()
            val sparkRecordsBefore = sparkRepo.sendRecordMark()
            val nodeRecheck = NodeRecheck(bolt11, paymentHash)
            runSuspendCatching { earlierNodeSend(bolt11, paymentHash, waitsForNode = !sparkOnly, nodeRecheck) }
                .getOrElse {
                    // Nothing is authorized or admitted yet, so the payment starts over once the node can list its
                    // sends: the rail is picked again, and an earlier node send of the invoice is found.
                    val canRetry = it is ServiceError.NodeNotStarted && !isRetryAfterNodeStart && !sparkOnly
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
                    // The node has it, also from before a restart, so its caller settles from the node's payment.
                    recordSendRail(it.paymentHash, LightningRail.Ldk)
                    return it.toResult()
                }
            var isAdmitted = false
            var isRefused = false
            var railBefore: LightningRail? = null
            var isChecked = false
            val authorizeSend: suspend () -> Boolean = authorize@{
                // Spark's check right before it sends, and its retry of a send whose leaves it couldn't select, keep
                // the send's admission and recheck only the node's kept sends and the caller's check at submission,
                // which has no side effects: the whole check for a caller that rechecks it, else its check at
                // submission.
                if (isChecked) {
                    if (rechecksBeforeSend) return@authorize onBeforeSend(LightningRail.Spark)
                    return@authorize isAuthorizedAtSubmission?.invoke() ?: true
                }
                isChecked = true
                val isAuthorized = onBeforeSend(LightningRail.Spark).also { if (it) requireWalletRestoreComplete() }
                if (isAuthorized) {
                    isAdmitted = admitSend(key) {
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
                sparkRepo
                    .payInvoice(bolt11, sats, paymentDeadlineAt, maxTotalFeeMsat, nodeRecheck.before(authorizeSend))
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
                    .orRefusalOf(nodeRecheck)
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
            wipesBefore = wipeCount.get(),
            onBeforeSend = { onBeforeSend(LightningRail.Ldk) },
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
     * created before the restore. A starting node answers only once it runs, so without [waitsForNode] it isn't asked,
     * and the kept sends have to be complete. When only those show none, [recheck] asks them again before the send.
     */
    private suspend fun earlierNodeSend(
        bolt11: String,
        paymentHash: String?,
        waitsForNode: Boolean,
        recheck: NodeRecheck,
    ): EarlierSend? {
        val key = ldkSendKey(bolt11, paymentHash)
        val recordsBefore = ldkSendRecords.get()
        val inFlightBefore = ldkSendsInFlight.keys.toSet()
        // Read once, and before the kept hashes: a node that runs only later is refused at submission.
        val asksNode = waitsForNode || _lightningState.value.nodeLifecycleState.isRunning()
        val payments = if (asksNode) listPaymentsKeepingSendHashes() else null
        if (payments == null) {
            // A send in flight may not have kept its hash yet.
            if (key in inFlightBefore || isKeptNodeSend(bolt11, key, needsAll = !waitsForNode)) {
                Logger.warn("Refused a Spark send of '$key' until the node lists its earlier send", context = TAG)
                throw ServiceError.NodeNotStarted()
            }
            recheck.needsAll = !waitsForNode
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
            // Checked again inside the release and after it, so a node send recorded meanwhile keeps its hash, as does
            // one the node may have sent without a record of it.
            cacheStore.removeLdkSendHash(key) { isRetried() || key in it.ldkUncertainSends }
            if (isRetried() || key in cacheStore.data.first().ldkUncertainSends) return EarlierSend.Pending(key)
        }
        if (send == null) return null
        val hash = (send.kind as PaymentKind.Bolt11).hash
        return when (send.status) {
            PaymentStatus.PENDING -> EarlierSend.Pending(hash)
            PaymentStatus.SUCCEEDED -> EarlierSend.Paid(hash)
            PaymentStatus.FAILED -> null
        }
    }

    /**
     * Whether the node's kept sends hold [key], that of [bolt11]. When they can lack an earlier send of it,
     * [ServiceError.NodeNotStarted] is thrown: the node never listed its payments, or, with [needsAll], one can have
     * been dropped or made with the wallet elsewhere since.
     */
    private suspend fun isKeptNodeSend(bolt11: String, key: String, needsAll: Boolean): Boolean {
        val cache = cacheStore.data.first()
        if (key in cache.ldkSendHashes) return true
        val isHistoryKnown = if (needsAll) cache.ldkSendHashesCompleteAt != null else cache.ldkSendHashesSeeded
        if (!isHistoryKnown) {
            Logger.warn("Refused a Spark send until the node lists its earlier payments once", context = TAG)
            throw ServiceError.NodeNotStarted()
        }
        // Restored hashes can lack a send the node made before the restore, never one of a newer invoice.
        val unseededSince = cache.ldkHistoryUnseededSince
        if (unseededSince != null && (invoiceCreatedAt(bolt11) ?: 0L) < unseededSince) {
            Logger.warn("Refused a Spark send until the node lists its payments since the restore", context = TAG)
            throw ServiceError.NodeNotStarted()
        }
        return false
    }

    /**
     * Asks the kept node sends again right before Spark sends [bolt11], and before it tries that again: until then the
     * node can list one of the invoice.
     */
    private inner class NodeRecheck(private val bolt11: String, private val paymentHash: String?) {
        /** Whether the send went by the kept sends alone, without a node that listed its own, so they must be all. */
        var needsAll = false

        /** Why the last check refused the send, null when it didn't. */
        var refusal: Throwable? = null
            private set

        // Spark's first check admits the send and each later one comes right before it is sent or tried again, so
        // nothing of it is out until two were allowed.
        private var allowedChecks = 0

        /** [authorize] once the node's sends allow it, so that the caller's own check stays the last one. */
        fun before(authorize: suspend () -> Boolean): suspend () -> Boolean = {
            (!isRefused() && authorize()).also { if (it) allowedChecks++ }
        }

        private suspend fun isRefused(): Boolean {
            val key = ldkSendKey(bolt11, paymentHash)
            refusal = runSuspendCatching {
                val isKept = if (needsAll) {
                    isKeptNodeSend(bolt11, key, needsAll = true)
                } else {
                    key in cacheStore.data.first().ldkSendHashes
                }
                if (isKept) throw PaymentPendingException(paymentHash ?: key, isUnsent = allowedChecks < 2)
            }.onFailure {
                Logger.warn("Refused a Spark send of '$key' by what the node listed meanwhile", it, context = TAG)
            }.exceptionOrNull()
            return refusal != null
        }
    }

    /**
     * The refusal of [recheck] in place of Spark's answer that it was told not to send. A paid or pending answer stays,
     * as then a repeat was refused, and the try before it went out or may have.
     */
    private fun Result<PaymentId>.orRefusalOf(recheck: NodeRecheck): Result<PaymentId> {
        val refusal = recheck.refusal?.takeIf { isFailure && exceptionOrNull() !is PaymentPendingException }
            ?: return this
        // The node has a send of it, so its caller settles from the node's payment.
        if (refusal is PaymentPendingException) recordSendRail(refusal.paymentHash, LightningRail.Ldk)
        return Result.failure(refusal)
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
        sparkRepo.isSendInFlight(paymentHash) || synchronized(admittedSends) { key in admittedSends } ||
            (ldkSendRecordedAt[key] ?: 0L) > ldkRecordsBefore

    /**
     * Spark's pending or paid send of [bolt11], see [SparkRepo.earlierLightningSend]. With [holdsExpired] an invoice
     * from before a restore that Spark can't show unsent is refused also once it expired.
     */
    private suspend fun earlierSparkSend(
        bolt11: String,
        paymentHash: String?,
        holdsExpired: Boolean = false,
    ): EarlierSend? {
        // Only a restore hold needs the invoice's times.
        val invoice = if (sparkRepo.holdsRestoredInvoices()) decodedInvoice(bolt11) else null
        return sparkRepo.earlierLightningSend(
            bolt11,
            paymentHash,
            invoice?.timestampSeconds?.toEpochSeconds(),
            invoice?.takeUnless { holdsExpired }
                ?.let { (it.timestampSeconds.safe() + it.expirySeconds.safe()).toEpochSeconds() },
        )
    }

    /**
     * The payment of [bolt11] on either rail that went through or still can, as a send of it asks first. Fails when
     * that can't be told: neither rail knows of one, and one of them can't tell. It doesn't wait for a node that isn't
     * running, but asks the kept sends then.
     */
    suspend fun earlierSend(bolt11: String, paymentHash: String): Result<EarlierSend?> = runSuspendCatching {
        // Spark tells a send as paid before its list does.
        if (sparkRepo.isToldPaid(paymentHash)) return@runSuspendCatching EarlierSend.Paid(paymentHash)
        val recheck = NodeRecheck(bolt11, paymentHash)
        val node = scope.async { earlierNodeSend(bolt11, paymentHash, waitsForNode = false, recheck) }
        val spark = scope.async { knownSparkSend(bolt11, paymentHash) }
        try {
            // One that knows of a send is enough, as the other can fail or take long, and can't be stopped then.
            val (first, second) = select {
                node.onJoin { node to spark }
                spark.onJoin { spark to node }
            }
            runSuspendCatching { first.await() }.getOrNull() ?: second.await() ?: first.await()
        } finally {
            node.cancel()
            spark.cancel()
        }
    }.let {
        // Spark can report it as paid after its own answer, while the node was still asked.
        val isPaidMeanwhile = it.getOrNull() == null && sparkRepo.isToldPaid(paymentHash)
        if (isPaidMeanwhile) Result.success(EarlierSend.Paid(paymentHash)) else it
    }.onFailure {
        Logger.warn("Failed to look for an earlier send of an invoice", it, context = TAG)
    }

    /** Whether Spark told the send of [paymentHash] as paid in this launch, which it does before its event. */
    fun isToldPaidBySpark(paymentHash: String): Boolean = sparkRepo.isToldPaid(paymentHash)

    /**
     * Whether the node was given a send of [paymentHash] that can still go through, or did, by its kept sends, also
     * after a restart. One that failed isn't open, unless the node was given another since.
     */
    suspend fun isNodeSendOpen(paymentHash: String): Boolean {
        val key = paymentHash.lowercase()
        val recordedAt = ldkSendRecordedAt[key]
        if (ldkSendsInFlight.containsKey(key)) return true
        val isKeptOpen = runSuspendCatching { cacheStore.data.first().isLdkSendOpen(key) }
            .onFailure { Logger.warn("Failed to read the node's kept sends", it, context = TAG) }
            .getOrDefault(false)
        // Another one can begin, and even return, while the kept ones are read.
        return isKeptOpen || ldkSendsInFlight.containsKey(key) || ldkSendRecordedAt[key] != recordedAt
    }

    /**
     * Whether the node may have a send of [paymentHash] that can still go through, or did, for when it can't list its
     * own: one kept as open, or any while the kept ones can lack some, as after a restore, or can't be read.
     */
    suspend fun mayHaveNodeSend(paymentHash: String): Boolean = isNodeSendOpen(paymentHash) || runSuspendCatching {
        val key = paymentHash.lowercase()
        // The kept ones again, as they can have been unreadable just before.
        cacheStore.data.first().let {
            !it.ldkSendHashesSeeded || it.ldkHistoryUnseededSince != null || it.isLdkSendOpen(key)
        }
    }.getOrDefault(true)

    /** The hashes whose last send by the node may be out without its record, so its row can be the one's before. */
    suspend fun uncertainNodeSends(): Set<String> = cacheStore.data.first().ldkUncertainSends

    /**
     * Keeps that the last send of [paymentHash] the node was given has failed, if the node says so. While another one
     * is under way, or was recorded since, the failure can be the one's before it, so nothing is kept. Neither is it
     * after an uncertain one, unless the node's record changed since that one. The caller doesn't wait for it, as the
     * node can take long to answer.
     */
    private fun keepFailedNodeSend(paymentHash: String) {
        val key = paymentHash.lowercase()
        val recordedAt = ldkSendRecordedAt[key]
        val wipesBefore = wipeCount.get()
        if (isWiping || ldkSendsInFlight.containsKey(key)) return
        val isLast = { ldkSendRecordedAt[key] == recordedAt && !isWiping && wipeCount.get() == wipesBefore }
        scope.launch {
            runSuspendCatching {
                val failed = lightningService.sentPayment(key)?.takeIf { it.status == PaymentStatus.FAILED }
                    ?: return@runSuspendCatching
                cacheStore.addLdkFailedSend(key, failed.latestUpdateTimestamp.toEpochSeconds(), isLast)
            }.onFailure { Logger.warn("Failed to keep how node send '$key' ended", it, context = TAG) }
        }
    }

    /**
     * Holds the send of [key], of [bolt11], as uncertain before the node gets it, as the app can stop, or a later write
     * fail, once it is out. The caller's [check] comes after that, as the last step before the node call, since saving
     * takes a moment. Returns whether the node gets the send now; when it doesn't, nothing of it stays held. One that
     * can't be held isn't sent either, nor one whose invoice a backup brought another phone's hold of while this one
     * waited for the node: that fails with [PaymentPendingException] and leaves the hold.
     */
    private suspend fun holdNodeSend(
        key: String,
        bolt11: String,
        failedBefore: Long?,
        check: suspend () -> Boolean,
    ): Boolean {
        val before = cacheStore.data.first()
        withContext(NonCancellable) {
            runSuspendCatching { cacheStore.addLdkUncertainSend(key, invoiceExpiresAt(bolt11), failedBefore) }
                .onFailure { Logger.warn("Stopped node send '$key', as it couldn't be held", it, context = TAG) }
                .getOrElse { throw it as? PaymentPendingException ?: ServiceError.PaymentStoppedAtSubmission() }
        }
        var isLeaving = false
        try {
            currentCoroutineContext().ensureActive()
            isLeaving = check()
        } finally {
            if (!isLeaving) dropUnsentNodeSend(key, before)
        }
        return isLeaving
    }

    /**
     * Ends the hold of a send of [key] the node never got, or refused without a record. When it can't be saved, the
     * send stays held.
     */
    private suspend fun dropUnsentNodeSend(key: String, before: AppCacheData) = withContext(NonCancellable) {
        runSuspendCatching { cacheStore.dropLdkUnsentSend(key, before) }
            .onFailure { Logger.warn("Failed to end the hold of unsent node send '$key'", it, context = TAG) }
    }

    /** Ends that the send of [key] is uncertain. When it can't be saved, the send stays held until its record tells. */
    private suspend fun endUncertainNodeSend(key: String) = withContext(NonCancellable) {
        runSuspendCatching { cacheStore.removeLdkUncertainSend(key) }
            .onFailure { Logger.warn("Failed to keep that node send '$key' is known", it, context = TAG) }
    }

    /**
     * Whether the node refused a repeat of a send of [key] that it has on record, so that one tells how it ends. That
     * one can have failed since, so it also counts if it [wasOpen] right before the repeat.
     */
    private suspend fun isRecordedRepeat(key: String, error: Throwable, wasOpen: Boolean): Boolean =
        error.asNodeException() is NodeException.DuplicatePayment && (wasOpen || isOpenOnRecord(key))

    /** Whether the node has its send of [key] as pending or paid. */
    private suspend fun isOpenOnRecord(key: String): Boolean =
        lightningService.sentPayment(key)?.let { it.status != PaymentStatus.FAILED } == true

    /**
     * The error that says the node never got the payment, as it was stopped, the node was gone right before, or another
     * phone's send of it is held.
     */
    private fun Throwable.beforeNodeGotIt(): AppError? = generateSequence(this) { it.cause }
        .filterIsInstance<AppError>()
        .firstOrNull {
            it is ServiceError.PaymentStoppedAtSubmission || it is ServiceError.NodeNotSetup ||
                it is PaymentPendingException
        }

    /** Whether the node never got the payment, or refused it without a record, so nothing of it has to stay held. */
    private fun Throwable.leftNoNodeSend(): Boolean = beforeNodeGotIt() != null || isRefusedUnrecorded()

    /** Spark's count of sends, read before [earlierSend] for [hasSparkSendSince], or for [isPaidByEarlierSparkSend]. */
    fun sparkSendMark(): Long = sparkRepo.sendRecordMark()

    /** Whether Spark is sending [paymentHash], or began to since [sparkSendMark] read [mark], as after its answer. */
    fun hasSparkSendSince(mark: Long, paymentHash: String): Boolean =
        sparkRepo.isSendInFlight(paymentHash) || sparkRepo.hasRecordedSendSince(mark, paymentHash)

    /** Whether a kept Spark send of [paymentHash] may still go through, for when Spark didn't answer [earlierSend]. */
    suspend fun isKeptSparkSendOpen(paymentHash: String): Boolean = sparkRepo.isKeptSendOpen(paymentHash)

    /** Spark's pending or paid send of [bolt11], also one from before a restore that only its operators show. */
    private suspend fun knownSparkSend(bolt11: String, paymentHash: String): EarlierSend? =
        // The address of its code, which is paid instead, doesn't expire with it.
        runSuspendCatching { earlierSparkSend(bolt11, paymentHash, holdsExpired = true) }.getOrElse {
            when ((it as? SparkError.RestoredInvoiceUnverified)?.operatorStatus) {
                SparkPaymentStatus.PENDING -> EarlierSend.Pending(paymentHash)
                SparkPaymentStatus.COMPLETED -> EarlierSend.Paid(paymentHash)
                SparkPaymentStatus.FAILED, null -> throw it
            }
        }

    private fun EarlierSend.toResult(): Result<PaymentId> = when (this) {
        is EarlierSend.Pending -> Result.failure(PaymentPendingException(paymentHash, sentSats = sentSats))
        is EarlierSend.Paid -> Result.success(paymentHash)
    }

    /**
     * The node's send of [bolt11] that is pending or uncertain, or that turns out paid, so that it isn't sent again:
     * the node refuses a repeat of one it has on record, which would read as a failure, and lacks a record of an
     * uncertain one, so it can take a repeat of that, or refuse one in a way that says nothing of the first. One under
     * way is waited for, as it can still be stopped or refused, and then nothing would tell a repeat answered as
     * pending how it ends. Null once the node shows that one failed, or when there is none.
     */
    private suspend fun openNodeSend(bolt11: String, paymentHash: String?): EarlierSend? {
        val key = ldkSendKey(bolt11, paymentHash)
        val pending = EarlierSend.Pending(paymentHash ?: key)
        if (ldkSendsInFlight.containsKey(key)) awaitNodeSendEnd(key)
        val sent = lightningService.sentPayment(key)
        when (sent?.status) {
            PaymentStatus.PENDING -> return pending.copy(sentSats = sent.amountMsat?.let(::msatFloorOf))
            PaymentStatus.SUCCEEDED -> return EarlierSend.Paid(pending.paymentHash)
            PaymentStatus.FAILED, null -> Unit
        }
        if (key !in cacheStore.data.first().ldkUncertainSends) return null
        return runSuspendCatching {
            earlierNodeSend(bolt11, paymentHash, waitsForNode = true, recheck = NodeRecheck(bolt11, paymentHash))
        }.onFailure {
            Logger.warn("Failed to look for the uncertain node send of '$key'", it, context = TAG)
        }.getOrDefault(pending)
    }

    private suspend fun payInvoiceWithLdk(
        bolt11: String,
        sats: ULong?,
        paymentHash: String?,
        paymentDeadlineAt: Instant?,
        maxTotalRoutingFeeMsat: ULong?,
        isAuthorizedAtSubmission: (() -> Boolean)? = null,
        rechecksBeforeSend: Boolean = false,
        wipesBefore: Long,
        onBeforeSend: suspend () -> Boolean,
    ): Result<PaymentId> = executeWhenNodeRunning("payInvoice") {
        requireWalletRestoreComplete()
        waitForUsableChannels()
        requireWalletRestoreComplete()
        // Read before the checks, so a Spark send admitted after them refuses this one at submission.
        val sparkRecordsBefore = sparkRepo.sendRecordMark()
        earlierSparkSend(bolt11, paymentHash)?.let { return@executeWhenNodeRunning it.toResult() }
        openNodeSend(bolt11, paymentHash)?.let {
            // The node has it, so its caller settles from the node's payment.
            recordSendRail(it.paymentHash, LightningRail.Ldk)
            return@executeWhenNodeRunning it.toResult()
        }
        if (!onBeforeSend()) return@executeWhenNodeRunning Result.failure(PaymentAbortedBeforeSend())
        requireWalletRestoreComplete()
        val key = ldkSendKey(bolt11, paymentHash)
        if (!admitSend(key) { sparkRepo.hasRecordedSendSince(sparkRecordsBefore, paymentHash) }) {
            Logger.warn("Refused a node send of '$key', it was sent meanwhile", context = TAG)
            return@executeWhenNodeRunning Result.failure(PaymentPendingException(paymentHash ?: key, isUnsent = true))
        }
        // Counted until the send returns, also when the hash write before it fails or is cancelled.
        var isCounted = false
        val uncount = {
            // Released first, as a repeat that waited for its end is admitted right after.
            releaseSend(key)
            ldkSendsInFlight.computeIfPresent(key) { _, count -> (count - 1).takeIf { it > 0 } }
            ldkSendEnds.update { it + 1 }
        }
        try {
            ldkSendsInFlight.merge(key, 1, Int::plus)
            isCounted = true
            val cacheBefore = cacheStore.data.first()
            // One can have ended uncertain since the checks.
            if (key in cacheBefore.ldkUncertainSends) {
                return@executeWhenNodeRunning Result.failure(
                    PaymentPendingException(paymentHash ?: key, isUnsent = true),
                )
            }
            val recordedAt = ldkSendRecords.incrementAndGet()
            val recordedAtBefore = ldkSendRecordedAt.put(key, recordedAt)
            val failedBefore = lightningService.failedSendAt(key)
            val wasOpen = failedBefore == null && isOpenOnRecord(key)
            // Runs on the node's queue, after any wait behind its other work, during which nothing is held or sent.
            val checkAtSubmission = suspend {
                val isAllowed = if (rechecksBeforeSend) onBeforeSend() else isAuthorizedAtSubmission?.invoke() != false
                // Last, as a wipe can begin during the caller's check.
                isAllowed && !isWiping && wipeCount.get() == wipesBefore
            }
            var isHeld = false
            val sent = runCatching {
                lightningService.send(bolt11, sats, paymentDeadlineAt, maxTotalRoutingFeeMsat) {
                    holdNodeSend(key, bolt11, failedBefore, checkAtSubmission).also { isHeld = it }
                }
            }
            val error = sent.exceptionOrNull()
            // Ended while it still counts as in flight, so nothing takes the failure before it for its own.
            val isOwn = error?.asNodeException() is NodeException.DuplicatePayment && lightningService.isOwnInvoice(key)
            val isRepeat = error != null && !isOwn && isRecordedRepeat(key, error, wasOpen)
            val isUncertain = isHeld && error != null && error.mayNodeHaveSent() && !isOwn && !isRepeat
            val beforeNode = error?.beforeNodeGotIt()
            when {
                !isHeld || isUncertain -> Unit
                error?.leftNoNodeSend() == true -> dropUnsentNodeSend(key, cacheBefore)
                else -> endUncertainNodeSend(key)
            }
            if (isOwn) cacheStore.removeLdkSendHash(key)
            if (beforeNode != null) {
                // Nothing was sent or held, so an earlier send's record counts again.
                ldkSendRecordedAt.computeIfPresent(key) { _, at ->
                    if (at == recordedAt) recordedAtBefore else at
                }
                if (beforeNode is PaymentPendingException) recordSendRail(key, LightningRail.Ldk)
                return@executeWhenNodeRunning Result.failure(beforeNode)
            }
            isCounted = false
            uncount()
            // One the node refuses has no event, and an accepted one, or the one it repeats, can have failed already.
            if (error == null || isRepeat || error.asNodeException() is NodeException.PaymentSendingFailed) {
                keepFailedNodeSend(key)
            }
            openSendError(key, paymentHash, error, isUncertain, isRepeat)?.let {
                recordSendRail(key, LightningRail.Ldk)
                syncState()
                return@executeWhenNodeRunning Result.failure(it)
            }
            sent
                .onSuccess { recordSendRail(it, LightningRail.Ldk) }
                .also { syncState() }
        } finally {
            if (isCounted) uncount()
        }
    }

    /** What the caller of a send of [key] gets while that one, or the one it repeats, may be out, else null. */
    private fun openSendError(
        key: String,
        paymentHash: String?,
        error: Throwable?,
        isUncertain: Boolean,
        isRepeat: Boolean,
    ): PaymentPendingException? = when {
        isUncertain && error !is CancellationException -> {
            // Its caller waits for how it ends, as an error would read as failed and offer to pay again.
            Logger.warn("Kept node send '$key' pending, as it may be out", error, context = TAG)
            PaymentPendingException(paymentHash ?: key)
        }

        isRepeat -> {
            // The first one's record tells how it ends, and until then it can still pay.
            Logger.warn("Refused a node send of '$key', the node has an earlier one", error, context = TAG)
            PaymentPendingException(paymentHash ?: key, error)
        }

        else -> null
    }

    /**
     * The last check before a send of [key] leaves, so of two sends of one invoice only the first admitted goes out:
     * refused while either rail holds one, or [isSentSinceChecks] says a send was recorded since the checks. Neither
     * rail surely refuses a repeat: the node has no record of a send that it couldn't save.
     */
    private fun admitSend(key: String, isSentSinceChecks: () -> Boolean): Boolean =
        synchronized(admittedSends) { key !in admittedSends && !isSentSinceChecks() && admittedSends.add(key) }

    private fun releaseSend(key: String) = synchronized(admittedSends) { admittedSends.remove(key) }

    /** The node's payments after keeping its send hashes from them, or null while it can't list them. */
    private suspend fun listPaymentsKeepingSendHashes(): List<PaymentDetails>? = ldkSendListingMutex.withLock {
        // Read after the records, as a send counts as in flight before it is recorded, so one of the two shows it.
        val recordsBefore = ldkSendRecords.get()
        val inFlightBefore = ldkSendsInFlight.keys.toSet()
        val wipesBefore = wipeCount.get()
        // A wipe under way was counted already, and the node still lists the wiped wallet's payments until it stops.
        val wasWiping = isWiping
        val listedAt = nowMillis().milliseconds.inWholeSeconds
        val endedBefore = cacheStore.data.first().let { it.ldkFailedSends + it.ldkUncertainSends }
        listPaymentsOrNull()?.also {
            keepLdkSendHashes(it, listedAt, recordsBefore, inFlightBefore, endedBefore) {
                !wasWiping && !isWiping && wipeCount.get() == wipesBefore
            }
        }
    }

    /**
     * Keeps the node's pending and paid sends once, so those made before sends were kept hold Spark too, and then any
     * that aren't kept, as one made with the wallet on another phone, and trims the ones listed failed only or paid
     * with an expired invoice. A send that may still be pending always holds Spark: one in flight, also one in flight
     * before the listing ([inFlightBefore]) that ended while it was read, or recorded after [recordsBefore] meanwhile,
     * can show an earlier failed attempt. One kept as failed or uncertain before the listing, [endedBefore], that it
     * shows as pending or paid is open again. Keeps nothing unless [isWalletCurrent].
     */
    private suspend fun keepLdkSendHashes(
        payments: List<PaymentDetails>,
        listedAt: Long,
        recordsBefore: Long,
        inFlightBefore: Set<String>,
        endedBefore: Set<String>,
        isWalletCurrent: () -> Boolean,
    ) {
        val outbound = payments.filter { it.direction == PaymentDirection.OUTBOUND }
        val sends = outbound.filter { it.status != PaymentStatus.FAILED }.sortedBy { it.latestUpdateTimestamp }
        val sendHashes = sends.mapNotNull { (it.kind as? PaymentKind.Bolt11)?.hash }
        cacheStore.seedLdkSendHashes(sendHashes, isWalletCurrent)
        cacheStore.seedRestoredLdkSendHashes(sendHashes, isWalletCurrent)
        val hashes = { status: PaymentStatus ->
            outbound.filter { it.status == status }
                .mapNotNullTo(mutableSetOf()) { (it.kind as? PaymentKind.Bolt11)?.hash?.lowercase() }
        }
        val recordedSince = ldkSendRecordedAt.filterValues { it > recordsBefore }.keys
        val pending = hashes(PaymentStatus.PENDING)
        val sentSince = ldkSendsInFlight.keys + inFlightBefore + recordedSince
        val live = pending + sentSince
        val paid = hashes(PaymentStatus.SUCCEEDED)
        val failed = hashes(PaymentStatus.FAILED) - paid - live
        val listed = outbound.mapNotNullTo(mutableSetOf()) { (it.kind as? PaymentKind.Bolt11)?.hash?.lowercase() }
        val failedAt = outbound.filter { it.status == PaymentStatus.FAILED }.mapNotNull { payment ->
            val hash = (payment.kind as? PaymentKind.Bolt11)?.hash?.lowercase()
            hash?.let { it to payment.latestUpdateTimestamp.toEpochSeconds() }
        }.toMap()
        // Once the kept sends were complete only a later one can be missing, so no older invoice is read again.
        val completeAt = cacheStore.data.first().ldkSendHashesCompleteAt
        val newSince = completeAt?.let { it - LISTED_AGAIN_SECS } ?: 0L
        val expiries = sends
            .filter { it.latestUpdateTimestamp.toEpochSeconds() >= newSince }
            .mapNotNull { it.kind as? PaymentKind.Bolt11 }
            .groupBy({ it.hash.lowercase() }, { it.bolt11?.let(::invoiceExpiresAt) })
            .mapValues { (_, expiresAt) -> expiresAt.filterNotNull().maxOrNull() }
        // A send recorded while the listing was read or trimmed keeps its hash and its record.
        cacheStore.trimLdkSendHashes(
            paid = paid - live,
            failed = failed,
            listed = listed,
            live = live,
            sends = ListedLdkSends(expiries, listedAt, isWhole = completeAt == null, failedAt = failedAt),
            reopened = endedBefore intersect (pending + paid) - sentSince,
            isWalletCurrent = isWalletCurrent,
        ) {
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

    /** Confirmations of an on-chain transaction this wallet sent or received, 0 while unconfirmed. */
    suspend fun onchainConfirmations(txid: String): UInt? = withContext(bgDispatcher) {
        val kind = lightningService.listPayments()
            ?.map { it.kind }
            ?.filterIsInstance<PaymentKind.Onchain>()
            ?.firstOrNull { it.txid.equals(txid, ignoreCase = true) } ?: return@withContext null
        val confirmed = kind.status as? ConfirmationStatus.Confirmed ?: return@withContext 0u
        val tip = _lightningState.value.block()?.height ?: return@withContext null
        if (tip < confirmed.height) 0u else tip - confirmed.height + 1u
    }

    /** The node's record of paying [paymentHash], for the last check before a send, on the node's queue. */
    fun nodePayment(paymentHash: String): PaymentDetails? = lightningService.payment(paymentHash)

    /** The node's payment of [paymentHash] if it went through, see [LightningService.paidSend]. */
    suspend fun paidNodeSend(paymentHash: String): PaymentDetails? = lightningService.paidSend(paymentHash)

    /**
     * Whether the last attempt to pay [paymentHash] can still go through, or did, so that a failure that the node, or
     * with [isOfSpark] Spark, told of is an earlier attempt's. Also true when the node can't say.
     */
    suspend fun canStillPay(paymentHash: String, isOfSpark: Boolean = false): Boolean {
        // After a restart only the hold tells that the node has the last one.
        val isOfNode = isLdkSend(paymentHash) || isNodeSendUncertain(paymentHash, sent = null)
        val sent = if (isOfNode) lightningService.sentPayment(paymentHash) else null
        if (isOfNode && (sent?.status != PaymentStatus.FAILED || isNodeSendUncertain(paymentHash, sent))) return true
        // Asked last, as Spark can take the payment over while the node is asked.
        return if (isOfSpark) hasSparkRetry(paymentHash) else isSparkSend(paymentHash)
    }

    // In this order, as a paid send is noted as told before its hold ends.
    private fun hasSparkRetry(paymentHash: String): Boolean =
        sparkRepo.holdsSend(paymentHash) || sparkRepo.isToldPaid(paymentHash)

    /** The success of the send of [paymentHash] if Spark told it as paid in this launch, also before its list does. */
    fun toldSparkSuccess(paymentHash: String): Event.PaymentSuccessful? =
        sparkRepo.toldSuccess(paymentHash) as? Event.PaymentSuccessful

    /** The sats, without the fee, that the send of [paymentHash] sent if Spark told it as paid in this launch. */
    fun toldSparkSats(paymentHash: String): ULong? = sparkRepo.toldPaidSats(paymentHash)

    /** The sats, without the fee, of the node's own send of [paymentHash], unless it has none or that one failed. */
    suspend fun nodeSentSats(paymentHash: String): ULong? =
        lightningService.sentPayment(paymentHash)?.takeIf { it.status != PaymentStatus.FAILED }
            ?.amountMsat?.let(::msatFloorOf)

    /** Whether Spark told [paymentHash] as paid while the send authorized at [mark] was never handed to it. */
    fun isPaidByEarlierSparkSend(paymentHash: String, mark: Long): Boolean =
        sparkRepo.isPaidByEarlierSend(paymentHash, mark)

    suspend fun listPaymentsOrNull(): List<PaymentDetails>? = withContext(bgDispatcher) {
        lightningService.listPayments()
    }

    /**
     * Publishes current channels and, with [awaitUsable], waits for one to become usable, or with [amountSats] for
     * enough of them to send that, when all together can. Without [awaitUsable] the call returns once the channels are
     * published, for a payment another rail (Spark) already covers.
     */
    suspend fun waitForUsableChannels(
        awaitUsable: Boolean = true,
        amountSats: ULong? = null,
    ) = withContext(bgDispatcher) {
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
        if (state.channels.isEmpty()) {
            delayNoUsableChannelsFeedback()
            return@withContext
        }
        if (state.hasUsableChannels() && !state.awaitsOtherChannels(amountSats)) return@withContext

        Logger.info("Waiting for usable channels before sending payment", context = TAG)

        val finalState = awaitUsableChannels(amountSats) ?: run {
            Logger.warn("Timed out waiting for usable channels", context = TAG)
            return@withContext
        }

        if (!finalState.nodeLifecycleState.canRun() || finalState.channels.isEmpty()) {
            delayNoUsableChannelsFeedback()
        }
    }

    private suspend fun awaitUsableChannels(amountSats: ULong?): LightningState? =
        withTimeoutOrNull(CHANNELS_USABLE_TIMEOUT) {
            while (!_lightningState.value.shouldStopWaitingForUsableChannels()) {
                // Another look can find a usable one meanwhile, so this one doesn't sleep past that.
                withTimeoutOrNull(CHANNELS_USABLE_POLL_DELAY) { _lightningState.first { it.hasUsableChannels() } }
                    ?: refreshChannelsAndPeers()
            }
            while (_lightningState.value.awaitsOtherChannels(amountSats)) {
                withTimeoutOrNull(CHANNELS_USABLE_POLL_DELAY) {
                    _lightningState.first { !it.awaitsOtherChannels(amountSats) }
                } ?: refreshChannelsAndPeers()
            }
            _lightningState.value
        }

    /**
     * Re-reads the channels of a node that just started, whose channels are published, until all that are ready are
     * usable, for a while at most. No node event tells when a peer is back, so without this it is known only after the
     * first full sync.
     */
    private fun followStartedChannels() {
        val following = scope.launch {
            withTimeoutOrNull(CHANNELS_USABLE_TIMEOUT) {
                while (_lightningState.value.isWaitingForPeer()) {
                    delay(STARTED_CHANNELS_POLL_DELAY)
                    refreshChannelsAndPeers()
                }
            }
        }
        startedChannels.getAndSet(following)?.cancel()
    }

    // Before the node goes, also a read under way: it would publish what is left of the node meanwhile.
    private suspend fun stopFollowingStartedChannels() {
        startedChannels.getAndSet(null)?.cancelAndJoin()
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

    private fun LightningState.isWaitingForPeer() =
        nodeLifecycleState.canRun() && channels.any { it.isChannelReady && !it.isUsable }

    private fun LightningState.shouldStopWaitingForLoadedChannels() =
        !nodeLifecycleState.canRun() || nodeLifecycleState.isRunning() || channels.isNotEmpty()

    private fun LightningState.shouldStopWaitingForUsableChannels() =
        !nodeLifecycleState.canRun() || channels.isEmpty() || hasUsableChannels()

    /** Once a channel was usable, whether [amountSats] waits for more, also when that one isn't any longer. */
    private fun LightningState.awaitsOtherChannels(amountSats: ULong?): Boolean {
        if (amountSats == null || !nodeLifecycleState.canRun() || !channels.awaitsUsable(amountSats)) return false
        // They can't come back offline, and aren't needed once Spark can pay.
        return connectivityRepo.isOnline.value != ConnectivityState.DISCONNECTED && !sparkRepo.canSend(amountSats)
    }

    private suspend fun delayNoUsableChannelsFeedback() {
        delay(NO_USABLE_CHANNELS_FEEDBACK_DELAY)
    }

    suspend fun sendOnChain(
        address: Address,
        sats: ULong,
        speed: TransactionSpeed? = null,
        utxosToSpend: List<SpendableUtxo>? = null,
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
        recheckBeforeSubmission: suspend () -> Unit = {},
        onPrepared: suspend (Txid) -> Unit = {},
        paykitAttemptId: String? = null,
    ): Result<OnchainSendOutcome> = executeWhenNodeRunning("sendOnChain") {
        requireWalletRestoreComplete()
        require(address.isNotEmpty()) { "Send address cannot be empty" }

        // Recovery must remain reachable when observing the original transaction makes sync fail.
        val retainedAttempt = runSuspendCatching { onchainSendAttemptStore.current() }.getOrElse {
            return@executeWhenNodeRunning Result.failure(it)
        }
        if (retainedAttempt?.blocksNextSend == true) {
            return@executeWhenNodeRunning Result.failure(OnchainSendBlockedError(retainedAttempt))
        }

        // Ensure wallet is synced before sending to have up-to-date state
        ensureSyncedBeforeSend().onFailure {
            return@executeWhenNodeRunning Result.failure(it)
        }

        val transactionSpeed = speed ?: settingsStore.data.first().defaultTransactionSpeed
        val satsPerVByte = getFeeRateForSpeed(transactionSpeed, feeRates).getOrThrow()

        Logger.debug(
            "sendOnChain: sats=$sats, isTransfer=$isTransfer, isMaxAmount=$isMaxAmount, satsPerVByte=$satsPerVByte",
            context = TAG,
        )

        // a drain spends everything spendable after the sync, so a send only drains while that still equals sats
        val isDrain = isMaxAmount && (isTransfer || sats == maxSendOnchainAt(address, satsPerVByte))

        // transfer send-all: skip UTXO selection to avoid LDK buffer; else use passed or auto-selected
        val utxosForSend = when {
            isTransfer && isMaxAmount -> null
            utxosToSpend == null -> determineUtxosToSpend(sats, satsPerVByte)
            // Coins picked automatically on a review before the sync may be spent by now, so they are picked again;
            // coins the user picked stay as picked
            settingsStore.data.first().coinSelectAuto && !areStillSpendable(utxosToSpend) ->
                determineUtxosToSpend(sats, satsPerVByte)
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
                paykitAttemptId = paykitAttemptId,
            )
        }.getOrElse {
            val error = if (it is OnchainSendBlockedError || it is OnchainSendAttemptUnreadableError) {
                it
            } else {
                OnchainSendNotDispatchedError(it)
            }
            return@executeWhenNodeRunning Result.failure(error)
        }
        val preparedResult = try {
            runSuspendCatching {
                requireWalletRestoreComplete()
                lightningService.prepareOnchainSend(
                    address,
                    sats,
                    satsPerVByte,
                    utxosForSend,
                    isDrain,
                    attempt.walletIndex,
                    paymentDeadlineAt,
                )
                    .also { prepared ->
                        checkPreparedSpend(prepared.receipt, sats, isDrain, isTransfer, utxosForSend)
                        if (approvedMiningFeeSats != null) {
                            checkApprovedSpend(prepared, sats, satsPerVByte, approvedMiningFeeSats, reviewHigherFee)
                        }
                        // Preparing suspends, so a payment request is authorized again before its receipt is kept.
                        var isAuthorized = false
                        try {
                            recheckBeforeSubmission()
                            // Its txid is known before it goes out, so a caller can find it after a crash.
                            onPrepared(prepared.receipt.txid)
                            isAuthorized = true
                        } finally {
                            // A refused send frees its inputs and change now, not when its handle is collected.
                            if (!isAuthorized) prepared.release()
                        }
                        onchainSendAttemptStore.retainPreparedReceipt(
                            attempt.attemptId,
                            attempt.walletIndex,
                            prepared.receipt.copy(feeRateSatsPerVByte = satsPerVByte),
                            isRecovery = false,
                        )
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
            return@executeWhenNodeRunning Result.failure(OnchainSendNotDispatchedError(it))
        }
        val submitted = submitPreparedSend(attempt, prepared, recheckBeforeSubmission).getOrElse {
            return@executeWhenNodeRunning Result.failure(it)
        }
        val winningOutcome = submitted.outcome
        if (winningOutcome !is OnchainSendOutcome.Accepted) return@executeWhenNodeRunning Result.success(winningOutcome)
        val recorded = submitted.recorded
        val txId = winningOutcome.txid
        runSuspendCatching { onBroadcast(txId) }
            .onFailure { Logger.warn("Failed to continue accepted on-chain send", it, context = TAG) }

        runSuspendCatching { finishOnchainSendLocally(recorded) }
            .onFailure { Logger.warn("Failed to finish accepted on-chain send locally", it, context = TAG) }
        if (!submitted.isPersisted) {
            runSuspendCatching {
                val durable = requireNotNull(onchainSendAttemptStore.currentDurable())
                check(
                    durable.attemptId == recorded.attemptId && durable.walletId == recorded.walletId &&
                        durable.hasPositiveEvidence && durable.txid.equals(txId, true)
                ) {
                    "Accepted on-chain outcome repair is not durable"
                }
            }.getOrElse {
                return@executeWhenNodeRunning Result.failure(OnchainSendPendingError(it, txId))
            }
        }
        runSuspendCatching { syncState() }
            .onFailure { Logger.warn("Failed to sync after accepted on-chain send", it, context = TAG) }
        Result.success(winningOutcome.copy(amountSats = recorded.amountSats.takeIf { recorded.isMaxAmount }))
    }

    /**
     * Submits [prepared], saves what came of it and lists the deposit of an accepted send that funds Spark. A caller
     * that leaves meanwhile doesn't end this, as a total read after that would miss what left Savings.
     */
    private suspend fun submitPreparedSend(
        attempt: OnchainSendAttempt,
        prepared: PreparedOnchainSend,
        recheckBeforeSubmission: suspend () -> Unit,
    ): Result<SubmittedOnchainSend> = withContext(NonCancellable) {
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
                        // Saving and the wait for the node's queue suspend, so the caller is asked once more, last.
                        recheckBeforeSubmission()
                        dispatchStarted = true
                    }
                },
            )
        }.getOrElse { error ->
            if (error is OnchainSendNotDispatchedError) {
                prepared.release()
                runSuspendCatching {
                    onchainSendAttemptStore.releaseBeforeDispatch(attempt.attemptId, attempt.walletIndex)
                }.onFailure { Logger.warn("Failed to clear unsubmitted preparation", it, context = TAG) }
                return@withContext Result.failure(error)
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
                return@withContext Result.failure(OnchainSendNotDispatchedError(error))
            } else {
                return@withContext Result.failure(OnchainSendPendingError(error, prepared.receipt.txid))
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
                return@withContext Result.failure(OnchainSendPendingError(error, prepared.receipt.txid))
            }
        }
        val winningOutcome = if (recorded.hasPositiveEvidence) {
            OnchainSendOutcome.Accepted(requireNotNull(recorded.txid))
        } else {
            outcome
        }
        if (winningOutcome is OnchainSendOutcome.Accepted) listSparkDeposit(winningOutcome.txid, recorded)
        Result.success(SubmittedOnchainSend(winningOutcome, recorded, outcomePersisted))
    }

    /** Lists the deposit of [send], accepted in [txid], if it funds Spark. */
    private fun listSparkDeposit(txid: Txid, send: OnchainSendAttempt) {
        if (send.isSparkFunding) sparkRepo.onDepositBroadcast(txid, send.amountSats)
    }

    private suspend fun maxSendOnchainAt(address: Address, satsPerVByte: ULong): ULong? = runSuspendCatching {
        val spendableSats = getBalancesAsync().getOrThrow().spendableOnchainBalanceSats
        if (spendableSats == 0uL) return@runSuspendCatching 0uL

        val fee = lightningService.estimateSendAllFee(address, satsPerVByte)
        spendableSats.safe() - fee.safe()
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
        prepared.orRelease { awaitReview(prepared) { reviewHigherFee(receipt) } }
    }

    /**
     * Waits for [review], which returns once this exact [prepared] send is approved and throws to send nothing. A node
     * that stops meanwhile can no longer submit it, so the review ends there.
     */
    private suspend fun awaitReview(prepared: PreparedOnchainSend, review: suspend () -> Unit) {
        reviewedPreparedSend.set(prepared)
        try {
            val isApproved = coroutineScope {
                val approval = async { review() }
                val stop = async { _lightningState.first { !it.nodeLifecycleState.isRunning() } }
                select {
                    approval.onAwait { true }
                    stop.onAwait { false }
                }.also {
                    approval.cancel()
                    stop.cancel()
                }
            }
            // Nothing of a send its node cannot submit is persisted.
            if (!isApproved || !prepared.isUsable) throw OnchainSendReviewInterruptedError()
        } finally {
            reviewedPreparedSend.compareAndSet(prepared, null)
        }
    }

    private fun checkPreparedSpend(
        receipt: OnchainPreparedReceipt,
        sats: ULong,
        isDrain: Boolean,
        isTransfer: Boolean,
        utxosForSend: List<SpendableUtxo>?,
    ) {
        when {
            // a drain also sweeps coins synced after the recheck, so it must still match sats
            isDrain -> if (!isTransfer) {
                check(receipt.amountSats == sats) {
                    "Drain amount '${receipt.amountSats}' differs from confirmed '$sats'"
                }
            }

            utxosForSend != null -> check(
                receipt.inputs.toSet() == utxosForSend.map {
                    OnchainSendInput(it.outpoint.txid, it.outpoint.vout)
                }.toSet()
            )
        }
    }

    private val recoveryCoordinator by lazy {
        OnchainSendCoordinator(
            onchainSendAttemptStore,
            object : OnchainPreparedSender {
                override suspend fun prepareInitial(attempt: OnchainSendAttempt): PreparedOnchainSend =
                    error("Initial sends use sendOnChain admission")

                override suspend fun prepareRecovery(
                    attempt: OnchainSendAttempt,
                    feeRateSatsPerVByte: ULong,
                    paymentDeadlineAt: Instant?,
                ): PreparedOnchainSend {
                    val inputs = requireNotNull(attempt.originalInputs)
                    // The saved signed receipt is the input identity. Native preparation resolves
                    // the actual values and spendability; never replace missing inputs from a fresh list.
                    val selected = inputs.map { input ->
                        SpendableUtxo(OutPoint(input.txid, input.vout), 0uL)
                    }
                    requireWalletRestoreComplete()
                    return guardPreparedBroadcast(
                        lightningService.prepareOnchainSend(
                            attempt.address,
                            attempt.amountSats,
                            feeRateSatsPerVByte,
                            selected,
                            false,
                            attempt.walletIndex,
                            paymentDeadlineAt,
                        )
                    )
                }
            },
            bgDispatcher
        )
    }

    suspend fun retryOriginalOnchainSend(
        attemptId: String,
        walletId: String,
        feeRateSatsPerVByte: ULong,
        recheckBeforeSubmission: suspend () -> Unit = {},
        approvePrepared: suspend (OnchainPreparedReceipt) -> Unit = {},
        authorizeOriginal: suspend (OnchainSendAttempt) -> Unit,
    ): Result<OnchainSendOutcome> = executeWhenNodeRunning("retryOriginalOnchainSend") {
        requireWalletRestoreComplete()
        val result = recoveryCoordinator.retryOriginal(
            attemptId,
            walletId,
            feeRateSatsPerVByte,
            recheckBeforeSubmission,
            approvePrepared,
            onAccepted = ::listSparkDeposit,
            authorizeOriginal,
        )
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
                return@executeWhenNodeRunning Result.failure(OnchainSendPendingError(it, accepted.txid))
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
            feeRate = attempt.winningFeeRateSatsPerVByte,
            isTransfer = attempt.isTransfer,
            channelId = attempt.channelId ?: "",
        )
        preActivityMetadataRepo.addPreActivityMetadata(preActivityMetadata).getOrThrow()
        coreService.activity.createSentOnchainActivityFromSendResult(
            txid = txId,
            address = attempt.address,
            amount = attempt.amountSats,
            fee = fee,
            feeRate = attempt.winningFeeRateSatsPerVByte,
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
                attempt.winningFeeRateSatsPerVByte
            )
        }
        check(coreService.activity.getOnchainActivityByTxId(txId, attempt.walletId) != null) {
            "Accepted on-chain transaction has no durable local activity"
        }
    }

    private suspend fun winningCandidateFee(attempt: OnchainSendAttempt): ULong? =
        attempt.candidateMiningFees[requireNotNull(attempt.txid).lowercase()]
            ?: lightningService.observedOriginalSendFee(attempt)

    private fun scheduleOrdinaryFollowupRetry() {
        val previous = ordinaryFollowupRetryJob.get()
        if (previous?.isActive == true) return
        val retry = scope.launch(start = CoroutineStart.LAZY) {
            repeat(3) {
                delay(1.seconds)
                if (!_lightningState.value.nodeLifecycleState.isRunning()) return@launch
                val attempt = runSuspendCatching { onchainSendAttemptStore.current() }.getOrNull() ?: return@launch
                if (!attempt.hasPositiveEvidence || attempt.localFollowupComplete) {
                    return@launch
                }
                completeAcceptedOrdinaryFollowup(requireNotNull(attempt.txid))
            }
        }
        if (ordinaryFollowupRetryJob.compareAndSet(previous, retry)) retry.start() else retry.cancel()
    }

    suspend fun completeAcceptedOrdinaryFollowup(txid: String) {
        val attempt = onchainSendAttemptStore.current()
        // A Paykit v0.1 request's proof is no longer sent, so its accepted send finishes like an ordinary one.
        if (attempt != null && attempt.txid.equals(txid, ignoreCase = true) && attempt.hasPositiveEvidence) {
            runSuspendCatching {
                finishOnchainSendLocally(attempt)
                onchainSendAttemptStore.markLocalFollowupComplete(attempt.attemptId, attempt.walletIndex)
            }.onFailure { Logger.warn("Failed to finish accepted ordinary send locally", it, context = TAG) }
        }
    }

    /** Finishes an accepted transfer locally; [orderId] is null for a transfer that funds the Spark wallet. */
    suspend fun completeAcceptedTransferFollowup(orderId: String?, txid: String) {
        val attempt = onchainSendAttemptStore.current() ?: return
        if (attempt.isTransfer && attempt.orderId == orderId && attempt.txid.equals(txid, ignoreCase = true) &&
            attempt.hasPositiveEvidence
        ) {
            finishOnchainSendLocally(attempt)
            onchainSendAttemptStore.markLocalFollowupComplete(attempt.attemptId, attempt.walletIndex)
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
    fun followRecoveredSparkFunding(attempt: OnchainSendAttempt) {
        if (!attempt.isSparkFunding || !attempt.hasPositiveEvidence) return
        val txid = attempt.txid ?: return
        sparkRepo.onDepositBroadcast(txid, attempt.amountSats)
        // The funding screen may already follow the claim at the speed the user chose.
        if (sparkRepo.depositClaims.value[txid] == null) sparkRepo.waitForMatureClaim(txid)
    }

    // A change signal only: consumers must reread and validate the original attempt.
    val onchainSendAttemptUpdates get() = onchainSendAttemptStore.backupStateVersion

    suspend fun currentOnchainSendAttempt(): OnchainSendAttempt? = onchainSendAttemptStore.current()

    /** The wallet whose send journal [currentOnchainSendAttempt] reads. */
    val currentWalletIndex: Int get() = lightningService.currentWalletIndex

    /** Syncs the on-chain wallet, then checks that none of the attempt's candidates reached the mempool or chain. */
    override suspend fun onchainCandidatesNeverReachedNetwork(attempt: OnchainSendAttempt): Boolean =
        onchainCandidatesNeverReachedNetwork(attempt, ABANDON_SYNC_TIMEOUT)

    suspend fun onchainCandidatesNeverReachedNetwork(
        attempt: OnchainSendAttempt,
        timeout: Duration,
    ): Boolean {
        // The requested sync runs after any sync already in flight, one at a time, so its success proves a
        // fresh view. Failing that, an on-chain sync that finishes later than the one read here also counts.
        val previousSync = lightningService.status?.latestOnchainWalletSyncTimestamp ?: 0uL
        // The sync blocks and ignores cancellation, so it runs apart and the wait keeps its limit.
        val requestedSyncSucceeded = AtomicBoolean(false)
        scope.launch { if (runSuspendCatching { lightningService.sync() }.isSuccess) requestedSyncSucceeded.set(true) }
        withTimeoutOrNull(timeout) {
            while (true) {
                val latestSync = lightningService.status?.latestOnchainWalletSyncTimestamp
                if (isOnchainSyncAfter(latestSync, previousSync, requestedSyncSucceeded.get())) break
                delay(500.milliseconds)
            }
        } ?: throw OnchainSendAbandonSyncError()
        return lightningService.walletKnowsNoCandidate(attempt)
    }

    override suspend fun walletKnowsTransaction(txid: String): Boolean = lightningService.walletKnowsTransaction(txid)

    override suspend fun originalCoinSpentElsewhere(attempt: OnchainSendAttempt): Boolean =
        lightningService.originalCoinSpentElsewhere(attempt)

    override suspend fun prepareRelease(attempt: OnchainSendAttempt): PreparedOnchainSend {
        requireWalletRestoreComplete()
        val address = addressReservationRepo.get().nextSavingsAddress().getOrThrow()
        return guardPreparedBroadcast(lightningService.prepareRelease(attempt, address))
    }

    private fun guardPreparedBroadcast(prepared: PreparedOnchainSend): PreparedOnchainSend =
        PreparedOnchainSend(
            prepared.receipt,
            isCurrent = { prepared.isUsable },
            discard = prepared::release,
        ) { beforeDispatch ->
            requireWalletRestoreComplete()
            prepared.broadcast {
                requireWalletRestoreComplete()
                beforeDispatch()
                requireWalletRestoreComplete()
            }
        }

    suspend fun recordOnchainRelease(expected: OnchainSendAttempt, txid: String): OnchainSendAttempt? =
        onchainSendAttemptStore.recordRelease(expected, txid)

    suspend fun approveOnchainRelease(expected: OnchainSendAttempt): OnchainSendAttempt? =
        onchainSendAttemptStore.approveRelease(expected)

    suspend fun abandonUnbroadcastOnchainSend(
        expected: OnchainSendAttempt,
        removeOriginalProof: suspend (OnchainSendAttempt) -> Boolean,
    ): Boolean = onchainSendAttemptStore.abandonUnbroadcast(expected, removeOriginalProof)

    /** Whether [attempt] pays a Spark exit's funding address, current or earlier, or the exit cannot be read. */
    suspend fun isSparkExitFunding(attempt: OnchainSendAttempt): Boolean = withContext(bgDispatcher) {
        SparkExitFundingRelease.isFundingOfStoredExit(attempt)
    }

    /** Whether the order, request or exit [attempt] pays has ended, so its unconfirmed send may be released. */
    suspend fun onchainSendHasEnded(attempt: OnchainSendAttempt): Boolean = withContext(bgDispatcher) {
        SparkExitFundingRelease.hasEnded(attempt)
    }

    /**
     * Releases [attempt] once the order or Spark exit it pays has ended and none of its transactions reached the
     * network: it sends its coins back to the wallet, after [approveRelease] approves the release receipt. A Paykit
     * payment may be canceled at any time, and [notePaykitRelease] keeps that right before the wallet lets go of it;
     * it is null for any other send.
     */
    suspend fun releaseEndedOnchainSend(
        attempt: OnchainSendAttempt,
        approveRelease: suspend (OnchainPreparedReceipt) -> Unit,
        notePaykitRelease: ((OnchainSendAttempt) -> Unit)? = null,
    ): Result<Unit> = withContext(bgDispatcher) {
        runSuspendCatching {
            if (!(notePaykitRelease != null && attempt.canBeAbandoned) && !SparkExitFundingRelease.hasEnded(attempt)) {
                throw OnchainSendAbandonRefusedError(requestOpen = true)
            }
            val pendingRelease = attempt.releaseTxid
            if (pendingRelease != null && walletKnowsTransaction(pendingRelease)) {
                return@runSuspendCatching finishRelease(attempt, notePaykitRelease)
            }
            if (!onchainCandidatesNeverReachedNetwork(attempt)) {
                throw OnchainSendAbandonRefusedError(requestOpen = false)
            }
            // A coin is already spent: an earlier release or another transaction made the original unconfirmable.
            if (originalCoinSpentElsewhere(attempt)) {
                val approved = approveOnchainRelease(attempt) ?: throw OnchainSendBlockedError(attempt)
                return@runSuspendCatching finishRelease(approved, notePaykitRelease)
            }
            val prepared = prepareRelease(attempt)
            val recorded = prepared.orRelease {
                check(releaseOutbids(prepared.receipt, attempt))
                awaitReview(prepared) { approveRelease(prepared.receipt) }
                // Not before the user's yes: a payment whose release is approved can't be sent again.
                val approved = approveOnchainRelease(attempt) ?: throw OnchainSendBlockedError(attempt)
                recordOnchainRelease(approved, prepared.receipt.txid) ?: throw OnchainSendBlockedError(attempt)
            }
            when (prepared.broadcast()) {
                is OnchainSendOutcome.Accepted -> finishRelease(recorded, notePaykitRelease)
                // A conflicting candidate may be in a mempool; keep the guard until a sync resolves it.
                is OnchainSendOutcome.Rejected -> throw OnchainSendAbandonRefusedError(requestOpen = false)
                is OnchainSendOutcome.Unknown -> throw OnchainSendAbandonPendingError()
            }
        }
    }

    private suspend fun finishRelease(attempt: OnchainSendAttempt, notePaykitRelease: ((OnchainSendAttempt) -> Unit)?) {
        val isReleased = abandonUnbroadcastOnchainSend(attempt) {
            notePaykitRelease?.invoke(it)
            true
        }
        if (!isReleased) throw OnchainSendBlockedError(attempt)
        Logger.info("Released on-chain payment '${attempt.txid}' through '${attempt.releaseTxid}'", context = TAG)
    }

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
            finishOnchainSendLocally(attempt)
            onchainSendAttemptStore.markLocalFollowupComplete(attempt.attemptId, attempt.walletIndex)
        }
    }

    private suspend fun areStillSpendable(utxos: List<SpendableUtxo>): Boolean {
        val spendable = lightningService.listSpendableOutputs().getOrNull()?.map { it.outpoint }?.toSet() ?: return true
        return (utxos.isNotEmpty() && utxos.all { it.outpoint in spendable }).also {
            if (!it) Logger.info("Picked UTXOs were spent during the sync, picking again", context = TAG)
        }
    }

    suspend fun determineUtxosToSpend(
        sats: ULong,
        satsPerVByte: ULong,
    ): List<SpendableUtxo>? = withContext(bgDispatcher) {
        return@withContext runCatching {
            val settings = settingsStore.data.first()
            if (settings.coinSelectAuto) {
                val coinSelectionPreference = settings.coinSelectPreference
                val allSpendableUtxos = lightningService.listSpendableOutputs().getOrThrow()

                if (coinSelectionPreference == CoinSelectionPreference.Consolidate) {
                    Logger.debug("Consolidating by spending all ${allSpendableUtxos.size} UTXOs", context = TAG)
                    return@withContext allSpendableUtxos
                }

                val coinSelectionAlgorithm = coinSelectionPreference.toCoinSelectAlgorithm().getOrThrow()

                Logger.debug("Selecting UTXOs with algorithm: $coinSelectionAlgorithm for sats: $sats", context = TAG)
                Logger.verbose("All spendable UTXOs(${allSpendableUtxos.size}): $allSpendableUtxos", context = TAG)

                lightningService.selectUtxosWithAlgorithm(
                    targetAmountSats = sats,
                    algorithm = coinSelectionAlgorithm,
                    satsPerVByte = satsPerVByte,
                    utxos = allSpendableUtxos,
                ).onSuccess {
                    Logger.debug("Selected ${it.size} UTXOs", context = TAG)
                }.getOrThrow()
            } else {
                null // let ldk-node handle utxos
            }
        }.getOrNull()
    }

    suspend fun getPayments(): Result<List<PaymentDetails>> = executeWhenNodeRunning("getPayments") {
        val payments = lightningService.listPayments()
            ?: return@executeWhenNodeRunning Result.failure(GetPaymentsError())
        Result.success(payments)
    }

    /** When the node last synced its on-chain wallet, also by itself, in this run or an earlier one. */
    val lastOnchainSyncAt: Instant?
        get() = lightningService.status?.latestOnchainWalletSyncTimestamp?.let { Instant.fromEpochSeconds(it.toLong()) }

    suspend fun getAddressBalance(address: String): Result<ULong> = executeWhenNodeRunning("getAddressBalance") {
        runCatching {
            lightningService.getAddressBalance(address)
        }
    }

    suspend fun listSpendableOutputs(): Result<List<SpendableUtxo>> = executeWhenNodeRunning("listSpendableOutputs") {
        lightningService.listSpendableOutputs()
    }

    suspend fun selectUtxosWithAlgorithm(
        targetAmountSats: ULong,
        satsPerVByte: ULong,
        algorithm: CoinSelectionAlgorithm = CoinSelectionAlgorithm.LARGEST_FIRST,
        utxos: List<SpendableUtxo>? = null,
    ): Result<List<SpendableUtxo>> = executeWhenNodeRunning("selectUtxosWithAlgorithm") {
        lightningService.selectUtxosWithAlgorithm(
            targetAmountSats = targetAmountSats,
            satsPerVByte = satsPerVByte,
            algorithm = algorithm,
            utxos = utxos,
        )
    }

    /** The fee of sending [amountSats] to [address] at [satsPerVByte], with no fee rate fetch and no fallback. */
    suspend fun calculateTotalFeeAtRate(
        address: Address,
        amountSats: ULong,
        satsPerVByte: ULong,
        utxosToSpend: List<SpendableUtxo>?,
    ): Result<ULong> = withContext(bgDispatcher) {
        runSuspendCatching { lightningService.calculateTotalFee(address, amountSats, satsPerVByte, utxosToSpend) }
    }

    suspend fun calculateTotalFee(
        amountSats: ULong,
        address: Address? = null,
        speed: TransactionSpeed? = null,
        utxosToSpend: List<SpendableUtxo>? = null,
        feeRates: FeeRates? = null,
        /** False when a placeholder fee would be shown as the real one: any error then fails the call. */
        allowFallback: Boolean = true,
    ): Result<ULong> = withContext(bgDispatcher) {
        runCatching {
            val transactionSpeed = speed ?: settingsStore.data.first().defaultTransactionSpeed
            val satsPerVByte = getFeeRateForSpeed(transactionSpeed, feeRates).getOrThrow()
            val addressOrDefault = address ?: cacheStore.data.first().onchainAddress

            val fee = lightningService.calculateTotalFee(
                address = addressOrDefault,
                amountSats = amountSats,
                satsPerVByte = satsPerVByte,
                utxosToSpend = utxosToSpend,
            )
            return@runCatching fee
        }.recoverCatching {
            if (it is CancellationException || !allowFallback) throw it
            val fallbackFee = 1000uL
            Logger.warn("calculateTotalFee error, using fallback of '$fallbackFee'", it, context = TAG)
            return@recoverCatching fallbackFee
        }
    }

    /** Estimates the fee for a send-all (drain) transaction */
    suspend fun estimateSendAllFee(
        address: Address? = null,
        speed: TransactionSpeed? = null,
        feeRates: FeeRates? = null,
    ): Result<ULong> = withContext(bgDispatcher) {
        runCatching {
            val transactionSpeed = speed ?: settingsStore.data.first().defaultTransactionSpeed
            val satsPerVByte = getFeeRateForSpeed(transactionSpeed, feeRates).getOrThrow()
            val addressOrDefault = address ?: cacheStore.data.first().onchainAddress
            lightningService.estimateSendAllFee(address = addressOrDefault, satsPerVByte = satsPerVByte)
        }
    }

    /** Max onchain amount sendable at [speed], i.e. the spendable balance minus the send-all mining fee */
    suspend fun estimateMaxSendOnchain(
        address: Address? = null,
        speed: TransactionSpeed? = null,
        feeRates: FeeRates? = null,
    ): Result<ULong> = withContext(bgDispatcher) {
        runSuspendCatching {
            val spendableSats = getBalancesAsync().getOrThrow().spendableOnchainBalanceSats
            if (spendableSats == 0uL) return@runSuspendCatching 0uL

            val fee = estimateSendAllFee(address = address, speed = speed, feeRates = feeRates).getOrThrow()
            spendableSats.safe() - fee.safe()
        }
    }

    suspend fun getFeeRates(): Result<FeeRates> = withContext(bgDispatcher) {
        coreService.blocktank.getFees()
    }

    /** The fee rates, and whether the fee service just gave them. */
    suspend fun fetchFeeRates(): Result<FetchedFeeRates> = withContext(bgDispatcher) {
        runSuspendCatching { coreService.blocktank.fetchFees().getOrThrow() }
            .onFailure { Logger.error("Failed to fetch fee rates", it, context = TAG) }
    }

    suspend fun getFeeRateForSpeed(
        speed: TransactionSpeed,
        feeRates: FeeRates? = null,
    ): Result<ULong> = withContext(bgDispatcher) {
        runCatching {
            // A custom speed has its rate already, so none are asked for.
            if (speed is TransactionSpeed.Custom) return@runCatching speed.satsPerVByte.toULong()
            val fees = feeRates ?: coreService.blocktank.getFees().getOrThrow()
            val satsPerVByte = fees.getSatsPerVByteFor(speed)
            satsPerVByte.toULong()
        }.onFailure {
            if (it !is CancellationException) {
                Logger.error("getFeeRateForSpeed error: speed: '$speed'", it, context = TAG)
            }
        }
    }

    suspend fun calculateCpfpFeeRate(
        parentTxId: Txid,
    ): Result<ULong> = executeWhenNodeRunning("calculateCpfpFeeRate") {
        Result.success(lightningService.calculateCpfpFeeRate(parentTxId).toSatPerVbCeil())
    }

    suspend fun openChannel(
        peer: PeerDetails,
        channelAmountSats: ULong,
        pushToCounterpartySats: ULong? = null,
        channelConfig: ChannelConfig? = null,
    ): Result<OpenChannelResult> = executeWhenNodeRunning("openChannel") {
        requireWalletRestoreComplete()
        lightningService.openChannel(peer, channelAmountSats, pushToCounterpartySats, channelConfig).also {
            syncState()
        }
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
            var listed: List<ChannelDetails>? = null
            val committed = _lightningState.updateAndGet {
                listed = getChannels()
                it.copy(
                    peers = getPeers().orEmpty().toImmutableList(),
                    channels = listed.orEmpty().toImmutableList(),
                )
            }
            if (committed.nodeLifecycleState.isRunning()) publishLastKnownChannels(listed)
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
        var listed: List<ChannelDetails>? = null
        val committed = _lightningState.updateAndGet {
            listed = getChannels()
            it.copy(
                nodeId = getNodeId().orEmpty(),
                nodeStatus = getStatus(),
                peers = getPeers().orEmpty().toImmutableList(),
                channels = listed.orEmpty().toImmutableList(),
                balances = getBalances(),
            )
        }
        if (committed.nodeLifecycleState.isRunning()) publishLastKnownChannels(listed)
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

    /** Whether Spark currently holds a synced, settled balance with no pending deposit or exit. */
    val isSparkBalanceSettled: Boolean get() = sparkRepo.state.value.isBalanceSettled

    /**
     * Whether Spending (LDK channels and Spark) is live and settled with no wiping, post-send read, unready/unusable
     * channel, unsettled Spark state, or node send that may be out. Such a send counts until its invoice expired, as
     * it can stay held for good. Returns false whenever node or Spark state is unknown or transitioning.
     */
    suspend fun areSpendingRailsSettled(onSyncHold: ((Flow<Boolean>) -> Unit)? = null): Boolean {
        val records = ldkSendRecords.get()
        val generation = wipeCount.get()
        val running = _lightningState.value.nodeLifecycleState.isRunning()
        if (!hasStableSpendingBalance() || hasUnexpiredUncertainSend()) return false
        if (running) {
            val payments = listPaymentsOrNull() ?: return false
            if (payments.any { it.direction == PaymentDirection.OUTBOUND && it.status == PaymentStatus.PENDING }) {
                return false
            }
        }
        if (sparkRepo.state.value.isSupported && !sparkRepo.hasOnlySettledSends(onSyncHold)) return false
        if (running) {
            // An inbound payment can reach the node before the next state refresh.
            val live = runCatching { getChannels() }.getOrNull() ?: return false
            val cached = _lightningState.value.channels
            if (live.size != cached.size || live.any { !it.isChannelReady || !it.isUsable }) return false
            if (live.totalNextOutboundHtlcLimitSats() != cached.totalNextOutboundHtlcLimitSats()) return false
        }
        return generation == wipeCount.get() && records == ldkSendRecords.get() &&
            running == _lightningState.value.nodeLifecycleState.isRunning() && hasStableSpendingBalance()
    }

    private suspend fun hasUnexpiredUncertainSend(): Boolean {
        val now = nowMillis().milliseconds.inWholeSeconds
        val cache = cacheStore.data.first()
        return cache.ldkUncertainSends.any { hash -> cache.ldkSendExpiries[hash]?.let { it > now } == true }
    }

    private fun hasStableSpendingBalance(): Boolean {
        if (isWiping || isReadingSparkBalanceAfterSend()) return false
        if (ldkSendsInFlight.isNotEmpty() || synchronized(admittedSends) { admittedSends.isNotEmpty() }) return false
        val state = _lightningState.value
        val spark = sparkRepo.state.value
        if (state.nodeLifecycleState.isRunning()) {
            val count = listedChannelCount.value?.count ?: return false
            if (!channelsListedInRun || state.channels.size != count) return false
            if (state.channels.any { !it.isChannelReady || !it.isUsable }) return false
            return !spark.isSupported || spark.isBalanceSettled
        }
        if (!spark.isSupported) return false
        val isStopped = state.nodeLifecycleState.isStoppedOrStopping()
        val hasListedChannel = (listedChannelCount.value?.count ?: 0) > 0
        return !isStopped && !hasListedChannel && isSparkAlone(bolt11 = null) { spark.isBalanceSettled }
    }

    /**
     * Whether Spending (LDK channels and Spark) is live, settled, and confirmed unable to send [amountSats]. Returns
     * false whenever balance state is unknown, syncing, reconnecting, opening a channel, or reading after a send.
     */
    suspend fun isSpendingBalanceConfirmedShort(
        amountSats: ULong,
        onSyncHold: ((Flow<Boolean>) -> Unit)? = null,
    ): Boolean {
        if (!areSpendingRailsSettled(onSyncHold)) return false
        val state = _lightningState.value
        val spark = sparkRepo.state.value
        if (state.nodeLifecycleState.isRunning()) {
            if (state.channels.totalNextOutboundHtlcLimitSats() >= amountSats) return false
            return !spark.isSupported || !spark.canSend(amountSats)
        }
        return isShortWithSparkAlone(amountSats, bolt11 = null)
    }

    /** Whether there is a Spark balance that isn't current and settled yet. */
    val isSparkBalanceAwaited: Boolean
        get() = sparkRepo.state.value.let { it.isSupported && !it.isBalanceSettled }

    /** Spark's balance in Spending, fees not taken off. */
    val sparkSpendingSats: ULong get() = sparkRepo.state.value.spendingSats

    /** Whether Spark's balance covers [totalSats]. That amount holds the fees, so none is kept back for them. */
    fun isCoveredBySparkBalance(totalSats: ULong): Boolean =
        sparkRepo.state.value.let { it.isUsable && it.spendingSats >= totalSats }

    /** Whether Spark alone can pay [amountSats], which it does whenever the node cannot. */
    fun canSendWithSpark(amountSats: ULong): Boolean = sparkRepo.canSend(amountSats)

    /** Waits while the balance that a completed Spark send left is still being read. */
    suspend fun awaitSparkBalanceAfterSend() = sparkRepo.awaitBalanceAfterSend()

    /** Whether [awaitSparkBalanceAfterSend] would wait now. */
    fun isReadingSparkBalanceAfterSend(): Boolean = sparkRepo.isReadingBalanceAfterSend()

    /** Whether Spark can receive, which it does without the node. */
    fun canReceiveWithSpark(): Boolean = sparkRepo.canReceive()

    /** Whether Spark is being left for good, so that its invoices can't be paid any more. */
    fun isSparkExiting(): Boolean = sparkRepo.state.value.isExiting

    /**
     * Waits, up to [NODE_RUN_WAIT_TIMEOUT], until the node runs while it is starting, stopping or has a start queued,
     * so a caller that then checks channels sees the running node rather than a start the channel wait gives up on.
     * Returns at once when the node runs or no start is coming.
     */
    suspend fun awaitPendingNodeStart() = awaitNodeStart(NODE_RUN_WAIT_TIMEOUT, isStopAwaited = true)

    private suspend fun awaitNodeStart(timeout: Duration, isStopAwaited: Boolean) {
        val changes = combine(_lightningState, pendingStartCount) { _, _ -> }
        withTimeoutOrNull(timeout) {
            changes.first {
                val lifecycle = _lightningState.value.nodeLifecycleState
                val isStopping = isStopAwaited && lifecycle is NodeLifecycleState.Stopping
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
            lightningService.nodeId?.also { id -> lastKnownNodeId.update { id } }
        } else {
            null
        }

    /**
     * Node id of the current node, falling back to the one observed while it last ran, also on an earlier launch.
     * The id is derived from the wallet mnemonic and only cleared on storage wipe, which is the
     * single path to another mnemonic, so it always belongs to the active wallet.
     */
    fun getLastKnownNodeId(): String? = getNodeId() ?: lastKnownNodeId.value ?: cached.value?.nodeId

    /** Like [getLastKnownNodeId], waiting for the node to run when no launch has seen the id yet. */
    suspend fun awaitNodeId(): String? {
        if (cached.value == null) {
            // Asked right after launch, before the cache was read.
            runSuspendCatching { cacheStore.data.first() }.onSuccess { data -> cached.update { it ?: data } }
        }
        getLastKnownNodeId()?.let { return it }
        awaitFirstNodeRun()
        return getNodeId()
    }

    /**
     * Whether the node has yet to run since launch. What its channels can send isn't known before it runs. Whoever
     * asked [awaitNodeId] before ([hasAwaitedNodeId]) waited for the node already when no earlier launch kept its id,
     * so for them it is true only with a kept one. For others it is also true before the kept data is read.
     */
    fun isBeforeFirstNodeRun(hasAwaitedNodeId: Boolean = true): Boolean =
        getNodeId() == null && lastKnownNodeId.value == null && (!hasAwaitedNodeId || cached.value?.nodeId != null)

    /**
     * Waits, up to [NODE_ID_WAIT_TIMEOUT], until the node runs while it is starting or has a start queued. Returns at
     * once when no start is coming, also while the node stops, as a payment may not need the node.
     */
    suspend fun awaitFirstNodeRun() = awaitNodeStart(NODE_ID_WAIT_TIMEOUT, isStopAwaited = false)

    fun getBalances(): BalanceDetails? =
        if (_lightningState.value.nodeLifecycleState.isRunning()) lightningService.balances else null

    suspend fun getBalancesAsync(): Result<BalanceDetails> = executeWhenNodeRunning("getBalancesAsync") {
        lightningService.balances?.let { Result.success(it) }
            ?: Result.failure(AppError("Balances not available"))
    }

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

    private fun publishLastKnownChannels(listed: List<ChannelDetails>?) {
        _lastKnownChannels.update {
            val state = _lightningState.value
            if (state.nodeLifecycleState.isRunning()) state.channels else it
        }
        // Null when the node couldn't list them, which says nothing about their number.
        val count = listed?.size ?: run {
            channelsListedInRun = false
            return
        }
        val next = ListedChannelCount(count)
        val committed = listedChannelCount.updateAndGet {
            val state = _lightningState.value
            // A later list publishes its own.
            if (state.nodeLifecycleState.isRunning() && state.channels.size == count) next else it
        }
        if (committed === next) channelsListedInRun = true
    }

    /**
     * The completion event of a send that settled before its caller started watching for it, read from the rail it
     * last went out on: a node send once it succeeded, or with [includeNodeFailure] once it failed with no attempt of
     * it live. The node lists no failure reason, so a caller that can still get the node's failure event leaves it out.
     */
    suspend fun settledSparkSendEvent(paymentHash: String, includeNodeFailure: Boolean = true): Event? =
        if (isLdkSend(paymentHash)) {
            settledNodeSendEvent(paymentHash, includeNodeFailure)
        } else {
            settledEventOfSpark(paymentHash)
        }

    /** What Spark has of a send, without a failure of it while the node can have been given the payment since. */
    private suspend fun settledEventOfSpark(paymentHash: String): Event? {
        val key = paymentHash.lowercase()
        // Read before Spark's answer too, as in [settledNodeSendEvent]: the node can begin or end a send meanwhile.
        val ldkRecordsBefore = ldkSendRecordedAt[key] ?: 0L
        val wasLive = isSendLive(paymentHash, key, ldkRecordsBefore)
        val event = sparkRepo.settledSendEvent(paymentHash)
        if (event !is Event.PaymentFailed) return event
        val isOfNode = wasLive || isSendLive(paymentHash, key, ldkRecordsBefore) || isLdkSend(paymentHash) ||
            mayNodePaySince(paymentHash)
        return event.takeUnless { isOfNode }
    }

    private suspend fun settledNodeSendEvent(paymentHash: String, includeFailure: Boolean): Event? {
        val key = paymentHash.lowercase()
        // Read before the row too, so a retry that ends while it is read still counts as live. The marks come first,
        // so a send they count as recorded is already admitted or in flight when liveness is read.
        val ldkRecordsBefore = ldkSendRecordedAt[key] ?: 0L
        val sparkRecordsBefore = sparkRepo.sendRecordMark()
        val wasLive = isSendLive(paymentHash, key, ldkRecordsBefore)
        // Asked alone first: the list of all payments waits for a wallet sync.
        val payment = lightningService.sentPayment(paymentHash) ?: listedNodeSend(paymentHash) ?: return null
        val kind = payment.kind as PaymentKind.Bolt11
        return when (payment.status) {
            PaymentStatus.SUCCEEDED -> payment.toPaidEvent(kind)
            PaymentStatus.FAILED -> {
                // A failed row can be an earlier attempt's while a retry of it on either rail can still pay it.
                val isLive = wasLive || isSendLive(paymentHash, key, ldkRecordsBefore) ||
                    sparkRepo.hasRecordedSendSince(sparkRecordsBefore, paymentHash) || !isLdkSend(paymentHash) ||
                    isNodeSendUncertain(paymentHash, payment)
                Event.PaymentFailed(payment.id, kind.hash, null).takeIf { includeFailure && !isLive }
            }
            PaymentStatus.PENDING -> null
        }
    }

    private suspend fun listedNodeSend(paymentHash: String): PaymentDetails? =
        runSuspendCatching { lightningService.listPayments() }
            .onFailure { Logger.warn("Failed to list node payments", it, context = TAG) }
            .getOrNull()
            ?.firstOrNull {
                it.direction == PaymentDirection.OUTBOUND &&
                    (it.kind as? PaymentKind.Bolt11)?.hash.equals(paymentHash, ignoreCase = true)
            }

    private fun PaymentDetails.toPaidEvent(kind: PaymentKind.Bolt11) =
        Event.PaymentSuccessful(id, kind.hash, kind.preimage, feePaidMsat)

    /**
     * Spark's record of the Lightning send with [paymentHash], for recovery after its completion event was missed. One
     * the activity list has as paid never reads as failed or not sent.
     */
    suspend fun sparkLightningSend(paymentHash: String): SparkLightningSend =
        sparkRepo.lightningSend(paymentHash, checksActivity = true)

    /** Spark's Lightning sends that may have paid, or null while Spark can't list them yet. */
    suspend fun sparkLightningSends(): List<SparkSentLightning>? = sparkRepo.lightningSends()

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

    suspend fun bumpFeeByRbf(
        originalTxId: Txid,
        satsPerVByte: ULong,
    ): Result<Txid> = executeWhenNodeRunning("bumpFeeByRbf") {
        requireWalletRestoreComplete()
        runCatching {
            require(!originalTxId.isBlank()) { "originalTxId is null or empty: $originalTxId" }
            require(satsPerVByte > 0u) { "satsPerVByte invalid: $satsPerVByte" }

            val replacementTxId = lightningService.bumpFeeByRbf(
                txid = originalTxId,
                satsPerVByte = satsPerVByte,
            )
            Logger.debug(
                "bumpFeeByRbf success, " +
                    "replacementTxId: $replacementTxId " +
                    "originalTxId: $originalTxId, " +
                    "satsPerVByte: $satsPerVByte",
                context = TAG,
            )
            return@runCatching replacementTxId
        }.onFailure {
            Logger.error(
                "bumpFeeByRbf error originalTxId: $originalTxId, satsPerVByte: $satsPerVByte",
                it,
                context = TAG,
            )
        }
    }

    suspend fun accelerateByCpfp(
        originalTxId: Txid,
        satsPerVByte: ULong,
    ): Result<Txid> = executeWhenNodeRunning("accelerateByCpfp") {
        requireWalletRestoreComplete()
        runCatching {
            require(!originalTxId.isBlank()) { "originalTxId is null or empty: $originalTxId" }
            require(satsPerVByte > 0u) { "satsPerVByte invalid: $satsPerVByte" }

            val newDestinationTxId = lightningService.accelerateByCpfp(
                txid = originalTxId,
                satsPerVByte = satsPerVByte,
            )
            Logger.debug(
                "accelerateByCpfp success, " +
                    "newDestinationTxId: $newDestinationTxId " +
                    "originalTxId: $originalTxId, " +
                    "satsPerVByte: $satsPerVByte"
            )
            return@runCatching newDestinationTxId
        }.onFailure {
            Logger.error(
                "accelerateByCpfp error: " +
                    "originalTxId: $originalTxId, " +
                    "satsPerVByte: $satsPerVByte",
                it,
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
     * Whether a payment can reach [nodeId] without route hints. While the node has no ready channel, Spark pays, and
     * it routes with its own graph; otherwise only a channel of [nodeId] in the synced network graph lets the node
     * route to it. A node without a channel syncs no graph, so its graph says nothing about the payee, and neither does
     * a node that isn't running. Says nothing about funds: [canSend] does.
     */
    fun canRouteWithoutHints(nodeId: String): Boolean {
        val state = _lightningState.value
        if (!state.nodeLifecycleState.isRunning()) return true
        if (state.channels.none { it.isChannelReady } && sparkRepo.state.value.isUsable) return true
        return runCatching { lightningService.hasPublicChannels(nodeId) }.getOrDefault(false)
    }

    // region debug
    fun getNetworkGraphInfo() = lightningService.getNetworkGraphInfo()

    suspend fun exportNetworkGraphToFile(outputDir: String): Result<File> =
        executeWhenNodeRunning("exportNetworkGraphToFile") {
            lightningService.exportNetworkGraphToFile(outputDir)
        }
    // endregion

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
        val graph = getNetworkGraphInfo()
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
                    networkGraphInfo = getNetworkGraphInfo(),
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

    /**
     * Runs [restartNode] on the repo scope, for the same reason [stopDebounced] does: the node
     * lifecycle outlives any screen that asks to change it. A caller cancelled mid-restart — a
     * ViewModel cleared inside the bounded start retry delay — cannot drop the retry and strand the
     * node Stopped.
     *
     * The caller still awaits the [Result], so a live caller keeps reporting the outcome; a cancelled
     * one only loses the reporting, never the restart.
     */
    suspend fun restartNodeDetached(): Result<Unit> {
        val owner = vssClients.captureOwner()
        return scope.async { vssClients.withWallet(owner) { restartNode() } }.await()
    }

    suspend fun restartNode(
        channelMigration: ChannelDataMigration? = null,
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
                    channelMigration = channelMigration,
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

    companion object {
        private const val TAG = "LightningRepo"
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
        private val STARTED_CHANNELS_POLL_DELAY = 250.milliseconds
        private val ABANDON_SYNC_TIMEOUT = 30.seconds
        private val NO_USABLE_CHANNELS_FEEDBACK_DELAY = 2_500.milliseconds

        /** Max time an operation waits for a starting node to run. */
        private val NODE_RUN_WAIT_TIMEOUT = 1.minutes
        private val NODE_LISTING_POLL_DELAY = 500.milliseconds

        /** Max time a failure the node tells of holds back its next events, as a send can wait long behind its work. */
        private val NODE_SEND_END_TIMEOUT = 10.seconds

        /**
         * How long before the last complete listing began a send counts as new to the next one, as another phone's
         * clock, which dated it, can be behind.
         */
        private const val LISTED_AGAIN_SECS = 24L * 60 * 60

        /** How often the node is asked to watch an address type it doesn't take, as during another change of them. */
        private const val WATCH_TYPES_ATTEMPTS = 3
        private val WATCH_TYPES_RETRY_DELAY = 5.seconds

        /** Max time to wait for a starting node before its id is treated as unavailable. */
        private val NODE_ID_WAIT_TIMEOUT = 15.seconds

        val SEND_LN_TIMEOUT = 10.seconds
        private val LNURL_INVOICE_TIMEOUT = 15.seconds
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

/** What came of a submitted on-chain send, the attempt it's kept in and whether that is saved. */
private class SubmittedOnchainSend(
    val outcome: OnchainSendOutcome,
    val recorded: OnchainSendAttempt,
    val isPersisted: Boolean,
)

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

/**
 * Whether a node send that ended in this error may be out without a record of it, which the node saves only after
 * sending. The errors below come before that. A repeat it refuses can be one of a send it has no record of, and a
 * cancelled caller can miss the node's answer, so those may be out too.
 */
fun Throwable.mayNodeHaveSent(): Boolean {
    val isBeforeSend = generateSequence(this) { it.cause }.any {
        it is ServiceError || it is WalletBackupRestorePendingError
    }
    return !isBeforeSend && !isRefusedUnrecorded() && asNodeException() !is NodeException.PaymentSendingFailed
}

/** Whether the node refused a send before it made a record of it, so nothing tells later that it failed. */
private fun Throwable.isRefusedUnrecorded(): Boolean = when (asNodeException()) {
    is NodeException.NotRunning,
    is NodeException.InvalidInvoice,
    is NodeException.InvalidAmount,
    -> true

    else -> false
}

class WipeInProgressError : AppError("Wallet wipe in progress, refusing node start")
class NodeSetupError : AppError("Unknown node setup error")
class NodeStopTimeoutError : AppError("Timeout waiting for node to stop")
class NodeStartYieldedToStopError(cause: Throwable?) :
    AppError("Node start retry skipped because a stop was requested", cause)
class ChannelMigrationNotAppliedError : AppError("Existing node did not apply the channel migration")

class NodeConfigNotAppliedError : AppError("Node already running, requested config was not applied")
class NodeRunTimeoutError(opName: String) : AppError("Timeout waiting for node to run and execute: '$opName'")
class NodeNotRunningError(opName: String, state: NodeLifecycleState) :
    AppError("Cannot execute '$opName': node is '$state' and not starting")
class GetPaymentsError : AppError("It wasn't possible get the payments")
class SyncUnhealthyError : AppError("Wallet sync failed before send")
class PaymentAbortedBeforeSend : AppError("Payment aborted before send")
class LnurlPayInvoiceMismatchError : AppError("The invoice did not match the requested payment. Payment cancelled.")
class LnurlInvoiceTimeoutError : AppError("Timeout waiting for the invoice of an LNURL service")
class PaymentRoutingRefreshTimeoutError : AppError("Timeout waiting for payment routing data refresh")

data class NodeEventUpdate(
    val event: Event,
    val settledReceiveInvoice: SettledReceiveInvoice? = null,
    val settledReceiveAddress: SettledReceiveAddress? = null,
    /** Whether Spark tells it, not the node. */
    val isOfSpark: Boolean = false,
)

data class SettledReceiveInvoice(
    val bolt11: String,
)

data class SettledReceiveAddress(
    val address: String,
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
    val balances: BalanceDetails? = null,
    val isSyncingWallet: Boolean = false,

    /** Whether the node, built already, is starting: this is when it first connects to Electrum. */
    val isConnectingChainSource: Boolean = false,

    /** Whether the last start of a built node reached Electrum, kept while the node stops and is built again. */
    val hasChainSourceConnected: Boolean = false,
    val lastSyncError: Throwable? = null,
    val lastSuccessfulSyncAt: Long? = null,
) {
    fun block(): BestBlock? = nodeStatus?.currentBestBlock

    /**
     * Returns true if the node has synced successfully at least once and the last sync didn't fail.
     * This is used to determine if critical operations like sending should be allowed.
     */
    val isSyncHealthy: Boolean
        get() = lastSyncError == null && lastSuccessfulSyncAt != null

    /** A node that has not synced since it started still publishes the Savings balance cached from the last run. */
    val hasSyncedSavings: Boolean
        get() = nodeLifecycleState.isRunning() && lastSuccessfulSyncAt != null

    /**
     * Whether the running node knows the wallet's coins, from a sync of this run or an earlier one: ldk-node keeps the
     * time of its last on-chain sync across restarts. False for a new or restored wallet until its first sync ends.
     */
    val hasSavingsHistory: Boolean
        get() = nodeLifecycleState.isRunning() &&
            (lastSuccessfulSyncAt != null || nodeStatus?.latestOnchainWalletSyncTimestamp != null)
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

/**
 * The sync requested for a check proves a fresh view once it succeeds. Otherwise only a sync that finished later than
 * the one read before the request counts; one finished in the same second may predate it.
 */
internal fun isOnchainSyncAfter(latest: ULong?, previous: ULong, requestedSyncSucceeded: Boolean = false): Boolean =
    requestedSyncSucceeded || (latest ?: 0uL) > previous

/** The Lightning rail a send went out on. */
enum class LightningRail { Ldk, Spark }

/** A pending or paid send of an invoice on one rail, which a retry routed to the other must not repeat. */
sealed interface EarlierSend {
    val paymentHash: String

    /** With [sentSats] what it sends, without the fee, when that is known from the look that found it. */
    data class Pending(override val paymentHash: String, val sentSats: ULong? = null) : EarlierSend

    data class Paid(override val paymentHash: String) : EarlierSend
}

/** Spark invoices hold whole sats, so an exact msat amount the channels can't receive has nowhere to go. */
class SubSatAmountUnsupportedError(amountMsats: ULong) :
    AppError("Spark can only receive whole sats, not '$amountMsats' msat, and the channels can't receive it")

private enum class LegacyRoutingDataVssResult { Deleted, UnsupportedSchema, Failed }

private fun Throwable?.isKvStoreSetupFailure() =
    generateSequence(this) { it.cause }.any { (it as? LdkError)?.isKvStoreSetupFailed == true }
