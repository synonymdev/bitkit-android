package to.bitkit.repositories

import breez_sdk_spark.ConversionInfo
import breez_sdk_spark.ConversionStatus
import breez_sdk_spark.CrossChainProvider
import breez_sdk_spark.CrossChainProviderContext
import breez_sdk_spark.CrossChainRoutePair
import breez_sdk_spark.Payment
import breez_sdk_spark.PaymentDetails
import breez_sdk_spark.PaymentStatus
import breez_sdk_spark.PrepareSendPaymentResponse
import breez_sdk_spark.SdkException
import breez_sdk_spark.SendPaymentMethod
import breez_sdk_spark.SparkAsset
import com.synonym.bitkitcore.CrossChainTransfer
import com.synonym.bitkitcore.CrossChainTransferStatus
import com.synonym.bitkitcore.LightningActivity
import com.synonym.bitkitcore.PaymentState
import com.synonym.bitkitcore.PaymentType
import com.synonym.bitkitcore.UsdtDestination
import kotlinx.serialization.Serializable
import to.bitkit.ext.create
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAsset
import to.bitkit.models.PaykitExchangeRate
import to.bitkit.models.PaykitUsdt
import to.bitkit.models.safe
import to.bitkit.services.SparkError
import to.bitkit.utils.AppError
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.util.UUID
import kotlin.time.Instant
import breez_sdk_spark.PaymentType as SparkPaymentType

/** The EVM chain id and USDT contract a cross-chain route to a USDT address must match. */
internal data class UsdtToken(val chainId: String, val contract: String)

/**
 * The USDT token Spending pays on [UsdtDestination], with the contracts bitkit-core's USDT module lists; null where
 * Spending pays none (Stable and Plasma until their chain ids are confirmed, and chains that aren't EVM).
 */
internal val UsdtDestination.usdtToken: UsdtToken?
    get() = when (this) {
        UsdtDestination.ARBITRUM -> UsdtToken(PaykitUsdt.CHAIN_ID, PaykitUsdt.TOKEN)
        UsdtDestination.ETHEREUM -> UsdtToken("1", "0xdac17f958d2ee523a2206206994597c13d831ec7")
        UsdtDestination.POLYGON -> UsdtToken("137", "0xc2132d05d31c914a87c6611c10748aeb04b58e8f")
        UsdtDestination.BASE -> UsdtToken("8453", "0xfde4c96c8593536e31f229ea8f37b2ada2699bb2")
        UsdtDestination.BSC -> UsdtToken("56", "0x55d398326f99059ff775485246999027b3197955")
        UsdtDestination.STABLE, UsdtDestination.PLASMA, UsdtDestination.SOLANA, UsdtDestination.TRON -> null
    }

/**
 * Orchestra's route that pays USDT on [destination] with Spark's bitcoin, matched by chain id and contract, never by
 * chain name.
 */
internal fun List<CrossChainRoutePair>.usdtRoute(destination: UsdtDestination): CrossChainRoutePair? {
    val token = destination.usdtToken ?: return null
    return firstOrNull { route ->
        route.provider == CrossChainProvider.ORCHESTRA &&
            route.chainId == token.chainId &&
            route.acceptedAssets.any { it.asset is SparkAsset.Bitcoin } &&
            route.contractAddress.equals(token.contract, ignoreCase = true)
    }
}

/** [usdtAmount], typed in USDT, in whole sats at [rate], rounded up. */
internal fun usdtToSats(usdtAmount: String, rate: PaykitExchangeRate?, nowMillis: Long): ULong =
    PaykitAmount.parseInput(PaykitAsset.USDT, usdtAmount).convertedTo(PaykitAsset.BTC, rate, nowMillis).atomic

