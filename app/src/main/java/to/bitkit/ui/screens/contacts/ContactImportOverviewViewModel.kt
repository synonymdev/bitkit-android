package to.bitkit.ui.screens.contacts

import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.models.PubkyProfile
import to.bitkit.repositories.PubkyRepo
import javax.inject.Inject

@HiltViewModel
class ContactImportOverviewViewModel @Inject constructor(
    private val pubkyRepo: PubkyRepo,
) : ViewModel() {

    private val _uiState = MutableStateFlow(ContactImportOverviewUiState())
    val uiState: StateFlow<ContactImportOverviewUiState> = _uiState.asStateFlow()

    private val _effects = MutableSharedFlow<ContactImportOverviewEffect>(extraBufferCapacity = 1)
    val effects = _effects.asSharedFlow()

    private var hasLeft = false

    init {
        viewModelScope.launch {
            val profile = pubkyRepo.pendingImportProfile.value
            val contacts = pubkyRepo.pendingImportContacts.value
            if (!hasPendingImport(profile, contacts)) {
                redirectToPayContacts()
                return@launch
            }
            _uiState.update {
                it.copy(
                    profile = profile,
                    contacts = contacts.toImmutableList(),
                )
            }
            // The profiles come in as they are found. Others are those of another import.
            val keys = contacts.keys()
            pubkyRepo.pendingImportContacts.filter { found ->
                found.keys() == keys && pubkyRepo.pendingImportProfile.value?.publicKey == profile?.publicKey
            }.collect { found ->
                _uiState.update { it.copy(contacts = found.toImmutableList()) }
            }
        }
        viewModelScope.launch {
            pubkyRepo.isImportingContacts.collect { isImporting ->
                _uiState.update { it.copy(isImporting = isImporting) }
            }
        }
        viewModelScope.launch {
            pubkyRepo.contactImportVersion.drop(1).collect { completeImport() }
        }
    }

    private fun List<PubkyProfile>.keys(): Set<String> = map { it.publicKey }.toSet()

    fun importAll() {
        if (_uiState.value.isImporting) return
        val contacts = _uiState.value.contacts
        if (contacts.isEmpty()) return

        _uiState.update { it.copy(isImporting = true) }
        viewModelScope.launch {
            try {
                pubkyRepo.importContacts(contacts).onSuccess { completeImport() }
            } finally {
                _uiState.update { it.copy(isImporting = false) }
            }
        }
    }

    fun navigateToSelect() {
        if (_uiState.value.isImporting) return
        viewModelScope.launch {
            _effects.emit(ContactImportOverviewEffect.NavigateToSelect)
        }
    }

    fun onBackClick() {
        hasLeft = true
        viewModelScope.launch {
            pubkyRepo.discardPendingImport()
            _effects.emit(ContactImportOverviewEffect.NavigateBack)
        }
    }

    private fun completeImport() {
        if (hasLeft) return
        redirectToPayContacts()
    }

    private fun redirectToPayContacts() {
        _uiState.update { it.copy(shouldRedirectToPayContacts = true) }
    }
}

@Stable
data class ContactImportOverviewUiState(
    val profile: PubkyProfile? = null,
    val contacts: ImmutableList<PubkyProfile> = persistentListOf(),
    val isImporting: Boolean = false,
    val shouldRedirectToPayContacts: Boolean = false,
)

sealed interface ContactImportOverviewEffect {
    data object NavigateToSelect : ContactImportOverviewEffect
    data object NavigateBack : ContactImportOverviewEffect
}
