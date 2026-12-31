package to.bitkit.models

import androidx.compose.runtime.Stable
import kotlinx.serialization.Serializable

@Stable
@Serializable
data class BalanceState(
    val totalOnchainSats: ULong = 0uL,
    val totalLightningSats: ULong = 0uL,
    val maxSendLightningSats: ULong = 0uL, // Without account routing fees
    val maxSendOnchainSats: ULong = 0uL,
    /**
     * What savings can spend, set only while their maximum could not be quoted. [maxSendOnchainSats] is then a share of
     * it, and no send of everything is offered.
     */
    val unquotedOnchainSats: ULong? = null,
    val balanceInTransferToSavings: ULong = 0uL,
    val balanceInTransferToSpending: ULong = 0uL,
    val hardwareWallets: List<HwWalletBalance> = emptyList(),
    /**
     * ldk-node's share of [totalLightningSats] and of [balanceInTransferToSpending], kept for while the node does not
     * run. Null until the node and Spark both told their share, as in a balance an earlier version saved.
     */
    val nodeSpendingSats: ULong? = null,
    val nodePendingSats: ULong? = null,
    /** Spark's share of [totalLightningSats], for while Spark cannot be read. Null until it was read once. */
    val sparkSpendingSats: ULong? = null,
    /** Spark's share of [balanceInTransferToSpending]. */
    val sparkPendingDepositSats: ULong? = null,
    /** What an earlier version saved in place of [sparkSpendingSats]. It is null there during an emergency exit. */
    val sparkBalanceSats: ULong? = null,
    /** The closes and sweeps the node named last, on their way to savings. Null until it named them once. */
    val closesToSavings: List<CloseToSavings>? = null,
    /** What the running Spark exit still brings to savings, until its record is loaded. */
    val sparkExitToSavings: SparkExitToSavings? = null,
) {
    /** Whether the split of Spending is a guess: it is shown and not saved. */
    val isSpendingSplitGuessed get() = nodeSpendingSats == null

    val isMaxOnchainKnown get() = unquotedOnchainSats == null

    /** The most an entered on-chain amount can be. The prepared payment decides whether it can be paid with its fee. */
    val onchainAmountCapSats get() = unquotedOnchainSats ?: maxSendOnchainSats

    val totalSats
        get() = totalOnchainSats
            .safe()
            .plus(totalLightningSats.safe())
            .safe()
            .plus(balanceInTransferToSavings.safe())
            .safe()
            .plus(balanceInTransferToSpending.safe())

    val totalHardwareSats get() = hardwareWallets.fold(0uL) { acc, wallet -> acc.safe() + wallet.sats.safe() }

    val totalWithHardwareSats get() = totalSats.safe() + totalHardwareSats.safe()
}

/**
 * The money of a closed channel that is not in savings yet.
 *
 * @property txid The sweep that brings it, once there is one.
 * @property transferId The open transfer it belongs to. A close by the peer has none.
 * @property isListed The on-chain wallet lists the sweep, so savings have it. Kept for while its list is not known.
 */
@Serializable
data class CloseToSavings(
    val channelId: String?,
    val txid: String?,
    val sats: ULong,
    val transferId: String? = null,
    val isListed: Boolean = false,
)

@Serializable
data class SparkExitToSavings(val transferId: String, val sats: ULong)
