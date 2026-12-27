package to.bitkit.services.paykit

import com.synonym.paykit.NativeWallet
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import org.junit.Test
import org.mockito.kotlin.mock
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class PaykitSharedReadTest : BaseUnitTest() {
    @Test
    fun `who gives up while waiting for another read starts none of its own`() = test {
        var news = 0L
        var reads = 0
        val answer = CompletableDeferred<Unit>()
        val wallet = mock<NativeWallet>()
        val sut = PaykitSharedRead(CoroutineScope(testDispatcher + SupervisorJob()), { news }, { 0L }) {
            val read = ++reads
            answer.await()
            read
        }
        val first = async { sut.of(wallet) }
        runCurrent()
        val second = launch { sut.of(wallet) }
        runCurrent()

        second.cancel()
        news++
        answer.complete(Unit)
        runCurrent()

        assertEquals(1, first.await())
        assertEquals(1, reads)
    }

    @Test
    fun `what was read before the clock was set back is read again`() = test {
        var nowMs = 2L
        var reads = 0
        val wallet = mock<NativeWallet>()
        val sut = PaykitSharedRead(CoroutineScope(testDispatcher + SupervisorJob()), { 0L }, { nowMs }) { ++reads }
        repeat(2) { assertEquals(1, sut.of(wallet)) }

        nowMs = 1L
        repeat(2) {
            val read = sut.timed(wallet)
            assertEquals(2 to 1L, read.value to read.atMs)
        }
    }

    @Test
    fun `a read during which the clock is set back says nothing of what came since, nor to who asks next`() = test {
        var nowMs = 5L
        var reads = 0
        val wallet = mock<NativeWallet>()
        val sut = PaykitSharedRead(CoroutineScope(testDispatcher + SupervisorJob()), { 0L }, { nowMs }) {
            nowMs = 1L
            ++reads
        }
        repeat(2) {
            val read = sut.timed(wallet)
            assertEquals(1 to 0L, read.value to read.atMs)
        }
        val since = sut.timed(wallet, sinceMs = 1L)
        assertEquals(2 to 1L, since.value to since.atMs)
    }
}
