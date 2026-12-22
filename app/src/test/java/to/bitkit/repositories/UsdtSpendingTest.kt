package to.bitkit.repositories

import breez_sdk_spark.ConversionStatus
import breez_sdk_spark.CrossChainProvider
import breez_sdk_spark.CrossChainRoutePair
import breez_sdk_spark.PaymentStatus
import breez_sdk_spark.PaymentType
import breez_sdk_spark.SdkException
import breez_sdk_spark.SendPaymentMethod
import com.synonym.bitkitcore.CrossChainTransferStatus
import com.synonym.bitkitcore.PaymentState
import com.synonym.bitkitcore.UsdtDestination
import org.junit.Test
import to.bitkit.models.PaykitAmountError
import to.bitkit.models.PaykitExchangeRate
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.UsdtSpendingFixtures
import to.bitkit.test.UsdtSpendingFixtures.QUOTE_ID
import to.bitkit.test.UsdtSpendingFixtures.RECIPIENT
import to.bitkit.test.UsdtSpendingFixtures.USDT0
import java.math.BigInteger
import java.math.RoundingMode
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class UsdtSpendingTest : BaseUnitTest() {
    private val now = 1_800_000_000_000L
    private val rate = PaykitExchangeRate("100000", now)

    @Test
    fun `the route matches orchestra on the network's chain id and pinned contract with a bitcoin source`() {
        val match = UsdtSpendingFixtures.route(contractAddress = USDT0.lowercase())
        val routes = listOf(
            UsdtSpendingFixtures.route(provider = CrossChainProvider.BOLTZ),
            UsdtSpendingFixtures.route(chainId = "1"),
            UsdtSpendingFixtures.route(contractAddress = "0x0000000000000000000000000000000000000001"),
            UsdtSpendingFixtures.route(acceptsBitcoin = false),
            match,
        )

        assertSame(match, routes.usdtRoute(UsdtDestination.ARBITRUM))
    }

    @Test
    fun `no route is offered without a match, for a chain named alike, or on a chain that isn't evm`() {
        val arbitrumByName = UsdtSpendingFixtures.route(chain = "arbitrum", chainId = "999")

        assertNull(listOf(arbitrumByName).usdtRoute(UsdtDestination.ARBITRUM))
        assertNull(
            listOf(UsdtSpendingFixtures.route(chainId = "1", asset = "USDC")).usdtRoute(UsdtDestination.ETHEREUM)
        )
        assertNull(listOf(UsdtSpendingFixtures.route(chainId = "42161")).usdtRoute(UsdtDestination.TRON))
        assertNull(emptyList<CrossChainRoutePair>().usdtRoute(UsdtDestination.ARBITRUM))
    }

    @Test
    fun `other networks match bitkit-core's usdt contract and stable and plasma are never offered`() {
        val ethereum = UsdtSpendingFixtures.route(
            chain = "ethereum",
            chainId = "1",
            asset = "USDT",
            contractAddress = "0xdAC17F958D2ee523a2206206994597C13D831ec7",
        )

        assertSame(ethereum, listOf(ethereum).usdtRoute(UsdtDestination.ETHEREUM))
        assertNull(listOf(ethereum.copy(contractAddress = "0xdac17f")).usdtRoute(UsdtDestination.ETHEREUM))
        assertNull(listOf(ethereum.copy(chainId = "9745")).usdtRoute(UsdtDestination.PLASMA))
    }

    @Test
    fun `usdt converts to whole sats rounded up at the app's rate`() {
        // $1 at $100,000 is exactly 1,000 sats.
        assertEquals(1_000uL, usdtToSats("1", rate, now))
        // $0.000001 is 0.001 sats, which rounds up to 1 sat.
        assertEquals(1uL, usdtToSats("0.000001", rate, now))
        assertEquals(1_235uL, usdtToSats("1.234567", rate, now))
    }

    @Test
    fun `conversion fails without a fresh rate`() {
        assertFailsWith<PaykitAmountError.RateUnavailable> { usdtToSats("1", null, now) }
        assertFailsWith<PaykitAmountError.RateUnavailable> {
            usdtToSats("1", PaykitExchangeRate("100000", now - PaykitExchangeRate.MAX_AGE_MILLIS - 1), now)
        }
    }

    @Test
    fun `sats convert to usdt rounded down, so a maximum never asks for more than spending holds`() {
        assertEquals(1_000_000uL, satsToUsdt(1_000uL, rate, now))
        assertEquals(1_000uL, satsToUsdt(1uL, rate, now))
        assertEquals(999uL, satsToUsdt(1uL, PaykitExchangeRate("99999.99", now), now))
        assertFailsWith<UsdtSpendingError.RateUnavailable> { satsToUsdt(1uL, null, now) }
    }

    @Test
    fun `route amounts rescale to usdt units`() {
        assertEquals(1_234_567uL, toUsdtUnits(BigInteger.valueOf(1_234_567), 6, RoundingMode.DOWN))
        assertEquals(1uL, toUsdtUnits(BigInteger("1234567890123"), 18, RoundingMode.DOWN))
        assertEquals(2uL, toUsdtUnits(BigInteger("1234567890123"), 18, RoundingMode.UP))
    }

    @Test
    fun `the quote debits what orchestra gets and spark's transfer fee, fees excluded`() {
        val quote = UsdtSpendingFixtures.prepared(amountIn = 1_500, transferFeeSats = 3uL)
            .toUsdtSpendingQuote(RECIPIENT, UsdtDestination.ARBITRUM, 1_000_000uL, isMaximum = false)

        assertEquals(QUOTE_ID, quote.id)
        assertEquals(1_500uL, quote.amountInSats)
        assertEquals(3uL, quote.transferFeeSats)
        assertEquals(1_503uL, quote.debitSats)
        assertEquals(980_000uL, quote.recipientGets)
        assertEquals(20_000uL, quote.fee)
        assertEquals(1_000_000uL, quote.usdtAmount)
        assertEquals(1_811_808_000uL, quote.expiresAt)
        assertFalse(quote.isMaximum)
    }

    @Test
    fun `a maximum quote keeps its fees inside the amount it spends`() {
        val quote = UsdtSpendingFixtures.prepared(amountIn = 9_997, transferFeeSats = 3uL)
            .toUsdtSpendingQuote(RECIPIENT, UsdtDestination.ARBITRUM, 9_990_000uL, isMaximum = true)

        assertTrue(quote.isMaximum)
        assertEquals(10_000uL, quote.debitSats)
        // As a typed amount: the payment with Orchestra's fee, which the recipient gets less that fee.
        assertEquals(quote.recipientGets + quote.fee, quote.usdtAmount)
    }

    @Test
    fun `a quote whose expiry can't be read has none`() {
        val quote = UsdtSpendingFixtures.prepared(expiresAt = "soon")
            .toUsdtSpendingQuote(RECIPIENT, UsdtDestination.ARBITRUM, 1uL, isMaximum = false)

        assertNull(quote.expiresAt)
    }

    @Test
    fun `spark's cross-chain errors map to the review's errors`() {
        val tooSmall = SdkException.CrossChainAmountOutOfRange("min", true, BigInteger.ONE, 80uL, "")
            .toUsdtSpendingError()
        assertIs<UsdtSpendingError.AmountOutOfRange>(tooSmall)
        assertTrue(tooSmall.isTooSmall)
        assertEquals(80uL, tooSmall.boundUsdCents)
        assertIs<UsdtSpendingError.RouteUnavailable>(
            SdkException.CrossChainRouteUnavailable("busy", true, "").toUsdtSpendingError()
        )
        assertIs<UsdtSpendingError.Unavailable>(SdkException.CrossChainDisabled("").toUsdtSpendingError())
        assertIs<UsdtSpendingError.InsufficientFunds>(SdkException.InsufficientFunds("").toUsdtSpendingError())
        val other = IllegalStateException("network")
        assertSame(other, other.toUsdtSpendingError())
    }

    @Test
    fun `only errors raised before anything left the wallet count as refused`() {
        assertTrue(SdkException.InsufficientFunds("").isRefusedBeforeSend())
        assertTrue(SdkException.CrossChainDisabled("").isRefusedBeforeSend())
        assertFalse(SdkException.NetworkException("timeout").isRefusedBeforeSend())
    }

    @Test
    fun `the journal matches its send by quote id, or by recipient since it started when spark has no quote id`() {
        val journal = PendingUsdtSpendingSend(QUOTE_ID, RECIPIENT.uppercase(), 1_503uL, startedAt = 1_800_000_000)

        assertTrue(journal.matches(UsdtSpendingFixtures.payment(timestamp = 1uL)))
        // Another quote to the same recipient is another send.
        assertFalse(journal.matches(UsdtSpendingFixtures.payment(UsdtSpendingFixtures.orchestra(quoteId = "other"))))
        assertTrue(journal.matches(UsdtSpendingFixtures.payment(UsdtSpendingFixtures.orchestra(quoteId = ""))))
        assertFalse(
            journal.matches(
                UsdtSpendingFixtures.payment(UsdtSpendingFixtures.orchestra(quoteId = ""), timestamp = 1uL)
            )
        )
        assertFalse(journal.matches(UsdtSpendingFixtures.payment(info = null)))
        assertFalse(journal.matches(UsdtSpendingFixtures.payment(type = PaymentType.RECEIVE)))
    }

    @Test
    fun `the journal matches its deposit by spark id also without orchestra's details`() {
        val journal =
            PendingUsdtSpendingSend(QUOTE_ID, RECIPIENT, 1_503uL, startedAt = 1_800_000_000, transferId = "t-1")

        assertTrue(journal.matches(UsdtSpendingFixtures.payment(info = null, id = "t-1")))
        assertFalse(journal.matches(UsdtSpendingFixtures.payment(info = null, id = "t-2")))
        assertFalse(journal.matches(UsdtSpendingFixtures.payment(info = null, id = "t-1", type = PaymentType.RECEIVE)))
        // Another order for the same quote and recipient is not this send.
        assertFalse(journal.matches(UsdtSpendingFixtures.payment(id = "t-2")))
    }

    @Test
    fun `a quote that delivers far less than the amount minus its fee is refused`() {
        val prepared = UsdtSpendingFixtures.prepared(estimatedOut = 600_000)

        assertFailsWith<UsdtSpendingError.RouteUnavailable> {
            prepared.toUsdtSpendingQuote(RECIPIENT, UsdtDestination.ARBITRUM, 1_000_000uL, isMaximum = false)
        }
        // Within the 1% slippage it passes.
        UsdtSpendingFixtures.prepared(estimatedOut = 970_000)
            .toUsdtSpendingQuote(RECIPIENT, UsdtDestination.ARBITRUM, 1_000_000uL, isMaximum = false)
    }

    @Test
    fun `a quote for another network or recipient is refused`() {
        val prepared = UsdtSpendingFixtures.prepared()
        val method = prepared.paymentMethod as SendPaymentMethod.CrossChainAddress
        val onBase = prepared.copy(paymentMethod = method.copy(route = UsdtSpendingFixtures.route(chainId = "8453")))
        val toOther = prepared.copy(paymentMethod = method.copy(recipientAddress = "0x2222"))

        assertFailsWith<UsdtSpendingError.Unavailable> {
            onBase.toUsdtSpendingQuote(RECIPIENT, UsdtDestination.ARBITRUM, 1_000_000uL, isMaximum = false)
        }
        assertFailsWith<UsdtSpendingError.Unavailable> {
            toOther.toUsdtSpendingQuote(RECIPIENT, UsdtDestination.ARBITRUM, 1_000_000uL, isMaximum = false)
        }
    }

    @Test
    fun `a sent row stays pending until orchestra delivers`() {
        val payment = UsdtSpendingFixtures.payment(status = PaymentStatus.COMPLETED)
        val transfer = UsdtSpendingFixtures.orchestra().toCrossChainTransfer(null)

        assertEquals(PaymentState.PENDING, usdtSpendingActivity(payment, transfer, existing = null).status)
    }

    @Test
    fun `a sent row stores orchestra's record and keeps it when spark has none`() {
        val payment = UsdtSpendingFixtures.payment(status = PaymentStatus.COMPLETED)
        val transfer = UsdtSpendingFixtures.orchestra(ConversionStatus.COMPLETED).toCrossChainTransfer("02ab")

        val stored = usdtSpendingActivity(payment, transfer, existing = null).crossChain
        assertEquals(transfer.orderId, stored?.orderId)
        assertEquals("02ab", stored?.sourcePubkey)
        assertEquals(CrossChainTransferStatus.COMPLETED, stored?.status)

        val existing = usdtSpendingActivity(payment, transfer, existing = null)
        assertEquals(stored, usdtSpendingActivity(payment, transfer = null, existing = existing).crossChain)
        val withoutKey = transfer.copy(sourcePubkey = null)
        assertEquals("02ab", usdtSpendingActivity(payment, withoutKey, existing = existing).crossChain?.sourcePubkey)
        val behind = UsdtSpendingFixtures.orchestra().toCrossChainTransfer("02ab")
        assertEquals(stored, usdtSpendingActivity(payment, behind, existing = existing).crossChain)
    }

    @Test
    fun `a settled read keeps the delivered amount and transaction stored for its order`() {
        val payment = UsdtSpendingFixtures.payment(status = PaymentStatus.COMPLETED)
        val transfer = UsdtSpendingFixtures.orchestra(ConversionStatus.COMPLETED).toCrossChainTransfer(null)
        val existing = usdtSpendingActivity(payment, transfer.copy(deliveredAmount = "9800000", txHash = "0xabc"), null)

        val stored = usdtSpendingActivity(payment, transfer.copy(deliveredAmount = null, txHash = null), existing)

        assertEquals("9800000", stored.crossChain?.deliveredAmount)
        assertEquals("0xabc", stored.crossChain?.txHash)
    }

    @Test
    fun `a settled read takes only another read of its own ended order's delivery`() {
        val delivered = UsdtSpendingFixtures.orchestra(ConversionStatus.COMPLETED).toCrossChainTransfer(null)
            .copy(deliveredAmount = "9800000", txHash = "0xabc")
        val bare = delivered.copy(deliveredAmount = null, txHash = null)

        assertEquals(delivered, bare.keepingDelivery(delivered))
        assertEquals(bare, bare.keepingDelivery(delivered.copy(orderId = "other")))
        assertEquals(bare, bare.keepingDelivery(delivered.copy(status = CrossChainTransferRecordStatus.PENDING)))
    }

    @Test
    fun `a sent row without orchestra's details stays pending`() {
        val payment = UsdtSpendingFixtures.payment(status = PaymentStatus.COMPLETED)

        assertEquals(PaymentState.PENDING, usdtSpendingActivity(payment, transfer = null, existing = null).status)
    }

    @Test
    fun `a failed send without orchestra's details records a failed row`() {
        val payment = UsdtSpendingFixtures.payment(status = PaymentStatus.FAILED)

        assertEquals(PaymentState.FAILED, usdtSpendingActivity(payment, transfer = null, existing = null).status)
    }

    @Test
    fun `a failed or refunded delivery records a failed row`() {
        val payment = UsdtSpendingFixtures.payment(status = PaymentStatus.COMPLETED)
        for (status in listOf(ConversionStatus.FAILED, ConversionStatus.REFUNDED)) {
            val transfer = UsdtSpendingFixtures.orchestra(status).toCrossChainTransfer(null)

            assertEquals(PaymentState.FAILED, usdtSpendingActivity(payment, transfer, existing = null).status)
        }
    }

    @Test
    fun `a pending send records a pending row with its delivery estimate`() {
        val payment = UsdtSpendingFixtures.payment()
        val transfer = payment.orchestraInfo()!!.toCrossChainTransfer("02abc")

        val activity = usdtSpendingActivity(payment, transfer, existing = null)

        assertEquals(UsdtSpendingFixtures.PAYMENT_ID, activity.id)
        assertEquals(PaymentState.PENDING, activity.status)
        assertEquals(1_500uL, activity.value)
        assertEquals(3uL, activity.fee)
        assertEquals("", activity.message)
        assertEquals("ethereum:$USDT0@42161/transfer?address=$RECIPIENT", activity.invoice)
        assertEquals("orchestra", transfer.provider)
        assertEquals("order-1", transfer.orderId)
        assertEquals(QUOTE_ID, transfer.quoteId)
        assertEquals("02abc", transfer.sourcePubkey)
        assertEquals("42161", transfer.chainId)
        assertEquals(6u, transfer.assetDecimals)
        assertEquals("980000", transfer.estimatedAmount)
        assertNull(transfer.deliveredAmount)
        assertNull(transfer.txHash)
        assertEquals(CrossChainTransferRecordStatus.PENDING, transfer.status)
    }

    @Test
    fun `a completed delivery records what the recipient got and its transaction`() {
        val payment = UsdtSpendingFixtures.payment(
            UsdtSpendingFixtures.orchestra(ConversionStatus.COMPLETED, deliveredAmount = 979_500, txHash = "0xdead"),
            status = PaymentStatus.COMPLETED,
        )
        val transfer = payment.orchestraInfo()!!.toCrossChainTransfer(null)

        val activity = usdtSpendingActivity(payment, transfer, existing = null)

        assertEquals(PaymentState.SUCCEEDED, activity.status)
        assertEquals("979500", transfer.deliveredAmount)
        assertEquals("0xdead", transfer.txHash)
        assertEquals(CrossChainTransferRecordStatus.COMPLETED, transfer.status)
    }

    @Test
    fun `the record keeps no read token`() {
        val transfer = UsdtSpendingFixtures.orchestra().toCrossChainTransfer(null)

        assertFalse(transfer.toString().contains("secret-read-token"))
    }
}
