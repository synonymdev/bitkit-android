package to.bitkit.services.paykit

import android.content.Context
import androidx.annotation.StringRes
import com.synonym.bitkitcore.UsdtException
import kotlinx.serialization.Serializable
import org.lightningdevkit.ldknode.NodeException
import org.lightningdevkit.ldknode.PaymentFailureReason
import to.bitkit.R
import to.bitkit.ext.toSendFailureDetails
import to.bitkit.ext.toUserMessage
import to.bitkit.models.SendFailureDetails
import to.bitkit.repositories.OnchainSendBlockedError
import to.bitkit.repositories.OnchainSendChangedError
import to.bitkit.services.SparkError
import to.bitkit.utils.asNodeException

/** Why a payment ended unpaid, as the user is told. Kept with its attempt by name, so a name never changes. */
@Serializable
enum class PaykitPaymentFailure(
    @StringRes val description: Int? = null,
    /** The node's own reason, which has its words already. */
    private val nodeReason: PaymentFailureReason? = null,
) {
    ALREADY_PAID(R.string.wallet__send_quickpay__already_paid),

    /** An earlier payment of the invoice can still go through, so paying another way could pay twice. */
    INVOICE_PENDING(R.string.hardware__send_payment_pending_text),

    /** Paid for another request or billing period, whose payee could not tell this payment from that one. */
    ADDRESS_ALREADY_PAID(R.string.wallet__payment_request_refused),
    REQUEST_EXPIRED(R.string.wallet__payment_request_expired),
    REQUEST_UNAVAILABLE(R.string.wallet__payment_request_unavailable),
    INVOICE_EXPIRED(R.string.other__scan__error__expired),
    INVOICE_MISMATCH(R.string.wallet__payment_request_mismatch),

    /** The endpoint holds nothing this wallet can pay, whatever the amount. */
    ENDPOINT_UNUSABLE(R.string.wallet__send_paykit_no_route__description),
    BELOW_MINIMUM(R.string.wallet__lnurl_pay__error_min__description),
    ABOVE_MAXIMUM(R.string.wallet__lnurl_pay__error_max__description),
    RESTORED_INVOICE(R.string.wallet__payment_restored_invoice),
    BALANCE_TOO_LOW(R.string.wallet__send_amount_exceeded__description),
    FEE_CHANGED(R.string.wallet__send_fee_changed_not_sent),

    /** Spending can't pay it the way the user reviewed any more, though maybe another way. */
    ROUTE_CHANGED(R.string.wallet__contact_pay_refused),

    /** Savings sends one payment at a time, and the one before isn't settled. */
    EARLIER_SEND_OPEN(R.string.wallet__send_pending__blocked_new_send),

    /** An earlier payment to the contact, which the user was asked about, went through before this one left. */
    EARLIER_PAID(R.string.wallet__contact_pay_refused),
    WITHDRAWAL_SETTLING(R.string.wallet__send_paykit_withdrawal_settling__description),
    USDT_BALANCE_TOO_LOW(R.string.usdt__error_balance),
    USDT_QUOTE_EXPIRED(R.string.usdt__error_expired),
    USDT_PENDING(R.string.usdt__error_pending),
    RECIPIENT_REJECTED(nodeReason = PaymentFailureReason.RECIPIENT_REJECTED),
    ABANDONED(nodeReason = PaymentFailureReason.USER_ABANDONED),
    RETRIES_EXHAUSTED(nodeReason = PaymentFailureReason.RETRIES_EXHAUSTED),
    ROUTE_NOT_FOUND(nodeReason = PaymentFailureReason.ROUTE_NOT_FOUND),
    PAYMENT_EXPIRED(nodeReason = PaymentFailureReason.PAYMENT_EXPIRED),
    UNKNOWN_REQUIRED_FEATURES(nodeReason = PaymentFailureReason.UNKNOWN_REQUIRED_FEATURES),
    ;

    companion object {
        fun of(reason: PaymentFailureReason?): PaykitPaymentFailure? =
            reason?.let { known -> entries.firstOrNull { it.nodeReason == known } }

        /** What the user is told about a send [error] stopped, null when there is no more to say than that. */
        fun of(error: Throwable): PaykitPaymentFailure? =
            generateSequence(error) { it.cause }.firstNotNullOfOrNull(::named)

        private fun named(error: Throwable): PaykitPaymentFailure? = when (error) {
            is PaykitRailNotSent -> error.failure
            is SparkError.InvoiceExpired -> INVOICE_EXPIRED
            is SparkError.RestoredInvoiceUnverified -> RESTORED_INVOICE
            is SparkError.WithdrawalOverBalance -> BALANCE_TOO_LOW
            is SparkError.WithdrawalFeeChanged, is OnchainSendChangedError -> FEE_CHANGED
            is OnchainSendBlockedError -> EARLIER_SEND_OPEN
            is SparkError.WithdrawalPending -> WITHDRAWAL_SETTLING
            is UsdtException.InsufficientBalance -> USDT_BALANCE_TOO_LOW
            is UsdtException.QuoteExpired, is UsdtException.SubmissionDeadlineExpired -> USDT_QUOTE_EXPIRED
            is UsdtException.PendingTransfer -> USDT_PENDING
            else -> BALANCE_TOO_LOW.takeIf { error.asNodeException() is NodeException.InsufficientFunds }
        }

        /** What the payment error screen shows for a payment, of the invoice [paymentRequest] if any, not made. */
        fun details(
            failure: PaykitPaymentFailure?,
            context: Context,
            paymentRequest: String? = null,
            minimumAmount: String? = null,
        ): SendFailureDetails = failure?.nodeReason?.toSendFailureDetails(context, paymentRequest)
            ?: SendFailureDetails(
                message = message(failure, context, minimumAmount),
                failureType = failure?.name ?: "Unknown",
                resetRoutingCachesOnRetry = false,
                paymentRequest = paymentRequest,
            )

        /**
         * Why a payment wasn't made, or only that it wasn't when there is no more to say. [minimumAmount] is the least
         * the endpoint takes, as it is shown.
         */
        fun message(failure: PaykitPaymentFailure?, context: Context, minimumAmount: String? = null): String {
            failure ?: return context.getString(R.string.wallet__payment_request_failed)
            val text = failure.description?.let { context.getString(it) }
                ?: return failure.nodeReason.toUserMessage(context)
            return minimumAmount?.let { text.replace("{amount}", it) } ?: text
        }
    }
}
