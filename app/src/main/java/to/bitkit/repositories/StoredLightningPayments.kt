package to.bitkit.repositories

import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.ActivityFilter
import com.synonym.bitkitcore.LightningActivity
import com.synonym.bitkitcore.PaymentState
import com.synonym.bitkitcore.PaymentType
import kotlinx.coroutines.flow.first
import to.bitkit.data.AppCacheData
import to.bitkit.data.CacheStore
import to.bitkit.ext.runSuspendCatching
import to.bitkit.services.CoreService
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Clock
import breez_sdk_spark.PaymentStatus as SparkPaymentStatus

/**
 * What this phone stored of the Lightning payments the wallet sent, also of those an earlier version sent over its
 * Lightning node: the activities, and the hashes kept of node sends, which can lack an outcome. It is a local read that
 * waits for nothing. Neither tells which rail made a payment.
 */
@Singleton
class StoredLightningPayments @Inject constructor(
    private val coreService: CoreService,
    private val cacheStore: CacheStore,
    private val clock: Clock,
) {
    /**
     * What is stored of the send of [paymentHash], whether or not its invoice expired. A kept hash is pending also
     * beside a failed row, which can be of an earlier attempt, and so is anything that cannot be read.
     */
    suspend fun status(paymentHash: String): StoredLightningPayment {
        val row = row(paymentHash).getOrElse { return StoredLightningPayment.Pending }
        if (row is StoredLightningPayment.Paid) return row
        return if (isKept(paymentHash)) StoredLightningPayment.Pending else row
    }

    /**
     * The earlier send that refuses a new one of [paymentHash], or null when Spark's own checks decide. A pending one
     * refuses until the invoice being paid expires at [expiresAt], in epoch seconds, or for good when that is unknown.
     * A row beside a send that [sparkSend] finds is of that send, unless it is paid.
     */
    suspend fun refusal(
        paymentHash: String,
        expiresAt: Long?,
        sparkSend: suspend () -> SparkLightningSend,
    ): EarlierSend? {
        val row = row(paymentHash)
        if (row.getOrNull() is StoredLightningPayment.Paid) return EarlierSend.Paid(paymentHash)
        val spark = sparkSend()
        val isOnSpark = spark is SparkLightningSend.Found
        // Spark answers with its own payment
        if (spark is SparkLightningSend.Found && spark.status == SparkPaymentStatus.COMPLETED) return null
        val isPending = row.isFailure || isKept(paymentHash) ||
            !isOnSpark && row.getOrNull() == StoredLightningPayment.Pending
        val isValid = expiresAt == null || clock.now().epochSeconds < expiresAt
        return if (isPending && isValid) EarlierSend.Pending(paymentHash) else null
    }

    /**
     * What the wallet knows of its send of [paymentHash], with [spark] as Spark's record of it. A row beside a send
     * that Spark lists is of that send, unless it is paid. Pending is anything that can have gone out: also a send
     * Spark cannot tell of, a kept hash, whether or not its invoice expired, and what cannot be read. A failed row
     * alone tells nothing where a later attempt can be missing, see [AppCacheData.isFailedRowFinal].
     */
    suspend fun send(paymentHash: String, spark: SparkLightningSend): LightningSend {
        val activity = sentActivity(paymentHash)
        val stored = activity.getOrNull().toStored()
        val found = spark as? SparkLightningSend.Found
        val state = when {
            stored is StoredLightningPayment.Paid || found?.status == SparkPaymentStatus.COMPLETED ->
                PaymentState.SUCCEEDED
            activity.isFailure || spark == SparkLightningSend.Unavailable || isKept(paymentHash) -> PaymentState.PENDING
            found != null -> found.status.toPaymentState()
            stored == StoredLightningPayment.Failed && !isFailedRowFinal(activity.getOrNull()) -> null
            else -> stored?.toPaymentState()
        }
        return LightningSend(
            paymentHash = paymentHash,
            state = state,
            preimage = (stored as? StoredLightningPayment.Paid)?.preimage ?: found?.preimage,
        )
    }

    /**
     * Every send the wallet knows, judged as [send] does, with [spark] as the status of each of Spark's sends by hash.
     * Fails when the stored ones cannot be read, so that none is taken for one that was never made.
     */
    suspend fun sends(spark: Map<String, SparkPaymentStatus>): List<LightningSend> {
        val sparkStatuses = spark.mapKeys { it.key.lowercase() }
        val cache = cacheStore.data.first()
        val kept = cache.ldkSendHashes.toSet()
        val rows = coreService.activity.get(filter = ActivityFilter.LIGHTNING, txType = PaymentType.SENT)
            .filterIsInstance<Activity.Lightning>()
            .associate { it.v1.id.lowercase() to it.v1 }
        return (rows.keys + kept + sparkStatuses.keys).map { hash ->
            val row = rows[hash]
            val sparkStatus = sparkStatuses[hash]
            val state = when {
                row?.status == PaymentState.SUCCEEDED || sparkStatus == SparkPaymentStatus.COMPLETED ->
                    PaymentState.SUCCEEDED
                hash in kept -> PaymentState.PENDING
                sparkStatus != null -> sparkStatus.toPaymentState()
                row?.status == PaymentState.FAILED && !cache.isFailedRowFinal(row.timestamp.toLong()) -> null
                else -> row?.status
            }
            // The amount of a failed row is of an attempt that did not pay
            val amountSats = row?.takeIf { it.status != PaymentState.FAILED || sparkStatus != null }?.value
            LightningSend(paymentHash = hash, state = state, amountSats = amountSats, preimage = row?.preimage)
        }
    }

    /** Whether a payment to the invoice with [paymentHash] is stored as received. */
    suspend fun isReceived(paymentHash: String): Boolean = runSuspendCatching {
        (coreService.activity.getActivity(paymentHash.lowercase()) as? Activity.Lightning)?.v1
            ?.let { it.txType == PaymentType.RECEIVED && it.status == PaymentState.SUCCEEDED } == true
    }.onFailure { Logger.warn("Failed to read the received activity of '$paymentHash'", it, context = TAG) }
        .getOrDefault(false)

    private suspend fun row(paymentHash: String): Result<StoredLightningPayment> =
        sentActivity(paymentHash).map { it.toStored() }

    private suspend fun sentActivity(paymentHash: String): Result<LightningActivity?> = runSuspendCatching {
        (coreService.activity.getActivity(paymentHash.lowercase()) as? Activity.Lightning)?.v1
            ?.takeIf { it.txType == PaymentType.SENT }
    }.onFailure { Logger.warn("Failed to read the activity of '$paymentHash'", it, context = TAG) }

    private suspend fun isFailedRowFinal(row: LightningActivity?): Boolean = row != null &&
        runSuspendCatching { cacheStore.data.first().isFailedRowFinal(row.timestamp.toLong()) }.getOrDefault(false)

    private suspend fun isKept(paymentHash: String): Boolean =
        runSuspendCatching { paymentHash.lowercase() in cacheStore.data.first().ldkSendHashes }
            .onFailure { Logger.warn("Failed to read the kept node sends", it, context = TAG) }
            .getOrDefault(true)

    companion object {
        private const val TAG = "StoredLightningPayments"
    }
}

