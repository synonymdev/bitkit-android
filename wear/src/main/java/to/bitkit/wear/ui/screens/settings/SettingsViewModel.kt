package to.bitkit.wear.ui.screens.settings

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.wear.data.SettingsStore
import to.bitkit.wear.repositories.PhoneLinkRepo
import to.bitkit.wear.repositories.SettingsSyncRepo
import to.bitkit.wear.repositories.WalletRepo
import javax.inject.Inject

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val walletRepo: WalletRepo,
    private val settingsSyncRepo: SettingsSyncRepo,
    private val phoneLinkRepo: PhoneLinkRepo,
    settingsStore: SettingsStore,
) : ViewModel() {
    private val _uiState = MutableStateFlow(SettingsUiState())
    val uiState: StateFlow<SettingsUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            settingsStore.data.map { it.phoneSyncedAtMs }.distinctUntilChanged().collect { syncedAtMs ->
                _uiState.update { it.copy(phoneSyncedAtMs = syncedAtMs) }
            }
        }
        viewModelScope.launch {
            phoneLinkRepo.record.map { it?.peerName }.distinctUntilChanged().collect { name ->
                _uiState.update { it.copy(pairedPhone = name, isUnpairDialogVisible = false, isUnpairFailed = false) }
            }
        }
    }

    fun onUnpairClick() {
        _uiState.update { it.copy(isUnpairDialogVisible = true, isUnpairFailed = false) }
    }

    fun onUnpairDismiss() {
        _uiState.update { it.copy(isUnpairDialogVisible = false) }
    }

    /** Forgets the paired phone, after telling it. The wallet stays on the watch. */
    fun onUnpairConfirm() {
        if (_uiState.value.isUnpairing) return
        _uiState.update { it.copy(isUnpairDialogVisible = false, isUnpairing = true, isUnpairFailed = false) }
        viewModelScope.launch {
            phoneLinkRepo.unpair().onFailure { _uiState.update { it.copy(isUnpairFailed = true) } }
            _uiState.update { it.copy(isUnpairing = false) }
        }
    }

    /**
     * Imports the phone's settings now, from the row that shows when they were last imported. The wearer asked, so
     * it reads also right after another import, and a failure shows.
     */
    fun onSyncClick() {
        if (_uiState.value.isSyncing) return
        _uiState.update { it.copy(isSyncing = true, isSyncFailed = false) }
        viewModelScope.launch {
            settingsSyncRepo.sync(isForced = true).onFailure { _uiState.update { it.copy(isSyncFailed = true) } }
            _uiState.update { it.copy(isSyncing = false) }
        }
    }

    fun onRemoveClick() {
        _uiState.update { it.copy(isRemoveDialogVisible = true, isRemoveFailed = false) }
    }

    fun onRemoveDismiss() {
        _uiState.update { it.copy(isRemoveDialogVisible = false) }
    }

    /**
     * Removes the wallet. Home leaves for onboarding once the wallet's state says it is gone, so the removal reaches
     * the wearer even when this page was swiped away meanwhile.
     */
    fun onRemoveConfirm() {
        if (_uiState.value.isRemoving) return
        _uiState.update { it.copy(isRemoveDialogVisible = false, isRemoving = true, isRemoveFailed = false) }
        viewModelScope.launch {
            // The phone is told while the link keys still exist; the wipe then takes the pairing with the settings.
            phoneLinkRepo.unpair()
            walletRepo.wipe().onFailure { _uiState.update { it.copy(isRemoveFailed = true) } }
            _uiState.update { it.copy(isRemoving = false) }
        }
    }
}

@Immutable
data class SettingsUiState(
    val isRemoveDialogVisible: Boolean = false,
    val isRemoving: Boolean = false,
    val isRemoveFailed: Boolean = false,
    val isSyncing: Boolean = false,
    val isSyncFailed: Boolean = false,
    /** When the phone's settings were last imported, in epoch milliseconds, or null when there is no import. */
    val phoneSyncedAtMs: Long? = null,
    /** The name of the paired phone, or null when none is paired. */
    val pairedPhone: String? = null,
    val isUnpairDialogVisible: Boolean = false,
    val isUnpairing: Boolean = false,
    val isUnpairFailed: Boolean = false,
)
