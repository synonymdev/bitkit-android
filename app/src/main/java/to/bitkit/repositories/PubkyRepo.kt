package to.bitkit.repositories

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.core.graphics.scale
import coil3.ImageLoader
import com.synonym.bitkitcore.PubkyAuthCompanionClaim
import com.synonym.bitkitcore.PubkyProfileSnapshot
import com.synonym.bitkitcore.PubkyProfileUpdate
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.post
import kotlinx.collections.immutable.ImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.async.appScope
import to.bitkit.data.PUBKY_IMAGE_MAX_BYTES
import to.bitkit.data.ProfileRemovalPending
import to.bitkit.data.ProfileRemovalStore
import to.bitkit.data.PubkyCachedProfile
import to.bitkit.data.PubkyImageCacheEpoch
import to.bitkit.data.PubkyStore
import to.bitkit.data.PubkyStoreData
import to.bitkit.data.SettingsStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.sharedpubky.SharedPubkyClient
import to.bitkit.data.sharedpubky.SharedPubkyContract
import to.bitkit.di.IoDispatcher
import to.bitkit.env.Env
import to.bitkit.ext.awaitWipeDrain
import to.bitkit.ext.isPubkyConcurrentUpdate
import to.bitkit.ext.isPubkyConnectionFailure
import to.bitkit.ext.isPubkyIdentityError
import to.bitkit.ext.isPubkyTemporarilyUnavailable
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.withWipeLock
import to.bitkit.models.HomegateResponse
import to.bitkit.models.PUBKY_APP_LINK_TITLE_MAX_LENGTH
import to.bitkit.models.PUBKY_APP_LINK_URL_MAX_LENGTH
import to.bitkit.models.PubkyAuthClaim
import to.bitkit.models.PubkyAuthRequest
import to.bitkit.models.PubkyAuthRequestError
import to.bitkit.models.PubkyProfile
import to.bitkit.models.PubkyProfileData
import to.bitkit.models.PubkyProfileLink
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.models.PubkySessionBackupKind
import to.bitkit.models.PubkySessionBackupV1
import to.bitkit.models.isSocialV1WebUri
import to.bitkit.models.singleLine
import to.bitkit.models.takeCodePoints
import to.bitkit.models.toPubkyAppLinkUrl
import to.bitkit.services.PubkyService
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.math.min
import kotlin.time.Duration.Companion.seconds
import com.synonym.bitkitcore.PubkyProfileLink as CorePubkyProfileLink

/**
 * One sign-in of a Pubky identity. Work the user starts in it, such as a profile edit, checks [PubkyRepo.isCurrent]
 * before it writes, so it stops once that identity signs out or the next sign-in starts. Every sign-in starts a new
 * one, even when it signs in the same identity again. A Ring identity is adopted only with no identity in the app, so
 * its sign-in follows none. Restoring or refreshing the session of the identity already signed in keeps it. It holds no
 * secret.
 */
class PubkySignIn internal constructor(val publicKey: String, internal val generation: Long) {
    override fun equals(other: Any?): Boolean =
        other is PubkySignIn && other.publicKey == publicKey && other.generation == generation

    override fun hashCode(): Int = 31 * publicKey.hashCode() + generation.hashCode()
}

data object PubkyAlreadySignedInError : AppError("Already signed in")

data object PubkyIdentityUnavailableError : AppError("Pubky identity is not available yet")

/**
 * The profile an edit starts from and the pubky.app revision it was read at; null when none exists yet. [tagsUnread] is
 * set when Bitkit's profile copy could not be read, so the profile's tags are not the stored ones and a save keeps
 * those.
 */
data class ProfileEditBase(val profile: PubkyProfile?, val revision: String?, val tagsUnread: Boolean = false)

/** The pubky.app profile changed since Bitkit loaded it, so the save was not applied. */
class PubkyProfileChangedError(cause: Throwable) : AppError("Profile changed in pubky.app", cause = cause)

/** The other fields were saved and [base] is where a retry starts from, but the tag change was not. */
class PubkyProfileTagsNotSavedError(val base: ProfileEditBase, cause: Throwable? = null) :
    AppError("Profile tags were not saved", cause = cause)

private class PubkyProfileNotFoundError : AppError("Profile not found")

private class LoadedProfile(val profile: PubkyProfile, val revision: String?, val tagsUnread: Boolean)

private class SavedProfile(
    val profile: PubkyProfile,
    val revision: String,
    val tagsUnread: Boolean?,
    val tagsReadEpoch: Long?,
    val tagError: Throwable?,
)

private class StoredCopy(val tags: List<String>?, val image: String?)

private class FittedProfile(val name: String, val bio: String, val links: List<PubkyProfileLink>)

private class RestoreBase(
    val publicKey: String,
    val profile: PubkyProfile,
    val revision: String?,
    val tagsUnread: Boolean = false,
)

/** Whether a Pubky identity is ready to use once restores already under way have finished. */
enum class PubkyIdentityReadiness {
    /** A session is active. */
    Ready,

    /** No identity is saved on this device. */
    Missing,

    /** An identity is saved, or could not be checked, but its session could not be restored yet. */
    Unavailable,
}

