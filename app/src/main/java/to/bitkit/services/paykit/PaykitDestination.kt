package to.bitkit.services.paykit

import com.synonym.paykit.Amount
import com.synonym.paykit.PaymentOptions
import com.synonym.paykit.PaymentRefusal
import com.synonym.paykit.RefusalKind
import com.synonym.paykit.ShownDestination
import to.bitkit.ext.fromHex
import to.bitkit.ext.toHex

/**
 * One way a payment can go now: the endpoint Paykit would pay and what that costs. The review shows it, and paying
 * passes the same values back, so Paykit refuses a payment that would go anywhere else or cost anything else.
 */
data class PaykitDestination(
    /** The payee's app that offers the endpoint, as lowercase hex. */
    val appId: String,
    val endpoint: String,
    val payload: String,
    /** The hash of [payload] as Paykit gave it, as lowercase hex. */
    val payloadHash: String,
    /** What this way costs, in the asset it pays. */
    val amount: Amount,
    /** One of a contact's public endpoints, which anyone can see and pay. */
    val isPublic: Boolean = false,
    /** What the user accepts by paying this way after its review, as Paykit named it; empty for most. */
    val confirmations: List<PaymentRefusal> = emptyList(),
    /**
     * The invoices of just its request or Billing Period, also those that expired: while another payment pays one of
     * them, this way could pay twice. None for a contact paid without a request.
     */
    val requestInvoices: List<String> = emptyList(),
) {
    companion object {
        /** [shown] for the review. Paying that way accepts [confirmed] too, which every way of the payment needs. */
        fun of(
            shown: ShownDestination,
            isPublic: Boolean,
            confirmed: List<PaymentRefusal> = emptyList(),
        ) = PaykitDestination(
            appId = shown.appId.toHex(),
            endpoint = shown.identifier,
            payload = shown.payload,
            payloadHash = shown.payloadHash.toHex(),
            amount = shown.amount,
            isPublic = isPublic,
            confirmations = confirmed + shown.confirmations,
        )

        /** Whether the review shows what [refusal] is about, by the exact amount. A blocked payee it doesn't show. */
        fun isShownInReview(refusal: PaymentRefusal): Boolean = when (refusal.kind()) {
            is RefusalKind.PricedByRate, is RefusalKind.Transfer -> true
            else -> false
        }
    }

    val rail: PaykitMethodAttempt.Rail? get() = PaykitWalletPaymentMethod.rail(endpoint)

    /** Whether the payment may have been made, or canceled, before the server lost the account. */
    val isInDoubtSinceLoss: Boolean get() = confirmations.any { it.isOnlyBeforeLoss }

    /** What it costs in whole sats, rounded up; null for another asset. */
    val sats: ULong? get() = PaykitBitcoin.satsRoundedUp(amount)

    /** What it costs in USDT atomic units; null for another asset. */
    val usdtUnits: ULong? get() = PaykitUsdtProfile.units(amount)

    /** Names exactly this way and what it costs, so Paykit pays that or nothing. */
    val paymentOptions: PaymentOptions
        get() = PaymentOptions(
            endpoint = endpoint,
            listApp = appId.fromHex(),
            publicEndpointsConfirmed = isPublic,
            unconfirmedIdentityConfirmed = false,
            confirmedRefusals = confirmations,
            expectedPayloadHash = payloadHash.fromHex(),
            expectedAmount = amount,
        )
}

/**
 * Whether the payment is in doubt only because the server lost the account: it may have been made, or the request
 * canceled, before that. Any other sign of an earlier payment leaves it blocked. The doubt's `step` is no such sign: it
 * only names the step of the claim that was read, so it may be set.
 */
val PaymentRefusal.isOnlyBeforeLoss: Boolean
    get() {
        val doubt = (kind() as? RefusalKind.MayBePaid)?.doubt ?: return false
        val attempts = doubt.restored + doubt.unknown + doubt.orphaned + doubt.pendingAtMethod + doubt.otherAppFailed
        val hasOther = doubt.nextPossiblyDuplicate || doubt.divergent || doubt.afterDistrust || doubt.earlyPin ||
            doubt.unverifiedHistory || doubt.mayBeMoved || doubt.claimDeletedByAge
        return doubt.beforeLoss != null && attempts.isEmpty() && !hasOther
    }

/** How accepting a subscription went. */
sealed interface PaykitSubscriptionAcceptance {
    /** The user is subscribed, and pays [due] now, null while the first period hasn't started. */
    data class Sent(val due: PaykitFirstPayment?) : PaykitSubscriptionAcceptance

    /** Paykit sends it once its server answers. Until then it lists the proposal as before, and nothing is due. */
    data object Kept : PaykitSubscriptionAcceptance
}

/** The payment a subscription starts with, due once the user accepted it. */
data class PaykitFirstPayment(
    val request: PaykitIncomingRequest,
    /** The ways the acceptance approved; null when Paykit tells them only after it, or had an earlier one already. */
    val destinations: List<PaykitDestination>? = null,
)
