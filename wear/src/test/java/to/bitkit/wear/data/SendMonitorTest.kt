package to.bitkit.wear.data

import org.junit.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SendMonitorTest {
    private val sut = SendMonitor()

    @Test
    fun `nothing is under way at first`() {
        assertFalse(sut.isSending.value)
    }

    @Test
    fun `a send is under way from its begin to its end`() {
        sut.begin()
        assertTrue(sut.isSending.value)

        sut.end()
        assertFalse(sut.isSending.value)
    }

    @Test
    fun `two sends are under way until both ended`() {
        sut.begin()
        sut.begin()

        sut.end()
        assertTrue(sut.isSending.value)

        sut.end()
        assertFalse(sut.isSending.value)
    }

    @Test
    fun `an end without a begin leaves nothing under way, and the next send counts`() {
        sut.end()
        assertFalse(sut.isSending.value)

        sut.begin()
        assertTrue(sut.isSending.value)
    }
}
