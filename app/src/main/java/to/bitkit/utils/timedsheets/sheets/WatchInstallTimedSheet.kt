package to.bitkit.utils.timedsheets.sheets

import kotlinx.coroutines.flow.first
import to.bitkit.data.SettingsStore
import to.bitkit.repositories.WalletRepo
import to.bitkit.repositories.WatchLinkRepo
import to.bitkit.ui.components.TimedSheetType
import to.bitkit.utils.Logger
import to.bitkit.utils.timedsheets.TimedSheetItem
import javax.inject.Inject
import javax.inject.Provider

/**
 * Offers once to install Bitkit on a connected Wear OS watch that has none, when the phone holds a wallet
 * (`docs/wear.md`, Pairing › Install prompt). Only while new pairings are allowed
 * ([SettingsStore.isWatchLinkEnabled]); the link repository is not created for it otherwise.
 */
class WatchInstallTimedSheet @Inject constructor(
    private val settingsStore: SettingsStore,
    private val walletRepo: WalletRepo,
    private val watchLinkRepo: Provider<WatchLinkRepo>,
) : TimedSheetItem {
    companion object {
        private const val TAG = "WatchInstallTimedSheet"
    }

    override val type = TimedSheetType.WATCH_INSTALL
    override val priority = type.priority

    override suspend fun shouldShow(): Boolean {
        if (!settingsStore.isWatchLinkEnabled.first()) return false
        if (settingsStore.data.first().watchInstallPromptSeen) return false
        if (!walletRepo.walletExists()) return false
        return watchLinkRepo.get().watchWithoutApp() != null
    }

    override suspend fun onShown() {
        Logger.debug("Watch install sheet shown", context = TAG)
    }

    override suspend fun onDismissed() {
        settingsStore.update { it.copy(watchInstallPromptSeen = true) }
        Logger.debug("Watch install sheet dismissed", context = TAG)
    }
}
