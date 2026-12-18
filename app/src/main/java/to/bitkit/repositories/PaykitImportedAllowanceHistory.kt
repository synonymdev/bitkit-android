package to.bitkit.repositories

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import to.bitkit.data.keychain.Keychain
import to.bitkit.models.PaykitAllowanceStateBackup
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.models.safe
import to.bitkit.utils.Logger

/**
 * The allowance history another device's wallet backup carries for each identity: groups, journal and automatic payment
 * totals this device has none of. It is kept apart from this device's allowance state, so nothing here is ever paid,
 * recovered or merged as this device's own, and fills only the backup copy this device writes. Without it, a write that
 * skips the merge for a copy already seen would upload this device's empty lists over the other device's history.
 */
class PaykitImportedAllowanceHistory(private val keychain: Keychain) {
    companion object {
        private const val TAG = "PaykitImportedAllowanceHistory"
        private val KEY = Keychain.Key.PAYKIT_IMPORTED_ALLOWANCE_HISTORY.name
        private val json = Json { ignoreUnknownKeys = true }
        private const val GROUPS = "groups"
        private const val JOURNAL = "journal"
        private const val PAID_IDS = "autoPaidRequestIds"
        private const val PAID_SATS = "autoPaidSatsByAllowance"
        private val LISTS = listOf(GROUPS, JOURNAL)

        /** The automatic payment totals and the request ids they count, always taken and written together. */
        private val TOTALS = listOf(PAID_IDS, PAID_SATS)

        /** The fields an allowance state needs to be read back on iOS, for an identity only the other device has. */
        private val NEW_ENTRY = listOf(
            GROUPS,
            JOURNAL,
            "presentedProposalIds",
            "unannouncedOfferIds",
            "notifiedRequestIds",
        ).associateWith { JsonArray(emptyList()) }
    }

    /**
     * Saves, for each field this device's own entry [own] lacks, the merged value when the merge returned one; an empty
     * one keeps the saved value, as an older app uploads empty lists. The totals then count each successful automatic
     * payment of the saved journal not counted yet, as an iOS copy carries a journal without totals. Throws when the
     * history can't be saved, so the merge fails rather than the next write dropping it.
     */
    suspend fun refresh(own: Map<String, JsonElement>, merged: Map<String, JsonElement>) {
        val saved = load()
        val updated = saved.toMutableMap()
        merged.forEach { (identity, theirs) ->
            val mine = own[identity] as? JsonObject
            val entry = (saved[identity] as? JsonObject).orEmpty().toMutableMap()
            LISTS.filter { mine?.get(it).isEmpty() }.forEach { field ->
                (theirs as? JsonObject)?.get(field)?.takeUnless { it.isEmpty() }?.let { entry[field] = it }
            }
            val ownsTotals = mine.hasTotals()
            if (!ownsTotals && (theirs as? JsonObject).hasTotals()) {
                TOTALS.forEach { field ->
                    (theirs as JsonObject)[field]?.let { entry[field] = it } ?: entry.remove(field)
                }
            }
            val reconciled = if (ownsTotals) entry - TOTALS.toSet() else entry.withJournalTotals()
            if (reconciled.isNotEmpty()) updated[identity] = JsonObject(reconciled)
        }
        if (updated != saved) keychain.upsertString(KEY, json.encodeToString(JsonObject(updated)))
    }