/** [sats] in USDT base units at [rate], rounded down, so the amount shown never asks for more than [sats]. */
internal fun satsToUsdt(sats: ULong, rate: PaykitExchangeRate?, nowMillis: Long): ULong {
    val price = rate?.value(nowMillis) ?: throw UsdtSpendingError.RateUnavailable()
    return BigDecimal(sats.toString()).movePointLeft(PaykitAsset.BTC.decimals).multiply(price)
        .movePointRight(PaykitAsset.USDT.decimals).setScale(0, RoundingMode.DOWN).toBigIntegerExact().toULongSafe()
}

/** [value] in [decimals] as USDT base units (6 decimals), rounded by [mode]. */
internal fun toUsdtUnits(value: BigInteger, decimals: Int, mode: RoundingMode): ULong =
    BigDecimal(value, decimals).setScale(PaykitAsset.USDT.decimals, mode).unscaledValue().toULongSafe()

private fun BigInteger.toULongSafe(): ULong = when {
    signum() < 0 -> 0uL
    bitLength() > Long.SIZE_BITS -> ULong.MAX_VALUE
    else -> toString().toULong()
}

/** A quote to pay a USDT address from Spending, through the cross-chain [route]. */
data class UsdtSpendingQuote(
    /** Orchestra's quote id, which Spark keeps on the payment. */
    val id: String,
    val recipient: String,
    val destination: UsdtDestination,
    /**
     * The payment in USDT base units, Orchestra's fee included, which the review header and warnings show: what the
     * user typed, or for a maximum what the recipient gets plus the fee, so Max and the same figure typed match.
     */
    val usdtAmount: ULong,
    /** What Spark sends to Orchestra. */
    val amountInSats: ULong,
    /** Spark's own fee for the transfer to Orchestra. */
    val transferFeeSats: ULong,
    /** What Orchestra estimates the recipient gets, in USDT base units. */
    val recipientGets: ULong,
    /** Orchestra's fee, in USDT base units. */
    val fee: ULong,
    /** When the quote expires, in epoch seconds; null when Orchestra's time can't be read. */
    val expiresAt: ULong?,
    /** Spends all of Spending, its fees included. */
    val isMaximum: Boolean,
    val prepared: PrepareSendPaymentResponse,
    /** The wallet it was asked for, as `WalletConnectionRecovery` counts them, so after a wipe no other pays it. */
    val walletGeneration: Long? = null,
) {
    /** What leaves Spending: the amount Orchestra gets and Spark's transfer fee. */
    val debitSats: ULong get() = amountInSats.safe() + transferFeeSats.safe()
}

/** Reads Spark's prepared cross-chain payment as a quote for the review. */
internal fun PrepareSendPaymentResponse.toUsdtSpendingQuote(
    recipient: String,
    destination: UsdtDestination,
    usdtAmount: ULong,
    isMaximum: Boolean,
): UsdtSpendingQuote {
    val method = paymentMethod as? SendPaymentMethod.CrossChainAddress ?: throw UsdtSpendingError.Unavailable()
    if (listOf(method.route).usdtRoute(destination) == null) throw UsdtSpendingError.Unavailable()
    if (!method.recipientAddress.equals(recipient, ignoreCase = true)) throw UsdtSpendingError.Unavailable()
    val decimals = method.route.decimals.toInt()
    val recipientGets = toUsdtUnits(method.estimatedOut, decimals, RoundingMode.DOWN)
    val fee = toUsdtUnits(method.feeAmount, decimals, RoundingMode.UP)
    // Beyond Orchestra's fee, the recipient may get at most the SDK's default slippage, 1%, less than typed.
    if (!isMaximum && (recipientGets.safe() + fee.safe()).safe() + (usdtAmount / 100uL).safe() < usdtAmount) {
        throw UsdtSpendingError.RouteUnavailable()
    }
    return UsdtSpendingQuote(
        id = (method.providerContext as? CrossChainProviderContext.Orchestra)?.quoteId ?: UUID.randomUUID().toString(),
        recipient = recipient,
        destination = destination,
        usdtAmount = if (isMaximum) recipientGets.safe() + fee.safe() else usdtAmount,
        amountInSats = method.amountIn.toULongSafe(),
        transferFeeSats = method.sourceTransferFeeSats,
        recipientGets = recipientGets,
        fee = fee,
        expiresAt = runCatching { Instant.parse(method.expiresAt).epochSeconds.toULong() }.getOrNull(),
        isMaximum = isMaximum,
        prepared = this,
    )
}

