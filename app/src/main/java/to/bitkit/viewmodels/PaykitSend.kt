package to.bitkit.viewmodels

import androidx.annotation.StringRes
import androidx.compose.runtime.Stable
import com.synonym.bitkitcore.LightningInvoice
import com.synonym.paykit.Amount
import com.synonym.paykit.RequestConversion
import to.bitkit.R
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAsset
import to.bitkit.models.satsToMsat
import to.bitkit.services.paykit.PaykitBitcoin
import to.bitkit.services.paykit.PaykitDestination
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitMethodAttempt.Rail
import to.bitkit.services.paykit.PaykitPayAgain
import to.bitkit.services.paykit.PaykitPaymentPlan
import to.bitkit.services.paykit.PaykitUsdtProfile
import to.bitkit.ui.screens.paymentrequests.PaymentRequestWarning
import to.bitkit.ui.screens.paymentrequests.toPaykitAmount
import to.bitkit.ui.utils.PAUSED_TOAST
import to.bitkit.utils.AppError
import java.util.UUID

/** The payment to a contact that the Send sheet reviews, with the ways Paykit can make it now. */
data class ContactPaymentContext(
    val publicKey: String,
    /** The contact's request it pays, null for a payment nobody asked for. */
    val request: PaykitIncomingRequest? = null,
    val destinations: List<PaykitDestination> = emptyList(),
    /** Whether [request] is the first payment of a subscription, approved with it. */
    val isFirstPayment: Boolean = false,
) {
    /** What Paykit pays: the key of the request, or the contact without one. */
    val id: String get() = request?.key ?: publicKey

    /** What the review says before the user pays [request]. */
    val warnings: List<PaymentRequestWarning>
        get() = buildList {
            if (request?.held != null) add(PaymentRequestWarning.HELD_AFTER_RESTORE)
            if (destinations.any { it.isInDoubtSinceLoss }) {
                val isPeriod = request?.period != null
                add(if (isPeriod) PaymentRequestWarning.PERIOD_BEFORE_LOSS else PaymentRequestWarning.BEFORE_LOSS)
            }
        }

    /** Whether it goes to the contact's public details, which anyone can see and pay. */
    val isPublic: Boolean get() = destinations.any { it.isPublic }

    fun reviewedWay(state: SendUiState): PaykitReviewedWay {
        val way = destinations.firstOrNull { it.rail == state.paykitRail }
        val spending = state.spendingOnchain
        return PaykitReviewedWay(way?.endpoint, way?.payload, spending?.feeSats, spending?.swapProvider)
    }

    /**
     * The way the reviewed payment in [state] goes, which costs what the review shows. Null while the picked balance
     * has no such way.
     */
    fun destination(state: SendUiState): PaykitDestination? =
        destinations.firstOrNull { it.rail == state.paykitRail }?.takeIf { it.costsShown(state) }

    /**
     * Whether the way reviewed in [state] costs what the subscription itself said: the amount asked, or as many USDT as
     * it asks dollars where it takes nothing else. Reaching an address from Spending has a fee it said nothing of.
     */
    fun costsAsSubscribed(state: SendUiState): Boolean {
        val way = destination(state) ?: return false
        val asked = request?.amount?.toPaykitAmount() ?: return false
        if (state.paykitUsesUsdt) {
            return request.isSettledInUsdt(asked) && way.amount.toPaykitAmount()?.value == asked.value
        }
        return asked.asset != PaykitAsset.USD && request.conversion == null && state.spendingOnchain == null &&
            way.confirmations.none(PaykitDestination::isShownInReview)
    }

    /** Whether Paykit was asked for the amount [state] shows, and not only for the ways there are to pay. */
    fun isPreviewed(state: SendUiState): Boolean =
        destinations.filter { it.isUsdt == state.paykitUsesUsdt }.all { it.costsShown(state) }

    /** The same payment with the ways Paykit has for the asset [state] pays now. */
    fun previewed(ways: List<PaykitDestination>, state: SendUiState): ContactPaymentContext =
        copy(destinations = ways + destinations.filter { it.isUsdt != state.paykitUsesUsdt })

    /** Whether [other] is paid at the same endpoints, whatever they cost: the first one of each rail, as shown. */
    fun hasSameEndpoints(other: ContactPaymentContext): Boolean {
        fun ContactPaymentContext.endpoints() =
            destinations.distinctBy { it.rail }.map { it.endpoint to it.payload }.toSet()
        return endpoints() == other.endpoints()
    }

    private fun PaykitDestination.costsShown(state: SendUiState): Boolean =
        if (state.paykitUsesUsdt) usdtUnits != null && usdtUnits == state.usdtUnits else sats == state.amount
}

