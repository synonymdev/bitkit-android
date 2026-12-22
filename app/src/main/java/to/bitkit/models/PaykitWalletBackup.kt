package to.bitkit.models

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import to.bitkit.ext.fromHex
import to.bitkit.ext.toHex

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
    }

    val isEmpty: Boolean get() = parts.isEmpty()

    // This wallet's signer ID for each identity it opened, by the identity's public key, both in lowercase hex.
    private val signerIds: JsonObject? get() = parts[SIGNER_IDS] as? JsonObject

    /** Which signer of [identity] this wallet is, null when nothing tells. A restored wallet carries on as it. */
    fun signerId(identity: ByteArray): ByteArray? = (signerIds?.get(identity.toHex()) as? JsonPrimitive)
        ?.contentOrNull?.let { runCatching { it.fromHex() }.getOrNull() }

    fun withSignerId(identity: ByteArray, signerId: ByteArray): PaykitWalletBackup =
        withSignerIds(signerIds.orEmpty() + (identity.toHex() to JsonPrimitive(signerId.toHex())))

    /** Adds the parts of [other] missing here, signer IDs identity by identity. What is here already stays. */
    operator fun plus(other: PaykitWalletBackup): PaykitWalletBackup {
        val all = PaykitWalletBackup(parts.plusMissing(other.parts))
        val otherSignerIds = other.signerIds ?: return all
        return all.withSignerIds(all.signerIds?.plusMissing(otherSignerIds) ?: return all)
    }

    private fun withSignerIds(signerIds: Map<String, JsonElement>) =
        PaykitWalletBackup(JsonObject(parts + (SIGNER_IDS to JsonObject(signerIds))))

    private fun JsonObject.plusMissing(other: JsonObject) =
        JsonObject(this + other.filter { (key, value) -> value !is JsonNull && (this[key] ?: JsonNull) is JsonNull })
}
