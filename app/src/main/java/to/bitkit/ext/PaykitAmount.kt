package to.bitkit.ext

import com.synonym.bitkitcore.PaykitAmount
import com.synonym.bitkitcore.PaykitBalance
import com.synonym.bitkitcore.ServiceRouteLeg
import org.lightningdevkit.ldknode.Network

/** The asset segment of bitcoin Payment Endpoint Identifiers. */
private const val BTC_ASSET = "btc"

/** Bitcoin's decimals, so the router's smallest unit is the sat. */
private const val BTC_DECIMALS: UByte = 8u

/** The rail segment of Lightning Payment Endpoint Identifiers. */
private const val LIGHTNING_RAIL = "lightning"

/** [sats] as bitkit-core's Paykit router reads a bitcoin amount: 8 decimals, so its smallest unit is the sat. */
fun paykitSats(sats: ULong): PaykitAmount = PaykitAmount(asset = BTC_ASSET, decimals = BTC_DECIMALS, atomic = sats)

/** The sats this amount holds; the app quotes and routes only bitcoin, so another asset is a bug. */
val PaykitAmount.sats: ULong
    get() {
        check(asset == BTC_ASSET && decimals == BTC_DECIMALS) { "Expected a bitcoin amount, got '$asset' ($decimals)" }
        return atomic
    }

val ServiceRouteLeg.deliveredSat: ULong get() = delivered.sats

val ServiceRouteLeg.debitSat: ULong get() = debit.sats

/**
 * What the wallet can spend, as the router's balances: sats on Lightning and on [network]'s on-chain rail, the middle
 * segment of the identifiers each pays.
 */
fun paykitBalances(lightningSats: ULong, onchainSats: ULong, network: Network): List<PaykitBalance> = listOf(
    PaykitBalance(rail = LIGHTNING_RAIL, amount = paykitSats(lightningSats)),
    PaykitBalance(rail = network.onchainRail(), amount = paykitSats(onchainSats)),
)

private fun Network.onchainRail(): String = when (this) {
    Network.BITCOIN -> "bitcoin"
    Network.TESTNET -> "testnet"
    Network.SIGNET -> "signet"
    Network.REGTEST -> "regtest"
}
