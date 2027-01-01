package to.bitkit.ui.screens.wallets.send

import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.Activity.Onchain
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.di.BgDispatcher
import to.bitkit.env.Defaults
import to.bitkit.ext.rawId
import to.bitkit.ext.runSuspendCatching
import to.bitkit.onchain.OnchainUtxo
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.LightningRepo
import to.bitkit.utils.Logger
import javax.inject.Inject

@HiltViewModel
class SendCoinSelectionViewModel @Inject constructor(
    @BgDispatcher private val bgDispatcher: CoroutineDispatcher,
    private val lightningRepo: LightningRepo,
    private val activityRepo: ActivityRepo,
) : ViewModel() {
    companion object {
        private const val TAG = "SendCoinSelectionViewModel"
    }

    private val _uiState = MutableStateFlow(CoinSelectionUiState())
    val uiState = _uiState.asStateFlow()

    private val _tagsByTxId = MutableStateFlow<ImmutableMap<String, ImmutableList<String>>>(persistentMapOf())
    val tagsByTxId = _tagsByTxId.asStateFlow()

    private var onchainActivities: List<Activity> = emptyList()

    fun setOnchainActivities(onchainActivities: List<Activity>) {
        this.onchainActivities = onchainActivities
    }

    private var loadJob: Job? = null

    fun loadUtxos(requiredAmount: ULong, address: String) {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true) }
            runSuspendCatching {
                val sortedUtxos = lightningRepo.listSpendableOutputs().getOrThrow()
                    .sortedByDescending { it.valueSats }

                val totalRequired = calculateTotalRequired(
                    address = address,
                    amountSats = requiredAmount,
                    utxosToSpend = sortedUtxos,
                )

                val totalSelected = sortedUtxos.sumOf { it.valueSats }

                _uiState.update { state ->
                    state.copy(
                        availableUtxos = sortedUtxos.toImmutableList(),
                        selectedUtxos = sortedUtxos.toImmutableList(),
                        totalRequiredSat = totalRequired,
                        totalSelectedSat = totalSelected,
                        isSelectionValid = validateCoinSelection(totalSelected, totalRequired),
                        isLoading = false,
                        loadError = null,
                    )
                }
            }.onFailure { error ->
                Logger.error("Failed to load UTXOs for coin selection", error, context = TAG)
                _uiState.update { it.copy(isLoading = false, loadError = error) }
            }
        }
    }

    fun loadTagsForUtxo(txId: String) {
        if (_tagsByTxId.value.containsKey(txId)) return

        viewModelScope.launch(bgDispatcher) {
            // find activity by txId
            onchainActivities.firstOrNull { (it as? Onchain)?.v1?.txId == txId }?.let { activity ->
                // get tags by activity id
                activityRepo.getActivityTags(activity.rawId())
                    .onSuccess { tags ->
                        if (tags.isNotEmpty()) {
                            // add map entry linking tags to utxo.outpoint.txid
                            _tagsByTxId.update {
                                (it + (txId to tags.toImmutableList())).toImmutableMap()
                            }
                        }
                    }
                    .onFailure {
                        Logger.error("Failed to load tags", it, context = TAG)
                    }
            }
        }
    }

    fun onToggleUtxo(utxo: OnchainUtxo) {
        _uiState.update { state ->
            val isSelected = state.selectedUtxos.any { it.outpoint == utxo.outpoint }
            val newSelection = if (isSelected) {
                state.selectedUtxos.filterNot { it.outpoint == utxo.outpoint }
            } else {
                state.selectedUtxos + utxo
            }

            val newTotal = newSelection.sumOf { it.valueSats }

            state.copy(
                selectedUtxos = newSelection.toImmutableList(),
                totalSelectedSat = newTotal,
                isSelectionValid = validateCoinSelection(newTotal, state.totalRequiredSat)
            )
        }
    }

    private fun validateCoinSelection(totalSelectedSat: ULong, totalRequiredSat: ULong): Boolean {
        return totalSelectedSat > Defaults.dustLimit &&
            totalRequiredSat > Defaults.dustLimit &&
            totalSelectedSat >= totalRequiredSat
    }

    /** The amount with its fee, or the amount alone while the fee has no price: the send then prices it itself. */
    private suspend fun calculateTotalRequired(
        address: String,
        amountSats: ULong,
        utxosToSpend: List<OnchainUtxo>,
    ): ULong {
        return lightningRepo
            .calculateTotalFee(
                amountSats = amountSats,
                address = address,
                utxosToSpend = utxosToSpend,
                allowFallback = false,
            )
            .map { fee -> amountSats + fee }
            .getOrElse {
                if (it is CancellationException) throw it
                Logger.warn("Failed to price the picked coins", it, context = TAG)
                amountSats
            }
    }
}

@Stable
data class CoinSelectionUiState(
    val availableUtxos: ImmutableList<OnchainUtxo> = persistentListOf(),
    val selectedUtxos: ImmutableList<OnchainUtxo> = persistentListOf(),
    val totalRequiredSat: ULong = 0u,
    val totalSelectedSat: ULong = 0u,
    val isSelectionValid: Boolean = false,
    val isLoading: Boolean = false,
    val loadError: Throwable? = null,
)
