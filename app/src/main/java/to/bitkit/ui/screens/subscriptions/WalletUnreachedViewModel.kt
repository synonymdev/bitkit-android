package to.bitkit.ui.screens.subscriptions

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNot
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.R
import to.bitkit.models.Toast
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.RingSignInRepo
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.ui.utils.toastDescription
import to.bitkit.utils.Logger
import javax.inject.Inject

/**
 * Whether the wallet stayed closed, or a new one unread or without the payments of Bitkit 3.2, or an open one without
 * its session, because something couldn't be reached or refused it, and the way to try that again now.
 */
@HiltViewModel
class WalletUnreachedViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val walletService: PaykitWalletService,
    private val pubkyRepo: PubkyRepo,
    private val ringSignInRepo: RingSignInRepo,
) : ViewModel() {
    companion object {
        private const val TAG = "WalletUnreachedViewModel"
    }

    private var ringRetry: Job? = null

    // Again as each start ends, as the wallet closes, as the sign-in changes and as its session is refused: each can
    // tell that Ring has to approve Bitkit.
    private val openTokens = combine(
        walletService.openToken,
        walletService.startsInProgress,
        pubkyRepo.publicKey,
        pubkyRepo.isRestoringSession,
        pubkyRepo.identityRefreshVersion,
    ) { openToken, _, _, _, _ -> openToken }

    private val isRefused = combine(walletService.isRefused, openTokens) { isRefused, openToken ->
        openToken == 0L && (isRefused || ringSignInRepo.needsApproval())
    }

    /**
     * Whether Ring ended the session of the open wallet's identity, or only its approval opens the wallet, as once it
     * removed Bitkit, so that even an empty list may lack what there is.
     */
    val isCutOff: StateFlow<Boolean> = openTokens.map { openToken ->
        ringSignInRepo.needsApproval() || openToken != 0L && ringSignInRepo.isSessionEnded()
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    // Null while none is open.
    private val isOpenUnread = combine(
        walletService.openToken,
        walletService.isFirstReadUnreached,
        pubkyRepo.areLegacyPaymentsUnreached,
        isCutOff,
    ) { openToken, isFirstReadUnreached, areLegacyPaymentsUnreached, isCutOff ->
        if (openToken == 0L) null else isFirstReadUnreached || areLegacyPaymentsUnreached || isCutOff
    }

    /** Also while it is tried again. An open wallet whose session couldn't be checked has its lists. */
    val isUnreached: StateFlow<Boolean> = combine(
        isOpenUnread,
        combine(walletService.mayOpenLater, isRefused) { mayOpenLater, isRefused -> mayOpenLater || isRefused },
        walletService.startsInProgress,
        pubkyRepo.awaitsSession,
        pubkyRepo.isRestoringSession,
    ) { isOpenUnread, staysClosed, starts, awaitsSession, isRestoringSession ->
        when {
            isOpenUnread != null -> isOpenUnread
            staysClosed -> true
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
            walletService.openToken.value != 0L && !ringSignInRepo.isSessionEnded() -> {
                // It goes on by itself, however long it takes.
                if (pubkyRepo.awaitsSession.value && !pubkyRepo.isRestoringSession.value) {
                    viewModelScope.launch { pubkyRepo.awaitIdentityReady() }
                }
                walletService.readAgain()
                pubkyRepo.importLegacyContacts()
            }

            // The sign-in goes on with the wallet, which can't open before it.
            pubkyRepo.awaitsSession.value -> pubkyRepo.awaitIdentityReady()
            else -> openClosedWallet()
        }
    }

    // Through Ring where only its approval opens it. Ends once Ring is open, so that the user can open it again with
    // the same request, as in the contacts.
    private suspend fun openClosedWallet() {
        ringRetry?.cancelAndJoin()
        var isWithoutRing = false
        val retry = viewModelScope.launch {
            // Within the retry, as the user can leave the list while Ring is looked up.
            if (ringSignInRepo.needsApproval() || ringSignInRepo.isSessionEnded()) askRing() else isWithoutRing = true
        }
        ringRetry = retry
        merge(flow { emit(retry.join()) }, ringSignInRepo.isWaitingForRing.filter { it }.map {}).first()
        if (isWithoutRing) openWallet()
    }

    private suspend fun askRing() {
        ringSignInRepo.retryPaykitWallet().onSuccess { isOpening ->
            // The list itself says to check the connection and try again.
            if (!isOpening) Logger.warn("Failed to open the wallet after Ring's approval", context = TAG)
        }.onFailure {
            Logger.error("Failed to open the wallet with Ring's approval", it, context = TAG)
            ToastEventBus.send(
                type = Toast.ToastType.ERROR,
                title = context.getString(R.string.profile__auth_error_title),
                description = it.toastDescription(context),
                waitsForUnlock = true,
            )
        }
    }

    /** Ends a retry when the user goes on to another screen, so Ring opens over none. Its request stays open. */
    fun stopWalletRetry() {
        ringRetry?.cancel()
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
