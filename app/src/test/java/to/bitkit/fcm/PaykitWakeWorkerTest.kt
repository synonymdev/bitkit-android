package to.bitkit.fcm

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.Lazy
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Config(sdk = [34])
@RunWith(RobolectricTestRunner::class)
class PaykitWakeWorkerTest : BaseUnitTest() {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val walletService = mock<PaykitWalletService>()

    @Test
    fun `only the relay's wake is a Paykit wake`() {
        assertTrue(PaykitWakeWorker.isWake(mapOf("type" to "wake", "v" to "1")))
        assertFalse(PaykitWakeWorker.isWake(mapOf("type" to "wake", "v" to "2")))
        assertFalse(PaykitWakeWorker.isWake(mapOf("type" to "wake")))
        assertFalse(PaykitWakeWorker.isWake(mapOf("wake" to "container")))
        assertFalse(PaykitWakeWorker.isWake(emptyMap()))
    }

    @Test
    fun `the request runs expedited once a network is up`() {
        val spec = PaykitWakeWorker.request().workSpec

        assertTrue(spec.expedited)
        assertEquals(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST, spec.outOfQuotaPolicy)
        assertEquals(NetworkType.CONNECTED, spec.constraints.requiredNetworkType)
    }

    @Test
    fun `a wake queues after the one before it`() {
        val workManager = mock<WorkManager>()

        PaykitWakeWorker.enqueue(workManager)

        verify(workManager).enqueueUniqueWork(
            eq(PaykitWakeWorker.WORK_NAME),
            eq(ExistingWorkPolicy.APPEND_OR_REPLACE),
            any<OneTimeWorkRequest>(),
        )
    }

    @Test
    fun `a wake that read the feed succeeds`() = test {
        whenever(walletService.openForWake()).thenReturn(emptyList())

        assertEquals(ListenableWorker.Result.success(), worker().doWork())
    }

    @Test
    fun `a wake that read nothing retries, then gives up`() = test {
        whenever(walletService.openForWake()).thenReturn(null)

        assertEquals(ListenableWorker.Result.retry(), worker(attempt = 0).doWork())
        assertEquals(ListenableWorker.Result.failure(), worker(attempt = 2).doWork())
    }

    private fun worker(attempt: Int = 0) = PaykitWakeWorker(
        appContext = context,
        workerParams = mock<WorkerParameters> { on { runAttemptCount } doReturn attempt },
        walletService = Lazy { walletService },
    )
}
