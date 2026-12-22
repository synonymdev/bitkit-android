package to.bitkit.models

import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.ActivityTags
import com.synonym.bitkitcore.ClosedChannelDetails
import com.synonym.bitkitcore.IBtInfo
import com.synonym.bitkitcore.IBtOrder
import com.synonym.bitkitcore.IcJitEntry
import com.synonym.bitkitcore.PreActivityMetadata
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import to.bitkit.data.AppCacheData
import to.bitkit.data.HwWalletRename
import to.bitkit.data.RingContact
import to.bitkit.data.SettingsData
import to.bitkit.data.WatchOnlyAccountAllocationState
import to.bitkit.data.WidgetsData
import to.bitkit.data.entities.TransferEntity

@Serializable
data class WalletBackupV1(
    val version: Int = 1,
    val createdAt: Long,
    val transfers: List<TransferEntity>,
    val privatePaykitHighestReservedReceiveIndexByAddressType: Map<String, Int>? = null,
    val publicPaykitLegacyAddresses: List<String>? = null,
    /** Paykit v0.1's SDK backup, carried unchanged until the v0.2 restore flow migrates it. */
    val paykitSdkBackupState: String? = null,
    val watchOnlyAccounts: List<WatchOnlyAccountRecord>? = null,
    val watchOnlyAccountAllocationState: WatchOnlyAccountAllocationState? = null,
    val usdtWallet: String? = null,
    val paykitPaymentState: PaykitPaymentStateBackup? = null,
)

/**
 * The on-chain send guard, which rides in the Paykit v0.1 payment state. The v0.1 fields this build no longer reads
 * are carried unchanged ([PaykitLegacyBackup]) until the v0.2 restore flow migrates them.
 */
@Serializable
data class PaykitPaymentStateBackup(
    val subscriptions: Map<String, JsonElement> = emptyMap(),
    val pendingProofs: List<JsonElement> = emptyList(),
    val activeOnchainAttempt: ActiveOnchainAttemptBackup? = null,
    val usdt: JsonElement? = null,
    val acceptedOneTimeRequests: JsonElement? = null,
    val allowances: JsonElement? = null,
    val sentReceipts: JsonElement? = null,
)

/** The Paykit v0.1 parts of the wallet backup, as the last backup or restore held them. */
@Serializable
data class PaykitLegacyBackup(
    val paykitSdkBackupState: String? = null,
    val paymentState: PaykitPaymentStateBackup? = null,
) {
    /**
     * Adds the USDT request payments v0.1 kept on this phone, as [local] holds them: one recorded just before the
     * update may never have been uploaded. For a payment in both, this phone's version stays.
     */
    fun withUsdtPayments(local: String): PaykitLegacyBackup {
        val stored = Json.parseToJsonElement(local).jsonObject
        val attempts = stored.rows("attempts")
        val receipts = stored.rows("receipts").map { it.toBackupReceipt() }
        if (attempts.isEmpty() && receipts.isEmpty()) return this
        val uploaded = paymentState?.usdt as? JsonObject ?: JsonObject(emptyMap())
        val usdt = JsonObject(
            uploaded + mapOf(
                "attempts" to uploaded.rows("attempts").mergedWith(attempts, id = "quoteId"),
                "receipts" to uploaded.rows("receipts").mergedWith(receipts, id = "paymentId"),
            )
        )
        return copy(paymentState = (paymentState ?: PaykitPaymentStateBackup()).copy(usdt = usdt))
    }

    private fun JsonObject.rows(name: String) = this[name]?.jsonArray.orEmpty().map { it.jsonObject }

    private fun List<JsonObject>.mergedWith(local: List<JsonObject>, id: String) =
        JsonArray((this + local).associateBy { it.getValue("wallet") to it.getValue(id) }.values.toList())

    /** The phone kept the amount with its asset, the backup only the atomic value. */
    private fun JsonObject.toBackupReceipt() =
        JsonObject(this - "amount" + ("amountAtomic" to getValue("amount").jsonObject.getValue("atomic")))

    companion object {
        fun from(backup: WalletBackupV1?) = PaykitLegacyBackup(
            paykitSdkBackupState = backup?.paykitSdkBackupState,
            paymentState = backup?.paykitPaymentState?.copy(activeOnchainAttempt = null),
        )
    }
}

