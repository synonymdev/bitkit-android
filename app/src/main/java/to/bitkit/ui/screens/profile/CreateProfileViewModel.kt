package to.bitkit.ui.screens.profile

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.Stable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.R
import to.bitkit.models.PROFILE_NAME_MAX_LENGTH
import to.bitkit.models.PubkyProfileLink
import to.bitkit.models.Toast
import to.bitkit.models.takeCodePoints
import to.bitkit.repositories.PubkyContactError
import to.bitkit.repositories.PubkyProfileChangedError
import to.bitkit.repositories.PubkyProfileTagsNotSavedError
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PublicPaykitRepo
import to.bitkit.ui.components.ProfileEditLink
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.ui.utils.toastDescription
import to.bitkit.utils.Logger
import javax.inject.Inject
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

@HiltViewModel
class CreateProfileViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val pubkyRepo: PubkyRepo,
    private val publicPaykitRepo: PublicPaykitRepo,
    private val clock: Clock,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {
    companion object {
        private const val TAG = "CreateProfileViewModel"
        private const val OPENED_FOR_KEY = "openedFor"

        /** Renews the look at a new pubky's record a little before the sign-up stops taking it, after a minute. */
        val LOOK_RENEW_AFTER = 50.seconds
    }

    // When the look that found no record answered, until the answer is renewed once.
    private var foundNoRecordAt: Instant? = null

    // Once the profile is created or the page is left, no answer of a look is kept: a sign-up link could still use it.
    private var isDone = false

    // The pubky that was signed in when the page opened, or null for the wallet's own one when none was. The page looks
    // up and creates a profile for no other one, also once Android restored it.
    private val openedFor: String? = if (OPENED_FOR_KEY in savedStateHandle) {
        savedStateHandle[OPENED_FOR_KEY]
    } else {
        pubkyRepo.publicKey.value.also { savedStateHandle[OPENED_FOR_KEY] = it }
    }

    private val _uiState = MutableStateFlow(CreateProfileUiState())
    val uiState = _uiState.asStateFlow()

    private val _effects = MutableSharedFlow<CreateProfileEffect>(extraBufferCapacity = 1)
    val effects = _effects.asSharedFlow()

    init {
        deriveAndCheckRemote()
    }

    private fun deriveAndCheckRemote() {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true) }
            openedFor?.let { publicKey ->
                _uiState.update { it.copy(derivedPublicKey = publicKey) }
                checkForExistingProfile(publicKey, isSignedUp = true)
                return@launch
            }
            pubkyRepo.deriveKeys()
                .onSuccess { (publicKey, _) ->
                    _uiState.update { it.copy(derivedPublicKey = publicKey) }
                    checkForExistingProfile(publicKey, isSignedUp = pubkyRepo.hasStoredSecretKey())
                }
                .onFailure {
                    Logger.error("Failed to derive keys", it, context = TAG)
                    _uiState.update { it.copy(isLoading = false) }
                    ToastEventBus.send(
                        type = Toast.ToastType.ERROR,
                        title = context.getString(R.string.profile__auth_error_title),
                        description = it.toastDescription(context),
                    )
                }
        }
    }

    private suspend fun checkForExistingProfile(publicKey: String, isSignedUp: Boolean) {
        // After a read that failed, a look could miss the record found before, so only a read ends the hold.
        var holdsOnFailure = isSignedUp || _uiState.value.remoteLookupFailed
        if (!holdsOnFailure) {
            val hasNoRecord = lookForNoRecord(publicKey)
            // A new pubky without a record has no profile to read.
            if (hasNoRecord == true) {
                _uiState.update { it.copy(isLoading = false, remoteLookupFailed = false) }
                return
            }
            // A found record means the pubky has signed up.
            holdsOnFailure = hasNoRecord == false
        }
        pubkyRepo.fetchRemoteProfile(publicKey)
            .onSuccess { profile ->
                if (profile != null) {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            remoteLookupFailed = false,
                            isRestoring = true,
                            name = profile.name,
                            bio = profile.bio,
                            links = profile.links.map { link ->
                                ProfileEditLink(label = link.label, url = link.url)
                            }.toImmutableList(),
                            tags = profile.tags.toImmutableList(),
                        )
                    }
                } else {
                    _uiState.update { it.copy(isLoading = false, remoteLookupFailed = false) }
                }
            }
            .onFailure { error ->
                if (!holdsOnFailure) {
                    Logger.debug("No existing remote profile found for '$publicKey'", context = TAG)
                    _uiState.update { it.copy(isLoading = false) }
                    return@onFailure
                }
                Logger.warn("Failed to look up the existing profile for '$publicKey'", error, context = TAG)
                _uiState.update { it.copy(isLoading = false, remoteLookupFailed = true) }
                ToastEventBus.send(
                    type = Toast.ToastType.ERROR,
                    title = context.getString(R.string.common__error),
                    description = error.toastDescription(context),
                )
            }
    }

    private suspend fun lookForNoRecord(publicKey: String): Boolean? {
        foundNoRecordAt = null
        val hasNone = lookAhead(publicKey).getOrNull()
        if (hasNone == true) {
            // No profile is read, so none of an earlier visit is left to save against. A renewal keeps it.
            pubkyRepo.forgetRestoreBase()
            // The minute the sign-up takes the answer for begins with the answer.
            foundNoRecordAt = clock.now()
        }
        return hasNone
    }

    private suspend fun lookAhead(publicKey: String): Result<Boolean> = try {
        pubkyRepo.prepareSignUp(publicKey)
    } finally {
        if (isDone) pubkyRepo.discardPreparedSignUp()
    }

    /** Looks once more when the answer got old while the user still types. */
    private fun renewSignUpLook() {
        val foundAt = foundNoRecordAt ?: return
        val state = _uiState.value
        val publicKey = state.derivedPublicKey ?: return
        // The wall clock counts time asleep. It can be set back, and the sign-up takes no answer of the future.
        val age = clock.now() - foundAt
        if (state.isSaving || age in Duration.ZERO..<LOOK_RENEW_AFTER) return
        foundNoRecordAt = null
        viewModelScope.launch { lookAhead(publicKey) }
    }

    override fun onCleared() = discardLook()

    private fun discardLook() {
        isDone = true
        pubkyRepo.discardPreparedSignUp()
    }

    fun onAvatarSelected(uri: Uri) {
        viewModelScope.launch {
            runCatching {
                context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            }.onSuccess { bytes ->
                if (bytes != null) {
                    _uiState.update { it.copy(avatarUri = uri, avatarBytes = bytes) }
                }
            }.onFailure {
                Logger.error("Failed to read avatar image", it, context = TAG)
                ToastEventBus.send(
                    type = Toast.ToastType.ERROR,
                    title = context.getString(R.string.profile__avatar_read_error),
                )
            }
        }
    }

    fun onNameChange(name: String) {
        _uiState.update { it.copy(name = name.takeCodePoints(PROFILE_NAME_MAX_LENGTH)) }
        renewSignUpLook()
    }

    fun onBioChange(bio: String) {
        _uiState.update { it.copy(bio = bio) }
    }

    fun addLink(label: String, url: String) {
        _uiState.update {
            it.copy(
                links = (it.links + ProfileEditLink(label = label, url = url)).toImmutableList(),
                showAddLinkSheet = false,
            )
        }
    }

    fun removeLink(index: Int) {
        _uiState.update {
            it.copy(links = it.links.filterIndexed { i, _ -> i != index }.toImmutableList())
        }
    }

    fun addTag(tag: String) {
        _uiState.update {
            it.copy(
                tags = (it.tags + tag).toImmutableList(),
                showAddTagSheet = false,
            )
        }
    }

    fun removeTag(index: Int) {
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

    fun save() {
        if (_uiState.value.remoteLookupFailed) {
            deriveAndCheckRemote()
            return
        }
        if (_uiState.value.isSaving) return
        // Set before the launch and kept until the outcome is out, so a second tap can't create or navigate again.
        _uiState.update { it.copy(isSaving = true) }
        viewModelScope.launch {
            try {
                createProfile()
            } finally {
                _uiState.update { it.copy(isSaving = false) }
            }
        }
    }

    private suspend fun createProfile() {
        val state = _uiState.value
        pubkyRepo.createIdentity(
            name = state.name,
            bio = state.bio,
            links = state.links.map { PubkyProfileLink(label = it.label, url = it.url) },
            tags = state.tags,
            avatarBytes = state.avatarBytes,
            onlyFor = openedFor,
        ).onSuccess {
            completeCreate()
        }.onFailure {
            if (it is PubkyProfileTagsNotSavedError) {
                ToastEventBus.send(
                    type = Toast.ToastType.ERROR,
                    title = context.getString(R.string.profile__edit_tags_error),
                )
                completeCreate()
                return@onFailure
            }
            if (it == PubkyContactError.SignInChanged) {
                Logger.info("Stopped creating the profile after the Pubky sign-in ended", context = TAG)
                return@onFailure
            }
            Logger.error("Failed to create identity", it, context = TAG)
            ToastEventBus.send(
                type = Toast.ToastType.ERROR,
                title = context.getString(R.string.profile__create_error),
                description = it.profileSaveErrorText(context),
            )
            if (it is PubkyProfileChangedError) {
                // The pubky has a profile now, so only a read of it ends the hold.
                _uiState.update { state -> state.copy(remoteLookupFailed = true) }
                deriveAndCheckRemote()
            }
        }
    }

    private suspend fun completeCreate() {
        discardLook()
        publicPaykitRepo.enableForNewProfile()
            .onFailure { Logger.warn("Failed to enable public payments for new profile", it, context = TAG) }
        _effects.emit(CreateProfileEffect.CreateSuccess)
    }
}

@Stable
data class CreateProfileUiState(
    val derivedPublicKey: String? = null,
    val name: String = "",
    val bio: String = "",
    val links: ImmutableList<ProfileEditLink> = persistentListOf(),
    val tags: ImmutableList<String> = persistentListOf(),
    val avatarUri: Uri? = null,
    val avatarBytes: ByteArray? = null,
    val isLoading: Boolean = false,
    val isSaving: Boolean = false,
    val isRestoring: Boolean = false,
    val remoteLookupFailed: Boolean = false,
    val showAddLinkSheet: Boolean = false,
    val showAddTagSheet: Boolean = false,
)

sealed interface CreateProfileEffect {
    data object CreateSuccess : CreateProfileEffect
}
