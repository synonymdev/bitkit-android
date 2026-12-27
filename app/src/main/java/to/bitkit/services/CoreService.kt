package to.bitkit.services

import com.synonym.bitkitcore.AccountType
import com.synonym.bitkitcore.AccountUtxo
import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.ActivityFilter
import com.synonym.bitkitcore.ActivityTags
import com.synonym.bitkitcore.AddressType
import com.synonym.bitkitcore.BlocktankException
import com.synonym.bitkitcore.BtOrderState2
import com.synonym.bitkitcore.CJitStateEnum
import com.synonym.bitkitcore.ClosedChannelDetails
import com.synonym.bitkitcore.CrossChainTransferStatus
import com.synonym.bitkitcore.FeeRates
import com.synonym.bitkitcore.GetAddressResponse
import com.synonym.bitkitcore.GetAddressesResponse
import com.synonym.bitkitcore.IBtInfo
import com.synonym.bitkitcore.IBtOrder
import com.synonym.bitkitcore.IcJitEntry
import com.synonym.bitkitcore.LegacyRnCloseRecoveryScanResult
import com.synonym.bitkitcore.LegacyRnCloseRecoverySweepPreview
import com.synonym.bitkitcore.LightningActivity
import com.synonym.bitkitcore.LnurlPayData
import com.synonym.bitkitcore.OnchainActivity
import com.synonym.bitkitcore.OnchainWalletEvent
import com.synonym.bitkitcore.OnchainWalletEventKind
import com.synonym.bitkitcore.PaymentState
import com.synonym.bitkitcore.PaymentType
import com.synonym.bitkitcore.PreActivityMetadata
import com.synonym.bitkitcore.Scanner
import com.synonym.bitkitcore.SortDirection
import com.synonym.bitkitcore.ValidationResult
import com.synonym.bitkitcore.WordCount
import com.synonym.bitkitcore.addTags
import com.synonym.bitkitcore.deleteActivitiesByWalletId
import com.synonym.bitkitcore.deleteActivityById
import com.synonym.bitkitcore.deleteTransactionDetails
import com.synonym.bitkitcore.deriveOnchainDescriptor
import com.synonym.bitkitcore.getActivities
import com.synonym.bitkitcore.getActivityById
import com.synonym.bitkitcore.getActivityByTxId
import com.synonym.bitkitcore.getAllClosedChannels
import com.synonym.bitkitcore.getAllTransactionDetails
import com.synonym.bitkitcore.getAllUniqueTags
import com.synonym.bitkitcore.getCjitEntries
import com.synonym.bitkitcore.getInfo
import com.synonym.bitkitcore.getOrders
import com.synonym.bitkitcore.getTags
import com.synonym.bitkitcore.initDb
import com.synonym.bitkitcore.insertActivity
import com.synonym.bitkitcore.onchainBroadcastRawTx
import com.synonym.bitkitcore.onchainGetAddressInfo
import com.synonym.bitkitcore.prepareLegacyRnNativeSegwitRecoverySweep
import com.synonym.bitkitcore.removeTags
import com.synonym.bitkitcore.scanLegacyRnNativeSegwitRecoveryFunds
import com.synonym.bitkitcore.updateActivity
import com.synonym.bitkitcore.updateBlocktankUrl
import com.synonym.bitkitcore.upsertActivities
import com.synonym.bitkitcore.upsertActivity
import com.synonym.bitkitcore.upsertCjitEntries
import com.synonym.bitkitcore.upsertClosedChannels
import com.synonym.bitkitcore.upsertInfo
import com.synonym.bitkitcore.upsertOnchainActivityPreservingFeeRate
import com.synonym.bitkitcore.upsertOrders
import com.synonym.bitkitcore.upsertTransactionDetails
import com.synonym.bitkitcore.wipeAllDatabases
import io.ktor.client.request.get
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import org.lightningdevkit.ldknode.ChannelDetails
import org.lightningdevkit.ldknode.ConfirmationStatus
import org.lightningdevkit.ldknode.PaymentDetails
import org.lightningdevkit.ldknode.PaymentDirection
import org.lightningdevkit.ldknode.PaymentKind
import org.lightningdevkit.ldknode.PaymentStatus
import org.lightningdevkit.ldknode.TransactionDetails
import to.bitkit.async.ServiceQueue
import to.bitkit.data.AppCacheData
import to.bitkit.data.CacheStore
import to.bitkit.data.SettingsStore
import to.bitkit.env.Env
import to.bitkit.ext.amountSats
import to.bitkit.ext.channelId
import to.bitkit.ext.create
import to.bitkit.ext.latestSpendingTxid
import to.bitkit.ext.nowTimestamp
import to.bitkit.ext.rawId
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.walletId
import to.bitkit.models.ALL_ADDRESS_TYPES
import to.bitkit.models.DEFAULT_ADDRESS_TYPE
import to.bitkit.models.Network
import to.bitkit.models.WalletScope
import to.bitkit.models.addressTypeFromAddress
import to.bitkit.models.msatFloorOf
import to.bitkit.models.toAddressType
import to.bitkit.models.toCoreNetwork
import to.bitkit.models.toSettingsString
import to.bitkit.onchain.OnchainAccount
import to.bitkit.onchain.OnchainAddress
import to.bitkit.onchain.OnchainBackend
import to.bitkit.onchain.OnchainKeychain
import to.bitkit.onchain.OnchainOutpoint
import to.bitkit.onchain.OnchainPaidActivity
import to.bitkit.onchain.OnchainReader
import to.bitkit.onchain.OnchainSpender
import to.bitkit.onchain.OnchainStoredTransaction
import to.bitkit.onchain.toCoreDetails
import to.bitkit.repositories.PrivatePaykitContactResolver
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import to.bitkit.utils.RbfOriginalConfirmed
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlin.random.Random
import com.synonym.bitkitcore.TransactionDetails as BitkitCoreTransactionDetails
import com.synonym.bitkitcore.applyOnchainWalletEvents as coreApplyOnchainWalletEvents
import com.synonym.bitkitcore.getLnurlInvoiceForPayData as coreGetLnurlInvoiceForPayData
import com.synonym.bitkitcore.getTransactionDetails as getBitkitCoreTransactionDetails
import com.synonym.bitkitcore.markActivityAsSeen as coreMarkActivityAsSeen
import com.synonym.bitkitcore.recordRbfBoost as coreRecordRbfBoost

// region Core

@Singleton
class CoreService @Inject constructor(
    private val lightningService: LightningService,
    private val onchainBackend: OnchainBackend,
    private val onchainReader: OnchainReader,
    private val cacheStore: CacheStore,
    private val settingsStore: SettingsStore,
    private val privatePaykitContactResolver: Provider<PrivatePaykitContactResolver>,
) {
    internal var walletIndex: Int = 0
        private set

    val activity: ActivityService by lazy {
        ActivityService(
            coreService = this,
            cacheStore = cacheStore,
            lightningService = lightningService,
            onchainBackend = onchainBackend,
            onchainReader = onchainReader,
            settingsStore = settingsStore,
            privatePaykitContactResolver = privatePaykitContactResolver,
        )
    }
    val blocktank: BlocktankService by lazy {
        BlocktankService(coreService = this)
    }
    val onchain: OnchainService by lazy { OnchainService() }

    init {
        init()
    }

    private fun init(walletIndex: Int = 0) {
        this.walletIndex = walletIndex

        // Block queue until the init completes forcing any additional calls to wait for it
        ServiceQueue.CORE.blocking {
            runCatching {
                val result = initDb(Env.bitkitCoreStoragePath(walletIndex))
                Logger.info("bitkit-core database init: '$result'", context = TAG)
            }.onFailure {
                Logger.error("bitkit-core database init failed", it, context = TAG)
            }

            runCatching {
                val blocktankUrl = Env.blocktankApiUrl
                updateBlocktankUrl(newUrl = blocktankUrl)
                Logger.info("Blocktank URL updated to: '$blocktankUrl'", context = TAG)
            }.onFailure {
                Logger.error("Failed to update Blocktank URL", it, context = TAG)
            }
        }
    }

    suspend fun wipeData(): Result<Unit> = ServiceQueue.CORE.background {
        runCatching {
            activity.invalidatePaykitContactBackfill()
            val result = wipeAllDatabases()
            Logger.info("Core DB wipe: '$result'", context = TAG)
        }.onFailure {
            Logger.error("Core DB wipe error", it, context = TAG)
        }
    }

    suspend fun isAddressUsed(address: String): Boolean = ServiceQueue.CORE.background {
        com.synonym.bitkitcore.isAddressUsed(address = address) || getAllTransactionDetails().any { transaction ->
            transaction.outputs.any { it.scriptpubkeyAddress == address }
        }
    }

    /** Checks each address using activity matches and at most one stored transaction history read. */
    suspend fun getAddressUsage(addresses: Collection<String>): Map<String, Result<Boolean>> =
        ServiceQueue.CORE.background {
            val activityUsage = addresses.distinct().associateWith { address ->
                runSuspendCatching { com.synonym.bitkitcore.isAddressUsed(address = address) }
            }
            val unusedAddresses = activityUsage.filterValues { it.getOrNull() == false }.keys
            if (unusedAddresses.isEmpty()) return@background activityUsage

            val usedOutputAddresses = runSuspendCatching { usedTransactionOutputAddresses(unusedAddresses) }
            activityUsage.mapValues { (address, usage) ->
                if (usage.getOrNull() == false) usedOutputAddresses.map { address in it } else usage
            }
        }

    private fun usedTransactionOutputAddresses(addresses: Set<String>): Set<String> =
        getAllTransactionDetails().asSequence()
            .flatMap { it.outputs.asSequence() }
            .mapNotNull { it.scriptpubkeyAddress }
            .filter { it in addresses }
            .toSet()

    suspend fun decode(input: String): Scanner = ServiceQueue.CORE.background {
        com.synonym.bitkitcore.decode(input)
    }

    suspend fun validateBitcoinAddress(address: String): ValidationResult = ServiceQueue.CORE.background {
        com.synonym.bitkitcore.validateBitcoinAddress(address)
    }

    suspend fun getLnurlInvoiceForPayData(
        data: LnurlPayData,
        amountMsats: ULong,
        comment: String? = null,
    ): String = ServiceQueue.CORE.background {
        coreGetLnurlInvoiceForPayData(data, amountMsats, comment)
    }

    companion object {
        private const val TAG = "CoreService"
    }
}

// endregion

// region Activity
private const val CHUNK_SIZE = 50
private const val HW_PENDING_SEND_GRACE_PERIOD_SECONDS = 86_400L

/**
 * Outcome of replacing a hardware wallet's on-chain snapshot.
 *
 * @param activities the wallet's activities after the replacement.
 * @param removedActivities whether any stale activity was deleted. Deletions cascade to that activity's
 * tags, so callers that mirror tags elsewhere only need to react when this is true.
 */
data class HwSnapshotResult(
    val activities: List<Activity>,
    val removedActivities: Boolean,
)

internal data class HwSnapshotMerge(
    val toDelete: List<Activity.Onchain>,
    val toUpsert: List<Activity>,
)

/**
 * Builds the delete/upsert plan for a hardware wallet's on-chain snapshot.
 *
 * Recent pending sends remain during the watcher's eventual-consistency window. Their persisted
 * creation timestamp keeps that protection across process restarts.
 *
 * @param transferChannelIdsByFundingTxId funding tx id to channel id for transfers Bitkit recorded
 * itself. Re-pairing a wallet that was removed leaves nothing to carry forward, because removal
 * deleted its activities, and [to.bitkit.repositories.TransferRepo.syncTransferStates] only re-marks
 * transfers that are still unsettled, so a completed transfer would come back from the watcher as a
 * plain send. The funding tx id is still recorded against the Bitkit-side transfer, which removal
 * does not touch. Has no default so a caller cannot drop the recovery silently.
 */
internal fun mergeHwSnapshot(
    existing: List<Activity.Onchain>,
    incoming: List<Activity>,
    currentTimestamp: ULong,
    transferChannelIdsByFundingTxId: Map<String, String>,
): HwSnapshotMerge {
    val incomingIds = incoming.map { it.rawId() }.toSet()
    val toDelete = existing.filter {
        !it.v1.isTransfer &&
            !it.v1.isRecentPendingSend(currentTimestamp) &&
            it.v1.id !in incomingIds
    }
    val existingByTxId = existing.associateBy { it.v1.txId }
    val toUpsert = incoming.map { activity ->
        val onchain = activity as? Activity.Onchain ?: return@map activity
        val merged = onchain.v1
            .mergedWith(existingByTxId[onchain.v1.txId]?.v1)
            .withRecoveredTransfer(transferChannelIdsByFundingTxId[onchain.v1.txId])
        Activity.Onchain(merged)
    }
    return HwSnapshotMerge(toDelete = toDelete, toUpsert = toUpsert)
}

private fun OnchainActivity.isRecentPendingSend(currentTimestamp: ULong): Boolean {
    val createdAt = createdAt ?: return false
    if (txType != PaymentType.SENT || confirmed || !doesExist) return false
    val age = (currentTimestamp.toLong() - createdAt.toLong()).coerceAtLeast(0)
    return age <= HW_PENDING_SEND_GRACE_PERIOD_SECONDS
}

private fun OnchainActivity.mergedWith(stored: OnchainActivity?): OnchainActivity = when (stored) {
    null -> this
    else -> copy(
        isTransfer = isTransfer || stored.isTransfer,
        channelId = channelId ?: stored.channelId,
        transferTxId = transferTxId ?: stored.transferTxId,
        contact = contact ?: stored.contact,
        seenAt = seenAt ?: stored.seenAt,
    )
}

