package to.bitkit.repositories

import androidx.annotation.VisibleForTesting
import com.synonym.paykit.AppApprovalOutcome
import com.synonym.paykit.AppStandingView
import com.synonym.paykit.AppSummaryView
import com.synonym.paykit.ResumedAppApproval
import com.synonym.paykit.ResumedAppApprovals
import com.synonym.paykit.ReviewedApp
import com.synonym.paykit.RevokedApp
import com.synonym.paykit.StorageException
import com.synonym.paykit.WalletException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.transform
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
import to.bitkit.services.paykit.PaykitSignerRestoreUsed
import to.bitkit.services.paykit.PaykitSigningWallet
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** A start of the account had to be finished first, which can outlast the user's yes: they have to be asked again. */
class PaykitApprovalAskedAgain : AppError("The app has to be approved again")

/** The list of the apps ended with [unavailable], as a takeover was cut off. Not one of Paykit's own errors. */
private class TakeoverCutOffError(val unavailable: WalletException) : AppError(unavailable)

/** The apps the user lets join their identity, as a shop does to request payments. */
@Singleton
class PaykitAppsRepo @Inject constructor(
    private val walletService: PaykitWalletService,
    private val requests: PaykitWalletRequests,
    private val pubkyService: PubkyService,
    private val pubkyRepo: PubkyRepo,
    private val watchOnlyAccountRepo: WatchOnlyAccountRepo,
    private val pubkyStore: PubkyStore,
    private val clock: Clock,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    companion object {
        private const val TAG = "PaykitAppsRepo"
        private const val UNAVAILABLE_CODE = "dispatch_unavailable"
        private val IN_USE_DELAY = 1.seconds

        /** How long after a resume that left nothing open the user's return to the app starts none. */
        private val RESUME_INTERVAL = 1.hours

        /** How long a pending approval waits before Bitkit goes on with it again. */
        private val PENDING_INTERVAL = 1.minutes

        /** How long Bitkit waits after a change of the identity's document before it looks at the next one. */
        private val UPDATE_INTERVAL = 1.minutes
    }

    /**
     * The user's last approval of an app. The last of [links], all fingerprints, is its own. The others failed before
     * it, and it goes on with their account. There are none when an earlier run made it.
     */
    private data class LastApproval(val links: List<String>, val outcome: AppApprovalOutcome) {
        val link get() = links.lastOrNull()

        // Paykit names it no more, so what it still names belongs to an earlier one.
        val isOver get() = outcome.isOver
    }

    /** What is known of the approvals of the sign-in [signInId]. */
    private data class Approvals(
        val signInId: Long,
        // By App ID.
        val last: Map<String, LastApproval> = emptyMap(),
        // The links after [last], whose own approval failed or hasn't ended its call. By App ID.
        val unapproved: Map<String, List<String>> = emptyMap(),
        // A failed approval that Paykit may have kept, until the next resume settles it. By App ID.
        val doubtful: Map<String, LastApproval> = emptyMap(),
        // How many approvals Paykit names at most, by App ID. Null until a resume told of those from before.
        val open: Map<String, Int>? = null,
        // Whether Paykit may go on with an approval [last] doesn't show as pending, as an earlier one of an app.
        val isUnfinished: Boolean = false,
        // Whether another installation signs for the identity, as the last resume that could tell found.
        val isSignedElsewhere: Boolean = false,
        // The apps whose approval ended and whose user wasn't told yet.
        val untold: Set<String> = emptySet(),
        // The apps in [following], once for each call.
        val followed: List<String> = emptyList(),
        // The time of the last resume that left nothing open, or null when the next return to the app has to resume.
        val resumedAt: Long? = null,
        // Counts the calls that may have left something open, so a resume they overtook doesn't hide it.
        val leftOpen: Int = 0,
    ) {
        val isPending get() = isUnfinished || last.values.any { it.outcome == AppApprovalOutcome.PENDING }

        private fun isOpen(appId: String, link: String) =
            listOfNotNull(last[appId], doubtful[appId]).any { it.link == link && !it.isOver }

        /** How many approvals of the app [appId] Paykit names at most besides that of [link], if known. */
        fun openBesides(appId: String, link: String): Int? = open?.let {
            ((it[appId] ?: 0) - if (isOpen(appId, link)) 1 else 0).coerceAtLeast(0)
        }

        /** Counts the approval of [link] once, also when it was open before, so this comes before [last] changes. */
        fun counting(appId: String, link: String, isOpen: Boolean): Approvals {
            val others = openBesides(appId, link) ?: return this
            return copy(open = open.orEmpty() + (appId to if (isOpen) others + 1 else others))
        }

        /** With what [resumed] names, once [last] shows it. */
        fun counting(resumed: ResumedAppApprovals): Approvals {
            val open = resumed.approvals.filterNot { it.outcome.isOver }.groupingBy { it.appId.toHex() }.eachCount()
            val isUnfinished = resumed.approvals.any {
                it.outcome == AppApprovalOutcome.PENDING && last[it.appId.toHex()]?.outcome != it.outcome
            }
            return copy(open = open, isUnfinished = isUnfinished)
        }

        /** With the user's yes to [link]. An account set up for it waits for its approval, also once that failed. */
        fun begun(appId: String, link: String): Approvals {
            val links = unapproved[appId].orEmpty()
            if (isOpen(appId, link) || links.lastOrNull() == link) return this
            return copy(unapproved = unapproved + (appId to links + link))
        }

        /** With an approval of [link] that Paykit may have kept. */
        fun mayHaveKept(appId: String, link: String): Approvals {
            if (isOpen(appId, link)) return copy(isUnfinished = true)
            val approval = LastApproval(unapproved[appId].orEmpty(), AppApprovalOutcome.PENDING)
            return counting(appId, link, isOpen = true)
                .copy(isUnfinished = true, doubtful = doubtful + (appId to approval))
        }

        /**
         * Settles [doubtful] before what [resumed] names counts. Paykit has kept such an approval only if it names as
         * many of the app as may be open. Otherwise nobody can tell whose they are, so how an earlier one ended says
         * nothing about them.
         */
        fun settled(resumed: List<ResumedAppApproval>): Approvals =
            doubtful.entries.fold(copy(doubtful = emptyMap())) { settled, (appId, approval) ->
                val links = unapproved[appId].orEmpty()
                val known = last[appId]
                when {
                    open != null && resumed.count { it.appId.toHex() == appId } >= (open[appId] ?: 0) -> settled.copy(
                        last = settled.last + (appId to approval),
                        unapproved = settled.unapproved + (appId to links.drop(approval.links.size)),
                    )
                    known?.isOver == true -> settled.copy(
                        last = settled.last - appId,
                        unapproved = settled.unapproved + (appId to known.links + links),
                    )
                    else -> settled
                }
            }

        /** The links whose accounts still wait when an approval of the app [appId] completes, be it the last or not. */
        fun waitingLinks(appId: String, isLast: Boolean): Set<String> =
            unapproved[appId].orEmpty().toSet() + if (isLast) emptyList() else last[appId]?.links.orEmpty()
    }

    private val scope = appScope(ioDispatcher, TAG)
    private val resumeRequests = Channel<Unit>(Channel.CONFLATED)

    // Held for a whole approval and a whole resume of the approvals, so that each records what it found before the next
    // one starts. Any other use of the signer holds it for its call. Each sign-in has its own, because a call can
    // outlast its sign-in by minutes.
    private val signerTurns = ConcurrentHashMap<Long, Mutex>()

    // Held for the whole disconnect of an app, by its sign-in and App ID, so that the user's own and a resume's don't
    // end the same access at once.
    private val disconnectTurns = ConcurrentHashMap<Pair<Long, String>, Mutex>()

    private val _approvals = MutableStateFlow(Approvals(signInId = 0L))

    // Read through its sign-in, so nothing of one that ended shows in the next one, even before that writes its own.
    private val approvals: Approvals get() = _approvals.value.of(walletService.signInId.value)

    /** How far the last approval of each app is in this sign-in, by App ID, since the app started. */
    val outcomes: Map<String, AppApprovalOutcome> get() = approvals.last.mapValues { it.value.outcome }

    /** Each time a sign-in ends, and all of its approvals with it: by a sign-out, an identity switch or a wipe. */
    val signInEnds: Flow<Unit> = walletService.signInId.drop(1).map {}

    /**
     * How the approvals of this sign-in ended, each once and as soon as somebody collects this. The end of one that is
     * in [following] is left to its caller.
     */
    val untoldOutcomes: Flow<AppApprovalOutcome> = _approvals.transform { takeUntold().forEach { emit(it) } }

    private val _listChanges = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /**
     * Each time an app joined or a disconnect was finished here, or another installation began or ceased to sign for
     * the identity, so that an open list of the apps is out of date.
     */
    val listChanges = _listChanges.asSharedFlow()

    init {
        // One resume runs at a time in a sign-in. However often it was asked for meanwhile, one more follows: the
        // wallet can be another one by then.
        scope.launch {
            walletService.signInId.collectLatest {
                resumeRequests.receiveAsFlow().collect { scope.launch { resumeOnce() }.join() }
            }
        }
        // Another installation may sign for the identity since its document changed, and only the signer's own work in
        // a resume finds that out. That work can change the document too, so the next look waits. A resume that finds
        // the wallet closed stays due for the next return to the app.
        scope.launch {
            requests.identityUpdates.filter { it > 0 }.collect {
                pubkyRepo.awaitProfileDeletion()
                resume()
                delay(UPDATE_INTERVAL)
            }
        }
    }

    /**
     * Runs [follow], which shows the user the approval of the app [appId] and tells how it ended after [markTold].
     * What it didn't tell, as when it was canceled, comes from [untoldOutcomes] afterwards.
     */
    suspend fun <T> following(appId: String, follow: suspend () -> T): T {
        val signInId = walletService.signInId.value
        updateApprovals(signInId) { it.copy(followed = it.followed + appId) }
        return try {
            follow()
        } finally {
            updateApprovals(signInId) { it.copy(followed = it.followed - appId) }
        }
    }

    /** The caller tells the user how the approval of the app [appId] ended, so nobody else does. */
    fun markTold(appId: String) {
        updateApprovals(walletService.signInId.value) { it.copy(untold = it.untold - appId) }
    }

    /**
     * Waits until the pending approval of the app [appId] ends and returns how. Once the sign-in ended there is nothing
     * to tell any more, so this never returns: the caller stops at [signInEnds].
     */
    suspend fun awaitOutcome(appId: String): AppApprovalOutcome {
        val signInId = walletService.signInId.value
        return _approvals.filter { isCurrent(signInId) }
            .mapNotNull { it.of(signInId).last[appId]?.outcome }
            .first { it != AppApprovalOutcome.PENDING }
    }

    /**
     * Checks that a shop can be approved here by its link [authUrl], does everything slow that has to be ready first,
     * and returns the wallet that approves it. Its pubky is [shownPublicKey], for which the user accepted the link, and
     * no other.
     */
    suspend fun open(authUrl: String, shownPublicKey: String?): Result<PaykitSigningWallet> = runSuspendCatching {
        withContext(ioDispatcher) {
            val publicKey = pubkyRepo.checkExpectedSigner(authUrl).getOrThrow()
            requireShown(publicKey, shownPublicKey)
            // Bitkit itself joins the identity here, before its first shop. Where another app signs, nothing goes on.
            startSigner()
            val wallet = walletService.signingWallet()
            requireShown(wallet.publicKey, publicKey)
            withSigner(wallet) { it.review(authUrl) }.close()
            pubkyService.republishIdentityIfNeeded()
            wallet
        }
    }.onFailure { Logger.warn("Failed to open wallet: '${PaykitWalletService.describe(it)}'", context = TAG) }

    // The wallet of a pubky made in Bitkit stays open when Pubky Ring ended its session, though only Ring signs for it
    // then. While that can't be read nothing is signed either.
    private suspend fun startSigner() {
        walletService.startSigner()
        if (walletService.isSessionRefused()) throw WalletException.NotSigner()
        if (walletService.mayBeSessionRefused()) throw PaykitWalletClosedError()
    }

    /**
     * Lets [shop], which calls itself [clientId], join the identity of [wallet], which [open] returned. The link
     * [authUrl] was reviewed and accepted by the user, so a caller that goes away doesn't cut this short. Once that
     * wallet closed nothing is approved any more.
     */
    suspend fun approve(
        authUrl: String,
        shop: PubkyAuthShop,
        clientId: String,
        wallet: PaykitSigningWallet,
    ): Result<AppApprovalOutcome> = scope.async {
        runSuspendCatching {
            val link = watchOnlyAccountRepo.requestFingerprint(authUrl)
            signerTurn(wallet).withLock {
                updateApprovals(wallet.signInId) { it.begun(shop.appId, link) }
                val outcome = try {
                    approveOnce(wallet, authUrl, link, shop, clientId)
                } finally {
                    watchOnlyAccountRepo.endSetup()
                    // Whatever this approval left open goes on at the next return, though a resume may just have ended.
                    resumeAtNextReturn(wallet.signInId)
                }
                // An earlier approval of the shop stands until here, as this one may have failed.
                outcome.also { recordNewest(wallet, shop.appId, link, it) }
            }
        }.onFailure { Logger.warn("Failed to approve app: '${PaykitWalletService.describe(it)}'", context = TAG) }
    }.await()

    // The user's yes goes to Paykit once, on a review of its own. If saving it failed, Paykit may have kept it all the
    // same, which only a resume tells. With nothing kept the approval failed, and the user decides about another one.
    private suspend fun approveOnce(
        wallet: PaykitSigningWallet,
        authUrl: String,
        link: String,
        shop: PubkyAuthShop,
        clientId: String,
    ): AppApprovalOutcome = callSigner(wallet) { it.review(authUrl) }.use { app ->
        // Not earlier, as a link that isn't approved must not rename an app that is connected.
        saveName(wallet, shop.appId, clientId)
        try {
            // A signer that found its records damaged has used up the review, so the yes goes on with a new one.
            callSigner(wallet, { it.approveApp(app) }) { signer ->
                signer.review(authUrl).use { signer.approveApp(it) }
            }.also { outcome ->
                updateApprovals(wallet.signInId) { it.counting(shop.appId, link, isOpen = !outcome.isOver) }
            }
        } catch (e: WalletException.Storage) {
            Logger.warn("Failed to save an approval: '${PaykitWalletService.describe(e)}'", context = TAG)
            resumeAfterFailedSave(wallet, shop.appId, link) ?: throw e
        } catch (e: WalletException.Recovery) {
            // It approved nothing and used up the review.
            finishStart(wallet, e)
            throw PaykitApprovalAskedAgain()
        }
    }

    // Every review goes through here. The sheet names a shop's rights alone, so a link that asks for the user's files
    // too is refused. Paykit's own folder for a right isn't such a file, and Paykit says what that folder is for. A
    // path without a purpose is the app's own wish.
    private suspend fun PaykitSigner.review(authUrl: String): ReviewedApp {
        val app = reviewApp(authUrl)
        if (app.summary().grantPaths.all { it.purpose != null }) return app
        app.close()
        Logger.warn("Refused an app that asks for the user's files too", context = TAG)
        throw PubkyAuthRequestError.InvalidBitkitClaimCapabilities
    }

    // The pubky may have changed since the user saw it, as when they signed in with another one meanwhile.
    private fun requireShown(publicKey: String, shownPublicKey: String?) {
        if (PubkyPublicKeyFormat.matches(publicKey, shownPublicKey)) return
        Logger.warn("Refused to approve an app for another pubky than shown", context = TAG)
        throw shownPublicKey?.let { PubkyAuthRequestError.SignerMismatch(it.removePrefix("pubky")) }
            ?: PubkyAuthRequestError.RequesterChanged
    }

    // Null when Paykit didn't keep the yes to [link], or when nothing tells.
    private suspend fun resumeAfterFailedSave(
        wallet: PaykitSigningWallet,
        appId: String,
        link: String,
    ): AppApprovalOutcome? {
        val openBefore = _approvals.value.of(wallet.signInId).openBesides(appId, link)
        val resumed = runSuspendCatching { resumeApprovals(wallet) }.getOrElse {
            logFailure("resume app approvals", it)
            updateApprovals(wallet.signInId) { it.mayHaveKept(appId, link) }
            return null
        }
        val (named, others) = resumed.approvals.partition { it.appId.toHex() == appId }
        // They are named in the order of their yes and without a link, so only one more than before is surely this one.
        val isKept = openBefore != null && named.size > openBefore
        if (isKept) {
            report(wallet, resumed.copy(approvals = others + named.dropLast(1)), link, superseded = appId)
        } else {
            report(wallet, resumed, link)
        }
        updateApprovals(wallet.signInId) { it.counting(resumed) }
        return if (isKept) named.last().outcome else null
    }

    /**
     * Whether the identity's apps are offered here: payments are on, and Bitkit has the identity's key or can read the
     * one Pubky Ring shares. Where another app signs for the identity, [loadApps] tells.
     */
    suspend fun canListApps(): Boolean = walletService.hasSignerKey()

    /** Whether the other app that signs for the identity, as [loadApps] found, is the Pubky Ring on this phone. */
    suspend fun isManagedByRing(): Boolean =
        withContext(ioDispatcher) { runSuspendCatching { walletService.ringManagedPubky() } }
            .onFailure { logFailure("read whether Pubky Ring manages the identity", it) }
            .getOrNull() != null

    /** Whether the user can have Bitkit manage the identity again, see [PaykitWalletService.canManageHere]. */
    suspend fun canManageHere(): Boolean =
        withContext(ioDispatcher) { runSuspendCatching { walletService.canManageHere() } }
            .onFailure { logFailure("read whether Bitkit can manage the identity", it) }
            .getOrDefault(false)

    /** Has Bitkit manage the identity and its apps in place of the app or device that does, on the user's tap. */
    suspend fun manageHere(): Result<Unit> = runSuspendCatching {
        withContext(ioDispatcher + NonCancellable) {
            walletService.manageHere()
            // An app that is left out by it loses its homeserver access now, not at the next return to the app.
            resume()
        }
    }.onFailure { logFailure("manage the identity here", it) }

    /** The identity's apps, this device's own first. A disconnected app stays until all of its access has ended. */
    suspend fun loadApps(): Result<List<PaykitAuthorizedApp>> = runSuspendCatching {
        withContext(ioDispatcher) {
            startSigner()
            val wallet = walletService.signingWallet()
            val apps = runSuspendCatching { withSigner(wallet) { it.listedApps() } }
                .getOrElse { throw listError(it) }
            val ownAppId = walletService.appId()
            val names = pubkyStore.data.first().authorizedAppNames[wallet.identity()].orEmpty()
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

    // Paykit lists the apps from this device's own records, so this code says that a takeover was cut off, which only
    // [manageHere] finishes. The other calls of the signer, also those that can come before the list, get the same code
    // from a server without an answer, so it is told apart right here.
    private suspend fun PaykitSigner.listedApps(): List<AppSummaryView> = try {
        apps()
    } catch (e: WalletException.RetryLater) {
        throw if (e.failure.code() == UNAVAILABLE_CODE) TakeoverCutOffError(e) else e
    }

    private suspend fun listError(error: Throwable): Throwable = when {
        error !is TakeoverCutOffError -> walletService.signerError(error)
        walletService.canManageHere() -> WalletException.NotSigner()
        else -> error.unavailable
    }

    /**
     * Ends the access of the app [appId] for good, and tells whether nothing of it is left. It fails only while the app
     * is still connected: what is left after that is done by [resume].
     */
    suspend fun disconnect(appId: String): Result<Boolean> = runSuspendCatching {
        // The user confirmed it, so a closed screen doesn't cut it short.
        withContext(ioDispatcher + NonCancellable) {
            startSigner()
            val wallet = walletService.signingWallet()
            disconnectTurn(wallet, appId).withLock { endAccess(wallet, appId) }.also {
                if (!it) resumeAtNextReturn(wallet.signInId)
                // The list may have been opened anew meanwhile.
                _listChanges.tryEmit(Unit)
            }
        }
    }.onFailure { logFailure("disconnect app", it) }

    /**
     * Finishes the approvals and disconnects a restart or a lost connection cut short, with no screen waiting for it.
     */
    fun resume() {
        resumeRequests.trySend(Unit)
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
            _approvals.first { approvals.isPending }
            delay(PENDING_INTERVAL)
            if (approvals.isPending) resume()
        }
    }

    @VisibleForTesting
    internal fun isResumeDue(): Boolean {
        val last = approvals.resumedAt ?: return true
        return clock.nowMs() !in last..<last + RESUME_INTERVAL.inWholeMilliseconds
    }

    @VisibleForTesting
    internal suspend fun resumeOnce() {
        val signInId = walletService.signInId.value
        val leftOpenBefore = updateApprovals(signInId) { it.copy(resumedAt = null) }.leftOpen
        // The pubky's own key ends or publishes nothing by itself while Pubky Ring has to approve Bitkit first. Another
        // installation may sign by now, and what is left here is due again after that.
        if (walletService.mayBeSessionRefused()) return
        val startedAt = clock.nowMs()
        val areApprovalsFinished = attempt("resume app approvals") { finishApprovals() }
        // Once more, as Ring can have ended Bitkit's sign-in meanwhile.
        if (walletService.mayBeSessionRefused()) return
        val areDisconnectsFinished = attempt("finish disconnecting apps") { finishDisconnects() }
        if (!areApprovalsFinished || !areDisconnectsFinished) return
        updateApprovals(signInId) { if (it.leftOpen == leftOpenBefore) it.copy(resumedAt = startedAt) else it }
    }

    private fun isCurrent(signInId: Long) = signInId == walletService.signInId.value

    private fun Approvals.of(signInId: Long) = takeIf { it.signInId == signInId } ?: Approvals(signInId)

    private fun resumeAtNextReturn(signInId: Long) {
        updateApprovals(signInId) { it.copy(resumedAt = null, leftOpen = it.leftOpen + 1) }
    }

    private fun takeUntold(): List<AppApprovalOutcome> {
        val before = _approvals.getAndUpdate {
            if (isCurrent(it.signInId)) it.copy(untold = it.untold.intersect(it.followed.toSet())) else it
        }
        if (!isCurrent(before.signInId)) return emptyList()
        return (before.untold - before.followed.toSet()).mapNotNull { before.last[it]?.outcome }
    }

    // An earlier approval of the app that is pending goes on, though its last one ended.
    private suspend fun recordNewest(
        wallet: PaykitSigningWallet,
        appId: String,
        link: String,
        outcome: AppApprovalOutcome,
    ) {
        val before = updateApprovals(wallet.signInId) {
            val isEarlierPending = it.last[appId]?.outcome == AppApprovalOutcome.PENDING
            it.copy(
                unapproved = it.unapproved - appId,
                doubtful = it.doubtful - appId,
                isUnfinished = it.isUnfinished || isEarlierPending && outcome != AppApprovalOutcome.PENDING,
            )
        }
        val earlierLinks = before.last[appId]?.takeIf { it.link == link }?.links.orEmpty()
        val links = earlierLinks + before.unapproved[appId].orEmpty() + link
        if (outcome == AppApprovalOutcome.COMPLETED) {
            // No link waits after this one, also when the sign-in ended meanwhile.
            finishSetup(appId, wallet.publicKey)
            _listChanges.tryEmit(Unit)
        }
        record(wallet, appId, LastApproval(links, outcome), isNews = true)
    }

    // Only in the signer's turn, so that nothing overwrites a later outcome.
    private fun record(wallet: PaykitSigningWallet, appId: String, approval: LastApproval, isNews: Boolean) {
        val outcome = approval.outcome
        updateApprovals(wallet.signInId) {
            it.copy(
                last = it.last + (appId to approval),
                untold = when {
                    outcome == AppApprovalOutcome.PENDING -> it.untold - appId
                    isNews -> it.untold + appId
                    else -> it.untold
                },
            )
        }
    }

    private fun lastApproval(wallet: PaykitSigningWallet, appId: String): LastApproval? =
        _approvals.value.of(wallet.signInId).last[appId]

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
        return signerTurn(wallet).withLock {
            val resumed = try {
                resumeApprovals(wallet) { pubkyService.republishIdentityIfNeeded() }
            } catch (e: WalletException.NotSigner) {
                noteSigner(wallet, isElsewhere = true)
                throw e
            }
            report(wallet, resumed)
            recordUnnamed(wallet, resumed)
            updateApprovals(wallet.signInId) { it.counting(resumed) }
            resumed.periodicWorkError == null && resumed.approvals.none { it.outcome == AppApprovalOutcome.PENDING }
        }
    }

    // After a restore too, when this device doesn't know which of them it had finished.
    private suspend fun finishDisconnects(): Boolean {
        val wallet = walletService.signingWallet()
        val finished = finishedDisconnects(wallet)
        val areFinished = withSigner(wallet) { it.apps() }
            .filter { it.isRevoked() && it.appId.toHex() !in finished }
            .map { app -> attempt("finish disconnecting an app") { finishDisconnect(wallet, app.appId.toHex()) } }
        if (areFinished.any { it }) _listChanges.tryEmit(Unit)
        return areFinished.all { it }
    }

    // The user's own disconnect may have finished it while this waited for its turn.
    private suspend fun finishDisconnect(wallet: PaykitSigningWallet, appId: String): Boolean =
        disconnectTurn(wallet, appId).withLock { appId in finishedDisconnects(wallet) || endAccess(wallet, appId) }

    private fun disconnectTurn(wallet: PaykitSigningWallet, appId: String) =
        disconnectTurns.getOrPut(wallet.signInId to appId) { Mutex() }

    private suspend fun finishedDisconnects(wallet: PaykitSigningWallet): Set<String> =
        pubkyStore.data.first().disconnectedApps[wallet.identity()].orEmpty()

    private fun PaykitSigningWallet.identity() = PubkyPublicKeyFormat.canonicalized(publicKey) ?: publicKey

    // Only in its turn. Each step can be repeated, so a disconnect that was cut short starts over. None is made once
    // the wallet closed.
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
        val isOurs = error !is WalletException.NotSigner && error !is WalletException.SignerRestoreRequired &&
            error !is PaykitSignerRestoreUsed
        val app = if (isOurs) findRevoked(wallet, appId) else null
        if (app == null) throw error
        logFailure("finish removing an app", error)
        val isOver = error is WalletException.ApprovalRefused && isOwnRemoved(wallet, app)
        RevokedApp(if (isOver) app.standing else AppStandingView.Revoking(atDispatch = false), app.appRecordPath)
    }

    // Paykit refuses to remove Bitkit's own apps, also the one before this one, whose records the wallet's store has.
    // Once that one is listed as removed, nothing of it is left but its grants.
    private fun isOwnRemoved(wallet: PaykitSigningWallet, app: AppSummaryView): Boolean =
        app.standing is AppStandingView.Removed && walletService.removedAppId(wallet.publicKey) == app.appId.toHex()

    private suspend fun findRevoked(wallet: PaykitSigningWallet, appId: String): AppSummaryView? =
        runSuspendCatching { withSigner(wallet) { it.apps() } }
            .getOrNull()
            ?.find { it.appId.toHex() == appId && it.isRevoked() }

    // Without it the app is listed by its App ID alone, so failing to keep it stops nothing. It is kept in the open
    // wallet, as saveDisconnected does.
    private suspend fun saveName(wallet: PaykitSigningWallet, appId: String, clientId: String) {
        runSuspendCatching {
            wallet.run {
                val identity = wallet.identity()
                pubkyStore.update {
                    val names = it.authorizedAppNames[identity].orEmpty() + (appId to clientId)
                    it.copy(authorizedAppNames = it.authorizedAppNames + (identity to names))
                }
            }
        }.onFailure { Logger.warn("Failed to save an app's name", it, context = TAG) }
    }

    /**
     * Marks the account the seller [publicKey] shared with the shop [appId] as set up. The shop has joined even when
     * that fails, and its next link goes on with an account whose setup didn't finish.
     */
    suspend fun finishSetup(appId: String, publicKey: String) =
        finishSetup(appId, publicKey) { watchOnlyAccountRepo.finishSetup(it) }

    private suspend fun finishSetup(appId: String, publicKey: String, finish: suspend (WatchOnlyAccountShop) -> Unit) {
        val shop = WatchOnlyAccountShop.of(appId, publicKey) ?: return
        runSuspendCatching { finish(shop) }
            .onFailure { Logger.error("Failed to finish the setup of a shop's account", it, context = TAG) }
    }

    // None of [resumed] is surely that of [link], whose call resumed them, also when it was open before. The app
    // [superseded] has a newer approval, so how its last one ended isn't told.
    private suspend fun report(
        wallet: PaykitSigningWallet,
        resumed: ResumedAppApprovals,
        link: String? = null,
        superseded: String? = null,
    ) {
        val error = resumed.periodicWorkError
        if (error != null) {
            Logger.warn("Failed to keep apps up to date: '${PaykitWalletService.describe(error)}'", context = TAG)
        }
        // Any other error, as without a connection, tells nothing of who signs.
        if (error == null || error is WalletException.NotSigner) noteSigner(wallet, isElsewhere = error != null)
        updateApprovals(wallet.signInId) { it.settled(resumed.approvals) }
        // Paykit goes on with each link of an app and names them in the order the user accepted them. Only the last one
        // is shown and told, because the user started anew with it.
        resumed.approvals.groupBy({ it.appId.toHex() }, { it.outcome }).forEach { (appId, outcomes) ->
            val last = lastApproval(wallet, appId)
            val outcome = outcomes.last().takeUnless { last?.isOver == true }
            val earlier = if (outcome == null) outcomes else outcomes.dropLast(1)
            if (AppApprovalOutcome.COMPLETED in earlier) finishSetup(wallet, appId, isLast = false)
            if (outcome == AppApprovalOutcome.COMPLETED) {
                finishSetup(wallet, appId, isLast = link == null || last?.link != link)
            }
            if (outcome == null || appId == superseded) return@forEach
            // Paykit names an unconfirmed approval again at every resume, for an hour.
            val isNews = outcome != last?.outcome
            record(wallet, appId, LastApproval(last?.links.orEmpty(), outcome), isNews)
        }
    }

    private fun noteSigner(wallet: PaykitSigningWallet, isElsewhere: Boolean) {
        val before = updateApprovals(wallet.signInId) { it.copy(isSignedElsewhere = isElsewhere) }
        if (before.isSignedElsewhere != isElsewhere) _listChanges.tryEmit(Unit)
    }

    // The app [appId] joined by its last approval or an earlier one, and has what was shared for that.
    private suspend fun finishSetup(wallet: PaykitSigningWallet, appId: String, isLast: Boolean) {
        val waitingLinks = _approvals.value.of(wallet.signInId).waitingLinks(appId, isLast)
        finishSetup(appId, wallet.publicKey) {
            if (waitingLinks.isEmpty()) {
                watchOnlyAccountRepo.finishSetup(it)
            } else {
                watchOnlyAccountRepo.finishEarlierSetup(it, waitingLinks)
            }
        }
        _listChanges.tryEmit(Unit)
    }

    // Paykit names every approval it goes on with. A pending one it no longer names ended in a call that failed, so
    // nothing tells whether the app joined.
    private suspend fun recordUnnamed(wallet: PaykitSigningWallet, resumed: ResumedAppApprovals) {
        val named = resumed.approvals.map { it.appId.toHex() }.toSet()
        val unnamed = _approvals.value.of(wallet.signInId).last
            .filter { (appId, last) -> last.outcome == AppApprovalOutcome.PENDING && appId !in named }
        unnamed.forEach { (appId, last) ->
            record(wallet, appId, last.copy(outcome = AppApprovalOutcome.UNCONFIRMED), isNews = true)
        }
    }

    private suspend fun <T> withSigner(wallet: PaykitSigningWallet, block: suspend (PaykitSigner) -> T): T =
        signerTurn(wallet).withLock { callSigner(wallet, block) }

    private fun signerTurn(wallet: PaykitSigningWallet) = signerTurns.getOrPut(wallet.signInId) { Mutex() }

    // The periodic work of a resume can find the signer's records damaged after the approvals went on. It is made up
    // for once they are repaired. The approvals that ended aren't named again then.
    private suspend fun resumeApprovals(
        wallet: PaykitSigningWallet,
        prepare: suspend () -> Unit = {},
    ): ResumedAppApprovals {
        val resume: suspend (PaykitSigner) -> ResumedAppApprovals = {
            prepare()
            it.resumeAppApprovals()
        }
        val resumed = callSigner(wallet, resume)
        val isDamaged = resumed.periodicWorkError is WalletException.SignerRestoreRequired
        // After any other error, as without a network, another phone may be the signer by now, whose ID the backup
        // may hold already.
        if (isDamaged || resumed.periodicWorkError == null) walletService.keepSignerId(wallet, resumed.signerId)
        if (!isDamaged) return resumed
        return runSuspendCatching {
            whileInUse { walletService.repairSigner(wallet) }
            val again = whileInUse { walletService.withSigner(wallet, resume) }
            again.copy(approvals = resumed.approvals.filter { it.outcome.isOver } + again.approvals)
        }.getOrElse {
            logFailure("repair the signer", it)
            resumed
        }
    }

    // The signer does nothing before a start of the account that was cut off is finished, so the call is made once more
    // after that.
    private suspend fun <T> callSigner(wallet: PaykitSigningWallet, block: suspend (PaykitSigner) -> T): T {
        try {
            return callSigner(wallet, block, again = block)
        } catch (e: WalletException.Recovery) {
            finishStart(wallet, e)
        }
        return whileInUse { walletService.withSigner(wallet, block) }
    }

    // Throws [refused] unless it only waits for that start, or why the start couldn't be finished.
    private suspend fun finishStart(wallet: PaykitSigningWallet, refused: WalletException.Recovery) {
        if (!PaykitWalletService.isStartUnfinished(refused)) throw refused
        Logger.warn("Finishing a start of the Paykit account that was cut off", context = TAG)
        walletService.finishAccountStart(wallet)
    }

    // Paykit did nothing of a call that found the signer's records damaged. So the call is made once more after their
    // repair, as [again] where the first one used something up.
    private suspend fun <T> callSigner(
        wallet: PaykitSigningWallet,
        block: suspend (PaykitSigner) -> T,
        again: suspend (PaykitSigner) -> T,
    ): T {
        try {
            return whileInUse { walletService.withSigner(wallet, block) }
        } catch (e: WalletException.SignerRestoreRequired) {
            Logger.warn("Failed to sign: '${PaykitWalletService.describe(e)}'", context = TAG)
        }
        whileInUse { walletService.repairSigner(wallet) }
        return whileInUse { walletService.withSigner(wallet, again) }
    }

    // Paykit runs one signer call at a time. One that found the signer busy did nothing, so it is made again for as
    // long as the wallet is open.
    private suspend fun <T> whileInUse(call: suspend () -> T): T {
        while (true) {
            try {
                return call()
            } catch (e: WalletException.Storage) {
                if (e.failure !is StorageException.InUse) throw e
            }
            delay(IN_USE_DELAY)
        }
    }
}

private val AppApprovalOutcome.isOver
    get() = this == AppApprovalOutcome.COMPLETED || this == AppApprovalOutcome.DROPPED
