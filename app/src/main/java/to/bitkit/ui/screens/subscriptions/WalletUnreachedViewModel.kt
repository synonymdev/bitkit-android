package to.bitkit.ui.screens.subscriptions

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNot
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.repositories.PubkyRepo
import to.bitkit.services.paykit.PaykitWalletService
import javax.inject.Inject

/**
 * Whether the wallet stayed closed, or a new one unread or without the payments of Bitkit 3.2, because something
 * couldn't be reached, and the way to try that again now.
 */
@HiltViewModel
class WalletUnreachedViewModel @Inject constructor(
    private val walletService: PaykitWalletService,
    private val pubkyRepo: PubkyRepo,
) : ViewModel() {
    // Null while none is open.
    private val isOpenUnread = combine(
        walletService.openToken,
        walletService.isFirstReadUnreached,
        pubkyRepo.areLegacyPaymentsUnreached,
    ) { openToken, isFirstReadUnreached, areLegacyPaymentsUnreached ->
        if (openToken == 0L) null else isFirstReadUnreached || areLegacyPaymentsUnreached
    }

    /** Also while it is tried again. An open wallet whose session couldn't be checked has its lists. */
    val isUnreached: StateFlow<Boolean> = combine(
        isOpenUnread,
        walletService.mayOpenLater,
        walletService.startsInProgress,
        pubkyRepo.awaitsSession,
        pubkyRepo.isRestoringSession,
    ) { isOpenUnread, mayOpenLater, starts, awaitsSession, isRestoringSession ->
        when {
            isOpenUnread != null -> isOpenUnread
            mayOpenLater -> true
            !awaitsSession -> false
            // What was known before stands until the try ends: a wallet set up here opens without the session.
            isRestoringSession || starts > 0 -> null
            else -> true
        }
    }.filterNotNull().stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val _isWorking = MutableStateFlow(false)

    /** Whether the user asked to try again and that isn't over. */
    val isWorking: StateFlow<Boolean> = _isWorking.asStateFlow()

    fun onClickTryAgain() {
        if (!_isWorking.compareAndSet(expect = false, update = true)) return
        viewModelScope.launch {
            try {
                // It ends with what it is for, as at a sign-out, and never goes on for the next identity.
                merge(flow { emit(tryAgain()) }, isUnreached.filterNot { it }.map {}).first()
            } finally {
                _isWorking.update { false }
            }
        }
    }

    private suspend fun tryAgain() {
        when {
            walletService.openToken.value != 0L -> {
                // It goes on by itself, however long it takes.
                if (pubkyRepo.awaitsSession.value && !pubkyRepo.isRestoringSession.value) {
                    viewModelScope.launch { pubkyRepo.awaitIdentityReady() }
                }
                walletService.readAgain()
                pubkyRepo.importLegacyContacts()
            }

            // The sign-in goes on with the wallet, which can't open before it.
            pubkyRepo.awaitsSession.value -> pubkyRepo.awaitIdentityReady()
            else -> openWallet()
        }
    }

    private suspend fun openWallet() {
        walletService.awaitMayStart()
        when (walletService.startsInProgress.value) {
            0 -> walletService.launchStart().join()
            // One that is under way already does what the user asks for.
            else -> walletService.startsInProgress.first { it == 0 }
        }
    }
}
