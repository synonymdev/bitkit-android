package to.bitkit.data.paykit

import com.synonym.paykit.StorageException
import com.synonym.paykit.StoreEntry
import com.synonym.paykit.StoreWrite
import com.synonym.paykit.WalletStore
import to.bitkit.utils.Logger

/**
 * Paykit's device [store] for one opening of the wallet. Paykit finishes a call even when nobody waits for it, so
 * [revoke] takes the store from a call that outlasts its wallet: it reads and writes nothing any more, neither in a
 * deleted store nor in the next wallet's.
 */
class PaykitWalletStoreHandle(private val store: WalletStore) : WalletStore {
    companion object {
        private const val TAG = "PaykitWalletStoreHandle"
    }

    private val owners = mutableMapOf<String, ByteArray>()
    private var isRevoked = false

    /** Ends every use through this handle, once a write under way is done, and lets another one acquire the store. */
    @Synchronized
    fun revoke() {
        isRevoked = true
        owners.forEach { (namespace, owner) ->
            runCatching { store.release(namespace, owner) }
                .onFailure { Logger.warn("Failed to release the store of a closed wallet", it, context = TAG) }
        }
        owners.clear()
    }

    // A read would make a deleted store anew, so it is refused too.
    @Synchronized
    override fun get(namespace: String, key: ByteArray): ByteArray? = held().get(namespace, key)

    @Synchronized
    override fun scan(namespace: String, prefix: ByteArray, after: ByteArray?, limit: UInt): List<StoreEntry> =
        held().scan(namespace, prefix, after, limit)

    @Synchronized
    override fun acquire(namespace: String, owner: ByteArray): Boolean {
        val isAcquired = held().acquire(namespace, owner)
        if (isAcquired) owners[namespace] = owner.copyOf()
        return isAcquired
    }

    // The store itself leaves another owner in place, as one that acquired it after a revoke.
    @Synchronized
    override fun release(namespace: String, owner: ByteArray) {
        store.release(namespace, owner)
        if (owners[namespace].contentEquals(owner)) owners.remove(namespace)
    }

    @Synchronized
    override fun commitIf(namespace: String, owner: ByteArray, writes: List<StoreWrite>): Boolean =
        !isRevoked && store.commitIf(namespace, owner, writes)

    private fun held(): WalletStore = if (isRevoked) throw StorageException.Unavailable() else store
}
