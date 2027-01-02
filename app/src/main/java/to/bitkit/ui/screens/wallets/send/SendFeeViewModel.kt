package to.bitkit.ui.screens.wallets.send

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toImmutableMap
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.lightningdevkit.ldknode.NodeException
import org.lightningdevkit.ldknode.SpendableUtxo
import to.bitkit.R
import to.bitkit.data.SettingsStore
import to.bitkit.ext.getSatsPerVByteFor
import to.bitkit.models.FeeRate
import to.bitkit.models.Toast
import to.bitkit.models.TransactionSpeed
import to.bitkit.models.safe
import to.bitkit.repositories.CurrencyRepo
import to.bitkit.repositories.HwInsufficientFundsError
import to.bitkit.repositories.HwWalletRepo
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.OnchainRecoveryFeeRate
import to.bitkit.repositories.WalletRepo
import to.bitkit.ui.components.KEY_DELETE
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.utils.asNodeException
import to.bitkit.viewmodels.SendUiState
import javax.inject.Inject
import kotlin.time.Duration.Companion.seconds

private const val MAX_DIGITS = 3

/** Next custom fee input after [key]; while the preset is [selected], a digit replaces it and delete clears it. */
internal fun feeInputAfterKey(input: String, key: String, selected: Boolean): String {
    val current = if (selected) "" else input
    return when (key) {
        KEY_DELETE -> current.dropLast(1)
        else -> if (current.length < MAX_DIGITS) (current + key).trimStart('0') else current
    }
}
private val MAX_VALUE = OnchainRecoveryFeeRate.maximum.toUInt()
private const val MAX_RATIO = 0.5

/** How long a pick waits for its fee. One not known by then is let through, as signing composes the payment anew. */
private val FEE_CHECK_TIMEOUT = 10.seconds

