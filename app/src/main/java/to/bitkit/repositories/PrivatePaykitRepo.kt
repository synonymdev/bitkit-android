package to.bitkit.repositories

import com.synonym.bitkitcore.LightningInvoice
import com.synonym.bitkitcore.Scanner
import com.synonym.paykit.IdentityStatus
import com.synonym.paykit.LinkedPeerState
import com.synonym.paykit.PaykitException
import com.synonym.paykit.PaymentAmountContext
import com.synonym.paykit.PrivatePaymentEndpointReservationInput
import com.synonym.paykit.PrivatePaymentListDeliveryReport
import com.synonym.paykit.PrivatePaymentListReservationUpdateInput
import com.synonym.paykit.PrivatePaymentResolutionState
import com.synonym.paykit.PrivatePaymentResolutionStatus
import com.synonym.paykit.PubkyIdentityCapability
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import org.lightningdevkit.ldknode.PaymentDirection
import org.lightningdevkit.ldknode.PaymentKind
import org.lightningdevkit.ldknode.PaymentStatus
import to.bitkit.App
import to.bitkit.async.appScope
import to.bitkit.data.PrivatePaykitCacheStore
import to.bitkit.data.ProfileRemovalStore
import to.bitkit.data.SettingsStore
import to.bitkit.di.IoDispatcher
import to.bitkit.di.json
import to.bitkit.ext.isPaykitRecoveryRequired
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.onchain.OnchainAddressWait
import to.bitkit.onchain.OnchainReadiness
import to.bitkit.onchain.addressWait
import to.bitkit.onchain.isOnchainWalletWaiting
import to.bitkit.services.CoreService
import to.bitkit.services.ObsoletePaykitContactSync
import to.bitkit.services.PaykitPreparedPrivateContactPayment
import to.bitkit.services.PaykitPrivateContactPaymentResolution
import to.bitkit.services.PaykitSdkOperationLock.Priority
import to.bitkit.services.PaykitSdkService
import to.bitkit.services.PubkyService
import to.bitkit.services.checkPaykitContactSync
import to.bitkit.utils.Logger
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant as KotlinInstant

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTime::class)
@Singleton
class PrivatePaykitRepo @Inject constructor(
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val paykitSdkService: PaykitSdkService,
    private val pubkyService: PubkyService,
    private val cacheStore: PrivatePaykitCacheStore,
    private val settingsStore: SettingsStore,
    private val addressReservationRepo: PrivatePaykitAddressReservationRepo,
    private val lightningRepo: LightningRepo,
    private val sparkRepo: SparkRepo,
    private val walletRepo: WalletRepo,
    private val publicPaykitRepo: PublicPaykitRepo,
    private val paymentRequestRepo: PaykitPaymentRequestRepo,
    private val usdtRepo: UsdtRepo,
    private val coreService: CoreService,
    private val clock: Clock,
    private val profileRemovalStore: ProfileRemovalStore,
    private val onchainReadiness: OnchainReadiness,
) {
    companion object {
        private const val TAG = "PrivatePaykitRepo"
        private const val MAX_RECEIVED_INVOICE_HASHES_PER_CONTACT = 100
        private val privateInvoiceExpiry = 24.hours
        private val invoiceRefreshBuffer = 30.minutes
        private val unavailableLinkRetryDelay = 5.minutes

        /** Admission window for Interactive retries after explicit contact linking. */
        private val explicitLinkRetryWindow = 20.seconds

        // Private links can finish after a contact is added on the other device;
        // keep draining long enough for staggered mutual adds.
        private val privateMessageDrainRetryDelays = listOf(
            1.seconds,
            3.seconds,
            8.seconds,
            20.seconds,
            45.seconds,
            90.seconds,
        )
        private val paymentListRetryDelays = List(14) { 2.seconds }
        private val privatePaymentResolutionRetryDelays = listOf(1.seconds, 3.seconds, 8.seconds)

        fun isDuplicatePaymentError(error: Throwable): Boolean =
            PrivatePaykitErrorClassifier.isDuplicatePaymentError(error)
    }

    private val publicationMutex = Mutex()
    private val claimMutex = Mutex()
    private val serializedDispatcher = ioDispatcher.limitedParallelism(1)
    private val retryScope = appScope(serializedDispatcher, TAG)
    private val isContactPreparationActive = MutableStateFlow(false)
    private val paymentPublishJobs = ConcurrentHashMap<String, Job>()
    private val knownSavedContactKeys = mutableSetOf<String>()
    private val pendingPreparationKeys = mutableSetOf<String>()
    private var activePreparationKeys = emptySet<String>()
    private val activeLinkPreparations = mutableMapOf<String, CompletableDeferred<LinkedPeerState?>>()
    private var preparationJob: Job? = null
    private var preparationGeneration = 0
    private val profileDeletionPauses = mutableSetOf<ProfileDeletionPause>()
    private var recoveryPending = true
    private val _isProfileDeletionInProgress = MutableStateFlow(true)
    val isProfileDeletionInProgress = _isProfileDeletionInProgress.asStateFlow()
    private val profileRecoveryReady = CompletableDeferred<Unit>()

    private var pendingLightningRefresh: LightningRefresh? = null
    private val unavailableLinkRetryAt = mutableMapOf<String, KotlinInstant>()
    private var state: PrivatePaykitState? = null
    private val pendingMessageDrainRetries = mutableMapOf<String, PrivateMessageDrainRetry>()
    private var pendingMessageDrainRead: PrivateMessageDrainRead? = null

    private class LightningRefresh(
        val owner: PrivatePaykitState,
        val remainingKeys: MutableSet<String>,
        val isStillCurrent: (() -> Boolean)?,
    )

    private class PrivateMessageDrainRead(val identity: String, val generation: Int) {
        val retries = mutableSetOf<PrivateMessageDrainRetry>()
        lateinit var result: Deferred<PrivateMessageDrainState?>
    }

    private data class PrivateMessageDrainState(
        val linkedPeers: Map<String, LinkedPeerState>,
        val pendingOutbound: Set<String>,
    )

    private class PrivateMessageDrainRetry(
        val publicKey: String,
        val identity: String,
        val generation: Int,
    ) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<PrivateMessageDrainRetry>

        val wake = Channel<Unit>(Channel.CONFLATED)
        var job: Job? = null
        var interactiveUntil: KotlinInstant? = null
        var prepareEndpoints = false
        var refreshReadiness = false
        var isMissing = false

        fun stopIfUnavailable(counterparty: String, error: Throwable) {
            if (publicKey == counterparty && error is PaykitException.NotFound) {
                prepareEndpoints = false
                refreshReadiness = false
                isMissing = true
            }
        }

        fun recordQueuedPublication(report: PrivatePaymentListDeliveryReport, publicationWindow: KotlinInstant?) {
            if (interactiveUntil == publicationWindow &&
                report.queued.any { PubkyPublicKeyFormat.matches(it.counterparty, publicKey) }
            ) {
                prepareEndpoints = false
            }
        }

        fun stopIfBlocked(state: LinkedPeerState?) {
            if (state == LinkedPeerState.BLOCKED) {
                prepareEndpoints = false
                refreshReadiness = false
            }
        }
    }

    private data class PrivateLinkPreparation(
        val publicKeys: List<String>,
        val linkRetryKeys: List<String>,
    )

    private data class PrivatePublicationPreparation(
        val updates: List<PrivatePaymentListReservationUpdateInput>,
        val firstError: Throwable?,
    )

    private data class PrivateEndpointCleanupPreparation(
        val clearedRetryKeys: List<String>,
        val failedPublicKeys: Set<String>,
        val firstError: Throwable?,
    )

    private data class NormalizedPublicKeyBatch(
        val normalizedKeys: List<String>,
        val invalidKeys: Set<String>,
    )

    private data class PublishedEndpointCleanupState(
        val remoteEndpoints: List<StoredPaymentEntry>,
        val localInvoice: StoredInvoice?,
        val hasPublishedPrivatePaymentList: Boolean,
    )

    private val _backupStateVersion = MutableStateFlow(0L)
    val backupStateVersion: StateFlow<Long> = _backupStateVersion.asStateFlow()

    init {
        retryScope.launch {
            profileRemovalStore.pending.collect { pending ->
                recoveryPending = pending
                _isProfileDeletionInProgress.value = pending || profileDeletionPauses.isNotEmpty()
                profileRecoveryReady.complete(Unit)
            }
        }
    }

    suspend fun reconcileReservedReceiveIndexes(): Result<Unit> =
        addressReservationRepo.reconcileReservedIndexesWithLdk()

    suspend fun hasPrivatePaymentAccess(): Boolean = paykitSdkService.hasPrivatePaymentAccess()

    suspend fun prepareSavedContacts(
        publicKeys: Collection<String>,
        requireImmediatePublication: Boolean = false,
    ): Result<Unit> = withContext(serializedDispatcher) {
        runSuspendCatching {
            val generation = preparationGeneration
            val keys = rememberSavedContacts(publicKeys, replacing = true)
            if (!canPublishPrivateEndpoints()) {
                prepareRelevantPrivateLinksIfAvailable(keys, "prepare", generation)
                if (requireImmediatePublication && keys.isNotEmpty()) throw PrivatePaykitError.PrivateUnavailable
                return@runSuspendCatching
            }

            addressReservationRepo.reconcileReservedIndexesWithLdk().getOrThrow()
            publishLocalEndpoints(
                publicKeys = keys,
                reason = "prepare",
                requireImmediatePublication = requireImmediatePublication,
            ).getOrThrow()
        }
    }

    suspend fun enableSharingAndPrepareSavedContacts(
        savedPublicKeys: () -> Collection<String>,
        isStillCurrent: (() -> Boolean)? = null,
    ): Result<Unit> = withContext(serializedDispatcher) {
        runContactSync {
            checkPaykitContactSync(isStillCurrent)
            updateContactSharingCleanupPending(false, isStillCurrent)
            checkPaykitContactSync(isStillCurrent)
            val keys = rememberSavedContacts(savedPublicKeys(), replacing = true)
            scheduleContactPreparation(keys)
        }
    }

    suspend fun scheduleSavedContactPreparation(
        publicKeys: Collection<String>,
        isStillCurrent: (() -> Boolean)? = null,
    ): Result<Unit> =
        withContext(serializedDispatcher) {
            runContactSync {
                checkPaykitContactSync(isStillCurrent)
                val keys = rememberSavedContacts(publicKeys, replacing = true)
                scheduleContactPreparation(keys)
            }
        }

    suspend fun awaitContactPreparation(): Unit = withContext(serializedDispatcher) {
        preparationJob?.join()
    }

    fun setContactPreparationActive(active: Boolean) {
        isContactPreparationActive.update { active }
    }

    private suspend fun awaitContactPreparationActive(priority: Priority) {
        if (priority != Priority.Ordered) isContactPreparationActive.first { it }
        currentCoroutineContext()[PrivateMessageDrainRetry]?.let {
            val isRemovedExplicitContact = it.interactiveUntil != null && it.publicKey !in knownSavedContactKeys
            if (it.generation != preparationGeneration || pendingMessageDrainRetries[it.publicKey] !== it ||
                isRemovedExplicitContact
            ) {
                throw CancellationException("Contact preparation invalidated")
            }
        }
    }

    private suspend fun contactPreparationPriority(priority: Priority): Priority {
        awaitContactPreparationActive(priority)
        val retry = currentCoroutineContext()[PrivateMessageDrainRetry]
        val admittedPriority = when (retry) {
            null -> priority
            else -> if (retry.interactiveUntil?.let { it > clock.now() } == true) {
                Priority.Interactive
            } else {
                Priority.Background
            }
        }
        paykitSdkService.checkRefreshAdmission(admittedPriority)
        return admittedPriority
    }

    private suspend fun scheduleContactPreparation(
        publicKeys: Collection<String>,
        forceRefreshLightning: Boolean = false,
        requeueActive: Boolean = false,
    ) {
        if (isDeletingProfile()) return
        pendingPreparationKeys.addAll(
            publicKeys.filter { requeueActive || forceRefreshLightning || it !in activePreparationKeys }
        )
        if (preparationJob?.isActive == true || pendingPreparationKeys.isEmpty()) return
        preparationJob = retryScope.launch {
            try {
                while (pendingPreparationKeys.isNotEmpty()) {
                    awaitContactPreparationActive(Priority.Background)
                    if (pendingPreparationKeys.isEmpty()) break
                    val keys = pendingPreparationKeys.intersect(knownSavedContactKeys)
                    pendingPreparationKeys.clear()
                    activePreparationKeys = keys
                    val generation = preparationGeneration
                    runSuspendCatching {
                        paykitSdkService.checkRefreshAdmission(Priority.Background)
                        if (isContactSharingCleanupPending()) return@runSuspendCatching
                        if (canPublishPrivateEndpoints(priority = Priority.Background)) {
                            addressReservationRepo.reconcileReservedIndexesWithLdk().getOrThrow()
                            if (generation != preparationGeneration) return@runSuspendCatching
                            publishLocalEndpoints(
                                keys,
                                "contact preparation",
                                priority = Priority.Background,
                            ).getOrThrow()
                        } else {
                            prepareRelevantPrivateLinksIfAvailable(
                                keys,
                                "contact preparation",
                                generation,
                                Priority.Background,
                            )
                        }
                    }.onFailure {
                        if (it == PaykitPaymentRequestError.OperationInProgress) {
                            if (generation == preparationGeneration && !isDeletingProfile()) {
                                pendingPreparationKeys.addAll(keys.intersect(knownSavedContactKeys))
                                activePreparationKeys = emptySet()
                                delay(privateMessageDrainRetryDelays.first())
                            }
                        } else {
                            Logger.warn("Failed to prepare private Paykit contacts", it, context = TAG)
                        }
                    }
                    activePreparationKeys = emptySet()
                }
            } finally {
                activePreparationKeys = emptySet()
                preparationJob = null
            }
        }
    }

    private fun invalidateContactPreparation() {
        preparationGeneration += 1
        pendingPreparationKeys.clear()
        activePreparationKeys = emptySet()
        activeLinkPreparations.clear()
        clearPendingMessageDrainRetries()
    }

    internal class ProfileDeletionPause internal constructor()

    internal suspend fun beginProfileDeletion(): ProfileDeletionPause {
        val pause = ProfileDeletionPause()
        try {
            withContext(serializedDispatcher) {
                profileDeletionPauses.add(pause)
                _isProfileDeletionInProgress.value = true
                invalidateContactPreparation()
            }
            return pause
        } catch (error: Throwable) {
            // Cancellation can discard the return dispatch after the pause was already installed.
            withContext(NonCancellable) { endProfileDeletion(pause) }
            throw error
        }
    }

    internal suspend fun endProfileDeletion(pause: ProfileDeletionPause) = withContext(serializedDispatcher) {
        profileDeletionPauses.remove(pause)
        _isProfileDeletionInProgress.value = recoveryPending || profileDeletionPauses.isNotEmpty()
    }

    internal suspend fun <T> withProfileDeletionPaused(
        operation: suspend (ProfileDeletionPause) -> T,
    ): T {
        val pause = beginProfileDeletion()
        try {
            return operation(pause)
        } finally {
            withContext(NonCancellable) { endProfileDeletion(pause) }
        }
    }

    suspend fun refreshSavedContactEndpoints(
        publicKey: String,
        savedPublicKeys: Collection<String>,
        identity: String? = null,
        isStillCurrent: (() -> Boolean)? = null,
    ): Result<Unit> =
        withContext(serializedDispatcher) {
            runContactSync {
                val normalizedKey = normalizedPublicKey(publicKey) ?: return@runContactSync
                if (isDeletingProfile() || isContactSharingCleanupPending()) return@runContactSync
                checkPaykitContactSync(isStillCurrent)
                rememberSavedContacts(savedPublicKeys + normalizedKey, replacing = false)
                schedulePendingPrivateMessageDrainRetries(
                    "refresh",
                    listOf(normalizedKey),
                    explicit = true,
                    identity = identity,
                )
            }
        }

    /** Queues a fresh list for a saved contact, superseding an empty one a failed deletion left queued. */
    suspend fun republishSavedContactEndpoints(publicKey: String) = withContext(serializedDispatcher) {
        runSuspendCatching {
            val normalizedKey = normalizedPublicKey(publicKey) ?: return@runSuspendCatching
            if (isDeletingProfile() || isContactSharingCleanupPending()) return@runSuspendCatching
            rememberSavedContacts(listOf(normalizedKey), replacing = false)
            scheduleContactPreparation(listOf(normalizedKey), requeueActive = true)
        }.onFailure {
            Logger.warn("Failed to republish private Paykit endpoints for '${redacted(publicKey)}'", it, context = TAG)
        }
        Unit
    }

    suspend fun refreshKnownSavedContactEndpoints(
        reason: String,
        forceRefreshLightning: Boolean = false,
        requeueActive: Boolean = false,
        isStillCurrent: (() -> Boolean)? = null,
    ): Result<Unit> = withContext(serializedDispatcher) {
        runSuspendCatching {
            if (isStillCurrent?.invoke() == false) return@runSuspendCatching
            if (forceRefreshLightning) {
                val owner = ensureState()
                if (isStillCurrent?.invoke() == false) return@runSuspendCatching
                pendingLightningRefresh = LightningRefresh(owner, knownSavedContactKeys.toMutableSet(), isStillCurrent)
            }
            scheduleContactPreparation(knownSavedContactKeys.toList(), forceRefreshLightning, requeueActive)
        }.onFailure {
            Logger.warn("Failed to refresh private Paykit endpoints for '$reason'", it, context = TAG)
        }
    }

    suspend fun retryPendingEndpointRemoval(
        savedPublicKeys: Collection<String>,
        isStillCurrent: (() -> Boolean)? = null,
    ): Result<Unit> = withContext(serializedDispatcher) {
        runContactSync {
            checkPaykitContactSync(isStillCurrent)
            if (isDeletingProfile()) return@runContactSync
            profileRemovalStore.requireNoPending()
            val settings = settingsStore.data.first()
            val hasDisabledPublications = !settings.sharesPrivatePaykitEndpoints && hasPublishedPrivateEndpoints()
            val cleanupPending = isContactSharingCleanupPending()
            if (cleanupPending || hasDisabledPublications) {
                if (!cleanupPending) updateContactSharingCleanupPending(true, isStillCurrent)
                removePublishedEndpoints(isStillCurrent).getOrThrow()
                clearUnsavedContactState(savedPublicKeys, isStillCurrent).getOrThrow()
                syncPaykitAppAfterCleanup(isStillCurrent).getOrThrow()
                checkPaykitContactSync(isStillCurrent)
                updateContactSharingCleanupPending(false, isStillCurrent)
            }
            retryPendingDeletedContactEndpointRemoval(savedPublicKeys, isStillCurrent).getOrThrow()
        }.onFailure {
            Logger.warn("Failed to retry pending Paykit contact endpoint removal", it, context = TAG)
        }
    }

    suspend fun pruneUnsavedContactState(
        savedPublicKeys: Collection<String>,
        isStillCurrent: (() -> Boolean)? = null,
    ): Result<Unit> = withContext(serializedDispatcher) {
        runContactSync {
            checkPaykitContactSync(isStillCurrent)
            val contacts = ensureState().contacts
            checkPaykitContactSync(isStillCurrent)
            val savedKeys = rememberSavedContacts(savedPublicKeys, replacing = true).toSet()
            val staleKeys = contacts.keys.filter { it !in savedKeys }
            removeSavedContacts(staleKeys, isStillCurrent).getOrThrow()
            checkPaykitContactSync(isStillCurrent)
            addressReservationRepo.clearContactAssignments(savedKeys, isStillCurrent)
        }
    }

    suspend fun removeSavedContact(publicKey: String): Result<Unit> = removeSavedContacts(listOf(publicKey))

    suspend fun removeSavedContacts(
        publicKeys: Collection<String>,
        isStillCurrent: (() -> Boolean)? = null,
    ): Result<Unit> = withContext(serializedDispatcher) {
        runContactSync {
            checkPaykitContactSync(isStillCurrent)
            val keys = publicKeys.mapNotNull(::normalizedPublicKey).toSet()
            if (keys.isEmpty()) return@runContactSync
            knownSavedContactKeys.removeAll(keys)
            pendingPreparationKeys.removeAll(keys)
            keys.forEach { pendingMessageDrainRetries.remove(it)?.job?.cancel() }
            keys.forEach(unavailableLinkRetryAt::remove)
            if (!isDeletingProfile()) {
                removePublishedEndpoints(keys, isStillCurrent).onFailure {
                    checkPaykitContactSync(isStillCurrent)
                    updateDeletedContactCleanupPending(keys, true, isStillCurrent)
                    Logger.warn("Failed to remove private Paykit endpoints for deleted contacts", it, context = TAG)
                }.getOrThrow()
            }
            clearContactStates(keys, isStillCurrent)
            checkPaykitContactSync(isStillCurrent)
            addressReservationRepo.removeContactAssignments(keys, isStillCurrent)
            if (!isDeletingProfile()) updateDeletedContactCleanupPending(keys, false, isStillCurrent)
        }
    }

    private suspend fun runContactSync(block: suspend () -> Unit): Result<Unit> = try {
        runSuspendCatching { block() }
    } catch (_: ObsoletePaykitContactSync) {
        Result.success(Unit)
    }

    suspend fun disableSharingAndPruneUnsavedContactState(
        savedPublicKeys: Collection<String>,
        isStillCurrent: (() -> Boolean)? = null,
    ): Result<Unit> =
        withContext(serializedDispatcher) {
            runContactSync {
                checkPaykitContactSync(isStillCurrent)
                updateContactSharingCleanupPending(true, isStillCurrent)
                removePublishedEndpoints(isStillCurrent).getOrThrow()
                clearUnsavedContactState(savedPublicKeys, isStillCurrent).getOrThrow()
                syncPaykitAppAfterCleanup(isStillCurrent).getOrThrow()
                checkPaykitContactSync(isStillCurrent)
                updateContactSharingCleanupPending(false, isStillCurrent)
            }
        }

    suspend fun setContactSharingCleanupPending(isPending: Boolean): Result<Unit> =
        withContext(serializedDispatcher) {
            runSuspendCatching {
                updateContactSharingCleanupPending(isPending)
            }
        }

    suspend fun removePublishedEndpointsForCleanup(context: String): Result<Unit> =
        removePublishedEndpointsForCleanup(context, deferAppSync = false)

    suspend fun removePublishedEndpointsForCleanup(
        context: String,
        deferAppSync: Boolean,
    ): Result<Unit> = removePublishedEndpointsForCleanup(context, deferAppSync, requireAcknowledgement = false)

    suspend fun removePublishedEndpointsForProfileRemoval(onAcknowledged: () -> Unit = {}): Result<Unit> =
        removePublishedEndpointsForCleanup(
            "profile removal",
            deferAppSync = true,
            requireAcknowledgement = true,
            onAcknowledged = onAcknowledged,
        )

    private suspend fun removePublishedEndpointsForCleanup(
        context: String,
        deferAppSync: Boolean,
        requireAcknowledgement: Boolean,
        onAcknowledged: (() -> Unit)? = null,
    ): Result<Unit> = withContext(serializedDispatcher) {
        runSuspendCatching {
            updateContactSharingCleanupPending(true)
            removePublishedEndpoints(
                requireAcknowledgement = requireAcknowledgement,
                onAcknowledged = onAcknowledged,
            ).getOrThrow()
            if (!deferAppSync) {
                syncPaykitAppAfterCleanup().getOrThrow()
                updateContactSharingCleanupPending(false)
            }
        }.onFailure {
            updateContactSharingCleanupPending(true)
            Logger.warn("Failed to remove private Paykit endpoints during '$context'", it, context = TAG)
        }
    }

    suspend fun closeAndClear(): Result<Unit> = withContext(serializedDispatcher) {
        runSuspendCatching {
            profileRemovalStore.requireAccess()
            pendingLightningRefresh = null
            invalidateContactPreparation()
            publicationMutex.withLock {
                clearLocalPaymentState()
                paykitSdkService.clearState()
                notifyBackupStateChanged()
            }
        }
    }

    /** An abandoned withdrawal may still own the publication lock when the remote wait ends. */
    internal suspend fun awaitPublicationIdle() {
        publicationMutex.withLock { }
    }

    /** Native sign-out already reset the SDK; complete only the local state owned by this removal. */
    internal suspend fun finishProfileRemoval(pause: ProfileDeletionPause): Result<Unit> =
        withContext(serializedDispatcher) {
            runSuspendCatching {
                profileRemovalStore.requireCompletionAccess()
                check(pause in profileDeletionPauses) { "Profile removal has already finished" }
                pendingLightningRefresh = null
                invalidateContactPreparation()
                publicationMutex.withLock {
                    check(pause in profileDeletionPauses) { "Profile removal has already finished" }
                    profileRemovalStore.withReceiptCleanup {
                        paymentRequestRepo.invalidateReceivedPaymentContacts()
                        clearLocalPaymentState()
                    }
                    notifyBackupStateChanged()
                }
            }
        }

    /** Retry a complete WALLET capture only after durable removal recovery has been acknowledged. */
    internal suspend fun notifyProfileRemovalCompleted(pause: ProfileDeletionPause) = withContext(
        serializedDispatcher
    ) {
        check(pause in profileDeletionPauses) { "Profile removal has already finished" }
        notifyBackupStateChanged()
    }

    private suspend fun clearLocalPaymentState() {
        clearPendingMessageDrainRetries()
        knownSavedContactKeys.clear()
        unavailableLinkRetryAt.clear()
        state = PrivatePaykitState()
        cacheStore.reset()
        addressReservationRepo.clearContactAssignments(excludingPublicKeys = emptySet())
    }

    /**
     * Opens a payment to the saved contact [publicKey]. A contact with a private payment path is only paid
     * privately: when that path is not ready yet the result is [PublicPaykitPaymentResult.PrivateLinkPending], never
     * a payment to its public endpoints. Only a contact without any private payment path, including a missing
     * Noise key authorization, is paid through its public endpoints. While this wallet's own identity can only make
     * public payments, a contact without any private payment record is paid publicly and one with such a record fails
     * instead. A key that is not a saved contact is paid publicly, as is a key not registered yet while this wallet
     * has no identity.
     */
    suspend fun beginSavedContactPayment(publicKey: String): Result<PublicPaykitPaymentResult> =
        withContext(serializedDispatcher) {
            runSuspendCatching {
                val normalizedKey = savedContact(publicKey)
                    ?: return@runSuspendCatching publicPaykitRepo.beginPayment(publicKey).getOrThrow()
                if (!hasPrivatePaymentPath(normalizedKey)) {
                    Logger.info("Using public Paykit resolution for '${redacted(normalizedKey)}'", context = TAG)
                    return@runSuspendCatching publicPaykitRepo.beginPayment(normalizedKey).getOrThrow()
                }
                beginSavedContactPaymentWithRetry(normalizedKey)
            }
        }

    suspend fun beginPaymentRequest(request: PaykitPaymentRequest): Result<PublicPaykitPaymentResult> =
        withContext(serializedDispatcher) {
            runSuspendCatching {
                if (request.isExpired(clock.now())) throw PaykitPaymentRequestError.RequestExpired
                val publicKey = normalizedPublicKey(request.counterparty) ?: throw PrivatePaykitError.InvalidPublicKey
                beginContactPayment(publicKey, request).getOrThrow()
            }
        }

    suspend fun beginPaymentRequestWaitingForUpdatedList(
        request: PaykitPaymentRequest,
    ): Result<PublicPaykitPaymentResult> = runSuspendCatching {
        var result = beginPaymentRequest(request).getOrThrow()
        for (retryDelay in paymentListRetryDelays) {
            if (result != PublicPaykitPaymentResult.WaitingForUpdatedPaymentList) return@runSuspendCatching result
            delay(retryDelay)
            result = beginPaymentRequest(request).getOrThrow()
        }
        result
    }

    /**
     * Resolves the payee's current private endpoint for an automatic Allowance payment. Only endpoints that the
     * Allowance and the request both accept qualify, and only ones this wallet can pay without asking: a bolt11
     * invoice for exactly the requested amount (or amount-less), or an unused on-chain address. Public endpoints
     * are never used. Returns null when nothing qualifies.
     */
    suspend fun resolveAllowancePayment(
        request: PaykitPaymentRequest,
        eligibleIdentifiers: List<String>,
    ): Result<PrivatePaykitAllowancePayment?> = withContext(serializedDispatcher) {
        runSuspendCatching {
            if (request.isExpired(clock.now())) return@runSuspendCatching null
            val publicKey = normalizedPublicKey(request.counterparty) ?: return@runSuspendCatching null
            val consumedVersion = ensureState().contacts[publicKey]?.consumedPrivatePaymentListVersion
            val prepared = paykitSdkService.prepareAndResolvePrivatePaymentRequest(
                counterparty = publicKey,
                paymentRequestId = request.paymentRequestId,
                afterPrivatePaymentListVersion = consumedVersion,
            )
            val resolution = prepared.resolution
            if (
                resolution.state == PrivatePaymentResolutionState.RECOVERY_PENDING ||
                resolution.status == PrivatePaymentResolutionStatus.WAITING_FOR_UPDATED_PAYMENT_LIST
            ) {
                // The last list was already paid from; a new one arrives once the payee sees that payment settle.
                schedulePendingPrivateMessageDrainRetries(
                    reason = "allowance payment",
                    retryKeys = listOf(publicKey),
                )
                throw PaykitAllowanceError.PaymentListPending
            }
            val paymentListVersion = resolution.privatePaymentListVersion ?: return@runSuspendCatching null

            val eligible = eligibleIdentifiers.toSet() intersect request.acceptedPaymentEndpointIdentifiers.toSet()
            val candidates = prepared.resolution.payableEndpoints
                .mapNotNull { PublicPaykitRepo.parseContactEndpoint(it.identifier, it.payload)?.copy(appId = it.appId) }
                .filter {
                    it.methodId.rawValue in eligible && (it.methodId == MethodId.Bolt11 || it.methodId.isOnchain)
                }
            val payable = privatePayableEndpoints(candidates, publicKey, allowUsedOnchainAddress = false)
            allowancePayment(
                request = request,
                payable = payable,
                paymentListVersion = paymentListVersion,
            )
        }
    }

    private suspend fun allowancePayment(
        request: PaykitPaymentRequest,
        payable: List<Endpoint>,
        paymentListVersion: ULong,
    ): PrivatePaykitAllowancePayment? = PublicPaykitRepo.payablePreferenceOrder
        .mapNotNull { methodId -> payable.firstOrNull { it.methodId == methodId } }
        .firstNotNullOfOrNull { allowancePayment(request, it, paymentListVersion) }

    private suspend fun allowancePayment(
        request: PaykitPaymentRequest,
        endpoint: Endpoint,
        paymentListVersion: ULong,
    ): PrivatePaykitAllowancePayment? {
        val appId = endpoint.appId ?: return null
        val context = PrivatePaykitPaymentContext(
            paymentAppsByEndpoint = mapOf(endpoint.methodId.rawValue to appId),
            paymentListVersion = paymentListVersion,
        )
        if (endpoint.methodId != MethodId.Bolt11) {
            return PrivatePaykitAllowancePayment(
                endpoint = endpoint,
                appId = appId,
                context = context,
                lightningPaymentHash = null,
                lightningInvoiceHasAmount = false,
            )
        }
        val invoice = runSuspendCatching { (coreService.decode(endpoint.value) as? Scanner.Lightning)?.invoice }
            .getOrNull()
            ?: return null
        if (!request.acceptsLightningInvoiceAmountSats(invoice.amountSatoshis)) return null
        return PrivatePaykitAllowancePayment(
            endpoint = endpoint,
            appId = appId,
            context = context,
            lightningPaymentHash = invoice.paymentHash.toHex().lowercase(),
            lightningInvoiceHasAmount = invoice.amountSatoshis != 0uL,
        )
    }

    suspend fun consumePrivatePaymentList(
        publicKey: String,
        context: PrivatePaykitPaymentContext,
    ): Result<Unit> = consumePrivatePaymentList(publicKey, context, owner = null)

    /** Consumes the payment list for [owner], so only a release by the same owner gives it back. */
    suspend fun consumePrivatePaymentList(
        publicKey: String,
        context: PrivatePaykitPaymentContext,
        owner: String?,
    ): Result<Unit> = withContext(serializedDispatcher) {
        // The claim is reset before it is persisted; a release or consume must not see it until the write settles.
        claimMutex.withLock {
            runSuspendCatching {
                val normalizedKey = normalizedPublicKey(publicKey) ?: throw PrivatePaykitError.InvalidPublicKey
                val paymentListVersion = context.paymentListVersion ?: return@runSuspendCatching
                val contactState = ensureState().contacts.getOrPut(normalizedKey) { ContactState() }
                val consumedVersion = contactState.consumedPrivatePaymentListVersion
                if (consumedVersion != null && paymentListVersion <= consumedVersion) {
                    throw PrivatePaykitError.PaymentListAlreadyConsumed
                }

                val previousEndpoints = contactState.remoteEndpoints
                val previousOwner = contactState.consumedPrivatePaymentListOwner
                contactState.consumedPrivatePaymentListVersion = paymentListVersion
                contactState.consumedPrivatePaymentListOwner = owner
                contactState.remoteEndpoints = emptyList()
                try {
                    persistState(markWalletBackup = true)
                } catch (error: Throwable) {
                    contactState.consumedPrivatePaymentListVersion = consumedVersion
                    contactState.consumedPrivatePaymentListOwner = previousOwner
                    contactState.remoteEndpoints = previousEndpoints
                    throw error
                }
                Logger.info(
                    "Consumed private Paykit payment list version $paymentListVersion " +
                        "for '${redacted(normalizedKey)}'",
                    context = TAG,
                )
            }
        }
    }.onFailure {
        Logger.warn("Failed to consume private Paykit payment details", it, context = TAG)
    }

    suspend fun releasePrivatePaymentList(
        publicKey: String,
        context: PrivatePaykitPaymentContext,
    ): Result<Unit> = releasePrivatePaymentList(publicKey, context, owner = null)

    suspend fun releasePrivatePaymentList(
        publicKey: String,
        context: PrivatePaykitPaymentContext,
        owner: String?,
    ): Result<Unit> = releasePrivatePaymentListVersion(
        publicKey,
        context.paymentListVersion,
        context.previousPaymentListVersion,
        owner,
    )

    /** Gives back the payment list only when [owner] consumed it, so a release never undoes another payment's claim. */
    suspend fun releasePrivatePaymentListVersion(
        publicKey: String,
        paymentListVersion: ULong?,
        previousPaymentListVersion: ULong? = null,
        owner: String? = null,
    ): Result<Unit> = withContext(serializedDispatcher) {
        // The claim is reset before it is persisted; a release or consume must not see it until the write settles.
        claimMutex.withLock {
            runSuspendCatching {
                val normalizedKey = normalizedPublicKey(publicKey) ?: throw PrivatePaykitError.InvalidPublicKey
                if (paymentListVersion == null) return@runSuspendCatching
                val contactState = ensureState().contacts[normalizedKey] ?: return@runSuspendCatching
                val consumedVersion = contactState.consumedPrivatePaymentListVersion
                if (consumedVersion != paymentListVersion) return@runSuspendCatching
                val consumedOwner = contactState.consumedPrivatePaymentListOwner
                if (consumedOwner != owner) return@runSuspendCatching

                if (previousPaymentListVersion != null && previousPaymentListVersion >= paymentListVersion) {
                    throw PaykitPaymentRequestError.RequestUnavailable
                }
                contactState.consumedPrivatePaymentListVersion = previousPaymentListVersion
                contactState.consumedPrivatePaymentListOwner = null
                try {
                    persistState(markWalletBackup = true)
                } catch (error: Throwable) {
                    contactState.consumedPrivatePaymentListVersion = consumedVersion
                    contactState.consumedPrivatePaymentListOwner = consumedOwner
                    throw error
                }
                Logger.info(
                    "Released private Paykit payment list version '$paymentListVersion' " +
                        "for '${redacted(normalizedKey)}'",
                    context = TAG,
                )
            }
        }
    }.onFailure {
        Logger.warn("Failed to release private Paykit payment details", it, context = TAG)
    }

    suspend fun discardRemoteLightningEndpoints(
        publicKey: String,
        paymentHashes: Set<String>,
    ): Result<Unit> = withContext(serializedDispatcher) {
        runSuspendCatching {
            if (paymentHashes.isEmpty()) return@runSuspendCatching
            val normalizedKey = normalizedPublicKey(publicKey) ?: return@runSuspendCatching
            val contactState = ensureState().contacts[normalizedKey] ?: return@runSuspendCatching
            val normalizedHashes = paymentHashes.map { it.lowercase() }.toSet()
            val filteredEntries = contactState.remoteEndpoints.filterNot {
                shouldDiscardRemoteLightningEntry(it, normalizedHashes)
            }
            if (filteredEntries.size == contactState.remoteEndpoints.size) return@runSuspendCatching

            contactState.remoteEndpoints = filteredEntries
            persistState(markWalletBackup = true)
        }
    }

    suspend fun handleReceivedPayment(paymentHash: String): Result<Unit> =
        refreshReceivedPrivateInvoices(setOf(paymentHash), reason = "invoice rotation")

    suspend fun reconcileReceivedPayments(): Result<Unit> = withContext(serializedDispatcher) {
        runSuspendCatching {
            refreshReceivedPrivateInvoices(
                paymentHashes = settledPrivateInvoicePaymentHashes().toSet(),
                reason = "invoice reconciliation",
            ).getOrThrow()
        }
    }

    private suspend fun refreshReceivedPrivateInvoices(
        paymentHashes: Set<String>,
        reason: String,
    ): Result<Unit> = withContext(serializedDispatcher) {
        runSuspendCatching {
            val matches = buildList {
                ensureState().contacts.forEach { (publicKey, contactState) ->
                    if (publicKey !in knownSavedContactKeys) return@forEach
                    contactState.localInvoice?.let { invoice ->
                        if (invoice.paymentHash in paymentHashes) add(publicKey to invoice.paymentHash)
                    }
                }
            }
            if (matches.isEmpty()) return@runSuspendCatching

            matches.forEach { (publicKey, paymentHash) -> rememberReceivedInvoicePaymentHash(paymentHash, publicKey) }
            if (!canPublishPrivateEndpoints()) return@runSuspendCatching

            publishLocalEndpoints(matches.map { it.first }.distinct(), reason = reason)
                .onFailure { Logger.warn("Failed to rotate private Paykit invoice", it, context = TAG) }
                .getOrThrow()
        }
    }

    suspend fun handleOnchainActivity(receivedAddresses: Collection<String> = emptyList()): Result<Unit> =
        withContext(serializedDispatcher) {
            runSuspendCatching {
                val publicKeys = if (receivedAddresses.isEmpty()) {
                    addressReservationRepo.contactsWithUsedReservedAddresses()
                } else {
                    receivedAddresses.mapNotNull {
                        addressReservationRepo.currentContactPublicKeyForReservedAddress(it)
                    }
                }.filter { it in knownSavedContactKeys }.distinct()
                if (publicKeys.isEmpty()) return@runSuspendCatching
                if (!canPublishPrivateEndpoints()) return@runSuspendCatching

                publishLocalEndpoints(publicKeys, reason = "on-chain rotation").getOrThrow()
            }
        }

    suspend fun contactPublicKeyForPrivateInvoicePaymentHash(paymentHash: String): String? =
        withContext(serializedDispatcher) {
            runSuspendCatching {
                profileRemovalStore.requireNoPending()
                if (paymentHash.isBlank()) return@runSuspendCatching null
                ensureState().contacts.firstNotNullOfOrNull { (publicKey, contactState) ->
                    publicKey.takeIf {
                        contactState.localInvoice?.paymentHash == paymentHash ||
                            paymentHash in contactState.receivedInvoicePaymentHashes
                    }
                }
            }.getOrNull()
        }

    internal suspend fun backupSnapshot(): Result<PrivatePaykitBackupSnapshot> =
        withContext(serializedDispatcher) {
            runSuspendCatching {
                profileRemovalStore.requireNoPending()
                val sdkVersion = paykitSdkService.backupStateVersion.value
                pubkyService.currentPublicKey()
                    ?: return@runSuspendCatching PrivatePaykitBackupSnapshot(null, sdkVersion)
                // This snapshot can be required before broadcast; it must not wait for payment to finish.
                val exported = paykitSdkService.exportBackupState(Priority.Interactive)
                val state = json.encodeToString(
                    PrivatePaykitBackup(
                        sdkState = exported.state,
                        consumedPrivatePaymentListVersions = ensureState().contacts
                            .mapNotNull { (publicKey, contactState) ->
                                contactState.consumedPrivatePaymentListVersion?.let { publicKey to it }
                            }.toMap(),
                        consumedPrivatePaymentListOwners = ensureState().contacts
                            .mapNotNull { (publicKey, contactState) ->
                                contactState.consumedPrivatePaymentListOwner?.let { publicKey to it }
                            }.toMap(),
                    )
                )
                PrivatePaykitBackupSnapshot(state, exported.version)
            }
        }

    suspend fun restoreBackup(backup: String?): Result<Unit> =
        withContext(serializedDispatcher) {
            runSuspendCatching {
                profileRemovalStore.requireNoPending()
                val decoded = backup?.let { json.decodeFromString<PrivatePaykitBackup>(it) }
                decoded?.let { paykitSdkService.retainRecoveryBackup(it.sdkState) }
                pendingLightningRefresh = null
                invalidateContactPreparation()
                state = PrivatePaykitState()
                knownSavedContactKeys.clear()
                unavailableLinkRetryAt.clear()
                if (backup == null) {
                    paykitSdkService.clearState()
                } else {
                    val restored = requireNotNull(decoded)
                    restored.consumedPrivatePaymentListVersions.forEach { (publicKey, versions) ->
                        ensureState().contacts.getOrPut(publicKey) { ContactState() }.apply {
                            consumedPrivatePaymentListVersion = versions
                            // The owner lets a restored allowance attempt still give back the list it consumed.
                            consumedPrivatePaymentListOwner = restored.consumedPrivatePaymentListOwners[publicKey]
                        }
                    }
                }
                persistState(preserveCleanupMarkers = false)
                notifyBackupStateChanged()
            }
        }

    private suspend fun beginContactPayment(
        publicKey: String,
        paymentRequest: PaykitPaymentRequest?,
    ): Result<PublicPaykitPaymentResult> =
        withContext(serializedDispatcher) {
            runSuspendCatching {
                val consumedVersion = ensureState().contacts[publicKey]?.consumedPrivatePaymentListVersion
                val amount = paymentRequest?.let {
                    PaymentAmountContext(it.amountValue, PaykitIssuerInterop.BITCOIN_ASSET)
                }
                val prepared = runSuspendCatching {
                    preparePrivateContactPayment(
                        publicKey = publicKey,
                        consumedVersion = consumedVersion,
                        amount = amount,
                        paymentRequest = paymentRequest,
                    )
                }.getOrElse {
                    if (!isPrivateLinkPendingFailure(publicKey, paymentRequest, it)) throw it
                    if (paymentRequest?.isExpired(clock.now()) == true) throw PaykitPaymentRequestError.RequestExpired
                    Logger.warn(
                        "Failed to prepare private Paykit payment for '${redacted(publicKey)}'",
                        it,
                        context = TAG,
                    )
                    return@runSuspendCatching privateLinkPendingResult(publicKey)
                }
                val resolution = prepared.resolution
                val linkState = currentLinkState(publicKey, prepared.linkState)

                val result = unresolvedPrivateLinkResult(
                    publicKey = publicKey,
                    paymentRequest = paymentRequest,
                    resolution = resolution,
                    linkState = linkState,
                ) ?: privatePaymentResult(
                    publicKey = publicKey,
                    resolution = resolution,
                    linkState = linkState,
                    consumedVersion = consumedVersion,
                    paymentRequest = paymentRequest,
                )
                if (paymentRequest?.isExpired(clock.now()) == true) {
                    throw PaykitPaymentRequestError.RequestExpired
                }
                result
            }
        }

    private suspend fun beginSavedContactPaymentWithRetry(publicKey: String): PublicPaykitPaymentResult {
        var result = beginContactPayment(publicKey, paymentRequest = null).getOrThrow()
        paymentPublishJobs.compute(publicKey) { _, job ->
            job?.takeIf { it.isActive } ?: retryScope.launch { refreshPrivateEndpointsBeforePayment(publicKey) }
        }
        for (retryDelay in privatePaymentResolutionRetryDelays) {
            if (result != PublicPaykitPaymentResult.WaitingForUpdatedPaymentList) return result
            delay(retryDelay)
            result = beginContactPayment(publicKey, paymentRequest = null).getOrThrow()
        }
        return result
    }

    private suspend fun refreshPrivateEndpointsBeforePayment(publicKey: String) {
        if (!canPublishPrivateEndpoints()) return
        publishLocalEndpoints(
            publicKeys = listOf(publicKey),
            reason = "payment",
        ).onFailure {
            Logger.warn(
                "Failed to refresh private Paykit endpoints before payment for '${redacted(publicKey)}'",
                it,
                context = TAG,
            )
        }
    }

    private suspend fun preparePrivateContactPayment(
        publicKey: String,
        consumedVersion: ULong?,
        amount: PaymentAmountContext?,
        paymentRequest: PaykitPaymentRequest?,
    ): PaykitPreparedPrivateContactPayment = if (paymentRequest != null) {
        paykitSdkService.prepareAndResolvePrivatePaymentRequest(
            counterparty = publicKey,
            paymentRequestId = paymentRequest.paymentRequestId,
            afterPrivatePaymentListVersion = consumedVersion,
        )
    } else {
        paykitSdkService.prepareAndResolvePrivateContactPayment(
            counterparty = publicKey,
            afterPrivatePaymentListVersion = consumedVersion,
            amount = amount,
        )
    }

    private suspend fun isPrivateLinkPendingFailure(
        publicKey: String,
        paymentRequest: PaykitPaymentRequest?,
        error: Throwable,
    ): Boolean = when {
        error.isPaykitRecoveryRequired() -> true
        paymentRequest != null -> false
        else -> isAwaitingPrivateLink(currentLinkState(publicKey))
    }

    private suspend fun privatePaymentResult(
        publicKey: String,
        resolution: PaykitPrivateContactPaymentResolution,
        linkState: LinkedPeerState?,
        consumedVersion: ULong?,
        paymentRequest: PaykitPaymentRequest?,
    ): PublicPaykitPaymentResult {
        val privateEndpoints = resolution.payableEndpoints
            .mapNotNull { PublicPaykitRepo.parseContactEndpoint(it.identifier, it.payload)?.copy(appId = it.appId) }
        if (resolution.privatePaymentListVersion != null) {
            cacheResolvedPrivateEndpoints(publicKey, privateEndpoints)
        }
        val acceptedEndpointIdentifiers = paymentRequest?.acceptedPaymentEndpointIdentifiers?.toSet()
        val acceptedEndpoints = privateEndpoints.filter {
            acceptedEndpointIdentifiers?.contains(it.methodId.rawValue) ?: true
        }

        val privatePayable = privatePayableEndpoints(
            acceptedEndpoints,
            publicKey,
            allowUsedOnchainAddress = paymentRequest?.billingPeriod != null &&
                resolution.privatePaymentListVersion == null,
        )
        val paymentListVersion = resolution.privatePaymentListVersion
        if (privatePayable.isNotEmpty() && (paymentListVersion != null || paymentRequest != null)) {
            Logger.info(
                "Opened private Paykit payment for '${redacted(publicKey)}' using payment list version " +
                    "${paymentListVersion ?: "none"} after ${consumedVersion ?: "none"}",
                context = TAG,
            )
            return PublicPaykitPaymentResult.Opened(
                paymentRequest = PublicPaykitRepo.paymentRequest(privatePayable),
                privatePaymentContext = PrivatePaykitPaymentContext(
                    paymentAppsByEndpoint = privatePayable.distinctBy { it.methodId }
                        .associate { it.methodId.rawValue to requireNotNull(it.appId) },
                    paymentListVersion = paymentListVersion,
                    previousPaymentListVersion = consumedVersion.takeIf { paymentListVersion != null },
                ),
                endpoints = privatePayable,
            )
        }

        if (resolution.status == PrivatePaymentResolutionStatus.WAITING_FOR_UPDATED_PAYMENT_LIST) {
            schedulePendingPrivateMessageDrainRetries(
                reason = "payment recovery",
                retryKeys = listOf(publicKey),
            )
            Logger.info(
                "Waiting for a private Paykit payment list newer than ${consumedVersion ?: "none"} " +
                    "for '${redacted(publicKey)}'; public resolution is disabled for this request",
                context = TAG,
            )
            return PublicPaykitPaymentResult.WaitingForUpdatedPaymentList
        }
        if (resolution.state == PrivatePaymentResolutionState.AVAILABLE && isAwaitingPrivateLink(linkState)) {
            return privateLinkPendingResult(publicKey)
        }

        return if (acceptedEndpoints.isEmpty()) {
            PublicPaykitPaymentResult.NoEndpoint
        } else {
            PublicPaykitPaymentResult.NotOpened
        }
    }

    private suspend fun unresolvedPrivateLinkResult(
        publicKey: String,
        paymentRequest: PaykitPaymentRequest?,
        resolution: PaykitPrivateContactPaymentResolution,
        linkState: LinkedPeerState?,
    ): PublicPaykitPaymentResult? = when {
        resolution.state == PrivatePaymentResolutionState.RECOVERY_PENDING ->
            privateLinkPendingResult(publicKey)
        paymentRequest == null && isAwaitingPrivateLink(linkState, resolution) ->
            privateLinkPendingResult(publicKey)
        paymentRequest == null -> null
        linkState == LinkedPeerState.LINKING || linkState == LinkedPeerState.RECOVERY_REQUIRED ->
            privateLinkPendingResult(publicKey)
        linkState != LinkedPeerState.LINKED -> PublicPaykitPaymentResult.NoEndpoint
        else -> null
    }

    private suspend fun privateLinkPendingResult(
        publicKey: String,
    ): PublicPaykitPaymentResult {
        schedulePendingPrivateMessageDrainRetries(
            reason = "payment link recovery",
            retryKeys = listOf(publicKey),
        )
        Logger.info(
            "Waiting for private Paykit link recovery for '${redacted(publicKey)}'",
            context = TAG,
        )
        return PublicPaykitPaymentResult.PrivateLinkPending
    }

    private suspend fun currentLinkState(
        publicKey: String,
        preparedState: LinkedPeerState? = null,
    ): LinkedPeerState? = preparedState ?: paykitSdkService.linkedPeers().firstOrNull {
        PubkyPublicKeyFormat.matches(it.counterparty, publicKey)
    }?.state

    private fun isAwaitingPrivateLink(
        linkState: LinkedPeerState?,
        resolution: PaykitPrivateContactPaymentResolution? = null,
    ): Boolean {
        if (resolution != null) {
            if (resolution.status == PrivatePaymentResolutionStatus.WAITING_FOR_UPDATED_PAYMENT_LIST) return false
            if (resolution.state != PrivatePaymentResolutionState.NO_PRIVATE_ENDPOINT) return false
        }

        return when (linkState) {
            null,
            LinkedPeerState.NOT_LINKED,
            LinkedPeerState.LINKING,
            LinkedPeerState.RECOVERY_REQUIRED,
            -> true
            LinkedPeerState.LINKED,
            LinkedPeerState.BLOCKED,
            LinkedPeerState.UNKNOWN,
            -> false
        }
    }

    private suspend fun savedContact(publicKey: String): String? {
        knownSavedContact(publicKey)?.let { return it }
        if (paykitSdkService.identityStatus(Priority.Interactive)?.publicKey == null) return null
        val normalizedKey = normalizedPublicKey(publicKey) ?: return null
        paykitSdkService.contactRecord(normalizedKey) ?: return null
        if (!isDeletingProfile()) rememberSavedContacts(listOf(normalizedKey), replacing = false)
        return normalizedKey
    }

    private suspend fun hasPrivatePaymentPath(publicKey: String): Boolean {
        val identity = paykitSdkService.identityStatus(Priority.Interactive)
        if (identity?.publicKey == null) throw PublicPaykitError.SessionNotActive
        if (identity.capability == PubkyIdentityCapability.PUBLIC_ONLY) {
            if (hasPrivatePaymentRecord(publicKey)) throw PublicPaykitError.SessionNotActive
            return false
        }
        return hasPrivatePaymentRecord(publicKey) || paykitSdkService.hasPaykitNoiseKeyAuthorization(publicKey)
    }

    private suspend fun hasPrivatePaymentRecord(publicKey: String): Boolean {
        if (ensureState().contacts[publicKey]?.hasCacheState == true) return true
        return paykitSdkService.linkedPeers(Priority.Interactive).any {
            PubkyPublicKeyFormat.matches(it.counterparty, publicKey)
        }
    }

    private suspend fun publishLocalEndpoints(
        publicKeys: Collection<String>,
        reason: String,
        requireImmediatePublication: Boolean = false,
        priority: Priority = Priority.Ordered,
    ): Result<Unit> = withContext(serializedDispatcher) {
        runSuspendCatching {
            val keys = publicKeys.mapNotNull { normalizedPublicKey(it) }.distinct()
            if (keys.isEmpty()) return@runSuspendCatching
            val generation = preparationGeneration
            val retry = currentCoroutineContext()[PrivateMessageDrainRetry]
            val identity = retry?.identity ?: pubkyService.currentPublicKey()
                ?: throw PublicPaykitError.SessionNotActive
            val publicationWindow = retry?.interactiveUntil
            val links = preparePrivateLinks(
                publicKeys = keys,
                reason = reason,
                generation = generation,
                retryUnavailableLinks = requireImmediatePublication,
                priority = priority,
            )

            runSuspendCatching {
                val publicationPriority = contactPreparationPriority(priority)
                publicationMutex.withLock {
                    paykitSdkService.checkRefreshAdmission(publicationPriority)
                    val status = paykitSdkService.identityStatus(publicationPriority)
                    if (!isCurrentPublication(generation, identity, requireImmediatePublication, status)) {
                        return@withLock
                    }
                    if (!canPublishPrivateEndpoints(status, publicationPriority)) {
                        if (requireImmediatePublication) throw PrivatePaykitError.PrivateUnavailable
                        return@withLock
                    }

                    val lightningRefresh = currentLightningRefresh()
                    val publication = preparePrivatePaymentListReservations(
                        links.publicKeys,
                        reason,
                        forceRefreshLightningKeys = lightningRefresh?.remainingKeys.orEmpty(),
                        generation = generation,
                    )
                    if (!isCurrentPublication(generation, identity, requireImmediatePublication)) return@withLock
                    if (lightningRefresh?.isStillCurrent?.invoke() == false) return@withLock
                    if (publication.updates.isEmpty()) {
                        Logger.debug(
                            "Skipped private payment list publication during '$reason': no list changed",
                            context = TAG,
                        )
                        schedulePendingPrivateMessageDrainRetries(reason, links.linkRetryKeys, identity = identity)
                        if (requireImmediatePublication) publication.firstError?.let { throw it }
                        return@withLock
                    }

                    val report = paykitSdkService.syncPrivatePaymentListsWithReservations(
                        updates = publication.updates,
                        clearUnlistedLinkedPeers = false,
                        deferDuringPayment = publicationPriority == Priority.Background,
                    )
                    Logger.debug(
                        "Published private payment lists to '${publication.updates.size}' contacts during '$reason'",
                        context = TAG,
                    )
                    val deliveryError = applyPrivatePaymentListDeliveryReport(report, reason, publicationWindow)
                    val firstError = publication.firstError ?: deliveryError
                    val retryKeys = (links.linkRetryKeys + privatePaymentListDeliveryRetryKeys(report)).distinct()
                    schedulePendingPrivateMessageDrainRetries(reason, retryKeys, identity = identity)

                    acknowledgeLightningRefresh(lightningRefresh, publication.updates, report, generation)
                    handlePrivatePublicationError(firstError, reason, requireImmediatePublication)
                }
            }.onFailure {
                if (it != PaykitPaymentRequestError.OperationInProgress) {
                    schedulePreparedLinkRetries(links.linkRetryKeys, reason, generation, identity)
                }
            }.getOrThrow()
        }
    }

    private fun handlePrivatePublicationError(error: Throwable?, reason: String, requireImmediatePublication: Boolean) {
        if (error == null) return
        if (requireImmediatePublication) throw error
        Logger.warn("Deferred private endpoint publication during '$reason'", error, context = TAG)
    }

    private fun currentLightningRefresh(): LightningRefresh? = pendingLightningRefresh?.takeIf {
        it.owner === state && it.isStillCurrent?.invoke() != false
    }

    private fun acknowledgeLightningRefresh(
        refresh: LightningRefresh?,
        updates: List<PrivatePaymentListReservationUpdateInput>,
        report: PrivatePaymentListDeliveryReport,
        generation: Int,
    ) {
        if (generation != preparationGeneration || refresh == null || pendingLightningRefresh !== refresh) return
        if (refresh.owner !== state || refresh.isStillCurrent?.invoke() == false) return
        val refreshedKeys = updates.filter { update ->
            update.reservations.any { it.identifier == MethodId.Bolt11.rawValue }
        }.map { it.counterparty }.toSet()
        val queuedKeys = report.queued.mapNotNull { normalizedPublicKey(it.counterparty) }.toSet()
        refresh.remainingKeys.removeAll(refreshedKeys.intersect(queuedKeys))
        if (refresh.remainingKeys.isEmpty()) {
            pendingLightningRefresh = null
        }
    }

    private suspend fun schedulePreparedLinkRetries(
        keys: Collection<String>,
        reason: String,
        generation: Int,
        identity: String,
    ) {
        if (keys.isEmpty()) return
        val cleanupPending = isContactSharingCleanupPending()
        val currentIdentity = pubkyService.currentPublicKey()
        currentCoroutineContext().ensureActive()
        if (generation == preparationGeneration && currentIdentity == identity && !cleanupPending) {
            schedulePendingPrivateMessageDrainRetries(
                reason,
                keys.filter { it in knownSavedContactKeys },
                identity = identity
            )
        }
    }

    private suspend fun isCurrentPublication(
        generation: Int,
        identity: String,
        requireImmediatePublication: Boolean,
        status: IdentityStatus? = null,
    ): Boolean {
        val currentIdentity = status?.publicKey ?: pubkyService.currentPublicKey()
        val isCurrent = !isDeletingProfile() && generation == preparationGeneration && currentIdentity == identity
        if (!isCurrent && requireImmediatePublication) throw PrivatePaykitError.PrivateUnavailable
        return isCurrent
    }

    private suspend fun preparePrivatePaymentListReservations(
        publicKeys: Collection<String>,
        reason: String,
        forceRefreshLightningKeys: Set<String>,
        generation: Int,
    ): PrivatePublicationPreparation {
        var firstError: Throwable? = null
        val updates = mutableListOf<PrivatePaymentListReservationUpdateInput>()
        for (publicKey in publicKeys) {
            if (generation != preparationGeneration) break
            if (publicKey in knownSavedContactKeys) {
                runSuspendCatching { privatePaymentListUpdate(publicKey, publicKey in forceRefreshLightningKeys) }
                    .onSuccess { updates += it }
                    .onFailure {
                        firstError = firstError ?: it
                        logPrivatePublicationPreparationFailure(publicKey, reason, it)
                    }
            }
        }
        return PrivatePublicationPreparation(updates.filter { it.counterparty in knownSavedContactKeys }, firstError)
    }

    private suspend fun preparePrivateLinks(
        publicKeys: Collection<String>,
        reason: String,
        generation: Int,
        retryUnavailableLinks: Boolean,
        priority: Priority,
    ): PrivateLinkPreparation {
        val preparedKeys = mutableListOf<String>()
        val linkRetryKeys = mutableListOf<String>()
        awaitContactPreparationActive(priority)
        if (generation != preparationGeneration) return PrivateLinkPreparation(emptyList(), emptyList())
        val peerStates = paykitSdkService.linkedPeers(contactPreparationPriority(priority))
            .associate { it.counterparty to it.state }
        currentCoroutineContext()[PrivateMessageDrainRetry]?.let { retry ->
            retry.stopIfBlocked(peerStates[retry.publicKey])
        }
        for (publicKey in publicKeys.distinct()) {
            awaitContactPreparationActive(priority)
            if (generation != preparationGeneration) break
            if (canPreparePrivateLink(publicKey, peerStates[publicKey], retryUnavailableLinks)) {
                runSuspendCatching {
                    if (peerStates[publicKey] == LinkedPeerState.LINKED) {
                        LinkedPeerState.LINKED
                    } else {
                        advanceLinkIfIdle(publicKey, priority)
                    }
                }.onSuccess {
                    unavailableLinkRetryAt.remove(publicKey)
                    if (it != LinkedPeerState.LINKED) linkRetryKeys += publicKey
                    preparedKeys += publicKey
                }.onFailure {
                    if (it == PaykitPaymentRequestError.OperationInProgress) throw it
                    Logger.warn("Failed to prepare private Paykit link during '$reason'", it, context = TAG)
                    awaitContactPreparationActive(priority)
                    if (generation != preparationGeneration) return@onFailure
                    val isUnavailable = isPrivateLinkUnavailable(publicKey, it, priority)
                    if (generation != preparationGeneration) return@onFailure
                    if (isUnavailable) {
                        unavailableLinkRetryAt[publicKey] = clock.now() + unavailableLinkRetryDelay
                        currentCoroutineContext()[PrivateMessageDrainRetry]?.stopIfUnavailable(publicKey, it)
                    } else if (it is PaykitException.Transport) {
                        unavailableLinkRetryAt.remove(publicKey)
                    }
                    if (it !is PaykitException.NotFound) linkRetryKeys += publicKey
                }
            }
        }
        return PrivateLinkPreparation(preparedKeys, linkRetryKeys)
    }

    private suspend fun isPrivateLinkUnavailable(
        publicKey: String,
        error: Throwable,
        priority: Priority,
    ): Boolean = when (error) {
        is PaykitException.NotFound -> true
        is PaykitException.Transport -> runSuspendCatching {
            val state = paykitSdkService.linkedPeers(contactPreparationPriority(priority))
                .firstOrNull { it.counterparty == publicKey }?.state
            state == null || state == LinkedPeerState.NOT_LINKED
        }.getOrElse {
            if (it == PaykitPaymentRequestError.OperationInProgress) throw it
            false
        }
        else -> false
    }

    private suspend fun advanceLinkIfIdle(
        publicKey: String,
        priority: Priority = Priority.Ordered,
    ): LinkedPeerState? {
        currentCoroutineContext().ensureActive()
        val admittedPriority = contactPreparationPriority(priority)
        activeLinkPreparations[publicKey]?.let {
            val isExplicitRetry = currentCoroutineContext()[PrivateMessageDrainRetry]?.interactiveUntil != null
            return if (isExplicitRetry) it.await() else null
        }
        val completion = CompletableDeferred<LinkedPeerState?>()
        activeLinkPreparations[publicKey] = completion
        val generation = preparationGeneration
        return try {
            runSuspendCatching {
                paykitSdkService.ensureLinkWithPeer(publicKey, priority = admittedPriority).state
            }
                .onSuccess { completion.complete(it) }
                .onFailure { completion.completeExceptionally(it) }
                .getOrThrow()
        } finally {
            if (!completion.isCompleted) completion.cancel()
            if (generation == preparationGeneration) activeLinkPreparations.remove(publicKey)
        }
    }

    private suspend fun canPreparePrivateLink(
        publicKey: String,
        state: LinkedPeerState?,
        retryUnavailableLinks: Boolean,
    ): Boolean = publicKey in knownSavedContactKeys &&
        !isContactSharingCleanupPending() && state != LinkedPeerState.BLOCKED &&
        (retryUnavailableLinks || unavailableLinkRetryAt[publicKey]?.let { it > clock.now() } != true)

    private suspend fun prepareRelevantPrivateLinksIfAvailable(
        publicKeys: Collection<String>,
        reason: String,
        generation: Int,
        priority: Priority = Priority.Ordered,
    ) {
        if (isDeletingProfile() || generation != preparationGeneration) return
        if (isContactSharingCleanupPending() || !hasPrivatePaymentAccessForCurrentProfile(priority)) return
        if (isDeletingProfile() || generation != preparationGeneration) return
        drainAndSchedulePrivateLinkRetries(reason, publicKeys.distinct(), generation, priority)
    }

    private suspend fun drainAndSchedulePrivateLinkRetries(
        reason: String,
        retryKeys: Collection<String>,
        generation: Int,
        priority: Priority = Priority.Ordered,
    ) {
        val newKeys = retryKeys.toSet() - pendingMessageDrainRetries.keys
        val pendingKeys = pendingPrivateMessageDrainKeys(newKeys, retryMissingPeers = true, priority = priority)
        if (pendingKeys.isEmpty() || isDeletingProfile() || generation != preparationGeneration) return

        drainPendingPrivateMessages(reason, retryKeys = pendingKeys, priority = priority)
        if (isDeletingProfile() || generation != preparationGeneration) return
        val pendingRetryKeys = pendingPrivateMessageDrainKeys(pendingKeys, priority = priority)
        if (pendingRetryKeys.isNotEmpty() && !isDeletingProfile() && generation == preparationGeneration) {
            schedulePendingPrivateMessageDrainRetries(reason, retryKeys = pendingRetryKeys)
        }
    }

    private suspend fun privatePaymentListUpdate(
        publicKey: String,
        forceRefreshLightning: Boolean,
    ): PrivatePaymentListReservationUpdateInput {
        val endpoints = buildLocalEndpoints(publicKey, forceRefreshLightning).getOrThrow()
        if (endpoints.isEmpty()) throw PrivatePaykitError.PrivateUnavailable
        return PrivatePaymentListReservationUpdateInput(
            counterparty = publicKey,
            reservations = endpoints.map { endpoint -> privateReservation(publicKey, endpoint) },
        )
    }

    private fun logPrivatePublicationPreparationFailure(
        publicKey: String,
        reason: String,
        error: Throwable,
    ) {
        if (error is PrivatePaykitError.PrivateUnavailable) {
            Logger.warn(
                "Skipped private Paykit endpoint publish for '${redacted(publicKey)}' during '$reason'",
                context = TAG,
            )
        } else {
            Logger.warn(
                "Failed to prepare private Paykit endpoints for '${redacted(publicKey)}' during '$reason'",
                error,
                context = TAG,
            )
        }
    }

    private suspend fun applyPrivatePaymentListDeliveryReport(
        report: PrivatePaymentListDeliveryReport,
        reason: String,
        publicationWindow: KotlinInstant?,
    ): Throwable? {
        currentCoroutineContext()[PrivateMessageDrainRetry]?.recordQueuedPublication(report, publicationWindow)
        logPrivatePaymentListDeliveryFailures(report, reason)

        var didUpdateCache = false
        for (change in report.queued) {
            val publicKey = normalizedPublicKey(change.counterparty) ?: continue
            recordPublishedPrivatePaymentListCache(publicKey)
            didUpdateCache = true
        }

        for (change in report.cleared) {
            didUpdateCache = clearPublishedPrivatePaymentListCache(
                counterparty = change.counterparty,
            ) || didUpdateCache
        }

        if (didUpdateCache) {
            persistState(markWalletBackup = true)
        }

        return PrivatePaykitError.PrivateUnavailable.takeIf {
            report.failedToQueue.isNotEmpty() || report.failedToDeliver.isNotEmpty()
        }
    }

    private fun logPrivatePaymentListDeliveryFailures(report: PrivatePaymentListDeliveryReport, reason: String) {
        report.failedToQueue.forEach {
            Logger.warn(
                "Failed to queue private Paykit endpoints for '${redacted(it.counterparty)}' during '$reason': " +
                    (it.error?.redactedContext() ?: "unknown error"),
                context = TAG,
            )
        }
        report.failedToDeliver.forEach {
            Logger.warn(
                "Failed to deliver private Paykit endpoints for '${redacted(it.counterparty)}' during '$reason': " +
                    it.error.redactedContext(),
                context = TAG,
            )
        }
    }

    private fun privatePaymentListDeliveryRetryKeys(
        report: PrivatePaymentListDeliveryReport,
    ): List<String> {
        return (
            report.queued.map { it.counterparty } +
                report.cleared.map { it.counterparty } +
                report.failedToDeliver.map { it.counterparty }
            )
            .mapNotNull(::normalizedPublicKey)
            .distinct()
    }

    private suspend fun drainPendingPrivateMessages(
        reason: String,
        retryKeys: Collection<String>,
        includeUnsavedPeers: Boolean = false,
        priority: Priority = Priority.Ordered,
    ): Set<String> {
        val retryKeys = retryKeys.mapNotNull(::normalizedPublicKey).toSet()
        currentCoroutineContext().ensureActive()
        if (retryKeys.isEmpty()) return emptySet()
        return runSuspendCatching {
            val generation = preparationGeneration
            advancePendingPrivateLinks(retryKeys, includeUnsavedPeers, priority, generation, reason)
            awaitContactPreparationActive(priority)
            currentCoroutineContext().ensureActive()
            if (generation != preparationGeneration) return@runSuspendCatching emptySet<String>()
            val pendingKeys = paykitSdkService.pendingOutboundPrivateCounterparties(
                contactPreparationPriority(priority)
            )
                .mapNotNull(::normalizedPublicKey).toSet().intersect(retryKeys)
            pendingKeys.forEach { publicKey ->
                awaitContactPreparationActive(priority)
                currentCoroutineContext().ensureActive()
                if (generation != preparationGeneration) return@runSuspendCatching emptySet<String>()
                runSuspendCatching {
                    paykitSdkService.processOutboundPrivateMessages(publicKey, contactPreparationPriority(priority))
                }.onFailure {
                    if (it == PaykitPaymentRequestError.OperationInProgress) throw it
                    Logger.warn("Failed to send private Paykit messages during '$reason'", it, context = TAG)
                }
            }
            awaitContactPreparationActive(priority)
            currentCoroutineContext().ensureActive()
            if (generation != preparationGeneration) return@runSuspendCatching emptySet<String>()
            val linkedKeys = paykitSdkService.linkedPeers(contactPreparationPriority(priority))
                .filter { it.state == LinkedPeerState.LINKED }
                .mapNotNull { normalizedPublicKey(it.counterparty) }.toSet().intersect(retryKeys)
            val receivedKeys = mutableSetOf<String>()
            linkedKeys.forEach { publicKey ->
                awaitContactPreparationActive(priority)
                currentCoroutineContext().ensureActive()
                if (generation != preparationGeneration) return@runSuspendCatching emptySet<String>()
                runSuspendCatching {
                    paykitSdkService.receivePrivateMessages(publicKey, contactPreparationPriority(priority))
                }.onSuccess {
                    receivedKeys += publicKey
                }.onFailure {
                    if (it == PaykitPaymentRequestError.OperationInProgress) throw it
                    Logger.warn("Failed to receive private Paykit messages during '$reason'", it, context = TAG)
                }
            }
            receivedKeys
        }.onFailure {
            if (it == PaykitPaymentRequestError.OperationInProgress) throw it
            Logger.warn("Failed to process pending private Paykit messages during '$reason'", it, context = TAG)
        }.getOrDefault(emptySet())
    }

    private suspend fun advancePendingPrivateLinks(
        retryKeys: Set<String>,
        includeUnsavedPeers: Boolean,
        priority: Priority,
        generation: Int,
        reason: String,
    ) {
        awaitContactPreparationActive(priority)
        if (generation != preparationGeneration) return
        val alreadyLinkedKeys = paykitSdkService.linkedPeers(contactPreparationPriority(priority))
            .filter { it.state == LinkedPeerState.LINKED }
            .mapNotNull { normalizedPublicKey(it.counterparty) }.toSet()
        (retryKeys - alreadyLinkedKeys).forEach { retryKey ->
            awaitContactPreparationActive(priority)
            currentCoroutineContext().ensureActive()
            if (generation != preparationGeneration) return
            if (!includeUnsavedPeers && retryKey !in knownSavedContactKeys) return@forEach
            if (unavailableLinkRetryAt[retryKey]?.let { it > clock.now() } == true) return@forEach
            runSuspendCatching {
                advanceLinkIfIdle(retryKey, priority)
            }.onFailure {
                if (it == PaykitPaymentRequestError.OperationInProgress) throw it
                currentCoroutineContext()[PrivateMessageDrainRetry]?.stopIfUnavailable(retryKey, it)
                Logger.warn(
                    "Failed to advance private Paykit link for '${redacted(retryKey)}' during '$reason'",
                    it,
                    context = TAG,
                )
            }
        }
    }

    private suspend fun schedulePendingPrivateMessageDrainRetries(
        reason: String,
        retryKeys: Collection<String>,
        explicit: Boolean = false,
        identity: String? = null,
    ) {
        if (retryKeys.isEmpty() || isDeletingProfile()) return
        if (!explicit && retryKeys.all { it in pendingMessageDrainRetries }) return
        val generation = preparationGeneration
        val identity = identity ?: pubkyService.currentPublicKey() ?: return
        if (generation != preparationGeneration) return
        for (publicKey in retryKeys.distinct()) {
            val retry = pendingMessageDrainRetries[publicKey]?.takeIf {
                PubkyPublicKeyFormat.matches(it.identity, identity)
            }
                ?: PrivateMessageDrainRetry(publicKey, identity, generation).also {
                    pendingMessageDrainRetries.put(publicKey, it)?.job?.cancel()
                }
            if (explicit) promoteExplicitLinkRetry(retry)
            if (retry.job == null) {
                retry.job = retryScope.launch(retry) {
                    try {
                        runPrivateMessageDrainRetries(retry, reason)
                    } finally {
                        if (pendingMessageDrainRetries[publicKey] === retry) {
                            pendingMessageDrainRetries.remove(publicKey)
                        }
                    }
                }
            }
        }
    }

    private fun promoteExplicitLinkRetry(retry: PrivateMessageDrainRetry) {
        if (retry.interactiveUntil?.let { it > clock.now() } == true) return
        retry.interactiveUntil = clock.now() + explicitLinkRetryWindow
        retry.prepareEndpoints = retry.prepareEndpoints || retry.publicKey !in activePreparationKeys
        retry.refreshReadiness = true
        retry.isMissing = false
        unavailableLinkRetryAt.remove(retry.publicKey)
        retry.wake.trySend(Unit)
    }

    private suspend fun runPrivateMessageDrainRetries(retry: PrivateMessageDrainRetry, reason: String) {
        var retryIndex = 0
        while (true) {
            val retryDelay = privateMessageDrainRetryDelays[retryIndex]
            val wasWoken = withTimeoutOrNull(retryDelay) {
                retry.wake.receive()
                true
            } == true
            if (wasWoken) retryIndex = 0
            awaitContactPreparationActive(Priority.Background)
            val priority = if (retry.interactiveUntil?.let { it > clock.now() } == true) {
                Priority.Interactive
            } else {
                retry.refreshReadiness = false
                Priority.Background
            }
            val result = runSuspendCatching {
                paykitSdkService.checkRefreshAdmission(priority)
                drainPrivateMessageRetry(retry, reason, priority)
            }
            if (result.exceptionOrNull() == PaykitPaymentRequestError.OperationInProgress) {
                retryIndex = 0
                continue
            }
            val keepRetrying = result
                .onFailure { Logger.warn("Failed to retry private Paykit messages", it, context = TAG) }
                .getOrDefault(true)
            if (!keepRetrying && !retry.prepareEndpoints) return
            if (!wasWoken) retryIndex = (retryIndex + 1).coerceAtMost(privateMessageDrainRetryDelays.lastIndex)
        }
    }

    private suspend fun drainPrivateMessageRetry(
        retry: PrivateMessageDrainRetry,
        reason: String,
        priority: Priority,
    ): Boolean {
        val keys = listOf(retry.publicKey)
        val pendingKeys = if (retry.prepareEndpoints) {
            null
        } else {
            pendingPrivateMessageDrainKeys(
                keys,
                retryMissingPeers = true,
                priority = priority,
                receiveLinkedPeers = retry.refreshReadiness,
            )
        }
        val status = paykitSdkService.identityStatus(contactPreparationPriority(priority))
        if (!PubkyPublicKeyFormat.matches(status?.publicKey, retry.identity) ||
            status?.capability != PubkyIdentityCapability.PRIVATE_LINK_CAPABLE
        ) {
            retry.prepareEndpoints = false
            return false
        }
        awaitContactPreparationActive(priority)
        if (retry.prepareEndpoints) {
            if (canPublishPrivateEndpoints(status)) {
                publishLocalEndpoints(keys, reason, priority = priority).getOrThrow()
                return hasPendingPrivateMessageRetry(retry, priority)
            }
            retry.prepareEndpoints = false
        }
        val drainKeys = pendingKeys ?: pendingPrivateMessageDrainKeys(
            keys,
            retryMissingPeers = true,
            priority = priority,
            receiveLinkedPeers = retry.refreshReadiness,
        )
        val receivedKeys = drainPendingPrivateMessages(reason, retryKeys = drainKeys, priority = priority)
        awaitContactPreparationActive(priority)
        if (retry.refreshReadiness && retry.publicKey in receivedKeys &&
            contactPreparationPriority(priority) == Priority.Interactive
        ) {
            paymentRequestRepo.refreshEligibleTarget(retry.publicKey)
                .onSuccess { if (it.isComplete) retry.refreshReadiness = false }
        }
        val readinessPending = retry.refreshReadiness && retry.interactiveUntil?.let { it > clock.now() } == true
        return readinessPending || pendingPrivateMessageDrainKeys(keys, priority = priority).isNotEmpty()
    }

    private suspend fun hasPendingPrivateMessageRetry(retry: PrivateMessageDrainRetry, priority: Priority): Boolean =
        retry.prepareEndpoints || retry.refreshReadiness ||
            pendingPrivateMessageDrainKeys(listOf(retry.publicKey), priority = priority).isNotEmpty()

    private suspend fun restoreLinkedPeerReadiness(
        state: PrivateMessageDrainState,
        receiveLinkedPeers: Boolean,
    ): Boolean {
        val retry = currentCoroutineContext()[PrivateMessageDrainRetry] ?: return receiveLinkedPeers
        if (!retry.isMissing || state.linkedPeers[retry.publicKey] != LinkedPeerState.LINKED) return receiveLinkedPeers
        retry.isMissing = false
        retry.refreshReadiness = retry.interactiveUntil?.let { it > clock.now() } == true
        return receiveLinkedPeers || retry.refreshReadiness
    }

    private suspend fun pendingPrivateMessageDrainKeys(
        retryKeys: Collection<String>,
        retryMissingPeers: Boolean = false,
        priority: Priority = Priority.Ordered,
        receiveLinkedPeers: Boolean = false,
    ): Set<String> {
        val retryKeys = retryKeys.toSet()
        val generation = preparationGeneration
        if (retryKeys.isNotEmpty()) awaitContactPreparationActive(priority)
        if (retryKeys.isEmpty() || generation != preparationGeneration) return emptySet()

        val state = privateMessageDrainState(priority)
        awaitContactPreparationActive(priority)
        if (generation != preparationGeneration) return emptySet()
        if (state == null) return retryKeys
        val receiveLinkedPeers = restoreLinkedPeerReadiness(state, receiveLinkedPeers)
        val missingKey = currentCoroutineContext()[PrivateMessageDrainRetry]?.takeIf { it.isMissing }?.publicKey
        return retryKeys.filterTo(mutableSetOf()) { retryKey ->
            if (retryKey == missingKey && retryKey !in state.pendingOutbound) return@filterTo false
            when (state.linkedPeers[retryKey]) {
                LinkedPeerState.LINKED -> receiveLinkedPeers || retryKey in state.pendingOutbound
                null -> retryMissingPeers || retryKey in state.pendingOutbound
                LinkedPeerState.BLOCKED, LinkedPeerState.UNKNOWN -> false
                else -> true
            }
        }
    }

    private suspend fun privateMessageDrainState(priority: Priority): PrivateMessageDrainState? {
        val retry = currentCoroutineContext()[PrivateMessageDrainRetry]
            ?: return readPrivateMessageDrainState { contactPreparationPriority(priority) }
        val batch = pendingMessageDrainRead?.takeIf {
            it.generation == retry.generation && PubkyPublicKeyFormat.matches(it.identity, retry.identity)
        } ?: PrivateMessageDrainRead(retry.identity, retry.generation).also { read ->
            pendingMessageDrainRead = read
            read.result = retryScope.async {
                try {
                    yield()
                    if (pendingMessageDrainRead === read) pendingMessageDrainRead = null
                    readPrivateMessageDrainState { privateMessageDrainReadPriority(read) }
                } finally {
                    if (pendingMessageDrainRead === read) pendingMessageDrainRead = null
                }
            }
        }
        batch.retries += retry
        return try {
            batch.result.await()
        } finally {
            batch.retries -= retry
            if (batch.retries.isEmpty()) {
                if (pendingMessageDrainRead === batch) pendingMessageDrainRead = null
                batch.result.cancel()
            }
        }
    }

    private suspend fun privateMessageDrainReadPriority(batch: PrivateMessageDrainRead): Priority {
        isContactPreparationActive.first { it }
        currentCoroutineContext().ensureActive()
        val retries = batch.retries.filter {
            it.generation == preparationGeneration && pendingMessageDrainRetries[it.publicKey] === it &&
                it.job?.isActive == true && (it.interactiveUntil == null || it.publicKey in knownSavedContactKeys)
        }
        if (retries.isEmpty()) throw CancellationException("Contact preparation invalidated")
        return if (retries.any { it.interactiveUntil?.let { deadline -> deadline > clock.now() } == true }) {
            Priority.Interactive
        } else {
            Priority.Background
        }
    }

    private suspend fun readPrivateMessageDrainState(priority: suspend () -> Priority): PrivateMessageDrainState? {
        val generation = preparationGeneration
        val snapshot = runSuspendCatching { paykitSdkService.privateMessageSchedulingSnapshot(priority()) }
            .getOrElse {
                if (it == PaykitPaymentRequestError.OperationInProgress) throw it
                Logger.warn("Failed to inspect private Paykit scheduling state", it, context = TAG)
                return null
            }
        priority()
        if (generation != preparationGeneration) return null
        val linkedPeers = snapshot.linkedPeers
            .mapNotNull { peer ->
                normalizedPublicKey(peer.counterparty)?.let { publicKey ->
                    publicKey to peer.state
                }
            }
            .toMap()
        val pendingOutbound = snapshot.pendingOutboundCounterparties
            .mapNotNull(::normalizedPublicKey)
            .toSet()

        return PrivateMessageDrainState(linkedPeers, pendingOutbound)
    }

    private fun clearPendingMessageDrainRetries() {
        pendingMessageDrainRead?.result?.cancel()
        pendingMessageDrainRead = null
        pendingMessageDrainRetries.values.forEach { it.job?.cancel() }
        pendingMessageDrainRetries.clear()
    }

    /**
     * Runs [block] with whether a private payment list was queued for [publicKey], even one still waiting for its link.
     * It holds the publication lock, so no list is queued for that peer meanwhile, and an unreadable cache counts as
     * queued.
     */
    suspend fun <T> withQueuedPrivatePaymentList(
        publicKey: String,
        block: suspend (hasQueuedList: Boolean) -> T,
    ): T = withContext(serializedDispatcher) {
        publicationMutex.withLock {
            val normalizedKey = normalizedPublicKey(publicKey)
            val hasQueuedList = normalizedKey != null && runSuspendCatching {
                ensureState().contacts[normalizedKey]?.hasPublishedPrivatePaymentList == true ||
                    !cacheStore.data.first().receiptSourceReadable
            }.getOrDefault(true)
            block(hasQueuedList)
        }
    }

    private suspend fun recordPublishedPrivatePaymentListCache(publicKey: String) {
        val contactState = ensureState().contacts.getOrPut(publicKey) { ContactState() }
        contactState.hasPublishedPrivatePaymentList = true
    }

    private suspend fun clearPublishedPrivatePaymentListCache(
        counterparty: String,
    ): Boolean {
        val publicKey = normalizedPublicKey(counterparty) ?: return false
        ensureState().contacts[publicKey]?.let { contactState ->
            contactState.hasPublishedPrivatePaymentList = false
            contactState.localInvoice = null
            if (!contactState.hasCacheState) {
                state?.contacts?.remove(publicKey)
            }
        }
        return true
    }

    private suspend fun buildLocalEndpoints(
        publicKey: String,
        forceRefreshLightning: Boolean = false,
    ): Result<List<Endpoint>> = withContext(serializedDispatcher) {
        runSuspendCatching {
            val settings = settingsStore.data.first()
            val endpoints = mutableListOf<Endpoint>()
            if (PublicPaykitRepo.isUsdtPaymentOptionEnabled(settings, usdtRepo.state.value)) {
                usdtRepo.paymentEndpoint().onSuccess { endpoints += it }.onFailure {
                    if (it is CancellationException) throw it
                    currentCoroutineContext().ensureActive()
                    Logger.warn("Deferred USDT endpoint preparation", context = TAG)
                }
            }
            if (PublicPaykitRepo.isOnchainPaymentOptionEnabled(settings)) {
                val reservedAddress = addressReservationRepo.currentOrRotatedAddress(
                    publicKey,
                ).getOrElse {
                    // Lightning is published without savings that cannot give an address yet; a later refresh adds it
                    if (it.isOnchainWalletWaiting() && lightningRepo.canReceive()) null else throw it
                }
                if (reservedAddress != null) {
                    walletRepo.refreshReusableReceiveAddressIfReserved().getOrThrow()
                    endpoints += Endpoint(
                        methodId = PublicPaykitRepo.onchainMethodId(reservedAddress),
                        value = reservedAddress,
                        rawPayload = PublicPaykitRepo.serializePayload(reservedAddress),
                    )
                }
            }

            if (PublicPaykitRepo.isLightningPaymentOptionEnabled(settings) && lightningRepo.canReceive()) {
                currentOrRotatedInvoice(
                    publicKey,
                    forceRefresh = forceRefreshLightning,
                ).onSuccess { invoice ->
                    endpoints += Endpoint(
                        methodId = MethodId.Bolt11,
                        value = invoice.bolt11,
                        rawPayload = PublicPaykitRepo.serializePayload(invoice.bolt11),
                    )
                }.onFailure {
                    val isNodeMissing = !lightningRepo.lightningState.value.nodeLifecycleState.isRunning()
                    val isLeftOut = it is PrivatePaykitError.RouteHintsUnavailable ||
                        isNodeMissing && endpoints.isNotEmpty()
                    if (!isLeftOut) throw it
                    Logger.warn(
                        "Failed to prepare private Paykit invoice for '${redacted(publicKey)}'",
                        it,
                        context = TAG,
                    )
                }
            }

            endpoints
        }
    }

    private suspend fun currentOrRotatedInvoice(
        publicKey: String,
        forceRefresh: Boolean = false,
    ): Result<StoredInvoice> = withContext(serializedDispatcher) {
        runSuspendCatching {
            if (!forceRefresh) reusablePrivateInvoice(publicKey)?.let { return@runSuspendCatching it }

            val bolt11 = lightningRepo.createInvoice(
                amountSats = null,
                description = "",
                expirySeconds = privateInvoiceExpiry.inWholeSeconds.toUInt(),
                isContactEndpoint = true,
            ).getOrThrow()
            if (!forceRefresh) reusablePrivateInvoice(publicKey)?.let { return@runSuspendCatching it }

            val decoded = (coreService.decode(bolt11) as? Scanner.Lightning)?.invoice
                ?: throw PublicPaykitError.InvalidPayload
            if (!PublicPaykitRepo.hasLightningRouteHints(bolt11)) {
                throw PrivatePaykitError.RouteHintsUnavailable
            }
            val expiresAt = decoded.timestampSeconds.toLong() + decoded.expirySeconds.toLong()
            val invoice = StoredInvoice(
                bolt11 = bolt11,
                paymentHash = decoded.paymentHash.toHex(),
                expiresAt = expiresAt,
            )
            setLocalInvoice(publicKey, invoice)
            persistState()
            invoice
        }
    }

    private suspend fun reusablePrivateInvoice(
        publicKey: String,
    ): StoredInvoice? {
        val invoice = localInvoice(publicKey) ?: return null
        val refreshAt = clock.now().epochSeconds + invoiceRefreshBuffer.inWholeSeconds
        val decoded = (coreService.decode(invoice.bolt11) as? Scanner.Lightning)?.invoice ?: return null
        val isReusable = invoice.expiresAt > refreshAt &&
            !isReceivedInvoiceSettled(invoice.paymentHash) &&
            !decoded.isExpired &&
            decoded.amountSatoshis == 0uL &&
            PublicPaykitRepo.hasLightningRouteHints(invoice.bolt11)
        return invoice.takeIf { isReusable }
    }

    private fun privateReservation(
        publicKey: String,
        endpoint: Endpoint,
    ): PrivatePaymentEndpointReservationInput {
        val contactState = state?.contacts?.get(publicKey)
        val attribution = if (endpoint.methodId == MethodId.Bolt11) {
            val paymentHash = localInvoice(publicKey)?.takeIf { it.bolt11 == endpoint.value }?.paymentHash
            mapOf(
                "type" to "private_paykit",
                "counterparty" to publicKey,
            ) + listOfNotNull(paymentHash?.let { "payment_hash" to it }).toMap()
        } else {
            mapOf(
                "type" to "private_paykit",
                "counterparty" to publicKey,
            )
        }
        val expiresAt = contactState
            ?.let { localInvoice(publicKey) }
            ?.takeIf { endpoint.methodId == MethodId.Bolt11 && it.bolt11 == endpoint.value }
            ?.let { Instant.ofEpochSecond(it.expiresAt).toString() }

        return PrivatePaymentEndpointReservationInput(
            reservationId = privateReservationId(publicKey, endpoint),
            identifier = endpoint.methodId.rawValue,
            payload = endpoint.rawPayload,
            expiresAt = expiresAt,
            attribution = attribution,
        )
    }

    private fun privateReservationId(publicKey: String, endpoint: Endpoint): String {
        val payloadHashPrefix = MessageDigest.getInstance("SHA-256")
            .digest(endpoint.rawPayload.toByteArray(Charsets.UTF_8))
            .copyOfRange(0, 8)
            .toHex()
        return "$publicKey:${endpoint.methodId.rawValue}:$payloadHashPrefix"
    }

    private suspend fun cacheResolvedPrivateEndpoints(publicKey: String, endpoints: List<Endpoint>) {
        val contactState = ensureState().contacts.getOrPut(publicKey) { ContactState() }
        contactState.remoteEndpoints = endpoints.map { StoredPaymentEntry(it.methodId.rawValue, it.rawPayload) }
        persistState(markWalletBackup = true)
    }

    private suspend fun removePublishedEndpoints(
        isStillCurrent: (() -> Boolean)? = null,
        requireAcknowledgement: Boolean = false,
        onAcknowledged: (() -> Unit)? = null,
    ): Result<Unit> =
        withContext(serializedDispatcher) {
            runSuspendCatching {
                publicationMutex.withLock {
                    removePublishedEndpointsLocked(
                        isStillCurrent = isStillCurrent,
                        requireAcknowledgement = requireAcknowledgement,
                        onAcknowledged = onAcknowledged,
                    ).getOrThrow()
                }
            }
        }

    private suspend fun removePublishedEndpoints(
        publicKeys: Collection<String>,
        isStillCurrent: (() -> Boolean)? = null,
    ): Result<Unit> =
        withContext(serializedDispatcher) {
            publicationMutex.withLock {
                removePublishedEndpointsLocked(publicKeys, isStillCurrent)
            }
        }

    private suspend fun removePublishedEndpointsLocked(
        publicKeys: Collection<String>? = null,
        isStillCurrent: (() -> Boolean)? = null,
        requireAcknowledgement: Boolean = false,
        onAcknowledged: (() -> Unit)? = null,
    ): Result<Unit> =
        runSuspendCatching {
            checkPaykitContactSync(isStillCurrent)
            val peers = paykitSdkService.linkedPeers()
            checkPaykitContactSync(isStillCurrent)
            val cleanupPeers = peers
                .filter {
                    it.state == LinkedPeerState.LINKED || it.state == LinkedPeerState.LINKING ||
                        it.state == LinkedPeerState.RECOVERY_REQUIRED
                }
            if (requireAcknowledgement && cleanupPeers.any { normalizedPublicKey(it.counterparty) == null }) {
                throw PrivatePaykitError.PrivateUnavailable
            }
            val linkedPublicKeys = cleanupPeers.mapNotNull { normalizedPublicKey(it.counterparty) }.toSet()
            val blockedPublicKeys = peers.filter { it.state == LinkedPeerState.BLOCKED }
                .mapNotNull { normalizedPublicKey(it.counterparty) }
                .toSet()
            val keys = publicKeys ?: (
                knownSavedContactKeys + ensureState().contacts.keys + pendingDeletedContactCleanupPublicKeys() +
                    linkedPublicKeys
                )
            val normalizedBatch = normalizedPublicKeyBatch(keys)
            if (requireAcknowledgement && normalizedBatch.invalidKeys.isNotEmpty()) {
                throw PrivatePaykitError.PrivateUnavailable
            }
            discardInvalidCleanupKeys(normalizedBatch.invalidKeys, isStillCurrent)
            val normalizedKeys = normalizedBatch.normalizedKeys
            if (normalizedKeys.isEmpty()) {
                if (requireAcknowledgement) onAcknowledged?.invoke()
                return@runSuspendCatching
            }

            ensureState()
            checkPaykitContactSync(isStillCurrent)
            val cleanupStateByPublicKey = normalizedKeys.associateWith(::publishedEndpointCleanupState)
            val preparation = clearPrivatePaymentLists(
                normalizedKeys,
                linkedPublicKeys,
                blockedPublicKeys,
                isStillCurrent,
                requireAcknowledgement,
                onAcknowledged,
            )
            checkPaykitContactSync(isStillCurrent)
            val failedPublicKeys = preparation.failedPublicKeys.toMutableSet()
            var firstError = preparation.firstError

            val pendingRetryKeys = if (requireAcknowledgement) {
                emptySet()
            } else {
                drainPendingEndpointWithdrawals(preparation.clearedRetryKeys, isStillCurrent)
            }
            if (pendingRetryKeys.isNotEmpty()) {
                failedPublicKeys += pendingRetryKeys
                firstError = firstError ?: PrivatePaykitError.PrivateUnavailable
            }

            normalizedKeys.filterNot { it in failedPublicKeys }.forEach { publicKey ->
                if (publishedEndpointCleanupState(publicKey) != cleanupStateByPublicKey[publicKey]) {
                    failedPublicKeys += publicKey
                    firstError = firstError ?: PrivatePaykitError.PrivateUnavailable
                    Logger.warn(
                        "Deferred private Paykit cache cleanup for '${redacted(publicKey)}' because its state changed",
                        context = TAG,
                    )
                }
            }

            clearPublishedEndpointCache(normalizedKeys.filterNot { it in failedPublicKeys }, isStillCurrent)
            firstError?.let { throw it }
            checkPaykitContactSync(isStillCurrent)
            if (publicKeys != null) {
                publicPaykitRepo.syncPaykitApp(canSync = isStillCurrent?.let { current -> suspend { current() } })
                    .getOrThrow()
            }
        }.onFailure {
            checkPaykitContactSync(isStillCurrent)
            runSuspendCatching {
                settingsStore.update {
                    if (isStillCurrent?.invoke() == false) it else it.copy(publicPaykitCleanupPending = true)
                }
            }
                .onFailure(it::addSuppressed)
        }

    private suspend fun drainPendingEndpointWithdrawals(
        publicKeys: Collection<String>,
        isStillCurrent: (() -> Boolean)?,
    ): Set<String> {
        if (publicKeys.isEmpty()) return emptySet()

        var pendingKeys = pendingPrivateMessageDrainKeys(publicKeys)
        checkPaykitContactSync(isStillCurrent)
        if (pendingKeys.isNotEmpty()) {
            drainPendingPrivateMessages(
                reason = "private endpoint cleanup",
                retryKeys = pendingKeys,
                includeUnsavedPeers = true,
            )
            checkPaykitContactSync(isStillCurrent)
            pendingKeys = pendingPrivateMessageDrainKeys(publicKeys)
        }
        checkPaykitContactSync(isStillCurrent)
        if (pendingKeys.isNotEmpty()) {
            Logger.warn(
                "Private Paykit endpoint withdrawal remains pending for ${pendingKeys.map(::redacted)}",
                context = TAG,
            )
        }
        return pendingKeys
    }

    private suspend fun syncPaykitAppAfterCleanup(isStillCurrent: (() -> Boolean)? = null): Result<Unit> =
        publicPaykitRepo.syncPaykitApp(canSync = isStillCurrent?.let { current -> suspend { current() } }).onFailure {
            runSuspendCatching {
                settingsStore.update {
                    if (isStillCurrent?.invoke() == false) it else it.copy(publicPaykitCleanupPending = true)
                }
            }
                .onFailure(it::addSuppressed)
        }

    private suspend fun clearPrivatePaymentLists(
        publicKeys: Collection<String>,
        linkedPublicKeys: Set<String>,
        blockedPublicKeys: Set<String>,
        isStillCurrent: (() -> Boolean)? = null,
        requireAcknowledgement: Boolean = false,
        onAcknowledged: (() -> Unit)? = null,
    ): PrivateEndpointCleanupPreparation {
        val cleanupKeys = publicKeys.filter {
            it in linkedPublicKeys || state?.contacts?.get(it)?.hasPublishedPrivatePaymentList == true
        }
        // A blocked peer is sent no withdrawal, so it has none to acknowledge.
        val acknowledgementKeys = cleanupKeys.filterNot { it in blockedPublicKeys }
        if (cleanupKeys.isEmpty()) {
            if (requireAcknowledgement) onAcknowledged?.invoke()
            return PrivateEndpointCleanupPreparation(emptyList(), emptySet(), null)
        }

        return runSuspendCatching {
            val report = paykitSdkService.clearPrivatePaymentLists(cleanupKeys, isStillCurrent) {
                if (requireAcknowledgement && hasAcknowledgedWithdrawals(it, acknowledgementKeys)) {
                    onAcknowledged?.invoke()
                }
            }
            if (requireAcknowledgement) {
                when {
                    report != null -> if (!hasAcknowledgedWithdrawals(report, acknowledgementKeys)) {
                        throw PrivatePaykitError.PrivateUnavailable
                    }
                    acknowledgementKeys.isEmpty() -> onAcknowledged?.invoke()
                    else -> throw PrivatePaykitError.PrivateUnavailable
                }
            }
            if (report == null) {
                return@runSuspendCatching PrivateEndpointCleanupPreparation(emptyList(), emptySet(), null)
            }
            logPrivatePaymentListDeliveryFailures(report, "cleanup")
            val failedPublicKeys = (
                report.failedToQueue.map { it.counterparty } +
                    report.failedToDeliver.map { it.counterparty }
                ).mapNotNull(::normalizedPublicKey).toSet()
            val clearedRetryKeys = report.cleared.mapNotNull { normalizedPublicKey(it.counterparty) }
                .filterNot { it in failedPublicKeys }
            PrivateEndpointCleanupPreparation(
                clearedRetryKeys,
                failedPublicKeys,
                PrivatePaykitError.PrivateUnavailable.takeIf { failedPublicKeys.isNotEmpty() },
            )
        }.getOrElse {
            Logger.warn("Failed to clear private Paykit endpoints: ${it::class.simpleName}", context = TAG)
            PrivateEndpointCleanupPreparation(emptyList(), cleanupKeys.toSet(), it)
        }
    }

    private fun hasAcknowledgedWithdrawals(
        report: PrivatePaymentListDeliveryReport,
        publicKeys: Collection<String>,
    ): Boolean {
        if (report.failedToQueue.isNotEmpty() || report.failedToDeliver.isNotEmpty()) return false
        return publicKeys.all { publicKey ->
            val clear = report.cleared.singleOrNull { normalizedPublicKey(it.counterparty) == publicKey }
            val messageId = clear?.outboundMessageId
            clear?.error == null && messageId != null && report.acknowledged.any {
                normalizedPublicKey(it.counterparty) == publicKey && it.outboundMessageId == messageId
            }
        }
    }

    private suspend fun clearPublishedEndpointCache(
        publicKeys: Collection<String>,
        isStillCurrent: (() -> Boolean)? = null,
    ) {
        if (publicKeys.isEmpty()) return
        checkPaykitContactSync(isStillCurrent)

        publicKeys.forEach { publicKey ->
            state?.contacts?.get(publicKey)?.let { contactState ->
                contactState.remoteEndpoints = emptyList()
                contactState.localInvoice = null
                contactState.hasPublishedPrivatePaymentList = false
                if (!contactState.hasCacheState) {
                    state?.contacts?.remove(publicKey)
                }
            }
        }

        persistState(markWalletBackup = true, isStillCurrent = isStillCurrent)
        updateDeletedContactCleanupPending(publicKeys, isPending = false, isStillCurrent = isStillCurrent)
    }

    private suspend fun discardInvalidCleanupKeys(
        publicKeys: Collection<String>,
        isStillCurrent: (() -> Boolean)? = null,
    ) {
        if (publicKeys.isEmpty()) return

        val contactState = ensureState().contacts
        checkPaykitContactSync(isStillCurrent)
        var didRemoveContactState = false
        publicKeys.forEach { publicKey ->
            Logger.warn("Dropped invalid private Paykit cleanup key '${redacted(publicKey)}'", context = TAG)
            didRemoveContactState = contactState.remove(publicKey) != null || didRemoveContactState
        }
        if (didRemoveContactState) {
            persistState(markWalletBackup = true, isStillCurrent = isStillCurrent)
        }
        updateDeletedContactCleanupPending(publicKeys, isPending = false, isStillCurrent = isStillCurrent)
    }

    private fun publishedEndpointCleanupState(publicKey: String): PublishedEndpointCleanupState {
        val contactState = state?.contacts?.get(publicKey)
        return PublishedEndpointCleanupState(
            remoteEndpoints = contactState?.remoteEndpoints.orEmpty(),
            localInvoice = contactState?.localInvoice,
            hasPublishedPrivatePaymentList = contactState?.hasPublishedPrivatePaymentList == true,
        )
    }

    private fun normalizedPublicKeyBatch(publicKeys: Collection<String>): NormalizedPublicKeyBatch {
        val invalidKeys = mutableSetOf<String>()
        val normalizedKeys = publicKeys.mapNotNull { publicKey ->
            normalizedPublicKey(publicKey) ?: run {
                invalidKeys += publicKey
                null
            }
        }.distinct()
        return NormalizedPublicKeyBatch(normalizedKeys, invalidKeys)
    }

    private suspend fun clearUnsavedContactState(
        savedPublicKeys: Collection<String>,
        isStillCurrent: (() -> Boolean)? = null,
    ): Result<Unit> =
        withContext(serializedDispatcher) {
            runSuspendCatching {
                checkPaykitContactSync(isStillCurrent)
                val savedKeys = savedPublicKeys.mapNotNull { normalizedPublicKey(it) }.toSet()
                clearContactStates(ensureState().contacts.keys.filter { it !in savedKeys }, isStillCurrent)
                checkPaykitContactSync(isStillCurrent)
                addressReservationRepo.clearContactAssignments(savedKeys, isStillCurrent)
            }
        }

    private suspend fun clearContactStates(
        publicKeys: Collection<String>,
        isStillCurrent: (() -> Boolean)? = null,
    ) {
        if (publicKeys.isEmpty()) return

        val contacts = ensureState().contacts
        checkPaykitContactSync(isStillCurrent)
        publicKeys.forEach(contacts::remove)
        persistState(markWalletBackup = true, isStillCurrent = isStillCurrent)
    }

    private suspend fun privatePayableEndpoints(
        endpoints: List<Endpoint>,
        publicKey: String,
        allowUsedOnchainAddress: Boolean,
    ): List<Endpoint> {
        val payable = publicPaykitRepo.payableEndpoints(endpoints)
        val onchainAddresses = payable.filter { it.methodId.isOnchain && !allowUsedOnchainAddress }.map { it.value }
        val addressUsage = if (onchainAddresses.isEmpty()) emptyMap() else coreService.getAddressUsage(onchainAddresses)
        val attemptedHashes = attemptedOutboundBolt11PaymentHashes()
        val staleLightningHashes = mutableSetOf<String>()
        val reusable = payable.filter { endpoint ->
            when {
                endpoint.methodId == MethodId.Bolt11 -> {
                    val invoice = decodeBolt11(endpoint.value) ?: return@filter false
                    val paymentHash = invoice.paymentHash.toHex().lowercase()
                    if (attemptedHashes == null) {
                        // Unknown while the node or Spark can't list its payments: the invoice may be paid already.
                        false
                    } else if (paymentHash in attemptedHashes) {
                        staleLightningHashes += paymentHash
                        Logger.warn(
                            "Ignoring already-attempted private Paykit invoice for '${redacted(publicKey)}'",
                            context = TAG,
                        )
                        false
                    } else if (!canRouteToPayee(endpoint.value, invoice)) {
                        staleLightningHashes += paymentHash
                        Logger.warn(
                            "Ignoring private Paykit invoice without route hints or a public payee for " +
                                "'${redacted(publicKey)}'",
                            context = TAG,
                        )
                        false
                    } else {
                        true
                    }
                }
                endpoint.methodId.isOnchain && !allowUsedOnchainAddress -> {
                    val isUsed = runSuspendCatching { addressUsage.getValue(endpoint.value).getOrThrow() }
                        .onFailure {
                            Logger.warn(
                                "Failed to check private Paykit endpoint usage for '${redacted(publicKey)}'",
                                it,
                                context = TAG,
                            )
                        }
                        .getOrDefault(true)
                    !isUsed
                }
                else -> true
            }
        }

        if (staleLightningHashes.isNotEmpty()) {
            discardRemoteLightningEndpoints(publicKey, staleLightningHashes).onFailure {
                if (it is CancellationException) throw it
                Logger.warn(
                    "Failed to discard already-attempted private Paykit invoice for '${redacted(publicKey)}'",
                    it,
                    context = TAG,
                )
            }
        }
        return reusable
    }

    private suspend fun shouldDiscardRemoteLightningEntry(
        entry: StoredPaymentEntry,
        paymentHashes: Set<String>,
    ): Boolean {
        if (entry.methodId != MethodId.Bolt11.rawValue) return false
        val endpoint = PublicPaykitRepo.parseEndpoint(entry.methodId, entry.endpointData) ?: return false
        val paymentHash = paymentHashForBolt11(endpoint.value)?.lowercase() ?: return false
        return paymentHash in paymentHashes
    }

    private suspend fun isDeletingProfile(): Boolean {
        profileRecoveryReady.await()
        return _isProfileDeletionInProgress.value
    }

    private suspend fun canPublishPrivateEndpoints(
        status: IdentityStatus? = null,
        priority: Priority = Priority.Ordered,
    ): Boolean {
        if (isDeletingProfile()) return false
        val settings = settingsStore.data.first()
        val locallyEligible = settings.sharesPrivatePaykitEndpoints &&
            !isContactSharingCleanupPending() &&
            App.currentActivity?.value != null &&
            walletRepo.walletExists() &&
            canReceiveNow()
        if (!locallyEligible || isDeletingProfile()) return false
        val hasAccess = if (status?.publicKey != null) {
            status.capability == PubkyIdentityCapability.PRIVATE_LINK_CAPABLE
        } else {
            hasPrivatePaymentAccessForCurrentProfile(priority)
        }
        return hasAccess && !isDeletingProfile()
    }

    // Savings give an address and Spark an invoice without the node
    private suspend fun canReceiveNow(): Boolean = lightningRepo.lightningState.value.nodeLifecycleState.isRunning() ||
        onchainReadiness.state.value.addressWait() == OnchainAddressWait.NONE || lightningRepo.canReceiveWithSpark()

    private suspend fun hasPrivatePaymentAccessForCurrentProfile(priority: Priority): Boolean = runSuspendCatching {
        paykitSdkService.hasPrivatePaymentAccess(priority)
    }.onFailure {
        if (it == PaykitPaymentRequestError.OperationInProgress) throw it
    }.getOrDefault(false)

    private suspend fun isContactSharingCleanupPending(): Boolean =
        cacheStore.data.first().cleanupPending

    private suspend fun hasPublishedPrivateEndpoints(): Boolean =
        ensureState().contacts.values.any { it.hasPublishedPrivatePaymentList }

    private suspend fun updateContactSharingCleanupPending(
        isPending: Boolean,
        isStillCurrent: (() -> Boolean)? = null,
    ) {
        checkPaykitContactSync(isStillCurrent)
        if (isPending) invalidateContactPreparation()
        cacheStore.update {
            if (isStillCurrent?.invoke() == false) it else it.copy(cleanupPending = isPending)
        }
    }

    private suspend fun pendingDeletedContactCleanupPublicKeys(): Set<String> =
        cacheStore.data.first().deletedContactCleanupPendingPublicKeys

    private suspend fun updateDeletedContactCleanupPending(publicKey: String, isPending: Boolean) =
        updateDeletedContactCleanupPending(listOf(publicKey), isPending)

    private suspend fun updateDeletedContactCleanupPending(
        publicKeys: Collection<String>,
        isPending: Boolean,
        isStillCurrent: (() -> Boolean)? = null,
    ) {
        if (publicKeys.isEmpty()) return

        cacheStore.update {
            if (isStillCurrent?.invoke() == false) return@update it
            val pendingKeys = if (isPending) {
                it.deletedContactCleanupPendingPublicKeys + publicKeys
            } else {
                it.deletedContactCleanupPendingPublicKeys - publicKeys.toSet()
            }
            it.copy(deletedContactCleanupPendingPublicKeys = pendingKeys)
        }
    }

    private suspend fun retryPendingDeletedContactEndpointRemoval(
        savedPublicKeys: Collection<String>,
        isStillCurrent: (() -> Boolean)? = null,
    ): Result<Unit> = withContext(serializedDispatcher) {
        runSuspendCatching {
            checkPaykitContactSync(isStillCurrent)
            val savedKeys = savedPublicKeys.mapNotNull { normalizedPublicKey(it) }.toSet()
            val pendingKeys = pendingDeletedContactCleanupPublicKeys()
            updateDeletedContactCleanupPending(pendingKeys.intersect(savedKeys), false, isStillCurrent)
            val cleanupKeys = pendingKeys - savedKeys
            if (cleanupKeys.isEmpty()) return@runSuspendCatching

            val removalResult = removePublishedEndpoints(cleanupKeys, isStillCurrent)
            checkPaykitContactSync(isStillCurrent)
            val remainingPendingKeys = pendingDeletedContactCleanupPublicKeys()
            val successfulKeys = cleanupKeys
                .mapNotNull(::normalizedPublicKey)
                .filterNot { it in remainingPendingKeys }
            clearContactStates(successfulKeys, isStillCurrent)
            checkPaykitContactSync(isStillCurrent)
            addressReservationRepo.removeContactAssignments(successfulKeys, isStillCurrent)
            removalResult.getOrThrow()
        }
    }

    private suspend fun settledPrivateInvoicePaymentHashes(): List<String> {
        val settled = receivedSettledPaymentHashes()
        return ensureState().contacts.values
            .mapNotNull { it.localInvoice }
            .map { it.paymentHash }
            .filter(settled::contains)
    }

    private suspend fun paymentHashForBolt11(bolt11: String): String? = decodeBolt11(bolt11)?.paymentHash?.toHex()

    private suspend fun decodeBolt11(bolt11: String): LightningInvoice? =
        runSuspendCatching { (coreService.decode(bolt11) as? Scanner.Lightning)?.invoice }.getOrNull()

    private suspend fun canRouteToPayee(bolt11: String, invoice: LightningInvoice): Boolean {
        if (PublicPaykitRepo.hasLightningRouteHints(bolt11)) return true
        val payeeNodeId = invoice.payeeNodeId?.toHex() ?: return false
        return lightningRepo.canRouteWithoutHints(payeeNodeId)
    }

    /** Null while the node or Spark can't list its payments, so a payment either may have made isn't read as none. */
    private suspend fun attemptedOutboundBolt11PaymentHashes(): Set<String>? {
        val payments = lightningRepo.getPayments().getOrElse {
            if (it is CancellationException) throw it
            return null
        }
        val sparkHashes = sparkRepo.attemptedLightningPaymentHashes() ?: return null
        return payments
            .filter {
                it.direction == PaymentDirection.OUTBOUND &&
                    it.status != PaymentStatus.FAILED &&
                    it.kind is PaymentKind.Bolt11
            }
            .map { it.id.lowercase() }
            .toSet() + sparkHashes
    }

    private suspend fun isReceivedInvoiceSettled(paymentHash: String): Boolean =
        paymentHash in receivedSettledPaymentHashes()

    private suspend fun receivedSettledPaymentHashes(): Set<String> =
        lightningRepo.getPayments().getOrElse {
            if (it is CancellationException) throw it
            emptyList()
        }
            .filter {
                it.direction == PaymentDirection.INBOUND &&
                    it.status == PaymentStatus.SUCCEEDED &&
                    it.kind is PaymentKind.Bolt11
            }
            .map { it.id }
            .toSet() + sparkRepo.receivedLightningPaymentHashes()

    private suspend fun rememberReceivedInvoicePaymentHash(paymentHash: String, publicKey: String) {
        if (paymentHash.isBlank()) return
        val contactState = ensureState().contacts.getOrPut(publicKey) { ContactState() }
        if (paymentHash in contactState.receivedInvoicePaymentHashes) return
        contactState.receivedInvoicePaymentHashes =
            (contactState.receivedInvoicePaymentHashes + paymentHash)
                .takeLast(MAX_RECEIVED_INVOICE_HASHES_PER_CONTACT)
        persistState()
    }

    private fun localInvoice(publicKey: String): StoredInvoice? {
        val contactState = state?.contacts?.get(publicKey) ?: return null
        return contactState.localInvoice
    }

    private suspend fun setLocalInvoice(publicKey: String, invoice: StoredInvoice) {
        val contactState = ensureState().contacts.getOrPut(publicKey) { ContactState() }
        contactState.localInvoice = invoice
    }

    private fun rememberSavedContacts(publicKeys: Collection<String>, replacing: Boolean): List<String> {
        val normalizedKeys = publicKeys.mapNotNull { normalizedPublicKey(it) }.distinct()
        val newKeys = normalizedKeys.filter { it !in knownSavedContactKeys }
        currentLightningRefresh()?.remainingKeys?.addAll(newKeys)
        if (replacing) {
            knownSavedContactKeys.clear()
            unavailableLinkRetryAt.keys.retainAll(normalizedKeys.toSet())
        }
        knownSavedContactKeys.addAll(normalizedKeys)
        return normalizedKeys
    }

    private fun knownSavedContact(publicKey: String): String? {
        val normalizedKey = normalizedPublicKey(publicKey) ?: return null
        return normalizedKey.takeIf { it in knownSavedContactKeys }
    }

    private fun normalizedPublicKey(publicKey: String): String? = PubkyPublicKeyFormat.normalized(publicKey)

    private fun redacted(publicKey: String): String = PubkyPublicKeyFormat.redacted(publicKey)

    private suspend fun ensureState(): PrivatePaykitState {
        profileRemovalStore.requireAccess()
        state?.let { return it }
        val loaded = PrivatePaykitState(cacheStore.data.first())
        profileRemovalStore.requireAccess()
        // A teardown or restore may have installed a newer state while this cold read was suspended.
        return state ?: loaded.also { state = it }
    }

    private suspend fun persistState(
        markWalletBackup: Boolean = false,
        preserveCleanupMarkers: Boolean = true,
        isStillCurrent: (() -> Boolean)? = null,
    ) {
        profileRemovalStore.requireAccess()
        val currentState = state ?: PrivatePaykitState()
        cacheStore.update {
            if (isStillCurrent?.invoke() == false) return@update it
            currentState.cacheState(
                cleanupPending = if (preserveCleanupMarkers) it.cleanupPending else false,
                deletedContactCleanupPendingPublicKeys = if (preserveCleanupMarkers) {
                    it.deletedContactCleanupPendingPublicKeys
                } else {
                    emptySet()
                },
            )
        }
        if (markWalletBackup) notifyBackupStateChanged()
    }

    private fun notifyBackupStateChanged() {
        _backupStateVersion.update { it + 1 }
    }
}

internal data class PrivatePaykitBackupSnapshot(val state: String?, val sdkVersion: Long)
