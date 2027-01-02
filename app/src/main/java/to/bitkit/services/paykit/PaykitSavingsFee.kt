package to.bitkit.services.paykit

import org.lightningdevkit.ldknode.OutPoint
import to.bitkit.repositories.LightningRepo

/** The network fee of a Paykit payment from savings. */
object PaykitSavingsFee {
    /** A fee and the coins it is for. Coin selection can pick others the next time, for another fee. */
    data class Quote(val feeSats: ULong, val coins: List<OutPoint>?)

    /**
     * The fee of sending [sats] to [address] at [satsPerVbyte] from the coins coin selection picks for it; null when it
     * can't be quoted now.
     */
    suspend fun quote(
        lightningRepo: LightningRepo,
        sats: ULong,
        satsPerVbyte: ULong,
        address: String,
    ): Quote? {
        // Picked here too for a user who picks coins by hand, as the node would pick others for each quote.
        val coins = lightningRepo.determineUtxosToSpend(sats, satsPerVbyte)
            ?: lightningRepo.selectUtxosWithAlgorithm(sats, satsPerVbyte).getOrNull()
        val fee = lightningRepo.calculateTotalFeeAtRate(address, sats, satsPerVbyte, coins).getOrNull() ?: return null
        return Quote(fee, coins?.map { it.outpoint })
    }

    /**
     * What the reviewed [plan] costs right before it is paid to [address]: what the user saw, from the same coins,
     * while the wallet still holds them, else a new quote. Null when it can't be told now.
     */
    suspend fun requote(lightningRepo: LightningRepo, plan: PaykitPaymentPlan, address: String): Quote? {
        val shownFee = plan.savingsFeeCapSats ?: return null
        val rate = plan.satsPerVbyte ?: return null
        if (plan.coins != null) {
            val spendable = lightningRepo.listSpendableOutputs().getOrNull() ?: return null
            if (spendable.map { it.outpoint }.containsAll(plan.coins)) return Quote(shownFee, plan.coins)
        }
        return quote(lightningRepo, plan.amountSats, rate.toULong(), address)
    }
}
