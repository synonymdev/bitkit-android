package to.bitkit.repositories

import android.content.Context
import androidx.datastore.dataStoreFile
import com.synonym.bitkitcore.UsdtException
import com.synonym.vssclient.VssException
import com.synonym.vssclient.VssMergeException
import com.synonym.vssclient.VssMergeHandlerException
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import to.bitkit.R
import to.bitkit.async.appScope
import to.bitkit.data.AppCacheData
import to.bitkit.data.AppDb
import to.bitkit.data.CacheStore
import to.bitkit.data.ContactPhotos
import to.bitkit.data.HwWalletRename
import to.bitkit.data.HwWalletStore
import to.bitkit.data.PaykitGivenAddress
import to.bitkit.data.SettingsStore
import to.bitkit.data.WalletConnectionRecovery
import to.bitkit.data.WatchOnlyAccountAllocationState
import to.bitkit.data.WatchOnlyAccountStore
import to.bitkit.data.WidgetsStore
import to.bitkit.data.backedUpDroppedJadeWalletIds
import to.bitkit.data.backup.BackupClientSetupTimeout
import to.bitkit.data.backup.MergedCopy
import to.bitkit.data.backup.PaykitLegacyBackupStore
import to.bitkit.data.backup.PaykitWalletBackupStore
import to.bitkit.data.backup.UsdtRecoveryBackupStore
import to.bitkit.data.backup.VssBackupClient
import to.bitkit.data.backup.VssBackupClientLdk
import to.bitkit.data.backup.VssClientCoordinator
import to.bitkit.data.backup.VssMergeConflict
import to.bitkit.data.backup.VssStoreIdProvider
import to.bitkit.data.backup.ensureSetupForUpload
import to.bitkit.data.entities.TransferEntity
import to.bitkit.data.highestIndexes
import to.bitkit.data.hwWalletNames
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.hasPendingWalletRestore
import to.bitkit.data.keychain.isWipePendingOrUnreadable
import to.bitkit.data.resetPin
import to.bitkit.di.IoDispatcher
import to.bitkit.di.json
import to.bitkit.env.Env
import to.bitkit.ext.channelId
import to.bitkit.ext.formatPlural
import to.bitkit.ext.isPubkyTemporarilyUnavailable
import to.bitkit.ext.nowMillis
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.ActiveOnchainAttemptBackup
import to.bitkit.models.ActivityBackupV1
import to.bitkit.models.BackupCategory
import to.bitkit.models.BackupItemStatus
import to.bitkit.models.BlocktankBackupV1
import to.bitkit.models.MetadataBackupV1
import to.bitkit.models.PaykitLegacyBackup
import to.bitkit.models.PaykitLegacyRecords
import to.bitkit.models.PaykitPaymentStateBackup
import to.bitkit.models.PaykitWalletBackup
import to.bitkit.models.SettingsBackupV1
import to.bitkit.models.SparkExitBackupV1
import to.bitkit.models.SparkExitEarlierAddressBackupV1
import to.bitkit.models.Toast
import to.bitkit.models.TransferType
import to.bitkit.models.WalletBackupV1
import to.bitkit.models.WalletScope
import to.bitkit.models.WidgetsBackupV1
import to.bitkit.models.decodeBackup
import to.bitkit.models.decodeSettingsBackup
import to.bitkit.models.mergedWith
import to.bitkit.models.tagRowIds
import to.bitkit.models.toLdkNetwork
import to.bitkit.services.CoreService
import to.bitkit.services.LightningService
import to.bitkit.services.SparkError
import to.bitkit.services.paykit.PaykitBackedUpRecords
import to.bitkit.services.paykit.PaykitStoreBackupDeferred
import to.bitkit.services.paykit.PaykitStoreBackups
import to.bitkit.services.paykit.PaykitStoreNotBackedUp
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.ui.utils.PAYKIT_BACKUP_TOAST
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import to.bitkit.utils.NetworkValidationHelper
import to.bitkit.utils.jsonLogOf
import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime

/**
 * Manages backup & restore of wallet metadata to a remote VSS server.
 *
 * **Backup State Machine:**
 * ```
 *  Idle State:          running=false, synced≥required
 *       ↓ (data changes → markBackupRequired())
 *   Pending State:       running=false, synced<required
 *       ↓ (scheduleBackup())
 *   Running State:       running=true,  synced<required
 *       ↓ (triggerBackup() succeeds)
 *   Idle State:          running=false, synced≥required
 * ```
 */
