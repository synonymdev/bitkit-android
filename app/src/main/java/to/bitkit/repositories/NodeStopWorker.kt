package to.bitkit.repositories

import android.content.Context
import android.os.Build
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.Lazy
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.ext.runSuspendCatching
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.seconds

/**
 * Queues [NodeStopWorker] when the app leaves the screen. Android blocks a backgrounded app's network a few seconds
 * later, which is when the deferred node stop runs, and a stop that cannot reach VSS hangs until it times out. A
 * running job keeps the network open, so the worker only waits for that stop: the stop itself stays with
 * [LightningRepo], and runs as before when the job starts late or not at all.
 */
@Singleton
class NodeStopWork @Inject constructor(
    @ApplicationContext private val context: Context,
    private val paykitWalletService: Lazy<PaykitWalletService>,
) {
    companion object {
        const val WORK_NAME = "node-stop"
        private const val TAG = "NodeStopWork"

        /** An expedited job has about a minute, and the stop needs some of it. */
        private val LONGEST_FINISH = 30.seconds
    }

    // One that replaces another can start before that one ended.
    private val jobsRunning = MutableStateFlow(0)

    fun schedule() {
        // The stop does not depend on this work, so a failure to queue it is only logged.
        runCatching {
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, request())
        }.onFailure {
            Logger.warn("Failed to queue node stop work", it, context = TAG)
        }
    }

    fun cancel() {
        runCatching { WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME) }
            .onFailure { Logger.warn("Failed to cancel node stop work", it, context = TAG) }
    }

    /** Runs [awaitStop] as the job, which keeps the network open until it returns. */
    internal suspend fun holdUntil(awaitStop: suspend () -> Unit) {
        jobsRunning.update { it + 1 }
        try {
            awaitStop()
        } finally {
            jobsRunning.update { it - 1 }
        }
    }

    /**
     * Gives the proof of a USDT payment just made time to go out before the node stops. Only while the job runs, as the
     * app has no network without it, and so not longer than Android lets it.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun finishRecentPayments() {
        runSuspendCatching {
            withTimeoutOrNull(LONGEST_FINISH) {
                jobsRunning.map { it > 0 }
                    .distinctUntilChanged()
                    .mapLatest { isRunning -> if (isRunning) paykitWalletService.get().finishRecentPayments() }
                    .first()
            }
        }.onFailure { Logger.warn("Failed to finish the recent payments", it, context = TAG) }
    }

    internal fun request() = OneTimeWorkRequestBuilder<NodeStopWorker>()
        .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
        .apply {
            // Before Android 12 an expedited request runs as a foreground service with a notification.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            }
        }
        .build()
}

/** Holds a job open, and with it the app's network, until the deferred node stop ends or a foreground cancels it. */
@HiltWorker
class NodeStopWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val lightningRepo: LightningRepo,
    private val nodeStopWork: NodeStopWork,
) : CoroutineWorker(appContext, workerParams) {
    override suspend fun doWork(): Result {
        nodeStopWork.holdUntil { lightningRepo.awaitPendingStop() }
        return Result.success()
    }
}
