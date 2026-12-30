package to.bitkit.models

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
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
        private const val STATUS = "status"
        private const val PAID = "paid"
        private const val PAID_AT = "paidAt"
        private const val RECEIPT = "receipt"
        private const val MSG_ID = "msgId"
        private const val DELIVERY_UNKNOWN = "deliveryUnknown"
        private const val PAYMENTS = "payments"
        private const val TRANSFER = "transfer"
        private const val USDT_RECEIVED = "usdtReceived"
        private val UNANSWERED = setOf("sending", "requested")
        private val UNPAYABLE = setOf("failed", "cancelled")
        private val PAYMENT_FIELDS = setOf(STATUS, PAID_AT, "paidWith", USDT_RECEIVED)
        private const val ALLOWANCES = "allowances"
        private const val SUBSCRIPTIONS = "subscriptions"
        private const val LIMITS = "limits"
        private const val PER_PAYMENT_USD = "perPaymentUsd"
        private const val MONTHLY_USD = "monthlyUsd"
        private const val PRESENTED = "presented"
        private const val DISMISSED = "dismissed"
        private const val LEGACY_IMPORT = "legacyImport"
        private const val NAMES = "names"
        private const val ADDED = "added"
        private const val WAITING_SINCE = "waitingSince"
        private const val STATE = "state"
        private const val ROWS = "rows"
        private const val KIND = "kind"
        private const val PENDING = "pending"
        private const val FAILED = "failed"
        private const val NOTICE = "notice"
        private const val DONE = "done"
        private const val SINCE = "since"
        private const val OCCASIONS = "occasions"
        private const val LOCKS_READERS = "locksReaders"
        private val MERGED_BY_ENTRY = setOf(USDT_CONTACTS, LOCKS_READERS, ALLOWANCES, SUBSCRIPTIONS)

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
    fun sentRequests(identity: ByteArray): Map<String, JsonElement> = entries(SENT_REQUESTS, identity)

    /** The dollar limits the user picked for each Allowance [identity] set, by its record. */
    fun allowanceLimits(identity: ByteArray): Map<String, PaykitAllowanceLimits> =
        entries(ALLOWANCES, identity).mapNotNull { (record, saved) ->
            val limits = (saved as? JsonObject)?.get(LIMITS) as? JsonObject ?: return@mapNotNull null
            val perPaymentUsd = limits[PER_PAYMENT_USD].wholeDollars ?: return@mapNotNull null
            val monthlyUsd = limits[MONTHLY_USD].wholeDollars ?: return@mapNotNull null
            record to PaykitAllowanceLimits(perPaymentUsd, monthlyUsd)
        }.toMap()

    fun withAllowanceLimits(identity: ByteArray, record: String, limits: PaykitAllowanceLimits): PaykitWalletBackup {
        val saved = JsonObject(
            mapOf(
                PER_PAYMENT_USD to JsonPrimitive(limits.perPaymentUsd),
                MONTHLY_USD to JsonPrimitive(limits.monthlyUsd),
            )
        )
        return adding(ALLOWANCES, identity, record, LIMITS to saved)
    }

    /** The Allowances [identity] was asked for whose review was shown, by record: each opens by itself once. */
    fun presentedAllowances(identity: ByteArray): Set<String> = presented(ALLOWANCES, identity)

    fun withAllowancePresented(identity: ByteArray, record: String) =
        adding(ALLOWANCES, identity, record, PRESENTED to JsonPrimitive(true))

    /** The subscriptions proposed to [identity] whose review was shown, by request key: each opens by itself once. */
    fun presentedSubscriptions(identity: ByteArray): Set<String> = presented(SUBSCRIPTIONS, identity)

    fun withSubscriptionPresented(identity: ByteArray, request: String) =
        adding(SUBSCRIPTIONS, identity, request, PRESENTED to JsonPrimitive(true))

    /** The starts of the due Billing Periods [identity] dismissed, in Unix milliseconds, by request key. */
    fun dismissedPeriods(identity: ByteArray): Map<String, Set<ULong>> =
        entries(SUBSCRIPTIONS, identity).mapNotNull { (request, saved) ->
            val periods = (saved as? JsonObject)?.get(DISMISSED) as? JsonObject ?: return@mapNotNull null
            request to periods.keys.mapNotNullTo(mutableSetOf()) { it.toULongOrNull() }
        }.toMap()

    fun withDismissedPeriod(identity: ByteArray, request: String, startsAt: ULong) = adding(
        SUBSCRIPTIONS,
        identity,
        request,
        DISMISSED to JsonObject(mapOf(startsAt.toString() to JsonPrimitive(true))),
    )

    private fun entries(part: String, identity: ByteArray): Map<String, JsonElement> =
        ((parts[part] as? JsonObject)?.get(identity.toHex()) as? JsonObject).orEmpty()

    private fun presented(part: String, identity: ByteArray): Set<String> =
        entries(part, identity).filterValues { saved ->
            ((saved as? JsonObject)?.get(PRESENTED) as? JsonPrimitive)?.booleanOrNull == true
        }.keys

    // Adds [field] to the entry [key] of [identity]. As in a merge, what is saved there already stays.
    private fun adding(part: String, identity: ByteArray, key: String, field: Pair<String, JsonElement>) = this +
        PaykitWalletBackup(
            buildJsonObject {
                putJsonObject(part) { putJsonObject(identity.toHex()) { put(key, JsonObject(mapOf(field))) } }
            }
        )

    /**
     * The contacts [identity] had in Bitkit 3.2 that were taken over, each with its name there, `""` for none. Whom the
     * user added since is none of them.
     */
    fun legacyNames(identity: ByteArray): Map<String, String> = legacyImport(identity).let { saved ->
        ((saved[NAMES] as? JsonObject).orEmpty() - saved.added.keys)
            .mapNotNull { (contact, name) -> name.text?.let { contact to it } }.toMap()
    }

    /** Whether all of what Bitkit 3.2 kept for [identity] was taken over, so it is never read again. */
    fun isLegacyImportDone(identity: ByteArray): Boolean =
        (legacyImport(identity)[DONE] as? JsonPrimitive)?.booleanOrNull == true

    /** Adds the [names] of contacts being taken over, each replacing only a missing one, and drops [blocked] ones. */
    fun withLegacyNames(identity: ByteArray, names: Map<String, String>, blocked: Set<String>) =
        withLegacyImport(identity) { saved ->
            val known = (saved[NAMES] as? JsonObject).orEmpty()
            val all = JsonObject(known.namedBy(names.mapValues { JsonPrimitive(it.value) }) - blocked)
            if (all.isEmpty()) saved - NAMES else saved + (NAMES to all)
        }

    /** Notes that the user added [contacts] since, whatever another phone's copy still says they were on Bitkit 3.2. */
    fun withLegacyAdded(identity: ByteArray, contacts: Set<String>) =
        withLegacyImport(identity) { it.withAdded(it.added + contacts.associateWith { JsonPrimitive(true) }) }

    fun withoutLegacyAdded(identity: ByteArray, contacts: Set<String>) =
        withLegacyImport(identity) { it.withAdded(it.added - contacts) }

    private val JsonObject.added: Map<String, JsonElement> get() = (this[ADDED] as? JsonObject).orEmpty()

    private fun JsonObject.withAdded(added: Map<String, JsonElement>) =
        if (added.isEmpty()) this - ADDED else this + (ADDED to JsonObject(added))

    /** When a first try, in Unix milliseconds, found something Bitkit 3.2 kept for [identity] unreadable. */
    fun legacyImportWaitingSince(identity: ByteArray): Long? =
        (legacyImport(identity)[WAITING_SINCE] as? JsonPrimitive)?.longOrNull

    fun withLegacyImportWaiting(identity: ByteArray, nowMs: Long) =
        withLegacyImport(identity) { mapOf(WAITING_SINCE to JsonPrimitive(nowMs)) + it }

    /**
     * What the homeserver held for [identity] when it was last read, encoded, which is newer than the wallet backup's
     * copy. Null if it never was, and once the import is done.
     */
    fun legacyState(identity: ByteArray): String? = legacyImport(identity)[STATE]?.text

    /** Keeps [state] as one string, so adding another phone's backup never mixes two states. */
    fun withLegacyState(identity: ByteArray, state: String) =
        withLegacyImport(identity) { it + (STATE to JsonPrimitive(state)) }

    /** The receipts [identity] sent on Bitkit 3.2 whose payment wasn't found yet, each `occasionKey` by its ID. */
    fun legacyReceipts(identity: ByteArray): Map<String, String> =
        (legacyImportReceipts(identity)?.get(OCCASIONS) as? JsonObject).orEmpty()
            .mapNotNull { (id, occasion) -> occasion.text?.let { id to it } }.toMap()

    /** When their payments were first looked for, in Unix milliseconds. Null before that, and when none is left. */
    fun legacyReceiptsSince(identity: ByteArray): Long? =
        (legacyImportReceipts(identity)?.get(SINCE) as? JsonPrimitive)?.longOrNull

    /** Adds [receipts] to those to look for. */
    fun withLegacyReceipts(identity: ByteArray, receipts: Map<String, String>) =
        withLegacyReceipts(identity, legacyReceipts(identity) + receipts, legacyReceiptsSince(identity))

    /** After a look for the receipts that is through with [ids]. The time of the first look is what counts. */
    fun withLegacyReceiptsLookedFor(identity: ByteArray, ids: Set<String>, nowMs: Long) =
        withLegacyReceipts(identity, legacyReceipts(identity) - ids, legacyReceiptsSince(identity) ?: nowMs)

    private fun withLegacyReceipts(identity: ByteArray, receipts: Map<String, String>, since: Long?) =
        withLegacyImport(identity) { saved ->
            val occasions = OCCASIONS to JsonObject(receipts.mapValues { JsonPrimitive(it.value) })
            val fields = listOfNotNull(since?.let { SINCE to JsonPrimitive(it) }, occasions).toMap()
            if (receipts.isEmpty()) saved - RECEIPTS else saved + (RECEIPTS to JsonObject(fields))
        }

    private fun legacyImportReceipts(identity: ByteArray) = legacyImport(identity)[RECEIPTS] as? JsonObject

    /** The payments [identity] made and received on Bitkit 3.2, by the IDs they had there. */
    fun legacyRows(identity: ByteArray): Map<String, JsonElement> =
        (legacyImport(identity)[ROWS] as? JsonObject).orEmpty()

    /** Adds [rows], each in place of one with its ID that knows less, as a later import can read a newer state. */
    fun withLegacyRows(identity: ByteArray, rows: Map<String, JsonElement>) =
        withLegacyImport(identity) { saved ->
            val all = (saved[ROWS] as? JsonObject).orEmpty().settledBy(rows)
            if (all.isEmpty()) saved - ROWS else saved + (ROWS to JsonObject(all))
        }

    /** Whether the user was told that the update ended the subscriptions and allowances of [identity]. */
    fun isLegacyNoticeShown(identity: ByteArray): Boolean =
        (legacyImport(identity)[NOTICE] as? JsonPrimitive)?.booleanOrNull == true

    fun withLegacyNoticeShown(identity: ByteArray) =
        withLegacyImport(identity) { it + (NOTICE to JsonPrimitive(true)) }

    fun withLegacyImportDone(identity: ByteArray) =
        withLegacyImport(identity) { it - STATE + (DONE to JsonPrimitive(true)) }

    private fun legacyImport(identity: ByteArray): JsonObject =
        (parts[LEGACY_IMPORT] as? JsonObject)?.get(identity.toHex()) as? JsonObject ?: JsonObject(emptyMap())

    private fun withLegacyImport(
        identity: ByteArray,
        change: (JsonObject) -> Map<String, JsonElement>,
    ): PaykitWalletBackup {
        val key = identity.toHex()
        val saved = (parts[LEGACY_IMPORT] as? JsonObject).orEmpty()
        val changed = JsonObject(change(legacyImport(identity)))
        val identities = if (changed.isEmpty()) saved - key else saved + (key to changed)
        val others = parts - LEGACY_IMPORT
        return PaykitWalletBackup(
            JsonObject(if (identities.isEmpty()) others else others + (LEGACY_IMPORT to JsonObject(identities)))
        )
    }

    /** The public keys, in hex, of the readers of [seller]'s locked posts that were looked at and never are again. */
    fun locksReaders(seller: ByteArray): Set<String> =
        ((parts[LOCKS_READERS] as? JsonObject)?.get(seller.toHex()) as? JsonObject).orEmpty().keys

    fun withLocksReader(seller: ByteArray, reader: ByteArray): PaykitWalletBackup {
        val added = JsonObject(mapOf(seller.toHex() to JsonObject(mapOf(reader.toHex() to JsonPrimitive(true)))))
        val readers = (parts[LOCKS_READERS] ?: JsonNull).withMissing(added)
        return PaykitWalletBackup(JsonObject(parts + (LOCKS_READERS to readers)))
    }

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
     * and the one saved later stays. USDT contacts, sent requests, Locks readers, what the user chose for Allowances
     * and subscriptions and what was taken over from Bitkit 3.2 are added entry by entry and field by field, where a
     * request is paid or ended as the one that knows so says, a payment ends as the one that knows more of it says and
     * a name replaces a missing one, and a part this version doesn't know as a whole. What a receipt says of its
     * delivery stays with that receipt, and one of the two knowing it as sent is enough.
     */
    operator fun plus(other: PaykitWalletBackup): PaykitWalletBackup {
        val added = other.parts.filterValues { it !is JsonNull }.mapValues { (name, theirs) ->
            val own = parts[name] ?: JsonNull
            when {
                name == SIGNER_IDS && own is JsonObject && theirs is JsonObject -> own.withLater(theirs)
                name == RECEIPTS && own is JsonArray && theirs is JsonArray -> JsonArray(own + (theirs - own.toSet()))
                name == SENT_REQUESTS -> own.withSentRequestsOf(theirs)
                name in MERGED_BY_ENTRY -> own.withMissing(theirs)
                name == LEGACY_IMPORT -> own.withMissing(theirs).withLegacyOf(theirs)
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

    private fun JsonElement.withSentRequestsOf(other: JsonElement): JsonElement {
        val own = mapRequests(other) { own, theirs ->
            val here = own.receipt
            val there = theirs.receipt
            val isSent = here != null && there != null && here[MSG_ID] == there[MSG_ID] &&
                (there[DELIVERY_UNKNOWN] as? JsonPrimitive)?.booleanOrNull != true
            val settled = if (isSent) own.withReceipt(here - DELIVERY_UNKNOWN) else own
            // Of two transfers the one that the receipt names.
            val named = (here ?: there)?.get(PAYMENTS) as? JsonArray
            val transfer = (theirs as? JsonObject)?.get(USDT_RECEIVED) as? JsonObject
            val isNamed = named?.contains(transfer?.get(TRANSFER) ?: JsonNull) == true
            if (transfer == null || !isNamed) return@mapRequests settled
            JsonObject((settled as JsonObject) + (USDT_RECEIVED to transfer))
        }
        val theirs = other.mapRequests(this) { theirs, own ->
            val there = theirs.receipt
            if (there != null && own.receipt != null) theirs.withReceipt(there - DELIVERY_UNKNOWN) else theirs
        }
        return own.withEndsOf(theirs).withMissing(theirs)
    }

    // Each request that [other] has too, changed by [change], which gets both.
    private fun JsonElement.mapRequests(
        other: JsonElement,
        change: (JsonElement, JsonElement) -> JsonElement,
    ): JsonElement {
        if (this !is JsonObject || other !is JsonObject) return this
        return JsonObject(
            mapValues { (identity, saved) ->
                val theirs = other[identity] as? JsonObject
                if (saved !is JsonObject || theirs == null) return@mapValues saved
                JsonObject(saved.mapValues { (id, own) -> theirs[id]?.let { change(own, it) } ?: own })
            }
        )
    }

    private val JsonElement.receipt: JsonObject? get() = (this as? JsonObject)?.get(RECEIPT) as? JsonObject

    private fun JsonElement.withReceipt(receipt: Map<String, JsonElement>) =
        JsonObject((this as JsonObject) + (RECEIPT to JsonObject(receipt)))

    // The sent requests, each paid or ended as [other] has it where only that knows so.
    private fun JsonElement.withEndsOf(other: JsonElement): JsonElement {
        if (this !is JsonObject || other !is JsonObject) return this
        return JsonObject(
            mapValues { (identity, saved) ->
                val theirs = other[identity] as? JsonObject
                if (saved !is JsonObject || theirs == null) return@mapValues saved
                JsonObject(saved.mapValues { (id, own) -> own.endedAs(theirs[id]) })
            }
        )
    }

    private fun JsonElement.endedAs(other: JsonElement?): JsonElement {
        if (this !is JsonObject || other !is JsonObject || has(RECEIPT)) return this
        val known = when {
            // Only the receipt says for sure which transfer paid it.
            isPaid() -> if (other.has(RECEIPT)) setOf(USDT_RECEIVED) else emptySet()
            other.isPaid() -> PAYMENT_FIELDS
            get(STATUS)?.text in UNANSWERED && other[STATUS]?.text in UNPAYABLE -> setOf(STATUS)
            else -> emptySet()
        }
        // Its receipt names another transfer than its own: that one is left, as this one can be the named one.
        val taken = if (other.has(RECEIPT) && !other.namesItsTransfer()) known - USDT_RECEIVED else known
        return JsonObject(this + other.filterKeys { it in taken })
    }

    private fun JsonObject.namesItsTransfer(): Boolean {
        val payments = (get(RECEIPT) as? JsonObject)?.get(PAYMENTS) as? JsonArray
        val transfer = (get(USDT_RECEIVED) as? JsonObject)?.get(TRANSFER)
        return transfer != null && payments?.contains(transfer) == true
    }

    // The status alone doesn't say so: the iOS app keeps a payment without a proof beside it.
    private fun JsonObject.isPaid() = get(STATUS)?.text == PAID || has(PAID_AT) || has(RECEIPT)

    private fun JsonObject.has(field: String) = (get(field) ?: JsonNull) !is JsonNull

    // What was taken over from Bitkit 3.2, with each name and payment as [other] has it where that knows more.
    private fun JsonElement.withLegacyOf(other: JsonElement): JsonElement {
        if (this !is JsonObject || other !is JsonObject) return this
        return JsonObject(
            mapValues { (identity, saved) ->
                val theirs = other[identity] as? JsonObject
                if (saved !is JsonObject || theirs == null) return@mapValues saved
                JsonObject(
                    saved.mapValues { (field, own) ->
                        val added = theirs[field]
                        when {
                            own !is JsonObject || added !is JsonObject -> own
                            field == NAMES -> JsonObject(own.namedBy(added))
                            field == ROWS -> JsonObject(own.settledBy(added))
                            else -> own
                        }
                    }
                )
            }
        )
    }

    // The names of both: one replaces only a missing one.
    private fun Map<String, JsonElement>.namedBy(names: Map<String, JsonElement>) =
        this + names.filterKeys { this[it]?.text.isNullOrEmpty() }

    // The payments of both: one that ended is never pending again, whoever still says so.
    private fun Map<String, JsonElement>.settledBy(rows: Map<String, JsonElement>) =
        this + rows.filter { (id, row) -> this[id].certainty() < row.certainty() }

    // How much a row tells of how its payment ended. One that went through counts over one that failed, and so does a
    // kind this version doesn't know.
    private fun JsonElement?.certainty(): Int = when ((this as? JsonObject)?.get(KIND)?.text) {
        PENDING -> 1
        FAILED -> 2
        else -> if (this == null) 0 else 3
    }

    private val JsonElement.text: String? get() = (this as? JsonPrimitive)?.contentOrNull

    private val JsonElement?.wholeDollars: Int? get() = (this as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull

    // In Unix milliseconds; 0 for one saved without its time.
    private fun JsonElement?.savedAt(): Long = when (this) {
        null, JsonNull -> -1
        is JsonObject -> (this[SAVED_AT] as? JsonPrimitive)?.longOrNull ?: 0
        else -> 0
    }
}
