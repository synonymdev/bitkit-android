package to.bitkit.wear.tile

import org.junit.Test
import to.bitkit.wear.models.BitcoinDisplayUnit
import to.bitkit.wear.models.BitcoinDisplayUnit.CLASSIC
import to.bitkit.wear.models.BitcoinDisplayUnit.MODERN
import to.bitkit.wear.repositories.WalletState
import to.bitkit.wear.repositories.WalletStatus
import to.bitkit.wear.ui.screens.home.DisplayAmount
import java.util.Locale
import kotlin.test.assertEquals

class TileStateTest {
    @Test
    fun `without a wallet the tile only opens the app`() {
        assertEquals(TileState.SignedOut, tile(WalletState(WalletStatus.Idle), hasWallet = false))
    }

    @Test
    fun `a removed wallet signs the tile out before its seed is gone`() {
        val synced = WalletState(WalletStatus.Ready, balanceSats = 1_000uL, hasSynced = true)

        assertEquals(
            TileState.SignedOut,
            tile(synced.copy(status = WalletStatus.Missing)),
        )
        assertEquals(
            TileState.SignedOut,
            tile(synced.copy(status = WalletStatus.Removed)),
        )
    }

    @Test
    fun `a synced balance shows in bitcoin in the modern unit`() {
        val wallet = WalletState(WalletStatus.Ready, balanceSats = 125_000uL, hasSynced = true)

        assertEquals(
            TileState.Wallet(DisplayAmount("₿", "125 000")),
            tile(wallet),
        )
    }

    @Test
    fun `a synced balance shows in bitcoin in the classic unit`() {
        val wallet = WalletState(WalletStatus.Ready, balanceSats = 125_000uL, hasSynced = true)

        assertEquals(
            TileState.Wallet(DisplayAmount("₿", "0.00125000")),
            tile(wallet, unit = CLASSIC),
        )
    }

    @Test
    fun `the balance stays hidden until a sync of this process confirmed it`() {
        val notLoaded = WalletState(WalletStatus.Idle)
        val unsynced = WalletState(WalletStatus.Connecting, balanceSats = 0uL, hasSynced = false)
        val failed = WalletState(WalletStatus.Error, balanceSats = 5_000uL, hasSynced = false)

        assertEquals(TileState.Wallet(balance = null), tile(notLoaded))
        assertEquals(TileState.Wallet(balance = null), tile(unsynced))
        assertEquals(TileState.Wallet(balance = null), tile(failed))
    }

    @Test
    fun `a paused or offline wallet keeps the balance it last synced`() {
        val paused = WalletState(WalletStatus.Paused, balanceSats = 1_000uL, hasSynced = true)
        val offline = paused.copy(status = WalletStatus.Offline)

        assertEquals(TileState.Wallet(DisplayAmount("₿", "1 000")), tile(paused))
        assertEquals(TileState.Wallet(DisplayAmount("₿", "1 000")), tile(offline))
    }

    @Test
    fun `a locked watch hides the balance`() {
        val locked = WalletState(WalletStatus.Locked, balanceSats = 1_000uL, hasSynced = true)

        assertEquals(TileState.Wallet(balance = null), tile(locked, isLocked = true))
    }

    @Test
    fun `a paused wallet on a locked watch hides the balance`() {
        val paused = WalletState(WalletStatus.Paused, balanceSats = 1_000uL, hasSynced = true)

        assertEquals(TileState.Wallet(balance = null), tile(paused, isLocked = true))
    }

    private fun tile(
        wallet: WalletState,
        isLocked: Boolean = false,
        hasWallet: Boolean = true,
        unit: BitcoinDisplayUnit = MODERN,
    ) = tileState(hasWallet, wallet, isLocked, unit, Locale.US)
}
