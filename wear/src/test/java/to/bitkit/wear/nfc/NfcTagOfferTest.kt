package to.bitkit.wear.nfc

import org.junit.After
import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NfcTagOfferTest {
    private val route = FakeTagRoute()
    private val sut = NfcTagOffer(route)
    private val reader = Type4TagEmulator(NfcTagEmitter::currentMessage)

    @After
    fun tearDown() {
        sut.stop()
    }

    @Test
    fun `nothing is offered before start`() {
        assertFalse(sut.isOffered)
        assertNull(NfcTagEmitter.currentMessage())
        assertNull(read())
    }

    @Test
    fun `a started offer serves its request to a reader, as one uri record`() {
        assertTrue(sut.start(URI))

        assertTrue(sut.isOffered)
        assertEquals(1, route.opens)
        assertContentEquals(NdefCodec.encodeUriMessage(URI), NfcTagEmitter.currentMessage())
        assertEquals(listOf(URI), read())
    }

    @Test
    fun `a stopped offer serves nothing and closes the route`() {
        sut.start(URI)

        sut.stop()

        assertFalse(sut.isOffered)
        assertNull(NfcTagEmitter.currentMessage())
        assertNull(read())
        assertEquals(1, route.closes)
    }

    @Test
    fun `a reader that selected the tag is served nothing more once the offer stops`() {
        sut.start(URI)
        reader.process(SELECT_APP)
        reader.process(SELECT_NDEF)

        sut.stop()

        assertContentEquals(Type4TagEmulator.SW_FILE_NOT_FOUND, reader.process(READ_LENGTH))
    }

    @Test
    fun `an offer whose route cannot be opened publishes nothing`() {
        route.canOpen = false

        assertFalse(sut.start(URI))

        assertFalse(sut.isOffered)
        assertNull(NfcTagEmitter.currentMessage())
        assertEquals(0, route.closes)
    }

    @Test
    fun `starting again replaces the request`() {
        sut.start(URI)

        assertTrue(sut.start(OTHER_URI))

        assertEquals(listOf(OTHER_URI), read())
        sut.stop()
        assertNull(NfcTagEmitter.currentMessage())
    }

    @Test
    fun `stopping twice closes the route once`() {
        sut.start(URI)

        sut.stop()
        sut.stop()

        assertEquals(1, route.closes)
    }

    @Test
    fun `an older offer that stops leaves a newer one, and its route, alone`() {
        val newerRoute = FakeTagRoute()
        val newer = NfcTagOffer(newerRoute)
        sut.start(URI)
        newer.start(OTHER_URI)

        sut.stop()

        assertEquals(0, route.closes)
        assertEquals(listOf(OTHER_URI), read())
        newer.stop()
        assertEquals(1, newerRoute.closes)
        assertNull(NfcTagEmitter.currentMessage())
    }

    @Test
    fun `a revoked request is served no more, and its offer still closes the route when it stops`() {
        sut.start(URI)

        NfcTagEmitter.revoke(URI)
        assertNull(read())

        sut.stop()
        assertEquals(1, route.closes)
    }

    /** What a reader gets from the tag over the standard read sequence, or null when it finds no tag. */
    private fun read(): List<String>? {
        reader.reset()
        if (!reader.process(SELECT_APP).contentEquals(Type4TagEmulator.SW_OK)) return null
        if (!reader.process(SELECT_NDEF).contentEquals(Type4TagEmulator.SW_OK)) return null
        val length = reader.process(READ_LENGTH)
        val size = ((length[0].toInt() and 0xFF) shl 8) or (length[1].toInt() and 0xFF)
        val message = reader.process(byteArrayOf(0x00, 0xB0.toByte(), 0x00, 0x02, size.toByte())).copyOf(size)
        return NdefCodec.decodeTexts(message)
    }

    private class FakeTagRoute : TagRoute {
        var canOpen = true
        var opens = 0
        var closes = 0

        override fun open(): Boolean {
            opens++
            return canOpen
        }

        override fun close() {
            closes++
        }
    }

    private companion object {
        const val URI = "lightning:lnbcrt1invoice"
        const val OTHER_URI = "lightning:lnbcrt1other"
        val SELECT_APP = byteArrayOf(0x00, 0xA4.toByte(), 0x04, 0x00, 0x07) + Type4TagEmulator.NDEF_AID + 0x00
        val SELECT_NDEF = byteArrayOf(0x00, 0xA4.toByte(), 0x00, 0x0C, 0x02, 0xE1.toByte(), 0x04)
        val READ_LENGTH = byteArrayOf(0x00, 0xB0.toByte(), 0x00, 0x00, 0x02)
    }
}
