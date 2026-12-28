package to.bitkit.ui.screens.contacts

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.R
import to.bitkit.models.PubkyProfile
import to.bitkit.models.PubkyProfileLink
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.models.Toast
import to.bitkit.repositories.PubkyContactError
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PubkySignIn
import to.bitkit.ui.components.ProfileEditLink
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.ui.utils.sendPaused
import to.bitkit.ui.utils.sendUnconfirmed
import to.bitkit.ui.utils.toastDescription
import to.bitkit.utils.Logger
import javax.inject.Inject

@HiltViewModel
class EditContactViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val pubkyRepo: PubkyRepo,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {

    companion object {
        private const val TAG = "EditContactViewModel"
    }

    private val publicKey: String = checkNotNull(
        savedStateHandle["publicKey"],
    ) { "publicKey not found in SavedStateHandle" }
    private val redactedPublicKey = PubkyPublicKeyFormat.redacted(publicKey)

    private val _uiState = MutableStateFlow(EditContactUiState(publicKey = publicKey))
    val uiState: StateFlow<EditContactUiState> = _uiState.asStateFlow()

    private val _effects = MutableSharedFlow<EditContactEffect>(extraBufferCapacity = 1)
    val effects = _effects.asSharedFlow()

    private var hasEdits = false

    // The sign-in whose contact the screen shows: a save or delete belongs to it, never to one made since.
    private var contactSignIn: PubkySignIn? = null

    // The sign-in the last load ran under, so a contact that arrives after it is missing belongs to it too.
    private var loadSignIn: PubkySignIn? = null
    private var contactLoad: Job? = null

    init {
        observeContactUpdates()
        retryLoadContact()
    }

