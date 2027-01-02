package to.bitkit.services.paykit

import com.synonym.bitkitcore.LegacyPaykitBackup
import com.synonym.bitkitcore.LegacyPaykitPaymentAttempt
import com.synonym.bitkitcore.LegacyPaykitPaymentOutcome
import com.synonym.bitkitcore.LegacyPaykitReceipt
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import to.bitkit.models.PubkyPublicKeyFormat
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

/** A payment made or received with Paykit v0.1 on Bitkit 3.2, as the requests' history shows it. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class LegacyPaykitPayment(
    /** As `pubky` and z32. */
    val contact: String,
    val value: String,
    val asset: String,
    /** Unix milliseconds. */
    val at: Long,
    val kind: Kind,
    /** What the payee wrote it is for, or the name of the subscription. */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val note: String = "",
    /** Whether an Allowance paid it without asking. */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val isAutoPaid: Boolean = false,
    /**
     * For one made, also a pending one, the ID of its request, with both ends of the period for one of a subscription.
     */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val paidFor: String = "",
) {
    /** The contact and [paidFor], null when that isn't known. */
    val occasion: Pair<String, String>? get() = (contact to paidFor).takeIf { paidFor.isNotEmpty() }

    @Serializable
    enum class Kind {
        @SerialName("paid")
        PAID,

        /** Bitkit 3.2 never learned whether it went through. */
        @SerialName("pending")
        PENDING,

        @SerialName("received")
        RECEIVED,

        /** Kept, so an older copy that calls it pending doesn't bring it back. The history leaves it out. */
        @SerialName("failed")
        FAILED,
    }
}

/** What Bitkit 3.2 kept for one identity, as the import takes it over. Both apps save it the same way. */
@Serializable
data class LegacyPaykitImportState(
    /** The contacts' names, `""` for one without, by their public keys. */
    val contacts: Map<String, String>,
    val blocked: List<String>,
    /** By their IDs. */
    val payments: Map<String, LegacyPaykitPayment>,
    /** Whether a subscription still ran when this was read. */
    val hadSubscription: Boolean,
)

/**
 * The payments by their IDs: each attempt, each receipt written here, and each one a payee sent for a payment without
 * an attempt that didn't fail. A payee's receipt also tells that an unresolved attempt went through, unless another one
 * for the same did.
 */
internal fun LegacyPaykitBackup.payments(): Map<String, LegacyPaykitPayment> {
    val succeeded = paymentAttempts.filter { it.outcome == LegacyPaykitPaymentOutcome.SUCCEEDED }.map { it.occasion() }
    val confirmed = receipts.filterNot { it.preparedLocally }.map { it.occasion() }.toSet() - succeeded.toSet()
    val attempts = paymentAttempts.mapNotNull { attempt ->
        val kind = when {
            attempt.outcome == LegacyPaykitPaymentOutcome.FAILED -> LegacyPaykitPayment.Kind.FAILED
            attempt.outcome == LegacyPaykitPaymentOutcome.SUCCEEDED -> LegacyPaykitPayment.Kind.PAID
            attempt.occasion() in confirmed -> LegacyPaykitPayment.Kind.PAID
            else -> LegacyPaykitPayment.Kind.PENDING
        }
        val isAutoPaid = attempt.isAutomatic && kind == LegacyPaykitPayment.Kind.PAID
        val paidFor = attempt.occasion().paidFor
        payment(attempt.counterparty, attempt.amount, attempt.asset, attempt.admittedAt, kind, paidFor)
            ?.let { attempt to it.copy(note = attempt.note.orEmpty(), isAutoPaid = isAutoPaid) }
    }
    val (failed, others) = attempts.partition { (_, payment) -> payment.kind == LegacyPaykitPayment.Kind.FAILED }
    val attempted = others.map { (attempt, _) -> attempt.occasion() }.toSet()
    val received = receipts.filter { it.preparedLocally || it.occasion() !in attempted }.mapNotNull { receipt ->
        val kind = if (receipt.preparedLocally) LegacyPaykitPayment.Kind.RECEIVED else LegacyPaykitPayment.Kind.PAID
        val paidFor = receipt.occasion().paidFor
        payment(receipt.counterparty, receipt.amount, receipt.asset, receipt.recordedAt, kind, paidFor)
            ?.let { receipt.receiptId to it.copy(note = receipt.note.orEmpty()) }
    }
    fun List<Pair<LegacyPaykitPaymentAttempt, LegacyPaykitPayment>>.byId() =
        map { (attempt, payment) -> attempt.attemptId to payment }
    // Of two with one ID the first stays.
    return (others.byId() + received + failed.byId()).asReversed().toMap()
}

