package to.bitkit.wear.tile

import android.content.Context
import androidx.wear.tiles.TileService
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import to.bitkit.wear.data.SettingsStore
import to.bitkit.wear.data.WatchSettings
import to.bitkit.wear.di.IoDispatcher
import to.bitkit.wear.models.BitcoinDisplayUnit
import to.bitkit.wear.repositories.WalletRepo
import to.bitkit.wear.security.DeviceLock
import to.bitkit.wear.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Asks the system to draw the tile again whenever what it shows may change: the balance, the watch's lock, the bitcoin
 * unit imported from the phone, or the wallet's status, which also changes when a wallet is restored or removed. The
 * first state of a process counts too, so a tile drawn by an earlier process drops the balance this one has not loaded.
 */
@Singleton
class TileUpdates @Inject constructor(
    @ApplicationContext private val context: Context,
    @IoDispatcher ioDispatcher: CoroutineDispatcher,
    private val walletRepo: WalletRepo,
    private val settingsStore: SettingsStore,
    private val deviceLock: DeviceLock,
) {
    companion object {
        private const val TAG = "TileUpdates"
    }

    private val scope = CoroutineScope(ioDispatcher + SupervisorJob())

    /** Follows the wallet for the life of the process. */
    fun start() {
        scope.launch {
            val units = settingsStore.data.displayUnits {
                Logger.warn("Failed to read the display unit, drawing the tile in the default unit", it, context = TAG)
            }
            combine(walletRepo.walletState, deviceLock.isLocked, units) { wallet, isLocked, unit ->
                tileState(hasWallet = true, wallet = wallet, isLocked = isLocked, unit = unit) to wallet.status
            }
                .distinctUntilChanged()
                .collect { TileService.getUpdater(context).requestUpdate(BalanceTileService::class.java) }
        }
    }
}

/**
 * The bitcoin unit of each settings read, or [BitcoinDisplayUnit.MODERN] once the settings cannot be read, after
 * [onError] heard why: the tile keeps following the wallet, rather than the read failing the app at launch.
 */
internal fun Flow<WatchSettings>.displayUnits(onError: (Throwable) -> Unit): Flow<BitcoinDisplayUnit> =
    map { it.displayUnit }
        .catch {
            onError(it)
            emit(BitcoinDisplayUnit.MODERN)
        }
        .distinctUntilChanged()
