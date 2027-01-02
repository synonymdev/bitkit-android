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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.data.CacheStore
import to.bitkit.data.backup.VssClientCoordinator
import to.bitkit.models.BackupCategory
import to.bitkit.models.BackupItemStatus
import to.bitkit.models.NodeLifecycleState
import to.bitkit.repositories.BackupRepo
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.SparkRepo
import to.bitkit.services.paykit.PaykitStoreBackups
import javax.inject.Inject

@HiltViewModel
class BackupsViewModel @Inject constructor(
    private val cacheStore: CacheStore,
    private val backupRepo: BackupRepo,
    private val lightningRepo: LightningRepo,
    private val vssClients: VssClientCoordinator,
    private val sparkRepo: SparkRepo,
    private val paykitStoreBackups: PaykitStoreBackups,
) : ViewModel() {

    private val _uiState = MutableStateFlow(BackupStatusUiState())
    val uiState = _uiState.asStateFlow()

    init {
        collectState()
    }

    private fun collectState() {
        viewModelScope.launch {
            combine(
                cacheStore.backupStatuses,
                paykitStoreBackups.isReady,
                ::Pair,
            ).collect { (cachedStatuses, isPaykitStoreReady) ->
                // Spark's exit data shows only where Spark runs.
                val categories = BackupCategory.entries.filter {
                    it.isListed && (it != BackupCategory.SPARK_EXIT || sparkRepo.state.value.isSupported)
                }.map { category ->
                    val cachedStatus = cachedStatuses[category] ?: BackupItemStatus(synced = 0, required = 1)
                    val store = cachedStatuses[BackupCategory.PAYKIT_STORE]
                        .takeIf { category == BackupCategory.WALLET && isPaykitStoreReady }
                    category.toUiState(cachedStatus.failedWith(store))
                }
                _uiState.update { it.copy(categories = categories.toImmutableList()) }
            }
        }
    }

    fun observeAndSyncBackups() {
        viewModelScope.launch {
            lightningRepo.lightningState.collect { lightningState ->
                when (lightningState.nodeLifecycleState) {
                    NodeLifecycleState.Running -> backupRepo.startObservingBackups()
                    else -> backupRepo.stopObservingBackups()
                }
            }
        }
    }

    override fun onCleared() {
        backupRepo.stopObservingBackups()
    }

    fun retryBackup(category: BackupCategory) {
        val owner = runCatching { vssClients.captureOwner() }.getOrNull() ?: return
        viewModelScope.launch {
            vssClients.withWallet(owner) {
                delay(500) // small delay for UX feedback
                backupRepo.triggerBackup(category)
                val store = cacheStore.backupStatuses.first()[BackupCategory.PAYKIT_STORE]
                if (category == BackupCategory.WALLET && store?.isRequired == true) {
                    backupRepo.triggerBackup(BackupCategory.PAYKIT_STORE)
                }
            }
        }
    }

    // The store of Paykit has no row of its own, so the wallet's shows that its backup failed. Until the first
    // read of its feed, which never comes without a Paykit app, it only waits.
    private fun BackupItemStatus.failedWith(store: BackupItemStatus?): BackupItemStatus {
        if (store == null || !store.isRequired || store.running) return this
        return copy(required = maxOf(required, synced + 1))
    }
}

data class BackupCategoryUiState(
    val category: BackupCategory,
    val status: BackupItemStatus,
    val disableRetry: Boolean = false,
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
        disableRetry = this == BackupCategory.LIGHTNING_CONNECTIONS,
    )
}
