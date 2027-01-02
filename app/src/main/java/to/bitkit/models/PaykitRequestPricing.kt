package to.bitkit.models

import com.synonym.paykit.ConversionRate
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.time.Instant

/** Market rates are only used when creating request terms. */
object PaykitRequestPricing {
    /** The ways to pay a subscription for an amount in [requested]: only those that take it without a rate. */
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
