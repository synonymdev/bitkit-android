package to.bitkit.ui.settings.lightning

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.qualifiers.ApplicationContext
import to.bitkit.R
import to.bitkit.androidServices.LightningNodeService.Companion.CHANNEL_ID_NODE
import to.bitkit.ext.runSuspendCatching
import to.bitkit.repositories.LightningRepo
import to.bitkit.ui.ID_NOTIFICATION_MOVE_TO_SPARK
import to.bitkit.ui.notificationBuilder
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton

/** Dispatches a move to Spark to [MoveToSparkWorker], so the app going to the background or closing does not stop it. */
@Singleton
class MoveToSparkWork @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    companion object {
        private const val WORK_NAME = "move-to-spark"
    }

    fun enqueue() {
        val request = OneTimeWorkRequestBuilder<MoveToSparkWorker>()
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .build()
        // Appended, so a move swiped while the last one's worker is still ending runs after it.
        WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }

    fun cancel() {
        WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
    }
}

/**
 * Runs the move [MoveToSparkManager.move] handed over, paying its parts until they settle, fail or time out, in the
 * foreground and with the node held running. It never runs again: a move it did not finish is quoted anew.
 */
@HiltWorker
class MoveToSparkWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val moveToSparkManager: MoveToSparkManager,
    private val lightningRepo: LightningRepo,
) : CoroutineWorker(appContext, workerParams) {
    companion object {
        private const val TAG = "MoveToSparkWorker"
    }

    override suspend fun doWork(): Result {
        // Started while the swiping app is on screen, which Android requires; it outlasts an expedited job's limit.
        runSuspendCatching { setForeground(getForegroundInfo()) }
            .onFailure { Logger.warn("Failed to run the move to Spark in the foreground", it, context = TAG) }
        lightningRepo.holdNode()
        try {
            if (!moveToSparkManager.runPendingMove()) {
                Logger.info("Skipped move to Spark run with no move handed over", context = TAG)
            }
        } finally {
            lightningRepo.releaseNode()
        }
        return Result.success()
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val notification = applicationContext.notificationBuilder(channelId = CHANNEL_ID_NODE)
            .setContentTitle(applicationContext.getString(R.string.lightning__move_to_spark__update_nav_title))
            .setContentText(applicationContext.getString(R.string.notification__service__body))
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(ID_NOTIFICATION_MOVE_TO_SPARK, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(ID_NOTIFICATION_MOVE_TO_SPARK, notification)
        }
    }
}
