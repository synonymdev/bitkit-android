package to.bitkit.repositories

import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.ActivityFilter
import com.synonym.bitkitcore.AddressType
import com.synonym.bitkitcore.PaymentType
import com.synonym.bitkitcore.SortDirection
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.lightningdevkit.ldknode.BalanceDetails
import org.lightningdevkit.ldknode.ChannelDetails
import org.lightningdevkit.ldknode.PendingSweepBalance
import to.bitkit.data.SettingsStore
import to.bitkit.data.dao.TransferDao
import to.bitkit.data.entities.TransferEntity
import to.bitkit.di.BgDispatcher
import to.bitkit.ext.amountSats
import to.bitkit.ext.channelId
import to.bitkit.ext.latestSpendingTxid
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.DEFAULT_ADDRESS_TYPE
import to.bitkit.models.TransferType
import to.bitkit.models.WalletScope
import to.bitkit.models.safe
import to.bitkit.models.toAddressType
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
    private val lightningRepo: LightningRepo,
    private val blocktankRepo: BlocktankRepo,
    private val coreService: CoreService,
    private val transferDao: TransferDao,
    private val settingsStore: SettingsStore,
    private val clock: Clock,
    private val onchainEventPump: Provider<OnchainEventPump>,
    private val sparkExitTip: SparkExitTip = SparkExitTip(),
) {
    val activeTransfers: Flow<List<TransferEntity>> = transferDao.getActiveTransfers()

    /** The countdown of a force close or, without one, a Spark exit, whose heights are read on Spark's chain. */
    val forceCloseRemainingDuration: Flow<String?> = combine(
        activeTransfers,
        lightningRepo.lightningState,
        sparkExitTip.height,
    ) { transfers, lightningState, sparkExitHeight ->
        val forceClose = transfers.firstOrNull { it.type == TransferType.FORCE_CLOSE }
        val sparkExit = transfers.firstOrNull { it.type == TransferType.SPARK_EXIT }
        val (transfer, currentHeight) = when {
            forceClose != null -> forceClose to lightningState.block()?.height
            sparkExit != null -> sparkExit to sparkExitHeight
            else -> return@combine null
        }
        val targetHeight = transfer.claimableAtHeight?.toUInt() ?: return@combine null
        currentHeight ?: return@combine null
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

    suspend fun syncTransferStates(): Result<Unit> = withContext(bgDispatcher) {
        // Also without an active transfer: a peer that closes a channel makes none while the app is closed
        runSuspendCatching { onchainEventPump.get().markChannelCloses() }
            .onFailure { Logger.warn("Failed to mark the closes of channels: ${redacted(it)}", context = TAG) }
        runSuspendCatching {
            val activeTransfers = transferDao.getActiveTransfers().first()
            if (activeTransfers.isEmpty()) return@runSuspendCatching

            val channels = lightningRepo.getChannels() ?: run {
                Logger.debug("Skipped syncing transfers because channels are unavailable", context = TAG)
                return@runSuspendCatching
            }
            val balances = lightningRepo.getBalancesAsync().getOrNull()

            Logger.debug("Syncing ${activeTransfers.size} active transfers", context = TAG)

            settleToSpendingTransfers(activeTransfers, channels)
            settleToSavingsTransfers(activeTransfers, channels, balances)
        }.onSuccess {
            Logger.verbose("syncTransferStates completed", context = TAG)
        }.onFailure { e ->
            Logger.error("syncTransferStates error", e, context = TAG)
        }
    }

    private suspend fun settleToSpendingTransfers(
        activeTransfers: List<TransferEntity>,
        channels: List<ChannelDetails>,
    ) {
        val toSpending = activeTransfers.filter { it.type.isToSpending() }
        if (toSpending.isEmpty()) return

        val hasMissingChannel = toSpending.any { transfer ->
            transfer.lspOrderId == null && transfer.channelId != null &&
                channels.none { it.channelId == transfer.channelId }
        }
        val closedChannelIds = if (hasMissingChannel) loadClosedChannelIds() else emptySet()

        for (transfer in toSpending) {
            val channelId = resolveChannelIdForTransfer(transfer, channels)
            channelId?.let { persistResolvedChannel(transfer, it) }
            val channel = channelId?.let { channels.find { c -> c.channelId == it } }

            when {
                transfer.lspOrderId != null && channel?.isChannelReady == false -> Unit

                transfer.lspOrderId != null -> {
                    markSettled(transfer.id)
                    Logger.info(
                        "Settled transfer '${transfer.id}' for Blocktank order '${transfer.lspOrderId}'",
                        context = TAG,
                    )
                }

                channel?.isChannelReady == true -> {
                    markSettled(transfer.id)
                    Logger.debug("Channel $channelId ready, settled transfer: ${transfer.id}", context = TAG)
                }

                channelId != null && channelId in closedChannelIds -> {
                    markSettled(transfer.id)
                    Logger.info(
                        "Settled transfer '${transfer.id}' for closed channel '$channelId' found in closed channels",
                        context = TAG,
                    )
                }
            }
        }
    }

    private suspend fun loadClosedChannelIds(): Set<String> = runSuspendCatching {
        coreService.activity.closedChannels(SortDirection.DESC).map { it.channelId }.toSet()
    }.onFailure {
        Logger.warn("Failed to load closed channels", it, context = TAG)
    }.getOrDefault(emptySet())

    private suspend fun settleToSavingsTransfers(
        activeTransfers: List<TransferEntity>,
        channels: List<ChannelDetails>,
        balances: BalanceDetails?,
    ) {
        // A Spark exit has no channel; the exit settles its transfer once the sweep reaches savings.
        val toSavings = activeTransfers.filter { it.type.isToSavings() && it.type != TransferType.SPARK_EXIT }
        if (toSavings.isEmpty()) return

        val balanceDetails = balances ?: run {
            Logger.debug("Skipped settling to-savings transfers because balances are unavailable", context = TAG)
            return
        }

        for (transfer in toSavings) {
            val channelId = resolveChannelIdForTransfer(transfer, channels)
            val hasBalance = balanceDetails.lightningBalances.any {
                it.channelId() == channelId
            }

            if (!hasBalance) {
                // A coop close's output needs no sweep, so a pending one means a force close replaced it.
                val hasPendingSweep = channelId != null &&
                    balanceDetails.pendingBalancesFromChannelClosures.any { it.channelId() == channelId }
                val isForceClose = transfer.type == TransferType.FORCE_CLOSE || hasPendingSweep
                if (isForceClose) {
                    settleForceClose(transfer, channelId, balanceDetails.pendingBalancesFromChannelClosures)
                } else {
                    markSettled(transfer.id)
                    Logger.debug(
                        "Channel $channelId balance swept, settled transfer: ${transfer.id}",
                        context = TAG
                    )
                }
            }
        }
    }

    private suspend fun settleForceClose(
        transfer: TransferEntity,
        channelId: String?,
        pendingSweeps: List<PendingSweepBalance>?,
    ) {
        if (channelId == null) return

        if (coreService.activity.hasOnchainActivityForChannel(channelId)) {
            markActivityAsTransferByChannel(channelId)
            markSettled(transfer.id)
            Logger.debug("Force close sweep detected, settled transfer: ${transfer.id}", context = TAG)
            return
        }

        // When LDK batches sweeps from multiple channels into one transaction,
        // the on-chain activity may only be linked to one channel. Fall back to
        // checking if there are no remaining pending sweep balances for this channel.
        val pendingSweep = pendingSweeps?.find { it.channelId() == channelId }

        if (pendingSweep == null) {
            markSettled(transfer.id)
            Logger.debug(
                "Force close sweep completed (no pending sweeps), settled transfer: ${transfer.id}",
                context = TAG,
            )
            return
        }

        val sweepTxid = pendingSweep.latestSpendingTxid()
        if (sweepTxid != null && coreService.activity.hasOnchainActivityForTxid(sweepTxid)) {
            // The sweep tx was already synced as an on-chain activity (linked to another
            // channel in the same batched sweep). Safe to settle this transfer.
            markActivityAsTransfer(sweepTxid, channelId)
            markSettled(transfer.id)
            Logger.debug(
                "Force close batched sweep detected via txid $sweepTxid, settled transfer: ${transfer.id}",
                context = TAG,
            )
            return
        }

        // LDK only adds the sweep's output when more than dust is left after fees. A dust-only
        // sweep has no outputs, every broadcast fails with `bad-txns-vout-empty` and the sweep never
        // resolves, so settle the transfer: those sats can't be claimed.
        val changeType = settingsStore.data.first().selectedAddressType.toAddressType() ?: DEFAULT_ADDRESS_TYPE
        if (canJudgeSweepAsDust(sweepTxid) && isUnsweepable(channelId, pendingSweeps.orEmpty(), changeType)) {
            markSettled(transfer.id)
            Logger.info("Settled force close transfer '${transfer.id}' with an unsweepable sweep", context = TAG)
            return
        }

        Logger.debug("Force close awaiting sweep detection for transfer: ${transfer.id}", context = TAG)
    }

    /**
     * Dust is judged only on complete evidence: no address type change is staged but not yet applied to the node, the
     * wallet's transactions are readable, and the wallet does not already hold the sweep, which is then real whatever
     * the change type is now.
     */
    private suspend fun canJudgeSweepAsDust(sweepTxid: String?): Boolean {
        if (lightningRepo.isChangingAddressType()) return false
        if (sweepTxid == null) return true
        val walletTxids = lightningRepo.walletTxids() ?: return false
        return sweepTxid.lowercase() !in walletTxids
    }

    private suspend fun persistResolvedChannel(transfer: TransferEntity, channelId: String) {
        if (transfer.channelId == null) {
            transferDao.update(transfer.copy(channelId = channelId))
            Logger.debug("Persisted channel '$channelId' for transfer '${transfer.id}'", context = TAG)
        }
        transfer.fundingTxId?.let { markActivityAsTransfer(it, channelId) }
    }

    private suspend fun markActivityAsTransfer(txid: String, channelId: String) {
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
        if (activity.isTransfer && activity.channelId == channelId) return
        val updated = activity.copy(isTransfer = true, channelId = channelId)
        coreService.activity.update(activity.id, Activity.Onchain(updated))
        Logger.debug("Marked activity ${activity.id} as transfer for channel $channelId", context = TAG)
    }

    private suspend fun markActivityAsTransferByChannel(channelId: String) {
        val activities = coreService.activity.get(
            filter = ActivityFilter.ONCHAIN,
            limit = 50u,
            sortDirection = SortDirection.DESC,
        )
        val activity = activities.firstOrNull { it is Activity.Onchain && it.v1.channelId == channelId }
            as? Activity.Onchain ?: return
        if (activity.v1.isTransfer) return
        val updated = activity.v1.copy(isTransfer = true, channelId = channelId)
        coreService.activity.update(activity.v1.id, Activity.Onchain(updated))
        Logger.debug("Marked activity ${activity.v1.id} as transfer for channel $channelId", context = TAG)
    }

    /** Whether a force close replaced the channel's cooperative close, whose output then never reaches savings. */
    suspend fun isCloseReplaced(channelId: String): Boolean = runSuspendCatching {
        coreService.activity.isChannelCloseEvicted(channelId)
    }.onFailure {
        Logger.warn("Failed to check whether the close of channel '$channelId' was replaced", it, context = TAG)
    }.getOrDefault(false)

    /** Resolve channelId: direct transfer data first, then LSP order metadata, then funding tx fallback. */
    suspend fun resolveChannelIdForTransfer(
        transfer: TransferEntity,
        channels: List<ChannelDetails>,
    ): String? {
        transfer.channelId?.let { return it }

        val orderFundingTxId = transfer.lspOrderId?.let { orderId ->
            blocktankRepo.getOrder(orderId).getOrNull()
                ?.channel
                ?.fundingTx
                ?.id
        }
        val fundingTxId = orderFundingTxId ?: transfer.fundingTxId

        return fundingTxId?.let { txid ->
            channels.find { it.fundingTxo?.txid == txid }?.channelId
        }
    }

    companion object {
        private const val TAG = "TransferRepo"

        /** Version, input and output counts and locktime (10 bytes), plus the 2 witness flag bytes. */
        private const val SWEEP_TX_OVERHEAD_WU = 42uL

        /**
         * One input (41 bytes) plus the lightest witness LDK sweeps from an anchor channel (112 WU, the CSV 1 spend of
         * our output from a counterparty close). The sweep balance does not say its input type, so the lower bound
         * keeps a sweepable output from settling early; a dust to_local input, which is heavier, can keep its transfer
         * waiting.
         */
        private const val SWEEP_INPUT_WU = 276uL

        /** LDK's fee floor; the sweeper never pays less. */
        private const val FEERATE_FLOOR_SAT_PER_KW = 253uL

        /**
         * Whether LDK can never give the channel's sweep an output, at any fee rate. Mirrors LDK's
         * `maybe_add_change_output`: the sweeper batches every unconfirmed pending sweep, across channels, into one
         * transaction paying a change output of the wallet's primary address type, and adds that output only when the
         * change left after the fee is at least its dust limit. Each input is priced as the lightest one, at the fee
         * floor. Keep in step with iOS `TransferService.isUnsweepable`.
         */
        internal fun isUnsweepable(
            channelId: String,
            pendingSweeps: List<PendingSweepBalance>,
            changeType: AddressType,
        ): Boolean {
            val ownSweeps = pendingSweeps.filter { it.channelId() == channelId }
            if (ownSweeps.isEmpty() || ownSweeps.any { it is PendingSweepBalance.AwaitingThresholdConfirmations }) {
                return false
            }
            val batch = pendingSweeps.filterNot { it is PendingSweepBalance.AwaitingThresholdConfirmations }
            val totalSats = batch.fold(0uL) { total, sweep -> total.safe() + sweep.amountSats().safe() }
            val inputsWu = batch.size.toULong().safe() * SWEEP_INPUT_WU.safe()
            val changeWu = changeType.outputBytes().safe() * 4uL.safe()
            val weightWu = (SWEEP_TX_OVERHEAD_WU.safe() + inputsWu.safe()).safe() + changeWu.safe()
            val feeSats = (weightWu.safe() * FEERATE_FLOOR_SAT_PER_KW.safe()) / 1000uL
            return totalSats < changeType.dustLimitSats().safe() + feeSats.safe()
        }

        private fun AddressType.outputBytes(): ULong = when (this) {
            AddressType.P2TR -> 43uL
            AddressType.P2WPKH -> 31uL
            AddressType.P2SH -> 32uL
            AddressType.P2WSH -> 43uL
            else -> 34uL
        }

        private fun AddressType.dustLimitSats(): ULong = when (this) {
            AddressType.P2TR -> 330uL
            AddressType.P2WPKH -> 294uL
            AddressType.P2SH -> 540uL
            AddressType.P2WSH -> 330uL
            else -> 546uL
        }
    }
}

/** The tip of the chain the Spark SDK reads, as a running Spark exit last saw it. */
@Singleton
class SparkExitTip @Inject constructor() {
    val height = MutableStateFlow<UInt?>(null)
}
