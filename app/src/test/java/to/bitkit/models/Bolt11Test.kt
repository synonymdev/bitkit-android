package to.bitkit.models

import org.junit.Test
import org.lightningdevkit.ldknode.Bolt11Invoice
import org.lightningdevkit.ldknode.Currency
import org.lightningdevkit.ldknode.RouteHintHop
import org.lightningdevkit.ldknode.RoutingFees
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import kotlin.test.assertEquals
import kotlin.test.assertNull

class Bolt11Test {
    @Test
    fun `keeps the amount in millisatoshis and leaves an amountless invoice without one`() {
        assertEquals(12_345uL, invoice(amountMsat = 12_345uL).toBolt11().amountMsat)
        assertNull(invoice(amountMsat = null).toBolt11().amountMsat)
    }

    @Test
    fun `maps the currency to the network and simnet to none`() {
        val networks = Currency.entries.associateWith { invoice(currency = it).toBolt11().network }

        assertEquals(
            mapOf(
                Currency.BITCOIN to Network.BITCOIN,
                Currency.BITCOIN_TESTNET to Network.TESTNET,
                Currency.REGTEST to Network.REGTEST,
                Currency.SIMNET to null,
                Currency.SIGNET to Network.SIGNET,
            ),
            networks,
        )
    }

    @Test
    fun `lists the channel of every hop of every route hint`() {
        val hints = listOf(listOf(hop(111uL), hop(222uL)), emptyList(), listOf(hop(333uL)))

        assertEquals(listOf(111uL, 222uL, 333uL), invoice(hints = hints).toBolt11().routeHintChannelIds)
        assertEquals(emptyList(), invoice(hints = listOf(emptyList())).toBolt11().routeHintChannelIds)
    }

    private fun invoice(
        amountMsat: ULong? = null,
        currency: Currency = Currency.REGTEST,
        hints: List<List<RouteHintHop>> = emptyList(),
    ) = mock<Bolt11Invoice> {
        on { paymentHash() } doReturn "hash"
        on { amountMilliSatoshis() } doReturn amountMsat
        on { currency() } doReturn currency
        on { routeHints() } doReturn hints
    }

    private fun hop(channelId: ULong) = RouteHintHop(
        srcNodeId = "node",
        shortChannelId = channelId,
        cltvExpiryDelta = 0u,
        htlcMinimumMsat = null,
        htlcMaximumMsat = null,
        fees = RoutingFees(baseMsat = 0u, proportionalMillionths = 0u),
    )
}