@Singleton
class PubkyRepo @Inject constructor(
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val pubkyService: PubkyService,
    private val keychain: Keychain,
    private val sharedPubkyClient: SharedPubkyClient,
    private val imageLoader: ImageLoader,
    private val imageCacheEpoch: PubkyImageCacheEpoch,
    private val pubkyStore: PubkyStore,
    private val settingsStore: SettingsStore,
    private val httpClient: HttpClient,
    private val paykitWalletService: PaykitWalletService,
    private val profileRemovalStore: ProfileRemovalStore,
) {
    companion object {
        private const val TAG = "PubkyRepo"
        private const val PUBKY_PREFIX = "pubky"
        private const val PUBKY_SCHEME = "pubky://"
        private const val AVATAR_MAX_SIZE = 400
        private const val AVATAR_QUALITY = 80

        /** Maximum automatic restore attempts during one foreground recovery window. */
        private const val DEFERRED_RESTORE_ATTEMPTS = 8

        /** Delay after a deferred restore before another attempt may begin. */
        private val DEFERRED_RESTORE_INTERVAL = 5.seconds

        /** Longest a sign-out waits for the network, all in all, before it ends on this phone alone. */
        private val SIGN_OUT_NETWORK_TIMEOUT = 5.seconds

        // pubky.app profile limits (pubky-app-specs), applied to a profile written without a base.
        private const val PUBKY_APP_NAME_MAX_LENGTH = 50
        private const val PUBKY_APP_BIO_MAX_LENGTH = 160
        private const val PUBKY_APP_LINKS_MAX_COUNT = 5
    }

    private val scope = appScope(ioDispatcher, TAG)
    private val serviceInitializeMutex = Mutex()
    private val initializeMutex = Mutex()

    // Every identity change is admitted here, so a wallet wipe waits for those under way and refuses new ones.
    private val identityOperations = PubkyIdentityOperations(
        beforeTransition = ::requireNoPendingWipe,
        afterInterruptedRestore = { scope.launch { resumeInterruptedRestore() } },
    )

    // Set through a Ring adoption, its rollback included, so nothing outside it acts on its sign-in meanwhile.
    @Volatile
    private var isAdoptingRingIdentity = false
    private val deferredRestoreMutex = Mutex()
    private var deferredRestoreGeneration: Long? = null
    private val completedRestoreVersion = AtomicLong()
    private var completedRestoreSignInGeneration = -1L
    private val loadProfileMutex = Mutex()
    private val completedProfileLoadVersion = AtomicLong()
    private var completedProfileSignInGeneration = -1L
    private var completedProfileWriteGeneration = -1L
    private val adoptedSourceCheckMutex = Mutex()
    private val profileWriteGeneration = AtomicLong(0L)
    private val profileStateLock = Any()

    // Held by each own-profile write and by profile deletion, so a deletion waits for the writes under way. The
    // deletion moves the generation on, so a load or save that started before or during it writes nothing after.
    private val profileWriteMutex = Mutex()
    private val profileDeletionGeneration = AtomicLong(0L)

    // Moved on when a save starts and when it ends. A load writes Bitkit's profile copy back only when no save runs and
    // none ran since it read the copy, so it never writes back tags a save replaced.
    private val profileSaveEpoch = AtomicLong(0L)
    private val profileSavesRunning = AtomicInteger(0)

    // Orders each save's profile copy write after the one an earlier save left running.
    private val copyWriteOrder = Mutex()
    private var pendingCopyWrite: Job? = null

    /** Revision of the loaded pubky.app profile, which a save must still match; null when none exists. */
    @Volatile
    private var ownProfileRevision: String? = null

    /** Whether the shown tags may omit tags from Bitkit's profile copy. */
    @Volatile
    private var tagsUnavailable = false

    // Moved on each time a load sets tagsUnavailable, so a save clears it only if no load set it since the save began.
    private val tagsReadEpoch = AtomicLong(0L)

    @Volatile
    private var restoreBase: RestoreBase? = null
    private val signInGeneration = AtomicLong(0L)
    private val storedIdentityRevision = AtomicLong(0L)
    private val readOnlyProfileGeneration = AtomicLong(0L)
    private val readOnlyProfileLock = Any()
    private var isServiceInitialized = false

    private val _profile = MutableStateFlow<PubkyProfile?>(null)
    val profile: StateFlow<PubkyProfile?> = _profile.asStateFlow()

    private val _readOnlyProfile = MutableStateFlow<PubkyProfile?>(null)

    /** Public display data for the saved key, not an authenticated session or permission to edit. */
    val readOnlyProfile: StateFlow<PubkyProfile?> = _readOnlyProfile.asStateFlow()

    private val _publicKey = MutableStateFlow<String?>(null)
    val publicKey: StateFlow<String?> = _publicKey.asStateFlow()

    private val _signIn = MutableStateFlow<PubkySignIn?>(null)

    /** Each sign-in as it starts, a new value even for the same identity, or null once signed out. */
    val signIn: StateFlow<PubkySignIn?> = _signIn.asStateFlow()

    private val _isLoadingProfile = MutableStateFlow(false)
    val isLoadingProfile: StateFlow<Boolean> = _isLoadingProfile.asStateFlow()

    private val _isRestoringSession = MutableStateFlow(true)
    val isRestoringSession: StateFlow<Boolean> = _isRestoringSession.asStateFlow()

    private val _sessionRestorationFailed = MutableStateFlow(false)
    val sessionRestorationFailed: StateFlow<Boolean> = _sessionRestorationFailed.asStateFlow()

    private val _adoptedSourceLost = MutableStateFlow(false)
    val adoptedSourceLost: StateFlow<Boolean> = _adoptedSourceLost.asStateFlow()

    private val _backupStateVersion = MutableStateFlow(0L)
    val backupStateVersion: StateFlow<Long> = _backupStateVersion.asStateFlow()

    private val _identityRefreshVersion = MutableStateFlow(0L)
    val identityRefreshVersion: StateFlow<Long> = _identityRefreshVersion.asStateFlow()

    val isAuthenticated: StateFlow<Boolean> = _publicKey.map { it != null }
        .stateIn(scope, SharingStarted.Eagerly, false)

    val identityExists: StateFlow<Boolean?> = combine(
        _publicKey,
        _backupStateVersion,
        _identityRefreshVersion,
    ) { _, _, _ ->
        runSuspendCatching { hasIdentity() }
            .onFailure { Logger.warn("Failed to check saved identity", it, context = TAG) }
            .getOrDefault(true)
    }.stateIn(scope, SharingStarted.Eagerly, null)

    val displayName: StateFlow<String?> = combine(_profile, pubkyStore.data) { profile, cached ->
        profile?.name ?: cached.cachedName
    }.stateIn(scope, SharingStarted.Eagerly, null)

    val displayImageUri: StateFlow<String?> = combine(_profile, pubkyStore.data) { profile, cached ->
        profile?.imageUrl ?: cached.cachedImageUri
    }.stateIn(scope, SharingStarted.Eagerly, null)

    val cachedProfile: StateFlow<PubkyCachedProfile?> = pubkyStore.data.map { it.cachedProfile() }
        .stateIn(scope, SharingStarted.Eagerly, null)

    private sealed interface InitResult {
        data object NoSession : InitResult
        data class Restored(val publicKey: String) : InitResult
        data object RestorationFailed : InitResult
        data object RestorationDeferred : InitResult
    }

    private val initializationReady = CompletableDeferred<Unit>()
    private val restoreInitializationLock = Any()
    private var restoreInitialization: Pair<Long, Job>? = null

    init {
        scope.launch { initialize() }.invokeOnCompletion {
            // A wipe can cancel startup before the restore clears this flag itself.
            if (!initializationReady.isCompleted) _isRestoringSession.update { false }
            initializationReady.complete(Unit)
        }
    }

    // region Admission

    // A wallet reset that did not finish leaves credentials, which must not sign in again before it completes.
    private suspend fun requireNoPendingWipe() {
        if (currentCoroutineContext()[WipeCleanup] != null) return
        runSuspendCatching { profileRemovalStore.requireWalletAvailable() }.onFailure {
            _isRestoringSession.update { false }
            _sessionRestorationFailed.update { false }
            throw it as? ProfileRemovalPending ?: ProfileRemovalPending(it)
        }
    }

    private suspend fun <T> identityChange(
        cancelOnWipe: Boolean = false,
        block: suspend () -> T,
    ): Result<T> = runSuspendCatching { identityOperations.transition(cancelOnWipe) { block() } }

    /** Runs a wallet wipe once the identity work under way has ended; until it returns, other identity work fails. */
    internal suspend fun <T> withWalletWipeAdmission(operation: suspend () -> T): T =
        identityOperations.wipe(operation)

    // endregion

    // region Initialization

    suspend fun awaitInitialization() = withContext(ioDispatcher) {
        initializationReady.await()
    }

    private suspend fun <T> withInitializedLock(block: suspend () -> T): T {
        // Startup restoring the saved session after an identity change would undo it, so the change waits for it.
        awaitInitialization()
        return initializeMutex.withLock { withContext(InitializeLockHeld()) { block() } }
    }

    // Marks work under the initialize lock, so a session refresh it reaches runs in place instead of waiting on itself.
    private class InitializeLockHeld : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<InitializeLockHeld>
    }

    // The wipe's own withdrawal, which a retry after a restart still needs the saved session for.
    private class WipeCleanup : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<WipeCleanup>
    }

    // A Ring adoption's own profile load: an identity error gets no refresh, and fails the adoption instead.
    private class NoSessionRefresh : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<NoSessionRefresh>

        @Volatile
        var isRefused = false
    }

    /**
     * Gives the signed-in identity's session the Paykit Dispatch paths, for Paykit self-enrollment. Signs in only while
     * [isCurrent] holds, checked under the lock every sign-out and reset clears the identity under.
     */
    suspend fun ensureDispatchSession(
        secretKeyHex: String,
        isCurrent: () -> Boolean,
    ): Result<Unit> = identityChange {
        withContext(ioDispatcher) {
            withInitializedLock {
                if (!isCurrent()) return@withInitializedLock
                // The session is in the backup, so a replaced one is backed up again.
                if (pubkyService.ensureDispatchSession(secretKeyHex)) notifyBackupStateChanged()
            }
        }
    }

    suspend fun republishIdentityIfNeeded(): Result<Unit> = withContext(ioDispatcher) {
        runSuspendCatching {
            profileRemovalStore.requireWalletAvailable()
            pubkyService.republishIdentityIfNeeded(publicKey.value)
        }
    }

    suspend fun initialize(): Result<Unit> = initializeForRevision()

    /** Restores the identity a finished wallet restore brought back, without making the restore wait for it. */
    fun scheduleInitializationAfterRestore() {
        val job = synchronized(restoreInitializationLock) {
            val revision = storedIdentityRevision.get()
            restoreInitialization?.takeIf { it.first == revision && !it.second.isCompleted }?.second
                ?: scope.launch(start = CoroutineStart.LAZY) {
                    initializeForRevision(revision)
                }.also { pending ->
                    restoreInitialization = revision to pending
                    pending.invokeOnCompletion {
                        synchronized(restoreInitializationLock) {
                            if (restoreInitialization?.second === pending) restoreInitialization = null
                        }
                    }
                }
        }
        job.start()
    }

    private suspend fun initializeForRevision(expectedRevision: Long? = null): Result<Unit> =
        identityChange(cancelOnWipe = true) { initializeForRevisionAdmitted(expectedRevision) }

    private suspend fun initializeForRevisionAdmitted(expectedRevision: Long?): Unit = withContext(ioDispatcher) {
        val (restored, revision) = initializeMutex.withLock {
            if (expectedRevision != null && expectedRevision != storedIdentityRevision.get()) return@withContext
            val restored = if (expectedRevision != null && _publicKey.value != null) true else initializeSession()
            restored to storedIdentityRevision.get()
        }
        if (revision != storedIdentityRevision.get()) return@withContext
        if (restored) loadIdentityData()
        if (revision != storedIdentityRevision.get()) return@withContext
        checkAdoptedSource().getOrThrow()
    }

    suspend fun restoreSessionIfNeeded(): Boolean =
        restoreUnlessRefused { restoreSessionIfNeededAdmitted() }

    private suspend fun restoreSessionIfNeededAdmitted(): Boolean = withContext(ioDispatcher) {
        awaitInitialization()
        val restored = restoreSession()
        if (restored) {
            loadIdentityData()
        } else {
            currentSignIn()?.takeIf { _profile.value == null }?.let { signIn ->
                scope.launch {
                    if (!settingsStore.isPubkyProfileSetupPending.first()) loadProfile(signIn, onlyIfMissing = true)
                }
            }
        }
        restored
    }

    // A wipe cancels the restores under way, so one that then fails runs them again.
    private suspend fun resumeInterruptedRestore() {
        identityChange(cancelOnWipe = true) {
            if (!restoreSessionIfNeededAdmitted() && _publicKey.value != null) loadIdentityData()
            checkAdoptedSource().getOrThrow()
        }
    }

    // A restore that a wipe refuses or cancels, or an unfinished reset holds off, restored nothing.
    private suspend fun restoreUnlessRefused(restore: suspend () -> Boolean): Boolean = try {
        identityOperations.transition(cancelOnWipe = true, restore)
    } catch (_: PubkyIdentityBusy) {
        false
    } catch (_: ProfileRemovalPending) {
        false
    }

    /** Retries a temporarily unavailable saved session while the caller remains active. */
    suspend fun retryDeferredSessionRestoration() = withContext(ioDispatcher) {
        deferredRestoreMutex.withLock {
            awaitInitialization()
            repeat(DEFERRED_RESTORE_ATTEMPTS) {
                val generation = initializeMutex.withLock {
                    deferredRestoreGeneration?.takeIf { it == signInGeneration.get() }
                } ?: return@withLock
                delay(DEFERRED_RESTORE_INTERVAL)
                if (restoreSession(expectedGeneration = generation)) {
                    loadIdentityData()
                    return@withLock
                }
            }
        }
    }

    /**
     * Waits for a usable saved identity, sharing any in-flight restore. Later calls can retry failures.
     * Restoration waits for active identity work and runs in the repository scope, so cancelling the caller does not
     * interrupt it. Profile and contact loading are not awaited.
     */
    suspend fun awaitIdentityReady(): PubkyIdentityReadiness = withContext(ioDispatcher) {
        awaitInitialization()
        if (_publicKey.value != null) return@withContext PubkyIdentityReadiness.Ready
        scope.async {
            if (restoreSession()) {
                scope.launch { loadIdentityData() }
            }
        }.await()
        when {
            _publicKey.value != null -> PubkyIdentityReadiness.Ready
            runSuspendCatching { hasIdentity() }.getOrNull() == false -> PubkyIdentityReadiness.Missing
            else -> PubkyIdentityReadiness.Unavailable
        }
    }

    private suspend fun loadIdentityData() {
        val signIn = currentSignIn()
        loadProfile()
        signIn?.let { removeLegacyPaymentEndpointsIfPending(it) }
    }

    // Once per identity after the update from Paykit v0.1, for a wallet that is never signed out or wiped.
    // A store failure leaves the removal owed for the next launch, never failing the identity it runs for.
    private suspend fun removeLegacyPaymentEndpointsIfPending(signIn: PubkySignIn) {
        runSuspendCatching { removeLegacyPaymentEndpointsIfPendingOrThrow(signIn) }
            .onFailure { Logger.warn("Failed to record Paykit v0.1 payment endpoint removal", it, context = TAG) }
    }

    private suspend fun removeLegacyPaymentEndpointsIfPendingOrThrow(signIn: PubkySignIn) {
        val publicKey = signIn.publicKey
        if (pubkyStore.data.first().legacyPaykitEndpointsRemoved.any { PubkyPublicKeyFormat.matches(it, publicKey) }) {
            return
        }
        // An ended sign-in, or a Ring adoption that may still roll back, leaves them for the next launch.
        if (!canRemoveLegacyEndpointsFor(signIn)) return
        val removed = deleteLegacyPaymentEndpoints(publicKey).getOrDefault(false)
        if (!removed) return
        pubkyStore.update {
            if (!canRemoveLegacyEndpointsFor(signIn)) return@update it
            it.copy(legacyPaykitEndpointsRemoved = it.legacyPaykitEndpointsRemoved + publicKey)
        }
    }

    // Drops an earlier sign-in's record too, so the next sign-in as this identity runs the removal again.
    private suspend fun oweLegacyPaymentEndpointsRemoval(publicKey: String) {
        runSuspendCatching {
            pubkyStore.update { data ->
                val removed = data.legacyPaykitEndpointsRemoved
                data.copy(
                    legacyPaykitEndpointsRemoved =
                    removed.filterNot { PubkyPublicKeyFormat.matches(it, publicKey) }.toSet(),
                )
            }
        }.onFailure { Logger.warn("Failed to record an owed Paykit v0.1 endpoint removal", it, context = TAG) }
    }

    // The flag first: a rollback clears the sign-in before it lowers the flag, so a lowered flag means a cleared
    // sign-in is already visible.
    private fun canRemoveLegacyEndpointsFor(signIn: PubkySignIn) = !isAdoptingRingIdentity && isCurrent(signIn)

    /**
     * Deletes the signed-in identity's Paykit v0.1 payment endpoints for a wallet wipe, restoring a deferred session
     * first, also one an unfinished wipe holds off. True once they are gone, false when no identity is signed in or a
     * Ring adoption that may still roll back is under way, so nothing ran.
     */
    suspend fun removeLegacyPaymentEndpoints(): Result<Boolean> {
        awaitInitialization()
        // Only the session: a profile load would write to the homeserver, racing the wipe that called this.
        if (_publicKey.value == null) withContext(ioDispatcher + WipeCleanup()) { restoreSession() }
        val signIn = currentSignIn()?.takeIf { canRemoveLegacyEndpointsFor(it) } ?: return Result.success(false)
        return deleteLegacyPaymentEndpoints(signIn.publicKey)
    }

    // Not waiting for initialization, which runs it after restoring the session.
    private suspend fun deleteLegacyPaymentEndpoints(publicKey: String): Result<Boolean> = withContext(ioDispatcher) {
        runSuspendCatching {
            pubkyService.removeLegacyPaymentEndpoints(publicKey)
            true
        }.onFailure { Logger.warn("Failed to remove Paykit v0.1 payment endpoints", it, context = TAG) }
    }

    private suspend fun restoreSession(expectedGeneration: Long? = null): Boolean =
        restoreUnlessRefused { restoreSessionAdmitted(expectedGeneration) }

    private suspend fun restoreSessionAdmitted(expectedGeneration: Long?): Boolean {
        val version = completedRestoreVersion.get()
        return initializeMutex.withLock {
            if (expectedGeneration != null &&
                (expectedGeneration != signInGeneration.get() || expectedGeneration != deferredRestoreGeneration)
            ) {
                return@withLock false
            }
            if (completedRestoreVersion.get() != version &&
                completedRestoreSignInGeneration == signInGeneration.get()
            ) {
                return@withLock false
            }
            restoreSessionLocked().also {
                completedRestoreSignInGeneration = signInGeneration.get()
                completedRestoreVersion.incrementAndGet()
            }
        }
    }

    private suspend fun restoreSessionLocked(): Boolean {
        if (_publicKey.value != null) return false
        return runSuspendCatching {
            val hasIdentity = hasIdentity()
            _identityRefreshVersion.update { it + 1 }
            hasIdentity && initializeSession(notifyFailure = false)
        }.onFailure { Logger.warn("Failed to retry Pubky session restoration", it, context = TAG) }
            .getOrDefault(false)
    }

    private suspend fun initializeSession(notifyFailure: Boolean = true): Boolean {
        _isRestoringSession.update { true }
        try {
            val savedSession = runSuspendCatching { keychain.loadString(Keychain.Key.PAYKIT_SESSION.name) }
            val importedSession = runSuspendCatching {
                ensureServiceInitialized(savedSession.getOrNull())
            }.onFailure {
                Logger.error("Failed to initialize Pubky", it, context = TAG)
                deferredRestoreGeneration = signInGeneration.get().takeIf { _ -> it.isPubkyTemporarilyUnavailable() }
                if (notifyFailure && it.isPubkyIdentityError() && hasSavedSession()) {
                    _sessionRestorationFailed.update { true }
                }
            }.getOrElse { return false }

            if (notifyFailure) _sessionRestorationFailed.update { false }
            val result = runSuspendCatching {
                val savedSessionSecret = savedSession.getOrThrow()
                val storedSecretKeyHex = keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)

                resolveSessionInitialization(
                    savedSessionSecret = savedSessionSecret,
                    storedSecretKeyHex = storedSecretKeyHex,
                    importedSession = importedSession,
                )
            }.onFailure {
                Logger.error("Failed to initialize Pubky session", it, context = TAG)
            }.getOrElse { it.toFailedInitResult() }

            when (result) {
                is InitResult.NoSession -> {
                    clearAuthenticatedState()
                    Logger.debug("Found no saved Pubky session", context = TAG)
                }
                is InitResult.Restored -> {
                    _sessionRestorationFailed.update { false }
                    continueSignIn(result.publicKey)
                    Logger.info("Restored Pubky session for '${redacted(result.publicKey)}'", context = TAG)
                }
                InitResult.RestorationFailed, InitResult.RestorationDeferred -> {
                    clearAuthenticatedState(
                        clearCachedProfile = false,
                        clearRestorationFailure = notifyFailure,
                        preserveStoredIdentity = true,
                    )
                    if (notifyFailure) _sessionRestorationFailed.update { result == InitResult.RestorationFailed }
                }
            }
            deferredRestoreGeneration = signInGeneration.get().takeIf { result == InitResult.RestorationDeferred }
            initializationReady.complete(Unit)
            return result is InitResult.Restored
        } finally {
            _isRestoringSession.update { false }
        }
    }

    private suspend fun hasSavedSession(): Boolean = runSuspendCatching {
        keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)
    }.getOrNull()?.isNotBlank() == true

    private suspend fun ensureServiceInitialized(savedSessionSecret: String? = null): Result<String>? =
        withContext(ioDispatcher) {
            serviceInitializeMutex.withLock {
                if (isServiceInitialized) return@withLock null
                // The native call is not interruptible, so record it even when a wipe cancels the restore.
                withContext(NonCancellable) {
                    val importedSession = if (savedSessionSecret.isNullOrEmpty()) {
                        pubkyService.initialize()
                        null
                    } else {
                        pubkyService.initializeAndImportSession(savedSessionSecret)
                    }
                    isServiceInitialized = true
                    importedSession
                }.also { currentCoroutineContext().ensureActive() }
            }
        }

    private suspend fun resolveSessionInitialization(
        savedSessionSecret: String?,
        storedSecretKeyHex: String?,
        importedSession: Result<String>?,
    ): InitResult = withContext(ioDispatcher) {
        if (!savedSessionSecret.isNullOrEmpty()) {
            runSuspendCatching {
                val publicKey = if (importedSession != null) {
                    importedSession.getOrThrow()
                } else {
                    pubkyService.importSession(savedSessionSecret)
                }
                InitResult.Restored(publicKey.ensurePubkyPrefix())
            }.getOrElse {
                if (it.isPubkyTemporarilyUnavailable()) {
                    Logger.warn("Deferred session restoration, keeping saved session", it, context = TAG)
                    return@getOrElse InitResult.RestorationDeferred
                }
                Logger.warn("Failed to restore Pubky session, attempting re-sign-in", it, context = TAG)
                resolveSignedInSession(savedSessionSecret, storedSecretKeyHex ?: adoptedSecretKeyHex())
            }
        } else {
            resolveSignedInSession(savedSessionSecret, storedSecretKeyHex)
        }
    }

    private suspend fun resolveSignedInSession(
        savedSessionSecret: String?,
        storedSecretKeyHex: String?,
    ): InitResult = withContext(ioDispatcher) {
        if (storedSecretKeyHex.isNullOrEmpty()) {
            if (!savedSessionSecret.isNullOrEmpty()) {
                Logger.warn("Skipped re-sign-in recovery, keeping saved session", context = TAG)
                InitResult.RestorationFailed
            } else {
                InitResult.NoSession
            }
        } else {
            runSuspendCatching {
                pubkyService.signIn(storedSecretKeyHex)
                notifyBackupStateChanged()
                val publicKey = pubkyService.publicKeyFromSecret(storedSecretKeyHex).ensurePubkyPrefix()
                Logger.info("Re-signed in and restored session for '${redacted(publicKey)}'", context = TAG)
                InitResult.Restored(publicKey)
            }.getOrElse {
                Logger.error("Failed re-sign-in recovery", it, context = TAG)
                it.toFailedInitResult()
            }
        }
    }

    private fun Throwable.toFailedInitResult(): InitResult =
        if (isPubkyTemporarilyUnavailable()) InitResult.RestorationDeferred else InitResult.RestorationFailed

    fun clearSessionRestorationFailed() {
        _sessionRestorationFailed.update { false }
    }

    // endregion

    // region Shared pubky

    suspend fun ringIdentities(): Result<ImmutableList<String>> = sharedPubkyClient.listRingIdentities()

    fun clearAdoptedSourceLost() {
        _adoptedSourceLost.update { false }
    }

    suspend fun checkAdoptedSource(): Result<Unit> = withContext(ioDispatcher) {
        identityChange {
            if (initializationReady.isCompleted) checkAdoptedSourcePresent()
        }.onFailure { Logger.warn("Failed to check adopted ring identity", it, context = TAG) }
    }

    private suspend fun checkAdoptedSourcePresent() {
        if (!adoptedSourceCheckMutex.tryLock()) return
        try {
            val reference = keychain.loadString(Keychain.Key.SHARED_PUBKY_SOURCE.name) ?: return
            val ringPubkys = sharedPubkyClient.listRingIdentities().getOrElse {
                Logger.warn("Failed to list ring identities", it, context = TAG)
                return
            }
            if (ringPubkys.any { "${SharedPubkyContract.RING_SOURCE_PREFIX}$it" == reference }) return

            initializeMutex.withLock {
                val currentReference = keychain.loadString(Keychain.Key.SHARED_PUBKY_SOURCE.name)
                if (currentReference != reference) return@withLock

                Logger.warn("Adopted ring identity '${redacted(reference)}' is gone, clearing session", context = TAG)
                tearingDown {
                    runSuspendCatching { pubkyService.clearSessionAccess() }
                        .onFailure { Logger.warn("Failed to clear adopted session access", it, context = TAG) }
                    clearLocalState()
                }
                _adoptedSourceLost.update { true }
            }
        } finally {
            adoptedSourceCheckMutex.unlock()
        }
    }

    /**
     * Adopts the Ring identity [pubky]. [knownProfile] is read once sign-in completes, and a profile it returns that
     * matches the signed-in key is used instead of resolving the profile again; it must return only a profile that was
     * found, never the result of a failed or empty lookup. Like iOS, it needs no identity in the app: one that is
     * signed in or saved signs out first. An adoption that fails or stops leaves the app signed out.
     */
    suspend fun adoptRingIdentity(
        pubky: String,
        knownProfile: () -> PubkyProfile? = { null },
    ): Result<Boolean> = withContext(ioDispatcher) {
        identityChange {
            // One lock from the checks through the profile load, so nothing else runs between them, and a failure
            // clears what the adoption left before anything else reads it.
            val (hasProfile, signIn) = withInitializedLock { adoptLocked(pubky, knownProfile) }
            // A later restore finds the identity signed in and loads nothing, so the removal runs once adopted.
            removeLegacyPaymentEndpointsIfPending(signIn)
            hasProfile
        }
    }

    private suspend fun adoptLocked(pubky: String, knownProfile: () -> PubkyProfile?): Pair<Boolean, PubkySignIn> {
        ensureServiceInitialized()
        check(!hasIdentity()) { "Sign out before adopting a Pubky Ring identity" }
        val secretKeyHex = sharedPubkyClient.ringCredential(pubky).getOrThrow()
        val rawPublicKey = pubkyService.publicKeyFromSecret(secretKeyHex)
        require(PubkyPublicKeyFormat.matches(rawPublicKey, pubky)) {
            "Ring credential does not match '${redacted(pubky)}'"
        }
        var completed = false
        isAdoptingRingIdentity = true
        try {
            keychain.upsertString(
                Keychain.Key.SHARED_PUBKY_SOURCE.name,
                "${SharedPubkyContract.RING_SOURCE_PREFIX}$pubky",
            )
            storedIdentityRevision.incrementAndGet()
            signInOrSignUpAdoptedIdentity(secretKeyHex, rawPublicKey)

            val publicKey = rawPublicKey.ensurePubkyPrefix()
            clearProfileIfIdentityChanged(publicKey)
            // Held from before the sign-in starts through the profile it installs, so no other load runs before the
            // adoption's own, outside its no-refresh rule.
            val (signIn, handoffProfile) = loadProfileMutex.withLock {
                startSignIn(publicKey)
                notifyBackupStateChanged()
                Logger.info("Adopted ring identity for '${redacted(rawPublicKey)}'", context = TAG)
                val signIn = checkNotNull(currentSignIn())
                val handoffProfile = knownProfile()
                    ?.takeIf { PubkyPublicKeyFormat.matches(it.publicKey, publicKey) }
                    ?.copy(publicKey = publicKey)
                if (handoffProfile == null) {
                    val noRefresh = NoSessionRefresh()
                    withContext(noRefresh) { loadProfileLocked(signIn, completedProfileLoadVersion.get()) }
                    check(!noRefresh.isRefused) { "Adopted Pubky session was refused" }
                } else {
                    setProfile(handoffProfile)
                    runSuspendCatching { cacheMetadata(handoffProfile) }
                        .onFailure { Logger.warn("Failed to cache adopted profile", it, context = TAG) }
                }
                signIn to handoffProfile
            }
            check(isCurrent(signIn)) { "Adopted Pubky identity changed before setup completed" }
            val hasProfile = handoffProfile != null || _profile.value?.publicKey == publicKey
            runSuspendCatching { settingsStore.setPubkyProfileSetupPending(!hasProfile) }
                .onFailure { Logger.warn("Failed to save pending profile setup", it, context = TAG) }
            completed = true
            return hasProfile to signIn
        } finally {
            try {
                if (!completed) abandonAdoption()
            } finally {
                isAdoptingRingIdentity = false
            }
        }
    }

    private suspend fun abandonAdoption() = withContext(NonCancellable + ioDispatcher) {
        // Nothing was signed in before the adoption, so all it left is its own and goes, in one teardown.
        tearingDown {
            if (hasSavedSession()) {
                discardAbandonedSession()
            } else {
                runSuspendCatching { pubkyService.clearSessionAccess() }
                    .onFailure { Logger.warn("Failed to forget abandoned Pubky session access", it, context = TAG) }
            }
            clearLocalState()
        }
    }

    private suspend fun signInOrSignUpAdoptedIdentity(secretKeyHex: String, publicKey: String) {
        val previousSession = keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)
        var completed = false
        try {
            runSuspendCatching { pubkyService.signIn(secretKeyHex) }.getOrElse {
                val hasIdentityRecord = runSuspendCatching { pubkyService.hasIdentityRecord(publicKey) }
                    .onFailure { Logger.warn("Failed to check ring identity record", it, context = TAG) }
                    .getOrNull()
                if (hasIdentityRecord != false || hasNewSession(previousSession)) throw it
                Logger.warn("Signing up ring identity without a published record", it, context = TAG)
                val homegate = fetchHomegateSignupCode()
                pubkyService.signUp(secretKeyHex, homegate.homeserverPubky, homegate.signupCode)
            }
            completed = true
        } finally {
            if (!completed) {
                withContext(NonCancellable + ioDispatcher) {
                    if (hasNewSession(previousSession)) discardAbandonedSession()
                }
            }
        }
    }

    private suspend fun hasNewSession(previousSession: String?): Boolean = runSuspendCatching {
        val currentSession = keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)
        currentSession != null && currentSession != previousSession
    }.onFailure {
        Logger.warn("Failed to identify incomplete adopted Pubky session", it, context = TAG)
    }.getOrDefault(false)

    private suspend fun clearProfileIfIdentityChanged(publicKey: String) {
        if (_publicKey.value == publicKey) return
        clearPubkyImageDiskCache()
        setProfile(null)
    }

    // endregion

    // region Sign-in state

    suspend fun currentPublicKey(): Result<String?> = withContext(ioDispatcher) {
        runSuspendCatching {
            pubkyService.currentPublicKey()?.ensurePubkyPrefix()
        }
    }

    /** The current sign-in, for work that must stop once it ends, or null when no identity is signed in. */
    fun currentSignIn(): PubkySignIn? = _signIn.value

    /** Whether [signIn] has not ended: its identity has not signed out and no other sign-in has started since. */
    fun isCurrent(signIn: PubkySignIn): Boolean = _signIn.value == signIn

    /** Captures the stored identity across session restoration and expires when that identity is replaced. */
    internal fun storedIdentityGuard(): () -> Boolean {
        val revision = storedIdentityRevision.get()
        return { storedIdentityRevision.get() == revision }
    }

    internal suspend fun savedIdentityGuard(): (() -> Boolean)? {
        val isCurrent = storedIdentityGuard()
        return withContext(ioDispatcher) {
            if (!runSuspendCatching { hasIdentity() }.getOrDefault(false) || !isCurrent()) {
                return@withContext null
            }
            isCurrent
        }
    }

    // endregion

    // region Profile loading

    suspend fun loadProfile() {
        val signIn = currentSignIn() ?: return loadReadOnlyProfile()
        loadProfile(signIn)
    }

    private suspend fun loadProfile(signIn: PubkySignIn, onlyIfMissing: Boolean = false) {
        val version = completedProfileLoadVersion.get()
        loadProfileMutex.withLock {
            if (!onlyIfMissing || _profile.value == null) loadProfileLocked(signIn, version)
        }
    }

    private suspend fun loadProfileLocked(signIn: PubkySignIn, version: Long) {
        if (!isCurrent(signIn)) return
        val writeGeneration = profileWriteGeneration.get()
        if (completedProfileLoadVersion.get() != version && completedProfileSignInGeneration == signIn.generation &&
            completedProfileWriteGeneration == writeGeneration
        ) {
            return
        }
        val isCurrentLoad = { isCurrent(signIn) && profileWriteGeneration.get() == writeGeneration }

        _isLoadingProfile.update { true }
        try {
            runSuspendCatching {
                withContext(ioDispatcher) {
                    loadOwnProfile(signIn) ?: throw PubkyProfileNotFoundError()
                }
            }.onSuccess { loaded ->
                val installed = synchronized(profileStateLock) {
                    if (!isCurrentLoad()) return@synchronized false
                    ownProfileRevision = loaded.revision
                    tagsReadEpoch.incrementAndGet()
                    tagsUnavailable = loaded.tagsUnread
                    _profile.value = loaded.profile
                    true
                }
                if (!installed) {
                    Logger.debug("Skipped stale profile load for '${redacted(signIn.publicKey)}'", context = TAG)
                    return@onSuccess
                }
                invalidateReadOnlyProfile()
                cacheMetadata(loaded.profile, isCurrentLoad)
            }.onFailure {
                Logger.error("Failed to load profile", it, context = TAG)
                // A profile deleted on pubky.app is set up again rather than left unreachable.
                if (it is PubkyProfileNotFoundError) {
                    val cleared = synchronized(profileStateLock) {
                        if (!isCurrentLoad()) return@synchronized false
                        ownProfileRevision = null
                        tagsUnavailable = false
                        tagsReadEpoch.incrementAndGet()
                        _profile.value = null
                        true
                    }
                    if (cleared) {
                        settingsStore.setPubkyProfileSetupPending(true)
                        // A sign-out or wipe that began meanwhile may have cleared it before this write landed.
                        if (currentSignIn() == null) settingsStore.setPubkyProfileSetupPending(false)
                    }
                }
            }
            completedProfileSignInGeneration = signIn.generation
            completedProfileWriteGeneration = writeGeneration
            completedProfileLoadVersion.incrementAndGet()
        } finally {
            _isLoadingProfile.update { false }
        }
    }

    private suspend fun loadReadOnlyProfile() = withContext(ioDispatcher) {
        awaitInitialization()
        val generation = readOnlyProfileGeneration.get()
        loadProfileMutex.withLock {
            val isCurrentLoad = { readOnlyProfileGeneration.get() == generation && _publicKey.value == null }
            if (!isCurrentLoad()) return@withLock
            _isLoadingProfile.update { true }
            try {
                runSuspendCatching {
                    val secret = keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)
                        ?: adoptedSecretKeyHex() ?: return@runSuspendCatching null
                    val owner = pubkyService.publicKeyFromSecret(secret).ensurePubkyPrefix()
                    pubkyService.fetchPubkyProfileWithRevision(owner)
                        ?.let { PubkyProfile.fromPubkyProfile(owner, it.profile) }
                }.onSuccess { loaded ->
                    synchronized(readOnlyProfileLock) {
                        if (isCurrentLoad()) _readOnlyProfile.update { loaded }
                    }
                }.onFailure {
                    Logger.warn("Failed to load saved identity's public profile", it, context = TAG)
                }
            } finally {
                _isLoadingProfile.update { false }
            }
        }
    }

    suspend fun fetchRemoteProfile(publicKey: String): Result<PubkyProfile?> = runSuspendCatching {
        withContext(ioDispatcher) {
            val prefixedKey = publicKey.ensurePubkyPrefix()
            val copyRead = runSuspendCatching { pubkyService.fetchBitkitProfileCopy(prefixedKey) }
                .onFailure { Logger.warn("Failed to read Bitkit profile copy", it, context = TAG) }
            val copyData = copyRead.getOrNull()
            // Cleared before the read, so a failed lookup never leaves an earlier visit's base to save against.
            restoreBase = null
            val snapshot = readRetryingOnce(prefixedKey) { pubkyService.fetchPubkyProfileWithRevision(prefixedKey) }
            if (snapshot == null) {
                copyRead.getOrThrow()
                return@withContext copyData?.toPubkyProfile(prefixedKey)?.also {
                    restoreBase = RestoreBase(prefixedKey, it, revision = null)
                }
            }
            PubkyProfile.fromPubkyProfile(prefixedKey, snapshot.profile).copy(tags = copyData?.tags.orEmpty()).also {
                restoreBase = RestoreBase(prefixedKey, it, snapshot.revision, tagsUnread = copyRead.isFailure)
            }
        }
    }

    /**
     * Resolves [publicKey]'s profile once, without retrying, for display only: the pubky.app one, or Bitkit's copy for
     * an identity that never published one there. A null or failed result is not proof that the profile does not exist.
     */
    suspend fun fetchDisplayProfile(publicKey: String): Result<PubkyProfile?> = runSuspendCatching {
        withContext(ioDispatcher) {
            val prefixedKey = publicKey.ensurePubkyPrefix()
            pubkyService.fetchPubkyProfileWithRevision(prefixedKey)
                ?.let { PubkyProfile.fromPubkyProfile(prefixedKey, it.profile) }
                ?: pubkyService.fetchBitkitProfileCopy(prefixedKey)?.toPubkyProfile(prefixedKey)
        }
    }.onFailure { Logger.warn("Failed to fetch display profile '${redacted(publicKey)}'", it, context = TAG) }

    // endregion

    // region Profile creation & editing

    suspend fun deriveKeys(): Result<Pair<String, String>> = runSuspendCatching {
        withContext(ioDispatcher) {
            val secretKeyHex = deriveLocalSecretKeyFromWalletSeed()
            val rawKey = pubkyService.publicKeyFromSecret(secretKeyHex)
            val publicKeyZ32 = rawKey.ensurePubkyPrefix()
            Pair(publicKeyZ32, secretKeyHex)
        }
    }

    private suspend fun fetchHomegateSignupCode(): HomegateResponse =
        httpClient.post("${Env.homegateUrl}/ip_verification").body()

    suspend fun createIdentity(
        name: String,
        bio: String,
        links: List<PubkyProfileLink>,
        tags: List<String>,
        avatarBytes: ByteArray?,
    ): Result<Unit> = identityChange { createIdentityAdmitted(name, bio, links, tags, avatarBytes).getOrThrow() }

    private suspend fun createIdentityAdmitted(
        name: String,
        bio: String,
        links: List<PubkyProfileLink>,
        tags: List<String>,
        avatarBytes: ByteArray?,
    ): Result<Unit> {
        val result = withInitializedLock {
            if (settingsStore.isPubkyProfileSetupPending.first() && _publicKey.value != null) {
                return@withInitializedLock runSuspendCatching {
                    withContext(ioDispatcher) {
                        val publicKey = requireNotNull(_publicKey.value) { "No active Pubky session" }
                        val saved = publishIdentityProfile(publicKey, name, bio, links, tags, avatarBytes)
                        finishIdentityCreation(publicKey, saved) to saved.tagError
                    }
                }
            }

            var shouldRevokeSessionOnFailure = false
            try {
                val creationResult = runSuspendCatching {
                    withContext(ioDispatcher) {
                        settingsStore.setPubkyProfileSetupPending(false)
                        val publicKeyZ32 = _publicKey.value
                            ?: createLocalIdentitySession { shouldRevokeSessionOnFailure = true }

                        val saved = publishIdentityProfile(publicKeyZ32, name, bio, links, tags, avatarBytes)
                        shouldRevokeSessionOnFailure = false
                        finishIdentityCreation(publicKeyZ32, saved) to saved.tagError
                    }
                }
                if (creationResult.isFailure) revokeIncompleteIdentitySessionIfNeeded(shouldRevokeSessionOnFailure)
                creationResult
            } catch (error: CancellationException) {
                revokeIncompleteIdentitySessionIfNeeded(shouldRevokeSessionOnFailure)
                throw error
            }
        }

        val (signIn, tagError) = result.getOrElse { return Result.failure(it) }
        // A later restore finds the identity signed in and loads nothing, so the removal runs here.
        removeLegacyPaymentEndpointsIfPending(signIn)
        return tagError?.let { Result.failure(it) } ?: Result.success(Unit)
    }

    private suspend fun createLocalIdentitySession(markSessionCreated: () -> Unit): String {
        keychain.delete(Keychain.Key.SHARED_PUBKY_SOURCE.name)
        val storedSecretKeyHex = keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)
        if (!storedSecretKeyHex.isNullOrEmpty()) {
            pubkyService.signIn(storedSecretKeyHex)
            return pubkyService.publicKeyFromSecret(storedSecretKeyHex).ensurePubkyPrefix()
        }

        val (publicKey, secretKeyHex) = deriveKeys().getOrThrow()
        val signupDetails: Pair<String, String?> = Env.e2eHomeserverPubky?.let { it to null }
            ?: fetchHomegateSignupCode().let { it.homeserverPubky to it.signupCode }

        markSessionCreated()
        runSuspendCatching {
            pubkyService.signUp(secretKeyHex, signupDetails.first, signupDetails.second)
        }.getOrElse {
            // The sign-up was tried again already, and a sign-in needs the same connection.
            if (it.isPubkyConnectionFailure()) throw it
            Logger.warn("Retrying sign in after sign up failed", it, context = TAG)
            pubkyService.signIn(secretKeyHex)
        }
        return publicKey
    }

    private suspend fun publishIdentityProfile(
        publicKey: String,
        name: String,
        bio: String,
        links: List<PubkyProfileLink>,
        tags: List<String>,
        avatarBytes: ByteArray?,
    ): SavedProfile {
        // A restore saves against the pubky.app profile its form was filled from; without one it creates the profile.
        val restore = restoreBase?.takeIf { it.publicKey == publicKey }
        val imageUrl = avatarBytes?.let { uploadAvatar(it, publicKey).getOrNull() } ?: restore?.profile?.imageUrl
        val base = restore?.profile?.takeIf { restore.revision != null }
        val saved = runSuspendCatching {
            writeProfile(
                publicKey = publicKey,
                name = name,
                bio = bio,
                links = links,
                tags = tags,
                imageUrl = imageUrl,
                base = base,
                expectedRevision = restore?.revision,
                tagsUnread = restore?.tagsUnread == true,
            )
        }.getOrElse {
            if (!it.isPubkyConcurrentUpdate()) throw it
            throw PubkyProfileChangedError(it)
        }
        restoreBase = null
        return saved
    }

    private suspend fun finishIdentityCreation(publicKey: String, saved: SavedProfile): PubkySignIn {
        val createdProfile = saved.profile
        startSignIn(publicKey)
        installSavedProfile(saved)
        cacheMetadata(createdProfile)
        settingsStore.setPubkyProfileSetupPending(false)
        notifyBackupStateChanged()
        Logger.info("Created identity for '${redacted(publicKey)}'", context = TAG)
        return checkNotNull(currentSignIn())
    }

    private suspend fun revokeIncompleteIdentitySessionIfNeeded(shouldRevokeSession: Boolean) {
        if (!shouldRevokeSession) return
        discardAbandonedSession()
    }

    // Whole, inside NonCancellable: a cancelled sign-up discards its session all the same.
    private suspend fun discardAbandonedSession(): Boolean = withContext(NonCancellable + ioDispatcher) {
        tearingDown {
            val revocationError = runSuspendCatching { pubkyService.signOut() }.exceptionOrNull()
                ?: return@tearingDown false

            Logger.warn("Failed to revoke abandoned Pubky session", revocationError, context = TAG)
            runSuspendCatching { pubkyService.clearSessionAccess() }.onFailure {
                Logger.warn("Failed to forget abandoned Pubky session access", it, context = TAG)
                clearLocalState()
            }.isFailure
        }
    }

    suspend fun uploadAvatar(imageBytes: ByteArray, publicKey: String? = null): Result<String> = identityChange {
        withContext(ioDispatcher) {
            requireNotNull(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)) {
                "No session available"
            }
            val identity = requireNotNull(publicKey ?: _publicKey.value) { "No public key available" }
            val compressed = compressAvatar(imageBytes)
            withPubkyAppScope { pubkyService.uploadPubkyAppAvatar(compressed, "image/jpeg", identity) }
        }
    }

    /** The profile and pubky.app revision an edit starts from; its save is checked against that revision. */
    fun profileEditBase() = synchronized(profileStateLock) {
        ProfileEditBase(_profile.value, ownProfileRevision, tagsUnavailable)
    }

    suspend fun saveProfile(
        name: String,
        bio: String,
        links: List<PubkyProfileLink>,
        tags: List<String>,
        imageUrl: String?,
    ): Result<Unit> = saveProfile(name, bio, links, tags, imageUrl, profileEditBase())

    suspend fun saveProfile(
        name: String,
        bio: String,
        links: List<PubkyProfileLink>,
        tags: List<String>,
        imageUrl: String?,
        editBase: ProfileEditBase,
    ): Result<Unit> = identityChange {
        withContext(ioDispatcher) {
            requireNotNull(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)) {
                "No session available"
            }
            val signIn = requireNotNull(currentSignIn()) { "No public key available" }
            val pk = signIn.publicKey
            val saved = runSuspendCatching {
                writeProfile(
                    pk,
                    name,
                    bio,
                    links,
                    tags,
                    imageUrl,
                    base = editBase.profile.takeIf { editBase.revision != null },
                    expectedRevision = editBase.revision,
                    tagsUnread = editBase.tagsUnread,
                )
            }.getOrElse {
                if (!it.isPubkyConcurrentUpdate()) throw it
                ownProfileRevision = null
                scope.launch { loadProfile() }
                throw PubkyProfileChangedError(it)
            }
            // A session change while the save ran leaves the new session's profile alone.
            if (!installSavedProfile(saved, signIn)) return@withContext
            cacheMetadata(saved.profile)
            notifyBackupStateChanged()
            saved.tagError?.let { throw it }
        }
    }

    suspend fun deleteProfileWithSessionRetry(): Result<Unit> = withContext(ioDispatcher) {
        val initialResult = deleteProfile()
        if (initialResult.isSuccess) return@withContext initialResult

        val refreshedSession = refreshSessionIfPossible().getOrDefault(false)
        if (!refreshedSession) return@withContext initialResult

        deleteProfile()
    }

    suspend fun deleteProfile(): Result<Unit> = identityChange {
        withContext(ioDispatcher) {
            requireNotNull(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)) {
                "No session available"
            }
            profileWriteMutex.withLock {
                profileDeletionGeneration.incrementAndGet()
                try {
                    if (!isRingAdoptedIdentity()) deletePubkyAppProfile()
                    _publicKey.value?.let { pubkyService.deleteBitkitProfileCopy(it) }
                } finally {
                    profileDeletionGeneration.incrementAndGet()
                }
            }
            profileWriteGeneration.incrementAndGet()
        }
        signOut().getOrThrow()
    }

    private suspend fun deletePubkyAppProfile() {
        val publicKey = _publicKey.value ?: return
        val known = ownProfileRevision
        val revision = known ?: pubkyService.fetchPubkyProfileWithRevision(publicKey)?.revision ?: return
        runSuspendCatching { withPubkyAppScope { pubkyService.deletePubkyProfile(revision, publicKey) } }.getOrElse {
            if (known == null || !it.isPubkyConcurrentUpdate()) throw it
            val current = pubkyService.fetchPubkyProfileWithRevision(publicKey)?.revision
            if (current != null) withPubkyAppScope { pubkyService.deletePubkyProfile(current, publicKey) }
        }
        ownProfileRevision = null
    }

    private suspend fun writeProfile(
        publicKey: String,
        name: String,
        bio: String,
        links: List<PubkyProfileLink>,
        tags: List<String>,
        imageUrl: String?,
        base: PubkyProfile?,
        expectedRevision: String?,
        tagsUnread: Boolean = false,
    ): SavedProfile {
        profileSaveEpoch.incrementAndGet()
        profileSavesRunning.incrementAndGet()
        try {
            return writeProfileOnce(publicKey, name, bio, links, tags, imageUrl, base, expectedRevision, tagsUnread)
        } finally {
            profileSavesRunning.decrementAndGet()
            profileSaveEpoch.incrementAndGet()
        }
    }

    private suspend fun writeProfileOnce(
        publicKey: String,
        name: String,
        bio: String,
        links: List<PubkyProfileLink>,
        tags: List<String>,
        imageUrl: String?,
        base: PubkyProfile?,
        expectedRevision: String?,
        tagsUnread: Boolean,
    ): SavedProfile {
        val generation = profileDeletionGeneration.get()
        val readEpoch = tagsReadEpoch.get()
        // Unread when the edit began or now: either way the form's tags are not the stored ones.
        val copyUnread = tagsUnread || tagsUnavailable
        // A profile written without a base is fitted to pubky.app's limits, as a move is.
        val fitted = if (base == null) fitted(name, bio, links) else null
        val links = fitted?.links ?: links.map {
            PubkyProfileLink(
                label = it.label.singleLine(),
                url = it.url.toPubkyAppLinkUrl() ?: it.url
            )
        }
        val bio = fitted?.bio ?: bio.singleLine()
        val name = fitted?.name ?: name
        // A Bitkit avatar still on Paykit storage is moved by a later load rather than written to pubky.app as is.
        val paykitAvatar = imageUrl?.takeIf { it.isPaykitStorage() }
        val update = PubkyProfileUpdate(
            name = name.singleLine().takeIf { it != base?.name },
            bio = bio.takeIf { base == null || it != base.bio },
            image = when {
                paykitAvatar != null -> null
                base == null -> imageUrl
                imageUrl == base.imageUrl -> null
                else -> imageUrl.orEmpty()
            },
            links = links.takeIf { base == null || it != base.links }
                ?.map { CorePubkyProfileLink(title = it.label, url = it.url) },
        )
        val snapshot = profileWrite(generation) {
            withPubkyAppScope { pubkyService.publishPubkyProfile(update, expectedRevision, publicKey) }
        }
        ownProfileRevision = snapshot.revision
        val baseTags = base?.tags.orEmpty()
        val stored = storedCopy(publicKey, copyUnread)
        val wasPending = publicKey in pubkyStore.data.first().pubkyAppAvatarPending
        // The form could not show an avatar still to move while the copy was unread, so it stays pending.
        val keepPending = snapshot.profile.image == null && copyUnread && wasPending
        val pendingAvatar = when {
            snapshot.profile.image != null -> null
            paykitAvatar != null -> paykitAvatar
            keepPending -> stored?.image?.takeIf { it.isPaykitStorage() }
            else -> null
        }
        val avatarPending = pendingAvatar != null || keepPending
        pubkyStore.update {
            val keys = it.pubkyAppAvatarPending
            val pending = if (avatarPending) keys + publicKey else keys - publicKey
            it.copy(pubkyAppProfileOwners = it.pubkyAppProfileOwners + publicKey, pubkyAppAvatarPending = pending)
        }
        val keptTags = stored?.let { copy -> copy.tags?.let { it + tags.filterNot { tag -> tag in it } } ?: tags }
        val profile = PubkyProfile.fromPubkyProfile(publicKey, snapshot.profile).let {
            it.copy(tags = keptTags ?: baseTags, imageUrl = pendingAvatar ?: it.imageUrl)
        }
        // Tags live only in Bitkit's profile copy, so a changed tag that it does not take is reported.
        val copyData = profile.toProfileData()
        val copyError = writeProfileCopy(keptTags, baseTags) {
            runSuspendCatching {
                profileWrite(generation) { pubkyService.publishBitkitProfileCopy(copyData, publicKey) }
            }
                .onFailure { Logger.warn("Failed to update Bitkit profile copy", it, context = TAG) }
                .exceptionOrNull()
        }
        val copySaved = keptTags != null && copyError == null
        val saved = if (copySaved) profile else profile.copy(tags = baseTags)
        val wroteTags = copySaved && keptTags != baseTags
        val tagsUnreadAfterSave = unreadTagsAfterCopy(copyUnread, copySaved, stored?.tags != null, wroteTags)
        val tagError = PubkyProfileTagsNotSavedError(
            ProfileEditBase(saved, snapshot.revision, tagsUnread = copyUnread),
            copyError
        ).takeIf { !copySaved && tags != baseTags }
        return SavedProfile(saved, snapshot.revision, tagsUnreadAfterSave, readEpoch.takeUnless { wroteTags }, tagError)
    }

    private fun unreadTagsAfterCopy(
        copyUnread: Boolean,
        copySaved: Boolean,
        readTags: Boolean,
        wroteTags: Boolean,
    ): Boolean? = when {
        !copySaved -> true.takeIf { copyUnread }
        readTags || wroteTags -> false
        else -> null
    }

    private suspend fun writeProfileCopy(
        tags: List<String>?,
        baseTags: List<String>,
        writeCopy: suspend () -> Throwable?,
    ): Throwable? {
        if (tags == null) return null
        return copyWriteOrder.withLock {
            // A copy write left running by an earlier save lands first, so it never overwrites this one.
            pendingCopyWrite?.join()
            if (tags == baseTags) {
                // With no tag change to report, the save does not wait for the copy; a deletion refuses or waits
                // for it. Its outcome leaves the unread flag alone, which a load may have set since.
                pendingCopyWrite = scope.launch { writeCopy() }
                null
            } else {
                writeCopy()
            }
        }
    }

    /**
     * What a save keeps from the Paykit copy after the last load could not read it, as the form then lacked its tags
     * and the avatar still to move: empty when that load read it, null while it still cannot be read.
     */
    private suspend fun storedCopy(publicKey: String, copyUnread: Boolean): StoredCopy? {
        if (!copyUnread) return StoredCopy(tags = null, image = null)
        val data = runSuspendCatching { pubkyService.fetchBitkitProfileCopy(publicKey) }.getOrElse { return null }
        return StoredCopy(tags = data?.tags.orEmpty(), image = data?.image)
    }

    /** [name], [bio] and [links] fitted to pubky.app's limits: one line, cut to length, at most five web links. */
    private fun fitted(name: String, bio: String, links: List<PubkyProfileLink>) = FittedProfile(
        name = name.singleLine().takeCodePoints(PUBKY_APP_NAME_MAX_LENGTH),
        bio = bio.singleLine().takeCodePoints(PUBKY_APP_BIO_MAX_LENGTH),
        links = links
            .mapNotNull { link ->
                val title = link.label.singleLine().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val url = link.url.toPubkyAppLinkUrl()?.takeIf { it.isSocialV1WebUri() } ?: return@mapNotNull null
                PubkyProfileLink(label = title.takeCodePoints(PUBKY_APP_LINK_TITLE_MAX_LENGTH), url = url)
            }
            .take(PUBKY_APP_LINKS_MAX_COUNT),
    )

    private suspend fun loadOwnProfile(signIn: PubkySignIn): LoadedProfile? {
        val publicKey = signIn.publicKey
        val generation = profileDeletionGeneration.get()
        val saveEpoch = profileSaveEpoch.get()
        val paykitRead = runSuspendCatching { pubkyService.fetchBitkitProfileCopy(publicKey) }
            .onFailure { Logger.warn("Failed to read Bitkit profile copy", it, context = TAG) }
        val paykitData = paykitRead.getOrNull()
        val fetched = readRetryingOnce(publicKey) { pubkyService.fetchPubkyProfileWithRevision(publicKey) }
        if (fetched == null) paykitRead.getOrThrow()
        val stored = pubkyStore.data.first()
        val hadPubkyAppProfile = publicKey in stored.pubkyAppProfileOwners
        val migrating = fetched == null && !hadPubkyAppProfile
        var snapshot = fetched ?: paykitData?.takeIf { migrating }?.let { migrateToPubkyApp(signIn, it, generation) }
        // While the move cannot finish, the Bitkit profile is shown and the next save creates the pubky.app profile.
        snapshot ?: return paykitData?.takeIf { migrating }?.let {
            LoadedProfile(it.toPubkyProfile(publicKey), revision = null, tagsUnread = false)
        }
        val pendingAvatar = paykitData?.image?.takeIf { it.isPaykitStorage() }
        var retryingAvatar = fetched != null && publicKey in stored.pubkyAppAvatarPending
        val avatarMoveSettled = fetched?.profile?.image != null || (paykitRead.isSuccess && pendingAvatar == null)
        if (retryingAvatar && avatarMoveSettled) {
            // An avatar set on pubky.app meanwhile wins, and only an avatar on Paykit storage is moved. An unread copy
            // settles nothing, so the move is retried on a later load.
            updateStoreWhile(signIn) { it.copy(pubkyAppAvatarPending = it.pubkyAppAvatarPending - publicKey) }
        }
        if (pendingAvatar == null || avatarMoveSettled) retryingAvatar = false
        if (retryingAvatar) {
            snapshot = moveAvatar(signIn, checkNotNull(pendingAvatar), snapshot, generation) ?: snapshot
        }
        if (!hadPubkyAppProfile) {
            updateStoreWhile(signIn) { it.copy(pubkyAppProfileOwners = it.pubkyAppProfileOwners + publicKey) }
        }
        val avatarPending = pendingAvatar != null && snapshot.profile.image == null && (migrating || retryingAvatar)
        val profile = PubkyProfile.fromPubkyProfile(publicKey, snapshot.profile).let {
            it.copy(tags = paykitData?.tags.orEmpty(), imageUrl = if (avatarPending) pendingAvatar else it.imageUrl)
        }
        if (!avatarPending && paykitData != null && paykitData != profile.toProfileData()) {
            publishPaykitProfileCopy(signIn, profile, generation, saveEpoch)
        }
        return LoadedProfile(profile, snapshot.revision, tagsUnread = paykitRead.isFailure)
    }

    private suspend fun migrateToPubkyApp(
        signIn: PubkySignIn,
        data: PubkyProfileData,
        generation: Long,
    ): PubkyProfileSnapshot? =
        runSuspendCatching {
            val publicKey = signIn.publicKey
            val fitted = fitted(data.name, data.bio, data.links.map { PubkyProfileLink(it.label, it.url) })
            // An avatar already on pubky.app is kept as is; one on Paykit storage is moved below.
            val keptImage = data.image?.takeIf { it.isPubkyAppFile() }
            val update = PubkyProfileUpdate(
                name = fitted.name,
                bio = fitted.bio,
                image = keptImage,
                links = fitted.links.map { CorePubkyProfileLink(title = it.label, url = it.url) },
            )
            val image = data.image?.takeIf { it.isPaykitStorage() }
            // Recorded before the profile is created without it, so an app stopped before the move still retries it.
            // A failed create keeps it too: the create may have landed, and the next load or save handles either case.
            if (image != null) {
                updateStoreWhile(signIn) { it.copy(pubkyAppAvatarPending = it.pubkyAppAvatarPending + publicKey) }
            }
            val snapshot = profileWrite(generation, signIn) {
                withPubkyAppScope { pubkyService.publishPubkyProfile(update, null, publicKey) }
            }
            Logger.info("Moved Bitkit profile to pubky.app", context = TAG)
            image ?: return@runSuspendCatching snapshot
            moveAvatar(signIn, image, snapshot, generation) ?: snapshot
        }.onFailure { Logger.warn("Failed to move Bitkit profile to pubky.app", it, context = TAG) }.getOrNull()

    private suspend fun moveAvatar(
        signIn: PubkySignIn,
        uri: String,
        snapshot: PubkyProfileSnapshot,
        generation: Long,
    ): PubkyProfileSnapshot? = runSuspendCatching {
        val publicKey = signIn.publicKey
        val bytes = pubkyService.fetchFile(uri, PUBKY_IMAGE_MAX_BYTES)
        val contentType = when (uri.substringAfterLast('.').lowercase()) {
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            else -> "image/jpeg"
        }
        profileWrite(generation, signIn) {
            val image = withPubkyAppScope { pubkyService.uploadPubkyAppAvatar(bytes, contentType, publicKey) }
            withPubkyAppScope {
                pubkyService.publishPubkyProfile(
                    PubkyProfileUpdate(null, null, image, null),
                    snapshot.revision,
                    publicKey
                )
            }
        }
    }.onSuccess {
        updateStoreWhile(signIn) { it.copy(pubkyAppAvatarPending = it.pubkyAppAvatarPending - signIn.publicKey) }
    }.onFailure {
        Logger.warn("Failed to move avatar to pubky.app", it, context = TAG)
        updateStoreWhile(signIn) { it.copy(pubkyAppAvatarPending = it.pubkyAppAvatarPending + signIn.publicKey) }
    }.getOrNull()

    private fun String.isPaykitStorage() = "/pub/paykit/" in this

    private fun String.isPubkyAppFile() =
        ("/pub/pubky.app/files/" in this || "/pub/social/v1/files/" in this) &&
            codePointCount(0, length) <= PUBKY_APP_LINK_URL_MAX_LENGTH

    private suspend fun publishPaykitProfileCopy(
        signIn: PubkySignIn,
        profile: PubkyProfile,
        generation: Long,
        saveEpoch: Long,
    ) {
        // After any copy write an earlier save left running, so that older write never lands over this one.
        copyWriteOrder.withLock {
            pendingCopyWrite?.join()
            runSuspendCatching {
                profileWrite(generation, signIn) {
                    // Checked under the write lock, so a save that starts after it writes its copy after this one.
                    if (profileSavesRunning.get() != 0 || profileSaveEpoch.get() != saveEpoch) return@profileWrite
                    pubkyService.publishBitkitProfileCopy(profile.toProfileData(), signIn.publicKey)
                }
            }.onFailure { Logger.warn("Failed to update Bitkit profile copy", it, context = TAG) }
        }
    }

    /** Runs a write of a load or save that started at [generation], refused once a profile deletion began since. */
    private suspend fun <T> profileWrite(
        generation: Long,
        signIn: PubkySignIn? = null,
        block: suspend () -> T,
    ): T = profileWriteMutex.withLock {
        check(profileDeletionGeneration.get() == generation) { "The profile was deleted since this write began" }
        signIn?.let { check(isCurrent(it)) { "The sign-in this write began for has ended" } }
        block()
    }

    private suspend fun updateStoreWhile(signIn: PubkySignIn, transform: (PubkyStoreData) -> PubkyStoreData) {
        // Checked as the store applies the write: a sign-out ends the sign-in before it resets the store.
        pubkyStore.update { if (isCurrent(signIn)) transform(it) else it }
    }

    private suspend fun <T> withPubkyAppScope(block: suspend () -> T): T = runSuspendCatching { block() }.getOrElse {
        if (!it.isPubkyIdentityError()) throw it
        currentCoroutineContext()[NoSessionRefresh]?.let { noRefresh ->
            noRefresh.isRefused = true
            throw it
        }
        if (!refreshForWrite()) throw it
        block()
    }

    private suspend fun refreshForWrite(): Boolean {
        if (currentCoroutineContext()[InitializeLockHeld] != null) return refreshSignedIn()
        // A write holds profile locks that holders of the initialize lock take after it, so it never waits for that
        // lock: held means an identity change or another refresh is under way, and the write fails as without one.
        if (!initializationReady.isCompleted || !initializeMutex.tryLock()) return false
        return try {
            withContext(InitializeLockHeld()) { refreshSignedIn() }
        } finally {
            initializeMutex.unlock()
        }
    }

    // Nobody signed in, as while an identity is being created, gets no refresh: its write fails, and its own cleanup
    // runs.
    private suspend fun refreshSignedIn(): Boolean {
        if (_publicKey.value == null) return false
        return runSuspendCatching { refreshSession() }.getOrDefault(false)
    }

    private fun compressAvatar(imageBytes: ByteArray): ByteArray {
        val original = BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size) ?: return imageBytes
        val scale = min(AVATAR_MAX_SIZE.toFloat() / original.width, AVATAR_MAX_SIZE.toFloat() / original.height)
        val scaled = if (scale < 1f) {
            original.scale(
                (original.width * scale).toInt(),
                (original.height * scale).toInt(),
            )
        } else {
            original
        }
        return ByteArrayOutputStream().use { out ->
            scaled.compress(Bitmap.CompressFormat.JPEG, AVATAR_QUALITY, out)
            out.toByteArray()
        }
    }

    // endregion

    // region Auth approval

    suspend fun hasSecretKey(): Boolean = runSuspendCatching {
        val publicKey = _publicKey.value ?: return@runSuspendCatching false
        managedSecretKeyFor(publicKey) != null
    }.getOrDefault(false)

    suspend fun hasStoredSecretKey(): Boolean = withContext(ioDispatcher) {
        keychain.exists(Keychain.Key.PUBKY_SECRET_KEY.name)
    }

    /** Whether Bitkit stores its own key for the saved identity, read without restoring the session. */
    suspend fun hasLocalSecretKey(): Boolean = withContext(ioDispatcher) {
        keychain.exists(Keychain.Key.PUBKY_SECRET_KEY.name) && !keychain.exists(Keychain.Key.SHARED_PUBKY_SOURCE.name)
    }

    /** Whether the signed-in pubky was adopted from Pubky Ring, so removing it from Bitkit only unlinks it. */
    suspend fun isRingAdoptedIdentity(): Boolean = runSuspendCatching {
        withContext(ioDispatcher) {
            val publicKey = _publicKey.value ?: return@withContext false
            val adoptedPubky = adoptedRingPubky() ?: return@withContext false
            PubkyPublicKeyFormat.matches(adoptedPubky, publicKey)
        }
    }.getOrDefault(false)

    /**
     * The identity of the key Bitkit stores for the saved session, read without restoring the session.
     * Null for a Ring-sourced identity, or without both a saved session and a stored key.
     */
    suspend fun localIdentityPublicKey(): String? = runSuspendCatching {
        withContext(ioDispatcher) {
            if (!hasSavedSession() || !hasLocalSecretKey()) return@withContext null
            val secretKeyHex = keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name) ?: return@withContext null
            pubkyService.publicKeyFromSecret(secretKeyHex).ensurePubkyPrefix()
        }
    }.getOrNull()

    suspend fun hasIdentity(): Boolean = withContext(ioDispatcher) {
        _publicKey.value != null ||
            !keychain.loadString(Keychain.Key.PAYKIT_SESSION.name).isNullOrEmpty() ||
            !keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name).isNullOrEmpty()
    }

    suspend fun parseAuthUrl(authUrl: String): Result<PubkyAuthRequest> = runSuspendCatching {
        withContext(ioDispatcher) {
            validatedExpectedSigner(authUrl)
            if (PubkyAuthRequest.isSignupUrl(authUrl) && !PubkyAuthRequest.isGrantSignupUrl(authUrl)) {
                val request = PubkyAuthRequest.parseSignup(authUrl).getOrThrow()
                pubkyService.validateSignupRequest(
                    authorizationUrl = request.authorizationUrl,
                    homeserverPublicKey = requireNotNull(request.homeserverPublicKey),
                )
                return@withContext request
            }

            val details = pubkyService.parseAuthUrl(authUrl)
            if (PubkyAuthRequest.isGrantSignupUrl(authUrl)) {
                return@withContext PubkyAuthRequest.parseGrantSignup(
                    rawUrl = authUrl,
                    clientId = details.clientId.orEmpty(),
                    relay = details.relay.orEmpty(),
                    capabilities = details.capabilities.orEmpty(),
                    homeserverPublicKey = details.homeserver,
                ).getOrThrow()
            }
            PubkyAuthRequest.parse(
                rawUrl = authUrl,
                clientId = details.clientId.orEmpty(),
                relay = details.relay.orEmpty(),
                capabilities = details.capabilities.orEmpty(),
            ).getOrThrow()
        }
    }

    suspend fun approveSignupAuth(request: PubkyAuthRequest): Result<Unit> = identityChange {
        withInitializedLock {
            withContext(ioDispatcher) {
                require(request.isSignup) { "Not a Pubky signup request" }
                require(request.bitkitClaim == null) { "Pubky signup does not support Bitkit companion claims" }
                if (hasIdentity()) throw PubkyAlreadySignedInError

                val (publicKey, secretKeyHex) = deriveKeys().getOrThrow()
                if (hasIdentity()) throw PubkyAlreadySignedInError

                keychain.delete(Keychain.Key.SHARED_PUBKY_SOURCE.name)
                val registeredSession = pubkyService.registerIdentity(
                    secretKeyHex = secretKeyHex,
                    homeserverZ32 = requireNotNull(request.homeserverPublicKey),
                    signupCode = request.signupToken,
                )
                request.authorizationUrl?.let {
                    if (request.isGrantSignup) {
                        pubkyService.approveAuth(it, request.capabilities, request.clientId, secretKeyHex)
                    } else {
                        pubkyService.approveRingAuth(it, secretKeyHex)
                    }
                }
                var activated = false
                try {
                    pubkyService.activateRegisteredIdentity(registeredSession, secretKeyHex)
                    activated = true
                } finally {
                    if (!activated) {
                        withContext(NonCancellable) {
                            settingsStore.setPubkyProfileSetupPending(false)
                        }
                    }
                }

                startSignIn(publicKey)
                var pendingSaved = false
                try {
                    settingsStore.setPubkyProfileSetupPending(true)
                    pendingSaved = true
                } finally {
                    if (!pendingSaved) {
                        withContext(NonCancellable) {
                            tearingDown {
                                runSuspendCatching { pubkyService.clearSessionAccess() }
                                    .onFailure {
                                        Logger.warn("Failed to roll back Pubky signup session", it, context = TAG)
                                    }
                                clearLocalState()
                            }
                        }
                    }
                }
                notifyBackupStateChanged()
            }
        }
    }

    suspend fun approveAuth(
        authUrl: String,
        expectedCapabilities: String,
        approvedClientId: String,
    ): Result<Unit> = identityChange {
        withContext(ioDispatcher) {
            val secretKeyHex = requireNotNull(activeSecretKeyHex()) {
                "No secret key available — use Ring to manage authorizations"
            }
            requireExpectedSigner(authUrl, secretKeyHex)
            pubkyService.approveAuth(authUrl, expectedCapabilities, approvedClientId, secretKeyHex)
        }
    }

    suspend fun approveAuthWithCompanionClaim(
        authUrl: String,
        approvedClientId: String,
        unsignedPayload: ByteArray,
    ): Result<Unit> = identityChange {
        withContext(ioDispatcher) {
            val claim = PubkyAuthRequest.parseBitkitClaim(
                authUrl,
                PubkyAuthClaim.REQUIRED_CAPABILITIES,
            ).getOrThrow() ?: throw PubkyAuthRequestError.MissingBitkitClaim
            val secretKeyHex = requireNotNull(activeSecretKeyHex()) {
                "No secret key available — use Ring to manage authorizations"
            }
            requireExpectedSigner(authUrl, secretKeyHex)
            pubkyService.approveAuthWithCompanionClaim(
                authUrl = authUrl,
                expectedCapabilities = PubkyAuthClaim.REQUIRED_CAPABILITIES,
                approvedClientId = approvedClientId,
                secretKeyHex = secretKeyHex,
                claim = PubkyAuthCompanionClaim(
                    queryParameter = PubkyAuthClaim.QUERY_PARAMETER,
                    claimType = claim.wireValue,
                    unsignedPayload = unsignedPayload,
                ),
            )
        }
    }

    /** Fails when [authUrl] names a pubky other than the one that would sign it, before anything is prepared. */
    suspend fun checkExpectedSigner(authUrl: String): Result<Unit> = runSuspendCatching {
        withContext(ioDispatcher) {
            val secretKeyHex = requireNotNull(activeSecretKeyHex()) {
                "No secret key available — use Ring to manage authorizations"
            }
            requireExpectedSigner(authUrl, secretKeyHex)
        }
    }

    /**
     * The pubky [authUrl] must be approved with, or null when it names none or any part of the request is invalid,
     * so an unusable link is never reported as meant for another pubky.
     */
    suspend fun validExpectedSigner(authUrl: String): String? = parseAuthUrl(authUrl).getOrNull()?.expectedSigner

    private suspend fun validatedExpectedSigner(authUrl: String): String? {
        val expectedSigner = PubkyAuthRequest.parseExpectedSigner(authUrl).getOrThrow() ?: return null
        runSuspendCatching { pubkyService.validatePublicKey(expectedSigner) }
            .onFailure { throw PubkyAuthRequestError.InvalidUrl(it) }
        return expectedSigner
    }

    private suspend fun requireExpectedSigner(authUrl: String, secretKeyHex: String) {
        val expectedSigner = validatedExpectedSigner(authUrl) ?: return
        val signer = pubkyService.publicKeyFromSecret(secretKeyHex)
        if (!PubkyAuthRequest.isExpectedSigner(expectedSigner, signer)) {
            throw PubkyAuthRequestError.SignerMismatch(expectedSigner)
        }
    }

    // endregion

    // region Wake

    /**
     * The `pk:` identity a wake registration proves besides `ln:`, or null when it proves `ln:` alone: without a
     * profile, or with a session whose key this device does not hold. Fails while a saved identity cannot be read yet,
     * so the caller skips the registration rather than dropping `pk:` and the grants tied to it.
     */
    suspend fun wakeIdentity(): Result<String?> = runSuspendCatching {
        withContext(ioDispatcher) {
            when (awaitIdentityReady()) {
                PubkyIdentityReadiness.Missing -> null
                PubkyIdentityReadiness.Unavailable -> throw PubkyIdentityUnavailableError
                PubkyIdentityReadiness.Ready -> {
                    val publicKey = _publicKey.value ?: throw PubkyIdentityUnavailableError
                    publicKey.takeIf { hasWakeKeyFor(it) }?.let(::pubkyWakeIdentity)
                }
            }
        }
    }

    /** Signs a wake registration [message] for the `pk:` proof of [identity], with its key read just in time. */
    suspend fun signWakeRegistration(identity: String, message: String): Result<String> = runSuspendCatching {
        withContext(ioDispatcher) {
            val publicKey = checkNotNull(_publicKey.value) { "No active Pubky session" }
            check(pubkyWakeIdentity(publicKey) == identity) { "Pubky identity changed since the registration" }
            val secretKeyHex = checkNotNull(wakeSecretKeyFor(publicKey)) { "No key for the Pubky identity" }
            pubkyService.signWakeRegistration(secretKeyHex, message)
        }
    }

    /** Whether this device holds the key of [publicKey], decided without reading a Ring-adopted key from Ring. */
    private suspend fun hasWakeKeyFor(publicKey: String): Boolean {
        val localKey = keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)
        if (!localKey.isNullOrEmpty()) {
            return pubkyService.publicKeyFromSecret(localKey).ensurePubkyPrefix() == publicKey
        }
        val source = keychain.loadString(Keychain.Key.SHARED_PUBKY_SOURCE.name)
        return source == "${SharedPubkyContract.RING_SOURCE_PREFIX}${publicKey.removePrefix(PUBKY_PREFIX)}"
    }

    private suspend fun wakeSecretKeyFor(publicKey: String): String? {
        val localKey = keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)
        if (!localKey.isNullOrEmpty()) {
            return localKey.takeIf { pubkyService.publicKeyFromSecret(it).ensurePubkyPrefix() == publicKey }
        }
        val bareKey = publicKey.removePrefix(PUBKY_PREFIX)
        val source = keychain.loadString(Keychain.Key.SHARED_PUBKY_SOURCE.name)
        if (source != "${SharedPubkyContract.RING_SOURCE_PREFIX}$bareKey") return null
        return sharedPubkyClient.ringCredential(bareKey).getOrThrow()
    }

    // endregion

    // region Backup state

    suspend fun snapshotSessionBackupState(): Result<PubkySessionBackupV1?> = runSuspendCatching {
        withContext(ioDispatcher) {
            if (keychain.exists(Keychain.Key.SHARED_PUBKY_SOURCE.name)) return@withContext null
            if (keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name).isNullOrEmpty()) return@withContext null

            PubkySessionBackupV1(kind = PubkySessionBackupKind.LocalSeed)
        }
    }

    suspend fun snapshotContactProfileOverrides(): Result<Map<String, PubkyProfileData>?> = runSuspendCatching {
        withContext(ioDispatcher) {
            pubkyStore.data.first().contactProfileOverrides.takeUnless { it.isEmpty() }
        }
    }

    suspend fun restoreSessionBackupState(backup: PubkySessionBackupV1?): Result<Unit> = identityChange {
        withContext(ioDispatcher) {
            val signIn = withInitializedLock {
                val started = tearingDown {
                    // A service that can't start still has its session cleared below; only a sign-in needs it.
                    val started = runSuspendCatching { ensureServiceInitialized() }
                    stopPaykitWallet()
                    runSuspendCatching { pubkyService.clearSessionAccess() }
                        .onFailure {
                            Logger.warn(
                                "Failed to forget existing Pubky session before restore",
                                it,
                                context = TAG,
                            )
                        }
                    deleteIdentityKeys()
                    clearAuthenticatedState()
                    notifyBackupStateChanged()
                    started
                }

                if (backup?.kind != PubkySessionBackupKind.LocalSeed) return@withInitializedLock null
                try {
                    started.getOrThrow()
                    // A restore cancelled during its teardown signs nothing in.
                    currentCoroutineContext().ensureActive()
                    restoreLocalSeed()
                    currentSignIn()
                } finally {
                    notifyBackupStateChanged()
                }
            }
            // A later restore finds the identity signed in and loads nothing, so the removal runs here.
            signIn?.let { removeLegacyPaymentEndpointsIfPending(it) }
        }
    }

    // Whole once started, and rolled back whole on any failure: the sign-in saves the key and session, so a failure
    // anywhere leaves neither, and the app signed out.
    private suspend fun restoreLocalSeed() = withContext(NonCancellable) {
        val secretKeyHex = deriveLocalSecretKeyFromWalletSeed()
        runSuspendCatching {
            pubkyService.signIn(secretKeyHex)
            startSignIn(pubkyService.publicKeyFromSecret(secretKeyHex).ensurePubkyPrefix())
        }.onFailure {
            moveSignIn(null, publishesKey = true)
            runSuspendCatching { pubkyService.clearSessionAccess() }
                .onFailure { Logger.warn("Failed to forget restored Pubky session", it, context = TAG) }
            deleteKeys(Keychain.Key.PAYKIT_SESSION, Keychain.Key.PUBKY_SECRET_KEY)
        }.getOrThrow()
    }

    suspend fun restoreContactProfileOverrides(
        overrides: Map<String, PubkyProfileData>?,
    ): Result<Unit> = runSuspendCatching {
        withContext(ioDispatcher) {
            val ownerPublicKey = _publicKey.value
            pubkyStore.update {
                it.copy(
                    ownerPublicKey = ownerPublicKey,
                    contactProfileOverrides = overrides ?: emptyMap(),
                )
            }
            notifyBackupStateChanged()
        }
    }

    /**
     * Signs the stored identity in again; false without a key. Runs under the initialize lock, which every sign-in
     * change and teardown takes, so none runs beside it; work already holding the lock refreshes in place.
     */
    suspend fun refreshSessionIfPossible(): Result<Boolean> = withContext(ioDispatcher) {
        identityChange {
            if (currentCoroutineContext()[InitializeLockHeld] != null) {
                refreshSession()
            } else {
                withInitializedLock { refreshSession() }
            }
        }
    }

    private suspend fun refreshSession(): Boolean {
        val storedSecretKeyHex = activeSecretKeyHex() ?: return false

        pubkyService.signIn(storedSecretKeyHex)
        val publicKey = pubkyService.publicKeyFromSecret(storedSecretKeyHex).ensurePubkyPrefix()

        continueSignIn(publicKey)
        notifyBackupStateChanged()
        return true
    }

    // endregion

    // region Sign out

    /**
     * Ends on this phone whatever the network does: what it doesn't take in time stays undone there. Fails only when
     * the key can't be deleted here: the identity then stays, and another call tries again.
     */
    suspend fun signOut(): Result<Unit> = withContext(NonCancellable + ioDispatcher) {
        identityChange { signOutAdmitted().getOrThrow() }
    }

    private suspend fun signOutAdmitted(): Result<Unit> =
        withInitializedLock {
            val publicKey = _publicKey.value
            runSuspendCatching {
                tearingDown {
                    var isRemovalOwed = publicKey != null
                    withTimeoutOrNull(SIGN_OUT_NETWORK_TIMEOUT) {
                        // Before the session it writes through is revoked. A slow stop finishes by itself.
                        stopPaykitWallet()
                        // A sign-out the user asked for removes the Paykit v0.1 endpoints while the session can; a
                        // rolled back adoption or creation never does, as the identity may still be live on another
                        // device.
                        if (publicKey != null) {
                            isRemovalOwed = !deleteLegacyPaymentEndpoints(publicKey).getOrDefault(false)
                        }
                        signOutRemotely()
                    } ?: Logger.warn("Signed out before the network finished", context = TAG)
                    if (publicKey != null && isRemovalOwed) oweLegacyPaymentEndpointsRemoval(publicKey)
                    // Forgets a session the homeserver didn't revoke, too.
                    val forgotten = runSuspendCatching { pubkyService.clearSessionAccess() }
                    if (forgotten.isFailure && !deleteIdentityKeys()) {
                        clearAuthenticatedState(clearCachedProfile = false, preserveStoredIdentity = true)
                        forgotten.getOrThrow()
                    }
                    clearLocalState(isPaykitWalletStopped = true)
                }
            }
        }

    private suspend fun signOutRemotely() {
        runSuspendCatching { pubkyService.signOut() }
            .onFailure { Logger.error("Failed to revoke Pubky session during sign out", it, context = TAG) }
    }

    suspend fun forgetUnrestoredIdentity(): Result<Boolean> = withContext(NonCancellable + ioDispatcher) {
        identityChange {
            withInitializedLock {
                if (_publicKey.value != null) return@withInitializedLock false
                tearingDown {
                    pubkyService.clearSessionAccess()
                    clearLocalState()
                }
                true
            }
        }.onFailure { Logger.error("Failed to forget unrestored Pubky identity", it, context = TAG) }
    }

    /** For the wallet wipe, which holds the admission. It fails rather than wait on for the lock of a native call. */
    suspend fun wipeLocalState() = identityOperations.transition {
        awaitWipeDrain { awaitInitialization() }
        initializeMutex.withWipeLock {
            tearingDown {
                runSuspendCatching {
                    withContext(ioDispatcher) { pubkyService.clearSessionAccess() }
                }.onFailure {
                    Logger.warn("Failed to forget local Pubky session access", it, context = TAG)
                }
                clearLocalState()
            }
        }
    }

    // endregion

    // region Private helpers

    private fun evictPubkyImages() {
        imageLoader.memoryCache?.let { cache ->
            cache.keys.filter { it.key.startsWith(PUBKY_SCHEME) }.forEach { cache.remove(it) }
        }
        clearPubkyImageDiskCache()
    }

    private fun clearPubkyImageDiskCache() {
        imageCacheEpoch.advance()
        runCatching { imageLoader.diskCache?.clear() }
            .onFailure { Logger.warn("Failed to clear pubky image disk cache", it, context = TAG) }
    }

    private suspend fun <T : Any> readRetryingOnce(publicKey: String, read: suspend () -> T?): T? {
        var lastError: Throwable? = null
        repeat(2) { attempt ->
            val result = runSuspendCatching { read() }
            if (result.isSuccess && (result.getOrNull() != null || attempt == 1)) return result.getOrNull()
            result.exceptionOrNull()?.let { lastError = it }
            if (attempt == 0) {
                Logger.warn("Retrying profile read for '${redacted(publicKey)}'", lastError, context = TAG)
                delay(250)
            }
        }
        lastError?.let { throw it }
        return null
    }

    private suspend fun cacheMetadata(profile: PubkyProfile, isCurrent: () -> Boolean = { true }) {
        pubkyStore.update {
            if (!isCurrent()) return@update it
            it.copy(
                ownerPublicKey = profile.publicKey,
                cachedProfileOwner = profile.publicKey,
                cachedName = profile.name,
                cachedImageUri = profile.imageUrl,
            )
        }
    }

    private suspend fun managedSecretKeyFor(publicKey: String): String? = withContext(ioDispatcher) {
        val bareKey = publicKey.removePrefix(PUBKY_PREFIX)
        val secretKeyHex = keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)
            ?: return@withContext matchingRingSecretKey(bareKey)

        val derivedPublicKey = runSuspendCatching {
            pubkyService.publicKeyFromSecret(secretKeyHex).ensurePubkyPrefix()
        }.onFailure {
            Logger.warn("Ignoring invalid managed secret key for '${redacted(publicKey)}'", it, context = TAG)
        }.getOrNull()

        if (derivedPublicKey == publicKey) {
            return@withContext secretKeyHex
        }

        if (derivedPublicKey != null) {
            Logger.warn("Ignoring stale managed secret key for '${redacted(publicKey)}'", context = TAG)
        }
        // The stale key stays: a key check never deletes, as the key it read may be the next identity's.
        matchingRingSecretKey(bareKey)
    }

    private suspend fun matchingRingSecretKey(bareKey: String): String? = bareKey
        .takeIf {
            keychain.loadString(Keychain.Key.SHARED_PUBKY_SOURCE.name) ==
                "${SharedPubkyContract.RING_SOURCE_PREFIX}$bareKey"
        }
        ?.let { sharedPubkyClient.ringCredential(it).getOrNull() }

    private suspend fun adoptedRingPubky(): String? =
        runSuspendCatching { keychain.loadString(Keychain.Key.SHARED_PUBKY_SOURCE.name) }.getOrNull()
            ?.substringAfter(SharedPubkyContract.RING_SOURCE_PREFIX, "")
            ?.takeIf { it.isNotBlank() }

    private suspend fun adoptedSecretKeyHex(): String? {
        val pubky = adoptedRingPubky() ?: return null
        return sharedPubkyClient.ringCredential(pubky)
            .onFailure { Logger.warn("Failed to read adopted ring credential", it, context = TAG) }
            .getOrNull()
    }

    private suspend fun activeSecretKeyHex(): String? {
        val publicKey = _publicKey.value ?: return keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)
        return managedSecretKeyFor(publicKey)
    }

    private suspend fun deriveLocalSecretKeyFromWalletSeed(): String = withContext(ioDispatcher) {
        val mnemonic = requireNotNull(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)) {
            "BIP39 mnemonic not found in keychain"
        }
        pubkyService.secretKeyFromMnemonic(mnemonic)
    }

    private fun notifyBackupStateChanged() {
        _backupStateVersion.update { it + 1 }
    }

    private fun setProfile(profile: PubkyProfile?) = synchronized(profileStateLock) {
        profileWriteGeneration.incrementAndGet()
        if (profile == null) {
            ownProfileRevision = null
            tagsUnavailable = false
        }
        _profile.value = profile
    }

    private fun installSavedProfile(
        saved: SavedProfile,
        signIn: PubkySignIn? = null,
    ): Boolean = synchronized(profileStateLock) {
        if (signIn != null && !isCurrent(signIn)) return@synchronized false
        ownProfileRevision = saved.revision
        saved.tagsUnread?.let { unread ->
            // A completed copy write has the installed tags. A read alone must respect any newer load.
            val currentRead = saved.tagsReadEpoch == null || tagsReadEpoch.get() == saved.tagsReadEpoch
            if (unread || currentRead) tagsUnavailable = unread
        }
        setProfile(saved.profile)
        true
    }

    private fun startSignIn(publicKey: String, restoringStoredIdentity: Boolean = false) {
        if (!restoringStoredIdentity) storedIdentityRevision.incrementAndGet()
        invalidateReadOnlyProfile(keepingPublicKey = publicKey)
        moveSignIn(publicKey, publishesKey = true)
    }

    // Every sign-in starts and ends here, so [signIn] shows each change of the generation.
    private fun moveSignIn(next: String?, publishesKey: Boolean) {
        // The sign-in first: [currentSignIn] and [isCurrent] read only it, so the one it replaces has ended before
        // anything of the next one shows, even for the same identity.
        val generation = signInGeneration.incrementAndGet()
        _signIn.update { next?.let { PubkySignIn(it, generation) } }
        if (publishesKey) _publicKey.update { next }
    }

    private fun continueSignIn(publicKey: String) {
        // Restoring or refreshing the session already signed in keeps its sign-in, so an edit under way still saves.
        if (_publicKey.value != publicKey) startSignIn(publicKey, restoringStoredIdentity = true)
    }

    private fun invalidateReadOnlyProfile(keepingPublicKey: String? = null) = synchronized(readOnlyProfileLock) {
        readOnlyProfileGeneration.incrementAndGet()
        _readOnlyProfile.update { profile -> profile?.takeIf { it.publicKey == keepingPublicKey } }
    }

    private suspend fun clearAuthenticatedState(
        clearCachedProfile: Boolean = true,
        clearRestorationFailure: Boolean = true,
        preserveStoredIdentity: Boolean = false,
    ) = withContext(ioDispatcher) {
        // First, so work of the ending sign-in stops before the store reset below, and cannot write after it.
        moveSignIn(null, publishesKey = false)
        if (!preserveStoredIdentity) storedIdentityRevision.incrementAndGet()
        if (clearCachedProfile) {
            invalidateReadOnlyProfile()
            evictPubkyImages()
            profileWriteGeneration.incrementAndGet()
            runSuspendCatching { pubkyStore.reset() }
        }
        _publicKey.update { null }
        setProfile(null)
        if (clearRestorationFailure) _sessionRestorationFailed.update { false }
    }

    /** The Paykit wallet runs on the identity's key and session, so it stops before they go or change. */
    private suspend fun stopPaykitWallet() {
        runSuspendCatching { paykitWalletService.signOut() }
            .onFailure { Logger.error("Failed to stop the Paykit wallet", it, context = TAG) }
    }

    private suspend fun clearLocalState(isPaykitWalletStopped: Boolean = false) = withContext(ioDispatcher) {
        tearingDown {
            if (!isPaykitWalletStopped) stopPaykitWallet()
            deleteIdentityKeys()
            runSuspendCatching { settingsStore.setPubkyProfileSetupPending(false) }
                .onFailure { Logger.warn("Failed to clear pending profile setup", it, context = TAG) }
            clearAuthenticatedState()
            notifyBackupStateChanged()
        }
    }

    // Run under the initialize lock, as every sign-in change and refresh is: ends the sign-in and its public key first,
    // so its work stops and no old key shows while anything goes, and runs whole once started, so a cancel never leaves
    // a live session without a sign-in.
    private suspend fun <T> tearingDown(block: suspend () -> T): T = withContext(NonCancellable) {
        moveSignIn(null, publishesKey = true)
        block()
    }

    // A Ring source left after its session would bring the signed-out identity back as lost or read-only.
    private suspend fun deleteIdentityKeys(): Boolean =
        deleteKeys(Keychain.Key.PAYKIT_SESSION, Keychain.Key.PUBKY_SECRET_KEY, Keychain.Key.SHARED_PUBKY_SOURCE)

    private suspend fun deleteKeys(vararg keys: Keychain.Key): Boolean = keys.map { key ->
        runSuspendCatching { keychain.delete(key.name) }
            .onFailure { Logger.warn("Failed to delete '${key.name}'", it, context = TAG) }
            .isSuccess
    }.all { it }

    private fun String.ensurePubkyPrefix(): String =
        if (startsWith(PUBKY_PREFIX)) this else "$PUBKY_PREFIX$this"

    private fun redacted(publicKey: String): String = PubkyPublicKeyFormat.redacted(publicKey)

    // endregion
}
