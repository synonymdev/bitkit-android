package to.bitkit.models

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import to.bitkit.ext.fromHex
import to.bitkit.ext.nowMs
import to.bitkit.ext.toHex
import kotlin.time.Clock

/**
 * The wallet backup's `paykitWallet`: what a restored wallet needs to carry on with Paykit where it left off. Any part
 * may be missing, and one this version doesn't know is written back as it was read. Shared with bitkit-ios, which
 * spells the parts the same way.
 */
@JvmInline
@Serializable
value class PaykitWalletBackup(private val parts: JsonObject = JsonObject(emptyMap())) {
    companion object {
        private const val SIGNER_IDS = "signerIds"
        private const val ID = "id"
        private const val SAVED_AT = "at"
    }

    val isEmpty: Boolean get() = parts.isEmpty()

    // This wallet's signer ID for each identity it opened, by the identity's public key, both in lowercase hex.
    private val signerIds: JsonObject? get() = parts[SIGNER_IDS] as? JsonObject

    /** Which signer of [identity] this wallet is, null when nothing tells. A restored wallet carries on as it. */
    fun signerId(identity: ByteArray): ByteArray? {
        val saved = signerIds?.get(identity.toHex())
        val id = (saved as? JsonObject)?.get(ID) ?: saved
        return (id as? JsonPrimitive)?.contentOrNull?.let { runCatching { it.fromHex() }.getOrNull() }
    }

    /** Saves a new signer ID with the time, by which a merge tells which of two phones signs now. */
    fun withSignerId(
        identity: ByteArray,
        signerId: ByteArray,
        nowMs: Long = Clock.System.nowMs(),
    ): PaykitWalletBackup {
        if (signerId.contentEquals(signerId(identity))) return this
        val key = identity.toHex()
        val saved = signerIds.orEmpty()
        // Later than the one it replaces, also when that one came from a phone whose clock is ahead.
        val savedAt = maxOf(nowMs, saved[key].savedAt() + 1)
        val entry = JsonObject(mapOf(ID to JsonPrimitive(signerId.toHex()), SAVED_AT to JsonPrimitive(savedAt)))
        return PaykitWalletBackup(JsonObject(parts + (SIGNER_IDS to JsonObject(saved + (key to entry)))))
    }

    /**
     * Adds the parts of [other] missing here; what is here already stays. Signer IDs are compared identity by
     * identity, and the one saved later stays.
     */
    operator fun plus(other: PaykitWalletBackup): PaykitWalletBackup {
        val added = other.parts.filterValues { it !is JsonNull }.mapValues { (name, theirs) ->
            val own = parts[name] ?: JsonNull
            when {
                name == SIGNER_IDS && own is JsonObject && theirs is JsonObject -> own.withLater(theirs)
                own is JsonNull -> theirs
                else -> own
            }
        }
        return PaykitWalletBackup(JsonObject(parts + added))
    }

    private fun JsonObject.withLater(other: JsonObject) =
        JsonObject(this + other.filter { (key, value) -> value.savedAt() > this[key].savedAt() })

    // In Unix milliseconds; 0 for one saved without its time.
    private fun JsonElement?.savedAt(): Long = when (this) {
        null, JsonNull -> -1
        is JsonObject -> (this[SAVED_AT] as? JsonPrimitive)?.longOrNull ?: 0
        else -> 0
    }
}
