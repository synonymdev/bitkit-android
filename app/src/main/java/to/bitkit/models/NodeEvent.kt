package to.bitkit.models

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.lightningdevkit.ldknode.Event
import to.bitkit.utils.jsonLogOf
import org.lightningdevkit.ldknode.PaymentFailureReason as LdkPaymentFailureReason

/** An event [to.bitkit.repositories.LightningRepo] reports to the app, in the order it happened. */
sealed interface NodeEvent

/** The outcome of a Lightning payment, whichever rail it went over. */
@Serializable
sealed interface PaymentEvent : NodeEvent {
    @Serializable
    @SerialName("PaymentReceived")
    data class Received(
        val paymentId: String?,
        val paymentHash: String,
        val amountMsat: ULong,
    ) : PaymentEvent

    @Serializable
    @SerialName("PaymentSuccessful")
    data class Successful(
        val paymentId: String?,
        val paymentHash: String,
        val paymentPreimage: String?,
        val feePaidMsat: ULong?,
    ) : PaymentEvent

    @Serializable
    @SerialName("PaymentFailed")
    data class Failed(
        val paymentId: String?,
        val paymentHash: String?,
        val reason: PaymentFailureReason?,
    ) : PaymentEvent
}

/** Any ldk-node event that is not a payment outcome: on-chain, channel, sync and probe events. */
data class LdkNodeEvent(val event: Event) : NodeEvent

/** Why a Lightning payment failed. The names are shown as the failure type on the send error screen. */
enum class PaymentFailureReason {
    RECIPIENT_REJECTED,
    USER_ABANDONED,
    RETRIES_EXHAUSTED,
    PAYMENT_EXPIRED,
    ROUTE_NOT_FOUND,
    UNEXPECTED_ERROR,
    UNKNOWN_REQUIRED_FEATURES,
    INVOICE_REQUEST_EXPIRED,
    INVOICE_REQUEST_REJECTED,
    BLINDED_PATH_CREATION_FAILED,
}

fun NodeEvent.toLogText(): String = when (this) {
    is PaymentEvent -> jsonLogOf<PaymentEvent>(this)
    is LdkNodeEvent -> jsonLogOf(event)
}

fun Event.toNodeEvent(): NodeEvent = when (this) {
    is Event.PaymentReceived -> PaymentEvent.Received(paymentId, paymentHash, amountMsat)
    is Event.PaymentSuccessful -> PaymentEvent.Successful(paymentId, paymentHash, paymentPreimage, feePaidMsat)
    is Event.PaymentFailed -> PaymentEvent.Failed(paymentId, paymentHash, reason?.toPaymentFailureReason())
    else -> LdkNodeEvent(this)
}

private fun LdkPaymentFailureReason.toPaymentFailureReason(): PaymentFailureReason = when (this) {
    LdkPaymentFailureReason.RECIPIENT_REJECTED -> PaymentFailureReason.RECIPIENT_REJECTED
    LdkPaymentFailureReason.USER_ABANDONED -> PaymentFailureReason.USER_ABANDONED
    LdkPaymentFailureReason.RETRIES_EXHAUSTED -> PaymentFailureReason.RETRIES_EXHAUSTED
    LdkPaymentFailureReason.PAYMENT_EXPIRED -> PaymentFailureReason.PAYMENT_EXPIRED
    LdkPaymentFailureReason.ROUTE_NOT_FOUND -> PaymentFailureReason.ROUTE_NOT_FOUND
    LdkPaymentFailureReason.UNEXPECTED_ERROR -> PaymentFailureReason.UNEXPECTED_ERROR
    LdkPaymentFailureReason.UNKNOWN_REQUIRED_FEATURES -> PaymentFailureReason.UNKNOWN_REQUIRED_FEATURES
    LdkPaymentFailureReason.INVOICE_REQUEST_EXPIRED -> PaymentFailureReason.INVOICE_REQUEST_EXPIRED
    LdkPaymentFailureReason.INVOICE_REQUEST_REJECTED -> PaymentFailureReason.INVOICE_REQUEST_REJECTED
    LdkPaymentFailureReason.BLINDED_PATH_CREATION_FAILED -> PaymentFailureReason.BLINDED_PATH_CREATION_FAILED
}
