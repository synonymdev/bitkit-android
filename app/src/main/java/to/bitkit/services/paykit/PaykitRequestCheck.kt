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
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.App
import to.bitkit.data.SettingsStore
import to.bitkit.di.IoDispatcher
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
 * Tells the user about new payment requests once the push relay woke Bitkit, which it does for any Paykit message: one
 * notification for each request that waits for the user, unless its sheet was shown or it was notified before. It pays
 * nothing. A tap opens the request.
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
    private val notifications: PaykitRequestNotifications,
) {
    companion object {
        private const val TAG = "PaykitRequestCheck"

        /** How long an open wallet may take to read the message a wake is for. */
        val READ_TIMEOUT = 20.seconds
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
        // Not while Paykit is off or nobody is signed in.
        if (!walletService.canOpen()) return
        if (pubkyRepo.awaitIdentityReady() == PubkyIdentityReadiness.Missing) return
        val identity = checkNotNull(pubkyRepo.publicKey.value) { "The Pubky session couldn't be restored" }
        val notified = notifiedRequests.load(identity)
        val known = shownRequests.load(identity) + notified
        val posted = notifications.posted()
        val incoming = incomingRequests(known, notified.isNotEmpty() || posted.isNotEmpty())
        if (!settingsStore.data.first().notificationsGranted || !context.areNotificationsEnabled()) return
        notifyMutex.withLock {
            if (requests.isWalletPaused) return
            // Wiped, signed out or switched meanwhile: these are not the user's any more.
            if (generation != started || pubkyRepo.publicKey.value != identity || isOnScreen) return
            val new = PaymentRequestPresenter.unshown(incoming, known)
            // A sign-out either clears these posts or gets here first and prevents them.
            synchronized(notifications) {
                if (session != notifications.generation) return
                notifications.removeSettled(posted, incoming)
                new.forEach(::notify)
            }
            // Only what the wallet still lists is kept, as with the shown ones.
            val kept = notified.intersect(incoming.mapTo(mutableSetOf()) { it.key }) + new.map { it.key }
            if (kept == notified) return
            runSuspendCatching { notifiedRequests.save(identity, kept) }
                .onFailure { Logger.warn("Failed to save the notified payment requests", it, context = TAG) }
        }
    }

    // An open wallet, as while the node runs in the background, reads its feed itself, so this waits for what that
    // brings. A closed one opens for this alone.
    private suspend fun incomingRequests(known: Set<String>, mayForget: Boolean): List<PaykitIncomingRequest> {
        val opened = walletService.nativeWallet
            ?: return checkNotNull(walletService.openForWake()) { "Paykit couldn't be opened" }
        var incoming: List<PaykitIncomingRequest>? = null
        withTimeoutOrNull(READ_TIMEOUT) {
            requests.changes.onSubscription { emit(Unit) }.first {
                // Until the feed was read, the store can still list requests that were paid or withdrawn since.
                requests.isSynced && unpaidRequests().let {
                    incoming = it
                    PaymentRequestPresenter.unshown(it, known).isNotEmpty()
                }
            }
        }
        val read = checkNotNull(incoming) { "Paykit's feed wasn't read in time" }
        // A missing record might still be payable. Never clear alerts or their keys on a partial list.
        if (mayForget && requests.listedKeys() == null) throw PaykitRequestsError.RecordsNotListed()
        check(opened === walletService.nativeWallet) { "The wallet changed during the read" }
        return read
    }

    private suspend fun unpaidRequests(): List<PaykitIncomingRequest> {
        val incoming = requests.incomingRequests()
        val checks = walletService.warnedPayments()
        return incoming.filterNot { request -> checks.any { it.isFor(request) } }
    }

    private fun notify(request: PaykitIncomingRequest) {
        val contact = pubkyRepo.contacts.value.firstOrNull {
            PubkyPublicKeyFormat.matches(it.publicKey, request.payee)
        }
        val name = contact?.name ?: PubkyPublicKeyFormat.display(request.payee)
        notifications.post(request, name)
    }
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
