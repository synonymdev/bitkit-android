package to.bitkit.androidServices

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build.VERSION
import android.os.Build.VERSION_CODES
import android.os.IBinder
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dagger.hilt.android.AndroidEntryPoint
import to.bitkit.R
import to.bitkit.appwidget.AppWidgetRefreshReason
import to.bitkit.appwidget.AppWidgetRefreshScheduler
import to.bitkit.ext.activityManager
import to.bitkit.services.NodeServiceFgState
import to.bitkit.ui.ID_NOTIFICATION_NODE
import to.bitkit.ui.MainActivity
import to.bitkit.utils.Logger
import javax.inject.Inject

typealias Hook = (() -> Unit)?

@AndroidEntryPoint
class LightningNodeService : Service() {

    @Inject
    lateinit var appWidgetRefreshScheduler: AppWidgetRefreshScheduler

    @Inject
    lateinit var nodeServiceFgState: NodeServiceFgState

    private fun createNotification(
        contentText: String = getString(R.string.notification__service__body),
    ): Notification {
        val notificationIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(this, 0, notificationIntent, PendingIntent.FLAG_IMMUTABLE)

        // Create stop action that will close both service and app
        val stopIntent = Intent(this, LightningNodeService::class.java).apply {
            action = ACTION_STOP_SERVICE_AND_APP
        }
        val stopPendingIntent = PendingIntent.getService(this, 0, stopIntent, PendingIntent.FLAG_IMMUTABLE)

        return NotificationCompat.Builder(this, CHANNEL_ID_NODE)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(contentText)
            .setSmallIcon(R.drawable.ic_bitkit_outlined)
            .setColor(ContextCompat.getColor(this, R.color.brand))
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .addAction(
                R.drawable.ic_x,
                getString(R.string.notification__service__stop),
                stopPendingIntent
            )
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        Logger.debug("Received start command action '$action'", context = TAG)
        when (action) {
            ACTION_STOP_SERVICE_AND_APP -> {
                appWidgetRefreshScheduler.ensureScheduled(AppWidgetRefreshReason.SERVICE_STOP_ACTION)
                appWidgetRefreshScheduler.requestCatchUp(AppWidgetRefreshReason.SERVICE_STOP_ACTION)
                stopForegroundService(startId) { Logger.debug("Received stop service action", context = TAG) }
                activityManager.appTasks.forEach { it.finishAndRemoveTask() }
                nodeServiceFgState.setForegroundServiceRunning(false)
            }

            ACTION_START_SERVICE -> if (promoteToForeground(startId)) {
                nodeServiceFgState.setForegroundServiceRunning(true)
            }
            else -> stop(startId) { Logger.warn("Stopped service for unsupported action '$action'", context = TAG) }
        }
        return START_NOT_STICKY
    }

    private fun promoteToForeground(startId: Int): Boolean {
        return runCatching {
            ServiceCompat.startForeground(
                this,
                ID_NOTIFICATION_NODE,
                createNotification(),
                foregroundServiceTypeDataSync(),
            )
        }.fold(
            onSuccess = { true },
            onFailure = {
                if (it !is RuntimeException) throw it
                stop(startId) { Logger.error("Failed to promote foreground service", it, context = TAG) }
                false
            }
        )
    }

    private fun foregroundServiceTypeDataSync(): Int {
        return if (VERSION.SDK_INT >= VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
    }

    private fun stopForegroundService(startId: Int, hook: Hook = null) {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stop(startId, hook)
    }

    private fun stop(startId: Int, hook: Hook = null) {
        hook?.invoke()
        stopSelf(startId)
    }

    override fun onDestroy() {
        Logger.debug("onDestroy", context = TAG)
        nodeServiceFgState.setForegroundServiceRunning(false)
        super.onDestroy()
    }

    @RequiresApi(VERSION_CODES.VANILLA_ICE_CREAM)
    override fun onTimeout(startId: Int, fgsType: Int) {
        Logger.warn("Reached foreground service timeout for type '$fgsType'", context = TAG)
        stopForegroundService(startId)
        nodeServiceFgState.setForegroundServiceRunning(false)
        super.onTimeout(startId, fgsType)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val CHANNEL_ID_NODE = "bitkit_notification_channel_node"
        const val TAG = "LightningNodeService"
        const val ACTION_START_SERVICE = "to.bitkit.androidServices.action.START_SERVICE"
        const val ACTION_STOP_SERVICE_AND_APP = "to.bitkit.androidServices.action.STOP_SERVICE_AND_APP"
    }
}
