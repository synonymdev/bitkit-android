package to.bitkit.repositories

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.BackoffPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.WorkerParameters
import kotlinx.coroutines.awaitCancellation
import org.junit.Test
import org.junit.runner.RunWith
import org.lightningdevkit.ldknode.NodeException
import org.lightningdevkit.ldknode.NodeStatus
import org.mockito.kotlin.any
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.data.WalletSessions
import to.bitkit.services.LightningService
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse

@Config(sdk = [34])
@RunWith(RobolectricTestRunner::class)
class WatchOnlyAccountsWorkerTest : BaseUnitTest() {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val lightningService = mock<LightningService>()
    private val walletRepo = mock<WalletRepo>()
    private val walletSessions = WalletSessions()

    @Test
    fun `loads the accounts and syncs the wallet`() = test {
        stubNodeRunning(true)
        whenever(lightningService.reconcileWatchOnlyAccounts(syncAfterReconcile = false)).thenReturn(true)
        whenever(walletRepo.syncNodeAndWallet(any())).thenReturn(Result.success(Unit))

        val result = worker().doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        verifyBlocking(lightningService) { reconcileWatchOnlyAccounts(syncAfterReconcile = false) }
        verifyBlocking(walletRepo) { syncNodeAndWallet(any()) }
    }

    @Test
    fun `leaves the load to the next start when the node is not running`() = test {
        stubNodeRunning(false)

        val result = worker().doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        verifyBlocking(lightningService, never()) { reconcileWatchOnlyAccounts(any()) }
    }

    @Test
    fun `skips the sync when the node stopped before the accounts loaded`() = test {
        stubNodeRunning(true)
        whenever(lightningService.reconcileWatchOnlyAccounts(syncAfterReconcile = false)).thenReturn(false)

        val result = worker().doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        verifyBlocking(walletRepo, never()) { syncNodeAndWallet(any()) }
    }

    @Test
    fun `retries a transient load failure`() = test {
        stubNodeRunning(true)
        whenever(lightningService.reconcileWatchOnlyAccounts(syncAfterReconcile = false))
            .doSuspendableAnswer { throw NodeException.PersistenceFailed("vss write failed") }

        val result = worker().doWork()

        assertEquals(ListenableWorker.Result.retry(), result)
        verifyBlocking(walletRepo, never()) { syncNodeAndWallet(any()) }
    }

    @Test
    fun `does not retry an account the node rejects`() = test {
        stubNodeRunning(true)
        whenever(lightningService.reconcileWatchOnlyAccounts(syncAfterReconcile = false))
            .doSuspendableAnswer { throw NodeException.InvalidSeedBytes("xpub mismatch") }
        whenever(walletRepo.syncNodeAndWallet(any())).thenReturn(Result.success(Unit))

        val result = worker().doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        verifyBlocking(walletRepo) { syncNodeAndWallet(any()) }
    }

    @Test
    fun `stops loading when the wallet is wiped`() = test {
        stubNodeRunning(true)
        whenever(lightningService.reconcileWatchOnlyAccounts(syncAfterReconcile = false)).doSuspendableAnswer {
            walletSessions.end()
            awaitCancellation()
        }

        val result = worker().doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        verifyBlocking(walletRepo, never()) { syncNodeAndWallet(any()) }
    }

    @Test
    fun `the request needs a network and retries on a linear backoff`() {
        val spec = WatchOnlyAccountsWork(context).request().workSpec

        assertEquals(NetworkType.CONNECTED, spec.constraints.requiredNetworkType)
        assertEquals(BackoffPolicy.LINEAR, spec.backoffPolicy)
        assertEquals(15_000L, spec.backoffDelayDuration)
        assertFalse(spec.expedited)
    }

    private fun stubNodeRunning(isRunning: Boolean) {
        val status = mock<NodeStatus>()
        whenever(status.isRunning).thenReturn(isRunning)
        whenever(lightningService.status).thenReturn(status)
    }

    private fun worker() = WatchOnlyAccountsWorker(
        appContext = context,
        workerParams = mock<WorkerParameters>(),
        lightningService = lightningService,
        walletRepo = walletRepo,
        walletSessions = walletSessions,
    )
}
