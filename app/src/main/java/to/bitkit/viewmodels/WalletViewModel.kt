package to.bitkit.viewmodels

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.lightningdevkit.ldknode.ChannelDataMigration
import org.lightningdevkit.ldknode.PeerDetails
import to.bitkit.App
import to.bitkit.R
import to.bitkit.data.ConnectionRecoveryOwnerChanged
import to.bitkit.data.SettingsStore
import to.bitkit.data.WalletChangeStillRunning
import to.bitkit.data.WalletConnectionRecovery
import to.bitkit.data.WalletResetRecovery
import to.bitkit.di.BgDispatcher
import to.bitkit.env.Env
import to.bitkit.ext.of
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.BackupCategory
import to.bitkit.models.NodeLifecycleState
import to.bitkit.models.Toast
import to.bitkit.onchain.OnchainSyncReason
import to.bitkit.onchain.OnchainWalletStarter
import to.bitkit.repositories.BackupRepo
import to.bitkit.repositories.BlocktankRepo
import to.bitkit.repositories.ConnectivityRepo
import to.bitkit.repositories.ConnectivityState
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.NodeStartYieldedToStopError
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PubkySwapsRouteRepo
import to.bitkit.repositories.RecoveryModeError
import to.bitkit.repositories.SparkRepo
import to.bitkit.repositories.SyncSource
import to.bitkit.repositories.WalletRepo
import to.bitkit.repositories.WipeInProgressError
import to.bitkit.security.WipeCoordinator
import to.bitkit.security.WipeReason
import to.bitkit.services.LegacyPassphraseUnreadable
import to.bitkit.services.MigrationService
import to.bitkit.services.NodeServiceFgState
import to.bitkit.ui.onboarding.LOADING_MS
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.usecases.WalletAlreadyExists
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import to.bitkit.utils.isTxSyncTimeout
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@HiltViewModel
class WalletViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    @BgDispatcher private val bgDispatcher: CoroutineDispatcher,
    private val walletRepo: WalletRepo,
    private val lightningRepo: LightningRepo,
    private val settingsStore: SettingsStore,
    private val backupRepo: BackupRepo,
    private val blocktankRepo: BlocktankRepo,
    private val pubkyRepo: PubkyRepo,
    private val migrationService: MigrationService,
    private val connectivityRepo: ConnectivityRepo,
    private val connectionRecovery: WalletConnectionRecovery,
    private val wipeCoordinator: WipeCoordinator,
    private val pubkySwapsRouteRepo: PubkySwapsRouteRepo,
    private val nodeServiceFgState: NodeServiceFgState,
    private val onchainStarter: OnchainWalletStarter,
    sparkRepo: SparkRepo,
) : ViewModel() {
    companion object {
        private const val TAG = "WalletViewModel"
        private val TIMEOUT_RESTORE_WAIT = 30.seconds

        /** Wait before a start retried on a returning network, doubled for each start that failed since one worked. */
        private val START_RETRY_BACKOFF = 2.seconds
        private val START_RETRY_BACKOFF_MAX = 1.minutes
        private const val START_RETRY_BACKOFF_MAX_DOUBLINGS = 5
    }

    val lightningState = lightningRepo.lightningState
    val sparkState = sparkRepo.state
    val walletState = walletRepo.walletState
    private val _isFinishingWalletReset = MutableStateFlow(false)
    val isFinishingWalletReset = _isFinishingWalletReset.asStateFlow()
    val balanceState = walletRepo.balanceState

    @Volatile
    private var isStarting = false
    private val startLock = Any()

    /** A start asked for while another ran, guarded by [startLock]; it runs when that one yields to a stop. */
    private var isStartQueued = false

    /** Whether the migration's own node start ended, started or not; none may run alongside it before. */
    @Volatile
    private var hasMigrationStartEnded = false

    /** Whether the app left the screen since its last foreground start; Android then blocks its network. */
    @Volatile
    private var isStopRequested = false

    /** Starts that failed since the last one that worked. */
    private val startFailureCount = AtomicInteger(0)

    var walletExists by mutableStateOf(walletState.value.walletExists)
        private set

    val isRecoveryMode = lightningRepo.isRecoveryMode

    private val rnMigrationMutex = Mutex()
    private val _isCheckingRNMigration = MutableStateFlow(true)
    val isCheckingRNMigration = _isCheckingRNMigration.asStateFlow()

    private val _isSettingUpWallet = MutableStateFlow(false)

    /** A wallet is being created or restored: the buttons for it wait. */
    val isSettingUpWallet = _isSettingUpWallet.asStateFlow()
    private val _isRNMigrationUnavailable = MutableStateFlow(false)
    val isRNMigrationUnavailable = _isRNMigrationUnavailable.asStateFlow()

    val isShowingMigrationLoading: StateFlow<Boolean> = migrationService.isShowingMigrationLoading
    val isRestoringFromRNRemoteBackup: StateFlow<Boolean> = migrationService.isRestoringFromRNRemoteBackup
    val isWiping: StateFlow<Boolean> = backupRepo.isWiping

    private val _restoreState = MutableStateFlow<RestoreState>(RestoreState.Initial)
    val restoreState: StateFlow<RestoreState> = _restoreState.asStateFlow()

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing = _isRefreshing.asStateFlow()

    private val retryLightningPaymentMutex = Mutex()
    private val backupRestoreMutex = Mutex()
    private val _isRetryingLightningPayment = MutableStateFlow(false)
    val isRetryingLightningPayment = _isRetryingLightningPayment.asStateFlow()

    private val _connectionEditor = MutableStateFlow<ConnectionRecoveryUiState?>(null)
    val connectionEditor = _connectionEditor.asStateFlow()
    private val connectionEditorGeneration = AtomicLong()
    private var connectionRetryJob: Job? = null
    private val startupAttempt = AtomicLong()
    private val _connectionRetryBusy = MutableStateFlow(false)
    val connectionRetryBusy = _connectionRetryBusy.asStateFlow()
    private val _connectionStartupError = MutableStateFlow<ConnectionStartupFailure?>(null)
    val connectionStartupError = _connectionStartupError.asStateFlow()
    private var connectionEditorJob: Job? = null

    private data class AppliedConnection(val walletIndex: Int, val generation: Long, val revision: String?)

    @Volatile
    private var appliedConnection: AppliedConnection? = null

    private fun appliedConnection(owner: WalletConnectionRecovery.Owner, revision: String?) =
        AppliedConnection(owner.walletIndex, owner.generation, revision)

    fun openConnectionRecovery() {
        if (_connectionEditor.value != null) return
        val id = connectionEditorGeneration.incrementAndGet()
        _connectionEditor.update { ConnectionRecoveryUiState(id = id, busy = true) }
        launchConnectionEditorOperation(id) {
            val owner = connectionRecovery.captureOwner()
            connectionRecovery.withOperation(owner) { session ->
                session.replay()
                onchainStarter.compareServer()
                val settings = settingsStore.data.first()
                session.commitCurrentState {
                    updateConnectionEditor(id) {
                        ConnectionRecoveryUiState(
                            id = id,
                            owner = owner,
                            electrum = settings.electrumServer,
                            rgs = settings.rgsServerUrl.orEmpty()
                        )
                    }
                }
            }
        }
    }

    private fun launchConnectionEditorOperation(id: Long, operation: suspend () -> Unit) {
        connectionEditorJob = viewModelScope.launch(bgDispatcher) {
            try {
                runSuspendCatching { operation() }.onFailure { error ->
                    if (error is ConnectionRecoveryOwnerChanged) {
                        invalidateConnectionEditor(id, error)
                    } else {
                        updateConnectionEditor(id) { it.copy(error = error.message) }
                    }
                }
            } catch (error: CancellationException) {
                invalidateConnectionEditor(id, error)
                throw error
            } finally {
                updateConnectionEditor(id) { it.copy(busy = false) }
            }
        }
    }

    fun closeConnectionRecovery() {
        connectionEditorJob?.cancel()
        _connectionEditor.update { null }
    }

    private fun updateConnectionEditor(id: Long, transform: (ConnectionRecoveryUiState) -> ConnectionRecoveryUiState?) {
        _connectionEditor.update { if (it?.id == id) transform(it) else it }
    }

    fun editRecoveryElectrum(value: String) = _connectionEditor.update {
        it?.takeUnless { state -> state.busy }?.copy(electrum = value, saved = false, error = null) ?: it
    }

    fun editRecoveryRgs(value: String) = _connectionEditor.update {
        it?.takeUnless { state -> state.busy }?.copy(rgs = value, saved = false, error = null) ?: it
    }

    fun saveRecoveryConnection(electrum: Boolean) {
        val state = _connectionEditor.value ?: return
        val owner = state.owner ?: return
        if (state.busy) return
        _connectionEditor.update { it?.copy(busy = true, saved = false, error = null) }
        launchConnectionEditorOperation(state.id) {
            connectionRecovery.withOperation(owner) { session ->
                val settings = if (electrum) {
                    val url = state.electrum.trim()
                    lightningRepo.validateElectrumServer(url).getOrThrow()
                    session.save(electrum = url).also { onchainStarter.compareServer() }
                } else {
                    val input = state.rgs.trim()
                    val url = when {
                        input.isBlank() -> Env.ldkRgsServerUrl
                        input.startsWith("https://") || input.startsWith("http://") -> input
                        else -> "https://$input"
                    }
                    url?.let { lightningRepo.validateRgsUrl(it).getOrThrow() }
                    session.save(rgs = WalletConnectionRecovery.RgsChoice(url))
                }
                session.commitCurrentState {
                    updateConnectionEditor(state.id) {
                        it.copy(
                            saved = true,
                            electrum = if (electrum) settings.electrumServer else it.electrum,
                            rgs = if (!electrum) settings.rgsServerUrl.orEmpty() else it.rgs,
                        )
                    }
                }
            }
        }
    }

    fun retryRecoveryConnection() {
        val state = _connectionEditor.value ?: return
        if (state.busy || _connectionRetryBusy.value) return
        val owner = state.owner
        if (owner == null) {
            closeConnectionRecovery()
            openConnectionRecovery()
            return
        }
        updateConnectionEditor(state.id) { it.copy(busy = true, error = null) }
        requestRecoveryRetry(owner, state.id)
    }

    private fun requestRecoveryRetry(
        owner: WalletConnectionRecovery.Owner?,
        editorId: Long?,
        backupOnly: Boolean = false,
    ): Job {
        connectionRetryJob?.takeIf { it.isActive }?.let { return it }
        _connectionRetryBusy.update { true }
        val attempt = startupAttempt.incrementAndGet()
        return viewModelScope.launch(bgDispatcher) {
            var attemptOwner = owner
            try {
                runSuspendCatching {
                    val admittedOwner = attemptOwner ?: connectionRecovery.captureRuntimeOwner().also {
                        attemptOwner = it
                    }
                    retryRecovery(admittedOwner, backupOnly, attempt)
                }.onSuccess { editorId?.let { updateConnectionEditor(it) { null } } }
                    .onFailure { error -> reportStartupFailure(attemptOwner, error, attempt, editorId) }
            } catch (error: CancellationException) {
                editorId?.let { invalidateConnectionEditor(it, error) }
                throw error
            } finally {
                editorId?.let { updateConnectionEditor(it) { state -> state.copy(busy = false) } }
                _connectionRetryBusy.update { false }
            }
        }.also { connectionRetryJob = it }
    }

    private suspend fun reportStartupFailure(
        owner: WalletConnectionRecovery.Owner?,
        error: Throwable,
        attempt: Long,
        editorId: Long? = null,
    ) {
        if (error is ConnectionRecoveryOwnerChanged) {
            if (startupAttempt.get() == attempt) _connectionStartupError.update { null }
            editorId?.let { invalidateConnectionEditor(it, error) }
            return
        }
        if (error is RecoveryModeError || error is WipeInProgressError || error is NodeStartYieldedToStopError) return
        Logger.error("Wallet connection recovery startup failed", error, context = TAG)
        if (startupAttempt.get() != attempt) return
        if (owner == null) {
            _connectionStartupError.update {
                ConnectionStartupFailure(error.message ?: context.getString(R.string.common__error_body))
            }
            editorId?.let { updateConnectionEditor(it) { state -> state.copy(busy = false, error = error.message) } }
            ToastEventBus.send(error)
            return
        }
        runSuspendCatching {
            connectionRecovery.withOperation(owner) { session ->
                val markersClear = runSuspendCatching { !backupRepo.hasPendingWalletRestore() }.getOrDefault(false)
                val requiresRecovery = !markersClear || runSuspendCatching {
                    session.pendingRevision() != null
                }.getOrDefault(true)
                val published = session.commitCurrentState {
                    if (startupAttempt.get() != attempt) return@commitCurrentState false
                    _connectionStartupError.update {
                        ConnectionStartupFailure(
                            message = error.message ?: context.getString(R.string.common__error_body),
                            canProceedWithoutRestore = markersClear,
                            requiresRecovery = requiresRecovery,
                            owner = owner,
                        )
                    }
                    editorId?.let {
                        updateConnectionEditor(
                            it
                        ) { state -> state.copy(busy = false, error = error.message) }
                    }
                    true
                }
                if (published) ToastEventBus.send(error)
            }
        }.onFailure {
            if (it is ConnectionRecoveryOwnerChanged) editorId?.let { id -> invalidateConnectionEditor(id, it) }
            Logger.warn("Startup failure owner is no longer available", it, context = TAG)
        }
    }

    private fun invalidateConnectionEditor(id: Long, error: Throwable) = updateConnectionEditor(id) {
        it.copy(owner = null, busy = false, error = error.message)
    }

    private var syncJob: Job? = null

    @Volatile
    private var pendingWalletStart = false

    init {
        checkAndPerformRNMigration()
        collectStates()
        observeNetworkState()
    }

    private fun observeNetworkState() = viewModelScope.launch(bgDispatcher) {
        connectivityRepo.isOnline.collectLatest { state ->
            if (state == ConnectivityState.CONNECTED && _isCheckingRNMigration.value) {
                checkAndPerformRNMigration()
            } else if (state == ConnectivityState.CONNECTED && pendingWalletStart) {
                val isChecked = migrationService.isMigrationChecked()
                if (!isChecked && migrationService.hasRNWalletData()) {
                    pendingWalletStart = false
                    Logger.info("Network restored, retrying RN migration...", context = TAG)
                    checkAndPerformRNMigration()
                } else {
                    // A network that drops again cancels the wait and keeps the start pending.
                    delay(startRetryBackoff())
                    // In the background the start is left to the next foreground.
                    if (isStopRequested) return@collectLatest
                    Logger.info("Network restored, retrying wallet start...", context = TAG)
                    launchStart()
                }
            }
        }
    }

    private fun startRetryBackoff(): Duration {
        val failures = startFailureCount.get()
        if (failures == 0) return Duration.ZERO
        val doublings = (failures - 1).coerceAtMost(START_RETRY_BACKOFF_MAX_DOUBLINGS)
        return (START_RETRY_BACKOFF * (1 shl doublings)).coerceAtMost(START_RETRY_BACKOFF_MAX)
    }

    private suspend fun isNetworkConnected(): Boolean {
        val state = connectivityRepo.isOnline.first()
        return state == ConnectivityState.CONNECTED
    }

    private fun checkAndPerformRNMigration() = viewModelScope.launch(bgDispatcher) {
        val startMigratedWallet = rnMigrationMutex.withLock {
            wipeCoordinator.state.first { !it.isGateUp }
            _isRNMigrationUnavailable.update { false }
            runSuspendCatching { checkAndMigrateRNWallet() }.onFailure {
                _isRNMigrationUnavailable.update { _isCheckingRNMigration.value }
                Logger.warn("Failed to check RN migration admission", it, context = TAG)
            }.getOrDefault(false)
        }
        if (!startMigratedWallet) return@launch
        runSuspendCatching {
            if (!isNetworkConnected()) {
                Logger.warn("Network offline, dismissing loader and skipping wallet start", context = TAG)
                migrationService.setShowingMigrationLoading(false)
                pendingWalletStart = true
                return@runSuspendCatching
            }
            startNode(0)
            hasMigrationStartEnded = true
            // The loader's foreground may have come before this start ended and done nothing. On screen this
            // runs a start that yielded and cancels a stop the loader's background deferred meanwhile, which
            // would stop the node this started; a running node's start is skipped.
            if (isAppOnScreen()) start()
        }.onFailure { handleRNMigrationFailure(it) }
    }

    private suspend fun checkAndMigrateRNWallet(): Boolean {
        if (!_isCheckingRNMigration.value || walletRepo.checkWalletAvailable().isFailure) return false
        if (migrationService.isMigrationChecked()) {
            loadCacheIfWalletExists()
            _isCheckingRNMigration.update { false }
            return false
        }
        if (migrationService.hasNativeWalletData() || !migrationService.hasRNWalletData()) {
            migrationService.markMigrationChecked()
            loadCacheIfWalletExists()
            _isCheckingRNMigration.update { false }
            return false
        }
        var migrationStarted = false
        return runSuspendCatching {
            connectionRecovery.withIdentityChange(
                isStillNeeded = {
                    walletRepo.checkWalletAvailable().getOrThrow()
                    !migrationService.isMigrationChecked() &&
                        !migrationService.hasNativeWalletData() && migrationService.hasRNWalletData()
                },
            ) {
                walletRepo.checkWalletAvailable().getOrThrow()
                migrationStarted = true
                migrationService.setShowingMigrationLoading(true)
                Logger.info("RN wallet data found, starting migration...", context = TAG)
                try {
                    migrationService.migrateFromReactNative()
                } catch (error: CancellationException) {
                    // A wipe ended the import, so its screen ends too
                    migrationService.setShowingMigrationLoading(false)
                    throw error
                }
            }
            walletRepo.setWalletExistsState()
            walletExists = walletRepo.walletExists()
            loadCacheIfWalletExists()
            _isCheckingRNMigration.update { false }
            if (!walletExists) migrationService.setShowingMigrationLoading(false)
            walletExists
        }.onFailure {
            if (migrationStarted) {
                handleRNMigrationFailure(it)
            } else {
                throw it
            }
        }.getOrDefault(false)
    }

    private suspend fun handleRNMigrationFailure(error: Throwable) {
        if (walletRepo.checkWalletAvailable().isFailure) return
        Logger.error("RN migration failed", error, context = TAG)
        migrationService.markMigrationChecked()
        migrationService.setShowingMigrationLoading(false)
        _isCheckingRNMigration.update { false }
        ToastEventBus.send(
            type = Toast.ToastType.ERROR,
            title = "Migration Failed",
            description = if (error is LegacyPassphraseUnreadable) {
                context.getString(R.string.migration__passphrase_unreadable)
            } else {
                "Please restore your wallet manually using your recovery phrase"
            },
        )
    }

    private fun loadCacheIfWalletExists() {
        if (walletExists) {
            walletRepo.loadFromCache()
        }
    }

    private fun collectStates() = viewModelScope.launch {
        // The gate can drop without a wallet state change, so the pending restore check also runs then
        val isWipeGateUp = wipeCoordinator.state.map { it.isGateUp }.distinctUntilChanged()
        combine(walletState, isWipeGateUp) { state, isGateUp -> state to isGateUp }.collect { (state, isGateUp) ->
            walletExists = state.walletExists
            if (state.walletResetRecovery != WalletResetRecovery.Clear) return@collect
            if (!isGateUp && _isCheckingRNMigration.value) checkAndPerformRNMigration()
            if (!state.walletExists) {
                appliedConnection = null
                _connectionStartupError.update { null }
                closeConnectionRecovery()
                return@collect
            }
            if (isGateUp) return@collect

            when (_restoreState.value) {
                RestoreState.InProgress.Wallet -> supervisorScope {
                    val restore = async { restoreFromBackup() }
                    try {
                        restore.await()
                    } catch (_: CancellationException) {
                        // Identity replacement cancels its admitted restore, not the wallet-state observer.
                        currentCoroutineContext().ensureActive()
                    }
                }
                RestoreState.Initial if backupRepo.hasPendingWalletRestore() -> {
                    _restoreState.update { RestoreState.BackupFailed(1) }
                }

                else -> Unit
            }
        }
    }

    private suspend fun restoreFromBackup(
        resumePendingWalletBackup: Boolean = false,
        connectionSession: WalletConnectionRecovery.Session? = null,
    ) {
        if (connectionSession == null) {
            runSuspendCatching {
                connectionRecovery.withCurrentWallet {
                    restoreFromBackup(resumePendingWalletBackup, it)
                }
            }.onFailure {
                Logger.error("Connection recovery restore admission failed", it, context = TAG)
                _restoreState.update { RestoreState.BackupFailed(it.backupRetryCount() + 1, true) }
                backupRepo.setRestorePending(false)
                ToastEventBus.send(it)
            }
            return
        }
        if (!backupRestoreMutex.tryLock()) return
        val retryCount = _restoreState.value.backupRetryCount()
        _restoreState.update { RestoreState.InProgress.Metadata }
        // An earlier try can have left it, and this one can be from VSS. A remote restore sets it again.
        migrationService.setRestoringFromRNRemoteBackup(false)
        try {
            runSuspendCatching {
                if (resumePendingWalletBackup) {
                    backupRepo.performFullRestoreFromLatestBackup(
                        onCacheRestored = walletRepo::loadFromCache,
                        connectionSession = connectionSession,
                    )
                        .getOrThrow()
                        .also { pubkyRepo.scheduleInitializationAfterRestore() }
                } else {
                    restoreFromMostRecentBackup(connectionSession)
                }
            }.onSuccess { failedCategories ->
                _restoreState.update { RestoreState.Completed(failedCategories) }
                restorePubkySwaps()
            }.onFailure {
                Logger.error("Restore from backup failed", it, context = TAG)
                ToastEventBus.send(it)
                val pendingRestore = runSuspendCatching { backupRepo.hasPendingWalletRestore() }.getOrDefault(true)
                _restoreState.update { RestoreState.BackupFailed(retryCount + 1, pendingRestore) }
            }
        } finally {
            backupRepo.setRestorePending(false)
            backupRestoreMutex.unlock()
        }
    }

    private suspend fun restoreFromMostRecentBackup(
        connectionSession: WalletConnectionRecovery.Session,
    ): Set<BackupCategory> {
        val (rnTimestamp, vssTimestamp) = coroutineScope {
            val rn = async { migrationService.getRNRemoteBackupTimestamp() }
            val vss = async { backupRepo.getLatestBackupTime() }
            rn.await() to vss.await()
        }

        val shouldRestoreRN = when {
            rnTimestamp == null -> false
            vssTimestamp == null || vssTimestamp == 0uL -> true
            else -> rnTimestamp >= vssTimestamp
        }

        val failedCategories = if (shouldRestoreRN) {
            restoreFromRNRemoteBackup(connectionSession)
        } else {
            backupRepo.performFullRestoreFromLatestBackup(
                onCacheRestored = walletRepo::loadFromCache,
                connectionSession = connectionSession,
            )
                .getOrThrow()
        }

        pubkyRepo.scheduleInitializationAfterRestore()
        return failedCategories
    }

    private suspend fun restoreFromRNRemoteBackup(
        connectionSession: WalletConnectionRecovery.Session,
    ): Set<BackupCategory> {
        val legacyRestore = runSuspendCatching {
            migrationService.restoreFromRNRemoteBackup()
            walletRepo.loadFromCache()
        }
        if (legacyRestore.isSuccess) {
            backupRepo.restoreUsdtRecoveryAfterLegacyMigration(connectionSession).getOrThrow()
            return emptySet()
        }
        Logger.warn(
            "RN remote backup restore failed, falling back to VSS",
            legacyRestore.exceptionOrNull(),
            context = TAG,
        )
        return backupRepo.performFullRestoreFromLatestBackup(
            onCacheRestored = walletRepo::loadFromCache,
            connectionSession = connectionSession,
        )
            .getOrThrow()
    }

    fun onRestoreContinue() {
        viewModelScope.launch(bgDispatcher) {
            val shouldPrune = !settingsStore.restoredMonitoredTypesFromBackup
            settingsStore.update {
                it.copy(pendingRestoreAddressTypePrune = it.pendingRestoreAddressTypePrune || shouldPrune)
            }
        }
        _restoreState.update { RestoreState.Settled }
    }

    private var pubkySwapsRestoreJob: Job? = null

    /**
     * Finishes swap routes a restored wallet left in flight: each is rebuilt from its provider's listing and claimed to
     * Savings, since the contact's address did not survive the restore, so the user learns the payment came back.
     */
    private fun restorePubkySwaps() {
        if (!pubkySwapsRouteRepo.isEnabled) return
        // One restore watches the contacts at a time; a wipe ends it.
        pubkySwapsRestoreJob?.cancel()
        pubkySwapsRestoreJob = viewModelScope.launch(bgDispatcher) {
            pubkySwapsRouteRepo.restoredSwaps().collect { swaps ->
                Logger.info(
                    "Restored '${swaps.restored.size}' Pubky Swaps routes, '${swaps.known.size}' known",
                    context = TAG,
                )
                // A known swap keeps the destination it was committed with, such as the contact, so it is driven
                // silently.
                swaps.known.forEach { launch { pubkySwapsRouteRepo.awaitClaim(it) } }
                swaps.restored.forEach { swapId ->
                    launch {
                        pubkySwapsRouteRepo.awaitClaim(swapId).onSuccess {
                            // The claim also opens the received sheet above the toasts: stay until dismissed, with
                            // later toasts waiting behind, so the user still sees why the money came back once that
                            // sheet closes.
                            ToastEventBus.send(
                                type = Toast.ToastType.INFO,
                                title = context.getString(R.string.wallet__swap_route_restored_title),
                                description = context.getString(R.string.wallet__swap_route_restored_text),
                                autoHide = false,
                                interruptible = false,
                            )
                        }
                    }
                }
            }
        }
    }

    fun onRestoreRetry() = requestRecoveryRetry(owner = null, editorId = null)

    private suspend fun retryRecovery(owner: WalletConnectionRecovery.Owner, backupOnly: Boolean, attempt: Long) {
        connectionRecovery.withOperation(owner) { session ->
            val revision = session.replay()
            onchainStarter.compareServer()
            connectionRecovery.withStartup(owner) { startupSession ->
                val connection = appliedConnection(owner, revision)
                if (!backupOnly || (revision != null && appliedConnection != connection)) {
                    if (!backupOnly && !backupRepo.hasPendingWalletRestore()) _restoreState.update { it.countRetry() }
                    setInitNodeLifecycleState()
                    migrationService.lockChannelMigration()
                    try {
                        val channelMigration = buildChannelMigrationIfAvailable()
                        startNodeOwned(owner.walletIndex, channelMigration, isRestoreRetry = true) {
                            startupSession.commitCurrentState { appliedConnection = connection }
                        }.getOrThrow()
                    } finally {
                        migrationService.unlockChannelMigration()
                    }
                }
            }
            if (backupOnly || backupRepo.hasPendingWalletRestore()) {
                backupRepo.setRestorePending(true)
                restoreFromBackup(resumePendingWalletBackup = true, connectionSession = session)
                if (_restoreState.value !is RestoreState.Completed) {
                    session.complete(revision)
                    // Restore failures carry their own required-state gate; optional profile work is not a node error.
                    session.commitCurrentState {
                        if (startupAttempt.get() == attempt) _connectionStartupError.update { null }
                    }
                    return@withOperation
                }
            }
            session.complete(revision)
            session.commitCurrentState {
                if (startupAttempt.get() == attempt) _connectionStartupError.update { null }
            }
        }
    }

    fun onBackupRestoreRetry() = requestRecoveryRetry(owner = null, editorId = null, backupOnly = true)

    @Suppress("ForbiddenComment")
    fun onProceedWithoutRestore(onDone: () -> Unit) = viewModelScope.launch {
        val failure = _connectionStartupError.value
        val attempt = startupAttempt.get()
        if (_connectionRetryBusy.value || isStarting) return@launch
        if (failure?.canProceedWithoutRestore == false) return@launch
        if (failure == null && _restoreState.value !is RestoreState.BackupFailed) return@launch
        runSuspendCatching {
            val owner = failure?.owner ?: connectionRecovery.captureRuntimeOwner()
            connectionRecovery.withOperation(owner) { session ->
                if (!canStillProceed(session, failure, attempt)) return@withOperation
                val revision = session.pendingRevision()
                if (revision != null) {
                    if (appliedConnection != appliedConnection(owner, revision) ||
                        lightningState.value.nodeLifecycleState !is NodeLifecycleState.Running
                    ) {
                        session.commitCurrentState {
                            if (startupAttempt.get() == attempt && _connectionStartupError.value === failure) {
                                _connectionStartupError.update {
                                    ConnectionStartupFailure(
                                        message = context.getString(R.string.onboarding__connection_saved),
                                        owner = owner,
                                    )
                                }
                            }
                        }
                        return@withOperation
                    }
                    session.complete(revision)
                }
                // TODO start LDK without trying to restore backup state from VSS if possible
                if (lightningState.value.nodeLifecycleState is NodeLifecycleState.ErrorStarting) {
                    lightningRepo.stop().getOrThrow()
                    delay(LOADING_MS.milliseconds)
                }
                if (!canStillProceed(session, failure, attempt)) return@withOperation
                session.commitCurrentState {
                    if (startupAttempt.get() != attempt || _connectionStartupError.value !== failure) {
                        return@commitCurrentState
                    }
                    _connectionStartupError.update { null }
                    _restoreState.update { RestoreState.Settled }
                    onDone()
                }
            }
        }.onFailure { Logger.error("Proceed without restore admission failed", it, context = TAG) }
    }

    private suspend fun canStillProceed(
        session: WalletConnectionRecovery.Session,
        failure: ConnectionStartupFailure?,
        attempt: Long,
    ): Boolean {
        if (runSuspendCatching { !backupRepo.hasPendingWalletRestore() }.getOrDefault(false)) return true
        session.commitCurrentState {
            if (startupAttempt.get() == attempt && _connectionStartupError.value === failure) {
                _connectionStartupError.update { it?.copy(canProceedWithoutRestore = false) }
                _restoreState.update { (it as? RestoreState.BackupFailed)?.copy(hasPendingWalletRestore = true) ?: it }
            }
        }
        return false
    }

    fun setInitNodeLifecycleState() = lightningRepo.setInitNodeLifecycleState()

    fun start(walletIndex: Int = 0) {
        isStopRequested = false
        // Cancel before the guards: a start that short-circuits never reaches LightningRepo.start,
        // so a stop deferred by an earlier background would fire while the app is foregrounded.
        lightningRepo.cancelPendingStop()

        launchStart(walletIndex)
    }

    /**
     * Starts the node a migration left unstarted, as its start does when the app is off screen. The migration loader
     * hides the wallet screen whose foreground starts the node, so the loader calls this on each of its own.
     */
    fun startAfterMigration() {
        if (!hasMigrationStartEnded) return
        // Also with the node running: this cancels the stop the loader's background deferred, and a running
        // node's start is skipped.
        start()
    }

    private fun launchStart(walletIndex: Int = 0, isYieldRelaunch: Boolean = false) {
        if (!walletExists) return
        synchronized(startLock) {
            if (isStarting) {
                isStartQueued = true
                return
            }
            isStarting = true
            isStartQueued = false
        }
        pendingWalletStart = false

        // On its own: savings show and work without the network and before the node, whose start joins the same open
        viewModelScope.launch(bgDispatcher) {
            if (walletRepo.checkWalletAvailable().isSuccess) onchainStarter.ensureOpen(walletIndex)
        }
        viewModelScope.launch(bgDispatcher) {
            var result: Result<Unit>? = null
            try {
                if (walletRepo.checkWalletAvailable().isFailure) return@launch
                if (!isNetworkConnected()) {
                    Logger.warn("Network offline, skipping wallet start", context = TAG)
                    pendingWalletStart = true

                    if (migrationService.isShowingMigrationLoading.value) {
                        migrationService.setShowingMigrationLoading(false)
                    }
                    return@launch
                }

                waitForRestoreIfNeeded()

                result = startNode(walletIndex)
            } finally {
                val isQueued = synchronized(startLock) {
                    isStarting = false
                    isStartQueued.also { isStartQueued = false }
                }
                onStartEnded(walletIndex, result, isQueued, isYieldRelaunch)
            }
        }
    }

    private fun onStartEnded(walletIndex: Int, result: Result<Unit>?, isQueued: Boolean, isYieldRelaunch: Boolean) {
        // Null when the start waits for the network or was cancelled.
        val error = (result ?: return).exceptionOrNull()
        when {
            error == null -> {
                startFailureCount.set(0)
                // A foreground asked for a start while this one ran. A stop deferred before it may stop this
                // start's node past cancelling, and starting a node that runs is skipped.
                if (isQueued && !isStopRequested) launchStart(walletIndex)
            }

            // A start that yielded to a background stop runs again on the next foreground, or now when that
            // foreground came while it still ran.
            error is NodeStartYieldedToStopError -> relaunchYieldedStart(walletIndex, isQueued, isYieldRelaunch)
            error is RecoveryModeError || error is WipeInProgressError ||
                error is ConnectionRecoveryOwnerChanged -> Unit

            // The node started and a later step failed, which another start would skip.
            lightningState.value.nodeLifecycleState.isRunning() -> Unit

            else -> {
                startFailureCount.incrementAndGet()
                pendingWalletStart = true
                // A foreground asked for a start while this one ran. With the network up nothing else would run
                // it; a further one needs a new request, so this does not repeat on its own.
                if (isQueued && !isStopRequested) launchStart(walletIndex)
            }
        }
    }

    private suspend fun waitForRestoreIfNeeded() {
        if (!_restoreState.value.isOngoing()) return
        val finished = withTimeoutOrNull(TIMEOUT_RESTORE_WAIT) {
            _restoreState.first { !it.isOngoing() }
        }
        if (finished != null) return
        if (migrationService.isRestoringFromRNRemoteBackup.value) {
            Logger.warn("RN remote restore still running, waiting for channel state", context = TAG)
            _restoreState.first { !it.isOngoing() }
            return
        }
        Logger.warn("waitForRestoreIfNeeded timeout, proceeding anyway", context = TAG)
    }

    private fun buildChannelMigrationIfAvailable(): ChannelDataMigration? =
        migrationService.peekPendingChannelMigration()?.let { migration ->
            ChannelDataMigration(
                channelManager = migration.channelManager.map { it.toUByte() },
                channelMonitors = migration.channelMonitors.map { monitor -> monitor.map { it.toUByte() } },
            )
        }

    private suspend fun startNode(walletIndex: Int = 0): Result<Unit> {
        val attempt = startupAttempt.incrementAndGet()
        var owner: WalletConnectionRecovery.Owner? = null
        return runSuspendCatching {
            val admittedOwner = connectionRecovery.captureRuntimeOwner().also { owner = it }
            require(admittedOwner.walletIndex == walletIndex) { "Wallet startup owner changed" }
            val revision = connectionRecovery.withStartup(admittedOwner) { session ->
                session.commitCurrentState {
                    if (startupAttempt.get() == attempt) _connectionStartupError.update { null }
                }
                val revision = session.replay()
                onchainStarter.compareServer()
                val connection = appliedConnection(admittedOwner, revision)
                migrationService.lockChannelMigration()
                try {
                    // A skipped start of a running node cannot acknowledge a newly saved configuration.
                    startNodeOwned(
                        walletIndex,
                        buildChannelMigrationIfAvailable(),
                        isRestoreRetry = revision != null && appliedConnection != connection,
                    ) {
                        session.commitCurrentState { appliedConnection = connection }
                    }.getOrThrow()
                } finally {
                    migrationService.unlockChannelMigration()
                }
                revision
            }
            connectionRecovery.withOperation(admittedOwner) { session ->
                session.complete(revision)
                session.commitCurrentState {
                    if (startupAttempt.get() == attempt) _connectionStartupError.update { null }
                }
            }
        }.onFailure { reportStartupFailure(owner, it, attempt) }
    }

    private suspend fun startNodeOwned(
        walletIndex: Int,
        channelMigration: ChannelDataMigration?,
        isRestoreRetry: Boolean,
        onStarted: suspend () -> Unit,
    ): Result<Unit> {
        // The app left the screen while this start waited. A foreground start cancels a deferred stop itself, so
        // the node start leaves alone one deferred since: it stops the node this starts.
        if (isStopRequested) return Result.failure(NodeStartYieldedToStopError(null))
        // A server change in progress starts the node itself, and a stop can land while this start waits for it.
        lightningRepo.awaitConfigChange()
        // Read before the check below: the keep-alive service clears its flag before it stops the node, so a stop
        // that check misses is counted after this reading and the start yields to it.
        val stopRequests = lightningRepo.stopRequests()
        // Off screen only the keep-alive service holds the node. Without it nothing would stop the node this
        // starts, so the next foreground starts it.
        if (!isAppOnScreen() && !nodeServiceFgState.isForegroundServiceRunning) {
            return Result.failure(NodeStartYieldedToStopError(null))
        }
        val result = if (isRestoreRetry) {
            lightningRepo.restartNode(
                channelMigration,
                walletIndex,
                shouldCancelPendingStop = false,
                stopRequestsSeen = stopRequests,
            )
        } else {
            lightningRepo.start(
                walletIndex,
                channelMigration = channelMigration,
                shouldCancelPendingStop = false,
                stopRequestsSeen = stopRequests,
            )
        }
        return result
            .onSuccess {
                onStarted()
                if (channelMigration != null) {
                    migrationService.consumePendingChannelMigration()
                }
                walletRepo.setWalletExistsState()
                connectMigrationPeers()
                walletRepo.syncBalances()
                if (_restoreState.value.isIdle()) {
                    walletRepo.refreshBip21()
                }
                if (pubkySwapsRouteRepo.isEnabled) pubkySwapsRouteRepo.resumeUnfinishedSwaps()
                // checkForOrphanedChannelMonitorRecovery()
            }
    }

    private fun relaunchYieldedStart(walletIndex: Int, isQueued: Boolean, isYieldRelaunch: Boolean) {
        // In the background the next foreground starts the node. No stop is requested when the keep-alive service
        // holds the node there, so the screen is checked too: that service's own stop must not be undone.
        if (isStopRequested || !isAppOnScreen()) return
        // On screen the stop was not this app leaving it, so the node starts again: once on its own, and again
        // only for a foreground start asked for meanwhile.
        if (isQueued || !isYieldRelaunch) launchStart(walletIndex, isYieldRelaunch = true)
    }

    private fun isAppOnScreen(): Boolean = App.currentActivity?.hasStartedActivity == true

    private var openedReceivePresentationId: String? = null

    private suspend fun connectMigrationPeers() {
        val peerUris = migrationService.tryFetchMigrationPeersFromBackup()
        for (uri in peerUris) {
            runCatching {
                val peer = PeerDetails.of(uri)
                lightningRepo.connectPeer(peer)
            }.onFailure {
                Logger.error("Failed to connect migration peer: $uri", it, context = TAG)
            }
        }
    }

    fun stop() {
        if (!walletExists) return

        isStopRequested = true
        lightningRepo.stopDebounced()
    }

    fun refreshState() = viewModelScope.launch {
        onchainStarter.requestSync(OnchainSyncReason.PULL_TO_REFRESH)
        if (!lightningState.value.nodeLifecycleState.isRunning()) return@launch
        walletRepo.syncNodeAndWallet()
            .onFailure {
                Logger.error("Failed to refresh state: ${it.message}", it)
                if (it is CancellationException || it.isTxSyncTimeout()) return@onFailure
                ToastEventBus.send(it)
            }
    }

    suspend fun refreshChannelsAndPeers() {
        lightningRepo.refreshChannelsAndPeers(onRefreshed = walletRepo::refreshMaxSendLightning)
    }

    /**
     * Refresh wallet balances and channel state from the running node without a chain sync, so a
     * just-received payment is reflected immediately (e.g. when entering the transfer-to-savings flow).
     */
    fun refreshBalances() = viewModelScope.launch {
        walletRepo.syncBalances()
        lightningRepo.syncState()
    }

    suspend fun resetPaymentRoutingCachesAndWait(): Result<Unit> {
        if (!retryLightningPaymentMutex.tryLock()) return Result.failure(LightningPaymentRetryInProgressError())

        _isRetryingLightningPayment.update { true }
        return try {
            lightningRepo.resetPaymentRoutingCachesAndWait()
        } finally {
            _isRetryingLightningPayment.update { false }
            retryLightningPaymentMutex.unlock()
        }
    }

    fun onPullToRefresh() {
        // Cancel any existing sync, manual or event triggered
        syncJob?.cancel()
        walletRepo.cancelSyncByEvent()
        lightningRepo.clearPendingSync()

        syncJob = viewModelScope.launch {
            // Beside it: a node that is slow, starting or stopped does not hold the refresh of savings up
            if (lightningState.value.nodeLifecycleState.isRunning()) {
                launch { walletRepo.syncNodeAndWallet(source = SyncSource.MANUAL) }
            }
            _isRefreshing.update { true }
            try {
                // A failure shows where savings do, with the time of the last sync
                onchainStarter.sync(OnchainSyncReason.PULL_TO_REFRESH)
            } finally {
                _isRefreshing.update { false }
            }
        }
    }

    fun updateBip21Invoice(
        amountSats: ULong? = walletState.value.bip21AmountSats,
        description: String = walletState.value.bip21Description,
    ) = viewModelScope.launch {
        walletRepo.updateBip21Invoice(amountSats, description).onFailure { error ->
            ToastEventBus.send(
                type = Toast.ToastType.ERROR,
                title = context.getString(R.string.wallet__error_invoice_update),
                description = error.message ?: context.getString(R.string.common__error_body)
            )
        }
    }

    fun updateOnchainBip21Amount(amountSats: ULong?) = viewModelScope.launch {
        walletRepo.updateOnchainBip21Amount(amountSats).onFailure { error ->
            ToastEventBus.send(
                type = Toast.ToastType.ERROR,
                title = context.getString(R.string.wallet__error_invoice_update),
                description = error.message ?: context.getString(R.string.common__error_body)
            )
        }
    }

    fun retryReceiveInvoice() = viewModelScope.launch {
        walletRepo.retryReceiveInvoice().onFailure { error ->
            ToastEventBus.send(
                type = Toast.ToastType.ERROR,
                title = context.getString(R.string.wallet__error_invoice_update),
                description = error.message ?: context.getString(R.string.common__error_body)
            )
        }
    }

    /**
     * Resets the receive request once per sheet [presentationId], so an activity recreation keeps the open one.
     * Returns whether this call opened it.
     */
    fun openReceive(presentationId: String): Boolean {
        if (openedReceivePresentationId == presentationId) return false
        openedReceivePresentationId = presentationId
        resetPreActivityMetadataTagsForCurrentInvoice()
        refreshReceiveState()
        return true
    }

    fun refreshReceiveState() = viewModelScope.launch {
        launch { blocktankRepo.refreshInfo() }
        walletRepo.refreshReceiveState().onFailure { error ->
            ToastEventBus.send(
                type = Toast.ToastType.ERROR,
                title = context.getString(R.string.wallet__error_invoice_update),
                description = error.message ?: context.getString(R.string.common__error_body)
            )
        }
    }

    fun wipeWallet(reason: WipeReason) = viewModelScope.launch(bgDispatcher) {
        wipeCoordinator.begin(reason).onFailure {
            ToastEventBus.send(
                type = Toast.ToastType.ERROR,
                title = context.getString(R.string.common__error),
                description = context.getString(R.string.security__wipe_not_started),
            )
        }
    }

    fun refreshWalletResetRecovery() {
        walletRepo.refreshWalletResetRecovery()
        if (_isCheckingRNMigration.value) checkAndPerformRNMigration()
    }

    fun finishPendingWalletReset(attemptId: String) = viewModelScope.launch {
        if (isWiping.value || !_isFinishingWalletReset.compareAndSet(false, true)) return@launch
        try {
            walletRepo.wipeWallet(expectedPendingAttemptId = attemptId).onFailure { toastIdentityFailure(it) }
        } finally {
            _isFinishingWalletReset.update { false }
        }
    }

    suspend fun createWallet(bip39Passphrase: String?) = whileSettingUp { createNewWallet(bip39Passphrase) }

    suspend fun restoreWallet(mnemonic: String, bip39Passphrase: String?) =
        whileSettingUp { restoreExistingWallet(mnemonic, bip39Passphrase) }

    /** A second tap does nothing while the first one is worked on. */
    private suspend fun whileSettingUp(block: suspend () -> Unit) {
        if (_isCheckingRNMigration.value || !_isSettingUpWallet.compareAndSet(expect = false, update = true)) return
        try {
            block()
        } finally {
            _isSettingUpWallet.update { false }
        }
    }

    private suspend fun createNewWallet(bip39Passphrase: String?) {
        checkCanSetUpWallet().getOrElse {
            toastIdentityFailure(it)
            return
        }
        setInitNodeLifecycleState()
        walletRepo.createWallet(bip39Passphrase)
            .onSuccess {
                // The acknowledged new wallet must not inherit a cancelled restore's screen state.
                _restoreState.update { RestoreState.Initial }
                _connectionStartupError.update { null }
                closeConnectionRecovery()
                backupRepo.scheduleFullBackup()
            }
            .onFailure { toastIdentityFailure(it) }
    }

    /** For a create, restore or wipe that failed: a refusal has a text of its own. */
    private suspend fun toastIdentityFailure(error: Throwable) {
        val refusal = when (error) {
            is WalletAlreadyExists -> R.string.onboarding__error_wallet_exists
            is WalletChangeStillRunning -> R.string.security__wipe_gate_setup_running
            else -> return ToastEventBus.send(error)
        }
        ToastEventBus.send(
            type = Toast.ToastType.ERROR,
            title = context.getString(R.string.common__error),
            description = context.getString(refusal),
        )
    }

    // Before the state of a wallet that is there already is touched
    private suspend fun checkCanSetUpWallet(): Result<Unit> =
        walletRepo.checkWalletAvailable().fold({ walletRepo.checkNoWalletStored() }, { Result.failure(it) })

    private suspend fun restoreExistingWallet(mnemonic: String, bip39Passphrase: String?) {
        checkCanSetUpWallet().getOrElse {
            toastIdentityFailure(it)
            return
        }
        setInitNodeLifecycleState()
        _restoreState.update { RestoreState.InProgress.Wallet }
        // The node starts and syncs long before the backup is read, so ordinary uploads are held from
        // here rather than from the restore itself, which would upload over the backup it has not read.
        backupRepo.setRestorePending(true)

        var isRestored = false
        try {
            val result = walletRepo.restoreWallet(mnemonic = mnemonic, bip39Passphrase = bip39Passphrase)
            isRestored = result.isSuccess
            result.onFailure { toastIdentityFailure(it) }
        } finally {
            // Also when a wipe ended the restore
            if (!isRestored) releaseRestoreHolds()
        }
    }

    private fun releaseRestoreHolds() {
        // No wallet came of it: one that is created next has no backup to restore
        _restoreState.update { RestoreState.Initial }
        // Nothing reaches restoreFromBackup when the wallet was never created, so release here.
        backupRepo.setRestorePending(false)
    }

    // region debug methods

    fun addTagToSelected(newTag: String) = viewModelScope.launch {
        walletRepo.addTagToSelected(newTag).onFailure {
            ToastEventBus.send(it)
        }
    }

    fun removeTag(tag: String) = viewModelScope.launch {
        walletRepo.removeTag(tag).onFailure {
            ToastEventBus.send(it)
        }
    }

    fun resetPreActivityMetadataTagsForCurrentInvoice() = viewModelScope.launch {
        walletRepo.resetPreActivityMetadataTagsForCurrentInvoice()
    }

    fun updateBip21Description(newText: String) {
        if (newText.isEmpty()) {
            Logger.warn(context.getString(R.string.common__empty))
        }
        walletRepo.setBip21Description(newText)
    }

    fun setBip21AmountSats(amountSats: ULong?) {
        walletRepo.setBip21AmountSats(amountSats?.takeIf { it > 0uL })
    }

    suspend fun handleHideBalanceOnOpen() {
        val hideBalanceOnOpen = settingsStore.data.map { it.hideBalanceOnOpen }.first()
        if (hideBalanceOnOpen) {
            settingsStore.update { it.copy(hideBalance = true) }
        }
    }
}

