package to.bitkit.ui.screens.paymentrequests

import com.synonym.paykit.ListEndpoint
import kotlinx.coroutines.test.runTest
import org.junit.Test
import to.bitkit.R
import to.bitkit.models.MethodId
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAsset
import to.bitkit.models.PaykitExchangeRate
import to.bitkit.services.paykit.PaykitBitcoin
import to.bitkit.services.paykit.PaykitIncomingRequest
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

class PaymentRequestEndpointsTest {
    companion object {
        private const val ADDRESS = "bcrt1qw508d6qejxtdg4y5r3zarvary0c5xw7kygt080"
        private const val INVOICE = "lnbcrt1invoice"
        private val LIGHTNING = MethodId.Bolt11.rawValue
        private val ONCHAIN = MethodId.P2wpkh.rawValue
        private val USDT = MethodId.UsdtArbitrum.rawValue
    }

    @Test
    fun `a request offers an invoice for its sats and lifetime plus the receive address`() = runTest {
        var invoiceArgs: Triple<ULong, String, UInt>? = null

        val endpoints = PaymentRequestEndpoints.build(
            sats = 25_000uL,
            note = "Dinner",
            lifetime = 1.hours,
            methods = listOf(LIGHTNING, ONCHAIN),
            invoice = { sats, description, expiry ->
                INVOICE.also { invoiceArgs = Triple(sats, description, expiry) }
            },
            address = { ADDRESS },
            usdt = { error("not asked") },
        )

        assertEquals(Triple(25_000uL, "Dinner", 3_600u), invoiceArgs)
        assertEquals(
            listOfNotNull(
                ListEndpoint(PaykitBitcoin.LIGHTNING_BOLT11, INVOICE),
                PaykitBitcoin.onchainIdentifier(ADDRESS)?.let { ListEndpoint(it, ADDRESS) },
            ),
            endpoints,
        )
    }

    @Test
    fun `a short-lived request still gets a one-minute invoice without an oversized note`() = runTest {
        var invoiceArgs: Pair<String, UInt>? = null

        PaymentRequestEndpoints.build(
            sats = 1_000uL,
            note = "x".repeat(PaymentRequestEndpoints.MAX_INVOICE_DESCRIPTION_BYTES + 1),
            lifetime = 5.seconds,
            methods = listOf(LIGHTNING),
            invoice = { _, description, expiry -> INVOICE.also { invoiceArgs = description to expiry } },
            address = { error("not asked") },
            usdt = { error("not asked") },
        )

        assertEquals("" to 60u, invoiceArgs)
    }

    @Test
    fun `the invoice's text holds only what is printable of the note`() = runTest {
        val cases = listOf(
            "Dinner for two" to "Dinner for two",
            "Dinner\nfor two" to "Dinner for two",
            // A family joined from three emoji.
            "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67" to "\uD83D\uDC68\uD83D\uDC69\uD83D\uDC67",
            // The spaces of a Japanese keyboard and the one that doesn't break.
            "Dinner\u3000for\u00A0two" to "Dinner for two",
            "Pizza \uD83C\uDF55" to "Pizza \uD83C\uDF55",
            // Private use and unassigned.
            "a\uE000b\u0378c" to "abc",
        )

        for ((note, text) in cases) assertEquals(text, invoiceText(note), note)
    }

    @Test
    fun `a note that fits only once cleaned is the invoice's text`() = runTest {
        val text = "x".repeat(PaymentRequestEndpoints.MAX_INVOICE_DESCRIPTION_BYTES)

        assertEquals(text, invoiceText(text + "\u200D"))
    }

    private suspend fun invoiceText(note: String): String {
        var text: String? = null
        PaymentRequestEndpoints.build(
            sats = 1_000uL,
            note = note,
            lifetime = 1.hours,
            methods = listOf(LIGHTNING),
            invoice = { _, description, _ -> INVOICE.also { text = description } },
            address = { error("not asked") },
            usdt = { error("not asked") },
        )
        return checkNotNull(text)
    }

