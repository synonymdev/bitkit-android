package to.bitkit.ui.screens.profile

import android.content.Context
import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.synonym.paykit.WalletException
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.R
import to.bitkit.data.sharedpubky.SharedPubkyClient
import to.bitkit.models.PaykitAuthorizedApp
import to.bitkit.models.Toast
import to.bitkit.repositories.PaykitAppsRepo
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.utils.Logger
import javax.inject.Inject

@HiltViewModel
class AuthorizedAppsViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val paykitAppsRepo: PaykitAppsRepo,
    private val sharedPubkyClient: SharedPubkyClient,
) : ViewModel() {
    companion object {
        private const val TAG = "AuthorizedAppsViewModel"
    }

    private val _uiState = MutableStateFlow(AuthorizedAppsUiState())
    val uiState = _uiState.asStateFlow()

    private var loadJob: Job? = null

    init {
        viewModelScope.launch {
            paykitAppsRepo.listChanges.collect {
                // While Bitkit takes the pubky over nothing is loaded, as in [onResume].
                _uiState.first { !it.isManaging }
                reload()
            }
        }
        load()
    }

    fun load() {
        _uiState.update { it.copy(loadState = AuthorizedAppsLoadState.LOADING) }
        reload()
    }

    /**
     * Back from Pubky Ring, which may manage the pubky no more, or have left this phone. While Bitkit takes the pubky
     * over nothing is loaded, as that ends with a load.
     */
    fun onResume() {
        val state = _uiState.value
        if (state.loadState == AuthorizedAppsLoadState.OTHER_SIGNER && !state.isManaging) reload()
    }

    fun onClickOpenRing() {
        viewModelScope.launch {
            sharedPubkyClient.openRingApp().onFailure {
                Logger.warn("Failed to open Pubky Ring", it, context = TAG)
                ToastEventBus.send(
                    type = Toast.ToastType.ERROR,
                    title = context.getString(R.string.common__error),
                    description = context.getString(R.string.other__try_again),
                )
            }
        }
    }

    /** The user's tap to have Bitkit manage the pubky again, which the app's own check comes before. */
    fun onClickManageHere() = _uiState.update { it.copy(isAuthShown = it.canManageHere && !it.isManaging) }

    fun onAuthCancel() = _uiState.update { it.copy(isAuthShown = false) }

    fun onAuthSuccess() {
        val state = _uiState.getAndUpdate {
            if (it.isAuthShown) it.copy(isAuthShown = false, isManaging = true) else it
        }
        if (!state.isAuthShown) return
        viewModelScope.launch {
            paykitAppsRepo.manageHere().onFailure { showManageFailed(it) }
            // Also after a failure, as signing can have come here before it.
            reload()
            loadJob?.join()
            _uiState.update { it.copy(isManaging = false) }
        }
    }

    private suspend fun showManageFailed(error: Throwable) = ToastEventBus.send(
        type = Toast.ToastType.ERROR,
        title = context.getString(R.string.common__error),
        description = context.getString(
            when (error) {
                is WalletException.UpdateRequired -> R.string.profile__update_required
                else -> R.string.other__try_again
            }
        ),
    )

    // A list that is shown stays until the next one is there, also when that can't be loaded, and so does who else
    // manages the pubky, unless Bitkit just tried to take it over.
    private fun reload() {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            paykitAppsRepo.loadApps()
                .onSuccess { apps -> _uiState.update { it.withApps(apps) } }
                .onFailure { error ->
                    val refused = error.refusedState()
                    val offered = offered(refused)
                    _uiState.update {
                        when {
                            refused != null -> it.withoutSigner(refused, offered)
                            it.loadState == AuthorizedAppsLoadState.LOADED -> it
                            it.loadState == AuthorizedAppsLoadState.OTHER_SIGNER && !it.isManaging -> it
                            else -> it.copy(loadState = AuthorizedAppsLoadState.FAILED)
                        }
                    }
                }
        }
    }

    fun showDetails(app: PaykitAuthorizedApp) = _uiState.update { it.copy(selectedAppId = app.appId) }

    fun hideDetails() = _uiState.update { it.copy(selectedAppId = null, isConfirmingDisconnect = false) }

    fun askToDisconnect() = _uiState.update { it.copy(isConfirmingDisconnect = true) }

    fun cancelDisconnect() = _uiState.update { it.copy(isConfirmingDisconnect = false) }

    fun disconnect() {
        val state = _uiState.value
        val app = state.selectedApp ?: return
        if (!state.canDisconnect(app)) return
        _uiState.update {
            it.copy(
                disconnectingAppIds = (it.disconnectingAppIds + app.appId).toImmutableSet(),
                isConfirmingDisconnect = false,
            )
        }
        viewModelScope.launch {
            paykitAppsRepo.disconnect(app.appId)
                .onSuccess { isFinished ->
                    _uiState.update { it.withDisconnected(app, isFinished) }
                    // A list that is still being loaded may have been read before.
                    if (loadJob?.isActive == true) reload()
                }
                .onFailure { error ->
                    error.refusedState()?.let { refused ->
                        val offered = offered(refused)
                        _uiState.update { it.withoutSigner(refused, offered) }
                    }
                    showDisconnectFailed(error)
                }
            _uiState.update { it.copy(disconnectingAppIds = (it.disconnectingAppIds - app.appId).toImmutableSet()) }
        }
    }

    private suspend fun showDisconnectFailed(error: Throwable) = ToastEventBus.send(
        type = Toast.ToastType.ERROR,
        title = context.getString(R.string.authorized_apps__disconnect_error_title),
        description = context.getString(
            when (error) {
                is WalletException.NotSigner -> R.string.authorized_apps__other_signer
                is WalletException.UpdateRequired -> R.string.profile__update_required
                else -> R.string.authorized_apps__try_again
            }
        ),
    )

    // The user may look at an app that is gone from the new list, or that can't be disconnected any more.
    private fun AuthorizedAppsUiState.withApps(apps: List<PaykitAuthorizedApp>): AuthorizedAppsUiState {
        val loaded = copy(apps = apps.toImmutableList(), loadState = AuthorizedAppsLoadState.LOADED)
        val app = loaded.selectedApp
        return loaded.copy(
            selectedAppId = app?.appId,
            isConfirmingDisconnect = isConfirmingDisconnect && app != null && loaded.canDisconnect(app),
        )
    }

    private fun Throwable.refusedState(): AuthorizedAppsLoadState? = when (this) {
        is WalletException.NotSigner -> AuthorizedAppsLoadState.OTHER_SIGNER
        is WalletException.UpdateRequired -> AuthorizedAppsLoadState.UPDATE_REQUIRED
        else -> null
    }

    private class Offered(val canOpenRing: Boolean, val canManageHere: Boolean)

    // Only where another installation signs is there somebody else to turn to, or to take over from.
    private suspend fun offered(refused: AuthorizedAppsLoadState?): Offered {
        val isOtherSigner = refused == AuthorizedAppsLoadState.OTHER_SIGNER
        return Offered(
            canOpenRing = isOtherSigner && paykitAppsRepo.isManagedByRing(),
            canManageHere = isOtherSigner && paykitAppsRepo.canManageHere(),
        )
    }

    // Another device or a newer version signs for the pubky now, so nothing here can be disconnected.
    private fun AuthorizedAppsUiState.withoutSigner(loadState: AuthorizedAppsLoadState, offered: Offered) = copy(
        loadState = loadState,
        canOpenRing = offered.canOpenRing,
        canManageHere = offered.canManageHere,
        selectedAppId = null,
        isConfirmingDisconnect = false,
    )

    // The row goes once nothing of the app is left. Until then its details say that Bitkit finishes it.
    private fun AuthorizedAppsUiState.withDisconnected(app: PaykitAuthorizedApp, isFinished: Boolean) = copy(
        apps = apps.mapNotNull {
            when {
                it.appId != app.appId -> it
                isFinished -> null
                else -> it.copy(status = PaykitAuthorizedApp.Status.DISCONNECTED)
            }
        }.toImmutableList(),
        selectedAppId = selectedAppId.takeUnless { isFinished && it == app.appId },
    )
}

