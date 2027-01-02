package to.bitkit.repositories

import androidx.annotation.VisibleForTesting
import androidx.compose.runtime.Immutable
import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.ActivityFilter
import com.synonym.bitkitcore.ActivityTags
import com.synonym.bitkitcore.ClosedChannelDetails
import com.synonym.bitkitcore.OnchainActivity
import com.synonym.bitkitcore.PaymentState
import com.synonym.bitkitcore.PaymentType
import com.synonym.bitkitcore.PreActivityMetadata
import com.synonym.bitkitcore.SortDirection
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.lightningdevkit.ldknode.Bolt11Invoice
import org.lightningdevkit.ldknode.PaymentDetails
import org.lightningdevkit.ldknode.PaymentDirection
import org.lightningdevkit.ldknode.PaymentKind
import org.lightningdevkit.ldknode.TransactionDetails
import to.bitkit.data.CacheStore
import to.bitkit.data.HwWalletStore
import to.bitkit.data.WalletConnectionRecovery
import to.bitkit.data.dto.PendingBoostActivity
import to.bitkit.di.BgDispatcher
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.contact
import to.bitkit.ext.isFromHardwareWallet
import to.bitkit.ext.isReplacedSentTransaction
import to.bitkit.ext.matchesPaymentId
import to.bitkit.ext.nowMillis
import to.bitkit.ext.nowTimestamp
import to.bitkit.ext.rawId
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.scopedActivityId
import to.bitkit.ext.scopedId
import to.bitkit.ext.walletId
import to.bitkit.models.ActivityBackupV1
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.models.WalletScope
import to.bitkit.services.ActivityBackupSnapshot
import to.bitkit.services.CoreService
import to.bitkit.services.withSettledUsdtDelivery
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import java.util.concurrent.TimeoutException
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import com.synonym.bitkitcore.TransactionDetails as BitkitCoreTransactionDetails

private const val MS_SYNC_TIMEOUT = 40_000L

