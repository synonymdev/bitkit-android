package to.bitkit.ui.screens.contacts

import android.content.Context
import androidx.compose.runtime.Stable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.R
import to.bitkit.flags.PaykitFeatureFlags
import to.bitkit.models.PubkyProfile
import to.bitkit.models.Toast
import to.bitkit.repositories.PubkyContactError
import to.bitkit.repositories.PubkyRepo
import to.bitkit.services.paykit.PaykitContactPayment
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.ui.utils.sendPaused
import to.bitkit.ui.utils.sendUnconfirmed
import to.bitkit.ui.utils.toastDescription
import to.bitkit.utils.Logger
import javax.inject.Inject

@HiltViewModel
class AddContactViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val pubkyRepo: PubkyRepo,
    private val requests: PaykitWalletRequests,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {

    companion object {
        private const val TAG = "AddContactViewModel"
    }

    private val publicKey: String = checkNotNull(
        savedStateHandle["publicKey"],
    ) { "publicKey not found in SavedStateHandle" }

    private val _uiState = MutableStateFlow(AddContactUiState(publicKeyInput = publicKey))
    val uiState: StateFlow<AddContactUiState> = _uiState.asStateFlow()

    private val _effects = MutableSharedFlow<AddContactEffect>(extraBufferCapacity = 1)
    val effects = _effects.asSharedFlow()

    private var profileJob: Job? = null

    init {
        fetchProfile(publicKey)
    }

    fun fetchProfile(publicKey: String) {
        profileJob?.cancel()
        profileJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isLoading = true,
                    fetchedProfile = null,
                    hasPayableEndpoint = false,
                    error = null,
                    publicKeyInput = publicKey,
                )
            }
            // A relaunch onto this screen checks the key against the identity and contacts only once the identity is
            // restored and its wallet's contacts are read, so a saved contact is never offered to add again.
            pubkyRepo.awaitContactsRead()
            pubkyRepo.fetchContactProfile(publicKey)
                .onSuccess { profile ->
                    currentCoroutineContext().ensureActive()
                    _uiState.update {
                        it.copy(
                            fetchedProfile = profile,
                            isLoading = false,
                        )
                    }
                    val canPay = PaykitFeatureFlags.arePaymentsAvailable && PaykitFeatureFlags.canPayWithoutRequest
                    if (canPay) loadPayableEndpoint(profile.publicKey)
                }
                .onFailure { error ->
                    currentCoroutineContext().ensureActive()
                    _uiState.update { state ->
                        state.copy(
                            isLoading = false,
                            error = when (error) {
                                PubkyContactError.AlreadyExists ->
                                    context.getString(R.string.contacts__add_error_existing)
                                PubkyContactError.CannotAddSelf ->
                                    context.getString(R.string.contacts__add_error_self)
                                PubkyContactError.InvalidFormat ->
                                    context.getString(R.string.contacts__add_error_invalid_key)
                                else ->
                                    context.getString(R.string.contacts__add_error_fetch)
                            },
                        )
                    }
                }
        }
    }

    private suspend fun loadPayableEndpoint(publicKey: String) {
        val hasEndpoint = PaykitContactPayment.hasPublicDestinations(requests, publicKey)
        currentCoroutineContext().ensureActive()
        _uiState.update { it.copy(hasPayableEndpoint = hasEndpoint) }
    }

    fun saveContact() {
        if (_uiState.value.isLoading) return
        val profile = _uiState.value.fetchedProfile ?: return
        // A key opened while signed out fails to save with an error; only a sign-out mid-save ends quietly.
        val wasSignedIn = pubkyRepo.currentSignIn() != null
        _uiState.update { it.copy(isLoading = true) }
        viewModelScope.launch {
            pubkyRepo.addContact(profile.publicKey, profile)
                .onSuccess {
                    _effects.emit(AddContactEffect.ContactSaved(profile.publicKey))
                }
                .onFailure {
                    _uiState.update { state -> state.copy(isLoading = false) }
                    if (it == PubkyContactError.SignInChanged && wasSignedIn) {
                        Logger.info("Stopped saving a contact after a sign-out", context = TAG)
                        return@onFailure
                    }
                    Logger.error("Failed to save contact", it, context = TAG)
                    if (ToastEventBus.sendPaused(it, context)) return@onFailure
                    if (it is PubkyContactError.Unconfirmed) return@onFailure ToastEventBus.sendUnconfirmed(context)
                    ToastEventBus.send(
                        type = Toast.ToastType.ERROR,
                        title = context.getString(R.string.contacts__edit_save_error),
                        // The sign-in error's message is internal; its localized title says enough.
                        description = if (it == PubkyContactError.SignInChanged) null else it.toastDescription(context),
                    )
                }
        }
    }
}

@Stable
data class AddContactUiState(
    val publicKeyInput: String = "",
    val fetchedProfile: PubkyProfile? = null,
    val isLoading: Boolean = false,
    val error: String? = null,
    /** The contact publishes a public endpoint this wallet can pay, so it can be paid before it's saved. */
    val hasPayableEndpoint: Boolean = false,
)

sealed interface AddContactEffect {
    data class ContactSaved(val publicKey: String) : AddContactEffect
}