@OptIn(ExperimentalTime::class)
@Singleton
class BackupRepo @Inject constructor(
    @ApplicationContext private val context: Context,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val cacheStore: CacheStore,
    private val vssBackupClient: VssBackupClient,
    private val vssBackupClientLdk: VssBackupClientLdk,
    private val settingsStore: SettingsStore,
    private val widgetsStore: WidgetsStore,
    private val watchOnlyAccountStore: WatchOnlyAccountStore,
    private val watchOnlyAccountRepo: WatchOnlyAccountRepo,
    private val hwWalletStore: HwWalletStore,
    private val blocktankRepo: BlocktankRepo,
    private val activityRepo: ActivityRepo,
    private val coreService: CoreService,
    private val pubkyRepo: PubkyRepo,
    private val usdtRepo: Provider<UsdtRepo>,
    private val keychain: Keychain,
    private val onchainSendAttemptStore: OnchainSendAttemptStore,
    private val privatePaykitAddressReservationRepo: Provider<PrivatePaykitAddressReservationRepo>,
    private val paykitLegacyBackupStore: PaykitLegacyBackupStore,
    private val paykitWalletBackupStore: PaykitWalletBackupStore,
    private val paykitBackedUpRecords: PaykitBackedUpRecords,
    private val paykitStoreBackups: PaykitStoreBackups,
    private val paykitWalletService: Provider<PaykitWalletService>,
    private val lightningRepo: Provider<LightningRepo>,
    private val sparkRepo: SparkRepo,
    private val vssStoreIdProvider: VssStoreIdProvider,
    private val preActivityMetadataRepo: PreActivityMetadataRepo,
    private val lightningService: LightningService,
    private val clock: Clock,
    private val db: AppDb,
    private val contactPhotos: ContactPhotos,
    private val connectionRecovery: WalletConnectionRecovery,
    private val vssClients: VssClientCoordinator,
    private val walletRepo: Provider<WalletRepo>,
) {
    private val walletBackupMutex = Mutex()
    private val usdtBackupMutex = Mutex()

    @Volatile
    private var receiveAddressJob: Job? = null
    private val receiveAddressMutex = Mutex()

    /** Imports of another device's address reservations under way, which a new receive address waits for. */
    private val reservationImports = MutableStateFlow<Set<Any>>(emptySet())

    /** This observation's startup import, so a stale one never ends a newer session's. */
    private val startupImport = AtomicReference<Any?>(null)
    private val usdtRecoveryBackup = UsdtRecoveryBackupStore(vssBackupClient)
    private val scope = appScope(ioDispatcher, TAG)

    private val lifecycleLock = Any()
    private val resetMutex = Mutex()
    private var generation = 0L
    private var resetting = false

    // Reset owns all pending work; stopping observation only cancels its child scope.
    // Retiring observation parents remain attached until their cancellation cleanup finishes.
    private var pendingScope = newBackupScope(scope)
    private var observation: Observation? = null
    private var observationController: CoroutineScope? = null
    private var nativeGeneration: Long? = null
    private val retiringObservations = mutableSetOf<Job>()
    private val backupJobs = mutableMapOf<BackupCategory, PendingBackup>()
    private val explicitBackups = mutableMapOf<BackupCategory, Long>()
    private val categoryMutexes = BackupCategory.entries.associateWith { Mutex() }

    private class ActivityUploadCache {
        var ownerGeneration: Long? = null
        var digest: ByteArray? = null
    }

    // ACTIVITY's category mutex serializes uploads. Swapping the cache detaches any outstanding ACK.
    @Volatile
    private var activityUploadCache = ActivityUploadCache()

    private val runningBackups = ConcurrentHashMap.newKeySet<BackupCategory>() // Tracks active jobs since app start
    private val failedBackupRequired = ConcurrentHashMap<BackupCategory, Long>()
    private val pendingRequiredMarks = mutableMapOf<RequiredBackupKey, Long>()
    private var requiredMarkVersion = 0L
    private val temporaryFailureRetries = ConcurrentHashMap<BackupCategory, Int>()
    private val temporaryFailureSince = ConcurrentHashMap<BackupCategory, Long>()
    private var lastNotificationTime = 0L

    private class BackupOwner(val generation: Long, val native: VssClientCoordinator.Owner)

    private data class RequiredBackupKey(
        val generation: Long,
        val nativeGeneration: Long,
        val category: BackupCategory,
    ) {
        fun belongsTo(owner: BackupOwner) =
            generation == owner.generation && nativeGeneration == owner.native.generation
    }

    private class PendingBackup(val owner: BackupOwner, val job: Job) {
        var admitted = false
    }

    private class Observation(val scope: CoroutineScope, val generation: BackupOwner) {
        val ready = CompletableDeferred<Unit>()
    }

    private fun newBackupScope(parent: CoroutineScope) =
        CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))

    /** Spark's current connection was backed up once ready, so a restart of the observers doesn't upload it again. */
    @Volatile
    private var hasBackedUpSparkConnection = false

    /** The last Spark exit-state generation marked for backup; it outlives the observers, so a gap is caught up. */
    @Volatile
    private var markedSparkExitGeneration = 0L

    /** The last change of the Paykit store marked for backup, kept as [markedSparkExitGeneration] is. */
    @Volatile
    private var markedPaykitStoreChange = 0L

    /** The contacts' photos were looked for since the app started, so a restart of the observers doesn't repeat it. */
    @Volatile
    private var hasCheckedContactPhotos = false

    private val _isRestoring = MutableStateFlow(false)
    val isRestoring: StateFlow<Boolean> = _isRestoring.asStateFlow()

    private val _isWiping = MutableStateFlow(false)
    val isWiping: StateFlow<Boolean> = _isWiping.asStateFlow()

    private val restorePendingUntil = MutableStateFlow(0L)

    /**
     * Whether a restore is announced and its backup not applied yet, as [isRestoreInProgress], as it changes; a gate
     * that lapses by its timeout ends it then, too.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val restoreInProgress: Flow<Boolean> = combine(_isRestoring, restorePendingUntil, ::Pair)
        .transformLatest { (isRestoring, pendingUntil) ->
            val remainingMillis = pendingUntil - currentTimeMillis()
            emit(isRestoring || remainingMillis > 0)
            if (!isRestoring && remainingMillis > 0) {
                delay(remainingMillis)
                emit(false)
            }
        }
        .distinctUntilChanged()

    suspend fun reset() = withContext(ioDispatcher) {
        resetMutex.withLock {
            val pending = synchronized(lifecycleLock) {
                resetting = true
                activityUploadCache = ActivityUploadCache()
                observation = null
                observationController = null
                pendingScope.coroutineContext[Job]
            }
            withContext(NonCancellable) {
                try {
                    pending?.cancel()
                    pending?.join()
                    val requiredOwner = synchronized(lifecycleLock) {
                        pendingRequiredMarks.keys.firstOrNull {
                            it.generation == generation && it.nativeGeneration == nativeGeneration
                        }
                    }
                    if (requiredOwner != null) {
                        val native = vssClients.captureOwner()
                        if (native.generation == requiredOwner.nativeGeneration) {
                            flushRequiredMarks(BackupOwner(requiredOwner.generation, native))
                        }
                    }
                    synchronized(lifecycleLock) {
                        if (pendingRequiredMarks.keys.any {
                                it.generation == generation && it.nativeGeneration == nativeGeneration
                            }
                        ) {
                            throw BackupStatusWritePending()
                        }
                        generation += 1
                    }
                    synchronized(lifecycleLock) {
                        backupJobs.clear()
                        explicitBackups.clear()
                        failedBackupRequired.clear()
                        temporaryFailureRetries.clear()
                        temporaryFailureSince.clear()
                    }
                } finally {
                    synchronized(lifecycleLock) {
                        pendingScope = newBackupScope(scope)
                        resetting = false
                    }
                }
            }
        }
    }

    fun setWiping(isWiping: Boolean) {
        _isWiping.update { isWiping }
        if (isWiping) {
            hasBackedUpSparkConnection = false
            hasCheckedContactPhotos = false
            cancelMerge()
        }
    }

    /**
     * Holds ordinary uploads from the moment a restore is announced, closing the window between the
     * restore flow starting and [performFullRestoreFromLatestBackup] raising [_isRestoring]: the node
     * starts and syncs while the backup is still being read, and the resulting activity upload would
     * replace the stored envelope with the fresh wallet's state before it is read.
     *
     * The gate cannot suppress uploads indefinitely: it expires after [RESTORE_PENDING_TIMEOUT_MS], it is
     * held in memory only so a process death clears it, and it never blocks an explicit
     * [triggerBackup], including the migration rewrite a restore ends with.
     */
    fun setRestorePending(isPending: Boolean) {
        restorePendingUntil.update { if (isPending) currentTimeMillis() + RESTORE_PENDING_TIMEOUT_MS else 0L }
        Logger.debug("Set restore pending to '$isPending'", context = TAG)
    }

    /** A restore was announced and its backup is not applied yet. */
    fun isRestoreInProgress(): Boolean = _isRestoring.value || isRestorePending()

    suspend fun hasPendingWalletRestore(): Boolean = withContext(ioDispatcher) {
        keychain.hasPendingWalletRestore()
    }

    private fun currentTimeMillis(): Long = nowMillis(clock)
    private fun isRestorePending(): Boolean = currentTimeMillis() < restorePendingUntil.value
    private fun isUsdtRestorePending(): Boolean = keychain.exists(Keychain.Key.USDT_PENDING_BACKUP_RESTORE.name)
    private fun shouldSkipBackup(
        category: BackupCategory? = null,
    ): Boolean = if (category == BackupCategory.USDT_RECOVERY) {
        _isWiping.value || keychain.isWipePendingOrUnreadable() || isUsdtRestorePending()
    } else {
        _isRestoring.value || _isWiping.value || isRestorePending() || keychain.isWipePendingOrUnreadable() ||
            ((category == null || category == BackupCategory.WALLET) && isUsdtRestorePending())
    }
    private fun BackupItemStatus.shouldBackup(category: BackupCategory) =
        category.isUploaded &&
            this.isRequired &&
            !this.running &&
            !shouldSkipBackup(category) &&
            failedBackupRequired[category] != this.required

    fun startObservingBackups() {
        val startup = synchronized(lifecycleLock) {
            if (observationController != null || resetting || _isWiping.value) return
            val previous = retiringObservations.toList()
            val controller = newBackupScope(pendingScope)
            observationController = controller
            val parent = checkNotNull(controller.coroutineContext[Job])
            retiringObservations.add(parent)
            parent.invokeOnCompletion { synchronized(lifecycleLock) { retiringObservations.remove(parent) } }
            controller.launch(start = CoroutineStart.LAZY) {
                combine(vssClients.owners, isWiping) { native, wiping -> native.takeUnless { wiping } }
                    .collectLatest { native ->
                        if (native == null) return@collectLatest
                        try {
                            vssClients.withWallet(native) {
                                supervisorScope {
                                    val original = synchronized(lifecycleLock) { BackupOwner(generation, native) }
                                    adoptOwner(original)
                                    val owner = Observation(this, original)
                                    synchronized(lifecycleLock) {
                                        if (observationController !== controller) {
                                            throw CancellationException(
                                                "Backup observation stopped"
                                            )
                                        }
                                        observation = owner
                                    }
                                    try {
                                        // Record consumed changes during ordinary stop cleanup, before uploads resume.
                                        startDataStoreListeners(owner)
                                        previous.joinAll()
                                        currentCoroutineContext().ensureActive()
                                        flushRequiredMarks(original)
                                        currentCoroutineContext().ensureActive()
                                        owner.ready.complete(Unit)
                                        startObservation(owner)
                                        // Keep every listener and its non-cancellable tail inside the native drain.
                                        awaitCancellation()
                                    } finally {
                                        synchronized(lifecycleLock) {
                                            if (observation === owner) observation = null
                                        }
                                        endStartupImport(owner)
                                    }
                                }
                            }
                        } catch (_: CancellationException) {
                            currentCoroutineContext().ensureActive()
                            // Native retirement cancels only this generation; the controller awaits reopening.
                        }
                    }
            }
        }
        startup.start()
    }

    private fun adoptOwner(owner: BackupOwner) = synchronized(lifecycleLock) {
        check(generation == owner.generation && !resetting)
        if (nativeGeneration != owner.native.generation) {
            // Admission guarantees the previous owner's native work and local tails have drained.
            nativeGeneration = owner.native.generation
            explicitBackups.entries.removeAll { it.value != owner.native.generation }
            failedBackupRequired.clear()
            temporaryFailureRetries.clear()
            temporaryFailureSince.clear()
        }
    }

    private fun ownsState(owner: BackupOwner) =
        generation == owner.generation && nativeGeneration == owner.native.generation

    private fun startObservation(owner: Observation) {
        Logger.debug("Start observing backup statuses and data store changes", context = TAG)
        // Receive waits for the startup read of the other device's wallet copy, which can hold reservations.
        val session: Any = owner
        reservationImports.update { it + session }
        val stale = startupImport.getAndSet(session)
        if (stale != null) reservationImports.update { it - stale }

        // Takes on the types of an earlier merge that the app's screen closed on before the running node had them.
        startReceiveAddressJob()
        owner.scope.launch {
            vssBackupClient.setupWithRetry {
                onSuccess = { attempt ->
                    Logger.debug("VSS client setup succeeded on attempt $attempt", context = TAG)
                }
                onRetry = { attempt, maxAttempts, delayMs ->
                    Logger.debug(
                        "VSS client setup deferred, retrying in ${delayMs}ms (attempt $attempt/$maxAttempts)",
                        context = TAG,
                    )
                }
                onExhausted = { maxAttempts ->
                    Logger.warn("VSS client setup failed after $maxAttempts attempts", context = TAG)
                }
            }.onFailure {
                endStartupImport(session)
            }.onSuccess {
                currentCoroutineContext().ensureActive()
                if (!_isWiping.value && startupImport.get() === session) {
                    owner.scope.launch {
                        mergeStoredCopiesWithRetry(owner.generation, session)
                        checkContactPhotos(owner.generation)
                    }
                } else {
                    endStartupImport(session)
                }
                vssBackupClientLdk.setup()
            }
        }

        owner.scope.launch {
            BackupCategory.entries.forEach { category ->
                updateBackupStatus(category, owner.generation) { status ->
                    if (status.running && category !in runningBackups && backupJobs[category]?.admitted != true) {
                        Logger.debug("Clearing stale running flag for: '$category'", context = TAG)
                        status.copy(running = false)
                    } else {
                        status
                    }
                }
            }
        }

        startBackupStatusObservers(owner)
        startPeriodicBackupFailureCheck(owner)
    }

    fun stopObservingBackups() {
        val parent = synchronized(lifecycleLock) {
            observationController?.coroutineContext?.get(Job).also {
                observationController = null
                observation = null
            }
        }
        parent?.cancel()
        cancelMerge()
        Logger.debug("Stopped observing backup statuses and data store changes", context = TAG)
    }

    private fun startBackupStatusObservers(owner: Observation) {
        // Observe backup status changes for each category
        BackupCategory.entries.forEach { category ->
            owner.scope.launch {
                val statuses = cacheStore.backupStatuses
                    .map { statuses -> statuses[category] ?: BackupItemStatus() }
                    .distinctUntilChanged { old, new ->
                        old.synced == new.synced &&
                            old.required == new.required &&
                            old.running == new.running
                    }
                val resumableStatuses = if (category == BackupCategory.SPARK_EXIT) {
                    statuses.combine(restoreInProgress) { status, _ -> status }
                } else {
                    statuses
                }
                resumableStatuses.collect { status ->
                    if (status.shouldBackup(category)) {
                        scheduleBackup(category, owner)
                    }
                }
            }
        }
    }

    private fun startDataStoreListeners(owner: Observation) {
        owner.scope.launch {
            settingsStore.data
                .distinctUntilChanged()
                .drop(1)
                .collect {
                    if (shouldSkipBackup()) return@collect
                    markBackupRequired(owner, BackupCategory.SETTINGS)
                }
        }

        owner.scope.launch {
            widgetsStore.data
                .distinctUntilChanged()
                .drop(1)
                .collect {
                    if (shouldSkipBackup()) return@collect
                    markBackupRequired(owner, BackupCategory.WIDGETS)
                }
        }

        // WALLET - Observe transfers
        owner.scope.launch {
            db.transferDao().observeAll()
                .distinctUntilChanged()
                .drop(1)
                .collect {
                    if (shouldSkipBackup()) return@collect
                    markBackupRequired(owner, BackupCategory.WALLET)
                }
        }

        owner.scope.launch {
            watchOnlyAccountStore.data
                .distinctUntilChanged()
                .drop(1)
                .collect {
                    if (shouldSkipBackup()) return@collect
                    markBackupRequired(owner, BackupCategory.WALLET)
                }
        }

        // METADATA - Observe the CacheStore fields the backup carries
        owner.scope.launch {
            cacheStore.data
                .map { it.withoutDeviceOnlyFields() }
                .distinctUntilChanged()
                .drop(1)
                .collect {
                    if (shouldSkipBackup()) return@collect
                    markBackupRequired(owner, BackupCategory.METADATA)
                }
        }

        // METADATA - Observe pre-activity metadata changes
        owner.scope.launch {
            preActivityMetadataRepo.preActivityMetadataChanged
                .drop(1)
                .collect {
                    if (shouldSkipBackup()) return@collect
                    markBackupRequired(owner, BackupCategory.METADATA)
                }
        }

        // METADATA - Observe hardware wallet names only: the store is also rewritten by every connect,
        // and reconnect traffic must not re-upload the whole metadata envelope.
        owner.scope.launch {
            hwWalletStore.data
                .map { it.hwWalletNames() to it.backedUpDroppedJadeWalletIds() }
                .distinctUntilChanged()
                .drop(1)
                .collect {
                    if (shouldSkipBackup()) return@collect
                    markBackupRequired(owner, BackupCategory.METADATA)
                }
        }

        observeBackupChanges(owner, pubkyRepo.backupStateVersion, BackupCategory.METADATA)
        observeBackupChanges(owner, onchainSendAttemptStore.backupStateVersion, BackupCategory.WALLET)

        observeBackupChanges(
            owner,
            usdtRepo.get().state.map { it.transfers }.distinctUntilChanged(),
            BackupCategory.USDT_RECOVERY,
        )
        observeBackupChanges(
            owner,
            usdtRepo.get().state.map { it.transfers }.distinctUntilChanged(),
            BackupCategory.WALLET,
        )
        observeBackupChanges(
            owner,
            privatePaykitAddressReservationRepo.get().backupStateVersion,
            BackupCategory.WALLET,
        )

        // ACTIVITY - Observe activity changes
        observeBackupChanges(owner, activityRepo.activitiesChanged, BackupCategory.ACTIVITY)
        // Hardware tags are carried by the metadata backup. Observe the narrower tag signal so ordinary
        // payment and sync traffic does not re-upload the whole metadata envelope.
        observeBackupChanges(owner, activityRepo.activityTagsChanged, BackupCategory.METADATA)
        observeBackupChanges(owner, SparkExitEarlierAddressStore.writes, BackupCategory.METADATA)

        // Replay unrecorded Spark changes when the admitted observation or restore gate reopens.
        owner.scope.launch {
            combine(
                sparkRepo.state,
                sparkRepo.exitStateGeneration,
                restoreInProgress
            ) { state, generation, _ ->
                state to generation
            }.collect { (state, generation) ->
                val ready = state.isReady && state.hasSynced
                if (!ready) hasBackedUpSparkConnection = false
                val connectionNeedsBackup = ready && !hasBackedUpSparkConnection
                if ((!connectionNeedsBackup && generation <= markedSparkExitGeneration) || shouldSkipBackup()) {
                    return@collect
                }
                runSuspendCatching { updateBackupRequired(BackupCategory.SPARK_EXIT, owner.generation) }
                    .onSuccess {
                        if (!it) return@onSuccess
                        hasBackedUpSparkConnection = ready
                        markedSparkExitGeneration = maxOf(markedSparkExitGeneration, generation)
                    }
                    .onFailure { Logger.error("Failed to mark Spark exit backup required", it, context = TAG) }
            }
        }

        // Paykit's store changes while the app reads its feed in the background too, so what changed while nothing was
        // observed is replayed.
        owner.scope.launch {
            combine(paykitStoreBackups.changes, restoreInProgress) { change, _ -> change }.collect { change ->
                if (change <= markedPaykitStoreChange || shouldSkipBackup()) return@collect
                runSuspendCatching { updateBackupRequired(BackupCategory.PAYKIT_STORE, owner.generation) }
                    .onSuccess { if (it) markedPaykitStoreChange = change }
                    .onFailure { Logger.error("Failed to mark Paykit store backup required", it, context = TAG) }
            }
        }

        // LIGHTNING_CONNECTIONS - Only display sync timestamp, ldk-node manages its own backups
        @OptIn(FlowPreview::class)
        owner.scope.launch {
            lightningService.syncStatusChanged
                .debounce(SYNC_STATUS_DEBOUNCE)
                .collect {
                    val lastSync = lightningService.status?.latestLightningWalletSyncTimestamp?.toLong()
                        ?.let { it * 1000 } // Convert seconds to millis
                        ?: return@collect
                    if (shouldSkipBackup()) return@collect
                    updateBackupStatus(BackupCategory.LIGHTNING_CONNECTIONS, owner.generation) {
                        it.copy(required = lastSync, synced = lastSync, running = false)
                    }
                }
        }
    }

    private fun observeBackupChanges(owner: Observation, flow: Flow<*>, category: BackupCategory): Job =
        owner.scope.launch {
            flow.drop(1).collect {
                if (shouldSkipBackup(category)) return@collect
                markBackupRequired(owner, category)
            }
        }

    private fun startPeriodicBackupFailureCheck(owner: Observation) {
        owner.scope.launch {
            while (currentCoroutineContext().isActive) {
                delay(BACKUP_CHECK_INTERVAL)
                flushRequiredMarks(owner.generation)
                checkForFailedBackups(owner)
            }
        }
    }

    /**
     * Marks the wallet backup as due for a change of Paykit's records. Paykit reads its feed without the node, which
     * the observers wait for, and the app can be closed before that runs.
     */
    suspend fun markPaykitRecordsChanged() {
        // A restore notes the wallet as backed up once it ends.
        restoreInProgress.first { !it }
        val native = vssClients.owners.value ?: return
        val owner = synchronized(lifecycleLock) { BackupOwner(generation, native) }
        // No observer may have taken the wallet on yet. The next one makes up for a write that fails here.
        retainRequiredMark(owner, BackupCategory.WALLET) {
            generation == owner.generation && !resetting && !_isWiping.value
        }
    }

    private suspend fun markBackupRequired(owner: Observation, category: BackupCategory) =
        retainRequiredMark(owner.generation, category)

    private suspend fun retainRequiredMark(
        owner: BackupOwner,
        category: BackupCategory,
        isCurrent: () -> Boolean = { ownsState(owner) },
    ) {
        val key = RequiredBackupKey(owner.generation, owner.native.generation, category)
        val version = synchronized(lifecycleLock) {
            if (!isCurrent()) return
            requiredMarkVersion += 1
            requiredMarkVersion.also { pendingRequiredMarks[key] = it }
        }
        writeRequiredMark(key, version, owner, isCurrent)
    }

    private suspend fun flushRequiredMarks(owner: BackupOwner) {
        val pending = synchronized(lifecycleLock) {
            pendingRequiredMarks.filterKeys { it.belongsTo(owner) }
        }
        pending.forEach { (key, version) ->
            currentCoroutineContext().ensureActive()
            writeRequiredMark(key, version, owner)
        }
    }

    private suspend fun writeRequiredMark(
        key: RequiredBackupKey,
        version: Long,
        owner: BackupOwner,
        isCurrent: () -> Boolean = { ownsState(owner) },
    ) = withContext(NonCancellable) {
        runSuspendCatching {
            if (updateBackupRequired(key.category, owner, isCurrent)) {
                synchronized(lifecycleLock) {
                    if (pendingRequiredMarks[key] == version) pendingRequiredMarks.remove(key)
                }
            }
        }.onFailure { Logger.error("Failed to retain backup required for '${key.category}'", it, context = TAG) }
    }

    private suspend fun markBackupRequired(category: BackupCategory, expectedGeneration: BackupOwner) =
        withContext(NonCancellable) {
            // A consumed change must remain pending even if observation stops before the cache write.
            updateBackupRequired(category, expectedGeneration)
        }

    private suspend fun updateBackupRequired(
        category: BackupCategory,
        expectedGeneration: BackupOwner,
        isCurrent: () -> Boolean = { ownsState(expectedGeneration) },
    ): Boolean {
        val updated = updateBackupStatus(category, expectedGeneration, isCurrent) {
            failedBackupRequired -= category
            it.copy(required = maxOf(currentTimeMillis(), it.required + 1, it.synced + 1))
        }
        if (updated) Logger.verbose("Marked backup required for: '$category'", context = TAG)
        return updated
    }

    private suspend fun updateBackupStatus(
        category: BackupCategory,
        expectedGeneration: BackupOwner,
        isCurrent: () -> Boolean = { ownsState(expectedGeneration) },
        transform: (BackupItemStatus) -> BackupItemStatus,
    ): Boolean {
        var updated = false
        cacheStore.update { data ->
            synchronized(lifecycleLock) {
                // Reset drains admitted writers before advancing the generation or clearing clients.
                updated = isCurrent()
                if (!updated) return@update data
                val status = data.backupStatuses[category] ?: BackupItemStatus()
                data.copy(backupStatuses = data.backupStatuses + (category to transform(status)))
            }
        }
        return updated
    }

    private fun scheduleBackup(
        category: BackupCategory,
        owner: Observation? = null,
        requestedGeneration: BackupOwner? = null,
    ) {
        val expectedGeneration = owner?.generation ?: requestedGeneration ?: return
        val job = synchronized(lifecycleLock) {
            if (expectedGeneration.native.generation != vssClients.owners.value?.generation ||
                resetting || _isWiping.value || (owner != null && observation !== owner) ||
                (requestedGeneration != null && requestedGeneration.generation != generation)
            ) {
                return
            }
            if (owner == null) explicitBackups[category] = expectedGeneration.native.generation
            val existing = backupJobs[category]
            if (existing?.owner?.native?.generation == expectedGeneration.native.generation &&
                !existing.job.isCompleted && !existing.job.isCancelled
            ) {
                return
            }
            val jobScope = owner?.scope ?: pendingScope
            jobScope.launch(start = CoroutineStart.LAZY) {
                val scheduledJob = currentCoroutineContext()[Job]
                vssClients.withWallet(expectedGeneration.native) {
                    adoptOwner(expectedGeneration)
                    if (owner == null) {
                        synchronized(
                            lifecycleLock
                        ) { explicitBackups[category] = expectedGeneration.native.generation }
                    }
                    try {
                        synchronized(lifecycleLock) {
                            backupJobs[category]?.takeIf { it.job === scheduledJob }?.admitted = true
                        }
                        updateBackupStatus(category, expectedGeneration) { it.copy(running = true) }
                        owner?.ready?.await()
                        // Coalescing pending work must not delay an explicit recovery acknowledgement.
                        val debounce = if (category == BackupCategory.SPARK_EXIT) {
                            SPARK_EXIT_BACKUP_DEBOUNCE
                        } else {
                            BACKUP_DEBOUNCE
                        }
                        delay(debounce)
                        // It reads the whole store from the wallet, which can as well come after the payment. Not
                        // under the lock, as the last backup before a sign-out needs that soon.
                        if (category == BackupCategory.PAYKIT_STORE) paykitWalletService.get().awaitAutomaticPayment()
                        categoryMutexes.getValue(category).withLock {
                            runningBackups += category
                            try {
                                updateBackupStatus(category, expectedGeneration) { it.copy(running = true) }
                                val status = cacheStore.backupStatuses.first()[category] ?: BackupItemStatus()
                                if (status.isRequired && !shouldSkipBackup(category) &&
                                    failedBackupRequired[category] != status.required
                                ) {
                                    if (performBackup(category, expectedGeneration).getOrNull() == false) {
                                        finishUnchangedActivity(expectedGeneration, scheduledJob)
                                    }
                                }
                            } finally {
                                finishBackup(category, expectedGeneration)
                            }
                        }
                    } finally {
                        synchronized(lifecycleLock) {
                            if (backupJobs[category]?.job === scheduledJob) backupJobs.remove(category)
                        }
                        withContext(NonCancellable) {
                            updateBackupStatus(category, expectedGeneration) {
                                it.copy(running = category in runningBackups || backupJobs[category]?.admitted == true)
                            }
                            schedulePendingBackup(category, expectedGeneration, owner)
                        }
                    }
                }
            }.also { backupJobs[category] = PendingBackup(expectedGeneration, it) }
        }
        job.invokeOnCompletion { resumeUnstartedBackup(category, expectedGeneration, job) }
        job.start()
    }

    private fun resumeUnstartedBackup(category: BackupCategory, original: BackupOwner, completed: Job) {
        val followup = synchronized(lifecycleLock) {
            // Entered jobs remove their reservation before their normal pending handoff.
            if (backupJobs[category]?.job !== completed) return
            backupJobs.remove(category)
            if (resetting || _isWiping.value || !ownsState(original) ||
                vssClients.owners.value?.generation != original.native.generation ||
                explicitBackups[category] != original.native.generation
            ) {
                return
            }
            pendingScope.launch(start = CoroutineStart.LAZY) {
                vssClients.withWallet(original.native) {
                    schedulePendingBackup(category, original)
                }
            }
        }
        followup.start()
    }

    private suspend fun finishUnchangedActivity(owner: BackupOwner, job: Job?) = withContext(NonCancellable) {
        val category = BackupCategory.ACTIVITY
        // The skip has been published. Retire its reservation atomically with checking for a joined full request.
        val force = synchronized(lifecycleLock) {
            if (backupJobs[category]?.job === job) backupJobs.remove(category)
            explicitBackups[category] == owner.native.generation
        }
        if (force) {
            updateBackupStatus(category, owner) {
                explicitBackups[category] = owner.native.generation
                if (it.isRequired) it else it.copy(required = maxOf(currentTimeMillis(), it.synced + 1))
            }
        }
    }

    private suspend fun schedulePendingBackup(
        category: BackupCategory,
        expectedGeneration: BackupOwner,
        previousOwner: Observation? = null,
    ) {
        var status = BackupItemStatus()
        updateBackupStatus(category, expectedGeneration) {
            status = it
            if (!it.isRequired) explicitBackups -= category
            it
        }
        val nextOwner = synchronized(lifecycleLock) {
            if (resetting || !ownsState(expectedGeneration)) return
            if (!status.shouldBackup(category)) return
            if (category in explicitBackups) {
                null
            } else {
                val owner = observation?.takeIf { previousOwner == null || previousOwner === it } ?: return
                if (!owner.scope.isActive) return
                owner
            }
        }
        scheduleBackup(category, nextOwner, expectedGeneration)
    }

    private suspend fun finishBackup(category: BackupCategory, expectedGeneration: BackupOwner) = withContext(
        NonCancellable
    ) {
        try {
            updateBackupStatus(category, expectedGeneration) { it.copy(running = false) }
        } finally {
            runningBackups -= category
        }
    }

    private fun checkForFailedBackups(owner: Observation) {
        val currentTime = currentTimeMillis()

        // find if there are any backup categories that have been failing for more than 30 minutes
        owner.scope.launch {
            val backupStatuses = cacheStore.backupStatuses.first()
            val failedBackups = BackupCategory.entries.filter { it.isUploaded }.filter { category ->
                // It waits for the first read of its feed, which never comes without a Paykit app.
                if (category == BackupCategory.PAYKIT_STORE && !paykitStoreBackups.isReady.value) return@filter false
                val status = backupStatuses[category] ?: BackupItemStatus()

                val pendingSince = temporaryFailureSince[category]?.coerceAtMost(status.required) ?: status.required
                val isPendingAndOverdue = status.isRequired &&
                    currentTime - pendingSince > FAILED_BACKUP_CHECK_TIME
                return@filter isPendingAndOverdue
            }

            if (failedBackups.isNotEmpty()) {
                val isPaykitOnly = failedBackups.all { it == BackupCategory.PAYKIT_STORE }
                showBackupFailureNotification(isPaykitOnly, currentTime)
            }
        }
    }

    private suspend fun showBackupFailureNotification(isPaykitOnly: Boolean, currentTime: Long) {
        // Throttle notifications to avoid spam
        if (currentTime - lastNotificationTime < FAILED_BACKUP_NOTIFICATION_INTERVAL) return

        // Another phone can have taken over since the check.
        if (isPaykitOnly && !paykitStoreBackups.isReady.value) return

        lastNotificationTime = currentTime

        ToastEventBus.send(
            type = Toast.ToastType.ERROR,
            title = context.getString(R.string.settings__backup__failed_title),
            description = context.getString(R.string.settings__backup__failed_message).formatPlural(
                mapOf("interval" to (BACKUP_CHECK_INTERVAL / MINUTE_IN_MS))
            ),
            testTag = PAYKIT_BACKUP_TOAST.takeIf { isPaykitOnly },
        )
    }

    suspend fun triggerBackup(category: BackupCategory): Result<Unit> = performExplicitBackup(category)

    private suspend fun performExplicitBackup(
        category: BackupCategory,
        usdtSnapshot: String? = null,
    ): Result<Unit> = if (!category.isUploaded) {
        Result.failure(IllegalArgumentException("'$category' is no longer backed up"))
    } else {
        withBackupOperation { expectedGeneration ->
            var reservedRequired: Long? = null
            if (usdtSnapshot != null) {
                withContext(NonCancellable) {
                    updateBackupStatus(category, expectedGeneration) {
                        val required = maxOf(currentTimeMillis(), it.required + 1, it.synced + 1)
                        reservedRequired = required
                        it.copy(required = required)
                    }
                }
            }
            categoryMutexes.getValue(category).withLock {
                if (synchronized(lifecycleLock) { resetting || !ownsState(expectedGeneration) }) {
                    return@withLock Result.failure(UsdtException.BackupUnavailable())
                }
                runningBackups += category
                try {
                    performBackup(
                        category,
                        expectedGeneration,
                        usdtSnapshot,
                        explicitAttempt = true,
                        reservedRequired = reservedRequired,
                    ).map { }
                } finally {
                    finishBackup(category, expectedGeneration)
                    withContext(NonCancellable) {
                        schedulePendingBackup(category, expectedGeneration)
                    }
                }
            }
        }
    }

    private suspend fun performBackup(
        category: BackupCategory,
        expectedGeneration: BackupOwner,
        usdtSnapshot: String? = null,
        explicitAttempt: Boolean = false,
        reservedRequired: Long? = null,
    ): Result<Boolean> =
        if (category == BackupCategory.WALLET || category == BackupCategory.METADATA) {
            walletBackupMutex.withLock {
                performSerializedBackup(category, expectedGeneration, usdtSnapshot, explicitAttempt, reservedRequired)
            }
        } else {
            performSerializedBackup(category, expectedGeneration, usdtSnapshot, explicitAttempt, reservedRequired)
        }

    private suspend fun performSerializedBackup(
        category: BackupCategory,
        expectedGeneration: BackupOwner,
        usdtSnapshot: String?,
        explicitAttempt: Boolean,
        reservedRequired: Long?,
    ): Result<Boolean> {
        Logger.debug("Backup starting for: '$category'", context = TAG)
        var backupRequired = reservedRequired ?: currentTimeMillis()
        updateBackupStatus(category, expectedGeneration) {
            if (reservedRequired == null) {
                val required = if (explicitAttempt) it.required + 1 else it.required
                backupRequired = maxOf(backupRequired, required, it.synced + 1)
            }
            if ((failedBackupRequired[category] ?: 0) <= backupRequired) failedBackupRequired -= category
            it.copy(running = true, required = maxOf(it.required, backupRequired))
        }
        if (synchronized(lifecycleLock) { resetting || !ownsState(expectedGeneration) }) {
            return Result.failure(UsdtException.BackupUnavailable())
        }
        val upload = when (category) {
            BackupCategory.WALLET -> uploadWalletBackup(expectedGeneration).map { true }
            BackupCategory.USDT_RECOVERY -> uploadUsdtRecoveryBackup(usdtSnapshot).map { true }
            BackupCategory.SPARK_EXIT -> uploadSparkExitBackup().map { true }
            BackupCategory.PAYKIT_STORE -> runSuspendCatching {
                paykitStoreBackups.upload()
                true
            }
            BackupCategory.ACTIVITY -> uploadActivityBackup(expectedGeneration, explicitAttempt)
            BackupCategory.METADATA -> runSuspendCatching {
                val payload = getMetadataBackupPayload()
                vssBackupClient.ensureSetupForUpload()
                putMetadataBackup(expectedGeneration, payload)
                // One that fails leaves this category required, so the retry brings the photos with it.
                contactPhotos.backUp()
                true
            }
            else -> runSuspendCatching {
                val data = getBackupDataBytes(category)
                vssBackupClient.ensureSetupForUpload()
                vssBackupClient.putObject(key = category.name, data = data).getOrThrow()
                true
            }
        }
        return upload
            .onSuccess { uploaded ->
                withContext(NonCancellable) {
                    updateBackupStatus(category, expectedGeneration) {
                        // A known full request must remain durably pending until the upload succeeds.
                        if (!uploaded && explicitBackups[category] == expectedGeneration.native.generation) {
                            return@updateBackupStatus it.copy(running = false)
                        }
                        if ((failedBackupRequired[category] ?: 0) <= backupRequired) {
                            failedBackupRequired -= category
                            temporaryFailureRetries -= category
                            temporaryFailureSince -= category
                        }
                        if (uploaded && it.required <= backupRequired) {
                            explicitBackups -= category
                        } else if (explicitAttempt) {
                            explicitBackups[category] = expectedGeneration.native.generation
                        }
                        it.copy(running = false, synced = maxOf(it.synced, backupRequired))
                    }
                    if (category == BackupCategory.WALLET) {
                        updateBackupStatus(BackupCategory.METADATA, expectedGeneration) {
                            failedBackupRequired -= BackupCategory.METADATA
                            if (it.isRequired) {
                                it.copy(required = maxOf(currentTimeMillis(), it.required + 1, it.synced + 1))
                            } else {
                                it
                            }
                        }
                    }
                }
                if (uploaded) {
                    Logger.info("Backup succeeded for: '$category'", context = TAG)
                } else {
                    Logger.debug("Skipped backup for: '$category', payload unchanged", context = TAG)
                }
            }
            .onFailure { markBackupFailed(category, backupRequired, expectedGeneration, it, explicitAttempt) }
    }

    /**
     * Defers until Spark has connected and synced, which marks [BackupCategory.SPARK_EXIT] required again. The first
     * upload merges the stored backup into Spark before replacing it, and fails rather than replace one it could not
     * read, so a failed or skipped restore never loses the stored exit data.
     */
    private suspend fun uploadSparkExitBackup(): Result<Unit> = runSuspendCatching {
        val staged = sparkRepo.importStagedExitState()
        if (staged is StagedExitImport.Pending) throw SparkExitBackupDeferred()
        if (staged is StagedExitImport.Rejected) {
            vssBackupClient.ensureSetupForUpload()
            setAsideRejectedExitBackup(rejectedStagedExitCopy(staged))
            sparkRepo.discardStagedExitState(staged.exitState)
        }
        // Dropping a rejected staged copy asks for the stored backup to be merged again, until a merge succeeds.
        if (!sparkRepo.hasMergedRemoteExitState) {
            sparkRepo.exitBackup().getOrThrow() ?: throw SparkExitBackupDeferred()
            vssBackupClient.ensureSetupForUpload()
            mergeStoredExitBackup()
        } else {
            vssBackupClient.ensureSetupForUpload()
        }
        val backup = sparkRepo.exitBackup().getOrThrow() ?: throw SparkExitBackupDeferred()
        vssBackupClient.putObject(
            key = BackupCategory.SPARK_EXIT.name,
            data = json.encodeToString(backup).toByteArray(),
        ).getOrThrow()
    }

    /**
     * Merges the stored exit backup into Spark. One Spark can't import is set aside, and replaced only when it is still
     * the stored one after that, so exit data another device stored meanwhile is merged first.
     */
    private suspend fun mergeStoredExitBackup() {
        var stored = vssBackupClient.getObject(BackupCategory.SPARK_EXIT.name).getOrThrow()?.value
        repeat(EXIT_MERGE_ATTEMPTS) {
            val remote = stored?.let { bytes ->
                runCatching { json.decodeFromString<SparkExitBackupV1>(String(bytes)) }.getOrNull()
            }
            val merged = if (stored != null && remote == null) {
                Result.failure(SparkError.ExitStateUnimportable())
            } else {
                sparkRepo.mergeRemoteExitBackup(remote)
            }
            val error = merged.exceptionOrNull() ?: return
            val unimportable = stored
            if (error !is SparkError.ExitStateUnimportable || unimportable == null) throw error
            setAsideRejectedExitBackup(unimportable)
            val current = vssBackupClient.getObject(BackupCategory.SPARK_EXIT.name).getOrThrow()?.value
            if (current.contentEquals(unimportable)) {
                sparkRepo.skipUnimportableRemoteExitState(remote?.exitState)
                return
            }
            stored = current
        }
        throw SparkExitBackupChanged()
    }

    private suspend fun rejectedStagedExitCopy(staged: StagedExitImport.Rejected): ByteArray {
        val stored = vssBackupClient.getObject(BackupCategory.SPARK_EXIT.name).getOrThrow()?.value
        val remote = stored?.let { bytes ->
            runCatching { json.decodeFromString<SparkExitBackupV1>(String(bytes)) }.getOrNull()
        }
        if (stored != null && remote?.exitState == staged.exitState) return stored
        val copy = SparkExitBackupV1(
            createdAt = currentTimeMillis(),
            network = remote?.network ?: staged.network,
            exitState = staged.exitState,
        )
        return json.encodeToString(copy).toByteArray()
    }

    private suspend fun setAsideRejectedExitBackup(data: ByteArray) {
        val key = rejectedExitKey(data)
        if (vssBackupClient.getObject(key).getOrThrow() != null) return
        vssBackupClient.putObject(key = key, data = data).getOrThrow()
        Logger.warn("Set Spark exit data Spark can't import aside as '$key'", context = TAG)
    }

    /**
     * Uploads Paykit's store once more when a change of it still waits for that, before a reset deletes it. The reset
     * has begun by then, which refuses every other backup and covers a Send sheet left open. An upload under way ends
     * first. One that outlasts the reset's wait for it stays with this wallet, and ends with it. Fails while there is
     * no state of the store to back up, as before the first read of its feed.
     */
    suspend fun finishPaykitStoreBackup(): Result<Unit> = withContext(ioDispatcher) {
        runSuspendCatching {
            setPayScreenOpen(false)
            vssClients.withWallet {
                categoryMutexes.getValue(BackupCategory.PAYKIT_STORE).withLock {
                    val status = cacheStore.backupStatuses.first()[BackupCategory.PAYKIT_STORE]
                    val change = paykitStoreBackups.changes.value
                    if (change <= markedPaykitStoreChange && status?.isRequired != true) return@withLock
                    paykitStoreBackups.upload()
                    // The next wallet has nothing of this change to back up.
                    markedPaykitStoreChange = maxOf(markedPaykitStoreChange, change)
                }
            }
        }
    }

    /** No backup of the Paykit store starts while the Pay screen is open, so none holds a payment up. */
    fun setPayScreenOpen(isOpen: Boolean) = paykitStoreBackups.setPayScreenOpen(isOpen)

    suspend fun persistWalletBackup(): Result<Unit> = withBackupOperation { expectedGeneration ->
        walletBackupMutex.withLock { uploadWalletBackup(expectedGeneration) }
            .onFailure { markBackupRequired(BackupCategory.WALLET, expectedGeneration) }
    }

    /**
     * Uploads the wallet backup before an address just recorded as a contact's goes out to them, so a restore still
     * knows whose it is. One [started] since it was recorded will do, unless that failed. Waits a short time: while the
     * backup server can't be reached the address goes out all the same, and the backup stays due. Returns whether a
     * backup with the address was uploaded in that time.
     */
    suspend fun backUpWalletBeforeSending(started: Deferred<Boolean>? = null): Boolean =
        withTimeoutOrNull(BACKUP_BEFORE_SENDING_WAIT) {
            started?.await() == true || startWalletBackup().await()
        } ?: false

    /** Uploads the wallet backup in the background, also once the caller is gone. Tells whether it was uploaded. */
    fun startWalletBackup(): Deferred<Boolean> = scope.async { triggerBackup(BackupCategory.WALLET).isSuccess }

    suspend fun persistUsdtRecoveryBackup(snapshot: String): Result<Unit> =
        performExplicitBackup(BackupCategory.USDT_RECOVERY, snapshot)

    /**
     * The Paykit v0.1 fields of the wallet backup kept on this device. The first upload keeps them before it replaces
     * the stored backup; until then this does.
     */
    suspend fun keepPaykitLegacyBackup(): Result<PaykitLegacyBackup> = withBackupOperation {
        walletBackupMutex.withLock {
            runSuspendCatching {
                // Without its setup the client would wait for one, with the lock that other backups need for theirs.
                if (paykitLegacyBackupStore.load() == null) vssBackupClient.ensureSetupForUpload()
                captureStoredPaykitLegacyBackup()
            }
        }
    }.mapCatching { checkNotNull(paykitLegacyBackupStore.load()) { "Paykit v0.1 backup fields not captured yet" } }

    private suspend fun withBackupOperation(
        operation: suspend (BackupOwner) -> Result<Unit>,
    ): Result<Unit> {
        val native = try {
            vssClients.captureOwner()
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            return Result.failure(UsdtException.BackupUnavailable().apply { initCause(e) })
        }
        return withContext(ioDispatcher) {
            val callerContext = currentCoroutineContext().minusKey(Job)
            val task = synchronized(lifecycleLock) {
                if (resetting || _isWiping.value) return@withContext Result.failure(UsdtException.BackupUnavailable())
                val original = BackupOwner(generation, native)
                pendingScope.async(context = callerContext, start = CoroutineStart.LAZY) {
                    vssClients.withWallet(native) {
                        adoptOwner(original)
                        operation(original)
                    }
                }
            }
            try {
                task.await()
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive()
                Result.failure(UsdtException.BackupUnavailable().apply { initCause(e) })
            } finally {
                withContext(NonCancellable) { task.cancelAndJoin() }
            }
        }
    }

    private suspend fun uploadUsdtRecoveryBackup(snapshot: String? = null): Result<Unit> = withContext(ioDispatcher) {
        runSuspendCatching {
            usdtBackupMutex.withLock {
                if (shouldSkipBackup(BackupCategory.USDT_RECOVERY)) throw UsdtException.BackupUnavailable()
                repeat(WALLET_SNAPSHOT_ATTEMPTS) {
                    val transfers = usdtRepo.get().state.value.transfers
                    val core = snapshot ?: usdtRepo.get().backupSnapshot() ?: return@withLock
                    if (snapshot != null || transfers == usdtRepo.get().state.value.transfers) {
                        if (shouldSkipBackup(BackupCategory.USDT_RECOVERY)) throw UsdtException.BackupUnavailable()
                        usdtRecoveryBackup.persist(core)
                        return@withLock
                    }
                    yield()
                }
                throw WalletBackupSnapshotChanged()
            }
        }
    }

    /**
     * Uploads the wallet over the stored copy, merged first with one another device wrote. The write that merges that
     * copy uploads this device's copy merged with it by the client's field rules, so it keeps what only the other
     * device holds. Later writes find the copy seen and upload this device's copy alone: the other device's keys this
     * device never applies then follow last-writer-wins.
     */
    private suspend fun uploadWalletBackup(owner: BackupOwner): Result<Unit> = withContext(ioDispatcher) {
        runSuspendCatching {
            check(!hasPendingWalletRestore()) { "Wallet backup restore is incomplete" }
            if (shouldSkipBackup()) throw UsdtException.BackupUnavailable()
            vssBackupClient.ensureSetupForUpload()
            captureStoredPaykitLegacyBackup()
            val merged = AtomicReference<ByteArray?>(null)
            val merge: suspend (ByteArray) -> Unit = {
                if (shouldSkipBackup()) throw UsdtException.BackupUnavailable()
                check(!hasPendingWalletRestore()) { "Wallet backup restore is incomplete" }
                mergeStoredWallet(it)
                merged.set(it)
            }
            putMerged(BackupCategory.WALLET, owner, merge) {
                val data = getWalletBackupDataBytes()
                if (shouldSkipBackup()) throw UsdtException.BackupUnavailable()
                merged.get()?.let { withStoredWallet(data, it) } ?: data
            }
        }
    }

    /**
     * This device's copy merged with another device's stored one, keeping this device's own Paykit wallet and given
     * addresses, which hold the stored one's already, and its own active on-chain send and proofs, which
     * [mergeStoredPaykitRecords] added the other's to. Neither device applies the other's send, so one carried while
     * this device has none would come back on every write after the device that held it ended it, and a restore would
     * install it.
     */
    private fun withStoredWallet(local: ByteArray, stored: ByteArray): ByteArray {
        val merged = vssBackupClient.mergeJson(BackupCategory.WALLET.name, local, stored)
        val own = json.parseToJsonElement(String(local)).jsonObject
        val result = json.parseToJsonElement(String(merged)).jsonObject
            .withField(PAYKIT_WALLET, own[PAYKIT_WALLET])
            .withField(PAYKIT_GIVEN_ADDRESSES, own[PAYKIT_GIVEN_ADDRESSES])
        val payments = result[PAYKIT_PAYMENT_STATE] as? JsonObject ?: return result.toString().toByteArray()
        val ownPayments = own[PAYKIT_PAYMENT_STATE] as? JsonObject
        // The rules bring the proof of an attempt they hand over.
        val pinned = payments
            .withField(ACTIVE_ONCHAIN_ATTEMPT, ownPayments?.get(ACTIVE_ONCHAIN_ATTEMPT))
            .withField(PENDING_PROOFS, ownPayments?.get(PENDING_PROOFS))
        return result.withField(PAYKIT_PAYMENT_STATE, pinned).toString().toByteArray()
    }

    /**
     * Applies the fields the client's WALLET rules merge from another device's stored copy: transfers, reserved address
     * indexes and public address exclusions, and watch-only account indexes. Its Paykit wallet adds the parts missing
     * here, and the addresses it gave contacts and the Paykit v0.1 records only that copy holds join this device's too.
     * The rest, such as the USDT export and the active on-chain send with its proof, stays this device's.
     * A field or entry this build can't read is skipped, so it never gets the stored copy written over unmerged.
     */
    private suspend fun mergeStoredWallet(dataBytes: ByteArray) {
        val local = localForMerge { walletMergeFields() }
        // Its Paykit parts are read from the stored copy itself: the client's rules don't know how they are merged.
        val stored = json.parseToJsonElement(String(dataBytes)).jsonObject
        val merged = mergeByRules(BackupCategory.WALLET, json.encodeToJsonElement(local), dataBytes)
        val localTransfers = local.transfers.associateBy { it.id }
        val (held, added) = merged.read<List<JsonElement>>("transfers").orEmpty()
            .mapNotNull { it.readAs<TransferEntity>() }
            .partition { it.id in localTransfers }
        added
            // An exit still running on the other device has no record here to settle it, so it would stay counted.
            .filterNot { it.type == TransferType.SPARK_EXIT && !it.isSettled }
            .takeIf { it.isNotEmpty() }
            ?.let { db.transferDao().upsert(it) }
        // A transfer settled on the other device settles this device's pending row in place, which keeps its own
        // details. A Spark exit settles only by its own record here: another device settles one it has no record for.
        // A channel this node still holds a balance for stays pending too: the other device's node may not hold it.
        // While this node's balances are unknown (not started, or restarting), no channel row settles from the merge.
        val claimed = lightningService.balances?.let { balances ->
            balances.lightningBalances.map { it.channelId() } +
                balances.pendingBalancesFromChannelClosures.mapNotNull { it.channelId() }
        }?.toSet()
        held.filter { theirs ->
            val mine = localTransfers.getValue(theirs.id)
            val heldHere = mine.channelId != null && (claimed == null || mine.channelId in claimed)
            theirs.isSettled && !mine.isSettled && mine.type != TransferType.SPARK_EXIT && !heldHere
        }.forEach { db.transferDao().markSettled(it.id, it.settledAt ?: clock.now().epochSeconds) }
        mergeStoredReservations(
            local = local,
            // The merged ones hold this device's own reservations too, which would pass for the other device's.
            ceilings = stored.read<Map<String, Int>>("privatePaykitHighestReservedReceiveIndexByAddressType").orEmpty(),
            addresses = merged.read<Set<String>>("publicPaykitLegacyAddresses").orEmpty(),
            given = stored.readGivenAddresses(),
        )
        val accountIndexes = merged.read<JsonObject>("watchOnlyAccountAllocationState")
            .read<Map<String, Int>>("highestAccountIndexByWallet").orEmpty()
        if (accountIndexes != local.watchOnlyAccountAllocationState?.highestAccountIndexByWallet.orEmpty()) {
            watchOnlyAccountStore.raiseHighestAccountIndexes(accountIndexes)
        }
        val sending = sendUnderWay()
        stored.read<PaykitWalletBackup>(PAYKIT_WALLET)
            ?.let { theirs -> localForMerge { paykitBackedUpRecords.add(theirs) } }
        if (paykitLegacyBackupStore.load() == null) return captureMergedPaykitLegacyBackup(dataBytes)
        paykitLegacyBackupStore.exclusively { mergeStoredPaykitRecords(dataBytes, sending) }
    }

    // The first start after an update merges before any upload took the v0.1 fields, so they are taken from this copy.
    private suspend fun captureMergedPaykitLegacyBackup(dataBytes: ByteArray) {
        // A later capture reads the whole copy again, so one that can't be decoded only leaves the fields out for now.
        val stored = runCatching { json.decodeFromString<WalletBackupV1>(dataBytes.decodeToString()) }.getOrElse {
            // Without the error, which would quote the copy.
            Logger.warn("Failed to read the Paykit v0.1 fields of the stored wallet", context = TAG)
            return
        }
        // A wipe or restore that began during the merge keeps the old wallet's fields out of the keychain.
        if (shouldSkipBackup()) return
        capturePaykitLegacyBackup(stored)
    }

    // Another device may still run Paykit v0.1 and go on adding to its records. They join the copy this device keeps,
    // or its next upload would drop them again.
    private suspend fun mergeStoredPaykitRecords(dataBytes: ByteArray, sending: OnchainSendAttempt?) {
        val legacy = paykitLegacyBackupStore.load() ?: return
        val stored = json.parseToJsonElement(dataBytes.decodeToString()).jsonObject
        val records = JsonObject((stored[PAYKIT_PAYMENT_STATE] as? JsonObject).orEmpty() - ACTIVE_ONCHAIN_ATTEMPT)
            .readAs<PaykitPaymentStateBackup>() ?: PaykitPaymentStateBackup()
        val own = legacy.paymentState ?: PaykitPaymentStateBackup()
        val merged = own.mergedWith(records.withoutUnsettledSends(), sending)
        val updated = legacy.copy(
            // Only v0.1 changes its SDK state, so another one than this device's is newer.
            paykitSdkBackupState = stored.read<String>(PAYKIT_SDK_STATE)
                ?.let { PaykitLegacyRecords.withUsedPaymentLists(it, legacy.paykitSdkBackupState) }
                ?: legacy.paykitSdkBackupState,
            paymentState = if (merged == own) legacy.paymentState else merged,
        )
        if (updated != legacy) paykitLegacyBackupStore.save(updated)
    }

    /**
     * Raises the reserved index ceilings and adds the public address exclusions and the addresses the other device gave
     * contacts. When a ceiling or an exclusion differs, the cached receive address is replaced as a restore does, since
     * it may sit at or below an index the other device reserved.
     */
    private suspend fun mergeStoredReservations(
        local: WalletMergeFields,
        ceilings: Map<String, Int>,
        addresses: Set<String>,
        given: Map<String, List<PaykitGivenAddress>>,
    ) {
        val reservations = privatePaykitAddressReservationRepo.get()
        val reserved = ceilings.raisedTo(given.highestIndexes())
        // Compared with the ceilings already restored, not this device's own reservations: an index the other device
        // reserved below this device's own ceiling still retires the address Receive shows.
        val restored = reservations.restoredCeilings()
        val raisedTypes = reserved.filter { (type, index) -> index > (restored[type] ?: -1) }.keys
        if (raisedTypes.isEmpty() && addresses == local.publicPaykitLegacyAddresses.orEmpty().toSet()) {
            if (given.isNotEmpty()) reservations.mergeBackup(reserved, addresses, given).getOrThrow()
            return
        }
        // Cleared before the ceilings are saved, so a merge cut short between the two never leaves a reserved address
        // cached. Receive waits until they are saved, so it takes no address under the old ones.
        val window = Any()
        reservationImports.update { it + window }
        try {
            cacheStore.update { it.copy(onchainAddress = "", bip21 = "") }
            walletRepo.get().clearReceiveAddress()
            if (reservations.mergeBackup(reserved, addresses, given).getOrThrow()) {
                reservations.reconcileReservedIndexesWithLdk()
            }
        } finally {
            reservationImports.update { it - window }
        }
        // Once the ceilings are saved, Receive gets a new address, also when nothing was raised here. A failed or
        // cancelled merge leaves the address cleared for the next refresh, rather than taking one under the old
        // ceilings.
        currentCoroutineContext().ensureActive()
        startReceiveAddressReplacement()
    }

    // Outside the wallet backup lock a merge runs under, which the receive state may wait on. A wipe, restore or stop
    // cancels it under the same lock, so a merge they overtook starts none after them, and a reset waits for its end.
    private fun startReceiveAddressReplacement() =
        startReceiveAddressJob { walletRepo.get().replaceReusableReceiveAddress() }

    private fun startReceiveAddressJob(replace: suspend () -> Unit = {}) {
        synchronized(lifecycleLock) {
            if (_isWiping.value || isRestoreInProgress()) return
            receiveAddressJob?.cancel()
            receiveAddressJob = pendingScope.launch {
                // A cancelled one can still be changing the watched types.
                receiveAddressMutex.withLock {
                    replace()
                    if (_isWiping.value || isRestoreInProgress()) return@withLock
                    // The node takes on a type only between its syncs, and has its reserved addresses revealed after
                    // that.
                    lightningRepo.get().watchMonitoredTypes()
                }
            }
        }
    }

    private fun mergeByRules(category: BackupCategory, local: JsonElement, stored: ByteArray): JsonObject {
        val merged = vssBackupClient.mergeJson(category.name, local.toString().toByteArray(), stored)
        return json.parseToJsonElement(String(merged)).jsonObject
    }

    private inline fun <reified T> JsonObject?.read(field: String): T? {
        val element = this?.get(field)?.takeIf { it !is JsonNull } ?: return null
        return element.readAs<T>().also {
            if (it == null) Logger.warn("Skipped merged field '$field' this build can't read", context = TAG)
        }
    }

    private inline fun <reified T> JsonElement.readAs(): T? =
        runCatching { json.decodeFromJsonElement<T>(this) }.getOrNull()

    private fun JsonObject.readGivenAddresses(): Map<String, List<PaykitGivenAddress>> =
        (this[PAYKIT_GIVEN_ADDRESSES] as? JsonObject).orEmpty()
            .mapValues { (_, given) -> (given as? JsonArray).orEmpty().mapNotNull { it.readAs<PaykitGivenAddress>() } }
            .filterValues { it.isNotEmpty() }

    private suspend fun walletMergeFields(): WalletMergeFields {
        val reservations = privatePaykitAddressReservationRepo.get()
        return WalletMergeFields(
            transfers = db.transferDao().getAll(),
            privatePaykitHighestReservedReceiveIndexByAddressType = reservations.backupSnapshot().getOrThrow(),
            publicPaykitLegacyAddresses = reservations.quarantinedPublicAddressesSnapshot().toList(),
            watchOnlyAccountAllocationState = watchOnlyAccountStore.backupSnapshot().allocationState,
        )
    }

    /**
     * Reads this device's side of a merge. Its failure stops the merge as failed: as an [IllegalArgumentException] it
     * would mark the stored copy undecodable, and the write would replace another device's copy unmerged.
     */
    private suspend fun <T> localForMerge(read: suspend () -> T): T =
        runSuspendCatching { read() }.getOrElse { throw LocalMergeStateUnavailable(it) }

    private suspend fun markBackupFailed(
        category: BackupCategory,
        backupRequired: Long,
        expectedGeneration: BackupOwner,
        e: Throwable,
        explicitAttempt: Boolean,
    ) {
        val temporary = e.isTemporaryBackupFailure()
        withContext(NonCancellable) {
            updateBackupStatus(category, expectedGeneration) {
                if (temporary && explicitAttempt) explicitBackups[category] = expectedGeneration.native.generation
                if (!temporary && e !is WalletBackupSnapshotChanged && it.required == backupRequired) {
                    explicitBackups -= category
                }
                if (it.required == backupRequired && e !is WalletBackupSnapshotChanged) {
                    failedBackupRequired[category] = backupRequired
                } else if ((failedBackupRequired[category] ?: 0) <= backupRequired) {
                    failedBackupRequired -= category
                }
                it.copy(running = false)
            }
        }
        when {
            e is WalletBackupSnapshotChanged ->
                Logger.debug("Deferred changing backup snapshot for: '$category'", context = TAG)
            e is SparkExitBackupDeferred ->
                Logger.debug("Deferred backup until Spark syncs for: '$category'", context = TAG)
            e is PaykitStoreBackupDeferred ->
                Logger.debug("Deferred backup until Paykit has read its feed for: '$category'", context = TAG)
            // The wallet backup marks the metadata required again once it is stored.
            e is MetadataBackupDeferred ->
                Logger.debug("Deferred backup until the wallet backup for: '$category'", context = TAG)
            temporary -> retryAfterTemporaryFailure(category, backupRequired, expectedGeneration, e)
            else -> Logger.error("Backup failed for: '$category'", e, context = TAG)
        }
    }

    private fun retryAfterTemporaryFailure(
        category: BackupCategory,
        backupRequired: Long,
        expectedGeneration: BackupOwner,
        e: Throwable,
    ) {
        val job = synchronized(lifecycleLock) {
            if (resetting || !ownsState(expectedGeneration) ||
                (failedBackupRequired[category] ?: 0) > backupRequired
            ) {
                return
            }
            val attempt = temporaryFailureRetries.merge(category, 1, Int::plus) ?: 1
            temporaryFailureSince.putIfAbsent(category, backupRequired)
            val retryDelay = (TEMPORARY_FAILURE_RETRY_DELAY * (1 shl (attempt - 1).coerceAtMost(MAX_RETRY_SHIFT)))
                .coerceAtMost(TEMPORARY_FAILURE_RETRY_MAX_DELAY)
            Logger.warn("Retrying backup for: '$category' in '$retryDelay'", e, context = TAG)
            pendingScope.launch(start = CoroutineStart.LAZY) {
                delay(retryDelay)
                vssClients.withWallet(expectedGeneration.native) {
                    synchronized(lifecycleLock) {
                        if (resetting || !ownsState(expectedGeneration)) return@withWallet
                        val failed = failedBackupRequired[category]
                        if (failed == backupRequired) {
                            failedBackupRequired.remove(category, backupRequired)
                        } else if (failed != null || category !in explicitBackups) {
                            return@withWallet
                        }
                    }
                    schedulePendingBackup(category, expectedGeneration)
                }
            }
        }
        job.start()
    }

    private suspend fun getBackupDataBytes(category: BackupCategory): ByteArray = when (category) {
        BackupCategory.SETTINGS -> {
            val data = settingsStore.data.first().resetPin()
            val payload = SettingsBackupV1(
                createdAt = currentTimeMillis(),
                settings = data,
            )
            json.encodeToString(payload).toByteArray()
        }

        BackupCategory.WIDGETS -> {
            val data = widgetsStore.data.first()
            val payload = WidgetsBackupV1(
                createdAt = currentTimeMillis(),
                widgets = data,
            )
            json.encodeToString(payload).toByteArray()
        }

        BackupCategory.WALLET -> getWalletBackupDataBytes()

        BackupCategory.METADATA -> json.encodeToString(getMetadataBackupPayload()).toByteArray()

        BackupCategory.BLOCKTANK -> throw AppError("Blocktank orders are only restored from older backups")

        BackupCategory.ACTIVITY -> json.encodeToString(getActivityBackupPayload()).toByteArray()

        BackupCategory.LIGHTNING_CONNECTIONS -> throw NotImplementedError("LIGHTNING backup is managed by ldk-node")
        BackupCategory.USDT_RECOVERY -> throw UsdtException.BackupUnavailable()
        BackupCategory.PAYKIT_STORE -> throw AppError("The Paykit store is stored under a key of its own")
        BackupCategory.SPARK_EXIT -> {
            val backup = checkNotNull(sparkRepo.exitBackup().getOrThrow()) { "Spark is not connected" }
            json.encodeToString(backup).toByteArray()
        }
    }

    private suspend fun getActivityBackupPayload(): ActivityBackupV1 {
        val snapshot = activityRepo.getBackupSnapshot().getOrThrow()
        return ActivityBackupV1(
            createdAt = currentTimeMillis(),
            activities = snapshot.activities,
            activityTags = snapshot.activityTags,
            closedChannels = snapshot.closedChannels,
        )
    }

    private suspend fun uploadActivityBackup(owner: BackupOwner, explicitAttempt: Boolean) = runSuspendCatching {
        val category = BackupCategory.ACTIVITY
        val cache = activityUploadCache
        val payload = getActivityBackupPayload()
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(json.encodeToString(payload.copy(createdAt = 0)).toByteArray())
        val force = explicitAttempt || synchronized(lifecycleLock) {
            explicitBackups[category] == owner.native.generation
        }
        if (!force && cache === activityUploadCache && cache.ownerGeneration == owner.native.generation &&
            digest.contentEquals(cache.digest)
        ) {
            return@runSuspendCatching false
        }

        vssBackupClient.ensureSetupForUpload()
        cache.digest = null // A failed PUT may already have changed the remote value.
        // The client may call back on another thread each time.
        val uploaded = AtomicReference(payload)
        putMerged(category, owner, ::mergeStoredActivity) {
            json.encodeToString(getActivityBackupPayload().also(uploaded::set)).toByteArray()
        }
        cache.ownerGeneration = owner.native.generation
        cache.digest = MessageDigest.getInstance("SHA-256")
            .digest(json.encodeToString(uploaded.get().copy(createdAt = 0)).toByteArray())
        true
    }

    private suspend fun putMerged(
        category: BackupCategory,
        owner: BackupOwner,
        merge: suspend (ByteArray) -> Unit,
        build: suspend () -> ByteArray,
    ) {
        val stored = vssBackupClient.putMerged(category.name, mergedCopy(category), merge, build).getOrThrow()
        updateBackupStatus(category, owner) { it.copy(mergedVersion = stored.version, mergedDigest = stored.digest) }
    }

    private suspend fun mergedCopy(category: BackupCategory): MergedCopy {
        val status = cacheStore.data.first().backupStatuses[category]
        return MergedCopy(status?.mergedVersion ?: 0, status?.mergedDigest)
    }

    /**
     * Uploads metadata over the stored copy. Core deletes a tag row once its payment becomes an activity, and only the
     * activity backup then carries the tag, so a write that leaves out a row the stored copy may hold uploads the
     * activity backup first. A row Core deletes after this read stays in this copy, and is held for the next write. A
     * contact kept for a payment goes the same way: it is held from when it is dropped, as its activity then has it.
     */
    private suspend fun putMetadataBackup(owner: BackupOwner, firstPayload: MetadataBackupV1) {
        val captured = AtomicReference<MetadataBackupV1?>(firstPayload)
        val merge: suspend (ByteArray) -> Unit = {
            captured.set(null)
            mergeStoredMetadata(owner, it)
        }
        putMerged(BackupCategory.METADATA, owner, merge) {
            buildMetadataBackup(owner, captured.getAndSet(null) ?: getMetadataBackupPayload())
        }
    }

    private suspend fun buildMetadataBackup(owner: BackupOwner, payload: MetadataBackupV1): ByteArray {
        val kept = payload.tagMetadata.tagRowIds()
        val held = cacheStore.data.first().backupStatuses[BackupCategory.METADATA]?.heldRowIds
        if (held == null || !kept.containsAll(held)) {
            categoryMutexes.getValue(BackupCategory.ACTIVITY).withLock {
                uploadActivityBackup(owner, explicitAttempt = true).getOrThrow()
            }
        }
        // Every row now gone has its tag in the activity backup, so only the kept rows stay held, whether this put
        // stores or fails, or stores without telling. A contact dropped since they were read stays held as well.
        updateBackupStatus(BackupCategory.METADATA, owner) {
            it.copy(heldRowIds = kept + (it.heldRowIds.orEmpty() - held.orEmpty()))
        }
        return json.encodeToString(payload).toByteArray()
    }

    private fun cancelMerge() {
        endStartupImport(startupImport.get())
        cancelReceiveAddressReplacement()
    }

    private fun cancelReceiveAddressReplacement() = synchronized(lifecycleLock) { receiveAddressJob?.cancel() }

    private suspend fun mergeStoredCopiesWithRetry(owner: BackupOwner, session: Any) {
        repeat(STARTUP_MERGE_ATTEMPTS) { attempt ->
            if (attempt > 0) delay(STARTUP_MERGE_RETRY_DELAY * (1 shl (attempt - 1)))
            val merged = try {
                mergeStoredCopies(owner, session)
            } finally {
                endStartupImport(session)
            }
            if (merged) return
        }
    }

    /**
     * Looks for the contacts' photos in the backup once per app start, if this phone has one that is in use, and
     * uploads those missing there. An older Bitkit on the other phone may have deleted one after this phone found it,
     * and nothing else starts a backup for that. Tries again until it succeeds or the observers stop. A slow server can
     * take minutes, so only each upload holds the other backups up.
     */
    private suspend fun checkContactPhotos(owner: BackupOwner) {
        var retryDelay = STARTUP_MERGE_RETRY_DELAY
        while (!hasCheckedContactPhotos) {
            runSuspendCatching {
                if (!canCheckContactPhotos(owner)) return@runSuspendCatching
                for (reference in contactPhotos.missingInBackup()) {
                    walletBackupMutex.withLock {
                        // A restore, wipe or other wallet can have come since the last one.
                        if (!canCheckContactPhotos(owner)) return@runSuspendCatching
                        contactPhotos.upload(reference)
                    }
                }
                if (canCheckContactPhotos(owner)) hasCheckedContactPhotos = true
            }.onFailure {
                Logger.warn("Failed to look for the contacts' photos in the backup", it, context = TAG)
            }
            if (hasCheckedContactPhotos) return
            delay(retryDelay)
            retryDelay = minOf(retryDelay * 2, CONTACT_PHOTOS_MAX_RETRY_DELAY)
        }
    }

    private suspend fun canCheckContactPhotos(owner: BackupOwner): Boolean =
        !shouldSkipBackup(BackupCategory.METADATA) && !hasPendingWalletRestore() &&
            synchronized(lifecycleLock) { !resetting && ownsState(owner) }

    private fun endStartupImport(session: Any?) {
        if (session != null && startupImport.compareAndSet(session, null)) reservationImports.update { it - session }
    }

    /**
     * Waits until no import of another device's address reservations is under way, so a new receive address never
     * takes an index that device reserved. Each import holds Receive at most [RESERVATION_IMPORT_WAIT]: a wait that
     * runs out ends the imports it waited for, so later callers go on at once.
     */
    suspend fun awaitReservationImport() {
        // An import that starts while this waits, such as a merge saving its ceiling, gets one more wait.
        repeat(2) {
            val pending = reservationImports.value
            if (pending.isEmpty()) return
            if (withTimeoutOrNull(RESERVATION_IMPORT_WAIT) { reservationImports.first { it.isEmpty() } } != null) return
            reservationImports.update { it - pending }
            Logger.warn("Gave up waiting for the reservation import after '$RESERVATION_IMPORT_WAIT'", context = TAG)
        }
    }

    private suspend fun mergeStoredCopies(owner: BackupOwner, session: Any): Boolean = coroutineScope {
        // The wallet copy depends on neither category below, so it is applied alongside the activities: its
        // reservations are in before Receive goes on even when they fail, and a slow wallet read holds up no
        // activities. Metadata shares the wallet lock, so it merges once the wallet copy is applied.
        val wallet = async {
            try {
                applyStoredWallet()
            } finally {
                endStartupImport(session)
            }
        }
        val categories = mergeStoredCategories(owner, wallet)
        wallet.await() && categories
    }

    private suspend fun mergeStoredCategories(owner: BackupOwner, wallet: Job): Boolean {
        val activityMutex = categoryMutexes.getValue(BackupCategory.ACTIVITY)
        val mergeActivity: suspend (ByteArray) -> Unit = ::mergeStoredActivity
        val mergeMetadata: suspend (ByteArray) -> Unit = { mergeStoredMetadata(owner, it) }
        val merges = listOf(
            // Activities first, so a stored tag row finds its activity here. Another device writes them in this order
            // too, so activities are read again after metadata: a tag row this read missed is then in its activity.
            Triple(BackupCategory.ACTIVITY, activityMutex, mergeActivity),
            Triple(BackupCategory.METADATA, walletBackupMutex, mergeMetadata),
            Triple(BackupCategory.ACTIVITY, activityMutex, mergeActivity),
        )
        var unreadable = false
        for ((category, mutex, merge) in merges) {
            if (category == BackupCategory.METADATA) wallet.join()
            currentCoroutineContext().ensureActive()
            if (shouldSkipBackup(category) || hasPendingWalletRestore()) return true
            runSuspendCatching {
                mutex.withLock {
                    if (shouldSkipBackup(category) || hasPendingWalletRestore()) return@withLock
                    if (synchronized(lifecycleLock) { resetting || !ownsState(owner) }) return@withLock
                    val stored = vssBackupClient.mergeStored(category.name, mergedCopy(category)) {
                        val isStale = synchronized(lifecycleLock) { resetting || !ownsState(owner) }
                        if (shouldSkipBackup(category) || hasPendingWalletRestore() || isStale) throw MergeSkipped()
                        merge(it)
                    }.getOrThrow() ?: return@withLock
                    // A copy this phone already holds skips the lambda, so its version waits for the same check.
                    val isStale = synchronized(lifecycleLock) { resetting || !ownsState(owner) }
                    if (shouldSkipBackup(category) || hasPendingWalletRestore() || isStale) return@withLock
                    updateBackupStatus(category, owner) {
                        it.copy(mergedVersion = stored.version, mergedDigest = stored.digest)
                    }
                    Logger.info("Merged stored '$category' at version '${stored.version}'", context = TAG)
                }
            }.onFailure {
                // A skipped copy stops the merge, so metadata never merges ahead of activities it skipped.
                if (it is MergeSkipped) return true
                Logger.warn("Failed to merge stored '$category'", it, context = TAG)
                // A copy that can't be read or decoded stays so on every retry, so the other category merges without
                // it; otherwise metadata waits for its activities, so its tag rows find them.
                when (it) {
                    is IllegalArgumentException,
                    is VssMergeException.Read,
                    is VssMergeHandlerException.Undecodable,
                    -> unreadable = true
                    else -> return false
                }
            }
        }
        return !unreadable
    }

    /**
     * Applies another device's stored wallet copy, so an idle device still avoids the addresses it reserved. The copy
     * is read, not merged: one counted as seen would leave the next write uploading this device's copy alone, without
     * the keys only the other device holds. Returns false to try again.
     */
    private suspend fun applyStoredWallet(): Boolean {
        val category = BackupCategory.WALLET
        currentCoroutineContext().ensureActive()
        if (shouldSkipBackup(category) || hasPendingWalletRestore()) return true
        runSuspendCatching {
            walletBackupMutex.withLock {
                if (shouldSkipBackup(category) || hasPendingWalletRestore()) return@withLock
                val stored = vssBackupClient.getObject(category.name).getOrThrow() ?: return@withLock
                if (MergedCopy.of(stored.value, stored.version).digest.contentEquals(mergedCopy(category).digest)) {
                    return@withLock
                }
                if (shouldSkipBackup(category) || hasPendingWalletRestore()) return@withLock
                mergeStoredWallet(stored.value)
                Logger.info("Applied stored '$category' at version '${stored.version}'", context = TAG)
            }
        }.onFailure {
            Logger.warn("Failed to apply stored '$category'", it, context = TAG)
            // A copy that can't be decoded stays so on every retry; the next write replaces it.
            return it is IllegalArgumentException || it is VssMergeHandlerException.Undecodable
        }
        return true
    }

    /** Takes over what another phone stored of the wallet, such as its Paykit signer, before this one goes on here. */
    suspend fun mergeOtherPhonesWallet(): Result<Unit> = withBackupOperation {
        if (applyStoredWallet()) Result.success(Unit) else Result.failure(UsdtException.BackupUnavailable())
    }

    private suspend fun mergeStoredMetadata(owner: BackupOwner, dataBytes: ByteArray) {
        val migration = migrateCoreOwnedBackupFields(
            String(dataBytes),
            mapOf("tagMetadata" to preActivityMetadataRepo::migrateBackupPreActivityMetadataJson),
        )
        val payload = decodeBackup<MetadataBackupV1>(migration.json)
        val stored = payload.tagMetadata
        val merged = preActivityMetadataRepo.mergeStored(stored).getOrThrow()
        // Another device's removal of a Jade must hold here too, and survive this device's next upload.
        hwWalletStore.restoreDroppedJadeWalletIds(payload.droppedJadeWalletIds.orEmpty())
        pubkyRepo.mergeStoredContacts(payload).getOrThrow()
        contactPhotos.checkAgain()
        val cache = payload.cache
        activityRepo.keepHardwareContacts(cache.hwActivityContacts, cache.detachedActivityContacts).getOrThrow()
        // Main-wallet activity tags travel in the activity backup, which the plain activity signal schedules.
        if (merged.tagsApplied) activityRepo.notifyPaymentActivityChanged()
        // A merged copy is not merged again, so its rows stay held until a metadata write backs up activities first.
        // Held only once their tags are written, so an activity backup a later write runs holds them. While the held
        // rows are unknown, this copy's rows are all the next write replaces, so they become the held rows.
        val storedRows = stored.tagRowIds().mapTo(mutableSetOf()) { merged.folded[it] ?: it }
        updateBackupStatus(BackupCategory.METADATA, owner) {
            it.copy(heldRowIds = it.heldRowIds?.plus(storedRows) ?: storedRows)
        }
        mergeStoredCacheAndNames(cache, dataBytes)
    }

    /**
     * Applies the fields the client's METADATA rules merge from another device's stored copy: deleted-activity
     * tombstones, the highest used address indexes, Spark exit funding indexes and hardware wallet names this device
     * lacks. The node sends the [stored] cache holds as uncertain are held here too, which those rules don't know, as
     * the next write replaces the stored copy. Every other cache field, Spark's send holds among them, stays this
     * device's.
     */
    private suspend fun mergeStoredCacheAndNames(stored: AppCacheData, dataBytes: ByteArray) {
        cacheStore.holdUncertainSendsOf(stored)
        val local = localForMerge {
            val cache = cacheStore.data.first()
            MetadataMergeFields(
                cache = CacheMergeFields(
                    deletedActivities = cache.deletedActivities,
                    addressSearchLastUsedReceiveIndexes = cache.addressSearchLastUsedReceiveIndexes,
                    addressSearchLastUsedChangeIndexes = cache.addressSearchLastUsedChangeIndexes,
                    sparkExitNextFundingIndexes = cache.sparkExitNextFundingIndexes,
                ),
                hwWalletNames = hwWalletStore.backupSnapshot(),
                hwWalletRenames = hwWalletStore.backupRenames(),
            )
        }
        val merged = mergeByRules(BackupCategory.METADATA, json.encodeToJsonElement(local), dataBytes)
        val cache = merged.read<JsonObject>("cache")
        val theirs = CacheMergeFields(
            deletedActivities = cache.read<List<String>>("deletedActivities").orEmpty(),
            addressSearchLastUsedReceiveIndexes = cache.read<Map<String, Int>>("addressSearchLastUsedReceiveIndexes")
                .orEmpty(),
            addressSearchLastUsedChangeIndexes = cache.read<Map<String, Int>>("addressSearchLastUsedChangeIndexes")
                .orEmpty(),
            sparkExitNextFundingIndexes = cache.read<Map<String, Int>>("sparkExitNextFundingIndexes").orEmpty(),
        )
        if (theirs != local.cache) {
            cacheStore.update {
                val funding = it.sparkExitNextFundingIndexes.raisedTo(theirs.sparkExitNextFundingIndexes)
                it.copy(
                    deletedActivities = (it.deletedActivities + theirs.deletedActivities).distinct(),
                    addressSearchLastUsedReceiveIndexes = it.addressSearchLastUsedReceiveIndexes
                        .raisedTo(theirs.addressSearchLastUsedReceiveIndexes),
                    addressSearchLastUsedChangeIndexes = it.addressSearchLastUsedChangeIndexes
                        .raisedTo(theirs.addressSearchLastUsedChangeIndexes),
                    sparkExitNextFundingIndexes = funding,
                    // As a restore does: the exit then looks once for funding the other device's exits left.
                    sparkExitFundingRecoveryPending = it.sparkExitFundingRecoveryPending +
                        funding.keys.filter { key -> funding[key] != it.sparkExitNextFundingIndexes[key] },
                )
            }
        }
        // A newer rename from the other device names a wallet this device already holds too. Applied before the names
        // below, which would otherwise count as names held here and hold back a rename dated earliest.
        val renames = merged.read<Map<String, HwWalletRename>>("hwWalletRenames").orEmpty()
        if (renames != local.hwWalletRenames) hwWalletStore.applyRenames(renames)
        val names = merged.read<Map<String, String>>("hwWalletNames").orEmpty() - local.hwWalletNames.orEmpty().keys
        if (names.isNotEmpty()) hwWalletStore.restoreNames(names)
    }

    private suspend fun mergeStoredActivity(dataBytes: ByteArray) {
        val migration = migrateCoreOwnedBackupFields(
            String(dataBytes),
            mapOf(
                "activities" to activityRepo::migrateBackupActivitiesJson,
                "activityTags" to activityRepo::migrateBackupActivityTagsJson,
            ),
        )
        activityRepo.mergeStoredBackup(decodeBackup<ActivityBackupV1>(migration.json)).getOrThrow()
    }

    private suspend fun getMetadataBackupPayload(): MetadataBackupV1 = withContext(ioDispatcher) {
        check(!hasPendingWalletRestore()) { "Wallet backup restore is incomplete" }
        val walletBackupRequired = cacheStore.data.first().backupStatuses[BackupCategory.WALLET]?.isRequired == true
        if (walletBackupRequired) {
            val exclusions = privatePaykitAddressReservationRepo.get().quarantinedPublicAddressesSnapshot()
            if (exclusions.isNotEmpty()) throw MetadataBackupDeferred()
        }
        // First, so a contact deleted during the reads below is never written with its deletion: another device takes
        // that for one added back.
        val pubkyDeletedContacts = pubkyRepo.snapshotDeletedContacts().getOrElse { throw BackupIdentityUnavailable(it) }
        // These reads must not fall back to an empty list: this envelope is the only copy of the tags, so
        // uploading a partial payload would replace the stored ones. Failing here marks the backup failed
        // and leaves the previous upload intact until the retry succeeds.
        val preActivityMetadata = preActivityMetadataRepo.getAllPreActivityMetadata().getOrThrow()
        // Hardware tags ride here rather than in the activity backup: their activities are rebuilt by the
        // device watcher, so Core re-attaches them once the watcher recreates the rows.
        val hardwareTagMetadata = activityRepo.getHardwareTagsAsPreActivityMetadata().getOrThrow()
        val tagMetadata = (preActivityMetadata + hardwareTagMetadata)
            .groupBy { it.walletId to it.paymentId }
            .map { (_, entries) -> entries.first().copy(tags = entries.flatMap { it.tags }.distinct()) }
        // Like the tags above, this envelope is the only copy of the names, so a read failure must
        // propagate and fail the backup rather than upload an empty set over the stored ones.
        val hwWalletNames = hwWalletStore.backupSnapshot().takeIf { it.isNotEmpty() }
        val hwActivityContacts = activityRepo.getHardwareContacts().getOrThrow()
        val hwWalletRenames = hwWalletStore.backupRenames().takeIf { it.isNotEmpty() }
        val droppedJadeWalletIds = hwWalletStore.loadBackedUpDroppedJadeWalletIds().sorted().takeIf { it.isNotEmpty() }
        val cacheData = cacheStore.data.first()
        val pubkySession = pubkyRepo.snapshotSessionBackupState().getOrElse { throw BackupIdentityUnavailable(it) }
        val pubkyContactEdits = pubkyRepo.snapshotContactEdits().getOrElse { throw BackupIdentityUnavailable(it) }
        val pubkyRingContacts = pubkyRepo.snapshotRingContacts().getOrElse { throw BackupIdentityUnavailable(it) }

        MetadataBackupV1(
            createdAt = currentTimeMillis(),
            tagMetadata = tagMetadata,
            cache = cacheData.withoutDeviceOnlyFields().copy(hwActivityContacts = hwActivityContacts),
            pubkySession = pubkySession,
            // From the same read, or a restore would take an edit made in between for one of no known identity.
            pubkyContactProfileOverrides = pubkyRepo.contactProfileOverrides(pubkyContactEdits),
            pubkyContactEdits = pubkyContactEdits,
            pubkyRingContacts = pubkyRingContacts,
            pubkyDeletedContacts = pubkyDeletedContacts,
            hwWalletNames = hwWalletNames,
            hwWalletRenames = hwWalletRenames,
            sparkExitEarlierAddresses = sparkExitEarlierAddressesBackup(),
            droppedJadeWalletIds = droppedJadeWalletIds,
        )
    }

    /**
     * The backed-up wallet's earlier Spark exit addresses, null with none. A list that can't be read is left out with a
     * warning rather than block the rest of the metadata.
     */
    private suspend fun sparkExitEarlierAddressesBackup(): Map<String, List<SparkExitEarlierAddressBackupV1>>? {
        val walletIndex = backupWalletIndex()
        val entries = runCatching {
            SparkExitEarlierAddressStore(File(Env.sparkExitEarlierAddressesPath(walletIndex))).load()
        }
            .onFailure { Logger.warn("Failed to read the earlier Spark exit addresses to back up", it, context = TAG) }
            .getOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?: return null
        return mapOf(SparkExitMath.walletKey(Env.network, walletIndex) to entries.map { it.toBackup() })
    }

    /** Lists each backed-up earlier Spark exit address of this network next to the device's own, which stay as is. */
    private fun restoreSparkExitEarlierAddresses(backedUp: Map<String, List<SparkExitEarlierAddressBackupV1>>?) {
        for ((key, entries) in backedUp.orEmpty()) {
            val walletIndex = SparkExitMath.walletIndexOf(key, Env.network) ?: continue
            val store = SparkExitEarlierAddressStore(File(Env.sparkExitEarlierAddressesPath(walletIndex)))
            entries.mapNotNull(SparkExitEarlierAddress::fromBackup).forEach { store.add(it) }
        }
    }

    // A device that ran Paykit v0.1 holds the v0.1 SDK state only in its last upload: keep it before replacing it. Its
    // payment records are on the phone too, where one may be newer than that upload.
    private suspend fun captureStoredPaykitLegacyBackup() {
        if (paykitLegacyBackupStore.load() != null) return
        val stored = vssBackupClient.getObject(BackupCategory.WALLET.name).getOrThrow()?.value
        // A wipe or restore that began during the fetch keeps the old wallet's fields out of the keychain.
        if (shouldSkipBackup()) throw UsdtException.BackupUnavailable()
        capturePaykitLegacyBackup(stored?.let { json.decodeFromString<WalletBackupV1>(it.decodeToString()) })
    }

    private suspend fun capturePaykitLegacyBackup(stored: WalletBackupV1?) {
        val uploaded = PaykitLegacyBackup.from(stored).let { backup ->
            backup.copy(
                paykitSdkBackupState = backup.paykitSdkBackupState?.let {
                    PaykitLegacyRecords.withUsedPaymentLists(it, localUsedPaymentLists())
                },
                paymentState = backup.paymentState?.withoutUnsettledSends(),
            )
        }
        val sending = sendUnderWay()
        paykitLegacyBackupStore.exclusively {
            val legacy = localPaykitRecords().fold(uploaded) { backup, records ->
                val state = backup.paymentState ?: PaykitPaymentStateBackup()
                backup.copy(paymentState = records.mergedWith(state, sending))
            }
            paykitLegacyBackupStore.save(legacy)
        }
    }

    private suspend fun keepRecoveredUsdtPayments(payments: List<JsonObject>, stored: WalletBackupV1?) {
        if (payments.isEmpty() && stored == null) return
        // The first upload takes the v0.1 fields only while none are kept, so they are taken along here. The wallet
        // backup can hold payments no recovery record has.
        if (paykitLegacyBackupStore.load() == null) capturePaykitLegacyBackup(stored)
        if (payments.isEmpty()) return
        paykitLegacyBackupStore.exclusively {
            val kept = checkNotNull(paykitLegacyBackupStore.load())
            paykitLegacyBackupStore.save(kept.withUsdtPayments(payments))
        }
    }

    // 3.2 uploaded its USDT payments with every recovery record too, so those can be ahead of its wallet backup.
    private fun PaykitLegacyBackup.withUsdtPayments(recovered: List<JsonObject>) =
        recovered.fold(this) { backup, usdt ->
            val payments = backup.paymentState ?: PaykitPaymentStateBackup()
            backup.copy(paymentState = payments.mergedWith(PaykitPaymentStateBackup(usdt = usdt)))
        }

    // Read before the v0.1 fields are locked: a send that settles its proof takes that lock while it holds its own.
    private suspend fun sendUnderWay() = onchainSendAttemptStore.current()?.takeIf { it.blocksNextSend }

    // The stored copy's send isn't applied here, and may have ended on this device, so its proof stays out as well.
    private fun PaykitPaymentStateBackup.withoutUnsettledSends() =
        copy(pendingProofs = ActiveOnchainAttemptBackup.legacyProofsWithSend(pendingProofs, active = null, json))

    private fun localUsedPaymentLists(): String? =
        readLegacyRecord(legacyPaykitFile(PAYKIT_CACHE_FILE), PaykitLegacyRecords::usedPaymentLists)

    private fun localPaykitRecords(): List<PaykitPaymentStateBackup> {
        return listOf(
            keychain.loadString(Keychain.Key.PAYKIT_USDT_PAYMENTS.name) to PaykitLegacyRecords::usdtPayments,
            keychain.loadString(Keychain.Key.PAYKIT_PENDING_PAYMENT_PROOFS.name) to PaykitLegacyRecords::paymentProofs,
            keychain.loadString(Keychain.Key.PAYKIT_PRESENTED_PAYMENT_REQUESTS.name) to
                PaykitLegacyRecords::subscriptions,
            keychain.loadString(Keychain.Key.PAYKIT_ACCEPTED_PAYMENT_REQUESTS.name) to
                PaykitLegacyRecords::acceptedRequests,
            keychain.loadString(Keychain.Key.PAYKIT_ALLOWANCE_STATE.name) to PaykitLegacyRecords::allowances,
            legacyPaykitFile(PAYKIT_SENT_RECEIPTS_FILE) to PaykitLegacyRecords::sentReceipts,
        ).mapNotNull { (stored, convert) -> readLegacyRecord(stored, convert) }
            .filter { it != PaykitPaymentStateBackup() }
    }

    private fun legacyPaykitFile(name: String): String? =
        context.dataStoreFile(name).takeIf { it.exists() }?.readText()

    // A record this build can't read must not hold up every wallet backup. Without the message, which can quote it.
    private fun <T> readLegacyRecord(stored: String?, convert: (JsonObject) -> T): T? = stored?.let {
        runCatching { convert(json.parseToJsonElement(it).jsonObject) }
            .onFailure { e -> Logger.warn("Failed to read v0.1 records: '${e::class.simpleName}'", context = TAG) }
            .getOrNull()
    }

    // A reservation that changes while the snapshot is taken makes it take another, as master did.
    private suspend fun getWalletBackupDataBytes(): ByteArray {
        var attemptsRemaining = WALLET_SNAPSHOT_ATTEMPTS
        while (true) {
            val snapshot = runSuspendCatching { captureWalletBackupDataBytes() }
            attemptsRemaining--
            if (snapshot.exceptionOrNull() !is WalletBackupSnapshotChanged || attemptsRemaining == 0) {
                return snapshot.getOrThrow()
            }
            yield()
        }
    }

    private suspend fun captureWalletBackupDataBytes(): ByteArray {
        check(!keychain.hasPendingWalletRestore()) {
            "Wallet backup restore is incomplete"
        }
        lateinit var legacy: PaykitLegacyBackup
        lateinit var transfers: List<TransferEntity>
        val reservationRepo = privatePaykitAddressReservationRepo.get()
        val reservationVersion = reservationRepo.backupStateVersion.value
        val privateReservations = reservationRepo.backupSnapshot().getOrThrow()
        val watchOnlyAccountSnapshot = watchOnlyAccountStore.backupSnapshot()
        val walletIndex = backupWalletIndex()
        // Follow-up writes its transfer before completing the guarded attempt. Capture the
        // transfer under that same attempt lock so a backup cannot omit both. The same goes for a
        // request send, which settles its v0.1 proof before it completes.
        val snapshotAttempt = onchainSendAttemptStore.backupSnapshot(walletIndex) {
            legacy = checkNotNull(paykitLegacyBackupStore.load()) { "Paykit v0.1 backup fields not captured yet" }
            transfers = db.transferDao().getAll()
        }
        // Every unsigned local guard is unrecoverable without its receipt. Defer the entire
        // snapshot until signing finishes; never omit only the guard.
        check(
            snapshotAttempt?.let {
                !it.restoredFromBackup && it.evidence == OnchainSendEvidence.Pending && it.txid == null &&
                    it.originalInputs == null && it.candidateTxids.isEmpty()
            } != true
        ) { "Waiting for signed receipt before wallet backup" }
        val active = snapshotAttempt?.let {
            ActiveOnchainAttemptBackup.from(
                it,
                Env.network.name.lowercase(),
                vssStoreIdProvider.getBackupWalletBinding(walletIndex),
            )
        }
        // A 3.2.0 restore rejects a request payment's guard without its proof, so the snapshot waits, as for the
        // signed receipt above, until the payment resolves; the guard alone is never dropped.
        val proofs = legacy.paymentState?.pendingProofs.orEmpty()
        check(active?.hasMatchingLegacyProof(proofs, json) != false) {
            "Waiting for the Paykit proof of an unresolved payment before wallet backup"
        }
        val payload = WalletBackupV1(
            createdAt = currentTimeMillis(),
            transfers = transfers,
            privatePaykitHighestReservedReceiveIndexByAddressType = privateReservations,
            publicPaykitLegacyAddresses = reservationRepo
                .quarantinedPublicAddressesSnapshot().toList().takeIf { it.isNotEmpty() },
            paykitGivenAddresses = reservationRepo.givenAddressesSnapshot(),
            paykitSdkBackupState = legacy.paykitSdkBackupState,
            watchOnlyAccounts = watchOnlyAccountSnapshot.accounts,
            watchOnlyAccountAllocationState = watchOnlyAccountSnapshot.allocationState,
            usdtWallet = usdtRepo.get().backupSnapshot(),
            paykitPaymentState = (legacy.paymentState ?: PaykitPaymentStateBackup()).copy(
                pendingProofs = ActiveOnchainAttemptBackup.legacyProofsWithSend(proofs, active, json),
                activeOnchainAttempt = active,
            ),
            paykitWallet = paykitBackedUpRecords.snapshot().takeUnless { it.isEmpty },
        )
        if (reservationRepo.backupStateVersion.value != reservationVersion) throw WalletBackupSnapshotChanged()
        return json.encodeToString(payload).toByteArray()
    }

    /**
     * Restores every backup category. Only WALLET is fatal; the result holds the other categories that were
     * found but could not be restored, so the caller can report an incomplete restore.
     */
    suspend fun performFullRestoreFromLatestBackup(
        onCacheRestored: suspend () -> Unit = {},
        connectionSession: WalletConnectionRecovery.Session? = null,
    ): Result<Set<BackupCategory>> = withContext(ioDispatcher) {
        if (connectionSession == null) {
            return@withContext runSuspendCatching {
                connectionRecovery.withCurrentWallet {
                    performFullRestoreFromLatestBackup(onCacheRestored, it).getOrThrow()
                }
            }
        }
        if (isUsdtRestorePending() && !keychain.exists(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name)) {
            return@withContext restoreUsdtRecoveryAfterLegacyMigration(
                connectionSession,
            ).map { emptySet<BackupCategory>() }
        }
        Logger.debug("Full restore starting", context = TAG)

        _isRestoring.update { true }
        activityUploadCache = ActivityUploadCache()
        cancelReceiveAddressReplacement()

        // Mutated only by the sequential restore steps below, inside this single coroutine.
        val categoriesNeedingRewrite = mutableSetOf<BackupCategory>()
        val failedCategories = mutableSetOf<BackupCategory>()

        val result = try {
            runSuspendCatching {
                // It can be changing the watched address types, which this restores.
                receiveAddressMutex.withLock {}
                val addressReservations = privatePaykitAddressReservationRepo.get()
                val requiresMetadata = walletBackupMutex.withLock {
                    // Drain admitted uploads before arming the restore guards or importing metadata.
                    if (!keychain.exists(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name)) {
                        keychain.upsertString(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name, "")
                    }
                    if (!isUsdtRestorePending()) {
                        keychain.upsertString(Keychain.Key.USDT_PENDING_BACKUP_RESTORE.name, "")
                    }
                    addressReservations.preparePublicAddressRestore()
                }
                connectionSession.replay()
                prepareUsdtRecoveryRestore()
                // Armed before any category, so a restore whose metadata is missing or unreadable holds each rail off
                // invoices from before it too: Spark until the node lists its own sends, and both rails off one Spark
                // hasn't listed, until the Spark operators show it unsent or it expires.
                val restoredAt = currentTimeMillis().milliseconds.inWholeSeconds
                cacheStore.update {
                    it.copy(
                        sparkHistoryUnseededSince = restoredAt,
                        ldkHistoryUnseededSince = restoredAt,
                        sparkRestoredAt = restoredAt,
                        knownChannelCount = null,
                        ldkSendHashesCompleteAt = null,
                    )
                }
                var metadataReceived = false
                val metadataResult = performRestore(BackupCategory.METADATA, failedCategories) { dataBytes ->
                    metadataReceived = true
                    runSuspendCatching {
                        addressReservations.capturePublicAddressRestoreSource(dataBytes)
                        val address = json.parseToJsonElement(String(dataBytes)).jsonObject["cache"]
                            ?.jsonObject?.get("onchainAddress")?.jsonPrimitive?.contentOrNull.orEmpty()
                        addressReservations.restorePublicAddress(address)
                    }.getOrElse { throw PublicAddressRestoreFailed(it) }
                    val restored = restoreMetadataBackup(dataBytes, onCacheRestored)
                    if (restored.needsRewrite) categoriesNeedingRewrite += BackupCategory.METADATA
                    if (!restored.complete) failedCategories += BackupCategory.METADATA
                    restored.createdAt
                }
                if (!metadataReceived) {
                    if (requiresMetadata) {
                        metadataResult.getOrThrow()
                        throw PrivatePaykitAddressReservationError.PublicAddressRestorePending
                    }
                    addressReservations.finishPublicAddressRestoreWithoutMetadata()
                }
                metadataResult.onFailure { if (it is PublicAddressRestoreFailed) throw it }
                val legacyUsdtPayments = restoreUsdtRecovery()
                performRestore(BackupCategory.SETTINGS, failedCategories) { dataBytes ->
                    val parsed = decodeSettingsBackup(String(dataBytes))
                    connectionSession.restoreSettings(parsed)
                    parsed.createdAt
                }
                performRestore(BackupCategory.WIDGETS, failedCategories) { dataBytes ->
                    val parsed = json.decodeFromString<WidgetsBackupV1>(String(dataBytes))
                    widgetsStore.restoreFromBackup(parsed).getOrThrow()
                    parsed.createdAt
                }
                // SETTINGS is optional; preserving explicit local corrections is required.
                connectionSession.replay()
                // Before the slower categories, so the exit data is staged before Spark connects and syncs.
                performRestore(BackupCategory.SPARK_EXIT, failedCategories) { dataBytes ->
                    val parsed = runCatching { json.decodeFromString<SparkExitBackupV1>(String(dataBytes)) }
                        .getOrElse {
                            // A layout this app can't read never becomes readable here, so it is kept for one that can,
                            // and the restore reports the exit data as not restored, its backup status untouched.
                            if (it is IllegalArgumentException) setAsideRejectedExitBackup(dataBytes)
                            throw it
                        }
                    sparkRepo.restoreExitBackup(parsed, backupWalletIndex()).getOrThrow()
                    parsed.createdAt
                }
                val retainedWalletBackup = keychain.loadString(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name)
                if (retainedWalletBackup.isNullOrEmpty()) {
                    var didRestoreWalletBackup = false
                    performRestore(BackupCategory.WALLET) { dataBytes ->
                        didRestoreWalletBackup = true
                        restoreWalletBackup(dataBytes, legacyUsdtPayments)
                    }.getOrThrow()
                    if (!didRestoreWalletBackup) {
                        keychain.delete(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name)
                    }
                } else {
                    val retained = retainedWalletBackup.toByteArray()
                    val createdAt = restoreWalletBackup(retained, legacyUsdtPayments)
                    // The retained copy is the stored one as read, so the first upload doesn't merge it back in. Its
                    // version is unknown: the digest is what tells the client the copy is held here.
                    vssBackupClient.markSeen(BackupCategory.WALLET.name, retained)
                    updateRestoredBackupStatus(BackupCategory.WALLET, createdAt, MergedCopy.of(retained, 0))
                    Logger.info("Restore success for: '${BackupCategory.WALLET}'", context = TAG)
                }
                performRestore(BackupCategory.BLOCKTANK, failedCategories) { dataBytes ->
                    val parsed = decodeBackup<BlocktankBackupV1>(String(dataBytes))
                    blocktankRepo.restoreFromBackup(parsed).getOrThrow()
                    parsed.createdAt
                }
                performRestore(BackupCategory.ACTIVITY, failedCategories) { dataBytes ->
                    val restored = restoreActivityBackup(dataBytes)
                    if (restored.needsRewrite) categoriesNeedingRewrite += BackupCategory.ACTIVITY
                    restored.createdAt
                }

                if (failedCategories.isEmpty()) {
                    Logger.info("Full restore success", context = TAG)
                } else {
                    Logger.warn("Full restore incomplete, failed: '${failedCategories.joinToString()}'", context = TAG)
                }
                failedCategories.toSet()
            }.onSuccess {
                settingsStore.update { it.copy(backupVerified = true) }
            }.onFailure { e ->
                Logger.warn("Full restore error", e, context = TAG)
            }
        } finally {
            _isRestoring.update { false }
        }

        if (result.isSuccess) {
            rewriteMigratedBackups(categoriesNeedingRewrite)
            openPaykitAfterRestore()
        }

        return@withContext result
    }

    suspend fun restoreUsdtRecoveryAfterLegacyMigration(
        connectionSession: WalletConnectionRecovery.Session? = null,
    ): Result<Unit> = withContext(ioDispatcher) {
        runSuspendCatching<Unit> {
            if (connectionSession == null) {
                connectionRecovery.withCurrentWallet {
                    restoreUsdtRecoveryAfterLegacyMigration(it).getOrThrow()
                }
            } else {
                if (!isUsdtRestorePending()) {
                    keychain.upsertString(Keychain.Key.USDT_PENDING_BACKUP_RESTORE.name, "")
                }
                connectionSession.replay()
                prepareUsdtRecoveryRestore()
                restoreUsdtRecovery(retainWallet = false)
                openPaykitAfterRestore()
            }
        }
    }

    // The Paykit wallet waits for the wallet backup, so an open that came before its end has to be made again.
    private fun openPaykitAfterRestore() = paykitWalletService.get().startIfInUse()

    private suspend fun prepareUsdtRecoveryRestore() {
        val recoveryKey = Keychain.Key.USDT_PENDING_BACKUP_RESTORE.name
        if (!isUsdtRestorePending()) keychain.upsertString(recoveryKey, "")
        usdtRepo.get().prepareForRecoveryRestore()
        usdtBackupMutex.withLock { }
        walletBackupMutex.withLock { }
        vssBackupClient.setup().getOrThrow()
    }

    private suspend fun restoreUsdtRecovery(retainWallet: Boolean = true): List<JsonObject> {
        val recoveryKey = Keychain.Key.USDT_PENDING_BACKUP_RESTORE.name
        val retained = keychain.loadString(recoveryKey)?.takeIf { it.isNotEmpty() }
            ?: keychain.loadString(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name)
        val legacyData = retained?.takeIf { it.isNotEmpty() }?.encodeToByteArray()
            ?: vssBackupClient.getObject(BackupCategory.WALLET.name).getOrThrow()?.value
        if (legacyData != null) {
            keychain.upsertString(recoveryKey, legacyData.decodeToString())
            if (retainWallet) {
                keychain.upsertString(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name, legacyData.decodeToString())
            }
        }
        val legacy = legacyData?.let { json.decodeFromString<WalletBackupV1>(it.decodeToString()) }
        val legacyPayments = usdtRecoveryBackup.restore(legacy?.usdtWallet) {
            usdtRepo.get().restoreBackup(it).getOrThrow()
        }
        // Before the recovery counts as finished, so one that can't keep them runs again.
        keepRecoveredUsdtPayments(legacyPayments, legacy)
        keychain.delete(recoveryKey)
        val restoredAt = currentTimeMillis()
        cacheStore.updateBackupStatus(BackupCategory.USDT_RECOVERY) {
            it.copy(running = false, synced = restoredAt, required = restoredAt)
        }
        return legacyPayments
    }

    private suspend fun restoreMetadataBackup(
        dataBytes: ByteArray,
        onCacheRestored: suspend () -> Unit,
    ): RestoredCoreBackup {
        val migration = migrateCoreOwnedBackupFields(
            String(dataBytes),
            mapOf("tagMetadata" to preActivityMetadataRepo::migrateBackupPreActivityMetadataJson),
        )
        val parsed = decodeBackup<MetadataBackupV1>(migration.json)
        val cleanCache = parsed.cache.resetBip21().withoutDeviceOnlyFields() // Force address rotation
        val restoredIndexKeys = cleanCache.sparkExitNextFundingIndexes.keys
        // The backed-up send hashes can predate either rail's latest sends, so each rail's own list seeds them again.
        val restoredAt = currentTimeMillis().milliseconds.inWholeSeconds
        cacheStore.update {
            // The stored copy holds the restored tag rows, so the first write that leaves one out backs up activities.
            val metadataStatus = (it.backupStatuses[BackupCategory.METADATA] ?: BackupItemStatus())
                .copy(heldRowIds = parsed.tagMetadata.tagRowIds())
            cleanCache.copy(
                backupStatuses = it.backupStatuses + (BackupCategory.METADATA to metadataStatus),
                // The rates this install already fetched, so fiat shows until the next poll.
                cachedRates = it.cachedRates,
                sparkHistoryUnseededSince = restoredAt,
                ldkHistoryUnseededSince = restoredAt,
                sparkRestoredAt = restoredAt,
                // A deposit's claim is followed by the install that sent it, never started again from a backup.
                sparkSentDeposits = it.sparkSentDeposits,
                // The node may have told it already, and tells it only once per launch.
                nodeId = it.nodeId,
                // The higher index of each wallet, so an exit never funds from an address an earlier one used.
                sparkExitNextFundingIndexes = SparkExitMath.mergeFundingIndexes(
                    it.sparkExitNextFundingIndexes,
                    cleanCache.sparkExitNextFundingIndexes,
                ),
                // The exit then looks once for funding addresses that still hold coins and nothing watches: each one
                // below the index, and those a scan forward from it finds used, which also moves the index past them.
                sparkExitFundingRecoveryPending = it.sparkExitFundingRecoveryPending + restoredIndexKeys,
            )
        }
        runCatching { restoreSparkExitEarlierAddresses(parsed.sparkExitEarlierAddresses) }
            .onFailure { Logger.warn("Failed to restore the earlier Spark exit addresses", it, context = TAG) }
        Logger.debug("Restored caches: ${jsonLogOf(parsed.cache.withoutPaymentDetails())}", TAG)
        onCacheRestored()
        val persisted = preActivityMetadataRepo.upsertPreActivityMetadata(parsed.tagMetadata.withoutBlankTags())
            .onFailure { Logger.warn("Failed to restore pre-activity metadata", it, context = TAG) }
            .isSuccess
        val sessionRestored = pubkyRepo.restoreSessionBackupState(parsed.pubkySession)
            .onFailure {
                Logger.warn("Failed to restore pubky session backup state", it, context = TAG)
            }
            .isSuccess
        runSuspendCatching { contactPhotos.checkAgain() }
            .onFailure { Logger.warn("Failed to have the stored contact photos checked", it, context = TAG) }
        val editsRestored = pubkyRepo.restoreContactEdits(parsed)
            .onFailure {
                Logger.warn("Failed to restore pubky contact edits", it, context = TAG)
            }
            .isSuccess
        val ringContactsRestored = pubkyRepo.restoreRingContacts(parsed.pubkyRingContacts)
            .onFailure {
                Logger.warn("Failed to restore pubky ring contacts", it, context = TAG)
            }
            .isSuccess
        val deletedContactsRestored = pubkyRepo.addDeletedContacts(parsed.pubkyDeletedContacts)
            .onFailure {
                Logger.warn("Failed to restore deleted pubky contacts", it, context = TAG)
            }
            .isSuccess
        // App-owned, so it takes no part in the Core field migration above and never sets needsRewrite.
        // Restored names wait as pending ones until each wallet is paired again. Failing to store them
        // must not discard the rest of this envelope, which has already been applied by here.
        runSuspendCatching {
            hwWalletStore.applyRenames(parsed.hwWalletRenames.orEmpty())
            hwWalletStore.restoreNames(parsed.hwWalletNames.orEmpty())
        }.onFailure { Logger.warn("Failed to restore hardware wallet names", it, context = TAG) }
        // Unlike a name, a lost mark lets a wired pairing bring back data the user dropped: the copy stays due until
        // its marks are stored.
        val marksRestored = runSuspendCatching {
            hwWalletStore.restoreDroppedJadeWalletIds(parsed.droppedJadeWalletIds.orEmpty())
        }.onFailure { Logger.warn("Failed to restore dropped Jade wallets", it, context = TAG) }.isSuccess
        val complete =
            persisted && sessionRestored && editsRestored && ringContactsRestored && deletedContactsRestored &&
                marksRestored
        Logger.debug("Restored ${parsed.tagMetadata.size} pre-activity metadata", TAG)
        Logger.debug("Restored ${parsed.hwWalletNames.orEmpty().size} hardware wallet names", TAG)

        return RestoredCoreBackup(
            createdAt = parsed.createdAt,
            needsRewrite = migration.changed && complete,
            complete = complete,
        )
    }

    private suspend fun restoreActivityBackup(dataBytes: ByteArray): RestoredCoreBackup {
        val migration = migrateCoreOwnedBackupFields(
            String(dataBytes),
            mapOf(
                "activities" to activityRepo::migrateBackupActivitiesJson,
                "activityTags" to activityRepo::migrateBackupActivityTagsJson,
            ),
        )
        val parsed = decodeBackup<ActivityBackupV1>(migration.json)
        // Failing here reports ACTIVITY as not restored and leaves its stored backup in place.
        activityRepo.restoreFromBackup(parsed).getOrThrow()

        return RestoredCoreBackup(createdAt = parsed.createdAt, needsRewrite = migration.changed)
    }

    private suspend fun restoreWalletBackup(dataBytes: ByteArray, legacyUsdtPayments: List<JsonObject>): Long {
        keychain.upsertString(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name, String(dataBytes))
        val parsed = json.decodeFromString<WalletBackupV1>(String(dataBytes))
        var restoredAttempt: OnchainSendAttempt? = null
        parsed.paykitPaymentState?.activeOnchainAttempt?.let { wire ->
            val walletIndex = backupWalletIndex()
            val attempt = wire.restored(
                Env.network.name.lowercase(),
                vssStoreIdProvider.getBackupWalletBinding(walletIndex),
                WalletScope.default,
                walletIndex,
            )
            val recipient = coreService.validateBitcoinAddress(attempt.address)
            require(!NetworkValidationHelper.isNetworkMismatch(recipient.network.toLdkNetwork(), Env.network)) {
                "Restored payment recipient is on another network"
            }
            check(backupWalletIndex() == walletIndex) { "Backup wallet changed during restore" }
            onchainSendAttemptStore.restoreActive(attempt)
            restoredAttempt = attempt
            check(backupWalletIndex() == walletIndex) { "Backup wallet changed during restore" }
        }
        db.transferDao().upsert(parsed.transfers)
        watchOnlyAccountRepo.restore(
            parsed.watchOnlyAccounts.orEmpty(),
            parsed.watchOnlyAccountAllocationState,
        )
        lightningService.reconcileWatchOnlyAccounts()
        val addressReservationRepo = privatePaykitAddressReservationRepo.get()
        addressReservationRepo.restoreBackup(
            parsed.privatePaykitHighestReservedReceiveIndexByAddressType,
            parsed.publicPaykitLegacyAddresses.orEmpty().toSet(),
            parsed.paykitGivenAddresses.orEmpty(),
        ).getOrThrow()
        // The node this restore starts watches these types from its first scan on.
        addressReservationRepo.monitorReservedAddressTypes()
        cacheStore.update { it.copy(onchainAddress = "", bip21 = "") }
        paykitLegacyBackupStore.exclusively {
            paykitLegacyBackupStore.save(PaykitLegacyBackup.from(parsed).withUsdtPayments(legacyUsdtPayments))
        }
        // A running node can have finished the restored send already: before its proof was here, or before this run put
        // the started one back.
        restoredAttempt?.let { onchainSendAttemptStore.current() }
            ?.takeIf { it.requestId != null && it.localFollowupComplete }
            ?.let { paykitLegacyBackupStore.settleProof(it) }
        parsed.paykitWallet?.let { stored -> paykitWalletBackupStore.update { it + stored } }
        // A node that already runs, as in a retried restore, would watch these types only after its next start.
        if (lightningRepo.get().lightningState.value.nodeLifecycleState.isRunning()) {
            lightningRepo.get().watchMonitoredTypes()
        }
        addressReservationRepo.reconcileReservedIndexesWithLdk()
        keychain.delete(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name)
        // Restore can finish while the node is already Running: no new lifecycle/event is guaranteed.
        restoredAttempt?.let { restored ->
            onchainSendAttemptStore.current()?.takeIf {
                it.attemptId == restored.attemptId && it.walletIndex == restored.walletIndex
            }
        }?.takeIf { it.hasPositiveEvidence && !it.localFollowupComplete }?.let { attempt ->
            runSuspendCatching {
                lightningRepo.get().completeAcceptedOrdinaryFollowup(requireNotNull(attempt.txid))
            }.onFailure {
                Logger.warn("Restored accepted payment remains pending local follow-up", it, context = TAG)
            }
        }
        Logger.debug("Restored ${parsed.transfers.size} transfers", context = TAG)
        return parsed.createdAt
    }

    // Match the actual custom VSS namespace selected by Keychain, then verify its derived binding.
    private suspend fun backupWalletIndex(): Int {
        val index = db.configDao().getAll().first().firstOrNull()?.walletIndex ?: 0L
        require(index in 0..Int.MAX_VALUE.toLong())
        return index.toInt()
    }

    suspend fun getLatestBackupTime(): ULong? {
        val original = vssClients.captureOwner()
        return withContext(ioDispatcher) {
            vssClients.withWallet(original) {
                runCatching {
                    withTimeout(VSS_TIMESTAMP_TIMEOUT) {
                        vssBackupClient.setup().getOrThrow()
                        coroutineScope {
                            LATEST_BACKUP_TIME_CATEGORIES
                                .map { category -> async { getRemoteBackupTimestamp(category) } }
                                .mapNotNull { it.await() }
                                .filter { it > 0uL }
                                .maxOrNull()
                        }
                    }
                }.onFailure { e ->
                    Logger.warn("Failed to get VSS backup timestamp: $e", context = TAG)
                }.getOrNull()
            }
        }
    }

    private suspend fun getRemoteBackupTimestamp(category: BackupCategory): ULong? {
        val item = vssBackupClient.getObject(category.name).getOrNull() ?: return null
        val data = item.value

        @Serializable
        data class BackupWithCreatedAt(val createdAt: Long? = null)

        return runCatching {
            val millis = json.decodeFromString<BackupWithCreatedAt>(String(data)).createdAt ?: return@runCatching null
            (millis / 1000).toULong()
        }.getOrNull()
    }

    fun scheduleFullBackup() {
        Logger.debug("Scheduling backups for all categories", context = TAG)
        val native = try {
            vssClients.captureOwner()
        } catch (_: CancellationException) {
            return
        }
        val requestedGeneration = synchronized(lifecycleLock) { BackupOwner(generation, native) }
        BackupCategory.entries
            .filter { it != BackupCategory.LIGHTNING_CONNECTIONS && it.isUploaded }
            .forEach {
                scheduleBackup(it, requestedGeneration = requestedGeneration)
            }
    }

    /**
     * Fill in wallet ids that predate wallet-scoped activity data before a backup
     * envelope is decoded. Each Core-owned array field is handed to the matching
     * Core migration helper as raw JSON, so the app never edits Core model JSON
     * itself. Records that already carry a wallet id are left unchanged, so this
     * is safe to run on current backups too.
     *
     * A field whose migration fails keeps its original JSON. For an envelope that already carries wallet
     * ids that is a no-op, so a Core failure costs nothing. For a legacy envelope the unmigrated field
     * then fails to decode and the category is skipped, which [performRestore] logs.
     */
    private suspend fun migrateCoreOwnedBackupFields(
        raw: String,
        fieldMigrations: Map<String, suspend (String) -> Result<String>>,
    ): CoreFieldMigration {
        val root = json.parseToJsonElement(raw).jsonObject
        val patched = root.toMutableMap()
        var changed = false

        for ((field, migrate) in fieldMigrations) {
            val element = root[field]
            if (element !is JsonArray) continue

            migrate(element.toString())
                .onSuccess { migratedJson ->
                    // Compare elements, not strings: Core's serializer may reorder keys or reformat
                    // without changing any value.
                    val migratedElement = json.parseToJsonElement(migratedJson)
                    if (migratedElement == element) return@onSuccess

                    patched[field] = migratedElement
                    changed = true
                    Logger.debug("Migrated backup field '$field' to current wallet scope", context = TAG)
                }
                .onFailure { Logger.warn("Failed to migrate backup field '$field'", it, context = TAG) }
        }

        return CoreFieldMigration(json = JsonObject(patched).toString(), changed = changed)
    }

    /**
     * Re-upload the app-owned VSS envelopes whose Core-owned fields were migrated on restore, so future
     * restores decode current wallet-scoped entries without the legacy migration path.
     */
    private suspend fun rewriteMigratedBackups(categories: Set<BackupCategory>) {
        if (categories.isEmpty()) return

        Logger.info("Rewriting migrated backups for: '${categories.joinToString()}'", context = TAG)
        categories.forEach { triggerBackup(it) }
    }

    private suspend fun performRestore(
        category: BackupCategory,
        failedCategories: MutableSet<BackupCategory>? = null,
        restoreAction: suspend (dataBytes: ByteArray) -> Long,
    ): Result<Unit> = runSuspendCatching {
        var createdAtTimestamp = currentTimeMillis()
        var restored: MergedCopy? = null

        vssBackupClient.getObject(category.name)
            .onSuccess { item ->
                if (item == null) {
                    Logger.warn("Restore null for: '$category'", context = TAG)
                } else {
                    createdAtTimestamp = restoreAction(item.value)
                    if (failedCategories?.contains(category) != true) {
                        restored = MergedCopy.of(item.value, item.version)
                        vssBackupClient.markSeen(category.name, item.value)
                    }
                    Logger.info("Restore success for: '$category'", context = TAG)
                }
            }
            .onFailure {
                Logger.debug("Restore error for: '$category'", context = TAG)
            }
            .getOrThrow()

        updateRestoredBackupStatus(category, createdAtTimestamp, restored)
    }.onFailure {
        // Full restore continues after optional category failures, so record them here.
        Logger.warn("Failed to restore: '$category'", it, context = TAG)
        failedCategories?.add(category)
    }

    private suspend fun updateRestoredBackupStatus(
        category: BackupCategory,
        createdAt: Long,
        copy: MergedCopy? = null,
    ) {
        cacheStore.updateBackupStatus(category) { status ->
            val restored = copy?.let { status.copy(mergedVersion = it.version, mergedDigest = it.digest) } ?: status
            if ((category == BackupCategory.WALLET || category == BackupCategory.METADATA) && status.isRequired) {
                restored.copy(running = false)
            } else {
                restored.copy(running = false, synced = createdAt, required = createdAt)
            }
        }
    }

    companion object {
        private const val TAG = "BackupRepo"

        /**
         * The categories whose remote timestamp tells when the wallet was last backed up. The Spark exit data is left
         * out: reading its timestamp downloads data that can reach several MB. [BackupCategory.BLOCKTANK] stays in, no
         * longer uploaded: a wallet whose newest backup holds its old orders still restores from VSS.
         */
        internal val LATEST_BACKUP_TIME_CATEGORIES = BackupCategory.entries.filter {
            it != BackupCategory.LIGHTNING_CONNECTIONS &&
                it != BackupCategory.USDT_RECOVERY &&
                it != BackupCategory.SPARK_EXIT &&
                it != BackupCategory.PAYKIT_STORE
        }

        private const val MINUTE_IN_MS = 60_000
        private const val BACKUP_DEBOUNCE = 5000L // 5 seconds

        /**
         * How many times observing tries to merge the other device's stored copies before waiting for the next
         * start.
         */
        private const val STARTUP_MERGE_ATTEMPTS = 4

        /** The first wait before a failed startup merge is retried; each later wait doubles it. */
        private val STARTUP_MERGE_RETRY_DELAY = 10.seconds

        /** The longest wait before a failed look for the contacts' photos is retried. */
        private val CONTACT_PHOTOS_MAX_RETRY_DELAY = 5.minutes

        /**
         * How long one import of another device's reservations can hold a new receive address, so an offline VSS
         * never holds Receive up.
         */
        private val RESERVATION_IMPORT_WAIT = 5.seconds

        /**
         * How long an address for a contact waits for the backup that records it, so an offline VSS never holds it up.
         */
        private val BACKUP_BEFORE_SENDING_WAIT = 3.seconds

        /**
         * The remote key of exit data Spark can never import, shared with bitkit-ios. A later, different copy goes
         * under this key plus `_` and the first 16 hex digits of its SHA-256; an existing copy is never replaced.
         */
        internal const val SPARK_EXIT_REJECTED_KEY = "SPARK_EXIT_REJECTED"
        private const val REJECTED_DIGEST_HEX_DIGITS = 16

        /** Where exit data Spark can't import is kept: one key per copy, so none replaces another. */
        internal fun rejectedExitKey(data: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
            return SPARK_EXIT_REJECTED_KEY + "_" + digest.take(REJECTED_DIGEST_HEX_DIGITS)
        }

        /** Spark's exit data can reach several MB and changes with every payment, so its uploads are spaced out. */
        private const val SPARK_EXIT_BACKUP_DEBOUNCE = 60_000L

        /** How many times the exit backup merges stored data another device replaced meanwhile before it gives up. */
        private const val EXIT_MERGE_ATTEMPTS = 3

        /** Maximum captures before deferring a changing wallet to the next scheduled backup. */
        private const val WALLET_SNAPSHOT_ATTEMPTS = 3

        private const val BACKUP_CHECK_INTERVAL = 60 * 1000L // 1 minute
        private const val FAILED_BACKUP_CHECK_TIME = 30 * 60 * 1000L // 30 minutes
        private const val FAILED_BACKUP_NOTIFICATION_INTERVAL = 10 * 60 * 1000L // 10 minutes
        private const val SYNC_STATUS_DEBOUNCE = 500L // 500ms debounce for sync status updates
        private val VSS_TIMESTAMP_TIMEOUT = 60.seconds

        /** First wait before retrying a backup that failed on a temporary storage error, doubled per retry. */
        private val TEMPORARY_FAILURE_RETRY_DELAY = 10.seconds

        /** Longest wait between retries, past the Paykit shared-state lock's write cooldown. */
        private val TEMPORARY_FAILURE_RETRY_MAX_DELAY = 5.minutes

        /** Caps the doubling so the shift cannot overflow before the max delay applies. */
        private const val MAX_RETRY_SHIFT = 6

        /**
         * How long a pending restore gates ordinary uploads for. Longer than any restore in practice,
         * short enough that a restore that never returns cannot hold the gate for the session.
         */
        private val RESTORE_PENDING_TIMEOUT_MS = 10.minutes.inWholeMilliseconds
    }
}