enum class AuthorizedAppsLoadState { LOADING, LOADED, FAILED, OTHER_SIGNER, UPDATE_REQUIRED }

@Stable
data class AuthorizedAppsUiState(
    val apps: ImmutableList<PaykitAuthorizedApp> = persistentListOf(),
    val loadState: AuthorizedAppsLoadState = AuthorizedAppsLoadState.LOADING,
    /** Whether the other signer is the Pubky Ring on this phone, which lists the apps then. */
    val canOpenRing: Boolean = false,
    /** Whether Bitkit can manage the pubky instead of the other signer, once the user asks for it. */
    val canManageHere: Boolean = false,
    val isAuthShown: Boolean = false,
    val isManaging: Boolean = false,
    val selectedAppId: String? = null,
    val isConfirmingDisconnect: Boolean = false,
    val disconnectingAppIds: ImmutableSet<String> = persistentSetOf(),
) {
    val selectedApp: PaykitAuthorizedApp? get() = apps.find { it.appId == selectedAppId }

    fun canDisconnect(app: PaykitAuthorizedApp): Boolean = app.appId !in disconnectingAppIds &&
        app.status != PaykitAuthorizedApp.Status.THIS_DEVICE &&
        app.status != PaykitAuthorizedApp.Status.DISCONNECTED
}
