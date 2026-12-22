package to.bitkit.models

import com.synonym.paykit.ConversionRate
import com.synonym.paykit.RequestConversion
import kotlinx.serialization.Serializable
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** Market rates are only used when creating request terms. */
data class PaykitRequestPricing(
    val conversion: RequestConversion? = null,
    val deadline: PaykitPaymentDeadline? = null,
    val quotes: List<PaykitConversionQuote> = emptyList(),
) {
    companion object {
        fun subscriptionEndpoints(
            requested: PaykitAsset,
            available: List<String>,
            selected: List<String>? = null,
        ): List<String> = available.filter {
            if (selected != null && it !in selected) return@filter false
            val method = MethodId.fromRawValue(it) ?: return@filter false
            when (requested) {
                PaykitAsset.BTC -> method != MethodId.UsdtArbitrum
                PaykitAsset.USD -> method == MethodId.UsdtArbitrum
                PaykitAsset.USDT -> false
            }
        }

        fun rates(
            requested: PaykitAsset,
            endpoints: List<String>,
            market: PaykitExchangeRate?,
            at: Instant,
        ): List<ConversionRate> = endpoints.mapNotNull { MethodId.fromRawValue(it) }
            .map { if (it == MethodId.UsdtArbitrum) PaykitAsset.USDT else PaykitAsset.BTC }
            .distinct().sortedBy { it.code }.filter { it != requested }.map { asset ->
                val value = if ((requested == PaykitAsset.BTC) != (asset == PaykitAsset.BTC)) {
                    val price = market?.value(at.toEpochMilliseconds()) ?: throw PaykitAmountError.RateUnavailable
                    if (requested == PaykitAsset.BTC) {
                        price
                    } else {
                        BigDecimal.ONE.divide(
                            price,
                            18,
                            RoundingMode.HALF_EVEN
                        )
                    }
                } else {
                    BigDecimal.ONE
                }
                if (value <= BigDecimal.ZERO) throw PaykitAmountError.RateUnavailable
                ConversionRate(asset.code, value.stripTrailingZeros().toPlainString())
            }
    }

    fun payment(
        requested: PaykitAmount,
        endpoint: String,
        period: PaykitBillingPeriod?,
        at: Instant,
        quoteId: String? = null,
    ): PaykitRequestPayment {
        val parts = endpoint.split("-")
        val asset = PaykitAsset.entries.firstOrNull { it.code == parts[0] }
        if (asset == null || parts.size != 3 || parts.any { !it.matches(Regex("[a-z0-9]+")) }) {
            throw PaykitAmountError.InvalidAmount
        }
        val deadline = paymentDeadline(period)
        val (rates, selected) = if (conversion == RequestConversion.PerPeriod && requested.asset == asset) {
            emptyList<ConversionRate>() to quoteId?.let { periodQuote(period, at, it) }
        } else {
            conversionRates(period, at, quoteId)
        }
        val selector = parts.take(2).joinToString("-")
        val rate = rates.firstOrNull { it.asset == selector } ?: rates.firstOrNull { it.asset == asset.code }
        if (rate == null && requested.asset != asset) throw PaykitAmountError.RateUnavailable
        return PaykitRequestPayment(
            amount = requested.quotedTo(asset, rate?.value ?: "1"),
            quoteId = selected?.eventId,
            validFrom = selected?.validFrom,
            expiresAt = listOfNotNull(deadline, selected?.expiresAt).minOrNull(),
        )
    }

    private fun conversionRates(
        period: PaykitBillingPeriod?,
        at: Instant,
        quoteId: String?,
    ): Pair<List<ConversionRate>, PaykitConversionQuote?> {
        var selected: PaykitConversionQuote? = null
        val rates = when (val terms = conversion) {
            is RequestConversion.Fixed -> {
                if (
                    quoteId != null || terms.rates.isEmpty() ||
                    terms.rates.distinctBy { it.asset }.size != terms.rates.size
                ) {
                    throw PaykitAmountError.InvalidAmount
                }
                terms.rates
            }
            RequestConversion.PerPeriod -> {
                selected = periodQuote(period, at, quoteId)
                selected.rates
            }
            null -> {
                if (quoteId != null) throw PaykitAmountError.InvalidAmount
                emptyList()
            }
        }
        return rates to selected
    }

    private fun periodQuote(period: PaykitBillingPeriod?, at: Instant, quoteId: String?): PaykitConversionQuote {
        if (period == null) throw PaykitAmountError.InvalidAmount
        return quotes.lastOrNull {
            it.billingPeriod == period &&
                if (quoteId != null) it.eventId == quoteId else at >= it.validFrom && at <= it.expiresAt
        } ?: throw PaykitAmountError.RateUnavailable
    }

    fun paymentDeadline(period: PaykitBillingPeriod?): Instant? = when (val value = deadline) {
        null -> null
        is PaykitPaymentDeadline.At -> {
            if (period != null) throw PaykitAmountError.InvalidAmount
            value.timestamp
        }
        is PaykitPaymentDeadline.PeriodStart -> {
            if (period == null || value.seconds > Long.MAX_VALUE.toULong()) throw PaykitAmountError.InvalidAmount
            period.startsAt + value.seconds.toLong().seconds
        }
    }
}

