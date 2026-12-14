package to.bitkit.test

import breez_sdk_spark.ConversionInfo
import breez_sdk_spark.ConversionStatus
import breez_sdk_spark.CrossChainAcceptedAsset
import breez_sdk_spark.CrossChainFeeMode
import breez_sdk_spark.CrossChainProvider
import breez_sdk_spark.CrossChainProviderContext
import breez_sdk_spark.CrossChainRouteLimits
import breez_sdk_spark.CrossChainRoutePair
import breez_sdk_spark.FeePolicy
import breez_sdk_spark.Payment
import breez_sdk_spark.PaymentDetails
import breez_sdk_spark.PaymentMethod
import breez_sdk_spark.PaymentStatus
import breez_sdk_spark.PaymentType
import breez_sdk_spark.PrepareSendPaymentResponse
import breez_sdk_spark.SendPaymentMethod
import breez_sdk_spark.SparkAsset
import java.math.BigInteger

/** Builders of Breez SDK values for payments from Spending to USDT addresses. */
object UsdtSpendingFixtures {
    const val RECIPIENT = "0x1111111111111111111111111111111111111111"
    const val USDT0 = "0xFd086bC7CD5C481DCC9C85ebE478A1C0b69FCbb9"
    const val QUOTE_ID = "quote-1"
    const val PAYMENT_ID = "payment-1"

    fun route(
        provider: CrossChainProvider = CrossChainProvider.ORCHESTRA,
        chain: String = "arbitrum",
        chainId: String = "42161",
        asset: String = "USDT0",
        contractAddress: String? = USDT0,
        acceptsBitcoin: Boolean = true,
    ) = CrossChainRoutePair(
        provider = provider,
        chain = chain,
        chainId = chainId,
        asset = asset,
        contractAddress = contractAddress,
        decimals = 6u,
        exactOutEligible = false,
        acceptedAssets = listOf(
            CrossChainAcceptedAsset(
                if (acceptsBitcoin) SparkAsset.Bitcoin else SparkAsset.Token("btkn1usdb"),
                CrossChainRouteLimits(BigInteger.valueOf(1_200), null, 80uL, null),
            ),
        ),
        deliveryMethods = emptyList(),
    )

    fun prepared(
        amountIn: Long = 1_500,
        transferFeeSats: ULong = 3uL,
        estimatedOut: Long = 980_000,
        feeAmount: Long = 20_000,
        expiresAt: String = "2027-06-01T00:00:00Z",
        feeMode: CrossChainFeeMode = CrossChainFeeMode.FEES_EXCLUDED,
    ) = PrepareSendPaymentResponse(
        paymentMethod = SendPaymentMethod.CrossChainAddress(
            route = route(),
            recipientAddress = RECIPIENT,
            amountIn = BigInteger.valueOf(amountIn),
            assetAmountIn = BigInteger.valueOf(1_000_000),
            estimatedOut = BigInteger.valueOf(estimatedOut),
            feeAmount = BigInteger.valueOf(feeAmount),
            serviceFeeAmount = BigInteger.ZERO,
            serviceFeeAsset = null,
            serviceFeeAssetDecimals = null,
            sourceTransferFeeSats = transferFeeSats,
            feeMode = feeMode,
            expiresAt = expiresAt,
            providerContext = CrossChainProviderContext.Orchestra(
                QUOTE_ID,
                "spark1deposit",
                BigInteger.valueOf(amountIn)
            ),
        ),
        amount = BigInteger.valueOf(amountIn),
        tokenIdentifier = null,
        conversionEstimate = null,
        feePolicy = FeePolicy.FEES_EXCLUDED,
    )

    fun orchestra(
        status: ConversionStatus = ConversionStatus.PENDING,
        quoteId: String = QUOTE_ID,
        recipient: String = RECIPIENT,
        deliveredAmount: Long? = null,
        txHash: String? = null,
    ) = ConversionInfo.Orchestra(
        orderId = "order-1",
        quoteId = quoteId,
        readToken = "secret-read-token",
        chain = "arbitrum",
        chainId = "42161",
        asset = "USDT0",
        recipientAddress = recipient,
        assetAmountIn = BigInteger.valueOf(1_000_000),
        estimatedOut = BigInteger.valueOf(980_000),
        deliveredAmount = deliveredAmount?.let { BigInteger.valueOf(it) },
        externalTxHash = txHash,
        status = status,
        feeAmount = BigInteger.valueOf(20_000),
        serviceFeeAmount = BigInteger.ZERO,
        serviceFeeAsset = null,
        serviceFeeAssetDecimals = null,
        assetDecimals = 6u,
        assetContract = USDT0,
    )

    fun payment(
        info: ConversionInfo? = orchestra(),
        status: PaymentStatus = PaymentStatus.PENDING,
        id: String = PAYMENT_ID,
        timestamp: ULong = 1_800_000_000uL,
        type: PaymentType = PaymentType.SEND,
    ) = Payment(
        id = id,
        paymentType = type,
        status = status,
        amount = BigInteger.valueOf(1_500),
        fees = BigInteger.valueOf(3),
        timestamp = timestamp,
        method = PaymentMethod.SPARK,
        details = PaymentDetails.Spark(invoiceDetails = null, htlcDetails = null, conversionInfo = info),
        conversionDetails = null,
    )
}
