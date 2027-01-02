package to.bitkit.services.paykit

import android.content.Context
import android.os.SystemClock
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.WalletException
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.App
import to.bitkit.data.SettingsStore
import to.bitkit.data.backup.PaykitWalletBackupStore
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.isScreenLocked
import to.bitkit.ext.runSuspendCatching
import to.bitkit.fcm.wakeForegroundInfo
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.repositories.PubkyIdentityReadiness
import to.bitkit.repositories.PubkyRepo
import to.bitkit.ui.ID_NOTIFICATION_PAYKIT_WAKE
import to.bitkit.ui.areNotificationsEnabled
import to.bitkit.ui.screens.paymentrequests.PaykitNotifiedRequests
import to.bitkit.ui.screens.paymentrequests.PaykitShownRequests
import to.bitkit.ui.screens.paymentrequests.PaymentRequestPresenter
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.seconds

/**
 * What a push wake found: the [requests], the keys of all that are [listed], also of those left out of them, as of a
 * blocked contact, and the [offers], null while they can't be read. With [hasAll] no key is missing. The keys
 * in [mayBeCovered] are waiting for a retry to tell whether an Allowance pays them. One that
 * [isEarly] was read right after the app closed the wallet, which is only for an unlocked phone without a PIN.
 */
data class PaykitWakeRead(
    val requests: List<PaykitIncomingRequest>,
    val listed: Set<String> = emptySet(),
    val hasAll: Boolean = false,
    val offers: PaykitWakeOffers? = null,
    val mayBeCovered: Set<String> = emptySet(),
    val isEarly: Boolean = false,
    /** Request outcomes before filtering payments in doubt or ones that cannot open. */
    val endedBalanceNotices: Set<String> = requests.endedBalanceNotices(),
) {
    internal fun settledBalanceNotices(posted: Set<String>): Set<String> = posted.filterTo(mutableSetOf()) { key ->
        key in endedBalanceNotices || (hasAll && key !in listed && requests.none { it.key == key })
    }

    companion object {
        /** How long a wallet may take to read the message a wake is for and list the requests. */
        val TIMEOUT = 20.seconds

        /**
         * How long each read may take that the requests can be told without. All of them end within the minute that
         * Android gives the job of a wake at least.
         */
        val REST_TIMEOUT = 5.seconds

        /**
         * Reads each in its own time, null without the [requests]. What follows never costs those: neither which of
         * them [unpaid] leaves to the user nor the [offers].
         */
        suspend fun inTime(
            requests: suspend () -> PaykitWakeRead?,
            unpaid: suspend (PaykitWakeRead) -> PaykitWakeRead,
            offers: suspend () -> PaykitWakeOffers?,
        ): PaykitWakeRead? {
            val read = unpaid(withTimeoutOrNull(TIMEOUT) { requests() } ?: return null)
            // The subscriptions, the Allowances and who is blocked.
            return read.copy(offers = withTimeoutOrNull(REST_TIMEOUT * 3) { offers() })
        }
    }
}

/**
 * The offers a push wake found, the [allowances] only while they are on, and the keys of all that are still [open],
 * also of those a blocked contact made. For [hasAll] see [PaykitListedAllowances].
 */
data class PaykitWakeOffers(
    val subscriptions: PaykitOfferList,
    val allowances: PaykitOfferList?,
    val open: Set<String>,
    val hasAll: Boolean,
) {
    /** Whether the offer of [key] is over for good, so that it can't wait again. */
    fun isOver(key: String): Boolean =
        key !in open && (subscriptions.isOver(key) || allowances?.isOver(key) == true)
}

/**
 * Tells the user about new payment requests, subscriptions and Allowances once the push relay woke Bitkit, which it
 * does for any Paykit message: one notification for each that waits for the user, unless its sheet was shown or it was
 * notified before. It pays and accepts nothing. A tap opens the sheet.
 */
