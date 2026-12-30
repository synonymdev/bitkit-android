package to.bitkit.services.paykit

import android.content.Context
import android.os.Bundle
import dagger.hilt.android.qualifiers.ApplicationContext
import to.bitkit.R
import to.bitkit.env.Env
import to.bitkit.ext.notificationManager
import to.bitkit.ext.nowMillis
import to.bitkit.ui.EXTRA_PAYKIT_PAYMENT
import to.bitkit.ui.pushNotification
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The notifications of payment requests and of offers, one for each. One goes once its request or offer no longer waits
 * for the user.
 */
@Singleton
class PaykitRequestNotifications internal constructor(
    private val context: Context,
    val isEnabled: Boolean,
) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(context, Env.paykitPushRelayOrigin != null)

    companion object {
        private const val TAG = "paykit_request"
        private const val OFFER_TAG = "paykit_offer"

        /** Of the other notifications for the signed-in identity, as of its Allowances. They leave with it too. */
        const val IDENTITY_TAG = "paykit_identity"
    }

    // A sign-out can replace the session with one for the same identity while a check is reading.
    @Volatile
    var generation = 0
        private set

    /** Tells of [request] from the payee called [name] until it expires. A tap opens it. */
    fun post(request: PaykitIncomingRequest, name: String) = post(
        key = request.key,
        title = context.getString(R.string.notification__payment_request__title),
        text = context.getString(R.string.notification__payment_request__body, name),
        tag = TAG,
        expiresAtMs = request.expiresAtMs,
    )

    /** Tells of [offer] from the contact called [name] until it expires. A tap opens its review. */
    fun post(offer: PaykitOffer, name: String) {
        val (title, body) = when (offer.kind) {
            PaykitOffer.Kind.SUBSCRIPTION ->
                R.string.notification__subscription_offer__title to R.string.notification__subscription_offer__body

            PaykitOffer.Kind.ALLOWANCE ->
                R.string.notification__allowance_offer__title to R.string.notification__allowance_offer__body
        }
        post(
            key = offer.key,
            title = context.getString(title),
            text = context.getString(body, name),
            tag = OFFER_TAG,
            expiresAtMs = offer.expiresAt?.toEpochMilliseconds(),
        )
    }

    private fun post(key: String, title: String, text: String, tag: String, expiresAtMs: Long?) =
        context.pushNotification(
            title = title,
            text = text,
            extras = Bundle().apply { putString(EXTRA_PAYKIT_PAYMENT, key) },
            id = requestNotificationId(key),
            tag = tag,
            timeoutAfterMs = expiresAtMs?.let { (it - nowMillis()).coerceAtLeast(1) },
        )

    /** The ids of those of requests the user still has. */
    fun posted(): Set<Int> = if (isEnabled) posted(TAG) else emptySet()

    /** The ids of those of offers the user still has. */
    fun postedOffers(): Set<Int> = if (isEnabled) posted(OFFER_TAG) else emptySet()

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

    /** Removes those of [posted] whose offer isn't among the [waiting] ones. Reads as for [removeSettled]. */
    fun removeSettledOffers(posted: Set<Int>, waiting: List<PaykitOffer>) =
        remove(OFFER_TAG, posted - waiting.mapTo(mutableSetOf()) { requestNotificationId(it.key) })

    /** Removes them all and those of [IDENTITY_TAG], as once the identity they are for left. */
    @Synchronized
    fun clear() {
        generation++
        for (tag in listOf(TAG, OFFER_TAG, IDENTITY_TAG)) remove(tag, posted(tag))
    }

    private fun remove(tag: String, ids: Set<Int>) = ids.forEach { context.notificationManager.cancel(tag, it) }
}

/**
 * The notification id of a request or an offer: always the same, so a repeat replaces the notification instead of
 * adding one, and at least 2^30, clear of the app's fixed ids.
 */
internal fun requestNotificationId(key: String): Int = (key.hashCode() or (1 shl 30)) and Int.MAX_VALUE
