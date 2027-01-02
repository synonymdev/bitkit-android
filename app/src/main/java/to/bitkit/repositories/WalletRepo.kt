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
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.lightningdevkit.ldknode.Bolt11Invoice
import org.lightningdevkit.ldknode.ChannelDetails
import org.lightningdevkit.ldknode.Event
import org.lightningdevkit.ldknode.SyncType
import org.lightningdevkit.ldknode.WordCount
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
import to.bitkit.models.DEFAULT_ADDRESS_TYPE_STRING
import to.bitkit.models.ReceiveLiquidityDecision
import to.bitkit.models.WalletScope
import to.bitkit.models.safe
import to.bitkit.models.toAccountDerivationPath
import to.bitkit.models.toBalance
import to.bitkit.models.toDerivationPath
import to.bitkit.security.WipeCoordinator
import to.bitkit.services.AddressDerivationInfo
import to.bitkit.services.CoreService
import to.bitkit.usecases.DeriveBalanceStateUseCase
import to.bitkit.usecases.WipeWalletUseCase
import to.bitkit.utils.Bip21Utils
import to.bitkit.utils.Logger
import to.bitkit.utils.ServiceError
import to.bitkit.utils.measured
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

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
) {
    private val repoScope = appScope(bgDispatcher, TAG)

    private val _walletState = MutableStateFlow(
        WalletState(walletExists = initialWalletExists(), walletResetRecovery = WalletResetRecovery.Loading)
    )
    val walletState = _walletState.asStateFlow()

    private val _balanceState = MutableStateFlow(BalanceState())
    val balanceState = _balanceState.asStateFlow()
    private val balanceSyncMutex = Mutex()
    private val balanceMutex = Mutex()
    private var hasLiveBalance = false

    /** How often [dropSparkSplit] ran, so that balances read before it aren't shown after it. */
    @Volatile
    private var sparkSplitForgets = 0

    /**
     * How many syncs of the node had begun as the last move of money between Savings and Spark ended, [NO_SPARK_MOVE]
     * before the first one. Until a later sync succeeds, Savings can be from before it and Spark's balance from after.
     */
    private val syncsBeforeSparkMoveEnd = MutableStateFlow(NO_SPARK_MOVE)

    /** How many moves of money between Savings and Spark are under way, changed under [balanceMutex]. */
    @Volatile
    private var sparkMovesUnderWay = 0

    private var eventSyncJob: Job? = null
    private val receiveStateMutex = Mutex()
    private val receiveUpdateStatusLock = Any()
    private var pendingReceiveUpdates = 0
    private var pendingReceiveCacheLoads = 0
    private var receiveCacheValidationFailed = false
    private var pendingReceiveValidation: String? = null
    private var committedReceiveBip21 = ""

    // Held while an address is prepared, so a request sent meanwhile gets that one and joins its backup.
    private val requestAddressMutex = Mutex()

    /** The backup started for each address of a request that wasn't sent yet, by the address. */
    private val requestAddressUploads = ConcurrentHashMap<String, Deferred<Boolean>>()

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
                        settledReceiveAddress = update.settledReceiveAddress,
                    )
                }.onFailure {
                    validateReceiveInvoiceAfterEventFailure()
                    Logger.error("Failed to refresh receive state for event '${update.event}'", it, context = TAG)
                }
            }
        }
        repoScope.launch {
            // A channel payment changes Spending, which is otherwise read again only after the node's next sync.
            // Payments that come during a read share the next one.
            lightningRepo.nodeEventUpdates
                .filter { it.event is Event.PaymentSuccessful || it.event is Event.PaymentReceived }
                .conflate()
                // A child per read: one that a wallet change cancels leaves the collection running.
                .collect { coroutineScope { launch { syncBalances(isAfterPayment = true) } } }
        }
        repoScope.launch {
            lightningRepo.nodeEventUpdates.map { it.event }.filterIsInstance<Event.SyncCompleted>()
                .filter { it.syncType == SyncType.ONCHAIN_WALLET }
                .collect { event ->
                    runSuspendCatching { sparkExitRepo.noteSavingsSync(event.syncedBlockHeight) }
                        .onFailure { Logger.warn("Failed to note the savings sync for the exit", it, context = TAG) }
                }
        }
        repoScope.launch {
            // Moves that end during one pass share the next one.
            syncsBeforeSparkMoveEnd.filter { it != NO_SPARK_MOVE }.collect { syncs ->
                // One in progress isn't made longer, as a payment can wait for it.
                lightningRepo.lightningState.first { !it.isSyncingWallet }
                // The node tries again after one that fails, and one that anything else asked for counts too.
                if (!hasSyncedSinceSparkMove()) lightningRepo.syncAsync()
                lightningRepo.syncRuns.first { it.lastSucceeded > syncs }
                coroutineScope { launch { syncBalances() } }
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
                if (walletExists() && (isNodeRunning || sparkRepo.state.value.isReady)) refreshBip21()
            }
        }
        repoScope.launch {
            sparkRepo.state.map { it.isReady }.distinctUntilChanged().collect { isReady ->
                // An address revealed before the restore reads the backup leaves an unused index behind it.
                if (isReady && walletExists() && !backupRepo.isRestoreInProgress()) refreshBip21()
            }
        }
        repoScope.launch {
            // The read balance too, as sends use it: it can come back to the shown one while that stays the same. An
            // exit's start or end changes what Spending counts with no balance change. A read since Spark's first
            // sync can bring the balance it read before, which isn't shown until then.
            val spark = sparkRepo.state
                .map {
                    Triple(it.isReady, it.hasReadSinceSync, it.isExiting) to
                        listOf(it.balanceSats, it.shownBalanceSats, it.pendingDepositSats)
                }
                .distinctUntilChanged()
            // Funding reaching the exit changes what it brings to savings with no Spark balance change. A payment of it
            // that confirms can be in savings already.
            val exit = sparkExitRepo.state
                .map { listOf(it.inTransferSats, it.arrivingSats, it.outsideExitSats, it.record?.transferId) }
                .distinctUntilChanged()
            // Retry refreshes walletState after a keychain failure. Observe it so recovery also
            // refreshes Spending when the Spark and exit balances have not changed again.
            val hasWallet = walletState.map { it.walletExists }.distinctUntilChanged()
            val changes = combine(spark, exit, hasWallet) { _, _, exists -> exists }
            // Beside the syncs, as each one waits for the node while that starts.
            launch {
                changes.collect { exists ->
                    if (exists) coroutineScope { launch { showSparkBalanceBeforeNode() } }
                }
            }
            changes.collect { exists ->
                if (exists) coroutineScope { launch { syncBalances() } }
            }
        }
    }

    private suspend fun <T> updateReceiveState(
        beforeLock: () -> Unit = {},
        trackPending: Boolean = true,
        block: suspend () -> T,
    ): T {
        if (trackPending) changePendingReceiveUpdates(1)
        try {
            beforeLock()
            return receiveStateMutex.withLock { withContext(bgDispatcher) { block() } }
        } finally {
            if (trackPending) changePendingReceiveUpdates(-1)
        }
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
        repoScope.launch {
            vssClients.withWallet(owner) {
                receiveStateMutex.withLock {
                    var cacheData = loadBalanceCache()
                    val unavailable = runSuspendCatching {
                        privatePaykitAddressReservationRepo.isUnavailableForReusableReceive(cacheData.onchainAddress)
                    }.getOrElse {
                        receiveCacheValidationFailed = true
                        Logger.warn("Failed to validate cached receive address", it, context = TAG)
                        return@withLock
                    }
                    if (unavailable) {
                        cacheData = cacheData.invalidateReceiveOnchainAddress()
                        cacheStore.update { it.invalidateReceiveOnchainAddress() }
                    }
                    committedReceiveBip21 = cacheData.bip21
                    val paymentHash = cacheData.bolt11PaymentHash.ifEmpty {
                        cacheData.bolt11.takeIf { it.isNotEmpty() }?.let { invoiceParser.parse(it) }.orEmpty()
                    }
                    val isBolt11OnSpark = isSparkInvoice(cacheData.bolt11, paymentHash)
                    _walletState.update {
                        it.copy(
                            onchainAddress = cacheData.onchainAddress,
                            bolt11 = cacheData.bolt11,
                            bolt11PaymentHash = paymentHash,
                            isBolt11OnSpark = isBolt11OnSpark,
                            bip21 = cacheData.bip21,
                        )
                    }
                    synchronized(receiveUpdateStatusLock) { updateReceivePendingState() }
                    receiveCacheValidationFailed = false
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
            syncNodeAndWallet(SyncSource.MANUAL).onFailure {
                Logger.warn("Legacy RN recovery post-broadcast sync failed", it, context = TAG)
            }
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
            _walletState.update { state -> state.copy(hasReceiveInvoiceError = true) }
        }
    }

    /**
     * Creates a fresh invoice and BIP21 for the current request, keeping its amount, description and tags.
     * A Spark invoice shown for the request stays while the node's channels can't take its payment.
     */
    suspend fun refreshBip21(): Result<Unit> = updateReceiveState(
        beforeLock = { _walletState.update { it.copy(hasReceiveInvoiceError = false) } },
    ) {
        runSuspendCatching { refreshBip21Locked(keepShownSparkInvoice = true).getOrThrow() }.onFailure {
            _walletState.update { state -> state.copy(hasReceiveInvoiceError = true) }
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
                _walletState.update { current -> current.copy(hasReceiveInvoiceError = true) }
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
        val tagsById = listOfNotNull(paymentId(), cleared).distinct().associateWith { readTags(it) }
        return RequestTags(tagsById, cleared, generation)
    }

    private suspend fun readTags(paymentId: String): List<String>? =
        preActivityMetadataRepo.getPreActivityMetadata(paymentId, searchByAddress = false).getOrNull()?.tags

    /** The current request's tags by payment id, read again when saved, so a tag edited meanwhile is kept. */
    private data class RequestTags(
        val tagsById: Map<String, List<String>?>,
        val cleared: String?,
        val generation: Long,
    )

    // A row the new request already replaced keeps the tags it had when first read
    private suspend fun RequestTags.read(): List<String> = tagsById.flatMap { (paymentId, tags) ->
        readTags(paymentId) ?: tags.orEmpty()
    }.distinct()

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
        val own = readTags(paymentId).orEmpty()
        val tags = (own + carried.takeIf { request.generation == tagGeneration.get() }.orEmpty()).distinct()

        val preActivityMetadata = PreActivityMetadata(
            walletId = WalletScope.default,
            paymentId = paymentId,
            createdAt = nowTimestamp().toEpochMilli().toULong(),
            tags = tags,
            paymentHash = paymentHash,
            txId = null,
            address = onChainAddress,
            isReceive = true,
            feeRate = 0u,
            isTransfer = false,
            channelId = "",
        )

        preActivityMetadataRepo.addPreActivityMetadata(preActivityMetadata).onSuccess {
            if (cleared != null) clearedReceiveAddress.compareAndSet(cleared, null)
        }
    }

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
                if (it == LightningRepo.SyncRun.Synced) syncBalances()
            }.onFailure {
                if (it is TimeoutCancellationException) {
                    syncBalances()
                }
            }
        }

        val endHeight = lightningRepo.lightningState.value.block()?.height
        Logger.debug("Sync $sourceLabel completed at block height=$endHeight", context = TAG)

        result.map { }
    }

    /**
     * Re-derives the Spending limit from the published channels and Spark, without the balances call of
     * [syncBalances]. While the node isn't running only Spark tells what it is, once it is ready. Returns the balances
     * with that limit, as a full read that began earlier can publish an older one right after.
     */
    fun refreshMaxSendLightning(): BalanceState = _balanceState.updateAndGet {
        val state = lightningRepo.lightningState.value
        val spark = sparkRepo.state.value
        val maxSendSats = when {
            state.nodeLifecycleState.isRunning() ->
                maxOf(state.channels.totalNextOutboundHtlcLimitSats(), spark.sendableSats)

            spark.isReady -> spark.sendableSats
            else -> return@updateAndGet it
        }
        it.copy(maxSendLightningSats = maxSendSats)
    }

    /**
     * [isAfterPayment] keeps the shown savings limits, see [DeriveBalanceStateUseCase.invoke], and reads nothing
     * before there is a live balance: the start reads it, and a full read here could hold up the payment's handling.
     */
    suspend fun syncBalances(isAfterPayment: Boolean = false) {
        vssClients.withWallet {
            balanceSyncMutex.withLock {
                // Both under the lock: a payment during the first read is read after it, from what that read showed.
                if (isAfterPayment && !hasLiveBalance) return@withLock
                val forgets = sparkSplitForgets
                // After it, so money that moves from here on is noticed below.
                val isSynced = hasSyncedSinceSparkMove()
                val result = deriveBalanceStateUseCase(_balanceState.value.takeIf { isAfterPayment })
                val channels = lightningRepo.lightningState.value.channels
                balanceMutex.withLock publish@{
                    // Money that moves can be in them twice or not at all until the node synced after that, so the next
                    // read then shows it. They aren't kept either, as the app can be closed before.
                    val isMoving = sparkMovesUnderWay > 0 || forgets != sparkSplitForgets || !isSynced
                    if (isMoving) {
                        result.onSuccess {
                            // What can be sent is no part of the total, so it doesn't wait.
                            val shown = _balanceState.value.copy(
                                maxSendLightningSats = it.maxSendLightningSats,
                                maxSendOnchainSats = it.maxSendOnchainSats,
                                channelFundableBalance = it.channelFundableBalance,
                            )
                            publishBalance(shown, channels)
                            return@publish
                        }
                    }
                    val balance = result.getOrElse {
                        if (it is CancellationException) throw it
                        if (it is NodeNotRunningError || it is NodeRunTimeoutError) {
                            updateSparkBalance(_balanceState.value)?.let { updated -> return@getOrElse updated }
                        }
                        Logger.warn("Could not sync balances", it, context = TAG)
                        return@publish
                    }
                    val hasAggregate = result.isSuccess ||
                        (balance.sparkBalanceSats != null && balance.sparkPendingDepositSats != null)
                    if (hasAggregate) cacheBalance(balance)
                    publishBalance(balance, channels.takeIf { result.isSuccess })
                    hasLiveBalance = hasLiveBalance || hasAggregate
                }
            }
        }
    }

    /**
     * Shows Spark's balance at once while the node isn't running, which [syncBalances] can wait for. Only where the
     * shown balance is known to include Spark's part and no exit moves that to savings, and once Spark's balance was
     * read since it synced, as that can read 0 before. The hardware balances stay as shown, as they can be unread this
     * early.
     */
    private suspend fun showSparkBalanceBeforeNode() = vssClients.withWallet {
        balanceMutex.withLock {
            if (lightningRepo.lightningState.value.nodeLifecycleState.isRunning()) return@withLock
            // Its money is on its way to savings, also when it ends before the app opens again.
            if (isSparkExiting()) return@withLock dropSparkSplit()
            if (!sparkRepo.state.value.hasReadSinceSync) return@withLock
            val shown = _balanceState.value
            val updated = updateSparkBalance(shown)?.takeIf { it.sparkBalanceSats != null } ?: return@withLock
            if (updated == shown) return@withLock
            cacheBalance(updated)
            publishBalance(updated, previousChannels = null, keepsShownHardware = true)
        }
    }

    /**
     * Call right before money goes out between Savings and Spark, not before its quote, which can stay unanswered, and
     * [endSparkMove] once that call ended, however it did: the shown balance then waits for the node's next sync, which
     * is asked for, as adding Spark's new balance to Savings from before would count that money twice or not at all. Of
     * balances read in between only what can be sent is shown, and none are kept.
     */
    suspend fun beginSparkMove() = forgetSparkSplit(sparkMoves = 1)

    suspend fun endSparkMove() = forgetSparkSplit(sparkMoves = -1)

    private suspend fun forgetSparkSplit(sparkMoves: Int) = withContext(NonCancellable) {
        balanceMutex.withLock {
            // One that a wipe overtook counts no more as it ends.
            sparkMovesUnderWay = (sparkMovesUnderWay + sparkMoves).coerceAtLeast(0)
            // Before the split goes, as a read that begins after that has to see it.
            if (sparkMoves < 0) syncsBeforeSparkMoveEnd.value = lightningRepo.syncRuns.value.began
            dropSparkSplit()
        }
    }

    private fun hasSyncedSinceSparkMove() =
        lightningRepo.syncRuns.value.lastSucceeded > syncsBeforeSparkMoveEnd.value

    /** The caller holds [balanceMutex]. */
    private suspend fun dropSparkSplit() {
        sparkSplitForgets++
        _balanceState.update { it.withoutSparkSplit() }
        runSuspendCatching {
            cacheStore.update { it.copy(balance = it.balance?.withoutSparkSplit()) }
        }.onFailure { Logger.warn("Failed to save the balance without its Spark part", it, context = TAG) }
    }

    private fun isSparkExiting() = sparkRepo.state.value.isExiting || sparkExitRepo.state.value.isExiting

    private fun updateSparkBalance(balance: BalanceState): BalanceState? {
        val spark = sparkRepo.state.value
        if (!spark.isReady) return null
        val included = balance.sparkBalanceSats
        val pending = balance.sparkPendingDepositSats
        if (included == null || pending == null || isSparkExiting()) {
            return balance.withoutSparkSplit().copy(maxSendLightningSats = spark.sendableSats)
        }
        return balance.copy(
            totalLightningSats = (balance.totalLightningSats.safe() - included.safe()).safe() +
                spark.shownBalanceSats.safe(),
            balanceInTransferToSpending = (balance.balanceInTransferToSpending.safe() - pending.safe()).safe() +
                spark.pendingDepositSats.safe(),
            maxSendLightningSats = spark.sendableSats,
            sparkBalanceSats = spark.shownBalanceSats,
            sparkPendingDepositSats = spark.pendingDepositSats,
        )
    }

    private suspend fun loadBalanceCache(): AppCacheData = balanceMutex.withLock {
        val hardware = hwWalletRepo.wallets.value
        val channels = lightningRepo.lightningState.value.channels
        cacheStore.data.first().also { data ->
            val balance = if (hasLiveBalance) _balanceState.value else data.balance
            balance?.let {
                val updated = if (lightningRepo.lightningState.value.nodeLifecycleState.isRunning()) {
                    it
                } else {
                    updateSparkBalance(it) ?: it
                }
                if (updated != it) cacheBalance(updated)
                publishBalance(
                    updated,
                    if (hasLiveBalance) channels else null,
                    refreshHardware = hwWalletRepo.wallets.value !== hardware,
                )
            }
        }
    }

    private suspend fun cacheBalance(balance: BalanceState) {
        runSuspendCatching { cacheStore.cacheBalance(balance) }
    }

    private suspend fun publishBalance(
        balance: BalanceState,
        previousChannels: List<ChannelDetails>?,
        refreshHardware: Boolean = true,
        keepsShownHardware: Boolean = false,
    ) {
        currentCoroutineContext().ensureActive()
        _balanceState.update { shown ->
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
                hardwareWallets = when {
                    keepsShownHardware -> shown.hardwareWallets
                    refreshHardware -> hwWalletRepo.wallets.value.map { it.toBalance() }
                    else -> balance.hardwareWallets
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

    suspend fun refreshBip21ForEvent(
        event: Event,
        settledReceiveInvoice: SettledReceiveInvoice? = null,
        settledReceiveAddress: SettledReceiveAddress? = null,
    ) {
        val trackPending = synchronized(receiveUpdateStatusLock) {
            val cacheLoadPending = pendingReceiveCacheLoads > 0
            if (!shouldHandleReceiveEvent(event, settledReceiveInvoice, settledReceiveAddress, cacheLoadPending)) return
            val track = event !is Event.OnchainTransactionReceived || cacheLoadPending
            if (track) changePendingReceiveUpdates(1)
            track
        }
        try {
            updateReceiveState(trackPending = false) {
                refreshBip21ForEventLocked(event, settledReceiveInvoice, settledReceiveAddress)
            }
        } finally {
            if (trackPending) changePendingReceiveUpdates(-1)
        }
    }

    private suspend fun refreshBip21ForEventLocked(
        event: Event,
        settledReceiveInvoice: SettledReceiveInvoice?,
        settledReceiveAddress: SettledReceiveAddress?,
    ) {
        when (event) {
            is Event.ChannelReady,
            is Event.ChannelClosed,
            -> lightningRepo.syncState()
            else -> Unit
        }

        when (event) {
            is Event.ChannelReady -> {
                // Only refresh bolt11 if we can now receive on lightning
                Logger.debug("refreshBip21ForEvent: $event", context = TAG)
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
                Logger.debug("refreshBip21ForEvent: $event", context = TAG)
                if (!canCreateLightningInvoice(_walletState.value.bip21AmountSats)) {
                    setBolt11Locked("")
                }
            }

            is Event.PaymentReceived if settledReceiveInvoice != null -> {
                val settledBolt11 = settledReceiveInvoice.bolt11
                if (!invalidateSettledReceiveInvoice(settledBolt11)) return
                Logger.debug("Refreshing BIP21 for event '$event'", context = TAG)
                updateBip21Url()
                refreshAddressIfNeeded().getOrThrow()
            }

            is Event.PaymentReceived -> Unit

            is Event.OnchainTransactionReceived if settledReceiveAddress != null -> {
                val settledAddress = settledReceiveAddress.address
                if (!invalidateSettledReceiveAddress(settledAddress)) return
                Logger.debug("Refreshing BIP21 for event '$event'", context = TAG)
                refreshReusableReceiveAddressLocked()
            }

            is Event.OnchainTransactionReceived -> Unit

            else -> Unit
        }
    }

    private fun shouldHandleReceiveEvent(
        event: Event,
        settledReceiveInvoice: SettledReceiveInvoice?,
        settledReceiveAddress: SettledReceiveAddress?,
        cacheLoadPending: Boolean,
    ): Boolean {
        return when (event) {
            is Event.ChannelReady, is Event.ChannelClosed -> true
            is Event.PaymentReceived -> settledReceiveInvoice?.bolt11?.let {
                it.isNotEmpty() && (cacheLoadPending || it == getBolt11())
            } == true
            is Event.OnchainTransactionReceived -> settledReceiveAddress?.address?.let {
                it.isNotEmpty() && (cacheLoadPending || it == getOnchainAddress())
            } == true
            else -> false
        }
    }

    private suspend fun refreshAddressIfNeeded(): Result<Unit> = refreshReusableReceiveAddressLocked()

    private suspend fun refreshAddressForInvoice(): Result<Unit> {
        val result = refreshAddressIfNeeded()
        if (result.isFailure && getOnchainAddress().isNotEmpty()) return Result.success(Unit)
        return result
    }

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

    suspend fun refreshReusableReceiveAddress(): Result<Unit> = updateReceiveState(trackPending = false) {
        refreshReusableReceiveAddressLocked()
    }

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
        val retryCache = getOnchainAddress().isEmpty() && receiveCacheValidationFailed
        if (retryCache) changePendingReceiveCacheLoads(1)
        try {
            do {
                val address = if (retryCache) cacheStore.data.first().onchainAddress else getOnchainAddress()
                if (address.isEmpty()) {
                    allocateAddress().getOrThrow()
                } else if (privatePaykitAddressReservationRepo.isUnavailableForReusableReceive(address)) {
                    replaceReusableOnchainAddress().getOrThrow()
                } else {
                    val wasUsed = checkAddressUsage(address).getOrThrow()
                    if (wasUsed) {
                        replaceReusableOnchainAddress().getOrThrow()
                    } else if (retryCache) {
                        cacheStore.update { current ->
                            if (current.onchainAddress == address) {
                                _walletState.update { it.copy(onchainAddress = address) }
                            }
                            current
                        }
                    }
                }
            } while (retryCache && getOnchainAddress().isEmpty())
            receiveCacheValidationFailed = false
        } finally {
            if (retryCache) changePendingReceiveCacheLoads(-1)
        }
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
                true
            }) {
                profileRemovalStore.requireWalletAvailable()
                lightningRepo.setRecoveryMode(enabled = false)
                val mnemonic = generateEntropyMnemonic()
                keychain.saveString(Keychain.Key.BIP39_MNEMONIC.name, mnemonic)
                if (bip39Passphrase != null) {
                    keychain.saveString(Keychain.Key.BIP39_PASSPHRASE.name, bip39Passphrase)
                }
                settingsStore.update {
                    it.copy(
                        selectedAddressType = DEFAULT_ADDRESS_TYPE_STRING,
                        addressTypesToMonitor = listOf(DEFAULT_ADDRESS_TYPE_STRING),
                    )
                }
            }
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
                true
            }) {
                profileRemovalStore.requireWalletAvailable()
                lightningRepo.setRecoveryMode(enabled = false)
                keychain.saveString(Keychain.Key.BIP39_MNEMONIC.name, mnemonic)
                if (bip39Passphrase != null) {
                    keychain.saveString(Keychain.Key.BIP39_PASSPHRASE.name, bip39Passphrase)
                }
                settingsStore.update {
                    it.copy(
                        selectedAddressType = DEFAULT_ADDRESS_TYPE_STRING,
                        addressTypesToMonitor = ALL_ADDRESS_TYPE_STRINGS,
                    )
                }
            }
            setWalletExistsState()
        }.onFailure {
            Logger.error("restoreWallet error", it, context = TAG)
        }
    }

    suspend fun checkWalletAvailable(): Result<Unit> = withContext(bgDispatcher) {
        runSuspendCatching { profileRemovalStore.requireWalletAvailable() }
    }

    fun refreshWalletResetRecovery() = profileRemovalStore.refreshWalletResetRecovery()

    suspend fun wipeWallet(walletIndex: Int = 0, expectedPendingAttemptId: String? = null): Result<Unit> =
        // One that is pending began before.
        wipeWallet(walletIndex, expectedPendingAttemptId, isFirstTry = expectedPendingAttemptId == null)

    /** Tries a wipe again that began before, maybe before the app restarted. */
    suspend fun resumeWipe(): Result<Unit> = wipeWallet(walletIndex = 0, null, isFirstTry = false)

    private suspend fun wipeWallet(walletIndex: Int, pendingAttemptId: String?, isFirstTry: Boolean): Result<Unit> =
        withContext(bgDispatcher) {
            try {
                wipeWalletUseCase(
                    walletIndex = walletIndex,
                    resetWalletState = ::resetState,
                    onSuccess = {},
                    expectedPendingAttemptId = pendingAttemptId,
                    isFirstTry = isFirstTry,
                )
            } finally {
                runCatching { setWalletExistsState() }
                    .onFailure { Logger.warn("Failed to refresh wallet existence after wipe", it, context = TAG) }
            }
        }

    fun resetState() {
        resetRequestTags()
        requestAddressUploads.clear()
        _walletState.update {
            WalletState(walletExists = it.walletExists, walletResetRecovery = it.walletResetRecovery)
        }
        _balanceState.update { BalanceState() }
        hasLiveBalance = false
        syncsBeforeSparkMoveEnd.value = NO_SPARK_MOVE
        sparkMovesUnderWay = 0
    }

    fun getOnchainAddress(): String = _walletState.value.onchainAddress

    suspend fun setOnchainAddress(address: String) {
        cacheStore.setOnchainAddress(address)
        _walletState.update { it.copy(onchainAddress = address) }
    }

    /** Takes a new receive address once no import of another device's reservations is under way. */
    suspend fun newAddress(): Result<String> {
        backupRepo.awaitReservationImport()
        return allocateAddress()
    }

    private suspend fun allocateAddress(): Result<String> = withContext(bgDispatcher) {
        privatePaykitAddressReservationRepo.nextReusableReceiveAddress()
            .onSuccess { address -> setOnchainAddress(address) }
            .onFailure { error -> Logger.error("Failed to generate new address", error, context = TAG) }
    }

    /**
     * Makes the address for the next request to [contact] and starts its backup, so sending the request waits for
     * neither. The next one gets it even if the user leaves without sending this one.
     */
    suspend fun prepareRequestAddress(contact: String): Result<String> = runSuspendCatching {
        requestAddressMutex.withLock {
            // An import of another phone's reservations comes first, so both never give out the same address.
            backupRepo.awaitReservationImport()
            val address = privatePaykitAddressReservationRepo.prepareRequestAddress(contact).getOrThrow()
            val upload = requestAddressUploads[address]
            if (upload == null || (upload.isCompleted && !upload.await())) {
                requestAddressUploads[address] = backupRepo.startWalletBackup()
            }
            address
        }
    }

    /** An address for one payment request to [contact], which Receive never shows, to be sent once this returns. */
    suspend fun newRequestAddress(contact: String): Result<String> = runSuspendCatching { takeRequestAddress(contact) }

    private suspend fun takeRequestAddress(contact: String): String {
        while (true) {
            val address = prepareRequestAddress(contact).getOrThrow()
            backupRepo.backUpWalletBeforeSending(requestAddressUploads[address])
            // Only now, as the backup can show that another phone reserved it too.
            val isTaken = privatePaykitAddressReservationRepo.takeRequestAddress(address)
            requestAddressUploads.remove(address)
            if (isTaken) return address
        }
    }

    /** Stops watching the address types a restore found empty, keeping those someone holds an address of. */
    suspend fun pruneEmptyAddressTypesAfterRestore(): Result<Unit> = runSuspendCatching {
        lightningRepo.pruneEmptyAddressTypesAfterRestore { privatePaykitAddressReservationRepo.stopWatching(it) }
            .getOrThrow()
    }.onFailure {
        Logger.warn("Failed to prune empty address types", it, context = TAG)
    }

    suspend fun refreshReusableReceiveAddressIfReserved(): Result<Unit> = updateReceiveState(trackPending = false) {
        runSuspendCatching {
            backupRepo.awaitReservationImport()
            if (!privatePaykitAddressReservationRepo.isUnavailableForReusableReceive(getOnchainAddress())) {
                return@runSuspendCatching
            }

            replaceReusableOnchainAddress().getOrThrow()
            updateBip21Url()
        }.onFailure {
            Logger.error("Failed to refresh reserved receive address", it, context = TAG)
        }
    }

    /** The receive address [clearReceiveAddress] cleared, whose request tags the next receive payment id takes. */
    private val clearedReceiveAddress = AtomicReference<String?>(null)

    /** Counts the resets of the request tags, so tags read before a reset are never saved after it. */
    private val tagGeneration = AtomicLong()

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
        _walletState.update { it.copy(onchainAddress = "", bip21 = "") }
        cacheStore.update { it.copy(onchainAddress = "", bip21 = "") }
    }

    suspend fun refreshReceiveAddressAfterTypeChange(): Result<Unit> = updateReceiveState {
        runSuspendCatching {
            cacheStore.update { it.resetBip21() }
            _walletState.update {
                it.copy(onchainAddress = "", bolt11 = "", bolt11PaymentHash = "", isBolt11OnSpark = false, bip21 = "")
            }
            newAddress().getOrThrow()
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
                    index = address.index,
                    path = addressType.toDerivationPath(index = address.index, isChange = isChange),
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
    ): List<AddressDerivationInfo> {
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
            AddressDerivationInfo(
                address = address.address,
                index = startIndex + offset,
            )
        }
    }

    fun getBolt11(): String = _walletState.value.bolt11

    suspend fun setBolt11(bolt11: String) = updateReceiveState { setBolt11Locked(bolt11) }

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
            runCatching { Bolt11Invoice.fromStr(bolt11).paymentHash() }
                .onFailure { Logger.error("Failed to parse receive invoice", it, context = TAG) }
                .getOrDefault("")
        }
        cacheStore.update { it.copy(bolt11 = bolt11, bolt11PaymentHash = paymentHash, bip21 = bip21) }
        committedReceiveBip21 = bip21
        val isBolt11OnSpark = isSparkInvoice(bolt11, paymentHash)
        _walletState.update {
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

    suspend fun setBip21(bip21: String) = updateReceiveState(trackPending = false) { setBip21Locked(bip21) }

    private suspend fun setBip21Locked(bip21: String) {
        cacheStore.setBip21(bip21)
        committedReceiveBip21 = bip21
        _walletState.update { it.copy(bip21 = bip21) }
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
        val paymentId = paymentId()
        if (paymentId == null || paymentId.isEmpty()) {
            val exception = IllegalStateException("Cannot add tag: payment ID not available")
            Logger.warn(exception.message, context = TAG)
            return@withContext Result.failure(exception)
        }

        preActivityMetadataRepo.addPreActivityMetadataTags(paymentId, listOf(newTag)).onSuccess {
            _walletState.update {
                it.copy(
                    selectedTags = (it.selectedTags + newTag).distinct().toImmutableList()
                )
            }
            settingsStore.addLastUsedTag(newTag)
        }.onFailure {
            Logger.error("Failed to add tag to pre-activity metadata", it, context = TAG)
        }
    }

    suspend fun removeTag(tag: String): Result<Unit> = withContext(bgDispatcher) {
        val paymentId = paymentId()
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
        val paymentId = paymentId()
        if (paymentId == null || paymentId.isEmpty()) {
            _walletState.update { it.copy(selectedTags = persistentListOf()) }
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
            _walletState.update { state -> state.copy(hasReceiveInvoiceError = true) }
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

    private fun generateEntropyMnemonic(): String {
        return org.lightningdevkit.ldknode.generateEntropyMnemonic(wordCount = WordCount.WORDS12)
    }

    private companion object {
        const val TAG = "WalletRepo"
        const val EVENT_SYNC_DEBOUNCE_MS = 500L
        const val NO_SPARK_MOVE = -1L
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
    val isReceiveInvoiceUpdating: Boolean = false,
    val bip21AmountSats: ULong? = null,
    val bip21Description: String = "",
    val selectedTags: ImmutableList<String> = persistentListOf(),
    val walletExists: Boolean = false,
    val walletResetRecovery: WalletResetRecovery = WalletResetRecovery.Clear,
)

enum class SyncSource { AUTO, MANUAL }
