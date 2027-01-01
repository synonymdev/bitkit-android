package to.bitkit.onchain

import com.synonym.bitkitcore.OnchainWalletException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.async.appScope
import to.bitkit.data.ProfileRemovalStore
import to.bitkit.data.SettingsStore
import to.bitkit.data.WatchOnlyAccountStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.WalletBackupRestorePendingError
import to.bitkit.data.keychain.isWipePendingOrUnreadable
import to.bitkit.di.BgDispatcher
import to.bitkit.ext.runSuspendCatching
import to.bitkit.repositories.BackupRepo
import to.bitkit.repositories.ConnectivityRepo
import to.bitkit.repositories.ConnectivityState
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.SparkRepo
import to.bitkit.repositories.WalletRepo
import to.bitkit.repositories.WatchOnlyAccountRepo
import to.bitkit.repositories.WatchOnlyAccountsWork
import to.bitkit.services.AppForeground
import to.bitkit.services.NodeServiceFgState
import to.bitkit.utils.Logger
import to.bitkit.utils.ServiceError
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlin.time.Clock
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.TimeSource

/** Who asked for a sync. For the log. */
enum class OnchainSyncReason {
    OPEN, NODE_STARTED, TIMER, NETWORK_BACK, FOREGROUND, PULL_TO_REFRESH, ADDRESS_PAID, SYNC_OWED, SCAN_ENDED,
    ACCOUNT_ADDED, RETRY, SEND_REFUSED, SENT, SERVER_CHANGED, CANCEL, CHANNELS_GONE,
}

/** A screen under which no scan starts, see [OnchainWalletStarter.holdScan]. */
enum class OnchainScanHold {
    /** The receive screen shows an on-chain address. It holds nothing on a wallet the user restored. */
    RECEIVE_ADDRESS,

    /** The pending screen offers a cancel, which a scan would refuse. It holds nothing while no cancel can be built. */
    OFFERED_CANCEL,
}

/**
 * Opens bitkit-core's on-chain wallet and decides when it syncs and scans. It is the one caller of
 * [OnchainWalletService.open], [OnchainWalletService.sync], [OnchainWalletService.runOwedScan],
 * [OnchainWalletService.importLdkIndexes] and [OnchainWalletService.setEventEffects].
 *
 * Its state is only touched on [lane], one step at a time. One loop starts the syncs that are due and the owed scan, so
 * the two never wait for each other; [sync] is for a caller that wants to know how it ended.
 */
