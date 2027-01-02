package to.bitkit.models

import com.synonym.paykit.ConversionRate
import org.junit.Test
import java.math.RoundingMode
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class PaykitRequestPricingTest {
    private val now = Instant.fromEpochSeconds(1_800_000_000)

    @Test
    fun `subscription methods respect selection and availability`() {
        val savings = MethodId.P2wpkh.rawValue
        val spending = MethodId.Bolt11.rawValue
        val usdt = MethodId.UsdtArbitrum.rawValue
        val available = listOf(savings, spending, usdt)
        assertEquals(
            listOf(spending),
            PaykitRequestPricing.subscriptionEndpoints(PaykitAsset.BTC, available, listOf(spending, usdt))
        )
        assertEquals(
            listOf(savings),
            PaykitRequestPricing.subscriptionEndpoints(PaykitAsset.BTC, available, listOf(savings))
        )
        assertEquals(listOf(usdt), PaykitRequestPricing.subscriptionEndpoints(PaykitAsset.USD, available, available))
        assertTrue(PaykitRequestPricing.subscriptionEndpoints(PaykitAsset.BTC, available, emptyList()).isEmpty())
        assertTrue(
            PaykitRequestPricing.subscriptionEndpoints(
                PaykitAsset.USD,
                listOf(savings, spending),
                listOf(usdt)
            ).isEmpty()
        )
    }

    @Test
    fun `subscriptions keep one payment currency across billing periods`() {
        val bitcoin = MethodId.P2wpkh.rawValue
        val lightning = MethodId.Bolt11.rawValue
        val usdt = MethodId.UsdtArbitrum.rawValue
        val available = listOf(bitcoin, lightning, usdt)
        for ((asset, endpoints) in listOf(
            PaykitAsset.BTC to listOf(bitcoin, lightning),
            PaykitAsset.USD to listOf(usdt),
        )) {
            val selected = PaykitRequestPricing.subscriptionEndpoints(asset, available)
            assertEquals(endpoints, selected)
            assertTrue(PaykitRequestPricing.subscriptionEndpoints(asset, available - endpoints.toSet()).isEmpty())
            // Without a market rate, so no later period is priced at the rate of the day it was proposed.
            val rates = PaykitRequestPricing.rates(asset, selected, null, now)
            assertTrue(rates.all { it.value == "1" })
        }
        assertTrue(PaykitRequestPricing.subscriptionEndpoints(PaykitAsset.USDT, available).isEmpty())
    }

    @Test
    fun `quoted arithmetic rejects overflow and rounds only once`() {
        val requested = PaykitAmount.parse(PaykitAsset.BTC, "0.00000001")
        assertEquals(1235uL, requested.quotedTo(PaykitAsset.USDT, "123456.789012345678").atomic)
        assertFails { PaykitAmount(PaykitAsset.USDT, ULong.MAX_VALUE).quotedTo(PaykitAsset.USDT, "2") }
        for (rate in listOf("0", "-1", "NaN", "1e2", "0.123456789012345678901234567890123456789")) {
            assertFails { requested.quotedTo(PaykitAsset.USDT, rate) }
        }
    }

    @Test
    fun `rates are required only when issuing bitcoin conversions`() {
        val usdt = MethodId.UsdtArbitrum.rawValue
        assertEquals(
            listOf(ConversionRate("usdt", "1")),
            PaykitRequestPricing.rates(PaykitAsset.USD, listOf(usdt), null, now)
        )
        assertFails { PaykitRequestPricing.rates(PaykitAsset.BTC, listOf(usdt), null, now) }
        val stale = PaykitExchangeRate("100000", now.toEpochMilliseconds() - 601000)
        assertFails { PaykitRequestPricing.rates(PaykitAsset.BTC, listOf(usdt), stale, now) }
    }

    @Test
    fun `fixed pricing rejects requested amounts beyond currency precision`() {
        for (amount in listOf("9.001", "9." + "0".repeat(35) + "1")) {
            assertFails(amount) { PaykitAmount.parse(PaykitAsset.USD, amount) }
        }
    }

    @Test
    fun `a dollar request's bitcoin rate gives whole sats on chain and over lightning`() {
        val endpoints = listOf(MethodId.Bolt11, MethodId.P2wpkh, MethodId.UsdtArbitrum).map { it.rawValue }
        listOf("6", "0.01", "33.33", "25.5", "999999.99").forEach { dollars ->
            listOf("99999.99", "63127.43", "6", "1234567.891").forEach { price ->
                val requested = PaykitAmount.parse(PaykitAsset.USD, dollars)
                val market = PaykitExchangeRate(price, now.toEpochMilliseconds())

                val sut = PaykitRequestPrice.at(requested, endpoints, market, now)

                val sats = checkNotNull(sut.sats)
                assertEquals(requested.convertedTo(PaykitAsset.BTC, market, now.toEpochMilliseconds()).atomic, sats)
                val rate = sut.rates.single { it.asset == "btc" }.value.toBigDecimal()
                // The payer rounds up to the rail's smallest unit: a millisat over Lightning.
                val msats = (dollars.toBigDecimal() * rate).movePointRight(11).setScale(0, RoundingMode.CEILING)
                assertEquals((sats * 1_000uL).toString(), msats.toPlainString(), "$dollars at $price")
                assertEquals("1", sut.rates.single { it.asset == "usdt" }.value)
            }
        }
    }

    @Test
    fun `a bitcoin request needs a rate only when it also accepts USDT`() {
        val requested = PaykitAmount(PaykitAsset.BTC, 25_000uL)
        val bitcoinOnly = listOf(MethodId.Bolt11.rawValue)

        assertEquals(PaykitRequestPrice(requested), PaykitRequestPrice.at(requested, bitcoinOnly, null, now))
        assertEquals(25_000uL, PaykitRequestPrice(requested).sats)
        assertNull(PaykitRequestPrice(requested).usdtUnits)
        assertFailsWith<PaykitAmountError.RateUnavailable> {
            PaykitRequestPrice.at(requested, bitcoinOnly + MethodId.UsdtArbitrum.rawValue, null, now)
        }
    }

    @Test
    fun `a dollar request paid only in USDT comes to no sats`() {
        val requested = PaykitAmount(PaykitAsset.USD, 100uL)

        val sut = PaykitRequestPrice.at(requested, listOf(MethodId.UsdtArbitrum.rawValue), null, now)

        assertNull(sut.sats)
        assertEquals(1_000_000uL, sut.usdtUnits)
    }
}
