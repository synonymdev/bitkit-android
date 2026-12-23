package to.bitkit.models

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.putJsonObject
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
        private const val USDT_CONTACTS = "usdtContacts"
        private const val RECEIPTS = "receipts"
        private const val SENT_REQUESTS = "sentRequests"

        /** The parts that hold something, with the requests [identity] sent by their IDs. */
        fun of(
            usdtContacts: Map<String, Map<String, String>>,
            receipts: List<String>,
            sentRequests: Map<String, JsonElement>,
            identity: ByteArray?,
        ) = PaykitWalletBackup(
            buildJsonObject {
                if (usdtContacts.isNotEmpty()) {
                    putJsonObject(USDT_CONTACTS) {
                        usdtContacts.forEach { (key, contacts) ->
                            put(key, JsonObject(contacts.mapValues { JsonPrimitive(it.value) }))
                        }
                    }
                }
                if (receipts.isNotEmpty()) put(RECEIPTS, JsonArray(receipts.map { JsonPrimitive(it) }))
                if (identity != null && sentRequests.isNotEmpty()) {
                    putJsonObject(SENT_REQUESTS) { put(identity.toHex(), JsonObject(sentRequests)) }
                }
            }
        )
    }

    val isEmpty: Boolean get() = parts.isEmpty()

    // This wallet's signer ID for each identity it opened, by the identity's public key, both in lowercase hex.
    private val signerIds: JsonObject? get() = parts[SIGNER_IDS] as? JsonObject

    /**
     * The public key of the contact each USDT transfer went to or came from, by the identity's public key in lowercase
     * hex and the transfer ID.
     */
    val usdtContacts: Map<String, Map<String, String>>
        get() = (parts[USDT_CONTACTS] as? JsonObject).orEmpty().mapValues { (_, contacts) ->
            (contacts as? JsonObject).orEmpty()
                .mapNotNull { (transfer, contact) -> contact.text?.let { transfer to it } }.toMap()
        }

    /** The received payments whose receipt was sent, by payment hash, transaction ID or USDT transfer ID. */
    val receipts: List<String> get() = (parts[RECEIPTS] as? JsonArray).orEmpty().mapNotNull { it.text }

    /** The requests [identity] sent, by their IDs. */
    fun sentRequests(identity: ByteArray): Map<String, JsonElement> =
        ((parts[SENT_REQUESTS] as? JsonObject)?.get(identity.toHex()) as? JsonObject).orEmpty()

    /** Which signer of [identity] this wallet is, null when nothing tells. A restored wallet carries on as it. */
    fun signerId(identity: ByteArray): ByteArray? {
        val saved = signerIds?.get(identity.toHex())
        val id = (saved as? JsonObject)?.get(ID) ?: saved
        return id?.text?.let { runCatching { it.fromHex() }.getOrNull() }
    }

    /** Whether [other] has the same signer ID for every identity. */
    fun hasSignerIdsOf(other: PaykitWalletBackup) = signerIds.orEmpty() == other.signerIds.orEmpty()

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
     * Adds what [other] has and this lacks; what is here already stays. Signer IDs are compared identity by identity,
     * and the one saved later stays. USDT contacts and sent requests are added entry by entry and field by field, and
     * a part this version doesn't know as a whole.
     */
    operator fun plus(other: PaykitWalletBackup): PaykitWalletBackup {
        val added = other.parts.filterValues { it !is JsonNull }.mapValues { (name, theirs) ->
            val own = parts[name] ?: JsonNull
            when {
                name == SIGNER_IDS && own is JsonObject && theirs is JsonObject -> own.withLater(theirs)
                name == RECEIPTS && own is JsonArray && theirs is JsonArray -> JsonArray(own + (theirs - own.toSet()))
                name == USDT_CONTACTS || name == SENT_REQUESTS -> own.withMissing(theirs)
                own is JsonNull -> theirs
                else -> own
            }
        }
        return PaykitWalletBackup(JsonObject(parts + added))
    }

    private fun JsonObject.withLater(other: JsonObject) =
        JsonObject(this + other.filter { (key, value) -> value.savedAt() > this[key].savedAt() })

    private fun JsonElement.withMissing(other: JsonElement): JsonElement = when {
        this is JsonNull -> other
        this is JsonObject && other is JsonObject ->
            JsonObject(this + other.mapValues { (key, theirs) -> this[key]?.withMissing(theirs) ?: theirs })
        else -> this
    }

    private val JsonElement.text: String? get() = (this as? JsonPrimitive)?.contentOrNull

    // In Unix milliseconds; 0 for one saved without its time.
    private fun JsonElement?.savedAt(): Long = when (this) {
        null, JsonNull -> -1
        is JsonObject -> (this[SAVED_AT] as? JsonPrimitive)?.longOrNull ?: 0
        else -> 0
    }
}
