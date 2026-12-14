package to.bitkit.wear.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringSetPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import to.bitkit.wearlink.OpenSend
import javax.inject.Inject
import javax.inject.Singleton

/**
 * A send this watch handed to Spark under the idempotency [key], whose outcome it has not learned. [sparkPayee] is
 * set for a transfer to a Spark address: the Spark identity public key the address encodes, in hex, which is the
 * same for every spelling of a wallet's address. [expiresAtSecs] and [paymentHash] are set for an invoice: its expiry
 * in epoch seconds and its payment hash in hex.
 */
data class UncertainSend(
    val key: String,
    val sparkPayee: String? = null,
    val expiresAtSecs: ULong? = null,
    val paymentHash: String? = null,
)

/**
 * A payment this watch told the wearer was pending or of unknown outcome, under the [id] Spark lists it by, which is
 * the idempotency key it went out under. [quickPayDay] and [quickPayCents] are what QuickPay counted for it against
 * that day's limit, when it went out under QuickPay. [outcome] is set once Spark showed how it ended, and the send
 * stays remembered with it until the wearer was shown.
 */
data class WatchedSend(
    val id: String,
    val quickPayDay: String? = null,
    val quickPayCents: Long = 0,
    val outcome: WatchedOutcome? = null,
)

/** How a watched payment ended: sent ([isSent]) or failed, with the amount Spark lists for it. */
data class WatchedOutcome(
    val isSent: Boolean,
    val amountSats: ULong,
)

/**
 * The sends this watch handed to Spark and has not seen the end of. Each is noted before it goes out and dropped once
 * Spark shows its payment or refuses it unsent, so a send that is still here may have paid: the app was closed during
 * it, or it failed without a trace. A retry then goes out under the same key, which Spark pays once.
 */
interface UncertainSendStore {
    /** Notes [send] before it goes out. Returns whether its key was noted already, by an earlier attempt. */
    suspend fun begin(send: UncertainSend): Boolean

    /** Drops the send under [key], whose outcome is known. */
    suspend fun settle(key: String)

    /** The noted sends as they change, for the paired phone, which does not pay what the watch may be paying. */
    val open: Flow<List<OpenSend>>

    /**
     * The keys of the noted transfers to the wallet with the identity key [sparkPayee], in either case, the newest
     * first. More than one is noted only when an earlier one could not be dropped.
     */
    suspend fun transferKeys(sparkPayee: String): List<String>

    /**
     * Remembers [send], whose outcome the wearer was not told, so they are told once Spark lists it. A send already
     * remembered under the same id is replaced.
     */
    suspend fun watch(send: WatchedSend)

    /** The remembered sends whose outcome the wearer was not told yet, the newest first. */
    suspend fun watched(): List<WatchedSend>

    /**
     * Notes that the send with [id] ended in [outcome], which the wearer is still to be shown. Returns whether it was
     * remembered with no outcome yet, so one payment's end is acted on once.
     */
    suspend fun resolve(id: String, outcome: WatchedOutcome): Boolean

    /** Forgets the send with [id], whose outcome was shown. Returns whether it was remembered. */
    suspend fun unwatch(id: String): Boolean
}

/**
 * [UncertainSendStore] in the watch's settings file, so the wallet's wipe clears it with the settings. An invoice's
 * send is dropped a day after the invoice expired, and at most [MAX_SENDS] are kept: the newest ones. Of the sends
 * whose outcome the wearer waits to be told, the newest [MAX_WATCHED] are kept, each for [WATCHED_KEPT_SECS], also
 * across the time between Spark showing the outcome and the wearer being shown it.
 */