    @Test
    fun `a request paid only in USDT asks for no invoice and no address`() = runTest {
        val usdt = ListEndpoint(USDT, "0xabc")

        val endpoints = PaymentRequestEndpoints.build(
            sats = null,
            note = "Dinner",
            lifetime = 1.hours,
            methods = listOf(USDT),
            invoice = { _, _, _ -> error("not asked") },
            address = { error("not asked") },
            usdt = { usdt },
        )

        assertEquals(listOf(usdt), endpoints)
    }

    @Test
    fun `savings is offered for a bitcoin amount only above the dust limit, as payers refuse the limit itself`() {
        fun available(asset: PaykitAsset, atomic: ULong) =
            PaymentRequestEndpoints.available(PaykitAmount(asset, atomic), listOf(LIGHTNING, ONCHAIN))

        assertEquals(listOf(LIGHTNING), available(PaykitAsset.BTC, 546uL))
        assertEquals(listOf(LIGHTNING, ONCHAIN), available(PaykitAsset.BTC, 547uL))
        assertEquals(listOf(LIGHTNING, ONCHAIN), available(PaykitAsset.USD, 545uL))
    }

    @Test
    fun `savings is offered for a dollar amount only when its quote is above the dust limit`() {
        val rate = PaykitExchangeRate(price = "100000", timestampMillis = 0)
        fun available(cents: ULong) = PaymentRequestEndpoints.available(
            PaykitAmount(PaykitAsset.USD, cents),
            listOf(LIGHTNING, ONCHAIN),
            rate,
        )

        assertEquals(listOf(LIGHTNING), available(1uL))
        assertEquals(listOf(LIGHTNING), available(54uL))
        assertEquals(listOf(LIGHTNING, ONCHAIN), available(55uL))
    }

    @Test
    fun `without a rate only the ways that need none are offered, or all when each needs one`() {
        fun available(asset: PaykitAsset, methods: List<String>) =
            PaymentRequestEndpoints.available(PaykitAmount(asset, 2_500uL), methods)

        assertEquals(listOf(USDT), available(PaykitAsset.USD, listOf(LIGHTNING, ONCHAIN, USDT)))
        assertEquals(listOf(LIGHTNING, ONCHAIN), available(PaykitAsset.BTC, listOf(LIGHTNING, ONCHAIN, USDT)))
        // Sending then says that the rate is missing.
        assertEquals(listOf(LIGHTNING, ONCHAIN), available(PaykitAsset.USD, listOf(LIGHTNING, ONCHAIN)))
    }

    @Test
    fun `spending is offered up to what the channels take in`() {
        val rate = PaykitExchangeRate(price = "100000", timestampMillis = 0)
        fun available(asset: PaykitAsset, atomic: ULong) = PaymentRequestEndpoints.available(
            PaykitAmount(asset, atomic),
            listOf(LIGHTNING, ONCHAIN),
            rate,
            lightningInboundSats = 10_000uL,
        )

        assertEquals(listOf(LIGHTNING, ONCHAIN), available(PaykitAsset.BTC, 10_000uL))
        assertEquals(listOf(ONCHAIN), available(PaykitAsset.BTC, 10_001uL))
        assertEquals(listOf(LIGHTNING, ONCHAIN), available(PaykitAsset.USD, 1_000uL))
        assertEquals(listOf(ONCHAIN), available(PaykitAsset.USD, 1_001uL))
    }

    @Test
    fun `a held request reads as waiting, and one that may be paid says so`() {
        assertEquals(
            R.string.wallet__payment_request_waiting,
            PaymentRequestDisplay.statusRes(PaykitIncomingRequest.Status.HELD),
        )
        assertEquals(
            R.string.wallet__payment_request_needs_check,
            PaymentRequestDisplay.statusRes(PaykitIncomingRequest.Status.MAY_BE_PAID),
        )
    }
}
