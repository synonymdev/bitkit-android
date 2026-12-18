package to.bitkit.services.paykit

import to.bitkit.models.TransactionSpeed
import to.bitkit.models.safe
import to.bitkit.repositories.LightningRepo

/** The network fee of a Paykit payment from savings, quoted before the payee's address is known. */
object PaykitSavingsFee {
    /** What a P2TR or P2WSH payee output weighs over the wallet's own P2WPKH output the quote is made to. */
    const val PAYEE_OUTPUT_EXTRA_VBYTES = 12uL

    /**
     * The fee of sending [sats] at [satsPerVbyte] from the inputs coin selection picks for it, plus room for the
     * largest payee output; null when it can't be quoted.
     */
    suspend fun quote(lightningRepo: LightningRepo, sats: ULong, satsPerVbyte: ULong): ULong? {
        val utxos = lightningRepo.determineUtxosToSpend(sats, satsPerVbyte)
        val fee = lightningRepo.calculateTotalFee(
            amountSats = sats,
            speed = TransactionSpeed.Custom(satsPerVbyte.toUInt()),
            utxosToSpend = utxos,
            allowFallback = false,
        ).getOrNull() ?: return null
        return fee.safe() + (PAYEE_OUTPUT_EXTRA_VBYTES.safe() * satsPerVbyte.safe()).safe()
    }
}
