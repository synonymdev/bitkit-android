package to.bitkit.domain.commands

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import to.bitkit.models.NotificationDetails
import to.bitkit.ui.pushNotification
import javax.inject.Inject
import javax.inject.Singleton

/** Shows a received payment as a system notification. */
@Singleton
class ReceivedNotifier @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    fun show(notification: NotificationDetails) {
        context.pushNotification(notification.title, notification.body)
    }
}
