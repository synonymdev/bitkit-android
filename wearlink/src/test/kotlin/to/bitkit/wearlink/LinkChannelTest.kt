package to.bitkit.wearlink

import kotlinx.coroutines.test.runTest
import to.bitkit.wearlink.testing.InMemoryLinkKeyStore
import to.bitkit.wearlink.testing.InMemoryRecordStore
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class LinkChannelTest {
    private val pairingId = "0102030405060708"
    private val path = LinkPaths.state(pairingId, LinkPaths.SETTINGS)
    private val keys = InMemoryLinkKeyStore().apply {
        import(LinkKeyStore.alias(pairingId, LinkRole.Phone), ByteArray(32) { 1 })
        import(LinkKeyStore.alias(pairingId, LinkRole.Watch), ByteArray(32) { 2 })
    }

    private fun record(id: String = pairingId) =
        LinkRecord(pairingId = id, peerId = "aa", peerNodeId = "node", peerName = "Peer", pairedAtMs = 1)

    private fun channel(role: LinkRole, keys: InMemoryLinkKeyStore = this.keys, id: String = pairingId) =
        LinkChannel(role, id, keys, RecordCounters(InMemoryRecordStore(record(id)), id))

    private val phone = channel(LinkRole.Phone)
    private val watch = channel(LinkRole.Watch)

    @Test
    fun `the peer opens what was sealed`() = runTest {
        val sealed = phone.seal(path, "body".encodeToByteArray())

        val opened = watch.open(path, sealed.envelope)

        assertContentEquals("body".encodeToByteArray(), opened.body)
        assertEquals(1, opened.counter)
    }

    @Test
    fun `counters rise with every envelope`() = runTest {
        val first = phone.seal(path, ByteArray(1))
        val second = phone.seal(path, ByteArray(1))

        assertEquals(listOf(1L, 2L), listOf(first.counter, second.counter))
    }

    @Test
    fun `an envelope is not taken twice once committed`() = runTest {
        val sealed = phone.seal(path, ByteArray(1))
        watch.commit(path, watch.open(path, sealed.envelope).counter)

        assertFailsWith<LinkError.Rejected> { watch.open(path, sealed.envelope) }
    }

    @Test
    fun `an envelope whose effect was not committed is taken again`() = runTest {
        val sealed = phone.seal(path, ByteArray(1))
        watch.open(path, sealed.envelope)

        assertEquals(1, watch.open(path, sealed.envelope).counter)
    }

    @Test
    fun `an older envelope never replaces a newer one`() = runTest {
        val old = phone.seal(path, "quickpay on".encodeToByteArray())
        val new = phone.seal(path, "quickpay off".encodeToByteArray())
        watch.commit(path, watch.open(path, new.envelope).counter)

        assertFailsWith<LinkError.Rejected> { watch.open(path, old.envelope) }
    }

    @Test
    fun `an envelope does not open at another path`() = runTest {
        val sealed = phone.seal(path, ByteArray(1))

        val other = LinkPaths.state(pairingId, LinkPaths.CONTROL)

        assertFailsWith<LinkError.Rejected> { watch.open(other, sealed.envelope) }
    }

    @Test
    fun `an envelope is not reflected to its writer`() = runTest {
        val sealed = phone.seal(path, ByteArray(1))

        assertFailsWith<LinkError.Rejected> { phone.open(path, sealed.envelope) }
    }

    @Test
    fun `an altered envelope is refused, header or body`() = runTest {
        val sealed = phone.seal(path, ByteArray(4)).envelope

        for (index in listOf(4, 5, 8, 20, sealed.lastIndex)) {
            val altered = sealed.copyOf().also { it[index] = (it[index] + 1).toByte() }
            assertFailsWith<LinkError.Rejected> { watch.open(path, altered) }
        }
    }

    @Test
    fun `an envelope with a raised counter is refused`() = runTest {
        val sealed = phone.seal(path, ByteArray(4)).envelope
        val counterEnd = 4 + 2 + Handshake.PAIRING_ID_BYTES + Long.SIZE_BYTES - 1
        sealed[counterEnd] = 9

        assertFailsWith<LinkError.Rejected> { watch.open(path, sealed) }
    }

    @Test
    fun `an envelope of an earlier pairing is refused`() = runTest {
        val otherId = "1112131415161718"
        val otherKeys = InMemoryLinkKeyStore().apply {
            import(LinkKeyStore.alias(otherId, LinkRole.Phone), ByteArray(32) { 1 })
        }
        val earlier = channel(LinkRole.Phone, otherKeys, otherId)
        val sealed = earlier.seal(path, ByteArray(1))

        assertFailsWith<LinkError.Rejected> { watch.open(path, sealed.envelope) }
    }

    @Test
    fun `an envelope under the same id and other keys is refused`() = runTest {
        val otherKeys = InMemoryLinkKeyStore().apply {
            import(LinkKeyStore.alias(pairingId, LinkRole.Phone), ByteArray(32) { 9 })
        }
        val forged = channel(LinkRole.Phone, otherKeys)

        assertFailsWith<LinkError.Rejected> { watch.open(path, forged.seal(path, ByteArray(1)).envelope) }
    }

    @Test
    fun `nothing is sealed without the pairing's record`() = runTest {
        val orphan = LinkChannel(LinkRole.Phone, pairingId, keys, RecordCounters(InMemoryRecordStore(), pairingId))

        assertFailsWith<LinkError.NotPaired> { orphan.seal(path, ByteArray(1)) }
    }
}