private class PublicAddressRestoreFailed(cause: Throwable) : AppError(
    "Failed to retain public address exclusion during restore",
    cause,
)

internal class WalletBackupSnapshotChanged : AppError("Private payment state changed during wallet snapshot")

/** Identity data is unreadable for now: retried with backoff so the backup resumes once it reads again. */
internal class BackupIdentityUnavailable(cause: Throwable? = null) :
    AppError("Paykit identity is unavailable for backup", cause)

internal class SparkExitBackupDeferred : AppError("Spark has not connected and synced yet")

internal class MetadataBackupDeferred :
    AppError("Public address exclusions must be backed up before replacing metadata")

internal class BackupStatusWritePending : AppError("Backup changes could not be recorded")

internal class SparkExitBackupChanged : AppError("Stored Spark exit backup kept changing while it was merged")

/**
 * Result of handing a backup envelope's Core-owned fields to Core for migration.
 *
 * @param json the envelope with every successfully migrated field replaced.
 * @param changed whether any field actually differed, meaning the envelope predates wallet-scoped
 * activity data and its VSS backup should be rewritten.
 */
private data class CoreFieldMigration(
    val json: String,
    val changed: Boolean,
)

/**
 * Outcome of restoring a backup category that embeds Core-owned data.
 *
 * @param createdAt the restored envelope's timestamp, used as the category's synced marker.
 * @param needsRewrite whether the envelope was migrated **and** Core persisted the result, meaning its VSS
 * backup can safely be rewritten with current entries.
 * @param complete false when part of the envelope, such as the Pubky profile session, failed to restore;
 * such an envelope is never rewritten.
 */
