package to.bitkit.env

import org.junit.Test
import org.lightningdevkit.ldknode.Network
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PubkySwapsRouteEnabledTest {
    @Test
    fun `all networks require explicit opt in`() {
        Network.entries.forEach {
            assertFalse(Env.pubkySwapsRouteEnabled(it, isDebug = true, optedIn = false))
            assertFalse(Env.pubkySwapsRouteEnabled(it, isDebug = false, optedIn = false))
        }
    }

    @Test
    fun `only mainnet and debug regtest can opt in`() {
        assertTrue(Env.pubkySwapsRouteEnabled(Network.BITCOIN, isDebug = false, optedIn = true))
        assertTrue(Env.pubkySwapsRouteEnabled(Network.BITCOIN, isDebug = true, optedIn = true))
        assertTrue(Env.pubkySwapsRouteEnabled(Network.REGTEST, isDebug = true, optedIn = true))
        assertFalse(Env.pubkySwapsRouteEnabled(Network.REGTEST, isDebug = false, optedIn = true))
        listOf(Network.TESTNET, Network.SIGNET).forEach {
            assertFalse(Env.pubkySwapsRouteEnabled(it, isDebug = true, optedIn = true))
            assertFalse(Env.pubkySwapsRouteEnabled(it, isDebug = false, optedIn = true))
        }
    }
}
