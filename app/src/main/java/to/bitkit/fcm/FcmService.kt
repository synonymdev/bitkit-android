package to.bitkit.fcm

import android.annotation.SuppressLint
import android.os.Bundle
import androidx.core.os.toPersistableBundle
import androidx.work.WorkManager
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import dagger.Lazy
import dagger.hilt.android.AndroidEntryPoint
import to.bitkit.env.Env
import to.bitkit.repositories.WakeRepo
import to.bitkit.services.paykit.PaykitPushRegistration
import to.bitkit.services.paykit.PaykitRequestCheckWorker
import to.bitkit.services.paykit.isPaykitWake
import to.bitkit.ui.pushNotification
import to.bitkit.utils.Logger
import java.util.Date
import javax.inject.Inject

// Registration is by Firebase Installation ID (the manifest's firebase_messaging_installation_id_enabled), where
// FCM calls onRegistered and never onNewToken, which this check still asks for.
@SuppressLint("MissingFirebaseInstanceTokenRefresh")
@AndroidEntryPoint
class FcmService : FirebaseMessagingService() {
    companion object {
        private const val TAG = "FcmService"
    }

    /** Resolved only on a registration change, so a push does not build the wallet graph. */
    @Inject
    lateinit var wakeRepo: Lazy<WakeRepo>

    /** As [wakeRepo]. */
    @Inject
    lateinit var paykitPushRegistration: Lazy<PaykitPushRegistration>

    /**
     * Act on received messages. [Debug](https://goo.gl/39bRNJ)
     */
    override fun onMessageReceived(message: RemoteMessage) {
        Logger.debug("New FCM at: ${Date(message.sentTime)}", context = TAG)

        message.notification?.run {
            Logger.debug("FCM title: $title", context = TAG)
            Logger.debug("FCM body: $body", context = TAG)
            sendNotification(title, body, Bundle(message.data.toPersistableBundle()))
        }

        if (Env.paykitPushRelayOrigin != null && isPaykitWake(message.data)) {
            PaykitRequestCheckWorker.enqueue(WorkManager.getInstance(applicationContext))
            return
        }

        if (Env.wakeGatewayUrl != null && message.data.isNotEmpty()) {
            WakeWorker.enqueue(applicationContext, wakePushJson(message.data))
        }
    }

    private fun sendNotification(title: String?, body: String?, extras: Bundle? = null) {
        applicationContext.pushNotification(title, body, extras)
    }

    /** FCM registered this install by its Firebase Installation ID, at startup, after `register()` or on a change. */
    override fun onRegistered(installationId: String) {
        Logger.debug("Registered with FCM by installation id", context = TAG)
        if (Env.paykitPushRelayOrigin != null) paykitPushRegistration.get().onFcmRegistered()
        if (Env.wakeGatewayUrl != null) wakeRepo.get().onFcmRegistered()
    }

    override fun onUnregistered(installationId: String) {
        Logger.debug("Unregistered from FCM", context = TAG)
    }
}
