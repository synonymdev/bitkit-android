package to.bitkit.models

import com.synonym.paykit.ConversionRate
import com.synonym.paykit.RequestConversion
import org.junit.Test
import java.math.RoundingMode
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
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
    fun `fixed rates determine exact amounts without market rates`() {
        val pricing = PaykitRequestPricing(
            RequestConversion.Fixed(
                listOf(
                    ConversionRate("btc", "0.000012345"),
                    ConversionRate("usdt", "1"),
                )
            )
        )
        val requested = PaykitAmount.parse(PaykitAsset.USD, "0.05")
        assertEquals(62uL, pricing.payment(requested, "btc-bitcoin-p2wpkh", null, now).amount.atomic)
        assertEquals(50_000uL, pricing.payment(requested, "usdt-arbitrum-address", null, now).amount.atomic)
        assertEquals(requested, pricing.payment(requested, "usd-bank-account", null, now).amount)
        assertFails { pricing.payment(requested, "usdt-arbitrum-address", null, now, "unknown") }
    }

    @Test
    fun `fixed pricing selects the rail before the asset including same asset payments`() {
        val requested = PaykitAmount.parse(PaykitAsset.BTC, "1")
        val rates = listOf(ConversionRate("btc", "2"), ConversionRate("btc-lightning", "0.5"))
        for (values in listOf(rates, rates.reversed())) {
            val pricing = PaykitRequestPricing(RequestConversion.Fixed(values))
            assertEquals("0.5", pricing.payment(requested, "btc-lightning-bolt11", null, now).amount.value)
            assertEquals("0.5", pricing.payment(requested, "btc-lightning-lnurl", null, now).amount.value)
            assertEquals("2", pricing.payment(requested, "btc-bitcoin-p2wpkh", null, now).amount.value)
        }
        val pricing = PaykitRequestPricing(RequestConversion.Fixed(listOf(rates[1])))
        assertEquals(requested, pricing.payment(requested, "btc-bitcoin-p2wpkh", null, now).amount)
    }

    @Test
    fun `payment market value is independent of the requested value`() {
        val pricing = PaykitRequestPricing(RequestConversion.Fixed(listOf(ConversionRate("btc", "0.001"))))
        val requested = PaykitAmount.parse(PaykitAsset.USD, "1000")
        val payment = pricing.payment(requested, "btc-bitcoin-p2wpkh", null, now)
        assertEquals("1", payment.amount.value)
        val valuation = payment.amount.convertedTo(
            PaykitAsset.USD,
            PaykitExchangeRate("2000", now.toEpochMilliseconds()),
            now.toEpochMilliseconds()
        )
        assertEquals("2000", valuation.value)
        assertEquals("1000", requested.value)
    }

    @Test
    fun `same asset recurring payments use parity and optional quote validity`() {
        val requested = PaykitAmount.parse(PaykitAsset.BTC, "1")
        val period = PaykitBillingPeriod(now, now + 86400.seconds)
        val quote = PaykitConversionQuote(
            "quote",
            period,
            listOf(ConversionRate("usdt", "100000")),
            now,
            now + 60.seconds
        )
        val pricing = PaykitRequestPricing(RequestConversion.PerPeriod, quotes = listOf(quote))
        val unquoted = pricing.payment(requested, "btc-lightning-bolt11", period, now)
        assertEquals(requested, unquoted.amount)
        assertEquals(null, unquoted.quoteId)
        val quoted = pricing.payment(requested, "btc-lightning-bolt11", period, now, "quote")
        assertEquals(requested, quoted.amount)
        assertEquals("quote", quoted.quoteId)
        assertFalse(quoted.isValid(now - 1.seconds))
        assertTrue(quoted.isValid(now + 60.seconds))
        assertFalse(quoted.isValid(now + 61.seconds))
        assertFails { pricing.payment(requested, "btc-lightning-bolt11", period, now, "unknown") }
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
            val rates = PaykitRequestPricing.rates(asset, selected, null, now)
            val pricing = PaykitRequestPricing(rates.takeIf { it.isNotEmpty() }?.let(RequestConversion::Fixed))
            val requested = PaykitAmount.parse(asset, "5")
            val period = PaykitBillingPeriod(now + (31 * 86400).seconds, now + (62 * 86400).seconds)
            val payment = pricing.payment(requested, endpoints.first(), period, period.startsAt)
            assertEquals("5", payment.amount.value)
            assertEquals(null, payment.quoteId)
            assertEquals(null, payment.expiresAt)
            assertTrue(payment.isValid(period.endsAt))
        }
        assertTrue(PaykitRequestPricing.subscriptionEndpoints(PaykitAsset.USDT, available).isEmpty())
    }

    @Test
    fun `missing terms or rate never implicitly enable conversion`() {
        val requested = PaykitAmount.parse(PaykitAsset.USD, "5")
        for (pricing in listOf(
            PaykitRequestPricing(),
            PaykitRequestPricing(RequestConversion.Fixed(listOf(ConversionRate("btc", "0.00001"))))
        )) {
            assertFails { pricing.payment(requested, "usdt-arbitrum-address", null, now) }
            assertEquals(requested, pricing.payment(requested, "usd-bank-account", null, now).amount)
        }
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
    fun `recurring payments keep their chosen quote and inclusive deadline`() {
        val period = PaykitBillingPeriod(now, now + 86400.seconds)
        val first = PaykitConversionQuote(
            "first",
            period,
            listOf(ConversionRate("usdt", "100000")),
            now,
            now + 60.seconds
        )
        val later = first.copy(eventId = "later", rates = listOf(ConversionRate("usdt", "110000")))
        val pricing = PaykitRequestPricing(
            RequestConversion.PerPeriod,
            PaykitPaymentDeadline.PeriodStart(30u),
            listOf(first, later)
        )
        val requested = PaykitAmount.parse(PaykitAsset.BTC, "0.00001")
        val selected = pricing.payment(requested, "usdt-arbitrum-address", period, now)
        assertEquals("1.1", selected.amount.value)
        assertEquals("later", selected.quoteId)
        val pinned = pricing.payment(requested, "usdt-arbitrum-address", period, now, "first")
        assertEquals("1", pinned.amount.value)
        assertTrue(pinned.isValid(now + 30.seconds))
        assertFalse(pinned.isValid(now + 31.seconds))
        assertFalse(pinned.isValid(now - 1.seconds))
        assertEquals(pinned, pricing.payment(requested, "usdt-arbitrum-address", period, now + 600.seconds, "first"))
        assertFails { pricing.payment(requested, "usdt-arbitrum-address", period, now, "missing") }
        assertFails { pricing.payment(requested, "usdt-arbitrum-address", null, now) }
    }

    @Test
    fun `fixed bitcoin pricing uses rail rates before asset rates and parity`() {
        listOf(
            Case("usd", "1000", listOf(ConversionRate("btc", "0.001")), listOf("btc-lightning-bolt11"), 100_000_000uL),
            Case("usdt", "12.34", listOf(ConversionRate("btc", "0.00002")), listOf("btc-lightning-lnurl"), 24_680uL),
            Case("btc", "0.001", listOf(ConversionRate("btc", "0.5")), listOf("btc-lightning-bolt11"), 50_000uL),
            Case("btc", "0.001", listOf(ConversionRate("btc", "2")), listOf("btc-lightning-bolt11"), 200_000uL),
            Case("btc", "0.001", listOf(ConversionRate("usdt", "1000")), listOf("btc-regtest-p2wpkh"), 100_000uL),
            Case(
                "btc",
                "0.001",
                listOf(ConversionRate("btc", "2"), ConversionRate("btc-regtest", "0.5")),
                listOf("btc-regtest-p2wpkh"),
                50_000uL,
            ),
            Case("usd", "1", listOf(ConversionRate("btc", "0.000000011")), listOf("btc-regtest-p2wpkh"), 2uL),
            Case("usd", "1", listOf(ConversionRate("btc", "0.000000019999")), listOf("btc-lightning-bolt11"), 2uL),
            Case(
                "usd",
                "1",
                listOf(ConversionRate("btc", "0.00021")),
                listOf("btc-regtest-p2wpkh", "btc-lightning-bolt11", "btc-lightning-lnurl"),
                21_000uL,
            ),
        ).forEach {
            val requested = PaykitAmount.parse(PaykitAsset.entries.first { asset -> asset.code == it.asset }, it.amount)
            val pricing = PaykitRequestPricing(RequestConversion.Fixed(it.rates))
            for (endpoint in it.endpoints) {
                assertEquals(it.expected, pricing.payment(requested, endpoint, null, now).amount.atomic)
            }
        }
    }

    @Test
    fun `fixed pricing rejects requested amounts beyond currency precision`() {
        for (amount in listOf("9.001", "9." + "0".repeat(35) + "1")) {
            assertFails(amount) { PaykitAmount.parse(PaykitAsset.USD, amount) }
        }
    }

    @Test
    fun `fixed pricing only permits quoted cross asset rails`() {
        val pricing = PaykitRequestPricing(
            RequestConversion.Fixed(listOf(ConversionRate("btc-regtest", "0.00021")))
        )
        val requested = PaykitAmount.parse(PaykitAsset.USD, "1")
        assertEquals(21_000uL, pricing.payment(requested, "btc-regtest-p2wpkh", null, now).amount.atomic)
        assertEquals(21_000uL, pricing.payment(requested, "btc-regtest-p2tr", null, now).amount.atomic)
        assertFails { pricing.payment(requested, "btc-lightning-bolt11", null, now) }
    }

    @Test
    fun `unsupported fixed pricing cannot become payable`() {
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
        )
        val requested = PaykitAmount.parse(PaykitAsset.USD, "1")
        (rates.map { RequestConversion.Fixed(it) } + RequestConversion.PerPeriod).forEach {
            val pricing = PaykitRequestPricing(it)
            assertFails { pricing.payment(requested, "btc-regtest-p2wpkh", null, now) }
            assertFails { pricing.payment(requested, "btc-lightning-bolt11", null, now) }
        }
    }

    private data class Case(
        val asset: String,
        val amount: String,
        val rates: List<ConversionRate>,
        val endpoints: List<String>,
        val expected: ULong,
    )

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
