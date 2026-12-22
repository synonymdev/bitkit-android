package to.bitkit.services

import android.content.Context
import androidx.annotation.VisibleForTesting
import com.synonym.paykit.AllowanceAccountingReconciliation
import com.synonym.paykit.AllowanceAccountingState
import com.synonym.paykit.AllowanceAssociationRecord
import com.synonym.paykit.AllowanceCandidate
import com.synonym.paykit.AllowanceFilter
import com.synonym.paykit.AllowanceLocalRole
import com.synonym.paykit.AllowanceRecord
import com.synonym.paykit.AllowanceSelectionInput
import com.synonym.paykit.AllowanceTerms
import com.synonym.paykit.ContactRecord
import com.synonym.paykit.ContactUpdate
import com.synonym.paykit.EndpointSyncReport
import com.synonym.paykit.IdentityStatus
import com.synonym.paykit.LinkedPeerRecord
import com.synonym.paykit.LinkedPeerState
import com.synonym.paykit.OutboundPrivateCounterpartySendReport
import com.synonym.paykit.OutboundPrivateSendReport
import com.synonym.paykit.PaykitAndroid
import com.synonym.paykit.PaykitAppCapabilities
import com.synonym.paykit.PaykitException
import com.synonym.paykit.PaykitIdentitySecretKey
import com.synonym.paykit.PaykitProfile
import com.synonym.paykit.PaykitProfileRecord
import com.synonym.paykit.PaykitSdk
import com.synonym.paykit.PaykitSdkDefaults
import com.synonym.paykit.PaykitStateObservation
import com.synonym.paykit.PaymentAmountContext
import com.synonym.paykit.PaymentAttemptDecision
import com.synonym.paykit.PaymentAttemptRecord
import com.synonym.paykit.PaymentConversion
import com.synonym.paykit.PaymentDeadline
import com.synonym.paykit.PaymentExecutionChecks
import com.synonym.paykit.PaymentOccurrence
import com.synonym.paykit.PaymentOccurrenceRecord
import com.synonym.paykit.PaymentOutcomeReport
import com.synonym.paykit.PaymentPayload
import com.synonym.paykit.PaymentProofSubmission
import com.synonym.paykit.PaymentReference
import com.synonym.paykit.PaymentRequestAmount
import com.synonym.paykit.PaymentRequestFilter
import com.synonym.paykit.PaymentRequestLifecycleState
import com.synonym.paykit.PaymentRequestLocalRole
import com.synonym.paykit.PaymentRequestRead
import com.synonym.paykit.PaymentRequestRecord
import com.synonym.paykit.PaymentRequestRecurrence
import com.synonym.paykit.PaymentRequestScope
import com.synonym.paykit.PaymentRequestTerms
import com.synonym.paykit.PaymentTarget
import com.synonym.paykit.PrivateContactPaymentResolution
import com.synonym.paykit.PrivateJsonObject
import com.synonym.paykit.PrivateMessageSchedulingSnapshot
import com.synonym.paykit.PrivatePaymentEndpointCandidate
import com.synonym.paykit.PrivatePaymentEndpointReservationCancellation
import com.synonym.paykit.PrivatePaymentEndpointSelectionRequest
import com.synonym.paykit.PrivatePaymentListDeliveryReport
import com.synonym.paykit.PrivatePaymentListReservationUpdateInput
import com.synonym.paykit.PrivatePaymentResolutionState
import com.synonym.paykit.PrivatePaymentResolutionStatus
import com.synonym.paykit.PrivateReceivingDetail
import com.synonym.paykit.PrivateReceivingDetailReservationResponse
import com.synonym.paykit.PrivateReceivingDetailReservationResponseKind
import com.synonym.paykit.PrivateStreamCounterpartyIntakeReport
import com.synonym.paykit.ProfileResolution
import com.synonym.paykit.PubkyAuthCompanionClaim
import com.synonym.paykit.PubkyClientConfig
import com.synonym.paykit.PubkyIdentityCapability
import com.synonym.paykit.PubkyLocalSecretKey
import com.synonym.paykit.PubkyProfile
import com.synonym.paykit.PubkyProfileSnapshot
import com.synonym.paykit.PubkyProfileUpdate
import com.synonym.paykit.PubkySessionAccess
import com.synonym.paykit.PubkySessionBootstrap
import com.synonym.paykit.PubkySessionBootstrapResult
import com.synonym.paykit.PublicContactPaymentResolution
import com.synonym.paykit.PublicPaymentEndpointCandidate
import com.synonym.paykit.PublicPaymentEndpointSelectionRequest
import com.synonym.paykit.PublicReceivingDetail
import com.synonym.paykit.ReceiptAmount
import com.synonym.paykit.ReceiptDraft
import com.synonym.paykit.ReceiptIssuanceView
import com.synonym.paykit.SdkPaymentAdapter
import com.synonym.paykit.SdkPubkySessionProvider
import com.synonym.paykit.defaultConfig
import com.synonym.paykit.defaultPubkyClientConfig
import com.synonym.paykit.parsePubkyAuthUrl
import com.synonym.paykit.paykitAuthorizerSessionCapabilities
import com.synonym.paykit.paymentProofEventLen
import com.synonym.paykit.pubkyAppProfileSessionCapabilities
import com.synonym.paykit.pubkyPublicKeyFromSecret
import com.synonym.paykit.pubkySecretKeyFromBip39Mnemonic
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.lightningdevkit.ldknode.Network
import to.bitkit.async.BaseCoroutineScope
import to.bitkit.data.ProfileRemovalPending
import to.bitkit.data.ProfileRemovalStore
import to.bitkit.data.PubkyStore
import to.bitkit.data.SettingsStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.sharedpubky.SharedPubkyClient
import to.bitkit.data.sharedpubky.SharedPubkyContract
import to.bitkit.di.IoDispatcher
import to.bitkit.env.Env
import to.bitkit.ext.fromHex
import to.bitkit.ext.nowMillis
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.ext.withWipeLock
import to.bitkit.models.PubkyAuthClaim
import to.bitkit.models.PubkyAuthClaimCodec
import to.bitkit.models.PubkyAuthRequest
import to.bitkit.models.PubkyAuthRequestError
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.repositories.Endpoint
import to.bitkit.repositories.PaykitBillingPeriod
import to.bitkit.repositories.PaykitPaymentRequestError
import to.bitkit.repositories.PaykitReceiptCandidate
import to.bitkit.repositories.PubkyContactError
import to.bitkit.repositories.PublicPaykitRepo
import to.bitkit.services.PaykitSdkOperationLock.Priority
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource

data class PaykitPreparedPrivateContactPayment(
    val resolution: PaykitPrivateContactPaymentResolution,
    val linkState: LinkedPeerState?,
)

data class PaykitPrivateContactPaymentResolution(
    val status: PrivatePaymentResolutionStatus,
    val state: PrivatePaymentResolutionState,
    val privatePaymentListVersion: ULong?,
    val payableEndpoints: List<PaykitResolvedPaymentEndpoint>,
)

data class PaykitPublicContactPaymentResolution(
    val payableEndpoints: List<PaykitResolvedPaymentEndpoint>,
)

internal class PublicEndpointSync(val report: EndpointSyncReport, val epoch: Long)

data class PaykitResolvedPaymentEndpoint(
    val appId: String,
    val identifier: String,
    val payload: String,
)

data class PaykitPaymentRequestProposalTerms(
    val amountValue: String,
    val amountAsset: String,
    val paymentReference: String,
    val proposalExpiresAt: String,
    val acceptedPaymentEndpointIdentifiers: List<String>,
    val metadataJson: String,
    val recurrence: PaykitPaymentRequestRecurrenceTerms? = null,
    val conversion: PaymentConversion? = null,
    val paymentDeadline: PaymentDeadline? = null,
)

data class PaykitPaymentRequestRecurrenceTerms(
    val every: UInt,
    val unit: String,
    val startsAt: String,
    val anchor: String,
    val endsAt: String? = null,
)

class PubkyFileNotFoundError : AppError("Pubky file not found")

/** Which public read slots a public Pubky read may use. */
enum class PaykitReadLane {
    /**
     * A read for what the user is looking at or waiting on; it takes only a shared read slot, and a freed read slot
     * goes to it before any waiting bulk read.
     */
    Interactive,

    /** A background read over many keys; it also takes a bulk slot, so bulk reads never fill every read slot. */
    Bulk,
}

/** A public Pubky read that ran out of the timeout its caller gave it once it held a read slot. */
class PaykitReadTimeoutError(timeout: Duration) : AppError("Public Pubky read timed out after $timeout")

/** A Paykit setup whose caller was cancelled before it finished. */
class PaykitSetupInterrupted(cause: Throwable) : AppError("Paykit setup was interrupted", cause)

private class TimedRead<T>(val value: T)

private class PaykitPublicReadSlots(slots: Int) {
    private val lock = Any()
    private var free = slots
    private val interactiveWaiters = ArrayDeque<CompletableDeferred<Unit>>()
    private val bulkWaiters = ArrayDeque<CompletableDeferred<Unit>>()

    suspend fun <T> withSlot(lane: PaykitReadLane, block: suspend () -> T): T {
        acquire(lane)
        return try {
            block()
        } finally {
            release()
        }
    }

    private suspend fun acquire(lane: PaykitReadLane) {
        val waiters = when (lane) {
            PaykitReadLane.Interactive -> interactiveWaiters
            PaykitReadLane.Bulk -> bulkWaiters
        }
        val slot = synchronized(lock) {
            if (free > 0) {
                free--
                return
            }
            CompletableDeferred<Unit>().also(waiters::addLast)
        }
        try {
            slot.await()
        } catch (error: CancellationException) {
            if (synchronized(lock) { !waiters.remove(slot) }) release()
            throw error
        }
    }

    private fun release() {
        val next = synchronized(lock) {
            (interactiveWaiters.removeFirstOrNull() ?: bulkWaiters.removeFirstOrNull()).also { if (it == null) free++ }
        }
        next?.complete(Unit)
    }
}

