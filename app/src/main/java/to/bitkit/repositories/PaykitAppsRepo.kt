package to.bitkit.repositories

import androidx.annotation.VisibleForTesting
import com.synonym.paykit.AppApprovalOutcome
import com.synonym.paykit.AppScope
import com.synonym.paykit.AppStandingView
import com.synonym.paykit.AppSummaryView
import com.synonym.paykit.ResumedAppApprovals
import com.synonym.paykit.RevokedApp
import com.synonym.paykit.StorageException
import com.synonym.paykit.WalletException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import to.bitkit.async.appScope
import to.bitkit.data.PubkyStore
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.fromHex
import to.bitkit.ext.nowMs
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.models.PaykitAuthorizedApp
import to.bitkit.models.PubkyAuthRequestError
import to.bitkit.models.PubkyAuthShop
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.models.WatchOnlyAccountShop
import to.bitkit.models.isRevoked
import to.bitkit.services.PubkyService
import to.bitkit.services.paykit.PaykitSigner
import to.bitkit.services.paykit.PaykitSigningWallet
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The apps the user lets join their identity, as a shop does to request payments. */
@Singleton
class PaykitAppsRepo @Inject constructor(
    private val walletService: PaykitWalletService,
    private val pubkyService: PubkyService,
    private val pubkyRepo: PubkyRepo,
    private val watchOnlyAccountRepo: WatchOnlyAccountRepo,
    private val pubkyStore: PubkyStore,
    private val clock: Clock,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    companion object {
        private const val TAG = "PaykitAppsRepo"
        private val IN_USE_DELAY = 1.seconds

        /** Paykit waits five seconds itself before each `InUse`, so this outlasts its longest call. */
        private const val IN_USE_RETRIES = 20

        /** How long after a resume that left nothing open the user's return to the app starts none. */
        private val RESUME_INTERVAL = 1.hours

        /** How long a pending approval waits before Bitkit goes on with it again. */
        private val PENDING_INTERVAL = 1.minutes
    }

    /** What is known of the approvals of the sign-in [signInId]. */
    private data class Approvals(
        val signInId: Long,
        val outcomes: Map<String, AppApprovalOutcome> = emptyMap(),
        // The time of the last resume that left nothing open, or null when the next return to the app has to resume.
        val resumedAt: Long? = null,
        // Counts the calls that may have left something open, so a resume they overtook doesn't hide it.
        val leftOpen: Int = 0,
    )

    private class ResumedOutcome(val signInId: Long, val outcome: AppApprovalOutcome)

    private val scope = appScope(ioDispatcher, TAG)
    private val resuming = Mutex()

    // Held for one use of the signer, so that no resume comes between the steps of an approval.
    private val signerTurn = Mutex()

    private val _approvals = MutableStateFlow(Approvals(signInId = 0L))

    // Read through its sign-in, so nothing of one that ended shows in the next one, even before that writes its own.
    private val approvals: Approvals get() = _approvals.value.of(walletService.signInId.value)

    /** The last known outcome of each approval of this sign-in by App ID, since the app started. */
    val outcomes: Map<String, AppApprovalOutcome> get() = approvals.outcomes

    /** Each time a sign-in ends, and all of its approvals with it: by a sign-out, an identity switch or a wipe. */
    val signInEnds: Flow<Unit> = walletService.signInId.drop(1).map {}

    private val _resumedOutcomes = Channel<ResumedOutcome>(Channel.BUFFERED)

    /**
     * How approvals of this sign-in ended that were still open when the user last saw them, each once. One that
     * [awaitOutcome] waits for is told by its caller instead.
     */
    val resumedOutcomes = _resumedOutcomes.receiveAsFlow().filter { isCurrent(it.signInId) }.map { it.outcome }

    // An app of a sign-in is in it once for each caller that waits.
    private val awaitedApps = MutableStateFlow<List<Pair<Long, String>>>(emptyList())

    /**
     * Waits until the pending approval of the app [appId] ends and returns how. Null once Paykit no longer names the
     * approval: it ended, and nothing here tells how. The caller tells the user, [resumedOutcomes] doesn't. Once the
     * sign-in ended there is nothing to tell any more, so this never returns: the caller stops at [signInEnds].
     */
    suspend fun awaitOutcome(appId: String): AppApprovalOutcome? {
        val signInId = walletService.signInId.value
        awaitedApps.update { it + (signInId to appId) }
        return try {
            _approvals.filter { isCurrent(signInId) }
                .map { it.of(signInId).outcomes[appId] }
                .first { it != AppApprovalOutcome.PENDING }
        } finally {
            awaitedApps.update { it - (signInId to appId) }
        }
    }

    /**
     * Checks that [shop], which calls itself [clientId] in its link [authUrl], can be approved here, does everything
     * slow that has to be ready first, and returns the pubky that approves it. That is [shownPublicKey], for which the
     * user accepted the link, and no other.
     */
    suspend fun open(
        authUrl: String,
        shop: PubkyAuthShop,
        clientId: String,
        shownPublicKey: String?,
    ): Result<String> = runSuspendCatching {
        withContext(ioDispatcher) {
            val publicKey = pubkyRepo.checkExpectedSigner(authUrl).getOrThrow()
            requireShown(publicKey, shownPublicKey)
            // Bitkit itself joins the identity here, before its first shop. Where another app signs, nothing goes on.
            walletService.startSigner()
            val wallet = walletService.signingWallet()
            requireShown(wallet.publicKey, publicKey)
            withSigner(wallet) { it.reviewApp(authUrl) }.close()
            requireFreeLabel(wallet, shop)
            saveName(wallet, shop.appId, clientId)
            pubkyService.republishIdentityIfNeeded()
            publicKey
        }
    }.onFailure { Logger.warn("Failed to open wallet: '${PaykitWalletService.describe(it)}'", context = TAG) }

    /**
     * Lets [shop] join the identity [publicKey], after [open] returned it. The link [authUrl] was reviewed and accepted
     * by the user.
     */
    suspend fun approve(
        authUrl: String,
        shop: PubkyAuthShop,
        publicKey: String,
    ): Result<AppApprovalOutcome> = runSuspendCatching {
        withContext(ioDispatcher) {
            val wallet = walletService.signingWallet()
            requireShown(wallet.publicKey, publicKey)
            updateOutcomes(wallet.signInId) { it - shop.appId }
            val outcome = try {
                approveOnce(wallet, authUrl, shop.appId)
            } finally {
                // Whatever this approval left open goes on at the next return, though a resume may just have ended.
                resumeAtNextReturn(wallet.signInId)
            }
            if (outcome == AppApprovalOutcome.COMPLETED) finishSetup(shop.appId, wallet.publicKey)
            updateOutcomes(wallet.signInId) { it + (shop.appId to outcome) }
            outcome
        }
    }.onFailure { Logger.warn("Failed to approve app: '${PaykitWalletService.describe(it)}'", context = TAG) }

    // The user's yes goes to Paykit once, on a review of its own. If saving it failed, Paykit may have kept it all the
    // same, which only a resume tells. With nothing kept the approval failed, and the user decides about another one.
    private suspend fun approveOnce(
        wallet: PaykitSigningWallet,
        authUrl: String,
        appId: String,
    ): AppApprovalOutcome = signerTurn.withLock {
        callSigner(wallet) { it.reviewApp(authUrl) }.use { app ->
            try {
                walletService.withSigner(wallet) { it.approveApp(app) }
            } catch (e: WalletException.Storage) {
                Logger.warn("Failed to save an approval: '${PaykitWalletService.describe(e)}'", context = TAG)
                resumeAfterFailedSave(wallet, appId) ?: throw e
            }
        }
    }

    // The pubky may have changed since the user saw it, as when they signed in with another one meanwhile.
    private fun requireShown(publicKey: String, shownPublicKey: String?) {
        if (PubkyPublicKeyFormat.matches(publicKey, shownPublicKey)) return
        Logger.warn("Refused to approve an app for another pubky than shown", context = TAG)
        throw shownPublicKey?.let { PubkyAuthRequestError.SignerMismatch(it.removePrefix("pubky")) }
            ?: PubkyAuthRequestError.RequesterChanged
    }

    private suspend fun resumeAfterFailedSave(wallet: PaykitSigningWallet, appId: String): AppApprovalOutcome? {
        val resumed = runSuspendCatching { callSigner(wallet) { it.resumeAppApprovals() } }.getOrElse {
            logFailure("resume app approvals", it)
            return null
        }
        val (own, others) = resumed.approvals.partition { it.appId.toHex() == appId }
        // The sheet tells how this one ended.
        report(wallet, resumed.copy(approvals = others))
        return own.firstOrNull()?.outcome
    }

    /**
     * Whether the identity's apps are offered here: payments are on, and Bitkit has the identity's key or can read the
     * one Pubky Ring shares. Where another app signs for the identity, [loadApps] tells.
     */
    suspend fun canListApps(): Boolean = walletService.hasSignerKey()

    /** The identity's apps, this device's own first. A disconnected app stays until all of its access has ended. */
    suspend fun loadApps(): Result<List<PaykitAuthorizedApp>> = runSuspendCatching {
        withContext(ioDispatcher) {
            walletService.startSigner()
            val wallet = walletService.signingWallet()
            val apps = withSigner(wallet) { it.apps() }
            val ownAppId = walletService.appId()
            val names = pubkyStore.data.first().appNames
            val finished = finishedDisconnects(wallet)
            val nowMs = clock.nowMs()
            apps.filterNot { it.isRevoked() && it.appId.toHex() in finished }
                .map { app ->
                    val appId = app.appId.toHex()
                    val isThisDevice = appId == ownAppId
                    val clientId = if (isThisDevice) PubkyService.clientId else names[appId]
                    PaykitAuthorizedApp.from(app, clientId, isThisDevice, nowMs)
                }
                .sortedByDescending { it.status == PaykitAuthorizedApp.Status.THIS_DEVICE }
        }
    }.onFailure { logFailure("load apps", it) }

    /**
     * Ends the access of the app [appId] for good, and tells whether nothing of it is left. It fails only while the app
     * is still connected: what is left after that is done by [resume].
     */
    suspend fun disconnect(appId: String): Result<Boolean> = runSuspendCatching {
        // The user confirmed it, so a closed screen doesn't cut it short.
        withContext(ioDispatcher + NonCancellable) {
            walletService.startSigner()
            val wallet = walletService.signingWallet()
            endAccess(wallet, appId).also { if (!it) resumeAtNextReturn(wallet.signInId) }
        }
    }.onFailure { logFailure("disconnect app", it) }

    /**
     * Finishes the approvals and disconnects a restart or a lost connection cut short, with no screen waiting for it.
     */
    fun resume() {
        scope.launch { resumeOnce() }
    }

    /** As [resume], for the user's return to the app: at most once an hour unless something is still open. */
    fun resumeIfDue() {
        if (isResumeDue()) resume()
    }

    /**
     * Goes on with pending approvals every minute, for as long as the caller runs it. Paykit drops an approval an hour
     * after the user's yes, so this needs no end of its own.
     */
    suspend fun followPendingApprovals() {
        while (true) {
            _approvals.first { outcomes.pendingApps().isNotEmpty() }
            delay(PENDING_INTERVAL)
            if (outcomes.pendingApps().isNotEmpty()) resume()
        }
    }

    @VisibleForTesting
    internal fun isResumeDue(): Boolean {
        val last = approvals.resumedAt ?: return true
        return clock.nowMs() !in last..<last + RESUME_INTERVAL.inWholeMilliseconds
    }

    @VisibleForTesting
    internal suspend fun resumeOnce() {
        if (!resuming.tryLock()) return
        try {
            val signInId = walletService.signInId.value
            val leftOpenBefore = updateApprovals(signInId) { it.copy(resumedAt = null) }.leftOpen
            val startedAt = clock.nowMs()
            val areApprovalsFinished = attempt("resume app approvals") { finishApprovals() }
            val areDisconnectsFinished = attempt("finish disconnecting apps") { finishDisconnects() }
            if (!areApprovalsFinished || !areDisconnectsFinished) return
            updateApprovals(signInId) { if (it.leftOpen == leftOpenBefore) it.copy(resumedAt = startedAt) else it }
        } finally {
            resuming.unlock()
        }
    }

    private fun isCurrent(signInId: Long) = signInId == walletService.signInId.value

    private fun Approvals.of(signInId: Long) = takeIf { it.signInId == signInId } ?: Approvals(signInId)

    private fun resumeAtNextReturn(signInId: Long) {
        updateApprovals(signInId) { it.copy(resumedAt = null, leftOpen = it.leftOpen + 1) }
    }

    /** Returns the outcomes before the update. */
    private fun updateOutcomes(
        signInId: Long,
        update: (Map<String, AppApprovalOutcome>) -> Map<String, AppApprovalOutcome>,
    ): Map<String, AppApprovalOutcome> =
        updateApprovals(signInId) { it.copy(outcomes = update(it.outcomes)) }.outcomes

    // What a sign-in that ended still brings changes nothing.
    private fun updateApprovals(signInId: Long, update: (Approvals) -> Approvals): Approvals =
        _approvals.getAndUpdate { if (isCurrent(signInId)) update(it.of(signInId)) else it }.of(signInId)

    private suspend fun attempt(name: String, block: suspend () -> Boolean): Boolean =
        runSuspendCatching { block() }.getOrElse {
            // With the wallet closed, or another device signing for this pubky, there is nothing here to go on with.
            if (it !is PaykitWalletClosedError && it !is WalletException.NotSigner) logFailure(name, it)
            false
        }

    private fun logFailure(name: String, error: Throwable) = when (error) {
        is WalletException -> Logger.warn("Failed to $name: '${PaykitWalletService.describe(error)}'", context = TAG)
        else -> Logger.warn("Failed to $name", error, context = TAG)
    }

    private suspend fun finishApprovals(): Boolean {
        val wallet = walletService.signingWallet()
        val pendingBefore = _approvals.value.of(wallet.signInId).outcomes.pendingApps()
        val resumed = withSigner(wallet) {
            pubkyService.republishIdentityIfNeeded()
            it.resumeAppApprovals()
        }
        report(wallet, resumed)
        forgetEnded(wallet.signInId, pendingBefore, resumed)
        return resumed.periodicWorkError == null &&
            resumed.approvals.none { it.outcome == AppApprovalOutcome.PENDING }
    }

    // After a restore too, when this device doesn't know which of them it had finished.
    private suspend fun finishDisconnects(): Boolean {
        val wallet = walletService.signingWallet()
        val finished = finishedDisconnects(wallet)
        return withSigner(wallet) { it.apps() }
            .filter { it.isRevoked() && it.appId.toHex() !in finished }
            .map { app -> attempt("finish disconnecting an app") { endAccess(wallet, app.appId.toHex()) } }
            .all { it }
    }

    private suspend fun finishedDisconnects(wallet: PaykitSigningWallet): Set<String> =
        pubkyStore.data.first().disconnectedApps[wallet.identity()].orEmpty()

    private fun PaykitSigningWallet.identity() = PubkyPublicKeyFormat.canonicalized(publicKey) ?: publicKey

    // Each step can be repeated, so a disconnect that was cut short starts over. None is made once the wallet closed.
    private suspend fun endAccess(wallet: PaykitSigningWallet, appId: String): Boolean {
        val revoked = revoke(wallet, appId)
        return runSuspendCatching {
            // Not a use of Paykit's signer but of the homeserver, which can take minutes. So nothing waits for it.
            walletService.withSigner(wallet) { it.endGrants(revoked.appRecordPath) }
            // Only Paykit's answer to the revocation tells that the removal is published, its list shows it earlier.
            val isRemoved = revoked.standing is AppStandingView.Removed
            if (isRemoved) saveDisconnected(wallet, appId)
            isRemoved
        }.onFailure { logFailure("end the grants of a disconnected app", it) }.getOrDefault(false)
    }

    // In the open wallet, so that a disconnect which outlasts it keeps nothing after a sign-out or a wipe.
    private suspend fun saveDisconnected(wallet: PaykitSigningWallet, appId: String) = wallet.run {
        val identity = wallet.identity()
        pubkyStore.update {
            val finished = it.disconnectedApps[identity].orEmpty() + appId
            it.copy(disconnectedApps = it.disconnectedApps + (identity to finished))
        }
    }

    private suspend fun revoke(wallet: PaykitSigningWallet, appId: String): RevokedApp = runSuspendCatching {
        withSigner(wallet) { it.revokeApp(appId.fromHex()) }
    }.getOrElse { error ->
        // Paykit can keep the revocation and still fail. Unless it is this device's to make, nothing is kept.
        val isOurs = error !is WalletException.NotSigner && error !is WalletException.SignerRestoreRequired
        val app = if (isOurs) findRevoked(wallet, appId) else null
        if (app == null) throw error
        logFailure("finish removing an app", error)
        RevokedApp(AppStandingView.Revoking(atDispatch = false), app.appRecordPath)
    }

    private suspend fun findRevoked(wallet: PaykitSigningWallet, appId: String): AppSummaryView? =
        runSuspendCatching { withSigner(wallet) { it.apps() } }
            .getOrNull()
            ?.find { it.appId.toHex() == appId && it.isRevoked() }

    // Nothing would tell the payment requests of two shops with one label apart.
    private suspend fun requireFreeLabel(wallet: PaykitSigningWallet, shop: PubkyAuthShop) {
        val label = AppScope.RequestLabel(shop.label)
        val isTaken = withSigner(wallet) { it.apps() }
            .filter { it.standing is AppStandingView.Listed && it.appId.toHex() != shop.appId }
            .any { label in it.scopes.orEmpty() }
        if (!isTaken) return
        Logger.warn("Refused an app under the label of a connected one", context = TAG)
        throw AppLabelTakenError()
    }

    // Without it the app is listed by its App ID alone, so failing to keep it stops nothing. It is kept in the open
    // wallet, as saveDisconnected does.
    private suspend fun saveName(wallet: PaykitSigningWallet, appId: String, clientId: String) {
        runSuspendCatching {
            wallet.run { pubkyStore.update { it.copy(appNames = it.appNames + (appId to clientId)) } }
        }.onFailure { Logger.warn("Failed to save an app's name", it, context = TAG) }
    }

    /**
     * Marks the account the seller [publicKey] shared with the shop [appId] as set up. The shop has joined even when
     * that fails, and its next link goes on with an account whose setup didn't finish.
     */
    suspend fun finishSetup(appId: String, publicKey: String) {
        val shop = WatchOnlyAccountShop.of(appId, publicKey) ?: return
        runSuspendCatching { watchOnlyAccountRepo.finishSetup(shop) }
            .onFailure { Logger.error("Failed to finish the setup of a shop's account", it, context = TAG) }
    }

    private suspend fun report(wallet: PaykitSigningWallet, resumed: ResumedAppApprovals) {
        resumed.periodicWorkError?.let {
            Logger.warn("Failed to keep apps up to date: '${PaykitWalletService.describe(it)}'", context = TAG)
        }
        val signInId = wallet.signInId
        resumed.approvals.forEach { approval ->
            val appId = approval.appId.toHex()
            val outcome = approval.outcome
            if (outcome == AppApprovalOutcome.COMPLETED) finishSetup(appId, wallet.publicKey)
            // Read first, as the update below ends the wait.
            val isAwaited = signInId to appId in awaitedApps.value
            val previous = updateOutcomes(signInId) { it + (appId to outcome) }[appId]
            // Paykit names an unconfirmed approval again at every resume, for an hour.
            val isNews = outcome != previous && outcome != AppApprovalOutcome.PENDING
            if (isNews && !isAwaited) _resumedOutcomes.trySend(ResumedOutcome(signInId, outcome))
        }
    }

    // Paykit names every approval it goes on with. One it no longer names ended unseen.
    private fun forgetEnded(signInId: Long, pendingBefore: Set<String>, resumed: ResumedAppApprovals) {
        val ended = pendingBefore - resumed.approvals.map { it.appId.toHex() }.toSet()
        updateOutcomes(signInId) { outcomes -> outcomes - ended.intersect(outcomes.pendingApps()) }
    }

    private fun Map<String, AppApprovalOutcome>.pendingApps(): Set<String> =
        filterValues { it == AppApprovalOutcome.PENDING }.keys

    private suspend fun <T> withSigner(wallet: PaykitSigningWallet, block: suspend (PaykitSigner) -> T): T =
        signerTurn.withLock { callSigner(wallet, block) }

    // Paykit runs one signer call at a time. One that found the signer busy did nothing, so it is made again. An
    // approval is the exception, because its review can't be used again.
    private suspend fun <T> callSigner(wallet: PaykitSigningWallet, block: suspend (PaykitSigner) -> T): T {
        repeat(IN_USE_RETRIES) {
            try {
                return walletService.withSigner(wallet, block)
            } catch (e: WalletException.Storage) {
                if (e.failure !is StorageException.InUse) throw e
            }
            delay(IN_USE_DELAY)
        }
        return walletService.withSigner(wallet, block)
    }
}

class AppLabelTakenError : AppError("Another app is connected under the same label")
