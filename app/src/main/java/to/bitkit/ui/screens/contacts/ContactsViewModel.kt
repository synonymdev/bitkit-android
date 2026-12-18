package to.bitkit.ui.screens.contacts

import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.models.PubkyProfile
import to.bitkit.repositories.PubkyRepo
import to.bitkit.services.paykit.PaykitWalletService
import javax.inject.Inject

@HiltViewModel
class ContactsViewModel @Inject constructor(
    private val pubkyRepo: PubkyRepo,
    private val paykitWalletService: PaykitWalletService,
) : ViewModel() {

    private val _searchText = MutableStateFlow("")

    // Null until checked.
    private val isRingAdopted = MutableStateFlow<Boolean?>(null)

    private val myProfile: StateFlow<PubkyProfile?> = combine(
        pubkyRepo.profile,
        pubkyRepo.publicKey,
        pubkyRepo.displayName,
        pubkyRepo.displayImageUri,
    ) { profile, publicKey, displayName, displayImageUri ->
        profile ?: publicKey?.let { PubkyProfile.forDisplay(it, displayName, displayImageUri) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    // A wallet still opening has no contacts to read yet, so the first load is still to come.
    private val isLoadingFirstContacts = combine(
        pubkyRepo.isLoadingContacts,
        pubkyRepo.contactsLoadVersion,
        paykitWalletService.startsInProgress,
    ) { isLoading, loadVersion, starts -> (isLoading || starts > 0) && loadVersion == 0L }

    val uiState: StateFlow<ContactsUiState> = combine(
        pubkyRepo.contacts,
        isLoadingFirstContacts,
        myProfile,
        _searchText,
        paykitWalletService.signerTakeoverNeeded,
    ) { contacts, isLoading, myProfileValue, search, isSignerTakeoverNeeded ->
        val sortedContacts = contacts.sortedBy { it.name.lowercase() }.toImmutableList()
        val query = search.trim()
        val filtered = if (query.isEmpty()) {
            contacts
        } else {
            contacts.filter {
                it.name.contains(query, ignoreCase = true) ||
                    it.publicKey.contains(query, ignoreCase = true)
            }
        }
        val sorted = filtered.sortedBy { it.name.lowercase() }.toImmutableList()
        ContactsUiState(
            contacts = sorted,
            allContacts = sortedContacts,
            myProfile = myProfileValue,
            isLoading = isLoading,
            searchText = search,
            showSignerTakeover = isSignerTakeoverNeeded,
        )
    }.combine(isRingAdopted) { state, isRing ->
        state.copy(
            isUnavailable = isRing == true,
            isIdentityChecked = isRing != null,
            showSignerTakeover = state.showSignerTakeover && isRing != true,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ContactsUiState())

    fun onSearchTextChange(text: String) {
        _searchText.update { text }
    }

    /**
     * Reloads the contacts, which opens the wallet again if a start was declined, cancelled or failed. A Pubky Ring
     * identity has no key here, so Paykit can't enroll it and its contacts stay unavailable. While the takeover
     * question is open, the user's answer starts the wallet, so no start runs before it.
     */
    fun refresh() {
        viewModelScope.launch {
            // The identity is known only once the repository has initialized; before, every one reads as not Ring's.
            pubkyRepo.awaitInitialization()
            val isRing = pubkyRepo.isRingAdoptedIdentity()
            isRingAdopted.update { isRing }
            if (isRing) return@launch
            pubkyRepo.loadContacts()
        }
    }

    /** Another device signs for this identity: only the user's yes moves signing, and so contacts, to this one. */
    fun answerSignerTakeover(takeOver: Boolean) = paykitWalletService.answerSignerTakeover(takeOver)
}

@Stable
data class ContactsUiState(
    val contacts: ImmutableList<PubkyProfile> = persistentListOf(),
    val allContacts: ImmutableList<PubkyProfile> = persistentListOf(),
    val myProfile: PubkyProfile? = null,
    val isLoading: Boolean = false,
    val searchText: String = "",
    val showSignerTakeover: Boolean = false,
    val isUnavailable: Boolean = false,
    /** Whether [isUnavailable] is known yet: the identity check runs after the screen opens. */
    val isIdentityChecked: Boolean = false,
) {
    val isEmpty: Boolean get() = contacts.isEmpty() && !isLoading

    /** Whether the screen shows only its loading state: before the identity check, or while the contacts first load. */
    val isLoadingScreen: Boolean get() = !isIdentityChecked || isLoading && contacts.isEmpty()

    /**
     * Whether a contact can be added now: a Pubky Ring identity can't add one here, and none is added while the signer
     * takeover is asked or the loading state shows.
     */
    val canAddContact: Boolean get() = !isLoadingScreen && !isUnavailable && !showSignerTakeover
}
