package to.bitkit.ui.screens.paymentrequests

import androidx.annotation.StringRes
import com.synonym.paykit.Amount
import to.bitkit.R
import to.bitkit.ext.nowMillis
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAsset
import to.bitkit.models.PubkyProfile
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.services.paykit.PaykitBitcoin
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitSentRequest
import to.bitkit.services.paykit.PaykitUsdtProfile
import java.math.RoundingMode

/** A Paykit amount as the app shows it: dollars in cents and bitcoin in sats, rounded up, USDT in atomic units. */
internal fun Amount.toPaykitAmount(): PaykitAmount? = when (asset) {
    PaykitAsset.USD.code -> value.toBigDecimalOrNull()?.movePointRight(PaykitAsset.USD.decimals)
        ?.setScale(0, RoundingMode.CEILING)?.toPlainString()?.toULongOrNull()?.let { PaykitAmount(PaykitAsset.USD, it) }

    PaykitUsdtProfile.ASSET -> PaykitUsdtProfile.units(this)?.let { PaykitAmount(PaykitAsset.USDT, it) }
    else -> PaykitBitcoin.satsRoundedUp(this)?.let { PaykitAmount(PaykitAsset.BTC, it) }
}

// A contact whose name hasn't loaded yet shows its key, so no template names an empty contact.
internal fun List<PubkyProfile>.contactFor(publicKey: String): PubkyProfile =
    firstOrNull { PubkyPublicKeyFormat.matches(it.publicKey, publicKey) }?.withNameFallback()
        ?: PubkyProfile.placeholder(publicKey)

internal object PaymentRequestDisplay {
    private const val IDENTITY_UNCONFIRMED = "identity_unconfirmed"

    /** The text for a payment Paykit refused with [code]; [otherwise] is for a refusal without a text of its own. */
    @StringRes
    fun refusalRes(code: String, @StringRes otherwise: Int): Int =
        if (code == IDENTITY_UNCONFIRMED) R.string.wallet__payment_request_identity_unconfirmed else otherwise

    @StringRes
    fun statusRes(status: PaykitIncomingRequest.Status): Int = when (status) {
        PaykitIncomingRequest.Status.PAYABLE,
        PaykitIncomingRequest.Status.HELD,
        -> R.string.wallet__payment_request_waiting

        PaykitIncomingRequest.Status.BEING_PAID,
        PaykitIncomingRequest.Status.HANDLED_ELSEWHERE,
        -> R.string.wallet__payment_request_pending

        PaykitIncomingRequest.Status.MAY_BE_PAID -> R.string.wallet__payment_request_needs_check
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
        PaykitSentRequest.Status.ACCEPTED -> R.string.wallet__payment_request_pending
        PaykitSentRequest.Status.DECLINED -> R.string.wallet__payment_request_status_rejected
        PaykitSentRequest.Status.CANCELLED -> R.string.wallet__payment_request_status_canceled
        PaykitSentRequest.Status.PROOF_RECEIVED -> R.string.wallet__payment_request_status_proof_submitted
        PaykitSentRequest.Status.PAID -> R.string.wallet__payment_request_status_paid
        PaykitSentRequest.Status.FAILED -> R.string.wallet__payment_request_status_unavailable
    }

    /**
     * A sent request the payer never accepted shows as expired once past its expiry. It is shown only, never stored,
     * and an accepted request never expires, nor does one that may have been paid by a record still to load.
     */
    fun isExpired(request: PaykitSentRequest, nowMs: Long = nowMillis()): Boolean =
        request.isUnanswered && request.isPastExpiry(nowMs) && !request.isRecordUnloaded

    @StringRes
    fun statusRes(request: PaykitSentRequest, nowMs: Long = nowMillis()): Int = when {
        isExpired(request, nowMs) -> R.string.wallet__payment_request_status_expired
        request.wasNeverSent -> R.string.settings__support__title_unsuccess
        else -> statusRes(request.status)
    }

    /** Whether a sent request still waits for the payer's answer. */
    fun isActive(request: PaykitSentRequest, nowMs: Long = nowMillis()): Boolean =
        request.isUnanswered && !isExpired(request, nowMs)
}
