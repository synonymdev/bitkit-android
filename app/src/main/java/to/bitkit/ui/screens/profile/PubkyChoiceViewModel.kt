package to.bitkit.ui.screens.profile

import android.content.Context
import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import to.bitkit.R
import to.bitkit.models.PubkyProfile
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.models.Toast
import to.bitkit.repositories.PubkyContactError
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PubkySignIn
import to.bitkit.repositories.RingSignInRepo
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.ui.utils.toastDescription
import to.bitkit.utils.Logger
import javax.inject.Inject

private const val TAG = "PubkyChoiceViewModel"

@HiltViewModel
class PubkyChoiceViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val pubkyRepo: PubkyRepo,
    private val ringSignInRepo: RingSignInRepo,
) : ViewModel() {
    private val _uiState = MutableStateFlow(PubkyChoiceUiState())
    val uiState = _uiState.asStateFlow()

    private val _effects = MutableSharedFlow<PubkyChoiceEffect>(extraBufferCapacity = 1)
    val effects = _effects.asSharedFlow()

    // The sign-in an adoption here routes by its own effect, so it does not also redirect to the profile.
    private var handledSignIn: PubkySignIn? = null

    init {
        loadIdentities()
        viewModelScope.launch {
            ringSignInRepo.isWaitingForRing.collect { isWaiting ->
                _uiState.update { it.copy(isWaitingForRing = isWaiting) }
            }
        }
        viewModelScope.launch {
            combine(pubkyRepo.signIn, _uiState.map { it.adoptingPubky }.distinctUntilChanged()) { signIn, adopting ->
                signIn.takeIf { adopting == null }
            }.distinctUntilChanged().collect {
                _uiState.update { state -> state.copy(navigateToProfile = it != null && it != handledSignIn) }
            }
        }
    }

    fun onIdentityClick(pubky: String) {
        if (_uiState.value.isWaitingFor(pubky)) return openRing(pubky)
        if (_uiState.value.adoptingPubky != null) return
        _uiState.update { it.copy(adoptingPubky = pubky) }
        viewModelScope.launch {
            ringSignInRepo.signIn(pubky, isShown = { _effects.subscriptionCount.value > 0 }) { rowProfile(pubky) }
                .onSuccess { hasProfile ->
                    if (hasProfile == null) {
                        // Cancelled in Ring: nothing has changed, and the user can choose again.
                        _uiState.update { it.copy(adoptingPubky = null) }
                        return@onSuccess
                    }
                    if (hasProfile) {
                        val failure = pubkyRepo.prepareImport().exceptionOrNull()
                        // The sign-in moved on: nothing of it is left to report or show.
                        if (failure == PubkyContactError.SignInChanged) {
                            Logger.info("Dropped a contact import after the Pubky sign-in ended", context = TAG)
                            // A replacement sign-in already in goes to the profile once the adoption ends.
                            _uiState.update { it.copy(adoptingPubky = null) }
                            return@onSuccess
                        }
                        if (failure != null) {
                            Logger.error("Failed to prepare contact import", failure, context = TAG)
                            ToastEventBus.send(
                                type = Toast.ToastType.ERROR,
                                title = context.getString(R.string.common__error),
                                description = failure.toastDescription(context),
                            )
                        }
                    }
                    val adopted = pubkyRepo.currentSignIn()
                        ?.takeIf { PubkyPublicKeyFormat.matches(it.publicKey, pubky) }
                    if (adopted == null) {
                        // The adopted sign-in ended or was replaced: the sign-in now current decides where to go.
                        _uiState.update { it.copy(adoptingPubky = null) }
                        return@onSuccess
                    }
                    if (_effects.subscriptionCount.value == 0) {
                        // The user went on to another screen, over which nothing opens. Once back, the profile does.
                        pubkyRepo.clearPendingImport()
                        _uiState.update { it.copy(adoptingPubky = null) }
                        return@onSuccess
                    }
                    handledSignIn = adopted
                    _uiState.update { it.copy(adoptingPubky = null) }
                    val effect = when {
                        !hasProfile -> PubkyChoiceEffect.NavigateToCreateProfile
                        pubkyRepo.pendingImportContacts.value.isEmpty() -> PubkyChoiceEffect.NavigateToPayContacts
                        else -> PubkyChoiceEffect.NavigateToContactImportOverview
                    }
                    _effects.emit(effect)
                }
                .onFailure {
                    Logger.error("Failed to adopt ring identity", it, context = TAG)
                    _uiState.update { state -> state.copy(adoptingPubky = null) }
                    showAuthError(it)
                }
        }
    }

    private fun openRing(pubky: String) {
        viewModelScope.launch {
            ringSignInRepo.reopenRing(pubky).onFailure {
                Logger.error("Failed to open Ring again", it, context = TAG)
                showAuthError(it)
            }
        }
    }

    private suspend fun showAuthError(error: Throwable) = ToastEventBus.send(
        type = Toast.ToastType.ERROR,
        title = context.getString(R.string.profile__auth_error_title),
        description = error.toastDescription(context),
        waitsForUnlock = true,
    )

    fun clearProfileNavigation() {
        _uiState.update { it.copy(navigateToProfile = false) }
    }

    private fun loadIdentities() {
        viewModelScope.launch {
            val pubkys = pubkyRepo.ringIdentities().getOrElse {
                Logger.warn("Failed to list ring identities", it, context = TAG)
                persistentListOf()
            }
            val identities = pubkys.map { RingIdentity(pubky = it, isLookingUp = true) }.toImmutableList()
            _uiState.update { it.copy(isLoading = false, identities = identities) }
            pubkys.forEach { launch { lookUpProfile(it) } }
        }
    }

    private fun rowProfile(pubky: String): PubkyProfile? =
        _uiState.value.identities.firstOrNull { it.pubky == pubky }?.profile

    private suspend fun lookUpProfile(pubky: String) {
        var profile: PubkyProfile? = null
        try {
            profile = pubkyRepo.fetchDisplayProfile(pubky)
                .getOrNull()
                ?.takeIf { PubkyPublicKeyFormat.matches(it.publicKey, pubky) }
                ?.takeIf { currentCoroutineContext().isActive }
        } finally {
            _uiState.update { state ->
                val identities = state.identities.map {
                    if (it.pubky == pubky) it.copy(profile = profile ?: it.profile, isLookingUp = false) else it
                }
                state.copy(identities = identities.toImmutableList())
            }
        }
    }
}

@Stable
data class PubkyChoiceUiState(
    val isLoading: Boolean = true,
    val identities: ImmutableList<RingIdentity> = persistentListOf(),
    val adoptingPubky: String? = null,
    val isWaitingForRing: Boolean = false,
    val navigateToProfile: Boolean = false,
) {
    /** Whether Pubky Ring was opened to approve [pubky], so a click on it opens Ring again. */
    fun isWaitingFor(pubky: String): Boolean = isWaitingForRing && adoptingPubky == pubky
}

@Stable
data class RingIdentity(
    val pubky: String,
    val profile: PubkyProfile? = null,
    val isLookingUp: Boolean = false,
) {
    val caption: String get() = PubkyPublicKeyFormat.display(pubky).uppercase()
    val name: String get() = profile?.name?.takeIf { it.isNotBlank() } ?: PubkyPublicKeyFormat.display(pubky)
    val imageUrl: String? get() = profile?.imageUrl
}

sealed interface PubkyChoiceEffect {
    data object NavigateToCreateProfile : PubkyChoiceEffect
    data object NavigateToContactImportOverview : PubkyChoiceEffect
    data object NavigateToPayContacts : PubkyChoiceEffect
}
