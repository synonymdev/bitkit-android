package to.bitkit.utils.timedsheets.sheets

import to.bitkit.env.Env
import to.bitkit.repositories.WalletRepo
import to.bitkit.repositories.WatchLinkRepo
import to.bitkit.ui.components.TimedSheetType
import to.bitkit.utils.Logger
import to.bitkit.utils.timedsheets.TimedSheetItem
import javax.inject.Inject
import javax.inject.Provider

/**
 * Offers to pair a connected Wear OS watch that has Bitkit, when the phone holds a wallet and no watch is paired
 * (`docs/wear.md`, Pairing › Pair prompt). It shows once per watch: closing it, by Pair, Later or any other
 * dismissal, notes that watch, and unpairing does not offer it again. Only while the watch link is enabled, so never
 * on mainnet; the link repository is not created otherwise.
 */
class WatchPairTimedSheet @Inject constructor(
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
        if (!Env.isWatchLinkEnabled) return false
        if (!walletRepo.walletExists()) return false
        offeredNodeId = watchLinkRepo.get().watchToOfferPairing()?.id
        return offeredNodeId != null
    }

    override suspend fun onShown() {
        Logger.debug("Watch pair sheet shown", context = TAG)
    }

    override suspend fun onDismissed() {
        offeredNodeId?.let { watchLinkRepo.get().notePairPrompt(it) }
        Logger.debug("Watch pair sheet dismissed", context = TAG)
    }
}
