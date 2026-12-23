package to.bitkit.repositories

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.async.appScope
import to.bitkit.data.sharedpubky.SharedPubkyClient
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.PubkyProfile
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.services.paykit.PaykitRingSignInResult
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.seconds

/**
 * Signs in with an identity Pubky Ring holds. Bitkit manages it with the key Ring shares, unless Ring manages it: then
 * Ring has to approve Bitkit, and until it has, no identity is signed in here.
 */
@Singleton
class RingSignInRepo @Inject constructor(
    private val pubkyRepo: PubkyRepo,
    private val lightningRepo: LightningRepo,
    private val paykitWalletService: PaykitWalletService,
    private val sharedPubkyClient: SharedPubkyClient,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    companion object {
        private const val TAG = "RingSignInRepo"
        private val START_TIMEOUT = 20.seconds
    }

    private val scope = appScope(ioDispatcher, TAG)

    @Volatile
    private var resuming: Job? = null

    // Held while a caller signs in, so a return from Ring goes on only with a sign-in nobody waits for.
    private val signInMutex = Mutex()

    private val _isWaitingForRing = MutableStateFlow(false)

    /** Whether [signIn] or [retryPaykitWallet] opened Ring and waits for its approval. */
    val isWaitingForRing: StateFlow<Boolean> = _isWaitingForRing.asStateFlow()

    /**
     * Signs in with [pubky], as [PubkyRepo.adoptRingIdentity] does, and answers whether it has a profile, or null when
     * the user cancelled in Ring. A caller that stops waiting for Ring leaves the request open: signing in with [pubky]
     * again goes on with it.
     */
    suspend fun signIn(
        pubky: String,
        knownProfile: () -> PubkyProfile? = { null },
    ): Result<Boolean?> = withContext(ioDispatcher) {
        runSuspendCatching {
            signInMutex.withLock {
                resuming?.cancelAndJoin()
                val ringSignIn = paykitWalletService.ringSignIn
                // Once Ring removed Bitkit, only its new approval signs in, never the key it shares.
                if (!ringSignIn.isOpenFor(pubky) && !paykitWalletService.isRemovedByRing(pubky)) {
                    ringSignIn.cancel()
                    val hasProfile = pubkyRepo.adoptRingIdentity(pubky, knownProfile).getOrThrow()
                    if (!leaveToRing()) return@runSuspendCatching hasProfile
                }
                if (askRing(pubky)) adoptApproved(pubky, knownProfile) else null
            }
        }
    }

    /**
     * Opens the wallet of the signed-in Ring identity again, on the user's tap. When Ring manages the identity, it is
     * asked as in [signIn], and the identity stays signed in meanwhile. One that Ring removed Bitkit from signs in
     * again once Ring approved.
     */
    suspend fun retryPaykitWallet(): Result<Unit> = withContext(ioDispatcher) {
        runSuspendCatching {
            val pubky = paykitWalletService.ringPubky() ?: return@runSuspendCatching
            signInMutex.withLock {
                resuming?.cancelAndJoin()
                val isOpen = paykitWalletService.ringSignIn.isOpenFor(pubky)
                val isRingAsked = isOpen || paykitWalletService.isRemovedByRing(pubky) || isManagedByRing()
                if (isRingAsked && askRing(pubky)) openApproved()
            }
        }
    }

    /** Asks Ring as [retryPaykitWallet] does when it removed Bitkit from the signed-in identity, else answers false. */
    suspend fun reconnectRemoved(): Result<Boolean> = withContext(ioDispatcher) {
        runSuspendCatching {
            paykitWalletService.isRemovedByRing().also { if (it) retryPaykitWallet().getOrThrow() }
        }
    }

    /** Opens Ring for the sign-in with [pubky], with the same request while it is open. */
    suspend fun openRing(pubky: String): Result<Unit> = withContext(ioDispatcher) {
        runSuspendCatching {
            val link = pubkyRepo.ringSignInLink(pubky).getOrThrow() ?: return@runSuspendCatching
            sharedPubkyClient.openRing(link).onFailure { paykitWalletService.ringSignIn.cancel() }.getOrThrow()
        }
    }

    /**
     * Goes on with a sign-in left open: now with the one that waited for Ring when Android ended Bitkit, and whenever
     * Ring returns with one its caller had stopped waiting for.
     */
    fun resume() {
        launchGoOn()
        scope.launch { pubkyRepo.ringReturns.collect { launchGoOn() } }
    }

    private fun launchGoOn() {
        if (resuming?.isActive == true || !signInMutex.tryLock()) return
        resuming = scope.launch {
            runSuspendCatching { goOn() }
                .onFailure { Logger.warn("Failed to go on with a Ring sign-in", it, context = TAG) }
        }
        signInMutex.unlock()
    }

    private suspend fun goOn() {
        val ringSignIn = paykitWalletService.ringSignIn
        val pubky = ringSignIn.identity() ?: return
        pubkyRepo.awaitInitialization()
        if (!pubkyRepo.identityExists.filterNotNull().first()) {
            if (awaitApproval()) adoptApproved(pubky)
            return
        }
        // The wallet of the approved identity installs the app.
        if (ringSignIn.isApprovedFor(pubky)) return
        // Another identity signed in meanwhile replaced it. The same one asked Ring in a retry.
        if (!PubkyPublicKeyFormat.matches(paykitWalletService.ringPubky(), pubky)) return ringSignIn.cancel()
        if (awaitApproval()) openApproved()
    }

    // Whole once started, so a caller that stops never leaves an identity signed in that Ring still has to approve.
    private suspend fun leaveToRing(): Boolean = withContext(NonCancellable) {
        val signIn = pubkyRepo.currentSignIn()
        val isRingManaged = isManagedByRing()
        if (isRingManaged && signIn != null) pubkyRepo.abandonRingIdentity(signIn).getOrThrow()
        isRingManaged
    }

    // Opens the wallet to find out. No answer in time, or a wallet that can't open now, counts as no: it opens later.
    private suspend fun isManagedByRing(): Boolean =
        lightningRepo.lightningState.value.nodeLifecycleState.isRunning() &&
            withTimeoutOrNull(START_TIMEOUT) { paykitWalletService.start() } == true

    private suspend fun askRing(pubky: String): Boolean {
        openRing(pubky).getOrThrow()
        _isWaitingForRing.update { true }
        return try {
            awaitApproval()
        } finally {
            _isWaitingForRing.update { false }
        }
    }

    // Waits for Ring's answer: false when the user cancelled there.
    private suspend fun awaitApproval(): Boolean = when (paykitWalletService.ringSignIn.await()) {
        is PaykitRingSignInResult.Approved -> true
        PaykitRingSignInResult.Cancelled -> false
        PaykitRingSignInResult.Refused, PaykitRingSignInResult.TimedOut -> throw RingSignInError()
    }

    // An identity Ring had removed Bitkit from was disconnected until now.
    private suspend fun openApproved() {
        if (pubkyRepo.currentSignIn() == null) pubkyRepo.restoreSessionIfNeeded()
        paykitWalletService.launchStart()
    }

    private suspend fun adoptApproved(pubky: String, knownProfile: () -> PubkyProfile? = { null }): Boolean {
        val hasProfile = pubkyRepo.adoptRingIdentity(pubky, knownProfile).getOrThrow()
        paykitWalletService.launchStart()
        return hasProfile
    }
}

/** Ring didn't approve the sign-in. */
class RingSignInError : AppError()
