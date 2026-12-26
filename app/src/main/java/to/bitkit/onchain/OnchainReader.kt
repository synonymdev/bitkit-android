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

    /** What the balance is derived from, read at once. Null when the wallet cannot be read now. */
    fun balanceReading(): OnchainBalanceReading?

    /** The transactions the wallet lists, in lower case, once a running sync has ended. Null when it has no list. */
    suspend fun walletTxids(): Set<String>?

    /** The height of the block [txid] is in, 0 while unconfirmed. Null when the wallet does not list it. */
    suspend fun confirmationHeight(txid: String): UInt?

    /**
     * The inputs and outputs of a transaction of the wallet [walletIndex], without asking the network. Null when the
     * wallet does not have it or is another wallet's.
     */
    suspend fun transactionDetails(txid: String, walletIndex: Int): TransactionDetails?
}

/**
 * One reading of what the app's balance is derived from. [onchain] is the wallet's; Lightning and the sweeps of
 * closed channels are ldk-node's, in [node].
 */
data class OnchainBalanceReading(val node: BalanceDetails, val onchain: OnchainBalance)
