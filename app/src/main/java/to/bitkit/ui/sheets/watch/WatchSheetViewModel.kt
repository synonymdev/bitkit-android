package to.bitkit.ui.sheets.watch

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
import to.bitkit.wearlink.KeyLevel
import to.bitkit.wearlink.LinkError
import to.bitkit.wearlink.LinkRecord
import to.bitkit.wearlink.PairingMode
import to.bitkit.wearlink.PairingState
import to.bitkit.wearlink.Removal
import to.bitkit.wearlink.StoreFailure
import javax.inject.Inject

/**
 * The state of the Watch sheet: the connected watch, the paired watch, and a pairing while one runs. A pairing
 * starts on the user's tap and is cancelled when the sheet closes, whoever owns this view model.
 */
@HiltViewModel
class WatchSheetViewModel @Inject constructor(
    private val watchLinkRepo: WatchLinkRepo,
) : ViewModel() {
    private val _uiState = MutableStateFlow(WatchSheetUiState())
    val uiState: StateFlow<WatchSheetUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            watchLinkRepo.record.collect { record ->
                _uiState.update { it.copy(paired = record?.toPairedWatch(), dialog = null) }
            }
        }
        viewModelScope.launch {
            watchLinkRepo.pairing.collect { status ->
                _uiState.update { if (it.pairing == null) it else it.copy(pairing = step(status)) }
            }
        }
    }

    /** Looks for a connected watch, as the sheet comes up. */
    fun refresh() {
        viewModelScope.launch {
            val watches = watchLinkRepo.watches().getOrDefault(emptyList())
            val watch = watches.firstOrNull { it.hasApp && it.isNearby } ?: watches.firstOrNull()
            val connected = watch?.let { ConnectedWatch(it.name, canPair = it.hasApp && it.isNearby) }
            _uiState.update { it.copy(isLoading = false, connected = connected) }
        }
    }

    /** Starts a pairing with the connected watch. */
    fun onPairClick() {
        watchLinkRepo.cancelPairing()
        _uiState.update { it.copy(pairing = WatchPairStep.Connecting) }
        watchLinkRepo.startPairing()
    }

    /**
     * The user says the codes match. [isAuthenticated] is whether the phone's own PIN or biometric check was just
     * passed, which sending the wallet to a watch requires.
     */
    fun onPairConfirm(isAuthenticated: Boolean) = watchLinkRepo.confirmPairing(isAuthenticated)

    /** Ends the pairing that runs, or leaves the end of the last one, back to the watch's state. */
    fun onPairClose() {
        watchLinkRepo.cancelPairing()
        _uiState.update { it.copy(pairing = null) }
    }

    /** The sheet went away: a pairing under way is cancelled. */
    fun onSheetClose() = onPairClose()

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

/** [pairing] is the step of the pairing the user started from the sheet, or null while none shows. */
@Immutable
data class WatchSheetUiState(
    val isLoading: Boolean = true,
    val connected: ConnectedWatch? = null,
    val paired: PairedWatch? = null,
    val pairing: WatchPairStep? = null,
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