private data class RestoredCoreBackup(
    val createdAt: Long,
    val needsRewrite: Boolean,
    val complete: Boolean = true,
)

private class MergeSkipped : AppError("Skipped merging a stored copy during a restore or wipe")

/** The WALLET key of the Paykit v0.1 SDK state. */
private const val PAYKIT_SDK_STATE = "paykitSdkBackupState"

/** The DataStore file Paykit v0.1 kept the receipts it saw sent in. */
private const val PAYKIT_SENT_RECEIPTS_FILE = "paykit_outbound_delivery.json"

/** The DataStore file Paykit v0.1 kept each contact's used payment list in. */
private const val PAYKIT_CACHE_FILE = "private_paykit_cache.json"

/** The WALLET key of the payment state, which carries the on-chain send guard and the Paykit v0.1 fields. */
private const val PAYKIT_PAYMENT_STATE = "paykitPaymentState"

/** The WALLET key of what a restored wallet carries on with Paykit by. */
private const val PAYKIT_WALLET = "paykitWallet"

/** The WALLET key of the addresses each contact got. */
private const val PAYKIT_GIVEN_ADDRESSES = "paykitGivenAddresses"

/** The payment state key of this device's on-chain send in flight. */
private const val ACTIVE_ONCHAIN_ATTEMPT = "activeOnchainAttempt"

