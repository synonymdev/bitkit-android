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
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.R
import to.bitkit.ext.isPaykitNonWebProfileLinkRejected
import to.bitkit.ext.toLocalizedTimestamp
import to.bitkit.models.PROFILE_NAME_MAX_LENGTH
import to.bitkit.models.PubkyAppLinkError
import to.bitkit.models.PubkyProfileLink
import to.bitkit.models.Toast
import to.bitkit.models.isSocialV1WebUri
import to.bitkit.models.pubkyAppLinkError
import to.bitkit.models.singleLine
import to.bitkit.models.takeCodePoints
import to.bitkit.models.toPubkyAppLinkUrl
import to.bitkit.repositories.ProfileEditBase
import to.bitkit.repositories.PubkyContactError
import to.bitkit.repositories.PubkyProfileChangedError
import to.bitkit.repositories.PubkyProfileOwner
import to.bitkit.repositories.PubkyProfileTagsNotSavedError
import to.bitkit.repositories.PubkyRepo
import to.bitkit.ui.components.ProfileEditLink
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.usecases.ProfileRemovalConfirmation
import to.bitkit.usecases.ProfileRemovalCoordinator
import to.bitkit.usecases.ProfileRemovalFailure
import to.bitkit.usecases.ProfileRemovalLocalOnly
import to.bitkit.utils.Logger
import javax.inject.Inject

