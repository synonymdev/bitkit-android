package to.bitkit.repositories

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.qualifiers.ApplicationContext
import to.bitkit.ext.runSuspendCatching
import to.bitkit.onchain.OnchainWalletNotOpen
import to.bitkit.onchain.OnchainWalletStarter
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

/**
 * Queues [WatchOnlyAccountsWorker] for what an open of the on-chain wallet could not load or has to unload. WorkManager
 * keeps it when the app closes.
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
        // A new open replaces the work of the one before it, which can wait in backoff
        WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, request())
    }

    internal fun request() = OneTimeWorkRequestBuilder<WatchOnlyAccountsWorker>()
        // Local work: only the scan of a new account needs the network, and the wallet asks for that itself
        .setBackoffCriteria(BackoffPolicy.LINEAR, RETRY_DELAY.toJavaDuration())
        .build()
}

/** Loads the Paykit Server accounts the open on-chain wallet lacks and unloads the ones a restore replaced. */
@HiltWorker
class WatchOnlyAccountsWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val onchainStarter: OnchainWalletStarter,
    private val watchOnlyAccountRepo: WatchOnlyAccountRepo,
) : CoroutineWorker(appContext, workerParams) {
    companion object {
        private const val TAG = "WatchOnlyAccountsWorker"
    }

    override suspend fun doWork(): Result {
        onchainStarter.ensureOpen()
        val failure = runSuspendCatching { watchOnlyAccountRepo.reconcileWithWallet() }.exceptionOrNull()
        return when {
            failure == null -> {
                Logger.info("Loaded Paykit Server accounts", context = TAG)
                Result.success()
            }
            // The next open queues this work again
            failure is OnchainWalletNotOpen -> {
                Logger.info("Skipped loading Paykit Server accounts: on-chain wallet closed", context = TAG)
                Result.success()
            }
            else -> {
                Logger.info("Retrying Paykit Server accounts that failed to load", context = TAG)
                Result.retry()
            }
        }
    }
}