private fun OnchainActivity.withRecoveredTransfer(recoveredChannelId: String?): OnchainActivity =
    when {
        isTransfer || recoveredChannelId == null -> this
        else -> copy(isTransfer = true, channelId = channelId ?: recoveredChannelId)
    }

/**
 * Applies the latest LDK payment details to a stored Lightning activity.
 *
 * A retry of the same invoice reuses the payment hash, so the stored row must take the final
 * attempt's amount, fee and preimage. Missing values keep the stored ones. The stored message is
 * never replaced, because LDK reports a description-hash invoice's hash as its description.
 */
internal fun LightningActivity.withPaymentUpdate(
    payment: PaymentDetails,
    kind: PaymentKind.Bolt11,
    state: PaymentState,
    contact: String?,
): LightningActivity = copy(
    value = payment.amountSats ?: value,
    fee = payment.feePaidMsat?.let { msatFloorOf(it) } ?: fee,
    preimage = kind.preimage ?: preimage,
    updatedAt = payment.latestUpdateTimestamp,
    status = state,
    contact = contact,
)

/**
 * Applies a pending LNURL-pay comment as the stored Lightning activity message.
 *
 * The comment replaces only an empty message or the [description] LDK reported, which for a
 * description-hash invoice is the hash itself. A comment is stored only for invoices without a
 * direct description, so an invoice's own description is never replaced.
 */
internal fun LightningActivity.withPendingMessage(
    pendingMessage: String?,
    description: String?,
): LightningActivity {
    if (pendingMessage.isNullOrBlank()) return this
    if (message.isNotEmpty() && message != description) return this
    return copy(message = pendingMessage)
}

/**
 * Applies [note], a payment note another device on the same wallet backed up, as the stored Lightning activity message.
 *
 * The note replaces only an empty message or the description hash LDK reports as a description-hash invoice's
 * message, so an invoice's own description is kept, and a stored note that is itself such a hash is no note.
 */
internal fun LightningActivity.withStoredNote(note: String): LightningActivity {
    if (note.isBlank() || note.isDescriptionHash()) return this
    if (message.isNotEmpty() && !message.isDescriptionHash()) return this
    return copy(message = note)
}

/**
 * This USDT send from Spending with the settled delivery another device backed up in [stored], or null when [stored]
 * settles nothing this row still holds open: a delivery pending, or missing, here takes the stored settled delivery,
 * its status, delivered amount and transaction, and never the reverse; one settled here takes the payment status and
 * the delivered amount or transaction it still lacks.
 */
internal fun LightningActivity.withSettledUsdtDelivery(stored: LightningActivity): LightningActivity? {
    if (txType != PaymentType.SENT || !invoice.lowercase().startsWith("ethereum:")) return null
    val delivery = stored.crossChain?.takeIf { it.status !in OPEN_DELIVERY } ?: return null
    val own = crossChain
    if (own != null && own.orderId != delivery.orderId) return null
    val merged = if (own == null || own.status in OPEN_DELIVERY) {
        delivery.copy(sourcePubkey = delivery.sourcePubkey ?: own?.sourcePubkey)
    } else {
        own.copy(
            deliveredAmount = own.deliveredAmount ?: delivery.deliveredAmount,
            txHash = own.txHash ?: delivery.txHash,
        )
    }
    return copy(crossChain = merged, status = if (status == PaymentState.PENDING) stored.status else status)
        .takeIf { it != this }
}

private val OPEN_DELIVERY = setOf(CrossChainTransferStatus.PENDING, CrossChainTransferStatus.REFUND_NEEDED)

private val DESCRIPTION_HASH = Regex("[0-9a-f]{64}")

private fun String.isDescriptionHash() = DESCRIPTION_HASH.matches(this)

// ldk-node's ids were the txid with its bytes in reverse
private fun AppCacheData.isOnchainActivityDeleted(txid: String, walletId: String): Boolean =
    isActivityDeleted(txid, walletId) || isActivityDeleted(txid.chunked(2).reversed().joinToString(""), walletId)

/**
 * Applies an on-chain confirmation state to the stored activity.
 *
 * A block time earlier than the first-seen [OnchainActivity.timestamp] moves the timestamp down to it,
 * so `confirmTimestamp >= timestamp` holds as bitkit-core requires.
 */
internal fun OnchainActivity.withConfirmation(
    isConfirmed: Boolean,
    confirmTimestamp: ULong?,
): OnchainActivity = copy(
    confirmed = isConfirmed,
    confirmTimestamp = confirmTimestamp,
    timestamp = if (confirmTimestamp != null && confirmTimestamp < timestamp) confirmTimestamp else timestamp,
)

