package to.bitkit.ui.settings.advanced

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.synonym.bitkitcore.AddressType
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import to.bitkit.R
import to.bitkit.data.SettingsStore
import to.bitkit.data.withRequiredNativeSegwitMonitoring
import to.bitkit.di.BgDispatcher
import to.bitkit.models.DEFAULT_ADDRESS_TYPE
import to.bitkit.models.DEFAULT_ADDRESS_TYPE_STRING
import to.bitkit.models.Toast
import to.bitkit.models.addressTypeInfo
import to.bitkit.models.toAddressType
import to.bitkit.models.toSettingsString
import to.bitkit.repositories.AddressTypeChangeRunningError
import to.bitkit.repositories.AddressTypeInOpenPaymentError
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.NodeStillStartingError
import to.bitkit.repositories.OnchainHistoryNotCompleteError
import to.bitkit.repositories.PrivatePaykitRepo
import to.bitkit.repositories.WalletReplacedError
import to.bitkit.repositories.WalletRepo
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.utils.Logger
import java.util.UUID
import javax.inject.Inject

/** One key per change, so its waiting progress toast is replaced by its own result and not by another change's. */
private fun newAddressTypeToastKey() = "AddressType-${UUID.randomUUID()}"

@HiltViewModel
class AddressTypePreferenceViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    @BgDispatcher private val bgDispatcher: CoroutineDispatcher,
    private val settingsStore: SettingsStore,
    private val lightningRepo: LightningRepo,
    private val walletRepo: WalletRepo,
    private val privatePaykitRepo: PrivatePaykitRepo,
) : ViewModel() {
    private companion object {
        const val TAG = "AddressTypePreferenceViewModel"
    }

    private val _uiState = MutableStateFlow(AddressTypePreferenceUiState())
    val uiState: StateFlow<AddressTypePreferenceUiState> = _uiState.asStateFlow()

    init {
        loadState()
    }

    private fun loadState() {
        viewModelScope.launch(bgDispatcher) {
            settingsStore.data.first().withRequiredNativeSegwitMonitoring().let { settings ->
                val selected = settings.selectedAddressType.toAddressType() ?: AddressType.P2WPKH
                val monitored = settings.addressTypesToMonitor.toImmutableSet()
                _uiState.update {
                    it.copy(
                        selectedAddressType = selected,
                        monitoredTypes = monitored,
                        showMonitoredTypes = settings.isDevModeEnabled,
                    )
                }
            }
        }
    }

    fun updateAddressType(addressType: AddressType) {
        if (_uiState.value.selectedAddressType == addressType) return
        if (!beginChange()) return

        launchChange {
            val toastKey = newAddressTypeToastKey()
            ToastEventBus.send(
                type = Toast.ToastType.INFO,
                title = context.getString(R.string.settings__addr_type__applying),
                autoHide = false,
                testTag = "AddressTypeApplyingToast",
                replaceKey = toastKey,
            )

            val currentMonitored = _uiState.value.monitoredTypes.toMutableSet()
            currentMonitored.add(addressType.toSettingsString())
            val result = lightningRepo.updateAddressType(
                selectedType = addressType.toSettingsString(),
                monitoredTypes = currentMonitored.toList(),
            ).onSuccess {
                walletRepo.refreshReceiveAddressAfterTypeChange()
                privatePaykitRepo.refreshKnownSavedContactEndpoints("address type changed")
            }

            _uiState.update { it.copy(isLoading = false) }
            loadState()

            if (result.isSuccess) {
                val typeName = addressType.addressTypeInfo().shortName
                ToastEventBus.send(
                    type = Toast.ToastType.SUCCESS,
                    title = context.getString(R.string.settings__addr_type__changed),
                    description = context.getString(R.string.settings__addr_type__now_using)
                        .replace("{type}", typeName),
                    testTag = "AddressTypeSettingsUpdatedToast",
                    replaceKey = toastKey,
                )
            } else {
                tellFailure(result.exceptionOrNull(), toastKey)
            }
        }
    }

    fun setMonitoring(addressType: AddressType, enabled: Boolean) {
        val isMonitored = addressType.toSettingsString() in _uiState.value.monitoredTypes
        if (isMonitored == enabled) return
        if (!beginChange()) return

        launchChange {
            val toastKey = newAddressTypeToastKey()
            ToastEventBus.send(
                type = Toast.ToastType.INFO,
                title = context.getString(R.string.settings__addr_type__applying),
                autoHide = false,
                replaceKey = toastKey,
            )

            val repoResult = lightningRepo.setMonitoring(addressType, enabled)
                .onSuccess {
                    privatePaykitRepo.refreshKnownSavedContactEndpoints("address monitoring changed")
                }

            _uiState.update { it.copy(isLoading = false) }
            loadState()

            if (repoResult.isSuccess) {
                ToastEventBus.send(
                    type = Toast.ToastType.SUCCESS,
                    title = context.getString(R.string.settings__addr_type__settings_updated),
                    replaceKey = toastKey,
                )
            } else {
                tellFailure(repoResult.exceptionOrNull(), toastKey)
            }
        }
    }

    /**
     * Goes on to its end when the user leaves the screen. The change itself always does. Without the rest the app would
     * go on showing an address of the type before, whose monitoring can be turned off, and the progress toast.
     */
    private fun launchChange(block: suspend () -> Unit) =
        viewModelScope.launch(bgDispatcher) { withContext(NonCancellable) { block() } }

    /** At once with the tap: a second one can come before the screen is disabled. */
    private fun beginChange(): Boolean = !_uiState.getAndUpdate { it.copy(isLoading = true) }.isLoading

    private suspend fun tellFailure(error: Throwable?, toastKey: String) {
        if (generateSequence(error) { it.cause }.any { it is WalletReplacedError }) {
            // A wipe ended the change, so there is nothing to tell. The progress toast goes by itself now.
            ToastEventBus.send(
                type = Toast.ToastType.INFO,
                title = context.getString(R.string.settings__addr_type__applying),
                replaceKey = toastKey,
            )
            return
        }
        ToastEventBus.send(
            type = Toast.ToastType.WARNING,
            title = context.getString(R.string.common__error),
            description = error?.let(::errorMessage),
            replaceKey = toastKey,
        )
    }

    private fun errorMessage(error: Throwable): String {
        val causes = generateSequence(error) { it.cause }
        return when {
            causes.any { it is NodeStillStartingError } ->
                context.getString(R.string.settings__adv__addr_type_node_starting)
            causes.any { it is AddressTypeChangeRunningError } ->
                context.getString(R.string.settings__addr_type__applying)
            causes.any { it is AddressTypeInOpenPaymentError } ->
                context.getString(R.string.settings__addr_type__disabled_open_payment)
            causes.any { it is OnchainHistoryNotCompleteError } -> context.getString(R.string.wallet__onchain_keep_open)
            else -> monitoringErrorMessage(error.message) ?: run {
                Logger.error("Failed to change the address types", error, context = TAG)
                context.getString(R.string.other__try_again)
            }
        }
    }

    private fun monitoringErrorMessage(errorMessage: String?): String? = when {
        errorMessage?.contains("Blocktank refunds") == true ->
            context.getString(R.string.settings__addr_type__disabled_native_refund_required)
        errorMessage?.contains("has balance") == true ->
            context.getString(R.string.settings__addr_type__disabled_has_balance)
        errorMessage?.contains("verify") == true ->
            context.getString(R.string.settings__addr_type__disabled_verify_failed)
        errorMessage?.contains("Native SegWit or Taproot") == true ->
            context.getString(R.string.settings__addr_type__disabled_native_required)
        errorMessage?.contains("currently selected") == true ->
            context.getString(R.string.settings__addr_type__disabled_currently_selected)
        else -> null
    }
}

@Immutable
data class AddressTypePreferenceUiState(
    val selectedAddressType: AddressType = DEFAULT_ADDRESS_TYPE,
    val monitoredTypes: ImmutableSet<String> = persistentSetOf(DEFAULT_ADDRESS_TYPE_STRING),
    val showMonitoredTypes: Boolean = false,
    val isLoading: Boolean = false,
)