/**
 * Asks whether to pay the contact [publicKey] as [again] says. Nothing is paid by the answer: Send opens for the
 * payment as for any other, or takes another swipe if it [isReviewed] already. An answer counts for this question only,
 * told by [id], and not for one that took its place.
 */
data class PayAgainPrompt(
    val publicKey: String,
    val again: PaykitPayAgain,
    val isReviewed: Boolean = false,
    val id: String = UUID.randomUUID().toString(),
)

private val PaykitDestination.isUsdt: Boolean get() = rail == Rail.USDT

/** Whether the payee takes only USDT for what it [asked]: a price in USDT, or in dollars at a rate it fixed. */
private fun PaykitIncomingRequest.isSettledInUsdt(asked: PaykitAmount): Boolean =
    acceptedEndpointIdentifiers == listOf(PaykitUsdtProfile.IDENTIFIER) && when (asked.asset) {
        PaykitAsset.USDT -> conversion == null
        PaykitAsset.USD -> conversion is RequestConversion.Fixed
        PaykitAsset.BTC -> false
    }

private val SendUiState.usdtUnits: ULong?
    get() = runCatching { PaykitAmount.parseInput(PaykitAsset.USDT, paykitAmount).atomic }.getOrNull()

/** What the user pays a contact, as Paykit is asked for it. Null while no amount is entered. */
internal val SendUiState.enteredAmount: Amount?
    get() = if (paykitUsesUsdt) {
        usdtUnits?.let(PaykitUsdtProfile::amount)
    } else {
        amount.takeIf { it > 0uL }?.let(PaykitBitcoin::amount)
    }

/** The endpoint a contact is paid at, and what Spending takes to reach an on-chain one, as the review shows them. */
data class PaykitReviewedWay(
    val endpoint: String?,
    val payload: String?,
    val spendingFeeSats: ULong?,
    val swapProvider: String?,
)

/** What the payee takes, as the review shows it, and how Spending reaches it. */
@Stable
data class PaykitRouteUi(
    /** What the Lightning endpoint asks, null when there is none. */
    val lightningSats: ULong? = null,
    /** What a request asks there exactly, as that can have a fraction of a sat. Null for a payment without one. */
    val requestMsats: ULong? = null,
    /** What the on-chain endpoint asks, null when there is none. */
    val onchainSats: ULong? = null,
    /** What the USDT endpoint asks in atomic units, null when there is none. */
    val usdtUnits: ULong? = null,
    val invoice: LightningInvoice? = null,
    val lnurl: LnurlParams.LnurlPay? = null,
    /** Set while Spending pays the on-chain endpoint. */
    val spendingOnchain: SpendingOnchain? = null,
    /** Set when the only way is an LNURL whose service gave no answer. */
    val isUnanswered: Boolean = false,
) {
    /**
     * What Spending pays at most to reach the on-chain endpoint, and the pubky of the swap provider when one carries
     * it, with its name when it is a contact.
     */
    @Stable
    data class SpendingOnchain(
        val feeSats: ULong,
        val swapProvider: String? = null,
        val swapProviderName: String? = null,
    )

    /** Whether the Lightning endpoint takes its amount: only an LNURL has limits. */
    val isLightningInLimits: Boolean
        get() {
            val sats = lightningSats ?: return false
            return lnurl == null || lnurl.accepts(requestMsats ?: satsToMsat(sats))
        }

    /** The same ways for the [sats] the user entered, which a contact is paid at whichever endpoint it has. */
    fun paying(sats: ULong): PaykitRouteUi = copy(
        lightningSats = lightningSats?.let { sats },
        onchainSats = onchainSats?.let { sats },
    )

    /** What the payment costs from [source], null when that balance can't reach the payee. */
    fun amount(source: SendFundingSource): PaykitAmount? = when (source) {
        SendFundingSource.Usdt -> usdtUnits?.let { PaykitAmount(PaykitAsset.USDT, it) }
        SendFundingSource.Spending -> (lightningSats ?: onchainSats)?.let { PaykitAmount(PaykitAsset.BTC, it) }
        SendFundingSource.Savings, is SendFundingSource.Hardware ->
            onchainSats?.let { PaykitAmount(PaykitAsset.BTC, it) }
    }
}

