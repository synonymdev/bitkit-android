package to.bitkit.repositories

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.async.appScope
import to.bitkit.data.SettingsStore
import to.bitkit.data.keychain.KeychainError
import to.bitkit.data.sharedpubky.SharedPubkyClient
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.PubkyProfile
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.services.paykit.PaykitRingSignInResult
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.services.paykit.RingApproval
import to.bitkit.services.paykit.RingApprovalUnanswered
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
    private val paykitWalletService: PaykitWalletService,
    private val sharedPubkyClient: SharedPubkyClient,
    private val settingsStore: SettingsStore,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    companion object {
        private const val TAG = "RingSignInRepo"
        private val START_TIMEOUT = 20.seconds
        private val DECISION_PAUSE = 30.seconds
    }

    private val scope = appScope(ioDispatcher, TAG)

    @Volatile
    private var resuming: Job? = null

    // Held while a caller signs in, so a return from Ring goes on only with a sign-in nobody waits for.
    private val signInMutex = Mutex()

    // How many callers have that lock or wait for it, [askRingAfterSignIn] not counted.
    private val callers = MutableStateFlow(0)

    // How many callers of [openPaykitWallet] wait to ask Ring, or for its answer.
    private val urgentRequests = MutableStateFlow(0)

    private val _isWaitingForRing = MutableStateFlow(false)

    /** Whether [signIn] or [retryPaykitWallet] opened Ring and waits for its approval. */
    val isWaitingForRing: StateFlow<Boolean> = _isWaitingForRing.asStateFlow()

    /**
     * Signs in with [pubky], as [PubkyRepo.adoptRingIdentity] does, and answers whether it has a profile, or null when
     * the user cancelled in Ring or the sign-in ended meanwhile, as in a wipe. A caller that stops waiting for Ring
     * leaves the request open: signing in with [pubky] again goes on with it.
     *
     * The wallet's own pubky signs in at once. Where Ring signs for it, Ring is asked after, as for any own pubky, and
     * whatever it answers the user stays signed in. It isn't asked when that screen no longer [isShown] by then, as
     * Ring would open over another one. The lists offer to ask it.
     */
    suspend fun signIn(
        pubky: String,
        isShown: () -> Boolean = { true },
        knownProfile: () -> PubkyProfile? = { null },
    ): Result<Boolean?> = withContext(ioDispatcher) {
        runSuspendCatching {
            requireNotNull(PubkyPublicKeyFormat.toBytes(pubky)) { "Invalid Pubky public key" }
            var isOwn = false
            val hasProfile = inTurn {
                resuming?.cancelAndJoin()
                val ringSignIn = paykitWalletService.ringSignIn
                if (pubkyRepo.isSeedPubky(pubky)) {
                    if (!ringSignIn.isOpenFor(pubky)) ringSignIn.cancel()
                    // What an earlier sign-in left to decide could sign this one out.
                    startUndecided(false)
                    return@inTurn pubkyRepo.adoptRingIdentity(pubky, knownProfile).getOrThrow().also {
                        pubkyRepo.completeRingAdoption()
                        isOwn = true
                    }
                }
                // Once Ring is known to have to approve Bitkit, only that signs in, never the key it shares.
                if (!ringSignIn.isOpenFor(pubky) && !paykitWalletService.needsApproval(pubky)) {
                    ringSignIn.cancel()
                    // Before the session is saved, so a restart goes on with it, see [decideInterrupted].
                    startUndecided(true)
                    val (hasProfile, isLeftToRing) = try {
                        pubkyRepo.adoptRingIdentity(pubky, knownProfile).getOrThrow() to leaveToRing()
                    } finally {
                        endUndecided()
                    }
                    if (isLeftToRing == null) return@inTurn null
                    if (!isLeftToRing) {
                        pubkyRepo.completeRingAdoption()
                        return@inTurn hasProfile
                    }
                }
                if (askRing(pubky)) adoptApproved(pubky, knownProfile) else null
            }
            // The screen goes on meanwhile.
            when {
                !isOwn -> Unit
                isShown() -> scope.launch { askRingAfterSignIn(pubky) }
                else -> paykitWalletService.startIfInUse()
            }
            hasProfile
        }
    }

    private suspend fun <T> inTurn(block: suspend () -> T): T {
        callers.update { it + 1 }
        return try {
            signInMutex.withLock { block() }
        } finally {
            callers.update { it - 1 }
        }
    }

    // Nobody waits for it, and it has the lock as long as Ring doesn't answer. So it ends once there is a caller, who
    // goes on with the same request.
    private suspend fun askRingAfterSignIn(pubky: String) {
        runSuspendCatching {
            if (callers.value > 0) return@runSuspendCatching
            val asking = flow {
                // With payments off nothing would use Ring's approval.
                if (paykitWalletService.canOpen()) {
                    signInMutex.withLock { requestWalletLocked(only = pubky) { paykitWalletService.startIfInUse() } }
                }
                emit(Unit)
            }
            merge(asking, callers.filter { it > 0 }.map {}).first()
        }.onFailure { Logger.warn("Failed to ask Ring after a sign-in", it, context = TAG) }
    }

    /**
     * Opens the wallet of the signed-in identity again, on the user's tap. When Ring manages the identity, it is
     * asked as in [signIn], and the identity stays signed in meanwhile. One that Ring removed Bitkit from signs in
     * again once Ring approved. False when the wallet couldn't open, though Ring needn't be asked. It waits no more
     * once [openPaykitWallet] is called, which goes on with the same request to Ring.
     */
    suspend fun retryPaykitWallet(): Result<Boolean> = withContext(ioDispatcher) {
        runSuspendCatching {
            var isOpening = false
            val isApproved = requestWallet {
                isOpening = true
                paykitWalletService.startIfInUse()
            }
            !isApproved || isOpening || paykitWalletService.nativeWallet != null
        }
    }

    /**
     * Whether the wallet of the signed-in identity opens only once Ring has approved Bitkit, see
     * [PaykitWalletService.needsRingApproval].
     */
    suspend fun needsApproval(): Boolean = withContext(ioDispatcher) {
        runSuspendCatching { paykitWalletService.needsRingApproval() }
            .onFailure { Logger.warn("Failed to read whether Ring has to approve Bitkit", it, context = TAG) }
            .getOrDefault(false)
    }

    /**
     * Whether Ring ended Bitkit's session of the signed-in identity, which was made in Bitkit. An open wallet then
     * reads only what it holds, until Ring approved Bitkit again.
     */
    suspend fun isSessionEnded(): Boolean = withContext(ioDispatcher) {
        runSuspendCatching {
            paykitWalletService.isSessionRefused() && paykitWalletService.ringManagedPubky() != null
        }.onFailure { Logger.warn("Failed to read whether Ring ended the session", it, context = TAG) }
            .getOrDefault(false)
    }

    /** Asks Ring as [retryPaykitWallet] does when it removed Bitkit from the signed-in identity, else answers false. */
    suspend fun reconnectRemoved(): Result<Boolean> = withContext(ioDispatcher) {
        runSuspendCatching {
            paykitWalletService.isRemovedByRing().also { if (it) requestWallet { paykitWalletService.startIfInUse() } }
        }
    }

    /**
     * Has the wallet of the signed-in identity open, for a step that needs it now. It asks Ring as
     * [retryPaykitWallet] does and waits for the wallet too. False when the user cancelled in Ring. An
     * open wallet whose session Ring ended has to open anew with the app Ring approved, so this fails while a payment
     * keeps it open, or nobody says whether that approval stands.
     */
    suspend fun openPaykitWallet(): Result<Boolean> = withContext(ioDispatcher) {
        runSuspendCatching {
            if (paykitWalletService.nativeWallet == null || isSessionEnded()) {
                urgentRequests.update { it + 1 }
                var approvedAppId: String? = null
                val isApproved = try {
                    requestWallet(::awaitApproval) {
                        approvedAppId = paykitWalletService.run { signedInPubky()?.let { ringSignIn.grant(it)?.appId } }
                        // Ring's answer can arrive while Ring is still in front, and until Bitkit is no wallet opens.
                        paykitWalletService.awaitInUse()
                        paykitWalletService.launchStart().join()
                    }
                } finally {
                    urgentRequests.update { it - 1 }
                }
                if (!isApproved) return@runSuspendCatching false
                val isOpen = paykitWalletService.nativeWallet != null && isApprovedApp(approvedAppId)
                if (!isOpen) throw PaykitWalletClosedError()
            } else if (paykitWalletService.mayBeSessionRefused()) {
                // Nothing says now whether Ring ended the session of the open one.
                throw PaykitWalletClosedError()
            }
            true
        }
    }

    // Whether the open wallet's app is the one Ring approved as [approvedAppId]. The one from before stays while a
    // payment has no answer, and opens again while nobody says whether that approval stands. Without an approval here
    // Ring must not have ended the session.
    private suspend fun isApprovedApp(approvedAppId: String?): Boolean = runSuspendCatching {
        if (approvedAppId == null) return@runSuspendCatching !paykitWalletService.mayBeSessionRefused()
        paykitWalletService.signedInPubky()?.let { paykitWalletService.ringGrant(it)?.appId } == approvedAppId
    }.getOrDefault(false)

    private suspend fun requestWallet(
        awaitRing: suspend () -> Boolean = ::awaitApprovalUnlessUrgent,
        open: suspend () -> Unit,
    ): Boolean = inTurn { requestWalletLocked(awaitRing, open = open) }

    // Under [signInMutex]. Another pubky than [only], if given, can have signed in since, which nobody asked Ring for.
    private suspend fun requestWalletLocked(
        awaitRing: suspend () -> Boolean = ::awaitApprovalUnlessUrgent,
        only: String? = null,
        open: suspend () -> Unit,
    ): Boolean {
        resuming?.cancelAndJoin()
        val pubky = paykitWalletService.signedInPubky()
            ?.takeIf { only == null || PubkyPublicKeyFormat.matches(it, only) }
            ?: return true
        // Said here, as a sign-out can take the key away before Ring is asked.
        val isOwn = paykitWalletService.ringPubky() == null
        // Also with an approval that is here already: Ring isn't opened for that one, see [askRing].
        val isOpen = paykitWalletService.ringSignIn.isOpenFor(pubky)
        val isEnded = isOwn && isSessionEnded()
        // What is known already comes first: a start that can't reach anybody doesn't tell that Ring manages it.
        val mustAsk = isOpen || isEnded || paykitWalletService.needsRingApproval() || isManagedByRing() ||
            isOwn && lacksSession()
        // The identity may have signed out, or another signed in, before the wallet answered.
        if (!mustAsk || paykitWalletService.signedInPubky() != pubky) return true
        return askRing(pubky, isOwn, awaitRing).also { if (it) openApproved(open) }
    }

    /** Opens Ring again for the request [signIn] waits with. It makes no new one and ends none. */
    suspend fun reopenRing(pubky: String): Result<Unit> = withContext(ioDispatcher) {
        runSuspendCatching {
            val link = paykitWalletService.ringSignIn.openLink(pubky) ?: return@runSuspendCatching
            sharedPubkyClient.openRing(link).getOrThrow()
        }
    }

    /**
     * Goes on with a sign-in left open: now with the one that waited for Ring when Android ended Bitkit, and whenever
     * Ring returns with one its caller had stopped waiting for. One that ended before it was known whether Ring has to
     * approve Bitkit is decided as soon as the wallet tells.
     */
    fun resume() {
        launchGoOn()
        scope.launch {
            runSuspendCatching { decideInterrupted() }
                .onFailure { Logger.warn("Failed to decide an interrupted Ring sign-in", it, context = TAG) }
        }
        scope.launch { pubkyRepo.ringReturns.collect { launchGoOn() } }
    }

    /** Goes on as when Ring returns, as the user can come back to the app without Ring returning. */
    fun onForeground() = launchGoOn()

    private fun launchGoOn() {
        if (!signInMutex.tryLock()) return
        try {
            // Under the lock, as Ring's return and the app coming to the front can come together.
            if (resuming?.isActive == true) return
            resuming = scope.launch {
                runSuspendCatching { goOn() }
                    .onFailure { Logger.warn("Failed to go on with a Ring sign-in", it, context = TAG) }
            }
        } finally {
            signInMutex.unlock()
        }
    }

    private suspend fun goOn() {
        val ringSignIn = paykitWalletService.ringSignIn
        val pubky = ringSignIn.identity() ?: return
        pubkyRepo.awaitInitialization()
        if (!pubkyRepo.identityExists.filterNotNull().first()) {
            // A sign-out that was cut off left the retry of a pubky made in Bitkit, which signs nobody in.
            if (ringSignIn.isOwn()) return ringSignIn.cancel()
            if (awaitApproval()) adoptApproved(pubky)
            return
        }
        // The wallet of the approved identity installs the app.
        if (ringSignIn.isApprovedFor(pubky)) return openApproved()
        // Another identity signed in meanwhile replaced it. The same one asked Ring in a retry.
        if (!PubkyPublicKeyFormat.matches(paykitWalletService.signedInPubky(), pubky)) return ringSignIn.cancel()
        val result = ringSignIn.await()
        // A shop the seller accepted before the restart may wait for this answer.
        paykitWalletService.ringShop.onSignIn(pubky, result)
        if (isApproved(result)) openApproved()
    }

    // For a [signIn] Android ended before it was known whether Ring has to approve Bitkit. It stays undecided until the
    // wallet told, however long its session or the network takes and whatever else asks for the wallet meanwhile.
    private suspend fun decideInterrupted() {
        pubkyRepo.awaitInitialization()
        while (settingsStore.isRingSignInUndecided.first()) {
            merge(pubkyRepo.signIn.filterNotNull(), pubkyRepo.identityExists.filter { it == false }).first()
            // Until then a start looks at nothing.
            withTimeoutOrNull(START_TIMEOUT) { paykitWalletService.awaitInUse() }
            val lastOpen = paykitWalletService.openToken.value
            signInMutex.withLock {
                // Another sign-in can have had its turn before, and decided for itself.
                if (settingsStore.isRingSignInUndecided.first()) decideLocked()
            }
            if (!settingsStore.isRingSignInUndecided.first()) return
            // Nothing told yet, so again once the wallet opened, or after a while.
            withTimeoutOrNull(DECISION_PAUSE) { paykitWalletService.openToken.first { it != 0L && it != lastOpen } }
        }
    }

    // Under [signInMutex]. If Ring has to approve Bitkit, the identity is signed out as in [signIn], but Ring isn't
    // opened, as nobody waits for it any more. Nothing changes while nothing told whether it has to.
    private suspend fun decideLocked() = withContext(NonCancellable) {
        val signIn = pubkyRepo.currentSignIn()
        when {
            // Signed out since, unless its session is only gone again.
            signIn == null -> if (pubkyRepo.identityExists.value != false) return@withContext
            isManagedByRing() -> pubkyRepo.abandonRingIdentity(signIn).getOrThrow()
            // Only an open wallet or a refused one told. Where none can open, as with payments off, nothing would use
            // Ring's approval.
            paykitWalletService.nativeWallet == null && !paykitWalletService.isRefused.value &&
                paykitWalletService.mayGetRingKey() -> return@withContext
            else -> {
                // Looked at once more, as Ring can have removed Bitkit since that start. One whose record of the app is
                // damaged is refused too, but told nothing: this throws then, which leaves it to the next launch, as
                // another start would find the same. A keychain that fails is asked again.
                val isRemoved = runSuspendCatching {
                    paykitWalletService.isRefused.value && paykitWalletService.isRemovedByRing()
                }.getOrElse {
                    if (it !is KeychainError) throw it
                    Logger.warn("Failed to read whether Ring removed Bitkit", it, context = TAG)
                    return@withContext
                }
                if (isRemoved) {
                    pubkyRepo.abandonRingIdentity(signIn).getOrThrow()
                } else {
                    pubkyRepo.completeRingAdoption()
                }
            }
        }
        endUndecided()
    }

    // Not over an identity that is there, as one whose session is still being restored: adopting another one fails, and
    // what is left to decide is about the one that is there.
    private suspend fun startUndecided(isUndecided: Boolean) {
        check(!pubkyRepo.hasIdentity()) { "Sign out before signing in with another pubky" }
        settingsStore.setRingSignInUndecided(isUndecided)
    }

    private suspend fun endUndecided() = withContext(NonCancellable) {
        runSuspendCatching { settingsStore.setRingSignInUndecided(false) }
            .onFailure { Logger.warn("Failed to save that a Ring sign-in is decided", it, context = TAG) }
    }

    // Whether the identity just adopted was signed out again, as Ring has to approve Bitkit for it first; null when
    // that sign-in ended before the wallet answered. Whole once started, so a caller that stops never leaves an
    // identity signed in that Ring still has to approve.
    private suspend fun leaveToRing(): Boolean? = withContext(NonCancellable) {
        val signIn = pubkyRepo.currentSignIn() ?: return@withContext null
        if (!isManagedByRing()) return@withContext false
        pubkyRepo.abandonRingIdentity(signIn).getOrThrow().takeIf { it }
    }

    // Once that start failed for any reason: whether the homeserver refuses the session of the pubky made in Bitkit.
    private suspend fun lacksSession(): Boolean {
        if (paykitWalletService.nativeWallet != null) return false
        pubkyRepo.askAgainForRevocation()
        return withTimeoutOrNull(START_TIMEOUT) { pubkyRepo.needsRingForSession() } == true
    }

    // Opens the wallet to find out. No answer in time, or a wallet that can't open now, counts as no: it opens later.
    private suspend fun isManagedByRing(): Boolean =
        withTimeoutOrNull(START_TIMEOUT) { paykitWalletService.start() } == true

    private suspend fun askRing(
        pubky: String,
        isOwn: Boolean = false,
        awaitRing: suspend () -> Boolean = ::awaitApproval,
    ): Boolean {
        // Null when Ring has approved already, or the user signed out.
        pubkyRepo.ringSignInLink(pubky, isOwn).getOrThrow()?.let { link ->
            // The caller may have stopped during a step that is whole once started. Ring opens for none that left.
            currentCoroutineContext().ensureActive()
            sharedPubkyClient.openRing(link).onFailure { paykitWalletService.ringSignIn.cancel() }.getOrThrow()
        }
        _isWaitingForRing.update { true }
        return try {
            awaitRing()
        } finally {
            _isWaitingForRing.update { false }
        }
    }

    private suspend fun awaitApproval(): Boolean = isApproved(paykitWalletService.ringSignIn.await())

    // False too once a step needs the wallet, as nobody may answer for as long as the request is open. That step goes
    // on with the same request, and finds an answer that came meanwhile.
    private suspend fun awaitApprovalUnlessUrgent(): Boolean =
        merge(flow { emit(awaitApproval()) }, urgentRequests.filter { it > 0 }.map { false }).first()

    // False when the user cancelled in Ring.
    private fun isApproved(result: PaykitRingSignInResult): Boolean = when (result) {
        is PaykitRingSignInResult.Approved -> true
        PaykitRingSignInResult.Cancelled -> false
        PaykitRingSignInResult.Refused, PaykitRingSignInResult.TimedOut -> throw RingSignInError()
    }

    // An identity Ring had removed Bitkit from was disconnected until now.
    private suspend fun openApproved(open: suspend () -> Unit = { paykitWalletService.startIfInUse() }) {
        // This approval can end as the one before did.
        pubkyRepo.askAgainForRevocation()
        if (pubkyRepo.currentSignIn() == null) pubkyRepo.restoreSessionIfNeeded()
        // One that is open would go on with its app and session from before.
        paykitWalletService.signedInPubky()?.let { paykitWalletService.closeForApproval(it) }
        open()
    }

    // Null when the approved sign-in ended before it was used, as in a wipe.
    private suspend fun adoptApproved(pubky: String, knownProfile: () -> PubkyProfile? = { null }): Boolean? {
        when (paykitWalletService.checkApproval(pubky)) {
            RingApproval.STANDING -> Unit
            RingApproval.ENDED -> throw RingSignInError()
            RingApproval.UNKNOWN -> throw RingApprovalUnanswered
            null -> return null
        }
        // Ring approved this one, whatever an earlier sign-in left to decide, unless that is about one still there.
        if (!pubkyRepo.hasIdentity()) settingsStore.setRingSignInUndecided(false)
        val hasProfile = pubkyRepo.adoptRingIdentity(pubky, knownProfile).getOrThrow()
        pubkyRepo.completeRingAdoption()
        paykitWalletService.startIfInUse()
        return hasProfile
    }
}

/** Ring didn't approve the sign-in. */
class RingSignInError : AppError()
