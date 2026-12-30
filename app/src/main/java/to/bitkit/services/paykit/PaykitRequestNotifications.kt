package to.bitkit.services.paykit

import android.content.Context
import android.os.Bundle
import dagger.hilt.android.qualifiers.ApplicationContext
import to.bitkit.R
import to.bitkit.env.Env
import to.bitkit.ext.notificationManager
import to.bitkit.ext.nowMillis
import to.bitkit.ui.EXTRA_PAYKIT_PAYMENT
import to.bitkit.ui.ID_NOTIFICATION_SKIPPED
import to.bitkit.ui.pushNotification
import javax.inject.Inject
import javax.inject.Singleton

/** The notifications of payment requests, one for each. One goes once its request no longer waits for the user. */
@Singleton
class PaykitRequestNotifications internal constructor(
    private val context: Context,
    val isEnabled: Boolean,
) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(context, Env.paykitPushRelayOrigin != null)

    companion object {
        private const val TAG = "paykit_request"

        /** Of the other notifications for the signed-in identity, as of its Allowances. They leave with it too. */
        const val IDENTITY_TAG = "paykit_identity"
    }

    // A sign-out can replace the session with one for the same identity while a check is reading.
    @Volatile
    var generation = 0
        private set

    /** Tells of [request] from the payee called [name] until it expires. A tap opens it. */
    fun post(request: PaykitIncomingRequest, name: String) {
        context.pushNotification(
            title = context.getString(R.string.notification__payment_request__title),
            text = context.getString(R.string.notification__payment_request__body, name),
            extras = Bundle().apply { putString(EXTRA_PAYKIT_PAYMENT, request.key) },
            id = requestNotificationId(request.key),
            tag = TAG,
            timeoutAfterMs = request.expiresAtMs?.let { (it - nowMillis()).coerceAtLeast(1) },
        )
    }

    /**
     * Posts another one for the signed-in identity, as of its Allowances, unless [isSignedIn] says that it left: a
     * sign-out either clears it or gets here first and prevents it. Returns whether it was posted.
     */
    @Synchronized
    fun post(title: String, text: String, isSignedIn: () -> Boolean): Boolean =
        isSignedIn() && context.pushNotification(title, text, tag = IDENTITY_TAG) != ID_NOTIFICATION_SKIPPED

    /** The ids of those the user still has. */
    fun posted(): Set<Int> = if (isEnabled) posted(TAG) else emptySet()

    private fun posted(tag: String): Set<Int> =
        context.notificationManager.activeNotifications.filter { it.tag == tag }.mapTo(mutableSetOf()) { it.id }

    /**
     * Removes those of [posted] whose request [incoming] shows as settled or not at all. [posted] has to be read before
     * [incoming], so that one that came since stays.
     */
    fun removeSettled(posted: Set<Int>, incoming: List<PaykitIncomingRequest>) {
        if (posted.isEmpty()) return
        remove(TAG, posted - incoming.filter { it.isPayable }.mapTo(mutableSetOf()) { requestNotificationId(it.key) })
    }

    /** Removes them all and those of [IDENTITY_TAG], as once the identity they are for left. */
    @Synchronized
    fun clear() {
        generation++
        for (tag in listOf(TAG, IDENTITY_TAG)) remove(tag, posted(tag))
    }

    private fun remove(tag: String, ids: Set<Int>) = ids.forEach { context.notificationManager.cancel(tag, it) }
}

/**
 * The notification id of a request: always the same, so a repeat replaces the notification instead of adding one, and
 * at least 2^30, clear of the app's fixed ids.
 */
internal fun requestNotificationId(key: String): Int = (key.hashCode() or (1 shl 30)) and Int.MAX_VALUE
