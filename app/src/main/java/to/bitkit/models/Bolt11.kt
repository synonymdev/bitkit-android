package to.bitkit.models

import org.lightningdevkit.ldknode.Bolt11Invoice
import org.lightningdevkit.ldknode.Currency

/**
 * What the app reads from a BOLT11 invoice beyond bitkit-core's `decode`, which rounds the amount up to whole sats,
 * gives no route hints, and also accepts URIs, LNURLs and mixed-case invoices.
 *
 * [amountMsat] is null for an amountless invoice, and [network] is null for a simnet one.
 */
data class Bolt11(
    val paymentHash: String,
    val amountMsat: ULong?,
    val network: Network?,
    val routeHintChannelIds: List<ULong>,
) {
    companion object {
        /** Throws when [invoice] is not a bare, correctly signed BOLT11 invoice. An expired one is accepted. */
        fun parse(invoice: String): Bolt11 = Bolt11Invoice.fromStr(invoice).toBolt11()
    }
}

internal fun Bolt11Invoice.toBolt11(): Bolt11 = Bolt11(
    paymentHash = paymentHash(),
    amountMsat = amountMilliSatoshis(),
    network = currency().toNetwork(),
    routeHintChannelIds = routeHints().flatten().map { it.shortChannelId },
)

private fun Currency.toNetwork(): Network? = when (this) {
    Currency.BITCOIN -> Network.BITCOIN
    Currency.BITCOIN_TESTNET -> Network.TESTNET
    Currency.SIGNET -> Network.SIGNET
    Currency.REGTEST -> Network.REGTEST
    Currency.SIMNET -> null
}
