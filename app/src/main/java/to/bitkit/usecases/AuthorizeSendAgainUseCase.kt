package to.bitkit.usecases

import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.WalletScope
import to.bitkit.repositories.OnchainSendAttempt
import to.bitkit.repositories.OnchainSendEvidence
import to.bitkit.repositories.PaykitPaymentProofRepo
import to.bitkit.repositories.PaykitPaymentRequest
import to.bitkit.repositories.PaykitPaymentRequestError
import to.bitkit.repositories.PaykitPaymentRequestId
import to.bitkit.repositories.PaykitPaymentRequestRepo
import to.bitkit.repositories.SparkExitRepo
import to.bitkit.utils.AppError
import javax.inject.Inject
import kotlin.time.Instant

/**
 * A payment from Savings that is about to be sent once more: again unchanged, or at a higher fee.
 *
 * @property txids Every transaction of it that is known here, oldest first.
 * @property payerIdentity Who paid the request, null for a payment without one.
 * @property attempt The send journal's attempt while it is open, null for a payment that closed.
 */
data class OnchainSendAgain(
    val address: String,
    val amountSats: ULong,
    val txids: List<String>,
    val orderId: String? = null,
    val requestId: PaykitPaymentRequestId? = null,
    val payerIdentity: String? = null,
    val attempt: OnchainSendAttempt? = null,
) {
    constructor(attempt: OnchainSendAttempt) : this(
        address = attempt.address,
        amountSats = attempt.amountSats,
        txids = attempt.candidateTxids,
        orderId = attempt.orderId,
        requestId = attempt.requestId,
        payerIdentity = attempt.payerIdentity,
        attempt = attempt,
    )
}

/** Blocktank no longer sells channels, so the payment of an order is never sent again. */
class TransferUnavailableError : AppError("Transfers to spending are unavailable")

/**
 * Whether a payment may be sent once more, whatever asks for it. A check that cannot be read refuses.
 *
 * Asked before the user approves, and again right before the broadcast. It returns the time until which the payment
 * may be sent, or null without a limit. PIN and biometrics stay with the screen.
 */
class AuthorizeSendAgainUseCase @Inject constructor(
    private val sparkExitRepo: SparkExitRepo,
    private val paykitPaymentRequestRepo: PaykitPaymentRequestRepo,
    private val paykitPaymentProofRepo: PaykitPaymentProofRepo,
) {
    suspend operator fun invoke(payment: OnchainSendAgain): Result<Instant?> = runSuspendCatching {
        if (payment.orderId != null) throw TransferUnavailableError()
        // A Spark exit's funding is paid again only while the exit still asks for it
        sparkExitRepo.authorizePayAgain(payment.attempt ?: payment.asClosedAttempt())
        val requestId = payment.requestId ?: return@runSuspendCatching null
        val request = findRequest(requestId) ?: throw PaykitPaymentRequestError.RequestUnavailable
        val attempt = payment.attempt
        if (attempt != null) {
            paykitPaymentRequestRepo.ensurePaymentAllowed(request).getOrThrow()
            paykitPaymentProofRepo.authorizeOnchainRecovery(request, attempt).getOrThrow()
        } else {
            paykitPaymentRequestRepo.ensureClosedPaymentAllowed(request).getOrThrow()
            paykitPaymentProofRepo.authorizeClosedOnchainPayment(request, payment).getOrThrow()
        }
    }

    private fun findRequest(id: PaykitPaymentRequestId): PaykitPaymentRequest? =
        (paykitPaymentRequestRepo.pendingRequests.value + paykitPaymentRequestRepo.paymentRequestHistory.value)
            .firstOrNull { it.id == id }

    // The exit is found by the address and tells its payments by their txids, so these are all it looks at
    private fun OnchainSendAgain.asClosedAttempt() = OnchainSendAttempt(
        walletId = WalletScope.default,
        attemptId = "",
        requestId = requestId,
        orderId = null,
        address = address,
        amountSats = amountSats,
        isMaxAmount = false,
        feeRateSatsPerVByte = 0uL,
        isTransfer = false,
        channelId = null,
        tags = emptyList(),
        evidence = OnchainSendEvidence.Accepted,
        txid = txids.lastOrNull(),
        candidateTxids = txids,
    )
}
