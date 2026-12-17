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
import to.bitkit.R
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.setClipboardText
import to.bitkit.models.PubkyProfile
import to.bitkit.models.PubkyProfileLink
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.models.Toast
import to.bitkit.repositories.PubkyContactError
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PubkySignIn
import to.bitkit.services.paykit.PaykitBitcoin
import to.bitkit.services.paykit.PaykitMethodAttempt
import to.bitkit.services.paykit.PaykitPaymentPlan
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.utils.Logger
import javax.inject.Inject

@HiltViewModel
class ContactDetailViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val pubkyRepo: PubkyRepo,
    private val requests: PaykitWalletRequests,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {

    companion object {
        private const val TAG = "ContactDetailViewModel"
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

    init {
        loadContact()
        observeContactUpdates()
    }

    fun loadContact() {
        contactLoad?.cancel()
        contactLoad = viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true) }
            // A saved contact is read from the wallet, which a relaunch onto this screen may not have opened yet.
            if (pubkyRepo.contacts.value.matchingContact() == null) pubkyRepo.loadContacts()
            val cached = pubkyRepo.contacts.value.matchingContact()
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
                    val saved = pubkyRepo.contacts.value.matchingContact()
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

    fun showAddTagSheet() {
        _uiState.update { it.copy(showAddTagSheet = true) }
    }

    fun dismissAddTagSheet() {
        _uiState.update { it.copy(showAddTagSheet = false) }
    }

    fun showDeleteConfirmation() {
        _uiState.update { it.copy(showDeleteDialog = true) }
    }

    fun showRequestOrPaySheet() = _uiState.update { it.copy(showRequestOrPaySheet = true) }

    fun dismissRequestOrPaySheet() = _uiState.update { it.copy(showRequestOrPaySheet = false, isPayLoading = false) }

    /** Pays the contact without a request; the rc1 host has no such call yet, so this shows why. */
    fun payWithoutRequest() {
        if (_uiState.value.isPayLoading) return
        _uiState.update { it.copy(isPayLoading = true) }
        viewModelScope.launch {
            runSuspendCatching {
                requests.payWithoutRequest(
                    payee = publicKey,
                    amount = PaykitBitcoin.amount(0uL),
                    plan = PaykitPaymentPlan(rail = PaykitMethodAttempt.Rail.LIGHTNING),
                )
            }.onFailure {
                Logger.warn("Failed to pay '$redactedPublicKey' without a request", it, context = TAG)
                ToastEventBus.send(it)
            }
            dismissRequestOrPaySheet()
        }
    }

    fun dismissDeleteConfirmation() {
        _uiState.update { it.copy(showDeleteDialog = false) }
    }

    fun deleteContact() {
        if (_uiState.value.isLoading) return
        _uiState.update { it.copy(showDeleteDialog = false, isLoading = true) }
        viewModelScope.launch {
            pubkyRepo.removeContact(publicKey)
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
                    ToastEventBus.send(
                        type = Toast.ToastType.ERROR,
                        title = context.getString(R.string.contacts__delete_error),
                    )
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
        val signIn = pubkyRepo.currentSignIn() ?: return
        viewModelScope.launch {
            tagPersistenceMutex.withLock {
                contactLoad?.join()
                if (!isTagChangeCurrent(signIn)) return@withLock
                pubkyRepo.resolvePendingContactProfile(publicKey)
                if (!isTagChangeCurrent(signIn)) return@withLock
                val state = _uiState.value
                // Only a saved contact keeps tags: one deleted meanwhile, or never saved, gets no override written.
                val profile = pubkyRepo.contacts.value.matchingContact() ?: run {
                    onContactNotSaved()
                    return@withLock
                }
                val tags = transform(state.tags)
                if (tags == state.tags) {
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
                    if (!isTagChangeCurrent(signIn)) return@onFailure
                    if (it == PubkyContactError.NotSaved) return@onFailure onContactNotSaved()
                    Logger.error("Failed to update tags for contact '$redactedPublicKey'", it, context = TAG)
                    ToastEventBus.send(
                        type = Toast.ToastType.ERROR,
                        title = context.getString(R.string.contacts__edit_save_error),
                        description = it.message,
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
    val showRequestOrPaySheet: Boolean = false,
    val isPayLoading: Boolean = false,
)

sealed interface ContactDetailEffect {
    data object ContactDeleted : ContactDetailEffect
}