/** Why Spending can't pay a USDT address. */
sealed class UsdtSpendingError(message: String, cause: Throwable? = null) : AppError(message, cause) {
    /** No route pays the address on its network, or cross-chain sends are off. */
    class Unavailable(cause: Throwable? = null) : UsdtSpendingError("Spending can't pay this USDT address", cause)

    /** The amount is outside the route's limits; [boundUsdCents] is the limit it crossed, where Orchestra gives it. */
    class AmountOutOfRange(val isTooSmall: Boolean, val boundUsdCents: ULong?, cause: Throwable? = null) :
        UsdtSpendingError("Amount is outside the route's limits", cause)

    class RouteUnavailable(cause: Throwable? = null) : UsdtSpendingError("The route is unavailable", cause)

    class InsufficientFunds(cause: Throwable? = null) :
        UsdtSpendingError("Spending can't cover the amount and fees", cause)

    class QuoteExpired : UsdtSpendingError("The quote expired")

    class RateUnavailable : UsdtSpendingError("The bitcoin price is unavailable")

    /**
     * A payment from Spending to a USDT address is not settled yet: an earlier one, or this one when its send call
     * failed in a way that may have sent it ([cause]).
     */
    class Pending(cause: Throwable? = null) :
        UsdtSpendingError("An earlier USDT payment from Spending is still pending", cause)

    /** An earlier send to this recipient, whose outcome the user never saw, went out: this payment is refused once. */
    class SentEarlier : UsdtSpendingError("An earlier USDT payment from Spending to this address went out")
}

/** Spark's error as the [UsdtSpendingError] the review shows, or itself. */
internal fun Throwable.toUsdtSpendingError(): Throwable = when (this) {
    is UsdtSpendingError -> this
    is SdkException.CrossChainAmountOutOfRange -> UsdtSpendingError.AmountOutOfRange(tooSmall, boundUsdCents, this)
    is SdkException.CrossChainRouteUnavailable -> UsdtSpendingError.RouteUnavailable(this)
    is SdkException.CrossChainDisabled -> UsdtSpendingError.Unavailable(this)
    is SdkException.InsufficientFunds -> UsdtSpendingError.InsufficientFunds(this)
    else -> this
}

/** Whether Spark refused the send before anything left the wallet. */
internal fun Throwable.isRefusedBeforeSend(): Boolean = this is SdkException.InsufficientFunds ||
    this is SdkException.CrossChainAmountOutOfRange || this is SdkException.CrossChainRouteUnavailable ||
    this is SdkException.CrossChainDisabled || this is SparkError.SendRefused || this is SparkError.NotConnected

/**
 * A payment from Spending to a USDT address that started, kept until Spark lists it, so the app never pays the same
 * quote twice, also after it was killed during the send.
 */
@Serializable
data class PendingUsdtSpendingSend(
    val quoteId: String,
    val recipient: String,
    val debitSats: ULong,
    /** Epoch seconds the send started. */
    val startedAt: Long,
    /**
     * The id Spark gives the deposit to Orchestra, sent as the send's idempotency key, so the deposit is found also
     * when the app was killed before Spark stored Orchestra's details on it. Null on journals written before it.
     */
    val transferId: String? = null,
    /** The recipient's USDT payment URI, the activity's invoice when Spark lists the deposit untagged. */
    val invoice: String? = null,
    /** Whether the user saw the send go out, so settling it later holds no payment to its recipient. */
    val isOutcomeSeen: Boolean = false,
) {
    /**
     * Whether [payment] is this send: by [transferId], so a missing deposit is never taken for another order; on a
     * journal without it, by Orchestra's quote id when the payment has one, else a send to [recipient] since
     * [startedAt].
     */
    fun matches(payment: Payment): Boolean {
        if (transferId != null) return payment.id == transferId && payment.paymentType == SparkPaymentType.SEND
        val info = payment.orchestraInfo() ?: return false
        if (info.quoteId.isNotEmpty()) return info.quoteId == quoteId
        return info.recipientAddress.equals(recipient, ignoreCase = true) && payment.timestamp.toLong() >= startedAt
    }
}

