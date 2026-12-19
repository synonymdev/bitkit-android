package to.bitkit.services.paykit

import android.content.Context
import androidx.core.content.edit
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
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.App
import to.bitkit.R
import to.bitkit.androidServices.LightningNodeService.Companion.CHANNEL_ID_NODE
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.runSuspendCatching
import to.bitkit.flags.PaykitFeatureFlags
import to.bitkit.models.PubkyProfile
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.repositories.PubkyRepo
import to.bitkit.ui.ID_NOTIFICATION_WAKE
import to.bitkit.ui.areNotificationsEnabled
import to.bitkit.ui.notificationBuilder
import to.bitkit.ui.pushNotification
import to.bitkit.ui.screens.paymentrequests.PaykitShownRequests
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.seconds

/**
 * Checks for new incoming payment requests on a Paykit push relay wake and posts one notification per payable request.
 * The wake pays nothing: an Allowance pays what it covers at the next start with the node. A request notifies once,
 * and never after its sheet was shown. Tapping it opens the app, which then presents the request as usual.
 * [checkAndNotify] is the one entry point, run by [PaykitRequestCheckWorker].
 */
@Singleton
class PaykitRequestCheck @Inject constructor(
    @ApplicationContext private val context: Context,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val pubkyRepo: PubkyRepo,
    private val walletService: PaykitWalletService,
    private val requests: PaykitWalletRequests,
    private val shownRequests: PaykitShownRequests,
) {
    companion object {
        private const val TAG = "PaykitRequestCheck"
        private const val PREFERENCES_NAME = "paykit-request-notifications"
        private const val NOTIFIED_KEY_PREFIX = "notified-"

        /** How long a wake waits for the wallet's feed read before it lists the requests it has. */
        val SYNC_TIMEOUT = 20.seconds

        /** The requests a wake notifies: payable, and neither shown nor notified before. */
        fun fresh(
            incoming: List<PaykitIncomingRequest>,
            shown: Set<String>,
            notified: Set<String>,
        ): List<PaykitIncomingRequest> = incoming.filter {
            it.status == PaykitIncomingRequest.Status.PAYABLE && it.key !in shown && it.key !in notified
        }
    }

    private val preferences get() = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
    private val mutex = Mutex()

    /** Fails when the wallet could not be read, so the wake is retried. */
    suspend fun checkAndNotify(): Result<Unit> = withContext(ioDispatcher) {
        runSuspendCatching { mutex.withLock { check() } }
            .onFailure { Logger.warn("Failed to check for new Paykit payment requests", it, context = TAG) }
    }

    private suspend fun check() {
        if (!PaykitFeatureFlags.arePaymentsAvailable || !context.areNotificationsEnabled()) return
        val identity = pubkyRepo.publicKey.value ?: pubkyRepo.initialize().let { pubkyRepo.publicKey.value } ?: return
        val incoming = incomingRequests() ?: return
        // A sign-out or another identity's sign-in while the feed was read: its requests are not this identity's.
        if (pubkyRepo.publicKey.value != identity) return
        val notified = loadNotified(identity)
        val fresh = fresh(incoming, shownRequests.load(identity), notified)
        fresh.forEach { notify(it) }

        // Only requests the wallet still lists are kept, so the record stays as small as the list.
        val listed = incoming.mapTo(mutableSetOf()) { it.key }
        saveNotified(identity, notified.intersect(listed) + fresh.map { it.key })
    }

    // A closed wallet opens for the wake only: it reads the feed and lists requests, with no payment resume and no
    // Allowance pay, which wait for the next start with the node. An open one, as with the node kept active, reads its
    // feed already: its long poll takes the new request, which the next change shows. An open wallet whose first feed
    // read has not finished lists nothing, since a partial list would notify old requests and forget notified ones.
    private suspend fun incomingRequests(): List<PaykitIncomingRequest>? {
        if (walletService.nativeWallet == null) return walletService.openForWake()
        if (requests.isSynced) {
            withTimeoutOrNull(SYNC_TIMEOUT) { requests.changes.first() }
            return requests.incomingRequests()
        }
        val isRead = withTimeoutOrNull(SYNC_TIMEOUT) {
            requests.changes.onStart { emit(Unit) }.first { requests.isSynced }
        }
        if (isRead == null) {
            Logger.debug("Skipped the Paykit request check before the feed read finished", context = TAG)
            return null
        }
        return requests.incomingRequests()
    }

    /** The wipe: waits for a check under way, then forgets every notified request. */
    suspend fun resetForWipe() = withContext(ioDispatcher) {
        mutex.withLock { preferences.edit { clear() } }
    }

    private fun notify(request: PaykitIncomingRequest) {
        val name = pubkyRepo.contacts.value
            .firstOrNull { PubkyPublicKeyFormat.matches(it.publicKey, request.payee) }
            ?.name
            ?: PubkyProfile.placeholder(request.payee).name
        context.pushNotification(
            title = context.getString(R.string.wallet__payment_request_notification_title),
            text = context.getString(R.string.wallet__payment_request_notification_text).replace("{name}", name),
            id = requestNotificationId(request.key),
        )
    }

    private fun loadNotified(identity: String): Set<String> =
        preferences.getStringSet(NOTIFIED_KEY_PREFIX + identity, emptySet()).orEmpty()

    private fun saveNotified(identity: String, keys: Set<String>) {
        preferences.edit { putStringSet(NOTIFIED_KEY_PREFIX + identity, keys) }
    }
}

/**
 * The notification id of a request: the same on every check, so a repeat replaces the notification, and at least
 * 2^30, clear of the app's fixed ids.
 */
internal fun requestNotificationId(key: String): Int = (key.hashCode() or (1 shl 30)) and Int.MAX_VALUE

/** Runs [PaykitRequestCheck] for a Paykit push relay wake, as an expedited job so the push handler returns at once. */
@HiltWorker
class PaykitRequestCheckWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val requestCheck: PaykitRequestCheck,
) : CoroutineWorker(appContext, workerParams) {
    companion object {
        private const val WORK_NAME = "paykit-request-check"

        /** How often a wake whose check failed runs, as the wake gateway's wakes do. */
        private const val MAX_RUNS = 3

        /** A wake during a check queues one more, so a request that lands mid-read is still seen. */
        fun enqueue(context: Context) {
            val request = OneTimeWorkRequestBuilder<PaykitRequestCheckWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }
    }

    override suspend fun doWork(): Result {
        // The open app reads the feed and presents new requests itself.
        if (App.currentActivity?.hasStartedActivity == true) return Result.success()
        return requestCheck.checkAndNotify().fold(
            onSuccess = { Result.success() },
            onFailure = { if (runAttemptCount + 1 < MAX_RUNS) Result.retry() else Result.failure() },
        )
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = ForegroundInfo(
        ID_NOTIFICATION_WAKE,
        applicationContext.notificationBuilder(channelId = CHANNEL_ID_NODE)
            .setContentTitle(applicationContext.getString(R.string.app_name))
            .setContentText(applicationContext.getString(R.string.notification__service__body))
            .build(),
    )
}

/** A Paykit push relay wake: a content-free FCM data message, unlike the wake gateway's encrypted envelope. */
internal fun isPaykitRelayWake(data: Map<String, String>): Boolean = data["type"] == "wake" && data["v"] == "1"
