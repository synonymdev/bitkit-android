package to.bitkit.viewmodels

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceTimeBy
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.data.CacheStore
import to.bitkit.data.backup.VssClientCoordinator
import to.bitkit.models.BackupCategory
import to.bitkit.models.BackupItemStatus
import to.bitkit.repositories.BackupRepo
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.LightningState
import to.bitkit.repositories.SparkRepo
import to.bitkit.repositories.SparkState
import to.bitkit.services.paykit.PaykitStoreBackups
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class BackupsViewModelTest : BaseUnitTest() {
    private val cacheStore: CacheStore = mock()
    private val backupRepo: BackupRepo = mock()
    private val lightningRepo: LightningRepo = mock()
    private val vssClients: VssClientCoordinator = mock()
    private val sparkRepo: SparkRepo = mock()
    private val paykitStoreBackups: PaykitStoreBackups = mock { on { isReady } doReturn true }

    @Test
    fun `backup rows leave out the blocktank orders`() = test {
        whenever(cacheStore.backupStatuses).thenReturn(flowOf(emptyMap()))
        whenever(sparkRepo.state).thenReturn(MutableStateFlow(SparkState(isSupported = true)))
        whenever(lightningRepo.lightningState).thenReturn(MutableStateFlow(LightningState()))

        val sut = BackupsViewModel(cacheStore, backupRepo, lightningRepo, vssClients, sparkRepo, paykitStoreBackups)

        val categories = sut.uiState.value.categories.map { it.category }
        assertFalse(BackupCategory.BLOCKTANK in categories)
        assertTrue(BackupCategory.WALLET in categories)
    }

    private fun createSut(
        statuses: Map<BackupCategory, BackupItemStatus>,
        vssClients: VssClientCoordinator = this.vssClients,
    ): BackupsViewModel {
        whenever(cacheStore.backupStatuses).thenReturn(flowOf(statuses))
        whenever(sparkRepo.state).thenReturn(MutableStateFlow(SparkState(isSupported = true)))
        whenever(lightningRepo.lightningState).thenReturn(MutableStateFlow(LightningState()))
        return BackupsViewModel(cacheStore, backupRepo, lightningRepo, vssClients, sparkRepo, paykitStoreBackups)
    }

    private fun BackupsViewModel.walletRow() =
        uiState.value.categories.single { it.category == BackupCategory.WALLET }.status

    @Test
    fun `the paykit store has no row, and its failed backup shows as a failed wallet backup`() = test {
        val synced = BackupItemStatus(synced = 5, required = 5)
        val failed = BackupItemStatus(synced = 1, required = 2)

        val store = BackupCategory.PAYKIT_STORE
        val rows = createSut(mapOf(BackupCategory.WALLET to synced, store to failed))
        assertFalse(rows.uiState.value.categories.any { it.category == store })
        assertTrue(rows.walletRow().isRequired)
        assertEquals(5, rows.walletRow().synced)

        assertEquals(synced, createSut(mapOf(BackupCategory.WALLET to synced)).walletRow())
        assertEquals(synced, createSut(mapOf(BackupCategory.WALLET to synced, store to synced)).walletRow())
        val underWay = failed.copy(running = true)
        assertEquals(synced, createSut(mapOf(BackupCategory.WALLET to synced, store to underWay)).walletRow())

        // It waits for the first read of its feed, or there is no Paykit app.
        whenever(paykitStoreBackups.isReady).thenReturn(false)
        assertEquals(synced, createSut(mapOf(BackupCategory.WALLET to synced, store to failed)).walletRow())
    }

    @Test
    fun `trying the wallet backup again tries a failed one of the paykit store too`() = test {
        whenever { backupRepo.triggerBackup(any()) }.thenReturn(Result.success(Unit))
        val store = BackupCategory.PAYKIT_STORE
        val sut = createSut(mapOf(store to BackupItemStatus(synced = 1, required = 2)), VssClientCoordinator())

        sut.retryBackup(BackupCategory.SETTINGS)
        advanceTimeBy(501)
        verifyBlocking(backupRepo, never()) { triggerBackup(store) }

        sut.retryBackup(BackupCategory.WALLET)
        advanceTimeBy(501)
        verifyBlocking(backupRepo) { triggerBackup(BackupCategory.WALLET) }
        verifyBlocking(backupRepo) { triggerBackup(store) }
    }
}
