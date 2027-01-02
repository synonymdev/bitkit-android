package to.bitkit.viewmodels

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.lightningdevkit.ldknode.ChannelDetails
import to.bitkit.R
import to.bitkit.env.Env
import to.bitkit.ext.amountOnClose
import to.bitkit.models.Toast
import to.bitkit.models.TransferType
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.PrivatePaykitAddressReservationRepo
import to.bitkit.repositories.SparkRepo
import to.bitkit.repositories.TransferRepo
import to.bitkit.repositories.WalletRepo
import to.bitkit.services.SparkError
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.utils.Logger
import javax.inject.Inject
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime

const val RETRY_INTERVAL_MS = 1 * 60 * 1000L // 1 minutes in ms
const val GIVE_UP_MS = 30 * 60 * 1000L // 30 minutes in ms

@OptIn(ExperimentalTime::class)
@HiltViewModel
class TransferViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val lightningRepo: LightningRepo,
    private val transferRepo: TransferRepo,
    private val sparkRepo: SparkRepo,
    private val walletRepo: WalletRepo,
    private val addressReservationRepo: PrivatePaykitAddressReservationRepo,
    private val clock: Clock,
) : ViewModel() {

    private val _isForceTransferLoading = MutableStateFlow(false)
    val isForceTransferLoading = _isForceTransferLoading.asStateFlow()

    private val _savingsSelection = MutableStateFlow(SavingsSelection())
    val savingsSelection = _savingsSelection.asStateFlow()

    private val _sparkWithdrawFeeSats = MutableStateFlow<ULong?>(null)
    val sparkWithdrawFeeSats = _sparkWithdrawFeeSats.asStateFlow()

    private val _isSparkFeePricing = MutableStateFlow(false)
    val isSparkFeePricing = _isSparkFeePricing.asStateFlow()

    private val _isSparkWithdrawTooSmall = MutableStateFlow(false)
    val isSparkWithdrawTooSmall = _isSparkWithdrawTooSmall.asStateFlow()

    private var sparkFeeJob: Job? = null
    private var confirmedSparkFeeSats: ULong? = null
    private var isConfirmedWallet: () -> Boolean = { true }
    private var sparkWithdrawJob: Job? = null

    /** Whether Spark and Savings read one chain, so Spark's withdrawal reaches Savings; tests replace it. */
    @VisibleForTesting
    internal var sharesNodeChain: () -> Boolean = { Env.sparkSharesNodeChain }
    private var closeJob: Deferred<List<ChannelDetails>>? = null
    private var sparkFeeBalanceSats: ULong? = null
    private var sparkAddress: String? = null

    // region Savings

    private var channelsToClose = emptyList<ChannelDetails>()
    private var withdrawsSpark = false

    /** Spark's part of the last Transfer to Savings failed, so its balance stayed in Spending. */
    private val _isSparkWithdrawFailed = MutableStateFlow(false)
    val isSparkWithdrawFailed = _isSparkWithdrawFailed.asStateFlow()

    /** Opens Transfer to Savings with nothing left from an earlier visit that ended before the swipe. */
    fun beginSavingsTransfer() {
        // A wallet wipe keeps this view model, so an address kept from before may belong to the wiped wallet.
        sparkAddress = null
        // Spark's withdrawal fee moves, so each transfer prices it again.
        sparkFeeJob?.cancel()
        sparkFeeBalanceSats = null
        _sparkWithdrawFeeSats.update { null }
        setSavingsSelection(SavingsSelection())
    }

    fun setSavingsSelection(selection: SavingsSelection) {
        _savingsSelection.update { selection }
    }

    /** Prices Spark's withdrawal to savings for the confirm screen; null until priced or when it can't be. */
    fun loadSparkWithdrawFee(balanceSats: ULong) {
        val isPriced = sparkFeeJob?.isActive == true || _sparkWithdrawFeeSats.value != null
        if (balanceSats == sparkFeeBalanceSats && isPriced) return
        sparkFeeJob?.cancel()
        sparkFeeBalanceSats = balanceSats
        _sparkWithdrawFeeSats.update { null }
        _isSparkWithdrawTooSmall.update { false }
        _isSparkFeePricing.update { true }
        val job = viewModelScope.launch {
            val address = sparkWithdrawAddress()
            val result = address?.let {
                withTimeoutOrNull(SPARK_FEE_TIMEOUT) { sparkRepo.estimateWithdrawAllFeeSats(it) }
            }
            if (address != null && result == null) {
                Logger.warn("Timed out estimating Spark withdrawal fee", context = TAG)
            }
            result
                ?.onSuccess { fee -> _sparkWithdrawFeeSats.update { fee } }
                ?.onFailure {
                    if (it is SparkError.WithdrawalTooSmall) _isSparkWithdrawTooSmall.update { true }
                    Logger.warn("Failed to estimate Spark withdrawal fee", it, context = TAG)
                }
            if (result?.isSuccess != true) sparkFeeBalanceSats = null
        }
        sparkFeeJob = job
        job.invokeOnCompletion { if (sparkFeeJob === job) _isSparkFeePricing.update { false } }
    }

    /** One Savings address for Spark's withdrawal, priced on the confirm screen and then paid to. */
    private suspend fun sparkWithdrawAddress(): String? {
        sparkAddress?.let { return it }
        return addressReservationRepo.nextSavingsAddress()
            .onFailure { Logger.error("Failed to get address for Spark withdrawal", it, context = TAG) }
            .getOrNull()
            ?.also { sparkAddress = it }
    }

    /**
     * The swipe: commits the transfer only while Spark's withdrawal is still priced at the fee shown when the swipe
     * began, for the balance shown then. Returns false without committing when Spark's balance changed or is being
     * priced again since, so the swipe resets instead of opening progress.
     */
    fun confirmSavingsSwipe(
        channels: List<ChannelDetails>,
        withdrawSpark: Boolean,
        shownSparkSats: ULong,
        shownFeeSats: ULong?,
    ): Boolean {
        if (withdrawSpark && !isSparkPricedAt(shownSparkSats, shownFeeSats)) {
            Logger.info("Refused the savings swipe as Spark changed since it was shown", context = TAG)
            return false
        }
        onTransferToSavingsConfirm(channels, withdrawSpark, confirmedSparkFeeSats = shownFeeSats)
        return true
    }

    private fun isSparkPricedAt(balanceSats: ULong, feeSats: ULong?): Boolean =
        feeSats != null &&
            sparkFeeJob?.isActive != true &&
            _sparkWithdrawFeeSats.value == feeSats &&
            sparkFeeBalanceSats == balanceSats &&
            sparkRepo.state.value.balanceSats == balanceSats

    /**
     * Commit the transfer: closes [channels] and withdraws Spark's balance when [withdrawSpark]. Spark's withdrawal
     * pays at most [confirmedSparkFeeSats], the fee shown when the user confirmed, even if the screen prices it again
     * after.
     */
    fun onTransferToSavingsConfirm(
        channels: List<ChannelDetails>,
        withdrawSpark: Boolean,
        confirmedSparkFeeSats: ULong? = _sparkWithdrawFeeSats.value,
    ) {
        _isSparkWithdrawFailed.update { false }
        // A withdrawal still going out is kept, so a transfer confirmed again joins it rather than sending it twice. A
        // wipe keeps this view model, and a wiped wallet's withdrawal moves nothing of this one.
        if (sparkWithdrawJob?.isActive != true || !isConfirmedWallet()) sparkWithdrawJob = null
        closeJob = null
        _savingsSelection.update { SavingsSelection() }
        channelsToClose = channels
        withdrawsSpark = withdrawSpark
        isConfirmedWallet = lightningRepo.walletCheck()
        this.confirmedSparkFeeSats = confirmedSparkFeeSats
    }

    /** Whether Transfer to Savings closes channels, rather than only withdrawing Spark's balance. */
    fun hasChannelsToClose(): Boolean = channelsToClose.isNotEmpty()

    /**
     * Withdraws Spark's balance when selected, then closes the channels selected earlier, pending closure. Once per
     * confirmed transfer, in viewModelScope, so leaving the progress screen during the withdrawal skips no close.
     */
    suspend fun closeSelectedChannels(): List<ChannelDetails> {
        // Read when the job starts, so a transfer confirmed while it runs never changes what it closes.
        val channels = channelsToClose
        val withdraws = withdrawsSpark
        val job = closeJob ?: viewModelScope.async {
            if (withdraws) withdrawSparkToSavings()
            closeChannels(channels)
        }.also { closeJob = it }
        return job.await()
    }

    private suspend fun withdrawSparkToSavings() {
        // Once per confirmed transfer, in viewModelScope, so leaving the progress screen cannot cut it short.
        val job = sparkWithdrawJob ?: viewModelScope.launch { runSparkWithdrawal() }.also { sparkWithdrawJob = it }
        job.join()
    }

    private suspend fun runSparkWithdrawal() {
        val isSameWallet = isConfirmedWallet
        sparkFeeJob?.join()
        if (sparkRepo.state.value.spendingSats == 0uL) return
        val address = sparkWithdrawAddress()
        val confirmedFeeSats = confirmedSparkFeeSats
        // A wallet wipe keeps this view model, and the next wallet's money must not go to the wiped one's address.
        if (!isSameWallet()) {
            Logger.warn("Skipped Spark withdrawal of a wiped wallet", context = TAG)
            return
        }
        if (address == null || confirmedFeeSats == null) {
            Logger.warn("Skipped Spark withdrawal without an address or a priced fee", context = TAG)
            _isSparkWithdrawFailed.update { true }
            return
        }
        // On regtest Savings may read another chain than Spark, so its address there would lose Spark's funds.
        if (!sharesNodeChain()) {
            Logger.warn("Skipped Spark withdrawal to a Savings wallet on another chain", context = TAG)
            _isSparkWithdrawFailed.update { true }
            return
        }
        var isMoving = false
        val result = try {
            sparkRepo.withdrawAll(address, confirmedFeeSats) {
                isMoving = true
                walletRepo.beginSparkMove()
            }
        } finally {
            // A wipe forgot this move, so ending it then would end one of the next wallet.
            if (isMoving && isSameWallet()) walletRepo.endSparkMove()
        }
        // How it ended says nothing of the next wallet's transfer.
        if (!isSameWallet()) return
        result
            .onSuccess {
                sparkAddress = null
                sparkFeeBalanceSats = null
            }
            .onFailure {
                // A refused fee is quoted again, so the next visit doesn't show it and fail the same way.
                sparkFeeBalanceSats = null
                _isSparkWithdrawFailed.update { true }
            }
    }

    private suspend fun closeChannels(channels: List<ChannelDetails>): List<ChannelDetails> {
        if (channels.isEmpty()) return emptyList()
        lightningRepo.awaitPeerConnected()
        val channelsFailedToClose = coroutineScope {
            channels.map { channel ->
                async {
                    lightningRepo.closeChannel(channel)
                        .onSuccess {
                            transferRepo.createTransfer(
                                type = TransferType.COOP_CLOSE,
                                amountSats = channel.amountOnClose.toLong(),
                                channelId = channel.channelId,
                                fundingTxId = channel.fundingTxo?.txid,
                            )
                        }
                        .fold(
                            onSuccess = { null },
                            onFailure = { channel }
                        )
                }
            }.awaitAll()
        }.filterNotNull()

        return channelsFailedToClose
    }

    private var coopCloseRetryJob: Job? = null

    /** Retry to coop close the channel(s) for 30 min */
    fun startCoopCloseRetries(
        channels: List<ChannelDetails>,
        onGiveUp: () -> Unit,
    ) {
        val startTimeMs = clock.now().toEpochMilliseconds()
        channelsToClose = channels
        coopCloseRetryJob?.cancel()

        coopCloseRetryJob = viewModelScope.launch {
            val giveUpTime = startTimeMs + GIVE_UP_MS
            while (isActive && System.currentTimeMillis() < giveUpTime) {
                Logger.info("Trying coop close...")
                val channelsFailedToCoopClose = closeChannels(channelsToClose)

                if (channelsFailedToCoopClose.isEmpty()) {
                    channelsToClose = emptyList()
                    Logger.info("Coop close success.")
                    return@launch
                } else {
                    channelsToClose = channelsFailedToCoopClose
                    Logger.info("Coop close failed: ${channelsFailedToCoopClose.map { it.channelId }}")
                }

                delay(RETRY_INTERVAL_MS)
            }

            Logger.info("Giving up on coop close.", context = TAG)
            onGiveUp()
        }
    }

    fun forceTransfer(onComplete: () -> Unit) = viewModelScope.launch {
        _isForceTransferLoading.value = true
        runCatching {
            val failedChannels = forceCloseChannels(channelsToClose)
            channelsToClose = failedChannels

            if (failedChannels.isEmpty()) {
                Logger.info("Force close initiated successfully for all channels", context = TAG)
                val description = context.getString(R.string.lightning__force_init_msg)
                ToastEventBus.send(
                    type = Toast.ToastType.LIGHTNING,
                    title = context.getString(R.string.lightning__force_init_title),
                    description = description,
                )
            } else {
                Logger.error("Force close failed for ${failedChannels.size} channels", context = TAG)
                ToastEventBus.send(
                    type = Toast.ToastType.ERROR,
                    title = context.getString(R.string.lightning__force_failed_title),
                    description = context.getString(R.string.lightning__force_failed_msg)
                )
            }
        }.onFailure {
            Logger.error("Force close failed", e = it, context = TAG)
            ToastEventBus.send(
                type = Toast.ToastType.ERROR,
                title = context.getString(R.string.lightning__force_failed_title),
                description = context.getString(R.string.lightning__force_failed_msg)
            )
        }
        _isForceTransferLoading.value = false
        onComplete()
    }

    private suspend fun forceCloseChannels(channels: List<ChannelDetails>): List<ChannelDetails> {
        val channelsFailedToClose = coroutineScope {
            channels.map { channel ->
                async {
                    lightningRepo.closeChannel(channel, force = true)
                        .onSuccess {
                            transferRepo.createTransfer(
                                type = TransferType.FORCE_CLOSE,
                                amountSats = channel.amountOnClose.toLong(),
                                channelId = channel.channelId,
                                fundingTxId = channel.fundingTxo?.txid,
                            )
                        }
                        .onFailure { e -> Logger.error("Error force closing channel: ${channel.channelId}", e) }
                        .fold(
                            onSuccess = { null },
                            onFailure = { channel },
                        )
                }
            }.awaitAll()
        }.filterNotNull()

        return channelsFailedToClose
    }

    // endregion

    companion object {
        private const val TAG = "TransferViewModel"

        /** Upper bound for estimating Spark's withdrawal fee before the confirm screen gives up on it. */
        private val SPARK_FEE_TIMEOUT = 15.seconds
    }
}

/**
 * What Transfer to Savings moves: the open channels picked in [channelIds], null for all of them, and whether
 * Spark's balance goes too. The default moves everything.
 */
@Immutable
data class SavingsSelection(
    val channelIds: ImmutableSet<String>? = null,
    val includesSpark: Boolean = true,
) {
    val isAll: Boolean get() = channelIds == null && includesSpark

    fun channels(openChannels: List<ChannelDetails>): List<ChannelDetails> =
        channelIds?.let { ids -> openChannels.filter { it.channelId in ids } } ?: openChannels

    /** Spark moves when picked and holding a balance its withdrawal fee leaves something of ([isSparkTooSmall]). */
    fun withdrawsSpark(sparkSats: ULong, isSparkTooSmall: Boolean = false): Boolean =
        includesSpark && sparkSats > 0uL && !isSparkTooSmall
}
// endregion
