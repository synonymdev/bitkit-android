package to.bitkit.services.paykit

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import to.bitkit.models.PubkyPublicKeyFormat
import java.time.DateTimeException
import java.time.Instant
import java.time.OffsetDateTime

/** A payment made or received with Paykit v0.1 on Bitkit 3.2, as the requests' history shows it. */
@Serializable
data class LegacyPaykitPayment(
    /** As `pubky` and z32. */
    val contact: String,
    val value: String,
    val asset: String,
    /** Unix milliseconds. */
    val at: Long,
    val kind: Kind,
) {
    @Serializable
    enum class Kind {
        @SerialName("paid")
        PAID,

        /** Bitkit 3.2 never learned whether it went through. */
        @SerialName("pending")
        PENDING,

        @SerialName("received")
        RECEIVED,
    }
}

/**
 * The payments by their IDs: each attempt that didn't fail, each receipt written here, and each one a payee sent for a
 * payment without such an attempt. A payee's receipt also tells that an unresolved attempt went through.
 */
internal fun LegacyPaykitBackup.payments(): Map<String, LegacyPaykitPayment> {
    val confirmed = receipts.filterNot { it.preparedLocally }.mapNotNull { it.occasion() }.toSet()
    val attempts = paymentAttempts.filter { it.outcome != LegacyPaykitPaymentOutcome.FAILED }.mapNotNull { attempt ->
        val isPaid = attempt.outcome == LegacyPaykitPaymentOutcome.SUCCEEDED || attempt.occasion() in confirmed
        val kind = if (isPaid) LegacyPaykitPayment.Kind.PAID else LegacyPaykitPayment.Kind.PENDING
        payment(attempt.counterparty, attempt.amount, attempt.asset, attempt.admittedAt, kind)?.let { attempt to it }
    }
    val attempted = attempts.map { (attempt, _) -> attempt.occasion() }.toSet()
    val received = receipts.filter { it.preparedLocally || it.occasion() !in attempted }.mapNotNull { receipt ->
        val kind = if (receipt.preparedLocally) LegacyPaykitPayment.Kind.RECEIVED else LegacyPaykitPayment.Kind.PAID
        payment(receipt.counterparty, receipt.amount, receipt.asset, receipt.recordedAt, kind)
            ?.let { receipt.receiptId to it }
    }
    // Of two with one ID the first stays.
    return (attempts.map { (attempt, payment) -> attempt.attemptId to payment } + received).asReversed().toMap()
}

/** What one payment was for: a request, or one period of a subscription. */
private data class Occasion(val counterparty: String, val requestId: String, val startsAt: Instant?)

private fun LegacyPaykitPaymentAttempt.occasion() =
    Occasion(counterparty, paymentRequestId, periodStartsAt?.let(::instant))

private fun LegacyPaykitReceipt.occasion() =
    paymentRequestId?.let { Occasion(counterparty, it, periodStartsAt?.let(::instant)) }

private fun payment(
    counterparty: String,
    value: String?,
    asset: String?,
    time: String,
    kind: LegacyPaykitPayment.Kind,
): LegacyPaykitPayment? {
    val contact = PubkyPublicKeyFormat.canonicalized(counterparty)
    val at = instant(time)
    if (contact == null || value == null || asset == null || at == null) return null
    return LegacyPaykitPayment(contact, value, asset, at.toEpochMilli(), kind)
}

private fun instant(text: String): Instant? = try {
    OffsetDateTime.parse(text).toInstant()
} catch (_: DateTimeException) {
    null
}
