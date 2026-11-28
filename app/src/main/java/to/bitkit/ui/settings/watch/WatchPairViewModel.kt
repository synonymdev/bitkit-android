package to.bitkit.ui.settings.watch

import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.R
import to.bitkit.repositories.WatchLinkError
import to.bitkit.repositories.WatchLinkRepo
import to.bitkit.repositories.WatchPairingStatus
import to.bitkit.wearlink.AbortReason
import to.bitkit.wearlink.AttestationVerdict
import to.bitkit.wearlink.LinkError
import to.bitkit.wearlink.PairingMode
import to.bitkit.wearlink.PairingState
import to.bitkit.wearlink.StoreFailure
import javax.inject.Inject

/**
 * Runs the phone's side of a pairing for as long as the Pair screen shows: it starts when the screen opens and
 * cancels when the screen closes.
 */
@HiltViewModel
class WatchPairViewModel @Inject constructor(
    private val watchLinkRepo: WatchLinkRepo,
) : ViewModel() {
    private val _uiState = MutableStateFlow(WatchPairUiState())
    val uiState: StateFlow<WatchPairUiState> = _uiState.asStateFlow()

    init {
        watchLinkRepo.cancelPairing()
        watchLinkRepo.startPairing()
        viewModelScope.launch {
            watchLinkRepo.pairing.collect { status -> _uiState.update { it.copy(step = step(status)) } }
        }
    }

    /**
     * The user says the codes match. [isAuthenticated] is whether the phone's own PIN or biometric check was just
     * passed, which sending the wallet to a watch requires.
     */
    fun onConfirm(isAuthenticated: Boolean) = watchLinkRepo.confirmPairing(isAuthenticated)

    fun onCancel() = watchLinkRepo.cancelPairing()

    override fun onCleared() {
        watchLinkRepo.cancelPairing()
    }

    private fun step(status: WatchPairingStatus): WatchPairStep = when (status) {
        WatchPairingStatus.Idle -> WatchPairStep.Connecting
        WatchPairingStatus.Paired -> WatchPairStep.Done
        is WatchPairingStatus.Failed -> WatchPairStep.Failed(message(status.error))
        is WatchPairingStatus.Running -> when (val state = status.state) {
            PairingState.Connecting -> WatchPairStep.Connecting
            PairingState.Transferring -> WatchPairStep.Sending
            is PairingState.Code -> WatchPairStep.Code(
                code = state.code,
                watchName = state.peerName,
                sendsWallet = state.mode == PairingMode.Transfer,
                isVerified = state.attestation is AttestationVerdict.Verified,
                isConfirmed = state.isConfirmed,
            )
        }
    }

    @StringRes
    private fun message(error: Throwable): Int = when (error) {
        is LinkError.Cancelled -> R.string.settings__watch__error_cancelled
        is LinkError.Timeout -> R.string.settings__watch__error_timeout
        is LinkError.DifferentWallet -> R.string.settings__watch__error_different_wallet
        is LinkError.UpdateRequired -> R.string.settings__watch__error_update
        is LinkError.AttestationFailed -> R.string.settings__watch__error_unverified
        is LinkError.Throttled -> R.string.settings__watch__error_throttled
        is LinkError.Unreachable, is WatchLinkError.NoWatch -> R.string.settings__watch__error_unreachable
        is LinkError.TransferFailed -> when (error.reason) {
            StoreFailure.InsecureKey -> R.string.settings__watch__error_insecure
            else -> R.string.settings__watch__error_store
        }
        is LinkError.PeerAborted -> when (error.reason) {
            AbortReason.Cancelled -> R.string.settings__watch__error_cancelled_watch
            AbortReason.DifferentWallet -> R.string.settings__watch__error_different_wallet
            AbortReason.UpdateRequired -> R.string.settings__watch__error_update
            else -> R.string.settings__watch__error_failed
        }
        else -> R.string.settings__watch__error_failed
    }
}

@Immutable
data class WatchPairUiState(val step: WatchPairStep = WatchPairStep.Connecting)

sealed interface WatchPairStep {
    /** Waiting for the watch to answer. */
    data object Connecting : WatchPairStep

    /**
     * The code to compare with the watch's. [sendsWallet] when the watch holds no wallet and confirming sends it
     * this phone's; [isVerified] whether the watch's secure hardware was verified.
     */
    data class Code(
        val code: String,
        val watchName: String,
        val sendsWallet: Boolean,
        val isVerified: Boolean,
        val isConfirmed: Boolean,
    ) : WatchPairStep

    /** The wallet is on its way to the watch. */
    data object Sending : WatchPairStep

    data object Done : WatchPairStep

    data class Failed(@StringRes val message: Int) : WatchPairStep
}
