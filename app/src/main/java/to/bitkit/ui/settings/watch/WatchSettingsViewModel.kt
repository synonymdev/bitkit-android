package to.bitkit.ui.settings.watch

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.repositories.WatchLinkRepo
import to.bitkit.wearlink.KeyLevel
import to.bitkit.wearlink.LinkRecord
import to.bitkit.wearlink.Removal
import javax.inject.Inject

@HiltViewModel
class WatchSettingsViewModel @Inject constructor(
    private val watchLinkRepo: WatchLinkRepo,
) : ViewModel() {
    private val _uiState = MutableStateFlow(WatchSettingsUiState())
    val uiState: StateFlow<WatchSettingsUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            watchLinkRepo.record.collect { record ->
                _uiState.update { it.copy(paired = record?.toPairedWatch(), dialog = null) }
            }
        }
    }

    /** Looks for a connected watch, as the screen comes up. */
    fun refresh() {
        viewModelScope.launch {
            val watches = watchLinkRepo.watches().getOrDefault(emptyList())
            val watch = watches.firstOrNull { it.hasApp && it.isNearby } ?: watches.firstOrNull()
            val connected = watch?.let { ConnectedWatch(it.name, canPair = it.hasApp && it.isNearby) }
            _uiState.update { it.copy(isLoading = false, connected = connected) }
        }
    }

    fun onUnpairClick() = _uiState.update { it.copy(dialog = WatchRemoveDialog.Unpair) }

    fun onEraseClick() = _uiState.update { it.copy(dialog = WatchRemoveDialog.Erase) }

    fun onDialogDismiss() = _uiState.update { it.copy(dialog = null) }

    fun onDialogConfirm() {
        val dialog = _uiState.value.dialog ?: return
        _uiState.update { it.copy(dialog = null) }
        viewModelScope.launch { watchLinkRepo.remove(isErase = dialog == WatchRemoveDialog.Erase) }
    }

    /** Drops a watch whose removal was never acknowledged. */
    fun onStopWaitingClick() {
        viewModelScope.launch { watchLinkRepo.forget() }
    }

    private fun LinkRecord.toPairedWatch() = PairedWatch(
        name = peerName,
        keyLevel = keyLevel,
        isSettingsUpToDate = isSettingsUpToDate,
        isRemoving = removal != null,
        isErasing = removal == Removal.Erase,
    )
}

@Immutable
data class WatchSettingsUiState(
    val isLoading: Boolean = true,
    val connected: ConnectedWatch? = null,
    val paired: PairedWatch? = null,
    val dialog: WatchRemoveDialog? = null,
)

/** A watch connected to this phone; [canPair] when it has Bitkit and is reached directly. */
@Immutable
data class ConnectedWatch(val name: String, val canPair: Boolean)

/** [keyLevel] is where the watch's attested key lives, or null when its attestation was not verified. */
@Immutable
data class PairedWatch(
    val name: String,
    val keyLevel: KeyLevel?,
    val isSettingsUpToDate: Boolean,
    val isRemoving: Boolean,
    val isErasing: Boolean,
)

enum class WatchRemoveDialog { Unpair, Erase }
