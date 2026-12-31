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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.R
import to.bitkit.data.ConnectionRecoveryOwnerChanged
import to.bitkit.data.SettingsStore
import to.bitkit.data.WalletChangeStillRunning
import to.bitkit.data.WalletConnectionRecovery
import to.bitkit.data.WalletGate
import to.bitkit.data.WalletResetRecovery
import to.bitkit.data.backup.RESTORE_CALL_LIMIT
import to.bitkit.di.BgDispatcher
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.BackupCategory
import to.bitkit.models.Toast
import to.bitkit.onchain.OnchainSyncReason
import to.bitkit.onchain.OnchainWalletStarter
import to.bitkit.repositories.BackupRepo
import to.bitkit.repositories.BlocktankRepo
import to.bitkit.repositories.ConnectivityRepo
import to.bitkit.repositories.ConnectivityState
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PubkySwapsRouteRepo
import to.bitkit.repositories.SparkRepo
import to.bitkit.repositories.WalletRepo
import to.bitkit.security.WipeCoordinator
import to.bitkit.security.WipeReason
import to.bitkit.services.LegacyPassphraseUnreadable
import to.bitkit.services.MigrationService
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.usecases.WalletAlreadyExists
import to.bitkit.utils.Logger
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import kotlin.coroutines.cancellation.CancellationException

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
    private val walletGate: WalletGate,
    private val onchainStarter: OnchainWalletStarter,
    sparkRepo: SparkRepo,
) : ViewModel() {
    companion object {
        private const val TAG = "WalletViewModel"
    }

    val sparkState = sparkRepo.state
    val walletState = walletRepo.walletState
    private val _isFinishingWalletReset = MutableStateFlow(false)
    val isFinishingWalletReset = _isFinishingWalletReset.asStateFlow()
    val balanceState = walletRepo.balanceState

    var walletExists by mutableStateOf(walletState.value.walletExists)
        private set

    val isRecoveryMode: StateFlow<Boolean> = walletGate.state.map { it.isRecoveryMode }
        .stateIn(viewModelScope, SharingStarted.Eagerly, walletGate.state.value.isRecoveryMode)

    private val rnMigrationMutex = Mutex()
    private val _isCheckingRNMigration = MutableStateFlow(true)
    val isCheckingRNMigration = _isCheckingRNMigration.asStateFlow()

    private val _isSettingUpWallet = MutableStateFlow(false)

    /** A wallet is being created or restored: the buttons for it wait. */
    val isSettingUpWallet = _isSettingUpWallet.asStateFlow()
    private val _isRNMigrationUnavailable = MutableStateFlow(false)
    val isRNMigrationUnavailable = _isRNMigrationUnavailable.asStateFlow()

    val isWiping: StateFlow<Boolean> = backupRepo.isWiping

    private val _isWalletInitializing = MutableStateFlow(false)

    /** A wallet was created or restored, and the screen for that has not ended yet. */
    val isWalletInitializing = _isWalletInitializing.asStateFlow()

    private val _restoreState = MutableStateFlow<RestoreState>(RestoreState.Initial)
    val restoreState: StateFlow<RestoreState> = _restoreState.asStateFlow()

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing = _isRefreshing.asStateFlow()

    private val backupRestoreMutex = Mutex()
    private var closedRestoreJob: Job? = null

    private val _connectionEditor = MutableStateFlow<ConnectionRecoveryUiState?>(null)
    val connectionEditor = _connectionEditor.asStateFlow()
    private val connectionEditorGeneration = AtomicLong()
    private var connectionRetryJob: Job? = null
    private val _connectionRetryBusy = MutableStateFlow(false)
    val connectionRetryBusy = _connectionRetryBusy.asStateFlow()
    private var connectionEditorJob: Job? = null

    // The wallet starts only once the restore is answered, so the gate knows at the same time as the screens
    private fun updateRestoreState(transform: (RestoreState) -> RestoreState) =
        walletGate.setRestoreAnswered(_restoreState.updateAndGet(transform).isAnswered())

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

    fun saveRecoveryConnection() {
        val state = _connectionEditor.value ?: return
        val owner = state.owner ?: return
        if (state.busy) return
        _connectionEditor.update { it?.copy(busy = true, saved = false, error = null) }
        launchConnectionEditorOperation(state.id) {
            connectionRecovery.withOperation(owner) { session ->
                val url = state.electrum.trim()
                lightningRepo.validateElectrumServer(url).getOrThrow()
                val settings = session.save(electrum = url)
                onchainStarter.compareServer()
                session.commitCurrentState {
                    updateConnectionEditor(state.id) { it.copy(saved = true, electrum = settings.electrumServer) }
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
    ): Job {
        connectionRetryJob?.takeIf { it.isActive }?.let { return it }
        _connectionRetryBusy.update { true }
        return viewModelScope.launch(bgDispatcher) {
            try {
                runSuspendCatching { retryRecovery(owner ?: connectionRecovery.captureRuntimeOwner()) }
                    .onSuccess { editorId?.let { updateConnectionEditor(it) { null } } }
                    .onFailure { reportRetryFailure(it, editorId) }
            } catch (error: CancellationException) {
                editorId?.let { invalidateConnectionEditor(it, error) }
                throw error
            } finally {
                editorId?.let { updateConnectionEditor(it) { state -> state.copy(busy = false) } }
                _connectionRetryBusy.update { false }
            }
        }.also { connectionRetryJob = it }
    }

    private suspend fun reportRetryFailure(error: Throwable, editorId: Long?) {
        if (error is ConnectionRecoveryOwnerChanged) {
            editorId?.let { invalidateConnectionEditor(it, error) }
            return
        }
        Logger.error("Failed to try the restore again", error, context = TAG)
        editorId?.let { updateConnectionEditor(it) { state -> state.copy(busy = false, error = error.message) } }
        ToastEventBus.send(error)
    }

    private fun invalidateConnectionEditor(id: Long, error: Throwable) = updateConnectionEditor(id) {
        it.copy(owner = null, busy = false, error = error.message)
    }

    private var syncJob: Job? = null

    init {
        checkAndPerformRNMigration()
        collectStates()
        observeNetworkState()
    }

    private fun observeNetworkState() = viewModelScope.launch(bgDispatcher) {
        connectivityRepo.isOnline.collect { state ->
            if (state == ConnectivityState.CONNECTED && _isCheckingRNMigration.value) checkAndPerformRNMigration()
        }
    }

    private fun checkAndPerformRNMigration() = viewModelScope.launch(bgDispatcher) {
        rnMigrationMutex.withLock {
            wipeCoordinator.state.first { !it.isGateUp }
            _isRNMigrationUnavailable.update { false }
            runSuspendCatching { checkAndMigrateRNWallet() }.onFailure {
                _isRNMigrationUnavailable.update { _isCheckingRNMigration.value }
                Logger.warn("Failed to check RN migration admission", it, context = TAG)
            }
        }
    }

    private suspend fun checkAndMigrateRNWallet() {
        if (!_isCheckingRNMigration.value || walletRepo.checkWalletAvailable().isFailure) return
        if (migrationService.isMigrationChecked()) {
            loadCacheIfWalletExists()
            _isCheckingRNMigration.update { false }
            return
        }
        val hasWallet = migrationService.hasNativeWalletData()
        if (hasWallet || !migrationService.hasRNWalletData()) {
            if (hasWallet) migrationService.finishInterruptedImport()
            migrationService.markMigrationChecked()
            loadCacheIfWalletExists()
            _isCheckingRNMigration.update { false }
            return
        }
        var migrationStarted = false
        runSuspendCatching {
            connectionRecovery.withIdentityChange(
                isStillNeeded = {
                    walletRepo.checkWalletAvailable().getOrThrow()
                    !migrationService.isMigrationChecked() &&
                        !migrationService.hasNativeWalletData() && migrationService.hasRNWalletData()
                },
            ) {
                walletRepo.checkWalletAvailable().getOrThrow()
                migrationStarted = true
                Logger.info("RN wallet data found, starting migration...", context = TAG)
                migrationService.migrateFromReactNative()
            }
            refreshWalletExists()
            _isCheckingRNMigration.update { false }
        }.onFailure {
            if (migrationStarted) handleRNMigrationFailure(it) else throw it
        }
    }

    private suspend fun handleRNMigrationFailure(error: Throwable) {
        if (walletRepo.checkWalletAvailable().isFailure) return
        Logger.error("RN migration failed", error, context = TAG)
        migrationService.markMigrationChecked()
        val hasImportedWallet = refreshWalletExists()
        _isCheckingRNMigration.update { false }
        // What failed came after the words were stored: the wallet opens, and there is nothing to restore
        if (hasImportedWallet) return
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

    /** Returns what it read: the main thread can collect an older state into [walletExists] at any time. */
    private fun refreshWalletExists(): Boolean {
        walletRepo.setWalletExistsState()
        val exists = walletRepo.walletExists()
        walletExists = exists
        if (exists) walletRepo.loadFromCache()
        return exists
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
                    updateRestoreState { RestoreState.BackupFailed(1) }
                }

                RestoreState.Initial if !walletGate.state.value.isRestoreAnswered -> answerClosedRestore()

                else -> Unit
            }
        }
    }

    /**
     * Answers a restore whose screen the system closed. The wallet does not start beside a step of it that still ends;
     * one that does not end within its limit is waited for no longer. Then only what is owed counts.
     */
    private fun answerClosedRestore() {
        if (closedRestoreJob?.isActive == true) return
        closedRestoreJob = viewModelScope.launch {
            withTimeoutOrNull(RESTORE_CALL_LIMIT) { backupRepo.restoreInProgress.first { !it } }
                ?: Logger.warn("Waited in vain for the end of a closed restore", context = TAG)
            val isOwed = runSuspendCatching { backupRepo.hasPendingWalletRestore() }.getOrDefault(true)
            if (walletGate.state.value.isRestoreAnswered || _restoreState.value != RestoreState.Initial) return@launch
            if (isOwed) {
                updateRestoreState { RestoreState.BackupFailed(1) }
            } else {
                updateRestoreState { it }
                pubkyRepo.scheduleInitializationAfterRestore()
            }
        }
    }

    private suspend fun restoreFromBackup(connectionSession: WalletConnectionRecovery.Session? = null) {
        if (connectionSession == null) {
            runSuspendCatching {
                connectionRecovery.withCurrentWallet {
                    restoreFromBackup(it)
                }
            }.onFailure {
                Logger.error("Connection recovery restore admission failed", it, context = TAG)
                updateRestoreState { RestoreState.BackupFailed(it.retryCount() + 1, true) }
                backupRepo.setRestorePending(false)
                ToastEventBus.send(it)
            }
            return
        }
        if (!backupRestoreMutex.tryLock()) return
        val retryCount = _restoreState.value.retryCount()
        updateRestoreState { RestoreState.InProgress.Metadata }
        try {
            runSuspendCatching {
                backupRepo.performFullRestoreFromLatestBackup(
                    onCacheRestored = walletRepo::loadFromCache,
                    connectionSession = connectionSession,
                )
                    .getOrThrow()
                    .also { pubkyRepo.scheduleInitializationAfterRestore() }
            }.onSuccess { failedCategories ->
                updateRestoreState { RestoreState.Completed(failedCategories) }
                restorePubkySwaps()
            }.onFailure {
                Logger.error("Restore from backup failed", it, context = TAG)
                ToastEventBus.send(it)
                val pendingRestore = runSuspendCatching { backupRepo.hasPendingWalletRestore() }.getOrDefault(true)
                updateRestoreState { RestoreState.BackupFailed(retryCount + 1, pendingRestore) }
            }
        } finally {
            backupRepo.setRestorePending(false)
            backupRestoreMutex.unlock()
        }
    }

    fun onRestoreContinue() {
        updateRestoreState { RestoreState.Settled }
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

    private suspend fun retryRecovery(owner: WalletConnectionRecovery.Owner) {
        connectionRecovery.withOperation(owner) { session ->
            session.replay()
            onchainStarter.compareServer()
            backupRepo.setRestorePending(true)
            restoreFromBackup(session)
            session.complete()
        }
    }

    /** Goes on without what the restore could not bring, unless the wallet must not be used without it. */
    fun onProceedWithoutRestore() = viewModelScope.launch {
        if (_connectionRetryBusy.value || _restoreState.value !is RestoreState.BackupFailed) return@launch
        runSuspendCatching {
            connectionRecovery.withCurrentWallet { session ->
                if (!canStillProceed(session)) return@withCurrentWallet
                session.complete()
                if (!canStillProceed(session)) return@withCurrentWallet
                session.commitCurrentState {
                    // A retry can have started meanwhile
                    if (_restoreState.value !is RestoreState.BackupFailed) return@commitCurrentState
                    _isWalletInitializing.update { false }
                    updateRestoreState { RestoreState.Settled }
                    // The restore may have stored the credentials before it failed
                    pubkyRepo.scheduleInitializationAfterRestore()
                }
            }
        }.onFailure { Logger.error("Proceed without restore admission failed", it, context = TAG) }
    }

    private suspend fun canStillProceed(session: WalletConnectionRecovery.Session): Boolean {
        if (runSuspendCatching { !backupRepo.hasPendingWalletRestore() }.getOrDefault(false)) return true
        session.commitCurrentState {
            updateRestoreState { (it as? RestoreState.BackupFailed)?.copy(hasPendingWalletRestore = true) ?: it }
        }
        return false
    }

    /** The screen of a create or a restore ended. */
    fun onWalletInitialized() = _isWalletInitializing.update { false }

    private var openedReceivePresentationId: String? = null

    fun refreshState() {
        onchainStarter.requestSync(OnchainSyncReason.PULL_TO_REFRESH)
        refreshBalances()
    }

    /** Reads the balances again without a sync, so that a payment that just came shows at once. */
    fun refreshBalances() = viewModelScope.launch { walletRepo.syncBalances() }

    fun onPullToRefresh() {
        syncJob?.cancel()
        syncJob = viewModelScope.launch {
            // Beside it: what Spark has now does not wait for the refresh of savings
            launch { walletRepo.syncBalances() }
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
        _isWalletInitializing.update { true }
        walletRepo.createWallet(bip39Passphrase)
            .onSuccess {
                // The acknowledged new wallet must not inherit a cancelled restore's screen state.
                backupRepo.setRestoreUnread(false)
                updateRestoreState { RestoreState.Initial }
                closeConnectionRecovery()
                backupRepo.scheduleFullBackup()
            }
            .onFailure {
                _isWalletInitializing.update { false }
                toastIdentityFailure(it)
            }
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
        _isWalletInitializing.update { true }
        updateRestoreState { RestoreState.InProgress.Wallet }
        // The settings change long before the backup is read, so ordinary uploads are held from here rather than from
        // the restore itself, which would upload over the backup it has not read.
        backupRepo.setRestorePending(true)
        backupRepo.setRestoreUnread(true)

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
        _isWalletInitializing.update { false }
        // A screen that closed right after the seed was stored leaves its restore owed
        if (!runCatching { walletRepo.walletExists() }.getOrDefault(true)) {
            // No wallet came of it: one that is created next has no backup to restore
            backupRepo.setRestoreUnread(false)
            updateRestoreState { RestoreState.Initial }
        }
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

    data class BackupFailed(val count: Int, val hasPendingWalletRestore: Boolean = true) : RestoreState

    /** @param failedCategories backup categories that were found but could not be restored. */
    data class Completed(val failedCategories: Set<BackupCategory> = emptySet()) : RestoreState
    data object Settled : RestoreState

    fun retryCount() = (this as? BackupFailed)?.count ?: 0
    fun isOngoing() = this is InProgress
    fun isIdle() = this is Initial || this is Settled

    /** No restore was asked for, or it completed, or the user went on after it failed. */
    fun isAnswered() = this !is InProgress && this !is BackupFailed
}

@Immutable
data class ConnectionRecoveryUiState(
    internal val id: Long = 0,
    internal val owner: WalletConnectionRecovery.Owner? = null,
    val electrum: String = "",
    val busy: Boolean = false,
    val saved: Boolean = false,
    val error: String? = null,
)