/** The payment state key of the proofs a restore resumes sends with. */
private const val PENDING_PROOFS = "pendingProofs"

private fun JsonObject.withField(field: String, value: JsonElement?): JsonObject =
    JsonObject(if (value == null) this - field else this + (field to value))

private fun Map<String, Int>.raisedTo(other: Map<String, Int>): Map<String, Int> =
    this + other.filter { (key, index) -> index >= 0 && index > (this[key] ?: -1) }

private class LocalMergeStateUnavailable(cause: Throwable) : AppError("Failed to read the state to merge into", cause)

/** The WALLET fields the client's rules merge, as the backup spells them; the rest of a copy is left out. */
@Serializable
private data class WalletMergeFields(
    val transfers: List<TransferEntity> = emptyList(),
    val privatePaykitHighestReservedReceiveIndexByAddressType: Map<String, Int>? = null,
    val publicPaykitLegacyAddresses: List<String>? = null,
    val watchOnlyAccountAllocationState: WatchOnlyAccountAllocationState? = null,
)

/** The METADATA fields the client's rules merge that this app keeps, as the backup spells them. */
@Serializable
private data class MetadataMergeFields(
    val cache: CacheMergeFields = CacheMergeFields(),
    val hwWalletNames: Map<String, String>? = null,
    val hwWalletRenames: Map<String, HwWalletRename> = emptyMap(),
)

