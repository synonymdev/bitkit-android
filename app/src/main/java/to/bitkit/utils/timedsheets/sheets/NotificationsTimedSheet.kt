package to.bitkit.utils.timedsheets.sheets

import kotlinx.coroutines.flow.first
import to.bitkit.data.SettingsStore
import to.bitkit.ext.nowMillis
import to.bitkit.ext.runSuspendCatching
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.ui.components.TimedSheetType
import to.bitkit.utils.Logger
import to.bitkit.utils.timedsheets.ONE_WEEK_ASK_INTERVAL_MILLIS
import to.bitkit.utils.timedsheets.TimedSheetItem
import to.bitkit.utils.timedsheets.checkTimeout
import javax.inject.Inject

class NotificationsTimedSheet @Inject constructor(
    private val settingsStore: SettingsStore,
    private val requests: PaykitWalletRequests,
) : TimedSheetItem {
    override val type = TimedSheetType.NOTIFICATIONS
    override val priority = 3

    override suspend fun shouldShow(): Boolean {
        val settings = settingsStore.data.first()
        if (settings.notificationsGranted) return false
        if (!hasSubscription()) return false

        return checkTimeout(
            lastIgnoredMillis = settings.notificationsIgnoredMillis,
            intervalMillis = ONE_WEEK_ASK_INTERVAL_MILLIS
        )
    }

    // A Paykit wallet that isn't open yet lists none.
    private suspend fun hasSubscription(): Boolean = runSuspendCatching {
        requests.recurringRequests().isNotEmpty() || requests.sentRequests().any { it.frequency != null }
    }.getOrDefault(false)

    override suspend fun onShown() {
        Logger.debug("Notifications sheet shown", context = TAG)
    }

    override suspend fun onDismissed() {
        val currentTime = nowMillis()
        settingsStore.update {
            it.copy(notificationsIgnoredMillis = currentTime)
        }
        Logger.debug("Notifications sheet dismissed", context = TAG)
    }

    companion object {
        private const val TAG = "NotificationsTimedSheet"
    }
}
