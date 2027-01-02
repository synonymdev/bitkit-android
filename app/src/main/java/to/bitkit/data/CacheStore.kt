package to.bitkit.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.dataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import to.bitkit.data.dto.PendingBoostActivity
import to.bitkit.data.serializers.AppCacheSerializer
import to.bitkit.ext.nowMillis
import to.bitkit.ext.ofWallet
import to.bitkit.ext.scopedActivityId
import to.bitkit.models.BackupCategory
import to.bitkit.models.BackupItemStatus
import to.bitkit.models.BalanceState
import to.bitkit.models.FxRate
import to.bitkit.models.NewTransactionSheetDetails
import to.bitkit.models.QuickPayLedger
import to.bitkit.models.WalletScope
import to.bitkit.models.contactRowIds
import to.bitkit.repositories.PendingSparkWithdrawal
import to.bitkit.repositories.PendingUsdtSpendingSend
import to.bitkit.repositories.SentSparkWithdrawal
import to.bitkit.repositories.SparkSentDeposit
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Clock

/**
 * How many unexpired invoices of the wallet's own are remembered; the ones that expire last are kept. Far above what
 * a day of receive, contact and transfer invoices makes, as a dropped one could be paid by its own wallet.
 */
internal const val MAX_SPARK_OWN_INVOICES = 2_000

/**
 * How long past its invoice's expiry a send no listing shows may still be pending: no send starts after the expiry,
 * and one settles within its HTLC timeout, which LDK caps at 1008 blocks (about a week) and Spark's routes keep
 * shorter, so twice that cap leaves room for slow blocks. The node's own sends also wait for [LDK_SEND_SETTLE_BLOCKS].
 */
internal const val UNLISTED_SEND_SETTLE_SECS = 14L * 24 * 60 * 60

/**
 * How many blocks after the node's send its HTLCs may still be open: a route's most total CLTV expiry delta (1008), the
 * grace before the node closes the channel of an expired one (3) and the confirmations that settle it on chain (6).
 */
internal const val LDK_SEND_SETTLE_BLOCKS = 1008L + 3 + 6

/**
 * The pending and paid sends in a listing of the node's payments that began at [listedAt], by payment hash, oldest
 * first, with their invoices' expiry where known, both in epoch seconds: all of them when [isWhole], else only those
 * since the last listing that left the kept ones complete. [failedAt] is when each failed one's record last changed.
 */
data class ListedLdkSends(
    val expiries: Map<String, Long?>,
    val listedAt: Long,
    val isWhole: Boolean,
    val failedAt: Map<String, Long> = emptyMap(),
)

/**
 * What can still move the running node's sends, at the [height] of its best block after a sync: the payment hashes of
 * the HTLCs its balances list, [openHashes], and whether there can be any that they don't name, [hasUnnamed].
 */
data class LdkSendOutlook(val height: Long, val openHashes: Set<String>, val hasUnnamed: Boolean) {
    /** Whether a send of [hash], which was not under way anymore at [since], can't go through anymore. */
    fun isOver(hash: String, since: Long): Boolean =
        height - since > LDK_SEND_SETTLE_BLOCKS && hash !in openHashes && !hasUnnamed
}

private val Context.appCacheDataStore: DataStore<AppCacheData> by dataStore(
    fileName = "app_cache.json",
    serializer = AppCacheSerializer
)

