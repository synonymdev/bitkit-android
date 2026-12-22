package to.bitkit.ui.sheets.watch

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.R
import to.bitkit.models.Toast
import to.bitkit.repositories.WatchLinkError
import to.bitkit.repositories.WatchLinkRepo
import to.bitkit.repositories.WatchPairingStatus
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.wearlink.AbortReason
import to.bitkit.wearlink.AttestationFailure
import to.bitkit.wearlink.AttestationVerdict
import to.bitkit.wearlink.KeyLevel
import to.bitkit.wearlink.LinkError
import to.bitkit.wearlink.LinkRecord
import to.bitkit.wearlink.PairingMode
import to.bitkit.wearlink.PairingState
import to.bitkit.wearlink.StoreFailure
import javax.inject.Inject

/**
 * The state of the Watch sheet: the connected watch, the paired watch, and a pairing while one runs. A pairing
 * starts on the user's tap and is cancelled when the sheet closes, whoever owns this view model.
 *
 * It also decides when the app's PIN or biometric check is asked for: always before a confirmation that sends the
 * wallet to a watch, and never for a watch that already holds it. The repository is only told the check was passed
 * from [onAuthSuccess], which does nothing unless that check is the one this view model asked for.
 */
@HiltViewModel
class WatchSheetViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val watchLinkRepo: WatchLinkRepo,
) : ViewModel() {
    private val _uiState = MutableStateFlow(WatchSheetUiState())
    val uiState: StateFlow<WatchSheetUiState> = _uiState.asStateFlow()

    private var refreshJob: Job? = null
    private var pairRequestJob: Job? = null
    private var isTransferLeft = false
    private var takenPairNodeId: String? = null

    init {
        viewModelScope.launch {
            watchLinkRepo.record.collect { record ->
                _uiState.update {
                    // The record is rewritten whenever the watch reports; only another watch, or none, ends a dialog.
                    val isSameWatch = record != null && record.pairingId == it.pairingId
                    it.copy(
                        paired = record?.toPairedWatch(),
                        pairingId = record?.pairingId,
                        isUnpairDialogShown = it.isUnpairDialogShown && isSameWatch,
                    )
                }
            }
        }
        viewModelScope.launch {
            watchLinkRepo.isActive.collect { isActive -> _uiState.update { it.copy(isLinkActive = isActive) } }
        }
        viewModelScope.launch {
            watchLinkRepo.pairing.collect { status ->
                _uiState.update { if (it.pairing == null) it else it.withStep(step(status)) }
            }
        }
    }

    /**
     * The sheet came up: looks for a connected watch from scratch, and shows a pairing that is still sending the
     * wallet from before the sheet was closed, or how that one failed meanwhile. One that paired shows as the
     * paired watch. With [pairNodeId], as from the prompt to pair, it then starts a pairing with that watch as Pair
     * does, unless a transfer still shows or a watch is paired; the code on both screens and the check before a
     * wallet is sent stay as they are. Each prompt's request is taken once, so a sheet composed again, as after the
     * activity was recreated, starts nothing, and a sheet closed before the paired check ends starts nothing either.
     */
    fun onSheetOpen(pairNodeId: String? = null) {
        val isPairRequested = pairNodeId != null && pairNodeId != takenPairNodeId
        if (isPairRequested) takenPairNodeId = pairNodeId
        // Only a transfer outlives the sheet; whatever else still shows there was cancelled and is ending.
        val shown = when (val status = watchLinkRepo.pairing.value) {
            is WatchPairingStatus.Running if status.state == PairingState.Transferring -> step(status)
            is WatchPairingStatus.Failed if isTransferLeft -> step(status)
            else -> null
        }
        isTransferLeft = false
        _uiState.update {
            it.copy(isLoading = true, connected = null, pairing = shown, isAuthShown = false)
        }
        lookForWatch()
        if (!isPairRequested || shown != null) return
        pairRequestJob = viewModelScope.launch {
            if (watchLinkRepo.record.first() == null) startPairing(pairNodeId)
        }
    }

    /** Looks for a connected watch again, as while the sheet waits for one, unless a look is still under way. */
    fun refresh() {
        if (refreshJob?.isActive == true) return
        lookForWatch()
    }

    private fun lookForWatch() {
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            val watches = watchLinkRepo.watches().getOrDefault(emptyList())
            val watch = watches.firstOrNull { it.hasApp && it.isNearby }
                ?: watches.firstOrNull { it.hasApp }
                ?: watches.firstOrNull()
            val connected = watch?.let {
                ConnectedWatch(it.name, hasApp = it.hasApp, isNearby = it.isNearby, id = it.id)
            }
            _uiState.update { it.copy(isLoading = false, connected = connected) }
        }
    }

    /** Starts a pairing with the connected watch. */
    fun onPairClick() = startPairing(nodeId = null)

    private fun startPairing(nodeId: String?) {
        watchLinkRepo.cancelPairing()
        _uiState.update { it.copy(pairing = WatchPairStep.Connecting, isAuthShown = false) }
        watchLinkRepo.startPairing(nodeId)
    }

    /**
     * The user says the codes match. A confirmation that sends the wallet first asks for the app's PIN or
     * biometric check; one for a watch that already holds the wallet goes through as it is.
     */
    fun onPairConfirm() {
        val step = _uiState.value.pairing as? WatchPairStep.Code ?: return
        if (step.sendsWallet) {
            _uiState.update { it.copy(isAuthShown = true) }
            return
        }
        viewModelScope.launch { watchLinkRepo.confirmPairing(step.code, isAuthenticated = false) }
    }

    /** The user passed the check that [onPairConfirm] asked for. */
    fun onAuthSuccess() {
        val state = _uiState.value
        val step = state.pairing as? WatchPairStep.Code ?: return
        if (!state.isAuthShown) return
        _uiState.update { it.copy(isAuthShown = false) }
        viewModelScope.launch { watchLinkRepo.confirmPairing(step.code, isAuthenticated = true) }
    }

    /** The user left the check: back to the code, with nothing confirmed. */
    fun onAuthDismiss() = _uiState.update { it.copy(isAuthShown = false) }

    /** Ends the pairing that runs, or leaves the end of the last one, back to the watch's state. */
    fun onPairClose() {
        watchLinkRepo.cancelPairing()
        _uiState.update { it.copy(pairing = null, isAuthShown = false) }
        lookForWatch()
    }

    /**
     * The sheet went away: a pairing under way is cancelled, except while the wallet is on its way to the watch,
     * which is left to finish so that the phone and the watch agree on how it ended.
     */
    fun onSheetClose() {
        refreshJob?.cancel()
        pairRequestJob?.cancel()
        isTransferLeft = _uiState.value.pairing == WatchPairStep.Sending
        if (!isTransferLeft) watchLinkRepo.cancelPairing()
        _uiState.update { it.copy(pairing = null, isAuthShown = false, isUnpairDialogShown = false) }
    }

    /** Opens Bitkit's Play listing on the connected watch that has no Bitkit, and says whether it opened. */
    fun onInstallClick() {
        val watch = _uiState.value.connected?.takeIf { !it.hasApp } ?: return
        viewModelScope.launch {
            val result = watchLinkRepo.installOnWatch(watch.id)
            sendWatchInstallToast(context, isOpened = result.isSuccess)
        }
    }

    /** Asks first: Unpair also erases the watch's wallet. */
    fun onUnpairClick() = _uiState.update { it.copy(isUnpairDialogShown = true) }

    fun onUnpairDismiss() = _uiState.update { it.copy(isUnpairDialogShown = false) }

    /** Unpairs the watch and erases its wallet, or says it could not ask the watch to. */
    fun onUnpairConfirm() {
        if (!_uiState.value.isUnpairDialogShown) return
        _uiState.update { it.copy(isUnpairDialogShown = false) }
        viewModelScope.launch {
            watchLinkRepo.unpair().onFailure {
                ToastEventBus.send(
                    type = Toast.ToastType.ERROR,
                    title = context.getString(R.string.common__error),
                    description = context.getString(R.string.common__error_body),
                )
            }
        }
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
    )

    private fun WatchSheetUiState.withStep(step: WatchPairStep) =
        copy(pairing = step, isAuthShown = isAuthShown && step is WatchPairStep.Code)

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
        is LinkError.AttestationFailed if error.failure == AttestationFailure.StatusUnknown ->
            R.string.settings__watch__error_status
        is LinkError.AttestationFailed -> R.string.settings__watch__error_unverified
        is LinkError.PinRequired -> R.string.settings__watch__error_pin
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