@OptIn(ExperimentalTime::class)
@Singleton
class ActivityRepo @Inject constructor(
    @BgDispatcher private val bgDispatcher: CoroutineDispatcher,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val coreService: CoreService,
    private val lightningRepo: LightningRepo,
    private val blocktankRepo: BlocktankRepo,
    private val cacheStore: CacheStore,
    private val hwWalletStore: HwWalletStore,
    private val transferRepo: TransferRepo,
    private val connectionRecovery: WalletConnectionRecovery,
    private val clock: Clock,
) {
    val isSyncingLdkNodePayments = MutableStateFlow(false)
    private val syncMutex = Mutex()
    private var activeSync: CompletableDeferred<Result<Unit>>? = null

    private val publishedRbfReplacements = MutableStateFlow(RbfPublications())

    private val _state = MutableStateFlow(ActivityState())
    val state: StateFlow<ActivityState> = _state

    private val _activitiesChanged = MutableStateFlow(0L)
    val activitiesChanged: StateFlow<Long> = _activitiesChanged

    private val _activityTagsChanged = MutableStateFlow(0L)

    /**
     * Emits only when the stored tag set can have changed, unlike [activitiesChanged] which also fires on
     * every payment and sync. Backups that carry tags observe this so they are not rewritten for unrelated
     * activity traffic.
     */
    val activityTagsChanged: StateFlow<Long> = _activityTagsChanged

    /**
     * @param tagsChanged whether the stored tag set can have changed. A tag change always implies the
     * activity's displayed state changed, so [activityTagsChanged] never fires without [activitiesChanged].
     */
    private fun notifyActivitiesChanged(tagsChanged: Boolean = false) {
        if (tagsChanged) _activityTagsChanged.update { nowMillis(clock) }
        _activitiesChanged.update { nowMillis(clock) }
    }

    suspend fun resetState() = withContext(bgDispatcher) {
        publishedRbfReplacements.update { RbfPublications(generation = it.generation + 1) }
        _state.update { ActivityState() }
        notifyActivitiesChanged()
        Logger.debug("Activity state reset", context = TAG)
    }

    suspend fun backfillPaykitContacts(): Result<Unit> = withContext(bgDispatcher) {
        runSuspendCatching {
            if (coreService.activity.backfillPaykitContacts()) notifyActivitiesChanged()
        }.onFailure { Logger.warn("Failed to backfill Paykit activity contacts", it, context = TAG) }
    }

    suspend fun syncActivities(requireFresh: Boolean = false): Result<Unit> = withContext(bgDispatcher) {
        var ownsSync = false
        val sync = syncMutex.withLock {
            activeSync ?: CompletableDeferred<Result<Unit>>().also {
                activeSync = it
                ownsSync = true
                isSyncingLdkNodePayments.update { true }
            }
        }
        if (!ownsSync) {
            val result = withTimeoutOrNull(MS_SYNC_TIMEOUT) { sync.await() }
                ?: return@withContext Result.failure(TimeoutException("Waiting for activity sync timed out"))
            return@withContext if (requireFresh) syncActivities() else result
        }
        var cancellation: CancellationException? = null
        val result = try {
            runSuspendCatching {
                syncLdkNodePayments().getOrThrow()
                boostPendingActivities()
                transferRepo.syncTransferStates().getOrThrow()
                getAllAvailableTags().getOrNull()
                Unit
            }.onFailure { Logger.error("Failed to sync activities", it, context = TAG) }
        } catch (e: CancellationException) {
            cancellation = e
            Result.failure(AppError("Activity sync was interrupted", e))
        } finally {
            withContext(NonCancellable) {
                syncMutex.withLock {
                    activeSync = null
                    isSyncingLdkNodePayments.update { false }
                }
                notifyActivitiesChanged()
            }
        }
        sync.complete(result)
        cancellation?.let { throw it }
        result
    }

    /**
     * Syncs `ldk-node` [PaymentDetails] list to `bitkit-core` [Activity] items.
     */
    suspend fun syncLdkNodePayments(): Result<Unit> = withContext(bgDispatcher) {
        runSuspendCatching {
            coreService.activity.syncLdkNodePaymentsToActivities(
                payments = { lightningRepo.getPayments().getOrThrow() },
                channelIdsByTxId = ::findChannelsForPayments,
            )
            notifyActivitiesChanged()
        }.onFailure {
            Logger.error("Error syncing LDK payments:", it, context = TAG)
        }
    }

    private suspend fun findChannelsForPayments(
        payments: List<PaymentDetails>,
    ): Map<String, String> = withContext(bgDispatcher) {
        val channelIdsByTxId = mutableMapOf<String, String>()

        payments.filter { it.kind is PaymentKind.Onchain }.forEach { payment ->
            val kind = payment.kind as? PaymentKind.Onchain ?: return@forEach
            val channelId = findChannelForTransaction(kind.txid, payment.direction)
            if (channelId != null) {
                channelIdsByTxId[kind.txid] = channelId
            }
        }

        return@withContext channelIdsByTxId
    }

    private suspend fun findChannelForTransaction(
        txid: String,
        direction: PaymentDirection,
    ): String? = if (direction == PaymentDirection.OUTBOUND) {
        findOpenChannelForTransaction(txid)
    } else {
        findClosedChannelForTransaction(txid)
    }

    private fun findOpenChannelForTransaction(txid: String): String? = runCatching {
        val channels = lightningRepo.lightningState.value.channels
        if (channels.isEmpty()) return null

        channels.firstOrNull { channel -> channel.fundingTxo?.txid == txid }
            ?.channelId
            ?: run {
                val orders = blocktankRepo.blocktankState.value.orders
                val matchingOrder = orders.firstOrNull { order ->
                    order.payment?.onchain?.transactions?.any { it.txId == txid } == true
                } ?: return null

                val orderChannel = matchingOrder.channel ?: return null
                channels.firstOrNull { it.fundingTxo?.txid == orderChannel.fundingTx.id }?.channelId
            }
    }.onFailure {
        Logger.warn("Failed to find open channel for transaction: '$txid'", it, context = TAG)
    }.getOrNull()

    private suspend fun findClosedChannelForTransaction(txid: String): String? =
        coreService.activity.findClosedChannelForTransaction(txid, null)

    suspend fun getOnchainActivityByTxId(
        txid: String,
        walletId: String = WalletScope.default,
    ): OnchainActivity? = coreService.activity.getOnchainActivityByTxId(txid, walletId)

    /** Local follow-up after the original hardware wallet independently observed this exact outgoing tx. */
    suspend fun completeObservedHardwarePayment(
        walletId: String,
        txid: String,
        address: String,
        amountSats: ULong,
        fee: ULong,
        feeRate: ULong,
    ): Result<Unit> = withContext(ioDispatcher) {
        runSuspendCatching {
            require(walletId != WalletScope.default)
            coreService.activity.createSentOnchainActivityFromSendResult(
                txid = txid,
                address = address,
                amount = amountSats,
                fee = fee,
                feeRate = feeRate,
                isTransfer = false,
                channelId = null,
                walletId = walletId,
            )
            // The Core writer logs storage errors internally. Read back before completing the proof.
            val activity = getOnchainActivityByTxId(txid, walletId)
            check(
                activity?.walletId == walletId && activity.txId.equals(txid, true) &&
                    activity.txType == PaymentType.SENT
            ) { "Original hardware payment activity is not durable" }
            val tagsChanged = coreService.activity.restoreSentOnchainTags(txid, walletId)
            notifyPaymentActivityChanged()
            if (tagsChanged) notifyActivitiesChanged(tagsChanged = true)
        }
    }

    /**
     * Checks if a transaction is inbound (received) by looking up the payment direction.
     */
    suspend fun isReceivedTransaction(txid: String): Boolean = withContext(bgDispatcher) {
        lightningRepo.getPayments().getOrNull()?.let { payments ->
            payments.firstOrNull { (it.kind as? PaymentKind.Onchain)?.txid == txid }
        }?.direction == PaymentDirection.INBOUND
    }

    /**
     * Checks if a transaction was replaced (RBF) by checking if the activity exists but `doesExist=false`.
     */
    suspend fun wasTransactionReplaced(txid: String): Boolean = withContext(bgDispatcher) {
        val onchainActivity = getOnchainActivityByTxId(txid) ?: return@withContext false
        return@withContext !onchainActivity.doesExist
    }

    suspend fun handleOnchainTransactionReceived(
        txid: String,
        details: TransactionDetails,
    ) {
        coreService.activity.handleOnchainTransactionReceived(txid, details)
        notifyActivitiesChanged()
    }

    suspend fun handleOnchainTransactionConfirmed(
        txid: String,
        details: TransactionDetails,
    ) {
        coreService.activity.handleOnchainTransactionConfirmed(txid, details)
        notifyActivitiesChanged()
    }

    suspend fun persistHwSnapshot(
        walletId: String,
        activities: List<Activity>,
        transactionDetails: List<BitkitCoreTransactionDetails>,
    ): Result<List<Activity>> = withContext(bgDispatcher) {
        runSuspendCatching {
            val transferChannelIds = transferRepo.getChannelIdsByFundingTxId().getOrDefault(emptyMap())
            val snapshot = coreService.activity.replaceHwSnapshot(
                walletId = walletId,
                activities = activities,
                transactionDetails = transactionDetails,
                transferChannelIdsByFundingTxId = transferChannelIds,
            )
            // Only a deletion can drop tags, via the cascade. A plain upsert leaves the tag set untouched,
            // so it must not trigger a rewrite of the backups that carry tags.
            notifyActivitiesChanged(tagsChanged = snapshot.removedActivities)
            // A contact that can't be set stays kept for the wallet's next change: it must not hold its payments back.
            val isLinked = linkKeptContacts(snapshot.activities).getOrDefault(true)
            if (!isLinked) return@runSuspendCatching snapshot.activities
            // Read again, as the caller goes on showing these rows until the wallet's next change.
            getActivities(walletId, ActivityFilter.ONCHAIN).getOrDefault(snapshot.activities)
        }.onFailure {
            Logger.error("Failed to persist hardware activities for '$walletId'", it, context = TAG)
        }
    }

    /** Deletes the wallet's activities. The contacts kept for its payments stay, see [replaceHardwareContacts]. */
    suspend fun deleteForWallet(walletId: String): Result<Unit> = withContext(bgDispatcher) {
        runSuspendCatching {
            val deleted = coreService.activity.deleteByWalletId(walletId)
            notifyActivitiesChanged(tagsChanged = true)
            Logger.info("Deleted '$deleted' activities for hardware wallet '$walletId'", context = TAG)
        }.onFailure {
            Logger.error("Failed to delete activities for hardware wallet '$walletId'", it, context = TAG)
        }
    }

    suspend fun publishRbfBoost(originalTxId: String, replacementTxId: String): Result<Unit> {
        val generation = publishedRbfReplacements.value.generation
        return withContext(bgDispatcher) {
            runSuspendCatching {
                val replacement = coreService.activity.publishRbfBoost(originalTxId, replacementTxId)
                publishedRbfReplacements.update {
                    check(it.generation == generation) { "Wallet activity reset during RBF publication" }
                    it.copy(
                        replacements = it.replacements +
                            (scopedActivityId(replacement.v1.walletId, originalTxId) to replacement)
                    )
                }
                notifyActivitiesChanged(tagsChanged = true)
            }
        }
    }

    fun isLocalRbfBoost(txid: String): Boolean =
        scopedActivityId(WalletScope.default, txid) in publishedRbfReplacements.value.replacements

    fun resolvePublishedRbfActivity(activity: Activity): Activity {
        val replacements = publishedRbfReplacements.value.replacements
        val visited = mutableSetOf<String>()
        var current = activity
        while (current is Activity.Onchain) {
            if (current.v1.confirmed) return current
            val key = scopedActivityId(current.v1.walletId, current.v1.txId)
            if (!visited.add(key)) return current
            current = replacements[key] ?: return current
        }
        return current
    }

    suspend fun handleOnchainTransactionReplaced(txid: String, conflicts: List<String>) {
        coreService.activity.handleOnchainTransactionReplaced(txid, conflicts)
        notifyActivitiesChanged(tagsChanged = true)
    }

    suspend fun handleOnchainTransactionReorged(txid: String) {
        coreService.activity.handleOnchainTransactionReorged(txid)
        notifyActivitiesChanged()
    }

    suspend fun handleOnchainTransactionEvicted(txid: String) {
        coreService.activity.handleOnchainTransactionEvicted(txid)
        notifyActivitiesChanged()
    }

    suspend fun handlePaymentEvent(paymentHash: String) {
        coreService.activity.handlePaymentEvent(paymentHash)
        notifyActivitiesChanged()
    }

    suspend fun notifyPaymentActivityChanged() = notifyActivitiesChanged()

    suspend fun recordRbfBoost(
        original: OnchainActivity,
        replacementTxId: String,
        feeRate: ULong,
    ): Result<Unit> = withContext(ioDispatcher) {
        runSuspendCatching {
            coreService.activity.recordRbfBoost(
                originalActivityId = original.id,
                replacementTxId = replacementTxId,
                feeRate = feeRate,
                walletId = original.walletId,
            )
            notifyActivitiesChanged(tagsChanged = true)
        }
    }

    suspend fun shouldShowReceivedSheet(txid: String, value: ULong): Boolean {
        return coreService.activity.shouldShowReceivedSheet(txid, value)
    }

    suspend fun isActivitySeen(
        activityId: String,
        walletId: String = WalletScope.default,
    ): Boolean {
        return coreService.activity.isActivitySeen(activityId, walletId)
    }

    suspend fun markActivityAsSeen(
        activityId: String,
        walletId: String = WalletScope.default,
    ) {
        coreService.activity.markActivityAsSeen(activityId, walletId = walletId)
        notifyActivitiesChanged()
    }

    suspend fun markOnchainActivityAsSeen(
        txid: String,
        walletId: String = WalletScope.default,
    ) {
        coreService.activity.markOnchainActivityAsSeen(txid, walletId = walletId)
        notifyActivitiesChanged()
    }

    suspend fun getTransactionDetails(
        txid: String,
        walletId: String = WalletScope.default,
    ): Result<BitkitCoreTransactionDetails?> = runSuspendCatching {
        coreService.activity.getTransactionDetails(txid, walletId)
    }

    suspend fun getBoostTxDoesExist(
        boostTxIds: List<String>,
        walletId: String = WalletScope.default,
    ): Map<String, Boolean> {
        return coreService.activity.getBoostTxDoesExist(boostTxIds, walletId)
    }

    suspend fun isCpfpChildTransaction(
        txId: String,
        walletId: String = WalletScope.default,
    ): Boolean = coreService.activity.isCpfpChildTransaction(txId, walletId)

    suspend fun getTxIdsInBoostTxIds(walletId: String = WalletScope.default): Set<String> =
        coreService.activity.getTxIdsInBoostTxIds(walletId)

    /**
     * Gets a specific activity by payment hash or txID with retry logic
     */
    suspend fun findActivityByPaymentId(
        paymentHashOrTxId: String,
        type: ActivityFilter,
        txType: PaymentType?,
        retry: Boolean = true,
    ): Result<Activity> = findActivityByPaymentId(
        paymentHashOrTxId = paymentHashOrTxId,
        type = type,
        txType = txType,
        retry = retry,
        walletId = WalletScope.default,
    )

    suspend fun findActivityByPaymentId(
        paymentHashOrTxId: String,
        type: ActivityFilter,
        txType: PaymentType?,
        retry: Boolean,
        walletId: String,
    ): Result<Activity> = withContext(bgDispatcher) {
        runCatching {
            require(paymentHashOrTxId.isNotEmpty()) { "paymentHashOrTxId is empty" }

            suspend fun findActivity(): Activity? = getActivities(
                walletId = walletId,
                filter = type,
                txType = txType,
                limit = 10u,
            )
                .getOrNull()
                ?.firstOrNull { it.matchesPaymentId(paymentHashOrTxId) }

            var activity = findActivity()
            if (activity == null && retry) {
                Logger.warn(
                    "activity with paymentHashOrTxId:'$paymentHashOrTxId' not found, retrying after sync",
                    context = TAG
                )

                if (walletId == WalletScope.default) {
                    lightningRepo.sync().onSuccess { Logger.debug("Syncing LN node SUCCESS", context = TAG) }
                    syncActivities(requireFresh = true).onSuccess {
                        Logger.debug(
                            "Sync success, searching again the activity with paymentHashOrTxId:'$paymentHashOrTxId'",
                            context = TAG,
                        )
                        activity = findActivity()
                    }
                } else {
                    activity = findActivity()
                }
            }

            checkNotNull(activity) { "Activity not found" }
        }.onFailure {
            Logger.error(
                "findActivityByPaymentId error " +
                    "(paymentHashOrTxId:'$paymentHashOrTxId' type:'$type' txType:'$txType' walletId:'$walletId')",
                context = TAG,
            )
        }
    }

    suspend fun getActivities(
        walletId: String? = WalletScope.default,
        filter: ActivityFilter? = null,
        txType: PaymentType? = null,
        tags: List<String>? = null,
        search: String? = null,
        minDate: ULong? = null,
        maxDate: ULong? = null,
        limit: UInt? = null,
        sortDirection: SortDirection? = null,
    ): Result<List<Activity>> = withContext(bgDispatcher) {
        runSuspendCatching {
            coreService.activity.get(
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
        }.onFailure {
            Logger.error(
                "getActivities error. Parameters:" +
                    "\nfilter:$filter " +
                    "txType:$txType " +
                    "tags:$tags " +
                    "search:$search " +
                    "minDate:$minDate " +
                    "maxDate:$maxDate " +
                    "limit:$limit " +
                    "sortDirection:$sortDirection",
                it,
                context = TAG,
            )
        }
    }

    suspend fun getActivity(
        id: String,
        walletId: String = WalletScope.default,
    ): Result<Activity?> = withContext(bgDispatcher) {
        runSuspendCatching {
            coreService.activity.getActivity(id, walletId)
        }.onFailure {
            Logger.error("getActivity error for ID: $id", it, context = TAG)
        }
    }

    suspend fun contactActivities(publicKey: String): Result<List<Activity>> = withContext(ioDispatcher) {
        runSuspendCatching {
            val normalizedKey = PubkyPublicKeyFormat.normalizedStored(publicKey) ?: publicKey
            val matches = getActivities(
                walletId = null,
                filter = ActivityFilter.ALL,
                sortDirection = SortDirection.DESC,
            ).getOrThrow()
                .filter { PubkyPublicKeyFormat.matches(it.contact(), normalizedKey) }
            val boostTxIdsByWallet = matches.map { it.walletId() }.distinct().associateWith {
                getTxIdsInBoostTxIds(it)
            }
            matches.filterNot {
                it.isReplacedSentTransaction(boostTxIdsByWallet[it.walletId()].orEmpty())
            }
        }.onFailure {
            Logger.error("Failed to load contact activities for '$publicKey'", it, context = TAG)
        }
    }

    suspend fun setContact(
        contactPublicKey: String,
        forPaymentId: String,
        syncLdkPayments: Boolean = true,
        walletId: String = WalletScope.default,
    ): Result<Unit> = writeContact(contactPublicKey, forPaymentId, syncLdkPayments, walletId, isOnlyIfNone = false)

    /** Like [setContact] for a payment of this wallet that is recorded, unless it has a contact by then. */
    suspend fun setContactIfNone(contactPublicKey: String, forPaymentId: String): Result<Unit> = writeContact(
        contactPublicKey,
        forPaymentId,
        syncLdkPayments = false,
        walletId = WalletScope.default,
        isOnlyIfNone = true,
    )

    /**
     * Sets the contact as [setContact] says. With [isOnlyIfNone] it goes onto the row as that is then, as Spark or the
     * node can settle the payment since it was read, and only where it has none, as onto each of its replacements.
     */
    private suspend fun writeContact(
        contactPublicKey: String,
        forPaymentId: String,
        syncLdkPayments: Boolean,
        walletId: String,
        isOnlyIfNone: Boolean,
    ): Result<Unit> = withContext(ioDispatcher) {
        runCatching {
            if (syncLdkPayments) {
                syncLdkNodePayments().getOrThrow()
            }

            val normalizedKey = PubkyPublicKeyFormat.normalizedStored(contactPublicKey) ?: contactPublicKey
            val activity = findActivityForPaymentId(forPaymentId, syncLdkPayments, walletId)
            if (activity == null) {
                Logger.warn(
                    "Skipped setting contact for payment '$forPaymentId' because activity was not found",
                    context = TAG,
                )
                return@runCatching
            }
            val updatedAt = nowTimestamp().epochSecond.toULong()
            val updatedActivity = when {
                PubkyPublicKeyFormat.matches(activity.contact(), normalizedKey) -> activity
                isOnlyIfNone -> {
                    val id = activity.rawId()
                    if (!coreService.activity.setStoredContactIfNone(id, walletId, normalizedKey)) return@runCatching
                    notifyActivitiesChanged()
                    activity.withContact(normalizedKey, updatedAt)
                }

                else -> activity.withContact(normalizedKey, updatedAt).also {
                    updateActivity(it.rawId(), it).getOrThrow()
                }
            }
            // The user can have removed the contact since it was set.
            cacheStore.setActivityContact(activity.rawId(), walletId, normalizedKey, keepsRemoval = isOnlyIfNone)
            updateReplacementContactIfNeeded(updatedActivity, normalizedKey, updatedAt, walletId, isOnlyIfNone)
            notifyHardwareContactChanged(walletId)
        }.onFailure {
            Logger.error("Failed to set contact for payment '$forPaymentId'", it, context = TAG)
        }
    }

    suspend fun clearContact(
        forPaymentId: String,
        syncLdkPayments: Boolean = true,
        walletId: String = WalletScope.default,
    ): Result<Unit> = withContext(ioDispatcher) {
        runCatching {
            if (syncLdkPayments) {
                syncLdkNodePayments().getOrThrow()
            }

            val activity = findActivityForPaymentId(forPaymentId, syncLdkPayments, walletId)
            if (activity == null) {
                Logger.warn(
                    "Skipped clearing contact for payment '$forPaymentId' because activity was not found",
                    context = TAG,
                )
                return@runCatching
            }
            if (activity.contact() == null) return@runCatching

            cacheStore.setActivityContact(activity.rawId(), walletId, contact = null)
            val updatedAt = nowTimestamp().epochSecond.toULong()
            val updatedActivity = activity.withContact(null, updatedAt)
            updateActivity(updatedActivity.rawId(), updatedActivity).getOrThrow()
            updateReplacementContactIfNeeded(updatedActivity, null, updatedAt, walletId)
            notifyHardwareContactChanged(walletId)
        }.onFailure {
            Logger.error("Failed to clear contact for payment '$forPaymentId'", it, context = TAG)
        }
    }

    // The metadata backup carries a hardware payment's contact with its tags, as its activity is in no backup.
    private fun notifyHardwareContactChanged(walletId: String) {
        if (walletId != WalletScope.default) notifyActivitiesChanged(tagsChanged = true)
    }

    private suspend fun updateReplacementContactIfNeeded(
        activity: Activity,
        normalizedKey: String?,
        updatedAt: ULong,
        walletId: String = WalletScope.default,
        isOnlyIfNone: Boolean = false,
    ) {
        if (activity !is Activity.Onchain || activity.v1.doesExist || activity.v1.txType != PaymentType.SENT) return

        getActivities(walletId = walletId, filter = ActivityFilter.ONCHAIN).getOrThrow()
            .filterIsInstance<Activity.Onchain>()
            .filter { activity.v1.txId in it.v1.boostTxIds }
            .filterNot { PubkyPublicKeyFormat.matches(it.v1.contact, normalizedKey) }
            .forEach {
                if (isOnlyIfNone && normalizedKey != null) {
                    if (coreService.activity.setStoredContactIfNone(it.rawId(), walletId, normalizedKey)) {
                        notifyActivitiesChanged()
                    }
                    return@forEach
                }
                val updatedReplacement = Activity.Onchain(it.v1.copy(contact = normalizedKey, updatedAt = updatedAt))
                updateActivity(updatedReplacement.rawId(), updatedReplacement).getOrThrow()
            }
    }

    private suspend fun findActivityForPaymentId(
        forPaymentId: String,
        syncLdkPayments: Boolean,
        walletId: String = WalletScope.default,
    ): Activity? {
        val activity = getActivityByPaymentId(forPaymentId, walletId)
        if (activity != null) return activity
        if (!syncLdkPayments) return null

        syncActivities(requireFresh = true).getOrThrow()
        return getActivityByPaymentId(forPaymentId, walletId)
    }

    /** The activity for [forPaymentId], a payment hash, activity ID or on-chain txid. */
    suspend fun getActivityByPaymentId(
        forPaymentId: String,
        walletId: String = WalletScope.default,
    ): Activity? = coreService.activity.getActivity(forPaymentId, walletId)
        ?: getOnchainActivityByTxId(forPaymentId, walletId)?.let { Activity.Onchain(it) }

    private fun Activity.withContact(normalizedKey: String?, updatedAt: ULong): Activity = when (this) {
        is Activity.Lightning -> Activity.Lightning(v1.copy(contact = normalizedKey, updatedAt = updatedAt))
        is Activity.Onchain -> Activity.Onchain(v1.copy(contact = normalizedKey, updatedAt = updatedAt))
    }

    suspend fun savePendingLightningMessage(
        paymentHash: String,
        message: String,
    ): Result<Unit> = withContext(bgDispatcher) {
        runSuspendCatching {
            cacheStore.setPendingLightningMessage(paymentHash, message)
        }.onFailure {
            Logger.error("Failed to save pending message for payment '$paymentHash'", it, context = TAG)
        }
    }

    /** Keeps [note] for the payment of [invoice], whose description had no room for it, so its activity shows it. */
    suspend fun keepRequestNote(invoice: String, note: String): Result<Unit> = withContext(bgDispatcher) {
        runSuspendCatching {
            cacheStore.addPaykitRequestNote(Bolt11Invoice.fromStr(invoice).paymentHash(), note)
        }.onFailure {
            Logger.warn("Failed to keep the note of a payment request", it, context = TAG)
        }
    }

    /** Shows [note], a paid request's, on the payment [paymentHash], whose invoice may have had no room for it. */
    suspend fun setRequestNote(paymentHash: String, note: String): Result<Unit> = withContext(bgDispatcher) {
        runSuspendCatching {
            cacheStore.addPaykitRequestNote(paymentHash, note)
            if (coreService.activity.setStoredNoteIfEmpty(paymentHash, WalletScope.default, note)) {
                notifyActivitiesChanged()
            }
        }.onFailure {
            Logger.warn("Failed to show the note of a paid request", it, context = TAG)
        }
    }

    /**
     * Shows [publicKey] on the activity of [paymentId], a payment made through Paykit. Spark can record its row only
     * after Paykit reports the payment, or write it from what it read before, so the contact is always kept for it
     * too. A contact the user set or removed stays as it is. A node that isn't running is never waited for, as what
     * Paykit tells next waits for this: its payments take the kept contact once it runs.
     */
    suspend fun setPaymentContact(publicKey: String, paymentId: String): Result<Unit> = withContext(bgDispatcher) {
        runSuspendCatching {
            // Kept before the row is read, so one written from then on has its contact either way.
            cacheStore.addPaykitPaymentContact(paymentId, PubkyPublicKeyFormat.normalizedStored(publicKey) ?: publicKey)
            val activity = getActivityByPaymentId(paymentId) ?: getHardwareActivityByPaymentId(paymentId)
            if (activity != null && (activity.contact() != null || isContactDetached(activity))) {
                return@runSuspendCatching
            }
            val walletId = activity?.walletId() ?: WalletScope.default
            val isNodeRunning = lightningRepo.lightningState.value.nodeLifecycleState.isRunning()
            writeContact(
                publicKey,
                forPaymentId = paymentId,
                syncLdkPayments = walletId == WalletScope.default && isNodeRunning,
                walletId = walletId,
                isOnlyIfNone = true,
            ).getOrThrow()
        }
    }

    /**
     * Drops the contacts kept for Paykit payments whose activity has one or had it removed by the user. Only for before
     * Spark connects, as it writes an activity from what it read before, which may have had no contact yet. Those of a
     * hardware wallet's payments stay, as its activities can go and come back.
     */
    suspend fun dropSettledPaymentContacts(): Unit = withContext(bgDispatcher) {
        runSuspendCatching {
            val cache = cacheStore.data.first()
            if (cache.paykitPaymentContacts.isEmpty()) return@runSuspendCatching
            val settled = cache.paykitPaymentContacts.keys.filterTo(mutableSetOf()) { paymentId ->
                val activity = getActivityByPaymentId(paymentId) ?: return@filterTo false
                activity.contact() != null || cache.isContactDetached(activity.rawId(), activity.walletId())
            }
            if (settled.isNotEmpty()) cacheStore.removePaykitPaymentContacts(settled)
        }.onFailure {
            Logger.warn("Failed to drop kept payment contacts", it, context = TAG)
        }
    }

    private suspend fun getHardwareActivityByPaymentId(paymentId: String): Activity? =
        (coreService.activity.getWalletIds() - WalletScope.default)
            .firstNotNullOfOrNull { getActivityByPaymentId(paymentId, walletId = it) }

    /**
     * Sets the contacts kept for payments a hardware wallet shows only now: those a backup or another device brought,
     * and those Paykit reported paid. Returns whether it set any, or a failure if one couldn't be.
     */
    private suspend fun linkKeptContacts(activities: List<Activity>): Result<Boolean> {
        val cache = cacheStore.data.first()
        if (cache.hwActivityContacts.isEmpty() && cache.paykitPaymentContacts.isEmpty()) return Result.success(false)
        val results = mutableListOf<Result<Unit>>()
        for (payment in activities.filterIsInstance<Activity.Onchain>().filter { it.v1.contact == null }) {
            val publicKey = cache.hwActivityContacts[payment.scopedId()]
                ?: cache.paykitPaymentContacts[payment.v1.txId.lowercase()]
                    .takeIf { payment.v1.txType == PaymentType.SENT }
            if (publicKey == null || isContactDetached(payment)) continue
            results += setContact(publicKey, payment.v1.id, syncLdkPayments = false, walletId = payment.v1.walletId)
        }
        val failure = results.firstNotNullOfOrNull { it.exceptionOrNull() }
        return if (failure == null) Result.success(results.isNotEmpty()) else Result.failure(failure)
    }

    private suspend fun isContactDetached(activity: Activity): Boolean =
        cacheStore.data.first().isContactDetached(activity.rawId(), activity.walletId())

    suspend fun clearPendingLightningMessage(paymentHash: String): Result<Unit> = withContext(bgDispatcher) {
        runSuspendCatching {
            cacheStore.removePendingLightningMessage(paymentHash)
        }.onFailure {
            Logger.error("Failed to clear pending message for payment '$paymentHash'", it, context = TAG)
        }
    }

    /**
     * Stores [message] on the Lightning activity for [paymentHash] unless it already holds a note.
     *
     * The pending message is kept for the payment sync when the activity does not exist yet.
     */
    suspend fun setLightningMessageIfEmpty(
        paymentHash: String,
        message: String,
    ): Result<Unit> = withContext(bgDispatcher) {
        runSuspendCatching {
            coreService.activity.setLightningMessageIfEmpty(paymentHash, message)
            notifyActivitiesChanged()
        }.onFailure {
            Logger.error("Failed to set message for payment '$paymentHash'", it, context = TAG)
        }
    }

    suspend fun getClosedChannels(
        sortDirection: SortDirection = SortDirection.ASC,
    ): Result<List<ClosedChannelDetails>> = withContext(bgDispatcher) {
        runCatching {
            coreService.activity.closedChannels(sortDirection)
        }.onFailure {
            Logger.error("Error getting closed channels (sortDirection=$sortDirection)", it, context = TAG)
        }
    }

    /**
     * Updates an activity
     * @param forceUpdate use it if you want update a deleted activity
     */
    suspend fun updateActivity(
        id: String,
        activity: Activity,
        forceUpdate: Boolean = false,
    ): Result<Unit> = withContext(bgDispatcher) {
        runCatching {
            if (cacheStore.data.first().isActivityDeleted(id, activity.walletId()) && !forceUpdate) {
                Logger.debug("Activity $id was deleted", context = TAG)
                return@withContext Result.failure(
                    Exception(
                        "Activity $id was deleted. If you want update it, set forceUpdate as true"
                    )
                )
            }
            coreService.activity.update(id, activity)
            notifyActivitiesChanged()
        }.onFailure {
            Logger.error("updateActivity error for ID: $id", it, context = TAG)
        }
    }

    /**
     * Updates an activity and marks the old one as removed from mempool (for RBF).
     * In case of failure in the update or marking as removed, the data will be cached
     * to try again on the next sync.
     */
    suspend fun replaceActivity(
        id: String,
        activityIdToDelete: String,
        activity: Activity,
    ): Result<Unit> = withContext(bgDispatcher) {
        updateActivity(
            id = id,
            activity = activity
        ).onSuccess {
            Logger.debug("Activity $id updated with success. new data: $activity", context = TAG)
            val tags = coreService.activity.tags(activityIdToDelete, WalletScope.default)
            addTagsToActivity(activityId = id, tags = tags)
        }.onFailure {
            Logger.error(
                "updateActivity error: id:$id, activityIdToDelete:$activityIdToDelete activity:$activity",
                it,
                context = TAG,
            )
        }
    }

    private suspend fun boostPendingActivities() = withContext(bgDispatcher) {
        cacheStore.data.first().pendingBoostActivities.map { pendingBoostActivity ->
            async {
                findActivityByPaymentId(
                    paymentHashOrTxId = pendingBoostActivity.txId,
                    type = ActivityFilter.ONCHAIN,
                    txType = PaymentType.SENT
                ).onSuccess { activityToUpdate ->
                    Logger.debug("boostPendingActivities = Activity found: ${activityToUpdate.rawId()}", context = TAG)

                    val newOnChainActivity = activityToUpdate as? Activity.Onchain ?: return@onSuccess

                    if ((newOnChainActivity.v1.updatedAt ?: 0u) > pendingBoostActivity.updatedAt) {
                        cacheStore.removeActivityFromPendingBoost(pendingBoostActivity)
                        return@onSuccess
                    }

                    val updatedBoostTxIds = if (pendingBoostActivity.parentTxId != null) {
                        newOnChainActivity.v1.boostTxIds + pendingBoostActivity.parentTxId
                    } else {
                        newOnChainActivity.v1.boostTxIds
                    }

                    val updatedActivity = Activity.Onchain(
                        v1 = newOnChainActivity.v1.copy(
                            isBoosted = true,
                            boostTxIds = updatedBoostTxIds,
                            updatedAt = pendingBoostActivity.updatedAt
                        )
                    )

                    if (pendingBoostActivity.activityToDelete != null) {
                        replaceActivity(
                            id = updatedActivity.v1.id,
                            activity = updatedActivity,
                            activityIdToDelete = pendingBoostActivity.activityToDelete
                        ).onSuccess {
                            cacheStore.removeActivityFromPendingBoost(pendingBoostActivity)
                        }
                    } else {
                        updateActivity(
                            id = updatedActivity.v1.id,
                            activity = updatedActivity
                        ).onSuccess {
                            cacheStore.removeActivityFromPendingBoost(pendingBoostActivity)
                        }
                    }
                }
            }
        }.awaitAll()
    }

    suspend fun deleteActivity(
        id: String,
        walletId: String = WalletScope.default,
    ): Result<Unit> = withContext(bgDispatcher) {
        runSuspendCatching {
            val deleted = coreService.activity.delete(id, walletId)
            check(deleted) { "Activity not deleted" }
            cacheStore.addActivityToDeletedList(id, walletId)
            notifyActivitiesChanged(tagsChanged = true)
        }.onFailure {
            Logger.error("deleteActivity error for ID: $id", it, context = TAG)
        }
    }

    suspend fun insertActivity(activity: Activity): Result<Unit> = withContext(bgDispatcher) {
        runCatching {
            if (cacheStore.data.first().isActivityDeleted(activity.rawId(), activity.walletId())) {
                Logger.debug("Activity ${activity.rawId()} was deleted, skipping", context = TAG)
                return@withContext Result.failure(Exception("Activity ${activity.rawId()} was deleted"))
            }
            coreService.activity.insert(activity)
            notifyActivitiesChanged()
        }.onFailure {
            Logger.error("insertActivity error", it, context = TAG)
        }
    }

    /** Saves [activity], unless the wallet it is saved for is wiped before its row is written. */
    suspend fun upsertActivity(activity: Activity): Result<Unit> {
        // None while a migration sets the wallet up, whose rows are saved as they come.
        val walletGeneration = connectionRecovery.currentGeneration()
        return withContext(bgDispatcher) {
            runCatching {
                val id = activity.rawId()
                if (cacheStore.data.first().isActivityDeleted(id, activity.walletId())) {
                    Logger.debug("Activity $id was deleted, skipping", context = TAG)
                    return@withContext Result.failure(ActivityDeletedError(id))
                }
                coreService.activity.upsert(activity) {
                    walletGeneration == null || connectionRecovery.isCurrentGeneration(walletGeneration)
                }
                notifyActivitiesChanged()
            }.onFailure {
                Logger.error("upsertActivity error", it, context = TAG)
            }
        }
    }

    /** Marks the stored Lightning send [id] failed while it is still pending; its status after it, null without one. */
    suspend fun failPendingLightningSend(id: String): Result<PaymentState?> = withContext(bgDispatcher) {
        runSuspendCatching {
            coreService.activity.failPendingLightningSend(id).also { notifyActivitiesChanged() }
        }.onFailure {
            Logger.error("failPendingLightningSend error for ID: $id", it, context = TAG)
        }
    }

    /**
     * Saves [activity] of the open wallet, unless there is one with its ID or the user deleted that. Saves none while
     * the wallet is wiped, nor once it was.
     */
    suspend fun insertMissing(activity: Activity): Result<Unit> {
        val walletGeneration = connectionRecovery.currentGeneration() ?: return Result.success(Unit)
        return withContext(bgDispatcher) {
            runSuspendCatching {
                if (cacheStore.data.first().isActivityDeleted(activity.rawId(), activity.walletId())) {
                    return@runSuspendCatching
                }
                val isInserted = coreService.activity.insertMissing(listOf(activity)) {
                    connectionRecovery.isCurrentGeneration(walletGeneration)
                }
                if (isInserted) notifyActivitiesChanged()
            }.onFailure {
                Logger.error("Failed to insert a missing activity", it, context = TAG)
            }
        }
    }

    suspend fun addActivityToPendingBoost(pendingBoostActivity: PendingBoostActivity) = withContext(bgDispatcher) {
        cacheStore.addActivityToPendingBoost(pendingBoostActivity)
    }

    @VisibleForTesting
    suspend fun addTagsToActivity(
        activityId: String,
        tags: List<String>,
        walletId: String = WalletScope.default,
    ): Result<Unit> = withContext(bgDispatcher) {
        runSuspendCatching {
            checkNotNull(coreService.activity.getActivity(activityId, walletId)) {
                "Activity with ID $activityId not found"
            }

            val existingTags = coreService.activity.tags(activityId, walletId)
            val newTags = tags.filter { it.isNotBlank() && it !in existingTags }

            if (newTags.isNotEmpty()) {
                coreService.activity.appendTags(activityId, newTags, walletId).getOrThrow()
                notifyActivitiesChanged(tagsChanged = true)
                Logger.info("Added ${newTags.size} new tags to activity $activityId", context = TAG)
            } else {
                Logger.info("No new tags to add to activity $activityId", context = TAG)
            }
        }.onFailure {
            Logger.error("addTagsToActivity error for activity $activityId", it, context = TAG)
        }
    }

    /**
     * Adds tags to an activity with business logic validation
     */
    suspend fun addTagsToTransaction(
        paymentHashOrTxId: String,
        type: ActivityFilter,
        txType: PaymentType?,
        tags: List<String>,
    ): Result<Unit> = withContext(bgDispatcher) {
        if (tags.isEmpty()) return@withContext Result.failure(IllegalArgumentException("No tags selected"))

        findActivityByPaymentId(
            paymentHashOrTxId = paymentHashOrTxId,
            type = type,
            txType = txType
        ).mapCatching { activity ->
            addTagsToActivity(activity.rawId(), tags = tags).getOrThrow()
        }
    }

    /**
     * Removes tags from an activity
     */
    suspend fun removeTagsFromActivity(
        activityId: String,
        tags: List<String>,
        walletId: String = WalletScope.default,
    ): Result<Unit> =
        withContext(bgDispatcher) {
            runSuspendCatching {
                checkNotNull(coreService.activity.getActivity(activityId, walletId)) {
                    "Activity with ID $activityId not found"
                }

                coreService.activity.dropTags(activityId, tags, walletId)
                notifyActivitiesChanged(tagsChanged = true)
                Logger.info("Removed ${tags.size} tags from activity $activityId", context = TAG)
            }.onFailure {
                Logger.error("removeTagsFromActivity error for activity $activityId", it, context = TAG)
            }
        }

    /**
     * Gets all tags for an activity
     */
    suspend fun getActivityTags(
        activityId: String,
        walletId: String = WalletScope.default,
    ): Result<List<String>> = withContext(bgDispatcher) {
        runSuspendCatching {
            coreService.activity.tags(activityId, walletId)
        }.onFailure {
            Logger.error("getActivityTags error for activity $activityId", it, context = TAG)
        }
    }

    suspend fun getAllAvailableTags(): Result<List<String>> = withContext(bgDispatcher) {
        runCatching {
            coreService.activity.allPossibleTags()
        }.onSuccess { tags ->
            _state.update { it.copy(tags = tags.toImmutableList()) }
        }.onFailure {
            Logger.error("getAllAvailableTags error", it, context = TAG)
        }
    }

    /** What the activity backup holds, read in one Core-queue step so no payment sync writes between its parts. */
    suspend fun getBackupSnapshot(): Result<ActivityBackupSnapshot> = withContext(bgDispatcher) {
        runSuspendCatching { coreService.activity.backupSnapshot() }
            .onFailure { Logger.error("Failed to read the activity backup snapshot", it, context = TAG) }
    }

    /**
     * Get all [ActivityTags] for backup.
     *
     * Scoped to the default wallet: hardware activities are rebuilt by the device watcher and are not
     * backed up, so a restored hardware [ActivityTags] row would have no parent activity and Core's
     * foreign key would reject it. Hardware tags travel as [PreActivityMetadata] instead, see
     * [getHardwareTagsAsPreActivityMetadata].
     */
    suspend fun getAllActivitiesTags(): Result<List<ActivityTags>> = withContext(bgDispatcher) {
        runCatching {
            coreService.activity.getAllActivitiesTags()
                .filter { it.walletId == WalletScope.default }
        }.onFailure {
            Logger.error("getAllActivityTags error", it, context = TAG)
        }
    }

    /**
     * Hardware wallet tags rendered as [PreActivityMetadata] so they can travel in the metadata backup.
     *
     * Hardware activities are rebuilt by the device watcher and are deliberately not backed up, so a
     * restored hardware [ActivityTags] row would reference a missing activity. Core re-attaches
     * pre-activity metadata when the watcher recreates the activity, matching received activities on
     * address and sent activities on payment id, so the tags land back on the right rows.
     *
     * Every other field is left neutral: Core copies `address`, `feeRate`, `isTransfer` and `channelId`
     * onto the activity it attaches to, and only when they are set, so a tag-only record must not carry
     * them.
     */
    suspend fun getHardwareTagsAsPreActivityMetadata(): Result<List<PreActivityMetadata>> =
        withContext(bgDispatcher) {
            runSuspendCatching {
                val hardwareTags = coreService.activity.getAllActivitiesTags()
                    .filter { it.walletId != WalletScope.default }
                if (hardwareTags.isEmpty()) return@runSuspendCatching emptyList()

                val onchainByScopedId = getOnchainOfAllWallets().associateBy { it.v1.walletId to it.v1.id }

                hardwareTags.mapNotNull { tag ->
                    val activity = onchainByScopedId[tag.walletId to tag.activityId] ?: return@mapNotNull null
                    activity.v1.toPreActivityMetadata(tag.tags)
                }
            }.onFailure {
                Logger.error("getHardwareTagsAsPreActivityMetadata error", it, context = TAG)
            }
        }

    private suspend fun getOnchainOfAllWallets(): List<Activity.Onchain> = coreService.activity.get(
        walletId = null,
        filter = ActivityFilter.ONCHAIN,
        txType = null,
        tags = null,
        search = null,
        minDate = null,
        maxDate = null,
        limit = null,
        sortDirection = null,
    ).filterIsInstance<Activity.Onchain>()

    /**
     * The contacts of hardware wallets' payments by scoped activity ID, for the metadata backup: those the payments
     * have, and those kept for payments a wallet has yet to show.
     */
    suspend fun getHardwareContacts(): Result<Map<String, String>> = withContext(bgDispatcher) {
        runSuspendCatching {
            val kept = cacheStore.data.first().hwActivityContacts
            // Without a hardware wallet no payment is one's, which spares reading them all at every metadata backup.
            if (hwWalletStore.loadKnownDevices().isEmpty()) return@runSuspendCatching kept
            kept + getOnchainOfAllWallets().filter { it.isFromHardwareWallet() }.contacts()
        }.onFailure {
            Logger.error("Failed to read the contacts of hardware payments", it, context = TAG)
        }
    }

    /**
     * Sets [contacts], as [getHardwareContacts] gives them, on the hardware payments without one, and keeps those of
     * payments still to be shown. A contact the user set or removed here stays that way, also once its payment is
     * stored anew. One the user [removed] on another device is kept no longer unless its payment shows it here.
     */
    suspend fun keepHardwareContacts(
        contacts: Map<String, String>,
        removed: Set<String>,
    ): Result<Unit> = withContext(bgDispatcher) {
        runSuspendCatching {
            val gone = removed intersect cacheStore.data.first().hwActivityContacts.keys
            if (contacts.isEmpty() && gone.isEmpty()) return@runSuspendCatching
            val shown = getOnchainOfAllWallets().filter { it.scopedId() in contacts || it.scopedId() in gone }
            val own = shown.contacts()
            cacheStore.keepHwActivityContacts(contacts + own, removed = gone - own.keys)
            linkKeptContacts(shown).getOrThrow()
            Unit
        }.onFailure {
            Logger.error("Failed to keep the contacts of hardware payments", it, context = TAG)
        }
    }

    /** Moves the contacts kept under a wallet's older ID with its tags. */
    suspend fun moveHardwareContacts(fromWalletId: String, toWalletId: String): Result<Unit> =
        withContext(bgDispatcher) {
            runSuspendCatching {
                val shown = getOnchainOfAllWallets().filter { it.walletId() == toWalletId }
                val isMoved = cacheStore.moveHwActivityContacts(fromWalletId, toWalletId, shown.contacts())
                if (!isMoved) return@runSuspendCatching
                notifyActivitiesChanged(tagsChanged = true)
                linkKeptContacts(shown).getOrThrow()
                Unit
            }.onFailure {
                Logger.error("Failed to move the payment contacts of '$fromWalletId'", it, context = TAG)
            }
        }

    /**
     * Replaces the contacts kept for the payments of a wallet that is removed with [contacts]: those it showed if its
     * data is kept, by the ID it is found under again.
     */
    suspend fun replaceHardwareContacts(walletId: String, contacts: Map<String, String>): Result<Unit> =
        withContext(bgDispatcher) {
            runSuspendCatching {
                cacheStore.replaceHwActivityContacts(walletId, contacts)
                notifyActivitiesChanged(tagsChanged = true)
            }.onFailure {
                Logger.error("Failed to replace the payment contacts of '$walletId'", it, context = TAG)
            }
        }

    private fun List<Activity.Onchain>.contacts(): Map<String, String> =
        mapNotNull { payment -> payment.v1.contact?.let { payment.scopedId() to it } }.toMap()

    /**
     * The slice of the metadata backup's tag data that belongs to [walletId], built the same way the
     * envelope builds it so a caller can preserve a wallet's tags across a deletion.
     *
     * Both sources are needed: Core drops the stored [PreActivityMetadata] of a wallet along with its
     * activities, and those rows are not covered by [getHardwareTagsAsPreActivityMetadata], which only
     * renders tags that already reached an activity.
     */
    suspend fun getTagMetadataForWallet(walletId: String): Result<List<PreActivityMetadata>> =
        withContext(bgDispatcher) {
            runSuspendCatching {
                val stored = coreService.activity.getAllPreActivityMetadata()
                    .filter { it.walletId == walletId }
                val rendered = getHardwareTagsAsPreActivityMetadata().getOrThrow()
                    .filter { it.walletId == walletId }
                (stored + rendered).distinctBy { it.walletId to it.paymentId }
            }.onFailure {
                Logger.error("Failed to read tag metadata of '$walletId'", it, context = TAG)
            }
        }

    /**
     * Fill in wallet ids missing from a backup envelope's `activities` slice, letting Core migrate its own
     * model JSON before the app decodes it.
     */
    suspend fun migrateBackupActivitiesJson(json: String): Result<String> = withContext(bgDispatcher) {
        runSuspendCatching {
            coreService.activity.migrateBackupActivitiesJson(json)
        }
    }

    /**
     * Fill in wallet ids missing from a backup envelope's `activityTags` slice.
     */
    suspend fun migrateBackupActivityTagsJson(json: String): Result<String> = withContext(bgDispatcher) {
        runSuspendCatching {
            coreService.activity.migrateBackupActivityTagsJson(json)
        }
    }

    suspend fun getWalletIds(): Result<Set<String>> = withContext(bgDispatcher) {
        runSuspendCatching {
            coreService.activity.getWalletIds()
        }.onFailure {
            Logger.error("Failed to get activity wallet IDs", it, context = TAG)
        }
    }

    /**
     * Applies each slice of the backup envelope on its own so one rejected record cannot discard the others.
     * Core fails a bulk write as a whole, so applying all three slices together would let a single unusable tag cost
     * the activities and the closed channels too. The overall result still fails when any slice failed, keeping
     * [BackupRepo] from treating a partial restore as authoritative and rewriting a good backup with it.
     * Observers are notified whenever at least one slice was applied, and the tag signal only fires when the
     * tags slice itself was applied, so a rejected tags slice cannot mark the metadata backup as changed.
     * A restored on-chain activity whose transaction the node sync already stored under another id (bitkit-ios keys
     * sends by txid) replaces that row, which is deleted only after the restored one is saved and takes its tags.
     */
    suspend fun restoreFromBackup(payload: ActivityBackupV1): Result<Unit> = restore(payload, onlyMissing = false)

    private suspend fun restore(payload: ActivityBackupV1, onlyMissing: Boolean): Result<Unit> = withContext(
        bgDispatcher
    ) {
        val activities = runSuspendCatching {
            val syncedDuplicates = findSyncedOnchainDuplicates(payload.activities)
            if (onlyMissing) {
                coreService.activity.insertMissing(payload.activities)
            } else {
                coreService.activity.upsertList(payload.activities)
            }
            syncedDuplicates
        }
        val activityTags = runSuspendCatching { coreService.activity.upsertTags(payload.activityTags) }
        val closedChannels = runSuspendCatching {
            coreService.activity.upsertClosedChannelList(payload.closedChannels)
        }
        val results = listOfNotNull(
            "activities" to activities,
            "activityTags" to activityTags,
            "closedChannels" to closedChannels,
            activities.getOrNull()?.let {
                "syncedDuplicates" to runSuspendCatching { mergeSyncedOnchainDuplicates(it) }
            },
        )
        val failures = results.mapNotNull { (slice, result) ->
            result.exceptionOrNull()?.also {
                Logger.error("Failed to restore '$slice' activity backup slice", it, context = TAG)
            }
        }

        if (failures.size < results.size) notifyActivitiesChanged(tagsChanged = activityTags.isSuccess)

        failures.firstOrNull()?.let { return@withContext Result.failure(it) }

        Logger.debug(
            "Restored ${payload.activities.size} activities, ${payload.activityTags.size} activity tags, " +
                "${payload.closedChannels.size} closed channels",
            context = TAG,
        )
        return@withContext Result.success(Unit)
    }

    /**
     * Merges [stored], an activity backup another device on the same wallet stored, without replacing anything here:
     * activities missing here are added unless deleted here, a Lightning activity without a note takes the stored
     * note, a payment without a contact the stored one unless the user removed it here, and the stored tags and closed
     * channels are added to the ones here. Returns whether anything changed.
     */
    suspend fun mergeStoredBackup(stored: ActivityBackupV1): Result<Boolean> = withContext(bgDispatcher) {
        runSuspendCatching {
            val cache = cacheStore.data.first()
            val local = getActivities().getOrThrow().associateBy { it.scopedId() }
            // bitkit-ios keys on-chain sends by txid, so its copy of a transaction held here is left out and its tags
            // move to the id this device uses.
            val localByTx = local.values.filterIsInstance<Activity.Onchain>()
                .associateBy { Triple(it.v1.walletId, it.v1.txId, it.v1.txType) }
            val localIdByStoredId = stored.activities.filterIsInstance<Activity.Onchain>().mapNotNull { remote ->
                val key = Triple(remote.v1.walletId, remote.v1.txId, remote.v1.txType)
                val own = localByTx[key] ?: return@mapNotNull null
                (remote.scopedId() to own.v1.id).takeIf { own.v1.id != remote.v1.id }
            }.toMap()
            val missing = stored.activities.filter {
                it.scopedId() !in local && it.scopedId() !in localIdByStoredId &&
                    !cache.isActivityDeleted(it.rawId(), it.walletId())
            }
            val notes = stored.activities.filterIsInstance<Activity.Lightning>()
                .filter { remote ->
                    val own = local[remote.scopedId()] as? Activity.Lightning
                    remote.v1.message.isNotEmpty() && own != null && own.v1.message != remote.v1.message
                }
            val localTags = getAllActivitiesTags().getOrThrow()
                .flatMap { entry -> entry.tags.map { Triple(entry.walletId, entry.activityId, it) } }
                .toSet()
            val known = local.keys + missing.map { it.scopedId() }
            val tags = stored.activityTags.map { entry ->
                localIdByStoredId[scopedActivityId(entry.walletId, entry.activityId)]
                    ?.let { entry.copy(activityId = it) } ?: entry
            }.filter { entry ->
                scopedActivityId(entry.walletId, entry.activityId) in known &&
                    entry.tags.any { Triple(entry.walletId, entry.activityId, it) !in localTags }
            }
            val localChannels = getClosedChannels().getOrThrow().map { it.channelId }.toSet()
            val channels = stored.closedChannels.filter { it.channelId !in localChannels }
            if (missing.isNotEmpty() || tags.isNotEmpty() || channels.isNotEmpty()) {
                restore(
                    stored.copy(activities = missing, activityTags = tags, closedChannels = channels),
                    onlyMissing = true,
                ).getOrThrow()
            }
            // A payment sync can store a missing activity first, so its stored note is offered too.
            val missingNotes = missing.filterIsInstance<Activity.Lightning>().filter { it.v1.message.isNotEmpty() }
            val noted = (notes + missingNotes).filter {
                coreService.activity.setStoredNoteIfEmpty(it.rawId(), it.walletId(), it.v1.message)
            }
            // A USDT send another device saw delivered keeps that settled delivery over this device's pending copy;
            // a payment sync can store a missing one pending first, so those are offered too.
            val settled = stored.activities.filterIsInstance<Activity.Lightning>()
                .filter { remote ->
                    val own = local[remote.scopedId()] as? Activity.Lightning
                    own?.v1?.withSettledUsdtDelivery(remote.v1) != null ||
                        own == null && remote in missing && remote.v1.crossChain != null
                }
                .filter { coreService.activity.setStoredSettledUsdtDelivery(it.v1) }
            // Only the device that made a payment knows whom it paid. A payment sync can store a missing one first too.
            val linked = stored.activities.filter { remote ->
                val contact = remote.contact() ?: return@filter false
                val id = localIdByStoredId[remote.scopedId()] ?: remote.rawId()
                val own = local[scopedActivityId(remote.walletId(), id)]
                (own != null || remote in missing) && own?.contact() == null &&
                    !cache.isContactDetached(id, remote.walletId()) &&
                    coreService.activity.setStoredContactIfNone(id, remote.walletId(), contact)
            }
            if (noted.isNotEmpty() || settled.isNotEmpty() || linked.isNotEmpty()) notifyActivitiesChanged()
            listOf(missing, tags, channels, noted, settled, linked).any { it.isNotEmpty() }
        }
    }

    private suspend fun findSyncedOnchainDuplicates(activities: List<Activity>): List<SyncedDuplicate> {
        // A sync still waiting for the node has stored nothing and later finds the restored rows by txid
        if (lightningRepo.lightningState.value.nodeLifecycleState.isRunning()) {
            syncMutex.withLock { activeSync }?.let { withTimeoutOrNull(MS_SYNC_TIMEOUT) { it.await() } }
        }
        return activities.filterIsInstance<Activity.Onchain>().map { it.v1 }.mapNotNull { restored ->
            coreService.activity.getOnchainActivityByTxId(restored.txId, restored.walletId)
                ?.takeIf { it.id != restored.id && it.txType == restored.txType }
                ?.let { SyncedDuplicate(synced = it, restoredId = restored.id) }
        }
    }

    private suspend fun mergeSyncedOnchainDuplicates(duplicates: List<SyncedDuplicate>) {
        duplicates.forEach { (synced, restoredId) ->
            val tags = coreService.activity.tags(synced.id, synced.walletId)
            if (tags.isNotEmpty()) coreService.activity.appendTags(restoredId, tags, synced.walletId).getOrThrow()
            coreService.activity.delete(synced.id, synced.walletId)
            Logger.debug("Replaced synced activity '${synced.id}' with restored '$restoredId'", context = TAG)
        }
    }

    suspend fun markAllUnseenActivitiesAsSeen(startedBefore: ULong? = null): Result<Unit> = withContext(bgDispatcher) {
        runCatching {
            coreService.activity.markAllUnseenActivitiesAsSeen(startedBefore)
            notifyActivitiesChanged()
        }.onFailure {
            Logger.error("Failed to mark all activities as seen: $it", it, context = TAG)
        }
    }

    // MARK: - Debug Methods

    /**
     * Removes all activities
     */
    suspend fun removeAllActivities(): Result<Unit> = withContext(bgDispatcher) {
        runCatching {
            coreService.activity.removeAll()
            Logger.info("Removed all activities", context = TAG)
        }.onFailure {
            Logger.error("removeAllActivities error", it, context = TAG)
        }
    }

    /**
     * Generates random test data (regtest only) with business logic
     */
    suspend fun generateTestData(count: Int = 100): Result<Unit> = withContext(bgDispatcher) {
        runCatching {
            val validatedCount = count.coerceIn(1, 1000)
            if (validatedCount != count) {
                Logger.warn("Adjusted test data count from $count to $validatedCount", context = TAG)
            }

            coreService.activity.generateRandomTestData(validatedCount)
            Logger.info("Generated $validatedCount test activities", context = TAG)
        }.onFailure {
            Logger.error("generateTestData error", it, context = TAG)
        }
    }

    companion object {
        private const val TAG = "ActivityRepo"
    }
}

@Immutable
data class ActivityState(
    val tags: ImmutableList<String> = persistentListOf(),
)

/** Activity timestamps are epoch seconds, while pre-activity metadata stores epoch millis. */
private const val SECONDS_TO_MILLIS = 1_000uL

/**
 * Renders an on-chain activity's tags as a [PreActivityMetadata] Core can re-attach later.
 *
 * The lookup key mirrors Core: received activities are matched on `address` with `isReceive` set, sent
 * activities on `paymentId`.
 */
private fun OnchainActivity.toPreActivityMetadata(tags: List<String>): PreActivityMetadata {
    val isReceive = txType == PaymentType.RECEIVED
    return PreActivityMetadata(
        walletId = walletId,
        paymentId = if (isReceive) id else txId,
        tags = tags,
        paymentHash = null,
        txId = txId,
        address = address.takeIf { isReceive },
        isReceive = isReceive,
        feeRate = 0uL,
        isTransfer = false,
        channelId = null,
        createdAt = timestamp * SECONDS_TO_MILLIS,
    )
}

private data class SyncedDuplicate(val synced: OnchainActivity, val restoredId: String)

private data class RbfPublications(
    val generation: Long = 0,
    val replacements: Map<String, Activity.Onchain> = emptyMap(),
)

/** The user deleted the activity, so writing it again is skipped. */
class ActivityDeletedError(id: String) : AppError("Activity $id was deleted")
