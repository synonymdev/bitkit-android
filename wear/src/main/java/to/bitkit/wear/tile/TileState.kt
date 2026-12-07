package to.bitkit.wear.tile

import to.bitkit.wear.models.BitcoinDisplayUnit
import to.bitkit.wear.repositories.WalletState
import to.bitkit.wear.repositories.WalletStatus
import to.bitkit.wear.ui.screens.home.DisplayAmount
import to.bitkit.wear.ui.screens.home.bitcoinAmount
import java.util.Locale

/** What the Bitkit tile shows. */
sealed interface TileState {
    /** No wallet on the watch: the tile only opens the app. */
    data object SignedOut : TileState

    /** A wallet with its [balance], or null while it is hidden; Receive opens the QR. */
    data class Wallet(val balance: DisplayAmount?) : TileState
}

/**
 * The tile's state for a watch that [hasWallet] in [wallet]'s state, with the balance in bitcoin written in [unit].
 * The balance shows only once a sync of this process confirmed it, as on the Balance page, and never while the watch
 * [isLocked]; the tile never starts the wallet to learn it. The lock is read from the watch, not only from
 * [WalletStatus.Locked]: locking a paused wallet leaves it [WalletStatus.Paused].
 */
fun tileState(
    hasWallet: Boolean,
    wallet: WalletState,
    isLocked: Boolean,
    unit: BitcoinDisplayUnit,
    locale: Locale = Locale.getDefault(),
): TileState {
    if (!hasWallet || wallet.status in walletGoneStatuses) return TileState.SignedOut
    val isHidden = isLocked || wallet.status == WalletStatus.Locked
    val sats = wallet.balanceSats?.takeIf { wallet.hasSynced && !isHidden }?.toLong()
    return TileState.Wallet(sats?.let { bitcoinAmount(it, unit, locale) })
}

private val walletGoneStatuses = setOf(WalletStatus.Removed, WalletStatus.Missing)
