package to.bitkit.ui.screens.wallets.send

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.repositories.PayOnWatchResult
import to.bitkit.repositories.WatchLinkRepo
import javax.inject.Inject

/**
 * Pay on Watch on the send review: offered for a Lightning request while the paired watch is reachable, it hands the
 * request to the watch, which reviews it and asks for its hold to pay (`docs/wear.md`, Pairing › Payment handoff).
 * Only created while the watch link is enabled.
 */
@HiltViewModel
class PayOnWatchViewModel @Inject constructor(
    private val watchLinkRepo: WatchLinkRepo,
) : ViewModel() {
    private val _uiState = MutableStateFlow(PayOnWatchUiState())
    val uiState: StateFlow<PayOnWatchUiState> = _uiState.asStateFlow()

    private var handoff: Job? = null

    /** Looks whether the paired watch is reachable, as the review shows. */
    fun refresh() {
        viewModelScope.launch {
            val isAvailable = watchLinkRepo.isWatchReachable()
            _uiState.update { it.copy(isAvailable = isAvailable) }
        }
    }

    /** Hands [input], the request under review, to the watch; a tap while one is on its way does nothing. */
    fun onPayOnWatchClick(input: String) {
        if (_uiState.value.isSending) return
        handoff?.cancel()
        _uiState.update { it.copy(isSending = true, result = null) }
        handoff = viewModelScope.launch {
            watchLinkRepo.payOnWatch(input).collect { result ->
                _uiState.update { it.copy(isSending = false, result = result) }
            }
            _uiState.update { it.copy(isSending = false) }
        }
    }
}

/** [isAvailable] while the paired watch is reachable; [result] is the one line shown after a tap. */
@Immutable
data class PayOnWatchUiState(
    val isAvailable: Boolean = false,
    val isSending: Boolean = false,
    val result: PayOnWatchResult? = null,
)
