package to.bitkit.ext

import org.junit.Test
import org.lightningdevkit.ldknode.PeerDetails
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PeerDetailsTest : BaseUnitTest() {

    @Test
    fun `host extension returns host part of address`() {
        val peer = PeerDetails(
            nodeId = "node123",
            address = "example.com:9735",
            isConnected = false,
            isPersisted = false,
        )

        assertEquals("example.com", peer.host)
    }

    @Test
    fun `port extension returns port part of address`() {
        val peer = PeerDetails(
            nodeId = "node123",
            address = "example.com:9735",
            isConnected = false,
            isPersisted = false,
        )

        assertEquals("9735", peer.port)
    }

    @Test
    fun `uri extension returns full connection string`() {
        val peer = PeerDetails(
            nodeId = "node123",
            address = "example.com:9735",
            isConnected = false,
            isPersisted = false,
        )

        assertEquals("node123@example.com:9735", peer.uri)
    }

    @Test
    fun `parse correctly parses full connection string`() {
        val uri = "028a8910b0048630d4eb17af25668cdd7ea6f2d8ae20956e7a06e2ae46ebcb69fc@34.65.86.104:9400"

        val peer = PeerDetails.of(uri)

        assertEquals("028a8910b0048630d4eb17af25668cdd7ea6f2d8ae20956e7a06e2ae46ebcb69fc", peer.nodeId)
        assertEquals("34.65.86.104:9400", peer.address)
        assertFalse(peer.isConnected)
        assertFalse(peer.isPersisted)
    }

    @Test
    fun `parse throws on invalid uri without at symbol`() {
        val invalidUri = "node123example.com:9735"

        val exception = assertFailsWith<IllegalArgumentException> {
            PeerDetails.of(invalidUri)
        }

        assertTrue(exception.message!!.contains("Invalid uri format"))
    }

    @Test
    fun `parse throws on invalid uri without port`() {
        val invalidUri = "node123@example.com"

        val exception = assertFailsWith<IllegalArgumentException> {
            PeerDetails.of(invalidUri)
        }

        assertTrue(exception.message!!.contains("Invalid uri format"))
    }

    @Test
    fun `from creates PeerDetails with correct values`() {
        val peer = PeerDetails.of(
            nodeId = "node123",
            host = "example.com",
            port = "9735",
        )

        assertEquals("node123", peer.nodeId)
        assertEquals("example.com:9735", peer.address)
        assertFalse(peer.isConnected)
        assertFalse(peer.isPersisted)
    }
}
