package to.bitkit.models

import androidx.compose.runtime.Stable
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable

@OptIn(ExperimentalSerializationApi::class)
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
     * Spark's part of [totalLightningSats], for while Spark cannot be read. Null in a balance an earlier version saved,
     * whose total can hold money of its Lightning node, until Spark was read once.
     */
    val sparkSpendingSats: ULong? = null,
    /**
     * What some earlier builds saved as Spark's part of [totalLightningSats]. Only read, for the record of the node:
     * it is never set, shown or counted.
     */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val sparkBalanceSats: ULong? = null,
    /** Spark's part of [balanceInTransferToSpending]. */
    val sparkPendingDepositSats: ULong? = null,
    /** The sweeps of closed channels an earlier version knew. They only tell that a payment is a transfer. */
    val closesToSavings: List<CloseToSavings>? = null,
    /** What the running Spark exit still brings to savings, until its record is loaded. */
    val sparkExitToSavings: SparkExitToSavings? = null,
) {
    /** Whether Spending is not Spark's own number yet. It is only shown: nothing is sent or checked against it. */
    val isSpendingGuessed get() = sparkSpendingSats == null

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

/** A closed channel and the sweep that brings its money to savings, once there was one. */
@Serializable
data class CloseToSavings(val channelId: String?, val txid: String?)

@Serializable
data class SparkExitToSavings(val transferId: String, val sats: ULong)