@Serializable
data class MetadataBackupV1(
    val version: Int = 1,
    val createdAt: Long,
    val tagMetadata: List<PreActivityMetadata>,
    val cache: AppCacheData,
    val pubkySession: PubkySessionBackupV1? = null,
    val pubkyContactProfileOverrides: Map<String, PubkyProfileData>? = null,
    /** Pubky Ring identities' contacts, keyed by identity, as `PubkyStoreData.ringContacts`. Null with none. */
    val pubkyRingContacts: Map<String, List<RingContact>>? = null,
    /**
     * The contacts each identity deleted, keyed by its pubky, so the Shop import brings none back on another device.
     * Null in envelopes written before this field. Shared with bitkit-ios, which spells the key the same way.
     */
    val pubkyDeletedContacts: Map<String, Set<String>>? = null,
    /** User-set hardware wallet names, keyed by wallet id. Null in envelopes written before this field. */
    val hwWalletNames: Map<String, String>? = null,
    /**
     * The latest rename of each named hardware wallet with its time, keyed by wallet id, so another device's merge
     * keeps the newest name. Null in envelopes written before this field.
     */
    val hwWalletRenames: Map<String, HwWalletRename>? = null,
    /**
     * The earlier Spark exit addresses each wallet watches, keyed `{network}/wallet{n}` like the cache's
     * `sparkExitNextFundingIndexes`. Null in envelopes written before this field.
     */
    val sparkExitEarlierAddresses: Map<String, List<SparkExitEarlierAddressBackupV1>>? = null,
    /**
     * Native segwit ids of Jade wallets removed without keeping their data, so a restore drops what an older version
     * kept under their all-accounts ids on the first wired connect instead of adopting it. Null in envelopes written
     * before this field. Shared with bitkit-ios, which spells the key the same way.
     */
    val droppedJadeWalletIds: List<String>? = null,
)

/**
 * The main wallet's tag rows of a metadata backup, as `walletId/paymentId`: a row counts once it holds a non-blank tag.
 * Hardware wallet tags travel in the metadata backup itself and never in the activity backup, so none is held for it.
 */
fun List<PreActivityMetadata>.tagRowIds(): Set<String> =
    filter { row -> row.walletId == WalletScope.default && row.tags.any { it.isNotBlank() } }
        .mapTo(mutableSetOf()) { "${it.walletId}/${it.paymentId}" }

/**
 * An earlier Spark exit address as both apps back it up. [kind] is `keptChange` or `cancelledFunding`; a reader skips
 * one it does not know. What the address holds is read again from the chain.
 */
@Serializable
data class SparkExitEarlierAddressBackupV1(
    val address: String,
    val path: String,
    val kind: String,
    val atMillis: Long,
)

@Serializable
data class PubkySessionBackupV1(
    /** Null when bitkit-ios wrote a kind it no longer restores, which it then encodes as `{}`. */
    val kind: PubkySessionBackupKind? = null,
)

@Serializable
enum class PubkySessionBackupKind {
    @SerialName("localSeed")
    LocalSeed,

    /** Legacy: sessions imported through the removed Pubky Ring relay flow; restored as no identity. */
    @SerialName("externalSession")
    ExternalSession,
}

@Serializable
data class BlocktankBackupV1(
    val version: Int = 1,
    val createdAt: Long,
    val orders: List<IBtOrder>,
    val cjitEntries: List<IcJitEntry>,
    val info: IBtInfo? = null,
)

@Serializable
data class ActivityBackupV1(
    val version: Int = 1,
    val createdAt: Long,
    val activities: List<Activity>,
    val activityTags: List<ActivityTags>,
    val closedChannels: List<ClosedChannelDetails>,
)

@Serializable
data class SettingsBackupV1(
    val version: Int = 1,
    val createdAt: Long,
    val settings: SettingsData,
)

@Serializable
data class WidgetsBackupV1(
    val version: Int = 1,
    val createdAt: Long,
    val widgets: WidgetsData,
)

/**
 * The Spark wallet's unilateral exit data, as the SDK exports it, kept so a wallet restored on another device can
 * still exit on-chain while the Spark operators are unreachable.
 */
@Serializable
data class SparkExitBackupV1(
    val version: Int = 1,
    val createdAt: Long,
    val network: String,
    val exitState: String,
)
