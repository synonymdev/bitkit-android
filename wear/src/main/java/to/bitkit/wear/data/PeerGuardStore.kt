package to.bitkit.wear.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import to.bitkit.wear.link.WatchLinkStore
import to.bitkit.wear.utils.Logger
import to.bitkit.wearlink.InvoicesDoc
import to.bitkit.wearlink.LinkGuards
import to.bitkit.wearlink.OpenSend
import to.bitkit.wearlink.PeerInvoice
import to.bitkit.wearlink.QuickPayDoc
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What the paired phone last told the watch for the shared guards: its own unexpired invoices, which the watch
 * refuses to pay, its QuickPay spend of its day, and its open sends. Kept apart from the watch's own stores, so the
 * phone's many invoices never push the watch's own out of [OwnInvoiceStore]. Only [PhoneStateSink] writes it; the
 * guards read it, and only while a pairing exists, as the phone reads what the watch said. The link bounds what
 * arrives by the watch's clock (`LinkGuards.MAX_EXPIRY_AHEAD_SECS`): an open send holds for minutes, a count for its
 * day, an invoice for a week at most.
 */
interface PeerGuardStore {
    /** Replaces the phone's invoices with [invoices]. */
    suspend fun setInvoices(invoices: List<PeerInvoice>)

    /** Whether [paymentHash], in hex of either case, is an unexpired invoice the phone created. */
    suspend fun containsInvoice(paymentHash: String): Boolean

    suspend fun setQuickPay(quickPay: QuickPayDoc)

    /** The phone's last QuickPay count, or null when none arrived. */
    suspend fun quickPay(): QuickPayDoc?

    /** Whether a pairing exists, so a missing count is one that has not arrived rather than no phone at all. */
    suspend fun isPaired(): Boolean

    /**
     * Replaces the phone's open sends with [sends], each one already known keeping its earlier start. A stored list
     * that cannot be decoded is replaced as if it were empty, so it never blocks the next one.
     */
    suspend fun setSends(sends: List<OpenSend>)

    /** The phone's open sends as it last listed them. */
    suspend fun sends(): List<OpenSend>

    /** Drops the phone's invoices, count and open sends, as when the pairing ends. */
    suspend fun clear()
}

/**
 * [PeerGuardStore] in the watch's settings file, so the wallet's wipe clears it with the settings. At most
 * [InvoicesDoc.MAX_INVOICES] invoices are kept, the ones that expire last, and expired ones are dropped on each write.
 * A full set is about 75 KB of that file, which every settings write then rewrites; a file of its own would need
 * the wipe to clear a second file under the same note, so it stays here while that costs nothing a wearer notices.
 */
@Singleton
class SettingsPeerGuardStore internal constructor(
    private val dataStore: DataStore<Preferences>,
    private val nowSecs: () -> Long,
) : PeerGuardStore {
    companion object {
        private const val TAG = "PeerGuardStore"

        /** Between an invoice's payment hash and its expiry in a stored entry. */
        private const val SEPARATOR = ':'

        /** Milliseconds in a second, for the epoch seconds the phone's documents carry. */
        private const val MILLIS_PER_SEC = 1_000L
        private val json = Json { ignoreUnknownKeys = true }
    }

    @Inject
    constructor(dataStore: DataStore<Preferences>) : this(dataStore, { System.currentTimeMillis() / MILLIS_PER_SEC })

    private val invoicesKey = stringSetPreferencesKey("peer_invoices")
    private val quickPayDayKey = stringPreferencesKey("peer_quickpay_day")
    private val quickPayCentsKey = longPreferencesKey("peer_quickpay_cents")
    private val sendsKey = stringPreferencesKey("peer_sends")

    override suspend fun setInvoices(invoices: List<PeerInvoice>) {
        val now = nowSecs()
        dataStore.edit { prefs ->
            prefs[invoicesKey] = invoices
                .filter { it.expiresAtSecs > now }
                .sortedByDescending { it.expiresAtSecs }
                .take(InvoicesDoc.MAX_INVOICES)
                .mapTo(HashSet()) { "${it.paymentHash.lowercase()}$SEPARATOR${it.expiresAtSecs}" }
        }
    }

    override suspend fun containsInvoice(paymentHash: String): Boolean {
        val hash = paymentHash.lowercase()
        val entry = paired()?.get(invoicesKey).orEmpty().firstOrNull { it.substringBefore(SEPARATOR) == hash }
        val expiresAt = entry?.substringAfter(SEPARATOR, "")?.toLongOrNull() ?: return false
        return expiresAt > nowSecs()
    }

    override suspend fun setQuickPay(quickPay: QuickPayDoc) {
        dataStore.edit { prefs ->
            prefs[quickPayDayKey] = quickPay.dayKey
            prefs[quickPayCentsKey] = quickPay.spentCents
        }
    }

    override suspend fun quickPay(): QuickPayDoc? {
        val prefs = paired() ?: return null
        val day = prefs[quickPayDayKey] ?: return null
        return QuickPayDoc(day, prefs[quickPayCentsKey] ?: return null)
    }

    override suspend fun setSends(sends: List<OpenSend>) {
        dataStore.edit { prefs ->
            val stored = runCatching { prefs.sends() }
                .onFailure { Logger.warn("Failed to decode the stored phone sends, replacing them", it, context = TAG) }
                .getOrDefault(emptyList())
            prefs[sendsKey] = json.encodeToString(LinkGuards.keptStarts(sends, stored))
        }
    }

    override suspend fun sends(): List<OpenSend> = paired()?.sends().orEmpty()

    override suspend fun isPaired(): Boolean = paired() != null

    override suspend fun clear() {
        dataStore.edit {
            it.remove(invoicesKey)
            it.remove(quickPayDayKey)
            it.remove(quickPayCentsKey)
            it.remove(sendsKey)
        }
    }

    private suspend fun paired(): Preferences? =
        dataStore.data.first().takeIf { it.contains(WatchLinkStore.RECORD_KEY) }

    private fun Preferences.sends(): List<OpenSend> =
        this[sendsKey]?.let { json.decodeFromString<List<OpenSend>>(it) }.orEmpty()
}
