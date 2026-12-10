package to.bitkit.wearlink

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** The state documents of a pairing. Each has one writer and is a full snapshot, so applying one twice is harmless. */
internal val linkJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

/** Phone to watch: whether the pairing stands. [Revoked] and [Erase] are final for the pairing. */
@Serializable
data class ControlDoc(val state: State) {
    enum class State {
        Paired,

        /** The phone removed the watch; the watch forgets the phone and keeps its wallet. */
        Revoked,

        /** The phone removed the watch and asks it to delete its wallet. */
        Erase,
    }
}

/**
 * Phone to watch: the phone's settings the watch adopts, as the phone's settings backup names them, and when the
 * phone last changed them, by the phone's clock in epoch milliseconds. The three `watch…` values are the watch's own
 * QuickPay limits, set on the phone; a phone that predates them sends none, and their defaults leave QuickPay off on
 * the watch.
 */
@Serializable
data class SettingsDoc(
    val primaryDisplay: String? = null,
    val displayUnit: String? = null,
    val selectedCurrency: String? = null,
    val isQuickPayEnabled: Boolean = false,
    val quickPayAmount: Int = 0,
    val quickPayDailyLimitMultiplier: Int = 0,
    val changedAtMs: Long = 0,
    val isWatchQuickPayEnabled: Boolean = false,
    val watchQuickPayAmount: Int = 0,
    val watchQuickPayDailyLimitMultiplier: Int = 0,
)

/**
 * Phone to watch, a one-shot message: a payment request the phone's user handed to the watch, [input] as the phone
 * read it, to be reviewed and held to pay there, never paid under QuickPay. [id] is random per request and names it
 * in the answer and in the link that brings the watch app up.
 */
@Serializable
data class PayRequestDoc(val id: String, val input: String) {
    override fun toString(): String = "PayRequestDoc(id=$id)"
}

/** Watch to phone, a one-shot message: what the watch did with the request [id]. Not the payment's outcome. */
@Serializable
data class PayResultDoc(val id: String, val result: PayResult)

enum class PayResult {
    /** Kept for the link that brings the watch app up on the request's review. */
    Received,

    /** A send is under way on the watch, so the request was dropped. */
    Busy,

    /** Not a request the watch takes, one it already took, or one it kept and then could not show. */
    Refused,
}

/** Watch to phone: what the watch has applied, and whether it still holds the pairing. */
@Serializable
data class StatusDoc(
    val state: State,
    /** The counter of the last settings document the watch applied. */
    val settingsCounter: Long = 0,
    val appVersion: String = "",
    val isLockSet: Boolean = false,
) {
    enum class State {
        Paired,

        /** The watch forgot the phone, by the wearer's choice or the phone's. */
        Unpaired,

        /** The watch is deleting its wallet as the phone asked; sent before the keys are gone. */
        Erased,
    }
}

/** A removal the phone asked for and the watch has not acknowledged. */
enum class Removal { Unpair, Erase }

/**
 * One device's note of its pairing. It holds nothing secret: the keys are in the key store, under [pairingId].
 * [settingsSent] is the counter of the phone's last settings document, and [settingsApplied] the last one the watch
 * applied, as the watch reported it (phone) or did it (watch). [settingsChangedAtMs] is the phone's time of the last
 * settings the watch applied from a push.
 */
@Serializable
data class LinkRecord(
    val pairingId: String,
    val peerId: String,
    val peerNodeId: String,
    val peerName: String,
    val pairedAtMs: Long,
    val isSeedTransferred: Boolean = false,
    /** Where the watch's attested key lives, or null when its attestation was not verified. */
    val keyLevel: KeyLevel? = null,
    val isPeerLockSet: Boolean = false,
    val sendCounter: Long = 0,
    val received: Map<String, Long> = emptyMap(),
    val removal: Removal? = null,
    val settingsSent: Long = 0,
    val settingsApplied: Long = 0,
    val settingsChangedAtMs: Long = 0,
    val lastSeenMs: Long = 0,
) {
    val isSettingsUpToDate: Boolean get() = settingsApplied >= settingsSent

    fun encode(): String = linkJson.encodeToString(serializer(), this)

    companion object {
        /** The record [text] holds, or null when it is not one. */
        fun decode(text: String): LinkRecord? =
            runCatching { linkJson.decodeFromString(serializer(), text) }.getOrNull()
    }
}

/** Where a device keeps its one [LinkRecord]. Updates are atomic and stored before they return. */
interface LinkRecordStore {
    val record: Flow<LinkRecord?>

    suspend fun load(): LinkRecord?

    suspend fun update(transform: (LinkRecord?) -> LinkRecord?): LinkRecord?
}

internal class RecordCounters(private val store: LinkRecordStore, private val pairingId: String) : LinkCounters {
    override suspend fun nextSend(): Long {
        val record = store.update { if (it?.pairingId == pairingId) it.copy(sendCounter = it.sendCounter + 1) else it }
        return record?.takeIf { it.pairingId == pairingId }?.sendCounter ?: throw LinkError.NotPaired()
    }

    override suspend fun received(path: String): Long =
        store.load()?.takeIf { it.pairingId == pairingId }?.received?.get(path) ?: 0

    override suspend fun setReceived(path: String, counter: Long) {
        store.update {
            if (it?.pairingId == pairingId) it.copy(received = it.received + (path to counter)) else it
        }
    }
}
