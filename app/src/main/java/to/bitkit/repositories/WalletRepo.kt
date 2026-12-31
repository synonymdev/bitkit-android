package to.bitkit.repositories

import androidx.compose.runtime.Immutable
import com.synonym.bitkitcore.AddressType
import com.synonym.bitkitcore.LegacyRnCloseRecoveryScanResult
import com.synonym.bitkitcore.LegacyRnCloseRecoverySweepPreview
import com.synonym.bitkitcore.PreActivityMetadata
import com.synonym.bitkitcore.Scanner
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.lightningdevkit.ldknode.BalanceDetails
import org.lightningdevkit.ldknode.ChannelDetails
import org.lightningdevkit.ldknode.Event
import to.bitkit.async.appScope
import to.bitkit.data.AppCacheData
import to.bitkit.data.CacheStore
import to.bitkit.data.ProfileRemovalStore
import to.bitkit.data.SettingsStore
import to.bitkit.data.WalletConnectionRecovery
import to.bitkit.data.WalletResetRecovery
import to.bitkit.data.backup.VssClientCoordinator
import to.bitkit.data.keychain.Keychain
import to.bitkit.di.BgDispatcher
import to.bitkit.env.Env
import to.bitkit.ext.calculateRemoteBalance
import to.bitkit.ext.nowTimestamp
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.ext.totalNextOutboundHtlcLimitSats
import to.bitkit.models.ALL_ADDRESS_TYPE_STRINGS
import to.bitkit.models.AddressModel
import to.bitkit.models.BalanceState
import to.bitkit.models.Bolt11
import to.bitkit.models.DEFAULT_ADDRESS_TYPE_STRING
import to.bitkit.models.LdkNodeEvent
import to.bitkit.models.NodeEvent
import to.bitkit.models.PaymentEvent
import to.bitkit.models.ReceiveLiquidityDecision
import to.bitkit.models.WalletScope
import to.bitkit.models.safe
import to.bitkit.models.toAccountDerivationPath
import to.bitkit.models.toBalance
import to.bitkit.models.toDerivationPath
import to.bitkit.onchain.OnchainAddress
import to.bitkit.onchain.OnchainAddressWait
import to.bitkit.onchain.OnchainKeychain
import to.bitkit.onchain.OnchainReadiness
import to.bitkit.onchain.OnchainSyncReason
import to.bitkit.onchain.OnchainWalletService.Companion.TURN_LIMIT
import to.bitkit.onchain.OnchainWalletStarter
import to.bitkit.onchain.addressWait
import to.bitkit.onchain.isOnchainScanOwed
import to.bitkit.onchain.isOnlyOnchainAddressMissing
import to.bitkit.security.WipeCoordinator
import to.bitkit.services.CoreService
import to.bitkit.usecases.DeriveBalanceStateUseCase
import to.bitkit.usecases.SaveWalletSeedUseCase
import to.bitkit.usecases.WipeWalletUseCase
import to.bitkit.utils.AppError
import to.bitkit.utils.Bip21Utils
import to.bitkit.utils.Logger
import to.bitkit.utils.ServiceError
import to.bitkit.utils.measured
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

