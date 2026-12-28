package to.bitkit.ui.screens.wallets.receive

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import to.bitkit.ext.runSuspendCatching
import to.bitkit.onchain.OnchainAddressWait
import to.bitkit.onchain.OnchainEventPump
import to.bitkit.onchain.OnchainReadiness
import to.bitkit.onchain.OnchainScanHold
import to.bitkit.onchain.OnchainShownAddresses
import to.bitkit.onchain.OnchainWalletStarter
import to.bitkit.onchain.addressWait
import to.bitkit.onchain.isOnchainScanOwed
import to.bitkit.repositories.WalletRepo
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Provider

/** The on-chain address of the receive screen: what it waits for, and what is paid to it. */
@HiltViewModel
class OnchainReceiveViewModel @Inject constructor(
    private val readiness: OnchainReadiness,
    private val starter: Provider<OnchainWalletStarter>,
    private val pump: Provider<OnchainEventPump>,
    private val shownAddresses: OnchainShownAddresses,
    private val walletRepo: WalletRepo,
) : ViewModel() {
    private companion object {
        const val TAG = "OnchainReceiveViewModel"
        const val STOP_TIMEOUT_MS = 5_000L
    }

    private val isRetrying = MutableStateFlow(false)
    private val hasFailed = MutableStateFlow(false)

    /** Why there is no address, told by whoever asked for it last. */
    private val hasAddressError: Flow<Boolean> =
        combine(hasFailed, walletRepo.walletState) { hasFailed, state -> hasFailed || state.hasOnchainAddressError }
            .distinctUntilChanged()

    private val address: Flow<String> = walletRepo.walletState.map { it.onchainAddress }.distinctUntilChanged()

    /** Always [OnchainAddressWait.NONE] while there is an address to show. */
    val addressWait: StateFlow<OnchainAddressWait> =
        combine(readiness.state, address, isRetrying, hasAddressError) { state, address, isRetrying, hasFailed ->
            val wait = state.addressWait()
            when {
                address.isNotEmpty() -> OnchainAddressWait.NONE
                isRetrying -> OnchainAddressWait.LOADING
                wait == OnchainAddressWait.NONE && hasFailed -> OnchainAddressWait.FAILED
                else -> wait
            }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), OnchainAddressWait.NONE)

    /** For as long as the screen is open: takes the address it waits for as soon as the wallet hands one out. */
    suspend fun awaitAddress() {
        var hasWaited = false
        combine(readiness.state, address) { state, address ->
            Triple(state.addressWait(), state.scanOwed, address.isEmpty())
        }.distinctUntilChanged().collect { (wait, isScanOwed, isMissing) ->
            when {
                !isMissing -> hasWaited = false
                wait != OnchainAddressWait.NONE -> {
                    if (!hasWaited && isScanOwed) starter.get().scanSoon()
                    hasWaited = true
                }
                hasWaited -> {
                    hasWaited = false
                    takeAddress()
                }
            }
        }
    }

    fun retry() {
        if (!isRetrying.compareAndSet(expect = false, update = true)) return
        viewModelScope.launch {
            try {
                hasFailed.update { false }
                starter.get().retry().onFailure { Logger.warn("Failed to retry the wallet", it, context = TAG) }
                if (readiness.state.value.addressWait() == OnchainAddressWait.NONE) takeAddress()
            } finally {
                isRetrying.update { false }
            }
        }
    }

    private suspend fun takeAddress() {
        val error = walletRepo.replaceReusableReceiveAddress().exceptionOrNull()
        hasFailed.update { error != null && !error.isOnchainScanOwed() }
    }

    /**
     * For as long as the screen shows [shown]: no owed scan starts, and money the server sees at the address before the
     * wallet can list it is told with [onReceived]. An address told about is paid, so the next one is asked for.
     */
    suspend fun showAddress(shown: String, onReceived: (ULong) -> Unit) {
        runSuspendCatching { shownAddresses.setLastShown(shown) }
            .onFailure { Logger.error("Failed to store the shown address", it, context = TAG) }
        val wallet = starter.get()
        wallet.holdScan(OnchainScanHold.RECEIVE_ADDRESS).use {
            val isListingLate = readiness.state.map { it.isScanRunning || it.isSyncSlow || !it.syncedOnce }
                .distinctUntilChanged()
            combine(wallet.watchAddress(shown), isListingLate, ::Pair).collect { (sats, isLate) ->
                if (!isLate || sats == 0uL) return@collect
                // Once it is stored as told, the wallet's event says nothing any more
                withContext(NonCancellable) {
                    val new = pump.get().tellShown(shown, sats)
                    if (new == 0uL) return@withContext
                    onReceived(new)
                    // Not in this call, which ends as soon as another address is shown
                    viewModelScope.launch { walletRepo.refreshReusableReceiveAddress() }
                }
            }
        }
    }
}
