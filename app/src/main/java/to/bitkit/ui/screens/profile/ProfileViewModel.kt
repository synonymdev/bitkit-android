package to.bitkit.ui.screens.profile

import android.content.Context
import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import to.bitkit.R
import to.bitkit.data.PubkyCachedProfile
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.setClipboardText
import to.bitkit.models.PubkyProfile
import to.bitkit.models.Toast
import to.bitkit.repositories.PaykitAppsRepo
import to.bitkit.repositories.PubkyContactError
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PubkySignIn
import to.bitkit.repositories.RingSignInRepo
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.ui.utils.toastDescription
import to.bitkit.utils.Logger
import javax.inject.Inject
import kotlin.time.Duration.Companion.seconds

@HiltViewModel
class ProfileViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val pubkyRepo: PubkyRepo,
    private val paykitAppsRepo: PaykitAppsRepo,
    private val ringSignInRepo: RingSignInRepo,
) : ViewModel() {
    companion object {
        private const val TAG = "ProfileViewModel"
        private val COPIED_POPUP_DURATION = 3.seconds
    }

    private val _showSignOutDialog = MutableStateFlow(false)
    private val _isSigningOut = MutableStateFlow(false)
    private val _showAddTagSheet = MutableStateFlow(false)
    private val _copiedPublicKey = MutableStateFlow<String?>(null)
    private val _showsAuthorizedApps = MutableStateFlow(false)
    private val resumes = MutableStateFlow(0)
    private val tagUpdateMutex = Mutex()

    // The identity shown when the sign-out dialog or the tag sheet opened: they act only on it, and close once it
    // changes.
    private var signOutSignIn: PubkySignIn? = null
    private var tagSheetSignIn: PubkySignIn? = null
    private var hideCopiedPopupJob: Job? = null
    private var profileLoadJob: Job? = null
    private var reconnectJob: Job? = null
    private val _isRefreshing = MutableStateFlow(true)
    private val displayProfile = combine(pubkyRepo.profile, pubkyRepo.readOnlyProfile) { profile, readOnly ->
        profile ?: readOnly
    }
    private val isLoading = combine(
        pubkyRepo.isLoadingProfile,
        pubkyRepo.isRestoringSession,
        _isRefreshing,
    ) { loading, restoring, refreshing -> loading || restoring || refreshing }
    private val controls = combine(
        combine(
            _showSignOutDialog,
            _isSigningOut,
            _showAddTagSheet,
            _copiedPublicKey,
            _showsAuthorizedApps,
        ) { showSignOutDialog, isSigningOut, showAddTagSheet, copiedPublicKey, showsAuthorizedApps ->
            ProfileControls(showSignOutDialog, isSigningOut, showAddTagSheet, copiedPublicKey, showsAuthorizedApps)
        },
        pubkyRepo.isProfileDeletionOpen,
    ) { controls, isDeletionOpen -> controls.copy(isDeletionOpen = isDeletionOpen) }

    init {
        if (pubkyRepo.isLoadingProfile.value) loadProfileAfterInFlightLoad() else loadProfile()
        viewModelScope.launch {
            pubkyRepo.signIn.collect { current ->
                if (current != signOutSignIn) _showSignOutDialog.update { false }
                if (current != tagSheetSignIn) _showAddTagSheet.update { false }
            }
        }
        viewModelScope.launch {
            combine(pubkyRepo.signIn, resumes) { current, _ -> current }.collectLatest { current ->
                val canListApps = current != null && paykitAppsRepo.canListApps()
                _showsAuthorizedApps.update { canListApps }
            }
        }
    }

    val uiState: StateFlow<ProfileUiState> = combine(
        displayProfile,
        pubkyRepo.publicKey,
        isLoading,
        pubkyRepo.cachedProfile,
        controls,
    ) { profile, publicKey, isLoading, cachedProfile, controls ->
        profileUiState(profile, publicKey, isLoading, cachedProfile, controls)
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        profileUiState(
            profile = pubkyRepo.profile.value ?: pubkyRepo.readOnlyProfile.value,
            publicKey = pubkyRepo.publicKey.value,
            isLoading = pubkyRepo.isLoadingProfile.value || pubkyRepo.isRestoringSession.value || _isRefreshing.value,
            cachedProfile = pubkyRepo.cachedProfile.value,
            controls = ProfileControls(),
        ),
    )

    private val _effects = MutableSharedFlow<ProfileEffect>(extraBufferCapacity = 1)
    val effects = _effects.asSharedFlow()

    /**
     * Loads the profile again, on the user's tap. Once Pubky Ring removed Bitkit from it, which the load can find, Ring
     * is asked to approve Bitkit again. While that waits, another tap opens Ring again with the same request.
     */
    fun retry() {
        reconnectJob?.cancel()
        reconnectJob = viewModelScope.launch {
            if (reconnectRemoved()) return@launch
            pubkyRepo.askAgainForRevocation()
            loadProfile()
            profileLoadJob?.join()
            reconnectRemoved()
        }
    }

    // False when Ring didn't remove Bitkit.
    private suspend fun reconnectRemoved(): Boolean = ringSignInRepo.reconnectRemoved().onFailure {
        Logger.error("Failed to connect a profile Ring removed Bitkit from", it, context = TAG)
        ToastEventBus.send(
            type = Toast.ToastType.ERROR,
            title = context.getString(R.string.profile__auth_error_title),
            description = it.toastDescription(context),
            waitsForUnlock = true,
        )
    }.getOrDefault(true)

    /** The user is back on the profile. Pubky Ring may have shared or removed the pubky's key meanwhile. */
    fun onResume() = resumes.update { it + 1 }

    fun loadProfile() = launchProfileLoad {
        if (pubkyRepo.publicKey.value == null) {
            coroutineScope {
                launch { pubkyRepo.loadProfile() }
                pubkyRepo.restoreSessionIfNeeded()
            }
        } else {
            val restored = pubkyRepo.restoreSessionIfNeeded()
            if (!restored) pubkyRepo.loadProfile()
        }
    }

    private fun loadProfileAfterInFlightLoad() = launchProfileLoad {
        pubkyRepo.isLoadingProfile.first { !it }
        val publicKey = pubkyRepo.publicKey.value ?: return@launchProfileLoad
        if (pubkyRepo.profile.value?.publicKey != publicKey) pubkyRepo.loadProfile()
    }

    private fun launchProfileLoad(load: suspend () -> Unit) {
        if (profileLoadJob?.isActive == true) return
        profileLoadJob = viewModelScope.launch {
            _isRefreshing.update { true }
            try {
                load()
            } finally {
                _isRefreshing.update { false }
            }
        }
    }

    fun showSignOutConfirmation() {
        signOutSignIn = pubkyRepo.currentSignIn()
        _showSignOutDialog.update { true }
    }

    fun dismissSignOutDialog() {
        _showSignOutDialog.update { false }
    }

    fun showAddTagSheet() {
        tagSheetSignIn = pubkyRepo.currentSignIn()
        _showAddTagSheet.update { true }
    }

    fun dismissAddTagSheet() {
        _showAddTagSheet.update { false }
    }

    fun addTag(tag: String) {
        updateTags(
            signIn = tagSheetSignIn,
            transform = { (it + tag).distinct() },
            onSuccess = { _showAddTagSheet.update { false } },
        )
    }

    fun removeTag(tag: String) {
        updateTags(signIn = pubkyRepo.currentSignIn(), transform = { tags -> tags.filterNot { it == tag } })
    }

    fun signOut() {
        viewModelScope.launch {
            if (_isSigningOut.value) return@launch
            _isSigningOut.update { true }
            _showSignOutDialog.update { false }
            try {
                val signIn = signOutSignIn
                val result = runSuspendCatching {
                    withContext(NonCancellable) {
                        when {
                            // Only the identity the dialog showed signs out: one ended since fails with SignInChanged.
                            signIn != null -> pubkyRepo.signOut(signIn).getOrThrow()
                            // Shown while not restored yet, so the saved identity is the one to forget.
                            !pubkyRepo.forgetUnrestoredIdentity().getOrThrow() ->
                                pubkyRepo.signOut(null, whileSignedOut = true).getOrThrow()
                        }
                    }
                }
                if (result.exceptionOrNull() == PubkyContactError.SignInChanged) {
                    // The identity changed since the dialog opened: the one it showed is no longer this screen's.
                    Logger.info("Dropped a sign-out after the Pubky sign-in changed", context = TAG)
                } else if (result.isSuccess) {
                    _effects.emit(ProfileEffect.SignedOut)
                } else {
                    ToastEventBus.send(
                        type = Toast.ToastType.ERROR,
                        title = context.getString(R.string.profile__sign_out_title),
                        description = result.exceptionOrNull()?.toastDescription(context),
                    )
                }
            } finally {
                _isSigningOut.update { false }
            }
        }
    }

    fun copyPublicKey() {
        val pk = pubkyRepo.publicKey.value ?: pubkyRepo.readOnlyProfile.value?.publicKey ?: return
        context.setClipboardText(pk, context.getString(R.string.profile__public_key))
        _copiedPublicKey.update { pk }
        hideCopiedPopupJob?.cancel()
        hideCopiedPopupJob = viewModelScope.launch {
            delay(COPIED_POPUP_DURATION)
            _copiedPublicKey.update { null }
        }
    }

    fun dismissCopiedPopup() {
        hideCopiedPopupJob?.cancel()
        _copiedPublicKey.update { null }
    }

    private fun profileUiState(
        profile: PubkyProfile?,
        publicKey: String?,
        isLoading: Boolean,
        cachedProfile: PubkyCachedProfile?,
        controls: ProfileControls,
    ) = ProfileUiState(
        profile = profile,
        cachedProfile = cachedProfile?.takeIf { isLoading && it.publicKey == publicKey },
        publicKey = publicKey ?: profile?.publicKey,
        canEdit = publicKey != null && publicKey == pubkyRepo.profile.value?.publicKey,
        canEditTags = publicKey != null && publicKey == pubkyRepo.profile.value?.publicKey &&
            !(controls.isDeletionOpen && pubkyRepo.profileEditBase().revision == null),
        isLoading = isLoading,
        showSignOutDialog = controls.showSignOutDialog,
        isSigningOut = controls.isSigningOut,
        showAddTagSheet = controls.showAddTagSheet,
        copiedPublicKey = controls.copiedPublicKey,
        showsAuthorizedApps = controls.showsAuthorizedApps,
    )

    private fun updateTags(
        signIn: PubkySignIn?,
        transform: (List<String>) -> List<String>,
        onSuccess: () -> Unit = {},
    ) {
        viewModelScope.launch {
            tagUpdateMutex.withLock {
                val editBase = pubkyRepo.profileEditBase()
                // Another identity's profile, or none signed in: the change was for the identity shown before.
                if (signIn == null || editBase.signIn != signIn) return@withLock
                // A tag alone never creates a profile again that the user wanted deleted.
                if (editBase.revision == null && pubkyRepo.isProfileDeletionOpen.first()) return@withLock
                val profile = editBase.profile ?: return@withLock
                val tags = transform(profile.tags)
                if (tags == profile.tags) {
                    onSuccess()
                    return@withLock
                }

                pubkyRepo.saveProfile(
                    name = profile.name,
                    bio = profile.bio,
                    links = profile.links,
                    tags = tags,
                    imageUrl = profile.imageUrl,
                    editBase = editBase,
                ).onSuccess {
                    onSuccess()
                }.onFailure {
                    if (it == PubkyContactError.SignInChanged) {
                        Logger.info("Stopped updating profile tags after the Pubky sign-in ended", context = TAG)
                        return@onFailure
                    }
                    Logger.error("Failed to update profile tags", it, context = TAG)
                    ToastEventBus.send(
                        type = Toast.ToastType.ERROR,
                        title = context.getString(R.string.profile__edit_save_error),
                        description = it.profileSaveErrorText(context),
                    )
                }
            }
        }
    }
}

@Stable
data class ProfileUiState(
    val profile: PubkyProfile? = null,
    val cachedProfile: PubkyCachedProfile? = null,
    val publicKey: String? = null,
    val canEdit: Boolean = false,
    val canEditTags: Boolean = canEdit,
    val isLoading: Boolean = true,
    val showSignOutDialog: Boolean = false,
    val isSigningOut: Boolean = false,
    val showAddTagSheet: Boolean = false,
    val copiedPublicKey: String? = null,
    val showsAuthorizedApps: Boolean = false,
)

private data class ProfileControls(
    val showSignOutDialog: Boolean = false,
    val isSigningOut: Boolean = false,
    val showAddTagSheet: Boolean = false,
    val copiedPublicKey: String? = null,
    val showsAuthorizedApps: Boolean = false,
    val isDeletionOpen: Boolean = false,
)

sealed interface ProfileEffect {
    data object SignedOut : ProfileEffect
}