class ActivityService(
    @Suppress("unused") private val coreService: CoreService, // used to ensure CoreService inits first
    private val cacheStore: CacheStore,
    private val lightningService: LightningService,
    private val onchainBackend: OnchainBackend,
    private val onchainReader: OnchainReader,
    private val settingsStore: SettingsStore,
    private val privatePaykitContactResolver: Provider<PrivatePaykitContactResolver>,
) {
    private val defaultWalletId = WalletScope.default
    private var paykitActivityRevision = 0L
    private var lastPaykitContactBackfill: PaykitContactBackfillState? = null

    private data class PaykitContactBackfillState(
        val associations: PrivatePaykitContactResolver.ReceiptSnapshot,
        val activityRevision: Long,
    )

    private suspend fun <T> withReceiptOperation(
        block: suspend (PrivatePaykitContactResolver.Receipt) -> T,
    ): T = privatePaykitContactResolver.get().withReceiptOperation(block)

    internal suspend fun invalidatePaykitContactBackfill() = ServiceQueue.CORE.background {
        paykitActivityRevision++
    }

    suspend fun removeAll() {
        ServiceQueue.CORE.background {
            invalidatePaykitContactBackfill()
            // Get all activities and delete them one by one
            val activities = getActivities(
                walletId = null,
                filter = ActivityFilter.ALL,
                txType = null,
                tags = null,
                search = null,
                minDate = null,
                maxDate = null,
                limit = null,
                sortDirection = null,
            )
            for (activity in activities) {
                when (activity) {
                    is Activity.Lightning -> deleteActivityById(activity.v1.walletId, activity.v1.id)
                    is Activity.Onchain -> deleteActivityById(activity.v1.walletId, activity.v1.id)
                }
            }
        }
    }

    suspend fun deleteByWalletId(walletId: String): UInt = ServiceQueue.CORE.background {
        invalidatePaykitContactBackfill()
        deleteActivitiesByWalletId(walletId)
    }

    suspend fun insert(activity: Activity) = ServiceQueue.CORE.background {
        invalidatePaykitContactBackfill()
        insertActivity(activity)
    }

    suspend fun upsert(activity: Activity) = ServiceQueue.CORE.background {
        invalidatePaykitContactBackfill()
        upsertActivity(activity)
    }

    suspend fun recordRbfBoost(
        originalActivityId: String,
        replacementTxId: String,
        feeRate: ULong,
        walletId: String = defaultWalletId,
    ) = ServiceQueue.CORE.background {
        val original = getActivityById(walletId, originalActivityId) as? Activity.Onchain
        if (original?.v1?.confirmed == true) throw RbfOriginalConfirmed()
        invalidatePaykitContactBackfill()
        coreRecordRbfBoost(walletId, originalActivityId, replacementTxId, feeRate)
    }

    suspend fun upsertList(activities: List<Activity>) = ServiceQueue.CORE.background {
        invalidatePaykitContactBackfill()
        upsertActivities(activities)
    }

    /**
     * Inserts the [activities] this database does not hold yet, reading and writing in one Core-queue step, so a row a
     * payment sync stores meanwhile is never written over with an older copy.
     */
    suspend fun insertMissing(activities: List<Activity>) = ServiceQueue.CORE.background {
        val missing = activities.filter { getActivityById(walletId = it.walletId(), activityId = it.rawId()) == null }
        if (missing.isEmpty()) return@background
        invalidatePaykitContactBackfill()
        upsertActivities(missing)
    }

    /**
     * Replaces the complete persisted on-chain snapshot for [walletId].
     *
     * Callers must merge every watcher for the wallet before invoking this method. The current
     * hardware-wallet integration has one supported watcher address type per wallet.
     *
     * [transferChannelIdsByFundingTxId] carries the Bitkit-side transfer records used to recover
     * transfer metadata for transactions that have no stored activity left, e.g. after re-pairing a
     * removed device. Pass an empty map when none are known.
     */
    suspend fun replaceHwSnapshot(
        walletId: String,
        activities: List<Activity>,
        transactionDetails: List<BitkitCoreTransactionDetails>,
        transferChannelIdsByFundingTxId: Map<String, String>,
    ): HwSnapshotResult = ServiceQueue.CORE.background {
        invalidatePaykitContactBackfill()
        val existingActivities = getActivities(
            walletId = walletId,
            filter = ActivityFilter.ONCHAIN,
            txType = null,
            tags = null,
            search = null,
            minDate = null,
            maxDate = null,
            limit = null,
            sortDirection = null,
        ).filterIsInstance<Activity.Onchain>()
        val merge = mergeHwSnapshot(
            existing = existingActivities,
            incoming = activities,
            currentTimestamp = nowTimestamp().epochSecond.toULong(),
            transferChannelIdsByFundingTxId = transferChannelIdsByFundingTxId,
        )
        merge.toDelete.forEach {
            deleteActivityById(walletId = walletId, activityId = it.v1.id)
            deleteTransactionDetails(walletId = walletId, txId = it.v1.txId)
        }

        if (merge.toUpsert.isNotEmpty()) upsertActivities(merge.toUpsert)
        if (transactionDetails.isNotEmpty()) upsertTransactionDetails(transactionDetails)
        HwSnapshotResult(
            activities = getActivities(
                walletId = walletId,
                filter = ActivityFilter.ONCHAIN,
                txType = null,
                tags = null,
                search = null,
                minDate = null,
                maxDate = null,
                limit = null,
                sortDirection = null,
            ),
            removedActivities = merge.toDelete.isNotEmpty(),
        )
    }

    suspend fun getWalletIds(): Set<String> = ServiceQueue.CORE.background {
        getActivities(
            walletId = null,
            filter = null,
            txType = null,
            tags = null,
            search = null,
            minDate = null,
            maxDate = null,
            limit = null,
            sortDirection = null,
        ).map { it.walletId() }.toSet()
    }

    suspend fun getTransactionDetails(
        txid: String,
        walletId: String = defaultWalletId,
    ): BitkitCoreTransactionDetails? {
        val cached = ServiceQueue.CORE.background {
            getBitkitCoreTransactionDetails(walletId = walletId, txId = txid)
        }
        // A row without inputs and outputs is no transaction: [rewriteOnchainEventDetails] can leave one when the
        // app dies half way. It counts as missing, so that the real one is fetched.
        if (cached != null && (cached.inputs.isNotEmpty() || cached.outputs.isNotEmpty())) return cached
        if (walletId != defaultWalletId || txid.length != 64 ||
            txid.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }
        ) {
            return cached
        }
        return onchainReader.transactionDetails(txid, coreService.walletIndex) ?: cached
    }

    suspend fun getActivity(id: String, walletId: String = defaultWalletId): Activity? = ServiceQueue.CORE.background {
        getActivityById(walletId = walletId, activityId = id)
    }

    suspend fun getOnchainActivityByTxId(
        txId: String,
        walletId: String = defaultWalletId,
    ): OnchainActivity? = ServiceQueue.CORE.background {
        getActivityByTxId(walletId = walletId, txId = txId)
    }

    /**
     * Received and still existing only: the channel's funding send carries the same channel ID, and a receipt that left
     * the mempool, such as a cooperative close a force close replaced, is no sign of a sweep.
     */
    suspend fun hasOnchainActivityForChannel(channelId: String): Boolean =
        channelReceipts(channelId).any { it.doesExist }

    /** The channel's close receipt left the mempool and no other receipt exists, as when a force close replaces it. */
    suspend fun isChannelCloseEvicted(channelId: String): Boolean {
        val receipts = channelReceipts(channelId)
        return receipts.isNotEmpty() && receipts.none { it.doesExist }
    }

    private suspend fun channelReceipts(channelId: String): List<OnchainActivity> =
        get(
            filter = ActivityFilter.ONCHAIN,
            txType = PaymentType.RECEIVED,
            limit = 50u,
            sortDirection = SortDirection.DESC,
        ).mapNotNull { (it as? Activity.Onchain)?.v1 }
            .filter { it.channelId == channelId && it.txType == PaymentType.RECEIVED }

    suspend fun hasOnchainActivityForTxid(txid: String): Boolean =
        getOnchainActivityByTxId(txid) != null

    suspend fun get(
        walletId: String? = defaultWalletId,
        filter: ActivityFilter? = null,
        txType: PaymentType? = null,
        tags: List<String>? = null,
        search: String? = null,
        minDate: ULong? = null,
        maxDate: ULong? = null,
        limit: UInt? = null,
        sortDirection: SortDirection? = null,
    ): List<Activity> = ServiceQueue.CORE.background {
        getActivities(
            walletId = walletId,
            filter = filter,
            txType = txType,
            tags = tags,
            search = search,
            minDate = minDate,
            maxDate = maxDate,
            limit = limit,
            sortDirection = sortDirection,
        )
    }

    suspend fun update(id: String, activity: Activity) = ServiceQueue.CORE.background {
        invalidatePaykitContactBackfill()
        updateActivity(activityId = id, activity = activity)
    }

    suspend fun backfillPaykitContacts(): Boolean = withReceiptOperation { receipt ->
        ServiceQueue.CORE.background {
            receipt.requireCurrent()
            val associations = receipt.snapshot ?: return@background false
            val snapshot = PaykitContactBackfillState(associations, paykitActivityRevision)
            if (snapshot == lastPaykitContactBackfill) return@background false
            val activities = getActivities(
                walletId = null,
                filter = ActivityFilter.ALL,
                txType = PaymentType.RECEIVED,
                tags = null,
                search = null,
                minDate = null,
                maxDate = null,
                limit = null,
                sortDirection = null,
            )
            var changed = false
            var complete = true
            for (activity in activities) {
                val attached = attachPaykitContact(activity, receipt)
                complete = complete && attached.isComplete
                changed = changed || attached.isChanged
            }
            receipt.commit {
                if (complete && receipt.associationsComplete && paykitActivityRevision == snapshot.activityRevision) {
                    lastPaykitContactBackfill = snapshot
                }
            }
            changed
        }
    }

    /**
     * Gives the received on-chain payment [txid] its contact, when it was paid to an address reserved for one. True
     * when the activity changed. One look, not the whole list as [backfillPaykitContacts].
     */
    suspend fun attachPaykitContact(txid: String): Boolean = withReceiptOperation { receipt ->
        ServiceQueue.CORE.background {
            receipt.requireCurrent()
            if (receipt.snapshot == null) return@background false
            val activity = getActivityByTxId(walletId = defaultWalletId, txId = txid) ?: return@background false
            attachPaykitContact(Activity.Onchain(activity), receipt).isChanged
        }
    }

    private class AttachedContact(val isComplete: Boolean, val isChanged: Boolean)

    private suspend fun attachPaykitContact(
        activity: Activity,
        receipt: PrivatePaykitContactResolver.Receipt,
    ): AttachedContact {
        val (contact, hydrated) = receivedPaykitContact(activity, receipt)
        var isLatest = true
        var isChanged = false
        receipt.requireCurrent()
        val cache = cacheStore.data.first()
        receipt.commit {
            val latest = getActivityById(walletId = activity.walletId(), activityId = activity.rawId())
            if (latest != activity) {
                isLatest = false
            } else if (contact != null && !cache.isContactDetached(activity.rawId(), activity.walletId()) &&
                !cache.isActivityDeleted(activity.rawId(), activity.walletId())
            ) {
                val updated = when (activity) {
                    is Activity.Lightning -> Activity.Lightning(activity.v1.copy(contact = contact))
                    is Activity.Onchain -> Activity.Onchain(activity.v1.copy(contact = contact))
                }
                updateActivity(activityId = activity.rawId(), activity = updated)
                isChanged = true
            }
        }
        return AttachedContact(isComplete = hydrated && isLatest, isChanged = isChanged)
    }

    private suspend fun receivedPaykitContact(
        activity: Activity,
        receipt: PrivatePaykitContactResolver.Receipt,
    ): Pair<String?, Boolean> = when (activity) {
        is Activity.Lightning -> {
            val row = activity.v1
            if (row.contact != null || row.txType != PaymentType.RECEIVED || row.status == PaymentState.FAILED) {
                null to true
            } else {
                receipt.contactForInvoice(row.id) to true
            }
        }
        is Activity.Onchain -> {
            val row = activity.v1
            if (row.contact != null || row.txType != PaymentType.RECEIVED) {
                null to true
            } else {
                val details = getBitkitCoreTransactionDetails(walletId = row.walletId, txId = row.txId)
                val addresses = details?.outputs?.mapNotNull { it.scriptpubkeyAddress }.orEmpty()
                if (row.address !in addresses) {
                    null to false
                } else {
                    receipt.contactForAddresses(row.address, addresses) to true
                }
            }
        }
    }

    suspend fun delete(id: String, walletId: String = defaultWalletId): Boolean = ServiceQueue.CORE.background {
        invalidatePaykitContactBackfill()
        deleteActivityById(walletId = walletId, activityId = id)
    }

    suspend fun appendTags(
        toActivityId: String,
        tags: List<String>,
        walletId: String = defaultWalletId,
    ): Result<Unit> = runSuspendCatching {
        ServiceQueue.CORE.background {
            addTags(walletId = walletId, activityId = toActivityId, tags = tags)
        }
    }

    suspend fun dropTags(
        fromActivityId: String,
        tags: List<String>,
        walletId: String = defaultWalletId,
    ) = ServiceQueue.CORE.background {
        removeTags(walletId = walletId, activityId = fromActivityId, tags = tags)
    }

    suspend fun tags(forActivityId: String, walletId: String = defaultWalletId): List<String> =
        ServiceQueue.CORE.background {
            getTags(walletId = walletId, activityId = forActivityId)
        }

    suspend fun allPossibleTags(): List<String> = ServiceQueue.CORE.background {
        getAllUniqueTags()
    }

    suspend fun upsertTags(activityTags: List<ActivityTags>) = ServiceQueue.CORE.background {
        com.synonym.bitkitcore.upsertTags(activityTags)
    }

    suspend fun getAllActivitiesTags(): List<ActivityTags> = ServiceQueue.CORE.background {
        com.synonym.bitkitcore.getAllActivitiesTags()
    }

    /**
     * Reads what the activity backup holds in one Core-queue step that never suspends, so no payment sync writes an
     * activity or its tags between the reads.
     */
    suspend fun backupSnapshot(): ActivityBackupSnapshot = ServiceQueue.CORE.background {
        ActivityBackupSnapshot(
            activities = getActivities(
                walletId = defaultWalletId,
                filter = null,
                txType = null,
                tags = null,
                search = null,
                minDate = null,
                maxDate = null,
                limit = null,
                sortDirection = null,
            ),
            activityTags = com.synonym.bitkitcore.getAllActivitiesTags().filter { it.walletId == defaultWalletId },
            closedChannels = getAllClosedChannels(SortDirection.ASC),
        )
    }

    suspend fun getAllPreActivityMetadata(): List<PreActivityMetadata> = ServiceQueue.CORE.background {
        com.synonym.bitkitcore.getAllPreActivityMetadata()
    }

    suspend fun upsertPreActivityMetadata(list: List<PreActivityMetadata>) = ServiceQueue.CORE.background {
        com.synonym.bitkitcore.upsertPreActivityMetadata(list)
    }

    /**
     * Reads every pre-activity metadata row, writes the rows [merge] builds from them, and returns what changed, all
     * in one Core-queue step, so a tag added here meanwhile is never written over from an older read. [merge] gets
     * `applyToActivity`, which puts a row's tags onto the activity that already holds its payment, as Core does when
     * the payment arrives, and returns whether there was one.
     */
    suspend fun mergePreActivityMetadata(
        merge: (
            local: List<PreActivityMetadata>,
            applyToActivity: (PreActivityMetadata) -> Boolean,
        ) -> List<PreActivityMetadata>,
    ): PreActivityMetadataMerge = ServiceQueue.CORE.background {
        var applied = false
        val receipts by lazy {
            getActivities(
                walletId = WalletScope.default,
                filter = ActivityFilter.ONCHAIN,
                txType = PaymentType.RECEIVED,
                tags = null,
                search = null,
                minDate = null,
                maxDate = null,
                limit = null,
                sortDirection = null,
            ).mapNotNull { (it as? Activity.Onchain)?.v1 }
                .filter { it.doesExist }
        }

        // Hardware wallet tags travel as rows for activities both devices hold, so only default-wallet rows count.
        fun applyToActivity(row: PreActivityMetadata): Boolean {
            if (row.walletId != WalletScope.default) return false
            val activityId = listOfNotNull(row.paymentId, row.paymentHash)
                .firstOrNull { getActivityById(row.walletId, it) != null }
                ?: row.txId?.let { getActivityByTxId(row.walletId, it)?.id }
                ?: onlyReceiptAt(row, receipts)
                ?: return false
            val own = getTags(walletId = row.walletId, activityId = activityId)
            val added = row.tags.filter { it.isNotBlank() && it !in own }
            if (added.isEmpty()) return true
            // A failed write throws and fails the whole merge, so the stored copy is merged again later.
            addTags(walletId = row.walletId, activityId = activityId, tags = added)
            applied = true
            return true
        }
        val changed = merge(com.synonym.bitkitcore.getAllPreActivityMetadata(), ::applyToActivity)
        if (changed.isNotEmpty()) com.synonym.bitkitcore.upsertPreActivityMetadata(changed)
        PreActivityMetadataMerge(rowsChanged = changed.isNotEmpty(), tagsApplied = applied)
    }

    /**
     * Moves every pre-activity metadata row of [fromWalletId] onto [toWalletId] in one Core-queue step. A payment the
     * target wallet already holds gets the tags on its activity, as Core does when a payment arrives; a row the target
     * holds for the same payment gets them added. Hardware wallet rows are kept per payment, never per address.
     */
    suspend fun movePreActivityMetadata(fromWalletId: String, toWalletId: String): PreActivityMetadataMerge =
        ServiceQueue.CORE.background {
            val all = com.synonym.bitkitcore.getAllPreActivityMetadata()
            val moving = all.filter { it.walletId == fromWalletId }
            if (fromWalletId == toWalletId || moving.isEmpty()) {
                return@background PreActivityMetadataMerge(rowsChanged = false, tagsApplied = false)
            }
            val target = all.filter { it.walletId == toWalletId }
            val byPaymentId = target.associateBy { it.paymentId }
            val rows = mutableMapOf<String, PreActivityMetadata>()
            var applied = false
            for (row in moving) {
                val activityId = listOfNotNull(row.paymentId, row.paymentHash)
                    .firstOrNull { getActivityById(toWalletId, it) != null }
                    ?: row.txId?.let { getActivityByTxId(toWalletId, it)?.id }
                if (activityId != null) {
                    val own = getTags(walletId = toWalletId, activityId = activityId)
                    val added = row.tags.filter { it.isNotBlank() && it !in own }
                    if (added.isNotEmpty()) {
                        addTags(walletId = toWalletId, activityId = activityId, tags = added)
                        applied = true
                    }
                    continue
                }
                val base = rows[row.paymentId] ?: byPaymentId[row.paymentId] ?: row.copy(walletId = toWalletId)
                rows[base.paymentId] = base.copy(tags = (base.tags + row.tags).distinct())
            }
            if (rows.isNotEmpty()) com.synonym.bitkitcore.upsertPreActivityMetadata(rows.values.toList())
            moving.forEach {
                com.synonym.bitkitcore.deletePreActivityMetadata(walletId = fromWalletId, paymentId = it.paymentId)
            }
            PreActivityMetadataMerge(rowsChanged = true, tagsApplied = applied)
        }

    suspend fun addPreActivityMetadata(preActivityMetadata: PreActivityMetadata) = ServiceQueue.CORE.background {
        com.synonym.bitkitcore.addPreActivityMetadata(preActivityMetadata = preActivityMetadata)
    }

    suspend fun addPreActivityMetadataTags(paymentId: String, tags: List<String>) = ServiceQueue.CORE.background {
        com.synonym.bitkitcore.addPreActivityMetadataTags(
            walletId = defaultWalletId,
            paymentId = paymentId,
            tags = tags,
        )
    }

    suspend fun removePreActivityMetadataTags(paymentId: String, tags: List<String>) = ServiceQueue.CORE.background {
        com.synonym.bitkitcore.removePreActivityMetadataTags(
            walletId = defaultWalletId,
            paymentId = paymentId,
            tags = tags,
        )
    }

    suspend fun resetPreActivityMetadataTags(paymentId: String) = ServiceQueue.CORE.background {
        com.synonym.bitkitcore.resetPreActivityMetadataTags(walletId = defaultWalletId, paymentId = paymentId)
    }

    suspend fun getPreActivityMetadata(
        searchKey: String,
        searchByAddress: Boolean = false,
    ): PreActivityMetadata? = ServiceQueue.CORE.background {
        com.synonym.bitkitcore.getPreActivityMetadata(
            walletId = defaultWalletId,
            searchKey = searchKey,
            searchByAddress = searchByAddress,
        )
    }

    suspend fun deletePreActivityMetadata(paymentId: String) = ServiceQueue.CORE.background {
        com.synonym.bitkitcore.deletePreActivityMetadata(walletId = defaultWalletId, paymentId = paymentId)
    }

    suspend fun upsertClosedChannelList(closedChannels: List<ClosedChannelDetails>) = ServiceQueue.CORE.background {
        upsertClosedChannels(closedChannels)
    }

    suspend fun closedChannels(
        sortDirection: SortDirection,
    ): List<ClosedChannelDetails> = ServiceQueue.CORE.background {
        getAllClosedChannels(sortDirection)
    }

    suspend fun migrateBackupActivitiesJson(json: String): String = ServiceQueue.CORE.background {
        com.synonym.bitkitcore.migrateBackupActivitiesJson(json)
    }

    suspend fun migrateBackupActivityTagsJson(json: String): String = ServiceQueue.CORE.background {
        com.synonym.bitkitcore.migrateBackupActivityTagsJson(json)
    }

    suspend fun migrateBackupPreActivityMetadataJson(json: String): String = ServiceQueue.CORE.background {
        com.synonym.bitkitcore.migrateBackupPreActivityMetadataJson(json)
    }

    // region Events of the bitkit-core on-chain wallet

    /**
     * Applies the events of the bitkit-core on-chain wallet to the activities, in one database transaction. An
     * activity the user deleted is deleted again. Only `OnchainEventPump` calls it.
     */
    suspend fun applyOnchainWalletEvents(events: List<OnchainWalletEvent>, walletId: String = defaultWalletId) =
        ServiceQueue.CORE.background {
            coreApplyOnchainWalletEvents(walletId = walletId, events = events)
            if (events.isEmpty()) return@background
            paykitActivityRevision++
            val cache = cacheStore.data.first()
            if (cache.deletedActivities.isEmpty()) return@background
            // Every listed transaction and not only the new activities, so that a death before the delete is made
            // good when the events are read again
            events.filter { it.kind is OnchainWalletEventKind.Received || it.kind is OnchainWalletEventKind.Confirmed }
                .mapTo(mutableSetOf()) { it.txid }
                .filter { cache.isOnchainActivityDeleted(it, walletId) }
                .forEach { txid -> deleteActivityById(walletId = walletId, activityId = txid) }
        }

    /**
     * Writes the transaction-details row of [event]'s transaction again as it is stored. When none is stored it is
     * written from the event and deleted again, in the same turn of the queue. For the pump, which asks with it
     * whether the database takes a write after an event failed: it throws when the database does not.
     */
    suspend fun rewriteOnchainEventDetails(event: OnchainWalletEvent, walletId: String = defaultWalletId) {
        ServiceQueue.CORE.background {
            val stored = getBitkitCoreTransactionDetails(walletId = walletId, txId = event.txid)
            if (stored != null) {
                upsertTransactionDetails(listOf(stored))
            } else {
                val listed = when (val kind = event.kind) {
                    is OnchainWalletEventKind.Received -> kind.transaction
                    is OnchainWalletEventKind.Confirmed -> kind.transaction
                    else -> null
                }
                val probe = BitkitCoreTransactionDetails(
                    walletId = walletId,
                    txId = event.txid,
                    amountSats = listed?.amountSats ?: 0,
                    inputs = listed?.inputs.orEmpty(),
                    outputs = listed?.outputs.orEmpty(),
                )
                upsertTransactionDetails(listOf(probe))
                // bitkit-core's apply leaves the row out for some payments, so the probe must not leave one
                deleteTransactionDetails(walletId = walletId, txId = event.txid)
            }
            Unit
        }
    }

    /** The on-chain activities of [txids], by txid. An activity's id can be another value than its txid. */
    suspend fun onchainActivitiesByTxId(
        txids: Collection<String>,
        walletId: String = defaultWalletId,
    ): Map<String, OnchainActivity> = ServiceQueue.CORE.background {
        txids.distinct().mapNotNull { txid -> getActivityByTxId(walletId = walletId, txId = txid)?.let { txid to it } }
            .toMap()
    }

    /** The received payments that pay [address], with what each pays to it. */
    suspend fun onchainPaymentsTo(
        address: String,
        walletId: String = defaultWalletId,
    ): List<OnchainPaidActivity> {
        val received = get(walletId = walletId, filter = ActivityFilter.ONCHAIN)
            .mapNotNull { (it as? Activity.Onchain)?.v1 }
            .filter { it.txType == PaymentType.RECEIVED && it.doesExist }
        if (received.isEmpty()) return emptyList()
        val outputs = ServiceQueue.CORE.background { getAllTransactionDetails() }
            .filter { it.walletId == walletId }
            .associate { it.txId to it.outputs }
        return received.mapNotNull { payment ->
            val paid = outputs[payment.txId]?.takeIf { it.isNotEmpty() }
                ?.filter { it.scriptpubkeyAddress == address && it.value > 0 }?.sumOf { it.value }?.toULong()
                ?: payment.value.takeIf { payment.address == address } ?: 0uL
            OnchainPaidActivity(payment.txId, paid, isSeen = payment.seenAt != null).takeIf { paid > 0uL }
        }
    }

    /**
     * The inputs and outputs stored for [txid], or null when no row holds them. Only what is stored: the node is not
     * asked, and a row without inputs and outputs counts as missing. An output of a negative value makes the
     * transaction unreadable.
     */
    suspend fun storedOnchainTransaction(
        txid: String,
        walletId: String = defaultWalletId,
    ): OnchainStoredTransaction? = ServiceQueue.CORE.background {
        val details = getBitkitCoreTransactionDetails(walletId = walletId, txId = txid)
        details?.takeIf { it.inputs.isNotEmpty() && it.outputs.isNotEmpty() }
            ?.takeIf { it.outputs.all { output -> output.value >= 0 } }
            ?.let { row ->
                OnchainStoredTransaction(
                    inputs = row.inputs.map { OnchainOutpoint(it.txid, it.vout) },
                    outputs = row.outputs.map { OnchainSpender.Output(it.scriptpubkeyAddress, it.value.toULong()) },
                )
            }
    }

    /**
     * Marks the received payment of each parent as boosted by its child, given as (parent txid, child txid). A
     * parent that is no received payment, or already names the child, is left as it is.
     */
    suspend fun markReceivedBoostedBy(links: List<Pair<String, String>>, walletId: String = defaultWalletId) =
        ServiceQueue.CORE.background {
            for ((parentTxid, childTxid) in links) {
                val parent = getActivityByTxId(walletId = walletId, txId = parentTxid)
                    ?.takeIf { it.txType == PaymentType.RECEIVED && childTxid !in it.boostTxIds } ?: continue
                val boosted = parent.copy(isBoosted = true, boostTxIds = parent.boostTxIds + childTxid)
                updateActivity(activityId = parent.id, activity = Activity.Onchain(boosted))
            }
        }

    /**
     * Stores that the user was told about [activities], or never will be, and returns the ids it marked. bitkit-core
     * marks one activity per call and fails for one that is gone, so each is written on its own, in one turn of the
     * queue, and one that fails does not hold back the rest.
     */
    suspend fun markOnchainActivitiesSeen(activities: List<OnchainActivity>): Set<String> =
        ServiceQueue.CORE.background {
            val seenAt = nowTimestamp().epochSecond.toULong()
            val marked = activities.filter {
                runCatching { coreMarkActivityAsSeen(walletId = it.walletId, activityId = it.id, seenAt = seenAt) }
                    .isSuccess
            }
            if (marked.size < activities.size) {
                Logger.warn("Failed to mark '${activities.size - marked.size}' activities as seen", context = TAG)
            }
            marked.mapTo(mutableSetOf()) { it.id }
        }

    /**
     * Marks the incoming payments of [channelIdByTxId] as transfers: the close of the channel given, or a withdrawal
     * from Spending when none is. A payment to somebody else stays one.
     */
    suspend fun markOnchainTransfers(channelIdByTxId: Map<String, String?>, walletId: String = defaultWalletId) =
        ServiceQueue.CORE.background {
            channelIdByTxId.forEach { (txid, channelId) ->
                val activity = getActivityByTxId(walletId = walletId, txId = txid)
                    ?.takeIf { it.txType == PaymentType.RECEIVED } ?: return@forEach
                val marked = activity.copy(isTransfer = true, channelId = activity.channelId ?: channelId)
                if (marked != activity) updateActivity(activityId = activity.id, activity = Activity.Onchain(marked))
            }
        }

    /** The funding outputs of the closed channels on record, with their channel ids. */
    suspend fun closedChannelFundings(): Map<OnchainOutpoint, String> = closedChannels(SortDirection.DESC)
        .associate { OnchainOutpoint(it.fundingTxoTxid, it.fundingTxoIndex) to it.channelId }

    /** The on-chain activities of [walletId] that are unconfirmed and exist. */
    suspend fun unconfirmedOnchainActivities(walletId: String = defaultWalletId): List<OnchainActivity> =
        get(walletId = walletId, filter = ActivityFilter.ONCHAIN)
            .mapNotNull { (it as? Activity.Onchain)?.v1 }
            .filter { !it.confirmed && it.doesExist }

    /**
     * Hides [activities] as an evicted transaction is hidden, and leaves the rest of each as it is. One that changed
     * since it was read stays. Returns the txids it hid.
     */
    suspend fun markOnchainActivitiesRemoved(activities: List<OnchainActivity>): List<String> =
        ServiceQueue.CORE.background {
            val updatedAt = nowTimestamp().epochSecond.toULong()
            activities.mapNotNull { activity ->
                val stored = getActivityByTxId(walletId = activity.walletId, txId = activity.txId)
                    ?.takeIf { it.id == activity.id && !it.confirmed && it.doesExist } ?: return@mapNotNull null
                upsertOnchainActivityPreservingFeeRate(stored.copy(doesExist = false, updatedAt = updatedAt))
                stored.txId
            }.also { if (it.isNotEmpty()) paykitActivityRevision++ }
        }

    // endregion

    suspend fun handlePaymentEvent(paymentHash: String) = withReceiptOperation { receipt ->
        ServiceQueue.CORE.background {
            receipt.requireCurrent()
            val payments = lightningService.listPayments() ?: run {
                Logger.warn("No payments available for hash $paymentHash", context = TAG)
                return@background
            }
            receipt.requireCurrent()
            val payment = payments.firstOrNull { it.id == paymentHash }
            if (payment != null) {
                processSinglePayment(payment, false, emptyMap(), receipt)
            } else {
                syncReceiptPayments(payments, false, emptyMap(), receipt)
            }
        }
    }

    /** Capture wallet admission before obtaining the owner-specific payment list. */
    suspend fun syncLdkNodePaymentsToActivities(
        payments: suspend () -> List<PaymentDetails>,
        forceUpdate: Boolean = false,
        channelIdsByTxId: suspend (List<PaymentDetails>) -> Map<String, String> = { emptyMap() },
    ) = withReceiptOperation { receipt ->
        val capturedPayments = payments()
        receipt.requireCurrent()
        val channels = channelIdsByTxId(capturedPayments)
        receipt.requireCurrent()
        ServiceQueue.CORE.background {
            syncReceiptPayments(capturedPayments, forceUpdate, channels, receipt)
        }
    }

    private suspend fun syncReceiptPayments(
        payments: List<PaymentDetails>,
        forceUpdate: Boolean,
        channelIdsByTxId: Map<String, String>,
        receipt: PrivatePaykitContactResolver.Receipt,
    ) = coroutineScope {
        val allResults = mutableListOf<Result<String>>()
        payments.chunked(CHUNK_SIZE).forEach { chunk ->
            receipt.requireCurrent()
            val results = chunk.map { payment ->
                async {
                    runSuspendCatching {
                        processSinglePayment(payment, forceUpdate, channelIdsByTxId, receipt)
                        payment.id
                    }.onFailure { e ->
                        Logger.error("Error syncing payment with id: ${payment.id}:", e, context = TAG)
                    }
                }
            }.awaitAll()
            allResults.addAll(results)
        }
        receipt.requireCurrent()
        val (successful, failed) = allResults.partition { it.isSuccess }
        Logger.info("Synced ${successful.size} payments successfully, ${failed.size} failed", context = TAG)
    }

    private suspend fun processSinglePayment(
        payment: PaymentDetails,
        forceUpdate: Boolean,
        channelIdsByTxId: Map<String, String>,
        receipt: PrivatePaykitContactResolver.Receipt,
    ) {
        receipt.requireCurrent()
        val state = when (payment.status) {
            PaymentStatus.FAILED -> PaymentState.FAILED
            PaymentStatus.PENDING -> PaymentState.PENDING
            PaymentStatus.SUCCEEDED -> PaymentState.SUCCEEDED
        }

        when (val kind = payment.kind) {
            is PaymentKind.Onchain -> {
                val channelId = channelIdsByTxId[kind.txid]
                processOnchainPayment(
                    kind = kind,
                    payment = payment,
                    forceUpdate = forceUpdate,
                    channelId = channelId,
                    receipt = receipt,
                )
            }

            is PaymentKind.Bolt11 -> {
                processBolt11(kind = kind, payment = payment, state = state, receipt = receipt)
            }

            else -> Unit // Handle spontaneous payments if needed
        }
    }

    private suspend fun processBolt11(
        kind: PaymentKind.Bolt11,
        payment: PaymentDetails,
        state: PaymentState,
        receipt: PrivatePaykitContactResolver.Receipt,
    ) {
        // Skip pending inbound payments, just means an invoice was created
        if (
            payment.status == PaymentStatus.PENDING &&
            payment.direction == PaymentDirection.INBOUND
        ) {
            return
        }

        val pendingMessage = payment.id.takeIf { payment.direction == PaymentDirection.OUTBOUND }
            ?.let { cacheStore.data.first().pendingLightningMessages[it] }

        val resolvedContact = if (payment.direction == PaymentDirection.INBOUND && state != PaymentState.FAILED) {
            receipt.contactForInvoice(payment.id)
        } else {
            null
        }
        receipt.requireCurrent()
        val cache = cacheStore.data.first()
        val applied = receipt.commit {
            if (cache.isActivityDeleted(payment.id, defaultWalletId)) return@commit false
            val existing = getActivityById(walletId = defaultWalletId, activityId = payment.id) as? Activity.Lightning
            // A pending or failed update cannot undo success or end a pending Spark retry.
            if (existing?.v1?.status == PaymentState.SUCCEEDED && state != PaymentState.SUCCEEDED) return@commit false
            if (existing?.v1?.status == PaymentState.PENDING && state == PaymentState.FAILED &&
                payment.id.lowercase() in cache.sparkSendHashes
            ) {
                return@commit false
            }
            val contact = existing?.v1?.contact ?: resolvedContact.takeUnless {
                cache.isContactDetached(payment.id, defaultWalletId)
            }
            if (existing != null && (existing.v1.updatedAt ?: 0u) > payment.latestUpdateTimestamp &&
                existing.v1.status == state && !(existing.v1.contact == null && contact != null)
            ) {
                return@commit false
            }
            val ln = if (existing != null) {
                existing.v1.withPaymentUpdate(payment, kind, state, contact)
            } else {
                LightningActivity.create(
                    id = payment.id,
                    txType = payment.direction.toPaymentType(),
                    status = state,
                    value = payment.amountSats ?: 0u,
                    invoice = kind.bolt11 ?: "Loading...",
                    timestamp = payment.latestUpdateTimestamp,
                    fee = msatFloorOf(payment.feePaidMsat ?: 0u),
                    message = kind.description.orEmpty(),
                    preimage = kind.preimage,
                    contact = contact,
                    seenAt = null,
                )
            }.withPendingMessage(pendingMessage = pendingMessage, description = kind.description)
            if (existing != Activity.Lightning(ln)) paykitActivityRevision++
            if (existing != null) {
                updateActivity(activityId = payment.id, activity = Activity.Lightning(ln))
            } else {
                upsertActivity(Activity.Lightning(ln))
            }
            true
        }

        if (applied && pendingMessage != null) cacheStore.removePendingLightningMessage(payment.id)
    }

    /**
     * Applies a pending LNURL-pay comment to the Lightning activity for [paymentHash] if the row exists.
     *
     * The row is read and written with no suspension point in between, so on the single-threaded Core
     * queue no payment sync can write the same row from a stale snapshot. The pending comment is kept
     * when the row does not exist yet, so the payment sync applies it later.
     */
    suspend fun setLightningMessageIfEmpty(paymentHash: String, message: String) = ServiceQueue.CORE.background {
        val description = lightningService.listPayments()
            ?.firstOrNull { it.id == paymentHash }
            ?.let { (it.kind as? PaymentKind.Bolt11)?.description }
        val existing = getActivityById(walletId = defaultWalletId, activityId = paymentHash)
            as? Activity.Lightning ?: return@background
        val updated = existing.v1.withPendingMessage(pendingMessage = message, description = description)
        if (updated != existing.v1) {
            update(paymentHash, Activity.Lightning(updated))
        }
        cacheStore.removePendingLightningMessage(paymentHash)
    }

    /**
     * Stores [note], a payment note another device on the same wallet backed up, on the Lightning activity
     * [activityId] as [withStoredNote] allows. As in [setLightningMessageIfEmpty], the row is read and written in one
     * Core-queue step, so no payment sync writes it from an older read. Returns whether the note was stored.
     */
    suspend fun setStoredNoteIfEmpty(activityId: String, walletId: String, note: String): Boolean =
        ServiceQueue.CORE.background {
            val existing = getActivityById(walletId = walletId, activityId = activityId)
                as? Activity.Lightning ?: return@background false
            val updated = existing.v1.withStoredNote(note)
            if (updated == existing.v1) return@background false
            update(activityId, Activity.Lightning(updated))
            true
        }

    /**
     * Stores on the Lightning activity [stored] names the settled USDT delivery another device backed up, as
     * [withSettledUsdtDelivery] allows, read and written in one Core-queue step as in [setStoredNoteIfEmpty]. Returns
     * whether the delivery was stored.
     */
    suspend fun setStoredSettledUsdtDelivery(stored: LightningActivity): Boolean =
        ServiceQueue.CORE.background {
            val existing = getActivityById(walletId = stored.walletId, activityId = stored.id)
                as? Activity.Lightning ?: return@background false
            val updated = existing.v1.withSettledUsdtDelivery(stored) ?: return@background false
            update(stored.id, Activity.Lightning(updated))
            true
        }

    /**
     * Check pre-activity metadata for addresses in the transaction
     * Returns the first address found in pre-activity metadata that matches a transaction output
     */
    private suspend fun fetchTransactionDetails(txid: String): BitkitCoreTransactionDetails? = runCatching {
        ServiceQueue.CORE.background {
            getBitkitCoreTransactionDetails(walletId = defaultWalletId, txId = txid)
        }
    }.onFailure {
        Logger.warn("Failed to fetch stored transaction details for '$txid'", it, context = TAG)
    }.getOrNull()

    private suspend fun findAddressInPreActivityMetadata(details: BitkitCoreTransactionDetails): String? {
        val selectedType = settingsStore.data.first().selectedAddressType
        val outputsByPriority = details.outputs.sortedBy { output ->
            val address = output.scriptpubkeyAddress ?: return@sortedBy Int.MAX_VALUE
            val typeStr = address.addressTypeFromAddress() ?: return@sortedBy Int.MAX_VALUE
            if (typeStr == selectedType) 0 else 1
        }
        for (output in outputsByPriority) {
            val address = output.scriptpubkeyAddress ?: continue
            val metadata = coreService.activity.getPreActivityMetadata(
                searchKey = address,
                searchByAddress = true
            )
            if (metadata != null && metadata.isReceive) {
                return address
            }
        }
        return null
    }

    private suspend fun resolveAddressForInboundPayment(
        kind: PaymentKind.Onchain,
        payment: PaymentDetails,
        details: BitkitCoreTransactionDetails?,
        receipt: PrivatePaykitContactResolver.Receipt,
    ): String? {
        if (payment.direction != PaymentDirection.INBOUND) return null

        if (details == null) {
            Logger.verbose(
                "Skipped address resolution because transaction details are unavailable for '${kind.txid}'",
                context = TAG,
            )
            return null
        }

        val currentWalletAddress = cacheStore.data.first().onchainAddress
        val selectedAddressType = settingsStore.data.first().selectedAddressType.toAddressType() ?: DEFAULT_ADDRESS_TYPE

        return findAddressInPreActivityMetadata(details)
            ?: searchReceivingAddressWithLdk(
                details = details,
                value = payment.amountSats ?: 0u,
                currentWalletAddress = currentWalletAddress,
                selectedAddressType = selectedAddressType,
            )
            ?: findPrivateReservedAddress(details, receipt)
    }

    private suspend fun findPrivateReservedAddress(
        details: BitkitCoreTransactionDetails,
        receipt: PrivatePaykitContactResolver.Receipt,
    ): String? {
        for (output in details.outputs) {
            val address = output.scriptpubkeyAddress ?: continue
            if (receipt.isReservedReceiveAddress(address)) return address
        }
        return null
    }

    private suspend fun searchReceivingAddressWithLdk(
        details: BitkitCoreTransactionDetails,
        value: ULong,
        currentWalletAddress: String,
        selectedAddressType: AddressType,
    ): String? {
        if (currentWalletAddress.isNotBlank() && matchesTransaction(details, currentWalletAddress)) {
            return currentWalletAddress
        }

        val accounts = runSuspendCatching { onchainBackend.accounts() }
            .onFailure { Logger.warn("Failed to list onchain wallet accounts", it, context = TAG) }
            .getOrNull()
        val loadedPrimaryTypes = accounts?.filter { it.accountIndex == 0u }
            ?.map { it.addressType }?.toSet()
        val primaryTypes = prioritizedAddressTypes(selectedAddressType)
            .filter { loadedPrimaryTypes == null || it in loadedPrimaryTypes }

        for (isChange in listOf(false, true)) {
            for (addressType in primaryTypes) {
                searchReceivingAddressForType(
                    details = details,
                    value = value,
                    currentWalletAddress = currentWalletAddress,
                    addressType = addressType,
                    isChange = isChange,
                )?.let { return it }
            }
        }

        val companionAccounts = accounts.orEmpty().filter { it.accountIndex != 0u }
        for (isChange in listOf(false, true)) {
            for (account in companionAccounts) {
                searchReceivingAddressForType(
                    details = details,
                    value = value,
                    currentWalletAddress = "",
                    addressType = account.addressType,
                    isChange = isChange,
                    accountIndex = account.accountIndex,
                )?.let { return it }
            }
        }

        return null
    }

    private suspend fun searchReceivingAddressForType(
        details: BitkitCoreTransactionDetails,
        value: ULong,
        currentWalletAddress: String,
        addressType: AddressType,
        isChange: Boolean,
        accountIndex: UInt = 0u,
    ): String? {
        val addressTypeKey = addressType.toSettingsString().let {
            if (accountIndex == 0u) it else "$it:account:$accountIndex"
        }
        val endIndex = addressSearchEndIndex(lastUsedAddressSearchIndex(addressTypeKey, isChange))

        var index = 0
        var currentAddressBatch: Int? = null
        while (index < endIndex) {
            val count = minOf(ADDRESS_SEARCH_BATCH_SIZE, endIndex - index)
            val addressInfos = fetchAddressSearchBatch(
                addressType, isChange, index, count, addressTypeKey, accountIndex,
            ) ?: return null
            val addresses = addressInfos.map { it.address }

            if (
                currentWalletAddress.isNotBlank() &&
                currentAddressBatch == null &&
                currentWalletAddress in addresses
            ) {
                currentAddressBatch = index
            }

            findAddressSearchMatch(details, value, addresses)?.let {
                val matchedIndex = addressInfos.first { info -> info.address == it }.index.toInt()
                saveLastUsedAddressSearchIndex(addressTypeKey, isChange, matchedIndex)
                return it
            }

            if (shouldStopAfterCurrentAddressBatch(currentAddressBatch, index)) return null

            index += count
        }

        return null
    }

    private suspend fun fetchAddressSearchBatch(
        addressType: AddressType,
        isChange: Boolean,
        index: Int,
        count: Int,
        addressTypeKey: String,
        accountIndex: UInt,
    ): List<OnchainAddress>? {
        val scope = if (isChange) "change" else "receive"
        return runSuspendCatching {
            onchainBackend.addresses(
                account = OnchainAccount(addressType, accountIndex),
                keychain = if (isChange) OnchainKeychain.CHANGE else OnchainKeychain.RECEIVE,
                start = index.toUInt(),
                count = count.toUInt(),
            )
        }.onFailure {
            Logger.warn(
                "Skipping '$addressTypeKey' '$scope' address search batch '$index'",
                it,
                context = TAG,
            )
        }.getOrNull()
    }

    private fun findAddressSearchMatch(
        details: BitkitCoreTransactionDetails,
        value: ULong,
        addresses: List<String>,
    ): String? {
        val exactAddress = details.outputs
            .firstOrNull { it.value.toULong() == value }
            ?.scriptpubkeyAddress
        if (exactAddress != null && exactAddress in addresses) {
            return exactAddress
        }

        return addresses.firstOrNull { matchesTransaction(details, it) }
    }

    private fun matchesTransaction(details: BitkitCoreTransactionDetails, address: String): Boolean {
        return details.outputs.any { it.scriptpubkeyAddress == address }
    }

    private fun addressSearchEndIndex(lastUsed: Int?): Int {
        return lastUsed?.let {
            if (it > Int.MAX_VALUE - ADDRESS_SEARCH_WINDOW - 1) Int.MAX_VALUE else it + ADDRESS_SEARCH_WINDOW + 1
        } ?: ADDRESS_SEARCH_WINDOW
    }

    private fun shouldStopAfterCurrentAddressBatch(currentAddressBatch: Int?, index: Int): Boolean {
        val found = currentAddressBatch ?: return false
        val stopIndex = if (found > Int.MAX_VALUE - ADDRESS_SEARCH_BATCH_SIZE) {
            Int.MAX_VALUE
        } else {
            found + ADDRESS_SEARCH_BATCH_SIZE
        }
        return index >= stopIndex
    }

    private suspend fun lastUsedAddressSearchIndex(addressTypeKey: String, isChange: Boolean): Int? {
        val cache = cacheStore.data.first()
        return if (isChange) {
            cache.addressSearchLastUsedChangeIndexes[addressTypeKey]
        } else {
            cache.addressSearchLastUsedReceiveIndexes[addressTypeKey]
        }
    }

    private suspend fun saveLastUsedAddressSearchIndex(
        addressTypeKey: String,
        isChange: Boolean,
        index: Int,
    ) {
        cacheStore.update {
            if (isChange) {
                val updatedIndexes = it.addressSearchLastUsedChangeIndexes + (addressTypeKey to index)
                it.copy(
                    addressSearchLastUsedChangeIndexes = updatedIndexes,
                )
            } else {
                val updatedIndexes = it.addressSearchLastUsedReceiveIndexes + (addressTypeKey to index)
                it.copy(
                    addressSearchLastUsedReceiveIndexes = updatedIndexes,
                )
            }
        }
    }

    private fun prioritizedAddressTypes(selectedAddressType: AddressType): List<AddressType> {
        return listOf(selectedAddressType) + ALL_ADDRESS_TYPES.filter { it != selectedAddressType }
    }

    private data class ConfirmationData(
        val isConfirmed: Boolean,
        val confirmedTimestamp: ULong?,
        val timestamp: ULong,
    )

    private fun getConfirmationStatus(
        kind: PaymentKind.Onchain,
        timestamp: ULong,
    ): ConfirmationData {
        var isConfirmed = false
        var blockTimestamp: ULong? = null

        val status = kind.status
        if (status is ConfirmationStatus.Confirmed) {
            isConfirmed = true
            blockTimestamp = status.timestamp
        }

        return ConfirmationData(isConfirmed, blockTimestamp, timestamp)
    }

    private fun buildUpdatedOnchainActivity(
        existingActivity: Activity.Onchain,
        confirmationData: ConfirmationData,
        ldkValue: ULong,
        ldkFeeMsat: ULong,
        resolvedAddress: String?,
        contact: String?,
        channelId: String? = null,
    ): OnchainActivity {
        var preservedIsTransfer = existingActivity.v1.isTransfer
        var preservedChannelId = existingActivity.v1.channelId

        if ((preservedChannelId == null || !preservedIsTransfer) && channelId != null) {
            preservedChannelId = channelId
            preservedIsTransfer = true
        }

        val finalDoesExist = if (confirmationData.isConfirmed) true else existingActivity.v1.doesExist

        val preservedValue = if (existingActivity.v1.value > ldkValue) {
            existingActivity.v1.value
        } else {
            ldkValue
        }

        val ldkFeeSats = msatFloorOf(ldkFeeMsat)
        val updatedFee = if (existingActivity.v1.fee == 0uL && ldkFeeSats > 0uL) ldkFeeSats else existingActivity.v1.fee

        val updatedOnChain = existingActivity.v1.withConfirmation(
            isConfirmed = confirmationData.isConfirmed,
            confirmTimestamp = confirmationData.confirmedTimestamp,
        ).copy(
            doesExist = finalDoesExist,
            updatedAt = confirmationData.timestamp,
            isTransfer = preservedIsTransfer,
            channelId = preservedChannelId,
            address = resolvedAddress ?: existingActivity.v1.address,
            contact = contact ?: existingActivity.v1.contact,
            value = preservedValue,
            fee = updatedFee,
        )

        return updatedOnChain
    }

    private fun buildNewOnchainActivity(
        payment: PaymentDetails,
        kind: PaymentKind.Onchain,
        confirmationData: ConfirmationData,
        resolvedAddress: String?,
        contact: String?,
        channelId: String? = null,
    ): OnchainActivity {
        val isTransfer = channelId != null
        val paymentTimestamp = confirmationData.timestamp
        val blockTimestamp = confirmationData.confirmedTimestamp

        val activityTimestamp = if (blockTimestamp != null && blockTimestamp < paymentTimestamp) {
            blockTimestamp
        } else {
            paymentTimestamp
        }

        return OnchainActivity.create(
            id = payment.id,
            txType = payment.direction.toPaymentType(),
            txId = kind.txid,
            value = payment.amountSats ?: 0u,
            fee = msatFloorOf(payment.feePaidMsat ?: 0u),
            address = resolvedAddress ?: "Loading...",
            timestamp = activityTimestamp,
            confirmed = confirmationData.isConfirmed,
            isTransfer = isTransfer,
            confirmTimestamp = blockTimestamp,
            channelId = channelId,
            contact = contact,
            seenAt = null,
        )
    }

    private suspend fun processOnchainPayment(
        kind: PaymentKind.Onchain,
        payment: PaymentDetails,
        forceUpdate: Boolean,
        channelId: String? = null,
        transactionDetails: BitkitCoreTransactionDetails? = null,
        receipt: PrivatePaykitContactResolver.Receipt,
    ) {
        receipt.requireCurrent()
        val timestamp = payment.latestUpdateTimestamp
        val confirmationData = getConfirmationStatus(kind, timestamp)

        var resolvedChannelId = channelId

        // Check if this transaction is a channel transfer
        if (resolvedChannelId == null) {
            val foundChannelId = findChannelForTransaction(
                txid = kind.txid,
                direction = payment.direction,
                transactionDetails = transactionDetails
            )
            if (foundChannelId != null) {
                resolvedChannelId = foundChannelId
            }
        }

        val details = transactionDetails ?: payment.takeIf { it.direction == PaymentDirection.INBOUND }
            ?.let { fetchTransactionDetails(kind.txid) }
        val resolvedAddress = resolveAddressForInboundPayment(kind, payment, details, receipt)
        val resolvedContact = if (
            payment.direction == PaymentDirection.INBOUND && payment.status != PaymentStatus.FAILED &&
            !details?.outputs.isNullOrEmpty()
        ) {
            val contactCache = cacheStore.data.first()
            val snapshot =
                (getActivityById(walletId = defaultWalletId, activityId = payment.id) as? Activity.Onchain)?.v1
                    ?: getActivityByTxId(walletId = defaultWalletId, txId = kind.txid)
            if (
                snapshot?.contact != null ||
                contactCache.isContactDetached(snapshot?.id ?: payment.id, defaultWalletId)
            ) {
                null
            } else {
                receipt.contactForAddresses(
                    receivingAddress = resolvedAddress,
                    addresses = details.outputs.mapNotNull { it.scriptpubkeyAddress },
                )
            }
        } else {
            null
        }

        receipt.requireCurrent()
        val cache = cacheStore.data.first()
        receipt.commit {
            val existingActivity = getActivityById(walletId = defaultWalletId, activityId = payment.id)
                ?: getActivityByTxId(walletId = defaultWalletId, txId = kind.txid)?.let { Activity.Onchain(it) }
            val existingOnchainActivity = existingActivity as? Activity.Onchain
            if (existingOnchainActivity != null &&
                (existingOnchainActivity.v1.updatedAt ?: 0u) > payment.latestUpdateTimestamp &&
                !(existingOnchainActivity.v1.contact == null && payment.direction == PaymentDirection.INBOUND)
            ) {
                return@commit
            }
            val activityId = existingOnchainActivity?.v1?.id ?: payment.id
            val contact = existingOnchainActivity?.v1?.contact ?: resolvedContact.takeUnless {
                cache.isContactDetached(activityId, defaultWalletId)
            }

            val ldkValue = payment.amountSats ?: 0u
            val onChain = if (existingOnchainActivity != null) {
                buildUpdatedOnchainActivity(
                    existingActivity = existingOnchainActivity,
                    confirmationData = confirmationData,
                    ldkValue = ldkValue,
                    ldkFeeMsat = payment.feePaidMsat ?: 0u,
                    resolvedAddress = resolvedAddress,
                    contact = contact,
                    channelId = resolvedChannelId,
                )
            } else {
                buildNewOnchainActivity(
                    payment = payment,
                    kind = kind,
                    confirmationData = confirmationData,
                    resolvedAddress = resolvedAddress,
                    contact = contact,
                    channelId = resolvedChannelId,
                )
            }

            if (cache.isActivityDeleted(onChain.id, onChain.walletId) && !forceUpdate) {
                Logger.verbose("Activity ${onChain.id} was already deleted, skipping", context = TAG)
                return@commit
            }

            if (existingActivity != Activity.Onchain(onChain)) paykitActivityRevision++
            if (existingActivity is Activity.Onchain) {
                upsertOnchainActivityPreservingFeeRate(onChain)
            } else {
                upsertActivity(Activity.Onchain(onChain))
            }
        }
    }

    private fun PaymentDirection.toPaymentType(): PaymentType =
        if (this == PaymentDirection.OUTBOUND) PaymentType.SENT else PaymentType.RECEIVED

    // MARK: - Test Data Generation (regtest only)

    suspend fun generateRandomTestData(count: Int = 100) {
        if (Env.network != Network.REGTEST) {
            throw AppError(message = "Regtest only")
        }
        ServiceQueue.CORE.background {
            val timestamp = System.currentTimeMillis().toULong() / 1000u
            val possibleTags =
                listOf("coffee", "food", "shopping", "transport", "entertainment", "work", "friends", "family")
            val possibleMessages = listOf(
                "Coffee at Starbucks",
                "Lunch with friends",
                "Uber ride",
                "Movie tickets",
                "Groceries",
                "Work payment",
                "Gift for mom",
                "Split dinner bill",
                "Monthly rent",
                "Gym membership",
                "Very long invoice message to test truncation in list",
            )

            repeat(count) { i ->
                val isLightning = Random.nextBoolean()
                val value = (1000..1_000_000).random().toULong()
                val txTimestamp =
                    (timestamp.toLong() - (0..30L * 24 * 60 * 60).random()).toULong() // Random time in last 30 days
                val txType = if (Random.nextBoolean()) PaymentType.SENT else PaymentType.RECEIVED
                val status = when ((0..10).random()) {
                    in 0..7 -> PaymentState.SUCCEEDED // 80% chance
                    8 -> PaymentState.PENDING // 10% chance
                    else -> PaymentState.FAILED // 10% chance
                }

                val activity: Activity
                val id: String

                if (isLightning) {
                    id = "test-lightning-$i"
                    activity = Activity.Lightning(
                        LightningActivity.create(
                            id = id,
                            txType = txType,
                            status = status,
                            value = value,
                            invoice = "lnbc$value",
                            timestamp = txTimestamp,
                            fee = (1..1_000).random().toULong(),
                            message = possibleMessages.random(),
                            preimage = if (Random.nextBoolean()) "preimage$i" else null,
                        )
                    )
                } else {
                    id = "test-onchain-$i"
                    activity = Activity.Onchain(
                        OnchainActivity.create(
                            id = id,
                            txType = txType,
                            txId = "a".repeat(64), // Mock txid
                            value = value,
                            fee = (100..10_000).random().toULong(),
                            address = "bc1...$i",
                            timestamp = txTimestamp,
                            confirmed = Random.nextBoolean(),
                            feeRate = (1..100).random().toULong(),
                            isBoosted = Random.nextBoolean(),
                            isTransfer = Random.nextBoolean(),
                            confirmTimestamp = if (Random.nextBoolean()) txTimestamp + 3600.toULong() else null,
                            channelId = if (Random.nextBoolean()) "channel$i" else null,
                        )
                    )
                }

                // Insert activity
                insert(activity)

                // Add random tags
                val numTags = (0..3).random()
                if (numTags > 0) {
                    val tags = (0 until numTags).map { possibleTags.random() }
                    appendTags(id, tags)
                }
            }
        }
    }

    suspend fun createSentOnchainActivityFromSendResult(
        txid: String,
        address: String,
        amount: ULong,
        fee: ULong,
        feeRate: ULong,
        isTransfer: Boolean,
        channelId: String?,
        walletId: String = defaultWalletId,
    ) {
        ServiceQueue.CORE.background {
            runCatching {
                val existing = getOnchainActivityByTxId(txId = txid, walletId = walletId)
                if (existing != null) {
                    if (isTransfer) {
                        val updated = existing.copy(
                            isTransfer = true,
                            channelId = existing.channelId ?: channelId,
                        )
                        if (updated != existing) upsert(Activity.Onchain(updated))
                    }
                    Logger.debug("Activity already exists for txid $txid, skipping immediate creation", context = TAG)
                    return@background
                }
                val now = nowTimestamp().epochSecond.toULong()
                val onchain = OnchainActivity.create(
                    walletId = walletId,
                    id = txid,
                    txType = PaymentType.SENT,
                    txId = txid,
                    value = amount,
                    fee = fee,
                    feeRate = feeRate,
                    address = address,
                    confirmed = false,
                    isTransfer = isTransfer,
                    channelId = channelId,
                    timestamp = now,
                    createdAt = now,
                    updatedAt = 0u,
                    seenAt = now,
                )
                upsert(Activity.Onchain(onchain))
                Logger.info("Created sent onchain activity for txid $txid from send result", context = TAG)
            }.onFailure {
                Logger.error("Failed to create sent onchain activity for txid $txid", it, context = TAG)
            }
        }
    }

    /** Apply saved original hardware tags once after exact outgoing activity verification. */
    suspend fun restoreSentOnchainTags(txid: String, walletId: String): Boolean =
        ServiceQueue.CORE.background {
            val activity = requireNotNull(getActivityByTxId(walletId = walletId, txId = txid))
            check(
                activity.walletId == walletId && activity.txId.equals(txid, true) &&
                    activity.txType == PaymentType.SENT
            )
            val metadata = com.synonym.bitkitcore.getAllPreActivityMetadata().filter {
                it.walletId == walletId && !it.isReceive && it.paymentId.equals(txid, true) &&
                    it.txId?.equals(txid, true) == true && it.tags.isNotEmpty()
            }
            if (metadata.isEmpty()) return@background false
            val existingTags = getTags(walletId = walletId, activityId = activity.id)
            val newTags = metadata.flatMap { it.tags }.distinct().filter { it.isNotBlank() && it !in existingTags }
            if (newTags.isNotEmpty()) addTags(walletId = walletId, activityId = activity.id, tags = newTags)
            com.synonym.bitkitcore.upsertPreActivityMetadata(metadata.map { it.copy(tags = emptyList()) })
            newTags.isNotEmpty()
        }

    /** Restore original attribution only when no contact has been saved for the accepted transaction. */
    suspend fun restoreSentOnchainContact(txid: String, walletId: String, contact: String) =
        ServiceQueue.CORE.background {
            val existing = requireNotNull(getOnchainActivityByTxId(txid, walletId))
            check(existing.walletId == walletId && existing.txId == txid && existing.txType == PaymentType.SENT)
            if (cacheStore.data.first().isContactDetached(existing.id, walletId)) return@background
            if (existing.contact == null) {
                upsertActivity(Activity.Onchain(existing.copy(contact = contact)))
            }
            check(
                cacheStore.data.first().isContactDetached(existing.id, walletId) ||
                    requireNotNull(getOnchainActivityByTxId(txid, walletId)).contact != null
            )
        }

    /** Called only after exact original-node transaction/prevout verification, to repair an existing placeholder. */
    suspend fun repairVerifiedSentOnchainFee(txid: String, walletId: String, fee: ULong, feeRate: ULong) =
        ServiceQueue.CORE.background {
            val existing = requireNotNull(getOnchainActivityByTxId(txid, walletId))
            check(existing.walletId == walletId && existing.txId == txid && existing.txType == PaymentType.SENT)
            val updated = existing.copy(fee = fee, feeRate = feeRate)
            if (updated != existing) upsertActivity(Activity.Onchain(updated))
            val restored = requireNotNull(getOnchainActivityByTxId(txid, walletId))
            check(restored.fee == fee && restored.feeRate == feeRate)
        }

    suspend fun handleOnchainTransactionReceived(txid: String, details: TransactionDetails) =
        withReceiptOperation { receipt ->
            ServiceQueue.CORE.background {
                receipt.requireCurrent()
                runSuspendCatching {
                    val coreDetails = details.toCoreDetails(txid)
                    invalidatePaykitContactBackfill()
                    receipt.commit { upsertTransactionDetails(listOf(coreDetails)) }

                    val payments = lightningService.listPayments() ?: run {
                        Logger.warn("No payments available for transaction $txid", context = TAG)
                        return@runSuspendCatching
                    }

                    val payment = payments.firstOrNull { payment ->
                        (payment.kind as? PaymentKind.Onchain)?.txid == txid
                    } ?: run {
                        Logger.warn("Payment not found for transaction $txid", context = TAG)
                        return@runSuspendCatching
                    }

                    processOnchainPayment(
                        kind = payment.kind as PaymentKind.Onchain,
                        payment = payment,
                        forceUpdate = false,
                        channelId = null,
                        transactionDetails = coreDetails,
                        receipt = receipt,
                    )
                }.onFailure { e ->
                    Logger.error("Error handling onchain transaction received for $txid", e, context = TAG)
                }
            }
        }

    suspend fun handleOnchainTransactionConfirmed(txid: String, details: TransactionDetails) =
        withReceiptOperation { receipt ->
            ServiceQueue.CORE.background {
                receipt.requireCurrent()
                runSuspendCatching {
                    val coreDetails = details.toCoreDetails(txid)
                    invalidatePaykitContactBackfill()
                    receipt.commit { upsertTransactionDetails(listOf(coreDetails)) }

                    val payments = lightningService.listPayments() ?: run {
                        Logger.warn("No payments available for transaction $txid", context = TAG)
                        return@runSuspendCatching
                    }

                    val payment = payments.firstOrNull { payment ->
                        (payment.kind as? PaymentKind.Onchain)?.txid == txid
                    } ?: run {
                        Logger.warn("Payment not found for transaction $txid", context = TAG)
                        return@runSuspendCatching
                    }

                    processOnchainPayment(
                        kind = payment.kind as PaymentKind.Onchain,
                        payment = payment,
                        forceUpdate = false,
                        channelId = null,
                        transactionDetails = coreDetails,
                        receipt = receipt,
                    )
                }.onFailure { e ->
                    Logger.error("Error handling onchain transaction confirmed for $txid", e, context = TAG)
                }
            }
        }

    suspend fun publishRbfBoost(originalTxId: String, replacementTxId: String): Activity.Onchain =
        withReceiptOperation { receipt ->
            ServiceQueue.CORE.background {
                receipt.requireCurrent()
                require(originalTxId.isNotBlank() && replacementTxId.isNotBlank() && originalTxId != replacementTxId) {
                    "RBF must replace the original transaction"
                }
                val initialOriginal = checkNotNull(getActivityByTxId(defaultWalletId, originalTxId)) {
                    "RBF original is not available"
                }
                if (initialOriginal.confirmed) throw RbfOriginalConfirmed()
                if (getOrCreateReplacementActivity(replacementTxId, receipt) == null) {
                    // RBF returns after broadcast, before wallet sync discovers the new payment.
                    lightningService.sync()
                    receipt.requireCurrent()
                    checkNotNull(getOrCreateReplacementActivity(replacementTxId, receipt)) {
                        "RBF replacement is not available"
                    }
                }
                val cache = cacheStore.data.first()
                receipt.commit {
                    val original = checkNotNull(getActivityByTxId(defaultWalletId, originalTxId))
                    if (original.confirmed) throw RbfOriginalConfirmed()
                    val replacement = checkNotNull(getActivityByTxId(defaultWalletId, replacementTxId))
                    check(original.txType == PaymentType.SENT && replacement.txType == PaymentType.SENT)
                    check(!cache.isActivityDeleted(original.id, defaultWalletId))
                    check(!cache.isActivityDeleted(replacement.id, defaultWalletId))
                    val updated = updateReplacementActivity(
                        originalTxId,
                        replacementTxId,
                        replacement,
                        original,
                        cache.isContactDetached(replacement.id, defaultWalletId),
                    )
                    markReplacedActivity(originalTxId, original, listOf(replacementTxId))
                    updated
                }
            }
        }

    suspend fun handleOnchainTransactionReplaced(txid: String, conflicts: List<String>) =
        withReceiptOperation { receipt ->
            ServiceQueue.CORE.background {
                receipt.requireCurrent()
                runSuspendCatching {
                    receipt.commit { markReplacedActivity(txid, getActivityByTxId(defaultWalletId, txid), conflicts) }
                    for (conflictTxid in conflicts) {
                        runSuspendCatching {
                            getOrCreateReplacementActivity(conflictTxid, receipt) ?: return@runSuspendCatching
                            val cache = cacheStore.data.first()
                            receipt.commit {
                                val replacedActivity = getActivityByTxId(defaultWalletId, txid)
                                val replacement = getActivityByTxId(defaultWalletId, conflictTxid) ?: return@commit
                                updateReplacementActivity(
                                    txid,
                                    conflictTxid,
                                    replacement,
                                    replacedActivity,
                                    cache.isContactDetached(replacement.id, defaultWalletId),
                                )
                            }
                        }.onFailure {
                            Logger.error("Failed to handle replacement '$conflictTxid' for '$txid'", it, context = TAG)
                        }
                    }
                }.onFailure {
                    Logger.error("Failed to handle replacement for '$txid'", it, context = TAG)
                }
            }
        }

    private fun markReplacedActivity(
        txid: String,
        replacedActivity: OnchainActivity?,
        conflicts: List<String>,
    ) {
        if (replacedActivity != null) {
            Logger.info(
                "Transaction $txid replaced by ${conflicts.size} conflict(s): " +
                    conflicts.joinToString(", "),
                context = TAG
            )

            val updatedActivity = replacedActivity.copy(
                doesExist = false,
                isBoosted = false,
                updatedAt = nowTimestamp().epochSecond.toULong()
            )
            paykitActivityRevision++
            upsertOnchainActivityPreservingFeeRate(updatedActivity)
            Logger.info("Marked transaction $txid as replaced", context = TAG)
        } else {
            Logger.info(
                "Activity not found for replaced transaction $txid - " +
                    "will be created when transaction is processed",
                context = TAG
            )
        }
    }

    private suspend fun getOrCreateReplacementActivity(
        conflictTxid: String,
        receipt: PrivatePaykitContactResolver.Receipt,
    ): OnchainActivity? {
        receipt.requireCurrent()
        getActivityByTxId(defaultWalletId, conflictTxid)?.let { return it }
        val payment = lightningService.listPayments()?.firstOrNull {
            (it.kind as? PaymentKind.Onchain)?.txid == conflictTxid
        } ?: return null
        processOnchainPayment(
            kind = payment.kind as PaymentKind.Onchain,
            payment = payment,
            forceUpdate = false,
            channelId = null,
            receipt = receipt,
        )
        return getActivityByTxId(defaultWalletId, conflictTxid)
    }

    private fun updateReplacementActivity(
        txid: String,
        conflictTxid: String,
        replacementActivity: OnchainActivity,
        replacedActivity: OnchainActivity?,
        contactDetached: Boolean,
    ): Activity.Onchain {
        if (txid in replacementActivity.boostTxIds) return Activity.Onchain(replacementActivity)
        val updated = Activity.Onchain(
            replacementActivity.copy(
                boostTxIds = (replacementActivity.boostTxIds + txid).distinct(),
                isBoosted = true,
                contact = replacementActivity.contact ?: replacedActivity?.contact.takeUnless { contactDetached },
                updatedAt = nowTimestamp().epochSecond.toULong(),
            )
        )
        if (replacedActivity != null) {
            val tags = getTags(defaultWalletId, replacedActivity.id)
            if (tags.isNotEmpty()) addTags(defaultWalletId, replacementActivity.id, tags)
        }
        paykitActivityRevision++
        upsertOnchainActivityPreservingFeeRate(updated.v1)
        Logger.info("Updated replacement '$conflictTxid' with boostTxId '$txid'", context = TAG)
        return updated
    }

    suspend fun handleOnchainTransactionReorged(txid: String) {
        ServiceQueue.CORE.background {
            runCatching {
                val onchain = getOnchainActivityByTxId(txid) ?: run {
                    Logger.warn("Activity not found for reorged transaction $txid", context = TAG)
                    return@background
                }

                val updatedActivity = onchain.copy(
                    confirmed = false,
                    confirmTimestamp = null,
                    updatedAt = System.currentTimeMillis().toULong() / 1000u
                )

                invalidatePaykitContactBackfill()
                upsertOnchainActivityPreservingFeeRate(updatedActivity)
            }.onFailure { e ->
                Logger.error("Error handling onchain transaction reorged for $txid", e, context = TAG)
            }
        }
    }

    suspend fun handleOnchainTransactionEvicted(txid: String) {
        ServiceQueue.CORE.background {
            runCatching {
                val onchain = getOnchainActivityByTxId(txid) ?: run {
                    Logger.warn("Activity not found for evicted transaction $txid", context = TAG)
                    return@background
                }

                val updatedActivity = onchain.copy(
                    doesExist = false,
                    updatedAt = System.currentTimeMillis().toULong() / 1000u
                )

                invalidatePaykitContactBackfill()
                upsertOnchainActivityPreservingFeeRate(updatedActivity)
            }.onFailure { e ->
                Logger.error("Error handling onchain transaction evicted for $txid", e, context = TAG)
            }
        }
    }

    suspend fun shouldShowReceivedSheet(txid: String, value: ULong): Boolean {
        return ServiceQueue.CORE.background {
            if (value == 0uL) {
                return@background false
            }

            if (findClosedChannelForTransaction(txid, null) != null) {
                return@background false
            }

            runCatching {
                val onchain = getOnchainActivityByTxId(txid) ?: return@background true

                if (onchain.isTransfer) {
                    Logger.info("Skipping received sheet for transfer transaction $txid", context = TAG)
                    return@background false
                }

                if (onchain.channelId != null) {
                    Logger.info("Skipping received sheet for channel transaction $txid", context = TAG)
                    return@background false
                }

                // Check if activity has already been seen
                if (onchain.seenAt != null) {
                    Logger.info(
                        "Skipping received sheet for transaction $txid - already seen at ${onchain.seenAt}",
                        context = TAG
                    )
                    return@background false
                }

                if (onchain.boostTxIds.isEmpty()) {
                    return@background true
                }

                for (replacedTxid in onchain.boostTxIds) {
                    val replaced = getOnchainActivityByTxId(replacedTxid)
                    if (replaced != null && replaced.value == value) {
                        Logger.info(
                            "Skipping received sheet for replacement transaction $txid " +
                                "with same value as replaced transaction $replacedTxid",
                            context = TAG
                        )
                        return@background false
                    }
                }
            }.onFailure { e ->
                Logger.error("Failed to check existing activities for replacement", e, context = TAG)
            }

            return@background true
        }
    }

    suspend fun isActivitySeen(
        activityId: String,
        walletId: String = defaultWalletId,
    ): Boolean = ServiceQueue.CORE.background {
        val activity = getActivityById(walletId = walletId, activityId = activityId) ?: return@background false
        return@background when (activity) {
            is Activity.Lightning -> activity.v1.seenAt != null
            is Activity.Onchain -> activity.v1.seenAt != null
        }
    }

    suspend fun markActivityAsSeen(
        activityId: String,
        walletId: String = defaultWalletId,
        seenAt: ULong? = null,
    ) = ServiceQueue.CORE.background {
        if (getActivityById(walletId = walletId, activityId = activityId) == null) {
            Logger.warn("Cannot mark activity as seen - activity not found: $activityId", context = TAG)
            return@background
        }

        val timestamp = seenAt ?: nowTimestamp().epochSecond.toULong()
        coreMarkActivityAsSeen(walletId = walletId, activityId = activityId, seenAt = timestamp)
        Logger.info("Marked activity $activityId as seen at $timestamp", context = TAG)
    }

    suspend fun markOnchainActivityAsSeen(
        txid: String,
        walletId: String = defaultWalletId,
        seenAt: ULong? = null,
    ) {
        val activity = ServiceQueue.CORE.background {
            getOnchainActivityByTxId(txid, walletId)
        } ?: run {
            Logger.warn("Cannot mark onchain activity as seen - activity not found for txid: $txid", context = TAG)
            return
        }
        markActivityAsSeen(activity.id, walletId = activity.walletId, seenAt = seenAt)
    }

    /**
     * Marks every unseen activity as seen.
     *
     * [startedBefore] limits the pass to activity that already existed at that epoch second. The restore sweep passes
     * the moment the restore began, so a payment that genuinely arrives while the restore is still running keeps its
     * unseen state and still notifies the user.
     */
    suspend fun markAllUnseenActivitiesAsSeen(startedBefore: ULong? = null) = ServiceQueue.CORE.background {
        val timestamp = nowTimestamp().epochSecond.toULong()
        val activities = getActivities(
            walletId = null,
            filter = ActivityFilter.ALL,
            txType = null,
            tags = null,
            search = null,
            minDate = null,
            maxDate = null,
            limit = null,
            sortDirection = null,
        )

        for (activity in activities) {
            val isSeen = when (activity) {
                is Activity.Onchain -> activity.v1.seenAt != null
                is Activity.Lightning -> activity.v1.seenAt != null
            }
            val createdAt = when (activity) {
                is Activity.Onchain -> activity.v1.timestamp
                is Activity.Lightning -> activity.v1.timestamp
            }

            if (startedBefore != null && createdAt > startedBefore) continue

            if (!isSeen) {
                markActivityAsSeen(activity.rawId(), walletId = activity.walletId(), seenAt = timestamp)
            }
        }
    }

    suspend fun getBoostTxDoesExist(
        boostTxIds: List<String>,
        walletId: String = defaultWalletId,
    ): Map<String, Boolean> {
        return ServiceQueue.CORE.background {
            val doesExistMap = mutableMapOf<String, Boolean>()
            for (boostTxId in boostTxIds) {
                val boostActivity = getOnchainActivityByTxId(boostTxId, walletId)
                if (boostActivity != null) {
                    doesExistMap[boostTxId] = boostActivity.doesExist && !boostActivity.isBoosted
                }
            }
            return@background doesExistMap
        }
    }

    suspend fun isCpfpChildTransaction(
        txId: String,
        walletId: String = defaultWalletId,
    ): Boolean {
        return ServiceQueue.CORE.background {
            val txIdsInBoostTxIds = getTxIdsInBoostTxIds(walletId)
            if (!txIdsInBoostTxIds.contains(txId)) {
                return@background false
            }

            val activity = getOnchainActivityByTxId(txId, walletId) ?: return@background false
            return@background activity.doesExist
        }
    }

    suspend fun getTxIdsInBoostTxIds(walletId: String = defaultWalletId): Set<String> {
        return ServiceQueue.CORE.background {
            val allOnchainActivities = get(
                walletId = walletId,
                filter = ActivityFilter.ONCHAIN,
                txType = null,
                tags = null,
                search = null,
                minDate = null,
                maxDate = null,
                limit = null,
                sortDirection = null
            )

            allOnchainActivities
                .filterIsInstance<Activity.Onchain>()
                .flatMap { it.v1.boostTxIds }
                .toSet()
        }
    }

    private suspend fun findChannelForTransaction(
        txid: String,
        direction: PaymentDirection,
        transactionDetails: BitkitCoreTransactionDetails? = null,
    ): String? {
        return when (direction) {
            PaymentDirection.INBOUND -> {
                // Check if this transaction is a channel close by checking if it spends
                // a closed channel's funding UTXO
                findClosedChannelForTransaction(txid, transactionDetails)
            }

            PaymentDirection.OUTBOUND -> {
                // Check if this transaction is a channel open by checking if it's
                // the funding transaction for an open channel
                findOpenChannelForTransaction(txid)
            }
        }
    }

    private suspend fun findOpenChannelForTransaction(txid: String): String? {
        val channels = lightningService.channels ?: return null
        if (channels.isEmpty()) return null

        // First, check if the transaction matches any channel's funding transaction directly
        val directMatch = channels.firstOrNull { channel ->
            channel.fundingTxo?.txid == txid
        }
        if (directMatch != null) {
            return directMatch.channelId
        }

        // If no direct match, check Blocktank orders for payment transactions
        return findChannelFromBlocktankOrders(txid, channels)
    }

    private suspend fun findChannelFromBlocktankOrders(
        txid: String,
        channels: List<ChannelDetails>,
    ): String? {
        return runCatching {
            val blocktank = coreService.blocktank
            val orders = blocktank.orders(orderIds = null, filter = null)
            val matchingOrder = orders.firstOrNull { order ->
                order.payment?.onchain?.transactions?.any { transaction -> transaction.txId == txid } == true
            } ?: return null

            val orderChannel = matchingOrder.channel ?: return null
            channels.firstOrNull { channel ->
                channel.fundingTxo?.txid == orderChannel.fundingTx.id
            }?.channelId
        }.onFailure { e ->
            Logger.warn("Failed to fetch Blocktank orders: $e", context = TAG)
        }.getOrNull()
    }

    suspend fun findClosedChannelForTransaction(
        txid: String,
        transactionDetails: BitkitCoreTransactionDetails? = null,
    ): String? {
        return runCatching {
            // Check if this transaction is a pending sweep from a channel closure
            val pendingSweeps = lightningService.balances?.pendingBalancesFromChannelClosures
            val matchingSweep = pendingSweeps?.firstOrNull { it.latestSpendingTxid() == txid }
            if (matchingSweep != null) return matchingSweep.channelId()

            val closedChannelsList = closedChannels(SortDirection.DESC)
            if (closedChannelsList.isEmpty()) return null

            // Use provided transaction details if available, otherwise fetch from bitkitcore
            val details = transactionDetails ?: fetchTransactionDetails(txid) ?: run {
                Logger.warn("Transaction details not available for $txid", context = TAG)
                return null
            }

            // Check if any input spends a closed channel's funding UTXO (commitment tx)
            findChannelByFundingUtxo(details, closedChannelsList)
                // Check if any input's parent transaction is a channel-related activity
                // (e.g., sweep tx spending from commitment tx)
                ?: findChannelByParentActivity(details)
        }.onFailure { e ->
            Logger.warn("Failed to check if transaction $txid spends closed channel funding UTXO", e, context = TAG)
        }.getOrNull()
    }

    private fun findChannelByFundingUtxo(
        details: BitkitCoreTransactionDetails,
        closedChannels: List<ClosedChannelDetails>,
    ): String? {
        for (input in details.inputs) {
            val matchingChannel = closedChannels.firstOrNull { channel ->
                channel.fundingTxoTxid == input.txid && channel.fundingTxoIndex == input.vout
            }
            if (matchingChannel != null) return matchingChannel.channelId
        }
        return null
    }

    private suspend fun findChannelByParentActivity(
        details: BitkitCoreTransactionDetails,
    ): String? {
        for (input in details.inputs) {
            val parentActivity = getOnchainActivityByTxId(input.txid)
            if (parentActivity?.channelId != null) return parentActivity.channelId
        }
        return null
    }

    companion object {
        private const val TAG = "ActivityService"
        private const val ADDRESS_SEARCH_BATCH_SIZE = 200
        private const val ADDRESS_SEARCH_WINDOW = 1_000
    }
}

