// @file:Suppress("unused")

package to.bitkit.utils

open class AppError(
    override val message: String? = null,
    cause: Throwable? = null,
) : Exception(message, cause) {
    constructor(cause: Throwable) : this(cause.message, cause)
}

sealed class ServiceError(message: String) : AppError(message) {
    class PaymentDeadlineExpired : ServiceError("Payment deadline has expired")
    class PaymentStoppedAtSubmission : ServiceError("Payment stopped before it was submitted")
    class MnemonicNotFound : ServiceError("Mnemonic not found")
    class VssAuthRequired : ServiceError("VSS requires LNURL-auth")
}

class HttpError(message: String, val code: Int = 500, cause: Throwable? = null) : AppError(message, cause)

class RbfReplacementNotListed : AppError("The replacement is sent and has no activity yet")
class RbfOriginalConfirmed : AppError("The original transaction confirmed before its replacement")

/** Whether this, or an error it wraps, is [ServiceError.PaymentStoppedAtSubmission]: nothing was sent. */
fun Throwable.isStoppedAtSubmission(): Boolean =
    generateSequence(this) { it.cause }.any { it is ServiceError.PaymentStoppedAtSubmission }
