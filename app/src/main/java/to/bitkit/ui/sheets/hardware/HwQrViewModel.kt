package to.bitkit.ui.sheets.hardware

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.collections.immutable.ImmutableList
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.repositories.HwQrRequest
import to.bitkit.repositories.HwQrSigner
import to.bitkit.repositories.HwWalletRepo
import to.bitkit.utils.Logger
import javax.inject.Inject

@HiltViewModel
class HwQrViewModel @Inject constructor(
    val signer: HwQrSigner,
    private val hwWalletRepo: HwWalletRepo,
) : ViewModel() {
    companion object {
        private const val TAG = "HwQrViewModel"
    }

    private val _unlock = MutableStateFlow<HwQrUnlockState?>(null)

    /** Shown in place of its request's step, and only while that request is open. */
    val unlock = _unlock.asStateFlow()

    private var fetchJob: Job? = null

    /** A Jade that powered off asks to unlock again before it can sign or check an address. */
    fun onUnlockClick(request: HwQrRequest) {
        if (signer.request.value !== request) return
        fetchJob?.cancel()
        _unlock.update { HwQrUnlockState(request) }
    }

    /** Answers the Jade's unlock QR code with the PIN server's reply, kept only while [request] is still open. */
    fun onPinRequestScanned(request: HwQrRequest, cbor: ByteArray) {
        // The camera can answer after its step ended.
        if (signer.request.value !== request) return
        val current = _unlock.value
        if (current?.request === request && (current.isFetching || current.reply != null)) return
        fetchJob?.cancel()
        _unlock.update { HwQrUnlockState(request, isFetching = true) }
        fetchJob = viewModelScope.launch {
            val result = hwWalletRepo.jadeQrPinReply(cbor)
            if (_unlock.value?.request !== request || signer.request.value !== request) return@launch
            result.onFailure { Logger.warn("Jade QR unlock failed", it, context = TAG) }
            _unlock.update {
                result.fold(
                    onSuccess = { HwQrUnlockState(request, reply = it) },
                    onFailure = { HwQrUnlockState(request, showsError = true) },
                )
            }
        }
    }

    /** Back to the step the unlock was opened from: the Jade took the reply, or the user went back. */
    fun onUnlockDone() {
        fetchJob?.cancel()
        _unlock.update { null }
    }
}

/** The Jade's QR PIN unlock, opened from [request]'s step: scan its unlock QR code, then show [reply] back. */
@Immutable
data class HwQrUnlockState(
    val request: HwQrRequest,
    val reply: ImmutableList<String>? = null,
    val isFetching: Boolean = false,
    val showsError: Boolean = false,
)
