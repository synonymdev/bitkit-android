package to.bitkit.ui.sheets.watch

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import to.bitkit.R
import to.bitkit.data.SettingsStore
import to.bitkit.models.Toast
import to.bitkit.repositories.QuickPayAuthorization
import to.bitkit.repositories.QuickPayChange
import to.bitkit.repositories.QuickPayRepo
import to.bitkit.repositories.WatchLinkRepo
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.utils.Logger
import javax.inject.Inject

/**
 * The watch's own QuickPay in the Watch sheet: on or off, the amount of one payment and the daily limit, kept in the
 * phone's settings and pushed to the paired watch (`docs/wear.md`, QuickPay). Turning it on or raising a limit asks
 * for the app's PIN or biometric check while payments need the PIN, by the same rule and through the same queue as the
 * phone's own QuickPay settings ([QuickPayRepo.requestSettingsChange]); turning it off or lowering one never asks.
 */
@HiltViewModel
class WatchQuickPayViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    settingsStore: SettingsStore,
    private val quickPayRepo: QuickPayRepo,
    watchLinkRepo: WatchLinkRepo,
) : ViewModel() {
    companion object {
        private const val TAG = "WatchQuickPayViewModel"

        /** Keeps the state alive across short configuration changes. */
        private const val STOP_TIMEOUT_MS = 5_000L
    }

    val uiState: StateFlow<WatchQuickPayUiState> = combine(
        settingsStore.data,
        quickPayRepo.pendingSettingsChange,
        watchLinkRepo.watchSpentTodayCents,
    ) { settings, authorization, spentCents ->
        WatchQuickPayUiState(
            isEnabled = settings.isWatchQuickPayEnabled,
            amount = settings.watchQuickPayAmount,
            dailyLimitMultiplier = settings.watchQuickPayDailyLimitMultiplier,
            isPhoneQuickPayEnabled = settings.isQuickPayEnabled,
            spentTodayCents = spentCents,
            authorization = authorization,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), WatchQuickPayUiState())

    fun setEnabled(isEnabled: Boolean) = requestChange(QuickPayChange.WatchEnabled(isEnabled))

    fun setAmount(amount: Int) = requestChange(QuickPayChange.WatchAmount(amount))

    fun setDailyLimitMultiplier(multiplier: Int) = requestChange(QuickPayChange.WatchDailyLimitMultiplier(multiplier))

    fun onAuthorized(authorization: QuickPayAuthorization) {
        viewModelScope.launch {
            quickPayRepo.applyAuthorizedSettingsChange(authorization)
                .onFailure {
                    Logger.error("Failed to save watch QuickPay change '${authorization.change}'", it, context = TAG)
                    toastError()
                }
        }
    }

    fun onAuthorizationCancelled() = quickPayRepo.cancelSettingsChange()

    private fun requestChange(change: QuickPayChange) {
        val result = quickPayRepo.requestSettingsChange(change)
        viewModelScope.launch {
            result.await()
                .onFailure {
                    Logger.error("Failed to request watch QuickPay change '$change'", it, context = TAG)
                    toastError()
                }
        }
    }

    private suspend fun toastError() = ToastEventBus.send(
        type = Toast.ToastType.ERROR,
        title = context.getString(R.string.common__error),
        description = context.getString(R.string.common__error_body),
    )
}

/**
 * [isPhoneQuickPayEnabled] is the phone's own QuickPay, without which the watch's holds nothing. [spentTodayCents] is
 * what the paired watch said it spent under QuickPay today, or null without a paired watch. [authorization] is the
 * PIN or biometric check a change waits on.
 */
@Immutable
data class WatchQuickPayUiState(
    val isEnabled: Boolean = false,
    val amount: Int = 5,
    val dailyLimitMultiplier: Int = 5,
    val isPhoneQuickPayEnabled: Boolean = false,
    val spentTodayCents: Long? = null,
    val authorization: QuickPayAuthorization? = null,
)