sealed interface RestoreState {
    data object Initial : RestoreState

    sealed interface InProgress : RestoreState {
        object Wallet : InProgress
        object Metadata : InProgress
    }

    data class Retry(val count: Int) : RestoreState
    data class BackupFailed(val count: Int, val hasPendingWalletRestore: Boolean = true) : RestoreState

    /** @param failedCategories backup categories that were found but could not be restored. */
    data class Completed(val failedCategories: Set<BackupCategory> = emptySet()) : RestoreState
    data object Settled : RestoreState

    fun retryCount() = when (this) {
        is Retry -> count
        is BackupFailed -> count
        else -> 0
    }

    fun backupRetryCount() = (this as? BackupFailed)?.count ?: 0
    fun countRetry(): RestoreState = when (this) {
        is Retry -> Retry(count + 1)
        is BackupFailed -> copy(count = count + 1)
        else -> Retry(1)
    }
    fun isOngoing() = this is InProgress
    fun isIdle() = this is Initial || this is Settled
}

class LightningPaymentRetryInProgressError : AppError("Lightning payment retry already in progress")

@Immutable
data class ConnectionRecoveryUiState(
    internal val id: Long = 0,
    internal val owner: WalletConnectionRecovery.Owner? = null,
    val electrum: String = "",
    val rgs: String = "",
    val busy: Boolean = false,
    val saved: Boolean = false,
    val error: String? = null,
)

@Immutable
data class ConnectionStartupFailure(
    val message: String,
    val canProceedWithoutRestore: Boolean = false,
    val requiresRecovery: Boolean = true,
    internal val owner: WalletConnectionRecovery.Owner? = null,
)

fun canProceedWithoutRestore(restoreState: RestoreState, startupClearance: Boolean?): Boolean =
    startupClearance ?: ((restoreState as? RestoreState.BackupFailed)?.hasPendingWalletRestore == false)
