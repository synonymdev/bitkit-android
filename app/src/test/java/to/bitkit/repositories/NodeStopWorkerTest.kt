package to.bitkit.repositories

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkerParameters
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyBlocking
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@Config(sdk = [34])
@RunWith(RobolectricTestRunner::class)
class NodeStopWorkerTest : BaseUnitTest() {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val lightningRepo = mock<LightningRepo>()

    @Test
    fun `waits for the deferred node stop`() = test {
        val worker = NodeStopWorker(
            appContext = context,
            workerParams = mock<WorkerParameters>(),
            lightningRepo = lightningRepo,
        )

        val result = worker.doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        verifyBlocking(lightningRepo) { awaitPendingStop() }
    }

    @Test
    fun `the request needs a network and runs expedited`() {
        val spec = NodeStopWork(context).request().workSpec

        assertEquals(NetworkType.CONNECTED, spec.constraints.requiredNetworkType)
        assertTrue(spec.expedited)
        assertEquals(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST, spec.outOfQuotaPolicy)
    }
}
