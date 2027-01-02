package to.bitkit.repositories

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.qualifiers.ApplicationContext
import to.bitkit.data.WalletSessionEnded
import to.bitkit.data.WalletSessions
import to.bitkit.ext.runSuspendCatching
import to.bitkit.services.LightningService
import to.bitkit.services.isRejectedPaykitServerAccount
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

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
        private val RETRY_DELAY = 15.seconds
    }

    fun schedule() {
        // A new start replaces the work of the node before it, which waits in backoff or loads into a stopped node.
        WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, request())
    }

    internal fun request() = OneTimeWorkRequestBuilder<WatchOnlyAccountsWorker>()
        .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
        // A transient failure (VSS, Electrum) retries soon after it clears, not after an exponential backoff.
        .setBackoffCriteria(BackoffPolicy.LINEAR, RETRY_DELAY.toJavaDuration())
        .build()
}

/** Loads the Paykit Server accounts into the running node, then syncs the wallet so their funds and activity show. */
@HiltWorker
class WatchOnlyAccountsWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val lightningService: LightningService,
    private val walletRepo: WalletRepo,
    private val walletSessions: WalletSessions,
) : CoroutineWorker(appContext, workerParams) {
    companion object {
        private const val TAG = "WatchOnlyAccountsWorker"
    }

    override suspend fun doWork(): Result = try {
        walletSessions.bound { loadAccounts() }
    } catch (_: WalletSessionEnded) {
        Logger.info("Stopped loading Paykit Server accounts of a wiped wallet", context = TAG)
        Result.success()
    }

    private suspend fun loadAccounts(): Result {
        // The next start queues this work again.
        if (lightningService.status?.isRunning != true) {
            Logger.info("Skipped loading Paykit Server accounts: node not running", context = TAG)
            return Result.success()
        }
        // The service logs each account that fails to load.
        val result = runSuspendCatching { lightningService.reconcileWatchOnlyAccounts(syncAfterReconcile = false) }
        val failure = result.exceptionOrNull()
        when {
            failure != null && !failure.isRejectedPaykitServerAccount() -> {
                Logger.info("Retrying Paykit Server accounts that failed to load", context = TAG)
                return Result.retry()
            }
            failure != null -> Logger.info("Skipped Paykit Server accounts the node rejects", context = TAG)
            result.getOrNull() != true -> {
                Logger.info("Skipped loading Paykit Server accounts: node stopped", context = TAG)
                return Result.success()
            }
            else -> Logger.info("Loaded Paykit Server accounts", context = TAG)
        }
        walletRepo.syncNodeAndWallet().onFailure {
            Logger.warn("Failed to sync wallet after loading Paykit Server accounts", it, context = TAG)
        }
        return Result.success()
    }
}
