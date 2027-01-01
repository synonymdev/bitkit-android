package to.bitkit.repositories

import to.bitkit.env.Env
import java.io.File

/**
 * A savings send to a Spark exit's funding address, told apart by that address alone. Once the exit no longer needs
 * it, the send can be released like a Shop payment whose request ended, instead of blocking every new send.
 */
object SparkExitFundingRelease {
    /** The exit state the checks read: the wallet's record and its earlier exits' addresses. */
    data class Exit(val record: SparkExitRecord?, val earlier: List<SparkExitEarlierAddress>)

    private fun OnchainSendAttempt.hasCandidate(txid: String?): Boolean {
        if (txid == null) return false
        return this.txid.equals(txid, ignoreCase = true) || candidateTxids.any { it.equals(txid, ignoreCase = true) }
    }

    /** Whether [attempt] pays the funding address of the exit in [exit]'s record or of an earlier exit. */
    fun isExitFunding(attempt: OnchainSendAttempt, exit: Exit): Boolean =
        attempt.mayFundSparkExit && isFundingAddress(attempt.address, exit)

    /** Whether [address] is the funding address of the exit in [exit]'s record or of an earlier exit. */
    fun isFundingAddress(address: String, exit: Exit): Boolean =
        exit.record?.funding?.firstOrNull()?.address == address || exit.earlier.any { it.address == address }

    /**
     * Whether the exit no longer needs [attempt]: it was cancelled or ended, or it holds all the funding it asked for
     * and none of it is [attempt]'s. While the exit still waits for one of [attempt]'s transactions, or asks for
     * funding at its address, it needs it; one it adopted means the payment landed, so it is never released.
     */
    fun exitNoLongerNeeds(attempt: OnchainSendAttempt, exit: Exit): Boolean {
        if (!attempt.mayFundSparkExit) return false
        val record = exit.record?.takeIf { it.funding.firstOrNull()?.address == attempt.address }
            ?: return exit.earlier.any { it.address == attempt.address }
        // A payment the exit still waits for; once other funding filled it, the txid stays behind unwatched.
        val isAwaited = record.fundingPaymentTxid != null &&
            (record.isAwaitingOwnPayment || record.isEndedPaymentPending)
        val awaited = if (isAwaited) record.fundingPaymentVersions else emptyList()
        val landed = record.funding.mapNotNull { it.txid } + record.leftover.map { it.txid } + awaited
        if (landed.any { attempt.hasCandidate(it) }) return false
        return !record.isActive || record.fundingShortfallSats == null
    }

    /** Whether one of [attempt]'s transactions landed at the exit, as funding or leftover: it reached the network. */
    fun isAdopted(attempt: OnchainSendAttempt, exit: Exit): Boolean {
        val record = exit.record ?: return false
        val landed = record.funding.mapNotNull { it.txid } + record.leftover.map { it.txid }
        return landed.any { attempt.hasCandidate(it) }
    }

    /**
     * Whether savings may pay [attempt] to the exit again now, over what its funding address holds ([utxos], null
     * when it could not be read): while the exit still asks for funding there, waits for this very payment, or holds
     * this payment's own coin, and never once its release was approved. A retry re-signs the same inputs, so it never
     * pays twice, and what savings pays beyond the ask comes back as leftover. A send to no exit's address is not this
     * check's to refuse.
     */
    fun mayPayAgain(attempt: OnchainSendAttempt, exit: Exit, utxos: List<EsploraUtxo>?): Boolean {
        // A release approved for it is Send Pending's to finish, even once the exit's record is gone.
        if (attempt.mayFundSparkExit && attempt.releaseApproved) return false
        if (!isExitFunding(attempt, exit)) return true
        val record = exit.record?.takeIf { it.isActive && it.funding.firstOrNull()?.address == attempt.address }
        if (record == null || utxos == null) return false
        // Other wallets' coins alone cover the funding: nothing is left to ask, and its release takes care of it.
        val isOwnPaid = record.fundingPaymentTxid != null &&
            record.fundingPaymentVersions.any { attempt.hasCandidate(it) }
        val unpaid = if (isOwnPaid) record.copy(fundingPaymentTxid = null) else record
        val others = utxos.filterNot { attempt.hasCandidate(it.txid) }
        if (SparkExitMath.fundingState(unpaid, others) == SparkExitFundingState.Seen) return false
        return when (SparkExitMath.fundingState(record, utxos)) {
            // Partial payments from other wallets still leave an ask.
            is SparkExitFundingState.Ask -> true
            // Waiting for this very payment.
            SparkExitFundingState.Paid -> isOwnPaid
            // Covered with this payment's own unconfirmed coin: a retry only bumps it.
            SparkExitFundingState.Seen -> SparkExitMath.newFunding(utxos, record).any {
                !it.status.confirmed && attempt.hasCandidate(it.txid)
            }
            else -> false
        }
    }

    /** The stored exit of [attempt]'s wallet; null when it cannot be read, so nothing is released. */
    fun storedExit(attempt: OnchainSendAttempt): Exit? = storedExit(attempt.walletIndex)

    /** The stored exit of a wallet; null when it cannot be read. */
    fun storedExit(walletIndex: Int): Exit? = runCatching {
        Exit(
            record = SparkExitStore(File(Env.sparkExitRecordPath(walletIndex))).load(),
            earlier = runCatching {
                SparkExitEarlierAddressStore(File(Env.sparkExitEarlierAddressesPath(walletIndex))).load()
            }.getOrDefault(emptyList()),
        )
    }.getOrNull()
}
