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
    /** Whether the contact may have withdrawn it, see [PaykitSubscription.isHeldAfterRestore]. It isn't told as new. */
    val isHeld: Boolean = false,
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
    isHeld = isHeldAfterRestore,
)

fun PaykitAllowance.toOffer() = PaykitOffer(PaykitOffer.Kind.ALLOWANCE, id, counterparty)

/**
 * What Paykit lists of one [kind]: the offers [waiting] for the user's answer, and the keys of all that are [listed].
 * With [isWhole] none is missing.
 */
data class PaykitOfferList(
    val kind: PaykitOffer.Kind,
    val waiting: List<PaykitOffer> = emptyList(),
    val listed: Set<String> = emptySet(),
    val isWhole: Boolean = true,
) {
    /** Whether the offer of [key] waits no more. One that isn't listed may still do while others can be missing. */
    fun isOver(key: String): Boolean =
        PaykitOffer.kindOf(key) == kind && (isWhole || key in listed) && waiting.none { it.key == key }
}

/** The subscriptions among these requests. A proposal waits while the user can answer it at [now], if it [canWait]. */
fun List<PaykitIncomingRequest>.toOfferList(
    now: Instant,
    isWhole: Boolean,
    canWait: (PaykitIncomingRequest) -> Boolean = { true },
) = PaykitOfferList(
    kind = PaykitOffer.Kind.SUBSCRIPTION,
    waiting = filter(canWait).toProposals(now).map { it.toOffer() },
    // One that only an earlier read brought says nothing of now.
    listed = filterNot { it.isUnread }
        .map { PaykitOffer.key(PaykitOffer.Kind.SUBSCRIPTION, PaykitIncomingRequest.key(it.id)) }.toSet(),
    isWhole = isWhole,
)

fun PaykitListedAllowances.toOfferList() = PaykitOfferList(
    kind = PaykitOffer.Kind.ALLOWANCE,
    waiting = entries.filter { it.waitsForUser }.map { it.toOffer() },
    listed = entries.map { it.toOffer().key }.toSet(),
    isWhole = isWhole,
)
