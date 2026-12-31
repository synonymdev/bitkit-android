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
    /**
     * The wallet has not been opened yet in this run of the app. Savings show the saved balance and refuse sends, and
     * no screen says why: that takes a moment. [OnchainWalletStarter] calls a longer one [CatchingUp].
     */
    data object Opening : OnchainWalletPhase

    /** The wallet's coins were complete once: it sends. */
    data object Ready : OnchainWalletPhase

    /** The wallet has not looked at its known addresses yet, see [OnchainWalletFloors.completeOnce]. */
    data object CatchingUp : OnchainWalletPhase

    /** The wallet could not be opened. */
    data class Unavailable(val cause: OnchainUnavailableCause) : OnchainWalletPhase
}

enum class OnchainUnavailableCause { UPDATE_REQUIRED, OTHER_WALLET, STORAGE, OTHER }

/**
 * @property scanOwed A loaded account owes a full scan, so the balance can still grow and it hands out no address,
 * unless [handsOutBeforeScan].
 * @property isAddressUndecided The primary account waits for the index of a restored backup to be decided.
 * @property handsOutBeforeScan The primary account owes a scan and may hand out an address all the same.
 * @property isRestored The user restored the wallet on this phone.
 * @property isSyncSlow A sync has been running for [OnchainWalletStarter.SLOW_SYNC] or longer.
 * @property isLastSyncFailed The last sync failed. Not set by one that a running scan refused or that an
 * unloaded account ended.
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
    val isAddressUndecided: Boolean = false,
    val handsOutBeforeScan: Boolean = false,
    val isRestored: Boolean = false,
    val syncedOnce: Boolean = true,
    val lastSyncAt: Instant? = null,
    val isSyncSlow: Boolean = false,
    val isLastSyncFailed: Boolean = false,
    val isLastScanFailed: Boolean = false,
    val isOffline: Boolean = false,
) {
    val isCatchingUp: Boolean get() = phase == OnchainWalletPhase.CatchingUp

    /** Nothing is known of the wallet yet. */
    val isOpening: Boolean get() = phase == OnchainWalletPhase.Opening

    /** Sends from savings are refused. */
    val canSend: Boolean get() = phase == OnchainWalletPhase.Ready

    /** The balance is not final yet. */
    val isSyncing: Boolean get() = isCatchingUp || (phase == OnchainWalletPhase.Ready && scanOwed)

    /** The wallet's own balance says nothing yet, so savings show the balance that was saved last. */
    val showsSavedBalance: Boolean
        get() = !syncedOnce || isOpening || phase is OnchainWalletPhase.Unavailable

    /** The first sync of the wallet ended, with or without success, so a screen that waits for it goes on. */
    val isFirstSyncOver: Boolean
        get() = !isOpening && (syncedOnce || isLastSyncFailed || phase is OnchainWalletPhase.Unavailable)

    /** A sync of this run of the app succeeded, and none failed since. */
    val isViewFresh: Boolean
        get() = phase == OnchainWalletPhase.Ready && lastSyncAt != null && !isLastSyncFailed

    /** What the wallet lists is complete, so what it does not list is not on the network as far as the server knows. */
    val isViewComplete: Boolean
        get() = isViewFresh && !scanOwed && !importOwed && !syncOwed && !isScanRunning

    /**
     * Every address that was ever used is known, so an address type without a balance is really empty. Only an open
     * wallet that synced can say so. An import that is owed comes with a scan, and after the scan it adds nothing here.
     */
    val isHistoryComplete: Boolean
        get() = phase == OnchainWalletPhase.Ready && syncedOnce && !scanOwed

    companion object {
        /** Before the first open in this run of the app: nothing is known, so nothing counts as done. */
        val NOT_OPENED = OnchainReadinessState(phase = OnchainWalletPhase.Opening, syncedOnce = false)
    }
}

/**
 * How far the on-chain wallet is, for the screens. Only [OnchainWalletStarter] writes it, and nothing
 * is known before that one opened the wallet.
 */
@OptIn(ExperimentalTime::class)
@Singleton
class OnchainReadiness @Inject constructor() {
    private val _state = MutableStateFlow(OnchainReadinessState.NOT_OPENED)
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
            isAddressUndecided = facts.isAddressUndecided,
            handsOutBeforeScan = facts.handsOutBeforeScan,
            isRestored = facts.isRestored,
            syncedOnce = facts.syncedOnce,
        )
    }
}
