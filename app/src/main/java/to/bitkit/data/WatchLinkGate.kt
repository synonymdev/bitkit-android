package to.bitkit.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import javax.inject.Inject

/**
 * Whether the phone runs its link with a Wear OS watch: while new pairings are allowed
 * ([SettingsStore.isWatchLinkEnabled]), and while a watch is paired or being removed, also once they no longer are.
 * A paired watch holds the wallet, so it must stay removable and its shared guards current until it is unpaired.
 */
class WatchLinkGate @Inject constructor(settingsStore: SettingsStore, watchLinkStore: WatchLinkStore) {
    val isActive: Flow<Boolean> = combine(
        settingsStore.isWatchLinkEnabled,
        watchLinkStore.record,
    ) { isEnabled, record -> isEnabled || record != null }
        .distinctUntilChanged()
}