@Singleton
class PaykitRequestCheck @Inject constructor(
    @ApplicationContext private val context: Context,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val settingsStore: SettingsStore,
    private val pubkyRepo: PubkyRepo,
    private val walletService: PaykitWalletService,
    private val requests: PaykitWalletRequests,
    private val shownRequests: PaykitShownRequests,
    private val notifiedRequests: PaykitNotifiedRequests,
    private val walletBackup: PaykitWalletBackupStore,
    private val notifications: PaykitRequestNotifications,
) {
    companion object {
        private const val TAG = "PaykitRequestCheck"
    }

    // One check at a time, so no two notify the same request.
    private val checkMutex = Mutex()

    // Held while a check notifies and saves what it notified, so a wipe waits for no more than that.
    private val notifyMutex = Mutex()

    // Moved on by a wipe, which ends a check under way: what it read belongs to the wallet before the wipe.
    private var generation = 0

    // When the last check that ended well began: it read what every earlier wake was for.
    private var checkedAtMs = 0L

    // On screen, the app reads its feed and opens new requests itself.
    private val isOnScreen: Boolean get() = App.currentActivity?.hasStartedActivity == true

    /**
     * Checks for a wake that came [wokenAtMs] after the phone started. Fails when Paykit couldn't be read, so that the
     * caller can try again.
     */
    suspend operator fun invoke(wokenAtMs: Long): Result<Unit> = withContext(ioDispatcher) {
        runSuspendCatching {
            checkMutex.withLock {
                if (wokenAtMs < checkedAtMs) return@withLock
                val startedAtMs = SystemClock.elapsedRealtime()
                check()
                checkedAtMs = startedAtMs
            }
        }.recoverCatching {
            // The check may be what found that another phone goes on with the wallet: no next try reads more.
            if (!requests.isWalletPaused) throw it
        }.onFailure {
            Logger.warn("Failed to check payment requests: '${PaykitWalletService.describe(it)}'", context = TAG)
        }
    }

    /** Ends a check under way for the wallet being wiped, so that none notifies or saves anything after the wipe. */
    suspend fun resetForWipe() = notifyMutex.withLock { generation++ }

    private suspend fun check() {
        val session = notifications.generation
        val started = notifyMutex.withLock { generation }
        if (!notifications.isEnabled || isOnScreen) return
        if (!settingsStore.data.first().notificationsGranted || !context.areNotificationsEnabled()) return
        // Not while Paykit is off or nobody is signed in, nor while another phone goes on with the wallet, whose
        // requests that one answers.
        if (!walletService.canOpen() || requests.isWalletPaused) return
        if (pubkyRepo.awaitIdentityReady() == PubkyIdentityReadiness.Missing) return
        val identity = checkNotNull(pubkyRepo.publicKey.value) { "The Pubky session couldn't be restored" }
        val wake = Wake(identity, session, started)
        val shown = shownRequests.load(identity)
        var saved = notifiedRequests.load(identity)
        // The reminders go by the subscriptions instead.
        val posted = notifications.posted().filterNot(PaykitIncomingRequest::isPeriod).toSet()
        val postedOffers = notifications.postedOffers()
        val postedInsufficient = withBalanceNotice { notifications.postedInsufficientBalance() }.orEmpty()
        var sent = emptySet<String>()
        val read = read(allowed = { canReadAfterShutdown(identity, session, started) }) { opened, checked ->
            // Save new requests before waiting for unrelated offers, so a retry can't repeat them.
            val new = PaymentRequestPresenter.unshown(checked.requests, shown + saved)
            if (new.isEmpty()) return@read true
            saved = wake.post(checked, opened, saved) {
                new.forEach { notifications.post(it, nameOf(it.payee)) }
                sent = new.map { it.key }.toSet()
                saved + sent
            } ?: return@read false
            // A failed save is made again now: a check cancelled while it reads the offers would post the alerts again.
            if (!saved.containsAll(sent)) {
                saved = wake.post(checked, opened, saved) { saved + sent } ?: return@read false
            }
            true
        } ?: return
        val notified = saved + sent
        val reviewed = reviewedOffers(identity)
        val kept = notified.filter { isLeft(it, read, read.offers) }.toSet()
        val incoming = read.requests
        val new = PaymentRequestPresenter.unshown(incoming, shown + notified)
        wake.post(read, opened = null, saved) { offerLists ->
            // Without what was reviewed before none is new for sure.
            val newOffers = offerLists.flatMap { it.waiting }
                .filter { reviewed != null && !it.isHeld && it.key !in notified && it.key !in reviewed }
            removeSettled(posted + sent, read)
            withBalanceNotice {
                notifications.removeInsufficientBalance(read.settledBalanceNotices(postedInsufficient))
            }
            new.forEach { notifications.post(it, nameOf(it.payee)) }
            offerLists.forEach { notifications.removeSettledOffers(postedOffers, it) }
            newOffers.forEach { notifications.post(it, nameOf(it.counterparty)) }
            kept + new.map { it.key } + newOffers.map { it.key }
        } ?: return
        // What was read doesn't wait for the rest, which the next try tells.
        check(read.hasAll && read.mayBeCovered.isEmpty() && read.offers?.hasAll == true && reviewed != null) {
            "Not all requests and offers could be read"
        }
    }

    private fun removeSettled(posted: Set<String>, read: PaykitWakeRead) {
        val checked = posted.filter { read.hasAll || it in read.listed }.toSet()
        val left = read.requests.filterNot {
            it.status == PaykitIncomingRequest.Status.PAYABLE && it.awaitsAutomaticPayment &&
                it.key !in read.mayBeCovered
        }
        notifications.removeSettled(checked, left)
    }

    private inner class Wake(private val identity: String, private val session: Int, private val started: Int) {
        suspend fun post(
            read: PaykitWakeRead,
            opened: NativeWallet?,
            saved: Set<String>,
            postAlerts: (List<PaykitOfferList>) -> Set<String>,
        ): Set<String>? {
            if (!settingsStore.data.first().notificationsGranted || !context.areNotificationsEnabled()) return null
            return notifyMutex.withLock {
                // They can be off since the read. Then none waits.
                val allowances = read.offers?.allowances?.takeIf { settingsStore.areAllowancesEnabled.first() }
                    ?: PaykitOfferList(PaykitOffer.Kind.ALLOWANCE)
                val isPinEnabled = read.isEarly && settingsStore.data.first().isPinEnabled
                if (requests.isWalletPaused) return null
                // Wiped, signed out or switched meanwhile: these are not the user's any more.
                if (generation != started || pubkyRepo.publicKey.value != identity || isOnScreen) return null
                check(opened == null || opened === walletService.nativeWallet) { "The wallet changed during the read" }
                // Locked since the early read: the next check tells it, as if there had been no early one.
                check(!read.isEarly || (!isPinEnabled && !context.isScreenLocked)) {
                    "The phone was locked during an early check"
                }
                val offerLists = read.offers?.let { listOf(it.subscriptions, allowances) }.orEmpty()
                // A sign-out either clears these posts or gets here first and prevents them.
                val told = synchronized(notifications) {
                    if (session != notifications.generation) return null
                    postAlerts(offerLists)
                }
                if (told != saved) {
                    runSuspendCatching { notifiedRequests.save(identity, told) }
                        .getOrElse {
                            Logger.warn("Failed to save the notified payment requests", it, context = TAG)
                            return@withLock saved
                        }
                }
                told
            }
        }
    }

    // Whether what [key] was notified for is still there, as the shown ones are kept: it can wait again without being
    // new, once its contact isn't blocked any more or Allowances are on again.
    private fun isLeft(key: String, read: PaykitWakeRead, offers: PaykitWakeOffers?): Boolean =
        if (PaykitOffer.kindOf(key) == null) !read.hasAll || key in read.listed else offers?.isOver(key) != true

    // Those whose review opened before, by notification key. Without them none is told, as with the shown requests.
    private suspend fun reviewedOffers(identity: String): Set<String>? = runSuspendCatching {
        val key = checkNotNull(PubkyPublicKeyFormat.toBytes(identity)) { "The identity isn't a pubky" }
        val backup = walletBackup.load()
        backup.presentedSubscriptions(key).map { PaykitOffer.key(PaykitOffer.Kind.SUBSCRIPTION, it) }.toSet() +
            backup.presentedAllowances(key).map { PaykitOffer.key(PaykitOffer.Kind.ALLOWANCE, it) }
    }.onFailure { Logger.warn("Failed to read the shown proposals", it, context = TAG) }.getOrNull()

    private suspend fun canReadAfterShutdown(identity: String, session: Int, started: Int): Boolean {
        if (!walletService.canOpen()) return false
        val settings = settingsStore.data.first()
        if (!settings.notificationsGranted || settings.isPinEnabled) return false
        if (notifyMutex.withLock { generation != started }) return false
        return context.areNotificationsEnabled() && !isOnScreen && !requests.isWalletPaused &&
            notifications.generation == session && pubkyRepo.publicKey.value == identity &&
            !context.isScreenLocked
    }

    // An open wallet, as while the node runs in the background, reads its feed again for this. A closed one opens for
    // this alone.
    private suspend fun read(
        allowed: suspend () -> Boolean,
        onRequests: suspend (NativeWallet, PaykitWakeRead) -> Boolean,
    ): PaykitWakeRead? {
        val signIn = walletService.currentSignIn
        val opened = walletService.nativeWallet
        if (opened == null) {
            val closingForBackground = walletService.isClosingForBackground
            walletService.openForWake()?.let { return it }
            if ((closingForBackground || walletService.isClosingForBackground) &&
                signIn != null && walletService.currentSignIn == signIn
            ) {
                walletService.readAfterShutdown(closed = null, signIn = signIn, allowed = allowed)?.let { return it }
            }
            error("Paykit couldn't be opened")
        }
        return runSuspendCatching { readOpen(opened, onRequests) }.getOrElse {
            val wasClosed = it is WalletException.Closed || it is PaykitWalletClosedError ||
                (it is IllegalStateException && walletService.nativeWallet == null)
            if (!wasClosed || signIn == null || walletService.currentSignIn != signIn ||
                walletService.nativeWallet != null
            ) {
                throw it
            }
            walletService.readAfterShutdown(opened, signIn, allowed) ?: throw it
        }
    }

    private suspend fun readOpen(
        opened: NativeWallet,
        onRequests: suspend (NativeWallet, PaykitWakeRead) -> Boolean,
    ): PaykitWakeRead? {
        var canContinue = true
        val read = PaykitWakeRead.inTime(
            requests = {
                // The store can still list requests that were paid or withdrawn since.
                walletService.awaitWakeRead()
                val received = requests.receivedRead()
                PaykitWakeRead(
                    requests = received.requests,
                    listed = received.listed,
                    hasAll = received.hasAll,
                    endedBalanceNotices = received.requests.endedBalanceNotices() + received.blocked,
                )
            },
            unpaid = { read ->
                walletService.unpaidOnWake(opened, read, requests.triedRequests()).also {
                    canContinue = onRequests(opened, it)
                }
            },
            offers = { if (canContinue) walletService.offersOnWake(opened) else null },
        )
        if (!canContinue) return null
        checkNotNull(read) { "Paykit's feed wasn't read in time" }
        check(opened === walletService.nativeWallet) { "The wallet changed during the read" }
        // The same read lists one-time keys, including blocked payees. Periods have separate reminders.
        return read
    }

    private fun nameOf(publicKey: String): String =
        pubkyRepo.contacts.value.firstOrNull { PubkyPublicKeyFormat.matches(it.publicKey, publicKey) }?.name
            ?: PubkyPublicKeyFormat.display(publicKey)
}