@Singleton
class PaykitSdkService @Inject constructor(
    @ApplicationContext private val context: Context,
    private val keychain: Keychain,
    private val pubkyStore: PubkyStore,
    sharedPubky: SharedPubkyClient,
    @IoDispatcher ioDispatcher: CoroutineDispatcher,
    private val settingsStore: SettingsStore,
    private val profileRemovalStore: ProfileRemovalStore,
) : BaseCoroutineScope(ioDispatcher, TAG) {
    private val profileLogoutLock = Any()
    private var capturedProfileLogout: PaykitProfileLogout? = null
    private val sessionProvider = PaykitSdkSessionProvider(
        keychain,
        sharedPubky,
        onAccessReplaced = ::revokeProfileLogout
    )
    private val paymentAdapter = PaykitSdkPaymentAdapter()
    private val pubkyClientConfig by lazy { paykitPubkyClientConfig() }
    private var bootstrapFactory = {
        PubkySessionBootstrap.withPubkyClientConfig(
            clientId = BitkitPaykitSdkConfig.clientId,
            pubkyClient = pubkyClientConfig,
        )
    }
    private val cachedBootstrap by lazy { bootstrapFactory() }
    private val identityRepublishMutex = Mutex()

    @Volatile
    private var identityRepublishJob: Job? = null
    private var republishPublicKey: String? = null
    private var nextIdentityRepublishAt = 0L
    private var lastIdentityRepublishAt = 0L
    private val handleMutex = Mutex()
    private val operationLock = PaykitSdkOperationLock { profileRemovalStore.requireAccess() }
    private val publicEndpointEpoch = AtomicLong()
    private val publicReadSlots = PaykitPublicReadSlots(PUBLIC_READ_PERMITS)
    private val bulkReadPermits = Semaphore(BULK_READ_PERMITS)
    private val setupMutex = Mutex()
    private var isSetup = CompletableDeferred<Unit>()
    private var setupFailed = false
    private var publicRecoverySetup = false
    private var platformInitializer: () -> Unit = { PaykitAndroid.initializeOrThrow(context) }

    @Volatile
    private var sdk: PaykitSdk? = null

    @Volatile
    internal var runtimeGeneration = 0L
        private set

    private var cachedPaykitKey: PaykitKeyGeneration? = null
    private var cachedBackupState: PaykitBackupStateSnapshot? = null
    private val _backupStateVersion = MutableStateFlow(0L)
    val backupStateVersion: StateFlow<Long> = _backupStateVersion.asStateFlow()
    private val _isPaymentSubmissionActive = MutableStateFlow(false)
    private val paymentReviews = mutableSetOf<Any>()
    val isPaymentSubmissionActive: StateFlow<Boolean> = _isPaymentSubmissionActive.asStateFlow()

    private var sdkFactory: () -> PaykitSdk = {
        PaykitSdk.withPaymentAdapterAndPubkySharedStateAndClientConfig(
            sessionProvider = sessionProvider,
            paymentAdapter = paymentAdapter,
            config = paykitSdkConfig(),
            pubkyClient = pubkyClientConfig,
        )
    }

    internal constructor(
        context: Context,
        keychain: Keychain,
        pubkyStore: PubkyStore,
        bootstrapFactory: (() -> PubkySessionBootstrap)? = null,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        sharedPubky: SharedPubkyClient = SharedPubkyClient(context, ioDispatcher),
        platformInitializer: (() -> Unit)? = null,
        settingsStore: SettingsStore,
        profileRemovalStore: ProfileRemovalStore = ProfileRemovalStore.inMemoryForTesting(),
        sdkFactory: () -> PaykitSdk,
    ) : this(context, keychain, pubkyStore, sharedPubky, ioDispatcher, settingsStore, profileRemovalStore) {
        this.sdkFactory = sdkFactory
        if (bootstrapFactory != null) this.bootstrapFactory = bootstrapFactory
        if (platformInitializer == null) {
            isSetup.complete(Unit)
        } else {
            this.platformInitializer = platformInitializer
        }
    }

    suspend fun initialize() {
        initialize { initializeRuntime() }
    }

    /** Makes public reads and explicit local recovery available without restoring or publishing saved access. */
    internal suspend fun preparePublicProfileRecovery() {
        setupMutex.withLock {
            if (isSetup.isCompleted && !setupFailed) return
            if (setupFailed) isSetup = CompletableDeferred()
            try {
                platformInitializer()
                setupFailed = false
                publicRecoverySetup = true
                // Preserve the barrier that callers may already be awaiting on a cold start.
                isSetup.complete(Unit)
            } catch (error: CancellationException) {
                failSetup(PaykitSetupInterrupted(error))
                throw error
            } catch (error: Throwable) {
                failSetup(error)
                throw error
            }
        }
    }

    /** Local credential removal only; it must not initialize a retained session or swallow storage failures. */
    internal suspend fun forgetLocalProfileAccess() {
        operationLock.requireProfileRemoval()
        operationLock.withLock {
            operationLock.requireProfileRemoval()
            try {
                sessionProvider.clearSessionAccess()
            } finally {
                resetRuntime()
                notifyBackupStateChanged()
            }
        }
    }

    internal suspend fun captureProfileLogout(
        publicKey: String,
        isOwnerCurrent: () -> Boolean,
    ): PaykitProfileLogout {
        operationLock.requireProfileRemoval()
        return operationLock.withLock {
            val existing = checkNotNull(sdk) { "An original live profile session is required" }
            val generation = runtimeGeneration
            val requireOriginal = {
                check(isOwnerCurrent() && runtimeGeneration == generation && sdk === existing) {
                    "The profile identity changed"
                }
            }
            requireOriginal()
            check(synchronized(profileLogoutLock) { capturedProfileLogout?.isCurrent() != true }) {
                "A profile removal confirmation is already active"
            }
            val target = keychain.captureProfileCredentials(requireOriginal)
            val validateSigner = sessionProvider.captureOriginalSigner(publicKey)
            var captured: PaykitProfileLogout? = null
            try {
                completeSdkCall {
                    val native = existing.captureGrantLogout(publicKey)
                    captured = PaykitProfileLogout(native, target, validateSigner) {
                        isOwnerCurrent() && runtimeGeneration == generation && sdk === existing
                    }
                }
                requireOriginal()
                val logout = checkNotNull(captured)
                validateOriginalProfileCredentials(logout)
                check(PubkyPublicKeyFormat.matches(logout.binding.publicKey, publicKey)) {
                    "The captured logout belongs to another profile"
                }
                synchronized(profileLogoutLock) { capturedProfileLogout = logout }
                logout
            } catch (error: Throwable) {
                captured?.revoke()
                throw error
            }
        }
    }

    internal fun revokeProfileLogout() {
        val previous = synchronized(profileLogoutLock) {
            capturedProfileLogout.also { capturedProfileLogout = null }
        }
        previous?.revoke()
    }

    internal suspend fun executeProfileLogout(logout: PaykitProfileLogout) {
        operationLock.requireProfileRemoval()
        logout.requireCurrent()
        if (logout.reconcileAcknowledgement()) return
        try {
            withContext(NonCancellable) {
                operationLock.requireProfileRemoval()
                validateOriginalProfileCredentials(logout)
                logout.native.prepareAttempt().use { attempt ->
                    operationLock.requireProfileRemoval()
                    validateOriginalProfileCredentials(logout)
                    logout.retainAcknowledgement(attempt.execute())
                }
            }
        } finally {
            logout.reconcileAcknowledgement()
        }
    }

    internal suspend fun validateProfileLogout(logout: PaykitProfileLogout) {
        operationLock.requireProfileRemoval()
        operationLock.withLock { validateOriginalProfileCredentials(logout) }
    }

    private suspend fun validateOriginalProfileCredentials(logout: PaykitProfileLogout) {
        logout.requireCurrent()
        try {
            keychain.validateProfileCredentials(logout.credentials, logout::requireCurrent)
            logout.validateSigner()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            // Once an incompatible or unreadable bundle is observed, restoring its bytes cannot revive authority.
            logout.revoke()
            throw error
        }
        operationLock.requireProfileRemoval()
    }

    internal suspend fun eraseProfileLogoutCredentials(logout: PaykitProfileLogout, localOnly: Boolean) {
        operationLock.requireProfileRemoval()
        check(localOnly || logout.reconcileAcknowledgement()) { "The original grant logout is not acknowledged" }
        if (logout.credentialsErased.get()) return
        operationLock.withLock {
            logout.requireOriginalCredentials()
            withContext(NonCancellable) {
                if (localOnly) {
                    keychain.eraseProfileCredentialsAfterLocalConfirmation(
                        logout.credentials,
                        logout::requireOriginalCredentials,
                    )
                } else {
                    keychain.eraseProfileCredentials(logout.credentials, logout::requireOriginalCredentials)
                }
                logout.credentialsErased.set(true)
                sessionProvider.clearLiveSessionAccess()
                resetRuntime()
                notifyBackupStateChanged()
            }
        }
    }

    fun setPaymentSubmissionActive(active: Boolean) {
        _isPaymentSubmissionActive.update { active }
    }

    fun beginPaymentReview(): () -> Unit {
        val review = Any()
        synchronized(paymentReviews) { paymentReviews.add(review) }
        return { synchronized(paymentReviews) { paymentReviews.remove(review) } }
    }

    suspend fun initializeAndImportSession(secret: String): Result<PubkySessionBootstrapResult> {
        var imported: Result<PubkySessionBootstrapResult>? = null
        initialize {
            imported = runSuspendCatching { importSessionLocked(secret) }
        }
        return imported ?: runSuspendCatching { importSession(secret) }
    }

    private suspend fun initialize(activate: suspend () -> Unit) {
        setupMutex.withLock {
            // A cleanup permit authorizes the original operation, never restoration/publication of saved access.
            profileRemovalStore.requireNoPending()
            if (isSetup.isCompleted && !setupFailed && !publicRecoverySetup) return
            if (setupFailed && operationLock.isWipeInProgress) return isSetup.await()
            val promotingPublicSetup = publicRecoverySetup
            if (setupFailed || promotingPublicSetup) {
                isSetup = CompletableDeferred()
                setupFailed = false
            }
            try {
                if (!promotingPublicSetup) platformInitializer()
                operationLock.withLock {
                    if (promotingPublicSetup) resetRuntime()
                    publicRecoverySetup = false
                    activate()
                }
                isSetup.complete(Unit)
                launch { republishIdentityIfNeeded() }
            } catch (e: CancellationException) {
                // A stored cancellation would reach every waiter as if the waiter itself had been cancelled
                failSetup(PaykitSetupInterrupted(e))
                throw e
            } catch (t: Throwable) {
                failSetup(t)
                throw t
            }
        }
    }

    private fun failSetup(failure: Throwable) {
        setupFailed = true
        isSetup.completeExceptionally(failure)
    }

    private suspend fun initializeRuntime() {
        refreshPaykitKey(force = true)
        var handle = handle()
        val identityStatus = try {
            completeSdkCall { handle.initialize() }
        } catch (e: PaykitException.Identity) {
            invalidatePaykitKeyIfNeeded(e)
            if (!sessionProvider.canDeferStaleSession(e.context)) throw e

            Logger.warn(
                "Deferring stale Paykit session restoration until SDK setup completes",
                e,
                context = TAG,
            )
            sessionProvider.suspendStoredSessionAccess()
            resetRuntime()
            try {
                handle = handle()
                completeSdkCall { handle.initialize() }
            } finally {
                sessionProvider.resumeStoredSessionAccess()
            }
        }
        publishAppIfLiveSessionAvailable(handle, identityStatus)
    }

    suspend fun republishIdentityIfNeeded(publicKey: String? = null, now: Long = nowMillis()) {
        profileRemovalStore.requireNoPending()
        operationLock.requireNoProfileRemoval()
        val publication = launchIdentityRepublish(publicKey, now)
        withTimeoutOrNull(IDENTITY_REPUBLISH_WAIT_TIMEOUT) {
            publication.join()
            identityRepublishJob?.join()
            true
        } ?: Logger.debug("Continuing while Pubky identity publication is pending", context = TAG)
    }

    private suspend fun launchIdentityRepublish(publicKey: String?, now: Long = nowMillis()): Job {
        currentCoroutineContext().ensureActive()
        val generation = runtimeGeneration
        return launch {
            if (!identityRepublishMutex.tryLock()) return@launch
            identityRepublishJob = currentCoroutineContext().job
            try {
                withTimeoutOrNull(IDENTITY_REPUBLISH_TIMEOUT) {
                    runSuspendCatching {
                        profileRemovalStore.requireNoPending()
                        operationLock.requireNoProfileRemoval()
                        if (generation != runtimeGeneration) return@runSuspendCatching
                        if (!isSetup.isCompleted) PaykitAndroid.initializeOrThrow(context)
                        val key = publicKey ?: sessionProvider.loadLocalSecretKey()?.let(::pubkyPublicKeyFromSecret)
                        val identity = key?.let(PubkyPublicKeyFormat::normalized) ?: return@runSuspendCatching
                        if (
                            identity == republishPublicKey &&
                            now >= lastIdentityRepublishAt &&
                            now < nextIdentityRepublishAt
                        ) {
                            return@runSuspendCatching
                        }

                        profileRemovalStore.requireNoPending()
                        operationLock.requireNoProfileRemoval()
                        if (generation != runtimeGeneration) return@runSuspendCatching
                        republishPublicKey = identity
                        lastIdentityRepublishAt = now
                        nextIdentityRepublishAt = now + IDENTITY_REPUBLISH_RETRY_INTERVAL.inWholeMilliseconds
                        if (bootstrap().republishIdentity(identity)) {
                            nextIdentityRepublishAt = now + IDENTITY_REPUBLISH_INTERVAL.inWholeMilliseconds
                            Logger.debug("Republished Pubky identity", context = TAG)
                        } else {
                            Logger.debug("Found no Pubky identity record to republish", context = TAG)
                        }
                    }.onFailure { Logger.warn("Failed to republish Pubky identity", it, context = TAG) }
                } ?: Logger.warn("Timed out republishing Pubky identity", context = TAG)
            } finally {
                identityRepublishMutex.unlock()
            }
        }
    }

    /** Rebroadcasts the identity record when one exists. Returns false only when the network reports none. */
    suspend fun hasIdentityRecord(publicKey: String): Boolean {
        profileRemovalStore.requireNoPending()
        operationLock.requireNoProfileRemoval()
        val generation = runtimeGeneration
        isSetup.await()
        return identityRepublishMutex.withLock {
            profileRemovalStore.requireNoPending()
            operationLock.requireNoProfileRemoval()
            check(generation == runtimeGeneration) { "Pubky runtime changed before identity publication" }
            bootstrap().republishIdentity(publicKey)
        }
    }

    suspend fun currentPublicKey(): String? {
        isSetup.await()
        return operationLock.withLock {
            withPaykitKey { handle ->
                completeSdkCall { handle.identityStatus() }?.publicKey
                    ?: completeSdkCall { handle.initialize() }.publicKey
            }
        }
    }

    // Setup must determine capability even during payment review, but can yield its queue position.
    suspend fun hasPrivatePaymentAccess(): Boolean = readPrivatePaymentAccess(Priority.Background) {}

    internal suspend fun hasPrivatePaymentAccess(priority: Priority): Boolean =
        readPrivatePaymentAccess(priority) { checkRefreshAdmission(priority) }

    private suspend fun readPrivatePaymentAccess(priority: Priority, checkAdmission: () -> Unit): Boolean {
        isSetup.await()
        return operationLock.withLock(priority) {
            checkAdmission()
            withPaykitKey {
                checkAdmission()
                completeSdkCall { it.identityStatus() }?.capability == PubkyIdentityCapability.PRIVATE_LINK_CAPABLE
            }
        }
    }

    suspend fun importSession(secret: String): PubkySessionBootstrapResult {
        isSetup.await()
        return operationLock.withLock { importSessionLocked(secret) }
    }

    private suspend fun importSessionLocked(secret: String): PubkySessionBootstrapResult {
        val result = bootstrap().importSession(
            sessionSecret = secret,
            localSecretKey = sessionProvider.loadLocalSecretKey(),
            requiredCapabilities = paykitAuthorizerSessionCapabilities(),
        )

        activateBootstrapResult(result)
        notifyBackupStateChanged()
        return result
    }

    suspend fun signUp(
        secretKeyHex: String,
        homeserverPublicKey: String,
        signupCode: String?,
    ): PubkySessionBootstrapResult {
        isSetup.await()
        return operationLock.withLock {
            val result = bootstrap().signUp(
                localSecretKey = localSecretKey(secretKeyHex),
                homeserverPublicKey = homeserverPublicKey,
                signupCode = signupCode,
                requiredCapabilities = requiredCapabilities(),
            )

            activateBootstrapResult(
                result = result,
            )

            notifyBackupStateChanged()
            result
        }
    }

    suspend fun registerIdentity(
        secretKeyHex: String,
        homeserverPublicKey: String,
        signupCode: String?,
    ): PubkySessionBootstrapResult {
        isSetup.await()
        return operationLock.withLock {
            bootstrap().signUp(
                localSecretKey = localSecretKey(secretKeyHex),
                homeserverPublicKey = homeserverPublicKey,
                signupCode = signupCode,
                requiredCapabilities = requiredCapabilities(),
            )
        }
    }

    suspend fun activateRegisteredIdentity(result: PubkySessionBootstrapResult) {
        isSetup.await()
        return operationLock.withLock {
            var activated = false
            try {
                activateBootstrapResult(
                    result = result,
                )
                activated = true
            } finally {
                if (!activated) clearRegisteredIdentityActivationLocked()
            }

            notifyBackupStateChanged()
        }
    }

    suspend fun signIn(secretKeyHex: String): PubkySessionBootstrapResult {
        isSetup.await()
        return operationLock.withLock {
            val result = bootstrap().signIn(
                localSecretKey = localSecretKey(secretKeyHex),
                requiredCapabilities = requiredCapabilities(),
            )

            activateBootstrapResult(
                result = result,
            )

            notifyBackupStateChanged()
            result
        }
    }

    suspend fun approveAuth(
        authUrl: String,
        expectedCapabilities: String,
        approvedClientId: String,
        secretKeyHex: String,
    ) {
        ensurePlatformSetup()
        return operationLock.withLock {
            approvalBootstrap(authUrl, approvedClientId).approveAuth(
                authUrl = authUrl,
                expectedCapabilities = expectedCapabilities,
                localSecretKey = localSecretKey(secretKeyHex),
            )
        }
    }

    suspend fun approveAuthWithCompanionClaim(
        authUrl: String,
        expectedCapabilities: String,
        approvedClientId: String,
        secretKeyHex: String,
        claim: PubkyAuthCompanionClaim,
    ) {
        val requestedClaim = PubkyAuthRequest.parseBitkitClaim(authUrl, expectedCapabilities).getOrThrow()
            ?: throw PubkyAuthRequestError.MissingBitkitClaim
        if (requestedClaim.includesPaykitAccess) isSetup.await() else ensurePlatformSetup()
        return operationLock.withLock {
            require(
                claim.queryParameter == PubkyAuthClaim.QUERY_PARAMETER && claim.claimType == requestedClaim.wireValue
            ) {
                "Companion claim does not match the authorization request"
            }
            PubkyAuthClaimCodec.validateAccountPayload(requestedClaim, claim.unsignedPayload)
            val paykitKey = if (requestedClaim.includesPaykitAccess) paykitKey(localSecretKey(secretKeyHex)) else null
            approvalBootstrap(authUrl, approvedClientId).approveAuthWithCompanionClaim(
                authUrl = authUrl,
                expectedCapabilities = expectedCapabilities,
                localSecretKey = localSecretKey(secretKeyHex),
                claim = claim.copy(
                    unsignedPayload = PubkyAuthClaimCodec.encode(
                        claim = requestedClaim,
                        accountPayload = claim.unsignedPayload,
                        generation = paykitKey?.keyGeneration(),
                        secret = paykitKey?.exportBytes(),
                    ),
                ),
            )
        }
    }

    suspend fun fetchFile(uri: String, maxBytes: ULong): ByteArray =
        publicRead { it.fetchPubkyFileBounded(uri, maxBytes) } ?: throw PubkyFileNotFoundError()

    suspend fun listPublicDirectoryPage(uri: String, cursor: String?, limit: UShort): List<String> =
        publicRead(PaykitReadLane.Bulk, 5.seconds) { it.listPubkyDirectoryPage(uri, cursor, limit) }

    suspend fun fetchPublicFile(uri: String, maxBytes: ULong): ByteArray =
        publicRead(PaykitReadLane.Bulk, 5.seconds) { it.fetchPubkyFileBounded(uri, maxBytes) }
            ?: throw PubkyFileNotFoundError()

    suspend fun publishPaykitProfile(profile: PaykitProfile, expectedIdentity: String): PaykitProfileRecord {
        isSetup.await()
        return operationLock.withLock(Priority.Interactive) {
            withPaykitKey { handle ->
                val publicKey = requireNotNull(completeSdkCall { handle.identityStatus() }?.publicKey)
                requireProfileIdentity(publicKey, expectedIdentity)
                val current = completeSdkCall { handle.fetchPaykitProfile(publicKey) }
                completeSdkCall {
                    handle.publishPaykitProfile(profile, current?.revision).also { notifyBackupStateChanged() }
                }
            }
        }
    }

    suspend fun uploadProfileAvatar(bytes: ByteArray, contentType: String, expectedIdentity: String? = null): String {
        isSetup.await()
        return operationLock.withLock {
            if (expectedIdentity != null) {
                val identityStatus = completeSdkCall { handle().identityStatus() }
                check(
                    identityStatus?.capability == PubkyIdentityCapability.PRIVATE_LINK_CAPABLE &&
                        PubkyPublicKeyFormat.matches(identityStatus.publicKey, expectedIdentity)
                ) { "Paykit identity changed before uploading the subscription icon" }
            }
            completeSdkCall {
                handle().uploadProfileAvatar(bytes, contentType).uri.also { notifyBackupStateChanged() }
            }
        }
    }

    internal suspend fun captureProfileDeletion(
        expectedIdentity: String,
        isStillCurrent: () -> Boolean,
    ): PaykitProfileDeletionSnapshot {
        isSetup.await()
        return operationLock.withLock {
            withPaykitKey { handle ->
                check(isStillCurrent()) { "Profile removal identity changed" }
                val identity = requireNotNull(completeSdkCall { handle.identityStatus() }?.publicKey)
                check(PubkyPublicKeyFormat.matches(identity, expectedIdentity)) { "Profile removal identity changed" }
                requireNoActiveSubscriptions(handle)
                val profile = completeSdkCall { handle.fetchPaykitProfile(identity) }
                val contacts = completeSdkCall { handle.contactRecords() }
                check(isStillCurrent()) { "Profile removal identity changed" }
                PaykitProfileDeletionSnapshot(identity, profile?.revision, contacts.toList())
            }
        }
    }

    internal suspend fun validateProfileDeletion(snapshot: PaykitProfileDeletionSnapshot) {
        isSetup.await()
        operationLock.withLock {
            withPaykitKey { handle ->
                val identity = completeSdkCall { handle.identityStatus() }?.publicKey
                check(PubkyPublicKeyFormat.matches(identity, snapshot.publicKey)) { "Profile removal identity changed" }
                requireNoActiveSubscriptions(handle)
                val profile = completeSdkCall { handle.fetchPaykitProfile(snapshot.publicKey) }
                check(profile?.revision == snapshot.profileRevision) { "Profile changed; review it before removing it" }
                val contacts = completeSdkCall { handle.contactRecords() }
                check(
                    contacts.toSet() == snapshot.contacts.toSet()
                ) { "Contacts changed; review them before removing the profile" }
            }
        }
    }

    internal suspend fun deletePaykitProfile(snapshot: PaykitProfileDeletionSnapshot, onAcknowledged: () -> Unit = {}) {
        isSetup.await()
        operationLock.withLock {
            withPaykitKey { handle ->
                val identity = completeSdkCall { handle.identityStatus() }?.publicKey
                check(PubkyPublicKeyFormat.matches(identity, snapshot.publicKey)) { "Profile removal identity changed" }
                requireNoActiveSubscriptions(handle)
                if (snapshot.profileRevision == null) {
                    check(completeSdkCall { handle.fetchPaykitProfile(snapshot.publicKey) } == null) {
                        "Profile changed; review it before removing it"
                    }
                    onAcknowledged()
                } else {
                    completeSdkCall {
                        handle.deletePaykitProfile(snapshot.profileRevision)
                        onAcknowledged()
                        notifyBackupStateChanged()
                    }
                }
            }
        }
    }

    suspend fun deletePaykitProfile() {
        isSetup.await()
        operationLock.withLock {
            withPaykitKey { handle ->
                requireNoActiveSubscriptions(handle)
                val publicKey = requireNotNull(completeSdkCall { handle.identityStatus() }?.publicKey)
                val current = completeSdkCall { handle.fetchPaykitProfile(publicKey) }
                completeSdkCall {
                    current?.let { handle.deletePaykitProfile(it.revision) }
                    notifyBackupStateChanged()
                }
            }
        }
    }

    suspend fun fetchPubkyProfile(publicKey: String): PubkyProfile? =
        publicRead { it.fetchPubkyProfile(publicKey) }?.profile

    suspend fun fetchPubkyProfileWithRevision(publicKey: String): PubkyProfileSnapshot? =
        publicRead { it.fetchPubkyProfileWithRevision(publicKey) }

    suspend fun fetchPaykitProfile(publicKey: String): PaykitProfileRecord? =
        publicRead { it.fetchPaykitProfile(publicKey) }

    suspend fun publishPubkyProfile(
        update: PubkyProfileUpdate,
        expectedRevision: String?,
        expectedIdentity: String,
    ): PubkyProfileSnapshot {
        isSetup.await()
        return operationLock.withLock(Priority.Interactive) {
            requireProfileIdentity(currentIdentity(), expectedIdentity)
            completeSdkCall { handle().publishPubkyProfile(update, expectedRevision) }
        }
    }

    suspend fun deletePubkyProfile(
        expectedRevision: String,
        expectedIdentity: String,
        onAcknowledged: () -> Unit = {},
    ) {
        isSetup.await()
        operationLock.withLock {
            requireProfileIdentity(currentIdentity(), expectedIdentity)
            requireNoActiveSubscriptions(handle())
            completeSdkCall {
                handle().deletePubkyProfile(expectedRevision)
                onAcknowledged()
            }
        }
    }

    suspend fun uploadPubkyAppAvatar(bytes: ByteArray, contentType: String, expectedIdentity: String): String {
        isSetup.await()
        return operationLock.withLock {
            requireProfileIdentity(currentIdentity(), expectedIdentity)
            completeSdkCall { handle().uploadPubkyAppAvatar(bytes, contentType) }
        }
    }

    private suspend fun currentIdentity(): String? = completeSdkCall { handle().identityStatus() }?.publicKey

    private fun requireProfileIdentity(current: String?, expectedIdentity: String) {
        if (!PubkyPublicKeyFormat.matches(current, expectedIdentity)) throw PubkyProfileIdentityChangedError()
    }

    suspend fun fetchPubkyFollows(publicKey: String): List<String> =
        publicRead { it.fetchPubkyFollows(publicKey, maxEntries = 10_000u) }

    suspend fun contactRecords(): List<ContactRecord> {
        isSetup.await()
        return operationLock.withLock {
            withPaykitKey { completeSdkCall { it.contactRecords() } }
        }
    }

    suspend fun contactRecord(publicKey: String): ContactRecord? {
        isSetup.await()
        return operationLock.withLock {
            withPaykitKey { completeSdkCall { it.contactRecord(publicKey) } }
        }
    }

    /**
     * Saves the contact [publicKey]. [expectedIdentity] and [isStillCurrent] are checked under the lock the save runs
     * under, right before it, so no session can be installed between the checks and the write. A save whose
     * [isStillCurrent] returns false writes nothing and fails with [PubkyContactError.SignInChanged].
     */
    suspend fun saveContact(
        publicKey: String,
        label: String?,
        restorePrivateConnection: Boolean = false,
        expectedIdentity: String? = null,
        isStillCurrent: (() -> Boolean)? = null,
    ): ContactRecord {
        isSetup.await()
        return operationLock.withLock {
            withStateRevisionTracking { handle ->
                if (expectedIdentity != null) {
                    val identity = completeSdkCall { handle.identityStatus() }?.publicKey
                    check(PubkyPublicKeyFormat.matches(identity, expectedIdentity)) {
                        "Paykit identity changed before saving the contact"
                    }
                }
                if (isStillCurrent?.invoke() == false) throw PubkyContactError.SignInChanged
                val update = ContactUpdate(publicKey, label)
                if (!restorePrivateConnection) {
                    val existing = completeSdkCall { handle.contactRecord(publicKey) }
                    check(existing != null) { "Contact no longer exists" }
                    return@withStateRevisionTracking completeSdkCall { handle.saveContact(update) }
                }
                completeSdkCall { handle.saveContactsAndUnblockPeers(listOf(update)) }.single()
            }
        }
    }

    /**
     * Explicitly re-adds [updates] and restores their blocked private connections atomically. The identity
     * and sign-in checks run under the operation lock.
     * An empty selection is skipped without accessing the SDK.
     */
    suspend fun saveContacts(
        updates: List<ContactUpdate>,
        expectedIdentity: String? = null,
        isStillCurrent: (() -> Boolean)? = null,
    ): List<ContactRecord> {
        if (updates.isEmpty()) return emptyList()
        isSetup.await()
        return operationLock.withLock {
            withStateRevisionTracking { handle ->
                if (expectedIdentity != null) {
                    val identity = completeSdkCall { handle.identityStatus() }?.publicKey
                    check(PubkyPublicKeyFormat.matches(identity, expectedIdentity)) {
                        "Paykit identity changed before saving contacts"
                    }
                }
                if (isStillCurrent?.invoke() == false) throw PubkyContactError.SignInChanged
                completeSdkCall { handle.saveContactsAndUnblockPeers(updates) }
            }
        }
    }

    suspend fun importShopContacts(
        publicKeys: List<String>,
        expectedIdentity: String,
        isStillCurrent: () -> Boolean,
    ): List<ContactRecord> {
        if (publicKeys.isEmpty()) return emptyList()
        isSetup.await()
        val generation = runtimeGeneration
        var imported: List<ContactRecord>?
        do {
            isPaymentSubmissionActive.first { !it }
            imported = operationLock.withLock(Priority.Background) {
                if (runtimeGeneration != generation || !isStillCurrent()) throw PubkyContactError.SignInChanged
                if (isPaymentSubmissionActive.value) return@withLock null
                withStateRevisionTracking { handle ->
                    currentCoroutineContext().ensureActive()
                    if (!isStillCurrent()) throw PubkyContactError.SignInChanged
                    if (isPaymentSubmissionActive.value) return@withStateRevisionTracking null
                    completeSdkCall { handle.importContacts(expectedIdentity, publicKeys) }
                }
            }
        } while (imported == null)
        return imported
    }

    suspend fun checkProfileDeletionAllowed() {
        isSetup.await()
        operationLock.withLock {
            withStateRevisionTracking { handle ->
                requireNoActiveSubscriptions(handle)
            }
        }
    }

    private suspend fun requireNoActiveSubscriptions(handle: PaykitSdk) {
        val now = nowMillis()
        val subscriptions = completeSdkCall { handle.paymentRequests() }.filter { it.hasActiveSubscription(now) }
        requireNoProfileSubscriptions(subscriptions)
    }

    private fun PaymentRequestRecord.hasActiveSubscription(now: Long): Boolean {
        val endsAt = subscriptionEndsAtMillis()
        return state == PaymentRequestLifecycleState.ACTIVE_RECURRING && (endsAt == null || endsAt > now)
    }

    private fun PaymentRequestRecord.subscriptionEndsAtMillis(): Long? = terms?.recurrence?.endsAt?.let { timestamp ->
        runCatching { Instant.parse(timestamp).toEpochMilliseconds() }.getOrNull()
    }

    private fun requireNoProfileSubscriptions(subscriptions: List<PaymentRequestRecord>) {
        if (subscriptions.isEmpty()) return
        val endDates = subscriptions.mapNotNull { it.subscriptionEndsAtMillis() }
        val latestEnd = if (endDates.size == subscriptions.size) endDates.maxOrNull() else null
        throw PubkyContactError.ActiveProfileSubscriptions(latestEnd)
    }

    suspend fun removeContact(publicKey: String, hasQueuedPrivateList: Boolean = false): ContactRecord? {
        isSetup.await()
        return operationLock.withLock {
            withStateRevisionTracking { handle ->
                val peers = completeSdkCall { handle.linkedPeers() }.filter {
                    PubkyPublicKeyFormat.matches(it.counterparty, publicKey)
                }
                val now = nowMillis()
                val hasActiveSubscription = completeSdkCall { handle.paymentRequests() }.any {
                    PubkyPublicKeyFormat.matches(it.counterparty, publicKey) && it.hasActiveSubscription(now)
                }
                if (hasActiveSubscription) throw PubkyContactError.ActiveSubscription
                // A blocked peer gets no later withdrawal, so a list it still holds, or one queued while it links,
                // would refuse the profile's cleanup.
                val isLinking = peers.any {
                    it.state == LinkedPeerState.LINKING || it.state == LinkedPeerState.RECOVERY_REQUIRED
                }
                if (peers.any { it.state == LinkedPeerState.LINKED } || (hasQueuedPrivateList && isLinking)) {
                    if (isLinking) {
                        // Paykit acks a withdrawal only from a linked peer, so advance or recover the link first.
                        val state = runSuspendCatching {
                            completeSdkCall { handle.ensureLinkWithPeer(publicKey, 1u) }.state
                        }.onFailure {
                            Logger.warn("Failed to link before contact withdrawal", it, context = TAG)
                        }.getOrNull()
                        // An unlinked peer cannot acknowledge, so keep its list instead of queueing an empty one.
                        if (state != LinkedPeerState.LINKED) throw PubkyContactError.WithdrawalFailed
                    }
                    val report = runSuspendCatching {
                        completeSdkCall { handle.clearPrivatePaymentListAndProcessOutbound(publicKey) }
                    }.onFailure { invalidatePaykitKeyIfNeeded(it) }.getOrThrow()
                    if (!report.hasAcknowledgedClear(publicKey)) throw PubkyContactError.WithdrawalFailed
                }
                completeSdkCall { handle.blockPeer(publicKey) }
                completeSdkCall { handle.removeContact(publicKey) }
            }
        }
    }

    private fun PrivatePaymentListDeliveryReport.hasAcknowledgedClear(publicKey: String): Boolean {
        if (failedToQueue.isNotEmpty() || failedToDeliver.isNotEmpty()) return false
        val clear = cleared.singleOrNull { PubkyPublicKeyFormat.matches(it.counterparty, publicKey) } ?: return false
        val messageId = clear.outboundMessageId ?: return false
        return clear.error == null && acknowledged.any {
            PubkyPublicKeyFormat.matches(it.counterparty, publicKey) && it.outboundMessageId == messageId
        }
    }

    suspend fun removeContacts(publicKeys: List<String>): List<ContactRecord> =
        removeContacts(publicKeys, requireAll = false)

    suspend fun removeContactsForProfile(publicKeys: List<String>): List<ContactRecord> =
        removeContacts(publicKeys, requireAll = true)

    private suspend fun removeContacts(publicKeys: List<String>, requireAll: Boolean): List<ContactRecord> {
        if (publicKeys.isEmpty() && !requireAll) return emptyList()
        isSetup.await()
        return operationLock.withLock {
            withStateRevisionTracking { handle ->
                val now = nowMillis()
                val subscriptions = completeSdkCall { handle.paymentRequests() }.filter {
                    it.hasActiveSubscription(
                        now
                    )
                }
                if (requireAll) requireNoProfileSubscriptions(subscriptions)
                val subscribedKeys = subscriptions.mapNotNull {
                    PubkyPublicKeyFormat.normalized(
                        it.counterparty
                    )
                }.toSet()
                val removableKeys = publicKeys.filter { PubkyPublicKeyFormat.normalized(it) !in subscribedKeys }
                if (removableKeys.isEmpty()) return@withStateRevisionTracking emptyList()
                completeSdkCall { handle.removeContactsAndBlockPeers(removableKeys) }
            }
        }
    }

    suspend fun resolveContactProfile(
        publicKey: String,
        allowPubkyProfileFallback: Boolean,
        lane: PaykitReadLane = PaykitReadLane.Interactive,
        timeout: Duration? = null,
    ): ProfileResolution? = publicRead(lane, timeout) {
        it.resolveProfile(publicKey, allowPubkyProfileFallback)
    }

    suspend fun syncPaykitApp(privatePaymentsEnabled: Boolean) = syncPaykitApp(privatePaymentsEnabled, Priority.Ordered)

    internal suspend fun syncPaykitApp(privatePaymentsEnabled: Boolean?, priority: Priority) {
        syncPaykitApp(privatePaymentsEnabled, priority) { true }
    }

    internal suspend fun syncPaykitApp(
        privatePaymentsEnabled: Boolean?,
        priority: Priority,
        canSync: suspend () -> Boolean,
    ): Boolean = syncPaykitApp(privatePaymentsEnabled, priority, canSync) {}

    internal suspend fun syncPaykitApp(
        privatePaymentsEnabled: Boolean?,
        priority: Priority,
        canSync: suspend () -> Boolean,
        onAcknowledged: () -> Unit,
    ): Boolean {
        isSetup.await()
        return operationLock.withLock(priority) {
            withStateRevisionTracking { handle ->
                if (!canSync()) return@withStateRevisionTracking false
                val capabilities = appCapabilities(completeSdkCall { handle.identityStatus() })
                val privateSharing = privatePaymentsEnabled ?: settingsStore.data.first().sharesPrivatePaykitEndpoints
                if (!canSync()) return@withStateRevisionTracking false
                completeSdkCall {
                    handle.publishPaykitApp(
                        displayName = "Bitkit",
                        capabilities = capabilities.copy(
                            privatePayments = capabilities.privatePayments && privateSharing
                        ),
                    )
                    onAcknowledged()
                }
                true
            }
        }
    }

    suspend fun syncPublicEndpoints(endpoints: List<Endpoint>): EndpointSyncReport =
        checkNotNull(syncPublicEndpoints(endpoints) { true })

    internal suspend fun syncPublicEndpoints(
        endpoints: List<Endpoint>,
        canPublish: suspend () -> Boolean,
    ): EndpointSyncReport? = syncPublicEndpoints(endpoints, {}, canPublish)

    internal suspend fun syncPublicEndpoints(
        endpoints: List<Endpoint>,
        onAcknowledged: () -> Unit,
        canPublish: suspend () -> Boolean,
    ): EndpointSyncReport? = syncPublicEndpoints(endpoints, canPublish, reusable = null, onAcknowledged)?.report

    internal fun publicEndpointSyncEpoch(): Long = publicEndpointEpoch.get()

    internal suspend fun syncPublicEndpointsWithEpoch(
        endpoints: List<Endpoint>,
        canPublish: suspend () -> Boolean,
        reusable: PublicEndpointSync?,
    ): PublicEndpointSync? = syncPublicEndpoints(endpoints, canPublish, reusable, onAcknowledged = {})

    private suspend fun syncPublicEndpoints(
        endpoints: List<Endpoint>,
        canPublish: suspend () -> Boolean,
        reusable: PublicEndpointSync?,
        onAcknowledged: () -> Unit,
    ): PublicEndpointSync? {
        isSetup.await()
        val priority = if (endpoints.isEmpty()) {
            PaykitSdkOperationLock.Priority.Ordered
        } else {
            PaykitSdkOperationLock.Priority.Background
        }
        return operationLock.withLock(priority) {
            if (reusable != null && reusable.epoch == publicEndpointSyncEpoch()) {
                if (!canPublish()) return@withLock null
                Logger.debug("Reused overlapping public endpoint sync", context = TAG)
                return@withLock reusable
            }
            withStateRevisionTracking { handle ->
                if (!canPublish()) return@withStateRevisionTracking null
                // Direct withdrawals use this same lock. An uncertain write invalidates earlier success too.
                val epoch = publicEndpointEpoch.incrementAndGet()
                val report = completeSdkCall {
                    handle.syncPublicEndpointsWithReceivingDetails(
                        endpoints.map { it.toPublicReceivingDetail() }
                    ).also {
                        if (it.failed.isEmpty()) onAcknowledged()
                    }
                }
                PublicEndpointSync(report, epoch)
            }
        }
    }

    /**
     * Scope for sessions Bitkit creates: Paykit plus the shared pubky.app profile and its avatar.
     * Restoring a saved session still checks only the Paykit scope, so sessions from older builds keep working.
     */
    fun requiredCapabilities(): String =
        "${paykitAuthorizerSessionCapabilities()},${pubkyAppProfileSessionCapabilities()}"

    suspend fun syncPrivatePaymentListsWithReservations(
        updates: List<PrivatePaymentListReservationUpdateInput>,
        clearUnlistedLinkedPeers: Boolean,
    ): PrivatePaymentListDeliveryReport = syncPrivatePaymentListsWithReservations(
        updates,
        clearUnlistedLinkedPeers,
        deferDuringPayment = false,
    )

    internal suspend fun syncPrivatePaymentListsWithReservations(
        updates: List<PrivatePaymentListReservationUpdateInput>,
        clearUnlistedLinkedPeers: Boolean,
        deferDuringPayment: Boolean,
    ): PrivatePaymentListDeliveryReport {
        isSetup.await()
        val withdraws = clearUnlistedLinkedPeers || updates.any { it.reservations.isEmpty() }
        val priority = if (withdraws) {
            PaykitSdkOperationLock.Priority.Ordered
        } else {
            PaykitSdkOperationLock.Priority.Background
        }
        return operationLock.withLock(priority) {
            val admissionPriority = if (deferDuringPayment) priority else Priority.Ordered
            checkRefreshAdmission(admissionPriority)
            withStateRevisionTracking(beforeOperation = { checkRefreshAdmission(admissionPriority) }) { handle ->
                completeSdkCall {
                    handle.syncPrivatePaymentListsWithReservationsAndProcessOutbound(
                        updates = updates,
                        clearUnlistedLinkedPeers = clearUnlistedLinkedPeers,
                    )
                }
            }
        }
    }

    internal suspend fun ensureLinkWithPeer(
        counterparty: String,
        maxAdvanceSteps: UInt = 1u,
        priority: Priority = Priority.Ordered,
    ) = run {
        isSetup.await()
        operationLock.withLock(priority) {
            withStateRevisionTracking { handle ->
                completeSdkCall { handle.ensureLinkWithPeer(counterparty, maxAdvanceSteps) }
            }
        }
    }

    suspend fun clearPrivatePaymentLists(
        counterparties: List<String>,
        isStillCurrent: (() -> Boolean)? = null,
    ): PrivatePaymentListDeliveryReport? = clearPrivatePaymentLists(counterparties, isStillCurrent) {}

    suspend fun clearPrivatePaymentLists(
        counterparties: List<String>,
        isStillCurrent: (() -> Boolean)?,
        onDelivered: (PrivatePaymentListDeliveryReport) -> Unit,
    ): PrivatePaymentListDeliveryReport? {
        if (counterparties.isEmpty()) return null
        isSetup.await()
        return operationLock.withLock {
            checkPaykitContactSync(isStillCurrent)
            withStateRevisionTracking { handle ->
                val peers = completeSdkCall { handle.linkedPeers() }
                val blockedPeers = peers.filter { it.state == LinkedPeerState.BLOCKED }
                val updates = counterparties.filterNot { counterparty ->
                    blockedPeers.any {
                        PubkyPublicKeyFormat.matches(it.counterparty, counterparty)
                    }
                }.map { PrivatePaymentListReservationUpdateInput(it, emptyList()) }
                if (updates.isEmpty()) return@withStateRevisionTracking null
                for (update in updates) {
                    checkPaykitContactSync(isStillCurrent)
                    if (peers.any {
                            it.state == LinkedPeerState.RECOVERY_REQUIRED &&
                                PubkyPublicKeyFormat.matches(it.counterparty, update.counterparty)
                        }
                    ) {
                        runSuspendCatching {
                            completeSdkCall { handle.ensureLinkWithPeer(update.counterparty, 1u) }
                        }.onFailure {
                            Logger.warn("Failed to recover private Paykit link before withdrawal", it, context = TAG)
                        }
                    }
                }
                checkPaykitContactSync(isStillCurrent)
                completeSdkCall {
                    handle.syncPrivatePaymentListsWithReservationsAndProcessOutbound(
                        updates = updates,
                        clearUnlistedLinkedPeers = false,
                    ).also(onDelivered)
                }
            }
        }
    }

    suspend fun receivePrivateMessagesFromLinkedPeers(): List<PrivateStreamCounterpartyIntakeReport> =
        receivePrivateMessagesFromLinkedPeers(Priority.Ordered)

    internal suspend fun receivePrivateMessagesFromLinkedPeers(
        priority: Priority,
    ): List<PrivateStreamCounterpartyIntakeReport> {
        isSetup.await()
        return operationLock.withLock(priority) {
            checkRefreshAdmission(priority)
            withStateRevisionTracking(beforeOperation = { checkRefreshAdmission(priority) }) { handle ->
                completeSdkCall { handle.receivePrivateMessagesFromLinkedPeers() }
            }
        }
    }

    internal suspend fun receiveAndObserveState(
        expectedIdentity: String,
        onReceive: (List<PrivateStreamCounterpartyIntakeReport>) -> Unit,
    ): PaykitStateObservation {
        isSetup.await()
        val generation = runtimeGeneration
        return operationLock.withLock(Priority.Background) {
            check(runtimeGeneration == generation) { "Paykit runtime changed before inbox refresh" }
            checkRefreshAdmission(Priority.Background)
            withPaykitKey { handle ->
                val key = cachedPaykitKey
                check(key == null || PubkyPublicKeyFormat.matches(key.publicKey, expectedIdentity)) {
                    "Paykit inbox identity changed"
                }
                val reports = withStateRevisionTracking(
                    handle,
                    beforeOperation = {
                        operationLock.withoutLock {
                            check(runtimeGeneration == generation && sdk === handle && cachedPaykitKey == key) {
                                "Paykit runtime changed before inbox receive"
                            }
                            checkRefreshAdmission(Priority.Background)
                        }
                    },
                ) { completeSdkCall { handle.receivePrivateMessagesFromLinkedPeers() } }
                onReceive(reports)
                operationLock.withoutLock {
                    check(runtimeGeneration == generation && sdk === handle && cachedPaykitKey == key) {
                        "Paykit runtime changed during inbox refresh"
                    }
                    checkRefreshAdmission(Priority.Background)
                    val observation = completeSdkCall { handle.observeState() }
                    check(PubkyPublicKeyFormat.matches(observation.publicKey, expectedIdentity)) {
                        "Paykit observation identity changed"
                    }
                    key?.let {
                        check(observation.keyGeneration == it.generation) { "Paykit observation key changed" }
                    }
                    observation
                }
            }
        }
    }

    suspend fun receivePrivateMessages(counterparty: String) = receivePrivateMessages(counterparty, Priority.Ordered)

    internal suspend fun receivePrivateMessages(counterparty: String, priority: Priority) = run {
        isSetup.await()
        operationLock.withLock(priority) {
            withStateRevisionTracking { handle ->
                completeSdkCall { handle.receivePrivateMessages(counterparty) }
            }
        }
    }

    suspend fun processOutboundPrivateMessages(counterparty: String) =
        processOutboundPrivateMessages(counterparty, Priority.Ordered)

    internal suspend fun processOutboundPrivateMessages(counterparty: String, priority: Priority) =
        processOutboundPrivateMessages(counterparty, priority, expectedIdentity = null)

    internal suspend fun processOutboundPrivateMessages(
        counterparty: String,
        priority: Priority,
        expectedIdentity: String?,
    ) = run {
        isSetup.await()
        val generation = runtimeGeneration
        val deferDuringPayment = priority == Priority.Background
        var report: OutboundPrivateSendReport?
        do {
            if (deferDuringPayment) isPaymentSubmissionActive.first { !it }
            report = measuredOperation("processOutboundPrivateMessages", priority) {
                if (deferDuringPayment) {
                    check(runtimeGeneration == generation) { "Paykit runtime changed before peer delivery" }
                    if (isPaymentSubmissionActive.value) return@measuredOperation null
                }
                withStateRevisionTracking { handle ->
                    if (expectedIdentity != null) {
                        val identity = completeSdkCall { handle.identityStatus() }?.publicKey
                        check(PubkyPublicKeyFormat.matches(identity, expectedIdentity)) {
                            "Payment Request identity changed"
                        }
                    }
                    if (deferDuringPayment && isPaymentSubmissionActive.value) return@withStateRevisionTracking null
                    completeSdkCall {
                        handle.processOutboundPrivateMessages(counterparty)
                    }
                }
            }
        } while (report == null)
        report
    }

    suspend fun processPendingPrivateMessages(): List<OutboundPrivateCounterpartySendReport> =
        processPendingPrivateMessages(Priority.Ordered)

    internal suspend fun processPendingPrivateMessages(
        priority: Priority,
    ): List<OutboundPrivateCounterpartySendReport> {
        isSetup.await()
        return operationLock.withLock(priority) {
            checkRefreshAdmission(priority)
            withStateRevisionTracking(beforeOperation = { checkRefreshAdmission(priority) }) { handle ->
                completeSdkCall { handle.processPendingPrivateMessages() }
            }
        }
    }

    /**
     * Prepares, stores and queues a receipt; repeating it with the same Receipt ID resumes the same issuance. Fails
     * when the SDK no longer holds [expectedIdentity], the identity whose requests and payments produced [candidate].
     */
    internal suspend fun issueReceipt(
        candidate: PaykitReceiptCandidate,
        expectedIdentity: String,
        priority: Priority = Priority.Background,
    ): ReceiptIssuanceView {
        isSetup.await()
        return measuredOperation("issueReceipt", priority) {
            withStateRevisionTracking { handle ->
                val identity = completeSdkCall { handle.identityStatus() }?.publicKey
                check(PubkyPublicKeyFormat.matches(identity, expectedIdentity)) { "Receipt identity changed" }
                val draft = ReceiptDraft(
                    receiptId = candidate.receiptId,
                    paymentReference = PaymentReference(candidate.paymentReference),
                    paymentRequestId = candidate.paymentRequestId,
                    billingPeriod = candidate.billingPeriod,
                    paymentEndpointIdentifier = candidate.paymentEndpointIdentifier,
                    amount = ReceiptAmount(
                        value = candidate.receive.amount.value,
                        asset = candidate.receive.amount.asset.code,
                    ),
                    metadata = PrivateJsonObject(candidate.metadataJson),
                )
                completeSdkCall { handle.issueReceipt(candidate.counterparty, draft) }
            }
        }
    }

    internal suspend fun issuedReceipts(priority: Priority = Priority.Background): List<ReceiptIssuanceView> {
        isSetup.await()
        return measuredOperation("issuedReceipts", priority) {
            withPaykitKey { handle -> completeSdkCall { handle.issuedReceipts() } }
        }
    }

    suspend fun paymentRequests(): List<PaymentRequestRecord> = allPaymentRequests().filter(::isBitkitPaymentRequest)

    suspend fun readPaymentRequests(counterparty: String, expectedIdentity: String? = null): PaymentRequestRead {
        isSetup.await()
        return measuredOperation("readPaymentRequests") {
            withPaykitKey { handle ->
                val read = retryContendedRead { handle.readPaymentRequests(counterparty, expectedIdentity) }
                read.copy(paymentRequests = read.paymentRequests.filter(::isBitkitPaymentRequest))
            }
        }
    }

    /** Refreshes display projections only; payment authority remains with the action APIs. */
    internal suspend fun observeState(
        expectedIdentity: String,
        priority: Priority = Priority.Background,
    ): PaykitStateObservation {
        isSetup.await()
        val generation = runtimeGeneration
        return operationLock.withLock(priority) {
            check(runtimeGeneration == generation) { "Paykit runtime changed before observation" }
            checkRefreshAdmission(priority)
            withPaykitKey { handle ->
                checkRefreshAdmission(priority)
                val observation = completeSdkCall { handle.observeState() }
                check(PubkyPublicKeyFormat.matches(observation.publicKey, expectedIdentity)) {
                    "Paykit observation identity changed"
                }
                cachedPaykitKey?.let {
                    check(
                        PubkyPublicKeyFormat.matches(observation.publicKey, it.publicKey) &&
                            observation.keyGeneration == it.generation,
                    ) { "Paykit observation key changed" }
                }
                observation
            }
        }
    }

    suspend fun allPaymentRequests(expectedIdentity: String? = null): List<PaymentRequestRecord> =
        allPaymentRequests(expectedIdentity, Priority.Ordered)

    internal suspend fun allPaymentRequests(
        expectedIdentity: String?,
        priority: Priority,
    ): List<PaymentRequestRecord> {
        isSetup.await()
        return measuredOperation("allPaymentRequests", priority) {
            checkRefreshAdmission(priority)
            withPaykitKey { handle ->
                checkRefreshAdmission(priority)
                if (expectedIdentity != null) {
                    val identity = completeSdkCall { handle.identityStatus() }?.publicKey
                    check(PubkyPublicKeyFormat.matches(identity, expectedIdentity)) {
                        "Payment Request identity changed"
                    }
                }
                checkRefreshAdmission(priority)
                completeSdkCall {
                    handle.listPaymentRequests(
                        PaymentRequestFilter(
                            counterparty = null,
                            localRole = null,
                            states = emptyList(),
                            recurring = null,
                            receivedOnly = false,
                        ),
                    )
                }
            }
        }
    }

    suspend fun identityStatus(): IdentityStatus? = identityStatus(Priority.Ordered)

    internal suspend fun identityStatus(priority: Priority): IdentityStatus? {
        isSetup.await()
        return measuredOperation("identityStatus", priority) {
            checkRefreshAdmission(priority)
            withPaykitKey { handle ->
                retryContendedRead {
                    checkRefreshAdmission(priority)
                    handle.identityStatus()
                }
            }
        }
    }

    /** Returns null on timeout or runtime replacement; public reads do not hold the mutation lock. */
    suspend fun canReceivePaymentRequests(
        publicKey: String,
        lane: PaykitReadLane = PaykitReadLane.Interactive,
    ): Boolean? = publicRead(lane) { handle ->
        val result = withTimeoutOrNull(PAYMENT_REQUEST_DISCOVERY_TIMEOUT) {
            handle.paykitAppRegistry(publicKey)?.apps?.any {
                it.capabilities.paymentRequests && it.capabilities.outgoingPayments
            } == true
        }
        result.takeIf { sdk === handle }
    }

    suspend fun proposePaymentRequest(
        counterparty: String,
        proposal: PaykitPaymentRequestProposalTerms,
        expectedIdentity: String,
    ): PaymentRequestRecord {
        isSetup.await()
        return operationLock.withLock(PaykitSdkOperationLock.Priority.Interactive) {
            withStateRevisionTracking { handle ->
                val identityStatus = completeSdkCall { handle.identityStatus() }
                check(
                    identityStatus?.capability == PubkyIdentityCapability.PRIVATE_LINK_CAPABLE &&
                        PubkyPublicKeyFormat.matches(identityStatus.publicKey, expectedIdentity)
                ) { "Paykit identity changed before proposing the payment request" }
                val terms = PaymentRequestTerms(
                    amount = PaymentRequestAmount(proposal.amountValue, proposal.amountAsset),
                    paymentReference = PaymentReference(proposal.paymentReference),
                    proposalExpiresAt = proposal.proposalExpiresAt,
                    recurrence = proposal.recurrence?.let {
                        PaymentRequestRecurrence(
                            every = it.every,
                            unit = it.unit,
                            startsAt = it.startsAt,
                            anchor = it.anchor,
                            endsAt = it.endsAt,
                        )
                    },
                    acceptedPaymentEndpointIdentifiers = proposal.acceptedPaymentEndpointIdentifiers,
                    paymentEndpoints = null,
                    requiredAppId = "bitkit",
                    conversion = proposal.conversion,
                    paymentDeadline = proposal.paymentDeadline,
                    metadata = PrivateJsonObject(proposal.metadataJson),
                )
                completeSdkCall { handle.proposePaymentRequest(counterparty, terms) }
            }
        }
    }

    suspend fun acceptPaymentRequest(
        counterparty: String,
        paymentRequestId: String,
        expectedProposalStreamItemId: ULong,
    ): PaymentRequestRecord {
        isSetup.await()
        return measuredOperation("acceptPaymentRequest", Priority.Interactive) {
            withStateRevisionTracking { handle ->
                completeSdkCall {
                    handle.claimAndAcceptPaymentRequest(counterparty, paymentRequestId, expectedProposalStreamItemId)
                }
            }
        }
    }

    suspend fun claimPaymentRequestForExecution(counterparty: String, paymentRequestId: String): PaymentRequestRecord {
        isSetup.await()
        return measuredOperation("claimPaymentRequestForExecution", Priority.Interactive) {
            withStateRevisionTracking {
                completeSdkCall { it.claimPaymentRequestForExecution(counterparty, paymentRequestId) }
            }
        }
    }

    internal suspend fun submitPaymentProof(
        counterparty: String,
        paymentRequestId: String,
        paymentAppId: String,
        paymentEndpointIdentifier: String,
        proofJson: String,
        billingPeriod: PaykitBillingPeriod? = null,
        conversionQuoteId: String? = null,
        allowanceId: String? = null,
        priority: Priority = Priority.Ordered,
    ): PaymentRequestRecord {
        isSetup.await()
        return measuredOperation("submitPaymentProof", priority) {
            withStateRevisionTracking { handle ->
                completeSdkCall {
                    handle.submitPaymentProof(
                        counterparty,
                        paymentRequestId,
                        PaymentProofSubmission(
                            billingPeriod = billingPeriod?.sdkValue,
                            paymentAppId = paymentAppId,
                            paymentEndpointIdentifier = paymentEndpointIdentifier,
                            allowanceId = allowanceId,
                            conversionQuoteId = conversionQuoteId,
                            proof = PrivateJsonObject(proofJson),
                        ),
                    )
                }
            }
        }
    }

    /**
     * Byte length of the Payment Proof Event Message [submitPaymentProof] would queue for these values. The SDK builds
     * it with the code it queues with, so a payer can check it against [MAX_MESSAGE_BYTES] before paying.
     */
    fun paymentProofEventLength(
        paymentReference: String,
        paymentAppId: String,
        paymentEndpointIdentifier: String,
        proofJson: String,
        billingPeriod: PaykitBillingPeriod? = null,
        conversionQuoteId: String? = null,
        allowanceId: String? = null,
    ): UInt = PaymentReference(paymentReference).use { reference ->
        PaymentProofSubmission(
            billingPeriod = billingPeriod?.sdkValue,
            paymentAppId = paymentAppId,
            paymentEndpointIdentifier = paymentEndpointIdentifier,
            allowanceId = allowanceId,
            conversionQuoteId = conversionQuoteId,
            proof = PrivateJsonObject(proofJson),
        ).use { submission ->
            paymentProofEventLen(localAppId = "bitkit", paymentReference = reference, submission = submission)
        }
    }

    suspend fun listAllowances(filter: AllowanceFilter): List<AllowanceRecord> {
        isSetup.await()
        return operationLock.withLock(Priority.Background) {
            withPaykitKey { completeSdkCall { it.listAllowances(filter) } }
        }
    }

    suspend fun proposeAllowance(
        counterparty: String,
        localRole: AllowanceLocalRole,
        terms: AllowanceTerms,
    ): AllowanceRecord {
        isSetup.await()
        return operationLock.withLock {
            withStateRevisionTracking { handle ->
                completeSdkCall { handle.proposeAllowance(counterparty, localRole, terms) }
            }
        }
    }

    suspend fun acceptAllowance(
        counterparty: String,
        allowanceId: String,
        expectedProposalStreamItemId: ULong,
        admit: suspend () -> Unit,
    ): AllowanceRecord {
        isSetup.await()
        return operationLock.withLock(Priority.Interactive) {
            withStateRevisionTracking(beforeOperation = admit) { handle ->
                completeSdkCall { handle.acceptAllowance(counterparty, allowanceId, expectedProposalStreamItemId) }
            }
        }
    }

    suspend fun rejectAllowance(
        counterparty: String,
        allowanceId: String,
    ): AllowanceRecord {
        isSetup.await()
        return operationLock.withLock {
            withStateRevisionTracking { handle ->
                completeSdkCall { handle.rejectAllowance(counterparty, allowanceId) }
            }
        }
    }

    suspend fun endAllowance(
        counterparty: String,
        allowanceId: String,
    ): AllowanceRecord {
        isSetup.await()
        return operationLock.withLock {
            withStateRevisionTracking { handle ->
                completeSdkCall { handle.endAllowance(counterparty, allowanceId) }
            }
        }
    }

    suspend fun allowanceAccountingState(): AllowanceAccountingState? {
        isSetup.await()
        return operationLock.withLock {
            withPaykitKey { completeSdkCall { it.allowanceAccountingState() } }
        }
    }

    suspend fun reconcileAllowanceAccounting(
        reconciliation: AllowanceAccountingReconciliation,
    ): AllowanceAccountingState {
        isSetup.await()
        return operationLock.withLock {
            withStateRevisionTracking { handle ->
                completeSdkCall { handle.reconcileAllowanceAccounting(reconciliation) }
            }
        }
    }

    suspend fun evaluateAllowanceCandidates(
        scope: PaymentRequestScope,
        trustedTime: String,
    ): List<AllowanceCandidate> {
        isSetup.await()
        return operationLock.withLock {
            withPaykitKey { completeSdkCall { it.evaluateAllowanceCandidates(scope, trustedTime) } }
        }
    }

    /** [admit] runs under the SDK lock right before the acceptance, after any wait for the lock, and may refuse it. */
    suspend fun acceptPaymentRequestAutomatically(
        scope: PaymentRequestScope,
        selection: AllowanceSelectionInput,
        checks: PaymentExecutionChecks,
        admit: suspend () -> Unit = {},
    ): AllowanceAssociationRecord {
        isSetup.await()
        return operationLock.withLock {
            admit()
            withStateRevisionTracking { handle ->
                completeSdkCall { handle.acceptPaymentRequestAutomatically(scope, selection, checks) }
            }
        }
    }

    suspend fun reserveAutomaticPayment(
        occurrence: PaymentOccurrence,
        expectedAssociationRevision: ULong,
        checks: PaymentExecutionChecks,
    ): PaymentAttemptDecision {
        isSetup.await()
        return operationLock.withLock {
            withStateRevisionTracking { handle ->
                completeSdkCall { handle.reserveAutomaticPayment(occurrence, expectedAssociationRevision, checks) }
            }
        }
    }

    suspend fun reserveManualPayment(
        occurrence: PaymentOccurrence,
        checks: PaymentExecutionChecks,
    ): PaymentAttemptDecision {
        isSetup.await()
        return operationLock.withLock {
            withStateRevisionTracking { handle ->
                completeSdkCall { handle.reserveManualPayment(occurrence, checks) }
            }
        }
    }

    suspend fun beginPaymentExecution(
        attemptId: String,
        checks: PaymentExecutionChecks,
    ): PaymentAttemptDecision {
        isSetup.await()
        return operationLock.withLock {
            withStateRevisionTracking { handle ->
                completeSdkCall { handle.beginPaymentExecution(attemptId, checks) }
            }
        }
    }

    suspend fun recordPaymentOutcome(report: PaymentOutcomeReport): PaymentAttemptRecord {
        isSetup.await()
        return operationLock.withLock {
            withStateRevisionTracking { handle ->
                completeSdkCall { handle.recordPaymentOutcome(report) }
            }
        }
    }

    suspend fun markPaymentManualOnly(occurrence: PaymentOccurrence): PaymentOccurrenceRecord {
        isSetup.await()
        return operationLock.withLock {
            withStateRevisionTracking { handle ->
                completeSdkCall { handle.markPaymentManualOnly(occurrence) }
            }
        }
    }

    suspend fun rejectPaymentRequest(
        counterparty: String,
        paymentRequestId: String,
        reason: String? = null,
    ): PaymentRequestRecord {
        isSetup.await()
        return operationLock.withLock {
            withStateRevisionTracking { handle ->
                completeSdkCall { handle.rejectPaymentRequest(counterparty, paymentRequestId, reason) }
            }
        }
    }

    suspend fun cancelPaymentRequest(
        counterparty: String,
        paymentRequestId: String,
        reason: String? = null,
    ): PaymentRequestRecord {
        isSetup.await()
        return operationLock.withLock {
            withStateRevisionTracking { handle ->
                completeSdkCall { handle.cancelPaymentRequest(counterparty, paymentRequestId, reason) }
            }
        }
    }

    suspend fun linkedPeers(): List<LinkedPeerRecord> = linkedPeers(Priority.Ordered)

    internal suspend fun linkedPeers(priority: Priority): List<LinkedPeerRecord> {
        isSetup.await()
        return operationLock.withLock(priority) {
            checkRefreshAdmission(priority)
            withPaykitKey { handle ->
                retryContendedRead {
                    checkRefreshAdmission(priority)
                    handle.linkedPeers()
                }
            }
        }
    }

    internal suspend fun privateMessageSchedulingSnapshot(
        priority: Priority = Priority.Ordered,
    ): PrivateMessageSchedulingSnapshot {
        isSetup.await()
        return operationLock.withLock(priority) {
            checkRefreshAdmission(priority)
            withPaykitKey { handle ->
                retryContendedRead {
                    checkRefreshAdmission(priority)
                    handle.privateMessageSchedulingSnapshot()
                }
            }
        }
    }

    suspend fun pendingOutboundPrivateCounterparties(): List<String> =
        pendingOutboundPrivateCounterparties(Priority.Ordered)

    internal suspend fun pendingOutboundPrivateCounterparties(priority: Priority): List<String> {
        isSetup.await()
        return operationLock.withLock(priority) {
            withPaykitKey { completeSdkCall { it.pendingOutboundPrivateCounterparties() } }
        }
    }

    suspend fun prepareAndResolvePrivateContactPayment(
        counterparty: String,
        afterPrivatePaymentListVersion: ULong?,
        amount: PaymentAmountContext? = null,
    ): PaykitPreparedPrivateContactPayment {
        isSetup.await()
        val prepared = operationLock.withLock(PaykitSdkOperationLock.Priority.Interactive) {
            withStateRevisionTracking { handle ->
                completeSdkCall {
                    handle.prepareAndResolvePrivateContactPayment(
                        counterparty = counterparty,
                        amount = amount,
                        afterPrivatePaymentListVersion = afterPrivatePaymentListVersion,
                        maxAdvanceSteps = 1u,
                    )
                }
            }
        }
        return PaykitPreparedPrivateContactPayment(
            resolution = prepared.resolution.toPaykitPrivateContactPaymentResolution(),
            linkState = prepared.linkReport?.state,
        )
    }

    suspend fun prepareAndResolvePrivatePaymentRequest(
        counterparty: String,
        paymentRequestId: String,
        afterPrivatePaymentListVersion: ULong?,
    ): PaykitPreparedPrivateContactPayment {
        isSetup.await()
        val prepared = operationLock.withLock(PaykitSdkOperationLock.Priority.Interactive) {
            withStateRevisionTracking { handle ->
                completeSdkCall {
                    handle.prepareAndResolvePrivatePaymentRequest(
                        counterparty,
                        paymentRequestId,
                        afterPrivatePaymentListVersion,
                        1u,
                    )
                }
            }
        }
        return PaykitPreparedPrivateContactPayment(
            prepared.resolution.toPaykitPrivateContactPaymentResolution(),
            prepared.linkReport?.state,
        )
    }

    suspend fun resolvePublicContactPayment(
        counterparty: String,
    ): PaykitPublicContactPaymentResolution {
        val resolution = publicRead { handle ->
            val result = handle.resolvePublicContactPayment(counterparty, amount = null)
            check(sdk === handle) { "Paykit runtime changed while resolving public payment endpoints" }
            result
        }
        return resolution.toPaykitPublicContactPaymentResolution()
    }

    /**
     * Returns whether [counterparty] publishes a Paykit Noise key authorization, which a private payment path
     * requires. Returns false only when the record is missing; any other lookup failure is thrown.
     */
    suspend fun hasPaykitNoiseKeyAuthorization(counterparty: String): Boolean = publicRead { handle ->
        val hasAuthorization = runSuspendCatching { handle.paykitNoiseKeyAuthorization(counterparty) }
            .map { true }
            .getOrElse { if (it is PaykitException.NotFound) false else throw it }
        check(sdk === handle) { "Paykit runtime changed while checking the Noise key authorization" }
        hasAuthorization
    }

    private fun PrivateContactPaymentResolution.toPaykitPrivateContactPaymentResolution() =
        PaykitPrivateContactPaymentResolution(
            status = status,
            state = state,
            privatePaymentListVersion = privatePaymentListVersion,
            payableEndpoints = payableEndpoints.map {
                PaykitResolvedPaymentEndpoint(
                    appId = it.appId,
                    identifier = it.identifier,
                    payload = it.target.payload.exportText(),
                )
            },
        )

    private fun PublicContactPaymentResolution.toPaykitPublicContactPaymentResolution() =
        PaykitPublicContactPaymentResolution(
            payableEndpoints = payableEndpoints.map {
                PaykitResolvedPaymentEndpoint(
                    appId = it.appId,
                    identifier = it.identifier,
                    payload = it.target.payload.exportText(),
                )
            },
        )

    internal suspend fun exportBackupState(priority: Priority = Priority.Background): PaykitSdkBackupExport {
        isSetup.await()
        val generation = runtimeGeneration
        return operationLock.withoutLock {
            var backup: PaykitSdkBackupExport?
            do {
                if (priority == Priority.Background) isPaymentSubmissionActive.first { !it }
                backup = operationLock.withLock(priority) {
                    check(runtimeGeneration == generation) { "Paykit runtime changed before backup export" }
                    if (priority == Priority.Background && isPaymentSubmissionActive.value) return@withLock null
                    val state = withPaykitKey { completeSdkCall { it.exportBackupString() } }
                    PaykitSdkBackupExport(state, backupStateVersion.value)
                }
            } while (backup == null)
            backup
        }
    }

    suspend fun retainRecoveryBackup(backup: String) {
        keychain.upsertString(Keychain.Key.PAYKIT_RECOVERY_BACKUP.name, backup)
    }

    suspend fun signOut() {
        isSetup.await()
        operationLock.withLock {
            try {
                withStateRevisionTracking { handle ->
                    completeSdkCall { handle.signOut() }
                }
            } finally {
                resetRuntime()
            }
        }
    }

    /** The caller retains this admission through its private and local teardown, not only native calls. */
    internal suspend fun <T> withProfileRemoval(
        isOwnerCurrent: () -> Boolean,
        operation: suspend () -> T,
    ): T {
        isSetup.await()
        // Reserve SDK admission first, so wipe can revoke a removal waiting for publication to drain.
        return operationLock.withProfileRemoval(isOwnerCurrent) {
            identityRepublishMutex.withLock { operation() }
        }
    }

    internal suspend fun requireWalletWipe() = operationLock.requireWalletWipe()

    suspend fun clearSessionAccess() = operationLock.withLock { clearRegisteredIdentityActivationLocked() }

    suspend fun forgetSessionAccess() {
        isSetup.await()
        operationLock.withLock {
            try {
                completeSdkCall {
                    handle().forgetSessionAccess()
                    notifyBackupStateChanged()
                }
            } finally {
                resetRuntime()
            }
        }
    }

    /** Wipe admission: revoke the captured logout and fail SDK work admitted before the wipe. */
    internal fun beginWalletWipe() {
        revokeProfileLogout()
        operationLock.revokeAdmittedOperations()
    }

    /** Reopens SDK admission once the wipe that began it ends, whether or not it reached its barrier. */
    internal fun endWalletWipe() = operationLock.endWipeStart()

    suspend fun <T> withWalletWipe(operation: suspend () -> T): T {
        revokeProfileLogout()
        // Drain setup before closing admission, so cleanup cannot await setup queued behind its own barrier.
        val setup = async(start = CoroutineStart.UNDISPATCHED) {
            operationLock.withWipeSetup {
                runSuspendCatching { initialize() }
                    .onFailure {
                        Logger.warn("Failed to initialize Paykit before wallet wipe", it, context = TAG)
                        if (it !is ProfileRemovalPending) return@onFailure
                        runSuspendCatching { preparePublicProfileRecovery() }
                            .onFailure {
                                Logger.warn("Failed to prepare public access before wallet wipe", it, context = TAG)
                            }
                    }
            }
        }
        runSuspendCatching { withTimeoutOrNull(WALLET_WIPE_SETUP_TIMEOUT) { setup.await() } }
            .onSuccess {
                if (it == null) Logger.warn("Timed out initializing Paykit before wallet wipe", context = TAG)
            }
            .onFailure { Logger.warn("Failed to initialize Paykit before wallet wipe", it, context = TAG) }
        return operationLock.withWalletWipe(acquireTimeout = WALLET_WIPE_LOCK_TIMEOUT) {
            // Removal has drained. Bootstrap publication never waits for the SDK lock.
            identityRepublishMutex.withWipeLock {
                resetRuntime()
                try {
                    operation()
                } finally {
                    sessionProvider.clearLiveSessionAccess()
                    resetRuntime()
                }
            }
        }
    }

    suspend fun clearState() {
        operationLock.withLock {
            resetRuntime()
            notifyBackupStateChanged()
        }
    }

    private suspend fun refreshPaykitKey(force: Boolean = false) {
        operationLock.checkProfileRemoval()
        if (force) {
            cachedPaykitKey = null
            cachedBackupState = null
        }
        val root = sessionProvider.loadLocalSecretKey()
        operationLock.checkProfileRemoval()
        if (root == null) {
            if (cachedPaykitKey != null) cachedBackupState = null
            cachedPaykitKey = null
            return
        }
        val publicKey = pubkyPublicKeyFromSecret(root)
        val savedGeneration = keychain.loadString("${Keychain.Key.PAYKIT_KEY_GENERATION.name}:$publicKey")?.toULong()
        operationLock.checkProfileRemoval()
        val cached = cachedPaykitKey
        if (cached != null && cached.publicKey == publicKey && cached.generation == savedGeneration) return
        cachedPaykitKey = null
        cachedBackupState = null
        val key = paykitKey(root)
        operationLock.checkProfileRemoval()
        sessionProvider.setPaykitIdentitySecretKey(key)
        cachedPaykitKey = PaykitKeyGeneration(publicKey, key.keyGeneration())
    }

    @VisibleForTesting
    internal suspend fun paykitKeyForAuthorization(secretKeyHex: String): PaykitIdentitySecretKey {
        isSetup.await()
        return operationLock.withLock { paykitKey(localSecretKey(secretKeyHex)) }
    }

    private suspend fun paykitKey(root: PubkyLocalSecretKey): PaykitIdentitySecretKey {
        val publicKey = pubkyPublicKeyFromSecret(root)
        val generation = completeSdkCall { handle().paykitAppRegistry(publicKey) }?.keyGeneration ?: 1uL
        operationLock.checkWipeOwnership()
        val storageKey = "${Keychain.Key.PAYKIT_KEY_GENERATION.name}:$publicKey"
        val saved = keychain.loadString(storageKey)?.toULong()
        operationLock.checkProfileRemoval()
        check(generation >= (saved ?: 1uL)) { "The Paykit App Registry has an older key generation" }
        if (saved != generation) keychain.upsertString(storageKey, generation.toString())
        return root.derivePaykitIdentitySecretKey(generation)
    }

    private suspend fun persistSessionAccess(access: PubkySessionAccess) {
        keychain.upsertString(Keychain.Key.PAYKIT_SESSION.name, access.exportSessionSecret())
        val localSecret = access.exportLocalSecretKey()
        if (localSecret != null && sessionProvider.adoptedPubky() == null) {
            keychain.upsertString(Keychain.Key.PUBKY_SECRET_KEY.name, secretKeyHex(localSecret))
        } else {
            keychain.delete(Keychain.Key.PUBKY_SECRET_KEY.name)
        }
    }

    private suspend fun activateBootstrapResult(
        result: PubkySessionBootstrapResult,
    ) {
        revokeProfileLogout()
        persistSessionAccess(result.sessionAccess)
        sessionProvider.setLiveSessionAccess(result.sessionAccess)
        val previousOwner = pubkyStore.data.first().ownerPublicKey
        if (previousOwner != null && !PubkyPublicKeyFormat.matches(previousOwner, result.publicKey)) {
            pubkyStore.reset()
        }
        resetRuntime()
        refreshPaykitKey()
        operationLock.checkProfileRemoval()
        val handle = handle()
        val identityStatus = completeSdkCall { handle.initialize() }
        if (result.sessionAccess.exportLocalSecretKey() != null) {
            completeSdkCall { handle.publishPaykitNoiseKeyAuthorization() }
        }
        publishAppIfLiveSessionAvailable(handle, identityStatus)
        launchIdentityRepublish(publicKey = result.publicKey)
    }

    private suspend fun clearRegisteredIdentityActivationLocked() = withContext(NonCancellable) {
        runSuspendCatching { sessionProvider.clearSessionAccess() }
            .onFailure { Logger.warn("Failed to clear incomplete Pubky signup session", it, context = TAG) }
        resetRuntime()
        notifyBackupStateChanged()
    }

    private suspend fun publishAppIfLiveSessionAvailable(handle: PaykitSdk, identityStatus: IdentityStatus?) {
        runSuspendCatching {
            val capabilities = appCapabilities(identityStatus)
            if (capabilities.privatePayments) {
                val privatePayments = settingsStore.data.first().sharesPrivatePaykitEndpoints
                completeSdkCall {
                    handle.publishPaykitApp("Bitkit", capabilities.copy(privatePayments = privatePayments))
                }
            }
        }.onFailure {
            invalidatePaykitKeyIfNeeded(it)
            Logger.warn("Failed to publish Paykit app", it, context = TAG)
        }
    }

    private fun appCapabilities(identityStatus: IdentityStatus?): PaykitAppCapabilities {
        val hasPrivatePaymentAccess =
            identityStatus?.capability == PubkyIdentityCapability.PRIVATE_LINK_CAPABLE
        return PaykitAppCapabilities(
            privatePayments = hasPrivatePaymentAccess,
            paymentRequests = hasPrivatePaymentAccess,
            receipts = hasPrivatePaymentAccess,
            outgoingPayments = true,
        )
    }

    private fun notifyBackupStateChanged() {
        _backupStateVersion.update { it + 1 }
    }

    private suspend fun <T> measuredOperation(
        name: String,
        priority: Priority = Priority.Ordered,
        operation: suspend () -> T,
    ): T {
        val trace = UUID.randomUUID()
        val started = TimeSource.Monotonic.markNow()
        return operationLock.withLock(priority) {
            val queue = started.elapsedNow()
            val admitted = TimeSource.Monotonic.markNow()
            try {
                operation()
            } finally {
                if (Env.isDebug) {
                    Logger.debug(
                        "Finished Paykit operation '$name' trace='$trace' " +
                            "queue='$queue' work='${admitted.elapsedNow()}'",
                        context = TAG,
                    )
                }
            }
        }
    }

    private suspend fun <T> withPaykitKey(block: suspend (PaykitSdk) -> T): T {
        val started = TimeSource.Monotonic.markNow()
        refreshPaykitKey()
        operationLock.checkProfileRemoval()
        if (Env.isDebug) Logger.debug("Prepared Paykit key duration='${started.elapsedNow()}'", context = TAG)
        operationLock.checkWipeOwnership()
        return runSuspendCatching { block(handle()) }
            .onFailure(::invalidatePaykitKeyIfNeeded)
            .getOrThrow()
    }

    private fun invalidatePaykitKeyIfNeeded(error: Throwable) {
        if (error !is PaykitException.Identity) return
        cachedPaykitKey = null
        cachedBackupState = null
    }

    internal fun checkRefreshAdmission(priority: Priority) {
        val reviewing = synchronized(paymentReviews) { paymentReviews.isNotEmpty() }
        if (priority == Priority.Background && (isPaymentSubmissionActive.value || reviewing)) {
            throw PaykitPaymentRequestError.OperationInProgress
        }
    }

    private suspend fun <T> withStateRevisionTracking(
        beforeOperation: suspend () -> Unit = {},
        block: suspend (PaykitSdk) -> T,
    ): T = withPaykitKey { handle ->
        withStateRevisionTracking(handle, beforeOperation) { block(handle) }
    }

    private suspend fun <T> withStateRevisionTracking(
        handle: PaykitSdk,
        beforeOperation: suspend () -> Unit,
        block: suspend () -> T,
    ): T = withPaykitBackupStateTracking(
        readRevision = {
            val started = TimeSource.Monotonic.markNow()
            try {
                runSuspendCatching { completeSdkCall { handle.backupStateRevision() } }
                    .onFailure(::invalidatePaykitKeyIfNeeded)
                    .getOrThrow()
            } finally {
                if (Env.isDebug) {
                    Logger.debug("Read Paykit backup revision duration='${started.elapsedNow()}'", context = TAG)
                }
            }
        },
        readStateRevision = { handle.stateRevision() },
        readObservedSnapshot = {
            handle.observedBackupStateRevision()?.let {
                PaykitBackupStateSnapshot(it.stateRevision, it.backupRevision)
            }
        },
        cachedSnapshot = cachedBackupState,
        onSnapshot = { cachedBackupState = it },
        onChange = ::notifyBackupStateChanged,
        beforeOperation = beforeOperation,
    ) {
        block()
    }

    private suspend fun handle(): PaykitSdk = handleMutex.withLock {
        sdk?.let { return@withLock it }
        sdkFactory().also { sdk = it }
    }

    private suspend fun <T> completeSdkCall(operation: suspend () -> T): T {
        currentCoroutineContext().ensureActive()
        operationLock.checkProfileRemoval()
        currentCoroutineContext()[PaykitProfileLogout]?.let { validateOriginalProfileCredentials(it) }
        val result = withContext(NonCancellable) { runSuspendCatching { operation() } }
            .onFailure(::invalidatePaykitKeyIfNeeded)
        currentCoroutineContext().ensureActive()
        return result.getOrThrow()
    }

    private suspend fun <T> retryContendedRead(operation: suspend () -> T): T =
        runSuspendCatching { completeSdkCall(operation) }.getOrElse {
            if (it !is PaykitException.SharedStateBusy) throw it
            delay(SHARED_STATE_READ_RETRY_DELAY)
            completeSdkCall(operation)
        }

    /**
     * Runs [block] on the SDK instance without [operationLock]. [block] may only call unauthenticated public
     * Pubky reads, never session, secret, state-blob or publishing APIs. Without an instance it builds one under
     * [operationLock], because building one outside it would race [resetRuntime] and a wallet wipe, but reads
     * under its read slot. Like a locked call, a read that starts during a wallet wipe is rejected, and one that the
     * wipe overtakes fails instead of returning its result across the wipe. A [PaykitReadLane.Bulk] read takes a
     * bulk permit before its read slot, always in that order, so bulk reads hold at most [BULK_READ_PERMITS] read
     * slots and the rest stay free for interactive reads. A freed read slot goes to the oldest waiting interactive
     * read before any waiting bulk read, also one already queued for a slot, and reads of one lane start in the order
     * they asked for a slot. A [timeout] limits only the time [block] runs once the read holds its read slot, so
     * waiting for a slot never counts; a read that runs out is cancelled, gives back its slots and fails with
     * [PaykitReadTimeoutError].
     */
    private suspend fun <T> publicRead(
        lane: PaykitReadLane = PaykitReadLane.Interactive,
        timeout: Duration? = null,
        block: suspend (PaykitSdk) -> T,
    ): T {
        isSetup.await()
        return operationLock.withoutLock {
            val existing = sdk ?: operationLock.withPublicReadInitialization { handle() }
            val read: suspend () -> T = { withReadTimeout(timeout) { block(existing) } }
            when (lane) {
                PaykitReadLane.Interactive -> publicReadSlots.withSlot(lane, read)
                PaykitReadLane.Bulk -> bulkReadPermits.withPermit { publicReadSlots.withSlot(lane, read) }
            }
        }
    }

    private suspend fun <T> withReadTimeout(timeout: Duration?, block: suspend () -> T): T {
        if (timeout == null) return block()
        val read = withTimeoutOrNull(timeout) { TimedRead(block()) } ?: throw PaykitReadTimeoutError(timeout)
        return read.value
    }

    private fun bootstrap() = cachedBootstrap

    private fun ensurePlatformSetup() {
        if (!isSetup.isCompleted || setupFailed) platformInitializer()
    }

    private fun approvalBootstrap(authUrl: String, approvedClientId: String): PubkySessionBootstrap {
        val requestClientId = parsePubkyAuthUrl(authUrl).clientId.orEmpty()
        return PubkySessionBootstrap.withPubkyClientConfig(
            clientId = validatedApprovalClientId(requestClientId, approvedClientId),
            pubkyClient = pubkyClientConfig,
        )
    }

    private fun resetRuntime() {
        revokeProfileLogout()
        runtimeGeneration++
        publicEndpointEpoch.incrementAndGet()
        sdk = null
        cachedPaykitKey = null
        cachedBackupState = null
    }

    companion object {
        private const val TAG = "PaykitSdkService"

        /** Maximum plaintext size accepted by Paykit's pubky-noise transport. */
        const val MAX_MESSAGE_BYTES = 1000

        /** Minimum delay between successful identity republications. */
        private val IDENTITY_REPUBLISH_INTERVAL = 30.minutes

        /** Minimum delay before retrying missing records or failed publication. */
        private val IDENTITY_REPUBLISH_RETRY_INTERVAL = 1.minutes

        /** Maximum duration of an identity publication attempt. */
        private val IDENTITY_REPUBLISH_TIMEOUT = 30.seconds

        /** Maximum time identity maintenance may delay its caller. */
        private val IDENTITY_REPUBLISH_WAIT_TIMEOUT = 5.seconds

        /** Delay before the single retry of a contended shared state read. */
        private val SHARED_STATE_READ_RETRY_DELAY = 250.milliseconds

        /** Maximum duration of a public payment-request capability lookup. */
        private val PAYMENT_REQUEST_DISCOVERY_TIMEOUT = 5.seconds

        /** Maximum time a wallet wipe waits for Paykit setup before closing admission. */
        private val WALLET_WIPE_SETUP_TIMEOUT = 15.seconds

        /** Maximum time a wallet wipe waits for the SDK operation that holds the lock once admission is closed. */
        private val WALLET_WIPE_LOCK_TIMEOUT = 15.seconds

        /** Maximum concurrent public Pubky reads that run outside the operation lock. */
        private const val PUBLIC_READ_PERMITS = 6

        /** Maximum concurrent bulk public reads, which leaves the other read permits to interactive reads. */
        private const val BULK_READ_PERMITS = 4

        fun localSecretKey(secretKeyHex: String): PubkyLocalSecretKey =
            PubkyLocalSecretKey(secretKeyHex.fromHex())

        fun secretKeyHex(secretKey: PubkyLocalSecretKey): String =
            secretKey.exportBytes().toHex()

        fun deriveSecretKey(mnemonic: String): String =
            secretKeyHex(pubkySecretKeyFromBip39Mnemonic(mnemonicPhrase = mnemonic))

        fun publicKeyFromSecret(secretKeyHex: String): String =
            pubkyPublicKeyFromSecret(localSecretKey(secretKeyHex))

        fun parseAuthUrl(authUrl: String) =
            parsePubkyAuthUrl(authUrl)
    }
}