sealed interface StoredLightningPayment {
    /** [preimage] is null when the stored activity has none, which proves nothing but still means it was paid. */
    data class Paid(val amountSats: ULong, val feeSats: ULong?, val preimage: String?) : StoredLightningPayment

    data object Pending : StoredLightningPayment

    data object Failed : StoredLightningPayment

    data object NotKnown : StoredLightningPayment
}

/**
 * A Lightning send of the wallet, over Spark or over the node of an earlier version. [state] is null when nothing knows
 * of it. [preimage] can be missing also when it was paid, [amountSats] is what the payee got, where it is stored.
 */
data class LightningSend(
    val paymentHash: String,
    val state: PaymentState?,
    val amountSats: ULong? = null,
    val preimage: String? = null,
)

private fun LightningActivity?.toStored(): StoredLightningPayment = when (this?.status) {
    null -> StoredLightningPayment.NotKnown
    PaymentState.SUCCEEDED -> StoredLightningPayment.Paid(value, fee, preimage)
    PaymentState.PENDING -> StoredLightningPayment.Pending
    PaymentState.FAILED -> StoredLightningPayment.Failed
}

private fun SparkPaymentStatus.toPaymentState() = when (this) {
    SparkPaymentStatus.COMPLETED -> PaymentState.SUCCEEDED
    SparkPaymentStatus.PENDING -> PaymentState.PENDING
    SparkPaymentStatus.FAILED -> PaymentState.FAILED
}

private fun StoredLightningPayment.toPaymentState() = when (this) {
    is StoredLightningPayment.Paid -> PaymentState.SUCCEEDED
    StoredLightningPayment.Pending -> PaymentState.PENDING
    StoredLightningPayment.Failed -> PaymentState.FAILED
    StoredLightningPayment.NotKnown -> null
}

/** A pending or paid send of an invoice, which another send of it must not repeat. */
sealed interface EarlierSend {
    val paymentHash: String

    data class Pending(override val paymentHash: String) : EarlierSend

    data class Paid(override val paymentHash: String) : EarlierSend
}
