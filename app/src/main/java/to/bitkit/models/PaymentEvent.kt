package to.bitkit.models

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import to.bitkit.utils.jsonLogOf

/** The outcome of a Lightning payment, reported by [to.bitkit.repositories.LightningRepo]. */
@Serializable
sealed interface PaymentEvent {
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

fun PaymentEvent.toLogText(): String = jsonLogOf<PaymentEvent>(this)
