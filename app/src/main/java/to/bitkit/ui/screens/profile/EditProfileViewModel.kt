package to.bitkit.ui.screens.profile

import android.content.Context
import android.net.Uri
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableMap
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import to.bitkit.R
import to.bitkit.ext.isPubkyNonWebProfileLinkRejected
import to.bitkit.ext.isPubkyProfileIdentityChanged
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.PROFILE_NAME_MAX_LENGTH
import to.bitkit.models.PubkyAppLinkError
import to.bitkit.models.PubkyProfile
import to.bitkit.models.PubkyProfileLink
import to.bitkit.models.Toast
import to.bitkit.models.isSocialV1WebUri
import to.bitkit.models.pubkyAppLinkError
import to.bitkit.models.singleLine
import to.bitkit.models.takeCodePoints
import to.bitkit.models.toPubkyAppLinkUrl
import to.bitkit.repositories.ProfileDeletion
import to.bitkit.repositories.ProfileEditBase
import to.bitkit.repositories.PubkyContactError
import to.bitkit.repositories.PubkyProfileChangedError
import to.bitkit.repositories.PubkyProfileDeletionOpenError
import to.bitkit.repositories.PubkyProfileTagsNotSavedError
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PubkySignIn
import to.bitkit.repositories.mergedTags
import to.bitkit.services.paykit.PaykitRequestsError
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.ui.components.ProfileEditLink
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.ui.utils.sendPaused
import to.bitkit.ui.utils.toastDescription
import to.bitkit.utils.Logger
import javax.inject.Inject
import kotlin.time.Instant

