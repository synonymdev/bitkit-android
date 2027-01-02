package to.bitkit.models

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import to.bitkit.di.json
import to.bitkit.repositories.OnchainSendAttempt
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** Reads the stores Paykit v0.1 kept on this phone, giving each the shape its wallet backup had. */
object PaykitLegacyRecords {
    private const val USED_LIST_VERSIONS = "consumedPrivatePaymentListVersions"
    private const val USED_LIST_OWNERS = "consumedPrivatePaymentListOwners"
    private val proofKinds = mapOf(
        "Lightning" to "bitcoin-bolt11-preimage",
        "Onchain" to "bitcoin-onchain-txid",
        "Usdt" to "erc20-transfer-eip712",
    )
    private val localProofFields = setOf("hardwareDispatchDenied", "hardwareRefusedForNavigation")
    private val allowanceLists = listOf(
        "groups",
        "journal",
        "presentedProposalIds",
        "notifiedRequestIds",
        "autoPaidRequestIds",
        "automaticSpends",
        "endedAllowanceIds",
    )
    private val isoTimeFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

    fun usdtPayments(stored: JsonObject): PaykitPaymentStateBackup {
        val attempts = stored.records("attempts")
        // The phone kept the amount with its asset, the backup only the atomic value.
        val receipts = stored.records("receipts").map {
            JsonObject(it - "amount" + ("amountAtomic" to it.getValue("amount").jsonObject.getValue("atomic")))
        }
        if (attempts.isEmpty() && receipts.isEmpty()) return PaykitPaymentStateBackup()
        val usdt = JsonObject(mapOf("attempts" to JsonArray(attempts), "receipts" to JsonArray(receipts)))
        return PaykitPaymentStateBackup(usdt = usdt)
    }

    fun paymentProofs(stored: JsonObject) = PaykitPaymentStateBackup(
        pendingProofs = stored.records("proofs").map { proof ->
            val defaults = mapOf(
                "paymentStarted" to JsonPrimitive(false),
                "onchainMatchingTransactionIdsBeforeAttempt" to JsonArray(emptyList()),
            )
            val kind = proofKinds.getValue(proof.getValue("kind").jsonPrimitive.content)
            JsonObject(defaults + proof - localProofFields + ("kind" to JsonPrimitive(kind)))
        },
    )

    fun subscriptions(stored: JsonObject) = PaykitPaymentStateBackup(
        subscriptions = stored["subscriptionStatesByIdentity"].orEmptyObject()
            .mapValues { (_, state) ->
                val lists = listOf("acceptances", "presentedProposalIds")
                JsonObject(lists.associateWith { state.jsonObject[it] ?: JsonArray(emptyList()) })
            }
            .filterValues { state -> state.values.any { it.jsonArray.isNotEmpty() } },
    )

    fun acceptedRequests(stored: JsonObject) = PaykitPaymentStateBackup(
        acceptedOneTimeRequests = stored.takeIf { it.isNotEmpty() },
    )

    fun allowances(stored: JsonObject): PaykitPaymentStateBackup {
        val states = stored["statesByIdentity"].orEmptyObject().mapValues { (_, state) -> allowance(state.jsonObject) }
        return PaykitPaymentStateBackup(allowances = JsonObject(states).takeIf { it.isNotEmpty() })
    }

    fun sentReceipts(stored: JsonObject): PaykitPaymentStateBackup {
        val receipts = stored["identities"].orEmptyObject()
            .mapValues { (_, records) -> records.jsonObject["sentReceiptIds"] ?: JsonArray(emptyList()) }
            .filterValues { it.jsonArray.isNotEmpty() }
        return PaykitPaymentStateBackup(sentReceipts = JsonObject(receipts).takeIf { it.isNotEmpty() })
    }

    /** The private payment lists the phone marked as used, in the fields its SDK backup state had for them. */
    fun usedPaymentLists(stored: JsonObject): String {
        val contacts = stored["contacts"].orEmptyObject()
        fun marks(field: String) = JsonObject(
            contacts.mapValues { (_, cache) -> cache.jsonObject[field] ?: JsonNull }.filterValues { it !is JsonNull },
        )
        return JsonObject(
            mapOf(
                USED_LIST_VERSIONS to marks("consumedPrivatePaymentListVersion"),
                USED_LIST_OWNERS to marks("consumedPrivatePaymentListOwner"),
            ),
        ).toString()
    }

