package to.bitkit.repositories

import androidx.annotation.VisibleForTesting
import com.synonym.bitkitcore.AddressType
import com.synonym.bitkitcore.FeeRates
import com.synonym.bitkitcore.LightningInvoice
import com.synonym.bitkitcore.LnurlException
import com.synonym.bitkitcore.LnurlPayData
import com.synonym.bitkitcore.OnchainWalletException
import com.synonym.bitkitcore.PaymentState
import com.synonym.bitkitcore.PreActivityMetadata
import com.synonym.bitkitcore.Scanner
import com.synonym.bitkitcore.createWithdrawCallbackUrl
import com.synonym.bitkitcore.lnurlAuth
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import org.lightningdevkit.ldknode.Address
import org.lightningdevkit.ldknode.Bolt11Invoice
import org.lightningdevkit.ldknode.PaymentId
import org.lightningdevkit.ldknode.Txid
import to.bitkit.async.appScope
import to.bitkit.data.CacheStore
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.WalletGate
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.requireWalletRestoreComplete
import to.bitkit.data.withRequiredNativeSegwitMonitoring
import to.bitkit.di.BgDispatcher
import to.bitkit.env.Defaults
import to.bitkit.env.Env
import to.bitkit.ext.getSatsPerVByteFor
import to.bitkit.ext.nowMillis
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.models.ALL_ADDRESS_TYPE_STRINGS
import to.bitkit.models.CoinSelectionPreference
import to.bitkit.models.DEFAULT_ADDRESS_TYPE_STRING
import to.bitkit.models.ElectrumServer
import to.bitkit.models.NATIVE_WITNESS_TYPES
import to.bitkit.models.NodeEvent
import to.bitkit.models.PaymentEvent
import to.bitkit.models.TransactionSpeed
import to.bitkit.models.WalletScope
import to.bitkit.models.addressTypeFromAddress
import to.bitkit.models.safe
import to.bitkit.models.toAddressType
import to.bitkit.models.toCoinSelectAlgorithm
import to.bitkit.models.toCoreNetwork
import to.bitkit.models.toSettingsString
import to.bitkit.onchain.OnchainAccount
import to.bitkit.onchain.OnchainAddress
import to.bitkit.onchain.OnchainBackend
import to.bitkit.onchain.OnchainBalance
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
import to.bitkit.services.SparkError
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import to.bitkit.utils.ServiceError
import to.bitkit.utils.isStoppedAtSubmission
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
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
    private val electrumProbeService: ElectrumProbeService,
    private val sparkRepo: SparkRepo,
    private val storedPayments: StoredLightningPayments,
    private val onchainStarter: Provider<OnchainWalletStarter>,
    private val walletGate: WalletGate,
) {
    private val _nodeEventUpdates = MutableSharedFlow<NodeEventUpdate>(extraBufferCapacity = 64)
    val nodeEventUpdates = _nodeEventUpdates.asSharedFlow()
    val paymentEvents = nodeEventUpdates.mapNotNull { it.event as? PaymentEvent }

    /** Whether Spark is connected and can send and receive Lightning payments. */
    val isSparkReady: Flow<Boolean> get() = sparkRepo.state.map { it.isReady }.distinctUntilChanged()

    /** Whether Spark synced its payments since it connected, so its payment list is complete, or never runs here. */
    val isSparkSynced: Flow<Boolean>
        get() = sparkRepo.state.map { it.hasSynced || sparkRepo.canListPayments() }.distinctUntilChanged()

    /** How each journaled Spark contact withdrawal closed. */
    val sparkWithdrawalSettlements: Flow<SparkWithdrawalSettlement> get() = sparkRepo.withdrawalSettlements

    private val scope = appScope(bgDispatcher, TAG)

    val isInRecoveryMode: Boolean get() = walletGate.state.value.isRecoveryMode

    /** The invoices Spark sent, by payment hash. */
    private val sparkSends: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** The invoices whose send is admitted and still runs, by payment hash, guarded by itself. */
    private val admittedSends = HashSet<String>()

    private val ordinaryFollowupRetryJob = AtomicReference<Job?>(null)

    /** Counts [wipeStorage] calls, so a change that takes long can tell the wallet was wiped meanwhile. */
    private val wipeCount = AtomicLong(0)

    /** Dropped payments with a coin whose address type could not be read, each logged once. */
    private val unreadableReturns: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private val isChangingAddressType = AtomicBoolean(false)

    init {
        scope.launch { sparkRepo.paymentEvents.collect { onSparkEvent(it) } }
    }

    /** For a call of the on-chain wallet: it opens the wallet, or joins an open that runs. */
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
            retryOrdinaryFollowup()
        }
    }

    private suspend fun onSparkEvent(event: PaymentEvent) {
        val settledReceiveInvoice = (event as? PaymentEvent.Received)?.let {
            invalidateSettledReceiveInvoice(it.paymentHash)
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

    fun setRecoveryMode(enabled: Boolean) = walletGate.setRecoveryMode(enabled)

    fun setWiping(enabled: Boolean) = run {
        walletGate.setWiping(enabled)
        sparkRepo.setWiping(enabled)
    }

    /**
     * Answers whether the app still has the wallet of now. A change of the address types asks it before each write: a
     * wipe does not wait for the change, and the types of the wiped wallet could hide coins of the next one. The list
     * of the open payments asks it too, as it must not name a payment of the wiped wallet.
     */
    fun notWipedSinceNow(): () -> Boolean {
        val wipesBefore = wipeCount.get().takeUnless { walletGate.state.value.isWiping }
        return { !walletGate.state.value.isWiping && wipeCount.get() == wipesBefore }
    }

    /** Deletes what the app has of Spark for this wallet. */
    suspend fun wipeStorage(walletIndex: Int): Result<Unit> = withContext(bgDispatcher) {
        wipeCount.incrementAndGet()
        sparkRepo.wipe(walletIndex)
            .onSuccess { setRecoveryMode(false) }
            .onFailure { Logger.error("Failed to delete the storage of Spark", it, context = TAG) }
    }

    /**
     * Checks [newServerUrl] and moves the open on-chain wallet there. The setting is written last: when anything
     * before it fails, or the caller leaves, the wallet goes back to the server the setting names.
     */
    suspend fun changeElectrumServer(newServerUrl: String): Result<Unit> = withContext(bgDispatcher) {
        validateElectrumServer(newServerUrl).onFailure {
            Logger.warn("Rejected electrum server '$newServerUrl'", it, context = TAG)
            return@withContext Result.failure(it)
        }
        onchainStarter.get().changeServer(newServerUrl) {
            runSuspendCatching { settingsStore.update { it.copy(electrumServer = newServerUrl) } }
                .onSuccess { Logger.info("Changed electrum server", context = TAG) }
                .onFailure { Logger.error("Failed to persist electrum server '$newServerUrl'", it, context = TAG) }
                .map { }
        }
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
     * The wallet goes first, then the setting. When either fails, the old type is selected again, and the new one stays
     * monitored, see [keepBothTypes]. A caller that leaves ends nothing in between.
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
            saveAddressTypes(isSameWallet) {
                // Never one less than before: it may hold coins, whether the wallet has it or not
                val types = inOrder(it.addressTypesToMonitor + required + loaded)
                it.copy(selectedAddressType = selectedType, addressTypesToMonitor = types)
            }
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
                // Nothing of this change is for the next wallet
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

    /** Saves a change of the address types. It throws when nothing was saved. */
    private suspend fun saveAddressTypes(isSameWallet: () -> Boolean, save: (SettingsData) -> SettingsData) {
        settingsStore.update { if (isSameWallet()) save(it) else it }
        if (!isSameWallet()) throw WalletReplacedError()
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

    /** The wallet may hold coins of [type], so it and the setting keep it. */
    private suspend fun keepAddressType(type: AddressType, isSameWallet: () -> Boolean) {
        runSuspendCatching {
            settingsStore.update {
                if (!isSameWallet()) return@update it
                it.copy(addressTypesToMonitor = (it.addressTypesToMonitor + type.toSettingsString()).distinct())
            }
            if (isSameWallet()) addToWallet(type)
        }.onFailure { Logger.error("Failed to keep an address type", it, context = TAG) }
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

    /** The order of [changeAddressType]. */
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
            saveAddressTypes(isSameWallet) {
                it.copy(
                    addressTypesToMonitor = (it.addressTypesToMonitor + addressType.toSettingsString()).distinct(),
                )
            }
            isAdded
        }
    }

    private suspend fun stopMonitoring(addressType: AddressType): Result<Unit> {
        val isSameWallet = notWipedSinceNow()
        val settings = settingsStore.data.first()
        validateDisableMonitoring(addressType, settings, settings.addressTypesToMonitor)
            ?.let { return Result.failure(it) }
        return dropAddressType(addressType.toSettingsString(), isSameWallet)
    }

    /**
     * Takes a type away: the setting, then the wallet. A type that got money meanwhile stays in both.
     */
    private suspend fun dropAddressType(
        typeStr: String,
        isSameWallet: () -> Boolean,
    ): Result<Unit> = withContext(NonCancellable) {
        val type = typeStr.toAddressType() ?: return@withContext Result.failure(AppError("Unknown address type"))
        runSuspendCatching {
            saveAddressTypes(isSameWallet) { it.copy(addressTypesToMonitor = it.addressTypesToMonitor - typeStr) }
        }.onFailure {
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

    @VisibleForTesting
    fun isChangingAddressType(): Boolean = isChangingAddressType.get()

    private fun isLastRequiredNativeWitnessWallet(addressType: AddressType, monitoredTypes: List<String>): Boolean {
        if (addressType !in NATIVE_WITNESS_TYPES) return false
        val monitored = monitoredTypes.mapNotNull { it.toAddressType() }
        val remaining = monitored.filter { it != addressType && it in NATIVE_WITNESS_TYPES }
        return remaining.isEmpty()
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

    /** Creates an invoice on Spark. Without Spark it fails at once. */
    suspend fun createInvoice(
        amountSats: ULong? = null,
        description: String,
        expirySeconds: UInt = Defaults.bolt11ExpirySec,
    ): Result<String> = executeLightning("createInvoice") {
        requireWalletRestoreComplete()
        sparkRepo.createInvoice(amountSats, description, expirySeconds)
    }

    /**
     * Creates an invoice for exactly [amountMsats], as an LNURL withdrawal is paid. Spark invoices hold whole sats, so
     * an amount with a part of a sat is refused before the callback.
     */
    suspend fun createInvoiceMsats(
        amountMsats: ULong,
        description: String,
        expirySeconds: UInt = Defaults.bolt11ExpirySec,
    ): Result<String> = executeLightning("createInvoiceMsats") {
        requireWalletRestoreComplete()
        if (amountMsats % MSATS_PER_SAT != 0uL) {
            return@executeLightning Result.failure(SubSatAmountUnsupportedError(amountMsats))
        }
        sparkRepo.createInvoice((amountMsats / MSATS_PER_SAT).takeIf { it > 0uL }, description, expirySeconds)
    }

    /** Whether an invoice the node of an earlier version made has to be replaced with one Spark makes now. */
    suspend fun needsSparkInvoice(bolt11: String, paymentHash: String): Boolean =
        sparkRepo.canReceive() && !sparkRepo.madeInvoice(bolt11, paymentHash)

    suspend fun hasRouteHints(bolt11: String): Boolean = sparkRepo.hasRouteHints(bolt11)

    private suspend fun <T> executeLightning(
        operationName: String,
        operation: suspend () -> Result<T>,
    ): Result<T> = withContext(bgDispatcher) {
        Logger.verbose("Lightning operation called: '$operationName'", context = TAG)
        executeOperation(operationName, operation)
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
    ): Result<LnurlWithdrawResponse> = executeLightning("requestLnurlWithdraw") {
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
     * Like [payInvoice], with [isAuthorizedAtSubmission] checked again right before Spark sends. When it is false,
     * nothing is sent and the result fails with [ServiceError.PaymentStoppedAtSubmission].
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
     * write, for a check with no side effects such as a payment request's authorization. When it is false there,
     * nothing is sent and the result fails with [ServiceError.PaymentStoppedAtSubmission].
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
        onBeforeSend: suspend () -> Boolean,
    ): Result<PaymentId> {
        runCatching { requireWalletRestoreComplete() }.onFailure { return Result.failure(it) }
        // Read before the checks, so a send recorded after them refuses this one at submission.
        val recordsBefore = sparkRepo.sendRecordMark()
        // An invoice that cannot be read cannot be compared with earlier sends, so it counts as one that is pending.
        val invoice = decodedInvoice(bolt11) ?: return Result.failure(PaymentPendingException(paymentHash = null))
        val paymentHash = invoice.paymentHash.toHex().lowercase()
        val expiresAt = (invoice.timestampSeconds.safe() + invoice.expirySeconds.safe()).toEpochSeconds()
        storedPayments.refusal(paymentHash, expiresAt) { sparkRepo.lightningSend(paymentHash) }?.let {
            Logger.info("Refused a send of '$paymentHash', stored as '$it'", context = TAG)
            return it.toResult()
        }
        var isAdmitted = false
        var isRefused = false
        var wasSentBefore = false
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
                isAdmitted = admitSend(paymentHash) { sparkRepo.hasRecordedSendSince(recordsBefore, paymentHash) }
                isRefused = !isAdmitted
                if (isRefused) throw PaymentPendingException(paymentHash)
                // Recorded at admission, so a stored failure read while Spark sends counts as an older attempt's.
                wasSentBefore = !sparkSends.add(paymentHash)
            }
            isAuthorized
        }
        // Without a caller's limit a default one holds, so a re-quote cannot raise the fee past it.
        val maxTotalFeeMsat = maxTotalRoutingFeeMsat ?: invoiceAmountSats(bolt11, sats)?.let {
            (it.safe() * MSATS_PER_SAT.safe() / DEFAULT_ROUTING_FEE_DIVISOR).safe() +
                DEFAULT_ROUTING_FEE_BASE_MSAT.safe()
        }
        return try {
            sparkRepo.payInvoice(bolt11, sats, paymentDeadlineAt, maxTotalFeeMsat, authorizeSend)
                .onSuccess { sparkSends.add(it.lowercase()) }
                .onFailure {
                    if (it is PaymentPendingException && !isRefused) {
                        it.paymentHash?.let { hash -> sparkSends.add(hash.lowercase()) }
                    } else if (isAdmitted && !wasSentBefore) {
                        // Spark sent nothing, so an earlier attempt stays the latest.
                        sparkSends.remove(paymentHash)
                    }
                }
                .let {
                    // Refused for a send recorded since the checks, whose completion its caller may miss.
                    val isOverlapped = isRefused && sparkRepo.hasRecordedSendSince(recordsBefore, paymentHash)
                    if (isOverlapped) settledSendOutcome(paymentHash) ?: it else it
                }
        } finally {
            if (isAdmitted) releaseSend(paymentHash)
        }
    }

    private suspend fun settledSendOutcome(paymentHash: String): Result<PaymentId>? {
        // Read before the row too, so a send that ends while it is read still counts as live. The mark comes first,
        // so a send it counts as recorded is already admitted or in flight when liveness is read.
        val recordsBefore = sparkRepo.sendRecordMark()
        val wasLive = isSendLive(paymentHash)
        val send = sparkRepo.lightningSend(paymentHash) as? SparkLightningSend.Found ?: return null
        val isLive = wasLive || isSendLive(paymentHash) || sparkRepo.hasRecordedSendSince(recordsBefore, paymentHash)
        return when (send.status) {
            SparkPaymentStatus.COMPLETED -> Result.success(paymentHash)
            // A failed row can be an earlier attempt's while a retry of the invoice can still pay it.
            SparkPaymentStatus.FAILED if isLive -> null
            SparkPaymentStatus.FAILED -> Result.failure(SparkError.SendRefused("Spark's earlier send of it failed"))
            SparkPaymentStatus.PENDING -> null
        }?.also { Logger.info("Settled the refused Spark send '$paymentHash' as '${send.status}'", context = TAG) }
    }

    private fun isSendLive(paymentHash: String): Boolean =
        sparkRepo.isSendInFlight(paymentHash) || synchronized(admittedSends) { paymentHash in admittedSends }

    private fun EarlierSend.toResult(): Result<PaymentId> = when (this) {
        is EarlierSend.Pending -> Result.failure(PaymentPendingException(paymentHash))
        is EarlierSend.Paid -> Result.success(paymentHash)
    }

    /**
     * The last check before a send of [paymentHash] leaves, so of two sends of one invoice only the first admitted goes
     * out: refused while another one runs, or when [isSentSinceChecks] says one was recorded since the checks.
     */
    private fun admitSend(paymentHash: String, isSentSinceChecks: () -> Boolean): Boolean =
        synchronized(admittedSends) { !isSentSinceChecks() && admittedSends.add(paymentHash) }

    private fun releaseSend(paymentHash: String) = synchronized(admittedSends) { admittedSends.remove(paymentHash) }

    private suspend fun decodedInvoice(bolt11: String) =
        runSuspendCatching { (coreService.decode(bolt11) as? Scanner.Lightning)?.invoice }.getOrNull()

    private fun ULong.toEpochSeconds(): Long = coerceAtMost(Long.MAX_VALUE.toULong()).toLong()

    /** Whether the latest send of [paymentHash] went out on Spark, so another record of it is an older attempt. */
    fun isSparkSend(paymentHash: String): Boolean = paymentHash.lowercase() in sparkSends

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
        retryOrdinaryFollowup()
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

    /**
     * Finishes an accepted ordinary send whose activity is not written yet. It blocks the next on-chain send until
     * then. It asks no server.
     */
    fun retryOrdinaryFollowup() {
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

    /** What became of a Spark withdrawal attempt of exactly [amountSats] to [address], from Spark's payment list. */
    suspend fun sparkWithdrawalOutcome(
        address: String,
        amountSats: ULong,
        earlierTxids: Set<String>,
    ): SparkWithdrawalOutcome = sparkRepo.withdrawalOutcome(address, amountSats, earlierTxids)

    /** Txids of the Spark withdrawals to [address] so far, which a new attempt to it never counts as its own. */
    suspend fun sparkWithdrawalTxidsTo(address: String): Set<String> = sparkRepo.withdrawalTxidsTo(address)

    /**
     * Waits until Spark can pay. It ends at once when Spark runs, or when no start of it is to be waited for: where it
     * is not supported, in an emergency exit, and after a failed start. Else it ends after [SPARK_READY_TIMEOUT].
     */
    suspend fun awaitSparkReady() {
        withTimeoutOrNull(SPARK_READY_TIMEOUT) {
            sparkRepo.state.first { it.isReady || !it.isSupported || it.isExiting || it.hasStartFailed }
        }
    }

    /** Whether Spark is supported here but does not run, so what it can pay is not known. */
    fun isSparkNotReady(): Boolean = sparkRepo.state.value.let { it.isSupported && !it.isReady && !it.isExiting }

    /** Whether [bolt11], with [paymentHash] in hex, pays this wallet's Spark balance, see [SparkRepo.isOwnInvoice]. */
    suspend fun isOwnSparkInvoice(bolt11: String, paymentHash: String): Boolean =
        sparkRepo.isOwnInvoice(bolt11, paymentHash)

    /** Whether Spark's whole balance covers a withdrawal debiting [debitSats], its fees included. */
    fun canWithdrawWithSpark(debitSats: ULong): Boolean = sparkRepo.canWithdraw(debitSats)

    /** Whether Spark can send [amountSats] now, before fees. */
    fun canSend(amountSats: ULong): Boolean = sparkRepo.canSend(amountSats)

    /** The on-chain balance for a support log. Null while the wallet cannot be read. */
    suspend fun getSupportBalance(): OnchainBalance? = withContext(bgDispatcher) { onchainReader.balance() }

    /** The on-chain balance as the wallet has it now. It waits for no sync. Null while the wallet cannot be read. */
    suspend fun getSavingsReading(): OnchainBalance? = withContext(bgDispatcher) {
        runSuspendCatching { onchainBackend.balance().sendable() }.onFailure {
            if (it !is OnchainWalletNotOpen) Logger.warn("Failed to read savings: ${redacted(it)}", context = TAG)
        }.getOrNull()
    }

    suspend fun getOnchainBalance(): Result<OnchainBalance> = withOnchainWallet("getOnchainBalance") {
        Result.success(onchainBackend.balance().sendable())
    }

    /** Nothing can be spent while the wallet refuses every send, see [OnchainReadinessState.canSend]. */
    private fun OnchainBalance.sendable() =
        if (onchainReadiness.state.value.canSend) this else copy(spendableSats = 0uL)

    /**
     * The completion event of a send that settled before its caller started watching for it. A stored paid payment also
     * settles one Spark does not list or lists as failed, as the node of an earlier version can have paid the invoice.
     */
    suspend fun settledSparkSendEvent(paymentHash: String): PaymentEvent? {
        val event = sparkRepo.settledSendEvent(paymentHash)
        if (event is PaymentEvent.Successful) return event
        val stored = storedPayments.status(paymentHash) as? StoredLightningPayment.Paid ?: return event
        return PaymentEvent.Successful(
            paymentId = paymentHash,
            paymentHash = paymentHash,
            paymentPreimage = stored.preimage,
            feePaidMsat = stored.feeSats?.let { it.safe() * MSATS_PER_SAT.safe() },
        )
    }

    /** Spark's record of the Lightning send with [paymentHash], for recovery after its completion event was missed. */
    suspend fun sparkLightningSend(paymentHash: String): SparkLightningSend = sparkRepo.lightningSend(paymentHash)

    /** What the wallet knows of its send of [paymentHash], see [StoredLightningPayments.send]. */
    suspend fun lightningSend(paymentHash: String): LightningSend =
        storedPayments.send(paymentHash, sparkRepo.lightningSend(paymentHash))

    /** Every Lightning send of the wallet, or null while Spark or the stored ones cannot be listed. */
    suspend fun lightningSends(): List<LightningSend>? {
        val spark = sparkRepo.lightningSendStatuses() ?: return null
        return runSuspendCatching { storedPayments.sends(spark) }
            .onFailure { Logger.warn("Failed to list the stored Lightning sends", it, context = TAG) }
            .getOrNull()
    }

    /**
     * Payment hashes of the Lightning sends that were paid or can still be, or null while they can't be listed, so one
     * the wallet may have made isn't read as never tried.
     */
    suspend fun attemptedLightningPaymentHashes(): Set<String>? {
        val spark = sparkRepo.attemptedLightningPaymentHashes() ?: return null
        val stored = runSuspendCatching { storedPayments.sends(emptyMap()) }
            .onFailure { Logger.warn("Failed to list the stored Lightning sends", it, context = TAG) }
            .getOrElse { return null }
        return stored.filter { it.state != PaymentState.FAILED }.mapTo(mutableSetOf()) { it.paymentHash } + spark
    }

    /** Whether a payment to the invoice with [paymentHash] is stored as received, also one over an earlier node. */
    suspend fun isLightningPaymentReceived(paymentHash: String): Boolean = storedPayments.isReceived(paymentHash)

    /** False while Spark is supported but its payment list is not complete yet, so a missing payment proves nothing. */
    fun canListSparkPayments(): Boolean = sparkRepo.canListPayments()

    /** Whether Lightning can be received. Paykit publishes a Lightning endpoint only then. */
    fun canReceive(): Boolean = sparkRepo.canReceive()

    /**
     * A transaction of the send that is still unresolved is not boosted: Payment Pending has the retry, which
     * keeps the send's record.
     */
    private suspend fun requireNoOpenSendCandidate(txid: String) {
        val attempt = onchainSendAttemptStore.current() ?: return
        val isCandidate = attempt.isUnresolved && attempt.candidateTxids.any { it.equals(txid, ignoreCase = true) }
        if (isCandidate) throw OnchainSendBlockedError(attempt)
    }

    /**
     * A transaction that brings [txid] into a block sooner, signed and not sent: a child that spends what it pays the
     * wallet when [isChild], else a replacement. The caller releases it or sends it with [sendBoost].
     */
    suspend fun prepareBoost(txid: Txid, satsPerVByte: ULong, isChild: Boolean): Result<PreparedOnchainSend> =
        withOnchainWallet("prepareBoost") {
            requireWalletRestoreComplete()
            runSuspendCatching {
                require(txid.isNotBlank()) { "txid is empty" }
                require(satsPerVByte > 0u) { "satsPerVByte invalid: $satsPerVByte" }
                requireNoOpenSendCandidate(txid)
                if (isChild) {
                    onchainBackend.prepareAccelerateByCpfp(txid, satsPerVByte)
                } else {
                    onchainBackend.prepareBumpFeeByRbf(txid, satsPerVByte)
                }
            }.onFailure {
                Logger.warn("Failed to prepare a boost at '$satsPerVByte': ${redacted(it)}", context = TAG)
            }
        }

    /**
     * Sends exactly [prepared], made by [prepareBoost] for [txid]. [handOn] gets its transaction id right before the
     * broadcast. A failure means that nothing was sent.
     */
    suspend fun sendBoost(
        txid: Txid,
        prepared: PreparedOnchainSend,
        handOn: suspend (Txid) -> OnchainHandedOn = { OnchainHandedOn.Nothing },
    ): Result<OnchainSendOutcome> = withOnchainWallet("sendBoost") {
        requireWalletRestoreComplete()
        runSuspendCatching {
            requireNoOpenSendCandidate(txid)
            onchainBackend.sendBoost(prepared, handOn)
        }.onSuccess {
            Logger.debug("sendBoost ${it::class.simpleName}, txid: ${it.txid}, boosted: $txid", context = TAG)
        }.onFailure {
            Logger.error("Failed to send a boost: ${redacted(it)}", context = TAG)
        }
    }

    /** What the wallet's transaction [txid] pays in fees, null when the wallet cannot tell. */
    suspend fun onchainFeePaidBy(txid: Txid): ULong? = withContext(bgDispatcher) {
        runSuspendCatching { onchainBackend.feePaidBy(txid) }.getOrNull()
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

    suspend fun estimateRoutingFees(bolt11: String): Result<ULong> = sparkRepo.estimateFeeSats(bolt11, null)

    suspend fun estimateRoutingFeesForAmount(bolt11: String, amountSats: ULong): Result<ULong> =
        sparkRepo.estimateFeeSats(bolt11, amountSats)

    /**
     * What a Max send of the amountless [bolt11] keeps below [maxSendSats] for its fees: Spark's quote for sending its
     * whole balance, or without one the routing fee for [maxSendSats] with a small buffer.
     */
    suspend fun estimateMaxSendFee(bolt11: String, maxSendSats: ULong): Result<ULong> {
        sparkRepo.maxSendReserveSats(bolt11)
            .onSuccess { return Result.success(it) }
            .onFailure { Logger.warn("Failed to price a Max Spark send", it, context = TAG) }
        val amountSats = maxSendSats.safe() - MAX_SEND_FEE_BUFFER_SATS.safe()
        return estimateRoutingFeesForAmount(bolt11, amountSats).map { it.safe() + MAX_SEND_FEE_BUFFER_SATS.safe() }
    }

    companion object {
        private const val TAG = "LightningRepo"
        private val NOTHING_TO_SEND = OnchainSendAllQuote(0uL, 0uL, leftOutInputs = 0u, leftOutSats = 0uL)
        private const val MSATS_PER_SAT = 1_000uL

        /** The default routing fee limit is 1% of the amount, this divisor, plus [DEFAULT_ROUTING_FEE_BASE_MSAT]. */
        private const val DEFAULT_ROUTING_FEE_DIVISOR = 100uL

        /** The flat 50 sats in the default routing fee limit. */
        private const val DEFAULT_ROUTING_FEE_BASE_MSAT = 50_000uL

        /** Sats a Max Lightning send keeps beyond its estimated routing fee, as routes can price slightly higher. */
        private const val MAX_SEND_FEE_BUFFER_SATS = 2uL
        private val SPARK_READY_TIMEOUT = 15.seconds

        /** How often the review of a higher fee looks whether its send can still be submitted. */
        private val REVIEW_POLL_DELAY = 500.milliseconds

        val SEND_LN_TIMEOUT = 10.seconds
    }
}

class AddressTypeInOpenPaymentError : AppError("An unconfirmed payment uses coins of this address type")
class AddressTypeChangeRunningError : AppError("Address type change already in progress")

class WalletReplacedError : AppError("The wallet was replaced while its address types were changed")

class OnchainHistoryNotCompleteError : AppError("The wallet's history is not complete yet")
class PaymentAbortedBeforeSend : AppError("Payment aborted before send")
class LnurlPayInvoiceMismatchError : AppError("The invoice did not match the requested payment. Payment cancelled.")

data class NodeEventUpdate(
    val event: NodeEvent,
    val settledReceiveInvoice: SettledReceiveInvoice? = null,
)

data class SettledReceiveInvoice(
    val bolt11: String,
)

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

/** Spark invoices hold whole sats, so an amount with a part of a sat has nowhere to go. */
class SubSatAmountUnsupportedError(amountMsats: ULong) :
    AppError("Spark can only receive whole sats, not '$amountMsats' msat")
