package to.bitkit.ui.sheets.watch

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.R
import to.bitkit.models.Toast
import to.bitkit.repositories.WatchLinkRepo
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.wearlink.LinkNode
import javax.inject.Inject

/**
 * The prompt to install Bitkit on a connected watch that has none: it names the watch and opens Bitkit's Play
 * listing on it (`docs/wear.md`, Pairing › Install prompt). Only created while the watch link is enabled.
 */
@HiltViewModel
class WatchInstallViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val watchLinkRepo: WatchLinkRepo,
) : ViewModel() {
    private val _uiState = MutableStateFlow(WatchInstallUiState())
    val uiState: StateFlow<WatchInstallUiState> = _uiState.asStateFlow()

    private val lookup = viewModelScope.async { findWatch() }

    /**
     * Opens the Play listing on the watch once the look for it has returned, says so, and then calls [onOpen], which
     * closes the prompt for good. A first look that found no watch is made again, as the watch may have reconnected
     * since. When no watch without Bitkit is connected any more, or the listing cannot be opened, it says the watch is
     * not reachable and the prompt stays, so it is not marked seen for nothing. A tap while one is under way does
     * nothing.
     */
    fun onInstallClick(onOpen: () -> Unit) {
        if (_uiState.value.isInstalling) return
        _uiState.update { it.copy(isInstalling = true) }
        viewModelScope.launch {
            val result = (lookup.await() ?: findWatch())?.let { watchLinkRepo.installOnWatch(it.id) }
            sendWatchInstallToast(context, isOpened = result?.isSuccess == true)
            _uiState.update { it.copy(isInstalling = false) }
            if (result?.isSuccess == true) onOpen()
        }
    }

    private suspend fun findWatch(): LinkNode? =
        watchLinkRepo.watchWithoutApp().also { watch -> _uiState.update { it.copy(watchName = watch?.name) } }
}

/** Says what became of opening Bitkit's Play listing on the watch: to continue there, or that it is not reachable. */
internal suspend fun sendWatchInstallToast(context: Context, isOpened: Boolean) {
    if (isOpened) {
        ToastEventBus.send(
            type = Toast.ToastType.INFO,
            title = context.getString(R.string.settings__watch__install_opened),
        )
        return
    }
    ToastEventBus.send(
        type = Toast.ToastType.ERROR,
        title = context.getString(R.string.common__error),
        description = context.getString(R.string.settings__watch__error_unreachable),
    )
}

/**
 * [watchName] is the connected watch without Bitkit, or null while it is looked for or gone. [isInstalling] while
 * the listing is being opened on it.
 */
@Immutable
data class WatchInstallUiState(val watchName: String? = null, val isInstalling: Boolean = false)
