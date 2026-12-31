package to.bitkit.repositories

import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.PaymentState
import com.synonym.bitkitcore.PaymentType
import kotlinx.coroutines.flow.first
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

    private suspend fun row(paymentHash: String): Result<StoredLightningPayment> = runSuspendCatching {
        val row = (coreService.activity.getActivity(paymentHash.lowercase()) as? Activity.Lightning)?.v1
            ?.takeIf { it.txType == PaymentType.SENT }
        when (row?.status) {
            null -> StoredLightningPayment.NotKnown
            PaymentState.SUCCEEDED -> StoredLightningPayment.Paid(row.value, row.fee, row.preimage)
            PaymentState.PENDING -> StoredLightningPayment.Pending
            PaymentState.FAILED -> StoredLightningPayment.Failed
        }
    }.onFailure { Logger.warn("Failed to read the activity of '$paymentHash'", it, context = TAG) }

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

/** A pending or paid send of an invoice, which another send of it must not repeat. */
sealed interface EarlierSend {
    val paymentHash: String

    data class Pending(override val paymentHash: String) : EarlierSend

    data class Paid(override val paymentHash: String) : EarlierSend
}
