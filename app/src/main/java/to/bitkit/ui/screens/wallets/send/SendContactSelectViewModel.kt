package to.bitkit.ui.screens.wallets.send

import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import to.bitkit.models.PubkyProfile
import to.bitkit.repositories.PubkyRepo
import javax.inject.Inject

/** Lists the contacts Send can pay; the payment itself goes on in the contact payment sheet. */
@HiltViewModel
class SendContactSelectViewModel @Inject constructor(
    private val pubkyRepo: PubkyRepo,
) : ViewModel() {
    val uiState: StateFlow<SendContactSelectUiState> = combine(
        pubkyRepo.contacts,
        pubkyRepo.isLoadingContacts,
    ) { contacts, isLoading ->
        SendContactSelectUiState(
            contacts = contacts.sortedBy { it.name.lowercase() }.toImmutableList(),
            isLoading = isLoading,
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, SendContactSelectUiState())

    init {
        viewModelScope.launch { pubkyRepo.loadContacts() }
    }
}

@Stable
data class SendContactSelectUiState(
    val contacts: ImmutableList<PubkyProfile> = persistentListOf(),
    val isLoading: Boolean = false,
)
