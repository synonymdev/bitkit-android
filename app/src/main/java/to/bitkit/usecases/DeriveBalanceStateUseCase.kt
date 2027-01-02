package to.bitkit.usecases

import com.synonym.bitkitcore.FeeRates
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.lightningdevkit.ldknode.BalanceDetails
import org.lightningdevkit.ldknode.BalanceSource
import org.lightningdevkit.ldknode.ChannelDetails
import org.lightningdevkit.ldknode.ConfirmationStatus
import org.lightningdevkit.ldknode.LightningBalance
import org.lightningdevkit.ldknode.PaymentKind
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
import to.bitkit.models.DEFAULT_ADDRESS_TYPE
import to.bitkit.models.TransactionSpeed
import to.bitkit.models.TransferType
import to.bitkit.models.safe
import to.bitkit.models.toAddressType
import to.bitkit.models.toBalance
import to.bitkit.repositories.HwWalletRepo
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.SparkExitMath
import to.bitkit.repositories.SparkExitRepo
import to.bitkit.repositories.SparkExitState
import to.bitkit.repositories.SparkRepo
import to.bitkit.repositories.TransferRepo
import to.bitkit.utils.Logger
import to.bitkit.utils.jsonLogOf
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class DeriveBalanceStateUseCase @Inject constructor(
    @BgDispatcher private val bgDispatcher: CoroutineDispatcher,
    private val lightningRepo: LightningRepo,
    private val transferRepo: TransferRepo,
    private val settingsStore: SettingsStore,
    private val hwWalletRepo: HwWalletRepo,
    private val sparkRepo: SparkRepo,
    private val sparkExitRepo: SparkExitRepo,
) {
    /**
     * [savingsLimitsFrom] keeps its fundable balance and max on-chain send, for after a channel payment, which changes
     * neither: working them out asks the fee service and takes the wallet's lock.
     */
    suspend operator fun invoke(
        savingsLimitsFrom: BalanceState? = null,
    ): Result<BalanceState> = withContext(bgDispatcher) {
        runSuspendCatching {
            val (balanceDetails, walletTxids, exit) = getBalancesWithWalletTxids()
            val channels = lightningRepo.getChannels().orEmpty()
            val activeTransfers = transferRepo.activeTransfers.first()

            val pendingChannelsSats = getPendingChannelsSats(activeTransfers, channels, balanceDetails)

            val toSavingsAmount = getTransferToSavingsSats(activeTransfers, channels, balanceDetails)
            val coopCloseSavingsSats = getCoopCloseTransferSats(activeTransfers, channels, balanceDetails)
            val lingeringCoopCloseSats = getLingeringCoopCloseSats(activeTransfers, channels, balanceDetails)

            val totalOnchainSats = balanceDetails.totalOnchainBalanceSats
            val rates = ReadRates()
            val channelFundableBalance = savingsLimitsFrom?.channelFundableBalance
                ?: getMaxChannelFundableAmount(lightningRepo.getChannelFundableBalance(), rates)
            val afterPendingChannels = balanceDetails.totalLightningBalanceSats.safe() - pendingChannelsSats.safe()
            val afterClosingChannels = afterPendingChannels.safe() - toSavingsAmount.safe()
            val afterLingeringCoopClose = afterClosingChannels.safe() - lingeringCoopCloseSats.safe()
            val maxSendOnchainSats = savingsLimitsFrom?.maxSendOnchainSats
                ?: getMaxSendAmount(balanceDetails, rates)
            val spark = sparkRepo.state.value
            val sparkSats = spark.shownSpendingSats.safe() + (exit.outsideExitSats ?: 0uL).safe()
            val sparkExitSats = getSparkExitSats(activeTransfers, exit)
            val unheldSweepSats = getUnheldSweepSats(balanceDetails, walletTxids)
            val hasExit = spark.isExiting || exit.isExiting ||
                activeTransfers.any { it.type == TransferType.SPARK_EXIT }
            val totalLightningSats = afterLingeringCoopClose.safe() + sparkSats.safe()

            val balanceState = BalanceState(
                totalOnchainSats = totalOnchainSats,
                channelFundableBalance = channelFundableBalance,
                totalLightningSats = totalLightningSats,
                // A payment goes over one rail, so the larger of the two balances caps it; Spark keeps its fee.
                maxSendLightningSats = maxOf(
                    lightningRepo.getChannels().totalNextOutboundHtlcLimitSats(),
                    spark.sendableSats,
                ),
                maxSendOnchainSats = maxSendOnchainSats,
                balanceInTransferToSavings = (toSavingsAmount.safe() - coopCloseSavingsSats.safe()).safe() +
                    (sparkExitSats.safe() + unheldSweepSats.safe()).safe(),
                balanceInTransferToSpending = pendingChannelsSats.safe() +
                    spark.pendingDepositSats.safe(),
                hardwareWallets = hwWalletRepo.wallets.value.map { it.toBalance() },
                sparkBalanceSats = sparkSats.takeUnless { hasExit },
                sparkPendingDepositSats = spark.pendingDepositSats.takeUnless { hasExit },
            )

            // A payment of the exit that went out or confirmed meanwhile can be in the balances read before. Payments
            // only add up. An exit started meanwhile took over what the one before it still has on its way.
            val latest = sparkExitRepo.state.value
            if (latest.record?.transferId != exit.record?.transferId || sentToSavings(latest) != sentToSavings(exit)) {
                return@runSuspendCatching invoke(savingsLimitsFrom).getOrThrow()
            }

            val height = lightningRepo.lightningState.value.block()?.height
            Logger.verbose("Active transfers at block height=$height: ${jsonLogOf(activeTransfers)}", context = TAG)
            Logger.verbose("Balances in ldk-node at block height=$height: ${jsonLogOf(balanceDetails)}", context = TAG)
            Logger.verbose("Balances in state at block height=$height: ${jsonLogOf(balanceState)}", context = TAG)

            return@runSuspendCatching balanceState
        }
    }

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

    private suspend fun getTransferToSavingsSats(
        transfers: List<TransferEntity>,
        channels: List<ChannelDetails>,
        balanceDetails: BalanceDetails,
    ): ULong {
        var toSavingsAmount = 0uL
        val toSavings = transfers.filter { it.type.isToSavings() && it.type != TransferType.SPARK_EXIT }

        for (transfer in toSavings) {
            val channelId = transferRepo.resolveChannelIdForTransfer(transfer, channels)
            val channelBalance = balanceDetails.lightningBalances.find { it.channelId() == channelId }
            toSavingsAmount = toSavingsAmount.safe() + (channelBalance?.amountSats() ?: 0uL).safe()
        }

        return toSavingsAmount
    }

    /**
     * Listing payments waits for a running wallet sync while balances are read at once, so the balances are read
     * between two listings and kept only when both listings match: a sweep the wallet holds is then in both or neither.
     * So is a Spark exit's payment, for which the exit is read once, after the balances.
     */
    private suspend fun getBalancesWithWalletTxids(): WalletRead {
        val balances = lightningRepo.getBalancesAsync().getOrThrow()
        val hasSweep = balances.pendingBalancesFromChannelClosures.any { it.latestSpendingTxid() != null }
        val exit = sparkExitRepo.state.value
        if (!hasSweep && !isAwaitingSavings(exit)) return WalletRead(balances, emptySet(), exit)
        var txids = getWalletTxids()
        repeat(SNAPSHOT_TRIES) {
            val balancesBetween = lightningRepo.getBalancesAsync().getOrThrow()
            val txidsAfter = getWalletTxids()
            if (txidsAfter == txids) {
                sparkExitRepo.noteSavings(txids)
                return WalletRead(balancesBetween, txids, sparkExitRepo.state.value.withHeld(txids))
            }
            txids = txidsAfter
        }
        error("The wallet's payments changed on every read of the balances")
    }

    private fun sentToSavings(exit: SparkExitState) = exit.record?.let { SparkExitMath.sentToSavings(it) }.orEmpty()

    private suspend fun isAwaitingSavings(exit: SparkExitState): Boolean =
        exit.isAwaitingSavings && transferRepo.activeTransfers.first().any { it.id == exit.record?.transferId }

    private suspend fun getWalletTxids(): Set<String> {
        val payments = checkNotNull(lightningRepo.listPaymentsOrNull()) { "Could not list the wallet's payments" }
        val exitTxids = sentToSavings(sparkExitRepo.state.value).keys.map { it.lowercase() }.toSet()
        // A payment the mempool dropped stays listed.
        return payments.mapNotNull { it.kind as? PaymentKind.Onchain }
            .filterNot {
                it.status is ConfirmationStatus.Unconfirmed && it.txid.lowercase() in exitTxids &&
                    !lightningRepo.walletKnowsTransaction(it.txid)
            }
            .map { it.txid.lowercase() }
            .toSet()
    }

    /**
     * Once LDK hands a closed channel's claim to its sweeper, the claim leaves the Lightning balances, and the sweep
     * reaches savings only when the wallet holds its transaction: in between, the sweep is in transfer. A dust sweep
     * never broadcasts, so it is not.
     */
    private suspend fun getUnheldSweepSats(balanceDetails: BalanceDetails, walletTxids: Set<String>): ULong {
        val sweeps = balanceDetails.pendingBalancesFromChannelClosures
        if (sweeps.isEmpty()) return 0uL

        // While a new address type is staged, the change output's dust limit is not known yet.
        val changeType = (settingsStore.data.first().selectedAddressType.toAddressType() ?: DEFAULT_ADDRESS_TYPE)
            .takeUnless { lightningRepo.isChangingAddressType() }
        return sweeps
            .filter { it.latestSpendingTxid()?.lowercase() !in walletTxids }
            .filterNot { sweep ->
                val channelId = sweep.channelId()
                changeType != null && channelId != null && TransferRepo.isUnsweepable(channelId, sweeps, changeType)
            }
            .fold(0uL) { sum, sweep -> sum.safe() + sweep.amountSats().safe() }
    }

    /**
     * A Spark emergency exit has no channel: what it still brings to savings is in transfer until the exit settles
     * it. The exit's own transfer counts only that, not funding nobody paid or value savings already has.
     */
    private fun getSparkExitSats(transfers: List<TransferEntity>, exit: SparkExitState): ULong {
        return transfers
            .filter { it.type == TransferType.SPARK_EXIT }
            .fold(0uL) { sum, transfer ->
                val sats = exit.inTransferSats?.takeIf { exit.record?.transferId == transfer.id }
                    ?: transfer.amountSats.toULong()
                sum.safe() + sats.safe()
            }
    }

    private suspend fun getMaxChannelFundableAmount(fundableBalance: ULong, rates: ReadRates): ULong {
        if (fundableBalance == 0uL) return 0u

        val fallback = (fundableBalance.toDouble() * FALLBACK_FEE_PERCENT).toULong()
        val fee = estimateSendAllFee(rates).onFailure {
            Logger.debug("Could not calculate channel funding fee, using fallback of: $fallback", context = TAG)
        }.getOrDefault(fallback)

        return fundableBalance.safe() - fee.safe()
    }

    private suspend fun getCoopCloseTransferSats(
        transfers: List<TransferEntity>,
        channels: List<ChannelDetails>,
        balanceDetails: BalanceDetails,
    ): ULong {
        var amount = 0uL
        for (transfer in transfers.filter { it.type == TransferType.COOP_CLOSE }) {
            val channelId = transferRepo.resolveChannelIdForTransfer(transfer, channels)
            val channelBalance = balanceDetails.lightningBalances.find { it.channelId() == channelId }
            // A force close's claim, seen by LDK or by the coop close's receipt leaving the mempool, stays in transfer.
            val isCoopClose = channelBalance?.isCoopCloseClaim() == true &&
                (channelId == null || !transferRepo.isCloseReplaced(channelId))
            if (isCoopClose) amount = amount.safe() + channelBalance.amountSats().safe()
        }
        return amount
    }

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

    private suspend fun getMaxSendAmount(balanceDetails: BalanceDetails, rates: ReadRates): ULong {
        val spendableOnchainSats = balanceDetails.spendableOnchainBalanceSats
        if (spendableOnchainSats == 0uL) return 0u

        val fallback = (spendableOnchainSats.toDouble() * FALLBACK_FEE_PERCENT).toULong()
        val fee = estimateSendAllFee(rates).onFailure {
            Logger.debug("Could not calculate max send amount, using fallback of: $fallback", context = TAG)
        }.getOrDefault(fallback)

        return spendableOnchainSats.safe() - fee.safe()
    }

    /**
     * What sending all savings costs now. Saved rates serve only the estimate that got them, as the fee service can
     * answer the next request.
     */
    private suspend fun estimateSendAllFee(rates: ReadRates): Result<ULong> {
        val speed = settingsStore.data.first().defaultTransactionSpeed
        // A custom speed has its rate already.
        if (speed is TransactionSpeed.Custom) return lightningRepo.estimateSendAllFee(speed = speed)
        val feeRates = rates.fresh ?: lightningRepo.fetchFeeRates().getOrElse { return Result.failure(it) }
            .also { if (it.isFresh) rates.fresh = it.rates }.rates
        return lightningRepo.estimateSendAllFee(speed = speed, feeRates = feeRates)
    }

    private data class WalletRead(val balances: BalanceDetails, val txids: Set<String>, val exit: SparkExitState)

    /** The rates the fee service gave during one read, for both savings limits. */
    private class ReadRates(var fresh: FeeRates? = null)

    companion object {
        const val TAG = "DeriveBalanceStateUseCase"
        const val FALLBACK_FEE_PERCENT = Defaults.fallbackFeePercent
        private const val SNAPSHOT_TRIES = 3
    }
}
