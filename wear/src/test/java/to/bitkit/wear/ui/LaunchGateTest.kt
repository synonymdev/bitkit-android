package to.bitkit.wear.ui

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test
import to.bitkit.wear.data.HandoffStore
import to.bitkit.wear.data.SendMonitor
import to.bitkit.wear.nfc.NfcTapFilter
import to.bitkit.wearlink.HandoffInbox
import to.bitkit.wearlink.PayRequestDoc
import to.bitkit.wearlink.PayResult
import to.bitkit.wearlink.PayResultDoc
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** What a link or a tapped tag may open, decided for the process and not for one activity. */
@OptIn(ExperimentalCoroutinesApi::class)
class LaunchGateTest {
    private var time = 0L
    private val sendMonitor = SendMonitor()
    private val handoffs = HandoffStore { time }
    private val sut = LaunchGate(NfcTapFilter { time }, sendMonitor, handoffs)

    @Test
    fun `a link and the tile's request pass`() {
        assertEquals(SEND, sut.admit(SEND))
        assertEquals(LaunchRequest.Receive, sut.admit(LaunchRequest.Receive))
        assertNull(sut.admit(null))
    }

    @Test
    fun `a link is never taken for the repeat of a tap`() {
        assertEquals(SEND, sut.admit(SEND, isTap = true))

        assertEquals(SEND, sut.admit(SEND))
        assertEquals(SEND, sut.admit(SEND))
    }

    @Test
    fun `a tapped tag passes once, and its repeats are dropped whichever activity asks`() {
        assertEquals(SEND, sut.admit(SEND, isTap = true))

        // The gate holds no activity's state: a second activity instance asks the same gate.
        repeat(5) {
            time += 1_000
            assertNull(sut.admit(SEND, isTap = true))
        }
    }

    @Test
    fun `the same tag tapped again after the window passes`() {
        sut.admit(SEND, isTap = true)
        time += NfcTapFilter.REPEAT_WINDOW.inWholeMilliseconds

        assertEquals(SEND, sut.admit(SEND, isTap = true))
    }

    @Test
    fun `another tag passes at once`() {
        sut.admit(SEND, isTap = true)

        assertEquals(OTHER, sut.admit(OTHER, isTap = true))
    }

    @Test
    fun `nothing passes while a send is under way, and it passes again afterwards`() {
        sendMonitor.begin()

        assertNull(sut.admit(SEND))
        assertNull(sut.admit(LaunchRequest.Receive))
        assertNull(sut.admit(OTHER, isTap = true))
        assertNull(sut.admit(null, isTap = true, tapData = "lnurlw:abc"))

        sendMonitor.end()
        assertEquals(SEND, sut.admit(SEND))
    }

    @Test
    fun `a tag dropped during a send stays dropped while the watch rests on it after the send`() {
        sendMonitor.begin()
        assertNull(sut.admit(SEND, isTap = true))
        sendMonitor.end()

        time += 1_000
        assertNull(sut.admit(SEND, isTap = true))
    }

    @Test
    fun `a tag without a payment request the watch takes asks for its refusal, once`() {
        assertEquals(LaunchRequest.TagRefused, sut.admit(null, isTap = true, tapData = "lnurlw:abc"))

        time += 1_000
        assertNull(sut.admit(null, isTap = true, tapData = "lnurlw:abc"))
    }

    @Test
    fun `a tag's intent never opens the receive qr`() {
        assertEquals(LaunchRequest.TagRefused, sut.admit(LaunchRequest.Receive, isTap = true))
    }

    @Test
    fun `a handed-off request opens its send once, never under quickpay`() {
        handoffs.put(PayRequestDoc(ID, INVOICE))

        val admitted = sut.admit(LaunchRequest.Handoff(ID))

        assertEquals(LaunchRequest.Send("lightning:$INVOICE", handoffId = ID), admitted)
        assertEquals(true, (admitted as? LaunchRequest.Send)?.isHandoff)
        assertNull(sut.admit(LaunchRequest.Handoff(ID)))
    }

    @Test
    fun `a handoff link with an id nothing arrived under opens nothing`() {
        assertNull(sut.admit(LaunchRequest.Handoff(ID)))
    }

    @Test
    fun `a handed-off request is not opened a minute after it arrived`() {
        handoffs.put(PayRequestDoc(ID, INVOICE))
        time += HandoffInbox.WINDOW_MS + 1

        assertNull(sut.admit(LaunchRequest.Handoff(ID)))
    }

    @Test
    fun `a handed-off request during a send is dropped and reported busy`() = runTest {
        val dropped = mutableListOf<PayResultDoc>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { handoffs.dropped.collect { dropped += it } }
        handoffs.put(PayRequestDoc(ID, INVOICE))
        sendMonitor.begin()

        assertNull(sut.admit(LaunchRequest.Handoff(ID)))

        assertEquals(listOf(PayResultDoc(ID, PayResult.Busy)), dropped)
        sendMonitor.end()
        assertNull(sut.admit(LaunchRequest.Handoff(ID)))
    }

    @Test
    fun `a handed-off request that is no bolt11 invoice with an amount opens nothing and is refused`() = runTest {
        val dropped = mutableListOf<PayResultDoc>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { handoffs.dropped.collect { dropped += it } }
        handoffs.put(PayRequestDoc(ID, "bitcoin:bcrt1qexample"))
        handoffs.put(PayRequestDoc(OTHER_ID, "lnbcrt1pamountless"))

        assertNull(sut.admit(LaunchRequest.Handoff(ID)))
        assertNull(sut.admit(LaunchRequest.Handoff(OTHER_ID)))

        assertEquals(
            listOf(PayResultDoc(ID, PayResult.Refused), PayResultDoc(OTHER_ID, PayResult.Refused)),
            dropped,
        )
    }

    @Test
    fun `a handed-off request the screens drop is reported, busy for a send and refused otherwise`() = runTest {
        val dropped = mutableListOf<PayResultDoc>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { handoffs.dropped.collect { dropped += it } }
        val handoff = LaunchRequest.Send("lightning:$INVOICE", handoffId = ID)

        sut.onDrop(handoff, isBusy = true)
        sut.onDrop(handoff, isBusy = false)

        assertEquals(listOf(PayResultDoc(ID, PayResult.Busy), PayResultDoc(ID, PayResult.Refused)), dropped)
    }

    @Test
    fun `a dropped request the phone did not hand over is reported to nobody`() = runTest {
        val dropped = mutableListOf<PayResultDoc>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { handoffs.dropped.collect { dropped += it } }

        sut.onDrop(SEND, isBusy = true)
        sut.onDrop(LaunchRequest.Receive, isBusy = false)

        assertEquals(emptyList(), dropped)
    }

    private companion object {
        val SEND = LaunchRequest.Send("lightning:lnbcrt1invoice")
        val OTHER = LaunchRequest.Send("lightning:lnbcrt1other")
        val ID = "ab".repeat(16)
        val OTHER_ID = "cd".repeat(16)
        const val INVOICE = "lnbcrt10u1pinvoice"
    }
}
