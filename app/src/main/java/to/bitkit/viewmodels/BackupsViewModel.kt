package to.bitkit.viewmodels

import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.data.CacheStore
import to.bitkit.data.backup.VssClientCoordinator
import to.bitkit.models.BackupCategory
import to.bitkit.models.BackupItemStatus
import to.bitkit.repositories.BackupRepo
import to.bitkit.repositories.SparkRepo
import javax.inject.Inject

@HiltViewModel
class BackupsViewModel @Inject constructor(
    private val cacheStore: CacheStore,
    private val backupRepo: BackupRepo,
    private val vssClients: VssClientCoordinator,
    private val sparkRepo: SparkRepo,
) : ViewModel() {

    private val _uiState = MutableStateFlow(BackupStatusUiState())
    val uiState = _uiState.asStateFlow()

    init {
        collectState()
    }

    private fun collectState() {
        viewModelScope.launch {
            cacheStore.backupStatuses.collect { cachedStatuses ->
                // Spark's exit data shows only where Spark runs.
                val categories = BackupCategory.entries.filter {
                    it.isUploaded && (it != BackupCategory.SPARK_EXIT || sparkRepo.state.value.isSupported)
                }.map { category ->
                    val cachedStatus = cachedStatuses[category] ?: BackupItemStatus(synced = 0, required = 1)
                    category.toUiState(cachedStatus)
                }
                _uiState.update { it.copy(categories = categories.toImmutableList()) }
            }
        }
    }

    /** Observes for as long as this lives; a wipe ends it, and the next wallet's screens start it again. */
    fun observeAndSyncBackups() = backupRepo.startObservingBackups()

    override fun onCleared() {
        backupRepo.stopObservingBackups()
    }

    fun retryBackup(category: BackupCategory) {
        val owner = runCatching { vssClients.captureOwner() }.getOrNull() ?: return
        viewModelScope.launch {
            vssClients.withWallet(owner) {
                delay(500) // small delay for UX feedback
                backupRepo.triggerBackup(category)
            }
        }
    }
}

data class BackupCategoryUiState(
    val category: BackupCategory,
    val status: BackupItemStatus,
)

// Stable, not immutable: BackupItemStatus holds a plain Set.
@Stable
data class BackupStatusUiState(
    val categories: ImmutableList<BackupCategoryUiState> = persistentListOf(),
)

fun BackupCategory.toUiState(status: BackupItemStatus = BackupItemStatus()): BackupCategoryUiState {
    return BackupCategoryUiState(
        category = this,
        status = status,
    )
}
