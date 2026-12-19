package to.bitkit.services.paykit

import org.lightningdevkit.ldknode.Network
import to.bitkit.env.Env
import to.bitkit.repositories.LightningRepo

/** The network fee of a Paykit payment from savings, quoted before the payee's address is known. */
object PaykitSavingsFee {
    /**
     * A taproot output, as large as any payee output the quote must cover (P2TR and P2WSH weigh the same), one per
     * network. Never paid: it only sizes the quote.
     */
    internal fun placeholderAddress(network: Network): String = when (network) {
        Network.BITCOIN -> "bc1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqzk5jj0"
        Network.TESTNET, Network.SIGNET -> "tb1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vq47zagq"
        Network.REGTEST -> "bcrt1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqc8gma6"
    }

    /**
     * The fee of sending [sats] at [satsPerVbyte] from the inputs coin selection picks for it, to an output of the
     * largest payee kind; null when it can't be quoted now.
     */
    suspend fun quote(
        lightningRepo: LightningRepo,
        sats: ULong,
        satsPerVbyte: ULong,
        address: String = placeholderAddress(Env.network),
    ): ULong? {
        val utxos = lightningRepo.determineUtxosToSpend(sats, satsPerVbyte)
        return lightningRepo.calculateTotalFeeAtRate(address, sats, satsPerVbyte, utxos).getOrNull()
    }
}
