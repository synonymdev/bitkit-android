package to.bitkit.models

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.longOrNull
import to.bitkit.ext.fromBase64
import to.bitkit.ext.fromHex
import to.bitkit.ext.toBase64
import to.bitkit.ext.toHex

/**
 * One identity's Paykit store as Paykit backed it up, with where in the feed it was by then. [data] holds the app's
 * keys, so neither it nor an error from reading it is ever logged.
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
 */
class PaykitStoreBackup private constructor(
    /** Whether a later version of Bitkit wrote it in a form this one doesn't know, so it is never replaced here. */
    val isFromLaterVersion: Boolean,
    // As they were stored, so another identity's is written back unchanged.
    private val stores: Map<String, JsonElement>,
) {
    companion object {
        /** The key of the entry in the remote backup. */
        const val KEY = "paykit_store"

        private const val VERSION = 1
        private const val APP_ID_BYTES = 16

        /** What [stored] holds: nothing when there is none or it can't be read. */
        fun decode(stored: ByteArray?): PaykitStoreBackup {
            val root = runCatching { Json.parseToJsonElement(checkNotNull(stored).decodeToString()) }.getOrNull()
                as? JsonObject
            // Read first, as a later version may keep its stores in another form.
            val version = (root?.get("version") as? JsonPrimitive)?.longOrNull
            val isFromLaterVersion = version != null && version > VERSION
            val stores = root?.get("stores") as? JsonObject
            return PaykitStoreBackup(isFromLaterVersion, stores?.takeUnless { isFromLaterVersion }.orEmpty())
        }
    }

    @Serializable
    private class Stored(val version: Int, val createdAt: Long, val stores: Map<String, JsonElement>)

    @Serializable
    private class Entry(val appId: String, val generation: ULong, val sequence: ULong, val data: String)

    /** The copy of [identity]'s store, or null when there is none this version can read. */
    fun copyOf(identity: ByteArray): PaykitStoreCopy? {
        val stored = stores[identity.toHex()] ?: return null
        return runCatching {
            val entry = Json.decodeFromJsonElement<Entry>(stored)
            PaykitStoreCopy(entry.appId.fromHex(), entry.generation, entry.sequence, entry.data.fromBase64())
        }.getOrNull()?.takeIf { it.appId.size == APP_ID_BYTES }
    }

    /** Whether the stored copy of [identity]'s store is of the same app as [copy], from later in its feed. */
    fun isAheadOf(identity: ByteArray, copy: PaykitStoreCopy): Boolean {
        val stored = copyOf(identity)?.takeIf { it.appId.contentEquals(copy.appId) } ?: return false
        return compareValuesBy(stored, copy, { it.generation }, { it.sequence }) > 0
    }

    /** This with [copy] as [identity]'s, and the other identities' as they were. */
    fun with(identity: ByteArray, copy: PaykitStoreCopy): PaykitStoreBackup {
        val entry = Entry(copy.appId.toHex(), copy.generation, copy.sequence, copy.data.toBase64())
        return PaykitStoreBackup(isFromLaterVersion, stores + (identity.toHex() to Json.encodeToJsonElement(entry)))
    }

    /**
     * This without [identity]'s copy, or null when it holds none of the app [appId], or one from later in its feed than
     * [generation] and [sequence].
     */
    fun without(identity: ByteArray, appId: ByteArray, generation: ULong, sequence: ULong): PaykitStoreBackup? {
        if (copyOf(identity)?.appId?.contentEquals(appId) != true) return null
        if (isAheadOf(identity, PaykitStoreCopy(appId, generation, sequence, ByteArray(0)))) return null
        return PaykitStoreBackup(isFromLaterVersion, stores - identity.toHex())
    }

    fun encode(createdAtMs: Long): ByteArray =
        Json.encodeToString(Stored(VERSION, createdAtMs, stores)).encodeToByteArray()
}