/** What Spending can do for a contact payment once its ways were checked. */
internal enum class PaykitRouteOutcome { READY, REFUSED, STALE }

internal val SendUiState.paykitRail: Rail
    get() = when {
        paykitUsesUsdt -> Rail.USDT
        payMethod == SendMethod.ONCHAIN || spendingOnchain != null -> Rail.ONCHAIN
        else -> Rail.LIGHTNING
    }

/** The invoice the request under review is paid with from Spending over Lightning, null when it is paid another way. */
internal val SendUiState.requestInvoice: LightningInvoice?
    get() = decodedInvoice?.takeIf {
        isPaymentRequest && lnurl == null && hardwareWalletId == null && paykitRail == Rail.LIGHTNING
    }

internal fun LnurlParams.LnurlPay.accepts(msats: ULong): Boolean = msats in data.minSendable..data.maxSendable

/**
 * The reviewed bitcoin payment as the payment method pays it, null while a fee it needs isn't known. One from Savings
 * goes out at [satsPerVbyte], for at most the network fee on the review and from the coins that fee is for.
 */
internal fun SendUiState.paykitPlan(satsPerVbyte: UInt? = null): PaykitPaymentPlan? = when {
    paykitUsesUsdt || hardwareWalletId != null -> null
    payMethod == SendMethod.LIGHTNING && spendingOnchain == null -> PaykitPaymentPlan(
        rail = Rail.LIGHTNING,
        amountSats = amount,
        tags = selectedTags,
        comment = comment.takeIf { lnurl is LnurlParams.LnurlPay && it.isNotBlank() },
    )
    payMethod == SendMethod.LIGHTNING -> PaykitPaymentPlan(
        rail = Rail.ONCHAIN,
        amountSats = amount,
        viaSpending = true,
        spendingFeeCapSats = spendingOnchain?.feeSats,
        swapProvider = spendingOnchain?.swapProvider,
        tags = selectedTags,
    )
    onchainFeeUi.sats == null || satsPerVbyte == null -> null
    else -> PaykitPaymentPlan(
        rail = Rail.ONCHAIN,
        amountSats = amount,
        satsPerVbyte = satsPerVbyte,
        savingsFeeCapSats = onchainFeeUi.sats.toULong(),
        coins = selectedUtxos?.map { it.outpoint } ?: onchainFeeUi.coins,
        sendMax = isMaxAmount && !isPaymentRequest,
        tags = selectedTags,
    )
}

/** Nothing was paid, for the reason [description] tells the user. */
internal class PaykitPaymentRefusedError(@StringRes val description: Int) : AppError("Paykit refused the payment")

/**
 * Nothing was paid, as the payment goes elsewhere or costs something else than its review showed, as its request is
 * over or may be paid already, or as an earlier payment holds it back. Send shows which, and [leavesReview] unless the
 * review shows where the payment goes now or takes another swipe.
 */
internal class PaykitPaymentChangedError(val leavesReview: Boolean) :
    AppError("Paykit payment changed since its review")