internal fun isBitkitPaymentRequest(record: PaymentRequestRecord): Boolean = when (record.localRole) {
    PaymentRequestLocalRole.PAYEE -> record.proposalAppId == "bitkit"
    PaymentRequestLocalRole.PAYER -> record.executionClaimAppId?.let { it == "bitkit" } ?: when (record.state) {
        PaymentRequestLifecycleState.ACTIVE_RECURRING -> true
        PaymentRequestLifecycleState.ACCEPTED if record.paymentProofs.isEmpty() -> true
        else -> record.payerAppId == null || record.payerAppId == "bitkit"
    }
    else -> false
}

private data class PaykitKeyGeneration(val publicKey: String, val generation: ULong)

internal data class PaykitBackupStateSnapshot(val stateRevision: String, val backupRevision: String)

internal data class PaykitSdkBackupExport(val state: String, val version: Long)

internal suspend fun <T> withPaykitBackupStateTracking(
    readRevision: suspend () -> String,
    readStateRevision: () -> String? = { null },
    readObservedSnapshot: () -> PaykitBackupStateSnapshot? = { null },
    cachedSnapshot: PaykitBackupStateSnapshot? = null,
    onSnapshot: (PaykitBackupStateSnapshot?) -> Unit = {},
    onChange: () -> Unit,
    beforeOperation: suspend () -> Unit = {},
    operation: suspend () -> T,
): T {
    val previousRevision = cachedSnapshot?.backupRevision
        ?: runSuspendCatching { readRevision() }.getOrNull()
    beforeOperation()
    var succeeded = false
    return try {
        operation().also { succeeded = true }
    } finally {
        withContext(NonCancellable) {
            if (!succeeded) {
                onSnapshot(null)
                onChange()
                return@withContext
            }
            var recordedRevision = false
            try {
                val nextStateRevision = runSuspendCatching { readStateRevision() }.getOrNull()
                val observedSnapshot = runSuspendCatching { readObservedSnapshot() }.getOrNull()
                    ?.takeIf { it.stateRevision == nextStateRevision }
                val nextRevision = observedSnapshot?.backupRevision
                    ?: runSuspendCatching { readRevision() }.getOrNull()
                val stateRevision = observedSnapshot?.stateRevision
                    ?: runSuspendCatching { readStateRevision() }.getOrNull()
                onSnapshot(
                    if (stateRevision != null && nextRevision != null) {
                        PaykitBackupStateSnapshot(stateRevision, nextRevision)
                    } else {
                        null
                    },
                )
                if (previousRevision == null || nextRevision == null || previousRevision != nextRevision) {
                    onChange()
                }
                recordedRevision = true
            } finally {
                // The mutation completed even when its original caller no longer admits a revision read.
                if (!recordedRevision) {
                    onSnapshot(null)
                    onChange()
                }
            }
        }
    }
}