@HiltViewModel
class EditProfileViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val pubkyRepo: PubkyRepo,
    private val paykitWalletService: PaykitWalletService,
) : ViewModel() {
    companion object {
        private const val TAG = "EditProfileViewModel"
    }

    private var editBase = ProfileEditBase(profile = null, revision = null)
    private var signInWait: Job? = null
    private var loadJob: Job? = null
    private var loadGeneration = 0
    private var deleteQuestion: Job? = null

    /** Whether a deletion failed, so what the form started from can be gone. */
    private var hasFailedDeletion = false

    /** Whether it isn't known yet what a failed deletion left of the profile. */
    private var isReloadOwed = false

    private val _uiState = MutableStateFlow(EditProfileUiState())
    val uiState = _uiState.asStateFlow()

    private val _effects = MutableSharedFlow<EditProfileEffect>(extraBufferCapacity = 1)
    val effects = _effects.asSharedFlow()

    init {
        loadProfile()
    }

    private fun loadProfile() {
        // Only the latest load writes the screen: an older one that finishes after it would bring back stale state.
        val generation = ++loadGeneration
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true) }
            // A relaunch onto this screen reads the identity only once it is restored, and loads its profile, which
            // initialization doesn't wait for.
            pubkyRepo.awaitInitialization()
            val base = readEditBase()
            if (generation != loadGeneration) return@launch
            editBase = base
            val profile = editBase.profile
            // A deferred restore clears the published key too, so the stored identity's key is the one it restores.
            val publicKey = (pubkyRepo.publicKey.value ?: pubkyRepo.storedIdentityPublicKey()).orEmpty()
            // Loaded while the session restore waits: editing waits for the profile it loads, and Delete and Sign
            // Out act on the sign-in it brings.
            val isRestoring = editBase.signIn == null && publicKey.isNotEmpty()
            if (isRestoring) reloadOnSignIn(publicKey)
            val removal = if (pubkyRepo.isRingAdoptedIdentity()) ProfileRemoval.UNLINK else ProfileRemoval.DELETE
            // It can have failed before the screen opened.
            val isDeletionOpen = pubkyRepo.isProfileDeletionOpen.first()
            if (generation != loadGeneration) return@launch
            hasFailedDeletion = isDeletionOpen
            isReloadOwed = isDeletionOpen
            if (profile != null) {
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        isRestoring = isRestoring,
                        publicKey = publicKey,
                        rejectedLink = null,
                        removal = removal,
                        name = profile.name,
                        bio = profile.bio,
                        links = profile.links.map { link ->
                            ProfileEditLink(label = link.label, url = link.url)
                        }.toImmutableList(),
                        storedLinks = profile.links.map { link ->
                            ProfileEditLink(label = link.label, url = link.url)
                        }.toImmutableList(),
                        storedLinkUrls = profile.links.map { it.url }.toImmutableSet(),
                        tags = profile.tags.toImmutableList(),
                        imageUrl = profile.imageUrl,
                    )
                }
            } else {
                _uiState.update {
                    it.copy(isLoading = false, isRestoring = isRestoring, publicKey = publicKey, removal = removal)
                }
            }
        }
    }

    private fun reloadOnSignIn(publicKey: String) {
        signInWait?.cancel()
        signInWait = viewModelScope.launch {
            pubkyRepo.signIn.first { it?.publicKey == publicKey }
            // The delete dialogs act on the sign-in the screen loaded, so none stays open while the restored one loads.
            _uiState.update {
                it.copy(
                    isLoading = true,
                    showDeleteDialog = false,
                    showDeleteFailureDialog = false,
                    showSubscriptionsDialog = false,
                )
            }
            loadProfile()
        }
    }

    private suspend fun readEditBase(): ProfileEditBase {
        val base = pubkyRepo.profileEditBase()
        val needsLoad = base.signIn != null && base.revision == null
        if (needsLoad) pubkyRepo.loadProfile()
        return if (needsLoad) pubkyRepo.profileEditBase() else base
    }

    /**
     * Has the form keep what the user changed, and take the rest from what a failed deletion left. An edit of a profile
     * that changed since is refused once, unless the user [knowsOfChange]. The form stays as it is when this fails, and
     * the next save tries it again.
     */
    private suspend fun reloadAfterFailedDeletion(
        signIn: PubkySignIn?,
        knowsOfChange: Boolean = false,
    ): Result<Unit> {
        hasFailedDeletion = true
        isReloadOwed = true
        if (signIn == null) return Result.failure(PubkyContactError.SignInChanged)
        val generation = loadGeneration
        val left = pubkyRepo.reloadAfterFailedDeletion(signIn).getOrElse { return Result.failure(it) }
        // The screen shows another identity, or the same one afresh.
        if (generation != loadGeneration) return Result.failure(PubkyContactError.SignInChanged)
        isReloadOwed = false
        val isSame = left.revision != null && left.revision == editBase.revision
        val isRefusedOnce = left.revision != null && !knowsOfChange && _uiState.value.isChangedFrom(editBase.profile)
        if (!isSame && !isRefusedOnce) keepEdits(left)
        return Result.success(Unit)
    }

    private fun keepEdits(left: ProfileEditBase) {
        val opened = editBase
        val there = left.profile
        val openedTags = opened.profile?.tags.orEmpty()
        if (there != null) {
            _uiState.update {
                // Unread ones stay as the form has them, and a save adds its changes to the stored ones.
                val tags = it.tags.takeIf { left.tagsUnread }
                    ?: mergedTags(there.tags, openedTags, opened.triedTags, it.tags).toImmutableList()
                it.copy(tags = tags, imageUrl = there.imageUrl)
            }
        } else {
            _uiState.update { it.copy(imageUrl = null) }
        }
        val base = if (left.tagsUnread) {
            left.copy(
                profile = there?.copy(tags = openedTags.toImmutableList()),
                triedTags = opened.triedTags,
            )
        } else {
            left
        }
        goOnFrom(base, _uiState.value.withFieldsOf(opened.profile))
    }

    private fun reloadAfterRefusedSave(signIn: PubkySignIn?) {
        if (!hasFailedDeletion) return reloadAfterExternalEdit()
        viewModelScope.launch { reloadAfterFailedDeletion(signIn, knowsOfChange = true) }
    }

    private fun reloadAfterExternalEdit() {
        viewModelScope.launch {
            pubkyRepo.loadProfile()
            _uiState.update { it.copy(newAvatarUri = null, newAvatarBytes = null) }
            loadProfile()
        }
    }

    fun onAvatarSelected(uri: Uri) {
        if (_uiState.value.isRestoring) return
        viewModelScope.launch {
            runCatching {
                context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            }.onSuccess { bytes ->
                if (bytes != null) {
                    _uiState.update { it.copy(newAvatarUri = uri, newAvatarBytes = bytes) }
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
        if (_uiState.value.isRestoring) return
        _uiState.update { it.copy(name = name.takeCodePoints(PROFILE_NAME_MAX_LENGTH)) }
    }

    fun onBioChange(bio: String) {
        if (_uiState.value.isRestoring) return
        _uiState.update { it.copy(bio = bio) }
    }

    fun addLink(label: String, url: String) {
        if (_uiState.value.isRestoring) return
        _uiState.update {
            it.copy(
                links = (it.links + ProfileEditLink(label = label, url = url)).toImmutableList(),
                showAddLinkSheet = false,
            )
        }
    }

    fun updateLinkUrl(index: Int, url: String) {
        if (_uiState.value.isRestoring) return
        _uiState.update {
            it.copy(
                links = it.links.mapIndexed { i, link ->
                    if (i == index) link.copy(url = url) else link
                }.toImmutableList(),
            )
        }
    }

    fun removeLink(index: Int) {
        if (_uiState.value.isRestoring) return
        _uiState.update {
            it.copy(links = it.links.filterIndexed { i, _ -> i != index }.toImmutableList())
        }
    }

    fun addTag(tag: String) {
        if (_uiState.value.isRestoring) return
        _uiState.update {
            it.copy(
                tags = (it.tags + tag).toImmutableList(),
                showAddTagSheet = false,
            )
        }
    }

    fun removeTag(index: Int) {
        if (_uiState.value.isRestoring) return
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
        if (_uiState.value.isBusy || _uiState.value.isLoading) return
        if (paykitWalletService.isPaused.value) {
            viewModelScope.launch { ToastEventBus.sendPaused(PaykitRequestsError.WalletPaused(), context) }
            return
        }
        if (deleteQuestion?.isActive == true) return
        _uiState.update { it.copy(isCheckingDelete = true) }
        deleteQuestion = viewModelScope.launch {
            val endsSubscriptions = paykitWalletService.hasSubscriptionsToEnd()
            _uiState.update {
                val checked = it.copy(isCheckingDelete = false)
                if (it.isBusy || it.isLoading) return@update checked
                checked.copy(showDeleteDialog = true, endsSubscriptions = endsSubscriptions)
            }
        }
    }

    fun dismissDeleteDialog() {
        _uiState.update { it.copy(showDeleteDialog = false) }
    }

    fun save() {
        viewModelScope.launch {
            val isBlocked = _uiState.value.let { it.isBusy || it.isRestoring || it.linkErrors.isNotEmpty() }
            if (isBlocked) return@launch
            _uiState.update { it.copy(isSaving = true) }
            val signIn = loadedIdentitySignIn()
            // A save begun without a sign-in fails with an error; only a sign-out mid-save ends quietly.
            val wasSignedIn = signIn != null
            val look = if (isReloadOwed) reloadAfterFailedDeletion(signIn) else Result.success(Unit)
            val state = _uiState.value
            if (look.isSuccess && state.linkErrors.isNotEmpty()) {
                _uiState.update { it.copy(isSaving = false) }
                return@launch
            }

            look.fold(
                onSuccess = {
                    // Taken before a photo goes out, which the profile can be deleted during.
                    val generation = pubkyRepo.profileDeletionGeneration(signIn)
                    save(state, editBase.copy(signIn = signIn, deletionGeneration = generation))
                },
                onFailure = { Result.failure(it) },
            ).onSuccess {
                _uiState.update { it.copy(isSaving = false) }
                ToastEventBus.send(
                    type = Toast.ToastType.SUCCESS,
                    title = context.getString(R.string.profile__edit_save_success),
                    testTag = "ProfileUpdatedToast",
                )
                _effects.emit(EditProfileEffect.SaveSuccess)
            }.onFailure {
                if (it == PubkyContactError.SignInChanged && wasSignedIn) {
                    Logger.info("Stopped saving the profile after the Pubky sign-in ended", context = TAG)
                    _uiState.update { state -> state.copy(isSaving = false) }
                    return@onFailure
                }
                Logger.error("Failed to save profile", it, context = TAG)
                val rejectedLink = it.rejectedLink(state.links)
                _uiState.update { it.copy(isSaving = false, rejectedLink = rejectedLink) }
                val changed = it is PubkyProfileChangedError
                ToastEventBus.send(
                    type = Toast.ToastType.ERROR,
                    title = context.getString(R.string.profile__edit_save_error),
                    description = rejectedLink?.let { link ->
                        context.getString(R.string.profile__edit_link_error, link.label)
                    } ?: it.profileSaveErrorText(context),
                )
                if (changed) reloadAfterRefusedSave(signIn)
                // The other fields are on pubky.app, so a retry starts from their revision.
                if (it is PubkyProfileTagsNotSavedError) goOnFrom(it.base, state)
            }
        }
    }

    private suspend fun save(state: EditProfileUiState, base: ProfileEditBase): Result<Unit> {
        val edited = PubkyProfile(
            publicKey = state.publicKey,
            name = state.name,
            bio = state.bio,
            imageUrl = state.imageUrl,
            links = state.links.map { PubkyProfileLink(label = it.label, url = it.url) },
            tags = state.tags,
            status = null,
        )
        val avatar = state.newAvatarBytes ?: return save(edited, base)
        if (base.revision != null) return saveWithAvatar(edited, avatar, base)

        // pubky.app takes an avatar only for a profile it has, so one it doesn't have yet is saved without it first.
        val created = when (val error = save(edited, base).exceptionOrNull()) {
            // The form's tags are saved, so others it has by now are another phone's, not ones the user took out.
            null -> pubkyRepo.profileEditBase().let {
                it.copy(
                    profile = it.profile?.copy(tags = state.tags),
                    signIn = base.signIn,
                    deletionGeneration = base.deletionGeneration,
                )
            }
            is PubkyProfileTagsNotSavedError -> error.base
            else -> return Result.failure(error)
        }
        // The photo, and a retry, start from the profile as pubky.app took it.
        goOnFrom(created, state)
        return saveWithAvatar(created.profile?.copy(tags = state.tags) ?: edited, avatar, created)
    }

    // pubky.app can take less than was [sent], such as a shorter bio, and would refuse the rest with a retry. What was
    // typed meanwhile stays.
    private fun goOnFrom(base: ProfileEditBase, sent: EditProfileUiState) {
        editBase = base
        val taken = base.profile ?: return
        val links = taken.links.map { ProfileEditLink(label = it.label, url = it.url) }.toImmutableList()
        _uiState.update {
            it.copy(
                name = if (it.name == sent.name) taken.name else it.name,
                bio = if (it.bio == sent.bio) taken.bio else it.bio,
                links = if (it.links == sent.links) links else it.links,
                storedLinks = links,
                storedLinkUrls = links.map { link -> link.url }.toImmutableSet(),
            )
        }
    }

    private suspend fun saveWithAvatar(
        edited: PubkyProfile,
        avatar: ByteArray,
        base: ProfileEditBase,
    ): Result<Unit> = pubkyRepo.uploadAvatar(avatar, signIn = base.signIn).fold(
        onSuccess = { save(edited.copy(imageUrl = it), base) },
        onFailure = { Result.failure(it) },
    )

    private suspend fun save(edited: PubkyProfile, base: ProfileEditBase): Result<Unit> = pubkyRepo.saveProfile(
        name = edited.name,
        bio = edited.bio,
        links = edited.links,
        tags = edited.tags,
        imageUrl = edited.imageUrl,
        editBase = base,
    )

    fun deleteProfile() {
        viewModelScope.launch { attemptDeleteProfile(loadedIdentitySignIn()) }
    }

    fun retryDeleteProfile() {
        viewModelScope.launch { attemptDeleteProfile(loadedIdentitySignIn()) }
    }

    fun dismissDeleteFailureDialog() {
        _uiState.update { it.copy(showDeleteFailureDialog = false) }
    }

    fun dismissSubscriptionsDialog() {
        _uiState.update { it.copy(showSubscriptionsDialog = false) }
    }

    fun disconnectProfile() {
        viewModelScope.launch {
            if (_uiState.value.isBusy) return@launch
            _uiState.update { it.copy(showDeleteFailureDialog = false, isDeleting = true) }
            try {
                val result = runSuspendCatching {
                    withContext(NonCancellable) {
                        when {
                            // Only the identity the screen loaded signs out: one ended since fails with SignInChanged.
                            editBase.signIn != null -> pubkyRepo.signOut(loadedIdentitySignIn()).getOrThrow()
                            // Loaded while not restored yet, so the saved identity is the one to forget.
                            !pubkyRepo.forgetUnrestoredIdentity().getOrThrow() ->
                                pubkyRepo.signOut(null, whileSignedOut = true).getOrThrow()
                        }
                    }
                }
                val signInChanged = result.exceptionOrNull() == PubkyContactError.SignInChanged
                if (result.isSuccess || signInChanged && pubkyRepo.currentSignIn() == null) {
                    _effects.emit(EditProfileEffect.DisconnectSuccess)
                } else if (signInChanged) {
                    // A restore or another identity signed in meanwhile and stays signed in, so the screen shows it,
                    // with none of the fields or avatar edited for the identity it loaded.
                    signInWait?.cancel()
                    editBase = ProfileEditBase(profile = null, revision = null)
                    _uiState.update { EditProfileUiState(isDeleting = it.isDeleting) }
                    loadProfile()
                } else {
                    ToastEventBus.send(
                        type = Toast.ToastType.ERROR,
                        title = context.getString(R.string.profile__disconnect_error),
                        description = result.exceptionOrNull()?.toastDescription(context),
                    )
                }
            } finally {
                _uiState.update { it.copy(isDeleting = false) }
            }
        }
    }

    private fun loadedIdentitySignIn(): PubkySignIn? {
        // A sign-out that failed to revoke kept the identity under a new sign-in of the same key; a sign-in of
        // another key is another identity's, which this screen never deletes or signs out.
        val loaded = editBase.signIn
        return pubkyRepo.currentSignIn()?.takeIf { it.publicKey == loaded?.publicKey } ?: loaded
    }

    private suspend fun attemptDeleteProfile(signIn: PubkySignIn?) {
        if (_uiState.value.isBusy) return
        _uiState.update {
            it.copy(
                showDeleteDialog = false,
                showDeleteFailureDialog = false,
                showSubscriptionsDialog = false,
                isDeleting = true,
            )
        }
        try {
            val removal = _uiState.value.removal
            val result = pubkyRepo.deleteProfileWithSessionRetry(signIn, _uiState.value.endsSubscriptions)
            if (result.isSuccess) {
                val warn = removal == ProfileRemoval.DELETE &&
                    result.getOrNull() == ProfileDeletion.ADDRESSES_UNCONFIRMED
                val title = if (warn) R.string.profile__delete_addresses_unconfirmed else removal.successToast
                ToastEventBus.send(
                    type = if (warn) Toast.ToastType.WARNING else Toast.ToastType.SUCCESS,
                    title = context.getString(title),
                )
                _effects.emit(EditProfileEffect.DeleteSuccess)
            } else if (result.exceptionOrNull() == PubkyContactError.SignInChanged) {
                // A sign-out or reset overtook the deletion; the profile it began on is gone from this app already.
                Logger.info("Dropped a profile deletion after the Pubky sign-in ended", context = TAG)
            } else {
                val error = requireNotNull(result.exceptionOrNull()) { "Profile delete failed without an error" }
                Logger.error("Failed to delete profile", error, context = TAG)
                // It can have taken the profile, so a save must not start from the one the form opened with.
                viewModelScope.launch { reloadAfterFailedDeletion(loadedIdentitySignIn()) }
                if (ToastEventBus.sendPaused(error, context)) return
                _uiState.update { it.failedToDelete(error) }
            }
        } finally {
            _uiState.update { it.copy(isDeleting = false) }
        }
    }
}

@Stable
data class EditProfileUiState(
    val publicKey: String = "",
    val removal: ProfileRemoval = ProfileRemoval.DELETE,
    val name: String = "",
    val bio: String = "",
    val links: ImmutableList<ProfileEditLink> = persistentListOf(),
    val storedLinks: ImmutableList<ProfileEditLink> = persistentListOf(),
    val storedLinkUrls: ImmutableSet<String> = persistentSetOf(),
    /** The link pubky.app last refused; it stays marked until that link is edited or removed. */
    val rejectedLink: ProfileEditLink? = null,
    val tags: ImmutableList<String> = persistentListOf(),
    val imageUrl: String? = null,
    val newAvatarUri: Uri? = null,
    val newAvatarBytes: ByteArray? = null,
    val isLoading: Boolean = false,
    /** Waiting for the deferred session restore, whose profile the fields must start from before any edit. */
    val isRestoring: Boolean = false,
    val isSaving: Boolean = false,
    val isDeleting: Boolean = false,
    /** The user tapped to delete, and the wallet is asked what to say in the question. */
    val isCheckingDelete: Boolean = false,
    val showDeleteDialog: Boolean = false,
    /** Whether the user is told that the deletion ends the active subscriptions, which it does only then. */
    val endsSubscriptions: Boolean = false,
    val showDeleteFailureDialog: Boolean = false,
    /** Shown where a subscription keeps the profile, in place of the failure dialog. */
    val showSubscriptionsDialog: Boolean = false,
    /** When the last one that keeps the profile ends, where each has an end date. */
    val subscriptionsEndAt: Instant? = null,
    val showAddLinkSheet: Boolean = false,
    val showAddTagSheet: Boolean = false,
) {
    val isBusy: Boolean get() = isSaving || isDeleting

    /** Whether a deletion is prepared, asked about or under way, until its last question is answered. */
    val isDeletionOpen: Boolean
        get() = isCheckingDelete || isDeleting || showDeleteDialog || showDeleteFailureDialog || showSubscriptionsDialog

    /** Whether the user changed anything since the form was filled from [profile]. */
    fun isChangedFrom(profile: PubkyProfile?): Boolean =
        newAvatarBytes != null || tags != profile?.tags.orEmpty() || this != withFieldsOf(profile)

    /** This state with the name, bio and links the form showed when it was filled from [profile]. */
    fun withFieldsOf(profile: PubkyProfile?): EditProfileUiState = copy(
        name = profile?.name.orEmpty(),
        bio = profile?.bio.orEmpty(),
        links = profile?.links.orEmpty().map { ProfileEditLink(label = it.label, url = it.url) }.toImmutableList(),
    )

    fun failedToDelete(error: Throwable): EditProfileUiState = when (error) {
        PubkyContactError.SubscriptionsToEnd -> copy(showDeleteDialog = true, endsSubscriptions = true)
        is PubkyContactError.ActiveSubscription ->
            copy(showSubscriptionsDialog = true, subscriptionsEndAt = error.endsAt)
        else -> copy(showDeleteFailureDialog = true)
    }

    /**
     * The links pubky.app would refuse, by index. A save sends the links only once they differ from the stored ones
     * after its normalization, and then pubky.app checks every one, so a stored link is held to its rules too. Links
     * added or edited here must also be web links, which social v1 requires; stored ones keep their scheme.
     */
    val linkErrors: ImmutableMap<Int, PubkyAppLinkError>
        get() {
            val sentLinks = links.map { ProfileEditLink(it.label.singleLine(), it.url.toPubkyAppLinkUrl() ?: it.url) }
            if (sentLinks == storedLinks) return persistentMapOf()
            return links.withIndex().mapNotNull { (index, link) ->
                val error = when {
                    link == rejectedLink -> PubkyAppLinkError.URL_INVALID
                    link.url.isBlank() -> PubkyAppLinkError.URL_INVALID
                    else -> pubkyAppLinkError(link.label, link.url, webOnly = link.url !in storedLinkUrls)
                }
                error?.let { index to it }
            }.toMap().toImmutableMap()
        }
}

enum class ProfileRemoval(
    @StringRes val sectionLabel: Int,
    @StringRes val label: Int,
    @DrawableRes val icon: Int,
    @StringRes val confirmTitle: Int,
    @StringRes val confirmDescription: Int,
    @StringRes val confirmText: Int,
    @StringRes val errorTitle: Int,
    @StringRes val errorDescription: Int,
    @StringRes val successToast: Int,
) {
    DELETE(
        sectionLabel = R.string.profile__edit_delete_section,
        label = R.string.profile__delete_profile,
        icon = R.drawable.ic_trash,
        confirmTitle = R.string.profile__delete_confirm_title,
        confirmDescription = R.string.profile__delete_confirm_description,
        confirmText = R.string.common__delete_yes,
        errorTitle = R.string.profile__delete_error_title,
        errorDescription = R.string.profile__delete_error_description,
        successToast = R.string.profile__delete_success,
    ),
    UNLINK(
        sectionLabel = R.string.profile__edit_unlink_section,
        label = R.string.profile__unlink_pubky,
        icon = R.drawable.ic_link,
        confirmTitle = R.string.profile__unlink_confirm_title,
        confirmDescription = R.string.profile__unlink_confirm_description,
        confirmText = R.string.profile__unlink_confirm,
        errorTitle = R.string.profile__unlink_error_title,
        errorDescription = R.string.profile__unlink_error_description,
        successToast = R.string.profile__unlink_success,
    ),
}

sealed interface EditProfileEffect {
    data object SaveSuccess : EditProfileEffect
    data object DeleteSuccess : EditProfileEffect
    data object DisconnectSuccess : EditProfileEffect
}

private fun Throwable.rejectedLink(links: List<ProfileEditLink>): ProfileEditLink? {
    if (!isPubkyNonWebProfileLinkRejected()) return null
    return links.firstOrNull { !(it.url.toPubkyAppLinkUrl() ?: it.url).isSocialV1WebUri() }
}

internal fun Throwable.profileSaveErrorText(context: Context): String? = when {
    this is PubkyProfileChangedError -> context.getString(R.string.profile__edit_changed_error)
    this is PubkyProfileTagsNotSavedError -> context.getString(R.string.profile__edit_tags_error)
    this == PubkyProfileDeletionOpenError -> context.getString(R.string.profile__delete_error_description)
    // Their messages are internal; the error's title says enough.
    this == PubkyContactError.SignInChanged || isPubkyProfileIdentityChanged() -> null
    else -> toastDescription(context)
}
