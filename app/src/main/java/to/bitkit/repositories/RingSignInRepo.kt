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

    /** Whether [signIn] opened Ring and waits for its approval. */
    val isWaitingForRing: StateFlow<Boolean> = _isWaitingForRing.asStateFlow()

    /**
     * Signs in with [pubky], as [PubkyRepo.adoptRingIdentity] does, and answers whether it has a profile, or null when
     * the user cancelled in Ring or the sign-in ended meanwhile, as in a wipe. A caller that stops waiting for Ring
     * leaves the request open: signing in with [pubky] again goes on with it.
     */
    suspend fun signIn(
        pubky: String,
        knownProfile: () -> PubkyProfile? = { null },
    ): Result<Boolean?> = withContext(ioDispatcher) {
        runSuspendCatching {
            signInMutex.withLock {
                resuming?.cancelAndJoin()
                val ringSignIn = paykitWalletService.ringSignIn
                if (!ringSignIn.isOpenFor(pubky)) {
                    ringSignIn.cancel()
                    val hasProfile = pubkyRepo.adoptRingIdentity(pubky, knownProfile).getOrThrow()
                    val isLeftToRing = leaveToRing() ?: return@runSuspendCatching null
                    if (!isLeftToRing) {
                        pubkyRepo.completeRingAdoption()
                        return@runSuspendCatching hasProfile
                    }
                }
                openRing(pubky).getOrThrow()
                _isWaitingForRing.update { true }
                try {
                    awaitRing(pubky, knownProfile)
                } finally {
                    _isWaitingForRing.update { false }
                }
            }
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
        // The identity signed in meanwhile replaced it, or is the approved one, whose wallet installs the app.
        if (pubkyRepo.identityExists.filterNotNull().first()) {
            if (!ringSignIn.isApprovedFor(pubky)) ringSignIn.cancel()
            return
        }
        awaitRing(pubky)
    }

    // Whether the identity just adopted was signed out again, as Ring has to approve Bitkit for it first; null when
    // that sign-in ended before the wallet answered. Whole once started, so a caller that stops never leaves an
    // identity signed in that Ring still has to approve.
    private suspend fun leaveToRing(): Boolean? = withContext(NonCancellable) {
        val signIn = pubkyRepo.currentSignIn() ?: return@withContext null
        if (!isManagedByRing()) return@withContext false
        pubkyRepo.abandonRingIdentity(signIn).getOrThrow().takeIf { it }
    }

    // Opens the wallet to find out. No answer in time, or a wallet that can't open now, counts as no: it opens later.
    private suspend fun isManagedByRing(): Boolean =
        lightningRepo.lightningState.value.nodeLifecycleState.isRunning() &&
            withTimeoutOrNull(START_TIMEOUT) { paykitWalletService.start() } == true

    private suspend fun awaitRing(pubky: String, knownProfile: () -> PubkyProfile? = { null }): Boolean? =
        when (paykitWalletService.ringSignIn.await()) {
            is PaykitRingSignInResult.Approved -> adoptApproved(pubky, knownProfile)
            PaykitRingSignInResult.Cancelled -> null
            PaykitRingSignInResult.Refused, PaykitRingSignInResult.TimedOut -> throw RingSignInError()
        }

    // Null when the approved sign-in ended before it was used, as in a wipe.
    private suspend fun adoptApproved(pubky: String, knownProfile: () -> PubkyProfile?): Boolean? {
        if (!paykitWalletService.ringSignIn.isApprovedFor(pubky)) return null
        val hasProfile = pubkyRepo.adoptRingIdentity(pubky, knownProfile).getOrThrow()
        pubkyRepo.completeRingAdoption()
        paykitWalletService.startIfNodeRunning()
        return hasProfile
    }
}

/** Ring didn't approve the sign-in. */
class RingSignInError : AppError()
