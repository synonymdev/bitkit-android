package to.bitkit.repositories

import android.content.Context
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
import to.bitkit.R
import to.bitkit.androidServices.LightningNodeService.Companion.CHANNEL_ID_NODE
import to.bitkit.ext.runSuspendCatching
import to.bitkit.services.LightningService
import to.bitkit.services.isRejectedPaykitServerAccount
import to.bitkit.ui.ID_NOTIFICATION_WATCH_ONLY_ACCOUNTS
import to.bitkit.ui.notificationBuilder
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Queues [WatchOnlyAccountsWorker] after each node start. The node is built without the Paykit Server accounts, so its
 * start does not grow with their number; a worker loads them, which WorkManager keeps when the app closes.
 */
@Singleton
class WatchOnlyAccountsWork @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    companion object {
        const val WORK_NAME = "watch-only-accounts-load"
    }

    fun schedule() {
        val request = OneTimeWorkRequestBuilder<WatchOnlyAccountsWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .build()
        // A new start replaces the work of the node before it, which waits in backoff or loads into a stopped node.
        WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, request)
    }
}

/** Loads the Paykit Server accounts into the running node, then syncs the wallet so their funds and activity show. */
@HiltWorker
class WatchOnlyAccountsWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val lightningService: LightningService,
    private val walletRepo: WalletRepo,
) : CoroutineWorker(appContext, workerParams) {
    companion object {
        private const val TAG = "WatchOnlyAccountsWorker"
    }

    override suspend fun doWork(): Result {
        // The next start queues this work again.
        if (lightningService.status?.isRunning != true) {
            Logger.info("Skipped loading Paykit Server accounts: node not running", context = TAG)
            return Result.success()
        }
        val failure = runSuspendCatching { lightningService.reconcileWatchOnlyAccounts(syncAfterReconcile = false) }
            .exceptionOrNull()
        if (failure != null && !failure.isRejectedPaykitServerAccount()) {
            Logger.warn("Failed to load Paykit Server accounts, retrying", failure, context = TAG)
            return Result.retry()
        }
        if (failure != null) {
            Logger.warn("Skipped Paykit Server accounts the node rejects", failure, context = TAG)
        } else {
            Logger.info("Loaded Paykit Server accounts", context = TAG)
        }
        walletRepo.syncNodeAndWallet().onFailure {
            Logger.warn("Failed to sync wallet after loading Paykit Server accounts", it, context = TAG)
        }
        return Result.success()
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = ForegroundInfo(
        ID_NOTIFICATION_WATCH_ONLY_ACCOUNTS,
        applicationContext.notificationBuilder(channelId = CHANNEL_ID_NODE)
            .setContentTitle(applicationContext.getString(R.string.app_name))
            .setContentText(applicationContext.getString(R.string.notification__service__body))
            .build(),
    )
}
