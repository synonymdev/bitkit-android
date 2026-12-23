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

    /**
     * Whether [attempt] pays a Spark exit's funding address, current or earlier, or the exit cannot be read: Payment
     * Pending pays it again only while the exit still asks for it, and offers its release once the exit no longer does.
     */
    fun isFundingOfStoredExit(attempt: OnchainSendAttempt): Boolean {
        if (!attempt.mayFundSparkExit) return false
        // An approved release is finished from here, even once the exit's record is gone.
        if (attempt.releaseApproved) return true
        val exit = storedExit(attempt) ?: return true
        return isExitFunding(attempt, exit)
    }

    /** Whether the order, request or exit [attempt] pays has ended, so its unconfirmed send may be released. */
    fun hasEnded(attempt: OnchainSendAttempt): Boolean {
        // Blocktank no longer sells channels, so its order has always ended.
        if (attempt.isBlocktankFunding) return attempt.canBeAbandoned
        // Nothing reads a Paykit request's state anymore, so one that never reached the network can be released.
        if (attempt.requestId != null) return attempt.canBeAbandoned
        if (!attempt.mayFundSparkExit) return false
        val exit = storedExit(attempt)?.takeIf { attempt.canBeAbandoned } ?: return false
        if (attempt.releaseApproved) return !isAdopted(attempt, exit)
        return exitNoLongerNeeds(attempt, exit)
    }

    /** Whether [attempt] pays the funding address of the exit in [exit]'s record or of an earlier exit. */
    fun isExitFunding(attempt: OnchainSendAttempt, exit: Exit): Boolean =
        attempt.mayFundSparkExit && (
            exit.record?.funding?.firstOrNull()?.address == attempt.address ||
                exit.earlier.any { it.address == attempt.address }
            )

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
        val awaited = record.fundingPaymentTxid?.takeIf { record.isAwaitingOwnPayment || record.isEndedPaymentPending }
        val landed = record.funding.mapNotNull { it.txid } + record.leftover.map { it.txid } + listOfNotNull(awaited)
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
        val isOwnPaid = attempt.hasCandidate(record.fundingPaymentTxid)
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
    fun storedExit(attempt: OnchainSendAttempt): Exit? = runCatching {
        Exit(
            record = SparkExitStore(File(Env.sparkExitRecordPath(attempt.walletIndex))).load(),
            earlier = runCatching {
                SparkExitEarlierAddressStore(File(Env.sparkExitEarlierAddressesPath(attempt.walletIndex))).load()
            }.getOrDefault(emptyList()),
        )
    }.getOrNull()
}
