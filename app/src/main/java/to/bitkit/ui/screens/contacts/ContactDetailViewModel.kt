package to.bitkit.ui.screens.contacts

import android.content.Context
import androidx.compose.runtime.Stable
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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.R
import to.bitkit.ext.setClipboardText
import to.bitkit.models.PubkyProfile
import to.bitkit.models.PubkyProfileLink
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.models.Toast
import to.bitkit.repositories.PaykitRequestTargetsRepo
import to.bitkit.repositories.PubkyContactError
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PubkySignIn
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.ui.utils.sendPaused
import to.bitkit.ui.utils.sendUnconfirmed
import to.bitkit.ui.utils.toastDescription
import to.bitkit.utils.Logger
import javax.inject.Inject
import kotlin.time.Duration.Companion.seconds

@HiltViewModel
class ContactDetailViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val pubkyRepo: PubkyRepo,
    private val requestTargetsRepo: PaykitRequestTargetsRepo,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {

    companion object {
        private const val TAG = "ContactDetailViewModel"

        /** How long a Pay tap waits for the payment request check before it offers both anyway. */
        private val REQUEST_CHECK_WAIT = 2.seconds
    }

    private val publicKey: String = checkNotNull(
        savedStateHandle["publicKey"],
    ) { "publicKey not found in SavedStateHandle" }

    private val redactedPublicKey = PubkyPublicKeyFormat.redacted(publicKey)
    private val tagPersistenceMutex = Mutex()

    private val _uiState = MutableStateFlow(ContactDetailUiState())
    val uiState: StateFlow<ContactDetailUiState> = _uiState.asStateFlow()

    private val _effects = MutableSharedFlow<ContactDetailEffect>(extraBufferCapacity = 1)
    val effects = _effects.asSharedFlow()

    private var contactLoad: Job? = null
    private var payJob: Job? = null

    // The sign-in the contact loaded under: a delete or tag change belongs to it, never to one made since.
    private var loadedSignIn: PubkySignIn? = null

    init {
        loadContact()
        observeContactUpdates()
        viewModelScope.launch {
            pubkyRepo.isRingWalletPending().collect { isPending ->
                _uiState.update { it.copy(isWalletReady = !isPending) }
                if (isPending) dismissRequestOrPaySheet()
            }
        }
    }

    fun loadContact() {
        contactLoad?.cancel()
        loadedSignIn = null
        contactLoad = viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true) }
            // A relaunch onto this screen restores the session first; the sign-in is known only after it.
            pubkyRepo.awaitInitialization()
            val signIn = pubkyRepo.currentSignIn()
            // A saved contact is read from the wallet, which a relaunch onto this screen may not have opened yet.
            if (pubkyRepo.contacts.value.matchingContact() == null) pubkyRepo.loadContacts()
            // Only a sign-in that lasted through the load owns what it loaded; one made since never deletes or tags.
            loadedSignIn = signIn?.takeIf { pubkyRepo.currentSignIn() == it }
            val cached = savedContact(signIn)
            if (cached != null) {
                _uiState.update {
                    it.copy(
                        profile = cached,
                        tags = cached.tags.toImmutableList(),
                        isLoading = false,
                    )
                }
                pubkyRepo.resolvePendingContactProfile(publicKey)
                return@launch
            }
            pubkyRepo.fetchContactProfile(publicKey)
                .onSuccess { profile ->
                    // The saved contact may have arrived meanwhile; it and its tags win over this lookup.
                    val saved = savedContact(signIn)
                    _uiState.update {
                        it.copy(
                            profile = saved ?: profile,
                            tags = (saved ?: profile).tags.toImmutableList(),
                            isLoading = false,
                        )
                    }
                }
                .onFailure {
                    _uiState.update {
                        it.copy(
                            profile = it.profile ?: PubkyProfile.placeholder(publicKey),
                            isLoading = false,
                        )
                    }
                }
        }
    }

    private fun savedContact(signIn: PubkySignIn?): PubkyProfile? =
        // Only while the load's sign-in lasts: the contacts of one made since are another identity's.
        // Signed out, as during a sign-out's teardown, the contacts still listed are the leaving identity's.
        pubkyRepo.contacts.value.matchingContact().takeIf { signIn != null && pubkyRepo.currentSignIn() == signIn }

    private fun observeContactUpdates() {
        // The contacts may not change on a sign-out or switch, as when none were listed, so the sign-in closes too.
        viewModelScope.launch {
            pubkyRepo.signIn.collect { current ->
                val signIn = loadedSignIn ?: return@collect
                if (current != signIn) _uiState.update { it.copy(showDeleteDialog = false, showAddTagSheet = false) }
            }
        }
        viewModelScope.launch {
            pubkyRepo.contacts.collect { contacts ->
                val signIn = loadedSignIn ?: return@collect
                // A sign-out or switch clears the contacts: nothing of the next identity shows here, and nothing
                // waits on a delete or tag change that can no longer save.
                if (pubkyRepo.currentSignIn() != signIn) {
                    _uiState.update { it.copy(showDeleteDialog = false, showAddTagSheet = false) }
                    return@collect
                }
                val updated = contacts.matchingContact() ?: return@collect
                _uiState.update {
                    it.copy(
                        profile = updated,
                        tags = updated.tags.toImmutableList(),
                    )
                }
            }
        }
    }

    fun copyPublicKey() {
        context.setClipboardText(publicKey, context.getString(R.string.profile__public_key))
        viewModelScope.launch {
            ToastEventBus.send(
                type = Toast.ToastType.SUCCESS,
                title = context.getString(R.string.common__copied),
            )
        }
    }

    /** Asks whether to request or pay, or pays right away when the contact can't get a request. */
    fun onClickPay() {
        if (payJob?.isActive == true || !_uiState.value.isWalletReady) return
        payJob = viewModelScope.launch {
            _uiState.update { it.copy(isPayLoading = true) }
            // Sending is what decides, so one that can't be checked in time is offered a request too.
            val canRequest = withTimeoutOrNull(REQUEST_CHECK_WAIT) { requestTargetsRepo.canRequest(publicKey) } ?: true
            _uiState.update { it.copy(isPayLoading = false, showRequestOrPaySheet = canRequest) }
            if (!canRequest) _effects.emit(ContactDetailEffect.OpenPayment(publicKey))
        }
    }

    fun dismissRequestOrPaySheet() {
        payJob?.cancel()
        _uiState.update { it.copy(isPayLoading = false, showRequestOrPaySheet = false) }
    }

    fun showAddTagSheet() {
        _uiState.update { it.copy(showAddTagSheet = true) }
    }

    fun dismissAddTagSheet() {
        _uiState.update { it.copy(showAddTagSheet = false) }
    }

    fun showDeleteConfirmation() {
        _uiState.update { it.copy(showDeleteDialog = true) }
    }

    fun dismissDeleteConfirmation() {
        _uiState.update { it.copy(showDeleteDialog = false) }
    }

    fun deleteContact() {
        if (_uiState.value.isLoading) return
        val signIn = loadedSignIn ?: return dismissDeleteConfirmation()
        _uiState.update { it.copy(showDeleteDialog = false, isLoading = true) }
        viewModelScope.launch {
            pubkyRepo.removeContact(publicKey, signIn)
                .onSuccess {
                    ToastEventBus.send(
                        type = Toast.ToastType.SUCCESS,
                        title = context.getString(R.string.contacts__delete_success),
                        testTag = "ContactDeletedToast",
                    )
                    _effects.emit(ContactDetailEffect.ContactDeleted)
                }
                .onFailure {
                    if (it == PubkyContactError.SignInChanged) {
                        Logger.info("Stopped deleting a contact after a sign-out", context = TAG)
                        _uiState.update { state -> state.copy(isLoading = false) }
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
                    _uiState.update { state -> state.copy(isLoading = false) }
                }
        }
    }

    fun addTag(tag: String) {
        updateTags(
            transform = { (it + tag).distinct().toImmutableList() },
            onSuccess = { _uiState.update { it.copy(showAddTagSheet = false) } },
        )
    }

    fun removeTag(tag: String) {
        updateTags(transform = { tags -> tags.filterNot { it == tag }.toImmutableList() })
    }

    private fun updateTags(
        transform: (ImmutableList<String>) -> ImmutableList<String>,
        onSuccess: () -> Unit = {},
    ) {
        val signIn = loadedSignIn ?: return dismissAddTagSheet()
        viewModelScope.launch {
            tagPersistenceMutex.withLock {
                contactLoad?.join()
                if (!isTagChangeCurrent(signIn)) return@withLock
                pubkyRepo.resolvePendingContactProfile(publicKey)
                if (!isTagChangeCurrent(signIn)) return@withLock
                // Only a saved contact keeps tags: one deleted meanwhile, or never saved, gets no override written.
                val profile = pubkyRepo.contacts.value.matchingContact() ?: run {
                    onContactNotSaved()
                    return@withLock
                }
                // From the saved tags, not the screen's, which may not show a change saved since.
                val tags = transform(profile.tags.toImmutableList())
                if (tags == profile.tags) {
                    onSuccess()
                    return@withLock
                }
                pubkyRepo.updateContact(
                    signIn = signIn,
                    publicKey = publicKey,
                    name = profile.name,
                    bio = profile.bio,
                    imageUrl = profile.imageUrl,
                    links = profile.links.map { PubkyProfileLink(it.label, it.url) },
                    tags = tags,
                ).onSuccess {
                    _uiState.update {
                        it.copy(
                            profile = it.profile?.copy(tags = tags),
                            tags = tags,
                        )
                    }
                    onSuccess()
                }.onFailure {
                    // A sign-out, or a profile deletion under way, ends the change quietly, as a delete.
                    if (it == PubkyContactError.SignInChanged || !isTagChangeCurrent(signIn)) return@onFailure
                    if (it == PubkyContactError.NotSaved) return@onFailure onContactNotSaved()
                    if (it is PubkyContactError.Unconfirmed) {
                        dismissAddTagSheet()
                        return@onFailure ToastEventBus.sendUnconfirmed(context)
                    }
                    Logger.error("Failed to update tags for contact '$redactedPublicKey'", it, context = TAG)
                    ToastEventBus.send(
                        type = Toast.ToastType.ERROR,
                        title = context.getString(R.string.contacts__edit_save_error),
                        description = it.toastDescription(context),
                    )
                }
            }
        }
    }

    private suspend fun onContactNotSaved() {
        Logger.info("Dropped a tag change for '$redactedPublicKey', no longer a saved contact", context = TAG)
        _uiState.update { it.copy(showAddTagSheet = false) }
        ToastEventBus.send(
            type = Toast.ToastType.ERROR,
            title = context.getString(R.string.contacts__edit_save_error),
            description = context.getString(R.string.contacts__not_saved),
        )
    }

    private fun isTagChangeCurrent(signIn: PubkySignIn): Boolean {
        val isCurrent = pubkyRepo.isCurrent(signIn)
        if (!isCurrent) {
            Logger.info("Dropped a tag change for '$redactedPublicKey' after the Pubky sign-in ended", context = TAG)
        }
        return isCurrent
    }

    // Saved contacts carry the canonical key; a link or screen may pass another form of it.
    private fun List<PubkyProfile>.matchingContact(): PubkyProfile? =
        firstOrNull { PubkyPublicKeyFormat.matches(it.publicKey, publicKey) }
}

@Stable
data class ContactDetailUiState(
    val profile: PubkyProfile? = null,
    val tags: ImmutableList<String> = persistentListOf(),
    val isLoading: Boolean = false,
    val showAddTagSheet: Boolean = false,
    val showDeleteDialog: Boolean = false,
    val isPayLoading: Boolean = false,
    val showRequestOrPaySheet: Boolean = false,
    /** A Ring identity can neither pay nor request until its wallet first opened. */
    val isWalletReady: Boolean = true,
)

sealed interface ContactDetailEffect {
    data object ContactDeleted : ContactDetailEffect
    data class OpenPayment(val publicKey: String) : ContactDetailEffect
}
