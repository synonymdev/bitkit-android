package to.bitkit.ui.screens.paymentrequests

import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.PubkyProfile
import to.bitkit.repositories.PubkyRepo
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitSentRequest
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.utils.Logger
import javax.inject.Inject

/** The requests this identity received and sent, reloaded when they change. */
@HiltViewModel
class PaymentRequestsViewModel @Inject constructor(
    private val requests: PaykitWalletRequests,
    pubkyRepo: PubkyRepo,
) : ViewModel() {
    companion object {
        private const val TAG = "PaymentRequestsViewModel"
    }

    val contacts: StateFlow<List<PubkyProfile>> = pubkyRepo.contacts

    private val _uiState = MutableStateFlow(PaymentRequestsUiState())
    val uiState: StateFlow<PaymentRequestsUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            load()
            requests.changes.collect { load() }
        }
    }

    private suspend fun load() {
        runSuspendCatching {
            val incoming = requests.incomingRequests()
            val sent = requests.sentRequests()
            _uiState.update {
                it.copy(incoming = incoming.toImmutableList(), sent = sent.toImmutableList())
            }
        }.onFailure {
            // The wallet opens after the node; the next change notification loads it.
            if (it !is PaykitWalletClosedError) Logger.warn("Failed to load payment requests", it, context = TAG)
        }
        _uiState.update { it.copy(hasLoaded = true) }
    }

    fun decline(request: PaykitIncomingRequest) = act(request.key) { requests.decline(request.id) }

    fun cancel(request: PaykitSentRequest) = act(request.id) { requests.cancelSentRequest(request.id) }

    private fun act(key: String, action: suspend () -> Unit) {
        if (key in _uiState.value.busyKeys) return
        _uiState.update { it.copy(busyKeys = (it.busyKeys + key).toImmutableSet()) }
        viewModelScope.launch {
            runSuspendCatching { action() }.onFailure {
                Logger.error("Failed to update a payment request", it, context = TAG)
                ToastEventBus.send(it)
            }
            load()
            _uiState.update { it.copy(busyKeys = (it.busyKeys - key).toImmutableSet()) }
        }
    }
}

@Stable
data class PaymentRequestsUiState(
    val incoming: ImmutableList<PaykitIncomingRequest> = persistentListOf(),
    val sent: ImmutableList<PaykitSentRequest> = persistentListOf(),
    val hasLoaded: Boolean = false,
    /** Requests with a decline or cancel in flight, by incoming key or sent ID. */
    val busyKeys: ImmutableSet<String> = persistentSetOf(),
)