    /**
     * The v0.1 SDK backup [state] with each contact's payment list that [other] marks as used later, or a restored 3.2
     * would pay to a used address again. A state this build can't read stays as it is.
     */
    fun withUsedPaymentLists(state: String, other: String?): String = runCatching {
        val (backup, marks) = listOf(state, other ?: return state).map { json.parseToJsonElement(it).jsonObject }
        val versions = backup[USED_LIST_VERSIONS].orEmptyObject()
        val later = marks[USED_LIST_VERSIONS].orEmptyObject().filter { (contact, version) ->
            versions[contact]?.let { version.jsonPrimitive.long > it.jsonPrimitive.long } != false
        }
        if (later.isEmpty()) return state
        val owners = backup[USED_LIST_OWNERS].orEmptyObject() - later.keys +
            marks[USED_LIST_OWNERS].orEmptyObject().filterKeys { it in later }
        val lists = mapOf(USED_LIST_VERSIONS to JsonObject(versions + later), USED_LIST_OWNERS to JsonObject(owners))
        JsonObject(backup + lists).toString()
    }.getOrDefault(state)

    private fun allowance(state: JsonObject): JsonObject {
        val groups = state.records("groups").map { group ->
            val usdLimits = listOf("perPaymentUsd", "monthlyUsd")
            val limits = group.getValue("limits").jsonObject.mapValues { (name, limit) ->
                if (name in usdLimits) JsonPrimitive(limit.jsonPrimitive.content) else limit
            }
            JsonObject(group.withIsoTime("createdAt") + ("limits" to JsonObject(limits)))
        }
        val journal = state.records("journal").map {
            val stage = it.getValue("stage").jsonPrimitive.content.lowercase()
            JsonObject(it.withIsoTime("createdAt") + ("stage" to JsonPrimitive(stage)))
        }
        val spends = state.records("automaticSpends").map { it.withIsoTime("admittedAt") }
        val empty = allowanceLists.associateWith { JsonArray(emptyList()) } +
            ("autoPaidSatsByAllowance" to JsonObject(emptyMap()))
        val converted = mapOf(
            "groups" to JsonArray(groups),
            "journal" to JsonArray(journal),
            "automaticSpends" to JsonArray(spends),
            "unannouncedOfferIds" to (state["acceptingOfferIds"] ?: JsonArray(emptyList())),
        )
        return JsonObject(empty + (state.withIsoTime("lastTrustedTime") - "acceptingOfferIds") + converted)
    }

    private fun JsonObject.withIsoTime(field: String): JsonObject {
        val millis = this["${field}Millis"]?.takeIf { it !is JsonNull } ?: return JsonObject(this - "${field}Millis")
        val time = isoTimeFormat.format(Instant.ofEpochMilli(millis.jsonPrimitive.long))
        return JsonObject(this - "${field}Millis" + (field to JsonPrimitive(time)))
    }

    private fun JsonObject.records(name: String) = this[name]?.jsonArray.orEmpty().map { it.jsonObject }

    private fun JsonElement?.orEmptyObject() = this?.jsonObject ?: JsonObject(emptyMap())
}

/**
 * This copy with every entry only [other] holds, so nothing either one recorded is lost. An entry both hold stays as
 * this copy has it, but for a payment that got further in the other. The on-chain send guard stays this copy's, as does
 * the proof of [sending], this phone's send still under way, which settles that proof itself.
 */
fun PaykitPaymentStateBackup.mergedWith(
    other: PaykitPaymentStateBackup,
    sending: OnchainSendAttempt? = null,
): PaykitPaymentStateBackup = copy(
    subscriptions = subscriptionRule.merge(JsonObject(subscriptions), JsonObject(other.subscriptions)).jsonObject,
    pendingProofs = proofRule(sending).merge(JsonArray(pendingProofs), JsonArray(other.pendingProofs)).jsonArray,
    usdt = usdtRule.mergeNullable(usdt, other.usdt),
    acceptedOneTimeRequests = idsRule.mergeNullable(acceptedOneTimeRequests, other.acceptedOneTimeRequests),
    allowances = allowanceRule.mergeNullable(allowances, other.allowances),
    sentReceipts = idsRule.mergeNullable(sentReceipts, other.sentReceipts),
)

/** How one part of two copies merges; a part without a rule keeps this copy's value. */
private fun interface MergeRule {
    fun merge(own: JsonElement, other: JsonElement): JsonElement

    fun mergeNullable(own: JsonElement?, other: JsonElement?): JsonElement? = when {
        own == null || own is JsonNull -> other
        other == null || other is JsonNull -> own
        else -> merge(own, other)
    }
}

private fun perKey(rule: MergeRule) = MergeRule { own, other -> mergeFields(own, other) { rule } }

