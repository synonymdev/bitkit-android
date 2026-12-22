package to.bitkit.repositories

import com.synonym.paykit.Amount
import com.synonym.paykit.ConversionRate
import com.synonym.paykit.RequestConversion
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PaykitBitcoinRequestPricingTest {
    companion object {
        private const val LIGHTNING = "btc-lightning-bolt11"
        private const val SAVINGS = "btc-regtest-p2wpkh"
        private val EUR = Amount("eur", "1")
    }

    @Test
    fun `a request in another currency is paid in bitcoin at its fixed rate, the rail's before the asset's`() {
        assertEquals(100_000uL to listOf(LIGHTNING), payment(listOf(ConversionRate("btc", "0.001")), listOf(LIGHTNING)))
        assertEquals(
            50_000uL to listOf(SAVINGS),
            payment(
                listOf(ConversionRate("btc", "0.001"), ConversionRate("btc-regtest", "0.0005")),
                listOf(SAVINGS),
            ),
        )
        assertEquals(
            2uL to listOf(SAVINGS),
            payment(listOf(ConversionRate("btc", "0.000000011")), listOf(SAVINGS)),
        )
        assertEquals(
            50_000uL to listOf(SAVINGS),
            payment(listOf(ConversionRate("btc-regtest", "0.0005")), listOf(LIGHTNING, SAVINGS)),
        )
    }

    @Test
    fun `rates that don't give one bitcoin amount for every rail pay nothing`() {
        val rates = listOf(
            emptyList(),
            listOf(ConversionRate("usdt", "1")),
            listOf(ConversionRate("btc", "0")),
            listOf(ConversionRate("btc", "-1")),
            listOf(ConversionRate("btc", "1e-3")),
            listOf(ConversionRate("btc", " 1")),
            listOf(ConversionRate("btc", "1\n")),
            listOf(ConversionRate("btc", "184467440738")),
            listOf(ConversionRate("btc", "0.123456789012345678901234567890123456789")),
            listOf(ConversionRate("btc", "1"), ConversionRate("btc", "2")),
            listOf(ConversionRate("btc", "0.001"), ConversionRate("btc-regtest", "0.0005")),
        )
        rates.forEach { assertNull(payment(it, listOf(SAVINGS, LIGHTNING)), "$it") }
        assertNull(PaykitBitcoinRequestPricing.bitcoinPayment(EUR, RequestConversion.PerPeriod, listOf(SAVINGS)))
        assertNull(PaykitBitcoinRequestPricing.bitcoinPayment(EUR, null, listOf(SAVINGS)))
    }

    private fun payment(rates: List<ConversionRate>, endpoints: List<String>): Pair<ULong, List<String>>? =
        PaykitBitcoinRequestPricing.bitcoinPayment(EUR, RequestConversion.Fixed(rates), endpoints)
            ?.let { it.amountSats to it.endpointIdentifiers }
}