@Singleton
class SettingsUncertainSendStore internal constructor(
    private val dataStore: DataStore<Preferences>,
    private val nowSecs: () -> ULong,
) : UncertainSendStore {
    companion object {
        const val MAX_SENDS = 100

        /** How long after its invoice expired a send is still kept, in seconds. */
        const val EXPIRED_KEPT_SECS = 86_400uL

        /** How many sends whose outcome the wearer was not told are remembered. */
        const val MAX_WATCHED = 20

        /** How long a send whose outcome the wearer was not told is remembered, in seconds: 30 days. */
        const val WATCHED_KEPT_SECS = 2_592_000uL
        private const val SEPARATOR = '|'
        private const val FIELDS = 5

        /** Notes written before the payment hash was kept have one field less. */
        private const val OLD_FIELDS = 4
        private const val WATCHED_FIELDS = 6
        private const val SENT = "sent"
        private const val FAILED = "failed"
        private const val MILLIS_PER_SEC = 1_000L
    }

    @Inject
    constructor(dataStore: DataStore<Preferences>) :
        this(dataStore, { (System.currentTimeMillis() / MILLIS_PER_SEC).toULong() })

    private val key = stringSetPreferencesKey("uncertain_sends")
    private val watchedKey = stringSetPreferencesKey("watched_sends")

    override suspend fun begin(send: UncertainSend): Boolean {
        val now = nowSecs()
        var wasNoted = false
        dataStore.edit { prefs ->
            val sends = decode(prefs[key])
            wasNoted = sends.any { it.send.key == send.key }
            if (wasNoted) return@edit
            prefs[key] = sends
                .filter { it.send.expiresAtSecs?.let { expiresAt -> expiresAt + EXPIRED_KEPT_SECS > now } != false }
                .plus(Entry(send.copy(sparkPayee = send.sparkPayee?.lowercase()), now))
                .sortedByDescending { it.startedAtSecs }
                .take(MAX_SENDS)
                .mapTo(HashSet()) { it.encode() }
        }
        return wasNoted
    }

    override val open: Flow<List<OpenSend>> = dataStore.data.map { prefs ->
        decode(prefs[key]).map {
            OpenSend(
                key = it.send.key,
                paymentHash = it.send.paymentHash,
                sparkPayee = it.send.sparkPayee,
                expiresAtSecs = it.send.expiresAtSecs?.toLong(),
                startedAtSecs = it.startedAtSecs.toLong(),
            )
        }.sortedByDescending { it.startedAtSecs }
    }.distinctUntilChanged()

    override suspend fun settle(key: String) {
        dataStore.edit { prefs ->
            val sends = decode(prefs[this.key])
            if (sends.none { it.send.key == key }) return@edit
            prefs[this.key] = sends.filter { it.send.key != key }.mapTo(HashSet()) { it.encode() }
        }
    }

    override suspend fun transferKeys(sparkPayee: String): List<String> {
        val payee = sparkPayee.lowercase()
        return decode(dataStore.data.first()[key])
            .filter { it.send.sparkPayee == payee }
            .sortedByDescending { it.startedAtSecs }
            .map { it.send.key }
    }

    override suspend fun watch(send: WatchedSend) {
        val now = nowSecs()
        dataStore.edit { prefs ->
            prefs[watchedKey] = decodeWatched(prefs[watchedKey], now)
                .filter { it.send.id != send.id }
                .plus(WatchedEntry(send, now))
                .sortedByDescending { it.startedAtSecs }
                .take(MAX_WATCHED)
                .mapTo(HashSet()) { it.encode() }
        }
    }

    override suspend fun watched(): List<WatchedSend> =
        decodeWatched(dataStore.data.first()[watchedKey], nowSecs())
            .sortedByDescending { it.startedAtSecs }
            .map { it.send }

    override suspend fun resolve(id: String, outcome: WatchedOutcome): Boolean {
        val now = nowSecs()
        var wasUnresolved = false
        dataStore.edit { prefs ->
            val entries = decodeWatched(prefs[watchedKey], now)
            val entry = entries.firstOrNull { it.send.id == id && it.send.outcome == null } ?: return@edit
            wasUnresolved = true
            prefs[watchedKey] = entries
                .filter { it.send.id != id }
                .plus(WatchedEntry(entry.send.copy(outcome = outcome), entry.startedAtSecs))
                .mapTo(HashSet()) { it.encode() }
        }
        return wasUnresolved
    }

    override suspend fun unwatch(id: String): Boolean {
        var wasWatched = false
        dataStore.edit { prefs ->
            val entries = prefs[watchedKey].orEmpty()
            val kept = entries.filterTo(HashSet()) { it.substringBefore(SEPARATOR) != id }
            wasWatched = kept.size != entries.size
            if (wasWatched) prefs[watchedKey] = kept
        }
        return wasWatched
    }

    private class WatchedEntry(val send: WatchedSend, val startedAtSecs: ULong) {
        fun encode(): String = listOf(
            send.id,
            send.quickPayDay.orEmpty(),
            send.quickPayCents.toString(),
            startedAtSecs.toString(),
            send.outcome?.let { if (it.isSent) SENT else FAILED }.orEmpty(),
            send.outcome?.amountSats?.toString().orEmpty(),
        ).joinToString(SEPARATOR.toString())
    }

    private fun decodeWatched(entries: Set<String>?, nowSecs: ULong): List<WatchedEntry> =
        entries.orEmpty().mapNotNull { entry ->
            val fields = entry.split(SEPARATOR).takeIf { it.size == WATCHED_FIELDS } ?: return@mapNotNull null
            val startedAt = fields[3].toULongOrNull() ?: return@mapNotNull null
            if (startedAt + WATCHED_KEPT_SECS <= nowSecs) return@mapNotNull null
            val day = fields[1].takeIf { it.isNotEmpty() }
            val cents = fields[2].toLongOrNull()?.takeIf { day != null } ?: 0L
            val outcome = when (fields[4]) {
                "" -> null
                SENT, FAILED -> WatchedOutcome(fields[4] == SENT, fields[5].toULongOrNull() ?: return@mapNotNull null)
                else -> return@mapNotNull null
            }
            WatchedEntry(WatchedSend(fields[0], day, cents, outcome), startedAt)
        }

    private class Entry(val send: UncertainSend, val startedAtSecs: ULong) {
        fun encode(): String = listOf(
            send.key,
            send.sparkPayee.orEmpty(),
            send.expiresAtSecs?.toString().orEmpty(),
            startedAtSecs.toString(),
            send.paymentHash.orEmpty(),
        ).joinToString(SEPARATOR.toString())
    }

    private fun decode(entries: Set<String>?): List<Entry> = entries.orEmpty().mapNotNull { entry ->
        val fields = entry.split(SEPARATOR).takeIf { it.size == FIELDS || it.size == OLD_FIELDS }
            ?: return@mapNotNull null
        val startedAt = fields[3].toULongOrNull() ?: return@mapNotNull null
        val send = UncertainSend(
            key = fields[0],
            sparkPayee = fields[1].takeIf { it.isNotEmpty() },
            expiresAtSecs = fields[2].toULongOrNull(),
            paymentHash = fields.getOrNull(4)?.takeIf { it.isNotEmpty() },
        )
        Entry(send, startedAt)
    }
}
