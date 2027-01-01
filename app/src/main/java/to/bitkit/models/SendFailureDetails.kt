package to.bitkit.models

data class SendFailureDetails(
    val message: String,
    val failureType: String,
    val paymentRequest: String? = null,
)
