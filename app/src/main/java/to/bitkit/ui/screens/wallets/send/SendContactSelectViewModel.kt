package to.bitkit.ui.screens.wallets.send

import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.models.PubkyProfile
import to.bitkit.repositories.PubkyRepo
import to.bitkit.services.paykit.PaykitWalletService
import javax.inject.Inject

/** Lists the contacts Send can pay; the payment itself goes on in the contact payment sheet. */
@HiltViewModel
class SendContactSelectViewModel @Inject constructor(
    private val pubkyRepo: PubkyRepo,
    private val paykitWalletService: PaykitWalletService,
) : ViewModel() {
    private val _uiState = MutableStateFlow(SendContactSelectUiState())
    val uiState: StateFlow<SendContactSelectUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            pubkyRepo.contacts.collect { contacts ->
                _uiState.update {
                    it.copy(contacts = contacts.sortedBy { contact -> contact.name.lowercase() }.toImmutableList())
                }
            }
        }
        viewModelScope.launch {
            // A wallet still opening has no contacts to read yet, as on the contacts list.
            combine(pubkyRepo.isLoadingContacts, paykitWalletService.startsInProgress) { isLoading, starts ->
                isLoading || starts > 0
            }.collect { isLoading ->
                _uiState.update { it.copy(isLoading = isLoading) }
            }
        }
        viewModelScope.launch {
            paykitWalletService.signerTakeoverNeeded.collect { isNeeded ->
                _uiState.update { it.copy(showSignerTakeover = isNeeded && !it.isUnavailable) }
            }
        }
        viewModelScope.launch {
            // The identity is known only once the repository has initialized; before, every one reads as not Ring's.
            pubkyRepo.awaitInitialization()
            val isRing = pubkyRepo.isRingAdoptedIdentity()
            _uiState.update {
                it.copy(
                    isUnavailable = isRing,
                    isIdentityChecked = true,
                    showSignerTakeover = it.showSignerTakeover && !isRing,
                )
            }
            if (isRing) return@launch
            pubkyRepo.loadContacts()
        }
    }

    /** Another device signs for this identity: only the user's yes moves signing, and so contacts, to this one. */
    fun answerSignerTakeover(takeOver: Boolean) = paykitWalletService.answerSignerTakeover(takeOver)
}

@Stable
data class SendContactSelectUiState(
    val contacts: ImmutableList<PubkyProfile> = persistentListOf(),
    val isLoading: Boolean = false,
    val showSignerTakeover: Boolean = false,
    /** A Pubky Ring identity's contacts stay unavailable here, as on the contacts list. */
    val isUnavailable: Boolean = false,
    /** Whether [isUnavailable] is known yet: the identity check runs after the screen opens. */
    val isIdentityChecked: Boolean = false,
)
