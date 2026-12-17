package to.bitkit.ui.settings.backups

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.data.CacheStore
import to.bitkit.data.SettingsStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.models.BackupCategory
import to.bitkit.models.BackupItemStatus
import to.bitkit.models.HealthState
import to.bitkit.repositories.AppHealthState
import to.bitkit.repositories.HealthRepo
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertNull

class BackupNavSheetViewModelTest : BaseUnitTest() {
    private val context: Context = mock()
    private val settingsStore: SettingsStore = mock()
    private val keychain: Keychain = mock()
    private val healthRepo: HealthRepo = mock()
    private val cacheStore: CacheStore = mock()

    private fun createSut(backupStatuses: Map<BackupCategory, BackupItemStatus>): BackupNavSheetViewModel {
        whenever(healthRepo.healthState).thenReturn(MutableStateFlow(AppHealthState(backups = HealthState.READY)))
        whenever(cacheStore.backupStatuses).thenReturn(flowOf(backupStatuses))
        return BackupNavSheetViewModel(context, settingsStore, keychain, healthRepo, cacheStore)
    }

    @Test
    fun `last backup time ignores a stale blocktank sync time`() = test {
        val sut = createSut(mapOf(BackupCategory.BLOCKTANK to BackupItemStatus(synced = 2_000, required = 1)))

        assertNull(sut.uiState.value.lastBackupTimeMs)
    }

    @Test
    fun `last backup time uses the uploaded categories`() = test {
        val sut = createSut(
            mapOf(
                BackupCategory.WALLET to BackupItemStatus(synced = 1_000, required = 1),
                BackupCategory.BLOCKTANK to BackupItemStatus(synced = 2_000, required = 1),
            )
        )

        assertEquals(1_000L, sut.uiState.value.lastBackupTimeMs)
    }
}
