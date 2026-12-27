package to.bitkit.onchain

import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import to.bitkit.data.CacheStore
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What the receive screen told the user about money at an address before the wallet listed a payment to it.
 *
 * @property sats Everything the user was told about at [address].
 * @property taken What the payments the wallet listed since took off [sats], by txid, so that an event which is read
 * again takes nothing twice.
 */
@Serializable
data class OnchainToldReceipt(
    val address: String,
    val sats: ULong,
    val taken: Map<String, ULong> = emptyMap(),
) {
    /** The part of a payment of [paidSats] to [address] the user knows of. The first answer for a [txid] stays. */
    fun known(txid: String, paidSats: ULong): ULong {
        taken[txid]?.let { return it }
        val used = taken.values.sum()
        return minOf(paidSats, if (sats > used) sats - used else 0uL)
    }

    fun take(txid: String, paidSats: ULong): OnchainToldReceipt {
        val known = known(txid, paidSats)
        return if (known == 0uL) this else copy(taken = taken + (txid to known))
    }
}

/**
 * @property savedAddress The receive address the app has saved.
 * @property lastShownAddress The one the receive screen showed last.
 */
data class OnchainShown(
    val savedAddress: String = "",
    val lastShownAddress: String = "",
    val told: OnchainToldReceipt? = null,
) {
    /** The addresses whose payments are news also when a full scan finds them. An address told about was shown. */
    val addresses get() = setOfNotNull(savedAddress, lastShownAddress, told?.address).filterTo(mutableSetOf()) {
        it.isNotEmpty()
    }
}

/**
 * The receive addresses the user may have given to somebody. The app leaves an address as soon as it is paid, so the
 * history of a restored or updated wallet matches none of them.
 */
interface OnchainShownAddresses {
    suspend fun shown(): OnchainShown

    /** Stores the address the receive screen shows. */
    suspend fun setLastShown(address: String)

    /** Stores that the user is told now about [sats] at [address] in all. Before they are told. */
    suspend fun setTold(address: String, sats: ULong)

    /** Takes the payment [txid] of [paidSats] to [address] off what was told, and returns how much of it was told. */
    suspend fun takeTold(address: String, txid: String, paidSats: ULong): ULong
}

/** [OnchainShownAddresses] in the app's cache, on this phone only. */
@Singleton
class CachedOnchainShownAddresses @Inject constructor(
    private val cacheStore: CacheStore,
) : OnchainShownAddresses {
    override suspend fun shown(): OnchainShown = cacheStore.data.first().let {
        OnchainShown(it.onchainAddress, it.lastShownOnchainAddress, it.toldOnchainReceipt)
    }

    override suspend fun setLastShown(address: String) =
        cacheStore.update { it.copy(lastShownOnchainAddress = address) }

    override suspend fun setTold(address: String, sats: ULong) = cacheStore.update {
        val told = it.toldOnchainReceipt?.takeIf { told -> told.address == address }
        it.copy(
            toldOnchainReceipt = told?.copy(sats = maxOf(told.sats, sats)) ?: OnchainToldReceipt(address, sats)
        )
    }

    override suspend fun takeTold(address: String, txid: String, paidSats: ULong): ULong {
        var known = 0uL
        cacheStore.update {
            val told = it.toldOnchainReceipt?.takeIf { told -> told.address == address }
            known = told?.known(txid, paidSats) ?: 0uL
            if (told == null) it else it.copy(toldOnchainReceipt = told.take(txid, paidSats))
        }
        return known
    }
}