private fun fields(vararg rules: Pair<String, MergeRule>): MergeRule {
    val ruleByField = rules.toMap()
    return MergeRule { own, other -> mergeFields(own, other) { ruleByField[it] } }
}

private fun mergeFields(own: JsonElement, other: JsonElement, rule: (String) -> MergeRule?): JsonElement {
    if (own !is JsonObject || other !is JsonObject) return own
    val keepsOwn = MergeRule { mine, _ -> mine }
    val merged = (own.keys + other.keys).associateWith { (rule(it) ?: keepsOwn).mergeNullable(own[it], other[it]) }
    val held = merged.filter { (field, value) -> value != null || field in own }
    return JsonObject(held.mapValues { it.value ?: JsonNull })
}

/** The entries only the other copy has, then this copy's own, told apart by the fields [by] or by the whole entry. */
private fun union(vararg by: String, inBoth: MergeRule? = null) = MergeRule { own, other ->
    if (own !is JsonArray || other !is JsonArray) return@MergeRule own
    val id = { entry: JsonElement ->
        if (by.isEmpty()) listOf(entry.withoutNulls()) else by.map { (entry as? JsonObject)?.get(it)?.withoutNulls() }
    }
    val ownIds = own.mapTo(mutableSetOf(), id)
    val otherById = other.associateBy(id)
    val merged = own.map { entry -> otherById[id(entry)]?.let { inBoth?.merge(entry, it) } ?: entry }
    JsonArray(other.filter { id(it) !in ownIds } + merged)
}

private val furtherPayment = MergeRule { own, other -> if (journalStage(other) > journalStage(own)) other else own }

private fun furtherProof(sending: OnchainSendAttempt? = null) = MergeRule { own, other ->
    val isSettledHere = sending != null && ActiveOnchainAttemptBackup.isSettledBy(sending, own, json)
    if (proofStage(other) > proofStage(own) && !isSettledHere) other else own
}

private val greater = MergeRule { own, other ->
    val (mine, theirs) = own.jsonPrimitive to other.jsonPrimitive
    val isGreater = if (mine.isString || theirs.isString) {
        theirs.content > mine.content
    } else {
        theirs.content.toBigDecimal() > mine.content.toBigDecimal()
    }
    if (isGreater) other else own
}

private val idsRule = perKey(union())
private fun proofRule(sending: OnchainSendAttempt?) =
    union("identity", "requestId", inBoth = furtherProof(sending))
private val usdtRule = fields(
    "attempts" to union("wallet", "quoteId", inBoth = furtherProof()),
    "receipts" to union("wallet", "paymentId"),
)
private val subscriptionRule = perKey(
    fields("acceptances" to union("id"), "presentedProposalIds" to union()),
)
private val allowanceRule = perKey(
    fields(
        "groups" to union("id", inBoth = fields("allowanceIds" to union())),
        "journal" to union("attemptId", inBoth = furtherPayment),
        "autoPaidSatsByAllowance" to perKey(greater),
        "autoPaidRequestIds" to union(),
        "presentedProposalIds" to union(),
        "notifiedRequestIds" to union(),
        "lastTrustedTime" to greater,
        "ledgerRevisionFloor" to greater,
        "automaticSpends" to union("attemptId"),
        "endedAllowanceIds" to union(),
    ),
)

/** How far an allowance payment got; a stage this version doesn't know ranks as an unknown outcome. */
private fun journalStage(entry: JsonElement): Int {
    val stages = listOf("prepared", "submitted", "sending", "unknown", "sent", "failed", "succeeded")
    val stage = (entry as? JsonObject)?.get("stage")?.jsonPrimitive?.contentOrNull
    return stages.indexOf(stage).takeIf { it >= 0 } ?: stages.indexOf("unknown")
}

/** How far the payment of a proof or a USDT attempt got: started, proven, its proof handed over. */
private fun proofStage(entry: JsonElement): Int {
    val fields = entry as? JsonObject ?: return 0
    val isTrue = { field: String -> fields[field] == JsonPrimitive(true) }
    val isAccepted = fields["kind"] != JsonPrimitive("bitcoin-onchain-txid") || isTrue("onchainAcceptanceVerified")
    val proof = fields["proofData"] ?: fields["proof"] ?: JsonNull
    return when {
        isTrue("proofQueued") -> 3
        proof !is JsonNull && isAccepted -> 2
        isTrue("paymentStarted") -> 1
        else -> 0
    }
}

/** Without null fields, which one app writes where the other leaves the field out. */
private fun JsonElement.withoutNulls(): JsonElement = when (this) {
    is JsonObject -> JsonObject(filterValues { it !is JsonNull }.mapValues { it.value.withoutNulls() })
    else -> this
}