@Singleton
class CacheStore internal constructor(
    private val store: DataStore<AppCacheData>,
    private val clock: Clock = Clock.System,
) {
    companion object {
        private const val TAG = "CacheStore"
    }

    @Inject
    constructor(@ApplicationContext context: Context) : this(context.appCacheDataStore)

    val data: Flow<AppCacheData> = store.data
    val backupStatuses: Flow<Map<BackupCategory, BackupItemStatus>> = data.map { it.backupStatuses }

    suspend fun update(transform: (AppCacheData) -> AppCacheData) {
        store.updateData(transform)
    }

    suspend fun setOnchainAddress(address: String) {
        store.updateData { it.copy(onchainAddress = address) }
    }

    /**
     * Records the [contact] set on a payment, or with null its removal by the user, which no other device's contact
     * undoes. A contact kept for the payment follows, or it would come back once the payment is stored anew. With
     * [keepsRemoval] nothing changes for a payment whose contact the user removed.
     */
    suspend fun setActivityContact(
        activityId: String,
        walletId: String,
        contact: String?,
        keepsRemoval: Boolean = false,
    ) {
        val id = scopedActivityId(walletId, activityId)
        store.updateData {
            val detached = it.detachedActivityContacts
            if (keepsRemoval && id in detached) return@updateData it
            val kept = it.hwActivityContacts
            it.copy(
                detachedActivityContacts = if (contact == null) detached + id else detached - id,
                hwActivityContacts = when {
                    contact == null -> kept - id
                    id in kept -> kept + (id to contact)
                    else -> kept
                },
            )
        }
    }

    /**
     * Keeps [contacts], by scoped activity ID, for hardware wallets' payments still to be shown. One already kept, or
     * whose contact the user removed here, stays as it is. Those [removed] elsewhere are kept no longer.
     */
    suspend fun keepHwActivityContacts(contacts: Map<String, String>, removed: Set<String> = emptySet()) {
        if (contacts.isEmpty() && removed.isEmpty()) return
        store.updateData {
            val added = contacts - it.detachedActivityContacts
            it.copy(hwActivityContacts = added + (it.hwActivityContacts - removed))
        }
    }

    /**
     * Moves the contacts kept for [walletId] to [toWalletId], where the contacts its payments have, [shown], and those
     * already kept win. Returns whether there were any.
     */
    suspend fun moveHwActivityContacts(walletId: String, toWalletId: String, shown: Map<String, String>): Boolean {
        var isMoved = false
        store.updateData {
            val moving = it.hwActivityContacts.ofWallet(walletId)
            isMoved = moving.isNotEmpty() && walletId != toWalletId
            if (!isMoved) return@updateData it
            val moved = moving.ofWallet(walletId, toWalletId) - it.detachedActivityContacts
            val added = moved.mapValues { (id, contact) -> shown[id] ?: contact }
            it.copy(hwActivityContacts = added + (it.hwActivityContacts - moving.keys))
        }
        return isMoved
    }

    /** Replaces the contacts kept for [walletId] with [contacts], which win over those kept for the same payments. */
    suspend fun replaceHwActivityContacts(walletId: String, contacts: Map<String, String>) {
        store.updateData {
            val left = it.hwActivityContacts - it.hwActivityContacts.ofWallet(walletId).keys
            it.copy(hwActivityContacts = left + (contacts - it.detachedActivityContacts))
        }
    }

    suspend fun saveBolt11(bolt11: String, paymentHash: String) {
        store.updateData { it.copy(bolt11 = bolt11, bolt11PaymentHash = paymentHash) }
    }

    suspend fun setBip21(bip21: String) {
        store.updateData { it.copy(bip21 = bip21) }
    }

    suspend fun invalidateReceiveLightningInvoice(expectedBolt11: String): Boolean {
        var invalidated = false
        store.updateData {
            if (it.bolt11 == expectedBolt11) {
                invalidated = true
                it.invalidateReceiveLightningInvoice()
            } else {
                it
            }
        }
        return invalidated
    }

    suspend fun invalidateReceiveOnchainAddress(expectedAddress: String): Boolean {
        var invalidated = false
        store.updateData {
            if (it.onchainAddress == expectedAddress) {
                invalidated = true
                it.invalidateReceiveOnchainAddress()
            } else {
                it
            }
        }
        return invalidated
    }

    suspend fun cacheBalance(balanceState: BalanceState) {
        store.updateData { it.copy(balance = balanceState) }
    }

    suspend fun updateBackupStatus(category: BackupCategory, transform: (BackupItemStatus) -> BackupItemStatus) {
        store.updateData { currentData ->
            val currentStatus = currentData.backupStatuses[category] ?: BackupItemStatus()
            val updatedStatus = transform(currentStatus)
            val updatedStatuses = currentData.backupStatuses.toMutableMap()
            updatedStatuses[category] = updatedStatus
            currentData.copy(backupStatuses = updatedStatuses)
        }
    }

    suspend fun addActivityToDeletedList(
        activityId: String,
        walletId: String = WalletScope.default,
    ) {
        if (activityId.isBlank()) return
        val scopedId = scopedActivityId(walletId, activityId)
        if (scopedId in store.data.first().deletedActivities) return
        store.updateData {
            it.copy(deletedActivities = it.deletedActivities + scopedId)
        }
    }

    suspend fun addActivityToPendingBoost(pendingBoostActivity: PendingBoostActivity) {
        if (pendingBoostActivity in store.data.first().pendingBoostActivities) return
        store.updateData {
            it.copy(pendingBoostActivities = it.pendingBoostActivities + pendingBoostActivity)
        }
    }

    suspend fun removeActivityFromPendingBoost(pendingBoostActivity: PendingBoostActivity) {
        if (pendingBoostActivity !in store.data.first().pendingBoostActivities) return
        store.updateData {
            it.copy(pendingBoostActivities = it.pendingBoostActivities - pendingBoostActivity)
        }
    }

    suspend fun setPendingLightningMessage(paymentHash: String, message: String) {
        store.updateData { it.copy(pendingLightningMessages = it.pendingLightningMessages + (paymentHash to message)) }
    }

    /** Keeps a Pubky Swap's hold payment, so its Lightning row shows what the swap paid on-chain. */
    suspend fun addPaykitSwapHold(paymentHash: String, hold: PaykitSwapHold) {
        store.updateData { it.copy(paykitSwapHolds = it.paykitSwapHolds + (paymentHash.lowercase() to hold)) }
    }

    /** Keeps the note of a payment request whose invoice carries no description, for the payment that pays it. */
    suspend fun addPaykitRequestNote(paymentHash: String, note: String) {
        store.updateData { it.copy(paykitRequestNotes = it.paykitRequestNotes + (paymentHash.lowercase() to note)) }
    }

    /** Keeps the contact a Paykit payment went to until its activity is recorded, which then takes it. */
    suspend fun addPaykitPaymentContact(paymentId: String, publicKey: String) {
        store.updateData {
            it.copy(paykitPaymentContacts = it.paykitPaymentContacts + (paymentId.lowercase() to publicKey))
        }
    }

    /**
     * Drops the contacts kept for [paymentIds], as [AppCacheData.paykitPaymentContacts] has them. The next metadata
     * backup, the first without them, then backs up the activities before, see [BackupItemStatus.heldRowIds]. It is due
     * from here on, as nothing may observe the changes yet. While the held rows are unknown, as before the first
     * metadata backup, the contacts stay.
     */
    suspend fun removePaykitPaymentContacts(paymentIds: Set<String>) {
        store.updateData {
            val metadata = it.backupStatuses[BackupCategory.METADATA]
            val held = metadata?.heldRowIds ?: return@updateData it
            val updated = metadata.copy(
                heldRowIds = held + paymentIds.contactRowIds(),
                required = maxOf(nowMillis(clock), metadata.required + 1, metadata.synced + 1),
            )
            it.copy(
                paykitPaymentContacts = it.paykitPaymentContacts - paymentIds,
                backupStatuses = it.backupStatuses + (BackupCategory.METADATA to updated),
            )
        }
    }

    suspend fun removePendingLightningMessage(paymentHash: String) {
        if (paymentHash !in store.data.first().pendingLightningMessages) return
        store.updateData { it.copy(pendingLightningMessages = it.pendingLightningMessages - paymentHash) }
    }

    /** Keeps [paymentHash] with its invoice's expiry in epoch seconds, [expiresAt], when known. */
    suspend fun addSparkSendHash(paymentHash: String, expiresAt: Long? = null) {
        val hash = paymentHash.lowercase()
        store.updateData {
            it.copy(
                sparkSendHashes = it.sparkSendHashes - hash + hash,
                sparkSendExpiries = it.sparkSendExpiries.with(hash, expiresAt),
            )
        }
    }

    /**
     * Remembers the Spark invoice with [paymentHash] as one this wallet created, until [expiresAt] in epoch seconds,
     * so the wallet refuses to pay it. Invoices expired at [now] are dropped, as nobody can pay them. A paired
     * watch's invoices are not kept here but in [WatchLinkStore], so they never push the phone's own out.
     */
    suspend fun addSparkOwnInvoice(paymentHash: String, expiresAt: Long, now: Long) {
        var dropped = 0
        store.updateData { data ->
            val unexpired = (data.sparkOwnInvoices + (paymentHash.lowercase() to expiresAt)).entries
                .filter { it.value > now }
            dropped = (unexpired.size - MAX_SPARK_OWN_INVOICES).coerceAtLeast(0)
            val invoices = unexpired.sortedByDescending { it.value }.take(MAX_SPARK_OWN_INVOICES)
            data.copy(sparkOwnInvoices = invoices.associate { it.key to it.value })
        }
        if (dropped > 0) Logger.warn("Dropped '$dropped' unexpired own Spark invoices", context = TAG)
    }

    /** Whether [paymentHash] is a Spark invoice of this wallet that has not expired at [now], in epoch seconds. */
    suspend fun hasSparkOwnInvoice(paymentHash: String, now: Long): Boolean =
        store.data.first().sparkOwnInvoices[paymentHash.lowercase()]?.let { it > now } == true

    suspend fun removeSparkSendHash(paymentHash: String) {
        val hash = paymentHash.lowercase()
        if (hash !in store.data.first().sparkSendHashes) return
        store.updateData {
            it.copy(sparkSendHashes = it.sparkSendHashes - hash, sparkSendExpiries = it.sparkSendExpiries - hash)
        }
    }

    /**
     * Keeps Spark's send of [paymentHash] as one whose outcome Spark didn't report, started at [startedAt] epoch
     * seconds as the attempt Spark knows by [attemptId].
     */
    suspend fun addSparkUncertainSend(paymentHash: String, startedAt: Long, attemptId: String) {
        val hash = paymentHash.lowercase()
        store.updateData {
            it.copy(
                sparkUncertainSends = it.sparkUncertainSends + (hash to startedAt),
                sparkSendAttemptIds = it.sparkSendAttemptIds + (hash to attemptId),
            )
        }
    }

    suspend fun removeSparkUncertainSend(paymentHash: String) {
        val hash = paymentHash.lowercase()
        val data = store.data.first()
        if (hash !in data.sparkUncertainSends && hash !in data.sparkSendAttemptIds) return
        store.updateData {
            it.copy(
                sparkUncertainSends = it.sparkUncertainSends - hash,
                sparkSendAttemptIds = it.sparkSendAttemptIds - hash,
            )
        }
    }

    /**
     * Keeps [attempt], sending [amountSats], as the latest attempt at paying the invoice with [paymentHash], which
     * expires at [expiresAt], and drops the attempts of invoices expired before [now], both in epoch seconds.
     */
    suspend fun setSparkSendAttempt(paymentHash: String, attempt: Int, amountSats: ULong, expiresAt: Long, now: Long) {
        val hash = paymentHash.lowercase()
        store.updateData {
            val live = it.sparkSendAttempts.filterValues { kept -> kept.expiresAt >= now }
            it.copy(sparkSendAttempts = live + (hash to SparkSendAttempt(attempt, expiresAt, amountSats)))
        }
    }

    /**
     * Drops the send of [paymentHash] that never reached Spark in one write: its hold, its hash and, when
     * [restoresAttempt], its attempt, putting back [previous]. A failed write leaves the whole send held.
     */
    suspend fun dropSparkUnsentSend(paymentHash: String, restoresAttempt: Boolean, previous: SparkSendAttempt?) {
        val hash = paymentHash.lowercase()
        store.updateData {
            val attempts = it.sparkSendAttempts - hash
            it.copy(
                sparkUncertainSends = it.sparkUncertainSends - hash,
                sparkSendAttemptIds = it.sparkSendAttemptIds - hash,
                sparkSendHashes = it.sparkSendHashes - hash,
                sparkSendExpiries = it.sparkSendExpiries - hash,
                sparkSendAttempts = when {
                    !restoresAttempt -> it.sparkSendAttempts
                    previous == null -> attempts
                    else -> attempts + (hash to previous)
                },
            )
        }
    }

    suspend fun addSparkUnsavedOwnFailure(paymentId: String) {
        if (paymentId in store.data.first().sparkUnsavedOwnFailures) return
        store.updateData { it.copy(sparkUnsavedOwnFailures = it.sparkUnsavedOwnFailures + paymentId) }
    }

    suspend fun removeSparkUnsavedOwnFailure(paymentId: String) {
        if (paymentId !in store.data.first().sparkUnsavedOwnFailures) return
        store.updateData { it.copy(sparkUnsavedOwnFailures = it.sparkUnsavedOwnFailures - paymentId) }
    }

    /**
     * Keeps the send of [paymentHash] the node is about to get, with its invoice's expiry in epoch seconds,
     * [expiresAt], when known. It is uncertain from here on, in the same write, until [removeLdkUncertainSend], so
     * nothing that stops the app or a later write leaves it unheld. [failedBefore] is when the node's record of the
     * failed one before it last changed, 0 without a record, and null when that isn't known.
     */
    suspend fun addLdkUncertainSend(paymentHash: String, expiresAt: Long?, failedBefore: Long?) {
        val hash = paymentHash.lowercase()
        store.updateData {
            val others = it.ldkFailedBeforeUncertain - hash
            it.copy(
                ldkSendHashes = it.ldkSendHashes - hash + hash,
                ldkSendExpiries = it.ldkSendExpiries.with(hash, expiresAt),
                ldkUncertainSends = it.ldkUncertainSends + hash,
                ldkFailedBeforeUncertain = if (failedBefore == null) others else others + (hash to failedBefore),
                ldkUnlistedSinceHeights = it.ldkUnlistedSinceHeights - hash,
                ldkOverSends = it.ldkOverSends - hash,
                ldkFailedSends = it.ldkFailedSends - hash,
            )
        }
    }

    /**
     * Undoes [addLdkUncertainSend] for a send of [paymentHash] that the node never got, to what [before] has of it. The
     * invoice has no earlier send only if the kept ones were complete then, and no listing since can have shown one.
     * Else its hash stays.
     */
    suspend fun dropLdkUnsentSend(paymentHash: String, before: AppCacheData) {
        val hash = paymentHash.lowercase()
        val unlistedSince = before.ldkUnlistedSinceHeights[hash]
        store.updateData {
            val isListedSince = it.ldkSendHashesCompleteAt != before.ldkSendHashesCompleteAt
            val isKept = hash in before.ldkSendHashes || before.ldkSendHashesCompleteAt == null || isListedSince
            val isFailed = hash in before.ldkFailedSends && !isListedSince
            it.copy(
                ldkSendHashes = if (isKept) it.ldkSendHashes else it.ldkSendHashes - hash,
                ldkSendExpiries = if (isKept) it.ldkSendExpiries else it.ldkSendExpiries - hash,
                ldkUncertainSends = it.ldkUncertainSends - hash,
                ldkFailedBeforeUncertain = it.ldkFailedBeforeUncertain - hash,
                ldkUnlistedSinceHeights = when (unlistedSince) {
                    null -> it.ldkUnlistedSinceHeights
                    else -> it.ldkUnlistedSinceHeights + (hash to unlistedSince)
                },
                ldkFailedSends = if (isFailed) it.ldkFailedSends + hash else it.ldkFailedSends,
            )
        }
    }

    /** Ends that the last send of [paymentHash] is uncertain, once the node told how it took it. */
    suspend fun removeLdkUncertainSend(paymentHash: String) {
        val hash = paymentHash.lowercase()
        if (hash !in store.data.first().ldkUncertainSends) return
        store.updateData {
            it.copy(
                ldkUncertainSends = it.ldkUncertainSends - hash,
                ldkFailedBeforeUncertain = it.ldkFailedBeforeUncertain - hash,
            )
        }
    }

    /**
     * Keeps that the node's last send of [paymentHash] failed, by the record that last changed at [failedAt], if
     * [isLast] still holds inside the write. Not while that can be the failure of the one before an uncertain one.
     */
    suspend fun addLdkFailedSend(paymentHash: String, failedAt: Long? = null, isLast: () -> Boolean = { true }) {
        val hash = paymentHash.lowercase()
        store.updateData {
            if (hash !in it.ldkSendHashes || it.isLdkSendUncertain(hash, failedAt) || !isLast()) return@updateData it
            it.copy(
                ldkUncertainSends = it.ldkUncertainSends - hash,
                ldkFailedBeforeUncertain = it.ldkFailedBeforeUncertain - hash,
                ldkFailedSends = it.ldkFailedSends + hash,
            )
        }
    }

    private fun Map<String, Long>.with(hash: String, expiresAt: Long?) =
        if (expiresAt == null) this else withLater(mapOf(hash to expiresAt))

    /** With the [others], of two expiries the later, as invoices can share a payment hash. */
    private fun Map<String, Long>.withLater(others: Map<String, Long>) =
        this + others.mapValues { (hash, expiresAt) -> maxOf(expiresAt, this[hash] ?: expiresAt) }

    /**
     * Keeps [paymentHashes], the node's pending and paid sends, once, ahead of the hashes kept since. Keeps nothing
     * unless [isWalletCurrent], so the list of a wiped wallet never stands in for the next one's.
     */
    suspend fun seedLdkSendHashes(paymentHashes: List<String>, isWalletCurrent: () -> Boolean) {
        if (store.data.first().ldkSendHashesSeeded) return
        store.updateData { data ->
            if (data.ldkSendHashesSeeded || !isWalletCurrent()) return@updateData data
            val seeded = paymentHashes.map { it.lowercase() }.distinct() - data.ldkSendHashes.toSet()
            data.copy(
                ldkSendHashes = seeded + data.ldkSendHashes,
                ldkSendHashesSeeded = true,
            )
        }
    }

    /**
     * After a restore, keeps [paymentHashes], Spark's pending and paid sends from its synced list, once, with their
     * invoices' [expiries] in epoch seconds where known, so each is held until its invoice expired. Keeps nothing
     * unless [isWalletCurrent], so the list of a wiped wallet never ends the next one's wait for its own.
     */
    suspend fun seedSparkSendHashes(
        paymentHashes: List<String>,
        expiries: Map<String, Long>,
        isWalletCurrent: () -> Boolean,
    ) {
        if (store.data.first().sparkHistoryUnseededSince == null) return
        store.updateData { data ->
            if (data.sparkHistoryUnseededSince == null || !isWalletCurrent()) return@updateData data
            val seeded = paymentHashes.map { it.lowercase() }.distinct() - data.sparkSendHashes.toSet()
            data.copy(
                sparkSendHashes = seeded + data.sparkSendHashes,
                sparkSendExpiries = data.sparkSendExpiries.withLater(expiries.mapKeys { it.key.lowercase() }),
                sparkHistoryUnseededSince = null,
            )
        }
    }

    /** Keeps how many channels the node listed, unless [isCurrent] says no, as after its wallet was wiped. */
    suspend fun setKnownChannelCount(count: Int, isCurrent: () -> Boolean) {
        if (store.data.first().knownChannelCount == count) return
        store.updateData { if (isCurrent()) it.copy(knownChannelCount = count) else it }
    }

    /** Keeps the node's ID, or forgets it with null, unless [isCurrent] says no, as after its wallet was wiped. */
    suspend fun setNodeId(nodeId: String?, isCurrent: () -> Boolean = { true }) {
        // A null is always written, as an earlier write can still be on its way.
        if (nodeId != null && store.data.first().nodeId == nodeId) return
        store.updateData { if (isCurrent()) it.copy(nodeId = nodeId) else it }
    }

    /**
     * After a restore, keeps [paymentHashes], the node's pending and paid sends from its own list, once, and nothing
     * unless [isWalletCurrent], as [seedLdkSendHashes] does.
     */
    suspend fun seedRestoredLdkSendHashes(paymentHashes: List<String>, isWalletCurrent: () -> Boolean) {
        if (store.data.first().ldkHistoryUnseededSince == null) return
        store.updateData { data ->
            if (data.ldkHistoryUnseededSince == null || !isWalletCurrent()) return@updateData data
            val seeded = paymentHashes.map { it.lowercase() }.distinct() - data.ldkSendHashes.toSet()
            data.copy(ldkSendHashes = seeded + data.ldkSendHashes, ldkHistoryUnseededSince = null)
        }
    }

    /**
     * Drops the node's sends a listing showed as [failed] only, or as [paid] with an expired invoice, and ones it
     * didn't show ([listed] is every hash it shows) whose invoice expired past [UNLISTED_SEND_SETTLE_SECS] and that the
     * node's [outlook] shows to be over since the first listing without it. None are while that is null. One whose
     * invoice's expiry isn't known stays, as does one that may be pending ([live], or [isLive] inside the write, as
     * for one recorded since the listing), or a paid one that QuickPay has open. Writes nothing unless
     * [isWalletCurrent], as [seedLdkSendHashes] does.
     *
     * One that is uncertain is kept as if it weren't shown, unless the failure is its own, as it can be the one's
     * before it, see [AppCacheData.isLdkSendUncertain]. The [reopened] ones, shown as pending or paid since they were
     * kept as failed or uncertain, are neither anymore.
     *
     * The listing's [sends] that aren't kept are kept first, in the same write. The kept ones are complete as of then,
     * [AppCacheData.ldkSendHashesCompleteAt], unless [sends] aren't whole and they weren't complete before.
     */
    suspend fun trimLdkSendHashes(
        paid: Set<String>,
        failed: Set<String>,
        listed: Set<String>,
        live: Set<String>,
        sends: ListedLdkSends? = null,
        reopened: Set<String> = emptySet(),
        outlook: LdkSendOutlook? = null,
        isWalletCurrent: () -> Boolean = { true },
        isLive: (String) -> Boolean = { false },
    ) {
        store.updateData { data ->
            if (!isWalletCurrent()) return@updateData data
            val shown = sends?.expiries.orEmpty().mapKeys { (hash, _) -> hash.lowercase() }
            val hashes = (shown.keys - data.ldkSendHashes.toSet()) + data.ldkSendHashes
            val listedExpiries = shown.mapNotNull { (hash, at) -> at?.let { hash to it } }.toMap()
            val listing = SendListing(paid - data.openQuickPays(), failed, listed, live + hashes.filter(isLive))
            val open = reopened.filterNot(isLive).toSet()
            val failedAt = sends?.failedAt.orEmpty()
            val uncertain = data.ldkUncertainSends
                .filter { it in listing.live || data.isLdkSendUncertain(it, failedAt[it]) }
                .toSet() - open
            val sinceHeights = data.ldkUnlistedSinceHeights
            val allExpiries = data.ldkSendExpiries.withLater(listedExpiries)
            val (kept, expiries) = withoutSettled(
                hashes = hashes.toList(),
                expiries = allExpiries,
                listing = listing,
                uncertain = uncertain,
            ) { hash -> sinceHeights[hash]?.let { outlook?.isOver(hash, it) } == true }
            val unlisted = kept.filter { it !in listing.live && (it !in listing.listed || it in uncertain) }
            val completeAt = data.ldkSendHashesCompleteAt
            data.copy(
                ldkSendHashes = kept,
                ldkSendExpiries = expiries,
                ldkUncertainSends = uncertain intersect kept.toSet(),
                ldkFailedBeforeUncertain = data.ldkFailedBeforeUncertain.filterKeys { it in uncertain && it in kept },
                ldkUnlistedSinceHeights = unlisted
                    .mapNotNull { hash -> (sinceHeights[hash] ?: outlook?.height)?.let { hash to it } }
                    .toMap(),
                ldkOverSends = data.ldkOverSends + allExpiries.filterKeys { it in uncertain && it !in kept },
                ldkFailedSends = data.ldkFailedSends intersect kept.toSet() - open,
                ldkSendHashesCompleteAt = when {
                    sends == null -> completeAt
                    else -> sends.listedAt.takeIf { sends.isWhole || completeAt != null }
                },
            )
        }
    }

    /** Drops Spark's sends as [trimLdkSendHashes] drops the node's. */
    suspend fun trimSparkSendHashes(paid: Set<String>, failed: Set<String>, listed: Set<String>, live: Set<String>) {
        store.updateData {
            val listing = SendListing(paid - it.openQuickPays(), failed, listed, live)
            val (hashes, expiries) = withoutSettled(it.sparkSendHashes, it.sparkSendExpiries, listing)
            it.copy(sparkSendHashes = hashes, sparkSendExpiries = expiries)
        }
    }

    /** The invoices QuickPay has yet to settle. Until then a paid send of one is kept for when it can't be listed. */
    private fun AppCacheData.openQuickPays(): Set<String> =
        quickPayLedger?.records.orEmpty().mapTo(mutableSetOf()) { it.invoicePaymentHash.lowercase() }

    private class SendListing(paid: Set<String>, failed: Set<String>, listed: Set<String>, live: Set<String>) {
        val paid = paid.lowercased()
        val failed = failed.lowercased()
        val listed = listed.lowercased()
        val live = live.lowercased()

        private fun Set<String>.lowercased() = mapTo(mutableSetOf()) { it.lowercase() }
    }

    private fun withoutSettled(
        hashes: List<String>,
        expiries: Map<String, Long>,
        listing: SendListing,
        uncertain: Set<String> = emptySet(),
        isOver: (String) -> Boolean = { true },
    ): Pair<List<String>, Map<String, Long>> {
        val now = clock.now().epochSeconds

        // Compared against now minus the window, as an invoice that never expires is kept at Long.MAX_VALUE.
        fun isExpired(hash: String, settleSecs: Long = 0) = expiries[hash]?.let { it <= now - settleSecs } == true
        fun isSettled(hash: String) = hash !in listing.live && (
            hash in listing.failed && hash !in uncertain ||
                hash in listing.paid && isExpired(hash) ||
                (hash !in listing.listed || hash in uncertain) && isExpired(hash, UNLISTED_SEND_SETTLE_SECS) &&
                isOver(hash)
            )
        val kept = hashes.filterNot(::isSettled)
        val keptSet = kept.toSet()
        return kept to expiries.filterKeys { it in keptSet }
    }

    /**
     * Drops the node's send of [paymentHash] unless [isKept] holds for the cache inside the write, as for a send
     * recorded since.
     */
    suspend fun removeLdkSendHash(paymentHash: String, isKept: (AppCacheData) -> Boolean = { false }) {
        val hash = paymentHash.lowercase()
        if (hash !in store.data.first().ldkSendHashes) return
        store.updateData {
            if (isKept(it)) return@updateData it
            it.copy(
                ldkSendHashes = it.ldkSendHashes - hash,
                ldkSendExpiries = it.ldkSendExpiries - hash,
                ldkUncertainSends = it.ldkUncertainSends - hash,
                ldkFailedBeforeUncertain = it.ldkFailedBeforeUncertain - hash,
                ldkUnlistedSinceHeights = it.ldkUnlistedSinceHeights - hash,
                ldkFailedSends = it.ldkFailedSends - hash,
            )
        }
    }

    suspend fun setBackgroundReceive(details: NewTransactionSheetDetails) = store.updateData {
        it.copy(backgroundReceive = details)
    }

    suspend fun clearBackgroundReceive() {
        store.updateData { it.copy(backgroundReceive = null) }
    }

    suspend fun reset() {
        store.updateData { AppCacheData() }
        Logger.info("Deleted all app cached data.")
    }
}

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class AppCacheData(
    val cachedRates: List<FxRate> = listOf(),
    val onchainAddress: String = "",
    val bolt11: String = "",
    val bolt11PaymentHash: String = "",
    val bip21: String = "",
    val balance: BalanceState? = null,
    val usdtDisplayBalance: CachedUsdtBalance? = null,
    val backupStatuses: Map<BackupCategory, BackupItemStatus> = mapOf(),
    val deletedActivities: List<String> = listOf(),
    val detachedActivityContacts: Set<String> = emptySet(),
    /**
     * Contacts of hardware wallets' payments by scoped activity ID, kept for payments a wallet has yet to show. The
     * backup carries those of the shown ones here too, as it leaves their activities out. Shared with bitkit-ios, which
     * spells the key the same way.
     */
    val hwActivityContacts: Map<String, String> = emptyMap(),
    val pendingBoostActivities: List<PendingBoostActivity> = listOf(),
    val backgroundReceive: NewTransactionSheetDetails? = null,
    val addressSearchLastUsedReceiveIndexes: Map<String, Int> = mapOf(),
    val addressSearchLastUsedChangeIndexes: Map<String, Int> = mapOf(),
    val quickPayLedger: QuickPayLedger? = null,
    /** LNURL-pay comments by payment hash, kept until the sent payment's activity stores them. */
    val pendingLightningMessages: Map<String, String> = mapOf(),
    /** Pubky Swap hold payments a Paykit payment made, by lowercase payment hash. */
    val paykitSwapHolds: Map<String, PaykitSwapHold> = mapOf(),
    /** Notes of payment requests, sent or paid, whose invoice has no description, by lowercase payment hash. */
    val paykitRequestNotes: Map<String, String> = mapOf(),
    /** Contacts of Paykit payments, by lowercase payment hash or txid, kept until their activity has them for good. */
    val paykitPaymentContacts: Map<String, String> = mapOf(),
    /**
     * When a Spark leaf optimization last ran or was cut short, in epoch milliseconds; cleared once it completed or
     * an exit quote waited out the counter-swap grace. Kept across processes, since a swap the app's close cut short
     * leaves value in flight.
     */
    val sparkOptimizationActivityAt: Long? = null,
    /** A low balance notice needs a sync begun after this cutoff, in epoch milliseconds, per Spark wallet. */
    internal val sparkNoticeSyncAfter: Map<String, Long> = emptyMap(),
    /**
     * The funding key index the next Spark emergency exit takes, per `{network}/wallet{n}`, so each exit pays its fees
     * from an address of its own.
     */
    val sparkExitNextFundingIndexes: Map<String, Int> = mapOf(),
    /**
     * The `{network}/wallet{n}` keys whose funding index a restore brought back, so the exit looks once for funding
     * addresses that still hold coins and nothing watches.
     */
    val sparkExitFundingRecoveryPending: Set<String> = emptySet(),
    /** A Spark withdrawal to a Paykit contact that started, kept until Spark's payment list settles it. */
    val pendingSparkWithdrawal: PendingSparkWithdrawal? = null,
    /** A payment from Spending to a USDT address that started, kept until Spark lists it. */
    val pendingUsdtSpendingSend: PendingUsdtSpendingSend? = null,
    /**
     * USDT sends from Spending found sent after the user was told the outcome was unknown, as the transfer id of the
     * send by its lowercase recipient: the next payment to each waits once, so a retry never pays it twice.
     */
    val heldUsdtSends: Map<String, String> = emptyMap(),
    /**
     * Every Spark withdrawal the wallet knows of that didn't fail, so none is read as unsent, nor its address as never
     * paid, while Spark's list lacks it or can't be read.
     */
    val sentSparkWithdrawals: List<SentSparkWithdrawal> = listOf(),
    /** Deposits the transfer flow sent that Spark has not claimed yet, by txid, so a relaunch follows each claim. */
    val sparkSentDeposits: Map<String, SparkSentDeposit> = mapOf(),
    /** Pubky Swaps routes committed or restored whose claim has not confirmed yet, so each start resumes them. */
    val unfinishedPubkySwaps: List<String> = listOf(),
    /** The hold payment hash of each unfinished Pubky Swaps route by swap id, so its failure stops the swap. */
    val pubkySwapHoldHashes: Map<String, String> = mapOf(),
    /** Hashes of the latest Lightning sends Spark started, so the node holds off while Spark can't list them. */
    val sparkSendHashes: List<String> = listOf(),
    /** Invoice expiry in epoch seconds of the [sparkSendHashes] that know it. */
    val sparkSendExpiries: Map<String, Long> = mapOf(),
    /**
     * Payment hashes of the unexpired Spark invoices this wallet created, with their expiry in epoch seconds, which
     * the wallet refuses to pay: such an invoice names only Spark's provider, so nothing in it tells whose it is.
     */
    val sparkOwnInvoices: Map<String, Long> = mapOf(),
    /**
     * Spark's sends whose outcome it didn't report, by hash, with when they started in epoch seconds, kept across a
     * restart until Spark settles them.
     */
    val sparkUncertainSends: Map<String, Long> = mapOf(),
    /**
     * The idempotency key each of the [sparkUncertainSends] passed, which Spark keeps as that attempt's payment id, so
     * only its own outcome settles it. A hold without one waits for a paid attempt or its invoice's expiry.
     */
    val sparkSendAttemptIds: Map<String, String> = mapOf(),
    /** The latest attempt at each invoice Spark sent, by hash, whose number picks the attempt's idempotency key. */
    val sparkSendAttempts: Map<String, SparkSendAttempt> = mapOf(),
    /**
     * Payment ids of Spark send attempts whose own failure a failed Activity write still has to save over an earlier
     * attempt's row, kept across a restart until it saves.
     */
    val sparkUnsavedOwnFailures: Set<String> = setOf(),
    /** Hashes of the Lightning sends the node started, so Spark holds off while the node can't list them. */
    val ldkSendHashes: List<String> = listOf(),
    /** Invoice expiry in epoch seconds of the [ldkSendHashes] that know it. */
    val ldkSendExpiries: Map<String, Long> = mapOf(),
    /**
     * The [ldkSendHashes] whose last send may have gone out without the node's word on it, kept before the node gets
     * it until the node took or refused it. The node can still show the failure of the one before it, so only its own
     * record ends this otherwise, see [isLdkSendUncertain]. The backup holds them too, as an outdated one only keeps a
     * send open.
     */
    val ldkUncertainSends: Set<String> = setOf(),
    /**
     * Set once the node's own list has filled [ldkSendHashes], as node sends made before hashes were kept carry none
     * there. Until then an unlistable node holds every Spark send.
     */
    val ldkSendHashesSeeded: Boolean = false,
    /**
     * When a metadata restore brought back [sparkSendHashes], in epoch seconds, until Spark's synced list fills them,
     * as the backup can predate a send Spark made. Null on an install that was never restored.
     */
    val sparkHistoryUnseededSince: Long? = null,
    /**
     * When a metadata restore brought back [ldkSendHashes], in epoch seconds, until the node's own list fills them:
     * while the node can't list its payments, Spark holds off invoices created before it. Null when never restored.
     */
    val ldkHistoryUnseededSince: Long? = null,
    /**
     * When the wallet was restored, in epoch seconds. Spark's list can lack a send it made before then even after a
     * sync, so both rails refuse a still-valid invoice created before it that Spark hasn't listed as pending or paid,
     * unless the Spark operators show it unsent.
     */
    val sparkRestoredAt: Long? = null,
    /**
     * How many channels the node listed last on this install, unusable and closing ones too. Null while that isn't
     * known, as before the node first ran, after a wipe and after a restore. Written only when known, as the backup,
     * which leaves it out, never held it.
     */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val knownChannelCount: Int? = null,
    /**
     * When the last listing began, in epoch seconds, that left [ldkSendHashes] with every send the node shows as
     * pending or paid whose invoice can still be paid. Null while one can be missing: on an install that kept them
     * before this was known, after a wipe and after a restore. Written only when known, as the backup, which leaves
     * it out, never held it.
     */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val ldkSendHashesCompleteAt: Long? = null,
    /**
     * The [ldkSendHashes] whose last send the node said has failed, until one is sent again or listed as pending or
     * paid. Written only when there are any, as the backup leaves them out: a later send can be missing there.
     */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val ldkFailedSends: Set<String> = setOf(),
    /**
     * When the node's record of the failed send before each of the [ldkUncertainSends] last changed, in epoch seconds,
     * 0 without a record, by hash. One that lacks it, as from an older version, waits for a record that isn't failed.
     * Written only when there are any, as the backup leaves them out: an outdated one could end a later send.
     */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val ldkFailedBeforeUncertain: Map<String, Long> = mapOf(),
    /**
     * The height of the synced node's best block at the first listing that lacked each of the [ldkSendHashes] after its
     * send ended, by hash, see [LdkSendOutlook.isOver]. Written only when there are any, as the backup leaves them out:
     * a later send can be missing there.
     */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val ldkUnlistedSinceHeights: Map<String, Long> = mapOf(),
    /**
     * The invoice expiry in epoch seconds of each of the [ldkUncertainSends] that ended here because nothing can move
     * it anymore, by hash, so another phone's copy that still holds it doesn't start its wait again. One sent again
     * is no longer over. Written only when there are any, as the backup leaves them out: each phone judges this by its
     * own node.
     */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val ldkOverSends: Map<String, Long> = mapOf(),
    /**
     * The node's ID, which the recovery phrase sets, so it is known before the node runs. Null before it first ran and
     * after a wipe. Written only when known, as the backup leaves it out.
     */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val nodeId: String? = null,
) {
    fun isContactDetached(activityId: String, walletId: String): Boolean =
        scopedActivityId(walletId, activityId) in detachedActivityContacts

    /** The contact paid by a Paykit payment, a payment hash or txid, whose activity was not recorded yet. */
    fun paidContact(paymentId: String): String? = paykitPaymentContacts[paymentId.lowercase()]

    fun isActivityDeleted(activityId: String, walletId: String): Boolean =
        scopedActivityId(walletId, activityId) in deletedActivities ||
            walletId == WalletScope.default && activityId in deletedActivities

    /**
     * Whether the node's last send of [hash] may be out although the node has it as failed, by a record that last
     * changed at [failedAt]: the record is the one's before it unless it changed since. The node changes a failed
     * record only for another send.
     */
    fun isLdkSendUncertain(hash: String, failedAt: Long?): Boolean {
        if (hash !in ldkUncertainSends) return false
        val before = ldkFailedBeforeUncertain[hash]
        return before == null || failedAt == null || failedAt <= before
    }

    /**
     * With the [ldkUncertainSends] of the [stored] copy too, as another phone's send may be out without this one's node
     * knowing. What the node had before one isn't known here, so it is left unset. One that was over here stays ended
     * unless its invoice expires later than that one's. The same again changes nothing.
     */
    fun withUncertainSendsOf(stored: AppCacheData): AppCacheData {
        val held = stored.ldkUncertainSends.filterTo(mutableSetOf()) { hash ->
            val overExpiry = ldkOverSends[hash]
            hash in ldkUncertainSends || overExpiry == null || (stored.ldkSendExpiries[hash] ?: 0L) > overExpiry
        }
        val added = held - ldkUncertainSends
        val expiries = stored.ldkSendExpiries.filterKeys { it in held }
            .mapValues { (hash, expiresAt) -> maxOf(expiresAt, ldkSendExpiries[hash] ?: expiresAt) }
        return copy(
            ldkSendHashes = (ldkSendHashes + held).distinct(),
            ldkSendExpiries = ldkSendExpiries + expiries,
            ldkUncertainSends = ldkUncertainSends + held,
            ldkUnlistedSinceHeights = ldkUnlistedSinceHeights - added,
            ldkFailedSends = ldkFailedSends - added,
        )
    }

    /**
     * The cache without what only means something on this phone, which the backup leaves out and whose changes
     * schedule no upload: rates, balances, the receive invoice and its sheet, backup statuses, restore markers, the
     * number of channels, when the node's sends were complete, which failed, what the node had before the uncertain
     * ones, since when it lacks them and which are over, the node's ID and the deposits this install sent. The receive
     * address stays, since a restore keeps it out of reuse, and so does the Spark withdrawal in flight, which a
     * restored install needs to record and settle it.
     */
    fun withoutDeviceOnlyFields() = copy(
        cachedRates = listOf(),
        bolt11 = "",
        bolt11PaymentHash = "",
        bip21 = "",
        balance = null,
        usdtDisplayBalance = null,
        backupStatuses = mapOf(),
        backgroundReceive = null,
        sparkSentDeposits = mapOf(),
        sparkHistoryUnseededSince = null,
        ldkHistoryUnseededSince = null,
        sparkRestoredAt = null,
        knownChannelCount = null,
        ldkSendHashesCompleteAt = null,
        ldkFailedSends = setOf(),
        ldkFailedBeforeUncertain = mapOf(),
        ldkUnlistedSinceHeights = mapOf(),
        ldkOverSends = mapOf(),
        nodeId = null,
    )

    fun resetBip21() = copy(bip21 = "", bolt11 = "", bolt11PaymentHash = "", onchainAddress = "")

    fun invalidateReceiveLightningInvoice() = copy(bip21 = "", bolt11 = "", bolt11PaymentHash = "")

    fun invalidateReceiveOnchainAddress() = copy(bip21 = "", onchainAddress = "")
}

/**
 * An attempt at paying an invoice through Spark, the [attempt]th, of an invoice that expires at [expiresAt], sending
 * [amountSats] (null for one kept before amounts were).
 */
@Serializable
data class SparkSendAttempt(val attempt: Int, val expiresAt: Long, val amountSats: ULong? = null)

/**
 * A Lightning payment that funded a Pubky Swap paying a Paykit payment on-chain: the swap delivered [deliveredSats],
 * the rest of the payment was the swap's fee, and [note] is the payment's own note, empty for none.
 */
@Serializable
data class PaykitSwapHold(val deliveredSats: ULong, val note: String = "")

@Serializable
data class CachedUsdtBalance(
    val address: String,
    val network: String,
    val balance: ULong,
) {
    fun balanceFor(address: String, network: String): ULong? =
        balance.takeIf { this.address == address && this.network == network }
}
