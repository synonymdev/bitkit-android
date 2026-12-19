package to.bitkit.ui.screens.paymentrequests

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.synonym.paykit.Amount
import to.bitkit.R
import to.bitkit.ext.nowMillis
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAsset
import to.bitkit.models.PubkyProfile
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.services.paykit.PaykitBitcoin
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitPaymentConfirmation
import to.bitkit.services.paykit.PaykitSentRequest
import to.bitkit.services.paykit.PaykitUsdtProfile

/** A Paykit amount as the app shows it: bitcoin in sats (a fraction rounded up), USDT in atomic units. */
internal fun Amount.toPaykitAmount(): PaykitAmount? {
    PaykitUsdtProfile.units(this)?.let { return PaykitAmount(PaykitAsset.USDT, it) }
    return PaykitBitcoin.satsRoundedUp(this)?.let { PaykitAmount(PaykitAsset.BTC, it) }
}

internal val PaykitSentRequest.paykitAmount: PaykitAmount
    get() = usdtUnits?.let { PaykitAmount(PaykitAsset.USDT, it) } ?: PaykitAmount(PaykitAsset.BTC, sats)

// A contact whose name hasn't loaded yet shows its key, so no template names an empty contact.
internal fun List<PubkyProfile>.contactFor(publicKey: String): PubkyProfile =
    firstOrNull { PubkyPublicKeyFormat.matches(it.publicKey, publicKey) }?.withNameFallback()
        ?: PubkyProfile.placeholder(publicKey)

internal object PaymentRequestDisplay {
    @StringRes
    fun statusRes(status: PaykitIncomingRequest.Status): Int = when (status) {
        PaykitIncomingRequest.Status.PAYABLE -> R.string.wallet__payment_request_waiting
        PaykitIncomingRequest.Status.BEING_PAID,
        PaykitIncomingRequest.Status.HANDLED_ELSEWHERE,
        -> R.string.wallet__payment_request_status_pending

        PaykitIncomingRequest.Status.MAY_BE_PAID,
        PaykitIncomingRequest.Status.HELD,
        PaykitIncomingRequest.Status.BLOCKED,
        -> R.string.wallet__payment_request_status_action_required

        PaykitIncomingRequest.Status.PAID -> R.string.wallet__payment_request_status_paid
        PaykitIncomingRequest.Status.DECLINED -> R.string.wallet__payment_request_status_rejected
        PaykitIncomingRequest.Status.CANCELLED -> R.string.wallet__payment_request_status_canceled
        PaykitIncomingRequest.Status.EXPIRED -> R.string.wallet__payment_request_status_expired
        PaykitIncomingRequest.Status.UNAVAILABLE -> R.string.wallet__payment_request_status_unavailable
    }

    @StringRes
    fun statusRes(status: PaykitSentRequest.Status): Int = when (status) {
        PaykitSentRequest.Status.SENDING -> R.string.wallet__payment_request_sending
        PaykitSentRequest.Status.REQUESTED -> R.string.wallet__payment_request_waiting
        PaykitSentRequest.Status.ACCEPTED -> R.string.wallet__payment_request_status_accepted
        PaykitSentRequest.Status.DECLINED -> R.string.wallet__payment_request_status_rejected
        PaykitSentRequest.Status.CANCELLED -> R.string.wallet__payment_request_status_canceled
        PaykitSentRequest.Status.PROOF_RECEIVED -> R.string.wallet__payment_request_status_proof_submitted
        PaykitSentRequest.Status.PAID -> R.string.wallet__payment_request_status_paid
        PaykitSentRequest.Status.FAILED -> R.string.wallet__payment_request_status_unavailable
    }

    /**
     * A sent request the payer never accepted shows as expired once past its expiry. It is shown only, never stored,
     * and an accepted request never expires.
     */
    fun isExpired(request: PaykitSentRequest, nowMs: Long = nowMillis()): Boolean =
        (request.status == PaykitSentRequest.Status.SENDING || request.status == PaykitSentRequest.Status.REQUESTED) &&
            request.expiresAtMs?.let { it <= nowMs } == true

    @StringRes
    fun statusRes(request: PaykitSentRequest, nowMs: Long = nowMillis()): Int =
        if (isExpired(request, nowMs)) R.string.wallet__payment_request_status_expired else statusRes(request.status)

    fun isActive(request: PaykitSentRequest, nowMs: Long = nowMillis()): Boolean =
        !isExpired(request, nowMs) && isActive(request.status)

    /** Whether a request still waits on someone: the user to pay an incoming one, the payer to pay a sent one. */
    fun isActive(status: PaykitIncomingRequest.Status): Boolean = when (status) {
        PaykitIncomingRequest.Status.PAYABLE,
        PaykitIncomingRequest.Status.MAY_BE_PAID,
        PaykitIncomingRequest.Status.BEING_PAID,
        PaykitIncomingRequest.Status.HANDLED_ELSEWHERE,
        PaykitIncomingRequest.Status.HELD,
        PaykitIncomingRequest.Status.BLOCKED,
        -> true

        else -> false
    }

    fun isActive(status: PaykitSentRequest.Status): Boolean = when (status) {
        PaykitSentRequest.Status.SENDING,
        PaykitSentRequest.Status.REQUESTED,
        PaykitSentRequest.Status.ACCEPTED,
        PaykitSentRequest.Status.PROOF_RECEIVED,
        -> true

        else -> false
    }

    /** The question's copy, with a line more when the wallet can't verify its earlier payment history. */
    @Composable
    fun confirmationText(reason: PaykitPaymentConfirmation.Reason): String {
        val text = stringResource(confirmationRes(reason))
        if (reason !is PaykitPaymentConfirmation.Reason.MayBePaid || !reason.unverifiedHistory) return text
        return text + "\n\n" + stringResource(R.string.wallet__payment_request_unverified_history)
    }

    /** The copy for each question Paykit asks before it pays a request. */
    @StringRes
    fun confirmationRes(reason: PaykitPaymentConfirmation.Reason): Int = when (reason) {
        is PaykitPaymentConfirmation.Reason.MayBePaid if reason.pendingAtMethod > 0 ->
            R.string.wallet__payment_request_still_pending

        is PaykitPaymentConfirmation.Reason.MayBePaid if reason.otherAppFailed > 0 && reason.unknown == 0 ->
            R.string.wallet__payment_request_other_wallet_failed

        is PaykitPaymentConfirmation.Reason.MayBePaid -> R.string.wallet__payment_request_may_be_paid
        PaykitPaymentConfirmation.Reason.Blocked -> R.string.wallet__payment_request_blocked
        PaykitPaymentConfirmation.Reason.HeldAfterRestore -> R.string.wallet__payment_request_held_after_restore
        PaykitPaymentConfirmation.Reason.Transfer -> R.string.wallet__payment_request_transfer
        PaykitPaymentConfirmation.Reason.PricedByRate -> R.string.wallet__payment_request_priced_by_rate
    }
}
