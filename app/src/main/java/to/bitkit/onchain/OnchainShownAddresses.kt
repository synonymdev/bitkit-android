package to.bitkit.onchain

import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import to.bitkit.data.CacheStore
import javax.inject.Inject
import javax.inject.Singleton

/** An activity that paid an address. [isSeen]: the user was told about it, or never will be. */
data class OnchainPaidActivity(val txid: String, val sats: ULong, val isSeen: Boolean)

/**
 * What the receive screen told the user about money at an address that the wallet did not list yet.
 *
 * @property sats All that the screen told about [address]. What the wallet announced itself is not in it.
 * @property taken What each payment the wallet listed took off [sats], by txid, 0 for one that was known without the
 * screen. The first answer for a payment stays, so an event that is read again takes nothing twice, and nothing of
 * what the screen told about another payment.
 */
@Serializable
data class OnchainToldReceipt(
    val address: String,
    val sats: ULong = 0uL,
    val taken: Map<String, ULong> = emptyMap(),
) {
    /** What the screen told that no listed payment has taken yet. */
    private val waiting: ULong get() = taken.values.sum().let { if (sats > it) sats - it else 0uL }

    fun known(payment: OnchainPaidActivity): ULong = taken[payment.txid]
        ?: if (payment.isSeen) 0uL else minOf(payment.sats, waiting)

    fun take(payment: OnchainPaidActivity) = copy(taken = taken + (payment.txid to known(payment)))

    /**
     * The receipt after the screen told all that is new of the [atAddress] sats: what no activity in [listed] paid
     * and the screen did not tell. The difference to [sats] is what is new.
     */
    fun tell(atAddress: ULong, listed: List<OnchainPaidActivity>): OnchainToldReceipt {
        val settled = listed.fold(this) { receipt, payment -> receipt.take(payment) }
        val known = listed.sumOf { it.sats } + settled.waiting
        return if (atAddress > known) settled.copy(sats = settled.sats + (atAddress - known)) else this
    }
}

/**
 * @property savedAddress The receive address the app has saved.
 * @property lastShownAddress The one the receive screen showed last.
 */
data class OnchainShown(
    val savedAddress: String = "",
    val lastShownAddress: String = "",
    val told: List<OnchainToldReceipt> = emptyList(),
) {
    /** The addresses whose payments are news also when a full scan finds them. An address told about was shown. */
    val addresses: Set<String>
        get() = (told.map { it.address } + savedAddress + lastShownAddress).filterTo(mutableSetOf()) { it.isNotEmpty() }
}

/**
 * The receive addresses the user may have given to somebody. The app leaves an address as soon as it is paid, so the
 * history of a restored or updated wallet matches none of them.
 */
interface OnchainShownAddresses {
    suspend fun shown(): OnchainShown

    /** Stores the address the receive screen shows. */
    suspend fun setLastShown(address: String)

    /**
     * Stores that the user is told now about the [sats] at [address], and returns the part that is new to them, see
     * [OnchainToldReceipt.tell]. Only for the pump, in its turn: [listed] must not change before this is stored.
     */
    suspend fun tell(address: String, sats: ULong, listed: List<OnchainPaidActivity>): ULong

    /**
     * Takes a payment off what was told, and returns how much of it was told. [paid] has a payment for each address
     * that was told about and that the transaction pays.
     */
    suspend fun takeTold(paid: Map<String, OnchainPaidActivity>): ULong
}

/** [OnchainShownAddresses] in the app's cache, on this phone only. */
@Singleton
class CachedOnchainShownAddresses @Inject constructor(
    private val cacheStore: CacheStore,
) : OnchainShownAddresses {
    override suspend fun shown(): OnchainShown = cacheStore.data.first().let {
        OnchainShown(it.onchainAddress, it.lastShownOnchainAddress, it.toldOnchainReceipts)
    }

    override suspend fun setLastShown(address: String) =
        cacheStore.update { it.copy(lastShownOnchainAddress = address) }

    override suspend fun tell(address: String, sats: ULong, listed: List<OnchainPaidActivity>): ULong {
        var part = 0uL
        cacheStore.update { data ->
            val before = data.toldOnchainReceipts.find { it.address == address } ?: OnchainToldReceipt(address)
            val after = before.tell(sats, listed)
            part = after.sats - before.sats
            if (part == 0uL) return@update data
            val others = data.toldOnchainReceipts.filter { it.address != address }
            data.copy(toldOnchainReceipts = (others + after).takeLast(MAX_RECEIPTS))
        }
        return part
    }

    override suspend fun takeTold(paid: Map<String, OnchainPaidActivity>): ULong {
        var known = 0uL
        cacheStore.update { data ->
            known = data.toldOnchainReceipts.sumOf { told -> paid[told.address]?.let(told::known) ?: 0uL }
            data.copy(
                toldOnchainReceipts = data.toldOnchainReceipts.map { told ->
                    paid[told.address]?.let(told::take) ?: told
                }
            )
        }
        return known
    }

    private companion object {
        /** The app moves on to a new address after each payment, so an older receipt waits for nothing any more. */
        const val MAX_RECEIPTS = 20
    }
}
