package to.bitkit.usecases

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.lightningdevkit.ldknode.BalanceDetails
import org.lightningdevkit.ldknode.BalanceSource
import org.lightningdevkit.ldknode.ChannelDetails
import org.lightningdevkit.ldknode.LightningBalance
import org.lightningdevkit.ldknode.PendingSweepBalance
import to.bitkit.data.CacheStore
import to.bitkit.data.SettingsStore
import to.bitkit.data.entities.TransferEntity
import to.bitkit.di.BgDispatcher
import to.bitkit.env.Defaults
import to.bitkit.ext.amountSats
import to.bitkit.ext.channelId
import to.bitkit.ext.latestSpendingTxid
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.totalNextOutboundHtlcLimitSats
import to.bitkit.models.BalanceState
import to.bitkit.models.CloseToSavings
import to.bitkit.models.DEFAULT_ADDRESS_TYPE
import to.bitkit.models.SparkExitToSavings
import to.bitkit.models.TransferType
import to.bitkit.models.safe
import to.bitkit.models.toAddressType
import to.bitkit.models.toBalance
import to.bitkit.onchain.OnchainBalance
import to.bitkit.onchain.OnchainReadiness
import to.bitkit.repositories.HwWalletRepo
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.SparkExitRepo
import to.bitkit.repositories.SparkExitState
import to.bitkit.repositories.SparkRepo
import to.bitkit.repositories.SparkState
import to.bitkit.repositories.TransferRepo
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import to.bitkit.utils.jsonLogOf
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

