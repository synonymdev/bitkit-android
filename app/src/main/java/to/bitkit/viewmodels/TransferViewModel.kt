package to.bitkit.viewmodels

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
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
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.SavingsProgressState
import to.bitkit.models.Toast
import to.bitkit.models.TransferType
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.SparkRepo
import to.bitkit.repositories.TransferRepo
import to.bitkit.services.SparkError
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.ui.utils.removeAccentTags
import to.bitkit.utils.Logger
import javax.inject.Inject
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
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
    private val clock: Clock,
) : ViewModel() {

    private val _isForceTransferLoading = MutableStateFlow(false)
    val isForceTransferLoading = _isForceTransferLoading.asStateFlow()

    private val _sparkWithdrawFeeSats = MutableStateFlow<ULong?>(null)
    val sparkWithdrawFeeSats = _sparkWithdrawFeeSats.asStateFlow()

    private val _isSparkFeePricing = MutableStateFlow(false)
    val isSparkFeePricing = _isSparkFeePricing.asStateFlow()

    /** The last quote failed for any reason but a too small balance, and none runs since. */
    private val _isSparkFeeFailed = MutableStateFlow(false)
    val isSparkFeeFailed = _isSparkFeeFailed.asStateFlow()

    private val _isSparkWithdrawTooSmall = MutableStateFlow(false)
    val isSparkWithdrawTooSmall = _isSparkWithdrawTooSmall.asStateFlow()

    private var sparkFeeJob: Job? = null
    private var confirmedSparkFeeSats: ULong? = null

    /** Whether Spark and Savings read one chain, so Spark's withdrawal reaches Savings; tests replace it. */
    @VisibleForTesting
    internal var sharesNodeChain: () -> Boolean = { Env.sparkSharesNodeChain }
    private var sparkFeeBalanceSats: ULong? = null
    private var sparkAddress: String? = null

    // region Savings

    private var channelsToClose = emptyList<ChannelDetails>()

    /** Spark's part of the last Transfer to Savings failed, so its balance stayed in Spending. */
    private val _isSparkWithdrawFailed = MutableStateFlow(false)
    val isSparkWithdrawFailed = _isSparkWithdrawFailed.asStateFlow()

    /** The savings transfer that runs since its commit, or its result until a screen showed it; null for none. */
    private val _savingsProgress = MutableStateFlow<SavingsProgressState?>(null)
    val savingsProgress = _savingsProgress.asStateFlow()
    private var isSavingsProgressOpen = false

    /** Opens Transfer to Savings with nothing left from an earlier visit that ended before the swipe. */
    fun beginSavingsTransfer() {
        // A wallet wipe keeps this view model, so an address kept from before may belong to the wiped wallet.
        sparkAddress = null
        // Spark's withdrawal fee moves, so each transfer prices it again.
        sparkFeeJob?.cancel()
        sparkFeeBalanceSats = null
        _sparkWithdrawFeeSats.update { null }
        _isSparkFeeFailed.update { false }
    }

    /** Prices Spark's withdrawal to savings for the confirm screen; null until priced or when it can't be. */
    fun loadSparkWithdrawFee(balanceSats: ULong) {
        val isPriced = sparkFeeJob?.isActive == true || _sparkWithdrawFeeSats.value != null
        if (balanceSats == sparkFeeBalanceSats && isPriced) return
        sparkFeeJob?.cancel()
        sparkFeeBalanceSats = balanceSats
        _sparkWithdrawFeeSats.update { null }
        _isSparkWithdrawTooSmall.update { false }
        _isSparkFeeFailed.update { false }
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
            if (result?.isSuccess != true && !_isSparkWithdrawTooSmall.value) _isSparkFeeFailed.update { true }
        }
        sparkFeeJob = job
        job.invokeOnCompletion { if (sparkFeeJob === job) _isSparkFeePricing.update { false } }
    }

    /** One Savings address for Spark's withdrawal, priced on the confirm screen and then paid to. */
    private suspend fun sparkWithdrawAddress(): String? {
        sparkAddress?.let { return it }
        return lightningRepo.newAddress()
            .onFailure { Logger.error("Failed to get address for Spark withdrawal", it, context = TAG) }
            .getOrNull()
            ?.also { sparkAddress = it }
    }

    /**
     * The swipe: commits the transfer only while Spark's withdrawal is still priced at the fee shown when the swipe
     * began, for the balance shown then. Returns false without committing when Spark's balance changed or is being
     * priced again since, when nothing is left to move or while another transfer runs, so the swipe resets instead of
     * opening progress.
     */
    fun confirmSavingsSwipe(
        channels: List<ChannelDetails>,
        withdrawSpark: Boolean,
        shownSparkSats: ULong,
        shownFeeSats: ULong?,
        onGiveUp: () -> Unit = {},
    ): Boolean {
        if (channels.isEmpty() && !withdrawSpark) return false
        if (withdrawSpark && !isSparkPricedAt(shownSparkSats, shownFeeSats)) {
            Logger.info("Refused the savings swipe as Spark changed since it was shown", context = TAG)
            return false
        }
        return onTransferToSavingsConfirm(channels, withdrawSpark, shownFeeSats, onGiveUp)
    }

    private fun isSparkPricedAt(balanceSats: ULong, feeSats: ULong?): Boolean =
        feeSats != null &&
            sparkFeeJob?.isActive != true &&
            _sparkWithdrawFeeSats.value == feeSats &&
            sparkFeeBalanceSats == balanceSats &&
            sparkRepo.state.value.balanceSats == balanceSats

    /**
     * Commits and starts the transfer: closes [channels] and withdraws Spark's balance when [withdrawSpark]. Leaving
     * the screens neither stops nor repeats it. Spark's withdrawal pays at most [confirmedSparkFeeSats], the fee shown
     * when the user confirmed, even if the screen prices it again after. [onGiveUp] runs when channels that failed to
     * close were retried in vain. Returns false without committing while another transfer runs or
     * its result was not shown yet.
     */
    fun onTransferToSavingsConfirm(
        channels: List<ChannelDetails>,
        withdrawSpark: Boolean,
        confirmedSparkFeeSats: ULong? = _sparkWithdrawFeeSats.value,
        onGiveUp: () -> Unit = {},
    ): Boolean {
        if (_savingsProgress.value != null) return false
        _savingsProgress.update { SavingsProgressState.PROGRESS }
        _isSparkWithdrawFailed.update { false }
        // Progress opens next, and shows how the transfer ends.
        isSavingsProgressOpen = true
        channelsToClose = channels
        this.confirmedSparkFeeSats = confirmedSparkFeeSats
        viewModelScope.launch { runSavingsTransfer(channels, withdrawSpark, onGiveUp) }
        return true
    }

    private suspend fun runSavingsTransfer(
        channels: List<ChannelDetails>,
        withdrawSpark: Boolean,
        onGiveUp: () -> Unit,
    ) {
        // Stays null when the transfer is cancelled, so it claims no result.
        var result: SavingsProgressState? = null
        try {
            if (withdrawSpark) {
                runSuspendCatching { runSparkWithdrawal() }.onFailure {
                    Logger.error("Failed to withdraw Spark to savings", it, context = TAG)
                    _isSparkWithdrawFailed.update { true }
                }
            }
            val channelsFailedToClose = tryCloseChannels(channels)
            if (channelsFailedToClose.isNotEmpty()) {
                startCoopCloseRetries(channelsFailedToClose, onGiveUp)
                delay(INTERRUPTED_RESULT_DELAY)
            } else if (channels.isNotEmpty()) {
                delay(CLOSED_RESULT_DELAY)
            }
            result = when {
                channelsFailedToClose.isNotEmpty() -> SavingsProgressState.INTERRUPTED
                !_isSparkWithdrawFailed.value -> SavingsProgressState.SUCCESS
                channels.isNotEmpty() -> SavingsProgressState.SPARK_FAILED_PARTIAL
                else -> SavingsProgressState.SPARK_FAILED
            }
        } finally {
            _savingsProgress.update { result }
        }
        toastSavingsFailure(savingsFailureTexts(result, isSavingsProgressOpen))
    }

    /** What a toast tells of a failed transfer's [result], next to what an open progress screen shows. */
    private fun savingsFailureTexts(result: SavingsProgressState?, isProgressOpen: Boolean): List<Int> {
        val sparkFailed = R.string.lightning__savings_spark_failed.takeIf { _isSparkWithdrawFailed.value }
        return when {
            result == SavingsProgressState.INTERRUPTED && isProgressOpen -> listOfNotNull(sparkFailed)
            result == SavingsProgressState.INTERRUPTED ->
                listOfNotNull(R.string.lightning__savings_interrupted__text, sparkFailed)

            isProgressOpen -> emptyList()
            result == SavingsProgressState.SPARK_FAILED_PARTIAL ->
                listOf(R.string.lightning__savings_spark_failed_channels)

            else -> listOfNotNull(sparkFailed)
        }
    }

    private suspend fun toastSavingsFailure(descriptions: List<Int>) {
        if (descriptions.isEmpty()) return
        ToastEventBus.send(
            type = Toast.ToastType.ERROR,
            title = context.getString(R.string.lightning__savings_spark_failed_toast),
            description = descriptions.joinToString(" ") { context.getString(it).removeAccentTags() },
        )
    }

    /** Whether the user sees the progress screen; without it, a toast tells all of a failed transfer's result. */
    fun onSavingsProgressOpen(isOpen: Boolean) {
        val closes = isSavingsProgressOpen && !isOpen
        isSavingsProgressOpen = isOpen
        val result = _savingsProgress.value
        if (!closes || result == null || result == SavingsProgressState.PROGRESS) return
        // The transfer ended just before the screen was left, which didn't show the result any more.
        val untold = savingsFailureTexts(result, isProgressOpen = false) -
            savingsFailureTexts(result, isProgressOpen = true).toSet()
        viewModelScope.launch { toastSavingsFailure(untold) }
    }

    /** The progress screen showed the transfer's result, so Transfer to Savings opens for another one. */
    fun onSavingsResultShown() = _savingsProgress.update { state ->
        state.takeIf { it == SavingsProgressState.PROGRESS }
    }

    private suspend fun runSparkWithdrawal() {
        sparkFeeJob?.join()
        if (sparkRepo.state.value.spendingSats == 0uL) return
        val address = sparkWithdrawAddress()
        val confirmedFeeSats = confirmedSparkFeeSats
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
        sparkRepo.withdrawAll(address, confirmedFeeSats)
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

    private suspend fun tryCloseChannels(channels: List<ChannelDetails>): List<ChannelDetails> =
        runSuspendCatching { closeChannels(channels) }
            .onFailure { Logger.error("Failed to close channels", it, context = TAG) }
            .getOrDefault(channels)

    private suspend fun closeChannels(channels: List<ChannelDetails>): List<ChannelDetails> {
        if (channels.isEmpty()) return emptyList()
        lightningRepo.awaitPeerConnected()
        return coroutineScope {
            channels.map { channel -> async { channel.takeUnless { closeChannel(it) } } }.awaitAll()
        }.filterNotNull()
    }

    private suspend fun closeChannel(channel: ChannelDetails): Boolean {
        runSuspendCatching { lightningRepo.closeChannel(channel).getOrThrow() }.onFailure {
            Logger.error("Failed to close channel '${channel.channelId}'", it, context = TAG)
            return false
        }
        // The channel is closed either way, so a failure to record it is not a failed close.
        runSuspendCatching {
            transferRepo.createTransfer(
                type = TransferType.COOP_CLOSE,
                amountSats = channel.amountOnClose.toLong(),
                channelId = channel.channelId,
                fundingTxId = channel.fundingTxo?.txid,
            ).getOrThrow()
        }.onFailure { Logger.error("Failed to record the close of '${channel.channelId}'", it, context = TAG) }
        return true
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
                val channelsFailedToCoopClose = tryCloseChannels(channelsToClose)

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

        /** How long progress still shows after the closes, so the balances follow before the result. */
        private val CLOSED_RESULT_DELAY = 5.seconds
        private val INTERRUPTED_RESULT_DELAY = 2500.milliseconds

        /** Upper bound for estimating Spark's withdrawal fee before the confirm screen gives up on it. */
        private val SPARK_FEE_TIMEOUT = 15.seconds
    }
}
