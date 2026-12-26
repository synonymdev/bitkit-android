package to.bitkit.ui.sheets

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.synonym.paykit.WalletException
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import to.bitkit.R
import to.bitkit.data.sharedpubky.SharedPubkyClient
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.Toast
import to.bitkit.repositories.PaykitAppsRepo
import to.bitkit.services.paykit.PaykitAccountLoss
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.utils.Logger
import javax.inject.Inject

/** Whether contact payments stand still because their server lost the account, and the way to start them again. */
@HiltViewModel
class ContactRestartViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    accountLoss: PaykitAccountLoss,
    private val walletService: PaykitWalletService,
    private val sharedPubkyClient: SharedPubkyClient,
    private val paykitAppsRepo: PaykitAppsRepo,
) : ViewModel() {
    companion object {
        private const val TAG = "ContactRestartViewModel"
    }

    val uiState: StateFlow<ContactRestartUiState> = accountLoss.offered
        .map { it.toUiState() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, accountLoss.offered.value.toUiState())

    /** It goes on when the sheet closes. */
    fun onClickRestart() {
        viewModelScope.launch {
            runSuspendCatching { walletService.startAccountAgain() }.onSuccess { isStarted ->
                if (!isStarted) return@onSuccess
                // An app the start left out loses its homeserver access now, not at the next return to the app.
                paykitAppsRepo.resume()
                ToastEventBus.send(
                    type = Toast.ToastType.SUCCESS,
                    title = context.getString(R.string.other__contact_restart__success),
                )
            }.onFailure {
                // The sheet says by now where it can be done.
                if (PaykitWalletService.isManagedElsewhere(it)) return@onFailure
                val isOutdated = it is WalletException.UpdateRequired
                sendError(if (isOutdated) R.string.profile__update_required else R.string.other__try_again)
            }
        }
    }

    fun onClickOpenRing() {
        viewModelScope.launch {
            sharedPubkyClient.openRingApp().onFailure {
                Logger.warn("Failed to open Pubky Ring", it, context = TAG)
                sendError(R.string.other__try_again)
            }
        }
    }

    private suspend fun sendError(@StringRes description: Int) = ToastEventBus.send(
        type = Toast.ToastType.ERROR,
        title = context.getString(R.string.common__error),
        description = context.getString(description),
    )

    private fun PaykitAccountLoss.State.toUiState() = ContactRestartUiState(
        isStopped = this != PaykitAccountLoss.State.None,
        isInRing = this is PaykitAccountLoss.State.InRing,
        isRunning = this is PaykitAccountLoss.State.Running,
    )
}

@Immutable
data class ContactRestartUiState(
    val isStopped: Boolean = false,
    val isInRing: Boolean = false,
    val isRunning: Boolean = false,
)
