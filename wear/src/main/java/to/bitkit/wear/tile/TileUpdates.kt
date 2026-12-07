package to.bitkit.wear.tile

import android.content.Context
import androidx.wear.tiles.TileService
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import to.bitkit.wear.di.IoDispatcher
import to.bitkit.wear.repositories.WalletRepo
import to.bitkit.wear.security.DeviceLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Asks the system to draw the tile again whenever what it shows may change: the balance, the watch's lock, or the
 * wallet's status, which also changes when a wallet is restored or removed. The first state of a process counts too,
 * so a tile drawn by an earlier process drops the balance this one has not loaded.
 */
@Singleton
class TileUpdates @Inject constructor(
    @ApplicationContext private val context: Context,
    @IoDispatcher ioDispatcher: CoroutineDispatcher,
    private val walletRepo: WalletRepo,
    private val deviceLock: DeviceLock,
) {
    private val scope = CoroutineScope(ioDispatcher + SupervisorJob())

    /** Follows the wallet for the life of the process. */
    fun start() {
        scope.launch {
            combine(walletRepo.walletState, deviceLock.isLocked) { wallet, isLocked ->
                tileState(hasWallet = true, wallet = wallet, isLocked = isLocked) to wallet.status
            }
                .distinctUntilChanged()
                .collect { TileService.getUpdater(context).requestUpdate(BalanceTileService::class.java) }
        }
    }
}
