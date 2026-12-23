package to.bitkit.repositories

import androidx.annotation.VisibleForTesting
import com.synonym.paykit.AppApprovalOutcome
import com.synonym.paykit.ResumedAppApprovals
import com.synonym.paykit.StorageException
import com.synonym.paykit.WalletException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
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
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.nowMs
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.models.PubkyAuthRequestError
import to.bitkit.models.PubkyAuthShop
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.models.WatchOnlyAccountShop
import to.bitkit.services.PubkyService
import to.bitkit.services.paykit.PaykitSigner
import to.bitkit.services.paykit.PaykitSigningWallet
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.services.paykit.PaykitWalletService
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

    private val scope = appScope(ioDispatcher, TAG)
    private val resuming = Mutex()

    // Held for one use of the signer, so that no resume comes between the steps of an approval.
    private val signerTurn = Mutex()

    // The time of the last resume that left nothing open, or null when the next return to the app has to resume.
    @Volatile
    private var resumedAt: Long? = null

    private val _outcomes = MutableStateFlow<Map<String, AppApprovalOutcome>>(emptyMap())

    /** The last known outcome of each approval by App ID, since the app started. */
    val outcomes = _outcomes.asStateFlow()

    private val _resumedOutcomes = Channel<AppApprovalOutcome>(Channel.BUFFERED)

    /**
     * How approvals ended that were still open when the user last saw them, each once. One that [awaitOutcome] waits
     * for is told by its caller instead.
     */
    val resumedOutcomes = _resumedOutcomes.receiveAsFlow()

    // An app is in it once for each caller that waits.
    private val awaitedApps = MutableStateFlow<List<String>>(emptyList())

    /**
     * Waits until the pending approval of the app [appId] ends and returns how. Null once Paykit no longer names the
     * approval: it ended, and nothing here tells how. The caller tells the user, [resumedOutcomes] doesn't.
     */
    suspend fun awaitOutcome(appId: String): AppApprovalOutcome? {
        awaitedApps.update { it + appId }
        return try {
            _outcomes.map { it[appId] }.first { it != AppApprovalOutcome.PENDING }
        } finally {
            awaitedApps.update { it - appId }
        }
    }

    /**
     * Checks that the app behind [authUrl] can be approved here, does everything slow that has to be ready first, and
     * returns the pubky that approves it. That is [shownPublicKey], for which the user accepted the link, and no other.
     */
    suspend fun open(authUrl: String, shownPublicKey: String?): Result<String> = runSuspendCatching {
        withContext(ioDispatcher) {
            val publicKey = pubkyRepo.checkExpectedSigner(authUrl).getOrThrow()
            requireShown(publicKey, shownPublicKey)
            // Bitkit itself joins the identity here, before its first shop. Where another app signs, nothing goes on.
            walletService.startSigner()
            val wallet = walletService.signingWallet()
            requireShown(wallet.publicKey, publicKey)
            withSigner(wallet) { it.reviewApp(authUrl) }.close()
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
            _outcomes.update { it - shop.appId }
            val outcome = try {
                approveOnce(wallet, authUrl, shop.appId)
            } finally {
                // Whatever this approval left open goes on at the next return, though a resume may just have ended.
                resumedAt = null
            }
            if (outcome == AppApprovalOutcome.COMPLETED) finishSetup(shop.appId)
            _outcomes.update { it + (shop.appId to outcome) }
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
            logResumeFailure(it)
            return null
        }
        val (own, others) = resumed.approvals.partition { it.appId.toHex() == appId }
        // The sheet tells how this one ended.
        report(resumed.copy(approvals = others))
        return own.firstOrNull()?.outcome
    }

    /** Finishes the approvals a restart or a lost connection cut short, with no screen waiting for it. */
    fun resumeApprovals() {
        scope.launch { resumeApprovalsOnce() }
    }

    /** As [resumeApprovals], for the user's return to the app: at most once an hour unless something is still open. */
    fun resumeApprovalsIfDue() {
        if (isResumeDue()) resumeApprovals()
    }

    /**
     * Goes on with pending approvals every minute, for as long as the caller runs it. Paykit drops an approval an hour
     * after the user's yes, so this needs no end of its own.
     */
    suspend fun followPendingApprovals() {
        while (true) {
            _outcomes.first { it.pendingApps().isNotEmpty() }
            delay(PENDING_INTERVAL)
            if (_outcomes.value.pendingApps().isNotEmpty()) resumeApprovals()
        }
    }

    @VisibleForTesting
    internal fun isResumeDue(): Boolean {
        val last = resumedAt ?: return true
        return clock.nowMs() !in last..<last + RESUME_INTERVAL.inWholeMilliseconds
    }

    @VisibleForTesting
    internal suspend fun resumeApprovalsOnce() {
        if (!resuming.tryLock()) return
        try {
            resumedAt = null
            val startedAt = clock.nowMs()
            val pendingBefore = _outcomes.value.pendingApps()
            val resumed = runSuspendCatching {
                withSigner {
                    pubkyService.republishIdentityIfNeeded()
                    it.resumeAppApprovals()
                }
            }.getOrElse {
                logResumeFailure(it)
                return
            }
            report(resumed)
            forgetEnded(pendingBefore, resumed)
            val isFinished = resumed.periodicWorkError == null &&
                resumed.approvals.none { it.outcome == AppApprovalOutcome.PENDING }
            if (isFinished) resumedAt = startedAt
        } finally {
            resuming.unlock()
        }
    }

    // With the wallet closed, or another device signing for this pubky, there is nothing here to go on with.
    private fun logResumeFailure(error: Throwable) {
        if (error is PaykitWalletClosedError || error is WalletException.NotSigner) return
        Logger.warn("Failed to resume app approvals: '${PaykitWalletService.describe(error)}'", context = TAG)
    }

    // The shop has joined either way, and its next link goes on with an account whose setup didn't finish.
    private suspend fun finishSetup(appId: String) {
        val seller = pubkyRepo.publicKey.value ?: pubkyRepo.storedIdentityPublicKey() ?: return
        val shop = WatchOnlyAccountShop.of(appId, seller) ?: return
        runSuspendCatching { watchOnlyAccountRepo.finishSetup(shop) }
            .onFailure { Logger.error("Failed to finish the setup of a shop's account", it, context = TAG) }
    }

    private suspend fun report(resumed: ResumedAppApprovals) {
        resumed.periodicWorkError?.let {
            Logger.warn("Failed to keep apps up to date: '${PaykitWalletService.describe(it)}'", context = TAG)
        }
        resumed.approvals.forEach { approval ->
            val appId = approval.appId.toHex()
            val outcome = approval.outcome
            if (outcome == AppApprovalOutcome.COMPLETED) finishSetup(appId)
            // Read first, as the update below ends the wait.
            val isAwaited = appId in awaitedApps.value
            val previous = _outcomes.getAndUpdate { it + (appId to outcome) }[appId]
            // Paykit names an unconfirmed approval again at every resume, for an hour.
            val isNews = outcome != previous && outcome != AppApprovalOutcome.PENDING
            if (isNews && !isAwaited) _resumedOutcomes.trySend(outcome)
        }
    }

    // Paykit names every approval it goes on with. One it no longer names ended unseen, or was another identity's.
    private fun forgetEnded(pendingBefore: Set<String>, resumed: ResumedAppApprovals) {
        val ended = pendingBefore - resumed.approvals.map { it.appId.toHex() }.toSet()
        _outcomes.update { outcomes -> outcomes - ended.intersect(outcomes.pendingApps()) }
    }

    private fun Map<String, AppApprovalOutcome>.pendingApps(): Set<String> =
        filterValues { it == AppApprovalOutcome.PENDING }.keys

    private suspend fun <T> withSigner(
        wallet: PaykitSigningWallet = walletService.signingWallet(),
        block: suspend (PaykitSigner) -> T,
    ): T = signerTurn.withLock { callSigner(wallet, block) }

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
