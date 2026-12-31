package to.bitkit.onchain

import com.synonym.bitkitcore.TransactionDetails
import to.bitkit.ext.runSuspendCatching
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton

/** Reads the on-chain wallet of bitkit-core. A wallet that is closed or fails says nothing, and never throws. */
@Singleton
class CoreOnchainReader @Inject constructor(
    private val wallet: OnchainWalletService,
) : OnchainReader {
    private companion object {
        const val TAG = "CoreOnchainReader"
    }

    override suspend fun balance(): OnchainBalance? = readOrNull("the balance") { wallet.balance() }

    override suspend fun confirmationHeights(txids: Collection<String>): Map<String, UInt>? {
        val listed = readOrNull("the transactions") { wallet.listedHeights() } ?: return null
        return buildMap { txids.forEach { txid -> listed[txid.lowercase()]?.let { put(txid, it) } } }
    }

    override suspend fun tipHeight(): UInt? = readOrNull("the last block") { wallet.tipHeight() }

    /** The event pump stores the inputs and outputs of each transaction, so there is nowhere else to look. */
    override suspend fun transactionDetails(txid: String, walletIndex: Int): TransactionDetails? = null

    private suspend fun <T> readOrNull(what: String, read: suspend () -> T?): T? = runSuspendCatching { read() }
        .onFailure {
            if (it !is OnchainWalletNotOpen) Logger.warn("Failed to read $what: ${redacted(it)}", context = TAG)
        }
        .getOrNull()
}
