package to.bitkit.models

import kotlin.time.Instant

/** A payment request as the user fills it in, before it is sent. */
data class PaykitPaymentRequestDraft(
    val amount: PaykitAmount,
    val note: String,
    val expiresAt: Instant,
    val acceptedPaymentEndpointIdentifiers: List<String>? = null,
)

/** Someone a payment request can be sent to. */
data class PaykitPaymentRequestTarget(
    val publicKey: String,
)

/** Whether the saved contacts' payment request eligibility is known. */
enum class PaykitPaymentRequestTargetsStatus {
    Loading,
    Loaded,
    Failed,
}