@Serializable
private data class CacheMergeFields(
    val deletedActivities: List<String> = emptyList(),
    val addressSearchLastUsedReceiveIndexes: Map<String, Int> = emptyMap(),
    val addressSearchLastUsedChangeIndexes: Map<String, Int> = emptyMap(),
    val sparkExitNextFundingIndexes: Map<String, Int> = emptyMap(),
)

internal fun Throwable.isTemporaryBackupFailure(): Boolean = isPubkyTemporarilyUnavailable() || when (this) {
    is BackupClientSetupTimeout,
    is VssMergeException.ClientNotInitialized,
    is VssMergeException.Unavailable,
    is VssMergeException.OutcomeUnknown,
    is VssMergeConflict,
    is BackupIdentityUnavailable,
    is PaykitStoreNotBackedUp,
    is VssException.ConnectionException,
    is VssException.NetworkException,
    is VssException.StoreException,
    is VssException.PutException,
    -> true
    is VssException.UnknownException -> isVssRequestSendFailure(errorDetails, VSS_BACKUP_REQUEST_PATHS)
    is VssException.AuthException -> isVssAuthSendFailure(errorDetails)
    // The merge API wraps every auth error as a read: retry only the auth request that was never sent.
    is VssMergeException.Read -> errorDetails.startsWith(VSS_AUTH_ERROR_PREFIX) &&
        isVssAuthSendFailure(errorDetails.removePrefix(VSS_AUTH_ERROR_PREFIX))
    else -> false
}