// endregion

// region Blocktank

class BlocktankService(
    @Suppress("unused") private val coreService: CoreService, // used to ensure CoreService inits first
) {
    suspend fun info(refresh: Boolean = true): IBtInfo? {
        return ServiceQueue.CORE.background {
            getInfo(refresh = refresh)
        }
    }

    private suspend fun fees(refresh: Boolean = true): FeeRates? {
        return info(refresh)?.onchain?.feeRates
    }

    suspend fun getFees(): Result<FeeRates> {
        val fresh = runSuspendCatching { fees(refresh = true) }
        val error = fresh.exceptionOrNull()
        if (error != null && !isInfoUnavailable(error)) throw error
        var fees = fresh.getOrNull()
        if (fees == null) {
            currentCoroutineContext().ensureActive()
            Logger.warn("Failed to fetch fresh fee rate, using cached rate.")
            fees = fees(refresh = false)
            currentCoroutineContext().ensureActive()
        }
        if (fees == null) {
            return Result.failure(error ?: AppError("Fees unavailable from bitkit-core"))
        }

        return Result.success(fees)
    }

    private fun isInfoUnavailable(error: Throwable): Boolean {
        var cause = error
        repeat(8) {
            when (val current = cause) {
                is BlocktankException.DataException -> {
                    val prefix = "Failed to fetch info from Blocktank: Request failed with status "
                    return current.errorDetails.startsWith(prefix + "502 ") ||
                        current.errorDetails.startsWith(prefix + "503 ")
                }
                is AppError -> cause = current.cause ?: return false
                else -> return false
            }
        }
        return false
    }

    /** Reads the saved CJIT entries; Blocktank no longer serves them. */
    suspend fun cjitEntries(
        entryIds: List<String>? = null,
        filter: CJitStateEnum? = null,
    ): List<IcJitEntry> {
        return ServiceQueue.CORE.background {
            getCjitEntries(entryIds = entryIds, filter = filter)
        }
    }

    /** Reads the saved orders; Blocktank no longer serves them. */
    suspend fun orders(
        orderIds: List<String>? = null,
        filter: BtOrderState2? = null,
    ): List<IBtOrder> {
        return ServiceQueue.CORE.background {
            getOrders(orderIds = orderIds, filter = filter)
        }
    }

    suspend fun setInfo(info: IBtInfo) = ServiceQueue.CORE.background {
        upsertInfo(info)
    }

    suspend fun upsertOrderList(orders: List<IBtOrder>) = ServiceQueue.CORE.background {
        upsertOrders(orders)
    }

    suspend fun upsertCjitList(cjitEntries: List<IcJitEntry>) = ServiceQueue.CORE.background {
        upsertCjitEntries(cjitEntries)
    }
}

