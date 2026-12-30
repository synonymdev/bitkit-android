package to.bitkit.services.paykit

import kotlin.time.Instant

/** A subscription or an Allowance a contact proposed that waits for the user's answer. */
data class PaykitOffer(
    val kind: Kind,
    /** [PaykitSubscription.id] or [PaykitAllowance.id]. */
    val id: String,
    val counterparty: String,
    /** By when it has to be answered; null when it says nothing of that. */
    val expiresAt: Instant? = null,
) {
    enum class Kind { SUBSCRIPTION, ALLOWANCE }

    companion object {
        /** What names it among the notifications, whose other keys are those of payments. */
        fun key(kind: Kind, id: String): String = "${kind.name.lowercase()}:$id"

        /** What a notification's [key] offers, null for a payment's. */
        fun kindOf(key: String): Kind? = Kind.entries.firstOrNull { key.startsWith(key(it, "")) }
    }

    val key: String get() = key(kind, id)
}

fun PaykitSubscription.toOffer() = PaykitOffer(
    kind = PaykitOffer.Kind.SUBSCRIPTION,
    id = id,
    counterparty = counterparty,
    expiresAt = listOfNotNull(proposalExpiresAt, endsAt).minOrNull(),
)

fun PaykitAllowance.toOffer() = PaykitOffer(PaykitOffer.Kind.ALLOWANCE, id, counterparty)
