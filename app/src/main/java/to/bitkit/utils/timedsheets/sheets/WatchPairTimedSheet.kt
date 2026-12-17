package to.bitkit.utils.timedsheets.sheets

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import to.bitkit.data.SettingsStore
import to.bitkit.repositories.WalletRepo
import to.bitkit.repositories.WatchLinkRepo
import to.bitkit.ui.components.TimedSheetType
import to.bitkit.utils.Logger
import to.bitkit.utils.timedsheets.TimedSheetItem
import javax.inject.Inject
import javax.inject.Provider

/**
 * Offers to pair a connected Wear OS watch that has Bitkit, when the phone holds a wallet and no watch is paired
 * (`docs/wear.md`, Pairing › Pair prompt). Later or any other dismissal notes that watch, so it is not offered
 * again. Pair notes it only once the pairing succeeded, so a pairing that failed, as without a PIN, lets the prompt
 * return on the next app start; unpairing does not offer it again. Only while new
 * pairings are allowed ([SettingsStore.isWatchLinkEnabled]); the link repository is not created for it otherwise.
 */
class WatchPairTimedSheet @Inject constructor(
    private val settingsStore: SettingsStore,
    private val walletRepo: WalletRepo,
    private val watchLinkRepo: Provider<WatchLinkRepo>,
) : TimedSheetItem {
    companion object {
        private const val TAG = "WatchPairTimedSheet"
    }

    override val type = TimedSheetType.WATCH_PAIR
    override val priority = type.priority

    private var offeredNodeId: String? = null

    override suspend fun shouldShow(): Boolean {
        offeredNodeId = null
        if (!settingsStore.isWatchLinkEnabled.first()) return false
        if (!walletRepo.walletExists()) return false
        offeredNodeId = watchLinkRepo.get().watchToOfferPairing()?.id
        return offeredNodeId != null
    }

    /**
     * The user tapped Pair: hands over the watch the sheet offered, for the pairing to start with, and leaves it to
     * the pairing to note it, so the dismissal that follows does not.
     */
    fun takeOfferedNodeId(): String? = offeredNodeId.also { offeredNodeId = null }

    /** Emits when a watch may have connected, for the prompt to be checked then and not only when Home shows. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun watchChanges(): Flow<Unit> = settingsStore.isWatchLinkEnabled.flatMapLatest { isEnabled ->
        if (isEnabled) watchLinkRepo.get().watchChanges else emptyFlow()
    }

    override suspend fun onShown() {
        Logger.debug("Watch pair sheet shown", context = TAG)
    }

    override suspend fun onDismissed() {
        offeredNodeId?.let { watchLinkRepo.get().notePairPrompt(it) }
        Logger.debug("Watch pair sheet dismissed", context = TAG)
    }
}
