package to.bitkit.models

import kotlinx.serialization.Serializable

/**
 * What the Lightning node of an earlier version may have left behind, for support. It is never shown and counts
 * nowhere. Each part is written once and stays until the wallet is wiped.
 *
 * @property spending The Spending that version saved. Null when it saved none.
 * @property channels The channels the node still had at its last run. Null until the backup server told them.
 * @property paidOrdersWithoutChannel The ids of the Blocktank orders that were paid, by their last stored state or by
 * an open transfer, and that no channel is known for. Null until read.
 */
@Serializable
data class NodeRecord(
    val spending: SavedSpending? = null,
    val channels: NodeChannels? = null,
    val paidOrdersWithoutChannel: List<String>? = null,
)

/**
 * The Spending an earlier version saved as one number for its node and Spark, and what Spark said first after it.
 *
 * @property foundAt When this version found [totalSats], in epoch seconds.
 * @property sparkSats What Spark told first. Null until then.
 */
@Serializable
data class SavedSpending(
    val totalSats: ULong,
    val foundAt: Long,
    val sparkSats: ULong? = null,
    val sparkReadAt: Long? = null,
) {
    /**
     * The node's share as far as it can be told: too low after a payment came in on Spark meanwhile, too high after
     * Spark was spent, or the node's money claimed, on another phone.
     */
    val estimatedNodeSats: ULong? get() = sparkSats?.let { totalSats.safe() - it.safe() }
}

/**
 * @property entries How many channel entries the node's backup has.
 * @property open Those of them the app has no record of a close for.
 * @property notBlocktank The open ones that no Blocktank order paid for.
 * @property unknownOrigin The open ones whose name does not tell their funding.
 */
@Serializable
data class NodeChannels(val entries: Int, val open: Int, val notBlocktank: Int, val unknownOrigin: Int)
