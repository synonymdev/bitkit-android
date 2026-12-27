package to.bitkit.onchain

import com.synonym.bitkitcore.TransactionDetails
import org.lightningdevkit.ldknode.BalanceDetails
import org.lightningdevkit.ldknode.NodeStatus

/**
 * What the app reads of the on-chain wallet apart from the calls of [OnchainBackend]. The binding in `OnchainModule`
 * names where it comes from.
 */
interface OnchainReader {
    /**
     * When the wallet last synced, in seconds since 1970, kept across restarts. Null for one that never did. A wallet
     * inside ldk-node answers from [nodeStatus], so that the caller's status and this time are of one moment.
     */
    fun lastSyncTime(nodeStatus: NodeStatus?): ULong?

    /** What the balance is derived from, read at once. A part that cannot be read now is missing in it. */
    suspend fun balanceReading(): OnchainBalanceReading

    /** The transactions the wallet lists, in lower case, once a running sync has ended. Null when it has no list. */
    suspend fun walletTxids(): Set<String>?

    /**
     * The height of the block each of [txids] is in, 0 while unconfirmed, from one look at the wallet's list. What the
     * wallet does not list is left out. Null when it has no list.
     */
    suspend fun confirmationHeights(txids: Collection<String>): Map<String, UInt>?

    /**
     * The inputs and outputs of a transaction of the wallet [walletIndex], without asking the network. Null when the
     * wallet does not have it or is another wallet's.
     */
    suspend fun transactionDetails(txid: String, walletIndex: Int): TransactionDetails?
}

/**
 * One reading of what the app's balance is derived from. [onchain] is the wallet's, null while it is closed. Lightning
 * and the sweeps of closed channels are ldk-node's, in [node], null without a node.
 */
data class OnchainBalanceReading(val node: BalanceDetails? = null, val onchain: OnchainBalance? = null)
