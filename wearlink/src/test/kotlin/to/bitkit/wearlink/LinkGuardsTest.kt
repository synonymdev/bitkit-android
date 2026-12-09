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
import kotlin.test.assertFalse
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
    fun `the watch's first status of a pairing tells the phone app once, to publish its guards again`() = runTest {
        val harness = paired()
        assertEquals(1, harness.watchPaired)
        assertEquals(0, harness.missedSettings)

        harness.phoneLink.publishSettings(SettingsDoc(changedAtMs = harness.now))
        runCurrent()

        assertEquals(1, harness.appliedSettings.size)
        assertEquals(1, harness.watchPaired)

        paired(harness)

        assertEquals(2, harness.watchPaired)
    }

    @Test
    fun `an invoice expiry far ahead and a send start in the future are cut to the reader's clock on arrival`() =
        runTest {
            val harness = paired()
            val nowSecs = harness.now / 1_000
            val horizon = nowSecs + LinkGuards.MAX_EXPIRY_AHEAD_SECS
            val send = OpenSend("key-0", HASH_A, expiresAtSecs = Long.MAX_VALUE, startedAtSecs = nowSecs + 9_000)

            val watchInvoices = listOf(PeerInvoice(HASH_A, Long.MAX_VALUE), PeerInvoice(HASH_B, nowSecs + 60))

            harness.watchLink.publishInvoices(watchInvoices)
            harness.watchLink.publishSends(listOf(send, OpenSend("key-1", HASH_B, startedAtSecs = -5)))
            harness.phoneLink.publishInvoices(listOf(PeerInvoice(HASH_A, horizon + 1)))
            runCurrent()

            assertEquals(
                listOf(PeerInvoice(HASH_A, horizon), PeerInvoice(HASH_B, nowSecs + 60)),
                harness.phonePeer.invoices,
            )
            assertEquals(
                listOf(
                    OpenSend("key-0", HASH_A, expiresAtSecs = Long.MAX_VALUE, startedAtSecs = nowSecs),
                    OpenSend("key-1", HASH_B, startedAtSecs = 0),
                ),
                harness.phonePeer.sends,
            )
            assertEquals(listOf(PeerInvoice(HASH_A, horizon)), harness.watchPeer.invoices)
        }

    @Test
    fun `nothing is published without a pairing`() = runTest {
        val harness = LinkHarness(backgroundScope)

        harness.watchLink.publishQuickPay(QuickPayDoc("2026-11-28", 1))
        harness.phoneLink.publishSends(emptyList())

        assertTrue(harness.network.sent.isEmpty())
    }

    @Test
    fun `unpair clears the peer's invoices, count and sends on both sides`() = runTest {
        val harness = paired()
        harness.watchLink.publishInvoices(listOf(PeerInvoice(HASH_A, harness.now / 1_000 + 60)))
        harness.phoneLink.publishInvoices(listOf(PeerInvoice(HASH_B, harness.now / 1_000 + 60)))
        harness.watchLink.publishQuickPay(QuickPayDoc("2026-11-28", 250))
        harness.phoneLink.publishQuickPay(QuickPayDoc("2026-11-28", 100))
        runCurrent()

        harness.watchLink.unpair()
        runCurrent()

        assertNull(harness.phonePeer.invoices)
        assertNull(harness.watchPeer.invoices)
        assertNull(harness.phonePeer.quickPay)
        assertNull(harness.watchPeer.quickPay)
        assertTrue(harness.phonePeer.clears >= 1)
        assertTrue(harness.watchPeer.clears >= 1)
    }

    @Test
    fun `a peer state that cannot be cleared does not stop the unpair on either side`() = runTest {
        val harness = paired()
        harness.phonePeer.clearFailure = IllegalStateException("disk")
        harness.watchPeer.clearFailure = IllegalStateException("disk")
        harness.watchLink.publishQuickPay(QuickPayDoc("2026-11-28", 250))
        runCurrent()

        harness.watchLink.unpair()
        runCurrent()

        assertNull(harness.watchStore.load())
        assertNull(harness.phoneStore.load())
        assertEquals(1, harness.unpairs)
        assertTrue(harness.watchKeys.keys.isEmpty())
        assertTrue(harness.phoneKeys.keys.isEmpty())
        // The carrier delivers what it still stores at a reconnect: the watch's guard document is no longer there.
        val guard = LinkPaths.guard(LinkRole.Watch, LinkGuards.QUICKPAY)
        val sentBefore = harness.network.sent.count { it.path.endsWith(guard) }
        harness.network.reconnect()
        runCurrent()
        assertEquals(sentBefore, harness.network.sent.count { it.path.endsWith(guard) })
    }

    @Test
    fun `a peer state that cannot be cleared does not stop a new pairing, which clears it`() = runTest {
        val harness = LinkHarness(backgroundScope)
        harness.phonePeer.quickPay = QuickPayDoc("2026-11-28", 250)
        harness.watchPeer.clearFailure = IllegalStateException("disk")

        paired(harness)

        assertNull(harness.phonePeer.quickPay)
        assertNotNull(harness.watchStore.load())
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
    fun `a device without a count publishes one of no day, which replaces a stale count and counts for nothing`() =
        runTest {
            val harness = paired()
            harness.phonePeer.quickPay = QuickPayDoc("2026-11-28", 250)

            harness.watchLink.publishQuickPay(null)
            runCurrent()

            assertEquals(QuickPayDoc(LinkGuards.NO_DAY, 0), harness.phonePeer.quickPay)
            assertEquals(0, LinkGuards.peerCents(harness.phonePeer.quickPay, "2026-11-28"))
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
    fun `invoices encode the thousand that expire last in 40 bytes each, and decode back`() {
        val invoices = List(InvoicesDoc.MAX_INVOICES + 5) { PeerInvoice("%064x".format(it), it.toLong()) }

        val body = InvoicesDoc(invoices).encode()
        val decoded = InvoicesDoc.decode(body).invoices

        assertEquals(1 + 4 + InvoicesDoc.MAX_INVOICES * 40, body.size)
        assertEquals(InvoicesDoc.FORMAT, body.first().toInt())
        assertEquals(InvoicesDoc.MAX_INVOICES, decoded.size)
        assertEquals(invoices.drop(5).reversed(), decoded)
    }

    @Test
    fun `an invoice whose hash is not 32 bytes of hex is left out`() {
        val doc = InvoicesDoc(listOf(PeerInvoice("abc", 1), PeerInvoice("zz".repeat(32), 1), PeerInvoice(HASH_A, 2)))

        assertEquals(listOf(PeerInvoice(HASH_A, 2)), InvoicesDoc.decode(doc.encode()).invoices)
    }

    @Test
    fun `an invoices document of another format, with a wrong count or cut short is malformed`() {
        val body = InvoicesDoc(listOf(PeerInvoice(HASH_A, 1))).encode()

        assertFailsWith<LinkError.Malformed> { InvoicesDoc.decode(byteArrayOf(2) + body.drop(1)) }
        assertFailsWith<LinkError.Malformed> { InvoicesDoc.decode(body.copyOf(body.size - 1)) }
        assertFailsWith<LinkError.Malformed> { InvoicesDoc.decode(byteArrayOf(1, 0x7f, 0, 0, 0)) }
        assertFailsWith<LinkError.Malformed> { InvoicesDoc.decode(byteArrayOf()) }
    }

    @Test
    fun `what a later build adds after the invoices is ignored`() {
        val body = InvoicesDoc(listOf(PeerInvoice(HASH_A, 1))).encode()

        assertEquals(listOf(PeerInvoice(HASH_A, 1)), InvoicesDoc.decode(body + byteArrayOf(7, 7, 7)).invoices)
    }

    // endregion

    // region sends document

    @Test
    fun `a sends document with too many sends or an oversized field is malformed`() {
        val sends = List(SendsDoc.MAX_SENDS) { OpenSend("key-$it", HASH_A) }
        val long = "a".repeat(201)

        assertEquals(sends, SendsDoc(sends).validated().sends)
        assertFailsWith<LinkError.Malformed> { SendsDoc(sends + OpenSend("one-more")).validated() }
        assertFailsWith<LinkError.Malformed> { SendsDoc(listOf(OpenSend(long))).validated() }
        assertFailsWith<LinkError.Malformed> { SendsDoc(listOf(OpenSend("k", paymentHash = long))).validated() }
        assertFailsWith<LinkError.Malformed> { SendsDoc(listOf(OpenSend("k", sparkPayee = long))).validated() }
    }

    @Test
    fun `the newest sends are the ones a document carries`() {
        val sends = List(SendsDoc.MAX_SENDS + 3) { OpenSend("key-$it", startedAtSecs = it.toLong()) }

        val kept = SendsDoc(sends).newest().sends

        assertEquals(SendsDoc.MAX_SENDS, kept.size)
        assertEquals(sends.drop(3).reversed(), kept)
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
    fun `a paired peer's count that has not arrived fills the day, and no pairing counts nothing`() {
        val day = "2026-11-28"

        assertEquals(LinkGuards.MAX_CENTS, LinkGuards.pairedPeerCents(isPaired = true, peer = null, dayKey = day))
        assertEquals(0, LinkGuards.pairedPeerCents(isPaired = false, peer = null, dayKey = day))
        assertEquals(0, LinkGuards.pairedPeerCents(isPaired = true, QuickPayDoc(LinkGuards.NO_DAY, 0), day))
        assertEquals(300, LinkGuards.pairedPeerCents(isPaired = true, QuickPayDoc(day, 300), day))
    }

    @Test
    fun `a peer's open send of the invoice is pending, in either case of its hash`() {
        val send = OpenSend("key-0", paymentHash = HASH_A.uppercase(), expiresAtSecs = NOW, startedAtSecs = NOW)

        assertEquals(send, LinkGuards.pendingSend(listOf(send), HASH_A, emptySet(), NOW))
        assertNull(LinkGuards.pendingSend(listOf(send), HASH_B, emptySet(), NOW))
    }

    @Test
    fun `a peer's send whose attempt Spark lists failed is not pending`() {
        val send = OpenSend("key-0", paymentHash = HASH_A, expiresAtSecs = NOW, startedAtSecs = NOW)

        assertNull(LinkGuards.pendingSend(listOf(send), HASH_A, setOf("key-0"), NOW))
        assertEquals(send, LinkGuards.pendingSend(listOf(send), HASH_A, setOf("key-1"), NOW))
    }

    @Test
    fun `a peer's send that Spark never listed stops holding five minutes after its start`() {
        val send = OpenSend("key-0", paymentHash = HASH_A, expiresAtSecs = NOW + 3_600, startedAtSecs = NOW)
        val held = NOW + LinkGuards.OPEN_SEND_HOLD_SECS

        assertEquals(300, LinkGuards.OPEN_SEND_HOLD_SECS)
        assertEquals(send, LinkGuards.pendingSend(listOf(send), HASH_A, emptySet(), held - 1))
        assertNull(LinkGuards.pendingSend(listOf(send), HASH_A, emptySet(), held))
        assertNull(LinkGuards.pendingSend(listOf(send.copy(startedAtSecs = 0)), HASH_A, emptySet(), NOW))
    }

    @Test
    fun `a fresh peer's send is pending whatever its invoice's expiry`() {
        val open = OpenSend("key-0", paymentHash = HASH_A, expiresAtSecs = null, startedAtSecs = NOW)

        listOf(open, open.copy(expiresAtSecs = Long.MAX_VALUE), open.copy(expiresAtSecs = 0)).forEach { send ->
            assertEquals(send, LinkGuards.pendingSend(listOf(send), HASH_A, emptySet(), NOW))
        }
    }

    @Test
    fun `a peer's send that started after the reader's now, as when its clock went back, is stale`() {
        val send = OpenSend("key-0", paymentHash = HASH_A, startedAtSecs = NOW)

        assertFalse(LinkGuards.isStale(send, NOW))
        assertTrue(LinkGuards.isStale(send, NOW - 1))
        assertNull(LinkGuards.pendingSend(listOf(send), HASH_A, emptySet(), NOW - 86_400))
    }

    @Test
    fun `a send the peer lists again keeps its earlier start, and a new one takes its own`() {
        val stored = listOf(OpenSend("key-0", HASH_A, startedAtSecs = NOW), OpenSend("key-9", HASH_B))
        val arrived = listOf(
            OpenSend("key-0", HASH_A, startedAtSecs = NOW + 60),
            OpenSend("key-1", HASH_B, startedAtSecs = NOW + 60),
        )

        assertEquals(
            listOf(OpenSend("key-0", HASH_A, startedAtSecs = NOW), OpenSend("key-1", HASH_B, startedAtSecs = NOW + 60)),
            LinkGuards.keptStarts(arrived, stored),
        )
        assertEquals(
            listOf(OpenSend("key-0", HASH_A, startedAtSecs = NOW - 5)),
            LinkGuards.keptStarts(listOf(OpenSend("key-0", HASH_A, startedAtSecs = NOW - 5)), stored),
        )
    }

    @Test
    fun `a peer's transfers are found by payee in either case, and go stale like its sends`() {
        val sends = listOf(
            OpenSend("t-1", sparkPayee = "02ab", startedAtSecs = NOW),
            OpenSend("t-2", sparkPayee = "02cd", startedAtSecs = NOW),
            OpenSend("i-1", paymentHash = HASH_A, startedAtSecs = NOW),
        )

        val found = LinkGuards.transfers(sends, "02AB")

        assertEquals(listOf("t-1"), found.map { it.key })
        assertFalse(LinkGuards.isStale(found.single(), NOW + LinkGuards.OPEN_SEND_HOLD_SECS - 1))
        assertTrue(LinkGuards.isStale(found.single(), NOW + LinkGuards.OPEN_SEND_HOLD_SECS))
    }

    // endregion
}