/** How the VSS library prints an auth error, as its merge API passes it on in [VssMergeException.Read]. */
private const val VSS_AUTH_ERROR_PREFIX = "Authentication error: "

/** How the VSS library reports an LNURL-auth request that ran past its deadline. */
private const val VSS_AUTH_TIMEOUT = "LNURL authentication timed out"

/** How the VSS library reports an LNURL-auth request that was not sent, from 0.5.26-rc12 without its signed URL. */
private const val VSS_AUTH_SEND_FAILURE = "error sending request"

private fun isVssAuthSendFailure(details: String) =
    details.removePrefix("error performing external request: ").let {
        it == VSS_AUTH_TIMEOUT || it == VSS_AUTH_SEND_FAILURE || isVssRequestSendFailure(it)
    }

/** The VSS requests a backup upload sends: the plain store, read, list and delete calls. */
private val VSS_BACKUP_REQUEST_PATHS = setOf("/putObjects", "/getObject", "/listKeyVersions", "/deleteObject")

private fun isVssRequestSendFailure(details: String, pathSuffixes: Set<String>? = null): Boolean {
    val prefix = "error sending request for url ("
    if (!details.startsWith(prefix) || !details.endsWith(")")) return false
    val url = runCatching { URI(details.removePrefix(prefix).dropLast(1)) }.getOrNull() ?: return false
    return url.scheme in setOf("http", "https") && !url.host.isNullOrEmpty() &&
        (pathSuffixes == null || pathSuffixes.any { url.path.endsWith(it) })
}