// endregion

// region Onchain

class OnchainService {
    suspend fun generateMnemonic(wordCount: WordCount = WordCount.WORDS12): String {
        return ServiceQueue.CORE.background {
            com.synonym.bitkitcore.generateMnemonic(wordCount = wordCount)
        }
    }

    suspend fun deriveBitcoinAddress(
        mnemonicPhrase: String,
        derivationPathStr: String?,
        network: Network?,
        bip39Passphrase: String?,
    ): GetAddressResponse {
        return ServiceQueue.CORE.background {
            com.synonym.bitkitcore.deriveBitcoinAddress(
                mnemonicPhrase = mnemonicPhrase,
                derivationPathStr = derivationPathStr,
                network = network?.toCoreNetwork(),
                bip39Passphrase = bip39Passphrase,
            )
        }
    }

    suspend fun deriveBitcoinAddresses(
        mnemonicPhrase: String,
        derivationPathStr: String?,
        network: Network?,
        bip39Passphrase: String?,
        isChange: Boolean?,
        startIndex: UInt?,
        count: UInt?,
    ): GetAddressesResponse {
        return ServiceQueue.CORE.background {
            return@background com.synonym.bitkitcore.deriveBitcoinAddresses(
                mnemonicPhrase = mnemonicPhrase,
                derivationPathStr = derivationPathStr,
                network = network?.toCoreNetwork(),
                bip39Passphrase = bip39Passphrase,
                isChange = isChange,
                startIndex = startIndex,
                count = count,
            )
        }
    }

