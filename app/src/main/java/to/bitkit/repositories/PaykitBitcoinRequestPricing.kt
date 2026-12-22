package to.bitkit.repositories

import com.synonym.paykit.Amount
import com.synonym.paykit.RequestConversion
import to.bitkit.models.PaykitAsset
import java.math.BigDecimal
import java.math.RoundingMode

internal object PaykitBitcoinRequestPricing {
    /** Maximum input precision and combined normalized operand precision. */
    private const val MAX_SIGNIFICANT_DIGITS = 38

    /** Maximum length of an amount or rate before decimal parsing. */
    private const val MAX_DECIMAL_LENGTH = 80

    /** Millisatoshis per Bitcoin, expressed as a decimal scale. */
    private const val MILLISATOSHI_SCALE = 11

    data class BitcoinPayment(val amountSats: ULong, val endpointIdentifiers: List<String>)

    fun bitcoinPayment(amount: Amount, conversion: RequestConversion?, endpoints: List<String>): BitcoinPayment? {
        val rates = (conversion as? RequestConversion.Fixed)?.rates ?: return null
        if (rates.isEmpty() || rates.distinctBy { it.asset }.size != rates.size) return null
        val requestedAmount = positiveDecimal(amount.value) ?: return null
        val amounts = mutableSetOf<ULong>()
        val payableEndpoints = mutableListOf<String>()
        for (endpoint in endpoints) {
            val selector = endpoint.split('-').take(2).joinToString("-")
            val rate = rates.firstOrNull { it.asset == selector }
                ?: rates.firstOrNull { it.asset == PaykitAsset.BTC.code }
            val rateValue = rate?.value
                ?: "1".takeIf { amount.asset == PaykitAsset.BTC.code } ?: continue
            val multiplier = positiveDecimal(rateValue) ?: return null
            val sats = sats(requestedAmount, multiplier, lightning = selector == "btc-lightning") ?: return null
            amounts.add(sats)
            payableEndpoints.add(endpoint)
        }
        return amounts.singleOrNull()?.let { BitcoinPayment(it, payableEndpoints) }
    }

    private fun sats(amount: BigDecimal, rate: BigDecimal, lightning: Boolean): ULong? {
        val combinedPrecision = amount.stripTrailingZeros().precision() + rate.stripTrailingZeros().precision()
        if (combinedPrecision > MAX_SIGNIFICANT_DIGITS) return null
        val bitcoin = amount.multiply(rate).stripTrailingZeros()
        val units = bitcoin.movePointRight(if (lightning) MILLISATOSHI_SCALE else 8).setScale(0, RoundingMode.CEILING)
        val integer = units.toPlainString().toULongOrNull()?.takeIf { it > 0uL } ?: return null
        if (lightning && integer % 1000uL != 0uL) return null
        val sats = if (lightning) integer / 1000uL else integer
        return sats.takeIf { it <= ULong.MAX_VALUE / 1000uL }
    }

    private fun positiveDecimal(value: String): BigDecimal? {
        if (value.length > MAX_DECIMAL_LENGTH) return null
        if (!value.matches(Regex("(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)"))) return null
        if (value.replace(".", "").trimStart('0').length > MAX_SIGNIFICANT_DIGITS) return null
        return value.toBigDecimalOrNull()?.takeIf { it.signum() > 0 }
    }
}