/**
 * [pairing] is the step of the pairing the user started from the sheet, or null while none shows. [isAuthShown]
 * while the app's PIN or biometric check covers the code, before a confirmation that sends the wallet.
 * [isUnpairDialogShown] while Unpair asks first, since it also erases the watch's wallet. [isLinkActive] is false once
 * new pairings are off and no watch is paired.
 */
@Immutable
data class WatchSheetUiState(
    val isLoading: Boolean = true,
    val connected: ConnectedWatch? = null,
    val paired: PairedWatch? = null,
    val pairingId: String? = null,
    val pairing: WatchPairStep? = null,
    val isAuthShown: Boolean = false,
    val isUnpairDialogShown: Boolean = false,
    val isLinkActive: Boolean = true,
) {
    /** The sheet has nothing left to offer, as after an unpair with new pairings off, so it closes. */
    val isOver: Boolean get() = !isLinkActive && paired == null && pairing == null
}

/** A watch connected to this phone, with whether it has Bitkit and whether it is reached directly. */
@Immutable
data class ConnectedWatch(val name: String, val hasApp: Boolean, val isNearby: Boolean, val id: String = "") {
    val canPair: Boolean get() = hasApp && isNearby
}

/** [keyLevel] is where the watch's attested key lives, or null when its attestation was not verified. */
@Immutable
data class PairedWatch(
    val name: String,
    val keyLevel: KeyLevel?,
    val isSettingsUpToDate: Boolean,
    val isRemoving: Boolean,
)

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
