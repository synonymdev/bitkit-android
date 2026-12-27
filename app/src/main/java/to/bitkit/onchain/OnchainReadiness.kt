package to.bitkit.onchain

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** What the on-chain wallet can do for the user now. */
sealed interface OnchainWalletPhase {
    /** The wallet's coins were complete once: it sends. */
    data object Ready : OnchainWalletPhase

    /** The wallet has not looked at its known addresses yet, see [OnchainWalletFloors.completeOnce]. */
    data object CatchingUp : OnchainWalletPhase

    /** The wallet could not be opened. */
    data class Unavailable(val cause: OnchainUnavailableCause) : OnchainWalletPhase
}

enum class OnchainUnavailableCause { UPDATE_REQUIRED, OTHER_WALLET, STORAGE, OTHER }

/**
 * @property scanOwed A loaded account owes a full scan, so it hands out no address and the balance can still grow.
 * @property isLastSyncFailed The last sync failed. Not set by one that a running scan refused.
 * @property isLastScanFailed The last scan failed. It is tried again.
 * @property isOffline The phone has no network, so nothing syncs or scans until it is back.
 */
@OptIn(ExperimentalTime::class)
data class OnchainReadinessState(
    val phase: OnchainWalletPhase = OnchainWalletPhase.Ready,
    val scanOwed: Boolean = false,
    val isScanRunning: Boolean = false,
    val importOwed: Boolean = false,
    val syncOwed: Boolean = false,
    val syncedOnce: Boolean = true,
    val lastSyncAt: Instant? = null,
    val isLastSyncFailed: Boolean = false,
    val isLastScanFailed: Boolean = false,
    val isOffline: Boolean = false,
) {
    val isCatchingUp: Boolean get() = phase == OnchainWalletPhase.CatchingUp

    /** Sends from savings are refused. */
    val canSend: Boolean get() = phase == OnchainWalletPhase.Ready

    /** The balance is not final yet. */
    val isSyncing: Boolean get() = isCatchingUp || (phase == OnchainWalletPhase.Ready && scanOwed)

    /** The wallet's own balance says nothing yet, so savings show the balance that was saved last. */
    val showsSavedBalance: Boolean get() = !syncedOnce || phase is OnchainWalletPhase.Unavailable

    /** The first sync of the wallet ended, with or without success, so a screen that waits for it goes on. */
    val isFirstSyncOver: Boolean get() = syncedOnce || isLastSyncFailed || phase is OnchainWalletPhase.Unavailable

    /** Every address that was ever used is known, so an address type without a balance is really empty. */
    val isHistoryComplete: Boolean get() = !scanOwed && !importOwed
}

/**
 * How far the on-chain wallet is, for the screens. Only [OnchainWalletStarter] writes it. As long as
 * nothing starts that one, ldk-node holds the wallet and this says "ready".
 */
@OptIn(ExperimentalTime::class)
@Singleton
class OnchainReadiness @Inject constructor() {
    private val _state = MutableStateFlow(OnchainReadinessState())
    val state: StateFlow<OnchainReadinessState> = _state.asStateFlow()

    private val _openRequests = Channel<Unit>(Channel.CONFLATED)

    /** For [OnchainWalletStarter]: the user asked for something that needs the wallet while it is closed. */
    internal val openRequests: Flow<Unit> = _openRequests.receiveAsFlow()

    fun requestOpen() {
        _openRequests.trySend(Unit)
    }

    internal fun update(transform: (OnchainReadinessState) -> OnchainReadinessState) = _state.update(transform)

    internal fun set(facts: OnchainWalletFacts) = _state.update {
        it.copy(
            phase = if (facts.completeOnce) OnchainWalletPhase.Ready else OnchainWalletPhase.CatchingUp,
            scanOwed = facts.scanOwed,
            importOwed = facts.importOwed,
            syncOwed = facts.syncOwed,
            syncedOnce = facts.syncedOnce,
        )
    }
}