/**
 * The cache as the restore log shows it: without the addresses, invoices, payment hashes, payment and activity ids,
 * transaction ids and comments that identify a payment, as support requests attach the log.
 */
internal fun AppCacheData.withoutPaymentDetails() = copy(
    cachedRates = emptyList(),
    onchainAddress = "",
    bolt11 = "",
    bolt11PaymentHash = "",
    bip21 = "",
    usdtDisplayBalance = null,
    deletedActivities = emptyList(),
    detachedActivityContacts = emptySet(),
    hwActivityContacts = emptyMap(),
    pendingBoostActivities = emptyList(),
    backgroundReceive = null,
    quickPayLedger = quickPayLedger?.copy(records = emptyList()),
    pendingLightningMessages = emptyMap(),
    paykitSwapHolds = emptyMap(),
    paykitRequestNotes = emptyMap(),
    paykitPaymentContacts = emptyMap(),
    pendingSparkWithdrawal = null,
    pendingUsdtSpendingSend = null,
    heldUsdtSends = emptyMap(),
    sentSparkWithdrawals = emptyList(),
    sparkSentDeposits = emptyMap(),
    unfinishedPubkySwaps = emptyList(),
    pubkySwapHoldHashes = emptyMap(),
    sparkSendHashes = emptyList(),
    sparkSendExpiries = emptyMap(),
    sparkUncertainSends = emptyMap(),
    sparkSendAttemptIds = emptyMap(),
    sparkSendAttempts = emptyMap(),
    sparkUnsavedOwnFailures = emptySet(),
    ldkSendHashes = emptyList(),
    ldkSendExpiries = emptyMap(),
    ldkUncertainSends = emptySet(),
    ldkFailedSends = emptySet(),
    ldkFailedBeforeUncertain = emptyMap(),
    backupStatuses = backupStatuses.mapValues { (_, status) -> status.copy(heldRowIds = null) },
)
