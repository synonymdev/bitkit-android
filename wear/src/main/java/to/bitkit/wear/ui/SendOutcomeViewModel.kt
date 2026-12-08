package to.bitkit.wear.ui

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.wear.data.AmbientMonitor
import to.bitkit.wear.data.ForegroundMonitor
import to.bitkit.wear.data.ScreenMonitor
import to.bitkit.wear.data.SendMonitor
import to.bitkit.wear.data.SettingsStore
import to.bitkit.wear.ext.runSuspendCatching
import to.bitkit.wear.models.BitcoinDisplayUnit
import to.bitkit.wear.repositories.SendOutcomeRepo
import to.bitkit.wear.security.DeviceLock
import to.bitkit.wear.ui.screens.home.DisplayAmount
import to.bitkit.wear.ui.screens.home.bitcoinAmount
import javax.inject.Inject
import kotlin.time.Duration.Companion.seconds

/**
 * Shows, one at a time and for [SHOWN_FOR] each, how the payments ended that the watch reported as pending or
 * unknown ([SendOutcomeRepo.outcomes]). An outcome shows only to a wearer who can see it: with the app on screen,
 * its activity resumed ([ScreenMonitor], which follows a leave at once, where the app's foreground state stops about
 * 700 ms later), out of ambient mode and with the watch unlocked, as the lock screen covers the app without stopping
 * it. It never
 * shows over a send that is under way, nor over a screen it must not cover ([SendMonitor.isOutcomeHeld]): a send
 * flow past its start, or the receive QR. Until then it waits, and one that was cut short shows again in full.
 * Only an outcome that showed for its whole time is forgotten.
 */
@HiltViewModel
class SendOutcomeViewModel @Inject constructor(
    private val sendOutcomeRepo: SendOutcomeRepo,
    private val settingsStore: SettingsStore,
    foregroundMonitor: ForegroundMonitor,
    screenMonitor: ScreenMonitor,
    ambientMonitor: AmbientMonitor,
    deviceLock: DeviceLock,
    sendMonitor: SendMonitor,
) : ViewModel() {
    companion object {
        /** How long an outcome shows. */
        val SHOWN_FOR = 2.seconds
    }

    private val _uiState = MutableStateFlow(SendOutcomeUiState())
    val uiState: StateFlow<SendOutcomeUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            val isSeen = combine(
                foregroundMonitor.isForeground,
                screenMonitor.isResumed,
                ambientMonitor.isAmbient,
                deviceLock.isLocked,
            ) { isForeground, isResumed, isAmbient, isLocked -> isForeground && isResumed && !isAmbient && !isLocked }
            combine(
                sendOutcomeRepo.outcomes,
                isSeen,
                sendMonitor.isSending,
                sendMonitor.isOutcomeHeld,
            ) { outcomes, isSeen, isSending, isHeld ->
                outcomes.firstOrNull().takeIf { isSeen && !isSending && !isHeld }
            }.distinctUntilChanged().collectLatest { outcome ->
                if (outcome == null) {
                    _uiState.update { it.copy(outcome = null) }
                    return@collectLatest
                }
                val unit = runSuspendCatching { settingsStore.data.first().displayUnit }
                    .getOrDefault(BitcoinDisplayUnit.MODERN)
                val amount = bitcoinAmount(outcome.amountSats.toLong(), unit)
                _uiState.update { it.copy(outcome = ShownOutcome(outcome.id, outcome.isSent, amount)) }
                delay(SHOWN_FOR)
                sendOutcomeRepo.consume(outcome.id)
            }
        }
    }
}

/** The outcome of the payment [id] as the overlay shows it: sent ([isSent]) or failed, with its [amount]. */
@Immutable
data class ShownOutcome(
    val id: String,
    val isSent: Boolean,
    val amount: DisplayAmount,
)

@Immutable
data class SendOutcomeUiState(
    val outcome: ShownOutcome? = null,
)
