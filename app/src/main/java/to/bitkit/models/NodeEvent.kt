package to.bitkit.models

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import to.bitkit.utils.jsonLogOf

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
}