/** Orchestra's details of this wallet's send to a USDT address, or null when it is none. */
internal fun Payment.orchestraInfo(): ConversionInfo.Orchestra? =
    ((details as? PaymentDetails.Spark)?.conversionInfo as? ConversionInfo.Orchestra)
        ?.takeIf { paymentType == SparkPaymentType.SEND }

/**
 * A Lightning activity's delivery on another chain, as read from Spark and stored on the activity as bitkit-core's
 * `CrossChainTransfer`. Amounts are decimal strings in the asset's base units ([assetDecimals]).
 */
data class CrossChainTransferRecord(
    val provider: String,
    val orderId: String,
    val quoteId: String?,
    /** The paying wallet's Spark identity public key, in hex. */
    val sourcePubkey: String?,
    val chain: String,
    val chainId: String?,
    val asset: String,
    val assetDecimals: UInt,
    val assetContract: String?,
    val recipient: String,
    val estimatedAmount: String,
    val deliveredAmount: String?,
    val txHash: String?,
    val status: CrossChainTransferRecordStatus,
) {
    /** The recipient as a USDT payment URI, as the activity's invoice. */
    val paymentUri: String
        get() {
            val chain = chainId?.let { "@$it" }.orEmpty()
            return assetContract?.let { "ethereum:$it$chain/transfer?address=$recipient" }
                ?: "ethereum:$recipient$chain"
        }
}

enum class CrossChainTransferRecordStatus { PENDING, COMPLETED, FAILED, REFUND_NEEDED, REFUNDED }

/** Whether Orchestra's delivery ended, as delivered, failed or refunded. */
val CrossChainTransferRecord.isEnded: Boolean
    get() = status in setOf(
        CrossChainTransferRecordStatus.COMPLETED,
        CrossChainTransferRecordStatus.FAILED,
        CrossChainTransferRecordStatus.REFUNDED,
    )

/** Orchestra's order as the activity's cross-chain record, paid by the wallet with [sourcePubkey]. */
internal fun ConversionInfo.Orchestra.toCrossChainTransfer(sourcePubkey: String?) = CrossChainTransferRecord(
    provider = CrossChainProvider.ORCHESTRA.name.lowercase(),
    orderId = orderId,
    quoteId = quoteId,
    sourcePubkey = sourcePubkey,
    chain = chain,
    chainId = chainId,
    asset = asset,
    assetDecimals = assetDecimals,
    assetContract = assetContract,
    recipient = recipientAddress,
    estimatedAmount = estimatedOut.toString(),
    deliveredAmount = deliveredAmount?.toString(),
    txHash = externalTxHash,
    status = when (status) {
        ConversionStatus.PENDING -> CrossChainTransferRecordStatus.PENDING
        ConversionStatus.COMPLETED -> CrossChainTransferRecordStatus.COMPLETED
        ConversionStatus.FAILED -> CrossChainTransferRecordStatus.FAILED
        ConversionStatus.REFUND_NEEDED -> CrossChainTransferRecordStatus.REFUND_NEEDED
        ConversionStatus.REFUNDED -> CrossChainTransferRecordStatus.REFUNDED
    },
)

/**
 * The sent Lightning activity in Spending that records [payment] to a USDT address, with [transfer] as its delivery
 * when Spark has Orchestra's details, and the [existing] row's contact and seen time.
 */