    suspend fun scanLegacyRnNativeSegwitRecoveryFunds(
        mnemonicPhrase: String,
        network: Network?,
        electrumUrl: String,
        indexLimit: UInt,
        bip39Passphrase: String?,
    ): LegacyRnCloseRecoveryScanResult {
        return ServiceQueue.CORE.background {
            scanLegacyRnNativeSegwitRecoveryFunds(
                mnemonicPhrase = mnemonicPhrase,
                network = network?.toCoreNetwork(),
                electrumUrl = electrumUrl,
                indexLimit = indexLimit,
                bip39Passphrase = bip39Passphrase,
            )
        }
    }

    suspend fun prepareLegacyRnNativeSegwitRecoverySweep(
        mnemonicPhrase: String,
        network: Network?,
        electrumUrl: String,
        destinationAddress: String,
        feeRateSatsPerVbyte: UInt?,
        indexLimit: UInt,
        bip39Passphrase: String?,
    ): LegacyRnCloseRecoverySweepPreview {
        return ServiceQueue.CORE.background {
            prepareLegacyRnNativeSegwitRecoverySweep(
                mnemonicPhrase = mnemonicPhrase,
                network = network?.toCoreNetwork(),
                electrumUrl = electrumUrl,
                destinationAddress = destinationAddress,
                feeRateSatsPerVbyte = feeRateSatsPerVbyte,
                indexLimit = indexLimit,
                bip39Passphrase = bip39Passphrase,
            )
        }
    }

