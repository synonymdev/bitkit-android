package to.bitkit.repositories

import com.synonym.bitkitcore.FeeRates
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.TransactionSpeed
import to.bitkit.models.safe

/**
 * What a fixed amount paid from savings can be.
 *
 * @property spendableSats What can go out, the fee included. With a known maximum it leaves out the coins that cost
 * more than they hold.
 * @property maxAmountSats The quoted maximum. Null while it is not known.
 */
data class SavingsLimit(val spendableSats: ULong, val maxAmountSats: ULong? = null) {
    /** The price of an amount can lack its fee, so the amount alone must fit the maximum too. */
    fun covers(amountSats: ULong, feeSats: ULong): Boolean =
        (maxAmountSats == null || amountSats <= maxAmountSats) && amountSats.safe() + feeSats.safe() <= spendableSats
}

/** The limit by the quoted maximum, else by the spendable balance. A quote of nothing to send tells no maximum. */
internal suspend fun LightningRepo.savingsLimit(
    address: String,
    speed: TransactionSpeed,
    feeRates: FeeRates,
): SavingsLimit {
    val max = runSuspendCatching {
        quoteMaxSend(address = address, speed = speed, feeRates = feeRates, isTransfer = true).getOrThrow()
            .takeIf { it.recipientAmountSats > 0uL }
    }.getOrNull()
    return max?.let { SavingsLimit(it.recipientAmountSats.safe() + it.feeSats.safe(), it.recipientAmountSats) }
        ?: SavingsLimit(getOnchainBalance().getOrThrow().spendableSats)
}