/** Whether [data] is the push relay's wake. It says nothing but that a Paykit message came. */
internal fun isPaykitWake(data: Map<String, String>): Boolean = data["type"] == "wake" && data["v"] == "1"

/** Runs [PaykitRequestCheck] for a relay's push, as an expedited job, so `onMessageReceived` returns at once. */
@HiltWorker
class PaykitRequestCheckWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val checkRequests: PaykitRequestCheck,
) : CoroutineWorker(appContext, params) {
    companion object {
        const val WORK_NAME = "paykit-request-check"
        const val KEY_WOKEN_AT = "woken_at"

        /** Runs for one push before it is given up. Opening the app shows the request all the same. */
        private const val MAX_RUNS = 3

        /** A push that comes during a check adds one after it, which may have read the feed just before. */
        fun enqueue(workManager: WorkManager) {
            val request = OneTimeWorkRequestBuilder<PaykitRequestCheckWorker>()
                .setInputData(workDataOf(KEY_WOKEN_AT to SystemClock.elapsedRealtime()))
                .setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED))
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()
            workManager.enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }
    }

    override suspend fun doWork(): Result = checkRequests(inputData.getLong(KEY_WOKEN_AT, Long.MAX_VALUE)).fold(
        onSuccess = { Result.success() },
        // Given up as done, since a failure would take the checks waiting behind this one with it.
        onFailure = { if (runAttemptCount + 1 < MAX_RUNS) Result.retry() else Result.success() },
    )

    override suspend fun getForegroundInfo(): ForegroundInfo =
        applicationContext.wakeForegroundInfo(ID_NOTIFICATION_PAYKIT_WAKE)
}