@OptIn(ExperimentalTime::class, ExperimentalCoroutinesApi::class)
@Singleton
@Suppress("TooManyFunctions", "LongParameterList")
class OnchainWalletStarter @Inject constructor(
    @BgDispatcher bgDispatcher: CoroutineDispatcher,
    private val wallet: OnchainWalletService,
    private val readiness: OnchainReadiness,
    private val walletRepo: Provider<WalletRepo>,
    private val lightningRepo: Provider<LightningRepo>,
    private val backupRepo: Provider<BackupRepo>,
    private val connectivityRepo: ConnectivityRepo,
    private val appForeground: AppForeground,
    private val nodeServiceFgState: NodeServiceFgState,
    private val keychain: Keychain,
    private val profileRemovalStore: ProfileRemovalStore,
    private val settingsStore: SettingsStore,
    private val watchOnlyAccountStore: WatchOnlyAccountStore,
    private val watchOnlyAccountRepo: Provider<WatchOnlyAccountRepo>,
    private val watchOnlyAccountsWork: WatchOnlyAccountsWork,
    private val sparkRepo: Provider<SparkRepo>,
    private val clock: Clock,
) {
    companion object {
        private const val TAG = "OnchainWalletStarter"

        /** Counted from the end of the last sync or scan, so that syncs never run back to back. */
        val SYNC_INTERVAL_IN_FRONT = 10.seconds

        /** With nothing on screen and the node's foreground service running. */
        val SYNC_INTERVAL_SERVICE = 120.seconds

        val ADDRESS_POLL_INTERVAL = 5.seconds

        /** How long [watchAddress] waits for one answer. bitkit-core itself can wait much longer. */
        val ADDRESS_POLL_LIMIT = 10.seconds

        /** From here on a sync counts as slow, see [OnchainReadinessState.isSyncSlow]. */
        val SLOW_SYNC = 5.seconds

        /** Per server. Each request that stalled keeps a thread and a connection of bitkit-core until it ends. */
        const val MAX_OPEN_ADDRESS_POLLS = 3

        /** How long screens can hold an owed scan back in all, per start of the app. */
        val SCAN_HOLD_LIMIT = 10.minutes

        /** How long an open waits for a restore, as the start of the node does. */
        val RESTORE_WAIT = 30.seconds

        /** A rotation takes the app off the screen for less than this. */
        val BACKGROUND_DELAY = 1.seconds

        /** How long an open goes unmentioned on the screens. */
        val OPENING_LIMIT = 5.seconds

        /** How long a send waits for its activity to be written. */
        val OWN_DRAIN_WAIT = 5.seconds

        private val RETRY_DELAYS = listOf(1.seconds, 2.seconds, 4.seconds, 8.seconds, 16.seconds, 30.seconds)
        private val SCAN_RETRY_DELAYS = listOf(1.minutes, 2.minutes, 4.minutes, 8.minutes, 10.minutes)

        /** When a scan could not begin beside a sync, a server change or the import. */
        private val SCAN_BUSY_DELAY = 1.seconds
    }

    private val lane = bgDispatcher.limitedParallelism(1)
    private val scope = appScope(lane, TAG)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val isStarted = AtomicBoolean(false)

    private val _rounds = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /**
     * Emits when a sync or a scan succeeded, after [OnchainReadiness] knows of it. Rounds that end while a collector is
     * busy are told once.
     */
    val rounds: SharedFlow<Unit> = _rounds.asSharedFlow()

    /** Does not stand still or jump when the user sets the clock. */
    internal var timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic

    @Volatile
    private var isWiping = false

    @Volatile
    private var isRecoveryMode = false

    // Counts the changes of the server the user makes now, see [changeServer]
    private val serverChanges = AtomicInteger(0)

    // A wipe, a missing wallet and the recovery mode end a session. What one that ended still brings, an error, a retry
    // or a failed sync, says nothing about the next one and is dropped. Only on the lane.
    private var session = 0

    // Opening. Only on the lane.
    private var opening: Job? = null
    private var openingSession = 0
    private var retrying: Job? = null
    private var openFailures = 0
    private var isOpenHopeless = false
    private var movedStoreAside = false

    // Syncing. Only on the lane.
    private var isInFront = false
    private var isOnline = false
    private var syncing: Deferred<Result<Unit>>? = null
    private var syncingSession = 0
    private var requestedReason: OnchainSyncReason? = null
    private var requestAt: ComparableTimeMark? = null
    private var owedSyncAt: ComparableTimeMark? = null
    private var owedSyncTries = 0
    private var syncFailures = 0
    private var lastEndedAt: ComparableTimeMark? = null
    private val raises = AtomicInteger(0)

    // By server, because requests that stall at one say nothing about another
    private val openAddressPolls = ConcurrentHashMap<String, AtomicInteger>()

    // Scanning. Only on the lane.
    private var syncedSinceFresh = false
    private var isScanWanted = false
    private var scanAt: ComparableTimeMark? = null
    private var scanFailures = 0
    private var heldFor = Duration.ZERO
    private val holds: MutableSet<ScanHoldHandle> = ConcurrentHashMap.newKeySet()

    private class ScanHoldHandle(val hold: OnchainScanHold, private val onClose: (ScanHoldHandle) -> Unit) :
        AutoCloseable {
        override fun close() = onClose(this)
    }

    /**
     * To be called once, before anything can open the wallet: an open gives out what an earlier process left. Until
     * then every other call here leaves the wallet alone.
     */
    fun start(effects: OnchainEventEffects) {
        if (!isStarted.compareAndSet(false, true)) return
        wallet.setEventEffects(effects)
        wallet.setSyncOwedHandler {
            raises.incrementAndGet()
            onLane {
                refreshFacts()
                owedSyncAt = null
                owedSyncTries = 0
            }
        }
        wallet.setSyncHandler { sync(OnchainSyncReason.CANCEL).getOrThrow() }
        wallet.setFactsHandler { onLane { refreshFacts() } }
        scope.launch { observeWalletExists() }
        scope.launch { observeRecoveryMode() }
        scope.launch { readiness.openRequests.collect { if (walletExists()) openOrJoin(walletIndex = 0) } }
        scope.launch { observeOpening() }
        scope.launch { observeForeground() }
        scope.launch { observeConnectivity() }
        scope.launch { nodeServiceFgState.isRunning.collect { wake() } }
        scope.launch { observeSparkWithdrawals() }
        scope.launch { runDue() }
    }

    // region open

    /**
     * Opens the wallet unless it is open, and joins an open that runs. It returns when that one try ended. It never
     * fails: the node starts without the on-chain wallet, and [OnchainReadiness] says that it is not there.
     */
    suspend fun ensureOpen(walletIndex: Int = 0) {
        withContext(lane) { openOrJoin(walletIndex) }?.join()
    }

    private suspend fun openOrJoin(walletIndex: Int): Job? {
        if (isGateUp()) return null
        val running = opening?.takeIf { it.isActive }
        if (running != null && openingSession == session) return running
        if (running == null && wallet.openWalletIndex == walletIndex) return null
        retrying?.cancel()
        retrying = null
        openingSession = session
        val current = session
        return scope.launch {
            running?.join()
            open(walletIndex, current)
        }.also { opening = it }
    }

    private suspend fun open(walletIndex: Int, openedIn: Int) {
        awaitRestore()
        if (isGateUp() || openedIn != session) return
        // The open of a session that ended may have come through after all
        val result = runSuspendCatching {
            if (wallet.openWalletIndex != walletIndex) openMovingAside(walletIndex)
        }
        if (openedIn != session) return
        // The wipe ended this open, and the end of the wipe asks for the next one
        if (result.isFailure && (isGateUp() || openedIn != session)) return
        result.onSuccess { onOpened() }.onFailure { onOpenFailed(walletIndex, it) }
    }

    /** A store of another seed is moved out of the way once. A fault in the comparison would find one every time. */
    private suspend fun openMovingAside(walletIndex: Int): OnchainWalletOpenResult = try {
        wallet.open(walletIndex)
    } catch (error: OnchainWalletOpenError.StoreOfAnotherWallet) {
        if (movedStoreAside) throw error
        wallet.moveStoreAside(walletIndex)
        // A wipe can have had its turn at the store meanwhile, and it deletes the moved one too
        if (isGateUp()) throw OnchainWalletNotOpen()
        movedStoreAside = true
        wallet.open(walletIndex)
    }

    private suspend fun onOpened() {
        openFailures = 0
        isOpenHopeless = false
        reconcileWithSettings()
        readiness.update { it.copy(isLastSyncFailed = false, isLastScanFailed = false) }
        refreshFacts()
        lookAgain(OnchainSyncReason.OPEN)
    }

    private fun onOpenFailed(walletIndex: Int, error: Throwable) {
        if (error is WalletBackupRestorePendingError) {
            // Not a fault of the wallet: it opens once that restore ended
            Logger.info("Waiting for a pending restore to open on-chain wallet '$walletIndex'", context = TAG)
        } else {
            Logger.error("Failed to open on-chain wallet '$walletIndex': ${redacted(error)}", context = TAG)
            readiness.update { it.copy(phase = OnchainWalletPhase.Unavailable(error.unavailableCause())) }
        }
        isOpenHopeless = error is OnchainWalletOpenError.AppUpdateRequired ||
            error is OnchainWalletOpenError.StoreOfAnotherWallet || error is ServiceError.MnemonicNotFound
        if (isOpenHopeless || !walletExists()) return
        val wait = RETRY_DELAYS.at(openFailures++)
        retrying = scope.launch {
            delay(wait)
            retrying = null
            if (walletExists()) openOrJoin(walletIndex)
        }
    }

    private suspend fun observeOpening() =
        combine(walletRepo.get().walletState, readiness.state) { wallet, state ->
            wallet.walletExists && state.isOpening
        }.distinctUntilChanged().collectLatest { isOpening ->
            if (!isOpening) return@collectLatest
            delay(OPENING_LIMIT)
            readiness.update { if (it.isOpening) it.copy(phase = OnchainWalletPhase.CatchingUp) else it }
        }

    private suspend fun awaitRestore() {
        val isRestoring = backupRepo.get().restoreInProgress
        val ended = withTimeoutOrNull(RESTORE_WAIT) { isRestoring.first { !it } }
        if (ended == null) Logger.warn("Opened the on-chain wallet before the restore ended", context = TAG)
    }

    private fun walletExists(): Boolean = walletRepo.get().walletState.value.walletExists

    // Nothing before the start either: its caller decides that the savings are in this wallet. A reset that is pending
    // or cannot be read keeps the wallet closed, as it does the node. The rest comes last: it can change meanwhile.
    private suspend fun isGateUp(): Boolean = !isStarted.get() || !isWalletAvailable() ||
        isWiping || isRecoveryMode || keychain.isWipePendingOrUnreadable()

    private suspend fun isWalletAvailable(): Boolean =
        runSuspendCatching { profileRemovalStore.requireWalletAvailable() }.isSuccess

    private fun endSession() {
        session++
        retrying?.cancel()
        retrying = null
        openFailures = 0
        isOpenHopeless = false
        syncFailures = 0
        owedSyncTries = 0
        requestedReason = null
        requestAt = null
        owedSyncAt = null
        lastEndedAt = null
        syncedSinceFresh = false
        isScanWanted = false
        scanFailures = 0
        scanAt = null
    }

    /**
     * Raised before a wipe begins and taken down when it ended. Behind it nothing opens, syncs or scans. A wipe that
     * gave up leaves the wallet open, and then nothing the screens show changes. A change of the address types it
     * overtook is in the wallet and not in the settings, so the wallet goes back to them: change would go to a type
     * that the next open does not load.
     */
    fun setWiping(enabled: Boolean) {
        isWiping = enabled
        onLane {
            if (enabled) {
                endSession()
                // A wipe deletes the store that was moved, so there is room for another one
                movedStoreAside = false
            } else if (wallet.openWalletIndex != null) {
                reconcileWithSettings()
                refreshFacts()
                lookAgain(OnchainSyncReason.OPEN)
            } else {
                forgetReadiness()
                if (walletExists() && isSeedThere()) openOrJoin(walletIndex = 0)
            }
        }
    }

    // A wipe takes its gate down before the state says that the wallet is gone. One that cannot be read is tried
    private fun isSeedThere(): Boolean = runCatching { walletRepo.get().walletExists() }.getOrDefault(true)

    private fun forgetReadiness() =
        readiness.update { OnchainReadinessState.NOT_OPENED.copy(isOffline = it.isOffline) }

    // In recovery mode nothing uses the store, so that the user can look at it as it is
    private suspend fun observeRecoveryMode() {
        lightningRepo.get().isRecoveryMode.collect { enabled ->
            if (enabled == isRecoveryMode) return@collect
            isRecoveryMode = enabled
            if (enabled) {
                endSession()
                runSuspendCatching { wallet.stop() }
                    .onFailure { Logger.error("Failed to close the on-chain wallet: ${redacted(it)}", context = TAG) }
                forgetReadiness()
            } else if (walletExists()) {
                openOrJoin(walletIndex = 0)
            }
        }
    }

    private suspend fun observeWalletExists() =
        walletRepo.get().walletState.map { it.walletExists }.distinctUntilChanged().collect { exists ->
            if (exists) {
                isOpenHopeless = false
                openFailures = 0
                openOrJoin(walletIndex = 0)
            } else {
                endSession()
                forgetReadiness()
            }
        }

    /**
     * Loads what the settings and the records name and the open wallet lacks: an open that went ahead of a slow
     * restore did not know of it. It removes nothing, and it compares the server too. To be called after each
     * restore of a backup; each open does it.
     */
    suspend fun reconcileWithSettings() {
        if (!isStarted.get()) return
        val walletIndex = wallet.openWalletIndex ?: return
        val added = runSuspendCatching { addMissing(walletIndex) }
            .onFailure { Logger.error("Failed to load what the settings name: ${redacted(it)}", context = TAG) }
            .getOrDefault(true)
        runSuspendCatching { wallet.applyReservations() }
            .onFailure { Logger.error("Failed to apply the reservations: ${redacted(it)}", context = TAG) }
        // What did not load is tried again, and what a restore replaced is unloaded
        runSuspendCatching { if (watchOnlyAccountRepo.get().needsReconciliation()) watchOnlyAccountsWork.schedule() }
            .onFailure { Logger.error("Failed to look at the watch-only accounts: ${redacted(it)}", context = TAG) }
        if (added) scanSoon()
        compareServer()
    }

    private suspend fun addMissing(walletIndex: Int): Boolean {
        var hasAdded = false
        suspend fun add(name: String, load: suspend () -> Unit) {
            // An account that is loaded although its reveal failed is one more too
            hasAdded = true
            runSuspendCatching { load() }
                .onFailure { Logger.error("Failed to load '$name': ${redacted(it)}", context = TAG) }
        }

        val config = onchainWalletConfig(settingsStore.data.first())
        val primary = config.addressType.toBitkitAddressType()
        val loaded = wallet.monitoredAddressTypes()
        config.addressTypesToMonitor.map { it.toBitkitAddressType() }.filter { it != primary && it !in loaded }
            .forEach { add(it.toString()) { wallet.addMonitoredAddressType(it) } }
        if (primary !in loaded) {
            add(primary.toString()) { wallet.setPrimaryAddressType(primary) }
        } else if (loaded.first() != primary) {
            wallet.setPrimaryAddressType(primary)
        }
        val accounts = wallet.accounts()
        trackedWatchOnlyAccounts(watchOnlyAccountStore.load(), walletIndex)
            .filterKeys { it !in accounts }
            .forEach { (account, record) -> add(account.floorKey()) { wallet.addAccount(account, record.xpub) } }
        return hasAdded
    }

    // endregion

    // region server

    /**
     * Looks whether the wallet is on the server the settings name, and moves it there if not. To be called after each
     * write of that setting. It waits for nothing: what it finds is owed until a sync brought it, see [runSync], and
     * nothing syncs with the other server meanwhile.
     */
    fun compareServer() = onLane {
        val server = owedServer() ?: return@onLane
        if (readiness.state.value.isScanRunning) {
            // A scan takes minutes, and the change ends it
            runSuspendCatching { wallet.setElectrumServer(server) }
                .onFailure { Logger.warn("Failed to change the server: ${redacted(it)}", context = TAG) }
        }
        lookAgain(OnchainSyncReason.SERVER_CHANGED)
    }

    /**
     * The user chose the server [url]: the open wallet moves there and syncs, then [follow] moves the node and writes
     * the setting last. When the wallet fails nothing else is done. A closed wallet does not hold the change up. The
     * comparison is left alone until all of it ended, and then takes the wallet back when nothing was written.
     */
    suspend fun changeServer(url: String, follow: suspend () -> Result<Unit>): Result<Unit> {
        serverChanges.incrementAndGet()
        try {
            moveToServer(url).onFailure { return Result.failure(it) }
            return follow()
        } finally {
            serverChanges.decrementAndGet()
            compareServer()
        }
    }

    private suspend fun moveToServer(url: String): Result<Unit> = withContext(lane) {
        if (isGateUp() || wallet.openWalletIndex == null) return@withContext Result.success(Unit)
        val current = session
        val moved = runSuspendCatching {
            (wallet.electrumServer() != url).also { isOther -> if (isOther) wallet.setElectrumServer(url) }
        }
        val error = moved.exceptionOrNull()
        if (error is OnchainWalletNotOpen || current != session) return@withContext Result.success(Unit)
        if (error != null) return@withContext Result.failure(error)
        if (moved.getOrDefault(false)) onServerSynced()
        Result.success(Unit)
    }

    private suspend fun onServerSynced() {
        lastEndedAt = timeSource.markNow()
        syncFailures = 0
        syncedSinceFresh = true
        readiness.update { it.copy(isLastSyncFailed = false, lastSyncAt = clock.now()) }
        refreshFacts()
        _rounds.tryEmit(Unit)
        wake()
    }

    /** The server the settings name when the wallet is on another one, else null. */
    private suspend fun owedServer(): String? {
        if (serverChanges.get() > 0) return null
        return runSuspendCatching {
            settingsStore.data.first().electrumServer.trim().takeIf { it != wallet.electrumServer() }
        }.getOrNull()
    }

    // endregion

    // region sync

    /**
     * Syncs now, or joins the sync that runs, and tells how it ended. Fails at once with [OnchainScanRunning] during a
     * scan and with [OnchainWalletNotOpen] while the wallet is closed.
     */
    suspend fun sync(reason: OnchainSyncReason): Result<Unit> = withContext(lane) { syncOrJoin(reason) }.await()

    /**
     * To be called after the app sent a transaction of its own, once the send journal is free again. It applies what
     * the wallet says about it to the activities, which needs no network, and asks for a sync. What fails here says
     * nothing about the send, and a drain that takes longer goes on by itself.
     */
    suspend fun afterOwnTransaction() {
        if (!isStarted.get()) return
        val draining = scope.launch {
            runSuspendCatching { wallet.drainEvents() }
                .onFailure { Logger.warn("Failed to apply the wallet's events: ${redacted(it)}", context = TAG) }
        }
        requestSync(OnchainSyncReason.SENT)
        withTimeoutOrNull(OWN_DRAIN_WAIT) { draining.join() }
    }

    /**
     * Whether every address that was ever used is known, asked of the wallet itself: the state for the screens can be
     * older. See [OnchainReadinessState.isHistoryComplete].
     */
    suspend fun isHistoryComplete(): Boolean {
        if (isGateUp()) return false
        val facts = runSuspendCatching { wallet.facts() }.getOrNull() ?: return false
        readiness.set(facts)
        return readiness.state.value.isHistoryComplete
    }

    /** Asks for a sync and does not wait for it. It runs after the one that runs now, or after the scan. */
    fun requestSync(reason: OnchainSyncReason) = onLane { request(reason) }

    /** To be called each time before the node starts, see [OnchainWalletService.nodeStarts]. It never fails. */
    suspend fun beforeNodeStarts(walletIndex: Int) {
        runSuspendCatching { wallet.nodeStarts(walletIndex) }
            .onFailure { Logger.warn("Failed to note the start of ldk-node: ${redacted(it)}", context = TAG) }
    }

    /**
     * To be called each time the node started: it can have handed out addresses since the last read. The next sync has
     * to know of them, so the import goes first.
     */
    fun afterNodeStarted() = onLane {
        scope.launch {
            runSuspendCatching { wallet.importLdkIndexes(reread = true) }
                .onFailure { Logger.warn("Failed to read ldk-node's indexes: ${redacted(it)}", context = TAG) }
            refreshFacts()
            sync(OnchainSyncReason.NODE_STARTED)
        }
    }

    /** The user's retry: opens the wallet if it is closed, reads ldk-node's indexes, syncs, and lets a scan start. */
    suspend fun retry(): Result<Unit> {
        if (!isStarted.get()) return Result.failure(OnchainWalletNotOpen())
        ensureOpen()
        if (readiness.state.value.importOwed) {
            runSuspendCatching { wallet.importLdkIndexes() }
                .onFailure { Logger.warn("Failed to read ldk-node's indexes: ${redacted(it)}", context = TAG) }
        }
        withContext(lane) { lookAgain(OnchainSyncReason.RETRY) }
        return sync(OnchainSyncReason.RETRY)
    }

    /**
     * What the server has at [address], asked every 5 seconds and told when it changes. A change asks for a sync, which
     * finds the payment. A request that fails tells nothing, and neither does one that takes longer than
     * [ADDRESS_POLL_LIMIT], also when it ends later. It ends with its collector.
     */
    fun watchAddress(address: String): Flow<ULong> = flow {
        var last: ULong? = null
        while (true) {
            val found = if (isStarted.get()) balanceAt(address) else null
            found?.let { sats ->
                if (sats != (last ?: 0uL)) requestSync(OnchainSyncReason.ADDRESS_PAID)
                if (sats != last) emit(sats)
                last = sats
            }
            delay(ADDRESS_POLL_INTERVAL)
        }
    }

    // The request runs on its own, because leaving it does not end it in bitkit-core: it counts until it ends there
    private suspend fun balanceAt(address: String): ULong? {
        val server = runSuspendCatching { wallet.electrumServer() }.getOrNull() ?: return null
        val open = openAddressPolls.computeIfAbsent(server) { AtomicInteger(0) }
        if (open.get() >= MAX_OPEN_ADDRESS_POLLS) return null
        open.incrementAndGet()
        val asking = scope.async { runSuspendCatching { wallet.addressBalanceSats(address) } }
        asking.invokeOnCompletion { open.decrementAndGet() }
        return withTimeoutOrNull(ADDRESS_POLL_LIMIT) { asking.await() }?.getOrNull()
    }

    private fun request(reason: OnchainSyncReason) {
        requestedReason = reason
        requestAt = timeSource.markNow()
    }

    private suspend fun syncOrJoin(reason: OnchainSyncReason): Deferred<Result<Unit>> {
        if (isGateUp()) return CompletableDeferred(Result.failure(OnchainWalletNotOpen()))
        if (readiness.state.value.isScanRunning) return CompletableDeferred(Result.failure(OnchainScanRunning()))
        val running = syncing?.takeIf { it.isActive }
        if (running != null && syncingSession == session) return running
        syncingSession = session
        return scope.async {
            running?.join()
            runSync(reason)
        }.also { syncing = it }
    }

    private suspend fun runSync(reason: OnchainSyncReason): Result<Unit> {
        // What is asked for from here on may come too late for this sync
        val requested = requestedReason
        requestedReason = null
        requestAt = null
        val raisesBefore = raises.get()
        val wasImportOwed = readiness.state.value.importOwed
        val current = session
        // Every sync of the app comes through here, so none runs against a server the settings do not name. The change
        // syncs by itself, and goes back when it fails.
        val server = owedServer()
        val result = runSuspendCatching {
            tellingWhenSlow { if (server == null) syncWallet() else wallet.setElectrumServer(server) }
        }
        if (current != session) return result
        lastEndedAt = timeSource.markNow()
        val error = result.exceptionOrNull()
        // Neither failed nor synced: the server answered, and the next sync reads what this one left out
        val isSuperseded = error is OnchainWalletException.SyncSuperseded
        if (error == null) {
            syncFailures = 0
            syncedSinceFresh = true
            runSuspendCatching { wallet.extendWatchOnlyLookAhead() }
                .onFailure { Logger.warn("Failed to reveal further: ${redacted(it)}", context = TAG) }
        } else {
            Logger.warn("Failed to sync on-chain wallet for '$reason': ${redacted(error)}", context = TAG)
            val wait = RETRY_DELAYS.at(if (isSuperseded) syncFailures else syncFailures++)
            if (requested != null && requestedReason == null) {
                requestedReason = requested
                requestAt = timeSource.markNow() + wait
            }
        }
        if (error !is OnchainScanRunning && !isSuperseded) {
            readiness.update {
                it.copy(
                    isLastSyncFailed = error != null,
                    lastSyncAt = if (error == null) clock.now() else it.lastSyncAt,
                )
            }
        }
        refreshFacts()
        val hasImported = wasImportOwed && !readiness.state.value.importOwed
        // The import ended after this sync began, so its view of the coins does not count as complete. One more sync
        // completes it, and sends do not wait for the scan.
        if (hasImported && readiness.state.value.isCatchingUp) request(OnchainSyncReason.NODE_STARTED)
        // A floor that rose meanwhile is asked for at once. Else the account could not be revealed to its floor.
        owedSyncAt = if (raises.get() == raisesBefore) {
            timeSource.markNow() + RETRY_DELAYS.at(owedSyncTries++)
        } else {
            null
        }
        if (!readiness.state.value.syncOwed) owedSyncTries = 0
        if (error == null) _rounds.tryEmit(Unit)
        wake()
        // On its own, so that neither the sync, its callers nor the scan wait for it
        if (error == null) {
            scope.launch {
                runSuspendCatching { wallet.recordPaidIndexes() }.onFailure {
                    Logger.warn("Failed to record the paid receive indexes: ${redacted(it)}", context = TAG)
                }
            }
        }
        return result
    }

    // bitkit-core ends a sync that way when an account was unloaded meanwhile, as at the end of a look at the address
    // types that are off. The server did not fail, so this syncs once more at once. A second one in a row is left to
    // the next sync.
    private suspend fun syncWallet() {
        val error = runSuspendCatching { wallet.sync() }.exceptionOrNull() ?: return
        if (error !is OnchainWalletException.SyncSuperseded) throw error
        Logger.info("Syncing on-chain wallet again: its accounts changed", context = TAG)
        wallet.sync()
    }

    // What arrives during a long sync is listed late, so the receive screen has to know of it
    private suspend fun tellingWhenSlow(sync: suspend () -> Unit) = coroutineScope {
        val telling = launch {
            delay(SLOW_SYNC)
            readiness.update { it.copy(isSyncSlow = true) }
        }
        try {
            sync()
        } finally {
            telling.cancel()
            readiness.update { it.copy(isSyncSlow = false) }
        }
    }

    private fun OnchainReadinessState.nextSyncIn(): Duration? {
        val interval = if (isInFront) SYNC_INTERVAL_IN_FRONT else SYNC_INTERVAL_SERVICE
        return listOfNotNull(
            requestAt?.timeLeft(),
            if (syncOwed) owedSyncAt?.timeLeft() ?: Duration.ZERO else null,
            lastEndedAt?.let { (it + interval).timeLeft() } ?: Duration.ZERO,
        ).minOrNull()
    }

    // endregion

    // region scan

    /** Somebody waits for an address of an account that owes its scan: one that was just added, or the only one. */
    fun scanSoon() = onLane { lookAgain(OnchainSyncReason.ACCOUNT_ADDED) }

    /**
     * No owed scan starts until the handle is closed. All screens together hold it back for [SCAN_HOLD_LIMIT] per start
     * of the app, and only the time counts in which a scan that could start is really held.
     */
    fun holdScan(hold: OnchainScanHold): AutoCloseable {
        val handle = ScanHoldHandle(hold) { holds.remove(it).also { wake() } }
        holds += handle
        wake()
        return handle
    }

    // The next scan starts right after the next sync that succeeds, whatever failed before
    private fun lookAgain(reason: OnchainSyncReason) {
        syncedSinceFresh = false
        scanFailures = 0
        scanAt = null
        isScanWanted = true
        request(reason)
        wake()
    }

    private fun isScanHeld(): Boolean = heldFor < SCAN_HOLD_LIMIT && holds.any {
        when (it.hold) {
            // The money of a restored wallet comes first. A payment to the shown address is told during the scan too
            OnchainScanHold.RECEIVE_ADDRESS -> !readiness.state.value.isRestored
            // While catching up no cancel can be built, and the scan can be what makes one possible
            OnchainScanHold.OFFERED_CANCEL -> !readiness.state.value.isCatchingUp
        }
    }

    private suspend fun runScan() {
        val importOwed = readiness.state.value.importOwed
        val hasWaited = wallet.waitForRunningImport()
        refreshFacts()
        if (importOwed && !readiness.state.value.importOwed) {
            // One that was read late goes into a sync first: that is minutes earlier than the scan
            request(OnchainSyncReason.NODE_STARTED)
            return
        }
        if (hasWaited) return
        isScanWanted = false
        readiness.update { it.copy(isScanRunning = true) }
        val current = session
        val result = runSuspendCatching { wallet.runOwedScan() }
        readiness.update { it.copy(isScanRunning = false) }
        if (current != session) return
        lastEndedAt = timeSource.markNow()
        refreshFacts()
        val error = result.exceptionOrNull()
        val isOver = result.getOrNull() == true
        when {
            // The server was changed during the scan, and the next one asks the new one
            error is OnchainWalletException.SyncSuperseded -> request(OnchainSyncReason.SCAN_ENDED)
            error is OnchainWalletNotOpen -> Unit
            error == null && !isOver -> scanAt = timeSource.markNow() + SCAN_BUSY_DELAY
            else -> onScanEnded(error)
        }
        if (isOver) _rounds.tryEmit(Unit)
    }

    private fun onScanEnded(error: Throwable?) {
        error?.let { Logger.warn("Failed to scan on-chain wallet: ${redacted(it)}", context = TAG) }
        readiness.update { it.copy(isLastScanFailed = error != null) }
        request(OnchainSyncReason.SCAN_ENDED)
        val isCovered = error == null && !readiness.state.value.scanOwed
        if (isCovered) scanFailures = 0
        // An account that was added during the scan gets its own at once. One that owes it still for no such reason
        // cannot be revealed to its floor, and would cost a scan after each sync.
        scanAt = if (isCovered || isScanWanted) null else timeSource.markNow() + SCAN_RETRY_DELAYS.at(scanFailures++)
    }

    // endregion

    // region loop

    private suspend fun runDue() {
        while (true) {
            val wait = runStep()
            if (wait == null) wake.receive() else if (wait.isPositive()) waitForWake(wait)
        }
    }

    // Does what is due and answers zero, or how long nothing is due. Null for as long as nothing changes.
    private suspend fun runStep(): Duration? {
        if (wallet.openWalletIndex == null || isGateUp() || !isOnline) return null
        if (!isInFront && !nodeServiceFgState.isForegroundServiceRunning) return null
        val state = readiness.state.value
        val nextSync = state.nextSyncIn()
        if (nextSync != null && !nextSync.isPositive()) {
            syncOrJoin(requestedReason ?: dueReason(state)).await()
            return Duration.ZERO
        }
        if (!isInFront || !state.scanOwed || !syncedSinceFresh) return nextSync
        val nextScan = scanAt?.timeLeft() ?: Duration.ZERO
        if (nextScan.isPositive()) return listOfNotNull(nextSync, nextScan).min()
        if (!isScanHeld()) {
            runScan()
            return Duration.ZERO
        }
        val began = timeSource.markNow()
        waitForWake(listOfNotNull(nextSync, SCAN_HOLD_LIMIT - heldFor).min())
        heldFor += began.elapsedNow()
        return Duration.ZERO
    }

    private fun dueReason(state: OnchainReadinessState) =
        if (state.syncOwed) OnchainSyncReason.SYNC_OWED else OnchainSyncReason.TIMER

    private suspend fun waitForWake(limit: Duration) {
        withTimeoutOrNull(limit) { wake.receive() }
    }

    private fun wake() {
        wake.trySend(Unit)
    }

    private fun onLane(block: suspend () -> Unit) {
        if (!isStarted.get()) return
        scope.launch {
            block()
            wake()
        }
    }

    // endregion

    private suspend fun observeForeground() = appForeground.isInFront
        .transformLatest {
            if (!it) delay(BACKGROUND_DELAY)
            emit(it)
        }
        .distinctUntilChanged()
        .collect { inFront ->
            isInFront = inFront
            if (inFront) {
                if (walletExists() && !isOpenHopeless) openOrJoin(walletIndex = 0)
                lookAgain(OnchainSyncReason.FOREGROUND)
            }
            wake()
        }

    private suspend fun observeConnectivity() {
        connectivityRepo.isOnline.collect {
            // Also on a network Android could not check: some phones never get further than that
            isOnline = it != ConnectivityState.DISCONNECTED
            readiness.update { state -> state.copy(isOffline = !isOnline) }
            if (isOnline) lookAgain(OnchainSyncReason.NETWORK_BACK)
        }
    }

    // The wallet can list a withdrawal before Spark tells of it, and then takes it for a payment
    private suspend fun observeSparkWithdrawals() = sparkRepo.get().state
        .map { state -> state.withdrawals.map { it.txid }.toSet() }
        .distinctUntilChanged()
        .collectLatest { listed ->
            if (listed.isEmpty()) return@collectLatest
            for (wait in RETRY_DELAYS) {
                runSuspendCatching { wallet.markSparkWithdrawals(sparkRepo.get().knownWithdrawalTxids()) }
                    .onFailure { Logger.warn("Failed to mark Spark withdrawals: ${redacted(it)}", context = TAG) }
                    .onSuccess { return@collectLatest }
                delay(wait)
            }
        }

    private suspend fun refreshFacts() {
        runSuspendCatching { wallet.facts() }.onSuccess { readiness.set(it) }
    }

    private fun ComparableTimeMark.timeLeft(): Duration = this - timeSource.markNow()

    private fun List<Duration>.at(count: Int): Duration = this[count.coerceAtMost(lastIndex)]

    private fun Throwable.unavailableCause(): OnchainUnavailableCause = when (this) {
        is OnchainWalletOpenError.AppUpdateRequired -> OnchainUnavailableCause.UPDATE_REQUIRED
        is OnchainWalletOpenError.StoreOfAnotherWallet -> OnchainUnavailableCause.OTHER_WALLET
        is OnchainWalletException.Persistence, is IOException -> OnchainUnavailableCause.STORAGE
        else -> OnchainUnavailableCause.OTHER
    }
}
