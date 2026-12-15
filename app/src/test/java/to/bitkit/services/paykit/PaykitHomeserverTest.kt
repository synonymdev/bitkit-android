package to.bitkit.services.paykit

import com.synonym.bitkitcore.PubkyException
import com.synonym.paykit.HomeserverException
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class PaykitHomeserverTest {
    @Test
    fun `a read over the size limit is too large and other invalid input is refused`() {
        val tooLarge = PaykitHomeserver.readError(
            PubkyException.InvalidInput("fetch Pubky file: response exceeds 5242880 bytes"),
        )
        assertEquals(PaykitHomeserver.MAX_READ_BYTES, assertIs<HomeserverException.TooLarge>(tooLarge).limit)

        val malformed = PaykitHomeserver.readError(PubkyException.InvalidInput("Invalid Pubky path"))
        assertIs<HomeserverException.Refused>(malformed)
    }
}
