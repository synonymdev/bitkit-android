package to.bitkit.wear.ui

import org.junit.Test
import to.bitkit.wear.data.SendMonitor
import to.bitkit.wear.nfc.NfcTapFilter
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** What a link or a tapped tag may open, decided for the process and not for one activity. */
class LaunchGateTest {
    private var time = 0L
    private val sendMonitor = SendMonitor()
    private val sut = LaunchGate(NfcTapFilter { time }, sendMonitor)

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

    private companion object {
        val SEND = LaunchRequest.Send("lightning:lnbcrt1invoice")
        val OTHER = LaunchRequest.Send("lightning:lnbcrt1other")
    }
}
