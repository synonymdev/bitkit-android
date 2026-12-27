package to.bitkit.models

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.longOrNull
import to.bitkit.ext.fromHex
import to.bitkit.ext.toHex

/**
 * One identity's Paykit store as Paykit backed it up, with where in the feed it was by then. [data] is UTF-8 text that
 * is never read or changed here. It holds the app's keys, so neither it nor an error from reading it is ever logged.
 */
class PaykitStoreCopy(
    val appId: ByteArray,
    val generation: ULong,
    val sequence: ULong,
    val data: ByteArray,
)

/**
 * The backups of Paykit's store, one for each identity that was open on this wallet. They have an entry of their own
 * in the encrypted remote backup, apart from the wallet backup. bitkit-ios reads and writes the same JSON.
 *
 * Version 1, which only test builds wrote, held each store as Base64. That is given as it stands, so Paykit refuses it
 * as it does what an earlier Paykit backed up.
 */
class PaykitStoreBackup private constructor(
    /** Whether a later version of Bitkit wrote it in a form this one doesn't know, so it is never replaced here. */
    val isFromLaterVersion: Boolean,
    private val version: Int,
    // As they were stored, so another identity's is written back unchanged.
    private val stores: Map<String, JsonElement>,
) {
    companion object {
        /** The key of the entry in the remote backup. */
        const val KEY = "paykit_store"

        private const val VERSION = 2
        private const val APP_ID_BYTES = 16

        // UTF-16 surrogates, which stand for a character only in pairs.
        private val HALF_CHARACTERS = 0xD800..0xDFFF

        /** What [stored] holds: nothing when there is none or it makes no sense. */
        fun decode(stored: ByteArray?): PaykitStoreBackup {
            val root = stored?.let { nullIfMalformed { Json.parseToJsonElement(it.toText()) } } as? JsonObject
            // Read first, as a later version may keep its stores in another form.
            val version = (root?.get("version") as? JsonPrimitive)?.longOrNull
            val known = version?.takeIf { it in 1..VERSION }?.toInt()
            // Nobody can use a store that isn't all text, and with it nothing could be written any more.
            val stores = (root?.get("stores") as? JsonObject)?.takeIf { known != null }
                ?.filter { (identity, stored) -> isText(identity) && isText(stored) }
            return PaykitStoreBackup(version != null && version > VERSION, known ?: VERSION, stores.orEmpty())
        }

        private fun isText(stored: JsonElement): Boolean = when (stored) {
            is JsonObject -> stored.all { (key, value) -> isText(key) && isText(value) }
            is JsonArray -> stored.all(::isText)
            is JsonPrimitive -> isText(stored.content)
        }

        private fun isText(string: String): Boolean = string.codePoints().noneMatch { it in HALF_CHARACTERS }

        // Only what malformed input throws tells that there is nothing to read. After any other failure, as a lack of
        // memory, the backup can still be a good one.
        private inline fun <T> nullIfMalformed(read: () -> T): T? = runCatching(read).getOrElse {
            if (it !is IllegalArgumentException && it !is CharacterCodingException) throw it
            null
        }

        // What isn't UTF-8 fails, as it would come back changed otherwise.
        private fun ByteArray.toText() = decodeToString(throwOnInvalidSequence = true)

        private fun String.toBytes() = encodeToByteArray(throwOnInvalidSequence = true)
    }

    @Serializable
    private class Stored(val version: Int, val createdAt: Long, val stores: Map<String, JsonElement>)

    @Serializable
    private class Entry(val appId: String, val generation: ULong, val sequence: ULong, val data: String)

    /** The copy of [identity]'s store, or null when there is none that makes sense. */
    fun copyOf(identity: ByteArray): PaykitStoreCopy? {
        val stored = stores[identity.toHex()] ?: return null
        return nullIfMalformed {
            val entry = Json.decodeFromJsonElement<Entry>(stored)
            PaykitStoreCopy(entry.appId.fromHex(), entry.generation, entry.sequence, entry.data.toBytes())
        }?.takeIf { it.appId.size == APP_ID_BYTES }
    }

    /** Whether the stored copy of [identity]'s store is of the same app as [copy], from later in its feed. */
    fun isAheadOf(identity: ByteArray, copy: PaykitStoreCopy): Boolean {
        val stored = copyOf(identity)?.takeIf { it.appId.contentEquals(copy.appId) } ?: return false
        return compareValuesBy(stored, copy, { it.generation }, { it.sequence }) > 0
    }

    /** This, or an empty one in the place of an earlier version's, which an upload replaces as a whole. */
    fun current(): PaykitStoreBackup =
        if (version == VERSION) this else PaykitStoreBackup(isFromLaterVersion, VERSION, emptyMap())

    /** This with [copy] as [identity]'s, and the other identities' as they were. Fails for one that isn't text. */
    fun with(identity: ByteArray, copy: PaykitStoreCopy): PaykitStoreBackup {
        val entry = Entry(copy.appId.toHex(), copy.generation, copy.sequence, copy.data.toText())
        return PaykitStoreBackup(
            isFromLaterVersion,
            version,
            stores + (identity.toHex() to Json.encodeToJsonElement(entry)),
        )
    }

    /**
     * This without [identity]'s copy, or null when it holds none of the app [appId], or one from later in its feed than
     * [generation] and [sequence].
     */
    fun without(identity: ByteArray, appId: ByteArray, generation: ULong, sequence: ULong): PaykitStoreBackup? {
        if (copyOf(identity)?.appId?.contentEquals(appId) != true) return null
        if (isAheadOf(identity, PaykitStoreCopy(appId, generation, sequence, ByteArray(0)))) return null
        return PaykitStoreBackup(isFromLaterVersion, version, stores - identity.toHex())
    }

    /** Fails for anything that isn't text, which would come back changed. */
    fun encode(createdAtMs: Long): ByteArray = Json.encodeToString(Stored(version, createdAtMs, stores)).toBytes()
}