internal object BitkitPaykitSdkConfig {
    val clientId: String
        get() = if (Env.network == Network.BITCOIN) "bitkit.to" else "staging.bitkit.to"
    val publicContactSharing = PaykitSdkDefaults.DEFAULT_PUBLIC_CONTACT_SHARING_POLICY
}

internal fun paykitSdkConfig() = defaultConfig("bitkit").copy(
    publicContactSharing = BitkitPaykitSdkConfig.publicContactSharing,
)

internal fun paykitPubkyClientConfig(
    isLocalE2eBackend: Boolean = Env.isLocalE2eBackend,
    localTestnetHost: String = Env.e2eLocalHost,
    baseConfig: PubkyClientConfig = defaultPubkyClientConfig(),
) =
    if (isLocalE2eBackend) {
        baseConfig.copy(
            localTestnetHost = localTestnetHost,
        )
    } else {
        baseConfig
    }

internal fun validatedApprovalClientId(requestClientId: String, approvedClientId: String): String {
    if (approvedClientId.isBlank() || approvedClientId != requestClientId) {
        throw PubkyAuthRequestError.RequesterChanged
    }
    return requestClientId
}

internal class PaykitSdkSessionProvider(
    private val keychain: Keychain,
    private val sharedPubky: SharedPubkyClient,
    private val derivePublicKey: (String) -> String = PaykitSdkService::publicKeyFromSecret,
    private val onAccessReplaced: () -> Unit = {},
) : SdkPubkySessionProvider {
    private val lock = Any()
    private var paykitIdentitySecretKey: PaykitIdentitySecretKey? = null
    private var liveSessionAccess: PubkySessionAccess? = null
    private var isStoredSessionAccessSuspended = false

    fun setLiveSessionAccess(access: PubkySessionAccess) = synchronized(lock) {
        onAccessReplaced()
        liveSessionAccess = access
        paykitIdentitySecretKey = access.exportPaykitIdentitySecretKey()
    }

    fun clearLiveSessionAccess() = synchronized(lock) {
        onAccessReplaced()
        liveSessionAccess = null
        paykitIdentitySecretKey = null
    }

    override fun loadSessionAccess(): PubkySessionAccess? = paykitStorageCallback("session_load_failed") {
        synchronized(lock) {
            if (isStoredSessionAccessSuspended) return@synchronized null

            val sessionSecret = keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)
                ?.takeIf { it.isNotBlank() }
                ?: return@synchronized null
            liveSessionAccess
                ?.takeIf { it.exportSessionSecret() == sessionSecret }
                ?.let { return@synchronized it }

            onAccessReplaced()
            PubkySessionAccess(
                clientId = BitkitPaykitSdkConfig.clientId,
                sessionSecret = sessionSecret,
                localSecretKey = loadLocalSecretKey(),
                paykitIdentitySecretKey = paykitIdentitySecretKey,
            ).also { liveSessionAccess = it }
        }
    }

    override fun publicStorageAvailable(): Boolean = true

    fun hasSessionAccess(): Boolean =
        keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)?.isNotBlank() == true

    fun canDeferStaleSession(errorContext: String): Boolean =
        errorContext == STALE_SESSION_RESTORE_CONTEXT && hasSessionAccess()

    fun suspendStoredSessionAccess() = synchronized(lock) {
        onAccessReplaced()
        liveSessionAccess = null
        isStoredSessionAccessSuspended = true
    }

    fun resumeStoredSessionAccess() = synchronized(lock) {
        isStoredSessionAccessSuspended = false
    }

    override fun clearSessionAccess() = paykitStorageCallback("session_clear_failed") {
        clearLiveSessionAccess()
        keychain.accessBlocking {
            delete(Keychain.Key.SHARED_PUBKY_SOURCE.name)
            clearPubkySessionCredentials(::delete)
        }
    }

    private companion object {
        const val STALE_SESSION_RESTORE_CONTEXT = "restore Pubky grant session from platform provider"
    }

    fun adoptedPubky(): String? = keychain.loadString(Keychain.Key.SHARED_PUBKY_SOURCE.name)
        ?.substringAfter(SharedPubkyContract.RING_SOURCE_PREFIX, "")
        ?.takeIf { it.isNotBlank() }

    /** Validate the selected local identity without reconstructing or refreshing the retained live access. */
    fun captureOriginalSigner(expectedPublicKey: String): () -> Unit {
        val managedKey = keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)?.takeIf { it.isNotBlank() }
        if (managedKey != null) {
            check(PubkyPublicKeyFormat.matches(derivePublicKey(managedKey), expectedPublicKey)) {
                "The stored profile key belongs to another identity"
            }
            // The captured Bitkit credential bundle checks this key on every remote admission.
            return {}
        }
        val source = keychain.loadString(Keychain.Key.SHARED_PUBKY_SOURCE.name)?.takeIf { it.isNotBlank() }
            ?: return {} // A genuine live delegate can have no local identity root.
        check(source.startsWith(SharedPubkyContract.RING_SOURCE_PREFIX)) { "The adopted profile source is unavailable" }
        val owner = source.removePrefix(SharedPubkyContract.RING_SOURCE_PREFIX)
        check(
            PubkyPublicKeyFormat.matches(owner, expectedPublicKey)
        ) { "The adopted profile belongs to another identity" }
        val credential = checkNotNull(
            sharedPubky.readCredential(owner)
        ) { "The adopted profile credential is unavailable" }
        check(PubkyPublicKeyFormat.matches(derivePublicKey(credential), expectedPublicKey)) {
            "The adopted profile key belongs to another identity"
        }
        return {
            val current = sharedPubky.readCredential(owner)
            check(
                current != null && java.security.MessageDigest.isEqual(credential.toByteArray(), current.toByteArray())
            ) {
                "The adopted profile credential changed"
            }
        }
    }

    fun loadLocalSecretKey(): PubkyLocalSecretKey? {
        val secretKeyHex = keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)
            ?.takeIf { it.isNotBlank() }
            ?: adoptedPubky()?.let { sharedPubky.readCredential(it) }
            ?: return null
        return PaykitSdkService.localSecretKey(secretKeyHex)
    }

    fun setPaykitIdentitySecretKey(key: PaykitIdentitySecretKey) = synchronized(lock) {
        if (paykitIdentitySecretKey === key) return@synchronized
        onAccessReplaced()
        liveSessionAccess = liveSessionAccess?.withPaykitIdentitySecretKey(key)
        paykitIdentitySecretKey = key
    }
}

