package to.bitkit.services.paykit

import org.lightningdevkit.ldknode.Network
import org.lightningdevkit.ldknode.OutPoint
import to.bitkit.env.Env
import to.bitkit.repositories.LightningRepo

/** The network fee of a Paykit payment from savings, quoted before the payee's address is known. */
object PaykitSavingsFee {
    /** A fee and the coins it is for. Coin selection can pick others the next time, for another fee. */
    data class Quote(val feeSats: ULong, val coins: List<OutPoint>?)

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
     * The fee of sending [sats] at [satsPerVbyte] from the coins coin selection picks for it, to an output of the
     * largest payee kind; null when it can't be quoted now.
     */
    suspend fun quote(
        lightningRepo: LightningRepo,
        sats: ULong,
        satsPerVbyte: ULong,
        address: String = placeholderAddress(Env.network),
    ): Quote? {
        // Picked here too for a user who picks coins by hand, as the node would pick others for each quote.
        val coins = lightningRepo.determineUtxosToSpend(sats, satsPerVbyte)
            ?: lightningRepo.selectUtxosWithAlgorithm(sats, satsPerVbyte).getOrNull()
        val fee = lightningRepo.calculateTotalFeeAtRate(address, sats, satsPerVbyte, coins).getOrNull() ?: return null
        return Quote(fee, coins?.map { it.outpoint })
    }

    /**
     * What the reviewed [plan] costs right before it is paid: what the user saw, from the same coins, while the wallet
     * still holds them, else a new quote from others. Null when it can't be told now.
     */
    suspend fun requote(lightningRepo: LightningRepo, plan: PaykitPaymentPlan): Quote? {
        val shownFee = plan.savingsFeeCapSats ?: return null
        val rate = plan.satsPerVbyte ?: return null
        if (plan.coins != null) {
            val spendable = lightningRepo.listSpendableOutputs().getOrNull() ?: return null
            if (spendable.map { it.outpoint }.containsAll(plan.coins)) return Quote(shownFee, plan.coins)
        }
        return quote(lightningRepo, plan.amountSats, rate.toULong())
    }
}
