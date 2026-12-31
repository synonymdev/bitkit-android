package to.bitkit.onchain

import com.synonym.bitkitcore.TransactionDetails

/**
 * What the app reads of the on-chain wallet apart from the calls of [OnchainBackend]. The binding in `OnchainModule`
 * names where it comes from.
 */
interface OnchainReader {
    /** The wallet's balance. Null while it cannot be read. */
    suspend fun balance(): OnchainBalance?

    /**
     * The height of the block each of [txids] is in, 0 while unconfirmed, from one look at the wallet's list. What the
     * wallet does not list is left out. Null when it has no list.
     */
    suspend fun confirmationHeights(txids: Collection<String>): Map<String, UInt>?

    /** The height of the last block the wallet knows. Null before its first sync and while it cannot be read. */
    suspend fun tipHeight(): UInt?

    /**
     * The inputs and outputs of a transaction of the wallet [walletIndex], without asking the network. Null when the
     * wallet does not have it or is another wallet's.
     */
    suspend fun transactionDetails(txid: String, walletIndex: Int): TransactionDetails?
}
