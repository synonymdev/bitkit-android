package to.bitkit.data

import androidx.datastore.core.DataStore

/**
 * Refuses writes of work bound to a wiped wallet. It checks inside the store's own update, which the wipe's reset is
 * ordered with, so such a write never lands after the reset and in the next wallet's data.
 */
private class WalletBoundDataStore<T>(private val store: DataStore<T>) : DataStore<T> by store {
    override suspend fun updateData(transform: suspend (t: T) -> T): T = store.updateData {
        WalletSession.requireCallerActive()
        transform(it)
    }
}

/** This store, refusing writes of work bound to a wiped wallet. */
fun <T> DataStore<T>.boundToWallet(): DataStore<T> = WalletBoundDataStore(this)
