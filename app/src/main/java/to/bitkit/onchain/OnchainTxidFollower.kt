package to.bitkit.onchain

/**
 * A payment from Savings that goes out once more as another transaction, [txid], which takes the place of the earlier
 * ones.
 *
 * @property earlierTxids Every transaction of the payment known before, oldest first.
 * @property mayFundSpending False when the payment is known not to be a transfer to Spending.
 */
data class OnchainReplacement(
    val txid: String,
    val earlierTxids: List<String>,
    val address: String,
    val walletIndex: Int,
    val mayFundSpending: Boolean,
)

/** Follows a payment by its transaction id, so it learns of a replacement before that one goes out. */
interface OnchainTxidFollower {
    /**
     * Saves the new transaction id beside the earlier ones, which stay valid until one confirms. Throws when that
     * could not be saved or what is followed could not be read, and then nothing may be broadcast.
     */
    suspend fun handOn(replacement: OnchainReplacement): OnchainHandedOn
}

/** What to do with a transaction id that was handed on, once the end of its broadcast is known. */
interface OnchainHandedOn {
    /** The transaction was provably not handed over: its id is taken out again. */
    suspend fun onNotSent() = Unit

    /** A server refused it. Another node can still have it, so its id stays beside the earlier ones. */
    suspend fun onRefused() = Unit

    /** Nothing follows the payment. */
    object Nothing : OnchainHandedOn
}
