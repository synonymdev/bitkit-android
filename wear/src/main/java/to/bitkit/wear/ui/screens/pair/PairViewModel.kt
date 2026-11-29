package to.bitkit.wear.ui.screens.pair

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.wear.data.ForegroundMonitor
import to.bitkit.wear.repositories.PhoneLinkRepo
import to.bitkit.wear.repositories.WatchPairingStatus
import to.bitkit.wearlink.AbortReason
import to.bitkit.wearlink.LinkError
import to.bitkit.wearlink.PairingState
import to.bitkit.wearlink.StoreFailure
import javax.inject.Inject

/**
 * Runs the watch's side of a pairing for as long as the Pair screen shows: it starts waiting for the phone when the
 * screen opens and cancels when the screen closes or the app leaves the screen.
 */
@HiltViewModel
class PairViewModel @Inject constructor(
    private val phoneLinkRepo: PhoneLinkRepo,
    foregroundMonitor: ForegroundMonitor,
) : ViewModel() {
    private val _uiState = MutableStateFlow(PairUiState())
    val uiState: StateFlow<PairUiState> = _uiState.asStateFlow()

    private var isRequestPending = false

    init {
        phoneLinkRepo.startPairing()
        viewModelScope.launch {
            phoneLinkRepo.pairing.collect { status -> onStatus(status) }
        }
        viewModelScope.launch {
            foregroundMonitor.isForeground.collect { isForeground -> if (!isForeground) phoneLinkRepo.cancelPairing() }
        }
    }

    /**
     * The phone asked for this screen while it already showed: a pairing that failed starts waiting anew, so the
     * phone's retry is answered. One that runs past its hello goes on, and the request is kept: when that pairing
     * fails or the phone aborts it, as when the request overtook the abort of the pairing it replaces, the screen
     * waits anew. A pairing the wearer dismissed, or one that paired, drops the request.
     */
    fun onPairRequest() {
        if (phoneLinkRepo.pairing.value is WatchPairingStatus.Paired) return
        phoneLinkRepo.startPairing()
        val status = phoneLinkRepo.pairing.value
        isRequestPending = status is WatchPairingStatus.Running && status.state != PairingState.Connecting
    }

    fun onConfirmClick() {
        val step = _uiState.value.step as? PairStep.Code ?: return
        phoneLinkRepo.confirmPairing(step.code)
    }

    override fun onCleared() {
        phoneLinkRepo.cancelPairing()
    }

    private fun onStatus(status: WatchPairingStatus) {
        if (status !is WatchPairingStatus.Running) {
            val isRestart = isRequestPending && status is WatchPairingStatus.Failed &&
                failure(status.error) != PairFailure.Dismissed
            isRequestPending = false
            if (isRestart) {
                phoneLinkRepo.startPairing()
                return
            }
        }
        _uiState.update { it.copy(step = step(status)) }
    }

    private fun step(status: WatchPairingStatus): PairStep = when (status) {
        WatchPairingStatus.Idle -> PairStep.Waiting
        is WatchPairingStatus.Paired -> PairStep.Done(status.isWalletReceived)
        is WatchPairingStatus.Failed -> PairStep.Failed(failure(status.error))
        is WatchPairingStatus.Running -> when (val state = status.state) {
            PairingState.Connecting -> PairStep.Waiting
            PairingState.Transferring -> PairStep.Working
            is PairingState.Code if state.isConfirmed -> PairStep.Working
            is PairingState.Code -> PairStep.Code(state.code, state.peerName)
        }
    }

    private fun failure(error: Throwable): PairFailure = when (error) {
        is LinkError.Cancelled -> PairFailure.Dismissed
        is LinkError.Timeout -> PairFailure.TimedOut
        is LinkError.DifferentWallet -> PairFailure.DifferentWallet
        is LinkError.UpdateRequired -> PairFailure.UpdateRequired
        is LinkError.TransferFailed if error.reason == StoreFailure.InsecureKey -> PairFailure.InsecureKey
        is LinkError.PeerAborted -> when (error.reason) {
            AbortReason.Cancelled -> PairFailure.Cancelled
            AbortReason.DifferentWallet -> PairFailure.DifferentWallet
            AbortReason.UpdateRequired -> PairFailure.UpdateRequired
            AbortReason.Unverified -> PairFailure.Unverified
            AbortReason.Failed -> PairFailure.Failed
        }
        else -> PairFailure.Failed
    }
}

@Immutable
data class PairUiState(val step: PairStep = PairStep.Waiting)

sealed interface PairStep {
    /** Waiting for the phone to start. */
    data object Waiting : PairStep

    /** The code to compare with the phone's, and the phone's name. */
    data class Code(val code: String, val phoneName: String) : PairStep

    /** Confirmed here; waiting for the phone, or for the wallet to arrive. */
    data object Working : PairStep

    data class Done(val isWalletReceived: Boolean) : PairStep

    data class Failed(val failure: PairFailure) : PairStep
}

enum class PairFailure {
    /** The wearer cancelled or left; the screen closes without a word. */
    Dismissed,

    /** The phone's user cancelled. */
    Cancelled,
    TimedOut,
    DifferentWallet,
    UpdateRequired,

    /** The phone could not verify this watch's secure hardware, so it sent no wallet. */
    Unverified,
    InsecureKey,
    Failed,
}
