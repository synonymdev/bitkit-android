package to.bitkit.wearlink

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.nullable
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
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
 * phone last changed them, by the phone's clock in epoch milliseconds.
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
)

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

/**
 * A removal the phone asked for and the watch has not acknowledged: the phone only ever asks for an erase. A record
 * reads a removal this build does not know, as the `Unpair` of an earlier build, as none, so that the rest of the
 * record and its store are kept, and the watch's wallet is not erased for a request that did not ask for it.
 */
enum class Removal { Erase }

@OptIn(ExperimentalSerializationApi::class)
private object LenientRemovalSerializer : KSerializer<Removal?> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("to.bitkit.wearlink.Removal", PrimitiveKind.STRING).nullable

    override fun serialize(encoder: Encoder, value: Removal?) {
        if (value == null) encoder.encodeNull() else encoder.encodeString(value.name)
    }

    override fun deserialize(decoder: Decoder): Removal? {
        if (!decoder.decodeNotNullMark()) return decoder.decodeNull()
        val name = decoder.decodeString()
        return Removal.entries.firstOrNull { it.name == name }
    }
}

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
    @Serializable(with = LenientRemovalSerializer::class)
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
