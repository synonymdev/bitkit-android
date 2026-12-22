package to.bitkit.ui.screens.profile

import android.content.Context
import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.synonym.paykit.WalletException
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.R
import to.bitkit.models.PaykitAuthorizedApp
import to.bitkit.models.Toast
import to.bitkit.repositories.PaykitAppsRepo
import to.bitkit.ui.shared.toast.ToastEventBus
import javax.inject.Inject

@HiltViewModel
class AuthorizedAppsViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val paykitAppsRepo: PaykitAppsRepo,
) : ViewModel() {
    private val _uiState = MutableStateFlow(AuthorizedAppsUiState())
    val uiState = _uiState.asStateFlow()

    init {
        load()
    }

    fun load() {
        _uiState.update { it.copy(loadState = AuthorizedAppsLoadState.LOADING) }
        viewModelScope.launch {
            paykitAppsRepo.loadApps()
                .onSuccess { apps ->
                    _uiState.update {
                        it.copy(apps = apps.toImmutableList(), loadState = AuthorizedAppsLoadState.LOADED)
                    }
                }
                .onFailure { error ->
                    val loadState = when (error) {
                        is WalletException.NotSigner -> AuthorizedAppsLoadState.OTHER_SIGNER
                        else -> AuthorizedAppsLoadState.FAILED
                    }
                    _uiState.update { it.copy(loadState = loadState) }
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
        _uiState.update { it.copy(disconnectingAppId = app.appId, isConfirmingDisconnect = false) }
        viewModelScope.launch {
            paykitAppsRepo.disconnect(app.appId)
                .onSuccess { isFinished -> _uiState.update { it.withDisconnected(app, isFinished) } }
                .onFailure { showDisconnectFailed(it) }
            _uiState.update { it.copy(disconnectingAppId = null) }
        }
    }

    private suspend fun showDisconnectFailed(error: Throwable) = ToastEventBus.send(
        type = Toast.ToastType.ERROR,
        title = context.getString(R.string.authorized_apps__disconnect_error_title),
        description = context.getString(
            when (error) {
                is WalletException.NotSigner -> R.string.authorized_apps__other_signer
                else -> R.string.authorized_apps__try_again
            }
        ),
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

enum class AuthorizedAppsLoadState { LOADING, LOADED, FAILED, OTHER_SIGNER }

@Stable
data class AuthorizedAppsUiState(
    val apps: ImmutableList<PaykitAuthorizedApp> = persistentListOf(),
    val loadState: AuthorizedAppsLoadState = AuthorizedAppsLoadState.LOADING,
    val selectedAppId: String? = null,
    val isConfirmingDisconnect: Boolean = false,
    val disconnectingAppId: String? = null,
) {
    val selectedApp: PaykitAuthorizedApp? get() = apps.find { it.appId == selectedAppId }

    fun canDisconnect(app: PaykitAuthorizedApp): Boolean = disconnectingAppId == null &&
        app.status != PaykitAuthorizedApp.Status.THIS_DEVICE &&
        app.status != PaykitAuthorizedApp.Status.DISCONNECTED
}
