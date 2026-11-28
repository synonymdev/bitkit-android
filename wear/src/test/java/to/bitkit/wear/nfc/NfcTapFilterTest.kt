package to.bitkit.wear.nfc

import org.junit.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NfcTapFilterTest {
    private var time = 0L
    private val sut = NfcTapFilter { time }

    @Test
    fun `the filter is one for the process, so a repeat is dropped whichever activity it reaches`() {
        assertTrue(NfcTapFilter::class.java.isAnnotationPresent(javax.inject.Singleton::class.java))
    }

    @Test
    fun `the first tap is new`() {
        assertTrue(sut.isNew(REQUEST))
    }

    @Test
    fun `the same request again within the window is a repeat`() {
        sut.isNew(REQUEST)
        time += NfcTapFilter.REPEAT_WINDOW.inWholeMilliseconds - 1

        assertFalse(sut.isNew(REQUEST))
    }

    @Test
    fun `a watch held on the tag keeps getting repeats, however long`() {
        sut.isNew(REQUEST)
        repeat(20) {
            time += 1_000
            assertFalse(sut.isNew(REQUEST))
        }
    }

    @Test
    fun `the same request is a new tap once the window passed without it`() {
        sut.isNew(REQUEST)
        time += 1_000
        sut.isNew(REQUEST)
        time += NfcTapFilter.REPEAT_WINDOW.inWholeMilliseconds

        assertTrue(sut.isNew(REQUEST))
    }

    @Test
    fun `another request is a new tap at once`() {
        sut.isNew(REQUEST)

        assertTrue(sut.isNew("lightning:lnbcrt1other"))
        assertTrue(sut.isNew(REQUEST))
    }

    private companion object {
        const val REQUEST = "lightning:lnbcrt1invoice"
    }
}