    fun retryLoadContact() {
        contactLoad?.cancel()
        contactLoad = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isLoading = true,
                    isMissing = false,
                )
            }
            // A relaunch onto this screen restores the session first; the sign-in is known only after it.
            pubkyRepo.awaitInitialization()
            // The load belongs to this sign-in: one that ends during it leaves nothing of its contact on screen.
            val signIn = pubkyRepo.currentSignIn()
            loadSignIn = signIn
            // Opens the wallet that holds the contacts when needed, as after a relaunch onto this screen.
            if (pubkyRepo.contacts.value.matchingContact() == null) pubkyRepo.loadContacts()

            val contact = pubkyRepo.contacts.value.matchingContact()
            if (contact != null) {
                applyResolvedContact(contact, signIn)
                return@launch
            }

            Logger.warn("Failed to find contact '$redactedPublicKey' after refresh", context = TAG)
            _uiState.update {
                it.copy(
                    isLoading = false,
                    isMissing = true,
                )
            }
        }
    }

    private fun observeContactUpdates() {
        // A sign-out or switch leaves nothing to save or delete here, so no dialog or sheet stays open for it.
        viewModelScope.launch {
            pubkyRepo.signIn.collect { current ->
                val signIn = contactSignIn ?: loadSignIn ?: return@collect
                if (current == signIn) return@collect
                _uiState.update {
                    it.copy(showDeleteDialog = false, showAddLinkSheet = false, showAddTagSheet = false)
                }
            }
        }
        viewModelScope.launch {
            pubkyRepo.contacts
                .map { contacts -> contacts.matchingContact() }
                .filterNotNull()
                .distinctUntilChanged()
                .collectLatest {
                    // Only for the sign-in the contact loaded under: a contact of one made since never shows here.
                    val signIn = contactSignIn ?: loadSignIn ?: return@collectLatest
                    val isStale = pubkyRepo.currentSignIn() != signIn
                    if (_uiState.value.isLoading || hasEdits || isStale) return@collectLatest
                    applyContact(it, signIn)
                }
        }
    }

    private suspend fun applyResolvedContact(contact: PubkyProfile, signIn: PubkySignIn?) {
        pubkyRepo.resolvePendingContactProfile(publicKey)
        // Signed out, as during a sign-out's teardown, the contacts still listed are the leaving identity's.
        if (signIn == null || pubkyRepo.currentSignIn() != signIn) {
            Logger.info("Dropped a contact load after the Pubky sign-in changed", context = TAG)
            _uiState.update { it.copy(isLoading = false, isMissing = true) }
            return
        }
        applyContact(pubkyRepo.contacts.value.matchingContact() ?: contact, signIn)
    }

    private fun applyContact(contact: PubkyProfile, signIn: PubkySignIn?) {
        contactSignIn = signIn
        _uiState.update {
            it.copy(
                name = contact.name,
                bio = contact.bio,
                imageUrl = contact.imageUrl,
                links = contact.links.map { link ->
                    ProfileEditLink(label = link.label, url = link.url)
                }.toImmutableList(),
                tags = contact.tags.toImmutableList(),
                isLoading = false,
                isMissing = false,
            )
        }
    }

    fun onNameChange(name: String) {
        hasEdits = true
        _uiState.update { it.copy(name = name) }
    }

    fun onBioChange(bio: String) {
        hasEdits = true
        _uiState.update { it.copy(bio = bio) }
    }

    fun addLink(label: String, url: String) {
        hasEdits = true
        _uiState.update {
            it.copy(
                links = (it.links + ProfileEditLink(label, url)).toImmutableList(),
                showAddLinkSheet = false,
            )
        }
    }

    fun updateLinkUrl(index: Int, url: String) {
        hasEdits = true
        _uiState.update {
            it.copy(
                links = it.links.mapIndexed { i, link ->
                    if (i == index) link.copy(url = url) else link
                }.toImmutableList(),
            )
        }
    }

    fun removeLink(index: Int) {
        hasEdits = true
        _uiState.update {
            it.copy(links = it.links.filterIndexed { i, _ -> i != index }.toImmutableList())
        }
    }

    fun addTag(tag: String) {
        hasEdits = true
        _uiState.update {
            it.copy(
                tags = (it.tags + tag).toImmutableList(),
                showAddTagSheet = false,
            )
        }
    }

    fun removeTag(index: Int) {
        hasEdits = true
        _uiState.update {
            it.copy(tags = it.tags.filterIndexed { i, _ -> i != index }.toImmutableList())
        }
    }

    fun showAddLinkSheet() {
        _uiState.update { it.copy(showAddLinkSheet = true) }
    }

    fun dismissAddLinkSheet() {
        _uiState.update { it.copy(showAddLinkSheet = false) }
    }

    fun showAddTagSheet() {
        _uiState.update { it.copy(showAddTagSheet = true) }
    }

    fun dismissAddTagSheet() {
        _uiState.update { it.copy(showAddTagSheet = false) }
    }

    fun showDeleteConfirmation() {
        if (_uiState.value.isBusy) return
        _uiState.update { it.copy(showDeleteDialog = true) }
    }

    fun dismissDeleteDialog() {
        _uiState.update { it.copy(showDeleteDialog = false) }
    }

    /** The save belongs to the Pubky sign-in it was made in, and stops quietly once that sign-in has ended. */
    fun save() {
        val state = _uiState.value
        if (state.isBusy) return
        val signIn = contactSignIn ?: return
        // Before the launch, so a second tap that runs first finds the save under way.
        _uiState.update { it.copy(isSaving = true) }
        viewModelScope.launch {
            pubkyRepo.updateContact(
                signIn = signIn,
                publicKey = publicKey,
                name = state.name,
                bio = state.bio,
                imageUrl = state.imageUrl,
                links = state.links.map { PubkyProfileLink(it.label, it.url) },
                tags = state.tags,
            ).onSuccess {
                ToastEventBus.send(
                    type = Toast.ToastType.SUCCESS,
                    title = context.getString(R.string.contacts__edit_contact_saved),
                    testTag = "ContactUpdatedToast",
                )
                _effects.emit(EditContactEffect.SaveSuccess)
            }.onFailure {
                // A sign-out, or a profile deletion under way, ends the save quietly, as a delete.
                if (it is PubkyContactError.Unconfirmed && pubkyRepo.isCurrent(signIn)) {
                    ToastEventBus.sendUnconfirmed(context)
                } else if (it != PubkyContactError.SignInChanged && pubkyRepo.isCurrent(signIn)) {
                    Logger.error("Failed to save contact '$redactedPublicKey'", it, context = TAG)
                    ToastEventBus.send(
                        type = Toast.ToastType.ERROR,
                        title = context.getString(R.string.contacts__edit_save_error),
                        description = if (it == PubkyContactError.NotSaved) {
                            context.getString(R.string.contacts__not_saved)
                        } else {
                            it.toastDescription(context)
                        },
                    )
                } else {
                    Logger.info("Dropped a contact edit after the Pubky sign-in ended", context = TAG)
                }
                _uiState.update { it.copy(isSaving = false) }
            }
        }
    }

    fun deleteContact() {
        if (_uiState.value.isBusy) return
        val signIn = contactSignIn ?: return
        // Before the launch, so a second tap that runs first finds the delete under way.
        _uiState.update { it.copy(showDeleteDialog = false, isDeleting = true) }
        viewModelScope.launch {
            pubkyRepo.removeContact(publicKey, signIn)
                .onSuccess {
                    ToastEventBus.send(
                        type = Toast.ToastType.SUCCESS,
                        title = context.getString(R.string.contacts__delete_success),
                        testTag = "ContactDeletedToast",
                    )
                    _effects.emit(EditContactEffect.DeleteSuccess)
                }
                .onFailure {
                    if (it == PubkyContactError.SignInChanged) {
                        Logger.info("Stopped deleting a contact after a sign-out", context = TAG)
                        _uiState.update { state -> state.copy(isDeleting = false) }
                        return@onFailure
                    }
                    val error = if (it is PubkyContactError.ActiveSubscription) {
                        R.string.contacts__delete_active_subscription
                    } else {
                        R.string.contacts__delete_error
                    }
                    when {
                        ToastEventBus.sendPaused(it, context) -> Unit
                        it is PubkyContactError.Unconfirmed -> ToastEventBus.sendUnconfirmed(context)
                        else -> ToastEventBus.send(type = Toast.ToastType.ERROR, title = context.getString(error))
                    }
                    Logger.error("Failed to delete contact '$redactedPublicKey'", it, context = TAG)
                    _uiState.update { it.copy(isDeleting = false) }
                }
        }
    }

    // Saved contacts carry the canonical key; a link or screen may pass another form of it.
    private fun List<PubkyProfile>.matchingContact(): PubkyProfile? =
        firstOrNull { PubkyPublicKeyFormat.matches(it.publicKey, publicKey) }
}

@Immutable
data class EditContactUiState(
    val publicKey: String = "",
    val name: String = "",
    val bio: String = "",
    val imageUrl: String? = null,
    val links: ImmutableList<ProfileEditLink> = persistentListOf(),
    val tags: ImmutableList<String> = persistentListOf(),
    val isLoading: Boolean = true,
    val isMissing: Boolean = false,
    val isSaving: Boolean = false,
    val isDeleting: Boolean = false,
    val showDeleteDialog: Boolean = false,
    val showAddLinkSheet: Boolean = false,
    val showAddTagSheet: Boolean = false,
) {
    val isBusy: Boolean get() = isSaving || isDeleting
}

sealed interface EditContactEffect {
    data object SaveSuccess : EditContactEffect
    data object DeleteSuccess : EditContactEffect
}