internal fun usdtSpendingActivity(
    payment: Payment,
    transfer: CrossChainTransferRecord?,
    existing: LightningActivity?,
    invoice: String = transfer?.paymentUri.orEmpty(),
): LightningActivity = LightningActivity.create(
    id = payment.id,
    txType = PaymentType.SENT,
    // Pending until Orchestra delivers, so a settled row never changes back.
    status = when {
        payment.status == PaymentStatus.FAILED || transfer?.isFailedOrRefunded == true -> PaymentState.FAILED
        // With no Orchestra details, as after a kill before Spark stored them, delivery is unknown.
        transfer?.status == CrossChainTransferRecordStatus.COMPLETED -> PaymentState.SUCCEEDED
        else -> PaymentState.PENDING
    },
    value = payment.amount.toULongSafe(),
    invoice = invoice,
    timestamp = payment.timestamp,
    fee = payment.fees.toULongSafe(),
    contact = existing?.contact,
    seenAt = existing?.seenAt,
    crossChain = storedCrossChain(transfer, existing?.crossChain),
)

/**
 * The cross-chain record to store: [transfer] as read, keeping the [stored] wallet key, and for the same ended order
 * the delivered amount and transaction, the read lacks, or [stored] when there is no read or the read is behind an
 * ended delivery.
 */
private fun storedCrossChain(transfer: CrossChainTransferRecord?, stored: CrossChainTransfer?): CrossChainTransfer? {
    val previous = stored?.toRecord()
    if (transfer == null || (previous?.isEnded == true && !transfer.isEnded)) return stored
    return transfer.keepingDelivery(previous).toCore()
        .let { it.copy(sourcePubkey = it.sourcePubkey ?: stored?.sourcePubkey) }
}

/**
 * This read of a delivery with the delivered amount and transaction it lacks taken from [previous], a read of the same
 * ended order, as one another device backed up.
 */
internal fun CrossChainTransferRecord.keepingDelivery(previous: CrossChainTransferRecord?): CrossChainTransferRecord {
    if (previous == null || !previous.isEnded || !isEnded || previous.orderId != orderId) return this
    return copy(deliveredAmount = deliveredAmount ?: previous.deliveredAmount, txHash = txHash ?: previous.txHash)
}

/** The cross-chain record stored on an activity, as the app's record. */
internal fun CrossChainTransfer.toRecord() = CrossChainTransferRecord(
    provider = provider,
    orderId = orderId,
    quoteId = quoteId,
    sourcePubkey = sourcePubkey,
    chain = chain,
    chainId = chainId,
    asset = asset,
    assetDecimals = assetDecimals,
    assetContract = assetContract,
    recipient = recipient,
    estimatedAmount = estimatedAmount,
    deliveredAmount = deliveredAmount,
    txHash = txHash,
    status = CrossChainTransferRecordStatus.valueOf(status.name),
)

/** This record as bitkit-core's cross-chain transfer, stored on the activity. */
internal fun CrossChainTransferRecord.toCore() = CrossChainTransfer(
    provider = provider,
    orderId = orderId,
    quoteId = quoteId,
    sourcePubkey = sourcePubkey,
    chain = chain,
    chainId = chainId,
    asset = asset,
    assetDecimals = assetDecimals,
    assetContract = assetContract,
    recipient = recipient,
    estimatedAmount = estimatedAmount,
    deliveredAmount = deliveredAmount,
    txHash = txHash,
    status = CrossChainTransferStatus.valueOf(status.name),
)

/** Whether Orchestra's delivery failed or was refunded, so the recipient got nothing. */
val CrossChainTransferRecord.isFailedOrRefunded: Boolean
    get() = status == CrossChainTransferRecordStatus.FAILED || status == CrossChainTransferRecordStatus.REFUNDED

/** [recipient] as a USDT payment URI on [destination]'s token contract. */
internal fun usdtPaymentUri(recipient: String, destination: UsdtDestination): String {
    val token = destination.usdtToken ?: return recipient
    return "ethereum:${token.contract}@${token.chainId}/transfer?address=$recipient"
}

/** Where a payment from Spending to a USDT address stands: Spark's payment, and Orchestra's delivery once known. */
data class UsdtSpendingPayment(
    val id: String,
    val isFailed: Boolean,
    val transfer: CrossChainTransferRecord?,
)
