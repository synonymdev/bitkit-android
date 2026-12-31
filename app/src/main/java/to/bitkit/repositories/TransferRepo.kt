package to.bitkit.repositories

import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.PaymentType
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import to.bitkit.data.dao.TransferDao
import to.bitkit.data.entities.TransferEntity
import to.bitkit.di.BgDispatcher
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.TransferType
import to.bitkit.models.WalletScope
import to.bitkit.onchain.OnchainEventPump
import to.bitkit.onchain.redacted
import to.bitkit.services.CoreService
import to.bitkit.utils.BlockTimeHelpers
import to.bitkit.utils.Logger
import java.util.UUID
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

@OptIn(ExperimentalTime::class)
@Singleton
class TransferRepo @Inject constructor(
    @BgDispatcher private val bgDispatcher: CoroutineDispatcher,
    private val blocktankRepo: BlocktankRepo,
    private val coreService: CoreService,
    private val transferDao: TransferDao,
    private val clock: Clock,
    private val onchainEventPump: Provider<OnchainEventPump>,
    private val backupRepo: Provider<BackupRepo>,
    private val nodeRecordRepo: NodeRecordRepo,
    private val sparkExitTip: SparkExitTip = SparkExitTip(),
) {
    val activeTransfers: Flow<List<TransferEntity>> = transferDao.getActiveTransfers()

    /** The countdown of a Spark exit, whose heights are read on Spark's chain. */
    val sparkExitRemainingDuration: Flow<String?> = combine(activeTransfers, sparkExitTip.height) { transfers, height ->
        val exit = transfers.firstOrNull { it.type == TransferType.SPARK_EXIT }
        val targetHeight = exit?.claimableAtHeight?.toUInt() ?: return@combine null
        val currentHeight = height ?: return@combine null
        val remaining = BlockTimeHelpers.blocksRemaining(targetHeight, currentHeight)
        if (remaining <= 0) return@combine null
        BlockTimeHelpers.getDurationForBlocks(remaining)
    }

    suspend fun createTransfer(
        type: TransferType,
        amountSats: Long,
        channelId: String? = null,
        fundingTxId: String? = null,
        lspOrderId: String? = null,
        claimableAtHeight: UInt? = null,
        txTotalSats: Long? = null,
        preTransferOnchainSats: Long? = null,
    ): Result<String> = withContext(bgDispatcher) {
        runCatching {
            val id = UUID.randomUUID().toString()
            transferDao.insert(
                TransferEntity(
                    id = id,
                    type = type,
                    amountSats = amountSats,
                    channelId = channelId,
                    fundingTxId = fundingTxId,
                    lspOrderId = lspOrderId,
                    isSettled = false,
                    createdAt = clock.now().epochSeconds,
                    claimableAtHeight = claimableAtHeight?.toInt(),
                    txTotalSats = txTotalSats,
                    preTransferOnchainSats = preTransferOnchainSats,
                )
            )
            Logger.info("Created transfer: id=$id type=$type channelId=$channelId", context = TAG)
            id
        }.onFailure { e ->
            Logger.error("Failed to create transfer", e, context = TAG)
        }
    }

    // Settled transfers must be kept: [getChannelIdsByFundingTxId] recovers the transfer flag for a
    // hardware wallet's funding tx after the device is removed and re-paired, and removal deletes the
    // activities but not these records. Deleting on settle, or wiring up TransferDao.deleteOldSettled,
    // regresses synonymdev/bitkit-android#1130.
    suspend fun markSettled(id: String): Result<Unit> = withContext(bgDispatcher) {
        runCatching {
            val settledAt = clock.now().epochSeconds
            transferDao.markSettled(id, settledAt)
            Logger.info("Settled transfer: $id", context = TAG)
        }.onFailure { e ->
            Logger.error("Failed to settle transfer", e, context = TAG)
        }
    }

    /** Moves a transfer's countdown target, as a Spark exit learns when its timelocks mature. */
    suspend fun updateClaimableAtHeight(
        id: String,
        claimableAtHeight: UInt?
    ): Result<Unit> = withContext(bgDispatcher) {
        runSuspendCatching { transferDao.updateClaimableAtHeight(id, claimableAtHeight?.toInt()) }
    }

    suspend fun isSettled(id: String): Result<Boolean> = withContext(bgDispatcher) {
        runSuspendCatching { transferDao.getById(id)?.isSettled ?: true }
    }

    suspend fun findLspOrderIdByFundingTxId(fundingTxId: String): Result<String?> = withContext(bgDispatcher) {
        runSuspendCatching {
            transferDao.getByFundingTxId(fundingTxId)?.lspOrderId
        }.onFailure {
            Logger.warn("Failed to find a transfer by its funding: ${redacted(it)}", context = TAG)
        }
    }

    /**
     * Maps funding tx id to channel id for every transfer Bitkit recorded itself.
     *
     * Removing a hardware wallet deletes its activities but never these records, so they are what
     * lets a re-paired wallet's rediscovered funding tx read as a transfer again instead of a plain
     * send. Settled transfers are included on purpose: [syncTransferStates] only re-marks transfers
     * that are still active, and a settled one is exactly the case that regresses.
     */
    suspend fun getChannelIdsByFundingTxId(): Result<Map<String, String>> = withContext(bgDispatcher) {
        runSuspendCatching {
            transferDao.getAll()
                .mapNotNull { transfer ->
                    val fundingTxId = transfer.fundingTxId ?: return@mapNotNull null
                    val channelId = transfer.channelId ?: return@mapNotNull null
                    fundingTxId to channelId
                }
                .distinctBy { it.first }
                .toMap()
        }.onFailure {
            Logger.warn("Failed to load channel ids by funding txid", it, context = TAG)
        }
    }

    /** Marks what closed a channel, settles the transfers of channels and completes the [NodeRecordRepo]'s record. */
    suspend fun syncTransferStates(): Result<Unit> = withContext(bgDispatcher) {
        // Also without an active transfer: a peer that closes a channel makes none while the app is closed
        runSuspendCatching { onchainEventPump.get().markChannelCloses() }
            .onFailure { Logger.warn("Failed to mark the closes of channels: ${redacted(it)}", context = TAG) }
        // A restore settles its transfers itself, once the orders and the activities are back
        if (backupRepo.get().isRestoreInProgress()) return@withContext Result.success(Unit)
        nodeRecordRepo.recordChannels()
        settleChannelTransfers()
    }

    /**
     * Settles every transfer that only a Lightning node could end: all but a Spark exit, whatever is known of its
     * channel or order. Backups of an earlier version can bring them at any time. The paid orders without a channel go
     * into the record for support first, so a failure to write them settles nothing yet.
     */
    suspend fun settleChannelTransfers(): Result<Unit> = withContext(bgDispatcher) {
        runSuspendCatching {
            val transfers = transferDao.getActiveTransfers().first().filterNot { it.type == TransferType.SPARK_EXIT }
            nodeRecordRepo.recordOrders(transfers)
            if (transfers.isEmpty()) return@runSuspendCatching
            val closedChannels = coreService.activity.closedChannelFundings()
                .entries.associate { (funding, channelId) -> funding.txid.lowercase() to channelId }
            transfers.forEach { transfer ->
                if (transfer.type.isToSpending()) {
                    runSuspendCatching { markFunding(transfer, closedChannels) }.onFailure {
                        Logger.warn("Failed to mark a funding as a transfer: ${redacted(it)}", context = TAG)
                    }
                }
                markSettled(transfer.id).getOrThrow()
            }
        }.onFailure { Logger.error("Failed to settle the transfers of channels", it, context = TAG) }
    }

    /** The payment that funded a channel stays a transfer in the activity list, also when its channel is not known. */
    private suspend fun markFunding(transfer: TransferEntity, closedChannels: Map<String, String>) {
        val channelId = transfer.channelId
            ?: transfer.lspOrderId?.let { orderFundingTxid(it) }?.let { closedChannels[it.lowercase()] }
            ?: transfer.fundingTxId?.let { closedChannels[it.lowercase()] }
        if (transfer.channelId == null && channelId != null) transferDao.update(transfer.copy(channelId = channelId))
        transfer.fundingTxId?.let { markActivityAsTransfer(it, channelId) }
    }

    private suspend fun orderFundingTxid(orderId: String): String? =
        blocktankRepo.getOrder(orderId).getOrNull()?.channel?.fundingTx?.id

    private suspend fun markActivityAsTransfer(txid: String, channelId: String?) {
        val walletIds = listOf(WalletScope.default) +
            (coreService.activity.getWalletIds() - WalletScope.default)
        val activity = walletIds.mapNotNull {
            coreService.activity.getOnchainActivityByTxId(txid, it)
        }
            .let { matches ->
                matches.firstOrNull { it.isTransfer }
                    ?: matches.firstOrNull {
                        it.walletId != WalletScope.default && it.txType == PaymentType.SENT
                    }
                    ?: matches.firstOrNull()
            } ?: return
        val updated = activity.copy(isTransfer = true, channelId = channelId ?: activity.channelId)
        if (updated == activity) return
        coreService.activity.update(activity.id, Activity.Onchain(updated))
        Logger.debug("Marked activity ${activity.id} as a transfer", context = TAG)
    }

    companion object {
        private const val TAG = "TransferRepo"
    }
}

/** The tip of the chain the Spark SDK reads, as a running Spark exit last saw it. */
@Singleton
class SparkExitTip @Inject constructor() {
    val height = MutableStateFlow<UInt?>(null)
}
