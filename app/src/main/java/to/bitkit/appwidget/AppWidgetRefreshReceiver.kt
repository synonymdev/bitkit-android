package to.bitkit.appwidget

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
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

    private fun runHoldingBroadcast(context: Context, block: AppWidgetRefreshScheduler.() -> Unit) {
        // Null outside a system delivery, as in unit tests; skipped where Glance finds goAsync broken (Vivo below 15)
        val isGoAsyncBroken = Build.MANUFACTURER.equals("vivo", ignoreCase = true) &&
            Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM
        val pending: PendingResult? = if (isGoAsyncBroken) null else goAsync()
        context.appWidgetRefreshScheduler.runInBackground(block).invokeOnCompletion {
            runCatching { pending?.finish() }
                .onFailure { Logger.warn("Failed to finish widget refresh broadcast", it, context = TAG) }
        }
    }

    private companion object {
        const val TAG = "AppWidgetRefreshReceiver"
    }
}
