package to.bitkit.repositories

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkerParameters
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.AppError
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
@Config(sdk = [34])
@RunWith(RobolectricTestRunner::class)
class NodeStopWorkerTest : BaseUnitTest() {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val lightningRepo = mock<LightningRepo>()
    private val paykitWalletService = mock<PaykitWalletService>()
    private val work = NodeStopWork(context) { paykitWalletService }

    @Test
    fun `waits for the deferred node stop`() = test {
        val worker = NodeStopWorker(
            appContext = context,
            workerParams = mock<WorkerParameters>(),
            lightningRepo = lightningRepo,
            nodeStopWork = work,
        )

        val result = worker.doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        verifyBlocking(lightningRepo) { awaitPendingStop() }
    }

    @Test
    fun `the request needs a network and runs expedited`() {
        val spec = work.request().workSpec

        assertEquals(NetworkType.CONNECTED, spec.constraints.requiredNetworkType)
        assertTrue(spec.expedited)
        assertEquals(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST, spec.outOfQuotaPolicy)
    }

    @Test
    fun `payments just made have until the job ends, and no time without it`() = test {
        whenever(paykitWalletService.finishRecentPayments()).doSuspendableAnswer { awaitCancellation() }
        work.finishRecentPayments()
        verifyBlocking(paykitWalletService, never()) { finishRecentPayments() }

        val job = launch { work.holdUntil { awaitCancellation() } }
        runCurrent()
        val finishing = launch { work.finishRecentPayments() }
        advanceTimeBy(10.seconds)
        assertTrue(finishing.isActive)
        verifyBlocking(paykitWalletService) { finishRecentPayments() }

        // As when the system ends it.
        job.cancel()
        runCurrent()
        assertTrue(finishing.isCompleted)
        work.finishRecentPayments()
        verifyBlocking(paykitWalletService, times(1)) { finishRecentPayments() }
    }

    @Test
    fun `a job that replaced another one gives payments time too`() = test {
        whenever(paykitWalletService.finishRecentPayments()).doSuspendableAnswer { awaitCancellation() }
        val first = launch { work.holdUntil { awaitCancellation() } }
        val second = launch { work.holdUntil { awaitCancellation() } }
        runCurrent()
        first.cancel()
        runCurrent()

        val finishing = launch { work.finishRecentPayments() }
        runCurrent()
        assertTrue(finishing.isActive)

        second.cancel()
        runCurrent()
        assertTrue(finishing.isCompleted)
    }

    @Test
    fun `the node stops although payments don't finish in time or can't be asked for`() = test {
        var finish: suspend () -> Unit = { awaitCancellation() }
        whenever(paykitWalletService.finishRecentPayments()).doSuspendableAnswer { finish() }
        val job = launch { work.holdUntil { awaitCancellation() } }
        runCurrent()
        val finishing = launch { work.finishRecentPayments() }
        advanceTimeBy(29.seconds)
        assertTrue(finishing.isActive)
        advanceTimeBy(2.seconds)
        assertTrue(finishing.isCompleted)

        finish = { throw AppError("closed") }
        work.finishRecentPayments()
        verifyBlocking(paykitWalletService, times(2)) { finishRecentPayments() }
        job.cancel()
    }
}
