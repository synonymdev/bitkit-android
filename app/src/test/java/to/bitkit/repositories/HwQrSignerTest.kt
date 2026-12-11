package to.bitkit.repositories

import com.synonym.bitkitcore.JadeException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class HwQrSignerTest {
    private val sut = HwQrSigner()

    @Test
    fun `an address request shows until completed`() = runTest(UnconfinedTestDispatcher()) {
        val shown = async { sut.showAddress("bcrt1qaddress") }

        val request = sut.request.value
        assertEquals(HwQrRequest.VerifyAddress("bcrt1qaddress"), request)

        sut.complete(checkNotNull(request))
        shown.await()
        assertNull(sut.request.value)
    }

    @Test
    fun `cancel ends the request as a decline`() = runTest(UnconfinedTestDispatcher()) {
        val shown = async { runCatching { sut.showAddress("bcrt1qaddress") } }

        sut.cancel(checkNotNull(sut.request.value))

        assertIs<JadeException.UserCancelled>(shown.await().exceptionOrNull())
        assertNull(sut.request.value)
    }

    @Test
    fun `a second completion is ignored`() = runTest(UnconfinedTestDispatcher()) {
        val shown = async { sut.showAddress("bcrt1qaddress") }

        val request = checkNotNull(sut.request.value)
        sut.complete(request)
        sut.complete(request)

        shown.await()
        assertNull(sut.request.value)
    }

    @Test
    fun `a tap on a screen that has gone leaves the next request open`() = runTest(UnconfinedTestDispatcher()) {
        val first = async { sut.showAddress("bcrt1qfirst") }
        val stale = checkNotNull(sut.request.value)
        sut.complete(stale)
        first.await()
        val second = async { sut.showAddress("bcrt1qsecond") }

        sut.cancel(stale)

        assertEquals(HwQrRequest.VerifyAddress("bcrt1qsecond"), sut.request.value)
        sut.complete(checkNotNull(sut.request.value))
        second.await()
    }
}