@Singleton
class WalletRepo @Inject constructor(
    @BgDispatcher private val bgDispatcher: CoroutineDispatcher,
    private val keychain: Keychain,
    private val coreService: CoreService,
    private val settingsStore: SettingsStore,
    private val lightningRepo: LightningRepo,
    private val privatePaykitAddressReservationRepo: PrivatePaykitAddressReservationRepo,
    private val cacheStore: CacheStore,
    private val preActivityMetadataRepo: PreActivityMetadataRepo,
    private val deriveBalanceStateUseCase: DeriveBalanceStateUseCase,
    private val wipeWalletUseCase: WipeWalletUseCase,
    private val transferRepo: TransferRepo,
    private val activityRepo: ActivityRepo,
    private val hwWalletRepo: HwWalletRepo,
    private val connectionRecovery: WalletConnectionRecovery,
    private val wipeCoordinator: Provider<WipeCoordinator>,
    private val profileRemovalStore: ProfileRemovalStore,
    private val sparkRepo: SparkRepo,
    private val sparkExitRepo: SparkExitRepo,
    private val backupRepo: BackupRepo,
    private val vssClients: VssClientCoordinator,
    private val invoiceParser: QuickPayInvoiceParser,
    private val saveWalletSeed: SaveWalletSeedUseCase,
    private val onchainReadiness: OnchainReadiness,
    private val onchainStarter: Provider<OnchainWalletStarter>,
) {
    private val repoScope = appScope(bgDispatcher, TAG)

    private val _walletState = MutableStateFlow(
        WalletState(walletExists = initialWalletExists(), walletResetRecovery = WalletResetRecovery.Loading)
    )
    val walletState = _walletState.asStateFlow()

    private val _balanceState = MutableStateFlow(BalanceState())
    val balanceState = _balanceState.asStateFlow()

    /** Held for one reading, which can wait for the wallet. [balanceMutex] is not, so the saved balance shows. */
    private val balanceReadMutex = Mutex()
    private val balanceMutex = Mutex()
    private val nodeBalanceMutex = Mutex()

    private val _savingsSyncedAt = MutableStateFlow<Instant?>(null)

    /**
     * When the on-chain wallet last synced in this run of the app, told once the balance of that sync is out. Null
     * before the first one, so [balanceState] then still has the savings of an earlier run.
     */
    val savingsSyncedAt = _savingsSyncedAt.asStateFlow()

    // Written and read under different locks
    @Volatile
    private var hasLiveBalance = false

    private var eventSyncJob: Job? = null
    private val receiveStateMutex = Mutex()
    private val receiveUpdateStatusLock = Any()
    private var pendingReceiveUpdates = 0
    private var pendingReceiveCacheLoads = 0
    private var pendingReceiveValidation: String? = null

    /** Whether [walletState] holds the receive request that was saved, see [loadSavedReceive]. */
    @Volatile
    private var isReceiveLoaded = false

    /** Whether a screen can show Receive. A process without one leaves the request the user shared as it is. */
    private val hasScreen = MutableStateFlow(false)
    private var committedReceiveBip21 = ""

    /** The receive address [clearReceiveAddress] cleared, whose request tags the next receive payment id takes. */
    private val clearedReceiveAddress = AtomicReference<String?>(null)

    /** Counts the resets of the request tags, so tags read before a reset are never saved after it. */
    private val tagGeneration = AtomicLong()

    /** Counts begun wipes and resets of the wallet, so no address or invoice of it is kept for the next one. */
    private val walletEpoch = AtomicLong()
    private val wipesRunning = AtomicInteger()

    init {
        repoScope.launch {
            profileRemovalStore.walletResetRecovery.collect { recovery ->
                runSuspendCatching {
                    _walletState.update {
                        it.copy(
                            walletExists =
                            if (recovery == WalletResetRecovery.Clear) walletExists() else it.walletExists,
                            walletResetRecovery = recovery,
                        )
                    }
                }.onFailure {
                    _walletState.update { it.copy(walletResetRecovery = WalletResetRecovery.Unavailable) }
                    Logger.warn("Failed to refresh wallet existence for reset recovery", it, context = TAG)
                }
            }
        }
        repoScope.launch {
            lightningRepo.nodeEventUpdates.collect { update ->
                if (!walletExists()) return@collect
                runSuspendCatching {
                    refreshBip21ForEvent(
                        event = update.event,
                        settledReceiveInvoice = update.settledReceiveInvoice,
                    )
                }.onFailure {
                    validateReceiveInvoiceAfterEventFailure()
                    Logger.error("Failed to refresh receive state for event '${update.event}'", it, context = TAG)
                }
            }
        }
        repoScope.launch {
            hwWalletRepo.wallets.collect { wallets ->
                _balanceState.update { state -> state.copy(hardwareWallets = wallets.map { it.toBalance() }) }
            }
        }
        repoScope.launch {
            // Node start and Spark-ready skip their refresh during a restore, so it runs once the restore ends.
            backupRepo.restoreInProgress.drop(1).filter { !it }.collect {
                val isNodeRunning = lightningRepo.lightningState.value.nodeLifecycleState.isRunning()
                val canRefresh = isNodeRunning || sparkRepo.state.value.isReady || isAddressAvailable()
                if (walletExists() && canRefresh) refreshBip21()
            }
        }
        repoScope.launch {
            // The wallet hands out addresses from now on, and the start of the node, which refreshes too, can be over
            // or fail
            combine(onchainReadiness.state, hasScreen) { state, isShown ->
                isShown && state.addressWait() == OnchainAddressWait.NONE
            }.distinctUntilChanged()
                .filter { it }
                .collect {
                    val address = getOnchainAddress()
                    if (!walletExists() || backupRepo.isRestoreInProgress()) return@collect
                    when {
                        address.isEmpty() -> refreshBip21()
                        isToldPaid(address) -> refreshReusableReceiveAddress()
                    }
                }
        }
        repoScope.launch {
            combine(sparkRepo.state, hasScreen) { spark, isShown ->
                isShown && spark.isReady
            }.distinctUntilChanged().collect { isReady ->
                // An address revealed before the restore reads the backup leaves an unused index behind it.
                if (isReady && walletExists() && !backupRepo.isRestoreInProgress()) refreshBip21()
            }
        }
        repoScope.launch {
            // The read balance too, as sends use it: it can come back to the shown one while that stays the same. An
            // exit's start or end changes what Spending counts with no balance change.
            val spark = sparkRepo.state
                .map {
                    (it.isReady to it.isExiting) to listOf(it.balanceSats, it.shownBalanceSats, it.pendingDepositSats)
                }
                .distinctUntilChanged()
            // Funding reaching the exit changes what it brings to savings with no Spark balance change.
            val exit = sparkExitRepo.state
                .map { Triple(it.inTransferSats, it.outsideExitSats, it.record?.transferId) }
                .distinctUntilChanged()
            // Retry refreshes walletState after a keychain failure. Observe it so recovery also
            // refreshes Spending when the Spark and exit balances have not changed again.
            val hasWallet = walletState.map { it.walletExists }.distinctUntilChanged()
            // A wallet that sends from now on has a maximum, and a node that runs from now on tells its share
            val canSend = onchainReadiness.state.map { it.canSend }.distinctUntilChanged()
            val isNodeRunning = lightningRepo.lightningState.map { it.nodeLifecycleState.isRunning() }
                .distinctUntilChanged()
            combine(spark, exit, hasWallet, canSend, isNodeRunning) { _, _, exists, _, _ -> exists }.collect { exists ->
                if (exists) coroutineScope { launch { syncBalances() } }
            }
        }
    }

    /** The wallet a receive update works for, carried through all its steps. */
    private class ReceiveWallet(val epoch: Long) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<ReceiveWallet>
    }

    private suspend fun receiveWallet(): ReceiveWallet =
        currentCoroutineContext()[ReceiveWallet] ?: ReceiveWallet(walletEpoch.get())

    /**
     * Whether the wallet of this receive update is still the one in the app: no wipe runs, and none began since. Asked
     * inside each write, as a wipe does not wait for receive updates and someone could pay what one leaves behind.
     */
    private suspend fun walletCheck(): () -> Boolean {
        val epoch = receiveWallet().epoch
        return { wipesRunning.get() == 0 && walletEpoch.get() == epoch }
    }

    private suspend fun showReceiveInvoiceError() {
        val isCurrent = walletCheck()
        _walletState.update { if (isCurrent()) it.copy(hasReceiveInvoiceError = true) else it }
    }

    /** Runs [block] on the saved receive request. Without it, as when it cannot be read, nothing is changed. */
    private suspend fun updateReceiveState(
        beforeLock: () -> Unit = {},
        trackPending: Boolean = true,
        block: suspend () -> Result<Unit>,
    ): Result<Unit> {
        if (trackPending) changePendingReceiveUpdates(1)
        try {
            beforeLock()
            // Taken before the wait for the lock: what this update was asked for belongs to the wallet of now
            val wallet = receiveWallet()
            return receiveStateMutex.withLock {
                withContext(bgDispatcher + wallet) {
                    val readError = readSavedReceive().exceptionOrNull() ?: return@withContext block()
                    if (trackPending) showReceiveInvoiceError()
                    Result.failure(readError)
                }
            }
        } finally {
            if (trackPending) changePendingReceiveUpdates(-1)
        }
    }

    /**
     * Fails only when the saved request cannot be read. An address that cannot be checked yet stays unshown, and
     * [requireReceiveLoaded] keeps it from being replaced: Lightning receive goes on without it.
     */
    private suspend fun readSavedReceive(): Result<Unit> = runSuspendCatching<Unit> {
        if (isReceiveLoaded) return@runSuspendCatching
        cacheStore.data.first()
        runSuspendCatching { loadSavedReceive() }
            .onFailure { Logger.warn("Failed to validate cached receive address", it, context = TAG) }
    }.onFailure { Logger.error("Failed to read the saved receive request", it, context = TAG) }

    private suspend fun requireReceiveLoaded() {
        if (!isReceiveLoaded) loadSavedReceive()
    }

    /**
     * Brings the saved receive request into [walletState], once in a process: before it, an empty address or invoice
     * does not mean that there is none. Amount and note are kept only inside the saved BIP21, as they end with the
     * sheet. Callers hold the receive lock.
     */
    private suspend fun loadSavedReceive() {
        changePendingReceiveCacheLoads(1)
        try {
            while (!isReceiveLoaded) {
                val saved = cacheStore.data.first()
                val address = saved.onchainAddress
                val isUnavailable = address.isNotEmpty() &&
                    privatePaykitAddressReservationRepo.isUnavailableForReusableReceive(address)
                // Paid or replaced while it was checked
                if (!cacheStore.data.first().hasSameReceive(saved)) continue
                if (isUnavailable) {
                    cacheStore.update { if (it.onchainAddress == address) it.invalidateReceiveOnchainAddress() else it }
                    showSavedReceive(saved.invalidateReceiveOnchainAddress())
                } else {
                    showSavedReceive(saved)
                }
                isReceiveLoaded = true
            }
        } finally {
            changePendingReceiveCacheLoads(-1)
        }
    }

    private fun AppCacheData.hasSameReceive(other: AppCacheData): Boolean =
        onchainAddress == other.onchainAddress && bolt11 == other.bolt11 && bip21 == other.bip21

    private suspend fun showSavedReceive(saved: AppCacheData) {
        committedReceiveBip21 = saved.bip21
        val paymentHash = saved.bolt11PaymentHash.ifEmpty {
            saved.bolt11.takeIf { it.isNotEmpty() }?.let { invoiceParser.parse(it) }.orEmpty()
        }
        val isBolt11OnSpark = isSparkInvoice(saved.bolt11, paymentHash)
        _walletState.update {
            if (isReceiveLoaded) return@update it
            it.copy(
                onchainAddress = saved.onchainAddress,
                bolt11 = saved.bolt11,
                bolt11PaymentHash = paymentHash,
                isBolt11OnSpark = isBolt11OnSpark,
                bip21 = saved.bip21,
            )
        }
        synchronized(receiveUpdateStatusLock) { updateReceivePendingState() }
    }

    private fun changePendingReceiveUpdates(delta: Int) = synchronized(receiveUpdateStatusLock) {
        pendingReceiveUpdates += delta
        updateReceivePendingState()
    }

    private fun setPendingReceiveValidation(bolt11: String?) = synchronized(receiveUpdateStatusLock) {
        pendingReceiveValidation = bolt11
        updateReceivePendingState()
    }

    private fun changePendingReceiveCacheLoads(delta: Int) = synchronized(receiveUpdateStatusLock) {
        pendingReceiveCacheLoads += delta
        updateReceivePendingState()
    }

    private fun updateReceivePendingState() {
        _walletState.update { state ->
            val isValidatingCurrentInvoice = pendingReceiveValidation != null &&
                state.bolt11 == pendingReceiveValidation
            val isUpdating = pendingReceiveUpdates > 0 || pendingReceiveCacheLoads > 0 || isValidatingCurrentInvoice
            state.copy(isReceiveInvoiceUpdating = isUpdating)
        }
    }

    private suspend fun validateReceiveInvoiceAfterEventFailure() {
        val failedState = _walletState.value
        setPendingReceiveValidation(failedState.bolt11)
        try {
            val hasUsableInvoice = runSuspendCatching {
                if (failedState.bolt11.isEmpty()) return@runSuspendCatching false
                val decoded = coreService.decode(failedState.bolt11) as? Scanner.Lightning
                decoded?.invoice?.isExpired == false
            }.getOrDefault(false)
            _walletState.update { current ->
                if (current.bolt11 != failedState.bolt11) {
                    current
                } else {
                    current.copy(hasReceiveInvoiceError = current.hasReceiveInvoiceError || !hasUsableInvoice)
                }
            }
        } finally {
            setPendingReceiveValidation(null)
        }
    }

    fun loadFromCache() {
        val owner = vssClients.captureOwner()
        changePendingReceiveCacheLoads(1)
        hasScreen.update { true }
        repoScope.launch {
            vssClients.withWallet(owner) {
                receiveStateMutex.withLock {
                    loadBalanceCache()
                    isReceiveLoaded = false
                    runSuspendCatching { loadSavedReceive() }
                        .onFailure { Logger.warn("Failed to validate cached receive address", it, context = TAG) }
                }
            }
        }.invokeOnCompletion { changePendingReceiveCacheLoads(-1) }
    }

    fun walletExists(): Boolean = keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)

    private fun initialWalletExists(): Boolean = runCatching { walletExists() }
        .onFailure {
            Logger.warn("Failed to read wallet existence", it, context = TAG)
            // Onboarding must not show for a wallet that may exist
            wipeCoordinator.get().block(it)
        }
        .getOrDefault(false)

    fun setWalletExistsState() {
        _walletState.update { it.copy(walletExists = walletExists()) }
    }

    suspend fun checkAddressUsage(address: String): Result<Boolean> = withContext(bgDispatcher) {
        runCatching {
            coreService.isAddressUsed(address)
        }.onFailure {
            Logger.error("checkAddressUsage error", it, context = TAG)
        }
    }

    suspend fun scanLegacyRnNativeSegwitRecoveryFunds(
        indexLimit: UInt,
    ): Result<LegacyRnCloseRecoveryScanResult> = withContext(bgDispatcher) {
        runCatching {
            val (mnemonic, passphrase) = recoveryWalletCredentials()
            val electrumUrl = settingsStore.data.first().electrumServer

            coreService.onchain.scanLegacyRnNativeSegwitRecoveryFunds(
                mnemonicPhrase = mnemonic,
                network = Env.network,
                electrumUrl = electrumUrl,
                indexLimit = indexLimit,
                bip39Passphrase = passphrase,
            )
        }.onFailure {
            Logger.error("Legacy RN recovery scan failed", it, context = TAG)
        }
    }

    suspend fun prepareLegacyRnNativeSegwitRecoverySweep(
        indexLimit: UInt,
        feeRateSatsPerVbyte: UInt?,
    ): Result<LegacyRnCloseRecoverySweepPreview> = withContext(bgDispatcher) {
        runCatching {
            val (mnemonic, passphrase) = recoveryWalletCredentials()
            val electrumUrl = settingsStore.data.first().electrumServer
            val destinationAddress = recoverySweepDestinationAddress()

            coreService.onchain.prepareLegacyRnNativeSegwitRecoverySweep(
                mnemonicPhrase = mnemonic,
                network = Env.network,
                electrumUrl = electrumUrl,
                destinationAddress = destinationAddress,
                feeRateSatsPerVbyte = feeRateSatsPerVbyte,
                indexLimit = indexLimit,
                bip39Passphrase = passphrase,
            )
        }.onFailure {
            Logger.error("Legacy RN recovery sweep prepare failed", it, context = TAG)
        }
    }

    suspend fun broadcastLegacyRnNativeSegwitRecoverySweep(txHex: String): Result<String> = withContext(bgDispatcher) {
        runCatching {
            val electrumUrl = settingsStore.data.first().electrumServer
            val txid = coreService.onchain.broadcastRawTx(serializedTx = txHex, electrumUrl = electrumUrl)
            onchainStarter.get().requestSync(OnchainSyncReason.SENT)
            txid
        }.onFailure {
            Logger.error("Legacy RN recovery sweep broadcast failed", it, context = TAG)
        }
    }

    private fun recoveryWalletCredentials(): Pair<String, String?> {
        val mnemonic = keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)
            ?: throw ServiceError.MnemonicNotFound()
        val passphrase = keychain.loadString(Keychain.Key.BIP39_PASSPHRASE.name)
        return mnemonic to passphrase
    }

    private suspend fun recoverySweepDestinationAddress(): String {
        val currentAddress = getOnchainAddress()
        if (currentAddress.isNotBlank()) return currentAddress

        return newAddress().getOrThrow().also {
            require(it.isNotBlank()) { "Destination address unavailable" }
        }
    }

    suspend fun refreshReceiveState(): Result<Unit> = updateReceiveState(
        beforeLock = { clearBip21State(clearTags = false) },
    ) {
        runSuspendCatching {
            lightningRepo.syncState()
            refreshBip21Locked().getOrThrow()
        }.onFailure {
            showReceiveInvoiceError()
        }
    }

    /**
     * Creates a fresh invoice and BIP21 for the current request, keeping its amount, description and tags.
     * A Spark invoice shown for the request stays while the node's channels can't take its payment.
     */
    /** [refreshBip21] for the service that runs the node: the screen refreshes by itself once it is there. */
    suspend fun refreshBip21IfShown(): Result<Unit> = if (hasScreen.value) refreshBip21() else Result.success(Unit)

    suspend fun refreshBip21(): Result<Unit> = updateReceiveState(
        beforeLock = { _walletState.update { it.copy(hasReceiveInvoiceError = false) } },
    ) {
        runSuspendCatching { refreshBip21Locked(keepShownSparkInvoice = true).getOrThrow() }.onFailure {
            showReceiveInvoiceError()
        }
    }

    suspend fun retryReceiveInvoice(): Result<Unit> {
        val state = _walletState.value
        return updateReceiveState {
            runSuspendCatching {
                lightningRepo.syncState()
                refreshAddressForInvoice().getOrThrow()
                updateBip21InvoiceLocked(state.bip21AmountSats, state.bip21Description).getOrThrow()
            }.onFailure {
                showReceiveInvoiceError()
            }
        }
    }

    private suspend fun refreshBip21Locked(
        keepShownSparkInvoice: Boolean = false,
    ): Result<Unit> = withContext(bgDispatcher) {
        Logger.debug("Refreshing bip21", context = TAG)
        // The address refresh below rebuilds the BIP21, so whether an invoice is shown is read first
        val isInvoiceShown = _walletState.value.bip21.isNotEmpty()

        // Get old payment ID and tags before refreshing (which may change payment ID), once the reservation import
        // is done, so no tag added or reset while Receive waits is lost
        backupRepo.awaitReservationImport()
        val tags = requestTags()

        val addressResult = refreshAddressForInvoice()
        if (addressResult.isFailure) return@withContext addressResult
        // The payer may already hold the Spark invoice shown, so it stays while Spark still takes the payment
        val keepsInvoice = keepShownSparkInvoice && isInvoiceShown &&
            canKeepShownSparkInvoice() && updateBip21Url().isNotEmpty()
        if (!keepsInvoice) {
            val invoiceResult = updateBip21InvoiceLocked()
            if (invoiceResult.isFailure) return@withContext invoiceResult
        }

        val newPaymentId = paymentId()
        val newBip21Url = _walletState.value.bip21
        if (newPaymentId != null && newPaymentId.isNotEmpty() && newBip21Url.isNotEmpty()) {
            persistPreActivityMetadata(newPaymentId, tags, newBip21Url)
        }

        return@withContext Result.success(Unit)
    }

    /**
     * The tags of the current receive request, read before its payment id changes, with the address
     * [clearReceiveAddress] cleared, whose tags count too until they are saved for the next payment id.
     */
    private suspend fun requestTags(): RequestTags {
        val generation = tagGeneration.get()
        val cleared = clearedReceiveAddress.get()
        // The row of a told address belongs to the payment it waits for, also when Receive was opened again since
        if (isPaymentAwaited(getOnchainAddress())) {
            val tagsById = listOfNotNull(cleared).associateWith { readTags(it) }
            return RequestTags(tagsById, cleared, generation, shown = _walletState.value.selectedTags)
        }
        val tagsById = listOfNotNull(paymentId(), cleared, unshownPaymentId()).distinct().associateWith { readTags(it) }
        return RequestTags(tagsById, cleared, generation)
    }

    /** The payment id of a saved request whose address cannot be checked yet, see [readSavedReceive]. */
    private suspend fun unshownPaymentId(): String? {
        if (isReceiveLoaded) return null
        val saved = cacheStore.data.first()
        return saved.bolt11PaymentHash.ifEmpty { saved.onchainAddress }.ifEmpty { null }
    }

    private suspend fun readTags(paymentId: String): List<String>? =
        preActivityMetadataRepo.getPreActivityMetadata(paymentId, searchByAddress = false).getOrNull()?.tags

    /**
     * The current request's tags by payment id, read again when saved, so a tag edited meanwhile is kept, and those the
     * screen shows where the rows do not tell them.
     */
    private data class RequestTags(
        val tagsById: Map<String, List<String>?>,
        val cleared: String?,
        val generation: Long,
        val shown: List<String> = emptyList(),
    )

    // A row the new request already replaced keeps the tags it had when first read
    private suspend fun RequestTags.read(): List<String> = tagsById.flatMap { (paymentId, tags) ->
        readTags(paymentId) ?: tags.orEmpty()
    }.plus(shown).distinct()

    private suspend fun persistPreActivityMetadata(paymentId: String, request: RequestTags, bip21Url: String) {
        val cleared = request.cleared
        val carried = request.read()
        val onChainAddress = getOnchainAddress()
        val paymentHash = runCatching {
            when (val decoded = coreService.decode(bip21Url)) {
                is Scanner.Lightning -> decoded.invoice.paymentHash.toHex()
                is Scanner.OnChain -> decoded.extractLightningHash()
                else -> null
            }
        }.getOrNull()
        // The request's tags join those this payment id's own row holds now, such as an earlier save of this request
        // or a tag added after a reset. Tags a reset ended since they were read stay ended.
        // An address has one row, so the row of a told address that is still shown goes on in this one.
        val told = toldRow(onChainAddress)?.tags.orEmpty()
        val own = readTags(paymentId).orEmpty() + told
        val tags = (own + carried.takeIf { request.generation == tagGeneration.get() }.orEmpty()).distinct()

        // Under the invoice's hash a Lightning payment would take the tags of the told one
        val rowId = if (told.isNotEmpty() && told.containsAll(tags)) onChainAddress else paymentId
        val row = receiveMetadata(rowId, onChainAddress, tags, paymentHash)
        val isCurrent = walletCheck()
        preActivityMetadataRepo.addPreActivityMetadata(row, isCurrent).onSuccess {
            if (cleared != null) clearedReceiveAddress.compareAndSet(cleared, null)
        }
        if (!isCurrent()) throw ReceiveWalletReplaced()
    }

    /** Whether the user was told about a payment to [address] that the wallet does not list yet. */
    private suspend fun isPaymentAwaited(address: String): Boolean =
        isToldPaid(address) && !checkAddressUsage(address).getOrDefault(false)

    /** The tags row that an awaited payment to [address] will find, whatever its id. */
    private suspend fun toldRow(address: String): PreActivityMetadata? = if (isPaymentAwaited(address)) {
        preActivityMetadataRepo.getPreActivityMetadata(address, searchByAddress = true).getOrThrow()
    } else {
        null
    }

    /** The id of the row with the current request's tags. */
    private suspend fun tagsRowId(): String? =
        runSuspendCatching { toldRow(getOnchainAddress())?.paymentId }.getOrNull() ?: paymentId()

    private fun receiveMetadata(
        paymentId: String,
        address: String,
        tags: List<String>,
        paymentHash: String? = null,
    ) = PreActivityMetadata(
        walletId = WalletScope.default,
        paymentId = paymentId,
        createdAt = nowTimestamp().toEpochMilli().toULong(),
        tags = tags,
        paymentHash = paymentHash,
        txId = null,
        address = address,
        isReceive = true,
        feeRate = 0u,
        isTransfer = false,
        channelId = "",
    )

    suspend fun syncNodeAndWallet(source: SyncSource = SyncSource.AUTO): Result<Unit> = withContext(bgDispatcher) {
        if (!lightningRepo.lightningState.value.nodeLifecycleState.isRunning()) {
            Logger.debug("syncNodeAndWallet skipped: node not running", context = TAG)
            return@withContext Result.failure(Exception("Node not running"))
        }

        val sourceLabel = source.name.lowercase()
        val startHeight = lightningRepo.lightningState.value.block()?.height
        Logger.debug("Sync $sourceLabel started at block height=$startHeight", context = TAG)

        val result = measured(label = "Sync $sourceLabel", context = TAG, slowThreshold = SLOW_SYNC_THRESHOLD) {
            syncBalances()
            lightningRepo.sync().onSuccess {
                syncBalances()
            }.onFailure {
                if (it is TimeoutCancellationException) {
                    syncBalances()
                }
            }
        }

        val endHeight = lightningRepo.lightningState.value.block()?.height
        Logger.debug("Sync $sourceLabel completed at block height=$endHeight", context = TAG)

        result
    }

    /** Re-derives the Spending limit from the published channels, without the balances call of [syncBalances]. */
    fun refreshMaxSendLightning() {
        _balanceState.update {
            val state = lightningRepo.lightningState.value
            if (!state.nodeLifecycleState.isRunning()) return@update it
            val maxSendSats = maxOf(state.channels.totalNextOutboundHtlcLimitSats(), sparkRepo.state.value.sendableSats)
            it.copy(maxSendLightningSats = maxSendSats)
        }
    }

    /**
     * Reads the balances and publishes them. Savings go first and wait for nothing: while the node starts or is
     * stopped, its share of the numbers is the last one it told. Then the node is asked, when it runs now.
     */
    suspend fun syncBalances() {
        vssClients.withWallet {
            // Read first, so that the time never names a sync whose balance is not out yet
            val syncedAt = onchainReadiness.state.value.lastSyncAt
            if (syncBalance(node = null) && syncedAt != null) {
                _savingsSyncedAt.update { shown -> maxOf(shown ?: syncedAt, syncedAt) }
            }
            nodeBalanceMutex.withLock {
                val node = lightningRepo.getNodeBalances()
                if (node != null) syncBalance(node)
            }
        }
    }

    /** One reading at a time, from its begin to its publishing, so an older one never replaces a newer one. */
    private suspend fun syncBalance(node: BalanceDetails?): Boolean = balanceReadMutex.withLock {
        val previous = if (hasLiveBalance) _balanceState.value else cacheStore.data.first().balance
        val balance = deriveBalanceStateUseCase(previous, node).getOrElse {
            if (it is CancellationException) throw it
            Logger.warn("Could not sync balances", it, context = TAG)
            return@withLock false
        }
        // The reading asked the node for its channels, so only what changes from here on is newer
        val channels = lightningRepo.lightningState.value.channels
        balanceMutex.withLock {
            cacheBalance(balance)
            publishBalance(balance, channels)
            hasLiveBalance = true
        }
        true
    }

    private suspend fun loadBalanceCache(): AppCacheData = balanceMutex.withLock {
        val hardware = hwWalletRepo.wallets.value
        val channels = lightningRepo.lightningState.value.channels
        cacheStore.data.first().also { data ->
            val balance = if (hasLiveBalance) _balanceState.value else data.balance
            balance?.let {
                publishBalance(
                    it,
                    if (hasLiveBalance) channels else null,
                    refreshHardware = hwWalletRepo.wallets.value !== hardware,
                )
            }
        }
    }

    private suspend fun cacheBalance(balance: BalanceState) {
        runSuspendCatching {
            val showsSaved = onchainReadiness.state.value.showsSavedBalance
            cacheStore.update { data ->
                val saved = data.balance
                // The saved savings stay until the wallet's own number counts
                if (showsSaved && saved == null) return@update data
                val savings = if (showsSaved && saved != null) saved.totalOnchainSats else balance.totalOnchainSats
                // A guess would be taken for what the node told at the next launch
                val isGuess = saved != null && balance.isSpendingSplitGuessed
                val kept = if (isGuess) {
                    saved.copy(
                        maxSendOnchainSats = balance.maxSendOnchainSats,
                        unquotedOnchainSats = balance.unquotedOnchainSats,
                    )
                } else {
                    balance
                }
                data.copy(balance = kept.copy(totalOnchainSats = savings))
            }
        }.onFailure { Logger.warn("Could not save the balances", it, context = TAG) }
    }

    private suspend fun publishBalance(
        balance: BalanceState,
        previousChannels: List<ChannelDetails>?,
        refreshHardware: Boolean = true,
    ) {
        currentCoroutineContext().ensureActive()
        _balanceState.update {
            val node = lightningRepo.lightningState.value
            val spark = sparkRepo.state.value
            val maxSend = when {
                !node.nodeLifecycleState.isRunning() && spark.isReady -> spark.sendableSats
                node.nodeLifecycleState.isRunning() && node.channels != previousChannels ->
                    maxOf(node.channels.totalNextOutboundHtlcLimitSats(), spark.sendableSats)
                else -> balance.maxSendLightningSats
            }
            balance.copy(
                maxSendLightningSats = maxSend,
                hardwareWallets = if (refreshHardware) {
                    hwWalletRepo.wallets.value.map { it.toBalance() }
                } else {
                    balance.hardwareWallets
                },
            )
        }
    }

    /** Coalesces event syncs, then runs [onActivitiesSynced] only after a successful fresh activity sync. */
    fun debounceSyncByEvent(onActivitiesSynced: suspend () -> Unit = {}) {
        eventSyncJob?.cancel()
        eventSyncJob = repoScope.launch {
            delay(EVENT_SYNC_DEBOUNCE_MS)
            syncBalances()
            transferRepo.syncTransferStates()
            activityRepo.syncActivities(requireFresh = true).onSuccess { onActivitiesSynced() }
        }
    }

    /** Cancels any pending sync for [Event.SyncCompleted]. Called when manual pull-to-refresh takes priority. */
    fun cancelSyncByEvent() {
        eventSyncJob?.cancel()
        eventSyncJob = null
    }

    suspend fun refreshBip21ForEvent(event: NodeEvent, settledReceiveInvoice: SettledReceiveInvoice? = null) {
        synchronized(receiveUpdateStatusLock) {
            val cacheLoadPending = pendingReceiveCacheLoads > 0
            if (!shouldHandleReceiveEvent(event, settledReceiveInvoice, cacheLoadPending)) return
            changePendingReceiveUpdates(1)
        }
        try {
            updateReceiveState(trackPending = false) {
                runSuspendCatching { refreshBip21ForEventLocked(event, settledReceiveInvoice) }
            }.getOrThrow()
        } finally {
            changePendingReceiveUpdates(-1)
        }
    }

    private suspend fun refreshBip21ForEventLocked(
        event: NodeEvent,
        settledReceiveInvoice: SettledReceiveInvoice?,
    ) {
        val ldkEvent = (event as? LdkNodeEvent)?.event
        when (ldkEvent) {
            is Event.ChannelReady,
            is Event.ChannelClosed,
            -> lightningRepo.syncState()
            else -> Unit
        }

        if (event is PaymentEvent.Received && settledReceiveInvoice != null) {
            if (!invalidateSettledReceiveInvoice(settledReceiveInvoice.bolt11)) return
            Logger.debug("Refreshing BIP21 for event '$event'", context = TAG)
            updateBip21Url()
            refreshAddressIfNeeded().getOrThrow()
        }

        when (ldkEvent) {
            is Event.ChannelReady -> {
                // Only refresh bolt11 if we can now receive on lightning
                Logger.debug("refreshBip21ForEvent: $ldkEvent", context = TAG)
                val state = _walletState.value
                if (canCreateLightningInvoice(state.bip21AmountSats) && !canKeepShownSparkInvoice()) {
                    val bolt11 = lightningRepo.createInvoice(
                        amountSats = state.bip21AmountSats,
                        description = state.bip21Description,
                    ).getOrThrow()
                    setBolt11Locked(bolt11, state.bip21AmountSats, state.bip21Description)
                }
            }

            is Event.ChannelClosed -> {
                // Clear bolt11 if we can no longer receive on lightning
                Logger.debug("refreshBip21ForEvent: $ldkEvent", context = TAG)
                if (!canCreateLightningInvoice(_walletState.value.bip21AmountSats)) {
                    setBolt11Locked("")
                }
            }

            else -> Unit
        }
    }

    private fun shouldHandleReceiveEvent(
        event: NodeEvent,
        settledReceiveInvoice: SettledReceiveInvoice?,
        cacheLoadPending: Boolean,
    ): Boolean {
        if (event is PaymentEvent.Received) {
            return settledReceiveInvoice?.bolt11?.let {
                it.isNotEmpty() && (cacheLoadPending || it == getBolt11())
            } == true
        }
        return when ((event as? LdkNodeEvent)?.event) {
            is Event.ChannelReady, is Event.ChannelClosed -> true
            else -> false
        }
    }

    private suspend fun refreshAddressIfNeeded(): Result<Unit> = refreshReusableReceiveAddressLocked()

    private suspend fun refreshAddressForInvoice(): Result<Unit> {
        val result = refreshAddressIfNeeded()
        val error = result.exceptionOrNull() ?: return result
        if (getOnchainAddress().isNotEmpty()) return Result.success(Unit)
        if (!error.isOnlyOnchainAddressMissing()) return result
        goOnWithoutAddress(error)
        return Result.success(Unit)
    }

    // Lightning and Spark receive do not need the on-chain wallet
    private suspend fun goOnWithoutAddress(error: Throwable) {
        val isCurrent = walletCheck()
        _walletState.update { if (isCurrent()) it.copy(hasOnchainAddressError = !error.isOnchainScanOwed()) else it }
    }

    private fun isAddressAvailable() = onchainReadiness.state.value.addressWait() == OnchainAddressWait.NONE

    private fun invalidateSettledReceiveInvoice(settledBolt11: String): Boolean {
        while (true) {
            val state = _walletState.value
            if (state.bolt11 != settledBolt11) return false
            val invalidated = state.copy(bolt11 = "", bolt11PaymentHash = "", isBolt11OnSpark = false, bip21 = "")
            if (_walletState.compareAndSet(state, invalidated)) return true
        }
    }

    private fun invalidateSettledReceiveAddress(settledAddress: String): Boolean {
        while (true) {
            val state = _walletState.value
            if (state.onchainAddress != settledAddress) return false
            if (_walletState.compareAndSet(state, state.copy(onchainAddress = "", bip21 = ""))) return true
        }
    }

    /**
     * The shown receive address [address] was paid: shows the next one. Nothing when another one is shown by now. One
     * the user was told about stays while there is no next one, any other leaves the screen at once.
     */
    suspend fun replacePaidReceiveAddress(address: String): Result<Unit> = updateReceiveState(trackPending = false) {
        val isShown = if (isToldPaid(address)) {
            getOnchainAddress() == address
        } else {
            invalidateSettledReceiveAddress(address)
        }
        if (isShown) refreshShownReceiveAddress(address) else Result.success(Unit)
    }

    suspend fun refreshReusableReceiveAddress(): Result<Unit> = updateReceiveState(trackPending = false) {
        refreshShownReceiveAddress(getOnchainAddress())
    }

    /** Refreshes the address on the open screen, [address] until now. The tags it shows count for the next one too. */
    private suspend fun refreshShownReceiveAddress(address: String): Result<Unit> = runSuspendCatching<Unit> {
        // The wallet takes the row of a payment it lists, so the screen can be all that still has the tags
        val shownTags = _walletState.value.selectedTags
        val request = requestTags().copy(shown = shownTags)
        refreshReusableReceiveAddressLocked().getOrThrow()
        val state = _walletState.value
        if (address.isEmpty() || state.onchainAddress == address || state.bip21.isEmpty()) return@runSuspendCatching
        paymentId()?.let { persistPreActivityMetadata(it, request, state.bip21) }
    }.onFailure { Logger.warn("Failed to refresh the shown receive address", it, context = TAG) }

    private suspend fun refreshReusableReceiveAddressLocked(): Result<Unit> = withContext(bgDispatcher) {
        runSuspendCatching {
            refreshReusableReceiveAddressOrThrow()
            updateBip21Url()
            Unit
        }.onFailure {
            Logger.error("Failed to refresh reusable receive address", it, context = TAG)
        }
    }

    private suspend fun refreshReusableReceiveAddressOrThrow() {
        // A cached address can sit at an index the other device's backup, still being read, reserved.
        backupRepo.awaitReservationImport()
        requireReceiveLoaded()
        val address = getOnchainAddress()
        when {
            address.isEmpty() -> allocateAddress().getOrThrow()
            privatePaykitAddressReservationRepo.isUnavailableForReusableReceive(address) ->
                replaceReusableOnchainAddress().getOrThrow()

            isToldPaid(address) -> replaceToldAddress()
            checkAddressUsage(address).getOrThrow() -> replaceReusableOnchainAddress().getOrThrow()
        }
    }

    private suspend fun isToldPaid(address: String): Boolean = runSuspendCatching {
        cacheStore.data.first().isToldPaid(address)
    }.onFailure { Logger.warn("Failed to read what was told", it, context = TAG) }.getOrDefault(false)

    /** Moves on from an address the user knows is paid. It stays while no other one can be handed out. */
    private suspend fun replaceToldAddress() {
        val told = getOnchainAddress()
        // Read first, as an address that is taken and not shown is lost
        val row = toldRow(told)
        val next = privatePaykitAddressReservationRepo.nextReusableReceiveAddress().getOrNull() ?: return
        val isCurrent = walletCheck()
        // The row of a request with an invoice has the payment hash as its id and moves on to the next address
        if (row != null && row.paymentId != told && row.tags.isNotEmpty()) {
            val own = receiveMetadata(told, told, row.tags)
            preActivityMetadataRepo.addPreActivityMetadata(own, isCurrent).getOrThrow()
        }
        // In one write, so that at no time there is no address or the BIP21 of another one
        cacheStore.update { if (isCurrent()) it.copy(onchainAddress = next, bip21 = "") else it }
        _walletState.update {
            if (isCurrent()) it.copy(onchainAddress = next, bip21 = "", hasOnchainAddressError = false) else it
        }
        if (!isCurrent()) throw ReceiveWalletReplaced()
    }

    private suspend fun updateBip21Url(): String {
        val state = _walletState.value
        val newBip21 = if (state.bolt11.isNotEmpty()) {
            val query = committedReceiveBip21.substringAfter('?', "")
            if (query.split('&').any { it == "lightning=${state.bolt11}" }) {
                "bitcoin:${state.onchainAddress}?$query"
            } else {
                ""
            }
        } else {
            buildBip21Url(
                bitcoinAddress = state.onchainAddress,
                amountSats = state.bip21AmountSats,
                message = state.bip21Description,
            )
        }
        setBip21Locked(newBip21)
        return newBip21
    }

    suspend fun createWallet(bip39Passphrase: String?): Result<Unit> = withContext(bgDispatcher) {
        runSuspendCatching {
            connectionRecovery.withIdentityChange(isStillNeeded = {
                profileRemovalStore.requireWalletAvailable()
                // Thrown here, before anything is stopped or deleted
                saveWalletSeed.requireNoSeed()
                true
            }) {
                profileRemovalStore.requireWalletAvailable()
                lightningRepo.setRecoveryMode(enabled = false)
                resetState()
                val mnemonic = coreService.onchain.generateMnemonic()
                // Before the seed: with it the wallet exists, and an app that dies then does not come back here
                settingsStore.update {
                    it.copy(
                        selectedAddressType = DEFAULT_ADDRESS_TYPE_STRING,
                        addressTypesToMonitor = listOf(DEFAULT_ADDRESS_TYPE_STRING),
                    )
                }
                saveWalletSeed.saveCreated(mnemonic, bip39Passphrase)
            }
            // Before the screens know of the wallet: the receive address is there when they ask. It never fails, and
            // an open that takes longer goes on by itself: the wallet is stored.
            withTimeoutOrNull(TURN_LIMIT) { onchainStarter.get().ensureOpen() }
            hasScreen.update { true }
            setWalletExistsState()
            lightningRepo.markLegacyRoutingDataCleared()
        }.onFailure {
            Logger.error("createWallet error", it, context = TAG)
        }
    }

    suspend fun restoreWallet(mnemonic: String, bip39Passphrase: String?): Result<Unit> = withContext(bgDispatcher) {
        runSuspendCatching {
            connectionRecovery.withIdentityChange(isStillNeeded = {
                profileRemovalStore.requireWalletAvailable()
                // Thrown here, before anything is stopped or deleted
                saveWalletSeed.requireNoSeed()
                true
            }) {
                profileRemovalStore.requireWalletAvailable()
                lightningRepo.setRecoveryMode(enabled = false)
                resetState()
                // Before the seed: else an app that dies between the two never looks at the other address types
                settingsStore.update {
                    it.copy(
                        selectedAddressType = DEFAULT_ADDRESS_TYPE_STRING,
                        addressTypesToMonitor = ALL_ADDRESS_TYPE_STRINGS,
                    )
                }
                saveWalletSeed.saveExisting(mnemonic, bip39Passphrase, isRestored = true)
            }
            hasScreen.update { true }
            setWalletExistsState()
        }.onFailure {
            Logger.error("restoreWallet error", it, context = TAG)
        }
    }

    suspend fun checkWalletAvailable(): Result<Unit> = withContext(bgDispatcher) {
        runSuspendCatching { profileRemovalStore.requireWalletAvailable() }
    }

    /** Fails with [to.bitkit.usecases.WalletAlreadyExists] when a seed is stored, and when that cannot be read. */
    suspend fun checkNoWalletStored(): Result<Unit> = withContext(bgDispatcher) {
        runSuspendCatching { saveWalletSeed.requireNoSeed() }
    }

    fun refreshWalletResetRecovery() = profileRemovalStore.refreshWalletResetRecovery()

    suspend fun wipeWallet(walletIndex: Int = 0, expectedPendingAttemptId: String? = null): Result<Unit> =
        withContext(bgDispatcher) {
            wipesRunning.incrementAndGet()
            // A wipe that ends early can have reset the cache already
            walletEpoch.incrementAndGet()
            try {
                wipeWalletUseCase(
                    walletIndex = walletIndex,
                    resetWalletState = ::resetState,
                    onSuccess = {},
                    expectedPendingAttemptId = expectedPendingAttemptId,
                )
            } finally {
                wipesRunning.decrementAndGet()
                runCatching { setWalletExistsState() }
                    .onFailure { Logger.warn("Failed to refresh wallet existence after wipe", it, context = TAG) }
            }
        }

    fun resetState() {
        walletEpoch.incrementAndGet()
        // First, as what is saved belongs to the wallet that goes and is not shown from here on
        isReceiveLoaded = true
        resetRequestTags()
        _walletState.update {
            WalletState(walletExists = it.walletExists, walletResetRecovery = it.walletResetRecovery)
        }
        _balanceState.update { BalanceState() }
        _savingsSyncedAt.update { null }
        hasLiveBalance = false
    }

    fun getOnchainAddress(): String = _walletState.value.onchainAddress

    suspend fun setOnchainAddress(address: String) {
        val isCurrent = walletCheck()
        cacheStore.setOnchainAddress(address, isCurrent)
        _walletState.update {
            if (isCurrent()) it.copy(onchainAddress = address, hasOnchainAddressError = false) else it
        }
        if (!isCurrent()) throw ReceiveWalletReplaced()
    }

    /** Takes a new receive address once no import of another device's reservations is under way. */
    suspend fun newAddress(): Result<String> {
        val wallet = receiveWallet()
        backupRepo.awaitReservationImport()
        return withContext(wallet) { allocateAddress() }
    }

    private suspend fun allocateAddress(): Result<String> = withContext(bgDispatcher) {
        runSuspendCatching {
            privatePaykitAddressReservationRepo.nextReusableReceiveAddress().getOrThrow().also { setOnchainAddress(it) }
        }.onFailure { error -> Logger.error("Failed to generate new address", error, context = TAG) }
    }

    suspend fun refreshReusableReceiveAddressIfReserved(): Result<Unit> = updateReceiveState(trackPending = false) {
        runSuspendCatching {
            backupRepo.awaitReservationImport()
            requireReceiveLoaded()
            if (!privatePaykitAddressReservationRepo.isUnavailableForReusableReceive(getOnchainAddress())) {
                return@runSuspendCatching
            }

            replaceReusableOnchainAddress().getOrThrow()
            updateBip21Url()
        }.onFailure {
            Logger.error("Failed to refresh reserved receive address", it, context = TAG)
        }
    }

    private fun resetRequestTags() {
        clearedReceiveAddress.set(null)
        tagGeneration.incrementAndGet()
    }

    /** Clears the shown receive address at once, so the next refresh takes a new one; callers hold no receive lock. */
    fun clearReceiveAddress() {
        val cleared = _walletState.getAndUpdate { it.copy(onchainAddress = "", bip21 = "") }.onchainAddress
        if (cleared.isNotEmpty()) clearedReceiveAddress.set(cleared)
    }

    /**
     * Replaces the receive address, once another device's backup reserved indexes it may sit at or below: a cleared one
     * or one now unavailable. The request's tags move to the new address, as an invoice refresh moves them. Skipped
     * with no wallet, while wiping or during a restore, which sets its own address.
     */
    suspend fun replaceReusableReceiveAddress(): Result<Unit> = updateReceiveState(trackPending = false) {
        runSuspendCatching {
            if (!walletExists() || backupRepo.isWiping.value || backupRepo.isRestoreInProgress()) {
                return@runSuspendCatching
            }
            backupRepo.awaitReservationImport()
            requireReceiveLoaded()
            val tags = requestTags()
            val address = getOnchainAddress()
            // An address a refresh took since the clear waited for the import, so it stays unless now unavailable.
            if (address.isEmpty() || privatePaykitAddressReservationRepo.isUnavailableForReusableReceive(address)) {
                replaceReusableOnchainAddress().getOrThrow()
            }
            val bip21 = updateBip21Url()
            val paymentId = paymentId()
            if (paymentId != null && bip21.isNotEmpty()) persistPreActivityMetadata(paymentId, tags, bip21)
        }.onFailure {
            Logger.error("Failed to replace reserved receive address", it, context = TAG)
        }
    }

    private suspend fun replaceReusableOnchainAddress(): Result<String> {
        clearReusableOnchainAddress()
        return allocateAddress()
    }

    private suspend fun clearReusableOnchainAddress() {
        val isCurrent = walletCheck()
        _walletState.update { if (isCurrent()) it.copy(onchainAddress = "", bip21 = "") else it }
        cacheStore.update { if (isCurrent()) it.copy(onchainAddress = "", bip21 = "") else it }
        if (!isCurrent()) throw ReceiveWalletReplaced()
    }

    suspend fun refreshReceiveAddressAfterTypeChange(): Result<Unit> = updateReceiveState {
        runSuspendCatching {
            val isCurrent = walletCheck()
            cacheStore.update { if (isCurrent()) it.resetBip21() else it }
            _walletState.update {
                if (!isCurrent()) throw ReceiveWalletReplaced()
                it.copy(onchainAddress = "", bolt11 = "", bolt11PaymentHash = "", isBolt11OnSpark = false, bip21 = "")
            }
            newAddress().onFailure { if (it.isOnlyOnchainAddressMissing()) goOnWithoutAddress(it) else throw it }
            updateBip21InvoiceLocked().getOrThrow()
            Unit
        }.onFailure {
            Logger.error("refreshReceiveAddressAfterTypeChange failed", it, context = TAG)
        }
    }

    suspend fun getAddresses(
        startIndex: Int = 0,
        isChange: Boolean = false,
        count: Int = 20,
        addressType: AddressType = AddressType.P2WPKH,
    ): Result<List<AddressModel>> = withContext(bgDispatcher) {
        runCatching {
            val result = lightningRepo.addressInfosForType(
                addressType = addressType,
                isChange = isChange,
                startIndex = startIndex,
                count = count,
            ).getOrElse {
                deriveAddressInfosFromMnemonic(
                    addressType = addressType,
                    isChange = isChange,
                    startIndex = startIndex,
                    count = count,
                )
            }

            val addresses = result.map { address ->
                AddressModel(
                    address = address.address,
                    index = address.index.toInt(),
                    path = addressType.toDerivationPath(index = address.index.toInt(), isChange = isChange),
                )
            }

            return@runCatching addresses
        }.onFailure {
            Logger.error("Error getting addresses", it, context = TAG)
        }
    }

    private suspend fun deriveAddressInfosFromMnemonic(
        addressType: AddressType,
        isChange: Boolean,
        startIndex: Int,
        count: Int,
    ): List<OnchainAddress> {
        val mnemonic = keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)
            ?: throw ServiceError.MnemonicNotFound()
        val passphrase = keychain.loadString(Keychain.Key.BIP39_PASSPHRASE.name)
        val baseDerivationPath = addressType.toAccountDerivationPath()

        return coreService.onchain.deriveBitcoinAddresses(
            mnemonicPhrase = mnemonic,
            derivationPathStr = baseDerivationPath,
            network = Env.network,
            bip39Passphrase = passphrase,
            isChange = isChange,
            startIndex = startIndex.toUInt(),
            count = count.toUInt(),
        ).addresses.mapIndexed { offset, address ->
            OnchainAddress(
                address = address.address,
                index = (startIndex + offset).toUInt(),
                keychain = if (isChange) OnchainKeychain.CHANGE else OnchainKeychain.RECEIVE,
            )
        }
    }

    fun getBolt11(): String = _walletState.value.bolt11

    suspend fun setBolt11(bolt11: String) =
        updateReceiveState { runSuspendCatching { setBolt11Locked(bolt11) } }.getOrThrow()

    private suspend fun setBolt11Locked(
        bolt11: String,
        amountSats: ULong? = _walletState.value.bip21AmountSats,
        description: String = _walletState.value.bip21Description,
    ) {
        val state = _walletState.value
        val bip21 = buildBip21Url(
            bitcoinAddress = state.onchainAddress,
            amountSats = amountSats,
            message = description,
            lightningInvoice = bolt11,
        )
        val paymentHash = if (bolt11.isEmpty()) {
            ""
        } else {
            runCatching { Bolt11.parse(bolt11).paymentHash }
                .onFailure { Logger.error("Failed to parse receive invoice", it, context = TAG) }
                .getOrDefault("")
        }
        val isCurrent = walletCheck()
        cacheStore.update {
            if (isCurrent()) it.copy(bolt11 = bolt11, bolt11PaymentHash = paymentHash, bip21 = bip21) else it
        }
        if (!isCurrent()) throw ReceiveWalletReplaced()
        committedReceiveBip21 = bip21
        val isBolt11OnSpark = isSparkInvoice(bolt11, paymentHash)
        _walletState.update {
            if (!isCurrent()) throw ReceiveWalletReplaced()
            it.copy(
                bolt11 = bolt11,
                bolt11PaymentHash = paymentHash,
                isBolt11OnSpark = isBolt11OnSpark,
                bip21 = bip21,
                hasReceiveInvoiceError = false,
            )
        }
    }

    private suspend fun isSparkInvoice(bolt11: String, paymentHash: String): Boolean =
        bolt11.isNotEmpty() && sparkRepo.madeInvoice(bolt11, paymentHash)

    suspend fun setBip21(bip21: String) =
        updateReceiveState(trackPending = false) { runSuspendCatching { setBip21Locked(bip21) } }.getOrThrow()

    private suspend fun setBip21Locked(bip21: String) {
        val isCurrent = walletCheck()
        cacheStore.setBip21(bip21, isCurrent)
        if (!isCurrent()) throw ReceiveWalletReplaced()
        committedReceiveBip21 = bip21
        _walletState.update { if (isCurrent()) it.copy(bip21 = bip21) else it }
    }

    fun buildBip21Url(
        bitcoinAddress: String,
        amountSats: ULong? = null,
        message: String = "",
        lightningInvoice: String = "",
    ): String {
        return Bip21Utils.buildBip21Url(
            bitcoinAddress = bitcoinAddress,
            amountSats = amountSats,
            message = message,
            lightningInvoice = lightningInvoice,
        )
    }

    fun setBip21AmountSats(amount: ULong?) = _walletState.update { it.copy(bip21AmountSats = amount) }

    suspend fun updateOnchainBip21Amount(amountSats: ULong?): Result<Unit> {
        val normalizedAmount = amountSats?.takeIf { it > 0uL }
        val description = _walletState.value.bip21Description
        return updateReceiveState(beforeLock = { setBip21AmountSats(normalizedAmount) }) {
            runSuspendCatching { setBolt11Locked("", normalizedAmount, description) }
        }
    }

    fun setBip21Description(description: String) = _walletState.update { it.copy(bip21Description = description) }

    /** Ends the receive request of a closed sheet, so that a later [refreshBip21] cannot reuse its amount and note. */
    fun resetReceiveRequest() = _walletState.update { it.copy(bip21AmountSats = null, bip21Description = "") }

    fun clearBip21State(clearTags: Boolean = true) {
        if (clearTags) resetRequestTags()
        _walletState.update {
            it.copy(
                bip21 = "",
                selectedTags = if (clearTags) persistentListOf() else it.selectedTags,
                bip21AmountSats = null,
                bip21Description = "",
                hasReceiveInvoiceError = false,
            )
        }
    }

    private suspend fun paymentHash(): String? = withContext(bgDispatcher) {
        val bolt11 = getBolt11()
        if (bolt11.isEmpty()) return@withContext null

        runCatching {
            when (val decoded = coreService.decode(bolt11)) {
                is Scanner.Lightning -> decoded.invoice.paymentHash.toHex()
                else -> null
            }
        }.onFailure {
            Logger.error("Error extracting payment hash from bolt11", it, context = TAG)
        }.getOrNull()
    }

    suspend fun paymentId(): String? = withContext(bgDispatcher) {
        val hash = paymentHash()
        if (hash != null) return@withContext hash
        val address = getOnchainAddress()

        return@withContext address.ifEmpty { null }
    }

    suspend fun addTagToSelected(newTag: String): Result<Unit> = withContext(bgDispatcher) {
        val isCurrent = walletCheck()
        val paymentId = tagsRowId()
        if (paymentId == null || paymentId.isEmpty()) {
            val exception = IllegalStateException("Cannot add tag: payment ID not available")
            Logger.warn(exception.message, context = TAG)
            return@withContext Result.failure(exception)
        }

        preActivityMetadataRepo.addPreActivityMetadataTags(paymentId, listOf(newTag), isCurrent).onSuccess {
            _walletState.update {
                if (!isCurrent()) return@update it
                it.copy(
                    selectedTags = (it.selectedTags + newTag).distinct().toImmutableList()
                )
            }
            settingsStore.addLastUsedTag(newTag, isCurrent)
        }.onFailure {
            Logger.error("Failed to add tag to pre-activity metadata", it, context = TAG)
        }
    }

    suspend fun removeTag(tag: String): Result<Unit> = withContext(bgDispatcher) {
        val paymentId = tagsRowId()
        if (paymentId == null || paymentId.isEmpty()) {
            val exception = IllegalStateException("Cannot remove tag: payment ID not available")
            Logger.warn(exception.message, context = TAG)
            return@withContext Result.failure(exception)
        }

        preActivityMetadataRepo.removePreActivityMetadataTags(paymentId, listOf(tag))
            .onSuccess {
                _walletState.update {
                    it.copy(
                        selectedTags = it.selectedTags.filterNot { tagItem -> tagItem == tag }.toImmutableList()
                    )
                }
            }.onFailure {
                Logger.error("Failed to remove tag from pre-activity metadata", it, context = TAG)
            }
    }

    suspend fun resetPreActivityMetadataTagsForCurrentInvoice() = withContext(bgDispatcher) {
        resetRequestTags()
        // Before the payment id, as a refresh can replace a told address in between
        val isTold = isPaymentAwaited(getOnchainAddress())
        val paymentId = paymentId()
        if (paymentId == null || paymentId.isEmpty()) {
            _walletState.update { it.copy(selectedTags = persistentListOf()) }
            return@withContext
        }
        if (isTold) {
            // The tags go with the payment the user was told about. The new request starts with none.
            _walletState.update { it.copy(selectedTags = persistentListOf()) }
            resetRequestTags()
            return@withContext
        }

        preActivityMetadataRepo.resetPreActivityMetadataTags(paymentId).onSuccess {
            // A read between the first reset and this one may hold the tags just removed
            resetRequestTags()
            _walletState.update { it.copy(selectedTags = persistentListOf()) }
        }.onFailure {
            Logger.error("Failed to reset tags for pre-activity metadata", it, context = TAG)
        }
    }

    // BIP21 invoice creation and persistence
    suspend fun updateBip21Invoice(
        amountSats: ULong? = walletState.value.bip21AmountSats,
        description: String = walletState.value.bip21Description,
    ): Result<Unit> {
        // An amount cleared to zero is a request for any amount, not an invoice for zero
        val requestedAmount = amountSats?.takeIf { it > 0uL }
        return updateReceiveState(
            beforeLock = {
                _walletState.update { it.copy(bip21AmountSats = requestedAmount, bip21Description = description) }
            },
        ) {
            updateBip21InvoiceLocked(requestedAmount, description)
        }
    }

    private suspend fun updateBip21InvoiceLocked(
        amountSats: ULong? = walletState.value.bip21AmountSats,
        description: String = walletState.value.bip21Description,
    ): Result<Unit> = withContext(bgDispatcher) {
        _walletState.update { it.copy(hasReceiveInvoiceError = false) }
        runSuspendCatching {
            backupRepo.awaitReservationImport()
            val tags = requestTags()

            val bolt11 = if (canCreateLightningInvoice(amountSats)) {
                lightningRepo.createInvoice(amountSats, description).getOrThrow()
            } else {
                ""
            }
            setBolt11Locked(bolt11, amountSats, description)
            val newBip21Url = _walletState.value.bip21

            // Persist metadata with migrated tags
            val newPaymentId = paymentId()
            if (newPaymentId != null && newPaymentId.isNotEmpty() && newBip21Url.isNotEmpty()) {
                persistPreActivityMetadata(newPaymentId, tags, newBip21Url)
            }
        }.onFailure {
            showReceiveInvoiceError()
            Logger.error("Update BIP21 invoice error", it, context = TAG)
        }
    }

    /** Spark receives any amount without inbound liquidity, so no channel or CJIT is needed. */
    fun canReceiveWithSpark(): Boolean = sparkRepo.canReceive()

    private fun canCreateLightningInvoice(amountSats: ULong?): Boolean {
        if (sparkRepo.canReceive()) return true
        val readyChannels = currentReadyChannels()
        return ReceiveLiquidityDecision.canCreateLightningInvoice(
            hasReadyChannels = readyChannels.isNotEmpty(),
            inboundCapacitySats = readyChannels.calculateRemoteBalance(),
            invoiceAmountSats = amountSats,
        )
    }

    /** Whether the unexpired Spark invoice shown still fits the request while the node can't take its payment. */
    private suspend fun canKeepShownSparkInvoice(): Boolean {
        val state = _walletState.value
        if (state.bip21.isEmpty() || !state.isBolt11OnSpark || !sparkRepo.canReceive()) return false
        val isNodeRunning = lightningRepo.lightningState.value.nodeLifecycleState.isRunning()
        val readyChannels = if (isNodeRunning) currentReadyChannels() else emptyList()
        val canNodeReceive = ReceiveLiquidityDecision.canCreateLightningInvoice(
            hasReadyChannels = readyChannels.isNotEmpty(),
            inboundCapacitySats = readyChannels.calculateRemoteBalance(),
            invoiceAmountSats = state.bip21AmountSats,
        )
        if (canNodeReceive) return false
        val invoice = runSuspendCatching {
            (coreService.decode(state.bolt11) as? Scanner.Lightning)?.invoice
        }.getOrNull() ?: return false
        // The open sheet only checks expiry on refresh, so an invoice close to expiry is replaced now
        val expiresAtSeconds = (invoice.timestampSeconds.safe() + invoice.expirySeconds.safe())
            .coerceAtMost(Long.MAX_VALUE.toULong()).toLong()
        val keepsEnoughValidity = expiresAtSeconds - nowTimestamp().epochSecond >=
            KEPT_SPARK_INVOICE_MIN_VALIDITY.inWholeSeconds
        return !invoice.isExpired && keepsEnoughValidity &&
            invoice.amountSatoshis == (state.bip21AmountSats ?: 0uL) &&
            invoice.description.orEmpty() == state.bip21Description
    }

    private fun currentChannels(): List<ChannelDetails> {
        return lightningRepo.getChannels() ?: lightningRepo.lightningState.value.channels
    }

    private fun currentReadyChannels(): List<ChannelDetails> {
        return currentChannels().filter { it.isChannelReady }
    }

    private suspend fun Scanner.OnChain.extractLightningHash(): String? {
        val lightningInvoice: String = this.invoice.params?.get("lightning") ?: return null

        return when (val decoded = coreService.decode(lightningInvoice)) {
            is Scanner.Lightning -> decoded.invoice.paymentHash.toHex()
            else -> null
        }
    }

    private companion object {
        const val TAG = "WalletRepo"
        const val EVENT_SYNC_DEBOUNCE_MS = 500L
        val SLOW_SYNC_THRESHOLD = 5.seconds
        val KEPT_SPARK_INVOICE_MIN_VALIDITY = 1.hours
    }
}

@Immutable
data class WalletState(
    val onchainAddress: String = "",
    val bolt11: String = "",
    val bolt11PaymentHash: String = "",
    /** Whether Spark made [bolt11], so it can be paid while the node isn't running. */
    val isBolt11OnSpark: Boolean = false,
    val bip21: String = "",
    val hasReceiveInvoiceError: Boolean = false,
    /** There is no [onchainAddress] for another reason than that the wallet has yet to look for its payments. */
    val hasOnchainAddressError: Boolean = false,
    val isReceiveInvoiceUpdating: Boolean = false,
    val bip21AmountSats: ULong? = null,
    val bip21Description: String = "",
    val selectedTags: ImmutableList<String> = persistentListOf(),
    val walletExists: Boolean = false,
    val walletResetRecovery: WalletResetRecovery = WalletResetRecovery.Clear,
)

enum class SyncSource { AUTO, MANUAL }

/** The wallet a receive update worked for was wiped or replaced before the update ended. */
class ReceiveWalletReplaced : AppError("The wallet was replaced while its receive request was updated")