@HiltViewModel
class EditProfileViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val pubkyRepo: PubkyRepo,
    private val removalCoordinator: ProfileRemovalCoordinator,
) : ViewModel() {
    companion object {
        private const val TAG = "EditProfileViewModel"
    }

    private val screenOwner = pubkyRepo.profileOwner()
    private var preparationRevision = 0L
    private var removalConfirmation: ProfileRemovalConfirmation? = null
    private var removalFailure: ProfileRemovalFailure? = null
    private var editBase = ProfileEditBase(profile = null, revision = null)

    private val _uiState = MutableStateFlow(EditProfileUiState())
    val uiState = _uiState.asStateFlow()

    private val _effects = MutableSharedFlow<EditProfileEffect>(extraBufferCapacity = 1)
    val effects = _effects.asSharedFlow()

    init {
        loadProfile()
    }

    private fun loadProfile() {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true) }
            editBase = pubkyRepo.profileEditBase()
            val profile = editBase.profile
            val publicKey = pubkyRepo.publicKey.value.orEmpty()
            val removal = if (pubkyRepo.isRingAdoptedIdentity()) ProfileRemoval.UNLINK else ProfileRemoval.DELETE
            if (!removalCoordinator.isCurrent(screenOwner)) {
                _uiState.update { it.copy(isLoading = false) }
                return@launch
            }
            if (profile != null) {
                _uiState.update {
                    it.copy(
                        isLoading = false,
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
                _uiState.update { it.copy(isLoading = false, publicKey = publicKey, removal = removal) }
            }
        }
    }

    private fun reloadAfterExternalEdit() {
        viewModelScope.launch {
            pubkyRepo.loadProfile()
            _uiState.update { it.copy(newAvatarUri = null, newAvatarBytes = null) }
            loadProfile()
        }
    }

    fun onAvatarSelected(uri: Uri) {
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
        _uiState.update { it.copy(name = name.takeCodePoints(PROFILE_NAME_MAX_LENGTH)) }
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

    fun updateLinkUrl(index: Int, url: String) {
        _uiState.update {
            it.copy(
                links = it.links.mapIndexed { i, link ->
                    if (i == index) link.copy(url = url) else link
                }.toImmutableList(),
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

    fun showDeleteConfirmation() {
        if (_uiState.value.isBusy || _uiState.value.isLoading) return
        viewModelScope.launch {
            prepareConfirmation(screenOwner) { removalCoordinator.prepareDeletion(screenOwner) }
        }
    }

    fun dismissDeleteDialog() {
        preparationRevision++
        removalCoordinator.discard(removalConfirmation)
        removalConfirmation = null
        _uiState.update {
            it.copy(
                showDeleteDialog = false,
                showDeleteFailureDialog = removalFailure != null,
                canReviewRemoval = removalFailure?.canReview == true,
            )
        }
    }

    private suspend fun prepareConfirmation(
        owner: PubkyProfileOwner,
        prepare: suspend () -> Result<ProfileRemovalConfirmation>,
    ) {
        if (_uiState.value.isBusy) return
        val revision = ++preparationRevision
        _uiState.update { it.copy(isPreparingRemoval = true) }
        try {
            prepare().onSuccess { confirmation ->
                if (revision != preparationRevision || !removalCoordinator.isCurrent(confirmation.owner)) {
                    removalCoordinator.discard(confirmation)
                    return@onSuccess
                }
                removalConfirmation = confirmation
                _uiState.update {
                    it.copy(
                        showDeleteDialog = true,
                        showDeleteFailureDialog = false,
                        isLocalDisconnect = confirmation.localOnly
                    )
                }
            }.onFailure { error ->
                if (revision != preparationRevision || !removalCoordinator.isCurrent(owner)) return@onFailure
                _uiState.update { it.copy(canReviewRemoval = removalFailure?.canReview == true) }
                showRemovalError(error)
            }
        } finally {
            _uiState.update { it.copy(isPreparingRemoval = false) }
        }
    }

    fun save() {
        viewModelScope.launch {
            if (_uiState.value.isBusy || _uiState.value.linkErrors.isNotEmpty()) return@launch
            _uiState.update { it.copy(isSaving = true) }
            val state = _uiState.value

            val imageUrl = if (state.newAvatarBytes != null) {
                pubkyRepo.uploadAvatar(state.newAvatarBytes).getOrElse {
                    Logger.error("Failed to upload avatar", it, context = TAG)
                    _uiState.update { it.copy(isSaving = false) }
                    ToastEventBus.send(
                        type = Toast.ToastType.ERROR,
                        title = context.getString(R.string.profile__edit_save_error),
                        description = it.message,
                    )
                    return@launch
                }
            } else {
                state.imageUrl
            }

            pubkyRepo.saveProfile(
                name = state.name,
                bio = state.bio,
                links = state.links.map { PubkyProfileLink(label = it.label, url = it.url) },
                tags = state.tags,
                imageUrl = imageUrl,
                editBase = editBase,
            ).onSuccess {
                _uiState.update { it.copy(isSaving = false) }
                ToastEventBus.send(
                    type = Toast.ToastType.SUCCESS,
                    title = context.getString(R.string.profile__edit_save_success),
                    testTag = "ProfileUpdatedToast",
                )
                _effects.emit(EditProfileEffect.SaveSuccess)
            }.onFailure {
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
                if (changed) reloadAfterExternalEdit()
                // The other fields are on pubky.app, so a retry starts from their revision.
                if (it is PubkyProfileTagsNotSavedError) editBase = it.base
            }
        }
    }

    fun deleteProfile() {
        if (_uiState.value.isBusy) return
        val confirmation = removalConfirmation ?: return
        removalConfirmation = null
        viewModelScope.launch { performRemoval(confirmation) }
    }

    fun retryDeleteProfile() {
        if (_uiState.value.isBusy) return
        val failure = removalFailure ?: return
        viewModelScope.launch {
            prepareConfirmation(
                failure.confirmation.owner
            ) { removalCoordinator.reviewAgain(failure) }
        }
    }

    fun dismissDeleteFailureDialog() {
        preparationRevision++
        removalCoordinator.discard(removalConfirmation)
        removalConfirmation = null
        _uiState.update { it.copy(showDeleteFailureDialog = false) }
    }

    fun disconnectProfile() {
        if (_uiState.value.isBusy) return
        val failure = removalFailure ?: return
        viewModelScope.launch {
            prepareConfirmation(failure.recoveryOwner) { removalCoordinator.prepareLocalDisconnect(failure) }
        }
    }

    fun showLocalDisconnectConfirmation() {
        if (_uiState.value.isBusy || !_uiState.value.canDisconnectLocally) return
        viewModelScope.launch {
            prepareConfirmation(screenOwner) { removalCoordinator.prepareLocalDisconnect(screenOwner) }
        }
    }

    private suspend fun performRemoval(confirmation: ProfileRemovalConfirmation) {
        if (_uiState.value.isBusy) return
        _uiState.update {
            it.copy(
                showDeleteDialog = false,
                showDeleteFailureDialog = false,
                canDisconnectLocally = false,
                isDeleting = true,
            )
        }
        try {
            removalCoordinator.remove(confirmation).onSuccess { endedOwner ->
                removalFailure = null
                if (removalCoordinator.isCurrent(endedOwner)) {
                    val successToast = if (confirmation.localOnly) {
                        ProfileRemoval.UNLINK.successToast
                    } else {
                        _uiState.value.removal.successToast
                    }
                    ToastEventBus.send(
                        type = Toast.ToastType.SUCCESS,
                        title = context.getString(successToast),
                    )
                    if (removalCoordinator.isCurrent(endedOwner)) {
                        _effects.emit(EditProfileEffect.RemovalCompleted(endedOwner))
                    }
                }
            }.onFailure { error ->
                removalFailure = (error as? ProfileRemovalFailure) ?: removalFailure
                if (removalFailure != null) {
                    _uiState.update {
                        it.copy(
                            showDeleteFailureDialog = true,
                            canReviewRemoval = requireNotNull(removalFailure).canReview,
                        )
                    }
                } else {
                    if (removalCoordinator.isCurrent(confirmation.owner)) showRemovalError(error)
                }
            }
        } finally {
            removalFailure = removalCoordinator.failureFor(confirmation) ?: removalFailure
            _uiState.update {
                it.copy(
                    isDeleting = false,
                    showDeleteFailureDialog = removalFailure != null,
                    canReviewRemoval = removalFailure?.canReview == true,
                )
            }
        }
    }

    private suspend fun showRemovalError(error: Throwable) {
        if (error is ProfileRemovalLocalOnly) _uiState.update { it.copy(canDisconnectLocally = true) }
        if (error is PubkyContactError.ActiveProfileSubscriptions || error == PubkyContactError.ActiveSubscription) {
            _uiState.update { it.copy(canDisconnectLocally = true) }
            ToastEventBus.send(
                Toast.ToastType.ERROR,
                context.getString(R.string.profile__delete_error_title),
                listOfNotNull(
                    context.getString(R.string.profile__delete_active_subscription),
                    (error as? PubkyContactError.ActiveProfileSubscriptions)?.endsAtMillis?.let {
                        context.getString(R.string.subscriptions__expires_date, it.toLocalizedTimestamp())
                    },
                ).joinToString("\n"),
            )
        } else {
            ToastEventBus.send(
                Toast.ToastType.ERROR,
                context.getString(R.string.profile__disconnect_error),
                error.message,
            )
        }
    }

    fun isRemovalCurrent(effect: EditProfileEffect.RemovalCompleted): Boolean =
        removalCoordinator.isCurrent(effect.owner)

    override fun onCleared() {
        removalCoordinator.discard(removalConfirmation)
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
    val isSaving: Boolean = false,
    val isDeleting: Boolean = false,
    val isPreparingRemoval: Boolean = false,
    val isLocalDisconnect: Boolean = false,
    val canDisconnectLocally: Boolean = false,
    val canReviewRemoval: Boolean = true,
    val showDeleteDialog: Boolean = false,
    val showDeleteFailureDialog: Boolean = false,
    val showAddLinkSheet: Boolean = false,
    val showAddTagSheet: Boolean = false,
) {
    val isBusy: Boolean get() = isSaving || isDeleting || isPreparingRemoval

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
    data class RemovalCompleted(val owner: PubkyProfileOwner) : EditProfileEffect
}

private fun Throwable.rejectedLink(links: List<ProfileEditLink>): ProfileEditLink? {
    if (!isPaykitNonWebProfileLinkRejected()) return null
    return links.firstOrNull { !(it.url.toPubkyAppLinkUrl() ?: it.url).isSocialV1WebUri() }
}

internal fun Throwable.profileSaveErrorText(context: Context): String? = when (this) {
    is PubkyProfileChangedError -> context.getString(R.string.profile__edit_changed_error)
    is PubkyProfileTagsNotSavedError -> context.getString(R.string.profile__edit_tags_error)
    else -> message
}
