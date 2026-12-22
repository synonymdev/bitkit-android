package to.bitkit.viewmodels

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.data.CacheStore
import to.bitkit.data.backup.VssClientCoordinator
import to.bitkit.models.BackupCategory
import to.bitkit.repositories.BackupRepo
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.LightningState
import to.bitkit.repositories.SparkRepo
import to.bitkit.repositories.SparkState
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BackupsViewModelTest : BaseUnitTest() {
    private val cacheStore: CacheStore = mock()
    private val backupRepo: BackupRepo = mock()
    private val lightningRepo: LightningRepo = mock()
    private val vssClients: VssClientCoordinator = mock()
    private val sparkRepo: SparkRepo = mock()

    @Test
    fun `backup rows leave out the blocktank orders`() = test {
        whenever(cacheStore.backupStatuses).thenReturn(flowOf(emptyMap()))
        whenever(sparkRepo.state).thenReturn(MutableStateFlow(SparkState(isSupported = true)))
        whenever(lightningRepo.lightningState).thenReturn(MutableStateFlow(LightningState()))

        val sut = BackupsViewModel(cacheStore, backupRepo, lightningRepo, vssClients, sparkRepo)

        val categories = sut.uiState.value.categories.map { it.category }
        assertFalse(BackupCategory.BLOCKTANK in categories)
        assertTrue(BackupCategory.WALLET in categories)
    }
}
