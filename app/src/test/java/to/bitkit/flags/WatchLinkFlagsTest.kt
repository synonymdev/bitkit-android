package to.bitkit.flags

import org.junit.Test
import org.lightningdevkit.ldknode.Network
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WatchLinkFlagsTest {
    @Test
    fun `off mainnet the watch link is always on`() {
        listOf(Network.REGTEST, Network.TESTNET, Network.SIGNET).forEach { network ->
            assertTrue(WatchLinkFlags.isEnabled(network, isDevModeEnabled = false, isMainnetOverride = null))
            assertTrue(WatchLinkFlags.isEnabled(network, isDevModeEnabled = false, isMainnetOverride = false))
        }
    }

    @Test
    fun `on mainnet the watch link needs dev mode and the dev settings switch`() {
        assertFalse(WatchLinkFlags.isEnabled(Network.BITCOIN, isDevModeEnabled = false, isMainnetOverride = null))
        assertFalse(WatchLinkFlags.isEnabled(Network.BITCOIN, isDevModeEnabled = true, isMainnetOverride = null))
        assertFalse(WatchLinkFlags.isEnabled(Network.BITCOIN, isDevModeEnabled = true, isMainnetOverride = false))
        assertFalse(WatchLinkFlags.isEnabled(Network.BITCOIN, isDevModeEnabled = false, isMainnetOverride = true))
        assertTrue(WatchLinkFlags.isEnabled(Network.BITCOIN, isDevModeEnabled = true, isMainnetOverride = true))
    }

    @Test
    fun `a wallet goes to an unverified watch only from a debug build off mainnet`() {
        assertTrue(WatchLinkFlags.isUnverifiedTransferAllowed(Network.REGTEST, isDebug = true))
        assertFalse(WatchLinkFlags.isUnverifiedTransferAllowed(Network.REGTEST, isDebug = false))
        assertFalse(WatchLinkFlags.isUnverifiedTransferAllowed(Network.BITCOIN, isDebug = true))
        assertFalse(WatchLinkFlags.isUnverifiedTransferAllowed(Network.BITCOIN, isDebug = false))
    }
}