    /**
     * [walletBytes], a wallet backup this device is about to write, with each allowance field this device's own copy
     * [ownBytes] has empty set from the saved history, which holds the newest of what the merges brought, reconciled
     * totals included. Throws when the history can't be read, so the write never drops it.
     */
    fun fillGaps(walletBytes: ByteArray, ownBytes: ByteArray, paymentStateField: String): ByteArray {
        val saved = load()
        if (saved.isEmpty()) return walletBytes
        val wallet = json.parseToJsonElement(String(walletBytes)) as? JsonObject ?: return walletBytes
        val own = (json.parseToJsonElement(String(ownBytes)) as? JsonObject)?.allowances(paymentStateField).orEmpty()
        val payments = wallet[paymentStateField] as? JsonObject ?: JsonObject(emptyMap())
        val allowances = (payments["allowances"] as? JsonObject).orEmpty().toMutableMap()
        saved.forEach { (identity, history) ->
            val mine = own[identity] as? JsonObject
            val entry = ((allowances[identity] as? JsonObject) ?: NEW_ENTRY).toMutableMap()
            val saved = (history as? JsonObject).orEmpty()
            LISTS.filter { mine?.get(it).isEmpty() }.forEach { field -> saved[field]?.let { entry[field] = it } }
            if (!mine.hasTotals() && saved.hasTotals()) {
                TOTALS.forEach { field -> saved[field]?.let { entry[field] = it } }
            }
            allowances[identity] = JsonObject(entry)
        }
        val filled = JsonObject(payments + ("allowances" to JsonObject(allowances)))
        return JsonObject(wallet + (paymentStateField to filled)).toString().toByteArray()
    }

    private fun load(): Map<String, JsonElement> {
        val value = keychain.loadString(KEY) ?: return emptyMap()
        return runCatching { json.parseToJsonElement(value) as? JsonObject }
            .onFailure { Logger.warn("Failed to read imported allowance history, starting over", it, context = TAG) }
            .getOrNull() ?: emptyMap()
    }

    private fun JsonObject.allowances(paymentStateField: String): JsonObject? =
        (this[paymentStateField] as? JsonObject)?.get("allowances") as? JsonObject

    private fun Map<String, JsonElement>.withJournalTotals(): Map<String, JsonElement> {
        val journal = this[JOURNAL]?.decodeOrNull<List<JsonElement>>().orEmpty()
            .mapNotNull { it.decodeOrNull<PaykitAllowanceStateBackup.JournalEntry>() }
        // Totals this build can't read, or kept without their request ids, stay as they are rather than counted twice.
        val counted = this[PAID_IDS].decodeOrEmpty<Set<PaykitPaymentRequestId>>(emptySet())
            ?.toMutableSet() ?: return this
        val totals = this[PAID_SATS].decodeOrEmpty<Map<String, ULong>>(emptyMap())
            ?.toMutableMap() ?: return this
        if (counted.isEmpty() && totals.isNotEmpty()) return this
        val countedKeys = counted.mapTo(mutableSetOf()) { it.normalized() }
        val uncounted = journal.filter {
            it.isAutomatic &&
                it.stage.equals("succeeded", ignoreCase = true) &&
                it.requestId.normalized() !in countedKeys
        }
        if (uncounted.isEmpty()) return this
        uncounted.forEach {
            if (!countedKeys.add(it.requestId.normalized())) return@forEach
            counted.add(it.requestId)
            val key = PaykitAllowance.key(it.requestId.counterparty, it.allowanceId)
            totals[key] = (totals[key] ?: 0uL).safe() + it.amountSats.safe()
        }
        return this + mapOf(
            PAID_IDS to json.encodeToJsonElement(counted),
            PAID_SATS to json.encodeToJsonElement(totals),
        )
    }

    private fun PaykitPaymentRequestId.normalized() =
        copy(counterparty = PubkyPublicKeyFormat.normalized(counterparty) ?: counterparty)

    private inline fun <reified T> JsonElement?.decodeOrEmpty(empty: T): T? =
        if (isEmpty()) empty else this?.decodeOrNull<T>()

    private inline fun <reified T> JsonElement.decodeOrNull(): T? =
        runCatching { json.decodeFromJsonElement<T>(this) }.getOrNull()

    private fun JsonElement?.isEmpty(): Boolean = when (this) {
        null, JsonNull -> true
        is JsonArray -> isEmpty()
        is JsonObject -> isEmpty()
        else -> false
    }

    private fun JsonObject?.hasTotals(): Boolean = TOTALS.any { !this?.get(it).isEmpty() }

    private fun JsonObject?.orEmpty(): JsonObject = this ?: JsonObject(emptyMap())
}