    /** The outputs [address] holds unspent on chain, each with its confirmations, as [electrumUrl] lists them. */
    suspend fun unspentOutputs(address: String, electrumUrl: String, network: Network?): List<AccountUtxo> {
        return ServiceQueue.CORE.background {
            onchainGetAddressInfo(
                address = address,
                electrumUrl = electrumUrl,
                network = network?.toCoreNetwork(),
            ).utxos
        }
    }

    suspend fun broadcastRawTx(
        serializedTx: String,
        electrumUrl: String,
    ): String {
        return ServiceQueue.CORE.background {
            onchainBroadcastRawTx(serializedTx = serializedTx, electrumUrl = electrumUrl)
        }
    }

    suspend fun derivePrivateKey(
        mnemonicPhrase: String,
        derivationPathStr: String?,
        network: Network?,
        bip39Passphrase: String?,
    ): String {
        return ServiceQueue.CORE.background {
            com.synonym.bitkitcore.derivePrivateKey(
                mnemonicPhrase = mnemonicPhrase,
                derivationPathStr = derivationPathStr,
                network = network?.toCoreNetwork(),
                bip39Passphrase = bip39Passphrase,
            )
        }
    }

    suspend fun deriveOnchainDescriptor(
        mnemonicPhrase: String,
        network: Network,
        bip39Passphrase: String?,
        accountType: AccountType,
        accountIndex: UInt,
    ): String {
        return ServiceQueue.CORE.background {
            deriveOnchainDescriptor(
                mnemonicPhrase = mnemonicPhrase,
                network = network.toCoreNetwork(),
                bip39Passphrase = bip39Passphrase,
                accountType = accountType,
                accountIndex = accountIndex,
            )
        }
    }
}