internal class ObsoletePaykitContactSync : CancellationException("Paykit contact sync is obsolete")

internal fun checkPaykitContactSync(isStillCurrent: (() -> Boolean)?) {
    if (isStillCurrent?.invoke() == false) throw ObsoletePaykitContactSync()
}

internal fun clearPubkySessionCredentials(deleteKeychainValue: (String) -> Unit) {
    val sessionResult = runCatching { deleteKeychainValue(Keychain.Key.PAYKIT_SESSION.name) }
    val localSecretResult = runCatching { deleteKeychainValue(Keychain.Key.PUBKY_SECRET_KEY.name) }
    sessionResult.getOrThrow()
    localSecretResult.getOrThrow()
}

class PaykitSdkPaymentAdapter : SdkPaymentAdapter {
    override fun currentPublicReceivingDetails(): List<PublicReceivingDetail> = emptyList()

    override fun currentPrivateReceivingDetails(
        counterparty: String,
    ): List<PrivateReceivingDetail> = emptyList()

    override fun reservePrivateReceivingDetails(
        counterparty: String,
    ): PrivateReceivingDetailReservationResponse =
        PrivateReceivingDetailReservationResponse(
            kind = PrivateReceivingDetailReservationResponseKind.USE_CURRENT_RECEIVING_DETAILS,
            reservations = emptyList(),
        )