/** What a new request asks for: an amount in bitcoin or dollars, and a fixed rate for each other asset it accepts. */
data class PaykitRequestPrice(val amount: PaykitAmount, val rates: List<ConversionRate> = emptyList()) {
    companion object {
        /** The most fraction digits a rate carries. */
        private const val RATE_FRACTION_DIGITS = 18

        /**
         * The price of a request for [amount] that accepts [endpoints], at the [market] rate. Bitcoin's rate is set so
         * that a dollar amount comes to whole sats, which an invoice and an on-chain payment can both pay exactly.
         */
        fun at(
            amount: PaykitAmount,
            endpoints: List<String>,
            market: PaykitExchangeRate?,
            now: Instant,
        ) = PaykitRequestPrice(
            amount = amount,
            rates = PaykitRequestPricing.rates(amount.asset, endpoints, market, now).map {
                if (it.asset != PaykitAsset.BTC.code) return@map it
                it.copy(value = wholeSatsRate(amount, market, now))
            },
        )

        // Rounded down in a digit no amount reaches: the payer rounds the product up, which gives the sats meant.
        private fun wholeSatsRate(amount: PaykitAmount, market: PaykitExchangeRate?, now: Instant): String =
            amount.convertedTo(PaykitAsset.BTC, market, now.toEpochMilliseconds()).value.toBigDecimal()
                .divide(amount.value.toBigDecimal(), RATE_FRACTION_DIGITS, RoundingMode.DOWN)
                .stripTrailingZeros().toPlainString()
    }

    /** The sats it comes to, null when it accepts no bitcoin. */
    val sats: ULong? get() = amountIn(PaykitAsset.BTC)

    /** The USDT units it comes to, null when it accepts no USDT. */
    val usdtUnits: ULong? get() = amountIn(PaykitAsset.USDT)

    private fun amountIn(asset: PaykitAsset): ULong? {
        if (amount.asset == asset) return amount.atomic
        return rates.firstOrNull { it.asset == asset.code }?.let { amount.quotedTo(asset, it.value).atomic }
    }
}

/** By when a request must be paid: at a time of its own, or so long after its billing period began. */
sealed interface PaykitPaymentDeadline {
    data class At(val timestamp: Instant) : PaykitPaymentDeadline
    data class PeriodStart(val seconds: ULong) : PaykitPaymentDeadline
}

/** The rates the payee quoted for one billing period. */
data class PaykitConversionQuote(
    val eventId: String,
    val billingPeriod: PaykitBillingPeriod,
    val rates: List<ConversionRate>,
    val validFrom: Instant,
    val expiresAt: Instant,
)

@Serializable
data class PaykitRequestPayment(
    val amount: PaykitAmount,
    val quoteId: String?,
    val validFrom: Instant?,
    val expiresAt: Instant?,
) {
    fun isValid(at: Instant): Boolean = (validFrom == null || at >= validFrom) && (expiresAt == null || at <= expiresAt)
}
