package to.bitkit.wearlink

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class LinkGuardsTest {
    private companion object {
        val HASH_A = "aa".repeat(32)
        val HASH_B = "bb".repeat(32)
        const val NOW = 1_000_000L
    }

    private suspend fun TestScope.paired(harness: LinkHarness = LinkHarness(backgroundScope)): LinkHarness {
        val watchSession = harness.watchPairing()
        val phoneSession = harness.phonePairing()
        val watch = async { watchSession.run() }
        val phone = async { phoneSession.run() }
        phoneSession.state.first { it is PairingState.Code }
        watchSession.state.first { it is PairingState.Code }
        watchSession.confirmShown()
        phoneSession.confirmShown(isAuthenticated = true)
        harness.phoneLink.onPaired(phone.await())
        harness.watchLink.onPaired(watch.await())
        runCurrent()
        return harness
    }

    // region documents over the link

    @Test
    fun `each side's invoices reach the other`() = runTest {
        val harness = paired()

        harness.phoneLink.publishInvoices(listOf(PeerInvoice(HASH_A, NOW)))
        harness.watchLink.publishInvoices(listOf(PeerInvoice(HASH_B.uppercase(), NOW + 1)))
        runCurrent()

        assertEquals(listOf(PeerInvoice(HASH_A, NOW)), harness.watchPeer.invoices)
        assertEquals(listOf(PeerInvoice(HASH_B, NOW + 1)), harness.phonePeer.invoices)
    }

    @Test
    fun `quickpay counts and open sends reach the other side`() = runTest {
        val harness = paired()
        val send = OpenSend("key-0", paymentHash = HASH_A, expiresAtSecs = NOW, startedAtSecs = NOW - 5)

        harness.watchLink.publishQuickPay(QuickPayDoc("2026-11-28", 250))
        harness.watchLink.publishSends(listOf(send))
        harness.phoneLink.publishQuickPay(QuickPayDoc("2026-11-28", 100))
        runCurrent()

        assertEquals(QuickPayDoc("2026-11-28", 250), harness.phonePeer.quickPay)
        assertEquals(listOf(send), harness.phonePeer.sends)
        assertEquals(QuickPayDoc("2026-11-28", 100), harness.watchPeer.quickPay)
    }

    @Test
    fun `a lower count replaces a higher one, as a release on the writer publishes`() = runTest {
        val harness = paired()

        harness.watchLink.publishQuickPay(QuickPayDoc("2026-11-28", 250))
        harness.watchLink.publishQuickPay(QuickPayDoc("2026-11-28", 50))
        runCurrent()

        assertEquals(50, harness.phonePeer.quickPay?.spentCents)
    }

    @Test
    fun `a replayed older count never replaces a newer one`() = runTest {
        val harness = paired()
        harness.watchLink.publishQuickPay(QuickPayDoc("2026-11-28", 500))
        runCurrent()
        val older = harness.network.sent.last { it.path.endsWith(LinkPaths.guard(LinkRole.Watch, LinkGuards.QUICKPAY)) }
        harness.watchLink.publishQuickPay(QuickPayDoc("2026-11-28", 0))
        runCurrent()

        harness.network.replay(older)
        runCurrent()

        assertEquals(0, harness.phonePeer.quickPay?.spentCents)
    }

    @Test
    fun `guard documents are encrypted on the carrier`() = runTest {
        val harness = paired()

        harness.watchLink.publishSends(listOf(OpenSend("key-secret-0", paymentHash = HASH_A)))
        harness.phoneLink.publishInvoices(listOf(PeerInvoice(HASH_A, NOW)))
        runCurrent()

        val key = "key-secret-0".encodeToByteArray().toHex()
        assertTrue(harness.network.sent.none { HASH_A in it.payload.toHex() || key in it.payload.toHex() })
    }

    @Test
    fun `a document the phone wrote is never taken by the phone as the watch's`() = runTest {
        val harness = paired()
        harness.phoneLink.publishQuickPay(QuickPayDoc("2026-11-28", 999))
        runCurrent()
        val own = harness.network.sent.last { it.path.endsWith(LinkPaths.guard(LinkRole.Phone, LinkGuards.QUICKPAY)) }
        val reflected = own.path.replace("p2w/", "w2p/")

        runCatching { harness.phoneLink.onPacket(LinkPacket(harness.network.watch.nodeId, reflected, own.payload)) }

        assertNull(harness.phonePeer.quickPay)
    }

    @Test
    fun `a watch that noted the pairing first hears when the phone has, to publish its guards again`() = runTest {
        val harness = LinkHarness(backgroundScope)
        val watchSession = harness.watchPairing()
        val phoneSession = harness.phonePairing()
        val watch = async { watchSession.run() }
        val phone = async { phoneSession.run() }
        phoneSession.state.first { it is PairingState.Code }
        watchSession.state.first { it is PairingState.Code }
        watchSession.confirmShown()
        phoneSession.confirmShown(isAuthenticated = true)
        harness.watchLink.onPaired(watch.await())
        harness.watchLink.publishQuickPay(QuickPayDoc("2026-11-28", 70))
        runCurrent()
        assertNull(harness.phonePeer.quickPay)

        harness.phoneLink.onPaired(phone.await())
        runCurrent()

        assertEquals(1, harness.phonePaired)
    }

    @Test
    fun `nothing is published without a pairing`() = runTest {
        val harness = LinkHarness(backgroundScope)

        harness.watchLink.publishQuickPay(QuickPayDoc("2026-11-28", 1))
        harness.phoneLink.publishSends(emptyList())

        assertTrue(harness.network.sent.isEmpty())
    }

    @Test
    fun `unpair clears the peer's count and sends on both sides`() = runTest {
        val harness = paired()
        harness.watchLink.publishQuickPay(QuickPayDoc("2026-11-28", 250))
        harness.phoneLink.publishQuickPay(QuickPayDoc("2026-11-28", 100))
        runCurrent()

        harness.watchLink.unpair()
        runCurrent()

        assertNull(harness.phonePeer.quickPay)
        assertNull(harness.watchPeer.quickPay)
        assertTrue(harness.phonePeer.clears >= 1)
        assertTrue(harness.watchPeer.clears >= 1)
    }

    @Test
    fun `pairing again clears what the earlier pairing's peer said`() = runTest {
        val harness = paired()
        harness.watchLink.publishQuickPay(QuickPayDoc("2026-11-28", 250))
        runCurrent()
        assertNotNull(harness.phonePeer.quickPay)

        paired(harness)

        assertNull(harness.phonePeer.quickPay)
    }

    @Test
    fun `a malformed count is refused`() = runTest {
        val harness = paired()

        harness.watchLink.publishQuickPay(QuickPayDoc("2026-11-28", -5))
        runCurrent()

        assertNull(harness.phonePeer.quickPay)
        assertTrue(harness.phoneErrors.any { it is LinkError.Malformed })
    }

    // endregion

    // region invoices document

    @Test
    fun `invoices encode the newest thousand in 40 bytes each, and decode back`() {
        val invoices = List(InvoicesDoc.MAX_INVOICES + 5) { PeerInvoice("%064x".format(it), it.toLong()) }

        val body = InvoicesDoc(invoices).encode()
        val decoded = InvoicesDoc.decode(body).invoices

        assertEquals(4 + InvoicesDoc.MAX_INVOICES * 40, body.size)
        assertEquals(InvoicesDoc.MAX_INVOICES, decoded.size)
        assertEquals(invoices.drop(5).reversed(), decoded)
    }

    @Test
    fun `an invoice whose hash is not 32 bytes of hex is left out`() {
        val doc = InvoicesDoc(listOf(PeerInvoice("abc", 1), PeerInvoice("zz".repeat(32), 1), PeerInvoice(HASH_A, 2)))

        assertEquals(listOf(PeerInvoice(HASH_A, 2)), InvoicesDoc.decode(doc.encode()).invoices)
    }

    @Test
    fun `an invoices document with a wrong count or trailing bytes is malformed`() {
        val body = InvoicesDoc(listOf(PeerInvoice(HASH_A, 1))).encode()

        assertFailsWith<LinkError.Malformed> { InvoicesDoc.decode(body + 0) }
        assertFailsWith<LinkError.Malformed> { InvoicesDoc.decode(body.copyOf(body.size - 1)) }
        assertFailsWith<LinkError.Malformed> { InvoicesDoc.decode(byteArrayOf(0x7f, 0, 0, 0)) }
    }

    // endregion

    // region rules

    @Test
    fun `the peer's cents count only on the reader's own day`() {
        val peer = QuickPayDoc("2026-11-28", 300)

        assertEquals(300, LinkGuards.peerCents(peer, "2026-11-28"))
        assertEquals(0, LinkGuards.peerCents(peer, "2026-11-29"))
        assertEquals(0, LinkGuards.peerCents(null, "2026-11-28"))
        assertEquals(LinkGuards.MAX_CENTS, LinkGuards.peerCents(peer.copy(spentCents = Long.MAX_VALUE), peer.dayKey))
    }

    @Test
    fun `a peer's open send of the invoice is pending, in either case of its hash`() {
        val send = OpenSend("key-0", paymentHash = HASH_A.uppercase(), expiresAtSecs = NOW)

        assertEquals(send, LinkGuards.pendingSend(listOf(send), HASH_A, emptySet(), NOW))
        assertNull(LinkGuards.pendingSend(listOf(send), HASH_B, emptySet(), NOW))
    }

    @Test
    fun `a peer's send whose attempt Spark lists failed is not pending`() {
        val send = OpenSend("key-0", paymentHash = HASH_A, expiresAtSecs = NOW)

        assertNull(LinkGuards.pendingSend(listOf(send), HASH_A, setOf("key-0"), NOW))
        assertEquals(send, LinkGuards.pendingSend(listOf(send), HASH_A, setOf("key-1"), NOW))
    }

    @Test
    fun `a peer's send stays pending until a day past its invoice's expiry`() {
        val send = OpenSend("key-0", paymentHash = HASH_A, expiresAtSecs = NOW)
        val dayAfter = NOW + LinkGuards.EXPIRED_KEPT_SECS

        assertEquals(send, LinkGuards.pendingSend(listOf(send), HASH_A, emptySet(), dayAfter - 1))
        assertNull(LinkGuards.pendingSend(listOf(send), HASH_A, emptySet(), dayAfter))
    }

    @Test
    fun `a peer's transfer keys are found by payee in either case`() {
        val sends = listOf(
            OpenSend("t-1", sparkPayee = "02ab"),
            OpenSend("t-2", sparkPayee = "02cd"),
            OpenSend("i-1", paymentHash = HASH_A),
        )

        assertEquals(listOf("t-1"), LinkGuards.transferKeys(sends, "02AB"))
    }

    // endregion
}
