package to.bitkit.ui.screens.contacts

import android.content.Context
import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.R
import to.bitkit.models.PubkyProfile
import to.bitkit.models.Toast
import to.bitkit.repositories.PubkyContactError
import to.bitkit.repositories.PubkyRepo
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.ui.utils.toastDescription
import to.bitkit.utils.Logger
import javax.inject.Inject

private const val TAG = "ContactsViewModel"

@HiltViewModel
class ContactsViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val pubkyRepo: PubkyRepo,
    private val paykitWalletService: PaykitWalletService,
) : ViewModel() {

    private val _effects = MutableSharedFlow<ContactsEffect>(extraBufferCapacity = 1)
    val effects = _effects.asSharedFlow()

    private val isPreparingImport = MutableStateFlow(false)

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

    // Refreshes under way, which load contacts from before the identity check until the load ends.
    private val refreshes = MutableStateFlow(0)

    // A wallet still opening has no contacts to read yet, so the first load is still to come.
    private val isLoadingFirstContacts = combine(
        pubkyRepo.isLoadingContacts,
        pubkyRepo.contactsLoadVersion,
        paykitWalletService.startsInProgress,
        refreshes,
    ) { isLoading, loadVersion, starts, refreshing ->
        (isLoading || starts > 0 || refreshing > 0) && loadVersion == 0L
    }

    val uiState: StateFlow<ContactsUiState> = combine(
        pubkyRepo.contacts,
        isLoadingFirstContacts,
        myProfile,
        _searchText,
    ) { contacts, isLoading, myProfileValue, search ->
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
        )
    }.combine(
        combine(isRingAdopted, isPreparingImport, pubkyRepo.contactsLoadVersion, ::Triple),
    ) { state, (isRing, isPreparing, loadVersion) ->
        state.copy(
            isIdentityChecked = isRing != null,
            canImportFromPubky = isRing == true,
            isPreparingImport = isPreparing,
            isUnread = loadVersion == 0L && !state.isLoading,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ContactsUiState())

    fun onSearchTextChange(text: String) {
        _searchText.update { text }
    }

    /**
     * Reloads the contacts, which opens the wallet again if a start was cancelled or failed. A Pubky Ring identity has
     * no key here, so Paykit can't enroll it and Bitkit keeps its contacts instead.
     */
    fun refresh() {
        viewModelScope.launch {
            // Loading already when the identity check ends, so no empty state shows before the contacts load.
            refreshes.update { it + 1 }
            try {
                // The identity is known only once the repository has initialized; before, none reads as Ring's.
                pubkyRepo.awaitInitialization()
                val isRing = pubkyRepo.isRingAdoptedIdentity()
                isRingAdopted.update { isRing }
                pubkyRepo.loadContacts()
            } finally {
                refreshes.update { it - 1 }
            }
        }
    }

    /**
     * Looks up the Ring identity's follows and opens the import with them; with none, a toast says so. A Ring identity
     * signed in before this version kept its contacts on its homeserver, which Paykit v0.2 doesn't read.
     */
    fun importFromPubky() {
        if (!isPreparingImport.compareAndSet(expect = false, update = true)) return
        viewModelScope.launch {
            try {
                pubkyRepo.prepareImport()
                    .onSuccess {
                        if (pubkyRepo.pendingImportContacts.value.isNotEmpty()) {
                            _effects.emit(ContactsEffect.OpenImport)
                            return@onSuccess
                        }
                        val noFriends = context.resources.getQuantityString(
                            R.plurals.contacts__import_friends_count,
                            0,
                            0,
                        )
                        ToastEventBus.send(
                            type = Toast.ToastType.INFO,
                            title = context.getString(R.string.contacts__import_title),
                            description = noFriends,
                        )
                    }
                    .onFailure {
                        // The sign-in moved on: nothing of it is left to report.
                        if (it == PubkyContactError.SignInChanged) {
                            Logger.info("Dropped a contact import after the Pubky sign-in ended", context = TAG)
                            return@onFailure
                        }
                        Logger.error("Failed to prepare contact import", it, context = TAG)
                        ToastEventBus.send(
                            type = Toast.ToastType.ERROR,
                            title = context.getString(R.string.common__error),
                            description = it.toastDescription(context),
                        )
                    }
            } finally {
                isPreparingImport.update { false }
            }
        }
    }
}

@Stable
data class ContactsUiState(
    val contacts: ImmutableList<PubkyProfile> = persistentListOf(),
    val allContacts: ImmutableList<PubkyProfile> = persistentListOf(),
    val myProfile: PubkyProfile? = null,
    val isLoading: Boolean = false,
    val searchText: String = "",
    /** Whether the identity is known yet: the check runs after the screen opens. */
    val isIdentityChecked: Boolean = false,
    /** A Pubky Ring identity can import its follows from the empty list. */
    val canImportFromPubky: Boolean = false,
    val isPreparingImport: Boolean = false,
    /** Whether loading ended without the contacts being read, so an empty list doesn't mean there are none. */
    val isUnread: Boolean = false,
) {
    val isEmpty: Boolean get() = contacts.isEmpty() && !isLoading

    /** Whether the screen shows only its loading state: before the identity check, or while the contacts first load. */
    val isLoadingScreen: Boolean get() = !isIdentityChecked || isLoading && contacts.isEmpty()

    /** Whether a contact can be added now: not while the loading state shows. */
    val canAddContact: Boolean get() = !isLoadingScreen
}

sealed interface ContactsEffect {
    data object OpenImport : ContactsEffect
}
