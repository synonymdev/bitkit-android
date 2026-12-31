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
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.R
import to.bitkit.data.SettingsStore
import to.bitkit.models.FeeRate
import to.bitkit.models.Toast
import to.bitkit.models.TransactionSpeed
import to.bitkit.models.safe
import to.bitkit.repositories.CurrencyRepo
import to.bitkit.repositories.HwWalletRepo
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.OnchainRecoveryFeeRate
import to.bitkit.repositories.WalletRepo
import to.bitkit.ui.components.KEY_DELETE
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.viewmodels.SendUiState
import javax.inject.Inject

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

    fun init(sendUiState: SendUiState) {
        this.sendUiState = sendUiState
        this.maxFee = getFeeLimit()
        val selected = sendUiState.onchainFeeUi.rate
        val fees = sendUiState.onchainFeeUi.estimates

        viewModelScope.launch {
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
            val disabledRates = fees.filter { it.value.toULong() > maxFee }.keys.toImmutableSet()
            _uiState.update {
                it.copy(
                    selected = selected,
                    fees = fees,
                    custom = custom,
                    input = custom.satsPerVByte.toString().takeIf { custom.satsPerVByte > 0u } ?: "",
                    isPresetSelected = custom.satsPerVByte > 0u,
                    disabledRates = disabledRates,
                )
            }
            updateTotalFeeText()
        }
    }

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
        val newInput = feeInputAfterKey(_uiState.value.input, key, _uiState.value.isPresetSelected)

        val satsPerVByte = newInput.toUIntOrNull() ?: 0u

        _uiState.update {
            it.copy(
                input = newInput,
                isPresetSelected = false,
                custom = TransactionSpeed.Custom(satsPerVByte),
                // The check was for the rate before
                shouldContinue = false,
            )
        }
        updateTotalFeeText()
    }

    fun validateCustomFee() {
        viewModelScope.launch {
            val custom = _uiState.value.custom
            val isValid = performValidation(custom?.satsPerVByte ?: 0u)
            // Another rate can be typed while the fee of this one is looked up
            _uiState.update { if (it.custom == custom) it.copy(shouldContinue = isValid) else it }
        }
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

        if (!isAffordable(satsPerVByte)) {
            ToastEventBus.send(
                type = Toast.ToastType.INFO,
                title = context.getString(R.string.wallet__max_possible_fee_rate),
                description = context.getString(R.string.wallet__max_possible_fee_rate_msg)
            )
            return false
        }

        return true
    }

    private fun updateTotalFeeText() {
        viewModelScope.launch {
            val satsPerVByte = _uiState.value.custom?.satsPerVByte ?: 0u
            val totalFee = if (satsPerVByte > 0u) calculateTotalFee(satsPerVByte).toLong() else 0L
            val fiat = if (totalFee != 0L) currencyRepo.convertSatsToFiat(totalFee).getOrNull() else null

            val totalFeeText = fiat?.let {
                context.getString(R.string.wallet__send_fee_total_fiat)
                    .replace("{feeSats}", "$totalFee")
                    .replace("{fiatSymbol}", it.symbol)
                    .replace("{fiatFormatted}", it.formatted)
            } ?: context.getString(R.string.wallet__send_fee_total).replace("{feeSats}", "$totalFee")

            _uiState.update {
                if ((it.custom?.satsPerVByte ?: 0u) == satsPerVByte) it.copy(totalFeeText = totalFeeText) else it
            }
        }
    }

    private suspend fun isAffordable(satsPerVByte: UInt): Boolean {
        // A hardware wallet can take other coins at another rate, so its fee at this one tells, unless it has none.
        if (sendUiState.hardwareWalletId != null) feeAt(satsPerVByte)?.let { return it <= maxFee }
        val feeFor1SatPerVByte = feeAt(1u) ?: 0uL
        if (feeFor1SatPerVByte == 0uL) return satsPerVByte <= MAX_VALUE
        return satsPerVByte <= (maxFee / feeFor1SatPerVByte).toUInt().coerceAtLeast(1u)
    }

    suspend fun calculateTotalFee(satsPerVByte: UInt): ULong = feeAt(satsPerVByte) ?: 0uL

    /** What the wallet that pays has to pay at [satsPerVByte], null when that can't be told. */
    private suspend fun feeAt(satsPerVByte: UInt): ULong? {
        val hardwareWalletId = sendUiState.hardwareWalletId
        val address = sendUiState.address
        val rate = satsPerVByte.toULong()
        return when {
            hardwareWalletId == null -> lightningRepo.calculateTotalFee(
                amountSats = sendUiState.onchainAmount,
                address = address.takeIf { it.isNotEmpty() },
                speed = TransactionSpeed.Custom(satsPerVByte),
                utxosToSpend = sendUiState.selectedUtxos,
                feeRates = sendUiState.feeRates,
            )
            // Such an amount gets smaller with a higher fee
            sendUiState.paysHardwareMax -> hwWalletRepo.maxSpendableFunding(hardwareWalletId, address, rate)
                .map { payingBalance().safe() - it.safe() }
            else -> hwWalletRepo.estimateFundingMiningFee(hardwareWalletId, address, sendUiState.onchainAmount, rate)
        }.getOrNull()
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
    val shouldContinue: Boolean? = null,
)