/**
 * Whether a subscription, one the identity paid or its own, still ran at [now]. The old state doesn't tell, so one
 * counts until a whole period went by without a payment.
 */
internal fun LegacyPaykitBackup.hadSubscription(now: Instant): Boolean {
    val periods = paymentAttempts.filter { it.outcome != LegacyPaykitPaymentOutcome.FAILED }
        .map { it.periodStartsAt to it.periodEndsAt } + receipts.map { it.periodStartsAt to it.periodEndsAt }
    return periods.any { (start, end) ->
        val startsAt = start?.let(::instant)
        val endsAt = end?.let(::instant)
        startsAt != null && endsAt != null && endsAt + Duration.between(startsAt, endsAt) > now
    }
}

/**
 * What 3.2 made the ID of a receipt it sent from, but for the payment, which it kept nowhere: the payer, the request
 * and the start of the subscription's period.
 */
internal val LegacyPaykitReceipt.occasionKey: String
    get() = listOf(
        PubkyPublicKeyFormat.normalizedStored(counterparty).orEmpty(),
        paymentRequestId.orEmpty(),
        periodStartsAt.orEmpty(),
    ).joinToString("|")

/**
 * Those of [received], each a payment hash, transaction ID or USDT transfer ID, that these receipts are for, by the
 * receipt's ID. This map has each one's [occasionKey] by its ID.
 */
internal fun Map<String, String>.paymentsIn(received: Set<String>): Map<String, String> =
    mapNotNull { (id, occasion) -> received.firstOrNull { receiptId(occasion, it) == id }?.let { id to it } }.toMap()

private fun receiptId(occasionKey: String, payment: String): String {
    val seed = "bitkit-receipt|$occasionKey|${payment.lowercase()}"
    val hash = ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(seed.toByteArray()))
    // The version and variant bits of a random UUID.
    val high = hash.long and 0xF000L.inv() or 0x4000L
    val low = hash.long and (1L shl 62).inv() or Long.MIN_VALUE
    return UUID(high, low).toString()
}

/**
 * What one payment was for: a request, or one period of a subscription. [paidFor] is empty for a receipt without a
 * request.
 */
private data class Occasion(val counterparty: String, val paidFor: String)

private fun LegacyPaykitPaymentAttempt.occasion() =
    Occasion(counterparty, paidFor(paymentRequestId, periodStartsAt, periodEndsAt))

private fun LegacyPaykitReceipt.occasion() =
    Occasion(counterparty, paidFor(paymentRequestId, periodStartsAt, periodEndsAt))

/** Has both ends of a period in Unix milliseconds, as one moment can be written in several ways. */
private fun paidFor(requestId: String?, startsAt: String?, endsAt: String?): String {
    val ends = listOfNotNull(startsAt, endsAt).map { instant(it)?.toEpochMilli()?.toString() ?: it }
    return requestId?.let { (listOf(it) + ends).joinToString("|") }.orEmpty()
}

private fun payment(
    counterparty: String,
    value: String?,
    asset: String?,
    time: String,
    kind: LegacyPaykitPayment.Kind,
    paidFor: String,
): LegacyPaykitPayment? {
    val contact = PubkyPublicKeyFormat.canonicalizedStored(counterparty)
    val at = instant(time)
    if (contact == null || value == null || asset == null || at == null) return null
    val isMade = kind == LegacyPaykitPayment.Kind.PAID || kind == LegacyPaykitPayment.Kind.PENDING
    return LegacyPaykitPayment(contact, value, asset, at.toEpochMilli(), kind, paidFor = if (isMade) paidFor else "")
}

private fun instant(text: String): Instant? = try {
    OffsetDateTime.parse(text).toInstant()
} catch (_: DateTimeException) {
    null
}
