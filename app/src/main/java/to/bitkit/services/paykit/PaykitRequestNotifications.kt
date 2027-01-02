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
import to.bitkit.ui.areNotificationsEnabled
import to.bitkit.ui.pushNotification
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The notifications of payment requests, of due subscription payments and of offers, one for each. One goes once what
 * it is for no longer waits for the user.
 */
@Singleton
class PaykitRequestNotifications internal constructor(
    private val context: Context,
    val isEnabled: Boolean,
) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(context, Env.paykitPushRelayOrigin != null)

    companion object {
        private const val PREFIX = "paykit_"

        // Followed by the key, so that each has a tag of its own.
        private const val REQUEST_TAG = "${PREFIX}request:"
        private const val OFFER_TAG = "${PREFIX}offer:"
        private const val INSUFFICIENT_BALANCE_TAG = "${PREFIX}insufficient_balance:"

        /** Of the other notifications for the signed-in identity, as of its Allowances. They leave with it too. */
        const val IDENTITY_TAG = "${PREFIX}identity"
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
        tag = REQUEST_TAG,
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

    private fun post(key: String, title: String, text: String, tag: String, expiresAtMs: Long?) {
        val leftMs = expiresAtMs?.let { it - nowMillis() }
        // It can expire while the rest is read.
        if (leftMs != null && leftMs <= 0) return
        context.pushNotification(
            title = title,
            text = text,
            extras = Bundle().apply { putString(EXTRA_PAYKIT_PAYMENT, key) },
            id = requestNotificationId(key),
            tag = tag + key,
            timeoutAfterMs = leftMs,
        )
    }

    /**
     * Posts another one for the signed-in identity, as of its Allowances, unless [isSignedIn] says that it left: a
     * sign-out either clears it or gets here first and prevents it. Returns whether it was posted.
     */
    @Synchronized
    fun post(title: String, text: String, isSignedIn: () -> Boolean): Boolean =
        isSignedIn() && context.pushNotification(title, text, tag = IDENTITY_TAG) != ID_NOTIFICATION_SKIPPED

    /**
     * Posts a strictly informational notice for the still-open covered request [key] when insufficient balance is
     * confirmed, with no payment prompt or action and a tag distinct from request, offer and identity alerts.
     */
    @Synchronized
    fun postInsufficientBalance(key: String, expiresAtMs: Long?, isSignedIn: () -> Boolean): Boolean {
        if (!isSignedIn()) return false
        val leftMs = expiresAtMs?.let { it - nowMillis() }
        if (leftMs != null && leftMs <= 0) return false
        return context.pushNotification(
            title = context.getString(R.string.subscriptions__allowance_insufficient_balance_title),
            text = context.getString(R.string.subscriptions__allowance_insufficient_balance_description),
            extras = null,
            id = requestNotificationId(key),
            tag = INSUFFICIENT_BALANCE_TAG + key,
            timeoutAfterMs = leftMs,
        ) != ID_NOTIFICATION_SKIPPED
    }

    /** Reminds of the subscription payment that [key] names, which is due now. A tap opens it. */
    fun postReminder(key: String) = post(
        key = key,
        title = context.getString(R.string.subscriptions__payment_due_title),
        text = context.getString(R.string.subscriptions__payment_due_description),
        tag = REQUEST_TAG,
        expiresAtMs = null,
    )

    /**
     * The keys of the requests and due subscription payments whose notification the user still has. Reminders come in
     * every build.
     */
    fun posted(): Set<String> = posted(REQUEST_TAG)

    /** Whether Android currently permits notifications from Bitkit. */
    fun areSystemNotificationsEnabled(): Boolean = context.areNotificationsEnabled()

    /** The keys of the offers whose notification the user still has. */
    fun postedOffers(): Set<String> = if (isEnabled) posted(OFFER_TAG) else emptySet()

    /** The keys of the requests whose insufficient-balance notification the user still has. */
    fun postedInsufficientBalance(): Set<String> = posted(INSUFFICIENT_BALANCE_TAG)

    private fun posted(tag: String): Set<String> = context.notificationManager.activeNotifications
        .mapNotNull { it.tag }.filter { it.startsWith(tag) }.mapTo(mutableSetOf()) { it.removePrefix(tag) }

    /**
     * Removes those of [posted] whose payment [incoming] shows as settled or not at all. [posted] has to be read before
     * [incoming], so that one that came since stays.
     */
    fun removeSettled(posted: Set<String>, incoming: List<PaykitIncomingRequest>) =
        remove(REQUEST_TAG, posted - incoming.filter { it.isPayable }.map { it.key }.toSet())

    /** A warning or a payment in progress can leave a request out of [incoming] without settling it. */
    fun removeSettledInsufficientBalance(
        posted: Set<String>,
        incoming: List<PaykitIncomingRequest>,
        blocked: Set<String> = emptySet(),
    ) {
        removeInsufficientBalance(posted.intersect(incoming.endedBalanceNotices() + blocked))
    }

    /** Removes the active insufficient-balance notifications for [keys]. */
    fun removeInsufficientBalance(keys: Set<String>) = remove(INSUFFICIENT_BALANCE_TAG, keys)

    /** Removes all active insufficient-balance notifications without disturbing other alerts. */
    fun clearInsufficientBalance() = removeInsufficientBalance(postedInsufficientBalance())

    /** Removes those of [posted] whose offer waits no more by the list of its kind. Reads as for [removeSettled]. */
    fun removeSettledOffers(posted: Set<String>, offers: PaykitOfferList) =
        remove(OFFER_TAG, posted.filter(offers::isOver).toSet())

    private fun remove(tag: String, keys: Set<String>) =
        keys.forEach { context.notificationManager.cancel(tag + it, requestNotificationId(it)) }

    /** The user opened this request in the app instead of tapping its notification. */
    @Synchronized
    internal fun dismissShownRequest(request: PaykitIncomingRequest, session: Int) {
        if (!isEnabled || session != generation) return
        if (request.isRecurring || request.isDuePeriod || request.awaitsAutomaticPayment) return
        remove(REQUEST_TAG, setOf(request.key))
    }

    /** Removes them all, also those of [IDENTITY_TAG], as once the identity they are for left. */
    @Synchronized
    fun clear() {
        generation++
        context.notificationManager.activeNotifications.filter { it.tag?.startsWith(PREFIX) == true }
            .forEach { context.notificationManager.cancel(it.tag, it.id) }
    }
}

