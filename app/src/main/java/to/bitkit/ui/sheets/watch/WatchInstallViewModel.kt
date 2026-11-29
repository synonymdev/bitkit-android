package to.bitkit.ui.sheets.watch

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
import javax.inject.Inject

/**
 * The prompt to install Bitkit on a connected watch that has none: it names the watch and opens Bitkit's Play
 * listing on it (`docs/wear.md`, Pairing › Install prompt). Only created while the watch link is enabled.
 */
@HiltViewModel
class WatchInstallViewModel @Inject constructor(
    private val watchLinkRepo: WatchLinkRepo,
) : ViewModel() {
    private val _uiState = MutableStateFlow(WatchInstallUiState())
    val uiState: StateFlow<WatchInstallUiState> = _uiState.asStateFlow()

    private var nodeId: String? = null

    init {
        viewModelScope.launch {
            val watch = watchLinkRepo.watchWithoutApp()
            nodeId = watch?.id
            _uiState.update { it.copy(watchName = watch?.name) }
        }
    }

    /** Opens the Play listing on the watch, then [onDone], also when no watch without Bitkit is connected any more. */
    fun onInstallClick(onDone: () -> Unit) {
        viewModelScope.launch {
            nodeId?.let { watchLinkRepo.installOnWatch(it) }
            onDone()
        }
    }
}

/** [watchName] is the connected watch without Bitkit, or null while it is looked for or gone. */
@Immutable
data class WatchInstallUiState(val watchName: String? = null)
