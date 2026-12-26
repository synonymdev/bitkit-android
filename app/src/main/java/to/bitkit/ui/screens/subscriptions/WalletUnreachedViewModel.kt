package to.bitkit.ui.screens.subscriptions

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.repositories.PubkyRepo
import to.bitkit.services.paykit.PaykitWalletService
import javax.inject.Inject

/** Whether the wallet stayed closed because something couldn't be reached, and the way to open it now. */
@HiltViewModel
class WalletUnreachedViewModel @Inject constructor(
    private val walletService: PaykitWalletService,
    private val pubkyRepo: PubkyRepo,
) : ViewModel() {
    /** Also while it is tried again. An open wallet whose session couldn't be checked has its lists. */
    val isUnreached: StateFlow<Boolean> = combine(
        walletService.openToken,
        walletService.mayOpenLater,
        walletService.startsInProgress,
        pubkyRepo.awaitsSession,
        pubkyRepo.isRestoringSession,
    ) { openToken, mayOpenLater, starts, awaitsSession, isRestoringSession ->
        when {
            openToken != 0L -> false
            mayOpenLater -> true
            !awaitsSession -> false
            // What was known before stands until the try ends: a wallet set up here opens without the session.
            isRestoringSession || starts > 0 -> null
            else -> true
        }
    }.filterNotNull().stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val _isWorking = MutableStateFlow(false)

    /** Whether the user asked for it to open and that isn't over. */
    val isWorking: StateFlow<Boolean> = _isWorking.asStateFlow()

    fun onClickTryAgain() {
        if (!_isWorking.compareAndSet(expect = false, update = true)) return
        viewModelScope.launch {
            if (pubkyRepo.awaitsSession.value) {
                // The sign-in goes on with the wallet, which can't open before it.
                pubkyRepo.awaitIdentityReady()
            } else {
                walletService.awaitMayStart()
                when (walletService.startsInProgress.value) {
                    0 -> walletService.launchStart().join()
                    // One that is under way already does what the user asks for.
                    else -> walletService.startsInProgress.first { it == 0 }
                }
            }
            _isWorking.update { false }
        }
    }
}
