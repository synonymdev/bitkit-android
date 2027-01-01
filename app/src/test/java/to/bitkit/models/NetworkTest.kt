package to.bitkit.models

import org.junit.Test
import kotlin.test.assertEquals

class NetworkTest {
    /** Storage paths, VSS store ids, backup keys and saved records hold these names. */
    @Test
    fun `names are the ones already saved on devices`() {
        assertEquals(listOf("BITCOIN", "TESTNET", "SIGNET", "REGTEST"), Network.entries.map { it.name })
        assertEquals(listOf("BITCOIN", "TESTNET", "SIGNET", "REGTEST"), Network.entries.map { it.toString() })
    }
}