/**
 * The notification id of a request or an offer: always the same, so a repeat replaces the notification instead of
 * adding one, and at least 2^30, clear of the app's fixed ids.
 */
internal fun requestNotificationId(key: String): Int = (key.hashCode() or (1 shl 30)) and Int.MAX_VALUE

/** Optional alert housekeeping must never abort an ordinary request read, acknowledgment or notification. */
internal inline fun <T> withBalanceNotice(block: () -> T): T? = runCatching(block)
    .onFailure { Logger.warn("Failed to update a low balance alert", context = "PaykitRequestNotifications") }
    .getOrNull()

internal val PaykitIncomingRequest.endsBalanceNotice: Boolean
    get() = !isUnread && when (status) {
        PaykitIncomingRequest.Status.PAID,
        PaykitIncomingRequest.Status.DECLINED,
        PaykitIncomingRequest.Status.CANCELLED,
        PaykitIncomingRequest.Status.EXPIRED,
        -> true
        PaykitIncomingRequest.Status.HELD -> !mayBeBehind
        PaykitIncomingRequest.Status.UNAVAILABLE -> !mayBeBehind && isContradictory
        PaykitIncomingRequest.Status.PAYABLE -> !mayBeBehind && (manualOnly || held != null || isContradictory)
        else -> false
    }

internal fun List<PaykitIncomingRequest>.endedBalanceNotices(): Set<String> =
    filter { it.endsBalanceNotice }.mapTo(mutableSetOf()) { it.key }