    override fun cancelPrivateReceivingDetailReservation(
        cancellation: PrivatePaymentEndpointReservationCancellation,
    ) = Unit

    override fun selectPublicPaymentEndpointIds(request: PublicPaymentEndpointSelectionRequest): List<String> {
        val parsed = request.candidates.mapNotNull { candidate ->
            PublicPaykitRepo.parseContactEndpoint(
                methodId = candidate.identifier,
                endpointData = candidate.payload.exportText(),
            )?.let { candidate.candidateId to it }
        }
        return PublicPaykitRepo.payablePreferenceOrder.flatMap { methodId ->
            parsed.mapNotNull { (id, endpoint) -> id.takeIf { endpoint.methodId == methodId } }
        }
    }

    override fun buildPublicPaymentTarget(endpoint: PublicPaymentEndpointCandidate): PaymentTarget =
        PaymentTarget(endpoint.payload)

    override fun selectPrivatePaymentEndpointIds(request: PrivatePaymentEndpointSelectionRequest): List<String> {
        val parsed = request.candidates.mapNotNull { candidate ->
            PublicPaykitRepo.parseContactEndpoint(
                methodId = candidate.identifier,
                endpointData = candidate.payload.exportText(),
            )?.let { candidate.candidateId to it }
        }
        return PublicPaykitRepo.payablePreferenceOrder.flatMap { methodId ->
            parsed.mapNotNull { (id, endpoint) -> id.takeIf { endpoint.methodId == methodId } }
        }
    }

    override fun buildPrivatePaymentTarget(endpoint: PrivatePaymentEndpointCandidate): PaymentTarget =
        PaymentTarget(endpoint.payload)
}

private fun Endpoint.toPublicReceivingDetail() = PublicReceivingDetail(
    identifier = methodId.rawValue,
    payload = PaymentPayload(rawPayload),
)

internal fun <T> paykitStorageCallback(code: String, operation: () -> T): T =
    runCatching(operation).getOrElse {
        if (it is PaykitException) throw it
        throw PaykitException.Storage(code = code, context = "Platform Paykit storage operation failed")
    }

/** The exact remote records presented for one confirmed profile removal. */
internal data class PaykitProfileDeletionSnapshot(
    val publicKey: String,
    val profileRevision: String?,
    val contacts: List<ContactRecord>,
)

/** The signed-in identity changed before a profile write, so it wrote nothing. */
class PubkyProfileIdentityChangedError : AppError("Pubky identity changed before the profile write")
