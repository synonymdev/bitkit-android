package to.bitkit.usecases

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.data.CacheStore
import to.bitkit.data.SettingsStore
import to.bitkit.data.entities.TransferEntity
import to.bitkit.di.BgDispatcher
import to.bitkit.env.Defaults
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.BalanceState
import to.bitkit.models.SparkExitToSavings
import to.bitkit.models.TransferType
import to.bitkit.models.safe
import to.bitkit.models.toBalance
import to.bitkit.onchain.OnchainBalance
import to.bitkit.onchain.OnchainReadiness
import to.bitkit.repositories.HwWalletRepo
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.SparkExitRepo
import to.bitkit.repositories.SparkExitState
import to.bitkit.repositories.SparkFees
import to.bitkit.repositories.SparkRepo
import to.bitkit.repositories.SparkState
import to.bitkit.repositories.TransferRepo
import to.bitkit.utils.Logger
import to.bitkit.utils.jsonLogOf
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.seconds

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
    /**
     * The balances as they can be read now. It waits for no sync. [previous] is the balance that was shown or saved
     * last, whose numbers stand in for what cannot be read yet.
     *
     * Spending and what is in transfer are Spark's alone. Money an earlier version's Lightning node had is in none of
     * them.
     */
    suspend operator fun invoke(previous: BalanceState?): Result<BalanceState> = withContext(bgDispatcher) {
        runSuspendCatching {
            // Read together: an exit moves money from one to the other
            val spark = sparkRepo.state.value
            val exit = sparkExitRepo.state.value
            val transfers = transferRepo.activeTransfers.first()
            val onchain = lightningRepo.getSavingsReading()

            val share = getSparkShare(spark, exit, previous)
            val exits = getSparkExits(transfers, exit, previous?.sparkExitToSavings)

            val spendableSats = onchain?.spendableSats ?: 0uL
            val maxSendOnchainSats = quoteMaxSendAmount(spendableSats)

            val balanceState = BalanceState(
                totalOnchainSats = getSavedOnchainSats(onchain)
                    ?: onchain?.totalSats ?: previous?.totalOnchainSats ?: 0uL,
                totalLightningSats = share.sats,
                maxSendLightningSats = getMaxSendLightning(spark, share, previous),
                maxSendOnchainSats = maxSendOnchainSats ?: withoutFeeShare(spendableSats),
                unquotedOnchainSats = spendableSats.takeIf { maxSendOnchainSats == null },
                balanceInTransferToSavings = exits.sumSats { it.sats },
                balanceInTransferToSpending = share.pendingSats,
                hardwareWallets = hwWalletRepo.wallets.value.map { it.toBalance() },
                sparkSpendingSats = share.sats.takeIf { share.isKnown },
                sparkPendingDepositSats = share.pendingSats.takeIf { share.isKnown },
                closesToSavings = previous?.closesToSavings,
                sparkExitToSavings = exits.firstOrNull { it.transferId == exit.record?.transferId }
                    ?: exits.firstOrNull { it == previous?.sparkExitToSavings },
            )

            Logger.verbose("Active transfers: ${jsonLogOf(transfers)}", context = TAG)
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

    /** What Spark can send, as it told last. The limit an earlier version saved can be a channel's: it is not used. */
    private fun getMaxSendLightning(spark: SparkState, share: SparkShare, previous: BalanceState?): ULong = when {
        spark.isReady -> spark.sendableSats
        share.isKnown -> minOf(previous?.maxSendLightningSats ?: 0uL, SparkFees.sendableSats(share.sats))
        else -> 0uL
    }

    /** [isKnown] is false for a number that an earlier version saved and that Spark did not confirm yet. */
    private data class SparkShare(val sats: ULong, val pendingSats: ULong, val isKnown: Boolean)

    /**
     * What Spark told in this run of the app, else what was saved. An earlier version saved one number for Spark and
     * its Lightning node. It is shown until Spark is read, and is 0 once Spark was asked online and gave no answer.
     */
    private fun getSparkShare(spark: SparkState, exit: SparkExitState, previous: BalanceState?): SparkShare {
        if (!spark.isSupported) return SparkShare(0uL, 0uL, isKnown = true)
        // What an exit leaves on Spark is only in its record
        val isRead = spark.hasReadState && (!spark.isExiting || exit.record != null)
        if (isRead) {
            val sats = spark.shownSpendingSats.safe() + (exit.outsideExitSats ?: 0uL).safe()
            return SparkShare(sats, spark.pendingDepositSats, isKnown = true)
        }
        if (previous == null) return SparkShare(0uL, spark.pendingDepositSats, isKnown = true)
        if (previous.isSpendingGuessed) {
            if (spark.hasFailedOnline) return SparkShare(0uL, spark.pendingDepositSats, isKnown = false)
            val pendingSats = maxOf(previous.balanceInTransferToSpending, spark.pendingDepositSats)
            return SparkShare(previous.totalLightningSats, pendingSats, isKnown = false)
        }
        // A deposit that was just sent is already in the state
        val pendingSats = maxOf(previous.sparkPendingDepositSats ?: 0uL, spark.pendingDepositSats)
        return SparkShare(previous.sparkSpendingSats ?: 0uL, pendingSats, isKnown = true)
    }

    /**
     * The only transfers to savings that take time are Spark emergency exits: what one still brings to savings is in
     * transfer until the exit settles it. The running exit's own transfer counts only that, not funding nobody paid or
     * value savings already has. The [saved] number stands in until the exit's record is loaded, and never after it.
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
        private val QUOTE_TIMEOUT = 3.seconds
    }
}
