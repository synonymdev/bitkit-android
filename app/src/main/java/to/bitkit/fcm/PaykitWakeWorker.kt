package to.bitkit.fcm

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.Lazy
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import to.bitkit.R
import to.bitkit.androidServices.LightningNodeService.Companion.CHANNEL_ID_NODE
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.ui.ID_NOTIFICATION_WAKE
import to.bitkit.ui.notificationBuilder
import to.bitkit.utils.Logger

/**
 * Reads the Paykit feed for one Pubky Dispatch wake push, in a cold process too, through
 * [PaykitWalletService.openForWake]: it pays and acknowledges nothing, so the app's own open handles what it read.
 */
@HiltWorker
class PaykitWakeWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val walletService: Lazy<PaykitWalletService>,
) : CoroutineWorker(appContext, workerParams) {
    companion object {
        private const val TAG = "PaykitWakeWorker"
        const val WORK_NAME = "paykit-wake"

        /** Runs for one wake before it is given up; the next wake or app open reads the feed. */
        private const val MAX_RUNS = 3

        /** True for the relay's data-only FCM wake (`pubky-dispatch-push-relay`), which carries nothing else. */
        fun isWake(data: Map<String, String>) = data["type"] == "wake" && data["v"] == "1"

        fun request(): OneTimeWorkRequest = OneTimeWorkRequestBuilder<PaykitWakeWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .build()

        fun enqueue(context: Context) = enqueue(WorkManager.getInstance(context))

        // One wake at a time, so a second never loses the wallet's lock to the first; a wake during a run reads
        // after it, since that run may have read the feed before the new event landed.
        internal fun enqueue(workManager: WorkManager) {
            workManager.enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request())
        }
    }

    // Null is also the app holding the wallet, or nothing enrolled: each retry then ends at once.
    override suspend fun doWork(): Result {
        if (walletService.get().openForWake() != null) return Result.success()
        Logger.warn("Read nothing on Paykit wake run '${runAttemptCount + 1}'", context = TAG)
        return if (runAttemptCount + 1 < MAX_RUNS) Result.retry() else Result.failure()
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = ForegroundInfo(
        ID_NOTIFICATION_WAKE,
        applicationContext.notificationBuilder(channelId = CHANNEL_ID_NODE)
            .setContentTitle(applicationContext.getString(R.string.app_name))
            .setContentText(applicationContext.getString(R.string.notification__service__body))
            .build(),
    )
}
