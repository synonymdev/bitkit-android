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
    /** The refusals the user accepts by paying this way after its review; empty for most. */
    val confirmations: List<PaymentRefusal> = emptyList(),
) {
    companion object {
        fun of(
            shown: ShownDestination,
            isPublic: Boolean,
            confirmations: List<PaymentRefusal>,
        ) = PaykitDestination(
            appId = shown.appId.toHex(),
            endpoint = shown.identifier,
            payload = shown.payload,
            payloadHash = shown.payloadHash.toHex(),
            amount = shown.amount,
            isPublic = isPublic,
            confirmations = confirmations,
        )

        /** Whether the review itself shows what [refusal] is about, so that paying after it accepts it. */
        fun isShownInReview(refusal: PaymentRefusal): Boolean = when (refusal.kind()) {
            is RefusalKind.PricedByRate, is RefusalKind.HeldAfterRestore -> true
            else -> false
        }
    }

    val rail: PaykitMethodAttempt.Rail? get() = PaykitWalletPaymentMethod.rail(endpoint)

    /** What it costs in whole sats, rounded up; null for another asset. */
    val sats: ULong? get() = PaykitBitcoin.satsRoundedUp(amount)

    /** What it costs in USDT atomic units; null for another asset. */
    val usdtUnits: ULong? get() = PaykitUsdtProfile.units(amount)

    /** Whether Paykit priced it in the asset it pays. Bitkit never picks a rate for a request that agreed on none. */
    val isPriced: Boolean
        get() = when (rail) {
            PaykitMethodAttempt.Rail.LIGHTNING, PaykitMethodAttempt.Rail.ONCHAIN -> sats != null
            PaykitMethodAttempt.Rail.USDT -> usdtUnits != null
            null -> false
        }

    /** The same way for the [amount] the user entered. */
    fun paying(amount: Amount): PaykitDestination = copy(amount = amount)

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