/** What a payment Paykit refused means for the user. */
internal enum class PaykitRefusal(
    @StringRes private val requestDescription: Int,
    val testTag: String,
    @StringRes private val requestTitle: Int = R.string.wallet__payment_request,
) {
    /** Paykit still reads or waits for something, and can pay once it has it. */
    WAITING(R.string.slashtags__error_pay_waiting_msg, "PaymentRequestWaitingForDetailsToast"),

    /** As [WAITING], for what Paykit can't use while this phone's clock is behind, which is the user's to correct. */
    CLOCK_BEHIND(R.string.wallet__contact_pay_clock_behind, "PaymentRequestWaitingForDetailsToast"),
    EXPIRED(R.string.wallet__payment_request_expired, "PaymentRequestExpiredToast"),
    CONTACT_UNCHECKED(R.string.wallet__payment_request_identity_unconfirmed, "PaymentRequestContactToast"),
    UNDER_WAY(R.string.wallet__payment_request_needs_check, "PaymentRequestPendingToast"),

    /** An earlier payment to the contact holds this one back, see [PayAgainPrompt] for one with no known end. */
    EARLIER_WAITS(R.string.usdt__error_pending, "ContactPaymentPendingToast"),
    UNAVAILABLE(R.string.wallet__payment_request_unavailable, "PaymentRequestUnavailableToast"),
    ALREADY_PAID(R.string.subscriptions__allowance_request_already_paid, "AllowanceRequestPaidToast"),

    /** The request's own invoice was paid outside of it, so any way to pay the request would pay twice. */
    INVOICE_PAID(R.string.wallet__send_quickpay__already_paid, "PaymentRequestInvoicePaidToast"),

    /** As [INVOICE_PAID], for a payment of the invoice that can still go through. */
    INVOICE_PENDING(
        R.string.hardware__send_payment_pending_text,
        "PaymentRequestInvoicePendingToast",
        R.string.hardware__send_payment_pending_title,
    ),

    /** The request was canceled or declined, or Paykit has it no more. */
    ENDED(R.string.wallet__payment_request_unavailable, "PaymentRequestUnavailableToast"),

    /** The payee changed where or what it is paid since the review, which shows it now for a new approval. */
    CHANGED(
        R.string.wallet__payment_request_mismatch,
        "PaymentFailedToast",
        R.string.wallet__toast_payment_failed_title,
    ),
    REFUSED(R.string.wallet__payment_request_refused, "PaymentRequestRefusedToast"),

    /** Another phone goes on with the wallet, in the words of its card. */
    PAUSED(
        R.string.subscriptions__phone_paused_description,
        PAUSED_TOAST,
        R.string.subscriptions__phone_paused_title,
    ),
    ;

    /** Whether its words say nothing about a request, so a contact paid without one gets them too. */
    private val namesNoRequest: Boolean
        get() = this in setOf(WAITING, CLOCK_BEHIND, CONTACT_UNCHECKED, UNDER_WAY, EARLIER_WAITS, PAUSED)

    /** Whether the review stays open for another swipe. */
    val keepsReview: Boolean
        get() = this in setOf(WAITING, CLOCK_BEHIND, CONTACT_UNCHECKED, EARLIER_WAITS)

    /**
     * Whether a USDT review is over with it, as for the other ways to pay, or shows where the payment goes now, or what
     * holds it back.
     */
    fun endsUsdtReview(isRequest: Boolean): Boolean = when (this) {
        CHANGED, ALREADY_PAID, UNDER_WAY, EARLIER_WAITS -> true
        EXPIRED, ENDED -> isRequest
        else -> false
    }

    @StringRes
    fun title(isRequest: Boolean): Int =
        if (isRequest || this == PAUSED) requestTitle else R.string.slashtags__error_pay_title

    @StringRes
    fun description(isRequest: Boolean): Int =
        if (isRequest || namesNoRequest) requestDescription else R.string.wallet__contact_pay_refused

    companion object {
        fun of(code: String?, isRequest: Boolean = true): PaykitRefusal = when (code) {
            "waiting_for_list", "records_unlisted", "records_not_listed", "read_again", "call_again", "client_not_now",
            "scope_keys_awaited", "value_awaits_key", "no_service_time",
            -> WAITING

            "waiting_for_list_clock_behind" -> CLOCK_BEHIND

            "deadline_passed", "payment_time_outside" -> EXPIRED
            "identity_unconfirmed", "identity_unavailable", "dispatch_unavailable", "transport_no_answer", "wait_ended",
            -> CONTACT_UNCHECKED

            "may_be_paid", "may_be_paid_reconcile", "payment_in_progress", "being_handled_by_other_wallet" -> UNDER_WAY
            "earlier_payment_unanswered" -> EARLIER_WAITS
            // A contact is asked again where it is paid now, which says why it can't be when it is nowhere.
            "no_destination" if !isRequest -> CHANGED
            "no_private_lists" if !isRequest -> CHANGED
            "already_paid" if isRequest -> ALREADY_PAID
            "invoice_paid" -> INVOICE_PAID
            "invoice_pending" -> INVOICE_PENDING
            "cancelled", "rejected", "not_found" -> ENDED
            "transfer", "destination", "already_paid", "blocked", "counterparty_blocked" -> UNAVAILABLE

            // After a conflict too: Paykit paid nothing, as its record of the payment kept changing.
            "destination_changed", "public_endpoint_changed", "conflict" -> CHANGED
            "paused" -> PAUSED
            else -> REFUSED
        }
    }
}
