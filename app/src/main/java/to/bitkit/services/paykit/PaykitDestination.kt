package to.bitkit.services.paykit

import com.synonym.paykit.Amount
import com.synonym.paykit.PaymentRefusal
import com.synonym.paykit.PaymentResult
import com.synonym.paykit.RefusalKind
import com.synonym.paykit.RequestId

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
}

/**
 * The wallet calls that show where a payment goes before it is paid, and that pay a contact without a request.
 * `NativeWallet` takes them on in the Paykit releases that have them; until then nothing provides them.
 */
interface PaykitDestinationWallet {
    /**
     * Where paying [id] can go now, the wallet's first choice first, with [confirmed] accepted. Pays nothing; throws
     * the refusal a payment gets.
     */
    suspend fun requestDestinations(id: RequestId, confirmed: List<PaymentRefusal>): List<PaykitDestination>

    /** Where paying [payee] the [amount] can go now: to its private list, or to its public endpoints if [isPublic]. */
    suspend fun contactDestinations(
        payee: ByteArray,
        amount: Amount,
        isPublic: Boolean,
        confirmed: List<PaymentRefusal>,
    ): List<PaykitDestination>

    /** Pays [id] to exactly [destination], with its confirmations accepted. */
    suspend fun payRequest(id: RequestId, destination: PaykitDestination): PaymentResult

    /** Pays [payee] the amount of [destination] to exactly that, at its public endpoint only if it is one. */
    suspend fun payWithoutRequest(payee: ByteArray, destination: PaykitDestination): PaymentResult
}
