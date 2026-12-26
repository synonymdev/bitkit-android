package to.bitkit.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import to.bitkit.data.SettingsStore
import to.bitkit.env.Env
import to.bitkit.models.ElectrumServer
import to.bitkit.models.addressTypeInfo
import to.bitkit.models.toAddressType
import to.bitkit.repositories.WatchOnlyAccountRepo
import javax.inject.Inject

private const val ELECTRUM_HOST_PREFIX_LENGTH = 5

@HiltViewModel
class AdvancedSettingsViewModel @Inject constructor(
    private val settingsStore: SettingsStore,
    watchOnlyAccountRepo: WatchOnlyAccountRepo,
) : ViewModel() {

    val selectedAddressTypeName = settingsStore.data
        .map { it.selectedAddressType.toAddressType()?.addressTypeInfo()?.shortName ?: "" }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "")

    val watchOnlyAccountCount = watchOnlyAccountRepo.currentWalletAccountCount
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val electrumHost = settingsStore.data
        .map {
            if (it.electrumServer == Env.electrumServerUrl) {
                ""
            } else {
                val host = ElectrumServer.parse(it.electrumServer).host
                    .substringAfter("://")
                if (host.length > ELECTRUM_HOST_PREFIX_LENGTH) {
                    "${host.take(ELECTRUM_HOST_PREFIX_LENGTH)}..."
                } else {
                    host
                }
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "")

    val coinSelectAuto = settingsStore.data
        .map { it.coinSelectAuto }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)

    fun resetSuggestions() {
        viewModelScope.launch {
            settingsStore.update { it.copy(dismissedSuggestions = emptyList()) }
        }
    }
}
