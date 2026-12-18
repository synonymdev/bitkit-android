package to.bitkit.appwidget

import android.appwidget.AppWidgetManager
import android.content.Context
import androidx.glance.appwidget.GlanceAppWidgetReceiver

abstract class RefreshingGlanceReceiver(
    private val enabledReason: AppWidgetRefreshReason,
    private val updateReason: AppWidgetRefreshReason,
    private val disabledReason: AppWidgetRefreshReason,
) : GlanceAppWidgetReceiver() {
    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        context.appWidgetRefreshScheduler.runInBackground {
            ensureScheduled(enabledReason)
            requestCatchUp(enabledReason)
        }
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        super.onUpdate(context, appWidgetManager, appWidgetIds)
        context.appWidgetRefreshScheduler.runInBackground {
            ensureScheduled(updateReason)
            requestCatchUp(updateReason)
        }
    }

    override fun onDisabled(context: Context) {
        super.onDisabled(context)
        context.appWidgetRefreshScheduler.runInBackground { ensureScheduled(disabledReason) }
    }
}