@Singleton
class DeriveBalanceStateUseCase @Inject constructor(
    @BgDispatcher private val bgDispatcher: CoroutineDispatcher,
    private val lightningRepo: LightningRepo,
    private val transferRepo: TransferRepo,
    private val settingsStore: SettingsStore,
    private val hwWalletRepo: HwWalletRepo,
    private val sparkRepo: SparkRepo,
    private val sparkExitRepo: SparkExitRepo,
    private val cacheStore: CacheStore,
    private val onchainReadiness: OnchainReadiness,
) {
    @Volatile
    private var lastListing: Listing? = null

    /**
     * The balances as they can be read now. It waits neither for the node nor for a sync.
     *
     * [node] is what the node told just now. Without it, its share of Spending and the closes on their way to savings
     * are those of [previous], the balance that was shown or saved last. A call with it and one without it are the same
     * sum, so that a node that starts changes no total.
     */
    suspend operator fun invoke(
        previous: BalanceState?,
        node: BalanceDetails? = null,
    ): Result<BalanceState> = withContext(bgDispatcher) {
        runSuspendCatching {
            // Read together: an exit moves money from one to the other
            val spark = sparkRepo.state.value
            val exit = sparkExitRepo.state.value
            val transfers = transferRepo.activeTransfers.first()
            val (onchain, listed) = readSavings(needsList = hasSweeps(node, previous))

            val sparkShare = getSparkShare(spark, exit, previous)
            val nodeShare = node?.let { getNodeShare(it, transfers) } ?: getSavedNodeShare(previous, sparkShare)
            val savedOnchainSats = getSavedOnchainSats(onchain)
            val closes = when {
                node != null -> getCloses(node, transfers, listed, previous?.closesToSavings, savedOnchainSats != null)
                previous == null -> emptyList()
                else -> previous.closesToSavings?.let { updateCloses(it, transfers, listed) }
            }
            val closesSats = closes?.filterNot { it.isListed }?.sumSats { it.sats } ?: getClosesOfTransfers(transfers)
            val exits = getSparkExits(transfers, exit, previous?.sparkExitToSavings)
            // Spark's share is not known when it could not be read and an earlier version saved none
            val sparkSats = sparkShare?.sats ?: getUnknownSparkSats(previous, nodeShare)
            val sparkPendingSats = sparkShare?.pendingSats
                ?: previous?.sparkPendingDepositSats ?: spark.pendingDepositSats
            val isSplitKnown = nodeShare.isKnown && sparkShare?.isGuess == false

            val spendableSats = onchain?.spendableSats ?: 0uL
            val maxSendOnchainSats = quoteMaxSendAmount(spendableSats)

            val balanceState = BalanceState(
                totalOnchainSats = savedOnchainSats ?: onchain?.totalSats ?: previous?.totalOnchainSats ?: 0uL,
                totalLightningSats = nodeShare.sats.safe() + sparkSats.safe(),
                maxSendLightningSats = getMaxSendLightning(spark, previous),
                maxSendOnchainSats = maxSendOnchainSats ?: withoutFeeShare(spendableSats),
                unquotedOnchainSats = spendableSats.takeIf { maxSendOnchainSats == null },
                balanceInTransferToSavings = closesSats.safe() + exits.sumSats { it.sats }.safe(),
                balanceInTransferToSpending = nodeShare.pendingSats.safe() + sparkPendingSats.safe(),
                hardwareWallets = hwWalletRepo.wallets.value.map { it.toBalance() },
                nodeSpendingSats = nodeShare.sats.takeIf { isSplitKnown },
                nodePendingSats = nodeShare.pendingSats.takeIf { isSplitKnown },
                sparkSpendingSats = sparkShare?.sats?.takeIf { isSplitKnown },
                sparkPendingDepositSats = sparkPendingSats.takeIf { sparkShare != null },
                sparkBalanceSats = sparkShare?.sats?.takeUnless { isSplitKnown },
                closesToSavings = closes,
                sparkExitToSavings = exits.firstOrNull { it.transferId == exit.record?.transferId }
                    ?: exits.firstOrNull { it == previous?.sparkExitToSavings },
            )

            Logger.verbose("Active transfers: ${jsonLogOf(transfers)}", context = TAG)
            Logger.verbose("Balances in ldk-node: ${node?.let { jsonLogOf(it) }}", context = TAG)
            Logger.verbose("Balances in state: ${jsonLogOf(balanceState)}", context = TAG)

            return@runSuspendCatching balanceState
        }
    }

    /** The saved number while the wallet's own says nothing. A restored wallet has none, and shows what it found. */
    private suspend fun getSavedOnchainSats(onchain: OnchainBalance?): ULong? =
        if (onchain == null || onchainReadiness.state.value.showsSavedBalance) {
            cacheStore.data.first().balance?.totalOnchainSats
        } else {
            null
        }

    /** A payment goes over one rail, so the larger of the two balances caps it; Spark keeps its fee. */
    private fun getMaxSendLightning(spark: SparkState, previous: BalanceState?): ULong {
        val channels = lightningRepo.getChannels()
        return when {
            channels != null -> maxOf(channels.totalNextOutboundHtlcLimitSats(), spark.sendableSats)
            spark.isReady -> spark.sendableSats
            else -> previous?.maxSendLightningSats ?: 0uL
        }
    }

    /** [isKnown] is false for a split that is only a guess. */
    private data class NodeShare(val sats: ULong, val pendingSats: ULong, val isKnown: Boolean)

    private suspend fun getNodeShare(node: BalanceDetails, transfers: List<TransferEntity>): NodeShare {
        val channels = lightningRepo.getChannels().orEmpty()
        val pendingChannelsSats = getPendingChannelsSats(transfers, channels, node)
        val toSavingsSats = getTransfersToSavings(transfers, channels, node).sumSats { it.sats }
        val lingeringCoopCloseSats = getLingeringCoopCloseSats(transfers, channels, node)
        val afterPendingChannels = node.totalLightningBalanceSats.safe() - pendingChannelsSats.safe()
        val afterClosingChannels = afterPendingChannels.safe() - toSavingsSats.safe()
        return NodeShare(
            sats = afterClosingChannels.safe() - lingeringCoopCloseSats.safe(),
            pendingSats = pendingChannelsSats,
            isKnown = true,
        )
    }

    /** An earlier version saved one number for both. What Spark is known to have is taken out of it. */
    private fun getSavedNodeShare(previous: BalanceState?, spark: SparkShare?): NodeShare {
        if (previous == null) return NodeShare(0uL, 0uL, isKnown = true)
        previous.nodeSpendingSats?.let { return NodeShare(it, previous.nodePendingSats ?: 0uL, isKnown = true) }
        val sparkSats = previous.sparkBalanceSats ?: spark?.sats ?: 0uL
        val sparkPendingSats = previous.sparkPendingDepositSats ?: spark?.pendingSats ?: 0uL
        return NodeShare(
            sats = previous.totalLightningSats.safe() - sparkSats.safe(),
            pendingSats = previous.balanceInTransferToSpending.safe() - sparkPendingSats.safe(),
            isKnown = false,
        )
    }

    /** [isGuess] is set for the share an earlier version saved: Spark told none since. */
    private data class SparkShare(val sats: ULong, val pendingSats: ULong, val isGuess: Boolean)

    /**
     * What Spark told in this run of the app, else what was saved. Null when an earlier version saved a number for
     * both and not Spark's part of it. 0 only when Spark said so or was never read.
     */
    private fun getSparkShare(spark: SparkState, exit: SparkExitState, previous: BalanceState?): SparkShare? {
        if (!spark.isSupported) return SparkShare(0uL, 0uL, isGuess = false)
        // What an exit leaves on Spark is only in its record
        val isRead = spark.hasReadState && (!spark.isExiting || exit.record != null)
        if (isRead) {
            val sats = spark.shownSpendingSats.safe() + (exit.outsideExitSats ?: 0uL).safe()
            return SparkShare(sats, spark.pendingDepositSats, isGuess = false)
        }
        // A deposit that was just sent is already in the state
        val pendingSats = maxOf(previous?.sparkPendingDepositSats ?: 0uL, spark.pendingDepositSats)
        if (previous == null || !previous.isSpendingSplitGuessed) {
            return SparkShare(previous?.sparkSpendingSats ?: 0uL, pendingSats, isGuess = false)
        }
        return previous.sparkBalanceSats?.let { SparkShare(it, pendingSats, isGuess = true) }
    }

    private fun getUnknownSparkSats(previous: BalanceState?, node: NodeShare): ULong =
        (previous?.totalLightningSats ?: 0uL).safe() - node.sats.safe()

    private suspend fun getPendingChannelsSats(
        transfers: List<TransferEntity>,
        channels: List<ChannelDetails>,
        balances: BalanceDetails,
    ): ULong {
        var amount = 0uL
        val pendingTransfers = transfers.filter { it.type.isToSpending() }

        for (transfer in pendingTransfers) {
            val channelId = transferRepo.resolveChannelIdForTransfer(transfer, channels)
            val channel = channels.find { it.channelId == channelId }
            if (channel != null && !channel.isChannelReady) {
                val channelBalance = balances.lightningBalances.find { it.channelId() == channel.channelId }
                amount = amount.safe() + (channelBalance?.amountSats() ?: 0uL).safe()
            }
        }

        return amount
    }

    private data class TransferToSavings(
        val transferId: String,
        val channelId: String?,
        val sats: ULong,
        val balance: LightningBalance?,
    )

    private suspend fun getTransfersToSavings(
        transfers: List<TransferEntity>,
        channels: List<ChannelDetails>,
        node: BalanceDetails,
    ): List<TransferToSavings> = transfers
        .filter { it.type.isToSavings() && it.type != TransferType.SPARK_EXIT }
        .map { transfer ->
            val channelId = transferRepo.resolveChannelIdForTransfer(transfer, channels)
            val balance = node.lightningBalances.find { it.channelId() == channelId }
            TransferToSavings(transfer.id, channelId, balance?.amountSats() ?: 0uL, balance)
        }

    /**
     * What the node has on its way to savings: closes that wait for their timelock, and sweeps.
     *
     * An earlier version saved a total that already has every sweep that was sent, and named none in [previous]. While
     * that total is shown and the wallet has no list yet, such a sweep counts as listed: else it would count twice.
     */
    private suspend fun getCloses(
        node: BalanceDetails,
        transfers: List<TransferEntity>,
        listed: Set<String>?,
        previous: List<CloseToSavings>?,
        isSavedTotalShown: Boolean,
    ): List<CloseToSavings> {
        val toSavings = getTransfersToSavings(transfers, lightningRepo.getChannels().orEmpty(), node)
        val coopCloseIds = transfers.filter { it.type == TransferType.COOP_CLOSE }.map { it.id }.toSet()
        // A cooperative close pays savings directly, so it is not in transfer
        val closes = toSavings
            .filterNot { it.transferId in coopCloseIds && isCoopClose(it) }
            .filter { it.sats > 0uL }
            .map { CloseToSavings(it.channelId, txid = null, sats = it.sats, transferId = it.transferId) }
        val transferIds = toSavings.associate { it.channelId to it.transferId }
        return closes + getSweeps(node).map { sweep ->
            val txid = sweep.latestSpendingTxid()?.lowercase()
            CloseToSavings(
                channelId = sweep.channelId(),
                txid = txid,
                sats = sweep.amountSats(),
                transferId = sweep.channelId()?.let { transferIds[it] },
                isListed = isListed(
                    txid,
                    listed,
                    wasListed = previous?.any { it.txid == txid && it.isListed } ?: isSavedTotalShown,
                ),
            )
        }
    }

    private fun isListed(txid: String?, listed: Set<String>?, wasListed: Boolean): Boolean =
        txid != null && (listed?.contains(txid) ?: wasListed)

    /**
     * The saved closes with the node away. One whose transfer ended reached savings. A sweep leaves once the on-chain
     * wallet lists it, and while that list is not known it stays as it was.
     */
    private fun updateCloses(
        closes: List<CloseToSavings>,
        transfers: List<TransferEntity>,
        listed: Set<String>?,
    ): List<CloseToSavings> {
        val openIds = transfers.map { it.id }.toSet()
        return closes.filter { it.transferId == null || it.transferId in openIds }
            .map { it.copy(isListed = isListed(it.txid, listed, wasListed = it.isListed)) }
    }

    /** For a balance an earlier version saved, which does not name the closes: what the open transfers bring. */
    private fun getClosesOfTransfers(transfers: List<TransferEntity>): ULong = transfers
        .filter { it.type.isToSavings() && it.type != TransferType.SPARK_EXIT && it.type != TransferType.COOP_CLOSE }
        .sumSats { it.amountSats.toULong() }

    /**
     * The balance and the transactions it is made of. The two are asked one after the other, so the list is read
     * between two balances and taken when both match: a sweep the wallet holds is then in both or neither.
     *
     * The list is all of the wallet's transactions, so it is read only for a sweep, and once for the readings of one
     * refresh: it is still right while the balance is the same and no sync ended. A balance that changes on every read
     * could count a sweep twice, so it fails: the numbers shown before stay, and the next refresh reads again.
     */
    private suspend fun readSavings(needsList: Boolean): Pair<OnchainBalance?, Set<String>?> {
        var balance = lightningRepo.getSavingsReading()
        if (!needsList) return balance to null
        repeat(SNAPSHOT_TRIES) {
            val syncedAt = onchainReadiness.state.value.lastSyncAt
            lastListing?.takeIf { it.balance == balance && it.syncedAt == syncedAt }?.let { return balance to it.txids }
            val listed = lightningRepo.walletTxids()
            val balanceAfter = lightningRepo.getSavingsReading()
            if (balanceAfter == balance) {
                lastListing = listed?.let { Listing(balance, syncedAt, it) }
                return balance to listed
            }
            balance = balanceAfter
        }
        throw BalanceNotSteady()
    }

    private class Listing(val balance: OnchainBalance?, val syncedAt: Instant?, val txids: Set<String>)

    /** Whether a sweep may have reached savings, which only the list of the wallet's transactions tells. */
    private fun hasSweeps(node: BalanceDetails?, previous: BalanceState?): Boolean =
        node?.pendingBalancesFromChannelClosures.orEmpty().any { it.latestSpendingTxid() != null } ||
            previous?.closesToSavings.orEmpty().any { it.txid != null }

    /**
     * Once LDK hands a closed channel's claim to its sweeper, the claim leaves the Lightning balances, and the sweep
     * reaches savings only when the wallet holds its transaction: in between, the sweep is in transfer. A dust sweep
     * never broadcasts, so it is not.
     */
    private suspend fun getSweeps(node: BalanceDetails): List<PendingSweepBalance> {
        val sweeps = node.pendingBalancesFromChannelClosures
        if (sweeps.isEmpty()) return emptyList()

        // While a new address type is staged, the change output's dust limit is not known yet.
        val changeType = (settingsStore.data.first().selectedAddressType.toAddressType() ?: DEFAULT_ADDRESS_TYPE)
            .takeUnless { lightningRepo.isChangingAddressType() }
        return sweeps.filterNot { sweep ->
            val channelId = sweep.channelId()
            changeType != null && channelId != null && TransferRepo.isUnsweepable(channelId, sweeps, changeType)
        }
    }

    /**
     * A Spark emergency exit has no channel: what it still brings to savings is in transfer until the exit settles
     * it. The running exit's own transfer counts only that, not funding nobody paid or value savings already has. The
     * [saved] number stands in until the exit's record is loaded, and never after it.
     */
    private fun getSparkExits(
        transfers: List<TransferEntity>,
        exit: SparkExitState,
        saved: SparkExitToSavings?,
    ): List<SparkExitToSavings> = transfers.filter { it.type == TransferType.SPARK_EXIT }.map { transfer ->
        val record = exit.record
        val sats = if (record == null) {
            saved?.sats?.takeIf { saved.transferId == transfer.id }
        } else {
            exit.inTransferSats?.takeIf { record.transferId == transfer.id }
        }
        SparkExitToSavings(transfer.id, sats ?: transfer.amountSats.toULong())
    }

    // A force close's claim, seen by LDK or by the coop close's receipt leaving the mempool, stays in transfer.
    private suspend fun isCoopClose(transfer: TransferToSavings): Boolean =
        transfer.balance?.isCoopCloseClaim() == true &&
            (transfer.channelId == null || !transferRepo.isCloseReplaced(transfer.channelId))

    /** A cooperative close's output, or a close no transaction confirmed yet. */
    private fun LightningBalance.isCoopCloseClaim() = this is LightningBalance.ClaimableOnChannelClose ||
        (this is LightningBalance.ClaimableAwaitingConfirmations && source == BalanceSource.COOP_CLOSE)

    private suspend fun getLingeringCoopCloseSats(
        transfers: List<TransferEntity>,
        channels: List<ChannelDetails>,
        balanceDetails: BalanceDetails,
    ): ULong {
        val channelIds = channels.map { it.channelId }.toSet()
        val transferChannelIds = mutableSetOf<String>()
        for (transfer in transfers.filter { it.type.isToSavings() }) {
            transferRepo.resolveChannelIdForTransfer(transfer, channels)?.let { transferChannelIds.add(it) }
        }

        var amount = 0uL
        val claimableBalances = balanceDetails.lightningBalances
            .filterIsInstance<LightningBalance.ClaimableAwaitingConfirmations>()
        for (balance in claimableBalances) {
            val isLingeringCoopClose = balance.source == BalanceSource.COOP_CLOSE &&
                balance.channelId !in channelIds &&
                balance.channelId !in transferChannelIds

            if (isLingeringCoopClose) {
                amount = amount.safe() + balance.amountSatoshis.safe()
            }
        }
        return amount
    }

    /** What a send of everything delivers, or null without a quote in time. */
    private suspend fun quoteMaxSendAmount(spendableOnchainSats: ULong): ULong? {
        if (spendableOnchainSats == 0uL) return 0u

        // The fee rates come from the network, and the balance does not wait for a server that hangs
        val quote = withTimeoutOrNull(QUOTE_TIMEOUT) {
            lightningRepo.quoteMaxSend(speed = settingsStore.data.first().defaultTransactionSpeed)
        }
        return quote?.getOrNull()?.recipientAmountSats
    }

    /** Holds back a share of the balance for the fee, for while the maximum has no quote. */
    private fun withoutFeeShare(spendableOnchainSats: ULong): ULong {
        val fallback = (spendableOnchainSats.toDouble() * FALLBACK_FEE_PERCENT).toULong()
        Logger.debug("Could not quote the maximum, held back: $fallback", context = TAG)
        return spendableOnchainSats.safe() - fallback.safe()
    }

    private inline fun <T> Iterable<T>.sumSats(sats: (T) -> ULong): ULong =
        fold(0uL) { sum, item -> sum.safe() + sats(item).safe() }

    companion object {
        const val TAG = "DeriveBalanceStateUseCase"
        const val FALLBACK_FEE_PERCENT = Defaults.fallbackFeePercent
        private const val SNAPSHOT_TRIES = 3
        private val QUOTE_TIMEOUT = 3.seconds
    }
}

/** The balance changed on every read of the payments, so neither can be told apart from a sweep that just arrived. */
class BalanceNotSteady : AppError("The balance changed while it was read")
