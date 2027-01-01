package to.bitkit.viewmodels

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.R
import to.bitkit.env.Env
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.SavingsProgressState
import to.bitkit.models.Toast
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.SparkRepo
import to.bitkit.services.SparkError
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.ui.utils.removeAccentTags
import to.bitkit.utils.Logger
import javax.inject.Inject
import kotlin.time.Duration.Companion.seconds

@HiltViewModel
class TransferViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val lightningRepo: LightningRepo,
    private val sparkRepo: SparkRepo,
) : ViewModel() {

    private val _sparkWithdrawFeeSats = MutableStateFlow<ULong?>(null)
    val sparkWithdrawFeeSats = _sparkWithdrawFeeSats.asStateFlow()

    private val _isSparkFeePricing = MutableStateFlow(false)
    val isSparkFeePricing = _isSparkFeePricing.asStateFlow()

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
    fun confirmSavingsSwipe(shownSparkSats: ULong, shownFeeSats: ULong?): Boolean {
        if (shownSparkSats == 0uL) return false
        if (!isSparkPricedAt(shownSparkSats, shownFeeSats)) {
            Logger.info("Refused the savings swipe as Spark changed since it was shown", context = TAG)
            return false
        }
        return onTransferToSavingsConfirm(shownFeeSats)
    }

    private fun isSparkPricedAt(balanceSats: ULong, feeSats: ULong?): Boolean =
        feeSats != null &&
            sparkFeeJob?.isActive != true &&
            _sparkWithdrawFeeSats.value == feeSats &&
            sparkFeeBalanceSats == balanceSats &&
            sparkRepo.state.value.balanceSats == balanceSats

    /**
     * Commits and starts the withdrawal of Spark's balance. Leaving the screens neither stops nor repeats it. It pays
     * at most [confirmedSparkFeeSats], the fee shown when the user confirmed, even if the screen prices it again after.
     * Returns false without committing while another transfer runs or its result was not shown yet.
     */
    fun onTransferToSavingsConfirm(confirmedSparkFeeSats: ULong? = _sparkWithdrawFeeSats.value): Boolean {
        if (_savingsProgress.value != null) return false
        _savingsProgress.update { SavingsProgressState.PROGRESS }
        // Progress opens next, and shows how the transfer ends.
        isSavingsProgressOpen = true
        this.confirmedSparkFeeSats = confirmedSparkFeeSats
        viewModelScope.launch { runSavingsTransfer() }
        return true
    }

    private suspend fun runSavingsTransfer() {
        // Stays null when the transfer is cancelled, so it claims no result.
        var result: SavingsProgressState? = null
        try {
            val hasMoved = runSuspendCatching { runSparkWithdrawal() }
                .onFailure { Logger.error("Failed to withdraw Spark to savings", it, context = TAG) }
                .getOrDefault(false)
            result = if (hasMoved) SavingsProgressState.SUCCESS else SavingsProgressState.SPARK_FAILED
        } finally {
            _savingsProgress.update { result }
        }
        if (result == SavingsProgressState.SPARK_FAILED && !isSavingsProgressOpen) toastSavingsFailure()
    }

    private suspend fun toastSavingsFailure() = ToastEventBus.send(
        type = Toast.ToastType.ERROR,
        title = context.getString(R.string.lightning__savings_spark_failed_toast),
        description = context.getString(R.string.lightning__savings_spark_failed).removeAccentTags(),
    )

    /** Whether the progress screen is open; without it, a toast tells all of a failed transfer's result. */
    fun onSavingsProgressOpen(isOpen: Boolean) {
        isSavingsProgressOpen = isOpen
    }

    /** The progress screen showed the transfer's result, so Transfer to Savings opens for another one. */
    fun onSavingsResultShown() = _savingsProgress.update { state ->
        state.takeIf { it == SavingsProgressState.PROGRESS }
    }

    /** Returns whether Spark's balance is on its way to Savings, or there was none left to move. */
    private suspend fun runSparkWithdrawal(): Boolean {
        sparkFeeJob?.join()
        if (sparkRepo.state.value.spendingSats == 0uL) return true
        val address = sparkWithdrawAddress()
        val confirmedFeeSats = confirmedSparkFeeSats
        if (address == null || confirmedFeeSats == null) {
            Logger.warn("Skipped Spark withdrawal without an address or a priced fee", context = TAG)
            return false
        }
        // On regtest Savings may read another chain than Spark, so its address there would lose Spark's funds.
        if (!sharesNodeChain()) {
            Logger.warn("Skipped Spark withdrawal to a Savings wallet on another chain", context = TAG)
            return false
        }
        val result = sparkRepo.withdrawAll(address, confirmedFeeSats)
        if (result.isSuccess) sparkAddress = null
        // A refused fee is quoted again, so the next visit doesn't show it and fail the same way.
        sparkFeeBalanceSats = null
        return result.isSuccess
    }

    // endregion

    companion object {
        private const val TAG = "TransferViewModel"

        /** Upper bound for estimating Spark's withdrawal fee before the confirm screen gives up on it. */
        private val SPARK_FEE_TIMEOUT = 15.seconds
    }
}
