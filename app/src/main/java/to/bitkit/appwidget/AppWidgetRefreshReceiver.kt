package to.bitkit.appwidget

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import to.bitkit.utils.Logger
import to.bitkit.utils.logBatterySettings

class AppWidgetRefreshReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> scheduleAfterSystemEvent(
                context,
                AppWidgetRefreshReason.BOOT_COMPLETED,
            )

            Intent.ACTION_MY_PACKAGE_REPLACED -> scheduleAfterSystemEvent(
                context,
                AppWidgetRefreshReason.PACKAGE_REPLACED,
            )

            AppWidgetRefreshScheduler.CATCH_UP_ALARM_ACTION -> runHoldingBroadcast(context) {
                Logger.debug(
                    "Received widget refresh alarm (${context.logBatterySettings()})",
                    context = TAG,
                )
                handleCatchUpAlarm(AppWidgetRefreshReason.CATCH_UP_ALARM)
            }
        }
    }

    private fun scheduleAfterSystemEvent(context: Context, reason: AppWidgetRefreshReason) {
        runHoldingBroadcast(context) {
            Logger.debug(
                "Received widget refresh event for '${reason.name}' (${context.logBatterySettings()})",
                context = TAG,
            )
            ensureScheduled(reason)
            requestCatchUp(reason)
        }
    }

    /** Runs [block] off the main thread, keeping the process alive until it is done. */
    private fun runHoldingBroadcast(context: Context, block: AppWidgetRefreshScheduler.() -> Unit) {
        // Null outside a system delivery, as in unit tests
        val pending: PendingResult? = goAsync()
        context.appWidgetRefreshScheduler.runInBackground(block).invokeOnCompletion { pending?.finish() }
    }

    private companion object {
        const val TAG = "AppWidgetRefreshReceiver"
    }
}
