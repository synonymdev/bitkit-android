package to.bitkit.models

import org.junit.Test
import to.bitkit.services.toLdkNetwork
import kotlin.test.assertEquals
import org.lightningdevkit.ldknode.Network as LdkNetwork

class NetworkTest {
    /** Storage paths, VSS store ids, backup keys and saved records hold these names. */
    @Test
    fun `names are the ones already saved on devices`() {
        assertEquals(listOf("BITCOIN", "TESTNET", "SIGNET", "REGTEST"), Network.entries.map { it.name })
        assertEquals(LdkNetwork.entries.map { it.name }, Network.entries.map { it.toString() })
    }

    @Test
    fun `each network opens the node on the network of the same name`() {
        assertEquals(Network.entries.map { it.name }, Network.entries.map { it.toLdkNetwork().name })
    }
}
