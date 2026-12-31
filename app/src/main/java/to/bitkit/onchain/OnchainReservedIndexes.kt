package to.bitkit.onchain

import com.synonym.bitkitcore.AddressType
import kotlinx.coroutines.flow.first
import to.bitkit.data.PrivatePaykitReservationStore
import to.bitkit.models.toAddressType
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Which receive addresses are kept for contacts. Those of a restored backup, or of another device, were never handed
 * out by the wallet store here, so the store cannot know them.
 */
fun interface OnchainReservedIndexes {
    /**
     * The highest reserved receive index of account 0 of each address type that has one. Throws while that is not
     * known.
     */
    suspend fun highest(): Map<AddressType, UInt>
}

/** Reads the ledger from its file, which is written before an address is given to a contact. */
@Singleton
class LedgerOnchainReservedIndexes @Inject constructor(
    private val store: PrivatePaykitReservationStore,
) : OnchainReservedIndexes {
    override suspend fun highest(): Map<AddressType, UInt> {
        val ledger = store.data.first()
        check(ledger.receiptSourceReadable) { "Address reservation ledger is unreadable" }
        return ledger.receiveIndexCeilings().mapNotNull { (type, index) ->
            type.toAddressType()?.let { it to index.toUInt() }
        }.toMap()
    }
}