// endregion

/**
 * What a tag metadata merge changed. [folded] maps each stored row whose tags went into this device's row under another
 * payment id, for the same receive address, to that row, both as `<walletId>/<paymentId>`.
 */
data class PreActivityMetadataMerge(
    val rowsChanged: Boolean,
    val tagsApplied: Boolean,
    val folded: Map<String, String> = emptyMap(),
)

/** The default wallet's activities with their tags, and the closed channels, read in one Core-queue step. */
data class ActivityBackupSnapshot(
    val activities: List<Activity>,
    val activityTags: List<ActivityTags>,
    val closedChannels: List<ClosedChannelDetails>,
)

/** How much earlier than its tag row a receipt's block time can be. */
private const val RECEIPT_TIME_SLACK_SECS = 7_200uL

/** A row time above this is in milliseconds, as this app writes it; iOS writes seconds. */
private const val MILLIS_ROW_TIME = 100_000_000_000uL

/**
 * The id of the only main-wallet receipt at a receive row's address, as Core matches a row by its address; with two
 * receipts at the address the row's payment is unknown. A receipt dated well before the row paid an earlier request at
 * a reused address, so it is no match. A receipt's time can be its block's, a little before the row, hence the slack.
 */
internal fun onlyReceiptAt(row: PreActivityMetadata, receipts: List<OnchainActivity>): String? {
    val address = row.address?.takeIf { row.walletId == WalletScope.default && row.isReceive && it.isNotEmpty() }
        ?: return null
    val rowSecs = if (row.createdAt > MILLIS_ROW_TIME) row.createdAt / 1000uL else row.createdAt
    val earliest = if (rowSecs > RECEIPT_TIME_SLACK_SECS) rowSecs - RECEIPT_TIME_SLACK_SECS else 0uL
    return receipts.filter { it.walletId == row.walletId && it.address == address && it.timestamp >= earliest }
        .singleOrNull()?.id
}
