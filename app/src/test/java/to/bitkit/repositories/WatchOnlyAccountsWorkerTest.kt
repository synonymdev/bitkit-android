package to.bitkit.repositories

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.BackoffPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.WorkerParameters
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.onchain.OnchainWalletNotOpen
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.idleOnchainStarter
import kotlin.test.assertEquals
import kotlin.test.assertFalse

@Config(sdk = [34])
@RunWith(RobolectricTestRunner::class)
class WatchOnlyAccountsWorkerTest : BaseUnitTest() {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val onchainStarter = idleOnchainStarter()
    private val watchOnlyAccountRepo = mock<WatchOnlyAccountRepo>()

    @Test
    fun `opens the wallet first and then loads the accounts`() = test {
        assertEquals(ListenableWorker.Result.success(), worker().doWork())

        inOrder(onchainStarter, watchOnlyAccountRepo) {
            verifyBlocking(onchainStarter) { ensureOpen() }
            verifyBlocking(watchOnlyAccountRepo) { reconcileWithWallet() }
        }
    }

    @Test
    fun `leaves the load to the next open when the wallet is closed`() = test {
        whenever { watchOnlyAccountRepo.reconcileWithWallet() }.doSuspendableAnswer { throw OnchainWalletNotOpen() }

        assertEquals(ListenableWorker.Result.success(), worker().doWork())
    }

    @Test
    fun `retries a load that failed`() = test {
        whenever { watchOnlyAccountRepo.reconcileWithWallet() }.doSuspendableAnswer { error("store busy") }

        assertEquals(ListenableWorker.Result.retry(), worker().doWork())
    }

    @Test
    fun `the request needs no network and retries on a linear backoff`() {
        val spec = WatchOnlyAccountsWork(context).request().workSpec

        assertEquals(NetworkType.NOT_REQUIRED, spec.constraints.requiredNetworkType)
        assertEquals(BackoffPolicy.LINEAR, spec.backoffPolicy)
        assertEquals(15_000L, spec.backoffDelayDuration)
        assertFalse(spec.expedited)
    }

    private fun worker() = WatchOnlyAccountsWorker(
        appContext = context,
        workerParams = mock<WorkerParameters>(),
        onchainStarter = onchainStarter,
        watchOnlyAccountRepo = watchOnlyAccountRepo,
    )
}