@HiltViewModel
class SendFeeViewModel @Inject constructor(
    private val lightningRepo: LightningRepo,
    private val currencyRepo: CurrencyRepo,
    private val walletRepo: WalletRepo,
    private val hwWalletRepo: HwWalletRepo,
    private val settingsStore: SettingsStore,
    @ApplicationContext private val context: Context,
) : ViewModel() {
    private val _uiState = MutableStateFlow(SendFeeUiState())
    val uiState = _uiState.asStateFlow()

    private lateinit var sendUiState: SendUiState
    private var maxFee: ULong = 0u
    private var customRateJob: Job? = null
    private var rateChecks: Job? = null
    private var totalFeeJob: Job? = null
    private var pickJob: Job? = null
    private var customFeeCheck: Job? = null

    fun init(sendUiState: SendUiState) {
        this.sendUiState = sendUiState
        this.maxFee = getFeeLimit()
        // The list shows again after Back, which ends what Custom was asked before.
        endCustomFeeCheck()
        val selected = sendUiState.onchainFeeUi.rate
        val fees = sendUiState.onchainFeeUi.estimates

        // A fee it still looks up is for what was sent before, and would disable a rate that can be paid now.
        customRateJob?.cancel()
        rateChecks?.cancel()
        totalFeeJob?.cancel()
        pickJob?.cancel()
        val disabledRates = fees.filter { it.value.toULong() > maxFee }.keys.toImmutableSet()
        val uncheckedRates = uncheckedRates()
        _uiState.update {
            it.copy(
                selected = selected,
                fees = fees,
                disabledRates = disabledRates,
                checkingRates = uncheckedRates.keys.toImmutableSet(),
                totalFeeText = "",
                waitingRate = null,
                pickedRate = null,
            )
        }
        customRateJob = viewModelScope.launch {
            val custom = when (val speed = sendUiState.speed) {
                is TransactionSpeed.Custom -> speed
                else -> {
                    val settingsSpeed = settingsStore.data.first().defaultTransactionSpeed
                    val satsPerVByte = when (settingsSpeed) {
                        is TransactionSpeed.Custom -> settingsSpeed.satsPerVByte
                        else -> sendUiState.feeRates?.slow ?: 1u
                    }
                    TransactionSpeed.Custom(satsPerVByte)
                }
            }
            // A check of another rate must not accept this one.
            if (custom != _uiState.value.custom) endCustomFeeCheck()
            _uiState.update {
                it.copy(
                    custom = custom,
                    input = custom.satsPerVByte.toString().takeIf { custom.satsPerVByte > 0u } ?: "",
                    isPresetSelected = custom.satsPerVByte > 0u,
                )
            }
            updateTotalFeeText()
        }
        rateChecks = viewModelScope.launch { checkRates(uncheckedRates) }
    }

    /**
     * A hardware wallet's presets without a fee, at their sats per byte: that can be unknown or too high for the
     * wallet's coins. Custom asks for a rate of its own.
     */
    private fun uncheckedRates(): Map<FeeRate, UInt> {
        if (sendUiState.hardwareWalletId == null) return emptyMap()
        val feeRates = sendUiState.feeRates ?: return emptyMap()
        return sendUiState.onchainFeeUi.estimates.filter { it.key != FeeRate.CUSTOM && it.value == 0L }.keys
            .associateWith { feeRates.getSatsPerVByteFor(it.toSpeed()) }
            .filterValues { it > 0u }
    }

    private suspend fun checkRates(rates: Map<FeeRate, UInt>) = coroutineScope {
        for ((rate, satsPerVByte) in rates) {
            launch {
                val result = answerInTime { feeAt(satsPerVByte) }
                val fee = result?.getOrNull()
                val isTooHigh = result?.exceptionOrNull() is HwInsufficientFundsError || fee != null && fee > maxFee
                _uiState.update {
                    it.copy(
                        fees = if (fee != null) (it.fees + (rate to fee.toLong())).toImmutableMap() else it.fees,
                        disabledRates = if (isTooHigh) (it.disabledRates + rate).toImmutableSet() else it.disabledRates,
                        checkingRates = (it.checkingRates - rate).toImmutableSet(),
                    )
                }
            }
        }
    }

    /**
     * What [check] says within [FEE_CHECK_TIMEOUT], or null. It runs on its own, as a service queue's work can't be
     * cancelled and a timeout around it would wait for its end.
     */
    private suspend fun <T> answerInTime(check: suspend () -> T): T? {
        val answer = viewModelScope.async { check() }
        return try {
            withTimeoutOrNull(FEE_CHECK_TIMEOUT) { answer.await() }
        } finally {
            answer.cancel()
        }
    }

    /** Picks [rate], once its fee is checked. One the wallet can't pay isn't picked, and one nobody can tell is. */
    fun onSelectRate(rate: FeeRate) {
        if (rate in _uiState.value.disabledRates) return
        pickJob?.cancel()
        _uiState.update { it.copy(waitingRate = if (rate in it.checkingRates) rate else null) }
        pickJob = viewModelScope.launch {
            val state = uiState.first { rate !in it.checkingRates }
            if (rate in state.disabledRates) {
                _uiState.update { it.copy(waitingRate = null) }
                tellPresetTooHigh()
                return@launch
            }
            _uiState.update { it.copy(waitingRate = null, pickedRate = rate) }
        }
    }

    fun onPickHandled() = _uiState.update { it.copy(pickedRate = null) }

    private fun getFeeLimit(): ULong {
        val totalBalance = payingBalance()
        val halfBalance = (totalBalance.toDouble() * MAX_RATIO).toULong()
        // Such an amount gets smaller with a higher fee
        if (sendUiState.paysHardwareMax) return halfBalance
        val remainingFunds = totalBalance.safe() - sendUiState.onchainAmount.safe()
        return minOf(halfBalance, remainingFunds)
    }

    private fun payingBalance(): ULong {
        val hardwareWalletId = sendUiState.hardwareWalletId ?: return walletRepo.balanceState.value.totalOnchainSats
        return hwWalletRepo.wallets.value.find { it.id == hardwareWalletId }?.fundingBalanceSats ?: 0uL
    }

    fun onKeyPress(key: String) {
        // The check was for the rate before, and the first rate must not replace what is entered.
        endCustomFeeCheck()
        customRateJob?.cancel()
        val newInput = feeInputAfterKey(_uiState.value.input, key, _uiState.value.isPresetSelected)

        val satsPerVByte = newInput.toUIntOrNull() ?: 0u

        _uiState.update {
            it.copy(
                input = newInput,
                isPresetSelected = false,
                custom = TransactionSpeed.Custom(satsPerVByte),
                totalFeeText = "",
                shouldContinue = false,
            )
        }
        updateTotalFeeText()
    }

    fun validateCustomFee() {
        endCustomFeeCheck()
        _uiState.update { it.copy(isCheckingCustom = true) }
        customFeeCheck = viewModelScope.launch {
            val isValid = performValidation(_uiState.value.custom?.satsPerVByte ?: 0u)
            _uiState.update { it.copy(shouldContinue = isValid, isCheckingCustom = false) }
        }
    }

    private fun endCustomFeeCheck() {
        customFeeCheck?.cancel()
        customFeeCheck = null
        _uiState.update { it.copy(shouldContinue = null, isCheckingCustom = false) }
    }

    private suspend fun performValidation(satsPerVByte: UInt): Boolean {
        // TODO update to use minimum instead of slow when using mempool api
        val minSatsPerVByte = sendUiState.feeRates?.slow ?: 1u
        if (satsPerVByte < minSatsPerVByte) {
            ToastEventBus.send(
                type = Toast.ToastType.INFO,
                title = context.getString(R.string.wallet__min_possible_fee_rate),
                description = context.getString(R.string.wallet__min_possible_fee_rate_msg)
            )
            return false
        }

        if (answerInTime { isAffordable(satsPerVByte) } == false) {
            tellFeeTooHigh()
            return false
        }

        return true
    }

    private suspend fun tellFeeTooHigh() = ToastEventBus.send(
        type = Toast.ToastType.INFO,
        title = context.getString(R.string.wallet__max_possible_fee_rate),
        description = context.getString(R.string.wallet__max_possible_fee_rate_msg),
    )

    /** Says only what is wrong, as the other text asks to lower a custom fee. */
    private suspend fun tellPresetTooHigh() = ToastEventBus.send(
        type = Toast.ToastType.INFO,
        title = context.getString(R.string.wallet__max_possible_fee_rate),
    )

    private fun updateTotalFeeText() {
        totalFeeJob?.cancel()
        totalFeeJob = viewModelScope.launch {
            val satsPerVByte = _uiState.value.custom?.satsPerVByte ?: 0u
            val totalFee = if (satsPerVByte > 0u) calculateTotalFee(satsPerVByte).toLong() else 0L
            // One that isn't known shows no amount, as in the list
            val totalFeeText = if (totalFee != 0L) formatTotalFee(totalFee) else ""

            _uiState.update {
                if ((it.custom?.satsPerVByte ?: 0u) == satsPerVByte) it.copy(totalFeeText = totalFeeText) else it
            }
        }
    }

    private suspend fun formatTotalFee(totalFee: Long): String =
        currencyRepo.convertSatsToFiat(totalFee).getOrNull()?.let {
            context.getString(R.string.wallet__send_fee_total_fiat)
                .replace("{feeSats}", "$totalFee")
                .replace("{fiatSymbol}", it.symbol)
                .replace("{fiatFormatted}", it.formatted)
        } ?: context.getString(R.string.wallet__send_fee_total).replace("{feeSats}", "$totalFee")

    /** Null when the fee isn't known, so nobody can tell. */
    private suspend fun isAffordable(satsPerVByte: UInt): Boolean? {
        // Another rate can take other coins or leave no change, so the fee at this one tells, unless it isn't known.
        feeAt(satsPerVByte)
            .onSuccess { return it <= maxFee }
            .onFailure { if (it.isInsufficientFunds()) return false }
        // What can't pay the lowest rate can't pay this one either
        val feeFor1SatPerVByte = feeAt(1u).getOrElse {
            if (it.isInsufficientFunds()) return false
            0uL
        }
        if (feeFor1SatPerVByte == 0uL) return if (satsPerVByte <= MAX_VALUE) null else false
        return satsPerVByte <= (maxFee / feeFor1SatPerVByte).toUInt().coerceAtLeast(1u)
    }

    private fun Throwable.isInsufficientFunds() =
        this is HwInsufficientFundsError || asNodeException() is NodeException.InsufficientFunds

    suspend fun calculateTotalFee(satsPerVByte: UInt): ULong = feeAt(satsPerVByte).getOrDefault(0uL)

    private suspend fun feeAt(satsPerVByte: UInt): Result<ULong> {
        val hardwareWalletId = sendUiState.hardwareWalletId
        val address = sendUiState.address
        val rate = satsPerVByte.toULong()
        return when {
            hardwareWalletId == null -> lightningRepo.calculateTotalFee(
                amountSats = sendUiState.onchainAmount,
                address = address.takeIf { it.isNotEmpty() },
                speed = TransactionSpeed.Custom(satsPerVByte),
                utxosToSpend = savingsCoinsAt(satsPerVByte),
                feeRates = sendUiState.feeRates,
                // A placeholder would show as the fee and set the highest rate
                allowFallback = false,
            )
            // Such an amount gets smaller with a higher fee
            sendUiState.paysHardwareMax -> hwWalletRepo.maxSpendableFunding(hardwareWalletId, address, rate)
                .map { payingBalance().safe() - it.safe() }
            else -> hwWalletRepo.estimateFundingMiningFee(hardwareWalletId, address, sendUiState.onchainAmount, rate)
        }
    }

    /** The coins that pay at [satsPerVByte]: picking another rate selects them anew, unless the user picks coins. */
    private suspend fun savingsCoinsAt(satsPerVByte: UInt): List<SpendableUtxo>? {
        val selected = sendUiState.selectedUtxos
        if (!settingsStore.data.first().coinSelectAuto) return selected
        val selectedFor = sendUiState.feeRates?.getSatsPerVByteFor(sendUiState.speed)
        if (selected != null && selectedFor == satsPerVByte) return selected
        return lightningRepo.determineUtxosToSpend(sendUiState.onchainAmount, satsPerVByte.toULong())
    }
}

@Immutable
data class SendFeeUiState(
    val fees: ImmutableMap<FeeRate, Long> = persistentMapOf(),
    val selected: FeeRate? = null,
    val custom: TransactionSpeed.Custom? = null,
    val input: String = "",
    val isPresetSelected: Boolean = false,
    val totalFeeText: String = "",
    val disabledRates: ImmutableSet<FeeRate> = persistentSetOf(),
    val checkingRates: ImmutableSet<FeeRate> = persistentSetOf(),
    /** Tapped, and picked once its fee is checked. */
    val waitingRate: FeeRate? = null,
    val pickedRate: FeeRate? = null,
    val isCheckingCustom: Boolean = false,
    val shouldContinue: Boolean? = null,
)
