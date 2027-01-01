package to.bitkit.repositories

internal object PrivatePaykitErrorClassifier {
    fun isDuplicatePaymentError(error: Throwable): Boolean {
        val reason = generateSequence(error) { it.cause }.mapNotNull { it.message }
            .joinToString(separator = " ")
            .lowercase()
        return "duplicate payment" in reason || "duplicatepayment" in reason
    }
}
